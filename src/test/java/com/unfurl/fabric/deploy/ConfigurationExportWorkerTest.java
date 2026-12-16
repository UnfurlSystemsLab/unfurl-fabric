package com.unfurl.fabric.deploy;

import com.sun.net.httpserver.HttpServer;
import com.unfurl.deployment.policy.DeploymentTarget;
import com.unfurl.deployment.spi.ConfigurationExportReader;
import com.unfurl.deployment.spi.DeploymentAdapter;
import com.unfurl.deployment.spi.DeploymentAdapters;
import com.unfurl.deployment.spi.DeploymentWorker;
import com.unfurl.fabric.studio.StudioJson;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Integration for the D-CX worker route: real authenticated worker HTTP, retained provenance and a real component route;
 * only infrastructure observation is controlled. The reply carries the body and the worker keeps only its hash and size; a
 * repeated operation is refused, not answered from the record; the route and the action must agree; an alias the
 * deployment did not emit is refused before any request; and drift discards the read.
 */
class ConfigurationExportWorkerTest {
    private static final String ENVELOPE = "{\"files\":[],\"format\":\"foundry-authored@1\",\"tenant\":\"tenant\",\"marker\":\"authored-body\"}";

    @Test
    void readsThePinnedSourceOnceAndKeepsNoBody(@TempDir Path root) throws Exception {
        HttpServer app = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var requests = new AtomicInteger();
        app.createContext("/management/configuration", exchange -> {
            requests.incrementAndGet();
            byte[] bytes = ENVELOPE.getBytes(StandardCharsets.UTF_8);
            int status = "tenant".equals(exchange.getRequestHeaders().getFirst("X-Unfurl-Tenant")) ? 200 : 400;
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        app.start();
        String previous = System.getProperty("unfurl.worker.functional.endpoints");
        System.setProperty("unfurl.worker.functional.endpoints",
                "{\"tenant\":{\"dev\":{\"foundry\":{\"origin\":\"http://127.0.0.1:" + app.getAddress().getPort() + "\"}}}}");
        Path token = root.resolve("token");
        WorkerCredentials.provision(token);
        var fingerprint = new AtomicReference<>("a".repeat(64));
        var target = new DeploymentTarget("local-compose", "dev", null, null, Map.of(), List.of());
        var scope = new DeploymentWorker.Environment("tenant", "dev");
        var json = StudioJson.mapper();
        DeploymentAdapter adapter = new DeploymentAdapter() {
            public Descriptor descriptor() { return new Descriptor("local-compose", "1", Set.of(Action.APPLY), Set.of(), List.of()); }
            public Availability availability(DeploymentTarget ignored) { return new Availability(true, "Test target"); }
            public Result execute(Command ignored) { return new Result(true, "Applied", Map.of()); }
        };
        try (var server = new DeploymentWorkerServer(new InetSocketAddress("127.0.0.1", 0), root, root, Set.of("tenant"),
                () -> { try { return WorkerCredentials.read(token); } catch (Exception failure) { throw new IllegalStateException(); } },
                new DeploymentAdapters(List.of(adapter)), (plan, selected) -> selected, (ignoredScope, selected, plan) -> fingerprint.get())) {
            server.start();
            var worker = new HttpDeploymentWorker(URI.create("http://127.0.0.1:" + server.port()), token, true);
            String sourceId = UUID.randomUUID().toString();
            Path source = DeploymentWorkspace.operation(root, "tenant", "dev", sourceId);
            Path sourceOut = Files.createDirectories(source.resolve("out"));
            Files.writeString(sourceOut.resolve("emit-manifest.json"), "{\"targetKind\":\"local-compose\",\"contractId\":\"contract\"}");
            Files.writeString(sourceOut.resolve("functional-context.json"), "{\"identity\":false}");
            Files.writeString(sourceOut.resolve("docker-compose.yaml"), "services:\n  foundry:\n    image: example/foundry:1\n");
            Path sourceJournal = source.resolveSibling(sourceId + ".json");
            Files.write(sourceJournal, json.writeValueAsBytes(Map.of("id", sourceId, "tenant", "tenant", "environment", "dev",
                    "contractHash", "contract", "environmentHash", "environment", "status", "RUNNING")));
            worker.execute(new DeploymentWorker.Invocation(scope, sourceId, target, DeploymentWorkspace.digest(sourceOut)));
            Files.write(sourceJournal, json.writeValueAsBytes(Map.of("id", sourceId, "tenant", "tenant", "environment", "dev",
                    "contractHash", "contract", "environmentHash", "environment", "status", "SUCCEEDED", "updatedAt", Instant.now().toString())));
            Files.write(source.resolve("deployment-package.json"), json.writeValueAsBytes(Map.of("target", target, "digest", DeploymentWorkspace.digest(sourceOut))));

            var invocation = exportInvocation(root, scope, target, sourceId, "foundry");
            var reply = worker.exportConfiguration(invocation);

            assertThat(reply.result().successful()).isTrue();
            assertThat(reply.result().resources()).containsEntry("outcome", "READ")
                    .containsEntry("identity", "absent from signed composition; trusted-network export");
            var answers = reply.decoded();
            assertThat(answers).singleElement().satisfies(answer -> {
                assertThat(answer.status()).isEqualTo(ConfigurationExportReader.Status.OK);
                assertThat(new String(answer.body(), StandardCharsets.UTF_8)).isEqualTo(ENVELOPE);
            });
            Path kept = DeploymentWorkspace.operation(root, "tenant", "dev", invocation.operationId()).resolve("worker-result.json");
            assertThat(Files.readString(kept)).as("the record keeps the hash and size, never the body").doesNotContain("authored-body")
                    .contains(DeploymentWorkspace.hash(ENVELOPE.getBytes(StandardCharsets.UTF_8)));

            assertThatThrownBy(() -> worker.exportConfiguration(invocation)).as("a repeated export is refused").hasMessageContaining("refused");
            assertThatThrownBy(() -> worker.execute(invocation)).as("the apply route refuses an export").hasMessageContaining("refused");
            assertThat(requests.get()).isEqualTo(1);

            var stranger = worker.exportConfiguration(exportInvocation(root, scope, target, sourceId, "unemitted"));
            assertThat(stranger.result().resources()).containsEntry("outcome", "REFUSED");
            assertThat(stranger.answers()).isEmpty();

            fingerprint.set("b".repeat(64));
            var drifted = worker.exportConfiguration(exportInvocation(root, scope, target, sourceId, "foundry"));
            assertThat(drifted.result().successful()).isFalse();
            assertThat(drifted.result().resources()).containsEntry("outcome", "DRIFT");
            assertThat(drifted.answers()).isEmpty();
            assertThat(requests.get()).isEqualTo(1);
        } finally {
            app.stop(0);
            if (previous == null) System.clearProperty("unfurl.worker.functional.endpoints");
            else System.setProperty("unfurl.worker.functional.endpoints", previous);
        }
    }

    /** Builder: the controller's pins for a new export operation of {@code service}'s export route. */
    private static DeploymentWorker.Invocation exportInvocation(Path root, DeploymentWorker.Environment scope, DeploymentTarget target,
                                                               String sourceId, String service) throws Exception {
        String id = UUID.randomUUID().toString();
        Path work = DeploymentWorkspace.operation(root, scope.tenant(), scope.name(), id);
        Path plan = Files.createDirectories(work.resolve("out"));
        try (var files = Files.list(DeploymentWorkspace.operation(root, scope.tenant(), scope.name(), sourceId).resolve("out"))) {
            for (Path file : files.toList()) Files.copy(file, plan.resolve(file.getFileName()));
        }
        var request = new ConfigurationExportReader.Request(1, List.of(new ConfigurationExportReader.Component("urn:unfurl:foundry", "0.1.0",
                service, "/management/configuration", "foundry-authored@1")));
        byte[] bytes = StudioJson.mapper().writeValueAsBytes(request);
        Files.write(plan.resolve(ConfigurationExportWorkerSupport.REQUEST_FILE), bytes);
        Files.write(work.resolveSibling(id + ".json"), StudioJson.mapper().writeValueAsBytes(Map.of("id", id, "tenant", scope.tenant(),
                "environment", scope.name(), "contractHash", "contract", "environmentHash", "environment", "action", "CONFIGURATION_EXPORT",
                "sourceDeploymentId", sourceId, "workloadSha256", DeploymentWorkspace.hash(bytes), "status", "RUNNING")));
        return new DeploymentWorker.Invocation(scope, id, target, DeploymentWorkspace.digest(plan), DeploymentAdapter.Action.CONFIGURATION_EXPORT);
    }
}
