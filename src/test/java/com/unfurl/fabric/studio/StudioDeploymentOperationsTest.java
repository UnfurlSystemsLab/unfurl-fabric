package com.unfurl.fabric.studio;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import static org.assertj.core.api.Assertions.*;

/** Verifies durable operation provenance, isolation, single ownership and idempotent apply submission. */
class StudioDeploymentOperationsTest {
    /** Retained lifecycle snapshots reject source drift and conflicting action identities before a target can execute. */
    @Test void pinsRetainedLifecycleSource(@TempDir Path root) throws Exception {
        var operations = new StudioDeploymentOperations(new StudioStateStore(root.resolve("state.json")));
        String id = UUID.randomUUID().toString();
        operations.submit("tenant-a", "dev", id, "contract", "env", work -> {
            try {
                var out = java.nio.file.Files.createDirectory(work.resolve("out"));
                java.nio.file.Files.writeString(out.resolve("manifest"), "retained");
                StudioDeploymentOperations.retain(out, new com.unfurl.deployment.policy.DeploymentTarget("k8s", "dev", null, null,
                        java.util.Map.of("namespace", "proof"), java.util.List.of()));
                return null;
            } catch (Exception failure) { throw new IllegalStateException(failure); }
        });
        awaitTerminal(operations);
        var source = operations.source("tenant-a", "dev", id);
        var copy = StudioDeploymentOperations.copy(source, java.nio.file.Files.createDirectory(root.resolve("copy")));
        assertThat(java.nio.file.Files.readString(copy.resolve("manifest"))).isEqualTo("retained");
        String actionId = UUID.randomUUID().toString();
        operations.submit("tenant-a", "dev", actionId, "contract", "env", "INSPECT", id, work -> null);
        awaitTerminal(operations);
        assertThatThrownBy(() -> operations.submit("tenant-a", "dev", actionId, "contract", "env", "REMOVE", id, work -> null))
                .hasMessageContaining("ID_CONFLICT");
        java.nio.file.Files.writeString(source.directory().resolve("manifest"), "tampered");
        assertThatThrownBy(() -> operations.source("tenant-a", "dev", id)).hasMessageContaining("changed");
    }

    /** Matching worker completion resolves controller transport uncertainty without any resubmission to the destination. */
    @Test void reconcilesDurableWorkerResult(@TempDir Path root) throws Exception {
        var operations = new StudioDeploymentOperations(new StudioStateStore(root.resolve("state.json")));
        String id = UUID.randomUUID().toString();
        operations.submit("tenant-a", "dev", id, "contract", "env", work -> { try { StudioPrivateFiles.write(work.resolve("execution-started"), new byte[0], false); } catch (Exception failed) { throw new RuntimeException(failed); } throw new IllegalStateException("lost response"); });
        awaitTerminal(operations);
        assertThat(operations.list("tenant-a", "dev").getFirst().status()).isEqualTo("UNKNOWN");
        Path work = com.unfurl.fabric.deploy.DeploymentWorkspace.operation(root, "tenant-a", "dev", id);
        byte[] identity = StudioJson.mapper().writeValueAsBytes(java.util.Map.of("fingerprint", "a".repeat(64)));
        StudioPrivateFiles.write(work.resolve("worker-dispatch.json"), identity, false);
        StudioPrivateFiles.write(work.resolve("worker-request.json"), identity, false);
        StudioPrivateFiles.write(work.resolve("worker-result.json"), StudioJson.mapper().writeValueAsBytes(
                new com.unfurl.deployment.spi.DeploymentAdapter.Result(true, "completed", java.util.Map.of())), false);
        assertThat(operations.list("tenant-a", "dev").getFirst().status()).isEqualTo("SUCCEEDED");
        assertThat(new StudioDeploymentOperations(new StudioStateStore(root.resolve("state.json"))).list("tenant-a", "dev").getFirst().status()).isEqualTo("SUCCEEDED");
    }
    /** Concurrent submissions to one environment must not duplicate effects; completed records survive host recreation. */
    @Test void journalsAndSerializesApply(@TempDir Path directory) throws Exception {
        var store = new StudioStateStore(directory.resolve("state.json"));
        var operations = new StudioDeploymentOperations(store);
        String id = UUID.randomUUID().toString();
        var entered = new CountDownLatch(1); var release = new CountDownLatch(1); var calls = new AtomicInteger();
        operations.submit("tenant-a", "dev", id, "contract", "env", work -> {
            calls.incrementAndGet(); entered.countDown();
            try { if (!release.await(5, TimeUnit.SECONDS)) throw new IllegalStateException(); }
            catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); throw new IllegalStateException(); }
            return null;
        });
        try {
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(operations.submit("tenant-a", "dev", id, "contract", "env", work -> "must not execute").id()).isEqualTo(id);
            assertThatThrownBy(() -> operations.submit("tenant-a", "dev", id, "changed", "env", work -> null))
                    .hasMessageContaining("ID_CONFLICT");
            assertThatThrownBy(() -> operations.submit("tenant-a", "dev", UUID.randomUUID().toString(), "contract", "env", work -> null))
                    .hasMessageContaining("DEPLOYMENT_BUSY");
            assertThat(operations.list("tenant-b", "dev")).isEmpty();
        } finally { release.countDown(); }
        awaitTerminal(operations);
        assertThat(calls.get()).isEqualTo(1);
        assertThat(new StudioDeploymentOperations(store).list("tenant-a", "dev").getFirst().status()).isEqualTo("SUCCEEDED");
    }

    /** An exception after possible external effects is unknown, not a false assertion of rollback or failure without effects. */
    @Test void reportsUncertainEffectsAndRefusesEphemeralStorage(@TempDir Path directory) throws Exception {
        var operations = new StudioDeploymentOperations(new StudioStateStore(directory.resolve("state.json")));
        operations.submit("tenant-a", "dev", UUID.randomUUID().toString(), "contract", "env", work -> { try { StudioPrivateFiles.write(work.resolve("execution-started"), new byte[0], false); } catch (Exception failed) { throw new RuntimeException(failed); } throw new IllegalStateException("private details"); });
        awaitTerminal(operations);
        assertThat(operations.list("tenant-a", "dev").getFirst().status()).isEqualTo("UNKNOWN");
        assertThat(operations.list("tenant-a", "dev").getFirst().message()).doesNotContain("private details");
        assertThatThrownBy(() -> new StudioDeploymentOperations(null).list("tenant-a", "dev"))
                .hasMessageContaining("STORAGE_REQUIRED");
    }

    /** Pre-dispatch refusals are terminal failures; uncertain effects require explicit, durable operator acknowledgment. */
    @Test void refusesBeforeEffectsAndReleasesAcknowledgedUncertainty(@TempDir Path root) throws Exception {
        var store = new StudioStateStore(root.resolve("state.json"));
        var operations = new StudioDeploymentOperations(store);
        operations.submit("tenant-a", "dev", UUID.randomUUID().toString(), "contract", "env", work -> { throw new IllegalArgumentException("bad option"); });
        awaitTerminal(operations);
        assertThat(operations.list("tenant-a", "dev").getFirst().status()).isEqualTo("FAILED");
        String uncertain = UUID.randomUUID().toString();
        operations.submit("tenant-a", "dev", uncertain, "contract", "env", work -> {
            try { StudioPrivateFiles.write(work.resolve("execution-started"), new byte[0], false); }
            catch (Exception failed) { throw new RuntimeException(failed); }
            throw new IllegalStateException("connection lost");
        });
        awaitTerminal(operations);
        assertThatThrownBy(() -> operations.submit("tenant-a", "dev", UUID.randomUUID().toString(), "contract", "env", work -> null)).hasMessageContaining("RECONCILIATION_REQUIRED");
        assertThatThrownBy(() -> operations.reconcile("tenant-a", "dev", uncertain, false, "inspected")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> operations.reconcile("tenant-b", "dev", uncertain, true, "inspected")).isInstanceOf(IllegalArgumentException.class);
        Path scope = com.unfurl.fabric.deploy.DeploymentWorkspace.operation(root, "tenant-a", "dev", uncertain).getParent();
        try (var channel = java.nio.channels.FileChannel.open(scope.resolve("worker-environment.lock"), java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.WRITE);
             var held = channel.lock()) {
            assertThatThrownBy(() -> operations.reconcile("tenant-a", "dev", uncertain, true, "inspected")).hasMessageContaining("DEPLOYMENT_BUSY");
        }
        var resolved = operations.reconcile("tenant-a", "dev", uncertain, true, "Inspected the target; accept remaining uncertainty");
        assertThat(resolved.status()).isEqualTo("FAILED");
        assertThat(new StudioDeploymentOperations(store).list("tenant-a", "dev")).anySatisfy(item -> assertThat(item.observations()).containsEntry("reconciliation", "operator-acknowledged-unknown"));
        operations.submit("tenant-a", "dev", UUID.randomUUID().toString(), "contract", "env", work -> null);
        awaitTerminal(operations);
    }

    /** Functional workload identity survives restarts and cancellation yields a terminal state without implying undo. */
    @Test void pinsFunctionalWorkloadsAndPersistsCancellation(@TempDir Path root) throws Exception {
        var operations = new StudioDeploymentOperations(new StudioStateStore(root.resolve("state.json")));
        String id = UUID.randomUUID().toString(), source = UUID.randomUUID().toString();
        var entered = new CountDownLatch(1); var release = new CountDownLatch(1);
        var callbackFailure = new java.util.concurrent.atomic.AtomicReference<Throwable>();
        operations.submit("tenant-a", "dev", id, "contract", "env", "FUNCTIONAL_TEST", source, "a".repeat(64), work -> {
            entered.countDown();
            try {
                if (!release.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("timeout");
                assertThat(java.nio.file.Files.exists(work.resolve("functional-cancel"))).isTrue();
                StudioPrivateFiles.write(work.resolve("deployment-observation.json"), StudioJson.mapper().writeValueAsBytes(java.util.Map.of("outcome", "CANCELLED")), true);
                return "cancelled";
            } catch (Throwable failure) { callbackFailure.set(failure); return "Test callback failed"; }
        });
        try {
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            // A separate repository instance cannot mistake another controller's held OS lock for an orphan.
            assertThat(new StudioDeploymentOperations(new StudioStateStore(root.resolve("state.json"))).list("tenant-a", "dev").getFirst().status()).isEqualTo("RUNNING");
            assertThatThrownBy(() -> operations.submit("tenant-a", "dev", id, "contract", "env", "FUNCTIONAL_TEST", source, "b".repeat(64), work -> null))
                    .hasMessageContaining("ID_CONFLICT");
            assertThatThrownBy(() -> operations.cancelTest("tenant-b", "dev", id)).isInstanceOf(RuntimeException.class);
            operations.cancelTest("tenant-a", "dev", id);
        } finally { release.countDown(); }
        awaitTerminal(operations);
        assertThat(callbackFailure.get()).isNull();
        var persisted = new StudioDeploymentOperations(new StudioStateStore(root.resolve("state.json"))).list("tenant-a", "dev").getFirst();
        assertThat(persisted.status()).describedAs(persisted.message()).isEqualTo("CANCELLED"); assertThat(persisted.workloadSha256()).isEqualTo("a".repeat(64));
    }

    /** Worker-wrapper guard refusals remain FAILED even after the outer execution marker, with no HTTP dispatch. */
    @Test void workerWrapperRefusesBeforeDispatch(@TempDir Path root) throws Exception {
        var requests = new AtomicInteger();
        var endpoint = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        endpoint.createContext("/", exchange -> { requests.incrementAndGet(); exchange.sendResponseHeaders(500, -1); exchange.close(); });
        endpoint.start();
        try {
            var target = new com.unfurl.deployment.policy.DeploymentTarget("test-target", "dev", null, null,
                    java.util.Map.of("executionWorker", "worker"), java.util.List.of());
            var local = new com.unfurl.deployment.spi.DeploymentAdapter() {
                /** Descriptor permits apply only, allowing an unsupported action to exercise the wrapper guard. */
                public Descriptor descriptor() { return new Descriptor("test-target", "1", java.util.Set.of(Action.APPLY), java.util.Set.of(), java.util.List.of()); }
                /** No availability call should be needed for this direct guard regression. */
                public Availability availability(com.unfurl.deployment.policy.DeploymentTarget target) { return new Availability(true, "test"); }
                /** The selected worker must never fall back to local target execution. */
                public Result execute(Command command) { throw new AssertionError("Local execution forbidden"); }
            };
            var profile = new com.unfurl.fabric.deploy.StudioDeploymentWorkers.Profile("worker",
                    java.net.URI.create("http://127.0.0.1:" + endpoint.getAddress().getPort()), root.resolve("token"), true, java.util.Set.of("test-target"));
            var wrapper = new com.unfurl.fabric.deploy.StudioDeploymentWorkers(root, java.util.List.of(profile)).select(local, "tenant-a", "dev", target);
            var operations = new StudioDeploymentOperations(new StudioStateStore(root.resolve("state.json")));
            for (var action : java.util.List.of(com.unfurl.deployment.spi.DeploymentAdapter.Action.STOP, com.unfurl.deployment.spi.DeploymentAdapter.Action.APPLY)) {
                String id = UUID.randomUUID().toString();
                operations.submit("tenant-a", "dev", id, "contract", "env", work -> {
                    try {
                        Path wrong = java.nio.file.Files.createDirectory(work.resolve("wrong"));
                        var result = com.unfurl.fabric.deploy.StudioDeploymentApply.execute(wrapper, id, action, wrong, target);
                        return result instanceof com.unfurl.deploy.spi.ApplyResult.Failed refused ? refused.detail() : null;
                    } catch (Exception failed) { throw new RuntimeException(failed); }
                });
                awaitTerminal(operations);
                var operation = operations.list("tenant-a", "dev").getFirst();
                assertThat(operation.status()).isEqualTo("FAILED");
                assertThat(operation.observations()).containsEntry("refusalCode", action == com.unfurl.deployment.spi.DeploymentAdapter.Action.STOP
                        ? "WORKER_ACTION_UNSUPPORTED" : "WORKER_WORKSPACE_MISMATCH");
            }
            assertThat(requests.get()).isZero();
        } finally { endpoint.stop(0); }
    }

    /** Waits for a terminal journal transition with a bounded test deadline. */
    private static void awaitTerminal(StudioDeploymentOperations operations) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            String status = operations.list("tenant-a", "dev").getFirst().status();
            if (!status.equals("RUNNING") && !status.equals("QUEUED")) return;
            Thread.sleep(10);
        }
        fail("deployment operation did not complete");
    }
}
