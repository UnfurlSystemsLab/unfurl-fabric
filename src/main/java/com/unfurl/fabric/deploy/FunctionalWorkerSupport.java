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
        String sourceId = UUID.fromString(journal.path("sourceDeploymentId").asText()).toString();
        Path source = DeploymentWorkspace.operation(root, invocation.scope().tenant(), invocation.scope().name(), sourceId);
        DeploymentWorkspace.confined(root, source);
        var sourceJournal = json.readTree(Files.readAllBytes(source.resolveSibling(sourceId + ".json")));
        var retained = json.readTree(Files.readAllBytes(source.resolve("deployment-package.json")));
        if (!sourceJournal.path("status").asText().equals("SUCCEEDED") || !sourceJournal.path("action").asText("APPLY").equals("APPLY")
                || !sourceJournal.path("tenant").asText().equals(invocation.scope().tenant())
                || !sourceJournal.path("environment").asText().equals(invocation.scope().name())
                || !sourceJournal.path("contractHash").equals(journal.path("contractHash"))
                || !sourceJournal.path("environmentHash").equals(journal.path("environmentHash"))
                || !json.treeToValue(retained.path("target"), com.unfurl.deployment.policy.DeploymentTarget.class).equals(invocation.target())
                || !retained.path("digest").asText().equals(DeploymentWorkspace.digest(source.resolve("out"))))
            throw new SecurityException("Functional source provenance refused");
        try (var journals = Files.list(source.getParent())) {
            var latest = journals.filter(file -> file.getFileName().toString().matches("[0-9a-f-]{36}\\.json"))
                    .map(file -> { try { return json.readTree(Files.readAllBytes(file)); } catch (java.io.IOException invalid) { throw new IllegalArgumentException("Deployment journal unavailable"); } })
                    .filter(item -> item.path("action").asText("APPLY").equals("APPLY") && item.path("status").asText().equals("SUCCEEDED"))
                    .max(Comparator.comparing(item -> java.time.Instant.parse(item.path("updatedAt").asText())));
            if (latest.isEmpty() || !latest.get().path("id").asText().equals(sourceId)) throw new SecurityException("Functional source is superseded");
        }
        byte[] workload = Files.readAllBytes(plan.resolve("functional-suite.json"));
        if (workload.length > 65536 || !DeploymentWorkspace.hash(workload).equals(journal.path("workloadSha256").asText()))
            throw new SecurityException("Functional workload pin refused");
        var suite = json.copy().enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .readValue(workload, FunctionalTestRunner.Suite.class);
        Set<String> services = new HashSet<>();
        var yaml = new ObjectMapper(new com.fasterxml.jackson.dataformat.yaml.YAMLFactory());
        if (invocation.target().kind().equals("local-compose")) yaml.readTree(Files.readAllBytes(plan.resolve("docker-compose.yaml"))).path("services").fieldNames().forEachRemaining(services::add);
        else if (invocation.target().kind().equals("k8s")) {
            try (var entries = yaml.readerFor(JsonNode.class).readValues(Files.readAllBytes(plan.resolve("manifests/unfurl-manifests.yaml")))) {
                while (entries.hasNext()) { JsonNode item = (JsonNode) entries.next(); if (item != null && item.path("kind").asText().equals("Service")) services.add(item.at("/metadata/name").asText()); }
            }
        }
        if (suite.cases().stream().anyMatch(test -> !services.contains(test.service()))) throw new SecurityException("Test alias must name a service in the retained deployment");
        var baseline = json.readTree(Files.readAllBytes(source.resolve("worker-observed.json")));
        if (!baseline.path("identity").isBoolean()) throw new SecurityException("Signed identity baseline unavailable");
        boolean identity = baseline.path("identity").asBoolean();
        var endpoints = endpoints(invocation.scope());
        var runner = new HttpFunctionalTestRunner(endpoints, credentials.resolve("test-principals"), identity);
        runner.validate(suite);
        String observed = observer.fingerprint(invocation.scope(), invocation.target(), plan);
        if (!observed.equals(baseline.path("fingerprint").asText())) return refused("Deployment drifted from its successful APPLY baseline");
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
        String setting = System.getProperty("unfurl.worker.functional.endpoints", System.getenv().getOrDefault("UNFURL_WORKER_FUNCTIONAL_ENDPOINTS", "{}"));
        if (setting.length() > 65536) throw new IllegalArgumentException("Test binding configuration exceeds limit");
        JsonNode node = json.readTree(setting.isBlank() ? "{}" : setting).path(scope.tenant()).path(scope.name());
        Map<String, HttpFunctionalTestRunner.Endpoint> values = new TreeMap<>();
        if (node.isMissingNode()) return values;
        if (!node.isObject() || node.size() > 64) throw new IllegalArgumentException("Invalid test service bindings");
        var fields = node.fields();
        while (fields.hasNext()) { var field = fields.next(); values.put(field.getKey(), json.treeToValue(field.getValue(), HttpFunctionalTestRunner.Endpoint.class)); }
        return values;
    }

    /** Refusal reports no fabricated assertion pass and no raw target data. */
    private static DeploymentAdapter.Result refused(String message) {
        return new DeploymentAdapter.Result(false, message, Map.of("outcome", "REFUSED"));
    }
}
