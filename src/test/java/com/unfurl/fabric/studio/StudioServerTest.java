package com.unfurl.fabric.studio;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.core.type.TypeReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.io.ByteArrayOutputStream;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.time.Duration;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.spec.ECGenParameterSpec;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.zip.ZipInputStream;

import static org.assertj.core.api.Assertions.assertThat;

class StudioServerTest {
    /** Runtime input writes use the infrastructure operator boundary and return only immutable content references. */
    @Test void runtimeInputUploadIsScopedAndValidated(@TempDir Path root) throws Exception {
        var service = new StudioCatalogService(new StudioStateStore(root.resolve("state.json")), null);
        var bytes = new ByteArrayOutputStream();
        try (var zip = new java.util.zip.ZipOutputStream(bytes)) {
            zip.putNextEntry(new java.util.zip.ZipEntry("config/application.yaml")); zip.write("mode: test".getBytes()); zip.closeEntry();
        }
        String body = "{\"archiveBase64\":\"" + Base64.getEncoder().encodeToString(bytes.toByteArray()) + "\"}";
        try (var server = started(service)) {
            var response = post(server, "/studio/tenants/tenant-a/deployment-runtime-inputs", body);
            assertThat(response.statusCode()).isEqualTo(201);
            assertThat(StudioJson.mapper().readTree(response.body()).path("reference").asText()).matches("sha256:[a-f0-9]{64}");
            assertThat(response.body()).doesNotContain("mode: test", "application.yaml");
            assertThat(post(server, "/studio/tenants/tenant-a/deployment-runtime-inputs", "{\"archiveBase64\":\"bm90IGEgemlw\"}").statusCode()).isEqualTo(400);
        }
        String beforeHeader = System.getProperty("unfurl.studio.requireTenantHeader");
        String beforeOperators = System.getProperty("unfurl.studio.deployment.operators");
        try {
            System.setProperty("unfurl.studio.requireTenantHeader", "true"); System.setProperty("unfurl.studio.deployment.operators", "operator");
            try (var server = started(service)) {
                for (String user : List.of("viewer", "operator")) {
                    var response = HttpClient.newHttpClient().send(HttpRequest.newBuilder(uri(server, "/studio/tenants/tenant-a/deployment-runtime-inputs"))
                            .header("X-Unfurl-Tenant", "tenant-a").header("X-Unfurl-User", user).header("X-Unfurl-Tenant-Memberships", "tenant-a")
                            .POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
                    assertThat(response.statusCode()).isEqualTo(user.equals("operator") ? 201 : 403);
                }
            }
        } finally {
            if (beforeHeader == null) System.clearProperty("unfurl.studio.requireTenantHeader"); else System.setProperty("unfurl.studio.requireTenantHeader", beforeHeader);
            if (beforeOperators == null) System.clearProperty("unfurl.studio.deployment.operators"); else System.setProperty("unfurl.studio.deployment.operators", beforeOperators);
        }
    }

    /**
     * Configuration export routes (LLD-fabric-studio-api, Authored configuration export): never cached; an empty list, an
     * unknown reference 404 (record and content), a malformed reference or request 400, an unknown environment refused,
     * an unsupported method 405; and, with tenant membership enforced, only a platform-authorized operator gets through.
     */
    @Test void configurationExportRoutesAreScopedAndRefuseWhatTheyCannotServe(@TempDir Path root) throws Exception {
        var service = new StudioCatalogService(new StudioStateStore(root.resolve("state.json")), null);
        String unknown = "/studio/tenants/tenant-a/configuration-exports/sha256:" + "0".repeat(64);
        String start = "/studio/tenants/tenant-a/deployment-environments/missing/deployments/" + java.util.UUID.randomUUID() + "/configuration-exports";
        try (var server = started(service)) {
            var list = get(server, "/studio/tenants/tenant-a/configuration-exports");
            assertThat(list.statusCode()).isEqualTo(200);
            assertThat(list.body()).isEqualTo("[]");
            assertThat(list.headers().firstValue("Cache-Control")).hasValue("no-store");
            assertThat(get(server, unknown).statusCode()).isEqualTo(404);
            assertThat(get(server, unknown + "/content").statusCode()).isEqualTo(404);
            assertThat(get(server, "/studio/tenants/tenant-a/configuration-exports/not-a-reference").statusCode()).isEqualTo(400);
            var missing = post(server, start, "{\"operationId\":\"" + java.util.UUID.randomUUID() + "\"}");
            assertThat(missing.statusCode()).isEqualTo(400);
            assertThat(missing.body()).contains("Unknown environment");
            assertThat(post(server, start, "{\"operationId\":\"" + java.util.UUID.randomUUID() + "\",\"origin\":\"x\"}").statusCode())
                    .as("unknown request fields are refused").isEqualTo(400);
            assertThat(post(server, "/studio/tenants/tenant-a/configuration-exports", "{}").statusCode()).isEqualTo(405);
        }
        String beforeHeader = System.getProperty("unfurl.studio.requireTenantHeader");
        String beforeOperators = System.getProperty("unfurl.studio.deployment.operators");
        try {
            System.setProperty("unfurl.studio.requireTenantHeader", "true"); System.setProperty("unfurl.studio.deployment.operators", "operator");
            try (var server = started(service)) {
                for (String user : List.of("viewer", "operator")) {
                    var response = HttpClient.newHttpClient().send(HttpRequest.newBuilder(uri(server, "/studio/tenants/tenant-a/configuration-exports"))
                            .header("X-Unfurl-Tenant", "tenant-a").header("X-Unfurl-User", user).header("X-Unfurl-Tenant-Memberships", "tenant-a")
                            .GET().build(), HttpResponse.BodyHandlers.ofString());
                    assertThat(response.statusCode()).isEqualTo(user.equals("operator") ? 200 : 403);
                }
            }
        } finally {
            if (beforeHeader == null) System.clearProperty("unfurl.studio.requireTenantHeader"); else System.setProperty("unfurl.studio.requireTenantHeader", beforeHeader);
            if (beforeOperators == null) System.clearProperty("unfurl.studio.deployment.operators"); else System.setProperty("unfurl.studio.deployment.operators", beforeOperators);
        }
    }

    /** Recovery requires membership and platform operator permission before any journal lookup or mutation. */
    @Test void authorizesUncertainOperationRecovery(@TempDir Path dir) throws Exception {
        String header = System.getProperty("unfurl.studio.requireTenantHeader"), operators = System.getProperty("unfurl.studio.deployment.operators");
        try {
            System.setProperty("unfurl.studio.requireTenantHeader", "true");
            System.setProperty("unfurl.studio.deployment.operators", "operator");
            var service = new StudioCatalogService(new StudioStateStore(dir.resolve("state.json")), null);
            try (var server = started(service)) {
                for (String user : List.of("viewer", "operator")) {
                    var response = HttpClient.newHttpClient().send(HttpRequest.newBuilder(uri(server,
                            "/studio/tenants/tenant-a/deployment-environments/dev/deployments/00000000-0000-0000-0000-000000000000/reconcile"))
                            .header("X-Unfurl-Tenant", "tenant-a").header("X-Unfurl-User", user).header("X-Unfurl-Tenant-Memberships", "tenant-a")
                            .POST(HttpRequest.BodyPublishers.ofString("{\"acknowledgeEffects\":true,\"reason\":\"inspected\"}")).build(), HttpResponse.BodyHandlers.ofString());
                    assertThat(response.statusCode()).isEqualTo(user.equals("operator") ? 400 : 403);
                }
            }
        } finally {
            if (header == null) System.clearProperty("unfurl.studio.requireTenantHeader"); else System.setProperty("unfurl.studio.requireTenantHeader", header);
            if (operators == null) System.clearProperty("unfurl.studio.deployment.operators"); else System.setProperty("unfurl.studio.deployment.operators", operators);
        }
    }

    /** Optional identity paths share the same secret routes: authenticated tenants must have membership before any write. */
    @Test void deploymentSecretSetupRequiresTenantMembershipWhenEnforced(@TempDir Path dir) throws Exception {
        String previous = System.getProperty("unfurl.studio.requireTenantHeader");
        try {
            System.setProperty("unfurl.studio.requireTenantHeader", "true");
            var service = new StudioCatalogService(new StudioStateStore(dir.resolve("state.json")), null);
            service.saveDeploymentEnvironment("tenant-a", "local", StudioJson.mapper().readValue(
                    "{\"expectedRevision\":0,\"target\":{\"kind\":\"local-compose\",\"environment\":\"dev\"},\"bindings\":{}}", StudioDeploymentEnvironmentRequest.class));
            try (StudioServer server = started(service)) {
                String path = "/studio/tenants/tenant-a/deployment-environments/local/secrets/CREDENTIAL_KEY";
                assertThat(put(server, path, "{\"expectedRevision\":\"\",\"value\":\"test-only\"}").statusCode()).isEqualTo(403);
                for (String membership : List.of("tenant-b", "tenant-a")) {
                    var response = HttpClient.newHttpClient().send(HttpRequest.newBuilder(uri(server, path))
                            .header("Content-Type", "application/json").header("X-Unfurl-Tenant", "tenant-a")
                            .header("X-Unfurl-User", "operator").header("X-Unfurl-Tenant-Memberships", membership)
                            .PUT(HttpRequest.BodyPublishers.ofString("{\"expectedRevision\":\"\",\"value\":\"test-only\"}")).build(), HttpResponse.BodyHandlers.ofString());
                    assertThat(response.statusCode()).isEqualTo(membership.equals("tenant-a") ? 200 : 403);
                    assertThat(response.body()).doesNotContain("test-only");
                }
            }
        } finally {
            if (previous == null) System.clearProperty("unfurl.studio.requireTenantHeader"); else System.setProperty("unfurl.studio.requireTenantHeader", previous);
        }
    }
    /** HTTP secret provisioning is write-only, revision-checked, environment-scoped, and excluded from Studio snapshots. */
    @Test void provisionsDeploymentSecretsWithoutReturningValues(@TempDir Path dir) throws Exception {
        var service = new StudioCatalogService(new StudioStateStore(dir.resolve("state.json")), null);
        try (StudioServer server = started(service)) {
            String environment = "/studio/tenants/tenant-a/deployment-environments/local";
            var created = put(server, environment, "{\"expectedRevision\":0,\"target\":{\"kind\":\"local-compose\",\"environment\":\"dev\"},\"bindings\":{}}");
            assertThat(created.statusCode()).as(created.body()).isEqualTo(200);
            String secrets = environment + "/secrets";
            assertThat(get(server, secrets).body()).contains("\"configuredNames\":[]");
            var saved = put(server, secrets + "/CREDENTIAL_KEY", "{\"expectedRevision\":\"\",\"value\":\"test-only-confidential-key\"}");
            assertThat(saved.statusCode()).as(saved.body()).isEqualTo(200);
            assertThat(saved.headers().firstValue("Cache-Control")).contains("no-store");
            assertThat(saved.body()).contains("CREDENTIAL_KEY").doesNotContain("test-only-confidential-key");
            assertThat(get(server, secrets).body()).doesNotContain("test-only-confidential-key");
            assertThat(get(server, secrets + "/CREDENTIAL_KEY").statusCode()).isEqualTo(405);
            assertThat(put(server, secrets + "/CREDENTIAL_KEY", "{\"expectedRevision\":\"\",\"value\":\"replacement\"}").statusCode()).isEqualTo(409);
            assertThat(get(server, "/studio/tenants/tenant-b/deployment-environments/local/secrets").statusCode()).isEqualTo(404);
            assertThat(Files.readString(dir.resolve("state.json"))).doesNotContain("test-only-confidential-key", "CREDENTIAL_KEY");
            String revision = StudioJson.mapper().readTree(saved.body()).path("revision").asText();
            var deleted = HttpClient.newHttpClient().send(HttpRequest.newBuilder(uri(server, secrets + "/CREDENTIAL_KEY?expectedRevision=" + revision))
                    .DELETE().build(), HttpResponse.BodyHandlers.ofString());
            assertThat(deleted.statusCode()).isEqualTo(200);
            assertThat(deleted.body()).contains("\"configuredNames\":[]");
        }
    }
    /**
     * HLD-E3 §10.1 over HTTP: an environment saves its secret store, and a value keyed by a secret:// reference is set in
     * the PUT body and removed by the DELETE query, write-only like a named value.
     */
    @Test void provisionsReferenceKeyedSecretsAndSavesTheSecretStore(@TempDir Path dir) throws Exception {
        var service = new StudioCatalogService(new StudioStateStore(dir.resolve("state.json")), null);
        try (StudioServer server = started(service)) {
            String environment = "/studio/tenants/tenant-a/deployment-environments/local";
            var created = put(server, environment, "{\"expectedRevision\":0,\"target\":{\"kind\":\"local-compose\",\"environment\":\"dev\"},"
                    + "\"bindings\":{},\"secretStore\":{\"kind\":\"unfurl-managed\",\"mode\":\"files\",\"componentSecrets\":"
                    + "{\"com.unfurl:unfurl-foundry\":[\"secret://tenant-a/providers/gemini\"]}}}");
            assertThat(created.statusCode()).as(created.body()).isEqualTo(200);
            assertThat(created.body()).contains("\"secretStore\"").contains("secret://tenant-a/providers/gemini");
            String secrets = environment + "/secrets";
            var saved = put(server, secrets, "{\"reference\":\"secret://tenant-a/providers/gemini\",\"expectedRevision\":\"\","
                    + "\"value\":\"test-only-provider-key\"}");
            assertThat(saved.statusCode()).as(saved.body()).isEqualTo(200);
            assertThat(saved.body()).contains("secret://tenant-a/providers/gemini").doesNotContain("test-only-provider-key");
            assertThat(put(server, secrets, "{\"reference\":\"secret://tenant-b/providers/gemini\",\"expectedRevision\":\"\","
                    + "\"value\":\"x\"}").statusCode()).isEqualTo(400);
            assertThat(put(server, secrets, "{\"expectedRevision\":\"\",\"value\":\"x\"}").statusCode()).isEqualTo(400);
            String revision = StudioJson.mapper().readTree(saved.body()).path("revision").asText();
            var deleted = HttpClient.newHttpClient().send(HttpRequest.newBuilder(uri(server, secrets + "?reference="
                    + java.net.URLEncoder.encode("secret://tenant-a/providers/gemini", java.nio.charset.StandardCharsets.UTF_8)
                    + "&expectedRevision=" + revision)).DELETE().build(), HttpResponse.BodyHandlers.ofString());
            assertThat(deleted.statusCode()).as(deleted.body()).isEqualTo(200);
            assertThat(deleted.body()).contains("\"configuredNames\":[]");
            var refused = put(server, environment, "{\"expectedRevision\":1,\"target\":{\"kind\":\"local-compose\",\"environment\":\"dev\"},"
                    + "\"bindings\":{},\"secretStore\":{\"kind\":\"aws-secrets-manager\",\"mode\":\"files\"}}");
            assertThat(refused.statusCode()).isEqualTo(400);
            assertThat(refused.body()).contains("secretStore.kind").contains("SECRET_STORE_UNSUPPORTED");
        }
    }
    /** Storage failures must complete a JSON error response rather than silently dropping a signed-compile client connection. */
    @Test void returnsJsonWhenStorageFails(@TempDir Path dir) throws Exception {
        StudioStateStore store = new StudioStateStore(dir.resolve("state.json"));
        StudioCatalogService service = new StudioCatalogService(store, null);
        Files.createDirectory(store.path());
        try (StudioServer server = started(service)) {
            var response = post(server, "/studio/tenants/tenant-a/assemblies", "{\"assemblyId\":\"example\",\"targetApplicationName\":\"Example\"}");
            assertThat(response.statusCode()).isEqualTo(500);
            assertThat(response.body()).contains("STUDIO_STORAGE_FAILED").doesNotContain(dir.toString());
        }
    }
    /** Authorization regression: a gateway-protected tenant cannot provision another tenant's signing identity. */
    @Test void signingSetupUsesTenantAuthorization(@TempDir Path dir) throws Exception {
        String previous = System.getProperty("unfurl.studio.requireTenantHeader");
        try {
            System.setProperty("unfurl.studio.requireTenantHeader", "true");
            StudioCatalogService service = new StudioCatalogService(new StudioStateStore(dir.resolve("state.json")), null);
            try (StudioServer server = started(service)) {
                String route = "/studio/tenants/tenant-a/signing-key";
                assertThat(post(server, route, "{}").statusCode()).isEqualTo(403);
                var response = HttpClient.newHttpClient().send(HttpRequest.newBuilder(uri(server, route))
                        .header("Content-Type", "application/json").header("X-Unfurl-Tenant", "tenant-a")
                        .header("X-Unfurl-User", "operator").header("X-Unfurl-Tenant-Memberships", "tenant-b")
                        .POST(HttpRequest.BodyPublishers.ofString("{}")).build(), HttpResponse.BodyHandlers.ofString());
                assertThat(response.statusCode()).isEqualTo(403);
                assertThat(service.signingKey("tenant-a").configured()).isFalse();
                response = HttpClient.newHttpClient().send(HttpRequest.newBuilder(uri(server, route))
                        .header("Content-Type", "application/json").header("X-Unfurl-Tenant", "tenant-a")
                        .header("X-Unfurl-User", "operator").header("X-Unfurl-Tenant-Memberships", "tenant-a")
                        .POST(HttpRequest.BodyPublishers.ofString("{}")).build(), HttpResponse.BodyHandlers.ofString());
                assertThat(response.statusCode()).isEqualTo(200);
            }
        } finally {
            if (previous == null) System.clearProperty("unfurl.studio.requireTenantHeader");
            else System.setProperty("unfurl.studio.requireTenantHeader", previous);
        }
    }
    /** HTTP Adapter regression: key status/generation/approval never returns private bytes, and tenants remain isolated. */
    @Test void provisionsSigningIdentityThroughTenantRoutes(@TempDir Path dir) throws Exception {
        StudioCatalogService service = new StudioCatalogService(new StudioStateStore(dir.resolve("state.json")), null);
        try (StudioServer server = started(service)) {
            String route = "/studio/tenants/tenant-a/signing-key";
            assertThat(get(server, route).body()).contains("\"configured\":false");
            var generated = post(server, route, "{}");
            assertThat(generated.statusCode()).isEqualTo(200);
            assertThat(generated.headers().firstValue("Cache-Control")).contains("no-store");
            assertThat(generated.body()).doesNotContain("PRIVATE", "identity.key", dir.toString());
            JsonNode identity = StudioJson.mapper().readTree(generated.body());
            String fingerprint = identity.path("fingerprint").asText();
            assertThat(fingerprint).matches("sha256:[0-9a-f]{64}");
            assertThat(identity.path("trusted").asBoolean()).isFalse();
            assertThat(post(server, route, "{}").body()).isEqualTo(generated.body());
            assertThat(get(server, "/studio/tenants/tenant-b/signing-key").body()).contains("\"configured\":false");
            assertThat(post(server, route + "/trust", "{\"fingerprint\":\"wrong\"}").statusCode()).isEqualTo(400);
            assertThat(post(server, route + "/trust", "{\"fingerprint\":\"" + fingerprint + "\"}").body()).contains("\"trusted\":true");
            assertThat(post(server, route + "/trust", "null").statusCode()).isEqualTo(400);
        }
    }

    @Test
    void servesHealthAndResolveDeployment(@TempDir Path dir) throws Exception {
        Path catalog = dir.resolve("catalog");
        writeCatalogJar(catalog, "storage.jar", "storage-s3", "storage.put");
        Path needs = writeNeeds(dir, "storage.put");

        try (StudioServer server = started()) {
            HttpResponse<String> health = get(server, "/health");
            assertThat(health.statusCode()).isEqualTo(200);
            assertThat(health.body()).contains("\"UP\"", "unfurl-fabric-studio", "\"eventBus\"");
            HttpResponse<String> ready = get(server, "/ready");
            assertThat(ready.statusCode()).isEqualTo(200);
            assertThat(ready.body()).contains("\"READY\"", "\"provider\":\"in-memory\"");

            HttpResponse<String> resolved = post(server, "/studio/deployment/resolve", """
                    {
                      "catalogPath": "%s",
                      "needsPath": "%s",
                      "autoSelectBest": false,
                      "deploymentPolicy": {
                        "preferredShapes": ["CONTAINERIZED_SERVICE"],
                        "disallowedShapes": [],
                        "requireIsolationForCapabilityPatterns": [],
                        "runtime": {
                          "javaVersion": "21",
                          "springBoot": true,
                          "kubernetes": true,
                          "serviceMesh": true
                        }
                      }
                    }
                    """.formatted(jsonPath(catalog), jsonPath(needs)));

            assertThat(resolved.statusCode()).isEqualTo(200);
            assertThat(resolved.body())
                    .contains("\"status\":\"RESOLVED\"")
                    .contains("\"deploymentShape\":\"CONTAINERIZED_SERVICE\"");
        }
    }

    @Test
    void servesTenantScopedStudioCatalogAdmissionAndNeedsExtraction() throws Exception {
        try (StudioServer server = started()) {
            HttpResponse<String> catalog = get(server, "/studio/tenants/tenant-a/catalog");
            assertThat(catalog.statusCode()).isEqualTo(200);
            assertThat(catalog.body()).contains("\"catalogHash\":\"sha256:", "validation-service");

            HttpResponse<String> removal = delete(
                    server,
                    "/studio/tenants/tenant-a/catalog/"
                            + URLEncoder.encode("com.unfurl:storage-s3:1.2.0", StandardCharsets.UTF_8));
            assertThat(removal.statusCode()).isEqualTo(200);
            assertThat(removal.body())
                    .contains("\"status\":\"REMOVED\"")
                    .contains("\"catalogEntryId\":\"com.unfurl:storage-s3:1.2.0\"")
                    .doesNotContain("\"catalogEntryId\":\"com.unfurl:storage-s3:1.2.0\",\"claimHash\"");

            HttpResponse<String> asset = get(server, "/studio/tenants/tenant-a/assets/validation-service-model");
            assertThat(asset.statusCode()).isEqualTo(200);
            assertThat(asset.body())
                    .contains("\"status\":\"HASH_PINNED\"")
                    .contains("META-INF/visual/validation-service.glb")
                    .contains("sha256=");

            HttpResponse<String> admission = post(server, "/studio/tenants/tenant-a/catalog/admissions", """
                    {
                      "assemblyId": "assembly-checkout",
                      "artifacts": [
                        {
                          "fileName": "payment.jar",
                          "artifactBase64": "%s"
                        }
                      ]
                    }
                    """.formatted(jarBase64(manifest("payment", "payment.process"))));
            assertThat(admission.statusCode()).isEqualTo(200);
            assertThat(admission.body())
                    .contains("\"status\":\"VERIFIED\"")
                    .contains("\"catalogEntryId\":\"uploaded:payment.jar\"")
                    .contains("\"diagnostics\":[]")
                    .contains("\"claimBundleArtifact\"");
            StudioCatalogAdmissionResponse admissionBody = StudioJson.mapper()
                    .readValue(admission.body(), StudioCatalogAdmissionResponse.class);
            assertThat(admissionBody.diagnosticArtifacts()).hasSize(1);
            StudioExportArtifact admissionDiagnostic = admissionBody.diagnosticArtifacts().get(0);
            assertThat(admissionDiagnostic.mediaType()).isEqualTo("application/json");
            assertThat(admissionDiagnostic.url()).contains("/studio/tenants/tenant-a/diagnostic-artifacts/");

            HttpResponse<String> diagnostic = get(server, admissionDiagnostic.url());
            assertThat(diagnostic.statusCode()).isEqualTo(200);
            assertThat(diagnostic.headers().firstValue("Content-Type")).contains("application/json");
            assertThat(diagnostic.body()).contains("\"status\" : \"VERIFIED\"", "\"claimBundleArtifact\"");

            HttpResponse<String> catalogSnapshot = get(server, "/studio/tenants/tenant-a/catalog/snapshot");
            assertThat(catalogSnapshot.statusCode()).isEqualTo(200);
            assertThat(catalogSnapshot.body())
                    .contains("\"tenantId\":\"tenant-a\"")
                    .contains("\"catalogHash\":\"sha256:")
                    .contains("\"entries\"");
            HttpResponse<String> catalogLoaded = post(
                    server,
                    "/studio/tenants/tenant-b/catalog/snapshot",
                    catalogSnapshot.body());
            assertThat(catalogLoaded.statusCode()).isEqualTo(200);
            assertThat(catalogLoaded.body())
                    .contains("\"catalogHash\":\"sha256:")
                    .contains("\"catalogEntryId\":\"uploaded:payment.jar\"");

            HttpResponse<String> staleDiagnostic = get(
                    server,
                    admissionDiagnostic.url().replace(admissionDiagnostic.sha256(), "sha256:stale"));
            assertThat(staleDiagnostic.statusCode()).isEqualTo(404);

            HttpResponse<byte[]> claimBundle = HttpClient.newHttpClient().send(
                    HttpRequest.newBuilder(uri(server, admissionBody.claimBundleArtifact().url()))
                            .GET()
                            .build(),
                    HttpResponse.BodyHandlers.ofByteArray());
            assertThat(claimBundle.statusCode()).isEqualTo(200);
            assertThat(claimBundle.headers().firstValue("Content-Type")).contains("application/zip");
            assertThat(zipEntries(claimBundle.body()))
                    .contains("claims/01-payment-jar.claim.yaml", "admission-manifest.yaml", "diagnostics.json");

            HttpResponse<String> needs = post(
                    server,
                    "/studio/tenants/tenant-a/assemblies/assembly-checkout/needs/extract",
                    """
                    {
                      "targetApplicationName": "Checkout Platform",
                      "fileNames": ["workflow.yaml"],
                      "defaultDeploymentTarget": "kubernetes-prod"
                    }
                    """);
            assertThat(needs.statusCode()).isEqualTo(200);
            assertThat(needs.body())
                    .contains("\"needsId\":\"assembly-checkout-extracted-needs\"")
                    .contains("workflow.execute")
                    .contains("\"defaultDeploymentTarget\":\"kubernetes-prod\"");

            HttpResponse<String> created = post(server, "/studio/tenants/tenant-a/assemblies", """
                    {
                      "assemblyId": "assembly-payments",
                      "targetApplicationName": "Payments Platform",
                      "defaultDeploymentTarget": "kubernetes-prod"
                    }
                    """);
            assertThat(created.statusCode()).isEqualTo(200);
            assertThat(created.body()).contains("\"assemblyId\":\"assembly-payments\"");

            HttpResponse<String> saved = post(
                    server,
                    "/studio/tenants/tenant-a/assemblies/assembly-payments/drafts/save",
                    """
                    {
                      "targetApplicationName": "Payments Platform",
                      "needsId": "assembly-payments-extracted-needs",
                      "deploymentTarget": "kubernetes-prod",
                      "deploymentShape": "CONTAINERIZED_SERVICE",
                      "currentCandidateId": "cand-abc123",
                      "sceneRevision": 8
                    }
                    """);
            assertThat(saved.statusCode()).isEqualTo(200);
            assertThat(saved.body())
                    .contains("\"status\":\"SAVED\"")
                    .contains("\"currentCandidateId\":\"cand-abc123\"");

            HttpResponse<String> layoutSaved = post(
                    server,
                    "/studio/tenants/tenant-a/assemblies/assembly-payments/layout",
                    """
                    {
                      "activeViewpoint": "FLOW",
                      "activeOverlays": ["SECURITY"],
                      "colourOverlay": "SECURITY",
                      "renderer": "THREE_D",
                      "layout": "EXPLODED",
                      "semanticZoomLevel": "CHILD_DCP",
                      "selectedSurface": "payment",
                      "camera": { "distance": 5.5 },
                      "annotations": ["inspect payment replacement"]
                    }
                    """);
            assertThat(layoutSaved.statusCode()).isEqualTo(200);
            assertThat(layoutSaved.body())
                    .contains("\"activeViewpoint\":\"FLOW\"", "\"layout\":\"EXPLODED\"")
                    .contains("\"semanticZoomLevel\":\"CHILD_DCP\"")
                    .doesNotContain("activeView\"");

            // The retired tab value, and a value outside its set, are refused naming the field, never coerced.
            HttpResponse<String> retired = post(server, "/studio/tenants/tenant-a/assemblies/assembly-payments/layout",
                    "{\"activeView\":\"Exploded\",\"activeViewpoint\":\"FLOW\",\"renderer\":\"TABLE\"}");
            assertThat(retired.statusCode()).isEqualTo(400);
            assertThat(retired.body()).contains("LAYOUT_STATE_INVALID", "activeView");
            HttpResponse<String> unknown = post(server, "/studio/tenants/tenant-a/assemblies/assembly-payments/layout",
                    "{\"activeViewpoint\":\"COCKPIT\",\"renderer\":\"TABLE\"}");
            assertThat(unknown.statusCode()).isEqualTo(400);
            assertThat(unknown.body()).contains("LAYOUT_STATE_INVALID", "activeViewpoint");

            HttpResponse<String> layout = get(server, "/studio/tenants/tenant-a/assemblies/assembly-payments/layout");
            assertThat(layout.statusCode()).isEqualTo(200);
            assertThat(layout.body())
                    .contains("\"selectedSurface\":\"payment\"")
                    .contains("inspect payment replacement");

            HttpResponse<String> assemblySnapshot = get(
                    server,
                    "/studio/tenants/tenant-a/assemblies/assembly-payments/snapshot");
            assertThat(assemblySnapshot.statusCode()).isEqualTo(200);
            assertThat(assemblySnapshot.body())
                    .contains("\"tenantId\":\"tenant-a\"")
                    .contains("\"assemblyId\":\"assembly-payments\"")
                    .contains("\"layout\"");
            HttpResponse<String> assemblyLoaded = post(
                    server,
                    "/studio/tenants/tenant-b/assemblies/assembly-import/snapshot",
                    assemblySnapshot.body());
            assertThat(assemblyLoaded.statusCode()).isEqualTo(200);
            assertThat(assemblyLoaded.body())
                    .contains("\"tenantId\":\"tenant-b\"")
                    .contains("\"assemblyId\":\"assembly-import\"")
                    .contains("\"selectedSurface\":\"payment\"");
            // A snapshot whose layout breaks the layout rules is refused, and the assembly keeps its records.
            HttpResponse<String> refusedImport = post(server, "/studio/tenants/tenant-b/assemblies/assembly-import/snapshot",
                    "{\"assembly\":{\"tenantId\":\"tenant-b\",\"assemblyId\":\"assembly-import\",\"targetApplicationName\":\"Replaced\"},"
                            + "\"layout\":{\"activeViewpoint\":\"COCKPIT\",\"renderer\":\"TABLE\"},\"sessions\":[]}");
            assertThat(refusedImport.statusCode()).isEqualTo(400);
            assertThat(refusedImport.body()).contains("LAYOUT_STATE_INVALID", "activeViewpoint");
            HttpResponse<String> afterRefusal = get(server, "/studio/tenants/tenant-b/assemblies/assembly-import/snapshot");
            assertThat(afterRefusal.statusCode()).isEqualTo(200);
            assertThat(afterRefusal.body())
                    .contains("\"selectedSurface\":\"payment\"")
                    .doesNotContain("Replaced", "COCKPIT");

            HttpResponse<String> assemblies = get(server, "/studio/tenants/tenant-a/assemblies");
            assertThat(assemblies.statusCode()).isEqualTo(200);
            // Only recorded assemblies are listed: Fabric ships no built-in assembly (LLD-fabric-studio-api, Assembly records).
            assertThat(assemblies.body()).contains("assembly-payments").doesNotContain("assembly-demo");

            HttpResponse<String> projection = get(server, "/studio/tenants/tenant-a/assemblies/assembly-payments/dynamic-dcp");
            assertThat(projection.statusCode()).isEqualTo(200);
            assertThat(projection.body())
                    .contains("\"compositionMode\":\"DYNAMIC\"")
                    .contains("\"level\":\"PARENT\"")
                    .contains("\"level\":\"ASSEMBLY\"")
                    .contains("\"level\":\"CHILD\"");

            HttpResponse<String> replacements = get(
                    server,
                    "/studio/tenants/tenant-a/assemblies/assembly-payments/dynamic-dcp/replacements?componentNodeId=component.validation-service");
            assertThat(replacements.statusCode()).isEqualTo(200);
            assertThat(replacements.body())
                    .contains("\"componentNodeId\":\"component.validation-service\"")
                    .contains("customer-policy-validator")
                    .contains("\"status\":\"BLOCKED\"");

            String uploadedJarName = "foundry-substrate-offers-0.1.0-SNAPSHOT.jar";
            HttpResponse<String> jarAdmission = post(server, "/studio/tenants/tenant-a/catalog/admissions", """
                    {
                      "assemblyId": "assembly-checkout",
                      "artifacts": [
                        {
                          "fileName": "%s",
                          "artifactBase64": "%s"
                        }
                      ]
                    }
                    """.formatted(
                            uploadedJarName,
                            jarBase64(manifest("foundry-substrate-offers", "provider.call"))));
            assertThat(jarAdmission.statusCode()).isEqualTo(200);
            assertThat(jarAdmission.body())
                    .contains("\"status\":\"VERIFIED\"")
                    .contains("\"catalogEntryId\":\"uploaded:" + uploadedJarName + "\"");

            HttpResponse<String> connections = get(
                    server,
                    "/studio/tenants/tenant-a/assemblies/assembly-checkout/dynamic-dcp/connection-candidates?catalogEntryId="
                            + URLEncoder.encode("uploaded:" + uploadedJarName, StandardCharsets.UTF_8));
            assertThat(connections.statusCode()).isEqualTo(200);
            assertThat(connections.body())
                    .contains("\"catalogEntryId\":\"uploaded:" + uploadedJarName + "\"")
                    .contains("\"connections\"")
                    .contains("\"replacements\"");
        }
    }

    @Test
    void servesTenantFileRegistryAndSessionHistoryRoutes() throws Exception {
        try (StudioServer server = started()) {
            HttpResponse<String> files = get(server, "/studio/tenants/tenant-a/files?fileType=CATALOG");
            assertThat(files.statusCode()).isEqualTo(200);
            List<StudioFileRecord> fileRows = StudioJson.mapper()
                    .readValue(files.body(), new TypeReference<>() {});
            assertThat(fileRows).isNotEmpty();
            StudioFileRecord catalogFile = fileRows.get(0);

            HttpResponse<String> selectedCatalog = get(
                    server,
                    "/studio/tenants/tenant-a/catalog?catalogFileId="
                            + URLEncoder.encode(catalogFile.fileId(), StandardCharsets.UTF_8));
            assertThat(selectedCatalog.statusCode()).isEqualTo(200);
            assertThat(selectedCatalog.body()).contains("\"catalogHash\":\"sha256:");

            HttpResponse<String> created = post(server, "/studio/tenants/tenant-a/assemblies/assembly-demo/sessions", """
                    {
                      "catalogFileId": "%s",
                      "displayName": "Tenant Catalog Draft",
                      "collaboratorId": "alice",
                      "collaboratorName": "Alice"
                    }
                    """.formatted(catalogFile.fileId()));
            assertThat(created.statusCode()).isEqualTo(200);
            assertThat(created.body())
                    .contains("\"catalogFileId\":\"" + catalogFile.fileId() + "\"")
                    .contains("\"displayName\":\"Tenant Catalog Draft\"");

            HttpResponse<String> history = get(server, "/studio/tenants/tenant-a/sessions?assemblyId=assembly-demo");
            assertThat(history.statusCode()).isEqualTo(200);
            assertThat(history.body())
                    .contains("\"displayName\":\"Tenant Catalog Draft\"")
                    .contains("\"catalogFileId\":\"" + catalogFile.fileId() + "\"");
        }
    }

    /**
     * Regression test: the HTTP Dynamic DCP route honors sessionId so Studio Step
     * 10 renders the accepted draft inventory, not the whole catalog.
     */
    @Test
    void servesDraftScopedDynamicDcpProjectionWhenSessionIdIsSupplied() throws Exception {
        try (StudioServer server = started()) {
            HttpResponse<String> created = post(server, "/studio/tenants/tenant-a/assemblies/assembly-demo/sessions", """
                    {
                      "baseCatalogHash": "sha256:catalog",
                      "needsId": "",
                      "initialCandidateId": "",
                      "collaboratorId": "alice",
                      "collaboratorName": "Alice"
                    }
                    """);
            assertThat(created.statusCode()).isEqualTo(200);
            StudioCreateDraftCompositionResponse createdBody = StudioJson.mapper()
                    .readValue(created.body(), StudioCreateDraftCompositionResponse.class);
            String sessionId = createdBody.session().sessionId();

            HttpResponse<String> intent = post(
                    server,
                    "/studio/tenants/tenant-a/assemblies/assembly-demo/sessions/" + sessionId + "/intents",
                    """
                    {
                      "tenantId": "tenant-a",
                      "assemblyId": "assembly-demo",
                      "sessionId": "%s",
                      "baseRevision": 0,
                      "type": "ADD_COMPONENT",
                      "collaboratorId": "alice",
                      "collaboratorName": "Alice",
                      "catalogEntryId": "com.unfurl:validation-service:1.1.0"
                    }
                    """.formatted(sessionId));
            assertThat(intent.statusCode()).isEqualTo(200);
            assertThat(intent.body()).contains("\"status\":\"VALID\"");

            HttpResponse<String> projection = get(
                    server,
                    "/studio/tenants/tenant-a/assemblies/assembly-demo/dynamic-dcp?sessionId=" + sessionId);

            assertThat(projection.statusCode()).isEqualTo(200);
            assertThat(projection.body())
                    .contains("\"catalogEntryId\":\"com.unfurl:validation-service:1.1.0\"")
                    .doesNotContain("\"catalogEntryId\":\"com.unfurl:storage-s3:1.2.0\"");
        }
    }

    /**
     * Compiles an admitted component and serves the compiled contract. Only a component admitted from its jar can be
     * compiled; built-in display entries cannot (DCP HLD-C §3.10).
     */
    @Test
    void servesCompiledExportArtifactContent() throws Exception {
        StudioCatalogService service = StudioTestCatalog.service();
        assertThat(service.admit("tenant-a", new StudioCatalogAdmissionRequest("assembly-demo", List.of(
                new StudioComponentArtifactDraft("validation.jar", "", "",
                        jarBase64(manifest("validation-service", "validate.order")))))).status())
                .isEqualTo("VERIFIED");
        StudioCreateDraftCompositionResponse created = service.createDraftSession(
                "tenant-a",
                "assembly-demo",
                new StudioCreateDraftCompositionRequest(
                        "tenant-a",
                        "assembly-demo",
                        "sha256:catalog",
                        "",
                        "trust-prod",
                        "",
                        "alice",
                        "Alice"));
        StudioIntentRequest intent = new StudioIntentRequest();
        intent.tenantId = "tenant-a";
        intent.assemblyId = "assembly-demo";
        intent.sessionId = created.session().sessionId();
        intent.baseRevision = 0;
        intent.type = "ADD_COMPONENT";
        intent.collaboratorId = "alice";
        intent.put("catalogEntryId", "uploaded:validation.jar");
        service.applyIntent("tenant-a", "assembly-demo", created.session().sessionId(), intent);
        StudioCompileDraftCandidateResponse compiled = service.compileCandidate(
                "tenant-a",
                "assembly-demo",
                created.session().sessionId(),
                new StudioCompileDraftCandidateRequest(
                        "tenant-a",
                        "assembly-demo",
                        created.session().sessionId(),
                        1,
                        false,
                        null));
        assertThat(compiled.status())
                .as(compiled.reason() + ": " + compiled.details())
                .isEqualTo("COMPILED");

        try (StudioServer server = started(service)) {
            HttpResponse<String> artifact = get(server, compiled.contractArtifact().url());

            assertThat(artifact.statusCode()).isEqualTo(200);
            assertThat(artifact.headers().firstValue("Content-Type")).contains("application/yaml");
            assertThat(artifact.body())
                    .contains("providerCapability: assembly.aggregate")
                    .contains("childContractCount")
                    .doesNotContain("bindingPlan")
                    .doesNotContain("selections");
        }
    }

    /**
     * The P2a routes (LLD-fabric-studio-api, Contract diff and verification): contract-diff refuses a missing or
     * malformed revision and a malformed policy with 400, diffs the current record, and reports a request policy other
     * than the compile's as COMPILE_STALE; verify answers NOT_SIGNED for an unsigned compile and
     * COMPILE_RECORD_UNAVAILABLE for a revision with no record; the gateway tools answer PASS and GAP accordingly.
     */
    @Test
    void servesContractDiffAndVerifyRoutes() throws Exception {
        StudioCatalogService service = StudioTestCatalog.service();
        assertThat(service.admit("tenant-a", new StudioCatalogAdmissionRequest("assembly-demo", List.of(
                new StudioComponentArtifactDraft("validation.jar", "", "",
                        jarBase64(manifest("validation-service", "validate.order")))))).status())
                .isEqualTo("VERIFIED");
        StudioCreateDraftCompositionResponse created = service.createDraftSession("tenant-a", "assembly-demo",
                new StudioCreateDraftCompositionRequest("tenant-a", "assembly-demo", "sha256:catalog", "", "", "",
                        "alice", "Alice"));
        String sessionId = created.session().sessionId();
        addComponent(service, created.session(), "uploaded:validation.jar", 0);
        StudioCompileDraftCandidateResponse compiled = service.compileCandidate("tenant-a", "assembly-demo", sessionId,
                new StudioCompileDraftCandidateRequest("tenant-a", "assembly-demo", sessionId, 1, false, null));
        assertThat(compiled.status()).as(compiled.reason() + ": " + compiled.details()).isEqualTo("COMPILED");
        String session = "/studio/tenants/tenant-a/assemblies/assembly-demo/sessions/" + sessionId;
        ObjectMapper mapper = StudioJson.mapper();

        try (StudioServer server = started(service)) {
            HttpResponse<String> missing = get(server, session + "/contract-diff");
            assertThat(missing.statusCode()).isEqualTo(400);
            assertThat(missing.body()).contains("CONTRACT_DIFF_INVALID", "baseRevision is required");
            assertThat(get(server, session + "/contract-diff?baseRevision=one").statusCode()).isEqualTo(400);
            HttpResponse<String> badPolicy = get(server, session + "/contract-diff?baseRevision=1&deploymentPolicy="
                    + URLEncoder.encode("{not json", StandardCharsets.UTF_8));
            assertThat(badPolicy.statusCode()).isEqualTo(400);
            assertThat(badPolicy.body()).contains("DEPLOYMENT_POLICY_INVALID");

            JsonNode current = mapper.readTree(get(server, session + "/contract-diff?baseRevision=1").body());
            assertThat(current.path("available").asBoolean()).isTrue();
            assertThat(current.path("historical").asBoolean()).isFalse();
            assertThat(current.path("target").path("contractHash").asText())
                    .isEqualTo(compiled.compileRecord().contractHash());
            assertThat(current.path("diff").path("canonicalHashChanged").asBoolean()).isFalse();

            String otherPolicy = mapper.writeValueAsString(containerPolicy());
            JsonNode stale = mapper.readTree(get(server, session + "/contract-diff?baseRevision=1&deploymentPolicy="
                    + URLEncoder.encode(otherPolicy, StandardCharsets.UTF_8)).body());
            assertThat(stale.path("available").asBoolean()).isFalse();
            assertThat(stale.path("absentReason").path("code").asText()).isEqualTo("COMPILE_STALE");
            assertThat(stale.has("diff")).isFalse();

            JsonNode unsigned = mapper.readTree(post(server, session + "/verify", "").body());
            assertThat(unsigned.path("absentReason").path("code").asText()).isEqualTo("NOT_SIGNED");
            JsonNode noRecord = mapper.readTree(post(server, session + "/verify", "{\"revision\":7}").body());
            assertThat(noRecord.path("absentReason").path("code").asText()).isEqualTo("COMPILE_RECORD_UNAVAILABLE");
            assertThat(noRecord.path("historical").asBoolean()).isTrue();

            // P2d: deployment environments (revision-checked, every problem named) and the emit-plan route and tool.
            String environments = "/studio/tenants/tenant-a/deployment-environments";
            String localBody = "{\"expectedRevision\":%d,\"target\":{\"kind\":\"local-compose\",\"environment\":\"local\"},"
                    + "\"bindings\":{\"timeoutMs\":45000}}";
            HttpResponse<String> createdEnvironment = put(server, environments + "/local", localBody.formatted(0));
            assertThat(createdEnvironment.statusCode()).as(createdEnvironment.body()).isEqualTo(200);
            assertThat(mapper.readTree(createdEnvironment.body()).path("revision").asLong()).isEqualTo(1);
            assertThat(mapper.readTree(get(server, environments).body()).get(0).path("name").asText()).isEqualTo("local");
            HttpResponse<String> conflict = put(server, environments + "/local", localBody.formatted(0));
            assertThat(conflict.statusCode()).isEqualTo(409);
            assertThat(mapper.readTree(conflict.body()).path("currentRevision").asLong()).isEqualTo(1);
            HttpResponse<String> invalid = put(server, environments + "/Bad_Name",
                    "{\"expectedRevision\":0,\"target\":{\"kind\":\"nomad\"},\"bindings\":{\"timeoutMs\":-1}}");
            assertThat(invalid.statusCode()).isEqualTo(400);
            assertThat(mapper.readTree(invalid.body()).path("code").asText()).isEqualTo("ENVIRONMENT_INVALID");
            assertThat(mapper.readTree(invalid.body()).path("problems").findValuesAsText("path"))
                    .contains("name", "target.kind", "bindings.timeoutMs");
            assertThat(get(server, environments + "/staging").statusCode()).isEqualTo(404);
            assertThat(get(server, environments + "/local/deployments").body()).contains("DEPLOYMENT_STORAGE_REQUIRED");
            JsonNode capabilities = mapper.readTree(get(server, environments + "/local/capabilities").body());
            assertThat(capabilities.path("descriptor").path("kind").asText()).isEqualTo("local-compose");
            assertThat(capabilities.path("descriptor").path("actions").toString()).contains("APPLY");
            assertThat(post(server, session + "/deployments", "{\"environment\":\"local\",\"operationId\":\""
                    + java.util.UUID.randomUUID() + "\",\"contractHash\":\"stale\",\"environmentHash\":\"stale\"}").statusCode()).isEqualTo(400);
            String emitPlan = session + "/emit-plan?environment=";
            JsonNode unknownEnvironment = mapper.readTree(get(server, emitPlan + "staging").body());
            assertThat(unknownEnvironment.path("absentReason").path("code").asText()).isEqualTo("ENVIRONMENT_UNKNOWN");
            JsonNode unsignedPlan = mapper.readTree(get(server, emitPlan + "local").body());
            assertThat(unsignedPlan.path("available").asBoolean()).isFalse();
            assertThat(unsignedPlan.path("absentReason").path("code").asText()).isEqualTo("NOT_SIGNED");
            assertThat(unsignedPlan.path("environmentRevision").asLong()).isEqualTo(1);
            assertThat(unsignedPlan.path("provenance").path("contractHash").asText())
                    .isEqualTo(compiled.compileRecord().contractHash());
            assertThat(get(server, session + "/emit-plan").statusCode()).as("an environment is required").isEqualTo(400);
            JsonNode planTool = mapper.readTree(post(server, "/studio/tools/fabric.emit-plan-preview",
                    "{\"arguments\":{\"tenantId\":\"tenant-a\",\"assemblyId\":\"assembly-demo\",\"sessionId\":\""
                            + sessionId + "\",\"environment\":\"local\"}}").body());
            assertThat(planTool.path("output").path("status").asText()).isEqualTo("GAP");
            assertThat(planTool.path("output").path("response").path("absentReason").path("code").asText())
                    .isEqualTo("NOT_SIGNED");
            assertThat(delete(server, environments + "/local?expectedRevision=2").statusCode()).isEqualTo(409);
            assertThat(delete(server, environments + "/local?expectedRevision=1").statusCode()).isEqualTo(204);

            // P2c: the overlay route, its refusals, and the overlay tool.
            String overlays = "/studio/tenants/tenant-a/assemblies/assembly-demo/overlays/";
            JsonNode compliance = mapper.readTree(get(server, overlays + "compliance?view=flow&sessionId=" + sessionId).body());
            assertThat(compliance.path("overlay").asText()).isEqualTo("compliance");
            assertThat(compliance.path("available").asBoolean()).isTrue();
            assertThat(compliance.path("findings").get(0).path("label").asText()).isEqualTo("Trust policy");
            HttpResponse<String> resilience = get(server, overlays + "resilience?view=flow&sessionId=" + sessionId);
            assertThat(resilience.statusCode()).as(resilience.body()).isEqualTo(200);
            assertThat(mapper.readTree(resilience.body()).path("overlay").asText()).isEqualTo("resilience");
            HttpResponse<String> unknown = get(server, overlays + "cost?view=flow&sessionId=" + sessionId);
            assertThat(unknown.statusCode()).isEqualTo(400);
            assertThat(unknown.body()).contains("OVERLAY_UNKNOWN");
            JsonNode security = mapper.readTree(post(server, "/studio/tools/fabric.overlay-annotate",
                    "{\"arguments\":{\"tenantId\":\"tenant-a\",\"assemblyId\":\"assembly-demo\",\"sessionId\":\""
                            + sessionId + "\",\"overlay\":\"security\",\"view\":\"flow\"}}").body());
            assertThat(security.path("output").path("status").asText()).isEqualTo("PASS");
            assertThat(security.path("output").path("response").path("absentReason").path("code").asText())
                    .isEqualTo("NO_AUTH_PORTS_DECLARED");

            // P2b: the view route, its refusals, and the view tool.
            String views = "/studio/tenants/tenant-a/assemblies/assembly-demo/views/";
            JsonNode topology = mapper.readTree(get(server, views + "topology?sessionId=" + sessionId).body());
            assertThat(topology.path("view").asText()).isEqualTo("topology");
            assertThat(topology.path("transports").path("available").asBoolean()).isTrue();
            assertThat(topology.has("ownedState")).as("only the requested view's sections").isFalse();
            HttpResponse<String> unknownView = get(server, views + "overlays?sessionId=" + sessionId);
            assertThat(unknownView.statusCode()).isEqualTo(400);
            assertThat(unknownView.body()).contains("VIEW_UNKNOWN");
            assertThat(get(server, views + "flow").statusCode()).as("a view needs a session").isEqualTo(400);
            JsonNode viewTool = mapper.readTree(post(server, "/studio/tools/fabric.view-project",
                    "{\"arguments\":{\"tenantId\":\"tenant-a\",\"assemblyId\":\"assembly-demo\",\"sessionId\":\""
                            + sessionId + "\",\"view\":\"runtime\"}}").body());
            assertThat(viewTool.path("output").path("status").asText()).isEqualTo("PASS");
            assertThat(viewTool.path("output").path("response").path("monitoring").path("absentReason").path("code").asText())
                    .isEqualTo("NO_MONITORING_DECLARED");

            JsonNode diffTool = mapper.readTree(post(server, "/studio/tools/fabric.contract-diff",
                    "{\"arguments\":{\"tenantId\":\"tenant-a\",\"assemblyId\":\"assembly-demo\",\"sessionId\":\""
                            + sessionId + "\",\"baseRevision\":1}}").body());
            assertThat(diffTool.path("output").path("status").asText()).isEqualTo("PASS");
            JsonNode verifyTool = mapper.readTree(post(server, "/studio/tools/fabric.contract-verify",
                    "{\"arguments\":{\"tenantId\":\"tenant-a\",\"assemblyId\":\"assembly-demo\",\"sessionId\":\""
                            + sessionId + "\"}}").body());
            assertThat(verifyTool.path("output").path("status").asText()).isEqualTo("GAP");
        }
    }

    @Test
    void servesCollaborativeSessionsAndVerifiedAssetContent(@TempDir Path dir) throws Exception {
        // Real component jars and a package visual whose model bytes are a real file (StudioTestCatalog).
        StudioTestCatalog.writeInto(dir);

        try (StudioServer server = started(new StudioCatalogService(null, dir))) {
            HttpResponse<String> created = post(server, "/studio/tenants/tenant-a/assemblies/assembly-demo/sessions", """
                    {
                      "baseCatalogHash": "sha256:catalog",
                      "needsId": "needs-checkout",
                      "initialCandidateId": "cand-initial",
                      "collaboratorId": "alice",
                      "collaboratorName": "Alice"
                    }
                    """);
            assertThat(created.statusCode()).isEqualTo(200);
            StudioCreateDraftCompositionResponse createdBody = StudioJson.mapper()
                    .readValue(created.body(), StudioCreateDraftCompositionResponse.class);

            HttpResponse<String> intent = post(
                    server,
                    "/studio/tenants/tenant-a/assemblies/assembly-demo/sessions/"
                            + createdBody.session().sessionId()
                            + "/intents",
                    """
                    {
                      "tenantId": "tenant-a",
                      "assemblyId": "assembly-demo",
                      "sessionId": "%s",
                      "baseRevision": 0,
                      "type": "REPLACE_COMPONENT",
                      "collaboratorId": "bob",
                      "collaboratorName": "Bob",
                      "newCatalogEntryId": "com.unfurl:validation-service:1.1.0"
                    }
                    """.formatted(createdBody.session().sessionId()));
            assertThat(intent.statusCode()).isEqualTo(200);
            assertThat(intent.body())
                    .contains("\"status\":\"VALID\"")
                    .contains("\"newRevision\":1")
                    .contains("\"collaboratorId\":\"bob\"");

            HttpResponse<String> stale = post(
                    server,
                    "/studio/tenants/tenant-a/assemblies/assembly-demo/sessions/"
                            + createdBody.session().sessionId()
                            + "/intents",
                    """
                    {
                      "tenantId": "tenant-a",
                      "assemblyId": "assembly-demo",
                      "sessionId": "%s",
                      "baseRevision": 0,
                      "type": "CONNECT",
                      "collaboratorId": "alice"
                    }
                    """.formatted(createdBody.session().sessionId()));
            assertThat(stale.body())
                    .contains("\"status\":\"STALE_REVISION\"")
                    .contains("\"expectedRevision\":1")
                    .contains("\"receivedRevision\":0");

            HttpResponse<String> events = get(
                    server,
                    "/studio/tenants/tenant-a/assemblies/assembly-demo/sessions/"
                            + createdBody.session().sessionId()
                            + "/events?once=true");
            assertThat(events.statusCode()).isEqualTo(200);
            assertThat(events.headers().firstValue("Content-Type"))
                    .hasValueSatisfying(contentType -> assertThat(contentType).contains("text/event-stream"));
            assertThat(events.body())
                    .contains("retry: 3000")
                    .contains("event: session")
                    .contains("\"eventId\":\"" + createdBody.session().sessionId() + ":1\"")
                    .contains("\"sceneRevision\":1");

            HttpResponse<String> metadata = get(server, "/studio/tenants/tenant-a/assets/validation-service-model");
            StudioVisualAsset visualAsset = StudioJson.mapper().readValue(metadata.body(), StudioVisualAsset.class);
            HttpResponse<byte[]> content = HttpClient.newHttpClient().send(
                    HttpRequest.newBuilder(uri(server, "/studio/tenants/tenant-a/assets/validation-service-model/content?sha256=" + visualAsset.sha256()))
                            .GET()
                            .build(),
                    HttpResponse.BodyHandlers.ofByteArray());

            assertThat(content.statusCode()).isEqualTo(200);
            assertThat(content.headers().firstValue("Content-Type")).contains("model/gltf-binary");
            assertThat(new String(content.body(), StandardCharsets.UTF_8))
                    .isEqualTo("glTF model bytes for validation-service");
        }
    }

    /**
     * Regression test: keeps a live session event stream open while sending other tenant
     * requests, proving the server executor prevents SSE from starving intent/catalog work.
     */
    @Test
    void liveSessionEventsDoNotBlockConcurrentTenantRequests() throws Exception {
        try (StudioServer server = started()) {
            HttpClient client = HttpClient.newHttpClient();
            HttpResponse<String> created = post(server, "/studio/tenants/tenant-a/assemblies/assembly-demo/sessions", """
                    {
                      "baseCatalogHash": "sha256:catalog",
                      "needsId": "needs-checkout"
                    }
                    """);
            StudioCreateDraftCompositionResponse createdBody = StudioJson.mapper()
                    .readValue(created.body(), StudioCreateDraftCompositionResponse.class);
            String sessionPath = "/studio/tenants/tenant-a/assemblies/assembly-demo/sessions/"
                    + createdBody.session().sessionId();
            var eventsFuture = client.sendAsync(
                    HttpRequest.newBuilder(uri(server, sessionPath + "/events"))
                            .timeout(Duration.ofSeconds(5))
                            .GET()
                            .build(),
                    HttpResponse.BodyHandlers.ofInputStream());
            HttpResponse<InputStream> events = eventsFuture.get(5, TimeUnit.SECONDS);
            assertThat(events.statusCode()).isEqualTo(200);
            assertThat(events.headers().firstValue("Content-Type"))
                    .hasValueSatisfying(contentType -> assertThat(contentType).contains("text/event-stream"));

            try (InputStream ignored = events.body()) {
                HttpResponse<String> intent = client.send(
                        HttpRequest.newBuilder(uri(server, sessionPath + "/intents"))
                                .timeout(Duration.ofSeconds(5))
                                .header("Content-Type", "application/json")
                                .POST(HttpRequest.BodyPublishers.ofString("""
                                        {
                                          "tenantId": "tenant-a",
                                          "assemblyId": "assembly-demo",
                                          "sessionId": "%s",
                                          "baseRevision": 0,
                                          "type": "ADD_COMPONENT",
                                          "catalogEntryId": "com.unfurl:validation-service:1.1.0"
                                        }
                                        """.formatted(createdBody.session().sessionId())))
                                .build(),
                        HttpResponse.BodyHandlers.ofString());
                assertThat(intent.statusCode()).isEqualTo(200);
                assertThat(intent.body())
                        .contains("\"status\":\"VALID\"")
                        .contains("\"newRevision\":1");

                HttpResponse<String> candidates = client.send(
                        HttpRequest.newBuilder(uri(
                                        server,
                                        "/studio/tenants/tenant-a/assemblies/assembly-demo/dynamic-dcp/connection-candidates"
                                                + "?catalogEntryId=com.unfurl%3Avalidation-service%3A1.1.0"))
                                .timeout(Duration.ofSeconds(5))
                                .GET()
                                .build(),
                        HttpResponse.BodyHandlers.ofString());
                assertThat(candidates.statusCode()).isEqualTo(200);
                assertThat(candidates.body()).contains("\"catalogEntryId\":\"com.unfurl:validation-service:1.1.0\"");
            } finally {
                eventsFuture.cancel(true);
            }
        }
    }

    @Test
    void servesAuthoringConverseAndReturnedIntentAppliesThroughDraftPath() throws Exception {
        try (StudioServer server = started()) {
            HttpResponse<String> created = post(server, "/studio/tenants/tenant-a/assemblies/assembly-demo/sessions", """
                    {
                      "baseCatalogHash": "sha256:catalog",
                      "needsId": "needs-checkout"
                    }
                    """);
            StudioCreateDraftCompositionResponse createdBody = StudioJson.mapper()
                    .readValue(created.body(), StudioCreateDraftCompositionResponse.class);

            HttpResponse<String> proposal = post(server, "/studio/authoring/converse", """
                    {
                      "tenantId": "tenant-a",
                      "assemblyId": "assembly-demo",
                      "sessionId": "%s",
                      "conversation": [],
                      "userMessage": "Build a validation service for checkout payments"
                    }
                    """.formatted(createdBody.session().sessionId()));

            assertThat(proposal.statusCode()).isEqualTo(200);
            assertThat(proposal.body())
                    .contains("\"kind\":\"proposal\"")
                    .contains("\"catalogEntryId\":\"com.unfurl:validation-service:1.1.0\"")
                    .doesNotContain("apiKey", "providerKey", "modelProvider");

            StudioAuthoringConverseResponse response = StudioJson.mapper()
                    .readValue(proposal.body(), StudioAuthoringConverseResponse.class);
            assertThat(response.proposal()).isNotNull();
            assertThat(response.proposal().intents()).hasSize(1);

            String applyBody = StudioJson.mapper().writeValueAsString(response.proposal().intents().get(0))
                    .replaceFirst("\\{", """
                            {
                              "tenantId": "tenant-a",
                              "assemblyId": "assembly-demo",
                              "sessionId": "%s",
                              "baseRevision": 0,
                            """.formatted(createdBody.session().sessionId()));
            HttpResponse<String> applied = post(
                    server,
                    "/studio/tenants/tenant-a/assemblies/assembly-demo/sessions/"
                            + createdBody.session().sessionId()
                            + "/intents",
                    applyBody);

            assertThat(applied.statusCode()).isEqualTo(200);
            assertThat(applied.body())
                    .contains("\"status\":\"VALID\"")
                    .contains("\"newRevision\":1");

            HttpResponse<String> clarify = post(server, "/studio/authoring/converse", """
                    {
                      "tenantId": "tenant-a",
                      "assemblyId": "assembly-demo",
                      "userMessage": "Build"
                    }
                    """);
            assertThat(clarify.body()).contains("\"kind\":\"clarify\"", "\"questions\"");

            HttpResponse<String> gap = post(server, "/studio/authoring/converse", """
                    {
                      "tenantId": "tenant-a",
                      "assemblyId": "assembly-demo",
                      "userMessage": "Build an uncatalogued capability"
                    }
                    """);
            assertThat(gap.body()).contains("\"kind\":\"gap\"", "uncatalogued.capability");
        }
    }

    /**
     * Regression test: Foundry HTTP tools can call Studio through the canonical
     * `/studio/tools/{toolName}` gateway and still hit the same governed Studio
     * service paths as the UI.
     */
    @Test
    void servesFoundryCompatibleStudioToolGateway() throws Exception {
        try (StudioServer server = started()) {
            HttpResponse<String> catalogGap = post(server, "/studio/tools/fabric.catalog-verify", """
                    {
                      "callId": "catalog-gap",
                      "arguments": {
                        "tenantId": "tenant-a",
                        "requiredCapabilities": ["validate.payment", "missing.capability"]
                      }
                    }
                    """);
            assertThat(catalogGap.statusCode()).isEqualTo(200);
            assertThat(catalogGap.body())
                    .contains("\"success\":true")
                    .contains("\"status\":\"GAP\"")
                    .contains("missing.capability");

            HttpResponse<String> catalogQuery = post(server, "/studio/tools/fabric.catalog-query", """
                    {
                      "callId": "catalog-query",
                      "arguments": {
                        "tenantId": "tenant-a",
                        "capability": "validate.payment",
                        "includeDetails": true
                      }
                    }
                    """);
            assertThat(catalogQuery.statusCode()).isEqualTo(200);
            assertThat(catalogQuery.body())
                    .contains("\"success\":true")
                    .contains("\"status\":\"PASS\"")
                    .contains("\"providersByCapability\"")
                    .contains("validate.payment")
                    .contains("\"catalogEntryIds\"");

            HttpResponse<String> fileList = post(server, "/studio/tools/fabric.file-list", """
                    {
                      "callId": "catalog-files",
                      "arguments": {
                        "tenantId": "tenant-a",
                        "fileType": "CATALOG"
                      }
                    }
                    """);
            assertThat(fileList.statusCode()).isEqualTo(200);
            assertThat(fileList.body())
                    .contains("\"success\":true")
                    .contains("\"status\":\"PASS\"")
                    .contains("\"fileType\":\"CATALOG\"");

            // Only a component admitted from its jar can be composed and compiled (DCP HLD-C §3.10).
            HttpResponse<String> admitted = post(server, "/studio/tenants/tenant-a/catalog/admissions", """
                    {
                      "assemblyId": "assembly-tools",
                      "artifacts": [
                        {
                          "fileName": "validation.jar",
                          "artifactBase64": "%s"
                        }
                      ]
                    }
                    """.formatted(jarBase64(manifest("validation-service", "validate.payment"))));
            assertThat(admitted.statusCode()).isEqualTo(200);
            assertThat(admitted.body()).contains("\"status\":\"VERIFIED\"");

            HttpResponse<String> assembly = post(server, "/studio/tools/fabric.assembly-create", """
                    {
                      "callId": "assembly",
                      "arguments": {
                        "tenantId": "tenant-a",
                        "request": {
                          "assemblyId": "assembly-tools",
                          "targetApplicationName": "Tool Gateway",
                          "defaultDeploymentTarget": "local-compose"
                        }
                      }
                    }
                    """);
            assertThat(assembly.statusCode()).isEqualTo(200);
            assertThat(assembly.body()).contains("\"status\":\"PASS\"", "assembly-tools");

            HttpResponse<String> session = post(server, "/studio/tools/fabric.session-start", """
                    {
                      "callId": "session",
                      "arguments": {
                        "tenantId": "tenant-a",
                        "assemblyId": "assembly-tools",
                        "request": {
                          "baseCatalogHash": "sha256:catalog",
                          "needsId": "",
                          "collaboratorId": "alice",
                          "collaboratorName": "Alice"
                        }
                      }
                    }
                    """);
            assertThat(session.statusCode()).isEqualTo(200);
            StudioToolCallResult sessionResult = StudioJson.mapper()
                    .readValue(session.body(), StudioToolCallResult.class);
            String sessionId = sessionId(sessionResult);
            assertThat(sessionId).startsWith("studio-session-");
            assertThat(session.body()).contains("\"catalogFileId\"", "\"catalogFile\"");

            HttpResponse<String> history = post(server, "/studio/tools/fabric.session-history", """
                    {
                      "callId": "history",
                      "arguments": {
                        "tenantId": "tenant-a",
                        "assemblyId": "assembly-tools"
                      }
                    }
                    """);
            assertThat(history.statusCode()).isEqualTo(200);
            assertThat(history.body())
                    .contains("\"success\":true")
                    .contains("\"status\":\"PASS\"")
                    .contains(sessionId);

            HttpResponse<String> intent = post(server, "/studio/tools/fabric.session-intent-apply", """
                    {
                      "callId": "intent",
                      "arguments": {
                        "tenantId": "tenant-a",
                        "assemblyId": "assembly-tools",
                        "sessionId": "%s",
                        "request": {
                          "tenantId": "tenant-a",
                          "assemblyId": "assembly-tools",
                          "sessionId": "%s",
                          "baseRevision": 0,
                          "type": "ADD_COMPONENT",
                          "collaboratorId": "alice",
                          "catalogEntryId": "uploaded:validation.jar"
                        }
                      }
                    }
                    """.formatted(sessionId, sessionId));
            assertThat(intent.statusCode()).isEqualTo(200);
            assertThat(intent.body()).contains("\"status\":\"PASS\"", "\"status\":\"VALID\"");

            HttpResponse<String> projection = post(server, "/studio/tools/fabric.dynamic-dcp-project", """
                    {
                      "callId": "projection",
                      "arguments": {
                        "tenantId": "tenant-a",
                        "assemblyId": "assembly-tools",
                        "sessionId": "%s"
                      }
                    }
                    """.formatted(sessionId));
            assertThat(projection.statusCode()).isEqualTo(200);
            assertThat(projection.body())
                    .contains("\"status\":\"PASS\"")
                    .contains("\"catalogEntryId\":\"uploaded:validation.jar\"")
                    .doesNotContain("\"catalogEntryId\":\"com.unfurl:storage-s3:1.2.0\"");

            HttpResponse<String> compiled = post(server, "/studio/tools/fabric.candidate-compile", """
                    {
                      "callId": "compile",
                      "arguments": {
                        "tenantId": "tenant-a",
                        "assemblyId": "assembly-tools",
                        "sessionId": "%s",
                        "request": {
                          "tenantId": "tenant-a",
                          "assemblyId": "assembly-tools",
                          "sessionId": "%s",
                          "expectedRevision": 1,
                          "sign": false
                        }
                      }
                    }
                    """.formatted(sessionId, sessionId));
            assertThat(compiled.statusCode()).isEqualTo(200);
            assertThat(compiled.body()).contains("\"status\":\"PASS\"", "\"status\":\"COMPILED\"");
            StudioToolCallResult compileResult = StudioJson.mapper()
                    .readValue(compiled.body(), StudioToolCallResult.class);
            Map<?, ?> contractArtifact = contractArtifact(compileResult);

            HttpResponse<String> downloaded = post(server, "/studio/tools/fabric.export-download", """
                    {
                      "callId": "download",
                      "arguments": {
                        "tenantId": "tenant-a",
                        "artifactId": "%s",
                        "sha256": "%s"
                      }
                    }
                    """.formatted(contractArtifact.get("artifactId"), contractArtifact.get("sha256")));
            assertThat(downloaded.statusCode()).isEqualTo(200);
            assertThat(downloaded.body())
                    .contains("\"status\":\"PASS\"")
                    .contains("\"contentBase64\"")
                    .contains("\"sha256\":\"" + contractArtifact.get("sha256") + "\"");
        }
    }

    /**
     * Regression test: Flowfoundry Step 2 can hand the authoring agent only the
     * Step 1 inventory path, and the Studio tool gateway expands that inventory
     * into canonical catalog admission drafts before writing the run artifact.
     */
    @Test
    void catalogAdmitToolAcceptsArtifactInventoryPath(@TempDir Path dir) throws Exception {
        Path catalog = dir.resolve("catalog");
        writeCatalogJar(catalog, "agent.jar", "authoring-agent", "agent.run");
        Path inventory = dir.resolve("step-01-artifact-inventory.json");
        Files.writeString(inventory, """
                {
                  "artifacts": [
                    {
                      "path": %s,
                      "exists": true,
                      "sha256": "%s"
                    }
                  ]
                }
                """.formatted(jsonString(catalog.resolve("agent.jar").toString()),
                        "sha256:" + java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                                .digest(Files.readAllBytes(catalog.resolve("agent.jar"))))), StandardCharsets.UTF_8);
        Path outputPath = dir.resolve("step-02-catalog-admission-response.json");

        try (StudioServer server = started()) {
            HttpResponse<String> admitted = post(server, "/studio/tools/fabric.catalog-admit", """
                    {
                      "callId": "step-02-catalog-admit",
                      "arguments": {
                        "tenantId": "tenant-inventory",
                        "assemblyId": "assembly-tools",
                        "artifactInventoryPath": %s,
                        "outputPath": %s
                      }
                    }
                    """.formatted(jsonString(inventory.toString()), jsonString(outputPath.toString())));

            assertThat(admitted.statusCode()).isEqualTo(200);
            StudioToolCallResult result = StudioJson.mapper()
                    .readValue(admitted.body(), StudioToolCallResult.class);
            assertThat(result.success()).isTrue();
            assertThat(result.output()).containsEntry("status", "PASS");
            assertThat(result.output()).containsKey("artifact");
            assertThat(Files.isRegularFile(outputPath)).isTrue();

            StudioCatalogAdmissionResponse response = StudioJson.mapper()
                    .readValue(outputPath.toFile(), StudioCatalogAdmissionResponse.class);
            assertThat(response.status()).isEqualTo("VERIFIED");
            assertThat(response.catalog().entries())
                    .extracting(StudioVisualCatalogEntry::catalogEntryId)
                    .contains("uploaded:agent.jar");
        }
    }

    /**
     * Regression test: every Studio tool gateway PASS/GAP response can be
     * hash-pinned to a run artifact so Flow runbook nodes hand state to the
     * next step through files instead of authoring-agent conversation text.
     */
    @Test
    void studioToolGatewayWritesOutputPathForVerificationTools(@TempDir Path dir) throws Exception {
        Path outputPath = dir.resolve("step-03-capability-verification.json");

        try (StudioServer server = started()) {
            HttpResponse<String> verified = post(server, "/studio/tools/fabric.catalog-verify", """
                    {
                      "callId": "step-03-catalog-verify",
                      "arguments": {
                        "tenantId": "tenant-a",
                        "requiredCapabilities": ["validate.payment", "missing.capability"],
                        "outputPath": %s
                      }
                    }
                    """.formatted(jsonString(outputPath.toString())));

            assertThat(verified.statusCode()).isEqualTo(200);
            StudioToolCallResult result = StudioJson.mapper()
                    .readValue(verified.body(), StudioToolCallResult.class);
            assertThat(result.success()).isTrue();
            assertThat(result.output()).containsEntry("status", "GAP");
            assertThat(result.output()).containsKey("artifact");
            assertThat(Files.isRegularFile(outputPath)).isTrue();
            Map<?, ?> artifact = StudioJson.mapper().readValue(outputPath.toFile(), Map.class);
            assertThat(artifact.get("status")).isEqualTo("GAP");
            assertThat(artifact.get("tool")).isEqualTo("fabric.catalog-verify");
            assertThat(artifact.toString()).contains("missing.capability");
        }
    }

    /**
     * Regression test: local runbook tools return GAP plus clarification
     * questions when Flow cannot safely execute the next phase without operator
     * input.
     */
    @Test
    void deploymentRunnerToolsReturnClarificationQuestionsForMissingInputs(@TempDir Path dir) throws Exception {
        try (StudioServer server = started()) {
            HttpResponse<String> inventory = post(server, "/studio/tools/fabric.artifact-inventory",
                    toolCall("fabric.artifact-inventory", Map.of(
                            "files", List.of(Map.of(
                                    "path", dir.resolve("missing-flow.jar").toString(),
                                    "required", true)))));

            assertThat(inventory.statusCode()).isEqualTo(200);
            StudioToolCallResult result = StudioJson.mapper()
                    .readValue(inventory.body(), StudioToolCallResult.class);
            assertThat(result.success()).isTrue();
            assertThat(result.output()).containsEntry("status", "GAP");
            assertThat(result.output().get("questions").toString())
                    .contains("Provide or correct the local path");
        }
    }

    /**
     * Regression test: Flowfoundry Steps 13-17 can run through the Flow-callable
     * Studio gateway using real signed Step 12 artifacts, then stop before Docker
     * unless the operator explicitly selects a build mode.
     */
    @Test
    void deploymentRunnerToolsAssembleFlowfoundryExportArtifacts(@TempDir Path dir) throws Exception {
        KeyPair keys = generateStudioSigningKeyPair();
        Path privateKey = writePrivateKeyPem(dir, "studio-private.pem", keys);
        Path publicKey = writePublicKeyPem(dir, "studio-public.pem", keys);
        String previousPrivateKey = System.getProperty("unfurl.studio.signing.privateKey");
        String previousPublicKey = System.getProperty("unfurl.studio.signing.publicKey");
        try {
            System.setProperty("unfurl.studio.signing.privateKey", privateKey.toString());
            System.setProperty("unfurl.studio.signing.publicKey", publicKey.toString());

            StudioCatalogService service = flowfoundrySessionService(dir);
            StudioCreateDraftCompositionResponse created = flowfoundryDraftSession(service);
            addComponent(service, created.session(), "uploaded:flow.jar", 0);
            addComponent(service, created.session(), "uploaded:foundry.jar", 1);
            StudioToolGateway gateway = new StudioToolGateway(service, StudioJson.mapper());

            StudioToolCallResult compileResult = gateway.execute(toolRequest("fabric.candidate-compile", Map.of(
                    "tenantId", "tenant-a",
                    "assemblyId", "assembly-flow",
                    "sessionId", created.session().sessionId(),
                    "request", Map.of(
                            "tenantId", "tenant-a",
                            "assemblyId", "assembly-flow",
                            "sessionId", created.session().sessionId(),
                            "expectedRevision", 2,
                            "sign", true,
                            "deploymentPolicy", containerPolicy()))));
            assertThat(compileResult.success()).isTrue();
            assertThat(compileResult.output()).containsEntry("status", "PASS");

            Path exportDir = dir.resolve("exports");
            StudioToolCallResult downloadResult = gateway.execute(toolRequest("fabric.export-download-all", Map.of(
                    "tenantId", "tenant-a",
                    "compileResponse", compileResult.output(),
                    "outputDir", exportDir.toString())));
            assertThat(downloadResult.output()).containsEntry("status", "PASS");
            Path signedCompiled = exportDir.resolve("signed-compiled-contract.yaml");
            Path signedContract = exportDir.resolve("signed-contract.yaml");
            Path runtimeBundle = exportDir.resolve("dcp-runtime-bundle.zip");
            Path substrateProfile = exportDir.resolve("substrate-profile.yaml");
            assertThat(signedCompiled).isRegularFile();
            assertThat(signedContract).isRegularFile();
            assertThat(runtimeBundle).isRegularFile();
            assertThat(substrateProfile).isRegularFile();

            Path runtimeBinding = dir.resolve("step-14-runtime-binding.yaml");
            // Flow's base URL is given explicitly; Foundry's comes from the service its catalog block declares (§4.1).
            Path catalog = dir.resolve("catalog");
            Map<String, Object> flowBase = Map.of("urn:unfurl:test:flow", "http://flow:8080");
            StudioToolCallResult missingCatalog = gateway.execute(toolRequest("fabric.runtime-binding-generate", Map.of(
                    "signedCompiledContractPath", signedCompiled.toString(),
                    "runtimeBindingPath", runtimeBinding.toString(),
                    "serviceBaseUrls", flowBase)));
            assertThat(missingCatalog.output()).containsEntry("status", "GAP");
            assertThat(String.valueOf(missingCatalog.output())).contains("catalogPath");
            StudioToolCallResult bindingResult = gateway.execute(toolRequest("fabric.runtime-binding-generate", Map.of(
                    "signedCompiledContractPath", signedCompiled.toString(),
                    "runtimeBindingPath", runtimeBinding.toString(),
                    "catalogPath", catalog.toString(),
                    "serviceBaseUrls", flowBase)));
            assertThat(bindingResult.output()).containsEntry("status", "PASS");
            assertThat(runtimeBinding).isRegularFile();
            assertThat(Files.readString(runtimeBinding)).contains("runtime_binding_set",
                    "http://flow:8080/dcp/workflow.execute", "http://foundry:7979/dcp/agent.run");
            // disableBindings is the tool's --disable-binding (HLD-api-documentation-artifacts §4.4).
            Path disabledBinding = dir.resolve("disabled-runtime-binding.yaml");
            StudioToolCallResult disabledResult = gateway.execute(toolRequest("fabric.runtime-binding-generate", Map.of(
                    "signedCompiledContractPath", signedCompiled.toString(),
                    "runtimeBindingPath", disabledBinding.toString(),
                    "catalogPath", catalog.toString(),
                    "serviceBaseUrls", flowBase,
                    "disableBindings", List.of("urn:unfurl:test:flow#workflow.execute"))));
            assertThat(disabledResult.output()).containsEntry("status", "PASS");
            assertThat(Files.readString(disabledBinding)).contains("enabled: false");
            StudioToolCallResult malformedDisable = gateway.execute(toolRequest("fabric.runtime-binding-generate", Map.of(
                    "signedCompiledContractPath", signedCompiled.toString(),
                    "runtimeBindingPath", dir.resolve("malformed-disable.yaml").toString(),
                    "catalogPath", catalog.toString(),
                    "serviceBaseUrls", flowBase,
                    "disableBindings", List.of("workflow.execute"))));
            assertThat(malformedDisable.output()).containsEntry("status", "GAP");
            assertThat(String.valueOf(malformedDisable.output())).contains("BINDING_DISABLE_INVALID");
            // Step 18 (HLD-api-documentation-artifacts §6): the fixtures ship no schemas, so the check names both gaps;
            // marking everything private passes. It writes its report and no binding.
            Path checkReport = dir.resolve("step-18-documentation-check-report.json");
            StudioToolCallResult check = gateway.execute(toolRequest("fabric.documentation-check", Map.of(
                    "signedCompiledContractPath", signedCompiled.toString(),
                    "catalogPath", catalog.toString(),
                    "serviceBaseUrls", flowBase,
                    "reportPath", checkReport.toString())));
            assertThat(check.output()).containsEntry("status", "GAP");
            assertThat(String.valueOf(check.output())).contains("workflow.execute", "agent.run");
            assertThat(Files.readString(checkReport)).contains("\"status\" : \"GAP\"");
            StudioToolCallResult privateCheck = gateway.execute(toolRequest("fabric.documentation-check", Map.of(
                    "signedCompiledContractPath", signedCompiled.toString(),
                    "catalogPath", catalog.toString(),
                    "serviceBaseUrls", flowBase,
                    "documentationVisibilityDefault", "private",
                    "reportPath", checkReport.toString())));
            assertThat(privateCheck.output()).containsEntry("status", "PASS");
            // HLD-needs-driven-identity §6: identity follows the needs, not the environment. This composition's needs do not
            // require identity-context, so a production binding needs no identity, and an identity object is refused rather
            // than silently dropped.
            Path productionBinding = dir.resolve("step-14-runtime-binding-production.yaml");
            StudioToolCallResult productionResult = gateway.execute(toolRequest("fabric.runtime-binding-generate", Map.of(
                    "signedCompiledContractPath", signedCompiled.toString(),
                    "runtimeBindingPath", productionBinding.toString(),
                    "catalogPath", catalog.toString(),
                    "serviceBaseUrls", flowBase,
                    "environment", "production")));
            assertThat(productionResult.output()).containsEntry("status", "PASS");
            assertThat(productionBinding).isRegularFile();
            Path strayBinding = dir.resolve("step-14-runtime-binding-stray-identity.yaml");
            StudioToolCallResult strayIdentity = gateway.execute(toolRequest("fabric.runtime-binding-generate", Map.of(
                    "signedCompiledContractPath", signedCompiled.toString(),
                    "runtimeBindingPath", strayBinding.toString(),
                    "catalogPath", catalog.toString(),
                    "serviceBaseUrls", flowBase,
                    "identity", Map.of("issuer", "https://idp.example.com/realms/tenant-a"))));
            assertThat(strayIdentity.output()).containsEntry("status", "GAP");
            assertThat(String.valueOf(strayIdentity.output())).contains("no identity-context contract");
            assertThat(strayBinding).doesNotExist();

            Path foundrySource = writeFoundryDeploymentSource(dir);
            Path foundryRoot = dir.resolve("foundry-root");
            StudioToolCallResult foundryResult = gateway.execute(toolRequest("fabric.foundry-root-assemble", Map.of(
                    "outputDir", foundryRoot.toString(),
                    "foundrySourceRoot", foundrySource.toString(),
                    "signedContractPath", signedContract.toString(),
                    "runtimeBindingPath", runtimeBinding.toString(),
                    "signedCompiledContractPath", signedCompiled.toString())));
            assertThat(foundryResult.output()).containsEntry("status", "PASS");
            assertThat(foundryRoot.resolve("runtime-binding.yaml")).isRegularFile();

            Path workflows = writeFlowWorkflowSource(dir);
            Path trustKeys = dir.resolve("trust-keys");
            Files.createDirectories(trustKeys);
            Files.copy(publicKey, trustKeys.resolve("studio-public.pem"));
            Path flowRoot = dir.resolve("flow-root");
            StudioToolCallResult flowResult = gateway.execute(toolRequest("fabric.flow-root-assemble", Map.of(
                    "outputDir", flowRoot.toString(),
                    "signedContractPath", signedContract.toString(),
                    "signedCompiledContractPath", signedCompiled.toString(),
                    "runtimeBindingPath", runtimeBinding.toString(),
                    "substrateProfilePath", substrateProfile.toString(),
                    "dcpRuntimeBundlePath", runtimeBundle.toString(),
                    "flowWorkflowsPath", workflows.toString(),
                    "trustKeysPath", trustKeys.toString())));
            assertThat(flowResult.output()).containsEntry("status", "PASS");
            assertThat(flowRoot.resolve("profiles/flow-runtime-profile.yaml")).isRegularFile();

            StudioToolCallResult imageResult = gateway.execute(toolRequest("fabric.container-image-build", Map.of(
                    "buildMode", "PLAN_ONLY",
                    "flowRootPath", flowRoot.toString(),
                    "foundryRootPath", foundryRoot.toString())));
            assertThat(imageResult.output())
                    .containsEntry("status", "PASS")
                    .containsEntry("built", false);
        } finally {
            restoreSystemProperty("unfurl.studio.signing.privateKey", previousPrivateKey);
            restoreSystemProperty("unfurl.studio.signing.publicKey", previousPublicKey);
        }
    }

    /**
     * Regression test: Flow can pass the authoring proposal's entire intent list
     * to Step 9 without list-index expressions; the gateway advances revisions
     * one intent at a time through normal Studio validation.
     */
    @Test
    void sessionIntentApplyToolAcceptsBulkIntentList(@TempDir Path dir) throws Exception {
        Path outputPath = dir.resolve("step-09-session-after.json");

        try (StudioServer server = started()) {
            HttpResponse<String> created = post(server, "/studio/tools/fabric.session-start", """
                    {
                      "callId": "session",
                      "arguments": {
                        "tenantId": "tenant-a",
                        "assemblyId": "assembly-demo",
                        "request": {
                          "baseCatalogHash": "sha256:catalog",
                          "needsId": "needs-flowfoundry",
                          "collaboratorId": "alice",
                          "collaboratorName": "Alice"
                        }
                      }
                    }
                    """);
            StudioToolCallResult createdResult = StudioJson.mapper()
                    .readValue(created.body(), StudioToolCallResult.class);
            String sessionId = sessionId(createdResult);

            HttpResponse<String> applied = post(server, "/studio/tools/fabric.session-intent-apply", """
                    {
                      "callId": "step-09-session-intent-apply",
                      "arguments": {
                        "tenantId": "tenant-a",
                        "assemblyId": "assembly-demo",
                        "sessionId": "%s",
                        "baseRevision": 0,
                        "collaboratorId": "alice",
                        "outputPath": %s,
                        "intents": [
                          {
                            "type": "ADD_COMPONENT",
                            "catalogEntryId": "com.unfurl:validation-service:1.1.0"
                          },
                          {
                            "type": "ADD_COMPONENT",
                            "catalogEntryId": "com.unfurl:storage-s3:1.2.0"
                          }
                        ]
                      }
                    }
                    """.formatted(sessionId, jsonString(outputPath.toString())));

            assertThat(applied.statusCode()).isEqualTo(200);
            StudioToolCallResult result = StudioJson.mapper()
                    .readValue(applied.body(), StudioToolCallResult.class);
            assertThat(result.success()).isTrue();
            assertThat(result.output())
                    .containsEntry("status", "PASS")
                    .containsEntry("appliedCount", 2);
            assertThat(result.output().get("finalSession").toString()).contains("sceneRevision=2");
            assertThat(Files.isRegularFile(outputPath)).isTrue();
            assertThat(Files.readString(outputPath)).contains("\"appliedCount\" : 2", "\"status\" : \"PASS\"");
        }
    }

    /**
     * Fixture service: admits Flow and Foundry catalog artifacts, then extracts
     * baseline Flowfoundry needs for the assembly used by runbook tool tests.
     */
    private static StudioCatalogService flowfoundrySessionService(Path dir) throws Exception {
        StudioCatalogService service = StudioTestCatalog.service();
        // The uploaded jars are also the catalog the binding tool reads (HLD-api-documentation-artifacts §4.0): the same
        // bytes, so the selections resolve by their SHA-256.
        String flowJar = jarBase64(manifest("flow", "workflow.execute"));
        String foundryJar = jarBase64(foundryManifest("foundry", "agent.run"));
        Path catalog = Files.createDirectories(dir.resolve("catalog"));
        Files.write(catalog.resolve("flow.jar"), Base64.getDecoder().decode(flowJar));
        Files.write(catalog.resolve("foundry.jar"), Base64.getDecoder().decode(foundryJar));
        StudioCatalogAdmissionResponse admission = service.admit("tenant-a", new StudioCatalogAdmissionRequest(
                "assembly-flow",
                List.of(
                        new StudioComponentArtifactDraft(
                                "flow.jar",
                                "",
                                "",
                                flowJar),
                        new StudioComponentArtifactDraft(
                                "foundry.jar",
                                "",
                                "",
                                foundryJar))));
        assertThat(admission.status()).as("fixture admission results: %s", admission.results())
                .isEqualTo("VERIFIED");
        service.extractNeeds(
                "tenant-a",
                "assembly-flow",
                new StudioNeedsExtractionRequest(
                        "Flowfoundry Export",
                        List.of("workflow.yaml", "workload.agent.yaml"),
                        "containerized-local"));
        return service;
    }

    /**
     * Fixture builder: creates the draft session that later compile/export tool
     * calls use to produce real signed Flowfoundry artifacts.
     */
    private static StudioCreateDraftCompositionResponse flowfoundryDraftSession(StudioCatalogService service) {
        return service.createDraftSession(
                "tenant-a",
                "assembly-flow",
                new StudioCreateDraftCompositionRequest(
                        "tenant-a",
                        "assembly-flow",
                        "sha256:catalog",
                        "assembly-flow-extracted-needs",
                        "trust-prod",
                        "",
                        "alice",
                        "Alice"));
    }

    /**
     * Fixture command: applies a single ADD_COMPONENT intent to the draft session
     * at the given expected revision.
     */
    private static void addComponent(
            StudioCatalogService service,
            StudioDraftSession session,
            String catalogEntryId,
            long revision
    ) {
        StudioIntentRequest intent = new StudioIntentRequest();
        intent.tenantId = session.tenantId();
        intent.assemblyId = session.assemblyId();
        intent.sessionId = session.sessionId();
        intent.baseRevision = revision;
        intent.type = "ADD_COMPONENT";
        intent.collaboratorId = "alice";
        intent.put("catalogEntryId", catalogEntryId);
        StudioIntentResponse response = service.applyIntent(
                session.tenantId(),
                session.assemblyId(),
                session.sessionId(),
                intent);
        assertThat(response.status()).isEqualTo("VALID");
    }

    /**
     * Fixture policy: asks Studio's deployment resolver to choose containerized
     * product shapes for Flow and Foundry while allowing in-process support jars.
     */
    private static StudioDeploymentPolicyDraft containerPolicy() {
        return new StudioDeploymentPolicyDraft(
                List.of("CONTAINERIZED_SERVICE"),
                List.of(),
                List.of(),
                new StudioDeploymentRuntimeDraft("21", true, true, true, null));
    }

    /**
     * Fixture source writer: creates the Foundry deployment inputs required by
     * the root-assembly tool validator.
     */
    private static Path writeFoundryDeploymentSource(Path dir) throws IOException {
        Path root = dir.resolve("foundry-source");
        Files.createDirectories(root.resolve("agents"));
        Files.createDirectories(root.resolve("prompts"));
        Files.createDirectories(root.resolve("registries"));
        Files.writeString(root.resolve("agents/fabric-authoring.agent.yaml"), """
                id: fabric-authoring
                promptRef: prompts/fabric-authoring.md
                toolRefs:
                  - fabric.catalog-query
                """, StandardCharsets.UTF_8);
        Files.writeString(root.resolve("prompts/fabric-authoring.md"),
                "Use admitted DCP catalog entries and ask for clarification on gaps.\n",
                StandardCharsets.UTF_8);
        Files.writeString(root.resolve("registries/tools.yaml"), """
                tools:
                  - name: fabric.catalog-query
                    binding:
                      type: http
                      endpoint: http://fabric:7878/studio/tools/fabric.catalog-verify
                """, StandardCharsets.UTF_8);
        return root;
    }

    /**
     * Fixture source writer: creates a minimal Flow workflow file for deployment
     * root assembly without requiring a running Flow engine.
     */
    private static Path writeFlowWorkflowSource(Path dir) throws IOException {
        Path workflows = dir.resolve("flow-workflows");
        Files.createDirectories(workflows);
        Files.writeString(workflows.resolve("flowfoundry-runbook.yaml"), """
                id: flowfoundry-runbook
                nodes:
                  - id: run-foundry
                    uses: agent.run
                """, StandardCharsets.UTF_8);
        return workflows;
    }

    private StudioServer started() throws Exception {
        return started(StudioTestCatalog.service());
    }

    private StudioServer started(StudioCatalogService service) throws Exception {
        StudioServer server = new StudioServer("127.0.0.1", 0, service);
        server.start();
        return server;
    }

    private HttpResponse<String> get(StudioServer server, String path) throws Exception {
        return HttpClient.newHttpClient().send(
                HttpRequest.newBuilder(uri(server, path))
                        .timeout(Duration.ofSeconds(20))
                        .GET()
                        .build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> post(StudioServer server, String path, String body) throws Exception {
        return HttpClient.newHttpClient().send(
                HttpRequest.newBuilder(uri(server, path))
                        .timeout(Duration.ofSeconds(20))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(body))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
    }

    /** HTTP helper: sends a JSON PUT request to a running StudioServer route. */
    private HttpResponse<String> put(StudioServer server, String path, String body) throws Exception {
        return HttpClient.newHttpClient().send(
                HttpRequest.newBuilder(uri(server, path))
                        .timeout(Duration.ofSeconds(20))
                        .header("Content-Type", "application/json")
                        .PUT(HttpRequest.BodyPublishers.ofString(body))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
    }

    /**
     * HTTP helper: sends a DELETE request to a running StudioServer route and
     * returns the string response body for route-contract assertions.
     */
    private HttpResponse<String> delete(StudioServer server, String path) throws Exception {
        return HttpClient.newHttpClient().send(
                HttpRequest.newBuilder(uri(server, path))
                        .timeout(Duration.ofSeconds(20))
                        .DELETE()
                        .build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private URI uri(StudioServer server, String path) {
        return URI.create("http://127.0.0.1:" + server.port() + path);
    }

    /**
     * Test helper: extracts the nested session id from a generic Studio tool
     * result map produced by the gateway.
     */
    @SuppressWarnings("unchecked")
    private String sessionId(StudioToolCallResult result) {
        Map<String, Object> response = (Map<String, Object>) result.output().get("response");
        Map<String, Object> session = (Map<String, Object>) response.get("session");
        return String.valueOf(session.get("sessionId"));
    }

    /**
     * Test helper: extracts the compiled contract artifact from a generic Studio
     * tool result map for the export-download tool.
     */
    @SuppressWarnings("unchecked")
    private Map<?, ?> contractArtifact(StudioToolCallResult result) {
        Map<String, Object> response = (Map<String, Object>) result.output().get("response");
        return (Map<?, ?>) response.get("contractArtifact");
    }

    private static String jsonPath(Path path) {
        return path.toAbsolutePath().toString().replace("\\", "\\\\");
    }

    private static Path writeNeeds(Path dir, String capability) throws Exception {
        Path target = dir.resolve("needs.yaml");
        Files.writeString(target, """
                requiredCapabilities:
                  - capability: %s
                    capabilityVersion: ^1
                """.formatted(capability), StandardCharsets.UTF_8);
        return target;
    }

    private static void writeCatalogJar(Path dir, String fileName, String artifact, String capability) throws Exception {
        Files.createDirectories(dir);
        try (JarOutputStream jar = new JarOutputStream(Files.newOutputStream(dir.resolve(fileName)))) {
            jar.putNextEntry(new JarEntry("META-INF/unfurl-catalog.yaml"));
            jar.write(manifest(artifact, capability).getBytes(StandardCharsets.UTF_8));
            jar.closeEntry();
        }
    }

    /**
     * Fixture helper: builds an in-memory JAR upload body containing the DCP catalog
     * manifest Studio admission expects under META-INF.
     */
    private static String jarBase64(String manifestYaml) throws Exception {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (JarOutputStream jar = new JarOutputStream(bytes)) {
            jar.putNextEntry(new JarEntry("META-INF/unfurl-catalog.yaml"));
            jar.write(manifestYaml.getBytes(StandardCharsets.UTF_8));
            jar.closeEntry();
        }
        return Base64.getEncoder().encodeToString(bytes.toByteArray());
    }

    private static String manifest(String artifact, String capability) {
        return """
                claim:
                  identity:
                    uri: urn:unfurl:test:%s
                    name: %s
                    kind: COMPONENT
                    version: 1.0.0
                    publisher: Unfurl
                  domain:
                    summary: %s
                    concerns:
                      - concern: %s
                        description: %s
                    boundary_principles:
                      - test boundary
                  refusals:
                    - concern: unrelated.concern
                      rationale: This component deliberately owns only its declared capability.
                      owned_by: host
                  dependencies:
                    needs: []
                  offers:
                    - capability: %s
                      description: %s
                      consumer_access: ANY
                      stability: STABLE
                      version: 1.0.0
                      metered: false
                  integration_ports:
                    ports: {}
                  faults:
                    emitted: []
                  metadata:
                    dcp_version: 0.2.0
                    claim_version: 1.0.0
                    created_at: 1970-01-01T00:00:00Z
                catalog:
                  lifecycle:
                    status: ACTIVE
                  artifact:
                    coordinates: com.unfurl:%s:1.0.0
                    packaging: jar
                    source: catalog
                  binding:
                    default_mode: IN_PROCESS
                    supported_modes: [IN_PROCESS]
                  component_shape_profile:
                    default_shape: IN_PROCESS_LIBRARY
                    supported_shapes: [IN_PROCESS_LIBRARY, CONTAINERIZED_SERVICE]
                    shape_runtime: {}
                """.formatted(artifact, artifact, artifact, capability, capability, capability, capability, artifact);
    }

    /**
     * Fixture manifest: creates a Foundry product claim whose `agent.run` offer
     * explicitly advertises the harness execution mode required by Flowfoundry.
     */
    private static String foundryManifest(String artifact, String capability) {
        return """
                claim:
                  identity:
                    uri: urn:unfurl:test:%s
                    name: %s
                    kind: COMPONENT
                    version: 1.0.0
                    publisher: Unfurl
                  domain:
                    summary: %s
                    concerns:
                      - concern: %s
                        description: %s
                    boundary_principles:
                      - test boundary
                  refusals:
                    - concern: unrelated.concern
                      rationale: This component deliberately owns only its declared capability.
                      owned_by: host
                  dependencies:
                    needs: []
                  offers:
                    - capability: %s
                      description: %s
                      consumer_access: ANY
                      offer_interface:
                        interface_kind: HTTP_API
                        details:
                          execution_modes: [simple, harness]
                      stability: STABLE
                      version: 1.0.0
                      metered: false
                  integration_ports:
                    ports: {}
                  faults:
                    emitted: []
                  metadata:
                    dcp_version: 0.2.0
                    claim_version: 1.0.0
                    created_at: 1970-01-01T00:00:00Z
                catalog:
                  lifecycle:
                    status: ACTIVE
                  artifact:
                    coordinates: com.unfurl:%s:1.0.0
                    packaging: jar
                    source: catalog
                  binding:
                    default_mode: REMOTE_HTTP
                    supported_modes: [REMOTE_HTTP]
                    service_name: foundry
                    service_port: 7979
                  component_shape_profile:
                    default_shape: CONTAINERIZED_SERVICE
                    supported_shapes: [CONTAINERIZED_SERVICE]
                    shape_runtime: {}
                """.formatted(artifact, artifact, artifact, capability, capability, capability, capability, artifact);
    }

    private static String validClaimYaml(String name, String capability) {
        return """
                identity:
                  uri: urn:unfurl:test:%s
                  name: %s
                  kind: COMPONENT
                  version: 1.0.0
                  publisher: Unfurl
                domain:
                  summary: %s component
                  concerns:
                    - concern: %s
                      description: Provides %s
                  boundary_principles:
                    - owns only the declared capability
                refusals:
                  - concern: unrelated.concern
                    rationale: This component deliberately owns only its declared capability.
                    owned_by: host
                dependencies:
                  needs: []
                offers:
                  - capability: %s
                    description: Provides %s
                    consumer_access: ANY
                    offer_interface:
                      interface_kind: IN_PROCESS
                      details: {}
                    stability: STABLE
                    version: 1.0.0
                    metered: false
                integration_ports:
                  ports: {}
                faults:
                  emitted: []
                metadata:
                  dcp_version: 0.2.0
                  claim_version: 1.0.0
                  created_at: 1970-01-01T00:00:00Z
                """.formatted(name, name, name, capability, capability, capability, capability);
    }

    private static String jsonString(String value) throws Exception {
        return StudioJson.mapper().writeValueAsString(value);
    }

    /**
     * JSON fixture helper: serializes the canonical Foundry/Fabric tool call
     * request body used by the `/studio/tools/{toolName}` route.
     */
    private static String toolCall(String toolName, Map<String, Object> arguments) throws Exception {
        return StudioJson.mapper().writeValueAsString(Map.of(
                "callId", toolName + "-test",
                "toolName", toolName,
                "arguments", arguments));
    }

    /**
     * Tool fixture helper: creates the in-process request shape used when tests
     * exercise the same gateway facade without the lightweight HTTP transport.
     */
    private static StudioToolCallRequest toolRequest(String toolName, Map<String, Object> arguments) {
        return new StudioToolCallRequest(toolName + "-test", toolName, arguments, Map.of());
    }

    /**
     * Test Fixture Factory: creates a P-256 signing key pair that matches the
     * Studio signing configuration contract.
     */
    private static KeyPair generateStudioSigningKeyPair() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
        generator.initialize(new ECGenParameterSpec("secp256r1"));
        return generator.generateKeyPair();
    }

    /**
     * Test Fixture Writer: writes the private signing key in PKCS#8 PEM form so
     * Studio can load it through the runtime signing configuration path.
     */
    private static Path writePrivateKeyPem(Path dir, String fileName, KeyPair keys) throws IOException {
        return writePem(dir, fileName, "PRIVATE KEY", keys.getPrivate().getEncoded());
    }

    /**
     * Test Fixture Writer: writes the public signing key in X.509 PEM form so
     * deployment roots can carry the trust key used by the signed export.
     */
    private static Path writePublicKeyPem(Path dir, String fileName, KeyPair keys) throws IOException {
        return writePem(dir, fileName, "PUBLIC KEY", keys.getPublic().getEncoded());
    }

    /**
     * Test Fixture Encoder: writes a PEM block with conventional line wrapping
     * accepted by Studio signing and deployment trust-key loaders.
     */
    private static Path writePem(Path dir, String fileName, String type, byte[] der) throws IOException {
        Path path = dir.resolve(fileName);
        String encoded = Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.US_ASCII)).encodeToString(der);
        String pem = "-----BEGIN " + type + "-----\n"
                + encoded
                + "\n-----END " + type + "-----\n";
        Files.writeString(path, pem, StandardCharsets.US_ASCII);
        return path;
    }

    /**
     * System property helper: restores signing configuration after tests mutate
     * the process-level Studio signing settings.
     */
    private static void restoreSystemProperty(String key, String previousValue) {
        if (previousValue == null) {
            System.clearProperty(key);
        } else {
            System.setProperty(key, previousValue);
        }
    }

    /**
     * Fixture helper: lists ZIP entries from the binary claim-bundle response without
     * writing test artifacts to disk.
     */
    private static Set<String> zipEntries(byte[] bytes) throws Exception {
        Set<String> entries = new java.util.LinkedHashSet<>();
        try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(bytes))) {
            java.util.zip.ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                entries.add(entry.getName());
            }
        }
        return entries;
    }
}
