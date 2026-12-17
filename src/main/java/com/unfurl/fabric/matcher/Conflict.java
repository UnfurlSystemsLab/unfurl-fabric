package com.unfurl.fabric.matcher;

import java.util.List;

/**
 * Structured description of why a candidate composition was rejected as invalid.
 * Carries enough detail for {@code fabric explain} and {@code fabric explain-rejection}
 * to surface the root cause to operators.
 *
 * <p>Pattern: <b>sealed interface as a sum type</b>; each permitted record is one conflict variant with
 * a self-describing {@code detail}.
 */
public sealed interface Conflict
        permits Conflict.MissingCapabilityConflict,
                Conflict.VersionConflict,
                Conflict.OfferDetailConflict,
                Conflict.ArtifactConflict,
                Conflict.RefusalConflict,
                Conflict.BindingConflict,
                Conflict.DependencyConflict,
                Conflict.ChildClaimConflict,
                Conflict.ChildClaimCycleConflict,
                Conflict.IdentityConflict,
                Conflict.IdentityUnsupportedConflict {

    /** @return the human-readable explanation of the conflict. */
    String detail();

    /**
     * A capability the needs require is not offered by any selected component at any version. Distinct from
     * {@link VersionConflict}, where the capability is offered but at a version outside the requested range.
     *
     * @param capability     the required capability.
     * @param requestedRange the requested version range.
     * @param detail         human-readable explanation.
     */
    record MissingCapabilityConflict(String capability, String requestedRange, String detail) implements Conflict {
        /** Convenience constructor deriving the detail message. */
        public MissingCapabilityConflict(String capability, String requestedRange) {
            this(capability, requestedRange,
                    "the needs require " + capability + " " + requestedRange + ", but no selected component offers "
                            + capability + "; add a component that offers it, or remove it from the needs");
        }
    }

    /**
     * A selected component offers a required capability, but at a version outside the requested range.
     *
     * @param capability       the required capability.
     * @param requestedRange   the requested version range.
     * @param availableVersion the version the selected component offers.
     * @param detail           human-readable explanation.
     */
    record VersionConflict(String capability, String requestedRange, String availableVersion, String detail)
            implements Conflict {
        /** Convenience constructor deriving the detail message. */
        public VersionConflict(String capability, String requestedRange, String availableVersion) {
            this(capability, requestedRange, availableVersion,
                    "the needs require " + capability + " " + requestedRange + ", but the selected component offers "
                            + capability + " " + availableVersion
                            + "; change the version range in the needs, or select a component with a matching version");
        }
    }

    /**
     * A required capability version exists, but its DCP offer details do not satisfy the need.
     *
     * @param capability      the required capability.
     * @param requestedRange  the requested version range.
     * @param requiredDetails the DCP offer-detail subset that was required.
     * @param detail          human-readable explanation.
     */
    record OfferDetailConflict(
            String capability,
            String requestedRange,
            java.util.Map<String, Object> requiredDetails,
            String detail
    ) implements Conflict {
        /** Convenience constructor deriving the detail message. */
        public OfferDetailConflict(
                String capability,
                String requestedRange,
                java.util.Map<String, Object> requiredDetails
        ) {
            this(capability, requestedRange, requiredDetails,
                    "no offer of capability " + capability + " satisfies required DCP offer details "
                            + requiredDetails + " within range " + requestedRange);
        }
    }

    /**
     * No selected artifact matched a required artifact constraint.
     *
     * @param group          the constraint's group.
     * @param name           the constraint's name.
     * @param requestedRange the constraint's version range.
     * @param detail         human-readable explanation.
     */
    record ArtifactConflict(String group, String name, String requestedRange, String detail)
            implements Conflict {
        /** Convenience constructor deriving the detail message. */
        public ArtifactConflict(String group, String name, String requestedRange) {
            this(group, name, requestedRange,
                    "no selected artifact " + group + ":" + name + " satisfies range " + requestedRange);
        }
    }

    /**
     * A required concern was not owned by any selected component.
     *
     * @param concern the required concern.
     * @param detail  human-readable explanation.
     */
    record RefusalConflict(String concern, String detail) implements Conflict {
        /** Convenience constructor deriving the detail message. */
        public RefusalConflict(String concern) {
            this(concern, "needs require concern '" + concern + "' but no selected component owns it");
        }
    }

    /**
     * A preferred binding mode was incompatible with the provider's supported modes.
     *
     * @param capability the capability whose binding conflicts.
     * @param preferred  the preferred binding mode.
     * @param available  the provider's supported modes.
     * @param detail     human-readable explanation.
     */
    record BindingConflict(String capability, String preferred, String available, String detail)
            implements Conflict {
        /** Convenience constructor deriving the detail message. */
        public BindingConflict(String capability, String preferred, String available) {
            this(capability, preferred, available,
                    "binding preference " + preferred + " for capability " + capability
                            + " incompatible with available " + available);
        }
    }

    /**
     * A selected component's claim needs a capability that no selected component offers. Fabric selects components
     * only for the capabilities the needs require; it does not add a component to satisfy another component's claim, so
     * the fix is to require the capability in the needs.
     *
     * @param component  coordinates of the component whose claim declares the dependency.
     * @param dependency the unresolved dependency URI, as declared.
     * @param capability the dependency's capability name.
     * @param detail     human-readable explanation.
     */
    /**
     * A selected aggregate's required child (DCP HLD-C2 A.14, {@code child_claims}) is not selected: the aggregate cannot
     * run without it. An optional child is never required, so it is never this conflict.
     *
     * @param aggregate coordinates of the aggregate whose claim names the child.
     * @param child     the child's claim URI, as the aggregate names it.
     * @param detail    human-readable explanation.
     */
    record ChildClaimConflict(String aggregate, String child, String detail) implements Conflict {
        /** Convenience constructor deriving the detail message. */
        public ChildClaimConflict(String aggregate, String child) {
            this(aggregate, child, aggregate + " requires child " + child
                    + ", which no selected component provides; select the component whose claim is " + child);
        }
    }

    /**
     * Selected claims name each other as children (DCP HLD-C2 A.14), required or optional, so an aggregate would contain
     * itself: for example A names B and B names A. A single claim cannot show this; the composer refuses it.
     *
     * @param components coordinates of every selected component in the cycle, sorted.
     * @param detail     human-readable explanation.
     */
    record ChildClaimCycleConflict(List<String> components, String detail) implements Conflict {
        /** Compact constructor: freezes the members. */
        public ChildClaimCycleConflict {
            components = components == null ? List.of() : List.copyOf(components);
        }

        /** Convenience constructor deriving the detail message. */
        public ChildClaimCycleConflict(List<String> components) {
            this(components, String.join(", ", components)
                    + " name each other as children, so an aggregate would contain itself; remove a child reference to break the cycle");
        }
    }

    /**
     * More than one selected component claims one identity (DCP HLD-C2 A.2, one component per identity): their claims
     * share an {@code identity.uri}, whatever their versions or artifacts. They are the same provider, so every contract
     * naming it would be ambiguous and a host refuses the second. It is a conflict, never resolved by choosing between
     * them: the operator keeps one.
     *
     * @param identityUri the shared {@code identity.uri}.
     * @param components  every selected component that claims it, as {@code coordinates (sha256:<12 hex>)}, sorted.
     * @param detail      human-readable explanation.
     */
    record IdentityConflict(String identityUri, List<String> components, String detail) implements Conflict {
        /** The code this conflict carries wherever it is reported: compile reasons, intent refusals and warnings. */
        public static final String CODE = "COMPONENT_IDENTITY_AMBIGUOUS";

        /** Compact constructor: freezes the members. */
        public IdentityConflict {
            components = components == null ? List.of() : List.copyOf(components);
        }

        /** Convenience constructor deriving the detail message. */
        public IdentityConflict(String identityUri, List<String> components) {
            this(identityUri, components, identityUri + " is claimed by more than one selected component: "
                    + String.join(", ", components) + "; a composition holds one component per identity, so every"
                    + " contract naming it would be ambiguous; remove or replace all but one");
        }
    }

    /**
     * Identity is in the composition, but a selected component cannot take the identity path (HLD-needs-driven-identity
     * §2a): its authentication port accepts neither {@code JWT} nor {@code OIDC}, or it accepts one but its claim does not
     * depend on {@code identity-context}, so it would get no audience. Root CLAUDE.md rule 6 forbids running it
     * unauthenticated while identity is in the contract, so the candidate is refused before it is signed.
     *
     * @param component the component's coordinates.
     * @param problem   why it cannot take the identity path, ending with the fix.
     * @param detail    human-readable explanation.
     */
    record IdentityUnsupportedConflict(String component, String problem, String detail) implements Conflict {
        /** The code this conflict carries wherever it is reported. */
        public static final String CODE = "IDENTITY_UNSUPPORTED";

        /** Convenience constructor deriving the detail message. */
        public IdentityUnsupportedConflict(String component, String problem) {
            this(component, problem, component + " cannot take the identity path while identity-context is in the"
                    + " composition: " + problem);
        }
    }

    record DependencyConflict(String component, String dependency, String capability, String detail)
            implements Conflict {
        /** Convenience constructor deriving the detail message. */
        public DependencyConflict(String component, String dependency, String capability) {
            this(component, dependency, capability,
                    component + " needs " + dependency + ", but no selected component offers " + capability
                            + "; add " + capability + " to the needs' requiredCapabilities so a provider is selected");
        }
    }
}
