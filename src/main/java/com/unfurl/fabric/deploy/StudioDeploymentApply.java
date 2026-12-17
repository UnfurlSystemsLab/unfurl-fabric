package com.unfurl.fabric.deploy;

import com.unfurl.deploy.core.EmitManifestReader;
import com.unfurl.deploy.spi.ApplyFailureReason;
import com.unfurl.deploy.spi.ApplyResult;
import com.unfurl.deploy.spi.BackendDeploymentAdapter;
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
            options.put("composeProject", DeploymentIdentity.composeProject(tenant, environment));
            var scoped = new DeploymentTarget(target.kind(), target.environment(), target.region(), target.endpoint(), options, target.credentialRefs());
            return new StudioSecretApply().apply(directory, scoped, tenant, environment, secrets, false, directory.getParent(), execute);
        }
        var required = new EmitManifestReader().readRequiredSecrets(directory.resolve("emit-manifest.json"));
        if (!required.isEmpty()) return new ApplyResult.Failed("Target secret delivery is not configured for this host");
        return execute.apply(target);
    }

    /**
     * Port Adapter: raw backend exception text and process output never become Studio HTTP response fields. A failure's
     * message names the target's classified reasons (LLD-fabric-studio-api, embedded executor): only {@code failure:<n>}
     * observations that re-parse as an {@link ApplyFailureReason} are kept, in the operation's observations and in the
     * message; any other value under that prefix is dropped, so a worker cannot pass free text to the browser.
     */
    public static ApplyResult execute(DeploymentAdapter adapter, String id, DeploymentAdapter.Action action, Path directory, DeploymentTarget target) {
        try {
            com.unfurl.fabric.studio.StudioPrivateFiles.write(directory.getParent().resolve("execution-started"), new byte[0], false);
            var result = adapter.execute(new DeploymentAdapter.Command(id, action, target, directory));
            var reasons = failureReasons(result.resources());
            var observations = new TreeMap<String, String>();
            result.resources().forEach((key, value) -> {
                if (!key.startsWith(BackendDeploymentAdapter.FAILURE_PREFIX)) observations.put(key, value);
            });
            for (int index = 0; index < reasons.size(); index++) {
                observations.put(BackendDeploymentAdapter.FAILURE_PREFIX + (index + 1), reasons.get(index).text());
            }
            com.unfurl.fabric.studio.StudioPrivateFiles.write(directory.getParent().resolve("deployment-observation.json"),
                    com.unfurl.fabric.studio.StudioJson.mapper().writeValueAsBytes(observations), true);
            if (result.successful()) {
                return new ApplyResult.Ok(observations.entrySet().stream()
                        .map(entry -> new ApplyResult.ResourceStatus(entry.getKey(), entry.getValue())).toList(), false);
            }
            if (result.message().equals("Worker preparation refused; no target apply was attempted")) return new ApplyResult.Failed(result.message());
            String explained = reasons.isEmpty() ? ""
                    : ": " + String.join("; ", reasons.stream().map(ApplyFailureReason::text).toList());
            return new ApplyResult.Failed("Target " + action.name() + " failed" + explained + "; inspect owned resources before retrying", reasons);
        } catch (Exception failure) {
            if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
            throw new IllegalStateException("Target execution outcome is uncertain; inspect resources before retrying");
        }
    }

    /**
     * Filter: the classified reasons among a target's observations, in their {@code failure:<n>} order, at most
     * {@link ApplyFailureReason#MAX_REASONS}. A key outside {@code failure:<1..999>} or a value that does not re-parse
     * is not a reason.
     */
    static List<ApplyFailureReason> failureReasons(Map<String, String> observations) {
        var ordered = new TreeMap<Integer, ApplyFailureReason>();
        observations.forEach((key, value) -> {
            if (!key.startsWith(BackendDeploymentAdapter.FAILURE_PREFIX)) return;
            String index = key.substring(BackendDeploymentAdapter.FAILURE_PREFIX.length());
            if (!index.matches("[1-9][0-9]{0,2}")) return;
            ApplyFailureReason.parse(value).ifPresent(reason -> ordered.put(Integer.parseInt(index), reason));
        });
        return ordered.values().stream().limit(ApplyFailureReason.MAX_REASONS).toList();
    }
}
