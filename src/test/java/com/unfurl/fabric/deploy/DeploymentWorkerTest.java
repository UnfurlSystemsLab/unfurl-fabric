package com.unfurl.fabric.deploy;

import com.unfurl.deployment.spi.*;
import com.unfurl.deployment.policy.DeploymentTarget;
import com.unfurl.fabric.studio.StudioJson;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.net.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import static org.assertj.core.api.Assertions.*;

/** Integration tests: real authenticated HTTP and retained files with a controlled target side effect. */
class DeploymentWorkerTest {
    /** Auth, provenance, content pinning and destination journaling must all precede a single target invocation. */
    @Test void authenticatedDispatchExecutesOnlyOnce(@TempDir Path root) throws Exception {
        Path token = root.resolve("token"); WorkerCredentials.provision(token);
        Path wrong = root.resolve("wrong"); WorkerCredentials.provision(wrong);
        var calls = new AtomicInteger();
        var adapter = adapter(calls, false);
        try (var server = new DeploymentWorkerServer(new InetSocketAddress("127.0.0.1", 0), root, root.resolve("credentials"),
                Set.of("tenant"), () -> credential(token), new DeploymentAdapters(List.of(adapter)), (plan, target) -> target)) {
            server.start(); URI uri = URI.create("http://127.0.0.1:" + server.port());
            var worker = new HttpDeploymentWorker(uri, token, true);
            var scope = new DeploymentWorker.Environment("tenant", "dev");
            var target = target(Map.of());
            assertThat(new HttpDeploymentWorker(uri, wrong, true).availability(scope, target).available()).isFalse();
            assertThat(worker.availability(new DeploymentWorker.Environment("other", "dev"), target).available()).isFalse();
            assertThat(worker.availability(scope, target).available()).isTrue();
            var invocation = fixture(root, scope, target);
            Path plan = DeploymentWorkspace.operation(root, "tenant", "dev", invocation.operationId()).resolve("out");
            Files.writeString(plan.resolve("changed"), "changed");
            assertThatThrownBy(() -> worker.execute(invocation)).hasMessageContaining("refused");
            assertThat(calls.get()).isZero(); Files.delete(plan.resolve("changed"));
            assertThat(worker.execute(invocation).message()).contains("Worker APPLY completed");
            assertThat(worker.execute(invocation).successful()).isTrue();
            assertThat(calls.get()).isEqualTo(1);
            assertThatThrownBy(() -> worker.execute(new DeploymentWorker.Invocation(scope, invocation.operationId(), target, "b".repeat(64))))
                    .hasMessageContaining("refused");
        }
    }
    /** A worker that lost execution after stamping its request must never repeat possibly completed target effects. */
    @Test void interruptedEffectCannotBeReplayed(@TempDir Path root) throws Exception {
        Path token = root.resolve("token"); WorkerCredentials.provision(token); var calls = new AtomicInteger();
        try (var server = new DeploymentWorkerServer(new InetSocketAddress("127.0.0.1", 0), root, root, Set.of("tenant"),
                () -> credential(token), new DeploymentAdapters(List.of(adapter(calls, true))), (plan, target) -> target)) {
            server.start(); var worker = new HttpDeploymentWorker(URI.create("http://127.0.0.1:" + server.port()), token, true);
            var invocation = fixture(root, new DeploymentWorker.Environment("tenant", "dev"), target(Map.of()));
            assertThatThrownBy(() -> worker.execute(invocation)).hasMessageContaining("refused");
            assertThatThrownBy(() -> worker.execute(invocation)).hasMessageContaining("refused");
            assertThat(calls.get()).isEqualTo(1);
        }
    }
    /** A delivery refusal before the effect stamp returns a durable failed result and never invokes the target. */
    @Test void deliveryRefusalIsNotAnUnknownEffect(@TempDir Path root) throws Exception {
        Path token = root.resolve("token"); WorkerCredentials.provision(token); var calls = new AtomicInteger();
        try (var server = new DeploymentWorkerServer(new InetSocketAddress("127.0.0.1", 0), root, root, Set.of("tenant"),
                () -> credential(token), new DeploymentAdapters(List.of(adapter(calls, false))),
                (plan, target) -> { throw new IllegalArgumentException("private operator path"); })) {
            server.start(); var worker = new HttpDeploymentWorker(URI.create("http://127.0.0.1:" + server.port()), token, true);
            var invocation = fixture(root, new DeploymentWorker.Environment("tenant", "dev"), target(Map.of()));
            assertThat(worker.execute(invocation).successful()).isFalse();
            assertThat(worker.execute(invocation).message()).contains("no target apply").doesNotContain("private operator path");
            assertThat(calls.get()).isZero();
        }
    }

    /** Platform profiles enforce explicit placement and cannot permit a missing worker to fall back to the controller. */
    @Test void profilesSelectDestinationAndConstrainTransport(@TempDir Path root) {
        var local = adapter(new AtomicInteger(), false);
        assertThatThrownBy(() -> new HttpDeploymentWorker(URI.create("http://localhost"), root.resolve("token"), false)).isInstanceOf(IllegalArgumentException.class);
        var profiles = new StudioDeploymentWorkers(root, List.of(new StudioDeploymentWorkers.Profile("worker", URI.create("https://localhost"),
                root.resolve("token"), false, Set.of("test-target"))));
        assertThat(profiles.descriptor(local.descriptor()).inputs()).extracting(DeploymentAdapter.Input::key).contains("executionWorker");
        // Without a worker the local adapter runs, decorated only to report an unobservable seed (fabric HLD 9.3).
        assertThat(profiles.select(local, "tenant", "dev", target(Map.of())).descriptor()).isEqualTo(local.descriptor());
        assertThatThrownBy(() -> profiles.select(local, "tenant", "dev", target(Map.of("executionWorker", "missing"))))
                .hasMessageContaining("not installed");
        assertThat(profiles.select(local, "tenant", "dev", target(Map.of("executionWorker", "worker")))) .isNotSameAs(local);
        assertThatThrownBy(() -> DeploymentWorkspace.confined(root, root.resolve("../escape"))).isInstanceOf(java.io.IOException.class);
    }
    /** Authorization Strategy: worker-side namespace scopes and owner derivation refuse cross-scope requests before adapter dispatch. */
    @Test void kubernetesWorkerEnforcesNamespaceAndInstance(@TempDir Path root) throws Exception {
        String previous = System.getProperty("unfurl.worker.k8s.scopes");
        System.setProperty("unfurl.worker.k8s.scopes", "{\"tenant\":[\"allowed\"]}");
        Path token = root.resolve("token"); WorkerCredentials.provision(token);
        try (var server = new DeploymentWorkerServer(new InetSocketAddress("127.0.0.1", 0), root, root,
                Set.of("tenant"), () -> credential(token), new DeploymentAdapters(List.of(adapter(new AtomicInteger(), false, "k8s"))), (plan, target) -> target)) {
            server.start(); var worker = new HttpDeploymentWorker(URI.create("http://127.0.0.1:" + server.port()), token, true);
            var scope = new DeploymentWorker.Environment("tenant", "dev");
            assertThat(worker.availability(scope, new DeploymentTarget("k8s", "dev", null, null,
                    Map.of("namespace", "other"), List.of())).available()).isFalse();
            assertThat(worker.availability(scope, new DeploymentTarget("k8s", "dev", null, null,
                    Map.of("namespace", "allowed", "deploymentInstance", "wrong"), List.of())).available()).isFalse();
            assertThat(worker.availability(scope, new DeploymentTarget("k8s", "dev", null, null,
                    Map.of("namespace", "allowed"), List.of())).available()).isTrue();
            assertThat(worker.health().available()).isTrue();
        } finally {
            if (previous == null) System.clearProperty("unfurl.worker.k8s.scopes");
            else System.setProperty("unfurl.worker.k8s.scopes", previous);
        }
    }
    /** Creates actual controller journal and emitted manifest provenance, without introducing a real deployment. */
    private static DeploymentWorker.Invocation fixture(Path root, DeploymentWorker.Environment scope, DeploymentTarget target) throws Exception {
        String id = UUID.randomUUID().toString();
        Path plan = DeploymentWorkspace.operation(root, scope.tenant(), scope.name(), id).resolve("out"); Files.createDirectories(plan);
        Files.write(plan.resolve("emit-manifest.json"), StudioJson.mapper().writeValueAsBytes(Map.of("targetKind", target.kind(), "contractId", "a".repeat(64))));
        Files.write(DeploymentWorkspace.environment(root, scope.tenant(), scope.name()).resolve(id + ".json"),
                StudioJson.mapper().writeValueAsBytes(Map.of("id", id, "tenant", scope.tenant(), "environment", scope.name(), "contractHash", "a".repeat(64))));
        return new DeploymentWorker.Invocation(scope, id, target, DeploymentWorkspace.digest(plan));
    }
    /** Controlled Strategy substitutes only the actual target effect; HTTP and confinement remain real. */
    private static DeploymentAdapter adapter(AtomicInteger calls, boolean fail) { return adapter(calls, fail, "test-target"); }
    /** Factory: advertises a selected target kind while retaining the same controlled dispatch boundary. */
    private static DeploymentAdapter adapter(AtomicInteger calls, boolean fail, String kind) {
        return new DeploymentAdapter() {
            /** Advertises a test-only target through the real neutral descriptor. */
            public Descriptor descriptor() { return new Descriptor(kind, "1", Set.of(Action.APPLY), Set.of(), List.of()); }
            /** Avoids requiring a tool while preserving destination discovery. */
            public Availability availability(DeploymentTarget target) { return new Availability(true, "Test target"); }
            /** Counts actual dispatches and can simulate uncertain failure after effects. */
            public Result execute(Command command) {
                calls.incrementAndGet(); if (fail) throw new IllegalStateException("sensitive tool error");
                return new Result(true, "sensitive raw output", Map.of());
            }
        };
    }
    /** Creates a neutral target snapshot with only the requested options. */
    private static DeploymentTarget target(Map<String, String> options) { return new DeploymentTarget("test-target", "dev", null, null, options, List.of()); }
    /** Loads the actual provisioned token without logging it. */
    private static String credential(Path token) { try { return WorkerCredentials.read(token); } catch (Exception invalid) { throw new IllegalStateException(); } }
}
