package com.unfurl.fabric.deploy;

import com.unfurl.deployment.spi.ConfigurationExportReader;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BooleanSupplier;

/**
 * HTTP Adapter for the D-CX port (LLD-deployment-lifecycle, <em>Exporting authored configuration</em>): reads each
 * component's export route on the execution worker, through the platform-bound origins D-FT uses. One {@code GET} per
 * component, without a body, redirects or retries, carrying the deployment's tenant ({@code X-Unfurl-Tenant}); with
 * identity in the signed contract it carries the bound bearer token, without identity it is unauthenticated on the trusted
 * network. Bodies are bounded while streaming and returned as bytes, never parsed, logged or kept.
 */
public final class HttpConfigurationExportReader implements ConfigurationExportReader {
    /** The header a deployment call names its tenant in. */
    static final String TENANT_HEADER = "X-Unfurl-Tenant";

    private final String tenant;
    private final Map<String, HttpFunctionalTestRunner.Endpoint> endpoints;
    private final Path credentials;
    private final boolean identity;
    private final Duration componentTimeout;
    private final Duration totalTimeout;
    private final long responseLimit;
    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5))
            .followRedirects(HttpClient.Redirect.NEVER).version(HttpClient.Version.HTTP_1_1).build();

    /**
     * Factory: receives only platform-authorized bindings and the identity presence the signed contract decided.
     *
     * @param tenant      the deployment's tenant
     * @param endpoints   the platform's aliases for this tenant and environment
     * @param credentials the worker-private folder bearer-token files are confined to
     * @param identity    whether the signed composition carries identity
     */
    public HttpConfigurationExportReader(String tenant, Map<String, HttpFunctionalTestRunner.Endpoint> endpoints, Path credentials,
                                         boolean identity) {
        this(tenant, endpoints, credentials, identity, Duration.ofSeconds(COMPONENT_TIMEOUT_SECONDS), Duration.ofSeconds(TOTAL_TIMEOUT_SECONDS),
                MAX_RESPONSE_BYTES);
    }

    /**
     * Factory for the seed status read after {@code APPLY} (LLD-deployment-lifecycle, D-CX <em>Seed status after APPLY</em>):
     * the same mapping, identity rule, timeouts and refusals, with each body held to DCP's
     * {@link com.unfurl.dcp.authoredconfig.SeedStatus#MAX_BYTES}.
     */
    public static HttpConfigurationExportReader seedStatus(String tenant, Map<String, HttpFunctionalTestRunner.Endpoint> endpoints,
                                                           Path credentials, boolean identity) {
        return new HttpConfigurationExportReader(tenant, endpoints, credentials, identity, Duration.ofSeconds(COMPONENT_TIMEOUT_SECONDS),
                Duration.ofSeconds(TOTAL_TIMEOUT_SECONDS), com.unfurl.dcp.authoredconfig.SeedStatus.MAX_BYTES);
    }

    /** Injection constructor: tests shorten the per-component and overall bounds; production uses the port's. */
    HttpConfigurationExportReader(String tenant, Map<String, HttpFunctionalTestRunner.Endpoint> endpoints, Path credentials,
                                  boolean identity, Duration componentTimeout, Duration totalTimeout) {
        this(tenant, endpoints, credentials, identity, componentTimeout, totalTimeout, MAX_RESPONSE_BYTES);
    }

    /**
     * Injection constructor with the per-response body bound.
     *
     * @param responseLimit the most bytes one body may have, at most {@link #MAX_RESPONSE_BYTES}; a longer body is
     *                      {@link Status#TOO_LARGE}
     */
    HttpConfigurationExportReader(String tenant, Map<String, HttpFunctionalTestRunner.Endpoint> endpoints, Path credentials,
                                  boolean identity, Duration componentTimeout, Duration totalTimeout, long responseLimit) {
        if (responseLimit < 1 || responseLimit > MAX_RESPONSE_BYTES) throw new IllegalArgumentException("Invalid response bound");
        if (!HttpFunctionalTestRunner.retryPolicyAvailable()) {
            throw new IllegalArgumentException("Configuration export requires connection retries disabled at JVM startup");
        }
        if (tenant == null || tenant.isBlank()) throw new IllegalArgumentException("Configuration export requires a tenant");
        this.tenant = tenant;
        this.endpoints = Map.copyOf(endpoints);
        this.credentials = credentials;
        this.identity = identity;
        this.componentTimeout = componentTimeout;
        this.totalTimeout = totalTimeout;
        this.responseLimit = responseLimit;
    }

    /**
     * Checks every component before the first request: with identity, a mapped service must name a bearer token that can be
     * read; without identity no token is read or sent. An unmapped service is not a refusal here: it answers
     * {@link Status#UNMAPPED}, which Fabric names.
     *
     * @throws IllegalArgumentException when identity is in the contract and a mapped service has no usable token
     */
    public void validate(Request request) throws Exception {
        for (Component component : request.components()) {
            HttpFunctionalTestRunner.Endpoint endpoint = endpoints.get(component.service());
            if (endpoint == null) continue;
            if (!identity) continue;
            if (endpoint.bearerTokenFile() == null) throw new IllegalArgumentException("Signed identity requires an authorized export principal");
            WorkerServiceEndpoints.bearerToken(credentials, endpoint);
        }
    }

    /**
     * Template Method: each component is read once, in order, within its own bound and the overall bound; cancellation
     * is checked before each, and the bodies' total is held to {@link #MAX_TOTAL_BYTES}.
     */
    @Override
    public List<Answer> read(Request request, BooleanSupplier cancelled) throws Exception {
        validate(request);
        long deadline = System.nanoTime() + totalTimeout.toNanos();
        long total = 0;
        List<Answer> answers = new ArrayList<>();
        for (Component component : request.components()) {
            long remaining = deadline - System.nanoTime();
            if (cancelled.getAsBoolean() || Thread.currentThread().isInterrupted() || remaining <= 0) {
                answers.add(Answer.without(component, Status.TIMEOUT));
                continue;
            }
            if (total >= MAX_TOTAL_BYTES) {
                answers.add(Answer.without(component, Status.TOO_LARGE));
                continue;
            }
            Answer answer = readOne(component, Math.min(componentTimeout.toNanos(), remaining), Math.min(responseLimit, MAX_TOTAL_BYTES - total));
            if (answer.status() == Status.OK) total += answer.body().length;
            answers.add(answer);
        }
        return answers;
    }

    /** One bounded {@code GET}; every failure becomes the answer's code, never an exception carrying response data. */
    private Answer readOne(Component component, long timeoutNanos, long limit) throws Exception {
        HttpFunctionalTestRunner.Endpoint endpoint = endpoints.get(component.service());
        if (endpoint == null) return Answer.without(component, Status.UNMAPPED);
        Duration timeout = Duration.ofNanos(timeoutNanos);
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(endpoint.origin() + component.path()))
                .timeout(timeout).header("Accept", "application/json").header(TENANT_HEADER, tenant).GET();
        // The signed contract alone decides: with identity the bound token is sent; without it nothing is, even when the
        // platform maps a token for functional tests.
        if (identity) request.header("Authorization", "Bearer " + WorkerServiceEndpoints.bearerToken(credentials, endpoint));
        var future = client.sendAsync(request.build(), info -> new BoundedResponseBody(limit));
        try {
            HttpResponse<byte[]> response = future.get(timeoutNanos, TimeUnit.NANOSECONDS);
            return response.statusCode() == 200 ? Answer.ok(component, response.body()) : Answer.status(component, response.statusCode());
        } catch (TimeoutException late) {
            return Answer.without(component, Status.TIMEOUT);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return Answer.without(component, Status.TIMEOUT);
        } catch (ExecutionException failed) {
            Throwable cause = failed.getCause();
            if (cause instanceof BoundedResponseBody.LimitExceeded
                    || cause != null && cause.getCause() instanceof BoundedResponseBody.LimitExceeded) {
                return Answer.without(component, Status.TOO_LARGE);
            }
            if (cause instanceof HttpTimeoutException) return Answer.without(component, Status.TIMEOUT);
            return Answer.without(component, Status.UNREACHABLE);
        } finally {
            if (!future.isDone()) future.cancel(true);
        }
    }
}
