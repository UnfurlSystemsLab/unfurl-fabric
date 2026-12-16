package com.unfurl.fabric.deploy;

import com.fasterxml.jackson.databind.*;
import com.sun.net.httpserver.*;
import com.unfurl.deployment.spi.*;
import com.unfurl.deployment.policy.DeploymentTarget;
import com.unfurl.fabric.studio.*;
import java.io.*;
import java.net.*;
import java.nio.channels.*;
import java.nio.file.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.*;

/** HTTP/Repository Adapter: authenticates platform dispatch, confines shared files and journals destination effects independently. */
public final class DeploymentWorkerServer implements AutoCloseable {
    private final HttpServer server;
    private final java.util.concurrent.ExecutorService threads = new ThreadPoolExecutor(8, 8, 0, TimeUnit.SECONDS, new ArrayBlockingQueue<>(32));
    private final Semaphore slots = new Semaphore(2);
    private final Path root;
    private final Path credentialRoot;
    private final Set<String> tenants;
    private final Supplier<String> credential;
    private final DeploymentAdapters adapters;
    private final BiFunction<Path, DeploymentTarget, DeploymentTarget> delivery;
    private final FunctionalWorkerSupport functional;
    private final ConfigurationExportWorkerSupport exports;
    private final ObjectMapper json = StudioJson.mapper().copy().configure(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, true)
            .configure(MapperFeature.SORT_PROPERTIES_ALPHABETICALLY, true);

    /** Factory constructor: binds an explicitly scoped host, installed strategies and delivery policy; never loads catalog code. */
    public DeploymentWorkerServer(InetSocketAddress address, Path root, Path credentialRoot, Set<String> tenants,
            Supplier<String> credential, DeploymentAdapters adapters,
            BiFunction<Path, DeploymentTarget, DeploymentTarget> delivery) throws IOException {
        this(address, root, credentialRoot, tenants, credential, adapters, delivery, new FunctionalTargetObserver());
    }
    /** Injection constructor: test hosts may bind the neutral observer port without changing authentication or request provenance. */
    public DeploymentWorkerServer(InetSocketAddress address, Path root, Path credentialRoot, Set<String> tenants,
            Supplier<String> credential, DeploymentAdapters adapters, BiFunction<Path, DeploymentTarget, DeploymentTarget> delivery,
            FunctionalTestRunner.Observer observer) throws IOException {
        this.root = root.toAbsolutePath().normalize(); this.credentialRoot = credentialRoot.toAbsolutePath().normalize();
        this.functional = new FunctionalWorkerSupport(this.root, this.credentialRoot, observer);
        this.exports = new ConfigurationExportWorkerSupport(this.root, this.credentialRoot, observer);
        this.tenants = Set.copyOf(tenants); this.credential = credential; this.adapters = adapters; this.delivery = delivery;
        if (tenants.isEmpty()) throw new IllegalArgumentException("Worker tenant authorization is required");
        DeploymentWorkspace.confined(this.root, this.root);
        server = HttpServer.create(address, 16); server.setExecutor(threads); server.createContext("/v1/", this::handle);
    }
    /** Starts only the configured API; application workloads are never started as a side effect of worker startup. */
    public void start() { server.start(); }
    /** Exposes the bound port for platform health wiring and isolated transport tests. */
    public int port() { return server.getAddress().getPort(); }

    /** Controller: validates auth and bounds before interpreting any job, and never returns raw exceptions or request values. */
    private void handle(HttpExchange exchange) throws IOException {
        try {
            String authorization = exchange.getRequestHeaders().getFirst("Authorization");
            if (authorization == null || !MessageDigest.isEqual(authorization.getBytes(StandardCharsets.UTF_8),
                    ("Bearer " + credential.get()).getBytes(StandardCharsets.UTF_8))) {
                reply(exchange, 403, Map.of("code", "WORKER_UNAUTHORIZED")); return;
            }
            if (!exchange.getRequestMethod().equals("POST")) { reply(exchange, 405, Map.of("code", "WORKER_POST_REQUIRED")); return; }
            byte[] body = exchange.getRequestBody().readNBytes(65537);
            if (body.length > 65536) { reply(exchange, 413, Map.of("code", "WORKER_REQUEST_TOO_LARGE")); return; }
            if (exchange.getRequestURI().getPath().equals("/v1/health")) {
                reply(exchange, 200, new DeploymentAdapter.Availability(true, "Worker transport ready")); return;
            }
            if (exchange.getRequestURI().getPath().equals("/v1/availability")) {
                var probe = json.readValue(body, HttpDeploymentWorker.Probe.class);
                authorize(probe.scope()); validateCredentialPath(probe.scope(), probe.target());
                var problems = adapters.validate(probe.target());
                reply(exchange, 200, problems.isEmpty() ? adapters.require(probe.target().kind()).availability(probe.target())
                        : new DeploymentAdapter.Availability(false, String.join("; ", problems))); return;
            }
            if (exchange.getRequestURI().getPath().equals("/v1/functional-capabilities")) {
                var probe = json.readValue(body, HttpDeploymentWorker.Probe.class);
                authorize(probe.scope()); validateCredentialPath(probe.scope(), probe.target());
                reply(exchange, 200, functional.capabilities(probe.scope())); return;
            }
            // D-CX: a configuration export has its own route, because its reply carries the components' bodies.
            boolean export = exchange.getRequestURI().getPath().equals("/v1/configuration-export");
            if (!export && !exchange.getRequestURI().getPath().equals("/v1/apply")) { reply(exchange, 404, Map.of("code", "WORKER_ROUTE_UNKNOWN")); return; }
            var invocation = json.readValue(body, DeploymentWorker.Invocation.class); authorize(invocation.scope());
            if (export != (invocation.action() == DeploymentAdapter.Action.CONFIGURATION_EXPORT)) throw new IllegalArgumentException("Worker route and action differ");
            validateCredentialPath(invocation.scope(), invocation.target());
            if (!slots.tryAcquire()) { reply(exchange, 409, Map.of("code", "WORKER_CAPACITY")); return; }
            try { reply(exchange, 200, execute(invocation)); } finally { slots.release(); }
        } catch (SecurityException refused) { reply(exchange, 403, Map.of("code", "WORKER_SCOPE_REFUSED")); }
        catch (IllegalArgumentException invalid) { reply(exchange, 400, Map.of("code", "WORKER_INPUT_INVALID")); }
        catch (Exception uncertain) { reply(exchange, 409, Map.of("code", "WORKER_OUTCOME_UNKNOWN_OR_REFUSED")); }
        finally { exchange.close(); }
    }
    /** Enforces destination-side tenant authorization independently of controller claims. */
    private void authorize(DeploymentWorker.Environment scope) {
        if (scope == null || !tenants.contains(scope.tenant())) throw new SecurityException("Worker scope refused");
    }
    /** Prevents a tenant-uploaded kubeconfig from becoming an execution-host credential/exec-plugin source. */
    private void validateCredentialPath(DeploymentWorker.Environment scope, DeploymentTarget target) throws IOException {
        if ("k8s".equals(target.kind())) {
            String scopes = System.getProperty("unfurl.worker.k8s.scopes", System.getenv().getOrDefault("UNFURL_WORKER_K8S_SCOPES", "{}"));
            var allowed = json.readTree(scopes).path(scope.tenant());
            boolean authorized = false;
            if (allowed.isArray()) for (var namespace : allowed) authorized |= namespace.asText().equals(target.options().get("namespace"));
            if (!authorized) throw new SecurityException("Kubernetes namespace is not allowed for this tenant");
            String expected = DeploymentIdentity.instance(scope.tenant(), scope.name());
            if (target.options().containsKey("deploymentInstance") && !expected.equals(target.options().get("deploymentInstance")))
                throw new SecurityException("Kubernetes instance scope refused");
        }
        String kubeconfig = target.options().get("kubeconfig");
        if (kubeconfig != null) DeploymentWorkspace.confined(credentialRoot, Path.of(kubeconfig));
    }
    /**
     * Executes once under destination ownership; an incomplete prior journal never triggers automatic replay. Returns the
     * {@link DeploymentAdapter.Result}, or for {@code CONFIGURATION_EXPORT} the {@link ConfigurationExportWorkerSupport.Reply}
     * carrying the bodies, of which only the result is kept, so a repeated export is refused rather than answered from it.
     */
    private Object execute(DeploymentWorker.Invocation invocation) throws Exception {
        var scope = invocation.scope();
        Path environment = DeploymentWorkspace.environment(root, scope.tenant(), scope.name());
        Path work = DeploymentWorkspace.confined(root, DeploymentWorkspace.operation(root, scope.tenant(), scope.name(), invocation.operationId()));
        Path plan = DeploymentWorkspace.confined(root, work.resolve("out"));
        if (!Files.isDirectory(plan, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Plan unavailable");
        var adapter = adapters.require(invocation.target().kind());
        boolean sourceRead = invocation.action() == DeploymentAdapter.Action.FUNCTIONAL_TEST
                || invocation.action() == DeploymentAdapter.Action.CONFIGURATION_EXPORT;
        if ((!sourceRead && !adapter.descriptor().actions().contains(invocation.action())) || !adapters.validate(invocation.target()).isEmpty())
            throw new IllegalArgumentException("Target cannot apply");
        String fingerprint = DeploymentWorkspace.invocationIdentity(invocation);
        Path stamp = work.resolve("worker-request.json"), resultFile = work.resolve("worker-result.json");
        Path lockFile = DeploymentWorkspace.confined(root, environment.resolve("worker-environment.lock"));
        try (var channel = FileChannel.open(lockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
            FileLock lock;
            try { lock = channel.tryLock(); } catch (OverlappingFileLockException busy) { lock = null; }
            if (lock == null) throw new IOException("Worker environment busy");
            try (FileLock owned = lock) {
                if (Files.exists(stamp, LinkOption.NOFOLLOW_LINKS)) {
                    DeploymentWorkspace.confined(root, stamp); DeploymentWorkspace.confined(root, resultFile);
                    if (!json.readTree(Files.readAllBytes(stamp)).path("fingerprint").asText().equals(fingerprint))
                        throw new IllegalArgumentException("Worker operation identity conflict");
                    if (!Files.isRegularFile(resultFile, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Prior execution is uncertain");
                    if (invocation.action() == DeploymentAdapter.Action.CONFIGURATION_EXPORT) throw new IOException("Configuration export already ran; start a new operation");
                    return json.readValue(Files.readAllBytes(resultFile), DeploymentAdapter.Result.class);
                }
                if (!DeploymentWorkspace.digest(plan).equals(invocation.planSha256())) throw new IOException("Execution plan changed");
                var manifest = json.readTree(Files.readAllBytes(plan.resolve("emit-manifest.json")));
                var journal = json.readTree(Files.readAllBytes(DeploymentWorkspace.confined(root, environment.resolve(invocation.operationId() + ".json"))));
                if (!manifest.path("targetKind").asText().equals(invocation.target().kind())
                        || !manifest.path("contractId").asText().equals(journal.path("contractHash").asText())
                        || !invocation.operationId().equals(journal.path("id").asText())
                        || !scope.tenant().equals(journal.path("tenant").asText()) || !scope.name().equals(journal.path("environment").asText()))
                    throw new SecurityException("Worker provenance refused");
                if (!journal.path("action").asText("APPLY").equals(invocation.action().name())) throw new SecurityException("Worker action provenance refused");
                String secrets = invocation.target().options().get("secretsFile");
                if (secrets != null && !Files.isRegularFile(DeploymentWorkspace.confined(work, Path.of(secrets)), LinkOption.NOFOLLOW_LINKS))
                    throw new IOException("Private secret handoff unavailable");
                if (invocation.action() == DeploymentAdapter.Action.CONFIGURATION_EXPORT) {
                    StudioPrivateFiles.write(stamp, json.writeValueAsBytes(Map.of("fingerprint", fingerprint)), false);
                    ConfigurationExportWorkerSupport.Reply reply;
                    try { reply = exports.execute(invocation, plan, journal); }
                    catch (Exception refused) {
                        reply = new ConfigurationExportWorkerSupport.Reply(new DeploymentAdapter.Result(false,
                                "Configuration export preflight refused; no component was read", Map.of("outcome", "REFUSED")), List.of());
                    }
                    StudioPrivateFiles.write(resultFile, json.writeValueAsBytes(reply.result()), false);
                    return reply;
                }
                if (invocation.action() == DeploymentAdapter.Action.FUNCTIONAL_TEST) {
                    try { functional.validate(invocation, plan, journal); }
                    catch (Exception refused) {
                        var result = new DeploymentAdapter.Result(false, "Functional test preflight refused; no application requests attempted", Map.of("outcome", "REFUSED"));
                        StudioPrivateFiles.write(stamp, json.writeValueAsBytes(Map.of("fingerprint", fingerprint)), false);
                        StudioPrivateFiles.write(resultFile, json.writeValueAsBytes(result), false);
                        return result;
                    }
                    StudioPrivateFiles.write(stamp, json.writeValueAsBytes(Map.of("fingerprint", fingerprint)), false);
                    var result = functional.execute(invocation, plan, journal);
                    StudioPrivateFiles.write(resultFile, json.writeValueAsBytes(result), false);
                    return result;
                }
                DeploymentTarget requested = invocation.target();
                if ("local-compose".equals(requested.kind())) {
                    var options = new HashMap<>(requested.options());
                    options.remove("composeFile");
                    options.put("composeProject", DeploymentIdentity.composeProject(scope.tenant(), scope.name()));
                    requested = new DeploymentTarget(requested.kind(), requested.environment(), requested.region(), requested.endpoint(), options, requested.credentialRefs());
                }
                DeploymentTarget target;
                try { target = delivery.apply(plan, requested); }
                catch (RuntimeException refused) {
                    var result = new DeploymentAdapter.Result(false, "Worker preparation refused; no target apply was attempted", Map.of());
                    StudioPrivateFiles.write(stamp, json.writeValueAsBytes(Map.of("fingerprint", fingerprint)), false);
                    StudioPrivateFiles.write(resultFile, json.writeValueAsBytes(result), false);
                    return result;
                }
                StudioPrivateFiles.write(stamp, json.writeValueAsBytes(Map.of("fingerprint", fingerprint)), false);
                var result = adapter.execute(new DeploymentAdapter.Command(invocation.operationId(), invocation.action(), target, plan));
                if (result.successful() && invocation.action() == DeploymentAdapter.Action.APPLY) {
                    var evidence = new HashMap<>(result.resources());
                    try { evidence.put("test.baseline", functional.baseline(invocation, plan)); }
                    catch (Exception unavailable) { evidence.put("test.baseline", "unavailable; functional tests require a fresh observed deployment"); }
                    // The authored-configuration seed, observed once and never changing the apply's result (fabric HLD 9.3).
                    evidence.putAll(ConfigurationSeedObservations.observe(invocation, plan, credentialRoot));
                    result = new DeploymentAdapter.Result(result.successful(), result.message(), evidence);
                }
                var safe = new DeploymentAdapter.Result(result.successful(), result.successful()
                        ? "Worker " + invocation.action().name() + " completed; see separate observations" : "Worker " + invocation.action().name() + " failed; inspect resources before retrying", result.resources());
                StudioPrivateFiles.write(resultFile, json.writeValueAsBytes(safe), false);
                return safe;
            }
        }
    }
    /**
     * Writes only bounded typed values; credentials and raw tool streams never enter a response. The one body a reply
     * carries is a configuration export's components' answers (D-CX), bounded by the reader.
     */
    private void reply(HttpExchange exchange, int status, Object value) throws IOException {
        byte[] bytes = json.writeValueAsBytes(value); exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.getResponseHeaders().set("Cache-Control", "no-store"); exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
    }
    /** Stops accepting work; interrupted target execution remains journaled as uncertain rather than retried automatically. */
    public void close() { server.stop(1); threads.shutdownNow(); }
}
