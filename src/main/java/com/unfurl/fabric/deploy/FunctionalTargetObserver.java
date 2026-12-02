package com.unfurl.fabric.deploy;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import com.unfurl.deployment.spi.*;
import com.unfurl.deployment.policy.DeploymentTarget;
import com.unfurl.fabric.studio.StudioJson;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;

/** Adapter: observes real workload identities and image IDs without exposing tool output or credentials to test results. */
public final class FunctionalTargetObserver implements FunctionalTestRunner.Observer {
    private final ObjectMapper json = StudioJson.mapper();

    /** Strategy dispatch is restricted to installed target kinds; unknown runtimes cannot fabricate a baseline. */
    public String fingerprint(DeploymentWorker.Environment scope, DeploymentTarget target, Path plan) throws Exception {
        Map<String, Object> observed = new TreeMap<>();
        if (target.kind().equals("local-compose")) compose(scope, plan, observed);
        else if (target.kind().equals("k8s")) kubernetes(target, plan, observed);
        else throw new IllegalArgumentException("Functional observation is unavailable for this target");
        if (observed.isEmpty()) throw new IllegalArgumentException("No deployed workload observed");
        return DeploymentWorkspace.hash(json.writeValueAsBytes(observed));
    }

    /** Docker Adapter: exact project/service labels, running state and immutable image IDs form the deployment baseline. */
    private void compose(DeploymentWorker.Environment scope, Path plan, Map<String, Object> observed) throws Exception {
        var desired = new ObjectMapper(new YAMLFactory()).readTree(Files.readAllBytes(plan.resolve("docker-compose.yaml"))).path("services");
        String project = "studio-" + UUID.nameUUIDFromBytes((scope.tenant() + "\u0000" + scope.name()).getBytes(java.nio.charset.StandardCharsets.UTF_8));
        String ids = run(List.of("docker", "ps", "-a", "--filter", "label=com.docker.compose.project=" + project, "--format", "{{.ID}}"));
        List<String> names = ids.lines().filter(s -> !s.isBlank()).toList();
        if (names.isEmpty() || names.size() > 64) throw new IllegalArgumentException("Deployed containers are unavailable");
        String format = "{\"id\":{{json .Id}},\"image\":{{json .Image}},\"running\":{{json .State.Running}},\"health\":{{if .State.Health}}{{json .State.Health.Status}}{{else}}\"unchecked\"{{end}},\"labels\":{{json .Config.Labels}}}";
        var command = new ArrayList<>(List.of("docker", "inspect", "--format", format)); command.addAll(names);
        for (String line : run(command).lines().toList()) {
            var item = json.readTree(line); String service = item.path("labels").path("com.docker.compose.service").asText();
            var expected = desired.path(service);
            if (expected.isMissingNode() || !item.path("running").asBoolean() || !Set.of("healthy", "unchecked").contains(item.path("health").asText())
                    || !expected.path("labels").path("com.unfurl.component").asText().equals(item.path("labels").path("com.unfurl.component").asText())
                    || observed.put(service, Map.of("id", item.path("id").asText(), "image", item.path("image").asText())) != null)
                throw new IllegalArgumentException("Deployment identity or readiness changed");
        }
        if (observed.size() != desired.size()) throw new IllegalArgumentException("Deployment service set changed");
    }

    /** Kubernetes Adapter: owned revision-matching ready Deployments and actual pod image IDs form the baseline. */
    private void kubernetes(DeploymentTarget target, Path plan, Map<String, Object> observed) throws Exception {
        var base = new ArrayList<String>(List.of("kubectl"));
        for (String key : List.of("context", "namespace", "kubeconfig")) {
            String value = target.options().get(key); if (value != null) { base.add("--" + key); base.add(value); }
        }
        if (target.endpoint().isPresent()) { base.add("--server"); base.add(target.endpoint().get()); }
        base.add("--request-timeout=10s");
        String selector = "unfurl.dev/deployment-instance=" + target.options().get("deploymentInstance");
        var commands = new ArrayList<>(base); commands.addAll(List.of("get", "deployments", "-l", selector, "-o", "json"));
        var deployments = json.readTree(run(commands)).path("items");
        var desired = new ObjectMapper(new YAMLFactory()).readerFor(JsonNode.class)
                .readValues(Files.readAllBytes(plan.resolve("manifests/unfurl-manifests.yaml")));
        Set<String> expected = new HashSet<>();
        try (desired) { while (desired.hasNext()) { JsonNode node = (JsonNode) desired.next(); if (node != null && node.path("kind").asText().equals("Deployment")) expected.add(node.at("/metadata/name").asText()); } }
        for (JsonNode deployment : deployments) {
            String name = deployment.at("/metadata/name").asText(); int replicas = deployment.at("/spec/replicas").asInt(1);
            if (!expected.remove(name) || replicas < 1 || deployment.at("/status/availableReplicas").asInt() < replicas
                    || deployment.at("/status/updatedReplicas").asInt() < replicas
                    || deployment.at("/status/observedGeneration").asLong() < deployment.at("/metadata/generation").asLong()
                    || !target.options().get("deploymentRevision").equals(deployment.path("metadata").path("annotations").path("unfurl.dev/contract").asText()))
                throw new IllegalArgumentException("Deployment revision or readiness changed");
            observed.put(name, Map.of("uid", deployment.at("/metadata/uid").asText(), "generation", deployment.at("/metadata/generation").asLong(), "spec", deployment.path("spec")));
        }
        if (!expected.isEmpty()) throw new IllegalArgumentException("Deployed workloads are missing");
        commands = new ArrayList<>(base); commands.addAll(List.of("get", "pods", "-l", selector, "-o", "json"));
        Set<String> images = new TreeSet<>();
        for (JsonNode pod : json.readTree(run(commands)).path("items")) {
            if (!pod.at("/metadata/deletionTimestamp").isMissingNode()) continue;
            for (JsonNode status : pod.path("status").path("containerStatuses")) {
                if (!status.path("ready").asBoolean() || status.path("imageID").asText().isBlank()) throw new IllegalArgumentException("Pod image readiness unavailable");
                images.add(status.path("imageID").asText());
            }
        }
        if (images.isEmpty()) throw new IllegalArgumentException("Actual workload images unavailable");
        observed.put("images", images);
    }

    /** Process Adapter: no shell, bounded stdout, discarded stderr and a deadline; tool output remains private. */
    private static String run(List<String> command) throws Exception {
        Process process = new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.DISCARD).start();
        try (var reader = Executors.newVirtualThreadPerTaskExecutor()) {
            var output = reader.submit(() -> process.getInputStream().readNBytes(2 * 1024 * 1024 + 1));
            try {
                if (!process.waitFor(15, TimeUnit.SECONDS) || process.exitValue() != 0) throw new java.io.IOException("Workload observation unavailable");
                byte[] bytes = output.get(2, TimeUnit.SECONDS);
                if (bytes.length > 2 * 1024 * 1024) throw new java.io.IOException("Observation exceeds limit");
                return new String(bytes, java.nio.charset.StandardCharsets.UTF_8);
            } finally { process.destroyForcibly(); process.getInputStream().close(); output.cancel(true); }
        }
    }
}
