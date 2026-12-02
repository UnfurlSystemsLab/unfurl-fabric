package com.unfurl.fabric.studio;

import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.*;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Function;
import com.unfurl.deployment.plan.DeploymentOperation;

/** Repository/Executor Adapter: journals retained deployment operations and serializes effects per tenant environment. */
final class StudioDeploymentOperations {
    private final Path root;
    private final Map<String, Boolean> active = new ConcurrentHashMap<>();
    private final ThreadPoolExecutor executor = new ThreadPoolExecutor(2, 2, 30, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(16), task -> { Thread thread = new Thread(task, "studio-deployment"); thread.setDaemon(true); return thread; });

    /** Uses private retained storage beside Studio state; ephemeral servers cannot perform durable deployments. */
    StudioDeploymentOperations(StudioStateStore store) {
        root = store == null ? null : store.path().toAbsolutePath().getParent().resolve("studio-deployments");
    }

    /** Returns the configured host boundary, refusing an ephemeral service before side effects. */
    private Path scope(String tenant, String environment) {
        if (root == null) throw new IllegalArgumentException("DEPLOYMENT_STORAGE_REQUIRED: durable Studio state is required");
        return root.resolve(hash(tenant)).resolve(hash(environment));
    }

    /** Hashes untrusted scope identifiers into fixed filenames without disclosing tenant names in paths. */
    private static String hash(String value) {
        try { return HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                .digest(value.getBytes(java.nio.charset.StandardCharsets.UTF_8))); }
        catch (java.security.NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }

    /** Submits once under an OS environment lock; repeated IDs must name exactly the same immutable snapshot. */
    synchronized DeploymentOperation submit(String tenant, String environment, String id, String contract, String environmentHash,
            Function<Path, String> apply) {
        return submit(tenant, environment, id, contract, environmentHash, "APPLY", null, apply);
    }

    /** Lifecycle command: action/source are pinned alongside contract and environment for idempotency and worker provenance. */
    synchronized DeploymentOperation submit(String tenant, String environment, String id, String contract, String environmentHash,
            String action, String source, Function<Path, String> apply) {
        return submit(tenant, environment, id, contract, environmentHash, action, source, null, apply);
    }

    /** Test workload pin participates in idempotency; changing accepted cases under an operation UUID is refused. */
    synchronized DeploymentOperation submit(String tenant, String environment, String id, String contract, String environmentHash,
            String action, String source, String workload, Function<Path, String> apply) {
        id = UUID.fromString(id).toString();
        Path directory = scope(tenant, environment);
        FileChannel channel = null;
        FileLock lock = null;
        try {
            StudioPrivateFiles.directory(root);
            StudioPrivateFiles.directory(directory.getParent());
            StudioPrivateFiles.directory(directory);
            Path journal = directory.resolve(id + ".json");
            if (Files.exists(journal)) {
                DeploymentOperation previous = read(journal);
                if (!previous.contractHash().equals(contract) || !previous.environmentHash().equals(environmentHash) || !previous.action().equals(action) || !Objects.equals(previous.sourceDeploymentId(), source) || !Objects.equals(previous.workloadSha256(), workload))
                    throw new IllegalArgumentException("DEPLOYMENT_ID_CONFLICT: operation ID already names another snapshot");
                return previous;
            }
            if (!Set.of("INSPECT", "VALIDATE").contains(action) && list(tenant, environment).stream().anyMatch(operation -> operation.status().equals("UNKNOWN") && !Set.of("INSPECT", "VALIDATE").contains(operation.action())) )
                throw new IllegalArgumentException("DEPLOYMENT_RECONCILIATION_REQUIRED: inspect unresolved target effects before another deployment");
            channel = FileChannel.open(directory.resolve("environment.lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
            try { lock = channel.tryLock(); } catch (java.nio.channels.OverlappingFileLockException busy) { lock = null; }
            if (lock == null) throw new IllegalArgumentException("DEPLOYMENT_BUSY: an operation already owns this environment");
            Path work = directory.resolve(id);
            Files.createDirectory(work); StudioPrivateFiles.restrict(work, true);
            DeploymentOperation accepted = new DeploymentOperation(id, tenant, environment, contract, environmentHash, "QUEUED", action + " accepted", Instant.now(), Map.of(), action, source, workload);
            write(journal, accepted);
            active.put(journal.toString(), true);
            FileChannel heldChannel = channel; FileLock heldLock = lock;
            try {
                executor.execute(() -> execute(journal, work, accepted, apply, heldChannel, heldLock));
            } catch (RejectedExecutionException full) {
                active.remove(journal.toString());
                write(journal, update(accepted, "FAILED", "Deployment capacity is full; no apply was attempted"));
                throw new IllegalArgumentException("DEPLOYMENT_CAPACITY: retry later with a new operation ID");
            }
            channel = null; lock = null;
            return accepted;
        } catch (java.io.IOException failure) { throw new IllegalStateException("Deployment operation could not be persisted"); }
        finally { close(lock, channel); }
    }

    /** Worker Template Method: journal transitions surround the actual apply; failures never expose raw exception text. */
    private void execute(Path journal, Path work, DeploymentOperation accepted, Function<Path, String> apply,
            FileChannel channel, FileLock lock) {
        try {
            write(journal, update(accepted, "RUNNING", accepted.action() + " in progress"));
            String failure = apply.apply(work);
            var completed = update(accepted, failure == null ? "SUCCEEDED" : "FAILED", failure == null
                    ? accepted.action() + " completed; see separate observations. Functional and load tests have not run" : failure);
            Map<String, String> observations = Map.of();
            Path evidence = work.resolve("deployment-observation.json");
            if (Files.isRegularFile(evidence)) observations = StudioJson.mapper().readValue(Files.readAllBytes(evidence),
                    new com.fasterxml.jackson.core.type.TypeReference<Map<String, String>>() {});
            if (accepted.action().equals("FUNCTIONAL_TEST")) {
                String outcome = observations.getOrDefault("outcome", "FAILED");
                completed = update(accepted, outcome.equals("CANCELLED") ? "CANCELLED" : failure == null ? "SUCCEEDED" : "FAILED",
                        "Functional tests " + outcome.toLowerCase(Locale.ROOT) + "; see per-case assertion results");
            }
            write(journal, new DeploymentOperation(completed.id(), completed.tenant(), completed.environment(), completed.contractHash(),
                    completed.environmentHash(), completed.status(), completed.message(), completed.updatedAt(), observations, completed.action(), completed.sourceDeploymentId(), completed.workloadSha256()));
        } catch (Exception failure) {
            try {
                boolean readOnly = Set.of("INSPECT", "VALIDATE").contains(accepted.action()) || !Files.exists(work.resolve("execution-started"));
                write(journal, update(accepted, readOnly ? "FAILED" : "UNKNOWN", readOnly
                        ? "Preparation or observation failed; no target mutations were attempted" : "Execution interrupted or failed; inspect target resources before retrying"));
            }
            catch (Exception storageFailure) { System.err.println("Deployment journal update failed"); }
        } finally { active.remove(journal.toString()); close(lock, channel); }
    }

    /** Lists durable tenant/environment operations; interrupted local work is reported unknown, never fabricated success. */
    synchronized List<DeploymentOperation> list(String tenant, String environment) {
        Path directory = scope(tenant, environment);
        if (!Files.isDirectory(directory)) return List.of();
        try (var files = Files.list(directory)) {
            return files.filter(path -> path.getFileName().toString().endsWith(".json")).map(path -> {
                DeploymentOperation operation = read(path);
                if (!active.containsKey(path.toString()) && (operation.status().equals("RUNNING") || operation.status().equals("QUEUED") || operation.status().equals("UNKNOWN") && !Set.of("INSPECT", "VALIDATE").contains(operation.action())) ) {
                    operation = reconcileUnowned(directory, path);
                }
                return operation;
            }).sorted(Comparator.comparing(DeploymentOperation::updatedAt).reversed()).toList();
        } catch (java.io.IOException failure) { throw new IllegalStateException("Deployment history could not be read"); }
    }

    /** Repository guard: rereads under execution ownership, so a stale history snapshot cannot overwrite a just-completed journal. */
    private static DeploymentOperation reconcileUnowned(Path directory, Path journal) {
        try (var channel = FileChannel.open(directory.resolve("environment.lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE)) {
            FileLock ownership;
            try { ownership = channel.tryLock(); } catch (java.nio.channels.OverlappingFileLockException busy) { ownership = null; }
            if (ownership == null) return read(journal);
            try (FileLock held = ownership) {
                var latest = read(journal);
                if (Set.of("RUNNING", "QUEUED", "UNKNOWN").contains(latest.status())) {
                    var reconciled = reconcileWorker(directory, latest);
                    if (Set.of("RUNNING", "QUEUED").contains(reconciled.status()))
                        reconciled = update(reconciled, "UNKNOWN", "No local execution owner; inspect target before retrying");
                    write(journal, reconciled);
                    return reconciled;
                }
                return latest;
            }
        } catch (java.io.IOException failure) { throw new IllegalStateException("Deployment reconciliation could not be persisted"); }
    }

    /** Reconciliation Projector: a matching durable destination result resolves transport uncertainty without repeating effects. */
    private static DeploymentOperation reconcileWorker(Path directory, DeploymentOperation operation) {
        Path work = directory.resolve(operation.id());
        try {
            var json = StudioJson.mapper();
            var dispatch = json.readTree(Files.readAllBytes(com.unfurl.fabric.deploy.DeploymentWorkspace.confined(work, work.resolve("worker-dispatch.json"))));
            var stamp = json.readTree(Files.readAllBytes(com.unfurl.fabric.deploy.DeploymentWorkspace.confined(work, work.resolve("worker-request.json"))));
            String identity = dispatch.path("fingerprint").asText();
            if (!identity.matches("[a-f0-9]{64}") || !identity.equals(stamp.path("fingerprint").asText())) return operation;
            var result = json.readValue(Files.readAllBytes(com.unfurl.fabric.deploy.DeploymentWorkspace.confined(work, work.resolve("worker-result.json"))),
                    com.unfurl.deployment.spi.DeploymentAdapter.Result.class);
            return new DeploymentOperation(operation.id(), operation.tenant(), operation.environment(), operation.contractHash(),
                    operation.environmentHash(), "CANCELLED".equals(result.resources().get("outcome")) ? "CANCELLED" : result.successful() ? "SUCCEEDED" : "FAILED",
                    "Reconciled durable worker result; see separate startup observations", Instant.now(), result.resources(), operation.action(), operation.sourceDeploymentId(), operation.workloadSha256());
        } catch (java.io.IOException absentOrInvalid) { return operation; }
    }

    /** Recovery command: an authorized operator records an explicit uncertainty acknowledgment, never a replay or undo. */
    synchronized DeploymentOperation reconcile(String tenant, String environment, String id, boolean acknowledgeEffects, String reason) {
        if (!acknowledgeEffects || reason == null || reason.isBlank() || reason.length() > 1000)
            throw new IllegalArgumentException("Explicit effects acknowledgment and a reason of 1..1000 characters are required");
        Path directory = scope(tenant, environment), journal = directory.resolve(UUID.fromString(id) + ".json");
        if (!Files.isRegularFile(journal)) throw new IllegalArgumentException("Unknown operation");
        try (var channel = FileChannel.open(directory.resolve("environment.lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE)) {
            FileLock lock;
            try { lock = channel.tryLock(); } catch (java.nio.channels.OverlappingFileLockException busy) { lock = null; }
            if (lock == null) throw new IllegalArgumentException("DEPLOYMENT_BUSY: execution still owns this environment");
            try (FileLock held = lock;
                 var workerChannel = FileChannel.open(directory.resolve("worker-environment.lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE)) {
                FileLock workerLock;
                try { workerLock = workerChannel.tryLock(); } catch (java.nio.channels.OverlappingFileLockException busy) { workerLock = null; }
                if (workerLock == null) throw new IllegalArgumentException("DEPLOYMENT_BUSY: worker execution still owns this environment");
                try (FileLock workerHeld = workerLock) {
                var latest = read(journal);
                if (!latest.status().equals("UNKNOWN")) return latest;
                var recovered = reconcileWorker(directory, latest);
                if (!recovered.status().equals("UNKNOWN")) { write(journal, recovered); return recovered; }
                // The old result remains explicitly uncertain; FAILED terminates ownership, not external resources.
                var observations = new TreeMap<>(latest.observations());
                observations.put("reconciliation", "operator-acknowledged-unknown");
                observations.put("reconciliation.reason", reason.trim());
                var resolved = new DeploymentOperation(latest.id(), latest.tenant(), latest.environment(), latest.contractHash(),
                        latest.environmentHash(), "FAILED", "Operator acknowledged uncertain effects; no replay or rollback was performed",
                        Instant.now(), observations, latest.action(), latest.sourceDeploymentId(), latest.workloadSha256());
                write(journal, resolved); return resolved;
                }
            }
        } catch (java.io.IOException failed) { throw new IllegalStateException("Reconciliation could not be persisted"); }
    }

    /** Cooperative cancellation marker is visible to the shared-workspace worker; no request or external effect is undone. */
    synchronized void cancelTest(String tenant, String environment, String id) {
        id = UUID.fromString(id).toString();
        Path folder = scope(tenant, environment);
        var operation = read(folder.resolve(id + ".json"));
        if (!operation.tenant().equals(tenant) || !operation.environment().equals(environment) || !operation.action().equals("FUNCTIONAL_TEST"))
            throw new IllegalArgumentException("Unknown functional test run");
        if (!Set.of("RUNNING", "QUEUED", "UNKNOWN").contains(operation.status())) return;
        try { StudioPrivateFiles.write(folder.resolve(id).resolve("functional-cancel"), new byte[]{1}, true); }
        catch (java.io.IOException failure) { throw new IllegalStateException("Cancellation request could not be persisted"); }
    }

    /** Retained input DTO: target realization and directory identity are separate from signed application bytes. */
    record StoredPlan(com.unfurl.deployment.policy.DeploymentTarget target, String digest) {}
    /** Source handle: immutable original apply journal plus verified retained realization. */
    record Source(DeploymentOperation operation, Path directory, StoredPlan plan) {}

    /** Persists the exact target and package digest before dispatch, without resolved secret values. */
    static void retain(Path directory, com.unfurl.deployment.policy.DeploymentTarget target) {
        try {
            StudioPrivateFiles.write(directory.getParent().resolve("deployment-package.json"), StudioJson.mapper().writeValueAsBytes(
                    new StoredPlan(target, com.unfurl.fabric.deploy.DeploymentWorkspace.digest(directory))), false);
        } catch (java.io.IOException failed) { throw new IllegalStateException("Deployment package could not be retained"); }
    }

    /** Resolves only an actual APPLY in this tenant/environment and verifies retained bytes before lifecycle actions. */
    synchronized Source source(String tenant, String environment, String id) {
        Path folder = scope(tenant, environment); id = UUID.fromString(id).toString();
        Path journal = folder.resolve(id + ".json");
        if (!Files.isRegularFile(journal, LinkOption.NOFOLLOW_LINKS)) throw new IllegalArgumentException("Unknown retained deployment");
        var operation = read(journal);
        if (!operation.tenant().equals(tenant) || !operation.environment().equals(environment) || !operation.action().equals("APPLY")
                || Set.of("QUEUED", "RUNNING").contains(operation.status())) throw new IllegalArgumentException("Lifecycle source must be a completed APPLY");
        Path work = folder.resolve(id);
        try {
            Path directory = com.unfurl.fabric.deploy.DeploymentWorkspace.confined(work, work.resolve("out"));
            var retained = StudioJson.mapper().readValue(Files.readAllBytes(com.unfurl.fabric.deploy.DeploymentWorkspace.confined(work,
                    work.resolve("deployment-package.json"))), StoredPlan.class);
            if (!retained.digest().equals(com.unfurl.fabric.deploy.DeploymentWorkspace.digest(directory))) throw new java.io.IOException("Package drift");
            return new Source(operation, directory, retained);
        } catch (java.io.IOException invalid) { throw new IllegalArgumentException("Retained deployment package is missing or changed"); }
    }

    /** Snapshot Builder: copies a verified source into the new action workspace without following symbolic links. */
    static Path copy(Source source, Path work) {
        Path target = work.resolve("out");
        try (var files = Files.walk(source.directory(), 64)) {
            for (Path input : files.limit(10001).toList()) {
                com.unfurl.fabric.deploy.DeploymentWorkspace.confined(source.directory(), input);
                Path output = target.resolve(source.directory().relativize(input));
                if (Files.isDirectory(input, LinkOption.NOFOLLOW_LINKS)) Files.createDirectories(output);
                else Files.copy(input, output);
            }
            if (!source.plan().digest().equals(com.unfurl.fabric.deploy.DeploymentWorkspace.digest(target))) throw new java.io.IOException("Snapshot drift");
            return target;
        } catch (java.io.IOException invalid) { throw new IllegalArgumentException("Retained deployment package could not be verified"); }
    }

    /** Creates a timestamped transition while preserving pinned provenance. */
    private static DeploymentOperation update(DeploymentOperation source, String status, String message) {
        return new DeploymentOperation(source.id(), source.tenant(), source.environment(), source.contractHash(), source.environmentHash(), status, message, Instant.now(), source.observations(), source.action(), source.sourceDeploymentId(), source.workloadSha256());
    }

    /** Reads a private journal without returning arbitrary stored file contents on error. */
    private static DeploymentOperation read(Path path) {
        try { return StudioJson.mapper().readValue(Files.readAllBytes(path), DeploymentOperation.class); }
        catch (java.io.IOException failure) { throw new IllegalStateException("Deployment journal is unreadable"); }
    }

    /** Persists each transition with the existing owner-only atomic file adapter. */
    private static void write(Path path, DeploymentOperation value) {
        try { StudioPrivateFiles.write(path, StudioJson.mapper().writeValueAsBytes(value), true); }
        catch (java.io.IOException failure) { throw new IllegalStateException("Deployment journal could not be saved"); }
    }

    /** Releases execution ownership even after rejection or interruption. */
    private static void close(FileLock lock, FileChannel channel) {
        try { if (lock != null) lock.release(); } catch (java.io.IOException failure) { System.err.println("Deployment lock release failed"); }
        try { if (channel != null) channel.close(); } catch (java.io.IOException failure) { System.err.println("Deployment channel close failed"); }
    }
}
