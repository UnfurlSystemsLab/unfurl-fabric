package com.unfurl.fabric.deploy;

import com.fasterxml.jackson.databind.*;
import com.unfurl.deployment.spi.*;
import com.unfurl.fabric.studio.*;
import java.nio.file.*;
import java.util.*;

/** Facade: binds the functional-test port to authorized worker routing, retained provenance and actual deployment observations. */
public final class FunctionalWorkerSupport {
    private final Path root, credentials;
    private final FunctionalTestRunner.Observer observer;
    private final ObjectMapper json = StudioJson.mapper().copy().configure(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, true)
            .configure(MapperFeature.SORT_PROPERTIES_ALPHABETICALLY, true);

    /** Production composition uses concrete infrastructure observation behind the neutral Observer port. */
    public FunctionalWorkerSupport(Path root, Path credentials) { this(root, credentials, new FunctionalTargetObserver()); }
    /** Injection constructor keeps provenance and routing real while allowing isolated observer conformance tests. */
    public FunctionalWorkerSupport(Path root, Path credentials, FunctionalTestRunner.Observer observer) {
        this.root = root; this.credentials = credentials; this.observer = observer;
    }

    /** Discovery exposes authorized aliases only; absence of explicit platform bindings means unavailable, never unrestricted HTTP. */
    public FunctionalTestRunner.Capabilities capabilities(DeploymentWorker.Environment scope) {
        try {
            if (!HttpFunctionalTestRunner.retryPolicyAvailable()) return new FunctionalTestRunner.Capabilities(false,
                    "Worker JVM must disable automatic HTTP connection retries before functional testing", "http-functional/1", List.of());
            var services = endpoints(scope).keySet().stream().sorted().toList();
            return new FunctionalTestRunner.Capabilities(!services.isEmpty(), services.isEmpty()
                    ? "No functional-test service bindings are installed for this environment" : "Bounded HTTP/API assertions available", "http-functional/1", services);
        } catch (Exception invalid) { return new FunctionalTestRunner.Capabilities(false, "Functional-test platform configuration is invalid", "http-functional/1", List.of()); }
    }

    /** Captures the successful APPLY's actual workload/image baseline; an unavailable baseline is explicit and does not undo deployment. */
    public String baseline(DeploymentWorker.Invocation invocation, Path plan) throws Exception {
        JsonNode context = json.readTree(Files.readAllBytes(plan.resolve("functional-context.json")));
        if (!context.path("identity").isBoolean()) throw new IllegalArgumentException("Signed test context unavailable");
        String fingerprint = observer.fingerprint(invocation.scope(), invocation.target(), plan);
        StudioPrivateFiles.write(plan.getParent().resolve("worker-observed.json"), json.writeValueAsBytes(Map.of(
                "fingerprint", fingerprint, "identity", context.path("identity").asBoolean())), false);
        return fingerprint;
    }

    /** Executes once only after verifying the source's controller journal, package pin, destination baseline and exact workload digest. */
    public DeploymentAdapter.Result execute(DeploymentWorker.Invocation invocation, Path plan, JsonNode journal) throws Exception {
        return execute(invocation, plan, journal, false);
    }

    /** Preflight validates every input and credential before the destination effect stamp; no request can be sent on this path. */
    public void validate(DeploymentWorker.Invocation invocation, Path plan, JsonNode journal) throws Exception {
        if (!execute(invocation, plan, journal, true).successful()) throw new IllegalArgumentException("Functional preflight refused");
    }

    /** Template Method shares provenance checks while reserving application requests for the explicitly effectful path. */
    private DeploymentAdapter.Result execute(DeploymentWorker.Invocation invocation, Path plan, JsonNode journal, boolean preflightOnly) throws Exception {
        DeployedSource source = DeployedSource.verify(root, invocation, plan, journal, "functional-suite.json", 65536);
        var suite = json.copy().enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .readValue(source.workload(), FunctionalTestRunner.Suite.class);
        if (suite.cases().stream().anyMatch(test -> !source.services().contains(test.service()))) throw new SecurityException("Test alias must name a service in the retained deployment");
        boolean identity = source.identity();
        var endpoints = endpoints(invocation.scope());
        var runner = new HttpFunctionalTestRunner(endpoints, credentials.resolve("test-principals"), identity);
        runner.validate(suite);
        String observed = observer.fingerprint(invocation.scope(), invocation.target(), plan);
        if (!observed.equals(source.baselineFingerprint())) return refused("Deployment drifted from its successful APPLY baseline");
        if (preflightOnly) return new DeploymentAdapter.Result(true, "Functional preflight passed; no requests sent", Map.of());
        Path cancelled = plan.getParent().resolve("functional-cancel");
        var result = runner.execute(suite, () -> Files.exists(cancelled));
        var evidence = new LinkedHashMap<>(result.resources()); evidence.put("suiteSha256", journal.path("workloadSha256").asText());
        evidence.put("observedFingerprint", observed);
        evidence.put("endpointBindingsSha256", DeploymentWorkspace.hash(json.writeValueAsBytes(endpoints)));
        boolean valid;
        try { valid = observed.equals(observer.fingerprint(invocation.scope(), invocation.target(), plan)); }
        catch (Exception unavailable) { valid = false; }
        if (!valid) { evidence.put("outcome", "INVALIDATED"); return new DeploymentAdapter.Result(false, "Deployment changed during functional testing", evidence); }
        if (Files.exists(cancelled)) evidence.put("outcome", "CANCELLED");
        return new DeploymentAdapter.Result(result.successful() && !evidence.get("outcome").equals("CANCELLED"), result.message(), evidence);
    }

    /** Repository Adapter: configuration is operator-owned and scoped independently from controller and suite input. */
    private Map<String, HttpFunctionalTestRunner.Endpoint> endpoints(DeploymentWorker.Environment scope) throws Exception {
        return WorkerServiceEndpoints.forScope(scope);
    }

    /** Refusal reports no fabricated assertion pass and no raw target data. */
    private static DeploymentAdapter.Result refused(String message) {
        return new DeploymentAdapter.Result(false, message, Map.of("outcome", "REFUSED"));
    }
}
