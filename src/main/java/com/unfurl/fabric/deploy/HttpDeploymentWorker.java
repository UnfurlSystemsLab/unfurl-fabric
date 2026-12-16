package com.unfurl.fabric.deploy;

import com.unfurl.deployment.spi.*;
import com.unfurl.deployment.policy.DeploymentTarget;
import com.unfurl.fabric.studio.StudioJson;
import java.net.*;
import java.net.http.*;
import java.nio.file.Path;
import java.time.Duration;

/** HTTP Adapter: platform-configured worker dispatch; redirects are refused so credentials cannot follow another endpoint. */
public final class HttpDeploymentWorker implements DeploymentWorker {
    /** Probe DTO: contains references/settings only, never a resolved secret. */
    public record Probe(Environment scope, DeploymentTarget target) {}
    /** The largest configuration-export reply read: the reader's 64 MiB of bodies in base64, and the answers' framing. */
    public static final int MAX_EXPORT_REPLY = 96 * 1024 * 1024;
    private final URI endpoint;
    private final Path tokenFile;
    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5))
            .followRedirects(HttpClient.Redirect.NEVER).build();

    /** Requires a platform endpoint and private credential file; plaintext transport needs explicit trusted-network configuration. */
    public HttpDeploymentWorker(URI endpoint, Path tokenFile, boolean trustedNetwork) {
        if (endpoint.getHost() == null || endpoint.getUserInfo() != null || endpoint.getQuery() != null || endpoint.getFragment() != null
                || !("https".equals(endpoint.getScheme()) || trustedNetwork && "http".equals(endpoint.getScheme())))
            throw new IllegalArgumentException("Worker endpoint requires HTTPS or an explicitly trusted network");
        this.endpoint = URI.create(endpoint.toString().replaceAll("/+$", "") + "/"); this.tokenFile = tokenFile;
    }
    /** Observes authenticated worker transport readiness without requiring a particular target to be reachable. */
    public DeploymentAdapter.Availability health() throws Exception {
        return post("v1/health", java.util.Map.of(), DeploymentAdapter.Availability.class, Duration.ofSeconds(10));
    }
    /** Queries destination prerequisites; network/authentication failure is visible unavailable state, never local fallback. */
    public DeploymentAdapter.Availability availability(Environment scope, DeploymentTarget target) {
        try { return post("v1/availability", new Probe(scope, target), DeploymentAdapter.Availability.class, Duration.ofSeconds(20)); }
        catch (Exception unavailable) { return new DeploymentAdapter.Availability(false, "Selected execution worker is unavailable or refused authorization"); }
    }
    /** Queries worker-owned test bindings without exposing credentials or permitting browser-selected URLs. */
    public FunctionalTestRunner.Capabilities functionalCapabilities(Environment scope, DeploymentTarget target) {
        try { return post("v1/functional-capabilities", new Probe(scope, target), FunctionalTestRunner.Capabilities.class, Duration.ofSeconds(15)); }
        catch (Exception unavailable) { return new FunctionalTestRunner.Capabilities(false, "Functional test worker unavailable or unauthorized", "http-functional/1", java.util.List.of()); }
    }
    /** Executes exactly one pinned invocation; timeout/HTTP failure propagates as an uncertain outcome to the journal. */
    public DeploymentAdapter.Result execute(Invocation invocation) throws Exception {
        return post("v1/apply", invocation, DeploymentAdapter.Result.class, Duration.ofSeconds(660));
    }
    /**
     * Runs one pinned {@code CONFIGURATION_EXPORT} invocation (D-CX) on its own route, whose reply carries the components'
     * bodies: read up to {@value #MAX_EXPORT_REPLY} bytes, within the reader's overall bound and a margin.
     */
    public ConfigurationExportWorkerSupport.Reply exportConfiguration(Invocation invocation) throws Exception {
        if (invocation.action() != DeploymentAdapter.Action.CONFIGURATION_EXPORT) throw new IllegalArgumentException("Configuration export invocation required");
        return post("v1/configuration-export", invocation, ConfigurationExportWorkerSupport.Reply.class,
                Duration.ofSeconds(ConfigurationExportReader.TOTAL_TIMEOUT_SECONDS + 30), MAX_EXPORT_REPLY);
    }
    /** Performs bounded authenticated JSON exchange without returning raw HTTP response bodies as errors. */
    private <T> T post(String route, Object body, Class<T> type, Duration timeout) throws Exception {
        return post(route, body, type, timeout, 65536);
    }
    /** As {@link #post(String, Object, Class, Duration)}, reading at most {@code limit} bytes of reply. */
    private <T> T post(String route, Object body, Class<T> type, Duration timeout, int limit) throws Exception {
        var request = HttpRequest.newBuilder(endpoint.resolve(route)).timeout(timeout)
                .header("Authorization", "Bearer " + WorkerCredentials.read(tokenFile)).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofByteArray(StudioJson.mapper().writeValueAsBytes(body))).build();
        var response = client.send(request, HttpResponse.BodyHandlers.ofInputStream());
        try (var input = response.body()) {
            if (response.statusCode() != 200) throw new java.io.IOException("Worker request refused");
            byte[] bytes = input.readNBytes(limit + 1);
            if (bytes.length > limit) throw new java.io.IOException("Worker response exceeds its size limit");
            return StudioJson.mapper().readValue(bytes, type);
        }
    }
}
