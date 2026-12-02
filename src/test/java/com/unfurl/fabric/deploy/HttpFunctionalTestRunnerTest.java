package com.unfurl.fabric.deploy;

import com.sun.net.httpserver.HttpServer;
import com.unfurl.deployment.spi.FunctionalTestRunner.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.net.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.atomic.*;
import static org.assertj.core.api.Assertions.*;

/** Integration tests: real HTTP responses establish assertion behavior; fixture servers never substitute for deployment proof. */
class HttpFunctionalTestRunnerTest {
    /** Typed JSON/header assertions pass and fail independently; no response values escape into the result. */
    @Test void assertsRealResponsesWithoutLeakingBodies(@TempDir Path root) throws Exception {
        try (var fixture = new Server()) {
            var runner = runner(fixture, root, false, null);
            var passed = runner.execute(suite(List.of(new Assertion("STATUS", null, "200"), new Assertion("HEADER", "X-Result", "yes"),
                    new Assertion("JSON", "/answer", "42")), false, 2, "/api"), () -> false);
            assertThat(passed.successful()).isTrue();
            var failed = runner.execute(suite(List.of(new Assertion("STATUS", null, "200"), new Assertion("JSON", "/answer", "43")), false, 2, "/api"), () -> false);
            assertThat(failed.successful()).isFalse();
            assertThat(failed.resources().toString()).contains("JSON assertion").doesNotContain("private-response");
        }
    }

    /** Identity is fully bound when signed and absent otherwise; a negative test deliberately omits the token and asserts denial. */
    @Test void enforcesSignedIdentityAndNegativeAuthentication(@TempDir Path root) throws Exception {
        try (var fixture = new Server()) {
            var unsigned = runner(fixture, root, false, null);
            assertThat(unsigned.execute(suite(List.of(new Assertion("STATUS", null, "401")), false, 2, "/protected"), () -> false).successful()).isTrue();
            var signedWithoutPrincipal = runner(fixture, root, true, null);
            assertThatThrownBy(() -> signedWithoutPrincipal.execute(suite(List.of(new Assertion("STATUS", null, "200")), false, 2, "/protected"), () -> false))
                    .hasMessageContaining("test principal");
            assertThat(signedWithoutPrincipal.execute(suite(List.of(new Assertion("STATUS", null, "401")), true, 2, "/protected"), () -> false).successful()).isTrue();
            Path token = root.resolve("principal"); Files.writeString(token, "test-principal-secret");
            var result = runner(fixture, root, true, token.toString()).execute(suite(List.of(new Assertion("STATUS", null, "200")), false, 2, "/protected"), () -> false);
            assertThat(result.successful()).isTrue(); assertThat(result.toString()).doesNotContain("test-principal-secret");
            Path outside = root.resolveSibling("outside-token");
            assertThatThrownBy(() -> runner(fixture, root, true, outside.toString()).execute(suite(List.of(new Assertion("STATUS", null, "200")), false, 2, "/api"), () -> false))
                    .hasMessageContaining("outside");
        }
    }

    /** Redirects are not followed, huge responses are bounded, and cancellation sends no request for skipped cases. */
    @Test void boundsResponsesAndDoesNotRetryOrFollowRedirects(@TempDir Path root) throws Exception {
        try (var fixture = new Server()) {
            var runner = runner(fixture, root, false, null);
            assertThat(runner.execute(suite(List.of(new Assertion("STATUS", null, "302")), false, 2, "/redirect"), () -> false).successful()).isTrue();
            assertThat(fixture.apiCalls.get()).isZero();
            assertThat(runner.execute(suite(List.of(new Assertion("STATUS", null, "200")), false, 2, "/large"), () -> false).successful()).isFalse();
            var cancelled = runner.execute(suite(List.of(new Assertion("STATUS", null, "200")), false, 2, "/api"), () -> true);
            assertThat(cancelled.resources()).containsEntry("outcome", "CANCELLED"); assertThat(fixture.apiCalls.get()).isZero();
        }
    }

    /** Body delivery is included in the request deadline, not just receipt of HTTP headers. */
    @Test void timesOutStalledResponseBodies(@TempDir Path root) throws Exception {
        try (var fixture = new Server()) {
            long begin = System.nanoTime();
            var result = runner(fixture, root, false, null).execute(suite(List.of(new Assertion("STATUS", null, "200")), false, 1, "/slow"), () -> false);
            assertThat(result.successful()).isFalse();
            assertThat(java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - begin)).isLessThan(4000);
        }
    }

    /** Invalid expected JSON and unauthorized aliases are refused before any earlier valid case can modify the target. */
    @Test void validatesWholeSuiteBeforeAnyRequests(@TempDir Path root) throws Exception {
        try (var fixture = new Server()) {
            var valid = suite(List.of(new Assertion("STATUS", null, "200")), false, 2, "/api").cases().getFirst();
            var invalid = new Case("invalid", "api", "GET", "/api", null, 2, false, List.of(new Assertion("STATUS", null, "200"), new Assertion("JSON", "/answer", "1 2")));
            assertThatThrownBy(() -> runner(fixture, root, false, null).execute(new Suite(1, "checks", List.of(valid, invalid)), () -> false)).isInstanceOf(Exception.class);
            assertThat(fixture.apiCalls.get()).isZero();
            assertThatThrownBy(() -> new Case("bad", "api", "GET", "//outside.example/path", null, 2, false, valid.assertions())).isInstanceOf(IllegalArgumentException.class);
        }
    }

    /** Factory: binds only the loopback fixture origin through the same production endpoint validation. */
    private static HttpFunctionalTestRunner runner(Server fixture, Path root, boolean identity, String token) {
        return new HttpFunctionalTestRunner(Map.of("api", new HttpFunctionalTestRunner.Endpoint("http://127.0.0.1:" + fixture.server.getAddress().getPort(), token)), root, identity);
    }
    /** Builder: one bounded real request, with assertion values supplied by the test. */
    private static Suite suite(List<Assertion> assertions, boolean unauthenticated, int timeout, String path) {
        return new Suite(1, "checks", List.of(new Case("request", "api", "GET", path, null, timeout, unauthenticated, assertions)));
    }

    /** Test Adapter: real sockets simulate response semantics including redirects, protected resources and stalled bodies. */
    private static final class Server implements AutoCloseable {
        final HttpServer server; final AtomicInteger apiCalls = new AtomicInteger();
        final java.util.concurrent.ExecutorService threads = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor();
        /** Starts isolated application routes on an ephemeral loopback port, never public infrastructure. */
        Server() throws Exception {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0); server.setExecutor(threads);
            server.createContext("/", exchange -> {
                try {
                    String path = exchange.getRequestURI().getPath(); byte[] bytes = "{\"answer\":42,\"private\":\"private-response\"}".getBytes(); int status = 200;
                    if (path.equals("/api")) apiCalls.incrementAndGet();
                    if (path.equals("/protected") && !"Bearer test-principal-secret".equals(exchange.getRequestHeaders().getFirst("Authorization"))) status = 401;
                    if (path.equals("/redirect")) { status = 302; exchange.getResponseHeaders().add("Location", "/api"); }
                    if (path.equals("/large")) bytes = new byte[1048577];
                    exchange.getResponseHeaders().add("X-Result", "yes"); exchange.sendResponseHeaders(status, bytes.length);
                    if (path.equals("/slow")) try { Thread.sleep(2500); } catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
                    exchange.getResponseBody().write(bytes);
                } finally { exchange.close(); }
            }); server.start();
        }
        /** Releases socket/executor resources even when a client cancelled a response. */
        public void close() { server.stop(0); threads.shutdownNow(); }
    }
}
