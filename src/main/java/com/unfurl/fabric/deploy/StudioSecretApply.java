package com.unfurl.fabric.deploy;

import com.unfurl.deploy.core.EmitManifestReader;
import com.unfurl.deploy.spi.ApplyResult;
import com.unfurl.deployment.policy.DeploymentTarget;
import com.unfurl.fabric.studio.StudioDeploymentSecrets;
import com.unfurl.fabric.studio.StudioPrivateFiles;
import com.unfurl.fabric.studio.FileStudioDeploymentSecrets;
import com.unfurl.substrate.policy.ExecutionContext;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.function.Function;

/** Adapter: resolves only emitted SecretRequests through the neutral SecretResolver port, for local apply's lifetime. */
public final class StudioSecretApply {
    /** Applies with an explicitly selected secret scope; dry-run checks availability without writing any plaintext file. */
    public ApplyResult apply(Path plan, DeploymentTarget target, String tenant, String environment,
            StudioDeploymentSecrets store, boolean dryRun, Function<DeploymentTarget, ApplyResult> delegate) {
        return apply(plan, target, tenant, environment, store, dryRun, null, delegate);
    }

    /** Scoped handoff Strategy: shared workers see only operation-private files; the CLI retains its private temporary location. */
    public ApplyResult apply(Path plan, DeploymentTarget target, String tenant, String environment,
            StudioDeploymentSecrets store, boolean dryRun, Path privateRoot, Function<DeploymentTarget, ApplyResult> delegate) {
        if (!"local-compose".equals(target.kind())) throw new IllegalArgumentException("SECRET_TARGET_UNSUPPORTED: Studio secret apply supports local-compose only");
        if (target.options().containsKey("secretsFile")) throw new IllegalArgumentException("SECRET_SOURCE_CONFLICT: choose Studio secrets or secretsFile, not both");
        Path manifest = plan.resolve("emit-manifest.json");
        if (!Files.isRegularFile(manifest)) return new ApplyResult.Failed("emit-manifest.json is required for Studio secret apply");
        try {
            var document = com.unfurl.fabric.studio.StudioJson.mapper().readTree(Files.readAllBytes(manifest));
            if (document == null || !document.path("requiredSecrets").isArray())
                return new ApplyResult.Failed("emit manifest must declare its requiredSecrets for Studio secret apply");
        } catch (java.io.IOException invalid) { return new ApplyResult.Failed("emit manifest could not be read for Studio secret apply"); }
        var requests = new EmitManifestReader().readRequiredSecrets(manifest);
        if (requests.stream().anyMatch(request -> !"local-compose-env".equals(request.targetStoreHint())))
            return new ApplyResult.Failed("this plan requires a secret store other than local-compose-env");
        List<String> names = requests.stream().map(request -> request.name()).distinct().sorted().toList();
        names.forEach(FileStudioDeploymentSecrets::validateName);
        var configured = store.status(tenant, environment).configuredNames();
        List<String> missing = names.stream().filter(name -> !configured.contains(name)).toList();
        if (!missing.isEmpty()) return new ApplyResult.Failed("unbound Studio deployment secrets: " + String.join(", ", missing));
        if (names.isEmpty()) return delegate.apply(target);
        if (dryRun) {
            var refs = new ArrayList<>(target.credentialRefs()); refs.addAll(names);
            return delegate.apply(new DeploymentTarget(target.kind(), target.environment(), target.region(), target.endpoint(), target.options(), refs));
        }
        Path directory = null;
        Path envFile = null;
        try {
            directory = privateRoot == null ? Files.createTempDirectory("unfurl-private-apply-")
                    : Files.createTempDirectory(privateRoot, "private-apply-");
            StudioPrivateFiles.restrict(directory, true);
            envFile = directory.resolve("secrets.env");
            StringBuilder contents = new StringBuilder();
            ExecutionContext context = new ExecutionContext(tenant, null, List.of(), List.of(), null, null, Map.of(), Map.of());
            for (String name : names) {
                var resolved = store.resolve("secret://" + tenant + "/deployment-environments/" + environment + "/" + name, context);
                if (resolved.isEmpty()) return new ApplyResult.Failed("deployment secret became unavailable; refresh secret settings");
                try (var value = resolved.orElseThrow()) {
                    char[] plain = value.reveal();
                    try { contents.append(name).append('=').append(quoted(plain)).append('\n'); }
                    finally { Arrays.fill(plain, '\0'); }
                }
            }
            byte[] bytes = contents.toString().getBytes(StandardCharsets.UTF_8);
            contents.setLength(0);
            try { StudioPrivateFiles.write(envFile, bytes, false); } finally { Arrays.fill(bytes, (byte) 0); }
            Map<String, String> options = new LinkedHashMap<>(target.options());
            options.put("secretsFile", envFile.toAbsolutePath().toString());
            return delegate.apply(new DeploymentTarget(target.kind(), target.environment(), target.region(), target.endpoint(), options, target.credentialRefs()));
        } catch (java.io.IOException failure) {
            throw new IllegalStateException("SECRET_HANDOFF_FAILED: private runtime secret handoff could not be created");
        } finally {
            try {
                if (envFile != null) Files.deleteIfExists(envFile);
                if (directory != null) Files.deleteIfExists(directory);
            } catch (java.io.IOException failure) { throw new IllegalStateException("SECRET_CLEANUP_FAILED: private runtime secret handoff could not be removed"); }
        }
    }

    /** Compose dotenv encoding: quote one line, preserve literal dollars and backslashes, and escape quotes. */
    static String quoted(char[] value) {
        return "\"" + new String(value).replace("\\", "\\\\").replace("\"", "\\\"").replace("$", "$$") + "\"";
    }
}
