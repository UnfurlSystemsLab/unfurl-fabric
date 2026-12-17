package com.unfurl.fabric.studio.handlers;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.unfurl.fabric.studio.StudioAccessDecision;
import com.unfurl.fabric.studio.StudioAccessPolicy;
import com.unfurl.fabric.studio.StudioAssemblySnapshot;
import com.unfurl.fabric.studio.StudioCatalogAdmissionRequest;
import com.unfurl.fabric.studio.StudioCatalogService;
import com.unfurl.fabric.studio.StudioCatalogSnapshot;
import com.unfurl.fabric.studio.StudioCollaborator;
import com.unfurl.fabric.studio.StudioCompileDraftCandidateRequest;
import com.unfurl.fabric.studio.StudioCreateAssemblyRequest;
import com.unfurl.fabric.studio.StudioCreateDraftCompositionRequest;
import com.unfurl.fabric.studio.StudioDeploymentEnvironmentRequest;
import com.unfurl.fabric.studio.StudioDeploymentEnvironments;
import com.unfurl.fabric.studio.StudioDeploymentPolicyDraft;
import com.unfurl.fabric.studio.StudioDcpProjectionRequest;
import com.unfurl.fabric.studio.StudioIntentRequest;
import com.unfurl.fabric.studio.StudioLayoutStateRequest;
import com.unfurl.fabric.studio.StudioNeedsExtractionRequest;
import com.unfurl.fabric.studio.StudioPrincipal;
import com.unfurl.fabric.studio.StudioSaveDraftRequest;
import com.unfurl.fabric.studio.StudioSessionEvent;
import com.unfurl.fabric.studio.StudioSessionEventSubscription;
import com.unfurl.fabric.studio.StudioVerifyRequest;

import java.io.IOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

/**
 * HTTP adapter: routes tenant-scoped Fabric Studio requests to
 * `StudioCatalogService`.
 *
 * <p>Pattern: adapter/controller for the lightweight JDK `HttpServer`.
 * Responsibilities include route parsing, tenant-header authorization, JSON
 * serialization, and converting recoverable failures into JSON responses rather
 * than dropped proxy sockets.
 */
public final class StudioTenantHandler {
    private final StudioCatalogService service;
    private final ObjectMapper mapper;
    private final StudioAccessPolicy accessPolicy;

    public StudioTenantHandler(StudioCatalogService service, ObjectMapper mapper) {
        this(service, mapper, tenantHeaderRequired());
    }

    public StudioTenantHandler(StudioCatalogService service, ObjectMapper mapper, boolean requireTenantHeader) {
        this(service, mapper, new StudioAccessPolicy(requireTenantHeader));
    }

    public StudioTenantHandler(StudioCatalogService service, ObjectMapper mapper, StudioAccessPolicy accessPolicy) {
        this.service = service == null ? new StudioCatalogService() : service;
        this.mapper = mapper;
        this.accessPolicy = accessPolicy == null ? new StudioAccessPolicy(false) : accessPolicy;
    }

    public void handle(HttpExchange exchange) throws IOException {
        try {
            Route route = Route.parse(exchange.getRequestURI().getPath());
            StudioAccessDecision access = authorize(exchange, route.tenantId());
            if (!access.allowed()) {
                write(exchange, 403, Map.of("error", access.reason()));
                return;
            }
            String[] secretRoute = route.tail().split("/", -1);
            if ("deployment-runtime-inputs".equals(route.tail())) {
                exchange.getResponseHeaders().set("Cache-Control", "no-store");
                if (!"POST".equals(exchange.getRequestMethod())) { write(exchange, 405, Map.of("error", "POST ZIP required")); return; }
                var allowed = deploymentAccess(exchange, route.tenantId());
                if (!allowed.allowed()) { write(exchange, 403, Map.of("error", allowed.reason())); return; }
                byte[] body = exchange.getRequestBody().readNBytes(23 * 1024 * 1024 + 1);
                if (body.length > 23 * 1024 * 1024) { write(exchange, 413, Map.of("error", "Runtime ZIP request is too large")); return; }
                var input = mapper.readTree(body);
                if (input == null || !input.path("archiveBase64").isTextual()) throw new IllegalArgumentException("Runtime ZIP archiveBase64 is required");
                byte[] archive = java.util.Base64.getDecoder().decode(input.path("archiveBase64").asText());
                try { write(exchange, 201, Map.of("reference", service.storeDeploymentRuntimeInput(route.tenantId(), archive))); }
                catch (IOException invalid) { write(exchange, 400, Map.of("error", "Runtime ZIP is invalid, oversized or storage is unavailable")); }
                return;
            }

            if ("deployment-targets".equals(route.tail()) && "GET".equals(exchange.getRequestMethod())) {
                write(exchange, 200, service.deploymentTargets()); return;
            }
            if (secretRoute.length == 3 && "deployment-environments".equals(secretRoute[0])
                    && ("capabilities".equals(secretRoute[2]) || "deployments".equals(secretRoute[2]))) {
                exchange.getResponseHeaders().set("Cache-Control", "no-store");
                if (!"GET".equals(exchange.getRequestMethod())) { write(exchange, 405, Map.of("error", "GET required")); return; }
                if ("capabilities".equals(secretRoute[2]) && !deploymentAccess(exchange, route.tenantId()).allowed()) {
                    write(exchange, 200, Map.of("availability", Map.of("available", false,
                            "message", "Deployment requires a platform-authorized Studio operator"))); return;
                }
                write(exchange, 200, "capabilities".equals(secretRoute[2])
                        ? service.deploymentCapabilities(route.tenantId(), secretRoute[1])
                        : service.deploymentHistory(route.tenantId(), secretRoute[1]));
                return;
            }
            // Authored configuration export (LLD-fabric-studio-api): the same operator authorization as deployment.
            boolean startExport = secretRoute.length == 5 && "deployment-environments".equals(secretRoute[0])
                    && "deployments".equals(secretRoute[2]) && "configuration-exports".equals(secretRoute[4]);
            if (startExport || "configuration-exports".equals(secretRoute[0])) {
                exchange.getResponseHeaders().set("Cache-Control", "no-store");
                var allowed = deploymentAccess(exchange, route.tenantId());
                if (!allowed.allowed()) { write(exchange, 403, Map.of("error", allowed.reason())); return; }
                try {
                    if (startExport && "POST".equals(exchange.getRequestMethod())) {
                        byte[] body = exchange.getRequestBody().readNBytes(4097);
                        if (body.length > 4096) throw new IllegalArgumentException("Configuration export request too large");
                        write(exchange, 202, service.startConfigurationExport(route.tenantId(), secretRoute[1], secretRoute[3],
                                mapper.copy().enable(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                                        .readValue(body, StudioCatalogService.ConfigurationExportRequest.class))); return;
                    }
                    if (!startExport && "GET".equals(exchange.getRequestMethod())) {
                        if (secretRoute.length == 1) { write(exchange, 200, service.configurationExports(route.tenantId())); return; }
                        if (secretRoute.length == 2) { write(exchange, 200, service.configurationExport(route.tenantId(), secretRoute[1])); return; }
                        if (secretRoute.length == 3 && "content".equals(secretRoute[2])) {
                            byte[] archive = service.configurationExportContent(route.tenantId(), secretRoute[1]);
                            exchange.getResponseHeaders().set("Content-Type", "application/zip");
                            exchange.getResponseHeaders().set("Content-Disposition", "attachment; filename=\"configuration-export-"
                                    + secretRoute[1].substring(7, 19) + ".zip\"");
                            exchange.sendResponseHeaders(200, archive.length);
                            exchange.getResponseBody().write(archive);
                            exchange.close();
                            return;
                        }
                    }
                } catch (java.util.NoSuchElementException unknown) {
                    write(exchange, 404, Map.of("error", "Unknown configuration export")); return;
                } catch (IllegalArgumentException refused) {
                    boolean conflict = refused.getMessage() != null && refused.getMessage().startsWith("DEPLOYMENT_ID_CONFLICT");
                    write(exchange, conflict ? 409 : 400, Map.of("error", String.valueOf(refused.getMessage()))); return;
                }
                write(exchange, 405, Map.of("error", "Unsupported configuration export route or method")); return;
            }
            if (secretRoute.length >= 3 && "deployment-environments".equals(secretRoute[0])
                    && ("functional-tests".equals(secretRoute[2]) || "functional-test-capabilities".equals(secretRoute[2]))) {
                exchange.getResponseHeaders().set("Cache-Control", "no-store");
                var allowed = deploymentAccess(exchange, route.tenantId());
                if (!allowed.allowed()) { write(exchange, 403, Map.of("error", allowed.reason())); return; }
                if (secretRoute.length == 3 && "functional-test-capabilities".equals(secretRoute[2]) && "GET".equals(exchange.getRequestMethod())) {
                    write(exchange, 200, service.functionalTestCapabilities(route.tenantId(), secretRoute[1])); return;
                }
                if (secretRoute.length == 5 && "functional-tests".equals(secretRoute[2]) && "cancel".equals(secretRoute[4]) && "POST".equals(exchange.getRequestMethod())) {
                    write(exchange, 202, service.cancelFunctionalTests(route.tenantId(), secretRoute[1], secretRoute[3])); return;
                }
                if (secretRoute.length == 3 && "functional-tests".equals(secretRoute[2]) && "POST".equals(exchange.getRequestMethod())) {
                    byte[] body = exchange.getRequestBody().readNBytes(65537);
                    if (body.length > 65536) throw new IllegalArgumentException("Functional suite request exceeds 64 KiB");
                    write(exchange, 202, service.runFunctionalTests(route.tenantId(), secretRoute[1],
                            mapper.copy().enable(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                                    .enable(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readValue(body, StudioCatalogService.FunctionalTestRequest.class))); return;
                }
                write(exchange, 405, Map.of("error", "Unsupported functional test route or method")); return;
            }
            if (secretRoute.length == 5 && "deployment-environments".equals(secretRoute[0])
                    && "deployments".equals(secretRoute[2]) && "reconcile".equals(secretRoute[4])) {
                exchange.getResponseHeaders().set("Cache-Control", "no-store");
                if (!"POST".equals(exchange.getRequestMethod())) { write(exchange, 405, Map.of("error", "POST required")); return; }
                var allowed = deploymentAccess(exchange, route.tenantId());
                if (!allowed.allowed()) { write(exchange, 403, Map.of("error", allowed.reason())); return; }
                byte[] body = exchange.getRequestBody().readNBytes(4097);
                if (body.length > 4096) throw new IllegalArgumentException("Reconciliation request too large");
                write(exchange, 200, service.reconcileDeployment(route.tenantId(), secretRoute[1], secretRoute[3],
                        mapper.readValue(body, StudioCatalogService.DeploymentReconcileRequest.class))); return;
            }
            if (secretRoute.length == 3 && "deployment-environments".equals(secretRoute[0]) && "deployment-actions".equals(secretRoute[2])) {
                exchange.getResponseHeaders().set("Cache-Control", "no-store");
                if (!"POST".equals(exchange.getRequestMethod())) { write(exchange, 405, Map.of("error", "POST required")); return; }
                var allowed = deploymentAccess(exchange, route.tenantId());
                if (!allowed.allowed()) { write(exchange, 403, Map.of("error", allowed.reason())); return; }
                byte[] body = exchange.getRequestBody().readNBytes(16385);
                if (body.length > 16384) throw new IllegalArgumentException("Lifecycle request too large");
                write(exchange, 202, service.deploymentAction(route.tenantId(), secretRoute[1],
                        mapper.readValue(body, StudioCatalogService.DeploymentActionRequest.class))); return;
            }
            if ("assemblies/{assemblyId}/sessions/{sessionId}/deployments".equals(route.tail())) {
                exchange.getResponseHeaders().set("Cache-Control", "no-store");
                if (!"POST".equals(exchange.getRequestMethod())) { write(exchange, 405, Map.of("error", "POST required")); return; }
                StudioAccessDecision deploymentAccess = deploymentAccess(exchange, route.tenantId());
                if (!deploymentAccess.allowed()) { write(exchange, 403, Map.of("error", deploymentAccess.reason())); return; }
                byte[] body = exchange.getRequestBody().readNBytes(16385);
                if (body.length > 16384) throw new IllegalArgumentException("Deployment request is too large");
                write(exchange, 202, service.deploySession(route.tenantId(), route.assemblyId(), route.sessionId(),
                        mapper.readValue(body, StudioCatalogService.DeploymentRequest.class)));
                return;
            }
            if (secretRoute.length >= 3 && "deployment-environments".equals(secretRoute[0]) && "secrets".equals(secretRoute[2])) {
                exchange.getResponseHeaders().set("Cache-Control", "no-store");
                String environment = secretRoute[1];
                // A variable name is the last path segment; a secret:// reference contains '/', so it travels in the PUT
                // body or the DELETE query instead (LLD-fabric-studio-api, Deployment secret provisioning; HLD-E3 §10.1).
                if (secretRoute.length == 3 && "GET".equals(exchange.getRequestMethod())) {
                    write(exchange, 200, service.deploymentSecretStatus(route.tenantId(), environment));
                } else if ((secretRoute.length == 4 || secretRoute.length == 3) && "PUT".equals(exchange.getRequestMethod())) {
                    byte[] bytes = exchange.getRequestBody().readNBytes(65537);
                    if (bytes.length > 65536) throw new IllegalArgumentException("SECRET_INPUT_INVALID: request is too large");
                    try {
                        var body = mapper.readTree(bytes);
                        if (body == null || !body.isObject() || !body.path("value").isTextual() || !body.path("expectedRevision").isTextual())
                            throw new IllegalArgumentException("SECRET_INPUT_INVALID: value and expectedRevision are required");
                        if (secretRoute.length == 3 && !body.path("reference").isTextual())
                            throw new IllegalArgumentException("SECRET_INPUT_INVALID: a reference is required");
                        String key = secretRoute.length == 4 ? secretRoute[3] : body.path("reference").asText();
                        char[] value = body.path("value").asText().toCharArray();
                        try { write(exchange, 200, service.saveDeploymentSecret(route.tenantId(), environment, key, body.path("expectedRevision").asText(), value)); }
                        finally { java.util.Arrays.fill(value, '\0'); }
                    } finally { java.util.Arrays.fill(bytes, (byte) 0); }
                } else if (secretRoute.length == 4 && "DELETE".equals(exchange.getRequestMethod())) {
                    write(exchange, 200, service.removeDeploymentSecret(route.tenantId(), environment, secretRoute[3], queryParam(exchange, "expectedRevision")));
                } else if (secretRoute.length == 3 && "DELETE".equals(exchange.getRequestMethod())) {
                    String reference = queryParam(exchange, "reference");
                    if (reference.isEmpty()) throw new IllegalArgumentException("SECRET_INPUT_INVALID: a reference is required");
                    write(exchange, 200, service.removeDeploymentSecret(route.tenantId(), environment, reference, queryParam(exchange, "expectedRevision")));
                } else { write(exchange, 405, Map.of("error", "secret setup supports GET metadata, PUT value and DELETE value")); }
                return;
            }
            if ("signing-key".equals(route.tail()) || "signing-key/trust".equals(route.tail())) {
                exchange.getResponseHeaders().set("Cache-Control", "no-store");
                if ("signing-key".equals(route.tail()) && "GET".equals(exchange.getRequestMethod())) {
                    write(exchange, 200, service.signingKey(route.tenantId()));
                } else if ("signing-key".equals(route.tail()) && "POST".equals(exchange.getRequestMethod())) {
                    write(exchange, 200, service.generateSigningKey(route.tenantId()));
                } else if ("signing-key/trust".equals(route.tail()) && "POST".equals(exchange.getRequestMethod())) {
                    var body = mapper.readTree(exchange.getRequestBody());
                    if (body == null || !body.isObject()) throw new IllegalArgumentException("SIGNING_FINGERPRINT_REQUIRED: approve a public fingerprint");
                    write(exchange, 200, service.trustSigningKey(route.tenantId(), body.path("fingerprint").asText("")));
                } else {
                    write(exchange, 405, Map.of("error", "signing setup supports GET status and POST generation or trust"));
                }
                return;
            }
            if ("published-assemblies".equals(route.tail()) && "GET".equals(exchange.getRequestMethod())) {
                try {
                    write(exchange, 200, service.publishedAssemblies(route.tenantId()));
                } catch (IOException unavailable) {
                    write(exchange, 400, Map.of("code", "RELEASE_UNAVAILABLE", "error", "Published releases could not be verified; check repository configuration and trust keys."));
                }
                return;
            }
            if ("assemblies/{assemblyId}/fork-release".equals(route.tail())) {
                if ("POST".equals(exchange.getRequestMethod())) {
                    var request = mapper.readValue(exchange.getRequestBody(),
                            com.unfurl.fabric.studio.StudioPublishedAssemblies.ForkRequest.class);
                    try {
                        write(exchange, 201, service.forkPublishedAssembly(route.tenantId(), route.assemblyId(), request));
                    } catch (IOException unavailable) {
                        write(exchange, 400, Map.of("code", "RELEASE_UNAVAILABLE", "error", "The published release could not be verified or read; no draft was created."));
                    }
                    return;
                }
                if ("GET".equals(exchange.getRequestMethod())) {
                    write(exchange, 200, service.releaseOrigin(route.tenantId(), route.assemblyId()));
                    return;
                }
            }
            if ("GET".equals(exchange.getRequestMethod()) && route.catalogList()) {
                write(exchange, 200, service.listCatalogVisuals(route.tenantId(), queryParam(exchange, "catalogFileId")));
                return;
            }
            if ("GET".equals(exchange.getRequestMethod()) && route.files()) {
                write(exchange, 200, service.listFiles(
                        route.tenantId(),
                        queryParam(exchange, "fileType"),
                        queryParam(exchange, "sessionId"),
                        queryParam(exchange, "correlationId")));
                return;
            }
            if ("GET".equals(exchange.getRequestMethod()) && route.fileContent()) {
                service.fileContent(route.tenantId(), route.fileId(), queryParam(exchange, "sha256"))
                        .ifPresentOrElse(
                                content -> {
                                    try {
                                        writeBinary(exchange, 200, content.mediaType(), content.bytes());
                                    } catch (IOException ex) {
                                        throw new IllegalStateException(ex);
                                    }
                                },
                                () -> {
                                    try {
                                        write(exchange, 404, Map.of("error", "file is unavailable or hash verification failed"));
                                    } catch (IOException ex) {
                                        throw new IllegalStateException(ex);
                                    }
                                });
                return;
            }
            if ("GET".equals(exchange.getRequestMethod()) && route.sessionHistory()) {
                write(exchange, 200, service.listSessionHistory(route.tenantId(), queryParam(exchange, "assemblyId")));
                return;
            }
            if ("GET".equals(exchange.getRequestMethod()) && route.catalogSnapshot()) {
                write(exchange, 200, service.saveCatalogSnapshot(route.tenantId()));
                return;
            }
            if ("POST".equals(exchange.getRequestMethod()) && route.catalogSnapshot()) {
                StudioCatalogSnapshot request = mapper.readValue(
                        exchange.getRequestBody(),
                        StudioCatalogSnapshot.class);
                write(exchange, 200, service.loadCatalogSnapshot(route.tenantId(), request));
                return;
            }
            if ("DELETE".equals(exchange.getRequestMethod()) && route.catalogEntry()) {
                write(exchange, 200, service.removeCatalogEntry(route.tenantId(), route.catalogEntryId()));
                return;
            }
            if ("GET".equals(exchange.getRequestMethod()) && route.catalogAdmissionClaimBundle()) {
                service.claimBundleContent(route.tenantId(), route.admissionId(), queryParam(exchange, "sha256"))
                        .ifPresentOrElse(
                                content -> {
                                    try {
                                        writeBinary(exchange, 200, content.mediaType(), content.bytes());
                                    } catch (IOException ex) {
                                        throw new IllegalStateException(ex);
                                    }
                                },
                                () -> {
                                    try {
                                        write(exchange, 404, Map.of("error", "claim bundle is unavailable or hash verification failed"));
                                    } catch (IOException ex) {
                                        throw new IllegalStateException(ex);
                                    }
                                });
                return;
            }
            if ("GET".equals(exchange.getRequestMethod()) && route.diagnosticArtifactContent()) {
                service.diagnosticArtifactContent(route.tenantId(), route.diagnosticArtifactId(), queryParam(exchange, "sha256"))
                        .ifPresentOrElse(
                                content -> {
                                    try {
                                        writeBinary(exchange, 200, content.mediaType(), content.bytes());
                                    } catch (IOException ex) {
                                        throw new IllegalStateException(ex);
                                    }
                                },
                                () -> {
                                    try {
                                        write(exchange, 404, Map.of("error", "diagnostic artifact is unavailable or hash verification failed"));
                                    } catch (IOException ex) {
                                        throw new IllegalStateException(ex);
                                    }
                                });
                return;
            }
            if ("GET".equals(exchange.getRequestMethod()) && route.exportArtifactContent()) {
                service.exportArtifactContent(route.tenantId(), route.exportArtifactId(), queryParam(exchange, "sha256"))
                        .ifPresentOrElse(
                                content -> {
                                    try {
                                        writeBinary(exchange, 200, content.mediaType(), content.bytes());
                                    } catch (IOException ex) {
                                        throw new IllegalStateException(ex);
                                    }
                                },
                                () -> {
                                    try {
                                        write(exchange, 404, Map.of("error", "export artifact is unavailable or hash verification failed"));
                                    } catch (IOException ex) {
                                        throw new IllegalStateException(ex);
                                    }
                                });
                return;
            }
            if ("GET".equals(exchange.getRequestMethod()) && route.asset()) {
                write(exchange, 200, service.visualAsset(route.tenantId(), route.assetId()));
                return;
            }
            if ("GET".equals(exchange.getRequestMethod()) && route.assetContent()) {
                service.visualAssetContent(route.tenantId(), route.assetId(), queryParam(exchange, "sha256"))
                        .ifPresentOrElse(
                                content -> {
                                    try {
                                        writeBinary(exchange, 200, content.mediaType(), content.bytes());
                                    } catch (IOException ex) {
                                        throw new IllegalStateException(ex);
                                    }
                                },
                                () -> {
                                    try {
                                        write(exchange, 404, Map.of("error", "asset content is unavailable or hash verification failed"));
                                    } catch (IOException ex) {
                                        throw new IllegalStateException(ex);
                                    }
                                });
                return;
            }
            if ("POST".equals(exchange.getRequestMethod()) && route.catalogAdmission()) {
                StudioCatalogAdmissionRequest request = mapper.readValue(
                        exchange.getRequestBody(),
                        StudioCatalogAdmissionRequest.class);
                write(exchange, 200, service.admit(route.tenantId(), request));
                return;
            }
            if ("POST".equals(exchange.getRequestMethod()) && route.needsExtraction()) {
                StudioNeedsExtractionRequest request = mapper.readValue(
                        exchange.getRequestBody(),
                        StudioNeedsExtractionRequest.class);
                write(exchange, 200, service.extractNeeds(route.tenantId(), route.assemblyId(), request));
                return;
            }
            if ("GET".equals(exchange.getRequestMethod()) && route.assemblyList()) {
                write(exchange, 200, service.listAssemblies(route.tenantId()));
                return;
            }
            if ("GET".equals(exchange.getRequestMethod()) && route.dynamicDcp()) {
                write(exchange, 200, service.dynamicDcpProjection(
                        route.tenantId(),
                        route.assemblyId(),
                        queryParam(exchange, "sessionId")));
                return;
            }
            if ("POST".equals(exchange.getRequestMethod()) && route.dynamicDcpProjection()) {
                StudioDcpProjectionRequest request = mapper.readValue(
                        exchange.getRequestBody(),
                        StudioDcpProjectionRequest.class);
                write(exchange, 200, service.dynamicDcpProjection(route.tenantId(), route.assemblyId(), request));
                return;
            }
            if ("GET".equals(exchange.getRequestMethod()) && route.replacementCandidates()) {
                write(exchange, 200, service.replacementCandidates(
                        route.tenantId(),
                        route.assemblyId(),
                        queryParam(exchange, "componentNodeId")));
                return;
            }
            if ("GET".equals(exchange.getRequestMethod()) && route.connectionCandidates()) {
                write(exchange, 200, service.connectionCandidates(
                        route.tenantId(),
                        route.assemblyId(),
                        queryParam(exchange, "catalogEntryId")));
                return;
            }
            if ("GET".equals(exchange.getRequestMethod()) && route.assemblySnapshot()) {
                write(exchange, 200, service.saveAssemblySnapshot(route.tenantId(), route.assemblyId()));
                return;
            }
            if ("POST".equals(exchange.getRequestMethod()) && route.assemblySnapshot()) {
                StudioAssemblySnapshot request = mapper.readValue(
                        exchange.getRequestBody(),
                        StudioAssemblySnapshot.class);
                write(exchange, 200, service.loadAssemblySnapshot(route.tenantId(), route.assemblyId(), request));
                return;
            }
            if ("POST".equals(exchange.getRequestMethod()) && route.assemblyCreate()) {
                StudioCreateAssemblyRequest request = mapper.readValue(
                        exchange.getRequestBody(),
                        StudioCreateAssemblyRequest.class);
                write(exchange, 200, service.createAssembly(route.tenantId(), request));
                return;
            }
            if ("POST".equals(exchange.getRequestMethod()) && route.saveDraft()) {
                StudioSaveDraftRequest request = mapper.readValue(
                        exchange.getRequestBody(),
                        StudioSaveDraftRequest.class);
                write(exchange, 200, service.saveDraft(route.tenantId(), route.assemblyId(), request));
                return;
            }
            if ("GET".equals(exchange.getRequestMethod()) && route.layout()) {
                write(exchange, 200, service.layout(route.tenantId(), route.assemblyId()));
                return;
            }
            if ("POST".equals(exchange.getRequestMethod()) && route.layout()) {
                StudioLayoutStateRequest request = mapper.readValue(
                        exchange.getRequestBody(),
                        StudioLayoutStateRequest.class);
                write(exchange, 200, service.saveLayout(route.tenantId(), route.assemblyId(), request));
                return;
            }
            if ("POST".equals(exchange.getRequestMethod()) && route.sessions()) {
                StudioCreateDraftCompositionRequest request = mapper.readValue(
                        exchange.getRequestBody(),
                        StudioCreateDraftCompositionRequest.class);
                write(exchange, 200, service.createDraftSession(route.tenantId(), route.assemblyId(), request));
                return;
            }
            if ("GET".equals(exchange.getRequestMethod()) && route.session()) {
                write(exchange, 200, service.draftSession(route.tenantId(), route.assemblyId(), route.sessionId()));
                return;
            }
            if ("GET".equals(exchange.getRequestMethod()) && route.sessionEvents()) {
                if ("true".equalsIgnoreCase(queryParam(exchange, "once"))) {
                    writeEventStream(exchange, service.sessionEvent(route.tenantId(), route.assemblyId(), route.sessionId()));
                } else {
                    writeLiveEventStream(exchange, service.subscribeSessionEvents(route.tenantId(), route.assemblyId(), route.sessionId()));
                }
                return;
            }
            if ("POST".equals(exchange.getRequestMethod()) && route.sessionHeartbeat()) {
                StudioCollaborator request = mapper.readValue(exchange.getRequestBody(), StudioCollaborator.class);
                write(exchange, 200, service.heartbeat(route.tenantId(), route.assemblyId(), route.sessionId(), request));
                return;
            }
            if ("POST".equals(exchange.getRequestMethod()) && route.sessionIntents()) {
                StudioIntentRequest request = mapper.readValue(exchange.getRequestBody(), StudioIntentRequest.class);
                write(exchange, 200, service.applyIntent(route.tenantId(), route.assemblyId(), route.sessionId(), request));
                return;
            }
            if ("POST".equals(exchange.getRequestMethod()) && route.sessionCompile()) {
                StudioCompileDraftCandidateRequest request = mapper.readValue(
                        exchange.getRequestBody(),
                        StudioCompileDraftCandidateRequest.class);
                write(exchange, 200, service.compileCandidate(route.tenantId(), route.assemblyId(), route.sessionId(), request));
                return;
            }
            if ("GET".equals(exchange.getRequestMethod()) && route.overlay().isPresent()) {
                write(exchange, 200, service.overlayAnnotations(route.tenantId(), route.assemblyId(),
                        queryParam(exchange, "sessionId"), route.overlay().get(), queryParam(exchange, "view"),
                        requestPolicy(exchange)));
                return;
            }
            if ("GET".equals(exchange.getRequestMethod()) && route.view().isPresent()) {
                write(exchange, 200, service.viewProjection(route.tenantId(), route.assemblyId(),
                        queryParam(exchange, "sessionId"), route.view().get(), requestPolicy(exchange)));
                return;
            }
            if ("GET".equals(exchange.getRequestMethod()) && route.sessionContractDiff()) {
                write(exchange, 200, service.contractDiff(route.tenantId(), route.assemblyId(), route.sessionId(),
                        requiredRevision(exchange, "baseRevision"), optionalRevision(exchange, "revision"),
                        requestPolicy(exchange)));
                return;
            }
            if ("POST".equals(exchange.getRequestMethod()) && route.sessionVerify()) {
                byte[] body = exchange.getRequestBody().readAllBytes();
                StudioVerifyRequest request = body.length == 0
                        ? new StudioVerifyRequest(null, null, null)
                        : mapper.readValue(body, StudioVerifyRequest.class);
                write(exchange, 200, service.verifyCompile(route.tenantId(), route.assemblyId(), route.sessionId(), request));
                return;
            }
            if ("GET".equals(exchange.getRequestMethod()) && route.deploymentEnvironments()) {
                write(exchange, 200, service.deploymentEnvironments(route.tenantId()));
                return;
            }
            if (route.deploymentEnvironment().isPresent()) {
                String name = route.deploymentEnvironment().get();
                switch (exchange.getRequestMethod()) {
                    case "GET" -> write(exchange, 200, service.deploymentEnvironment(route.tenantId(), name));
                    case "PUT" -> write(exchange, 200, service.saveDeploymentEnvironment(route.tenantId(), name,
                            mapper.readValue(exchange.getRequestBody(), StudioDeploymentEnvironmentRequest.class)));
                    case "DELETE" -> {
                        service.deleteDeploymentEnvironment(route.tenantId(), name, expectedRevision(exchange));
                        exchange.sendResponseHeaders(204, -1);
                        exchange.close();
                    }
                    default -> write(exchange, 405, Map.of("error", "deployment environments answer GET, PUT and DELETE"));
                }
                return;
            }
            if ("GET".equals(exchange.getRequestMethod()) && route.sessionEmitPlan()) {
                write(exchange, 200, service.emitPlan(route.tenantId(), route.assemblyId(), route.sessionId(),
                        queryParam(exchange, "environment"), requestPolicy(exchange)));
                return;
            }
            write(exchange, 404, Map.of("error", "unknown Studio tenant route"));
        } catch (com.unfurl.fabric.studio.FileStudioDeploymentSecrets.Conflict ex) {
            write(exchange, 409, Map.of("code", "SECRET_REVISION_CONFLICT", "error", ex.getMessage()));
        } catch (StudioDeploymentEnvironments.Invalid ex) {
            // Every problem with its field path, so the editor can mark each field (LLD, Deployment Environments).
            write(exchange, 400, Map.of("error", ex.getMessage(), "code", StudioDeploymentEnvironments.INVALID,
                    "problems", ex.problems()));
        } catch (StudioDeploymentEnvironments.Conflict ex) {
            write(exchange, 409, Map.of("error", ex.getMessage(), "code", StudioDeploymentEnvironments.CONFLICT,
                    "currentRevision", ex.currentRevision()));
        } catch (StudioDeploymentEnvironments.Unknown ex) {
            write(exchange, 404, Map.of("error", ex.getMessage(), "code", StudioDeploymentEnvironments.UNKNOWN));
        } catch (JsonProcessingException ex) {
            write(exchange, 400, Map.of("error", "malformed json body"));
        } catch (IllegalStateException ex) {
            if (ex.getMessage() != null && ex.getMessage().startsWith("SIGNING_")) {
                write(exchange, 500, Map.of("error", ex.getMessage()));
                return;
            }
            Throwable cause = ex.getCause();
            if (cause instanceof IOException io) {
                // Adapter boundary: preserve a JSON error for clients while retaining filesystem details in server logs.
                io.printStackTrace(System.err);
                write(exchange, 500, Map.of("code", "STUDIO_STORAGE_FAILED", "error", "Studio storage operation failed; inspect Fabric server logs for details"));
                return;
            }
            write(exchange, 500, Map.of("error", ex.getMessage()));
        } catch (IllegalArgumentException ex) {
            write(exchange, 400, Map.of("error", ex.getMessage()));
        } catch (RuntimeException ex) {
            write(exchange, 500, Map.of("error", ex.getMessage()));
        } catch (LinkageError ex) {
            write(exchange, 500, Map.of(
                    "error", "Studio server classpath is inconsistent; rebuild and restart the Studio server",
                    "detail", ex.getClass().getName() + ": " + ex.getMessage()));
        }
    }

    private void write(HttpExchange exchange, int status, Object body) throws IOException {
        byte[] bytes = mapper.writeValueAsBytes(body);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    private void writeBinary(HttpExchange exchange, int status, String mediaType, byte[] bytes) throws IOException {
        exchange.getResponseHeaders().set("Content-Type", mediaType);
        exchange.getResponseHeaders().set("Cache-Control", "public, immutable");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    private void writeEventStream(HttpExchange exchange, StudioSessionEvent event) throws IOException {
        byte[] bytes = encodeEvent(event);
        exchange.getResponseHeaders().set("Content-Type", "text/event-stream; charset=utf-8");
        exchange.getResponseHeaders().set("Cache-Control", "no-cache");
        exchange.sendResponseHeaders(200, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    private void writeLiveEventStream(HttpExchange exchange, StudioSessionEventSubscription subscription) throws IOException {
        exchange.getResponseHeaders().set("Content-Type", "text/event-stream; charset=utf-8");
        exchange.getResponseHeaders().set("Cache-Control", "no-cache");
        exchange.getResponseHeaders().set("Connection", "keep-alive");
        exchange.sendResponseHeaders(200, 0);
        try (subscription; var output = exchange.getResponseBody()) {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
            while (System.nanoTime() < deadline) {
                StudioSessionEvent event = subscription.poll(15, TimeUnit.SECONDS);
                byte[] bytes = event == null
                        ? ": keep-alive\n\n".getBytes(StandardCharsets.UTF_8)
                        : encodeEvent(event);
                output.write(bytes);
                output.flush();
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        } finally {
            exchange.close();
        }
    }

    private byte[] encodeEvent(StudioSessionEvent event) throws IOException {
        byte[] json = mapper.writeValueAsBytes(event);
        String body = "retry: 3000\n"
                + "id: " + event.eventId() + "\n"
                + "event: session\n"
                + "data: " + new String(json, StandardCharsets.UTF_8) + "\n\n";
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        return bytes;
    }

    /** Authorization Adapter: deployment side effects require platform operator permission in authenticated Studio. */
    private StudioAccessDecision deploymentAccess(HttpExchange exchange, String routeTenant) {
        return accessPolicy.authorizeDeployment(StudioPrincipal.fromHeaders(routeTenant,
                exchange.getRequestHeaders().getFirst("X-Unfurl-Tenant"), exchange.getRequestHeaders().getFirst("X-Unfurl-User"),
                exchange.getRequestHeaders().getFirst("X-Unfurl-Tenant-Memberships")));
    }

    private StudioAccessDecision authorize(HttpExchange exchange, String routeTenant) {
        return accessPolicy.authorize(StudioPrincipal.fromHeaders(
                routeTenant,
                exchange.getRequestHeaders().getFirst("X-Unfurl-Tenant"),
                exchange.getRequestHeaders().getFirst("X-Unfurl-User"),
                exchange.getRequestHeaders().getFirst("X-Unfurl-Tenant-Memberships")));
    }

    private static boolean tenantHeaderRequired() {
        String value = System.getProperty("unfurl.studio.requireTenantHeader");
        if (value == null || value.isBlank()) {
            value = System.getenv("UNFURL_STUDIO_REQUIRE_TENANT_HEADER");
        }
        return "true".equalsIgnoreCase(value);
    }

    private record Route(String tenantId, String assemblyId, String assetId, String admissionId, String diagnosticArtifactId, String exportArtifactId, String fileId, String sessionId, String catalogEntryId, String tail) {
        static Route parse(String path) {
            String prefix = "/studio/tenants/";
            if (!path.startsWith(prefix)) {
                throw new IllegalArgumentException("tenant route must start with " + prefix);
            }
            String remainder = path.substring(prefix.length());
            int slash = remainder.indexOf('/');
            if (slash < 0) {
                throw new IllegalArgumentException("tenant id is required");
            }
            String tenant = decode(remainder.substring(0, slash));
            String tail = remainder.substring(slash + 1);
            String assembly = "";
            String assetId = "";
            String admissionId = "";
            String diagnosticArtifactId = "";
            String exportArtifactId = "";
            String fileId = "";
            String sessionId = "";
            String catalogEntryId = "";
            String admissionPrefix = "catalog/admissions/";
            if (tail.startsWith(admissionPrefix)) {
                String admissionRemainder = tail.substring(admissionPrefix.length());
                int admissionSlash = admissionRemainder.indexOf('/');
                admissionId = decode(admissionSlash >= 0 ? admissionRemainder.substring(0, admissionSlash) : admissionRemainder);
                tail = admissionSlash >= 0
                        ? admissionPrefix + "{admissionId}/" + admissionRemainder.substring(admissionSlash + 1)
                        : admissionPrefix + "{admissionId}";
            }
            String diagnosticPrefix = "diagnostic-artifacts/";
            if (tail.startsWith(diagnosticPrefix)) {
                String diagnosticRemainder = tail.substring(diagnosticPrefix.length());
                int diagnosticSlash = diagnosticRemainder.indexOf('/');
                diagnosticArtifactId = decode(diagnosticSlash >= 0 ? diagnosticRemainder.substring(0, diagnosticSlash) : diagnosticRemainder);
                tail = diagnosticSlash >= 0
                        ? diagnosticPrefix + "{artifactId}/" + diagnosticRemainder.substring(diagnosticSlash + 1)
                        : diagnosticPrefix + "{artifactId}";
            }
            String exportPrefix = "exports/";
            if (tail.startsWith(exportPrefix)) {
                String exportRemainder = tail.substring(exportPrefix.length());
                int exportSlash = exportRemainder.indexOf('/');
                exportArtifactId = decode(exportSlash >= 0 ? exportRemainder.substring(0, exportSlash) : exportRemainder);
                tail = exportSlash >= 0
                        ? exportPrefix + "{artifactId}/" + exportRemainder.substring(exportSlash + 1)
                        : exportPrefix + "{artifactId}";
            }
            String filePrefix = "files/";
            if (tail.startsWith(filePrefix)) {
                String fileRemainder = tail.substring(filePrefix.length());
                int fileSlash = fileRemainder.indexOf('/');
                fileId = decode(fileSlash >= 0 ? fileRemainder.substring(0, fileSlash) : fileRemainder);
                tail = fileSlash >= 0
                        ? filePrefix + "{fileId}/" + fileRemainder.substring(fileSlash + 1)
                        : filePrefix + "{fileId}";
            }
            String assemblyPrefix = "assemblies/";
            if (tail.startsWith(assemblyPrefix)) {
                String assemblyRemainder = tail.substring(assemblyPrefix.length());
                int assemblySlash = assemblyRemainder.indexOf('/');
                if (assemblySlash >= 0) {
                    assembly = decode(assemblyRemainder.substring(0, assemblySlash));
                    tail = assemblyPrefix + "{assemblyId}/" + assemblyRemainder.substring(assemblySlash + 1);
                }
            }
            String assetPrefix = "assets/";
            if (tail.startsWith(assetPrefix)) {
                String assetRemainder = tail.substring(assetPrefix.length());
                int assetSlash = assetRemainder.indexOf('/');
                assetId = decode(assetSlash >= 0 ? assetRemainder.substring(0, assetSlash) : assetRemainder);
                tail = assetSlash >= 0
                        ? assetPrefix + "{assetId}/" + assetRemainder.substring(assetSlash + 1)
                        : assetPrefix + "{assetId}";
            }
            String catalogEntryPrefix = "catalog/";
            if (tail.startsWith(catalogEntryPrefix)
                    && !tail.startsWith(admissionPrefix)
                    && !"catalog/admissions".equals(tail)
                    && !"catalog/snapshot".equals(tail)) {
                String catalogEntryRemainder = tail.substring(catalogEntryPrefix.length());
                int catalogEntrySlash = catalogEntryRemainder.indexOf('/');
                catalogEntryId = decode(catalogEntrySlash >= 0
                        ? catalogEntryRemainder.substring(0, catalogEntrySlash)
                        : catalogEntryRemainder);
                tail = catalogEntrySlash >= 0
                        ? catalogEntryPrefix + "{catalogEntryId}/" + catalogEntryRemainder.substring(catalogEntrySlash + 1)
                        : catalogEntryPrefix + "{catalogEntryId}";
            }
            String sessionPrefix = "assemblies/{assemblyId}/sessions/";
            if (tail.startsWith(sessionPrefix)) {
                String sessionRemainder = tail.substring(sessionPrefix.length());
                int sessionSlash = sessionRemainder.indexOf('/');
                sessionId = decode(sessionSlash >= 0 ? sessionRemainder.substring(0, sessionSlash) : sessionRemainder);
                tail = sessionSlash >= 0
                        ? sessionPrefix + "{sessionId}/" + sessionRemainder.substring(sessionSlash + 1)
                        : sessionPrefix + "{sessionId}";
            }
            return new Route(tenant, assembly, assetId, admissionId, diagnosticArtifactId, exportArtifactId, fileId, sessionId, catalogEntryId, tail);
        }

        boolean catalogList() {
            return "catalog".equals(tail);
        }

        boolean catalogAdmission() {
            return "catalog/admissions".equals(tail);
        }

        /**
         * Route predicate: matches tenant-scoped file registry reads.
         */
        boolean files() {
            return "files".equals(tail);
        }

        /**
         * Route predicate: matches tenant-scoped file registry content reads.
         */
        boolean fileContent() {
            return "files/{fileId}/content".equals(tail);
        }

        /**
         * Route predicate: matches tenant-level historical draft sessions.
         */
        boolean sessionHistory() {
            return "sessions".equals(tail);
        }

        boolean catalogSnapshot() {
            return "catalog/snapshot".equals(tail);
        }

        /**
         * Route predicate: matches tenant catalog entry commands where the catalog
         * entry id is a single URL-encoded path segment.
         */
        boolean catalogEntry() {
            return "catalog/{catalogEntryId}".equals(tail);
        }

        boolean catalogAdmissionClaimBundle() {
            return "catalog/admissions/{admissionId}/claims.zip".equals(tail);
        }

        boolean diagnosticArtifactContent() {
            return "diagnostic-artifacts/{artifactId}/content".equals(tail);
        }

        /**
         * Route predicate: matches tenant-scoped compile/export artifact downloads.
         */
        boolean exportArtifactContent() {
            return "exports/{artifactId}/content".equals(tail);
        }

        boolean asset() {
            return "assets/{assetId}".equals(tail);
        }

        boolean assetContent() {
            return "assets/{assetId}/content".equals(tail);
        }

        boolean needsExtraction() {
            return "assemblies/{assemblyId}/needs/extract".equals(tail);
        }

        boolean assemblyList() {
            return "assemblies".equals(tail);
        }

        boolean assemblyCreate() {
            return "assemblies".equals(tail);
        }

        boolean dynamicDcp() {
            return "assemblies/{assemblyId}/dynamic-dcp".equals(tail);
        }

        boolean dynamicDcpProjection() {
            return "assemblies/{assemblyId}/dynamic-dcp/project".equals(tail);
        }

        boolean replacementCandidates() {
            return "assemblies/{assemblyId}/dynamic-dcp/replacements".equals(tail);
        }

        boolean connectionCandidates() {
            return "assemblies/{assemblyId}/dynamic-dcp/connection-candidates".equals(tail);
        }

        boolean assemblySnapshot() {
            return "assemblies/{assemblyId}/snapshot".equals(tail);
        }

        boolean saveDraft() {
            return "assemblies/{assemblyId}/drafts/save".equals(tail);
        }

        boolean layout() {
            return "assemblies/{assemblyId}/layout".equals(tail);
        }

        boolean sessions() {
            return "assemblies/{assemblyId}/sessions".equals(tail);
        }

        boolean session() {
            return "assemblies/{assemblyId}/sessions/{sessionId}".equals(tail);
        }

        boolean sessionEvents() {
            return "assemblies/{assemblyId}/sessions/{sessionId}/events".equals(tail);
        }

        boolean sessionHeartbeat() {
            return "assemblies/{assemblyId}/sessions/{sessionId}/collaborators/heartbeat".equals(tail);
        }

        boolean sessionIntents() {
            return "assemblies/{assemblyId}/sessions/{sessionId}/intents".equals(tail);
        }

        boolean sessionCompile() {
            return "assemblies/{assemblyId}/sessions/{sessionId}/compile".equals(tail);
        }

        /**
         * Route predicate and parameter: one perspective overlay, {@code assemblies/{assemblyId}/overlays/{overlay}}
         * (LLD-fabric-studio-api, StudioOverlayAnnotations). The overlay id is one path segment; the service refuses an
         * unknown or unbuilt overlay.
         */
        java.util.Optional<String> overlay() {
            String prefix = "assemblies/{assemblyId}/overlays/";
            if (!tail.startsWith(prefix) || tail.length() == prefix.length() || tail.indexOf('/', prefix.length()) >= 0) {
                return java.util.Optional.empty();
            }
            return java.util.Optional.of(decode(tail.substring(prefix.length())));
        }

        /**
         * Route predicate and parameter: a Studio view's typed data, {@code assemblies/{assemblyId}/views/{view}}
         * (LLD-fabric-studio-api, StudioViewProjection). The view id is one path segment; the service refuses an unknown
         * one with VIEW_UNKNOWN.
         */
        java.util.Optional<String> view() {
            String prefix = "assemblies/{assemblyId}/views/";
            if (!tail.startsWith(prefix) || tail.length() == prefix.length() || tail.indexOf('/', prefix.length()) >= 0) {
                return java.util.Optional.empty();
            }
            return java.util.Optional.of(decode(tail.substring(prefix.length())));
        }

        /** Route predicate: two compile records of a session compared (LLD-fabric-studio-api, Contract diff). */
        boolean sessionContractDiff() {
            return "assemblies/{assemblyId}/sessions/{sessionId}/contract-diff".equals(tail);
        }

        /** Route predicate: the tenant's deployment environments (LLD-fabric-studio-api, Deployment Environments). */
        boolean deploymentEnvironments() {
            return "deployment-environments".equals(tail);
        }

        /**
         * Route predicate and parameter: one deployment environment, {@code deployment-environments/{name}}. The name is
         * one path segment; the service checks it.
         */
        java.util.Optional<String> deploymentEnvironment() {
            String prefix = "deployment-environments/";
            if (!tail.startsWith(prefix) || tail.length() == prefix.length() || tail.indexOf('/', prefix.length()) >= 0) {
                return java.util.Optional.empty();
            }
            return java.util.Optional.of(decode(tail.substring(prefix.length())));
        }

        /** Route predicate: a session's emit-plan preview (LLD-fabric-studio-api, StudioEmitPlanPreview). */
        boolean sessionEmitPlan() {
            return "assemblies/{assemblyId}/sessions/{sessionId}/emit-plan".equals(tail);
        }

        /** Route predicate: a compile record's signed envelope verified (LLD-fabric-studio-api, verification). */
        boolean sessionVerify() {
            return "assemblies/{assemblyId}/sessions/{sessionId}/verify".equals(tail);
        }

        private static String decode(String value) {
            return URLDecoder.decode(value, StandardCharsets.UTF_8);
        }
    }

    /**
     * The {@code expectedRevision} query parameter of a revision-checked delete, or {@code 400 ENVIRONMENT_INVALID} when
     * it is missing or not a whole number.
     */
    private static long expectedRevision(HttpExchange exchange) {
        String value = queryParam(exchange, "expectedRevision");
        try {
            return Long.parseLong(value == null ? "" : value.trim());
        } catch (NumberFormatException notANumber) {
            throw new StudioDeploymentEnvironments.Invalid(List.of(new StudioDeploymentEnvironments.Problem(
                    "expectedRevision", "a delete names the revision it expects, as a whole number")));
        }
    }

    /**
     * A required revision query parameter, or {@code 400 CONTRACT_DIFF_INVALID} naming it when it is missing or not a
     * non-negative number.
     */
    private static long requiredRevision(HttpExchange exchange, String name) {
        Long revision = optionalRevision(exchange, name);
        if (revision == null) {
            throw new IllegalArgumentException("CONTRACT_DIFF_INVALID: " + name + " is required");
        }
        return revision;
    }

    /** An optional revision query parameter: null when absent, {@code 400 CONTRACT_DIFF_INVALID} when malformed. */
    private static Long optionalRevision(HttpExchange exchange, String name) {
        if (!queryParamPresent(exchange, name)) {
            return null;
        }
        String value = queryParam(exchange, name).trim();
        try {
            long revision = Long.parseLong(value);
            if (revision < 0) {
                throw new NumberFormatException("negative");
            }
            return revision;
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException("CONTRACT_DIFF_INVALID: " + name + " must be a non-negative revision, got '"
                    + value + "'");
        }
    }

    /**
     * The policy a freshness-checked read would compile with now: the {@code deploymentPolicy} query parameter, URL-
     * encoded JSON in the {@code StudioDeploymentPolicyDraft} shape (LLD-fabric-studio-api, Compile records and
     * freshness). Absent means the request names no policy; anything that does not parse as that shape is
     * {@code 400 DEPLOYMENT_POLICY_INVALID}. Fabric hashes it; the client never does.
     */
    private Optional<StudioDeploymentPolicyDraft> requestPolicy(HttpExchange exchange) {
        if (!queryParamPresent(exchange, "deploymentPolicy")) {
            return Optional.empty();
        }
        String json = queryParam(exchange, "deploymentPolicy");
        try {
            StudioDeploymentPolicyDraft policy = json.isBlank() ? null
                    : mapper.readValue(json, StudioDeploymentPolicyDraft.class);
            if (policy == null) {
                throw new IllegalArgumentException("DEPLOYMENT_POLICY_INVALID: deploymentPolicy is empty");
            }
            return Optional.of(policy);
        } catch (JsonProcessingException ex) {
            throw new IllegalArgumentException("DEPLOYMENT_POLICY_INVALID: deploymentPolicy is not a deployment policy: "
                    + ex.getOriginalMessage());
        }
    }

    /** Whether a query parameter is present at all, even with an empty value. */
    private static boolean queryParamPresent(HttpExchange exchange, String name) {
        String query = exchange.getRequestURI().getRawQuery();
        if (query == null || query.isBlank()) {
            return false;
        }
        for (String pair : query.split("&")) {
            int equals = pair.indexOf('=');
            String key = equals < 0 ? pair : pair.substring(0, equals);
            if (name.equals(URLDecoder.decode(key, StandardCharsets.UTF_8))) {
                return true;
            }
        }
        return false;
    }

    private static String queryParam(HttpExchange exchange, String name) {
        String query = exchange.getRequestURI().getRawQuery();
        if (query == null || query.isBlank()) {
            return "";
        }
        for (String pair : query.split("&")) {
            int equals = pair.indexOf('=');
            String key = equals < 0 ? pair : pair.substring(0, equals);
            if (name.equals(URLDecoder.decode(key, StandardCharsets.UTF_8))) {
                String value = equals < 0 ? "" : pair.substring(equals + 1);
                return URLDecoder.decode(value, StandardCharsets.UTF_8);
            }
        }
        return "";
    }
}
