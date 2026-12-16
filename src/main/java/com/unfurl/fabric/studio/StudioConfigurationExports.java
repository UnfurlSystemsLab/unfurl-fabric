package com.unfurl.fabric.studio;

import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.unfurl.dcp.authoredconfig.ConfigurationManifest;
import com.unfurl.dcp.claim.Claim;
import com.unfurl.dcp.contract.CompositionContract;
import com.unfurl.deploy.spi.AuthoredConfigurationDelivery;
import com.unfurl.deploy.spi.DcpRuntimeBundle;
import com.unfurl.deployment.plan.BindingPlanEntry;
import com.unfurl.deployment.plan.DeploymentOperation;
import com.unfurl.deployment.spi.ConfigurationExportReader;
import com.unfurl.deployment.spi.DeploymentAdapter;
import com.unfurl.deployment.spi.DeploymentRuntimeInputs;
import com.unfurl.deployment.spi.DeploymentWorker;
import com.unfurl.fabric.compile.DcpRuntimeBundleWriter;
import com.unfurl.fabric.deploy.ConfigurationExportBuilder;
import com.unfurl.fabric.deploy.ConfigurationExportWorkerSupport;
import com.unfurl.fabric.deploy.ConfigurationSeedObservations;
import com.unfurl.fabric.deploy.DeploymentWorkspace;
import com.unfurl.fabric.deploy.EmittedServices;
import com.unfurl.fabric.deploy.StudioDeploymentWorkers;
import com.unfurl.fabric.signing.FabricContractSigner;
import com.unfurl.fabric.signing.SignedFabricContract;
import com.unfurl.fabric.signing.SignedFabricContractCodec;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.Function;

/**
 * Facade for authored-configuration export in Studio (Fabric HLD-authored-configuration-export sections 7 and 8;
 * LLD-fabric-studio-api, <em>Authored configuration export</em>): starts the {@code CONFIGURATION_EXPORT} operation on a
 * deployment's current successful {@code APPLY}, builds and stores the export as a tenant runtime input, and keeps one
 * immutable record per stored export.
 *
 * <p>The operation follows D-FT: the same source rules, pinning, idempotency, environment serialization and worker
 * transport ({@link StudioDeploymentOperations}, {@link StudioDeploymentWorkers}). It reads and changes nothing, so it never
 * marks execution as started: an interrupted export is FAILED, never UNKNOWN, and is simply started again.</p>
 */
final class StudioConfigurationExports {
    /** The operation's history type. */
    static final String ACTION = DeploymentAdapter.Action.CONFIGURATION_EXPORT.name();
    /** The source is not the current successful {@code APPLY}, or its retained deployment cannot be read. */
    static final String SOURCE_INVALID = "CONFIGURATION_EXPORT_SOURCE_INVALID";
    /** The deployment changed while it was read. */
    static final String DRIFT = "CONFIGURATION_EXPORT_DRIFT";
    /** Observation keys of the operation's result. */
    static final String CODE = "configuration.code";
    static final String REFERENCE = "configuration.reference";
    static final String COMPONENTS = "configuration.components";
    private static final String SIGNED_CONTRACT = "signed-compiled-contract.yaml";
    private static final String BUNDLE = "dcp-runtime-bundle.zip";
    private static final ObjectMapper CANONICAL = StudioJson.mapper().copy().configure(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, true)
            .configure(MapperFeature.SORT_PROPERTIES_ALPHABETICALLY, true);

    /** Command DTO: the operation's UUID, which makes a retried start idempotent. */
    record ExportRequest(String operationId) {
    }

    /**
     * Value Object: one stored export, a fact of this Studio that an assembly snapshot never carries.
     *
     * @param reference      the runtime-input reference, {@code sha256:<hex>}
     * @param manifestSha256 the SHA-256 of its {@code manifest.json}
     * @param contractHash   the manifest's root contract hash
     * @param source         where it was read
     * @param components     the included components: claim, file count and bundle digest
     * @param notExportable  the deployment's components whose claims declare nothing
     * @param createdAt      when it was stored
     */
    record ExportRecord(String reference, String manifestSha256, String contractHash, RecordSource source,
                        List<ConfigurationExportBuilder.ComponentOutcome> components,
                        List<ConfigurationManifest.NotExportable> notExportable, Instant createdAt) {
        /** Defensive copies. */
        ExportRecord {
            components = List.copyOf(components);
            notExportable = List.copyOf(notExportable);
        }
    }

    /** Value Object: the export's source deployment. */
    record RecordSource(String environment, String deploymentId) {
    }

    /**
     * What a deployment's components come to: the declaring ones, to read (at {@code export_path}) and whose seed to observe
     * (at {@code seed_status_path}, same order), and the others, to list.
     */
    private record Planned(byte[] root, List<ConfigurationExportBuilder.Declared> declared, List<ConfigurationExportReader.Component> request,
                           List<ConfigurationExportReader.Component> seeds, List<ConfigurationManifest.NotExportable> notDeclared) {
    }

    private final Path records;
    private final StudioDeploymentOperations operations;
    private final StudioDeploymentWorkers workers;
    private final DeploymentRuntimeInputs inputs;
    private final Function<String, Optional<FabricContractSigner>> signers;
    private final ConfigurationExportBuilder builder = new ConfigurationExportBuilder();

    /**
     * @param store      Studio's durable state, beside which records are kept; {@code null} refuses exports
     * @param operations the deployment operation journal
     * @param workers    the installed execution workers
     * @param inputs     the tenant runtime-input store the export is kept in
     * @param signers    Studio's signer per tenant, the one that signs the deployment's contracts
     */
    StudioConfigurationExports(StudioStateStore store, StudioDeploymentOperations operations, StudioDeploymentWorkers workers,
                               DeploymentRuntimeInputs inputs, Function<String, Optional<FabricContractSigner>> signers) {
        this.records = store == null ? null : store.path().toAbsolutePath().getParent().resolve("studio-configuration-exports");
        this.operations = Objects.requireNonNull(operations, "operations");
        this.workers = Objects.requireNonNull(workers, "workers");
        this.inputs = Objects.requireNonNull(inputs, "inputs");
        this.signers = Objects.requireNonNull(signers, "signers");
    }

    /**
     * Starts the operation on {@code deploymentId}, which must be the environment's current successful {@code APPLY} with
     * an observed workload baseline. Everything that can be checked before the read is checked here, so a refusal is
     * immediate; the read, validation, build and store run as the operation.
     *
     * @throws IllegalArgumentException with a section 7.3 code, or the deployment journal's refusals
     */
    DeploymentOperation start(String tenant, String environment, String deploymentId, ExportRequest request) {
        if (request == null || request.operationId() == null) throw new IllegalArgumentException("An operation ID is required");
        if (records == null) throw new IllegalArgumentException("DEPLOYMENT_STORAGE_REQUIRED: durable Studio state is required");
        var source = operations.source(tenant, environment, deploymentId);
        var latest = operations.list(tenant, environment).stream()
                .filter(op -> op.action().equals("APPLY") && op.status().equals("SUCCEEDED")).findFirst();
        if (!source.operation().status().equals("SUCCEEDED") || latest.isEmpty() || !latest.get().id().equals(source.operation().id())) {
            throw new IllegalArgumentException(SOURCE_INVALID + ": export from the environment's current successful deployment");
        }
        if (!source.operation().observations().getOrDefault("test.baseline", "").matches("[a-f0-9]{64}")) {
            throw new IllegalArgumentException(SOURCE_INVALID + ": redeploy with workload observation enabled before exporting configuration");
        }
        FabricContractSigner signer = signers.apply(tenant).orElseThrow(() -> new IllegalArgumentException(
                "SIGNING_KEY_REQUIRED: a Studio signing key signs the export, as it signs the deployment's contracts"));
        Planned planned;
        try {
            planned = plan(source.directory(), source.plan().target().kind(), true);
        } catch (IOException | RuntimeException unreadable) {
            if (unreadable instanceof IllegalArgumentException refusal && refusal.getMessage() != null
                    && refusal.getMessage().startsWith(SOURCE_INVALID)) throw refusal;
            throw new IllegalArgumentException(SOURCE_INVALID + ": the retained deployment's contract, bundle or plan cannot be read; redeploy");
        }
        var target = source.plan().target();
        var worker = planned.request().isEmpty() ? null : workers.functionalWorker(target);
        byte[] workload = planned.request().isEmpty() ? new byte[0] : canonical(new ConfigurationExportReader.Request(1, planned.request()));
        String workloadHash = DeploymentWorkspace.hash(workload);
        var scope = new DeploymentWorker.Environment(tenant, environment);
        ConfigurationManifest.Source manifestSource = new ConfigurationManifest.Source(source.operation().id(), environment,
                source.operation().environmentHash());
        return operations.submit(tenant, environment, request.operationId(), source.operation().contractHash(),
                source.operation().environmentHash(), ACTION, source.operation().id(), workloadHash, work -> {
                    Map<String, String> observations = new LinkedHashMap<>();
                    String failure = run(tenant, request.operationId(), scope, target, source, work, workload, worker, planned,
                            manifestSource, signer, observations);
                    try {
                        StudioPrivateFiles.write(work.resolve("deployment-observation.json"), StudioJson.mapper().writeValueAsBytes(observations), true);
                    } catch (IOException unwritable) {
                        throw new IllegalStateException("Configuration export observations could not be retained");
                    }
                    return failure;
                });
    }

    /** The tenant's stored exports, newest first. */
    List<ExportRecord> list(String tenant) {
        Path folder = tenantFolder(tenant);
        if (!Files.isDirectory(folder, LinkOption.NOFOLLOW_LINKS)) return List.of();
        try (var files = Files.list(folder)) {
            return files.filter(file -> file.getFileName().toString().matches("[a-f0-9]{64}\\.json")).map(StudioConfigurationExports::read)
                    .sorted(Comparator.comparing(ExportRecord::createdAt).reversed()).toList();
        } catch (IOException unreadable) {
            throw new IllegalStateException("Configuration export records could not be read");
        }
    }

    /**
     * One stored export's record.
     *
     * @throws java.util.NoSuchElementException when this tenant has no export with the reference (another tenant's is not
     *                                          disclosed)
     */
    ExportRecord get(String tenant, String reference) {
        Path file = recordFile(tenant, reference);
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) throw new java.util.NoSuchElementException("Unknown configuration export");
        return read(file);
    }

    /**
     * The environment-save check of a bound export (section 8): the checks that need only the export, run by the emitter's
     * own {@code AuthoredConfigurationDelivery.check}. A reference is any tenant runtime input, so an export brought from
     * another Studio is checked the same way; an operator folder is checked where it is.
     *
     * @param option {@code runtimeInput.configurationPath} for a reference, {@code configurationPath} for a folder
     * @return {@code CONFIGURATION_INVALID} naming the export, or empty
     */
    Optional<String> bindingProblem(String tenant, String option, String value) {
        String named = "the configuration export " + value;
        if (!option.startsWith("runtimeInput.")) {
            try {
                com.unfurl.deploy.spi.AuthoredConfigurationDelivery.check(Path.of(value), named);
                return Optional.empty();
            } catch (java.nio.file.InvalidPathException unreadable) {
                return Optional.of("CONFIGURATION_INVALID: " + named + " is not a folder path");
            } catch (IllegalArgumentException refused) {
                return Optional.of(refused.getMessage());
            } catch (IOException unreadable) {
                return Optional.of("CONFIGURATION_INVALID: " + named + " cannot be read");
            }
        }
        Path scratch = null;
        try {
            scratch = Files.createTempDirectory("configuration-export-");
            com.unfurl.deploy.spi.AuthoredConfigurationDelivery.check(inputs.materialize(tenant, value, scratch.resolve("export")), named);
            return Optional.empty();
        } catch (IllegalArgumentException refused) {
            return Optional.of(refused.getMessage());
        } catch (IOException unavailable) {
            return Optional.of("CONFIGURATION_INVALID: " + named + " is not a stored runtime input of this tenant, or failed verification");
        } finally {
            if (scratch != null) StudioEmitPlanRunner.deleteRecursively(scratch);
        }
    }

    /**
     * One stored export's ZIP. The runtime-input store verifies and unpacks it; the folder checks run; and the deterministic
     * writer of section 5.3 writes it again, which must give the referenced bytes exactly.
     */
    byte[] content(String tenant, String reference) {
        get(tenant, reference);
        Path scratch = null;
        try {
            scratch = Files.createTempDirectory("configuration-export-");
            Path unpacked = inputs.materialize(tenant, reference, scratch.resolve("export"));
            com.unfurl.deploy.spi.AuthoredConfigurationDelivery.check(unpacked, "configuration export " + reference);
            TreeMap<String, byte[]> entries = new TreeMap<>();
            try (var walk = Files.walk(unpacked)) {
                for (Path file : walk.filter(Files::isRegularFile).toList()) {
                    entries.put(unpacked.relativize(file).toString().replace('\\', '/'), Files.readAllBytes(file));
                }
            }
            byte[] archive = ConfigurationExportBuilder.archive(entries);
            if (!("sha256:" + DeploymentWorkspace.hash(archive)).equals(reference)) {
                throw new IllegalStateException("Configuration export could not be reproduced byte for byte");
            }
            return archive;
        } catch (IOException unavailable) {
            throw new IllegalStateException("Configuration export is unavailable");
        } finally {
            if (scratch != null) StudioEmitPlanRunner.deleteRecursively(scratch);
        }
    }

    /**
     * The read, validation, build and store, run as the operation. Fills {@code observations} with the worker's evidence,
     * the section 7.3 code, the reference when stored, and every component's outcome.
     *
     * @return {@code null} when the export is stored, else the refusal naming its code
     */
    private String run(String tenant, String operationId, DeploymentWorker.Environment scope, com.unfurl.deployment.policy.DeploymentTarget target,
                       StudioDeploymentOperations.Source source, Path work, byte[] workload,
                       com.unfurl.fabric.deploy.HttpDeploymentWorker worker, Planned planned, ConfigurationManifest.Source manifestSource,
                       FabricContractSigner signer, Map<String, String> observations) {
        List<ConfigurationExportReader.Answer> answers = List.of();
        if (!planned.request().isEmpty()) {
            ConfigurationExportWorkerSupport.Reply reply;
            try {
                Path directory = StudioDeploymentOperations.copy(source, work);
                StudioPrivateFiles.write(directory.resolve(ConfigurationExportWorkerSupport.REQUEST_FILE), workload, false);
                var invocation = new DeploymentWorker.Invocation(scope, operationId, target, DeploymentWorkspace.digest(directory),
                        DeploymentAdapter.Action.CONFIGURATION_EXPORT);
                StudioPrivateFiles.write(work.resolve("worker-dispatch.json"), StudioJson.mapper().writeValueAsBytes(Map.of("fingerprint",
                        DeploymentWorkspace.invocationIdentity(invocation))), false);
                reply = worker.exportConfiguration(invocation);
            } catch (Exception lost) {
                observations.put(CODE, SOURCE_INVALID);
                return SOURCE_INVALID + ": the execution worker refused or did not complete the read; start a new export";
            }
            observations.putAll(reply.result().resources());
            if (!reply.result().successful()) {
                String code = "DRIFT".equals(reply.result().resources().get("outcome")) ? DRIFT : SOURCE_INVALID;
                observations.put(CODE, code);
                return code + ": " + reply.result().message();
            }
            answers = reply.decoded();
        }
        ConfigurationExportBuilder.Built built;
        try {
            built = builder.build(tenant, planned.root(), manifestSource, planned.declared(), planned.notDeclared(), answers, signer);
        } catch (ConfigurationExportBuilder.Refused refused) {
            observations.put(CODE, refused.code());
            observations.put(COMPONENTS, json(refused.components()));
            return refused.getMessage();
        }
        String reference;
        try {
            reference = inputs.store(tenant, built.archive());
            ExportRecord record = new ExportRecord(reference, built.manifestSha256(), built.manifest().contractHash(),
                    new RecordSource(scope.name(), source.operation().id()),
                    built.components().stream().filter(outcome -> outcome.state() == ConfigurationExportBuilder.State.INCLUDED).toList(),
                    built.manifest().notExportable(), Instant.now());
            Path file = recordFile(tenant, reference);
            StudioPrivateFiles.directory(records);
            StudioPrivateFiles.directory(file.getParent());
            if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) StudioPrivateFiles.write(file, StudioJson.mapper().writeValueAsBytes(record), false);
        } catch (IOException refused) {
            observations.put(CODE, ConfigurationExportBuilder.TOO_LARGE);
            return ConfigurationExportBuilder.TOO_LARGE + ": the export could not be stored as a runtime input";
        }
        observations.put(CODE, ConfigurationExportBuilder.EXPORTED);
        observations.put(REFERENCE, reference);
        observations.put(COMPONENTS, json(built.components()));
        return null;
    }

    /**
     * Deploy step (HLD section 9.3; LLD-fabric-studio-api, <em>Seed observations</em>): when the emit delivered an export
     * ({@code configurationPath} in the target options), writes {@value ConfigurationSeedObservations#REQUEST_FILE} into the
     * emitted plan before it is pinned. One entry per component the export lists that the plan emitted as a service, at its
     * {@code seed_status_path}; nothing is written without an export or without such a component.
     *
     * @param plan   the emitted plan folder; its parent holds the deploy's signed contract and DCP runtime bundle
     * @param target the target the plan was emitted for
     * @throws IllegalStateException when the request cannot be planned or written, which fails the deploy before apply
     */
    static void writeSeedRequest(Path plan, com.unfurl.deployment.policy.DeploymentTarget target) {
        String folder = target.options().get(AuthoredConfigurationDelivery.CONFIGURATION_PATH);
        if (folder == null || folder.isBlank()) return;
        try {
            ConfigurationManifest manifest = AuthoredConfigurationDelivery.check(Path.of(folder), "the delivered configuration export");
            List<ConfigurationExportReader.Component> seeds = plan(plan, target.kind(), false).seeds().stream()
                    .filter(seed -> manifest.component(seed.claimUri(), seed.claimVersion()).isPresent()).toList();
            if (seeds.isEmpty()) return;
            StudioPrivateFiles.write(plan.resolve(ConfigurationSeedObservations.REQUEST_FILE),
                    canonical(new ConfigurationExportReader.Request(1, seeds)), false);
        } catch (IOException | RuntimeException failed) {
            throw new IllegalStateException("Configuration seed request could not be retained");
        }
    }

    /**
     * Planning step, shared by the export and the deploy's seed request: the plan's components from the signed contract and
     * DCP runtime bundle beside it. A plan entry is a component through the child contracts it provides (their provider
     * claim; their {@code artifactCoordinates}, the entry's). A claim that declares A.16 is read through the service the
     * plan emitted for it; every other claim is listed as not declared.
     *
     * @param plan      the emitted plan folder; its parent holds {@value #SIGNED_CONTRACT} and {@value #BUNDLE}
     * @param kind      the target kind the plan was emitted for
     * @param forExport whether a declaring component without an emitted service refuses ({@value #SOURCE_INVALID}), as an
     *                  export must read every declaring component; the seed request skips it, since nothing was delivered
     *                  to a service the plan does not run
     * @throws IOException              when the contract, bundle or plan cannot be read
     * @throws IllegalArgumentException {@value #SOURCE_INVALID} when they disagree, or, for an export, a declaring
     *                                  component was not emitted as a service
     */
    private static Planned plan(Path plan, String kind, boolean forExport) throws IOException {
        Path work = plan.getParent();
        byte[] root;
        Map<String, Claim> claims = new TreeMap<>();
        SignedFabricContract signed;
        Map<String, String> aliasByComponent = new TreeMap<>();
        DcpRuntimeBundle bundle = DcpRuntimeBundle.read(work.resolve(BUNDLE));
        root = bundle.signedRoot().orElseThrow(() -> new IOException("no root"));
        try {
            requireRoot(plan, root);
        } catch (IOException differs) {
            throw new IllegalArgumentException(SOURCE_INVALID + ": the plan's root contract is not the bundle's; redeploy");
        }
        for (byte[] bytes : bundle.folder(DcpRuntimeBundleWriter.CLAIMS_DIRECTORY).values()) {
            Claim claim = DcpRuntimeBundleWriter.readClaim(bytes);
            claims.put(claim.identity().uri() + "@" + claim.identity().version(), claim);
        }
        signed = new SignedFabricContractCodec().parse(Files.readAllBytes(work.resolve(SIGNED_CONTRACT)));
        EmittedServices.byAlias(plan, kind).forEach((alias, component) -> aliasByComponent.putIfAbsent(component, alias));
        Map<String, String> coordinatesByClaim = new TreeMap<>();
        for (CompositionContract child : signed.contract().childContracts()) {
            var provider = child.parties() == null ? null : child.parties().provider();
            Object coordinates = child.metadata() == null || child.metadata().extensions() == null ? null
                    : child.metadata().extensions().get("artifactCoordinates");
            if (provider != null && coordinates != null) {
                coordinatesByClaim.putIfAbsent(provider.claimUri() + "@" + provider.claimVersion(), coordinates.toString());
            }
        }
        List<ConfigurationExportBuilder.Declared> declared = new ArrayList<>();
        List<ConfigurationExportReader.Component> request = new ArrayList<>();
        List<ConfigurationExportReader.Component> seeds = new ArrayList<>();
        List<ConfigurationManifest.NotExportable> notDeclared = new ArrayList<>();
        for (Map.Entry<String, String> mapped : coordinatesByClaim.entrySet()) {
            Claim claim = claims.get(mapped.getKey());
            Optional<BindingPlanEntry> entry = signed.contract().bindingPlan().entries().stream()
                    .filter(candidate -> mapped.getValue().equals(candidate.artifactCoordinates())).findFirst();
            if (claim == null || entry.isEmpty()) continue;  // not a deployed component of this composition
            String uri = claim.identity().uri().toString();
            String version = claim.identity().version();
            if (claim.authoredConfiguration() == null) {
                notDeclared.add(new ConfigurationManifest.NotExportable(uri, version, ConfigurationManifest.NotExportable.NOT_DECLARED));
                continue;
            }
            String alias = aliasByComponent.get(entry.get().componentId());
            if (alias == null) {
                if (!forExport) continue;
                throw new IllegalArgumentException(SOURCE_INVALID + ": " + uri + "@" + version
                        + " declares authored configuration, but the deployment emitted no service for it");
            }
            declared.add(new ConfigurationExportBuilder.Declared(uri, version, claim.authoredConfiguration().format()));
            request.add(new ConfigurationExportReader.Component(uri, version, alias, claim.authoredConfiguration().exportPath(),
                    claim.authoredConfiguration().format()));
            seeds.add(new ConfigurationExportReader.Component(uri, version, alias, claim.authoredConfiguration().seedStatusPath(),
                    claim.authoredConfiguration().format()));
        }
        if (request.size() > ConfigurationExportReader.MAX_COMPONENTS) {
            throw new IllegalArgumentException(ConfigurationExportBuilder.TOO_LARGE + ": at most " + ConfigurationExportReader.MAX_COMPONENTS
                    + " declaring components are exported at once");
        }
        return new Planned(root, declared, request, seeds, notDeclared);
    }

    /** Integrity rule: every root a retained part carries (digest-pinned) is the bundle's root. */
    private static void requireRoot(Path plan, byte[] root) throws IOException {
        try (var walk = Files.walk(plan, 4)) {
            for (Path file : walk.filter(path -> path.endsWith(Path.of("contracts", "root.frozen.json"))).toList()) {
                if (!Arrays.equals(Files.readAllBytes(file), root)) throw new IOException("root differs");
            }
        }
    }

    /** The canonical bytes the worker pins: sorted keys. */
    private static byte[] canonical(Object value) {
        try {
            return CANONICAL.writeValueAsBytes(value);
        } catch (IOException impossible) {
            throw new IllegalStateException("Configuration export request could not be encoded");
        }
    }

    /** An observation value: JSON text of the components' outcomes, never a file's content. */
    private static String json(List<ConfigurationExportBuilder.ComponentOutcome> outcomes) {
        try {
            return StudioJson.mapper().writeValueAsString(outcomes);
        } catch (IOException impossible) {
            throw new IllegalStateException("Configuration export outcomes could not be encoded");
        }
    }

    private Path tenantFolder(String tenant) {
        if (records == null) throw new IllegalArgumentException("DEPLOYMENT_STORAGE_REQUIRED: durable Studio state is required");
        return records.resolve(DeploymentWorkspace.hash(tenant.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
    }

    private Path recordFile(String tenant, String reference) {
        if (reference == null || !reference.matches("sha256:[a-f0-9]{64}")) throw new IllegalArgumentException("Expected a sha256 configuration export reference");
        try {
            return DeploymentWorkspace.confined(records, tenantFolder(tenant).resolve(reference.substring(7) + ".json"));
        } catch (IOException outside) {
            throw new IllegalArgumentException("Expected a sha256 configuration export reference");
        }
    }

    private static ExportRecord read(Path file) {
        try {
            return StudioJson.mapper().readValue(Files.readAllBytes(file), ExportRecord.class);
        } catch (IOException unreadable) {
            throw new IllegalStateException("Configuration export record is unreadable");
        }
    }
}
