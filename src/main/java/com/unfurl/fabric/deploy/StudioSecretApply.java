package com.unfurl.fabric.deploy;

import com.unfurl.deploy.core.EmitManifestReader;
import com.unfurl.deploy.spi.ApplyResult;
import com.unfurl.deploy.spi.SecretForm;
import com.unfurl.deploy.spi.SecretRequest;
import com.unfurl.deployment.policy.DeploymentTarget;
import com.unfurl.fabric.studio.StudioDeploymentSecrets;
import com.unfurl.fabric.studio.StudioPrivateFiles;
import com.unfurl.fabric.studio.FileStudioDeploymentSecrets;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.function.Function;

/**
 * Adapter: delivers the emitted plan's {@link SecretRequest}s from Studio's {@code unfurl-managed} store for one local
 * apply (unfurl-deploy-emitter HLD-E3 §5, §6.1).
 *
 * <p>Each request is read by its key, the variable name (ENV) or the {@code secret://} reference (FILE), whose tenant
 * must be the apply's. The values go into one private handoff file, one line per request named by its handoff
 * variable, plus {@link SecretRequest#REVISION_VARIABLE} (the store's opaque revision) when the plan has FILE requests,
 * so a changed value recreates the workload. The file lives for the delegated call only and is deleted in
 * {@code finally}; values never reach the plan, journal, logs or argv.
 */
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
        List<SecretRequest> requests;
        try { requests = new EmitManifestReader().readRequiredSecrets(manifest); }
        catch (RuntimeException invalid) { return new ApplyResult.Failed("emit manifest declares an invalid secret request"); }
        // Tenant confinement (HLD-E3 principle 6): a plan never reads another tenant's references from this store.
        if (requests.stream().anyMatch(request -> request.form() == SecretForm.FILE && !request.secretReference().tenant().equals(tenant)))
            return new ApplyResult.Failed("this plan's secret references name another tenant");
        List<String> keys = requests.stream().map(SecretRequest::reference).distinct().sorted().toList();
        keys.forEach(key -> FileStudioDeploymentSecrets.validateKey(tenant, key));
        // The revision is read before any value: an apply racing an edit then carries an older revision with newer values,
        // so the next apply still sees a new revision and recreates, never the reverse (HLD-E3 §6.1, rotation).
        var status = store.status(tenant, environment);
        List<String> missing = keys.stream().filter(key -> !status.configuredNames().contains(key)).toList();
        if (!missing.isEmpty()) return new ApplyResult.Failed("unbound Studio deployment secrets: " + String.join(", ", missing));
        if (requests.isEmpty()) return delegate.apply(target);
        boolean files = requests.stream().anyMatch(request -> request.form() == SecretForm.FILE);
        // One handoff line per variable: a reference two components read is delivered from one Compose secret.
        Map<String, String> handoff = new TreeMap<>();
        requests.forEach(request -> handoff.putIfAbsent(request.handoffVariable(), request.reference()));
        if (dryRun) {
            var refs = new ArrayList<>(target.credentialRefs()); refs.addAll(handoff.keySet());
            if (files) refs.add(SecretRequest.REVISION_VARIABLE);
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
            for (var line : handoff.entrySet()) {
                var resolved = store.resolveEntry(tenant, environment, line.getValue());
                if (resolved.isEmpty()) return new ApplyResult.Failed("deployment secret became unavailable; refresh secret settings");
                try (var value = resolved.orElseThrow()) {
                    char[] plain = value.reveal();
                    try { contents.append(line.getKey()).append('=').append(quoted(plain)).append('\n'); }
                    finally { Arrays.fill(plain, '\0'); }
                }
            }
            if (files) contents.append(SecretRequest.REVISION_VARIABLE).append('=').append(quoted(status.revision().toCharArray())).append('\n');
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
