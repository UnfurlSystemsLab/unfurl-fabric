package com.unfurl.fabric.deploy;

import com.sun.net.httpserver.HttpServer;
import com.unfurl.deployment.spi.*;
import com.unfurl.deployment.policy.DeploymentTarget;
import com.unfurl.fabric.studio.StudioJson;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.net.*;
import java.nio.file.*;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.*;
import static org.assertj.core.api.Assertions.*;

/** Integration: real authenticated worker HTTP, retained provenance and application requests; only infrastructure observation is controlled. */
class FunctionalWorkerTest {
    /** A retry returns the durable result without another application request; scope and changed suite pins refuse independently. */
    @Test void executesPinnedSuiteOnlyOnceAndRefusesDrift(@TempDir Path root) throws Exception {
        HttpServer app = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0); var requests = new AtomicInteger();
        app.createContext("/api", exchange -> { requests.incrementAndGet(); byte[] bytes = "{\"answer\":42}".getBytes(); exchange.sendResponseHeaders(200, bytes.length); exchange.getResponseBody().write(bytes); exchange.close(); });
        app.start(); String previous = System.getProperty("unfurl.worker.functional.endpoints");
        System.setProperty("unfurl.worker.functional.endpoints", "{\"tenant\":{\"dev\":{\"api\":{\"origin\":\"http://127.0.0.1:" + app.getAddress().getPort() + "\"}}}}");
        Path token = root.resolve("token"); WorkerCredentials.provision(token); var fingerprint = new AtomicReference<>("a".repeat(64));
        var target = new DeploymentTarget("local-compose", "dev", null, null, Map.of(), List.of());
        var scope = new DeploymentWorker.Environment("tenant", "dev"); var json = StudioJson.mapper();
        DeploymentAdapter adapter = new DeploymentAdapter() {
            /** Controlled target realization avoids starting infrastructure while retaining actual worker transport/provenance. */
            public Descriptor descriptor() { return new Descriptor("local-compose", "1", Set.of(Action.APPLY), Set.of(), List.of()); }
            /** No infrastructure tool is required for this transport conformance fixture. */
            public Availability availability(DeploymentTarget ignored) { return new Availability(true, "Test target"); }
            /** Real deployment side effects belong to the separate live browser proof. */
            public Result execute(Command ignored) { return new Result(true, "Applied", Map.of()); }
        };
        try (var server = new DeploymentWorkerServer(new InetSocketAddress("127.0.0.1", 0), root, root, Set.of("tenant"),
                () -> { try { return WorkerCredentials.read(token); } catch (Exception failure) { throw new IllegalStateException(); } },
                new DeploymentAdapters(List.of(adapter)), (plan, selected) -> selected, (ignoredScope, selected, plan) -> fingerprint.get())) {
            server.start(); var worker = new HttpDeploymentWorker(URI.create("http://127.0.0.1:" + server.port()), token, true);
            String sourceId = UUID.randomUUID().toString(); Path source = DeploymentWorkspace.operation(root, "tenant", "dev", sourceId);
            Path sourceOut = Files.createDirectories(source.resolve("out"));
            Files.writeString(sourceOut.resolve("emit-manifest.json"), "{\"targetKind\":\"local-compose\",\"contractId\":\"contract\"}");
            Files.writeString(sourceOut.resolve("functional-context.json"), "{\"identity\":false}");
            Files.writeString(sourceOut.resolve("docker-compose.yaml"), "services:\n  api:\n    image: example/api:1\n");
            Path sourceJournal = source.resolveSibling(sourceId + ".json");
            Files.write(sourceJournal, json.writeValueAsBytes(Map.of("id", sourceId, "tenant", "tenant", "environment", "dev", "contractHash", "contract", "environmentHash", "environment", "status", "RUNNING")));
            assertThat(worker.execute(new DeploymentWorker.Invocation(scope, sourceId, target, DeploymentWorkspace.digest(sourceOut))).resources()).containsKey("test.baseline");
            Files.write(sourceJournal, json.writeValueAsBytes(Map.of("id", sourceId, "tenant", "tenant", "environment", "dev", "contractHash", "contract", "environmentHash", "environment", "status", "SUCCEEDED", "updatedAt", Instant.now().toString())));
            Files.write(source.resolve("deployment-package.json"), json.writeValueAsBytes(Map.of("target", target, "digest", DeploymentWorkspace.digest(sourceOut))));
            assertThat(worker.functionalCapabilities(scope, target).services()).containsExactly("api");
            assertThat(worker.functionalCapabilities(new DeploymentWorker.Environment("other", "dev"), target).available()).isFalse();
            var invocation = testInvocation(root, scope, target, sourceId);
            assertThat(worker.execute(invocation).successful()).isTrue();
            assertThat(worker.execute(invocation).successful()).isTrue(); assertThat(requests.get()).isEqualTo(1);
            Path changed = DeploymentWorkspace.operation(root, "tenant", "dev", invocation.operationId()).resolve("out/functional-suite.json");
            Files.writeString(changed, "{}");
            assertThatThrownBy(() -> worker.execute(new DeploymentWorker.Invocation(scope, invocation.operationId(), target,
                    DeploymentWorkspace.digest(changed.getParent()), DeploymentAdapter.Action.FUNCTIONAL_TEST))).hasMessageContaining("refused");
            fingerprint.set("b".repeat(64));
            assertThat(worker.execute(testInvocation(root, scope, target, sourceId)).resources()).containsEntry("outcome", "REFUSED");
            assertThat(requests.get()).isEqualTo(1);
            var cancelled = testInvocation(root, scope, target, sourceId); fingerprint.set("a".repeat(64));
            Files.writeString(DeploymentWorkspace.operation(root, "tenant", "dev", cancelled.operationId()).resolve("functional-cancel"), "1");
            assertThat(worker.execute(cancelled).resources()).containsEntry("outcome", "CANCELLED"); assertThat(requests.get()).isEqualTo(1);
        } finally {
            app.stop(0); if (previous == null) System.clearProperty("unfurl.worker.functional.endpoints"); else System.setProperty("unfurl.worker.functional.endpoints", previous);
        }
    }

    /** Builder writes actual controller/worker artifact pins for a new independent functional operation. */
    private static DeploymentWorker.Invocation testInvocation(Path root, DeploymentWorker.Environment scope, DeploymentTarget target, String sourceId) throws Exception {
        String id = UUID.randomUUID().toString(); Path work = DeploymentWorkspace.operation(root, scope.tenant(), scope.name(), id);
        Path plan = Files.createDirectories(work.resolve("out"));
        try (var files = Files.list(DeploymentWorkspace.operation(root, scope.tenant(), scope.name(), sourceId).resolve("out"))) {
            for (Path file : files.toList()) Files.copy(file, plan.resolve(file.getFileName()));
        }
        var suite = new FunctionalTestRunner.Suite(1, "API checks", List.of(new FunctionalTestRunner.Case("request", "api", "GET", "/api", null, 2, false,
                List.of(new FunctionalTestRunner.Assertion("STATUS", null, "200"), new FunctionalTestRunner.Assertion("JSON", "/answer", "42")))));
        byte[] bytes = StudioJson.mapper().writeValueAsBytes(suite); Files.write(plan.resolve("functional-suite.json"), bytes);
        Files.write(work.resolveSibling(id + ".json"), StudioJson.mapper().writeValueAsBytes(Map.of("id", id, "tenant", scope.tenant(), "environment", scope.name(),
                "contractHash", "contract", "environmentHash", "environment", "action", "FUNCTIONAL_TEST", "sourceDeploymentId", sourceId,
                "workloadSha256", DeploymentWorkspace.hash(bytes), "status", "RUNNING")));
        return new DeploymentWorker.Invocation(scope, id, target, DeploymentWorkspace.digest(plan), DeploymentAdapter.Action.FUNCTIONAL_TEST);
    }
}
