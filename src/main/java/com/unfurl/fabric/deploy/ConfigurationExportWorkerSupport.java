package com.unfurl.fabric.deploy;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.unfurl.deployment.spi.ConfigurationExportReader;
import com.unfurl.deployment.spi.DeploymentAdapter;
import com.unfurl.deployment.spi.DeploymentWorker;
import com.unfurl.deployment.spi.FunctionalTestRunner;
import com.unfurl.fabric.studio.StudioJson;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Facade on the execution worker for the D-CX operation (LLD-deployment-lifecycle, <em>Exporting authored
 * configuration</em>): binds the {@link ConfigurationExportReader} port to the platform's service mapping, the source
 * provenance D-FT checks ({@link DeployedSource}) and the workload observation that detects drift. It reads; it never
 * changes the deployment.
 *
 * <p>The reply carries the bodies; the {@link DeploymentAdapter.Result} the worker keeps names, per component, only the
 * answer's code and, for a {@code 200}, the body's SHA-256 and size.</p>
 */
public final class ConfigurationExportWorkerSupport {
    /** The workload's file in the operation's plan: the canonical {@link ConfigurationExportReader.Request}. */
    public static final String REQUEST_FILE = "configuration-export-request.json";
    private static final int MAX_REQUEST = 65536;

    private final Path root;
    private final Path credentials;
    private final FunctionalTestRunner.Observer observer;
    private final ObjectMapper strict = StudioJson.mapper().copy().enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    /**
     * @param root        the worker's workspace root
     * @param credentials the worker's credential root; export principals live beside D-FT's test principals
     * @param observer    the workload observation port
     */
    public ConfigurationExportWorkerSupport(Path root, Path credentials, FunctionalTestRunner.Observer observer) {
        this.root = Objects.requireNonNull(root, "root");
        this.credentials = Objects.requireNonNull(credentials, "credentials");
        this.observer = Objects.requireNonNull(observer, "observer");
    }

    /**
     * Value Object: the worker's reply, on the wire.
     *
     * @param result  the operation's result, as the worker keeps it
     * @param answers one answer per requested component, in request order; empty when the operation was refused
     */
    public record Reply(DeploymentAdapter.Result result, List<WireAnswer> answers) {
        /** Defensive copy. */
        public Reply {
            Objects.requireNonNull(result, "result");
            answers = List.copyOf(answers);
        }

        /** The answers as the port's values, each re-checked by {@link ConfigurationExportReader.Answer}'s invariants. */
        public List<ConfigurationExportReader.Answer> decoded() {
            return answers.stream().map(WireAnswer::decoded).toList();
        }
    }

    /**
     * Value Object: one {@link ConfigurationExportReader.Answer} on the wire, with its body in base64.
     *
     * @param claimUri     the component's claim URI
     * @param claimVersion the component's claim version
     * @param status       what the read came to
     * @param httpStatus   the response status, or 0
     * @param bodyBase64   the body of a {@code 200}, else {@code null}
     */
    public record WireAnswer(String claimUri, String claimVersion, ConfigurationExportReader.Status status, int httpStatus,
                             String bodyBase64) {
        /** Encodes an answer. */
        static WireAnswer of(ConfigurationExportReader.Answer answer) {
            byte[] body = answer.body();
            return new WireAnswer(answer.claimUri(), answer.claimVersion(), answer.status(), answer.httpStatus(),
                    body == null ? null : Base64.getEncoder().encodeToString(body));
        }

        /** Decodes, re-checking the answer's invariants and bounds. */
        ConfigurationExportReader.Answer decoded() {
            return new ConfigurationExportReader.Answer(claimUri, claimVersion, status, httpStatus,
                    bodyBase64 == null ? null : Base64.getDecoder().decode(bodyBase64));
        }

        /** Never discloses the body. */
        @Override
        public String toString() {
            return decoded().toString();
        }
    }

    /**
     * Template Method: verifies the source and the pinned request, checks every component's service and credential, observes
     * the workload, reads, and observes again. A refusal or drift returns a failed result and no answers.
     *
     * @param invocation the operation's {@code CONFIGURATION_EXPORT} invocation
     * @param plan       its plan folder: the source's retained plan and {@value #REQUEST_FILE}
     * @param journal    its controller journal
     */
    public Reply execute(DeploymentWorker.Invocation invocation, Path plan, JsonNode journal) throws Exception {
        DeployedSource source = DeployedSource.verify(root, invocation, plan, journal, REQUEST_FILE, MAX_REQUEST);
        ConfigurationExportReader.Request request = strict.readValue(source.workload(), ConfigurationExportReader.Request.class);
        if (request.components().stream().anyMatch(component -> !source.services().contains(component.service()))) {
            throw new SecurityException("Export service must name a service in the retained deployment");
        }
        var endpoints = WorkerServiceEndpoints.forScope(invocation.scope());
        var reader = new HttpConfigurationExportReader(invocation.scope().tenant(), endpoints, credentials.resolve("test-principals"),
                source.identity());
        reader.validate(request);
        String observed = observer.fingerprint(invocation.scope(), invocation.target(), plan);
        if (!observed.equals(source.baselineFingerprint())) {
            return refused("DRIFT", "Deployment drifted from its successful APPLY baseline; nothing was read");
        }
        List<ConfigurationExportReader.Answer> answers = reader.read(request, () -> false);
        boolean unchanged;
        try {
            unchanged = observed.equals(observer.fingerprint(invocation.scope(), invocation.target(), plan));
        } catch (Exception unavailable) {
            unchanged = false;
        }
        if (!unchanged) return refused("DRIFT", "Deployment changed during the configuration export; its answers were discarded");
        Map<String, String> evidence = new LinkedHashMap<>();
        evidence.put("reader", ConfigurationExportReader.VERSION);
        evidence.put("identity", source.identity() ? "signed identity enforced; bound export principal"
                : "absent from signed composition; trusted-network export");
        for (int index = 0; index < answers.size(); index++) {
            evidence.put("component." + (index + 1), describe(answers.get(index)));
        }
        evidence.put("observedFingerprint", observed);
        evidence.put("endpointBindingsSha256", DeploymentWorkspace.hash(StudioJson.mapper().writeValueAsBytes(endpoints)));
        evidence.put("outcome", "READ");
        List<WireAnswer> wire = new ArrayList<>();
        answers.forEach(answer -> wire.add(WireAnswer.of(answer)));
        return new Reply(new DeploymentAdapter.Result(true, "Configuration export read; Fabric validates the answers", evidence), wire);
    }

    /** What the worker keeps of one answer: the component, its code and, for a {@code 200}, the body's SHA-256 and size. */
    private static String describe(ConfigurationExportReader.Answer answer) {
        String claim = answer.claimUri() + "@" + answer.claimVersion() + ": " + answer.status();
        return switch (answer.status()) {
            case OK -> claim + "; sha256 " + DeploymentWorkspace.hash(answer.body()) + "; " + answer.body().length + " bytes";
            case UNAUTHORIZED, HTTP_STATUS -> claim + "; HTTP " + answer.httpStatus();
            default -> claim;
        };
    }

    /** A refusal with no answers and no target data. */
    private static Reply refused(String outcome, String message) {
        return new Reply(new DeploymentAdapter.Result(false, message, Map.of("outcome", outcome)), List.of());
    }
}
