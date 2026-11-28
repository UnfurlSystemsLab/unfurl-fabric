package com.unfurl.fabric.studio;

/**
 * Read model: Fabric's record of one Studio assembly (LLD-fabric-studio-api, Assemblies).
 *
 * <p>{@code currentSessionId} names the assembly's open draft, the session most recently started or edited in it, which
 * Studio reopens on load; {@code currentCandidateId} and {@code sceneRevision} are that session's. It is empty for an
 * assembly no draft has been started in (LLD-fabric-studio-api, The open draft).
 *
 * @param tenantId                the tenant.
 * @param assemblyId              the assembly.
 * @param targetApplicationName   the application the assembly builds; named after the assembly until one is named.
 * @param defaultDeploymentTarget the operator's deployment target, or empty.
 * @param needsId                 the open draft's needs, or empty.
 * @param deploymentShape         the chosen shape, or empty: Fabric never defaults one.
 * @param currentCandidateId      the open draft's current candidate, or empty.
 * @param sceneRevision           the open draft's revision.
 * @param currentSessionId        the open draft's session id, or empty.
 */
public record StudioAssemblySummary(
        String tenantId,
        String assemblyId,
        String targetApplicationName,
        String defaultDeploymentTarget,
        String needsId,
        String deploymentShape,
        String currentCandidateId,
        int sceneRevision,
        String currentSessionId
) {
    /** Invariant constructor: requires the tenant and assembly, and reads absent text as empty. */
    public StudioAssemblySummary {
        if (tenantId == null || tenantId.isBlank()) {
            throw new IllegalArgumentException("tenantId is required");
        }
        if (assemblyId == null || assemblyId.isBlank()) {
            throw new IllegalArgumentException("assemblyId is required");
        }
        targetApplicationName = targetApplicationName == null || targetApplicationName.isBlank()
                ? assemblyId
                : targetApplicationName;
        defaultDeploymentTarget = defaultDeploymentTarget == null ? "" : defaultDeploymentTarget;
        needsId = needsId == null ? "" : needsId;
        // An unchosen shape stays empty: Fabric never defaults one (LLD-fabric-studio-api, Assembly records).
        deploymentShape = deploymentShape == null ? "" : deploymentShape;
        currentCandidateId = currentCandidateId == null ? "" : currentCandidateId;
        currentSessionId = currentSessionId == null ? "" : currentSessionId;
    }

    /** A summary that names no open draft, as an assembly no draft has been started in has. */
    public StudioAssemblySummary(String tenantId, String assemblyId, String targetApplicationName,
                                 String defaultDeploymentTarget, String needsId, String deploymentShape,
                                 String currentCandidateId, int sceneRevision) {
        this(tenantId, assemblyId, targetApplicationName, defaultDeploymentTarget, needsId, deploymentShape,
                currentCandidateId, sceneRevision, "");
    }
}
