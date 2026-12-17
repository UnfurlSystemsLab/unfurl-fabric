package com.unfurl.fabric.compile;

import com.unfurl.dcp.claim.Offer;
import com.unfurl.dcp.contract.Binding;
import com.unfurl.dcp.contract.CompositionContract;
import com.unfurl.dcp.contract.CompositionContractMetadata;
import com.unfurl.dcp.contract.CreatedBy;
import com.unfurl.dcp.contract.DataMapping;
import com.unfurl.dcp.contract.Expectations;
import com.unfurl.dcp.contract.Invalidation;
import com.unfurl.dcp.contract.NegotiationMode;
import com.unfurl.dcp.contract.Parties;
import com.unfurl.dcp.contract.Party;
import com.unfurl.dcp.contract.Provenance;
import com.unfurl.dcp.contract.RuntimeViolationPolicy;
import com.unfurl.dcp.contract.Transport;
import com.unfurl.dcp.contract.TransportKind;
import com.unfurl.dcp.contract.Trust;
import com.unfurl.dcp.trust.TrustTier;
import com.unfurl.fabric.catalog.CatalogEntry;
import com.unfurl.fabric.compiler.CompiledContract;
import com.unfurl.fabric.compiler.ContractCompileException;
import com.unfurl.fabric.compiler.DecisionAudit;
import com.unfurl.fabric.compiler.SelectionRecord;
import com.unfurl.fabric.matcher.CandidateScore;
import com.unfurl.fabric.matcher.CandidateValidator;
import com.unfurl.fabric.matcher.CompositionCandidate;
import com.unfurl.fabric.matcher.PlanningWarning;
import com.unfurl.fabric.needs.Need;
import com.unfurl.substrate.api.BindingMode;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * Deterministically compiles a selected {@link CompositionCandidate} into a DCP contract tree.
 *
 * <p>Pattern: <b>Builder/Composite Assembler</b>. The compiler emits an aggregate parent
 * {@link CompositionContract} whose {@link CompositionContractMetadata} references one child contract
 * per selected provider offer. That keeps Flow/Foundry assemblies inside DCP's normal recursive
 * containment model instead of hiding the closure in product-specific planner metadata.
 *
 * <p>The compiled contract ids are <b>content-addressed</b> (SHA-256 over selected artifacts, offers,
 * child ids, and the compile timestamp), so identical inputs at the same instant yield identical output.
 */
public final class ContractCompiler {
    /** Child contract extension pinning a hosted provider's companion artifacts (HLD-in-process-component-hosting §5). */
    public static final String EXT_COMPANION_ARTIFACTS = "companionArtifacts";
    /**
     * Child-contract metadata extension: the sorted claim URIs of the other selected components whose claims depend on the
     * contract's capability (HLD-unfurl-fabric Core Flow step 7). Always present, possibly empty, so its absence marks a
     * contract compiled before it existed.
     */
    public static final String EXT_NEEDED_BY = "neededBy";

    /**
     * Reader for {@link #EXT_NEEDED_BY}: the claim URIs a child contract records as depending on its capability.
     *
     * @param contract a child contract, or null
     * @return the sorted URIs, or empty when the contract has no well-formed record (compiled before it existed)
     */
    public static java.util.Optional<List<String>> neededBy(CompositionContract contract) {
        Object recorded = contract == null || contract.metadata() == null || contract.metadata().extensions() == null
                ? null : contract.metadata().extensions().get(EXT_NEEDED_BY);
        if (!(recorded instanceof List<?> list) || list.stream().anyMatch(item -> !(item instanceof String))) {
            return java.util.Optional.empty();
        }
        return java.util.Optional.of(list.stream().map(String.class::cast).sorted().toList());
    }

    /**
     * Whether a child contract is a component edge (HLD-in-process-component-hosting §4.1): its consumer is one of the
     * components that depend on its capability. A root contract's consumer, the host or the host owner, never is, because
     * compile writes no root contract for a consumer that has an edge.
     */
    public static boolean isComponentEdge(CompositionContract contract) {
        return neededBy(contract).map(uris -> uris.contains(contract.parties().consumer().claimUri().toString())).orElse(false);
    }

    /** Time source for {@code compiledAt} and content-addressed ids; injectable for tests. */
    private final Clock clock;

    /** Production constructor: uses the system UTC clock. */
    public ContractCompiler() {
        this(Clock.systemUTC());
    }

    /**
     * Test constructor: injects the clock used for compile timestamps and content-addressed ids.
     *
     * @param clock time source; falls back to {@link Clock#systemUTC()} when null.
     */
    public ContractCompiler(Clock clock) {
        this.clock = clock == null ? Clock.systemUTC() : clock;
    }

    /**
     * Compile a selected candidate into a signed-shape {@link CompiledContract} contract closure.
     *
     * <p>Steps: validate inputs, deterministically sort selected entries, derive one
     * {@link SelectionRecord} per entry, build the child DCP {@link CompositionContract}s one per edge (per selected
     * provider offer and consumer, HLD-in-process-component-hosting §4.1), then assemble an aggregate parent whose
     * metadata references those children.
     *
     * @param candidate     the chosen composition; must contain at least one selected entry.
     * @param need          the consumer need; defaults to "no required capabilities" when null.
     * @param hostOwnerMeta consumer identity/provenance metadata; defaults applied when null.
     * @return the compiled root contract, child contracts, selection records, and decision audit.
     * @throws ContractCompileException if the candidate is null/empty or any selected entry exposes no offers.
     */
    public CompiledContract compile(CompositionCandidate candidate, Need need, HostOwnerMeta hostOwnerMeta) {
        return compile(candidate, need, hostOwnerMeta, HostedComponents.none());
    }

    /**
     * Compiles a candidate whose hosted in-process components have been placed (HLD-in-process-component-hosting §4,
     * §5). A hosted entry's root contracts name its host as consumer, its component edges their consumer, which must
     * run on the same host ({@code HOST_PLACEMENT_INVALID} otherwise); its contracts pin its companions in
     * {@code companionArtifacts}; every pinned artifact must keep clear of the host's shared API packages
     * ({@code COMPANION_SHADOWS_SHARED_API} otherwise, which the host would refuse at startup).
     *
     * @param hosted the placement of each hosted entry; {@link HostedComponents#none()} when there is none
     */
    public CompiledContract compile(CompositionCandidate candidate, Need need, HostOwnerMeta hostOwnerMeta,
                                    HostedComponents hosted) {
        hosted = hosted == null ? HostedComponents.none() : hosted;
        if (candidate == null) {
            throw new ContractCompileException("candidate is required");
        }
        if (candidate.entries().isEmpty()) {
            throw new ContractCompileException("candidate must contain at least one selected entry");
        }
        need = need == null ? Need.ofRequiredCapabilities() : need;
        hostOwnerMeta = hostOwnerMeta == null ? new HostOwnerMeta(null, null, null) : hostOwnerMeta;

        List<CatalogEntry> entries = sortedEntries(candidate.entries());
        List<SelectionRecord> selections = entries.stream()
                .map(this::selectionFor)
                .toList();
        Instant compiledAt = clock.instant();
        DecisionAudit audit = auditFor(candidate, need, entries, compiledAt);
        for (CatalogEntry entry : entries) {
            hosted.placement(entry).ifPresent(placement -> HostedArtifactCheck.requireClearOfSharedApi(entry, placement));
        }
        List<CompositionContract> childContracts = childContracts(entries, need, hostOwnerMeta, hosted, compiledAt);
        CompositionContract contract = aggregateContract(candidate, hostOwnerMeta, childContracts, audit);
        return new CompiledContract(contract, childContracts, selections, audit, null, null, null);
    }

    /**
     * Composite assembler: creates the aggregate/root contract that references every selected child
     * contract through DCP containment metadata.
     *
     * @param candidate      selected composition.
     * @param hostOwnerMeta  consumer/host identity metadata.
     * @param childContracts child DCP contracts already built for selected offers.
     * @param audit          compile audit carrying the deterministic compile timestamp.
     * @return aggregate parent contract.
     */
    private static CompositionContract aggregateContract(
            CompositionCandidate candidate,
            HostOwnerMeta hostOwnerMeta,
            List<CompositionContract> childContracts,
            DecisionAudit audit
    ) {
        List<Map<String, String>> contains = childContracts.stream()
                .map(child -> Map.of("contractId", child.contractId().toString()))
                .toList();
        Map<String, Object> extensions = new LinkedHashMap<>();
        extensions.put("dcpType", "COMPOSITION_CONTRACT");
        extensions.put("level", "CONTRACT_AGGREGATE");
        extensions.put("candidateId", candidate.candidateId());
        extensions.put("childContractCount", childContracts.size());
        extensions.put(CompositionContractMetadata.EXT_CONTAINS, contains);

        URI compositionUri = URI.create("urn:unfurl:fabric:composition:" + candidate.candidateId());
        return new CompositionContract(
                aggregateContractId(candidate, childContracts, audit),
                "0.1.0",
                new Parties(
                        new Party(hostOwnerMeta.consumerClaimUri(), hostOwnerMeta.consumerClaimVersion()),
                        new Party(compositionUri, "0.1.0")),
                new Binding("assembly.requirements", "assembly.aggregate", "0.1.0"),
                new DataMapping(Map.of(), Map.of()),
                new Transport(TransportKind.IN_PROCESS, Map.of("bindingMode", "AGGREGATE")),
                new Expectations(null, true, false, false),
                new Provenance(CreatedBy.FABRIC, NegotiationMode.H2H, null,
                        hostOwnerMeta.fabricVersion(), false, audit.compiledAt()),
                new Trust(TrustTier.NEUTRAL),
                new Invalidation(List.of(), RuntimeViolationPolicy.HARD_FAIL),
                new CompositionContractMetadata(extensions));
    }

    /**
     * Composite assembler: creates one child composition contract for each selected provider offer.
     *
     * <p>Builder, one contract per edge (HLD-in-process-component-hosting §4.1; DCP HLD-C §6.1): for each offer, one
     * contract per other selected entry that depends on its capability, naming that entry as consumer, and one root
     * contract when the needs ask for the capability or nothing selected depends on it, naming the host (for a placed
     * provider) or the {@link HostOwnerMeta} consumer. A component edge of a placed provider must stay on its host
     * (§4.2); every edge that does not is collected into one {@code HOST_PLACEMENT_INVALID}.
     *
     * @param entries       deterministic selected entries.
     * @param need          the composition's need, whose required and optional capabilities are root needs.
     * @param hostOwnerMeta consumer/host identity metadata.
     * @param hosted        the placement of each hosted entry.
     * @param compiledAt    compile timestamp used in content-addressed ids and provenance.
     * @return immutable list of child contracts, per offer the root contract first, then one per consumer in entry order.
     * @throws ContractCompileException for an entry without offers, or {@code HOST_PLACEMENT_INVALID} listing every
     *                                  component edge whose consumer runs off its provider's host.
     */
    private static List<CompositionContract> childContracts(
            List<CatalogEntry> entries,
            Need need,
            HostOwnerMeta hostOwnerMeta,
            HostedComponents hosted,
            Instant compiledAt
    ) {
        java.util.Set<String> rootCapabilities = new java.util.HashSet<>();
        java.util.stream.Stream.concat(need.requiredCapabilities().stream(), need.optionalCapabilities().stream())
                .map(com.unfurl.fabric.needs.CapabilityRequirement::capability)
                .forEach(rootCapabilities::add);
        Party ownerConsumer = new Party(hostOwnerMeta.consumerClaimUri(), hostOwnerMeta.consumerClaimVersion());
        List<CompositionContract> contracts = new ArrayList<>();
        List<String> misplaced = new ArrayList<>();
        for (CatalogEntry entry : entries) {
            List<Offer> offers = sortedOffers(entry);
            if (offers.isEmpty()) {
                throw new ContractCompileException(
                        "selected entry has no offers to bind: " + entry.artifact().coordinates());
            }
            java.util.Optional<HostedComponents.Placement> placement = hosted.placement(entry);
            for (Offer offer : offers) {
                List<CatalogEntry> consumers = dependents(entries, entry, offer.capability());
                List<String> neededBy = consumers.stream()
                        .map(consumer -> consumer.claimDescriptor().claim().identity().uri().toString())
                        .sorted().distinct().toList();
                // A hosted component's root consumer is its host (DCP HLD-C §6.1 rule 7); otherwise the host owner.
                Party root = placement.map(HostedComponents.Placement::consumer).orElse(ownerConsumer);
                // One contract per edge: when the root consumer is itself a dependent, its edge contract already
                // serves it, and a second contract for the same offer and consumer would be refused by DCP.
                boolean rootIsDependent = consumers.stream().map(ContractCompiler::identityOf).anyMatch(root::equals);
                if ((rootCapabilities.contains(offer.capability()) || consumers.isEmpty()) && !rootIsDependent) {
                    contracts.add(childContract(entry, offer, neededBy, root, false, hostOwnerMeta, compiledAt));
                }
                for (CatalogEntry consumer : consumers) {
                    Party party = identityOf(consumer);
                    placement.flatMap(provided -> offHost(provided, consumer, hosted))
                            .ifPresent(where -> misplaced.add(entry.claimDescriptor().claim().identity().uri() + " ("
                                    + offer.capability() + ") is in-process on "
                                    + HostedComponents.describe(placement.get().host()) + " but its consumer "
                                    + party.claimUri() + " runs " + where));
                    contracts.add(childContract(entry, offer, neededBy, party, true, hostOwnerMeta, compiledAt));
                }
            }
        }
        if (!misplaced.isEmpty()) {
            throw new ContractCompileException("HOST_PLACEMENT_INVALID: " + String.join("; ", misplaced)
                    + "; place each consumer on its in-process provider's host");
        }
        return List.copyOf(contracts);
    }

    /** A selected entry's packaged claim identity, the consumer party of the contracts that serve its needs. */
    private static Party identityOf(CatalogEntry entry) {
        var identity = entry.claimDescriptor().claim().identity();
        return new Party(identity.uri(), identity.version());
    }

    /**
     * Placement rule for a component edge (HLD-in-process-component-hosting §4.2): an in-process provider is handed to
     * its consumer inside one host, so the consumer must be that host's own entry or an entry placed on the same host.
     *
     * @return empty when the consumer runs on the provider's host; otherwise where it runs, for the refusal
     */
    private static java.util.Optional<String> offHost(HostedComponents.Placement provided, CatalogEntry consumer,
                                                      HostedComponents hosted) {
        if (identityOf(consumer).equals(provided.consumer())) {
            return java.util.Optional.empty();
        }
        java.util.Optional<HostedComponents.Placement> own = hosted.placement(consumer);
        if (own.isEmpty()) {
            return java.util.Optional.of("as a service of its own");
        }
        return own.get().consumer().equals(provided.consumer())
                ? java.util.Optional.empty()
                : java.util.Optional.of("on " + HostedComponents.describe(own.get().host()));
    }

    /**
     * Dependency index: the other selected entries whose claim dependencies name {@code capability} (by the dependency
     * URI's capability name, whatever its owner marker), in the deterministic entry order. Needs and optional dependencies
     * both count: an optional dependency whose provider is selected is an ordinary edge (HLD-unfurl-fabric, Core Flow
     * steps 3 and 7). Each is the consumer of one contract of the offer, and their claim URIs are its {@code neededBy}.
     *
     * @param entries    deterministic selected entries.
     * @param provider   the entry offering the capability, excluded from its own consumers.
     * @param capability the offered capability.
     * @return the consumers; empty when no other selected component depends on it.
     */
    private static List<CatalogEntry> dependents(List<CatalogEntry> entries, CatalogEntry provider, String capability) {
        List<CatalogEntry> consumers = new ArrayList<>();
        for (CatalogEntry entry : entries) {
            var dependencies = entry.claimDescriptor().claim().dependencies();
            if (entry == provider || dependencies == null) {
                continue;
            }
            boolean depends = java.util.stream.Stream.concat(dependencies.needs().stream(), dependencies.optional().stream())
                    .anyMatch(dep -> dep != null && capability.equals(CandidateValidator.capabilityNameFromDependencyUri(dep)));
            if (depends) {
                consumers.add(entry);
            }
        }
        return List.copyOf(consumers);
    }

    /**
     * Leaf-contract assembler: freezes one selected provider offer as a normal DCP composition edge.
     *
     * @param entry         selected catalog entry.
     * @param offer         selected entry offer.
     * @param neededBy      claim URIs of the other selected components that depend on the offer (see {@link #EXT_NEEDED_BY}).
     * @param consumer      the contract's consumer party: the consuming component for a component edge, the host or the
     *                      host owner for a root contract (§4.1).
     * @param edge          whether this is a component edge, whose id also hashes its consumer.
     * @param hostOwnerMeta consumer/host identity metadata, for provenance.
     * @param compiledAt    compile timestamp used in id/provenance.
     * @return child composition contract for the offer and consumer.
     */
    private static CompositionContract childContract(
            CatalogEntry entry,
            Offer offer,
            List<String> neededBy,
            Party consumer,
            boolean edge,
            HostOwnerMeta hostOwnerMeta,
            Instant compiledAt
    ) {
        String capability = requireOfferCapability(entry, offer);
        String version = requireOfferVersion(entry, offer);
        BindingMode bindingMode = entry.metadata().binding().defaultMode();
        Map<String, Object> extensions = new LinkedHashMap<>();
        extensions.put("dcpType", "COMPOSITION_CONTRACT");
        extensions.put("level", "CONTRACT_CHILD");
        extensions.put("artifactCoordinates", entry.artifact().coordinates());
        extensions.put("artifactSha256", entry.artifact().sha256());
        extensions.put("claimHash", entry.claimDescriptor().claimHash());
        extensions.put(EXT_NEEDED_BY, neededBy);
        if (entry.metadata().optionalHostedActivation().isPresent()) {
            // The provider's whole runtime artifact set beyond the claim jar (DCP decision D1), sorted by coordinates.
            extensions.put(EXT_COMPANION_ARTIFACTS, entry.companions().stream()
                    .sorted(java.util.Comparator.comparing(com.unfurl.fabric.catalog.CompanionArtifact::coordinates))
                    .map(companion -> Map.<String, Object>of("coordinates", companion.coordinates(), "sha256", companion.sha256()))
                    .toList());
        }
        return new CompositionContract(
                childContractId(entry, offer, edge ? consumer : null, compiledAt),
                "0.1.0",
                new Parties(
                        consumer,
                        new Party(entry.claimDescriptor().claim().identity().uri(),
                                entry.claimDescriptor().claim().identity().version())),
                new Binding(capability, capability, version),
                new DataMapping(Map.of(), Map.of()),
                new Transport(transportKind(bindingMode), Map.of("bindingMode", bindingMode.name())),
                new Expectations(null, true, false, false),
                new Provenance(CreatedBy.FABRIC, NegotiationMode.H2H, null,
                        hostOwnerMeta.fabricVersion(), false, compiledAt),
                new Trust(TrustTier.NEUTRAL),
                new Invalidation(List.of(), RuntimeViolationPolicy.HARD_FAIL),
                new CompositionContractMetadata(extensions));
    }

    /**
     * Build the {@link SelectionRecord} for one catalog entry: artifact, claim hash, binding mode,
     * and selected interface kind.
     *
     * @param entry the selected catalog entry.
     * @return immutable selection record.
     */
    private SelectionRecord selectionFor(CatalogEntry entry) {
        BindingMode bindingMode = entry.metadata().binding().defaultMode();
        return new SelectionRecord(
                entry.artifact(),
                entry.claimDescriptor().claimHash(),
                bindingMode,
                entry.claimDescriptor().claim().offers().stream()
                        .map(Offer::offerInterface)
                        .filter(i -> i != null && i.interfaceKind() != null)
                        .map(i -> i.interfaceKind())
                        .findFirst()
                        .orElse(switch (bindingMode) {
                            case REMOTE_HTTP -> com.unfurl.dcp.claim.InterfaceKind.HTTP_API;
                            default -> com.unfurl.dcp.claim.InterfaceKind.IN_PROCESS;
                        }));
    }

    /**
     * Assemble the human-readable {@link DecisionAudit}: alternatives considered, selected reasons,
     * satisfied capabilities, score breakdown, and planning warnings.
     *
     * @param candidate  chosen candidate.
     * @param need       consumer need retained for audit-shape stability.
     * @param entries    selected entries in deterministic order.
     * @param compiledAt compile timestamp.
     * @return decision audit.
     */
    private static DecisionAudit auditFor(
            CompositionCandidate candidate,
            Need need,
            List<CatalogEntry> entries,
            Instant compiledAt
    ) {
        List<String> alternatives = entries.stream()
                .map(e -> e.artifact().coordinates())
                .toList();
        List<String> reasons = new ArrayList<>();
        for (CatalogEntry entry : entries) {
            reasons.add("selected " + entry.artifact().coordinates()
                    + " for " + offeredCapabilities(entry));
        }
        reasons.add("satisfied required capabilities " + candidate.satisfiedRequiredCapabilities());
        if (!candidate.satisfiedOptionalCapabilities().isEmpty()) {
            reasons.add("satisfied optional capabilities " + candidate.satisfiedOptionalCapabilities());
        }
        Map<String, Integer> scoreBreakdown = scoreBreakdown(candidate.score());
        List<String> warnings = candidate.warnings().stream()
                .map(PlanningWarning::detail)
                .toList();
        return new DecisionAudit(compiledAt, alternatives, reasons, scoreBreakdown, warnings);
    }

    /**
     * Render an entry's offered capability names as a stable, comma-joined, sorted string for audit.
     *
     * @param entry the catalog entry.
     * @return sorted comma-separated capability names.
     */
    private static String offeredCapabilities(CatalogEntry entry) {
        return entry.claimDescriptor().claim().offers().stream()
                .map(Offer::capability)
                .sorted()
                .collect(Collectors.joining(","));
    }

    /**
     * Flatten a {@link CandidateScore} into an ordered name-to-value map for deterministic output.
     *
     * @param score the candidate score.
     * @return insertion-ordered map of score components.
     */
    private static Map<String, Integer> scoreBreakdown(CandidateScore score) {
        Map<String, Integer> out = new LinkedHashMap<>();
        out.put("dependencyResolutionScore", score.dependencyResolutionScore());
        out.put("finalScore", score.finalScore());
        out.put("footprintPenalty", score.footprintPenalty());
        out.put("lifecycleScore", score.lifecycleScore());
        out.put("optionalCapabilityScore", score.optionalCapabilityScore());
        out.put("riskFlagPenalty", score.riskFlagPenalty());
        out.put("stabilityScore", score.stabilityScore());
        out.put("trustScore", score.trustScore());
        out.put("versionPreferenceScore", score.versionPreferenceScore());
        return out;
    }

    /**
     * Return entries in deterministic order by artifact coordinates, then SHA-256.
     *
     * @param entries unsorted selected entries.
     * @return immutable sorted copy.
     */
    private static List<CatalogEntry> sortedEntries(List<CatalogEntry> entries) {
        List<CatalogEntry> sorted = new ArrayList<>(entries);
        sorted.sort(Comparator.comparing((CatalogEntry e) -> e.artifact().coordinates())
                .thenComparing(e -> e.artifact().sha256()));
        return List.copyOf(sorted);
    }

    /**
     * Return offers in deterministic order so child contract ids and YAML output are stable.
     *
     * @param entry selected catalog entry.
     * @return immutable, sorted offers.
     */
    private static List<Offer> sortedOffers(CatalogEntry entry) {
        return entry.claimDescriptor().claim().offers().stream()
                .sorted(Comparator.comparing(Offer::capability)
                        .thenComparing(Offer::version, Comparator.nullsLast(String::compareTo)))
                .toList();
    }

    /**
     * Offer guard: returns the capability or fails compile rather than fabricating a DCP binding.
     *
     * @param entry selected catalog entry used for diagnostics.
     * @param offer provider offer.
     * @return non-blank capability.
     */
    private static String requireOfferCapability(CatalogEntry entry, Offer offer) {
        if (offer.capability() == null || offer.capability().isBlank()) {
            throw new ContractCompileException(
                    "selected offer has no capability: " + entry.artifact().coordinates());
        }
        return offer.capability();
    }

    /**
     * Offer guard: returns the version or fails compile rather than emitting an under-specified edge.
     *
     * @param entry selected catalog entry used for diagnostics.
     * @param offer provider offer.
     * @return non-blank provider capability version.
     */
    private static String requireOfferVersion(CatalogEntry entry, Offer offer) {
        if (offer.version() == null || offer.version().isBlank()) {
            throw new ContractCompileException(
                    "selected offer has no capability version: " + entry.artifact().coordinates());
        }
        return offer.version();
    }

    /**
     * Map a substrate {@link BindingMode} to the DCP {@link TransportKind} recorded on the contract.
     *
     * @param bindingMode entry default binding mode.
     * @return HTTP_JSON for remote bindings, IN_PROCESS otherwise.
     */
    private static TransportKind transportKind(BindingMode bindingMode) {
        return switch (bindingMode) {
            case REMOTE_HTTP -> TransportKind.HTTP_JSON;
            default -> TransportKind.IN_PROCESS;
        };
    }

    /**
     * Compute the aggregate/root contract id from the candidate id and loaded child contract ids.
     *
     * @param candidate selected composition.
     * @param childContracts child contracts referenced by the parent.
     * @param audit decision audit carrying the compile timestamp.
     * @return deterministic aggregate contract URI.
     */
    private static URI aggregateContractId(
            CompositionCandidate candidate,
            List<CompositionContract> childContracts,
            DecisionAudit audit
    ) {
        String childSeed = childContracts.stream()
                .map(contract -> contract.contractId().toString())
                .sorted()
                .collect(Collectors.joining(";"));
        String seed = candidate.candidateId() + "|" + childSeed + "|" + audit.compiledAt();
        return URI.create("urn:unfurl:fabric:contract:aggregate:"
                + sha256Hex(seed.getBytes(StandardCharsets.UTF_8)));
    }

    /**
     * Compute a child contract id from the selected artifact, provider offer, binding mode, consumer and time. A root
     * contract's seed is unchanged; a component edge appends its consumer, so each consumer's contract has its own id.
     *
     * @param entry selected catalog entry.
     * @param offer selected provider offer.
     * @param consumer the consuming component of a component edge; null for a root contract.
     * @param compiledAt compile timestamp.
     * @return deterministic child contract URI.
     */
    private static URI childContractId(CatalogEntry entry, Offer offer, Party consumer, Instant compiledAt) {
        String seed = entry.artifact().coordinates()
                + "|" + entry.artifact().sha256()
                + "|" + entry.claimDescriptor().claimHash()
                + "|" + entry.claimDescriptor().claim().identity().uri()
                + "|" + offer.capability()
                + "|" + offer.version()
                + "|" + entry.metadata().binding().defaultMode()
                + "|" + compiledAt
                + (consumer == null ? "" : "|consumer=" + consumer.claimUri() + "@" + consumer.claimVersion());
        return URI.create("urn:unfurl:fabric:contract:child:"
                + sha256Hex(seed.getBytes(StandardCharsets.UTF_8)));
    }

    /**
     * Compute a lowercase hex SHA-256 digest of the given bytes.
     *
     * @param data input bytes.
     * @return 64-character lowercase hex digest.
     */
    private static String sha256Hex(byte[] data) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(data);
            StringBuilder hex = new StringBuilder(hash.length * 2);
            for (byte b : hash) {
                hex.append(String.format("%02x", b));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 not available on this JVM", ex);
        }
    }
}
