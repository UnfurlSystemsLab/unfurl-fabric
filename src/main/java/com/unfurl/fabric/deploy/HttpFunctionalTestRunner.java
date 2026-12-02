package com.unfurl.fabric.deploy;

import com.fasterxml.jackson.databind.*;
import com.unfurl.deployment.spi.*;
import com.unfurl.fabric.studio.StudioJson;
import java.net.*;
import java.net.http.*;
import java.nio.*;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.Flow;
import java.util.function.BooleanSupplier;
import java.io.ByteArrayOutputStream;

/** HTTP Adapter: executes sequential response assertions against platform-bound origins; response data and credentials never become results. */
public final class HttpFunctionalTestRunner implements FunctionalTestRunner {
    /** Operator-owned binding: an exact origin and optional worker-private token, never supplied by suite authors. */
    public record Endpoint(String origin, String bearerTokenFile) {
        /** Restricts bindings to origins; redirects and URL user-info cannot redirect credentials. */
        public Endpoint {
            URI uri = URI.create(origin);
            if (!Set.of("http", "https").contains(uri.getScheme()) || uri.getHost() == null || uri.getUserInfo() != null
                    || uri.getQuery() != null || uri.getFragment() != null || !Set.of("", "/").contains(uri.getPath()))
                throw new IllegalArgumentException("Functional endpoint must be an exact HTTP(S) origin");
            origin = origin.replaceAll("/+$", "");
        }
    }

    private final Map<String, Endpoint> endpoints;
    private final Path credentials;
    private final boolean identity;
    private final ObjectMapper json = StudioJson.mapper().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5))
            .followRedirects(HttpClient.Redirect.NEVER).version(HttpClient.Version.HTTP_1_1).build();

    /** Factory: receives only independently authorized platform bindings and signed identity presence. */
    public HttpFunctionalTestRunner(Map<String, Endpoint> endpoints, Path credentials, boolean identity) {
        if (!retryPolicyAvailable()) throw new IllegalArgumentException("Functional runner requires connection retries disabled at JVM startup");
        this.endpoints = Map.copyOf(endpoints); this.credentials = credentials; this.identity = identity;
    }

    /** JDK transport guard: workers must disable implementation-level connection retries before initializing HttpClient. */
    public static boolean retryPolicyAvailable() {
        return Boolean.getBoolean("jdk.httpclient.disableRetryConnect") && !Boolean.getBoolean("jdk.httpclient.enableAllMethodRetry");
    }

    /** Validates every case before the first request; absent bindings or credentials cannot produce partial execution. */
    public void validate(Suite suite) throws Exception {
        for (Case test : suite.cases()) {
            Endpoint endpoint = endpoints.get(test.service());
            if (endpoint == null) throw new IllegalArgumentException("Test service is not authorized for this environment");
            URI request = URI.create(endpoint.origin() + test.path());
            if (!request.getScheme().equals(URI.create(endpoint.origin()).getScheme()) || request.getHost() == null
                    || request.getRawFragment() != null) throw new IllegalArgumentException("Test path is invalid");
            for (Assertion assertion : test.assertions()) if (assertion.kind().equals("JSON")) {
                if (json.readTree(assertion.expected()) == null) throw new IllegalArgumentException("Expected JSON value required");
                com.fasterxml.jackson.core.JsonPointer.compile(assertion.selector());
            }
            if (identity && !test.unauthenticated() && endpoint.bearerTokenFile() == null)
                throw new IllegalArgumentException("Signed identity requires an authorized test principal");
            if (!test.unauthenticated() && endpoint.bearerTokenFile() != null) token(endpoint);
        }
    }

    /** Template Method: each request is attempted once, cancellation is cooperative, and all results remain bounded typed summaries. */
    public DeploymentAdapter.Result execute(Suite suite, BooleanSupplier cancelled) throws Exception {
        validate(suite); Map<String, String> results = new LinkedHashMap<>();
        results.put("runner", "http-functional/1");
        results.put("identity", identity ? "signed identity enforced; bound test principal" : "absent from signed composition; trusted-network testing");
        long started = System.nanoTime(); boolean passed = true;
        for (Case test : suite.cases()) {
            if (cancelled.getAsBoolean() || Thread.currentThread().isInterrupted()) {
                results.put("case." + test.name(), "SKIPPED: cancellation requested"); results.put("outcome", "CANCELLED"); passed = false; continue;
            }
            long caseStarted = System.nanoTime();
            try {
                Endpoint endpoint = endpoints.get(test.service());
                var request = HttpRequest.newBuilder(URI.create(endpoint.origin() + test.path()))
                        .timeout(Duration.ofSeconds(test.timeoutSeconds())).header("Accept", "application/json");
                if (test.body() != null) request.header("Content-Type", "application/json");
                if (!test.unauthenticated() && endpoint.bearerTokenFile() != null) request.header("Authorization", "Bearer " + token(endpoint));
                request.method(test.method(), test.body() == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(test.body()));
                var future = client.sendAsync(request.build(), info -> new BoundedBody());
                HttpResponse<byte[]> response;
                try { response = future.get(test.timeoutSeconds(), TimeUnit.SECONDS); }
                finally { if (!future.isDone()) future.cancel(true); }
                List<String> failures = new ArrayList<>();
                for (int i = 0; i < test.assertions().size(); i++) {
                    Assertion assertion = test.assertions().get(i);
                    boolean matches = switch (assertion.kind()) {
                        case "STATUS" -> Integer.toString(response.statusCode()).equals(assertion.expected());
                        case "HEADER" -> response.headers().firstValue(assertion.selector()).map(assertion.expected()::equals).orElse(false);
                        case "JSON" -> { JsonNode body = json.readTree(response.body()); yield body != null && body.at(assertion.selector()).equals(json.readTree(assertion.expected())); }
                        default -> false;
                    };
                    if (!matches) failures.add(assertion.kind() + " assertion " + (i + 1));
                }
                String state = failures.isEmpty() ? "PASSED" : "FAILED: " + String.join(", ", failures);
                results.put("case." + test.name(), state + "; HTTP " + response.statusCode() + "; " + elapsed(caseStarted) + " ms");
                passed &= failures.isEmpty();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt(); passed = false; results.put("outcome", "CANCELLED");
                results.put("case." + test.name(), "ERROR: interrupted; request effects may have occurred");
            } catch (Exception failure) {
                passed = false; results.put("case." + test.name(), "ERROR: request, response limit, timeout or assertion decoding failed; " + elapsed(caseStarted) + " ms");
            }
        }
        results.putIfAbsent("outcome", passed ? "PASSED" : "FAILED"); results.put("durationMs", Long.toString(elapsed(started)));
        return new DeploymentAdapter.Result(passed, "Functional HTTP assertions completed; load testing has not run", results);
    }

    /** Credential Adapter: confines private tokens and refuses oversized or header-unsafe content without echoing it. */
    private String token(Endpoint endpoint) throws Exception {
        Path file = DeploymentWorkspace.confined(credentials, Path.of(endpoint.bearerTokenFile()));
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.size(file) > 16384) throw new IllegalArgumentException("Test credential unavailable");
        String value = Files.readString(file).trim();
        if (value.isEmpty() || value.chars().anyMatch(c -> c <= 32 || c == 127)) throw new IllegalArgumentException("Test credential invalid");
        return value;
    }

    /** Monotonic timing avoids wall-clock adjustments changing measured request durations. */
    private static long elapsed(long start) { return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start); }

    /** Subscriber Adapter: cancels oversized responses while streaming, so an untrusted server cannot exhaust worker memory. */
    private static final class BoundedBody implements HttpResponse.BodySubscriber<byte[]> {
        private final CompletableFuture<byte[]> result = new CompletableFuture<>();
        private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        private Flow.Subscription subscription;
        /** Completes only after a bounded full body or an explicit error. */
        public CompletionStage<byte[]> getBody() { return result; }
        /** Requests one batch at a time to enforce the memory bound before further delivery. */
        public void onSubscribe(Flow.Subscription subscription) { this.subscription = subscription; subscription.request(1); }
        /** Refuses the batch before allocation if it would exceed the one-MiB response budget. */
        public void onNext(List<ByteBuffer> items) {
            for (ByteBuffer item : items) {
                if ((long) bytes.size() + item.remaining() > 1048576) { subscription.cancel(); result.completeExceptionally(new java.io.IOException("Response limit")); return; }
                byte[] chunk = new byte[item.remaining()]; item.get(chunk); bytes.writeBytes(chunk);
            }
            subscription.request(1);
        }
        /** Propagates transport failure without persisting response bytes. */
        public void onError(Throwable failure) { result.completeExceptionally(failure); }
        /** Publishes the bounded response to the assertion evaluator only. */
        public void onComplete() { result.complete(bytes.toByteArray()); }
    }
}
