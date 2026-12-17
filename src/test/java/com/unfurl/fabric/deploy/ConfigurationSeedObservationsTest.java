package com.unfurl.fabric.deploy;

import com.sun.net.httpserver.HttpServer;
import com.unfurl.dcp.authoredconfig.SeedStatus;
import com.unfurl.deployment.policy.DeploymentTarget;
import com.unfurl.deployment.spi.ConfigurationExportReader;
import com.unfurl.deployment.spi.DeploymentAdapter;
import com.unfurl.fabric.studio.StudioJson;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Tests for the seed observations after {@code APPLY} (fabric HLD-authored-configuration-export section 9.3), against real
 * loopback servers: a valid {@link SeedStatus} becomes the state and digests; every failure is {@code UNOBSERVED} with its
 * reason (an answer outside DCP's shape, a D-CX answer code, the 4 KiB bound, no bound principal); a request naming a
 * service the plan did not emit is {@code REQUEST_INVALID}; a plan without a request observes nothing. Identity comes from
 * the plan's signed context alone: with it the bound token is sent, without it nothing is. The local adapter's decorator
 * reports {@code NO_WORKER}.
 */
class ConfigurationSeedObservationsTest {
    private static final String TOKEN = "seed-principal-token";
    private static final String DIGEST = "a".repeat(64);
    private static final String RECORDED = "b".repeat(64);

    /** Without identity: each answer is its observation, and no token is ever sent. */
    @Test
    void observesEachComponentWithoutIdentity(@TempDir Path root) throws Exception {
        try (var fixture = new Server(); var closed = new ServerSocket(0)) {
            int dead = closed.getLocalPort();
            closed.close();
            Path plan = plan(root, false, List.of("applied", "store", "invalid", "large", "failing", "unmapped", "dead"));
            Files.writeString(root.resolve("principal"), TOKEN);
            var endpoints = Map.of(
                    "applied", fixture.endpoint(root.resolve("principal").toString()), "store", fixture.endpoint(null), "invalid", fixture.endpoint(null),
                    "large", fixture.endpoint(null), "failing", fixture.endpoint(null),
                    "dead", new HttpFunctionalTestRunner.Endpoint("http://127.0.0.1:" + dead, null));

            Map<String, String> observed = ConfigurationSeedObservations.observe("acme", target(), plan, root, endpoints);

            assertThat(observed).containsEntry("configurationSeed.applied", "APPLIED")
                    .containsEntry("configurationSeed.applied.bundleDigest", DIGEST)
                    .containsEntry("configurationSeed.applied.recordedDigest", DIGEST)
                    .containsEntry("configurationSeed.store", "NOT_APPLIED_STORE_NOT_EMPTY")
                    .containsEntry("configurationSeed.store.bundleDigest", DIGEST)
                    .containsEntry("configurationSeed.store.recordedDigest", RECORDED)
                    .containsEntry("configurationSeed.invalid", "UNOBSERVED").containsEntry("configurationSeed.invalid.reason", "INVALID")
                    .containsEntry("configurationSeed.large", "UNOBSERVED").containsEntry("configurationSeed.large.reason", "TOO_LARGE")
                    .containsEntry("configurationSeed.failing", "UNOBSERVED").containsEntry("configurationSeed.failing.reason", "HTTP_STATUS")
                    .containsEntry("configurationSeed.unmapped", "UNOBSERVED").containsEntry("configurationSeed.unmapped.reason", "UNMAPPED")
                    .containsEntry("configurationSeed.dead", "UNOBSERVED").containsEntry("configurationSeed.dead.reason", "UNREACHABLE")
                    .doesNotContainKey("configurationSeed");
            assertThat(fixture.paths).containsExactlyInAnyOrder("/seed/applied", "/seed/store", "/seed/invalid", "/seed/large", "/seed/failing");
            assertThat(fixture.tenants).containsOnly("acme");
            assertThat(fixture.authorizations).as("no token without identity in the contract").containsOnly("none");
            assertThat(observed.toString()).doesNotContain(TOKEN);
        }
    }

    /** With identity: the bound token is sent, and a service without a bound principal is not requested at all. */
    @Test
    void sendsTheBoundTokenWithIdentityAndNothingWithoutAPrincipal(@TempDir Path root) throws Exception {
        try (var fixture = new Server()) {
            Path plan = plan(root, true, List.of("applied", "unbound", "unreadable"));
            Files.writeString(root.resolve("principal"), TOKEN);
            var endpoints = Map.of("applied", fixture.endpoint(root.resolve("principal").toString()), "unbound", fixture.endpoint(null),
                    "unreadable", fixture.endpoint(root.resolve("missing-principal").toString()));

            Map<String, String> observed = ConfigurationSeedObservations.observe("acme", target(), plan, root, endpoints);

            assertThat(observed).containsEntry("configurationSeed.applied", "APPLIED")
                    .containsEntry("configurationSeed.unbound", "UNOBSERVED").containsEntry("configurationSeed.unbound.reason", "NO_PRINCIPAL")
                    .containsEntry("configurationSeed.unreadable", "UNOBSERVED")
                    .containsEntry("configurationSeed.unreadable.reason", "NO_PRINCIPAL");
            assertThat(fixture.paths).containsExactly("/seed/applied");
            assertThat(fixture.authorizations).containsExactly("Bearer " + TOKEN);
            assertThat(observed.toString()).doesNotContain(TOKEN);
        }
    }

    /** No request, nothing observed; an unusable request is the single {@code REQUEST_INVALID} observation. */
    @Test
    void observesNothingWithoutARequestAndRefusesAnUnusableOne(@TempDir Path root) throws Exception {
        Path bare = Files.createDirectories(root.resolve("bare"));
        writeCompose(bare, List.of("applied"));
        assertThat(ConfigurationSeedObservations.observe("acme", target(), bare, root, Map.of())).isEmpty();

        Path stray = plan(root.resolve("stray"), false, List.of("applied"));
        writeCompose(stray, List.of("other"));
        assertThat(ConfigurationSeedObservations.observe("acme", target(), stray, root, Map.of()))
                .isEqualTo(Map.of("configurationSeed", "REQUEST_INVALID"));

        Path noContext = plan(root.resolve("no-context"), false, List.of("applied"));
        Files.delete(noContext.resolve("functional-context.json"));
        assertThat(ConfigurationSeedObservations.observe("acme", target(), noContext, root, Map.of()))
                .isEqualTo(Map.of("configurationSeed", "REQUEST_INVALID"));

        Path malformed = plan(root.resolve("malformed"), false, List.of("applied"));
        Files.writeString(malformed.resolve(ConfigurationSeedObservations.REQUEST_FILE), "{\"version\":1,\"components\":[],\"extra\":1}");
        assertThat(ConfigurationSeedObservations.observe("acme", target(), malformed, root, Map.of()))
                .isEqualTo(Map.of("configurationSeed", "REQUEST_INVALID"));
    }

    /** Without a worker, a successful APPLY reports each requested service {@code NO_WORKER}; nothing else changes. */
    @Test
    void theLocalAdapterReportsNoWorker(@TempDir Path root) throws Exception {
        Path plan = plan(root, false, List.of("applied", "other"));
        AtomicInteger calls = new AtomicInteger();
        var local = adapter(calls, true);
        var decorated = ConfigurationSeedObservations.withoutWorker(local);

        var applied = decorated.execute(new DeploymentAdapter.Command("op", DeploymentAdapter.Action.APPLY, target(), plan));
        assertThat(applied.successful()).isTrue();
        assertThat(applied.resources()).containsEntry("target", "applied")
                .containsEntry("configurationSeed.applied", "UNOBSERVED").containsEntry("configurationSeed.applied.reason", "NO_WORKER")
                .containsEntry("configurationSeed.other", "UNOBSERVED").containsEntry("configurationSeed.other.reason", "NO_WORKER");

        var inspected = decorated.execute(new DeploymentAdapter.Command("op", DeploymentAdapter.Action.INSPECT, target(), plan));
        assertThat(inspected.resources()).containsOnlyKeys("target");
        var failed = ConfigurationSeedObservations.withoutWorker(adapter(calls, false))
                .execute(new DeploymentAdapter.Command("op", DeploymentAdapter.Action.APPLY, target(), plan));
        assertThat(failed.resources()).containsOnlyKeys("target");
        Path bare = Files.createDirectories(root.resolve("bare"));
        writeCompose(bare, List.of("applied"));
        assertThat(decorated.execute(new DeploymentAdapter.Command("op", DeploymentAdapter.Action.APPLY, target(), bare)).resources())
                .containsOnlyKeys("target");
        assertThat(decorated.descriptor()).isEqualTo(local.descriptor());
        assertThat(calls.get()).isEqualTo(4);
    }

    /** A plan folder: the emitted services, the signed identity context and the request for {@code services}. */
    private static Path plan(Path folder, boolean identity, List<String> services) throws Exception {
        Path plan = Files.createDirectories(folder.resolve("out"));
        writeCompose(plan, services);
        Files.write(plan.resolve("functional-context.json"), StudioJson.mapper().writeValueAsBytes(Map.of("identity", identity)));
        List<ConfigurationExportReader.Component> components = new ArrayList<>();
        for (String service : services) {
            components.add(new ConfigurationExportReader.Component("urn:claim:" + service, "1.0.0", service, "/seed/" + service,
                    "foundry-authored@1"));
        }
        Files.write(plan.resolve(ConfigurationSeedObservations.REQUEST_FILE),
                StudioJson.mapper().writeValueAsBytes(new ConfigurationExportReader.Request(1, components)));
        return plan;
    }

    /** The compose file {@link EmittedServices} reads, one labeled service per name. */
    private static void writeCompose(Path plan, List<String> services) throws Exception {
        StringBuilder yaml = new StringBuilder("services:\n");
        for (String service : services) {
            yaml.append("  ").append(service).append(":\n    labels:\n      ").append(EmittedServices.COMPONENT).append(": ")
                    .append(service).append("\n");
        }
        Files.writeString(plan.resolve("docker-compose.yaml"), yaml);
    }

    private static DeploymentTarget target() {
        return new DeploymentTarget("local-compose", "dev", null, null, Map.of(), List.of());
    }

    /** A target adapter stub that counts calls and answers one observation. */
    private static DeploymentAdapter adapter(AtomicInteger calls, boolean successful) {
        return new DeploymentAdapter() {
            public Descriptor descriptor() {
                return new Descriptor("local-compose", "1", Set.of(Action.APPLY, Action.INSPECT), Set.of(), List.of());
            }

            public Availability availability(DeploymentTarget target) {
                return new Availability(true, "Test target");
            }

            public Result execute(Command command) {
                calls.incrementAndGet();
                return new Result(successful, successful ? "ok" : "failed", Map.of("target", "applied"));
            }
        };
    }

    /** Test Adapter: a component's seed status route, one path per answer. */
    private static final class Server implements AutoCloseable {
        final HttpServer server;
        final List<String> paths = new CopyOnWriteArrayList<>();
        final List<String> tenants = new CopyOnWriteArrayList<>();
        final List<String> authorizations = new CopyOnWriteArrayList<>();
        final java.util.concurrent.ExecutorService threads = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor();

        Server() throws Exception {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.setExecutor(threads);
            server.createContext("/", exchange -> {
                try {
                    String path = exchange.getRequestURI().getPath();
                    paths.add(path);
                    tenants.add(String.valueOf(exchange.getRequestHeaders().getFirst(HttpConfigurationExportReader.TENANT_HEADER)));
                    String authorization = exchange.getRequestHeaders().getFirst("Authorization");
                    authorizations.add(authorization == null ? "none" : authorization);
                    int status = 200;
                    byte[] body = switch (path) {
                        case "/seed/applied" -> new SeedStatus(SeedStatus.State.APPLIED, DIGEST, DIGEST).encode();
                        case "/seed/store" -> new SeedStatus(SeedStatus.State.NOT_APPLIED_STORE_NOT_EMPTY, DIGEST, RECORDED).encode();
                        case "/seed/invalid" -> "{\"state\":\"APPLIED\"}".getBytes(StandardCharsets.UTF_8);
                        case "/seed/large" -> ("{\"state\":\"NONE\",\"pad\":\"" + "x".repeat(SeedStatus.MAX_BYTES) + "\"}")
                                .getBytes(StandardCharsets.UTF_8);
                        default -> {
                            status = 503;
                            yield "{}".getBytes(StandardCharsets.UTF_8);
                        }
                    };
                    exchange.sendResponseHeaders(status, body.length);
                    exchange.getResponseBody().write(body);
                } catch (java.io.IOException cancelled) {
                    // The client cut the body off at its bound.
                } finally {
                    exchange.close();
                }
            });
            server.start();
        }

        /** The endpoint mapping for this server, naming {@code token} as its bearer-token file. */
        HttpFunctionalTestRunner.Endpoint endpoint(String token) {
            return new HttpFunctionalTestRunner.Endpoint("http://127.0.0.1:" + server.getAddress().getPort(), token);
        }

        @Override
        public void close() {
            server.stop(0);
            threads.shutdownNow();
        }
    }
}
