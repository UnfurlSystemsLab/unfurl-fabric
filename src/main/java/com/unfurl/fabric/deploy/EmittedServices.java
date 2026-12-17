package com.unfurl.fabric.deploy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.TreeMap;

/**
 * Projector over an emitted plan: the services it declares, by service alias, with the plan component each one runs. The
 * emitters name a service's component in {@code com.unfurl.component}: a Compose service's label, a Kubernetes Service's
 * annotation. Shared by the controller, which turns components into service aliases (D-CX), and the worker, which checks
 * that every alias it is asked to call was emitted (D-FT, D-CX).
 */
public final class EmittedServices {
    /** The label or annotation naming a service's plan component. */
    public static final String COMPONENT = "com.unfurl.component";
    private static final ObjectMapper YAML = new ObjectMapper(new YAMLFactory());

    private EmittedServices() {
    }

    /**
     * Every service the plan declares, alias to plan component id; a service without a component (none is emitted today)
     * maps to the empty string. A target kind without services yields an empty map.
     *
     * @param plan       the emitted plan folder
     * @param targetKind the plan's target kind
     */
    public static Map<String, String> byAlias(Path plan, String targetKind) throws IOException {
        Map<String, String> services = new TreeMap<>();
        if ("local-compose".equals(targetKind)) {
            YAML.readTree(Files.readAllBytes(plan.resolve("docker-compose.yaml"))).path("services").fields()
                    .forEachRemaining(service -> services.put(service.getKey(), service.getValue().path("labels").path(COMPONENT).asText("")));
        } else if ("k8s".equals(targetKind)) {
            try (var entries = YAML.readerFor(JsonNode.class).readValues(Files.readAllBytes(plan.resolve("manifests/unfurl-manifests.yaml")))) {
                while (entries.hasNext()) {
                    JsonNode item = (JsonNode) entries.next();
                    if (item != null && item.path("kind").asText().equals("Service")) {
                        services.put(item.at("/metadata/name").asText(), item.at("/metadata/annotations").path(COMPONENT).asText(""));
                    }
                }
            }
        }
        return services;
    }
}
