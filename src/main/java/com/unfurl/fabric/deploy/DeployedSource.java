package com.unfurl.fabric.deploy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.unfurl.deployment.spi.DeploymentWorker;
import com.unfurl.fabric.studio.StudioJson;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;

/**
 * Specification shared by the worker's reads of a deployed source (D-FT functional tests, D-CX configuration export): before
 * any application request, the worker proves from its own records that the operation reads the current successful
 * {@code APPLY} of its tenant and environment, with the pinned contract, environment, target and plan, that its workload is
 * the one the controller pinned, and which services the retained deployment emitted. It also returns the identity
 * presence and workload fingerprint the successful {@code APPLY} observed, against which drift is judged.
 *
 * @param workload            the pinned workload's bytes
 * @param services            the service aliases the retained deployment emitted (Compose services, Kubernetes Services)
 * @param identity            whether the signed composition carries identity, as observed at {@code APPLY}
 * @param baselineFingerprint the workload fingerprint observed after the successful {@code APPLY}
 */
record DeployedSource(byte[] workload, Set<String> services, boolean identity, String baselineFingerprint) {
    private static final ObjectMapper JSON = StudioJson.mapper().copy().configure(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, true)
            .configure(MapperFeature.SORT_PROPERTIES_ALPHABETICALLY, true);

    /** Defensive copies. */
    DeployedSource {
        workload = workload.clone();
        services = Set.copyOf(services);
    }

    /** The pinned workload's bytes, copied. */
    @Override
    public byte[] workload() {
        return workload.clone();
    }

    /**
     * Verifies the operation's source and workload.
     *
     * @param root         the worker's workspace root
     * @param invocation   the operation's invocation
     * @param plan         the operation's plan folder (a copy of the source's retained plan plus the workload)
     * @param journal      the operation's controller journal, naming the source deployment and the workload's SHA-256
     * @param workloadFile the workload's file name in the plan
     * @param maxWorkload  the workload's size bound
     * @throws SecurityException naming the broken provenance rule, never a value
     */
    static DeployedSource verify(Path root, DeploymentWorker.Invocation invocation, Path plan, JsonNode journal,
                                 String workloadFile, int maxWorkload) throws Exception {
        String sourceId = UUID.fromString(journal.path("sourceDeploymentId").asText()).toString();
        Path source = DeploymentWorkspace.operation(root, invocation.scope().tenant(), invocation.scope().name(), sourceId);
        DeploymentWorkspace.confined(root, source);
        var sourceJournal = JSON.readTree(Files.readAllBytes(source.resolveSibling(sourceId + ".json")));
        var retained = JSON.readTree(Files.readAllBytes(source.resolve("deployment-package.json")));
        if (!sourceJournal.path("status").asText().equals("SUCCEEDED") || !sourceJournal.path("action").asText("APPLY").equals("APPLY")
                || !sourceJournal.path("tenant").asText().equals(invocation.scope().tenant())
                || !sourceJournal.path("environment").asText().equals(invocation.scope().name())
                || !sourceJournal.path("contractHash").equals(journal.path("contractHash"))
                || !sourceJournal.path("environmentHash").equals(journal.path("environmentHash"))
                || !JSON.treeToValue(retained.path("target"), com.unfurl.deployment.policy.DeploymentTarget.class).equals(invocation.target())
                || !retained.path("digest").asText().equals(DeploymentWorkspace.digest(source.resolve("out"))))
            throw new SecurityException("Source provenance refused");
        try (var journals = Files.list(source.getParent())) {
            var latest = journals.filter(file -> file.getFileName().toString().matches("[0-9a-f-]{36}\\.json"))
                    .map(file -> { try { return JSON.readTree(Files.readAllBytes(file)); } catch (java.io.IOException invalid) { throw new IllegalArgumentException("Deployment journal unavailable"); } })
                    .filter(item -> item.path("action").asText("APPLY").equals("APPLY") && item.path("status").asText().equals("SUCCEEDED"))
                    .max(Comparator.comparing(item -> java.time.Instant.parse(item.path("updatedAt").asText())));
            if (latest.isEmpty() || !latest.get().path("id").asText().equals(sourceId)) throw new SecurityException("Source is superseded");
        }
        byte[] workload = Files.readAllBytes(plan.resolve(workloadFile));
        if (workload.length > maxWorkload || !DeploymentWorkspace.hash(workload).equals(journal.path("workloadSha256").asText()))
            throw new SecurityException("Workload pin refused");
        Set<String> services = EmittedServices.byAlias(plan, invocation.target().kind()).keySet();
        var baseline = JSON.readTree(Files.readAllBytes(source.resolve("worker-observed.json")));
        if (!baseline.path("identity").isBoolean()) throw new SecurityException("Signed identity baseline unavailable");
        return new DeployedSource(workload, services, baseline.path("identity").asBoolean(), baseline.path("fingerprint").asText());
    }
}
