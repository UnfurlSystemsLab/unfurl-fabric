package com.unfurl.fabric.deploy;

import com.sun.net.httpserver.HttpServer;
import com.unfurl.deployment.spi.ConfigurationExportReader;
import com.unfurl.deployment.spi.ConfigurationExportReader.Answer;
import com.unfurl.deployment.spi.ConfigurationExportReader.Component;
import com.unfurl.deployment.spi.ConfigurationExportReader.Request;
import com.unfurl.deployment.spi.ConfigurationExportReader.Status;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Integration tests for the D-CX HTTP adapter against real loopback servers: a valid answer carries the tenant header and
 * comes back byte for byte; each failure is its code (unmapped, unreachable, unauthorized, other status, too large,
 * timeout); redirects are not followed; the token is sent with identity and never without it; cancellation and the total
 * bound send no further request.
 */
class HttpConfigurationExportReaderTest {
    private static final String TOKEN = "export-principal-token";

    /** A {@code 200} comes back byte for byte, with the tenant named; nothing is sent without identity. */
    @Test
    void readsAnswersWithTheTenantAndNoTokenWithoutIdentity(@TempDir Path root) throws Exception {
        try (var fixture = new Server()) {
            Files.writeString(root.resolve("principal"), TOKEN);
            var reader = reader(fixture, root, false, root.resolve("principal").toString(), Duration.ofSeconds(5));

            List<Answer> answers = reader.read(request("/export", "/protected"), () -> false);

            assertThat(answers).extracting(Answer::status).containsExactly(Status.OK, Status.UNAUTHORIZED);
            assertThat(new String(answers.getFirst().body(), StandardCharsets.UTF_8)).isEqualTo(Server.BODY);
            assertThat(answers.get(1).httpStatus()).isEqualTo(401);
            assertThat(fixture.tenants).containsOnly("acme");
            assertThat(fixture.authorizations).as("no token without identity in the contract").containsOnly("none");
        }
    }

    /** With identity the bound token is sent; a mapped service without a token is refused before any request. */
    @Test
    void sendsTheBoundTokenWithIdentity(@TempDir Path root) throws Exception {
        try (var fixture = new Server()) {
            Files.writeString(root.resolve("principal"), TOKEN);
            List<Answer> answers = reader(fixture, root, true, root.resolve("principal").toString(), Duration.ofSeconds(5)).read(request("/protected"), () -> false);
            assertThat(answers).extracting(Answer::status).containsExactly(Status.OK);
            assertThat(answers.toString()).doesNotContain(TOKEN);

            var unbound = reader(fixture, root, true, null, Duration.ofSeconds(5));
            assertThatThrownBy(() -> unbound.read(request("/protected"), () -> false)).hasMessageContaining("export principal");
            assertThat(fixture.calls.get()).isEqualTo(1);
        }
    }

    /** Every failure is its code: another status, a redirect, an unmapped or unreachable service, a slow or oversized body. */
    @Test
    void classifiesEveryFailure(@TempDir Path root) throws Exception {
        try (var fixture = new Server(); var closed = new ServerSocket(0)) {
            int deadPort = closed.getLocalPort();
            closed.close();
            Map<String, HttpFunctionalTestRunner.Endpoint> endpoints = new HashMap<>();
            endpoints.put("svc", new HttpFunctionalTestRunner.Endpoint(fixture.origin(), null));
            endpoints.put("dead", new HttpFunctionalTestRunner.Endpoint("http://127.0.0.1:" + deadPort, null));
            var reader = new HttpConfigurationExportReader("acme", endpoints, root, false, Duration.ofMillis(800), Duration.ofSeconds(30));

            List<Answer> answers = reader.read(new Request(1, List.of(
                    component("c1", "svc", "/missing"), component("c2", "svc", "/redirect"), component("c3", "unmapped", "/export"),
                    component("c4", "dead", "/export"), component("c5", "svc", "/slow"), component("c6", "svc", "/large"))), () -> false);

            assertThat(answers).extracting(Answer::status).containsExactly(Status.HTTP_STATUS, Status.HTTP_STATUS, Status.UNMAPPED,
                    Status.UNREACHABLE, Status.TIMEOUT, Status.TOO_LARGE);
            assertThat(answers).extracting(Answer::httpStatus).containsExactly(404, 302, 0, 0, 0, 0);
            assertThat(fixture.paths).as("the redirect is not followed").doesNotContain("/export");
        }
    }

    /** Cancellation and the overall bound answer TIMEOUT without a request; the total bound answers TOO_LARGE without one. */
    @Test
    void stopsAtCancellationAndAtTheBounds(@TempDir Path root) throws Exception {
        try (var fixture = new Server()) {
            var reader = reader(fixture, root, false, null, Duration.ofSeconds(5));
            assertThat(reader.read(request("/export"), () -> true)).extracting(Answer::status).containsExactly(Status.TIMEOUT);
            assertThat(fixture.calls.get()).isZero();

            var expired = new HttpConfigurationExportReader("acme", Map.of("svc", new HttpFunctionalTestRunner.Endpoint(fixture.origin(), null)),
                    root, false, Duration.ofSeconds(5), Duration.ZERO);
            assertThat(expired.read(request("/export"), () -> false)).extracting(Answer::status).containsExactly(Status.TIMEOUT);
            assertThat(fixture.calls.get()).isZero();

            List<Component> five = new ArrayList<>();
            for (int index = 1; index <= 5; index++) five.add(component("c" + index, "svc", "/full"));
            List<Answer> answers = reader.read(new Request(1, five), () -> false);
            assertThat(answers).extracting(Answer::status).containsExactly(Status.OK, Status.OK, Status.OK, Status.OK, Status.TOO_LARGE);
            assertThat(fixture.calls.get()).as("the fifth is not requested").isEqualTo(4);
        }
    }

    private static HttpConfigurationExportReader reader(Server fixture, Path root, boolean identity, String token, Duration timeout) {
        return new HttpConfigurationExportReader("acme", Map.of("svc", new HttpFunctionalTestRunner.Endpoint(fixture.origin(), token)),
                root, identity, timeout, Duration.ofSeconds(60));
    }

    private static Request request(String... paths) {
        List<Component> components = new ArrayList<>();
        for (int index = 0; index < paths.length; index++) components.add(component("c" + (index + 1), "svc", paths[index]));
        return new Request(1, components);
    }

    private static Component component(String name, String service, String path) {
        return new Component("urn:claim:" + name, "1.0.0", service, path, "foundry-authored@1");
    }

    /** Test Adapter: real sockets for each answer the export route can give. */
    private static final class Server implements AutoCloseable {
        static final String BODY = "{\"format\":\"foundry-authored@1\",\"tenant\":\"acme\",\"files\":[]}";
        final HttpServer server;
        final AtomicInteger calls = new AtomicInteger();
        final List<String> tenants = new CopyOnWriteArrayList<>();
        final List<String> authorizations = new CopyOnWriteArrayList<>();
        final List<String> paths = new CopyOnWriteArrayList<>();
        final java.util.concurrent.ExecutorService threads = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor();

        Server() throws Exception {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.setExecutor(threads);
            server.createContext("/", exchange -> {
                try {
                    calls.incrementAndGet();
                    String path = exchange.getRequestURI().getPath();
                    paths.add(path);
                    tenants.add(String.valueOf(exchange.getRequestHeaders().getFirst(HttpConfigurationExportReader.TENANT_HEADER)));
                    String authorization = exchange.getRequestHeaders().getFirst("Authorization");
                    authorizations.add(authorization == null ? "none" : "present");
                    byte[] bytes = BODY.getBytes(StandardCharsets.UTF_8);
                    int status = 200;
                    if (path.equals("/protected") && !("Bearer " + TOKEN).equals(authorization)) status = 401;
                    if (path.equals("/missing")) status = 404;
                    if (path.equals("/redirect")) { status = 302; exchange.getResponseHeaders().add("Location", "/export"); }
                    if (path.equals("/large")) bytes = new byte[ConfigurationExportReader.MAX_RESPONSE_BYTES + 1];
                    if (path.equals("/full")) bytes = new byte[ConfigurationExportReader.MAX_RESPONSE_BYTES];
                    exchange.sendResponseHeaders(status, bytes.length);
                    if (path.equals("/slow")) try { Thread.sleep(2500); } catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
                    exchange.getResponseBody().write(bytes);
                } catch (java.io.IOException cancelled) {
                    // The client cut the body off at its bound.
                } finally {
                    exchange.close();
                }
            });
            server.start();
        }

        String origin() {
            return "http://127.0.0.1:" + server.getAddress().getPort();
        }

        @Override
        public void close() {
            server.stop(0);
            threads.shutdownNow();
        }
    }
}
