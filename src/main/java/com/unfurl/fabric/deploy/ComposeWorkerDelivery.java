package com.unfurl.fabric.deploy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import com.unfurl.deployment.policy.DeploymentTarget;
import com.unfurl.fabric.studio.StudioPrivateFiles;
import java.nio.file.*;
import java.util.*;

/** Delivery Adapter: converts generated directory binds into scoped named-volume subpaths without editing emitted artifacts. */
public final class ComposeWorkerDelivery {
    private final Path root;
    private final String volume;
    private final ObjectMapper yaml = new ObjectMapper(new YAMLFactory());
    /** Requires an explicit shared-volume name; native-host workers use a different delivery Strategy. */
    public ComposeWorkerDelivery(Path root, String volume) {
        this(root, volume, false);
    }
    /** Factory: explicitly selects daemon-visible native paths while retaining digest and scope validation. */
    public static ComposeWorkerDelivery nativePaths(Path root) { return new ComposeWorkerDelivery(root, null, true); }
    /** Builds only one of the two explicit delivery policies; absence of a volume is never an implicit fallback. */
    private ComposeWorkerDelivery(Path root, String volume, boolean nativePaths) {
        this.root = root.toAbsolutePath().normalize();
        if (!nativePaths && (volume == null || !volume.matches("[a-zA-Z0-9][a-zA-Z0-9_.-]{0,127}"))) throw new IllegalArgumentException("Shared workspace volume is required");
        this.volume = volume;
    }
    /** Materializes a separate delivery file; source files remain covered by the controller's plan digest. */
    @SuppressWarnings("unchecked")
    public DeploymentTarget prepare(Path plan, DeploymentTarget target) throws java.io.IOException {
        Path source = DeploymentWorkspace.confined(root, plan.resolve("docker-compose.yaml"));
        if (Files.size(source) > 4 * 1024 * 1024) throw new java.io.IOException("Compose delivery file exceeds its size limit");
        Map<String, Object> document = yaml.readValue(Files.readAllBytes(source), Map.class);
        Object servicesValue = document.get("services");
        if (!(servicesValue instanceof Map<?, ?> services)) throw new java.io.IOException("Compose services are required");
        boolean mounted = false;
        for (Object serviceValue : services.values()) {
            if (!(serviceValue instanceof Map<?, ?>)) throw new java.io.IOException("Invalid Compose service");
            Map<String, Object> service = (Map<String, Object>) serviceValue;
            if (!service.containsKey("volumes")) continue;
            if (!(service.get("volumes") instanceof List<?> mounts)) throw new java.io.IOException("Invalid Compose mounts");
            List<Object> delivery = new ArrayList<>();
            for (Object mount : mounts) {
                if (!(mount instanceof String text)) throw new java.io.IOException("Unsupported generated Compose mount syntax");
                String[] parts = text.split(":", -1);
                if (parts.length < 2 || parts.length > 3) throw new java.io.IOException("Unsupported generated Compose mount");
                String input = parts[0];
                if (!input.startsWith(".") && !input.startsWith("/")) { delivery.add(mount); continue; }
                // Every workload-mounted input must be inside the exact tree covered by the request digest.
                Path path = DeploymentWorkspace.confined(plan, plan.resolve(input).normalize());
                if (!Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) throw new java.io.IOException("Worker delivery supports directory mounts only");
                if (parts.length != 3 || !parts[2].equals("ro")) throw new java.io.IOException("Generated workspace mounts must be read-only");
                if (volume == null) { delivery.add(mount); continue; }
                String subpath = root.relativize(path).toString().replace('\\', '/');
                if (subpath.isEmpty()) throw new java.io.IOException("Mounting the whole workspace is refused");
                delivery.add(Map.of("type", "volume", "source", "unfurl-worker-workspace", "target", parts[1],
                        "read_only", true, "volume", Map.of("subpath", subpath)));
                mounted = true;
            }
            service.put("volumes", delivery);
        }
        if (volume == null) return target;
        if (mounted) {
            Map<String, Object> volumes = (Map<String, Object>) document.computeIfAbsent("volumes", ignored -> new LinkedHashMap<>());
            if (volumes.containsKey("unfurl-worker-workspace")) throw new java.io.IOException("Workspace volume alias conflicts with generated resources");
            volumes.put("unfurl-worker-workspace", Map.of("external", true, "name", volume));
        }
        Path delivery = DeploymentWorkspace.confined(root, plan.getParent().resolve("delivery/worker-compose.yaml"));
        StudioPrivateFiles.write(delivery, yaml.writeValueAsBytes(document), true);
        StudioPrivateFiles.write(delivery.resolveSibling("delivery.sha256"), DeploymentWorkspace.hash(Files.readAllBytes(delivery))
                .getBytes(java.nio.charset.StandardCharsets.US_ASCII), true);
        Map<String, String> options = new HashMap<>(target.options()); options.put("composeFile", "../delivery/worker-compose.yaml");
        return new DeploymentTarget(target.kind(), target.environment(), target.region(), target.endpoint(), options, target.credentialRefs());
    }
}
