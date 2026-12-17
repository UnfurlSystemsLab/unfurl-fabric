package com.unfurl.fabric.cli;

import com.unfurl.dcp.trust.VerificationKeySet;
import com.unfurl.deploy.core.ApplyDriver;
import com.unfurl.deploy.core.EmitPipeline;
import com.unfurl.deploy.core.EmitterBootstrap;
import com.unfurl.deploy.core.StitchApplyDriver;
import com.unfurl.deploy.core.StitchApplyResult;
import com.unfurl.deploy.core.StitchDriver;
import com.unfurl.deploy.core.StitchRequest;
import com.unfurl.deploy.core.StitchResult;
import com.unfurl.deploy.spi.ApplyRequest;
import com.unfurl.deploy.spi.ApplyResult;
import com.unfurl.deploy.spi.ArtifactKind;
import com.unfurl.deploy.spi.DeployEmitter;
import com.unfurl.deploy.spi.EmitRequest;
import com.unfurl.deploy.spi.EmitResult;
import com.unfurl.deploy.spi.EmittedArtifact;
import com.unfurl.deploy.spi.EmitterConfig;
import com.unfurl.deployment.policy.DeploymentTarget;
import com.unfurl.deployment.serialization.DeploymentTargetCodec;
import com.unfurl.fabric.deploy.EmitTargetInputs;
import com.unfurl.fabric.signing.SignedFabricContract;
import com.unfurl.fabric.signing.SignedFabricContractCodec;
import com.unfurl.fabric.verify.TrustKeyDirectoryLoader;
import com.unfurl.substrate.api.SubstrateProfile;
import com.unfurl.substrate.api.SubstrateProfileCodec;

import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;


final class DeployCliSupport {

    /**
     * Emits one target. With {@code --configuration <zip>} (Fabric HLD-authored-configuration-export section 11), the
     * export is unpacked under the runtime-input bounds into a private temporary folder, threaded as
     * {@code configurationPath}, checked and placed by the emitter (section 8), and the folder is deleted afterwards: the
     * emitted plan holds the delivered copy.
     */
    static EmitOutcome emit(CliArgs args) {
        Path configuration = configuration(args);
        try {
            return emit(args, configuration);
        } finally {
            discard(configuration);
        }
    }

    private static EmitOutcome emit(CliArgs args, Path configuration) {
        Path outDir = args.requiredPath("out");
        Path contractPath = args.requiredPath("contract");
        Path profilePath = args.requiredPath("profile");
        Path trustKeysPath = args.requiredPath("trust-keys");
        SignedFabricContract signed = readSigned(contractPath);
        Path componentArtifacts = componentArtifacts(args, signed);
        DeploymentTarget target = withRuntimePaths(
                loadTarget(args.get("target")),
                contractPath,
                profilePath,
                args.optionalPath("runtime-binding"),
                args.optionalPath("dcp-runtime-bundle"),
                args.optionalPath("flow-workflows"),
                args.optionalPath("foundry-deployment-root"),
                componentArtifacts,
                trustKeysPath,
                args.optionalPath("flow-config"),
                args.optionalPath("flow-secrets"),
                ServiceMountOptions.parse(args.all("service-config"), args.all("service-secrets")),
                configuration);
        validateStudioSecrets(args, target);
        EmitterConfig config = new EmitterConfig(target, target.options(), true);
        DeployEmitter backend = new EmitterBootstrap().create(config);
        EmitRequest request = new EmitRequest(
                signed,
                readProfile(profilePath),
                target,
                outDir);
        VerificationKeySet keys = new TrustKeyDirectoryLoader().load(trustKeysPath);
        EmitResult result = new EmitPipeline().emit(request, backend, keys);
        return new EmitOutcome(outDir, target, backend, result);
    }

    /** Emits every target of a stitch; {@code --configuration} as for {@link #emit(CliArgs)}, the same export for each. */
    static StitchOutcome stitch(CliArgs args) {
        Path configuration = configuration(args);
        try {
            return stitch(args, configuration);
        } finally {
            discard(configuration);
        }
    }

    private static StitchOutcome stitch(CliArgs args, Path configuration) {
        Path outDir = args.requiredPath("out");
        Path contractPath = args.requiredPath("contract");
        Path profilePath = args.requiredPath("profile");
        Path trustKeysPath = args.requiredPath("trust-keys");
        SignedFabricContract signed = readSigned(contractPath);
        Path componentArtifacts = componentArtifacts(args, signed);
        List<DeploymentTarget> targets = loadTargets(args.get("targets")).stream()
                .map(target -> withRuntimePaths(
                        target,
                        contractPath,
                        profilePath,
                        args.optionalPath("runtime-binding"),
                        args.optionalPath("dcp-runtime-bundle"),
                        args.optionalPath("flow-workflows"),
                        args.optionalPath("foundry-deployment-root"),
                        componentArtifacts,
                        trustKeysPath,
                        args.optionalPath("flow-config"),
                        args.optionalPath("flow-secrets"),
                        ServiceMountOptions.parse(args.all("service-config"), args.all("service-secrets")),
                        configuration))
                .toList();
        VerificationKeySet keys = new TrustKeyDirectoryLoader().load(trustKeysPath);
        StitchResult result = new StitchDriver().stitch(new StitchRequest(
                signed,
                readProfile(profilePath),
                targets,
                outDir),
                keys);
        return new StitchOutcome(outDir, targets, result);
    }

    static StitchApplyResult applyStitched(StitchOutcome outcome, boolean dryRun) {
        return new StitchApplyDriver().apply(
                outcome.outDir(), outcome.targets(), outcome.result().manifest(), dryRun);
    }

    /**
     * Adapter: maps the CLI's handoff flags onto {@link EmitTargetInputs}, the one builder {@code fabric deploy} and Studio's
     * emit-plan preview thread their paths with. The catalog folder becomes {@code componentArtifactsPath} for the
     * admitted-component overlay (HLD-in-process-component-hosting §8); {@code --flow-config} and {@code --flow-secrets}
     * become Flow's operator mounts (HLD-needs-driven-identity §8; emitter HLD-E §4.0a); {@code --service-config} and
     * {@code --service-secrets} become each declared service's mounts (emitter HLD-E §4.0d); the unpacked
     * {@code --configuration} export becomes {@code configurationPath} (HLD-authored-configuration-export §11). The
     * per-kind rules (local compose receives every path, k8s only the composition-part inputs) are the builder's.
     */
    static DeploymentTarget withRuntimePaths(
            DeploymentTarget target,
            Path contract,
            Path profile,
            Path runtimeBinding,
            Path dcpRuntimeBundle,
            Path flowWorkflows,
            Path foundryDeploymentRoot,
            Path componentArtifacts,
            Path trustKeysPath,
            Path flowConfig,
            Path flowSecrets,
            Map<String, String> serviceMounts,
            Path configuration) {
        return EmitTargetInputs.forTarget(target)
                .contract(contract)
                .profile(profile)
                .runtimeBinding(runtimeBinding)
                .dcpRuntimeBundle(dcpRuntimeBundle)
                .flowWorkflows(flowWorkflows)
                .foundryDeploymentRoot(foundryDeploymentRoot)
                .componentArtifacts(componentArtifacts)
                .trustKeys(trustKeysPath)
                .flowConfig(flowConfig)
                .flowSecrets(flowSecrets)
                .serviceMounts(serviceMounts)
                .configuration(configuration)
                .build();
    }

    /**
     * Adapter: unpacks {@code --configuration <zip>} into a private temporary folder under the runtime-input bounds
     * ({@link com.unfurl.fabric.deploy.RuntimeInputArchive}), the rules Studio stores an export under.
     *
     * @return the unpacked folder, or {@code null} without the option
     */
    private static Path configuration(CliArgs args) {
        Path zip = args.optionalPath("configuration");
        if (zip == null) return null;
        if (!Files.isRegularFile(zip)) {
            throw FabricCliException.usage("--configuration must name a configuration export ZIP: " + zip);
        }
        Path scratch = null;
        try {
            long size = Files.size(zip);
            if (size == 0 || size > com.unfurl.fabric.deploy.RuntimeInputArchive.MAX_ARCHIVE) {
                throw FabricCliException.usage("--configuration " + zip + " must be 1..16 MiB");
            }
            scratch = Files.createTempDirectory("fabric-configuration-");
            return com.unfurl.fabric.deploy.RuntimeInputArchive.extract(Files.readAllBytes(zip), Files.createDirectory(scratch.resolve("export")));
        } catch (IOException invalid) {
            discard(scratch == null ? null : scratch.resolve("export"));
            throw FabricCliException.usage("CONFIGURATION_INVALID: --configuration " + zip + " is not a valid export archive: "
                    + invalid.getMessage());
        }
    }

    /** Deletes the temporary folder {@link #configuration} made, the {@code export} folder's parent. */
    private static void discard(Path configuration) {
        if (configuration == null) return;
        try {
            com.unfurl.fabric.deploy.DeploymentWorkspace.deleteTree(configuration.getParent());
        } catch (IOException undeleted) {
            throw FabricCliException.runtime("unable to delete the unpacked configuration export "
                    + configuration.getParent() + ": " + undeleted.getMessage());
        }
    }

    /**
     * Overlay input (HLD-in-process-component-hosting §8): a signed plan with hosted in-process components needs
     * {@code --catalog}, the local catalog folder its pinned jars are copied from; a plan without them refuses it, the
     * same rule the emitter applies, so the operator learns it before any target runs.
     *
     * @return the catalog folder, or {@code null} when the plan hosts nothing
     */
    private static Path componentArtifacts(CliArgs args, SignedFabricContract signed) {
        var plan = signed.contract().bindingPlan();
        List<String> hosted = plan == null ? List.of() : plan.entries().stream()
                .filter(entry -> entry.host().isPresent()).map(entry -> entry.componentId()).distinct().sorted().toList();
        Path catalog = args.optionalPath("catalog");
        if (hosted.isEmpty()) {
            if (catalog != null) {
                throw FabricCliException.usage("--catalog is read for hosted in-process components, and the signed plan has none");
            }
            return null;
        }
        if (catalog == null) {
            throw FabricCliException.usage("the signed plan hosts in-process components " + hosted
                    + "; --catalog must name the catalog folder their pinned jars are copied from");
        }
        return catalog;
    }

    /**
     * Visible operator step (HLD-E §4.0b): one line per admitted-component export, naming where it is and the host
     * identity from its {@code host.json}; an export is never mounted or started, so the operator must deliver it.
     */
    private static void printOperatorDeliveries(Path dir, List<EmittedArtifact> artifacts, PrintStream out) {
        for (EmittedArtifact artifact : artifacts) {
            if (artifact.kind() != ArtifactKind.HOSTED_COMPONENT_EXPORT) continue;
            Path export = dir.resolve(artifact.path());
            try {
                var host = new com.fasterxml.jackson.databind.ObjectMapper().readTree(export.resolve("host.json").toFile());
                out.println("operatorDelivery=" + export.toAbsolutePath().normalize()
                        + " host=" + host.path("claimUri").asText() + "@" + host.path("claimVersion").asText()
                        + " (not mounted or started: deliver it to that host)");
            } catch (IOException ex) {
                throw FabricCliException.runtime("unable to read " + export.resolve("host.json") + ": " + ex.getMessage());
            }
        }
    }

    static ApplyResult apply(Path planDir, DeploymentTarget target, boolean dryRun) {
        return new ApplyDriver().apply(planDir, target, dryRun);
    }

    /** Adapter: optional Studio tenant/environment secrets are resolved only for apply, never during emit or export. */
    static ApplyResult apply(CliArgs args, Path planDir, DeploymentTarget target, boolean dryRun) {
        if (!usesStudioSecrets(args)) return apply(planDir, target, dryRun);
        validateStudioSecrets(args, target);
        if (args.get("studio-tenant") == null || args.get("studio-environment") == null)
            throw FabricCliException.usage("Studio secret apply requires --studio-tenant and --studio-environment");
        Path statePath = args.optionalPath("studio-state-path");
        var state = new com.unfurl.fabric.studio.StudioStateStore(statePath == null ? com.unfurl.fabric.studio.StudioStateStore.defaultPath() : statePath);
        String tenant = args.get("studio-tenant");
        String environment = args.get("studio-environment");
        var saved = state.load().environmentsByTenant().getOrDefault(tenant, Map.of()).get(environment);
        if (saved == null || !"local-compose".equals(saved.target().kind()))
            throw FabricCliException.usage("Studio secret apply requires a saved local-compose environment in the addressed tenant");
        return new com.unfurl.fabric.deploy.StudioSecretApply().apply(planDir, target, tenant, environment,
                new com.unfurl.fabric.studio.FileStudioDeploymentSecrets(state), dryRun,
                effective -> apply(planDir, effective, dryRun));
    }

    /** Detects all Studio secret flags so incomplete/stitched scopes cannot be silently ignored. */
    static boolean usesStudioSecrets(CliArgs args) {
        return args.has("studio-tenant") || args.has("studio-environment") || args.has("studio-state-path");
    }

    /** Input guard: unsupported or incomplete secret scopes are errors even when a deploy would otherwise skip apply. */
    private static void validateStudioSecrets(CliArgs args, DeploymentTarget target) {
        if (!usesStudioSecrets(args)) return;
        if (args.get("studio-tenant") == null || args.get("studio-environment") == null)
            throw FabricCliException.usage("Studio secret apply requires --studio-tenant and --studio-environment");
        if (!"local-compose".equals(target.kind())) throw FabricCliException.usage("Studio secret apply supports local-compose only");
        if (target.options().containsKey("secretsFile")) throw FabricCliException.usage("choose Studio secrets or secretsFile, not both");
    }

    static DeploymentTarget loadTarget(String value) {
        if (value == null || value.isBlank()) {
            throw FabricCliException.usage("missing required --target");
        }
        Path path = Path.of(value);
        try {
            String yaml = Files.exists(path)
                    ? Files.readString(path, StandardCharsets.UTF_8)
                    : readPreset(value);
            return new DeploymentTargetCodec().parse(yaml);
        } catch (IOException ex) {
            throw FabricCliException.runtime("unable to read deployment target " + value + ": " + ex.getMessage());
        }
    }

    static List<DeploymentTarget> loadTargets(String value) {
        if (value == null || value.isBlank()) {
            throw FabricCliException.usage("missing required --targets");
        }
        return Arrays.stream(value.split(","))
                .map(String::trim)
                .filter(token -> !token.isEmpty())
                .map(DeployCliSupport::loadTarget)
                .toList();
    }

    static void printEmit(EmitOutcome outcome, PrintStream out) {
        out.println("emitted=" + outcome.outDir());
        out.println("targetKind=" + outcome.target().kind());
        if (outcome.result() instanceof EmitResult.Ok ok) {
            out.println("artifacts=" + ok.artifacts().size());
            ok.artifacts().forEach(artifact -> printArtifact(artifact, out));
            out.println("requiredSecrets=" + ok.manifest().requiredSecrets().size());
            out.println("emitManifestSha256=" + ok.manifest().emitManifestSha256());
            printOperatorDeliveries(outcome.outDir(), ok.artifacts(), out);
            return;
        }
        EmitResult.Unsupported unsupported = (EmitResult.Unsupported) outcome.result();
        out.println("unsupportedShapes=" + unsupported.shapes());
        out.println("detail=" + unsupported.detail());
    }

    static void printStitch(StitchOutcome outcome, PrintStream out) {
        out.println("stitched=" + outcome.outDir());
        out.println("targets=" + outcome.result().manifest().targets().size());
        outcome.result().manifest().targets().forEach(target -> out.println(
                "targetKind=" + target.kind()
                        + " dir=" + target.dir()
                        + " ownedShapes=" + target.ownedShapes()
                        + " subManifestSha256=" + target.subManifestSha256()));
        out.println("coverage=" + outcome.result().manifest().coverage().size());
        out.println("stitchSha256=" + outcome.result().manifest().stitchSha256());
        // Sub-emits follow target order and the manifest's targets are sorted, so pair them by sub-manifest hash.
        for (var target : outcome.result().manifest().targets()) {
            outcome.result().subEmits().stream()
                    .filter(sub -> sub.manifest().emitManifestSha256().equals(target.subManifestSha256()))
                    .findFirst()
                    .ifPresent(sub -> printOperatorDeliveries(outcome.outDir().resolve(target.dir()), sub.artifacts(), out));
        }
    }

    static void printStitchApply(StitchApplyResult result, PrintStream out) {
        out.println("stitchedApply=" + (result.ok() ? "ok" : "failed"));
        for (StitchApplyResult.TargetApply target : result.targets()) {
            if (target.result() instanceof ApplyResult.Ok ok) {
                out.println("apply target=" + target.kind() + " status=ok dryRun=" + ok.dryRun());
            } else {
                out.println("apply target=" + target.kind() + " status=failed detail="
                        + ((ApplyResult.Failed) target.result()).detail());
            }
        }
    }

    static void printApply(ApplyResult result, PrintStream out) {
        if (result instanceof ApplyResult.Ok ok) {
            out.println("apply=ok");
            out.println("dryRun=" + ok.dryRun());
            ok.resources().forEach(resource ->
                    out.println("resource=" + resource.name() + " status=" + resource.status()));
            return;
        }
        ApplyResult.Failed failed = (ApplyResult.Failed) result;
        out.println("apply=failed");
        out.println("detail=" + failed.detail());
    }

    static boolean cloudTarget(DeploymentTarget target) {
        return !"local-compose".equals(target.kind());
    }

    private static String readPreset(String name) throws IOException {
        String resource = "deploy-presets/" + name + ".yaml";
        try (InputStream in = DeployCliSupport.class.getClassLoader().getResourceAsStream(resource)) {
            if (in == null) {
                throw FabricCliException.usage("unknown deployment target or preset: " + name);
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static SignedFabricContract readSigned(Path path) {
        try {
            return new SignedFabricContractCodec().parse(Files.readAllBytes(path));
        } catch (IOException ex) {
            throw FabricCliException.runtime("unable to read signed contract " + path + ": " + ex.getMessage());
        }
    }

    private static SubstrateProfile readProfile(Path path) {
        try {
            return new SubstrateProfileCodec().parse(Files.readAllBytes(path));
        } catch (IOException ex) {
            throw FabricCliException.runtime("unable to read substrate profile " + path + ": " + ex.getMessage());
        }
    }

    private static void printArtifact(EmittedArtifact artifact, PrintStream out) {
        out.println("artifact=" + artifact.path() + " kind=" + artifact.kind() + " sha256=" + artifact.sha256());
    }

    record EmitOutcome(Path outDir, DeploymentTarget target, DeployEmitter backend, EmitResult result) {
    }

    record StitchOutcome(Path outDir, List<DeploymentTarget> targets, StitchResult result) {
    }

    private DeployCliSupport() {
    }
}
