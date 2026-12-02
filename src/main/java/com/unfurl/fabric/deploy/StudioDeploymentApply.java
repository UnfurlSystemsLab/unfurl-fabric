package com.unfurl.fabric.deploy;

import com.unfurl.deploy.core.EmitManifestReader;
import com.unfurl.deploy.spi.ApplyResult;
import com.unfurl.deployment.policy.DeploymentTarget;
import com.unfurl.deployment.spi.DeploymentAdapter;
import com.unfurl.fabric.studio.StudioDeploymentSecrets;
import java.nio.file.Path;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.function.Function;

/** Adapter: binds Studio's existing secret port and environment identity to concrete target realization outside core orchestration. */
public final class StudioDeploymentApply {
    /** Delegates apply through the installed target port; unsupported secret delivery refuses before target mutation. */
    public ApplyResult apply(DeploymentAdapter adapter, String operationId, Path directory, DeploymentTarget target,
            String tenant, String environment, StudioDeploymentSecrets secrets) {
        if (target.options().containsKey("composeFile")) throw new IllegalArgumentException("Worker delivery paths are platform-owned");
        Function<DeploymentTarget, ApplyResult> execute = actual -> execute(adapter, operationId, DeploymentAdapter.Action.APPLY, directory, actual);
        if ("local-compose".equals(target.kind())) {
            var options = new HashMap<>(target.options());
            options.put("composeProject", "studio-" + UUID.nameUUIDFromBytes((tenant + "\u0000" + environment).getBytes(StandardCharsets.UTF_8)));
            var scoped = new DeploymentTarget(target.kind(), target.environment(), target.region(), target.endpoint(), options, target.credentialRefs());
            return new StudioSecretApply().apply(directory, scoped, tenant, environment, secrets, false, directory.getParent(), execute);
        }
        var required = new EmitManifestReader().readRequiredSecrets(directory.resolve("emit-manifest.json"));
        if (!required.isEmpty()) return new ApplyResult.Failed("Target secret delivery is not configured for this host");
        return execute.apply(target);
    }

    /** Port Adapter: raw backend exception text and process output never become Studio HTTP response fields. */
    public static ApplyResult execute(DeploymentAdapter adapter, String id, DeploymentAdapter.Action action, Path directory, DeploymentTarget target) {
        try {
            var result = adapter.execute(new DeploymentAdapter.Command(id, action, target, directory));
            com.unfurl.fabric.studio.StudioPrivateFiles.write(directory.getParent().resolve("deployment-observation.json"),
                    com.unfurl.fabric.studio.StudioJson.mapper().writeValueAsBytes(result.resources()), true);
            if (result.successful()) {
                com.unfurl.fabric.studio.StudioPrivateFiles.write(directory.getParent().resolve("deployment-observation.json"),
                        com.unfurl.fabric.studio.StudioJson.mapper().writeValueAsBytes(result.resources()), true);
                return new ApplyResult.Ok(result.resources().entrySet().stream()
                        .map(entry -> new ApplyResult.ResourceStatus(entry.getKey(), entry.getValue())).toList(), false);
            }
            return new ApplyResult.Failed(result.message().equals("Worker preparation refused; no target apply was attempted")
                    ? result.message() : "Target " + action.name() + " failed; inspect owned resources before retrying");
        } catch (Exception failure) {
            if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
            throw new IllegalStateException("Target execution outcome is uncertain; inspect resources before retrying");
        }
    }
}
