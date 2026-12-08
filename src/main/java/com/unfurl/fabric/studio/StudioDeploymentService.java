package com.unfurl.fabric.studio;

import com.unfurl.dcp.claim.Offer;
import com.unfurl.deployment.domain.ComponentShapeProfile;
import com.unfurl.deployment.domain.DeploymentShape;
import com.unfurl.deployment.domain.SubstrateShapeSupport;
import com.unfurl.deployment.plan.BindingPlanEntry;
import com.unfurl.deployment.plan.DeploymentResolutionException;
import com.unfurl.deployment.plan.RejectedShape;
import com.unfurl.deployment.policy.DeploymentPolicy;
import com.unfurl.deployment.policy.DeploymentRuntime;
import com.unfurl.deployment.resolver.DeploymentComponent;
import com.unfurl.deployment.resolver.DeploymentShapeResolver;
import com.unfurl.deployment.resolver.ResolverOutcome;
import com.unfurl.fabric.catalog.Catalog;
import com.unfurl.fabric.catalog.CatalogEntry;
import com.unfurl.fabric.catalog.CatalogScanner;
import com.unfurl.fabric.matcher.CompositionCandidate;
import com.unfurl.fabric.matcher.MatchResult;
import com.unfurl.fabric.matcher.NoMatchExplanation;
import com.unfurl.fabric.matcher.StructuralMatcher;
import com.unfurl.fabric.needs.Need;
import com.unfurl.fabric.needs.NeedsCodec;
import com.unfurl.fabric.trust.TrustClassification;
import com.unfurl.fabric.trust.TrustClassifier;
import com.unfurl.fabric.trust.TrustPolicy;
import com.unfurl.substrate.api.BindingMode;

import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.OptionalInt;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/** Facade/Projector: resolves validated candidates through neutral deployment policy and preserves exact draft attribution in responses. */
public final class StudioDeploymentService {

    /**
     * Facade method: resolves deployment shapes from filesystem catalog/needs inputs.
     *
     * <p>Pattern: application service entry point for CLI/debug Studio flows. The UI session
     * flow should build a {@link CompositionCandidate} from tenant state and call
     * {@link #resolveDeployment(CompositionCandidate, StudioDeploymentResolveRequest)}.
     */
    public StudioDeploymentResolveResponse resolveDeployment(StudioDeploymentResolveRequest request) {
        if (request == null || !request.usesFilesystemState()) {
            throw new IllegalArgumentException("filesystem deployment resolve requires catalogPath and needsPath");
        }
        Catalog catalog = new CatalogScanner().scan(request.catalogPath()).catalog();
        Need need = new NeedsCodec().read(request.needsPath());
        TrustPolicy trustPolicy = request.trustPolicy() == null ? TrustPolicy.permissive() : request.trustPolicy();
        TrustClassification trust = new TrustClassifier().classify(catalog, trustPolicy);
        MatchResult match = new StructuralMatcher().match(trust.allowedEntries(), need, trust.rejectedEntries());

        Selection selection = selectCandidate(match, request);
        if (selection.invalid() != null) {
            return selection.invalid();
        }

        return resolveDeployment(selection.candidate(), request);
    }

    /**
     * Facade method: resolves deployment shapes for an already validated session candidate.
     *
     * <p>Pattern: application service entry point for the Studio session flow. Candidate-id
     * checks remain deterministic and content-pinned; shape resolution delegates to the shared
     * deployment resolver used by CLI/debug mode.
     */
    public StudioDeploymentResolveResponse resolveDeployment(
            CompositionCandidate candidate,
            StudioDeploymentResolveRequest request
    ) {
        return resolveDeployment(candidate, request, Map.of());
    }

    /** Value object: artifact coordinates identify a package family; its hash identifies the exact admitted bytes. */
    record ArtifactIdentity(String coordinates, String sha256) {}

    /** Projector overload: preserves every selected catalog alias for each pinned artifact before response DTOs lose its hash. */
    StudioDeploymentResolveResponse resolveDeployment(CompositionCandidate candidate, StudioDeploymentResolveRequest request,
            Map<ArtifactIdentity, List<String>> catalogEntryIdsByArtifact) {
        if (candidate == null) {
            return StudioDeploymentResolveResponse.invalid(
                    "NO_MATCH",
                    "no valid composition",
                    List.of());
        }
        if (request != null && request.candidateId() != null && !request.candidateId().isBlank()
                && !candidate.candidateId().equals(request.candidateId())) {
            return StudioDeploymentResolveResponse.invalid(
                    "UNKNOWN_CANDIDATE_ID",
                    "unknown candidate id " + request.candidateId() + "; valid ids: " + candidate.candidateId(),
                    List.of());
        }
        try {
            ResolverOutcome outcome = resolveOutcome(candidate, request == null ? null : request.deploymentPolicy());
            return StudioDeploymentResolveResponse.resolved(
                    candidate.candidateId(),
                    selections(outcome, catalogEntryIdsByArtifact),
                    warnings(candidate));
        } catch (DeploymentResolutionException ex) {
            return StudioDeploymentResolveResponse.invalid(
                    "DEPLOYMENT_RESOLUTION_FAILED",
                    ex.getMessage(),
                    ex.partialReport()
                            .map(report -> report.rejectedShapesWithReasons().values().stream()
                                    .flatMap(List::stream)
                                    .map(this::renderRejection)
                                    .sorted()
                                    .toList())
                            .orElse(List.of()));
        }
    }

    /**
     * Strategy helper: converts a composition candidate and Studio policy draft into the
     * deployment resolver's binding plan outcome.
     */
    public ResolverOutcome resolveOutcome(
            CompositionCandidate candidate,
            StudioDeploymentPolicyDraft deploymentPolicy
    ) {
        return new DeploymentShapeResolver().resolve(
                deploymentComponents(candidate),
                allShapeSupport(),
                effectivePolicy(deploymentPolicy));
    }

    private Selection selectCandidate(MatchResult result, StudioDeploymentResolveRequest request) {
        if (result instanceof MatchResult.ExactMatch exact) {
            return new Selection(exact.candidate(), null);
        }
        if (result instanceof MatchResult.Ambiguous ambiguous) {
            if (request.candidateId() != null && !request.candidateId().isBlank()) {
                return ambiguous.findById(request.candidateId())
                        .map(candidate -> new Selection(candidate, null))
                        .orElseGet(() -> new Selection(null, StudioDeploymentResolveResponse.invalid(
                                "UNKNOWN_CANDIDATE_ID",
                                "unknown candidate id " + request.candidateId() + "; valid ids: " + validIds(ambiguous),
                                List.of())));
            }
            if (request.autoSelectBest()) {
                return new Selection(ambiguous.candidates().get(0), null);
            }
            return new Selection(null, StudioDeploymentResolveResponse.invalid(
                    "AMBIGUOUS_CANDIDATES",
                    "pass candidateId or autoSelectBest; valid ids: " + validIds(ambiguous),
                    List.of()));
        }
        // Every capability in the needs is mandatory; the message carries each unmet need and conflict with its fix.
        // The typed causes come from the same presenter and the same causes as the text (LLD-fabric-studio-api,
        // Structured match failures and trust rejections).
        MatchResult.NoMatch noMatch = (MatchResult.NoMatch) result;
        List<String> reasons = NoMatchExplanation.reasons(noMatch);
        return new Selection(null, StudioDeploymentResolveResponse.invalid(
                "NO_MATCH",
                "no valid composition: " + String.join("; ", reasons),
                List.of(),
                NoMatchExplanation.causes(noMatch),
                NoMatchExplanation.trustRejections(noMatch)));
    }

    private List<DeploymentComponent> deploymentComponents(CompositionCandidate candidate) {
        return candidate.entries().stream()
                .sorted(CatalogEntry.CANONICAL_ORDER)
                .map(entry -> new DeploymentComponent(
                        entry.artifact().coordinates(),
                        entry.artifact().coordinates(),
                        entry.artifact().sha256(),
                        entry.claimDescriptor().claim().offers().stream()
                                .map(Offer::capability)
                                .sorted()
                                .toList(),
                        entry.optionalComponentShapeProfile().orElseGet(() -> inferredShapeProfile(entry)),
                        // Host placement inputs (HLD-D §6.2a), copied from the catalog block.
                        com.unfurl.fabric.compile.HostedComponents.hostedActivation(entry),
                        com.unfurl.fabric.compile.HostedComponents.componentHost(entry),
                        // Where it listens as its own service, and how it is run (HLD-D §6.2b): bindings and emitted
                        // services read it from the plan.
                        entry.metadata().serviceEndpoint()))
                .toList();
    }

    private ComponentShapeProfile inferredShapeProfile(CatalogEntry entry) {
        DeploymentShape shape = switch (entry.metadata().binding().defaultMode()) {
            case REMOTE_HTTP -> DeploymentShape.REMOTE_MICROSERVICE;
            default -> DeploymentShape.IN_PROCESS_LIBRARY;
        };
        return new ComponentShapeProfile(shape, Set.of(shape), Map.of());
    }

    private SubstrateShapeSupport allShapeSupport() {
        return new SubstrateShapeSupport(EnumSet.allOf(DeploymentShape.class));
    }

    /**
     * The deployment policy resolution actually uses for a Studio policy draft: Fabric's default policy for an absent
     * draft, otherwise the draft with absent lists empty and absent runtime flags false. Compile records hash this
     * effective policy ({@link StudioCompileFreshness#policyHash}), so two drafts that resolve alike are one policy.
     *
     * <p>Pattern: <b>Adapter</b> from the Studio request shape to the deployment resolver's policy.
     *
     * @param draft the request's policy draft, or null.
     * @return the effective policy.
     */
    public DeploymentPolicy effectivePolicy(StudioDeploymentPolicyDraft draft) {
        if (draft == null) {
            return defaultDeploymentPolicy();
        }
        return new DeploymentPolicy(
                shapes(draft.preferredShapes()),
                Set.copyOf(shapes(draft.disallowedShapes())),
                draft.requireIsolationForCapabilityPatterns(),
                runtime(draft.runtime()));
    }

    private DeploymentRuntime runtime(StudioDeploymentRuntimeDraft draft) {
        StudioDeploymentRuntimeDraft effective = draft == null
                ? new StudioDeploymentRuntimeDraft(null, null, null, null, null)
                : draft;
        return new DeploymentRuntime(
                blankToNull(effective.javaVersion()),
                Boolean.TRUE.equals(effective.springBoot()),
                Boolean.TRUE.equals(effective.kubernetes()),
                Boolean.TRUE.equals(effective.serviceMesh()),
                effective.maxServices() == null
                        ? OptionalInt.empty()
                        : OptionalInt.of(effective.maxServices()));
    }

    private DeploymentPolicy defaultDeploymentPolicy() {
        return new DeploymentPolicy(
                List.of(DeploymentShape.IN_PROCESS_LIBRARY),
                Set.of(),
                List.of(),
                new DeploymentRuntime(null, true, true, true, OptionalInt.empty()));
    }

    private List<DeploymentShape> shapes(List<String> values) {
        return values == null ? List.of() : values.stream()
                .map(value -> DeploymentShape.valueOf(value.trim()))
                .toList();
    }

    /** Projector: joins exact plan pins to draft aliases, leaving filesystem responses unattributed by design. */
    private List<StudioDeploymentSelection> selections(ResolverOutcome outcome,
            Map<ArtifactIdentity, List<String>> catalogEntryIdsByArtifact) {
        return outcome.plan().entries().stream().flatMap(entry -> {
            var projected = selection(entry);
            if (catalogEntryIdsByArtifact.isEmpty()) return Stream.of(projected);
            var ids = catalogEntryIdsByArtifact.get(new ArtifactIdentity(entry.artifactCoordinates(), entry.artifactSha256()));
            if (ids == null || ids.isEmpty()) throw new IllegalStateException("Resolved artifact has no selected catalog identity");
            return ids.stream().map(projected::withCatalogEntryId);
        }).toList();
    }

    private StudioDeploymentSelection selection(BindingPlanEntry entry) {
        return new StudioDeploymentSelection(
                entry.componentId(),
                entry.artifactCoordinates(),
                entry.capability(),
                entry.deploymentShape(),
                entry.requiredSubstratePorts());
    }

    private List<String> warnings(CompositionCandidate candidate) {
        TreeSet<String> warnings = new TreeSet<>();
        candidate.warnings().forEach(warning -> warnings.add(
                warning.getClass().getSimpleName() + ": " + warning.detail()));
        return List.copyOf(warnings);
    }

    private String validIds(MatchResult.Ambiguous ambiguous) {
        return ambiguous.candidates().stream()
                .map(CompositionCandidate::candidateId)
                .collect(Collectors.joining(", "));
    }

    private String renderRejection(RejectedShape rejected) {
        return rejected.shape() + ": " + rejected.detail();
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    private record Selection(CompositionCandidate candidate, StudioDeploymentResolveResponse invalid) {
    }
}
