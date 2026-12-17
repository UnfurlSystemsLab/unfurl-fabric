package com.unfurl.fabric.matcher;

import com.unfurl.dcp.claim.AuthenticationMode;
import com.unfurl.dcp.claim.AuthenticationPort;
import com.unfurl.dcp.claim.ChildClaim;
import com.unfurl.dcp.claim.Dependencies;
import com.unfurl.dcp.claim.Offer;
import com.unfurl.dcp.claim.Refusal;
import com.unfurl.fabric.catalog.CatalogEntry;
import com.unfurl.fabric.needs.ArtifactConstraint;
import com.unfurl.fabric.needs.CapabilityRequirement;
import com.unfurl.fabric.needs.Need;
import com.unfurl.fabric.graph.StronglyConnectedGroups;
import com.unfurl.substrate.api.BindingMode;

import java.net.URI;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Validates a proposed set of catalog entries against a {@link Need}. Required capabilities,
 * required dependencies, refusal alignment, binding compatibility, one component per identity and identity coverage
 * are <i>gates</i>;
 * a candidate either passes all of them or it fails validation entirely.
 *
 * <p>Refusal alignment semantics (per architectural feedback): a refusal becomes
 * composition-relevant only when (a) the refused concern is in
 * {@link Need#refusalExpectations()}, or (b) it is depended on by another selected component,
 * or (c) the claim itself marks the {@code redirectTo} as required. Otherwise refusals are
 * informational and do not gate validity.
 *
 * <p>Pattern: stateless <b>specification/validator service</b> — each {@code check*} method evaluates one
 * gate and appends conflicts; the result aggregates the gate booleans + conflicts.
 */
public final class CandidateValidator {

    /** The capability whose presence puts identity in a composition (HLD-needs-driven-identity §2a). */
    public static final String IDENTITY_CAPABILITY = "identity-context";

    /**
     * Run all gates over the proposed entries.
     *
     * @param entries the proposed composition entries (null treated as empty).
     * @param need    the operator need (null treated as no requirements).
     * @return the validity result with per-gate booleans and conflicts.
     */
    public CandidateValidity validate(List<CatalogEntry> entries, Need need) {
        if (entries == null) {
            entries = List.of();
        }
        if (need == null) {
            need = Need.ofRequiredCapabilities();
        }

        List<Conflict> conflicts = new ArrayList<>();

        boolean requiredCaps = checkRequiredCapabilities(entries, need, conflicts);
        boolean versions = checkVersionConstraints(entries, need, conflicts);
        boolean deps = checkRequiredDependencies(entries, need, conflicts);
        boolean refusals = checkRefusalAlignment(entries, need, conflicts);
        boolean bindings = checkBindingCompatibility(entries, need, conflicts);
        boolean identities = checkUniqueIdentities(entries, conflicts);
        boolean identityCovered = checkIdentityCoverage(entries, conflicts);

        return new CandidateValidity(requiredCaps, versions, deps, refusals, bindings, identities, identityCovered,
                conflicts);
    }

    /**
     * Gate (Specification): with identity in the composition, every selected component that declares an authentication
     * port can take the identity path (HLD-needs-driven-identity §2a, root CLAUDE.md rule 6). Identity is in the
     * composition when a selected component offers {@value #IDENTITY_CAPABILITY}. A component passes when its port
     * accepts {@code JWT} or {@code OIDC} and its claim depends on {@value #IDENTITY_CAPABILITY} (a need or an optional
     * dependency, any owner marker), which makes it a protected service with an audience. A port accepting neither, or a
     * token-verifying component without that dependency, is an {@link Conflict.IdentityUnsupportedConflict}. A component
     * without an authentication port exposes no caller-facing surface of its own and is not checked. Without identity in
     * the composition the gate passes: every component runs on the trusted network.
     *
     * @param entries   the entries.
     * @param conflicts sink for one {@link Conflict.IdentityUnsupportedConflict} per component that fails, in entry order.
     * @return true iff identity is absent or every checked component can take the identity path.
     */
    static boolean checkIdentityCoverage(List<CatalogEntry> entries, List<Conflict> conflicts) {
        boolean identityPresent = entries.stream()
                .flatMap(e -> e.claimDescriptor().claim().offers().stream())
                .anyMatch(offer -> IDENTITY_CAPABILITY.equals(offer.capability()));
        if (!identityPresent) {
            return true;
        }
        boolean covered = true;
        for (CatalogEntry e : entries) {
            var ports = e.claimDescriptor().claim().integrationPorts();
            AuthenticationPort port = ports == null ? null : ports.authentication();
            if (port == null) {
                continue;
            }
            List<AuthenticationMode> modes = port.acceptedModes() == null ? List.of() : port.acceptedModes();
            boolean verifiesTokens = modes.contains(AuthenticationMode.JWT) || modes.contains(AuthenticationMode.OIDC);
            String problem = null;
            if (!verifiesTokens) {
                problem = "its authentication port accepts " + modes + ", neither JWT nor OIDC, so it cannot verify"
                        + " tokens; remove it from the composition, or front it with an authenticating gateway component";
            } else if (!dependsOnIdentity(e)) {
                problem = "it accepts " + modes + " but its claim does not depend on " + IDENTITY_CAPABILITY
                        + ", so it would get no token audience; its claim must declare that dependency";
            }
            if (problem != null) {
                conflicts.add(new Conflict.IdentityUnsupportedConflict(e.artifact().coordinates(), problem));
                covered = false;
            }
        }
        return covered;
    }

    /** Whether a component's claim names {@value #IDENTITY_CAPABILITY} among its needs or optional dependencies. */
    private static boolean dependsOnIdentity(CatalogEntry entry) {
        Dependencies dependencies = entry.claimDescriptor().claim().dependencies();
        if (dependencies == null) {
            return false;
        }
        return java.util.stream.Stream.concat(dependencies.needs().stream(), dependencies.optional().stream())
                .anyMatch(dep -> IDENTITY_CAPABILITY.equals(Dependencies.capabilityOf(dep)));
    }

    /**
     * Gate: no two selected components claim one identity (DCP HLD-C2 A.2). Components are grouped by their claim's
     * {@code identity.uri}, whatever their versions or artifacts; each group of more than one distinct artifact is an
     * {@link Conflict.IdentityConflict} naming every member, so no member is silently dropped. Entries for the same
     * artifact (the same coordinates and SHA-256, catalog aliases of one pinned jar) are one component, not a conflict.
     *
     * @param entries   the entries.
     * @param conflicts sink for {@link Conflict.IdentityConflict}s, one per shared identity, in identity order.
     * @return true iff every selected component claims a different identity.
     */
    static boolean checkUniqueIdentities(List<CatalogEntry> entries, List<Conflict> conflicts) {
        // Per identity: each distinct artifact (coordinates and full hash) and how the conflict names it.
        Map<URI, Map<String, String>> artifactsByIdentity = new java.util.TreeMap<>();
        for (CatalogEntry e : entries) {
            if (e.claimDescriptor().claim().identity() == null || e.claimDescriptor().claim().identity().uri() == null) continue;
            artifactsByIdentity.computeIfAbsent(e.claimDescriptor().claim().identity().uri(), ignored -> new LinkedHashMap<>())
                    .putIfAbsent(e.artifact().coordinates() + "@" + e.artifact().sha256(), componentLabel(e));
        }
        boolean unique = true;
        for (Map.Entry<URI, Map<String, String>> group : artifactsByIdentity.entrySet()) {
            if (group.getValue().size() < 2) continue;
            conflicts.add(new Conflict.IdentityConflict(group.getKey().toString(),
                    group.getValue().values().stream().sorted().toList()));
            unique = false;
        }
        return unique;
    }

    /** A component as an identity conflict names it: coordinates alone can repeat, so the artifact hash tells builds apart. */
    private static String componentLabel(CatalogEntry entry) {
        String sha = entry.artifact().sha256() == null ? "" : entry.artifact().sha256().replaceFirst("^sha256:", "");
        return entry.artifact().coordinates() + (sha.isEmpty() ? "" : " (sha256:" + sha.substring(0, Math.min(12, sha.length())) + ")");
    }

    /**
     * Gate: every required capability has a satisfying offer in the entry set.
     *
     * @param entries   the entries.
     * @param need      the need.
     * @param conflicts sink for {@link Conflict.MissingCapabilityConflict}s, {@link Conflict.OfferDetailConflict}s and
     *                  {@link Conflict.VersionConflict}s, whichever names the actual cause.
     * @return true iff all required capabilities are satisfied.
     */
    private boolean checkRequiredCapabilities(List<CatalogEntry> entries, Need need, List<Conflict> conflicts) {
        boolean allMet = true;
        for (CapabilityRequirement req : need.requiredCapabilities()) {
            if (!hasMatchingOffer(entries, req)) {
                if (hasVersionMatchingOffer(entries, req) && !req.requiredOfferDetails().isEmpty()) {
                    conflicts.add(new Conflict.OfferDetailConflict(
                            req.capability(),
                            req.capabilityVersion().range(),
                            req.requiredOfferDetails()));
                } else if (firstSeenVersion(entries, req.capability()) == null) {
                    conflicts.add(new Conflict.MissingCapabilityConflict(
                            req.capability(), req.capabilityVersion().range()));
                } else {
                    conflicts.add(new Conflict.VersionConflict(
                            req.capability(),
                            req.capabilityVersion().range(),
                            firstSeenVersion(entries, req.capability())));
                }
                allMet = false;
            }
        }
        return allMet;
    }

    /**
     * Gate: every operator artifact constraint matches some selected entry.
     *
     * @param entries   the entries.
     * @param need      the need.
     * @param conflicts sink for {@link Conflict.ArtifactConflict}s.
     * @return true iff all artifact constraints are satisfied.
     */
    private boolean checkVersionConstraints(List<CatalogEntry> entries, Need need, List<Conflict> conflicts) {
        boolean allMet = true;
        for (ArtifactConstraint constraint : need.artifactConstraints()) {
            boolean matched = false;
            for (CatalogEntry entry : entries) {
                if (constraint.matches(entry.artifact().coordinates())) {
                    matched = true;
                    break;
                }
            }
            if (!matched) {
                conflicts.add(new Conflict.ArtifactConflict(
                        constraint.group(), constraint.name(), constraint.version().range()));
                allMet = false;
            }
        }
        return allMet;
    }

    /**
     * Gate: every required component-to-component dependency resolves within the selected set.
     * Substrate ({@code substrate=true}) and customer-controlled dependencies are excluded — they are
     * not component-to-component gates (substrate is derived into a profile; customer deps are host-bound).
     * Only {@code dependencies.needs} gate: a claim's {@code dependencies.optional} entries are satisfied by absence
     * (HLD-unfurl-fabric, Core Flow step 3), and {@link OptionalDependencies} reports the ones left unprovided.
     * A selected aggregate's required children (DCP HLD-C2 A.14) must be selected too, matched by claim identity; an
     * optional child may be absent.
     *
     * @param entries   the entries.
     * @param need      the need (unused directly; kept for signature symmetry/extension).
     * @param conflicts sink for {@link Conflict.DependencyConflict}s and {@link Conflict.ChildClaimConflict}s.
     * @return true iff all required dependencies resolve.
     */
    private boolean checkRequiredDependencies(List<CatalogEntry> entries, Need need, List<Conflict> conflicts) {
        boolean allResolved = true;
        Set<String> providedCapabilities = new HashSet<>();
        for (CatalogEntry e : entries) {
            for (Offer o : e.claimDescriptor().claim().offers()) {
                providedCapabilities.add(o.capability());
            }
        }
        for (CatalogEntry e : entries) {
            if (e.claimDescriptor().claim().dependencies() == null) {
                continue;
            }
            for (String dep : e.claimDescriptor().claim().dependencies().needs()) {
                if (dep == null || dep.isBlank()) {
                    continue;
                }
                // Substrate dependencies are runtime substrate requirements. Fabric derives
                // them into a SubstrateProfile; they are not component-to-component gates.
                if (dep.contains("substrate=true")) {
                    continue;
                }
                String capabilityName = capabilityNameFromDependencyUri(dep);
                if (capabilityName == null || providedCapabilities.contains(capabilityName)) {
                    continue;
                }
                // Externally owned dependencies are runtime/profile bindings
                // and are resolved outside Fabric's peer catalog graph.
                if (isExternallyOwnedDependency(dep)) {
                    continue;
                }
                conflicts.add(new Conflict.DependencyConflict(e.artifact().coordinates(), dep, capabilityName));
                allResolved = false;
            }
        }
        // An aggregate's required children are dependencies too: it cannot run without them (DCP HLD-C2 A.14).
        Set<URI> selectedClaims = new HashSet<>();
        for (CatalogEntry e : entries) {
            if (e.claimDescriptor().claim().identity() != null) {
                selectedClaims.add(e.claimDescriptor().claim().identity().uri());
            }
        }
        for (CatalogEntry e : entries) {
            for (ChildClaim child : e.claimDescriptor().claim().childClaims()) {
                if (child.isRequired() && child.claimUri() != null && !selectedClaims.contains(child.claimUri())) {
                    conflicts.add(new Conflict.ChildClaimConflict(e.artifact().coordinates(), child.claimUri().toString()));
                    allResolved = false;
                }
            }
        }
        // Child references among the selected claims, required or optional, never form a cycle (DCP HLD-C2 A.14).
        Map<URI, String> coordinatesByClaim = new LinkedHashMap<>();
        Map<URI, Set<URI>> childReferences = new LinkedHashMap<>();
        for (CatalogEntry e : entries) {
            if (e.claimDescriptor().claim().identity() == null) continue;
            URI claimUri = e.claimDescriptor().claim().identity().uri();
            coordinatesByClaim.putIfAbsent(claimUri, e.artifact().coordinates());
            Set<URI> children = childReferences.computeIfAbsent(claimUri, ignored -> new LinkedHashSet<>());
            for (ChildClaim child : e.claimDescriptor().claim().childClaims()) {
                if (child.claimUri() != null && selectedClaims.contains(child.claimUri())) children.add(child.claimUri());
            }
        }
        for (List<URI> cycle : StronglyConnectedGroups.of(childReferences).cycles(childReferences)) {
            conflicts.add(new Conflict.ChildClaimCycleConflict(cycle.stream().map(coordinatesByClaim::get).sorted().toList()));
            allResolved = false;
        }
        return allResolved;
    }

    /**
     * Gate: required concerns (from needs, or implied by peer dependencies on a refused concern) are
     * owned by some selected component. A peer dependency implies a refused concern only when it is a need (an optional
     * dependency may go unprovided), its capability name (see {@link #capabilityNameFromDependencyUri}) equals the
     * concern exactly, and it is not externally owned (HLD-unfurl-fabric, Core Flow step 3). Substring matching would let an
     * unrelated dependency such as {@code oidc.identity-provider@v1} demand an owner for a refused
     * {@code identity} concern.
     *
     * @param entries   the entries.
     * @param need      the need (source of explicit refusal expectations).
     * @param conflicts sink for {@link Conflict.RefusalConflict}s.
     * @return true iff all required concerns are owned.
     */
    private boolean checkRefusalAlignment(List<CatalogEntry> entries, Need need, List<Conflict> conflicts) {
        Set<String> concernsOwnedBySelectedComponents = new HashSet<>();
        Set<String> requiredConcerns = new LinkedHashSet<>(need.refusalExpectations());
        for (CatalogEntry e : entries) {
            for (Refusal r : e.claimDescriptor().claim().refusals()) {
                // (c) claim marks redirectTo as required => the responsibility must be owned
                // by another selected component. Today DCP's Refusal record has no `required`
                // field; treat all refusals as composition-relevant only when (a) needs ask
                // for them or (b) another selected component depends on them via 'needs'.
                // Concrete signal: if another component's peer dependency names the refused
                // concern as its capability, treat it as required to fill.
                for (CatalogEntry peer : entries) {
                    if (peer == e || peer.claimDescriptor().claim().dependencies() == null) {
                        continue;
                    }
                    for (String dep : peer.claimDescriptor().claim().dependencies().needs()) {
                        if (dep != null && !dep.isBlank() && !isExternallyOwnedDependency(dep)
                                && r.concern().equals(capabilityNameFromDependencyUri(dep))) {
                            requiredConcerns.add(r.concern());
                        }
                    }
                }
            }
            for (Offer o : e.claimDescriptor().claim().offers()) {
                concernsOwnedBySelectedComponents.add(o.capability());
            }
        }
        boolean aligned = true;
        for (String concern : requiredConcerns) {
            if (!concernsOwnedBySelectedComponents.contains(concern)) {
                conflicts.add(new Conflict.RefusalConflict(concern));
                aligned = false;
            }
        }
        return aligned;
    }

    /**
     * Gate: each capability with a binding preference is offered by a provider supporting that mode.
     *
     * @param entries   the entries.
     * @param need      the need (source of binding preferences).
     * @param conflicts sink for {@link Conflict.BindingConflict}s.
     * @return true iff all binding preferences are compatible.
     */
    private boolean checkBindingCompatibility(List<CatalogEntry> entries, Need need, List<Conflict> conflicts) {
        boolean compatible = true;
        for (CatalogEntry e : entries) {
            for (Offer o : e.claimDescriptor().claim().offers()) {
                BindingMode preferred = need.bindingPreferences().get(o.capability());
                if (preferred == null) {
                    continue;
                }
                Set<BindingMode> supported = e.metadata().binding().supportedModes();
                if (!supported.contains(preferred)) {
                    conflicts.add(new Conflict.BindingConflict(o.capability(),
                            preferred.name(), supported.toString()));
                    compatible = false;
                }
            }
        }
        return compatible;
    }

    /**
     * Whether any entry offers the required capability at a satisfying version.
     *
     * @param entries the entries.
     * @param req     the capability requirement.
     * @return true iff a matching offer exists.
     */
    private static boolean hasMatchingOffer(List<CatalogEntry> entries, CapabilityRequirement req) {
        for (CatalogEntry e : entries) {
            for (Offer o : e.claimDescriptor().claim().offers()) {
                if (CapabilityOfferMatcher.matches(o, req)) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Whether any entry offers the required capability at a satisfying version before detail matching.
     *
     * @param entries the entries.
     * @param req     the capability requirement.
     * @return true iff a name/version-matching offer exists.
     */
    private static boolean hasVersionMatchingOffer(List<CatalogEntry> entries, CapabilityRequirement req) {
        for (CatalogEntry e : entries) {
            for (Offer o : e.claimDescriptor().claim().offers()) {
                if (CapabilityOfferMatcher.matchesNameAndVersion(o, req)) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * The first observed version of a capability across entries (for conflict messages).
     *
     * @param entries    the entries.
     * @param capability the capability name.
     * @return the first seen version, or null when no entry offers the capability at all.
     */
    private static String firstSeenVersion(List<CatalogEntry> entries, String capability) {
        for (CatalogEntry e : entries) {
            for (Offer o : e.claimDescriptor().claim().offers()) {
                if (capability.equals(o.capability())) {
                    return o.version();
                }
            }
        }
        return null;
    }

    /**
     * Extract the capability/scheme name from a dependency URI by stripping the {@code @version} suffix
     * and any {@code ?query} parameters. Delegates to DCP's {@link com.unfurl.dcp.claim.Dependencies#capabilityOf}, which
     * DCP's claim validator also uses, so Fabric and the protocol library agree on what a dependency names.
     *
     * @param dep the dependency URI string.
     * @return the capability name, or null if blank.
     */
    public static String capabilityNameFromDependencyUri(String dep) {
        return com.unfurl.dcp.claim.Dependencies.capabilityOf(dep);
    }

    /**
     * Strategy helper: identifies runtime/profile dependencies whose owner marker places resolution
     * outside the peer catalog graph while preserving them in the claim for deployment binding.
     * Delegates to DCP's {@link com.unfurl.dcp.claim.Dependencies#isExternallyOwned}, the single rule
     * in-process hosts also apply to {@code owner=host} needs.
     *
     * @param dep the raw DCP dependency URI.
     * @return true when Fabric should not require a selected catalog entry to offer the dependency.
     */
    public static boolean isExternallyOwnedDependency(String dep) {
        return com.unfurl.dcp.claim.Dependencies.isExternallyOwned(dep);
    }
}
