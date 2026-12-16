package com.unfurl.fabric.deploy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.unfurl.deployment.spi.DeploymentWorker;
import com.unfurl.fabric.studio.StudioJson;

import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Map;
import java.util.TreeMap;

/**
 * Repository Adapter shared by the worker's HTTP ports (D-FT functional tests, D-CX configuration export): the platform's
 * operator-owned mapping of tenant, environment and service alias to an exact origin and an optional worker-private
 * bearer-token file ({@code unfurl.worker.functional.endpoints} or {@code UNFURL_WORKER_FUNCTIONAL_ENDPOINTS}). Nothing a
 * request carries can add an origin or a credential; an unmapped alias is simply absent.
 */
final class WorkerServiceEndpoints {
    private static final ObjectMapper JSON = StudioJson.mapper();

    private WorkerServiceEndpoints() {
    }

    /**
     * The aliases mapped for one tenant and environment, sorted.
     *
     * @throws IllegalArgumentException when the platform setting is malformed or over its bounds
     */
    static Map<String, HttpFunctionalTestRunner.Endpoint> forScope(DeploymentWorker.Environment scope) throws Exception {
        String setting = System.getProperty("unfurl.worker.functional.endpoints",
                System.getenv().getOrDefault("UNFURL_WORKER_FUNCTIONAL_ENDPOINTS", "{}"));
        if (setting.length() > 65536) throw new IllegalArgumentException("Test binding configuration exceeds limit");
        JsonNode node = JSON.readTree(setting.isBlank() ? "{}" : setting).path(scope.tenant()).path(scope.name());
        Map<String, HttpFunctionalTestRunner.Endpoint> values = new TreeMap<>();
        if (node.isMissingNode()) return values;
        if (!node.isObject() || node.size() > 64) throw new IllegalArgumentException("Invalid test service bindings");
        var fields = node.fields();
        while (fields.hasNext()) {
            var field = fields.next();
            values.put(field.getKey(), JSON.treeToValue(field.getValue(), HttpFunctionalTestRunner.Endpoint.class));
        }
        return values;
    }

    /**
     * Credential Adapter: the bearer token an endpoint names, confined to the worker's credential folder; an oversized or
     * header-unsafe file is refused without echoing it.
     */
    static String bearerToken(Path credentials, HttpFunctionalTestRunner.Endpoint endpoint) throws Exception {
        Path file = DeploymentWorkspace.confined(credentials, Path.of(endpoint.bearerTokenFile()));
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.size(file) > 16384) throw new IllegalArgumentException("Test credential unavailable");
        String value = Files.readString(file).trim();
        if (value.isEmpty() || value.chars().anyMatch(c -> c <= 32 || c == 127)) throw new IllegalArgumentException("Test credential invalid");
        return value;
    }
}
