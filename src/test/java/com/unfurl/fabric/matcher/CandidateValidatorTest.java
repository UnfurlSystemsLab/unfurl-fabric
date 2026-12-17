package com.unfurl.fabric.matcher;

import com.unfurl.dcp.claim.AuthenticationMode;
import com.unfurl.dcp.claim.AuthenticationPort;
import com.unfurl.dcp.claim.Claim;
import com.unfurl.dcp.claim.Dependencies;
import com.unfurl.dcp.claim.IntegrationPorts;
import com.unfurl.fabric.catalog.ClaimDescriptor;
import com.unfurl.fabric.catalog.CatalogEntry;
import com.unfurl.fabric.needs.ArtifactConstraint;
import com.unfurl.fabric.needs.ArtifactVersionRange;
import com.unfurl.fabric.needs.CapabilityRequirement;
import com.unfurl.fabric.needs.Need;
import com.unfurl.fabric.testing.FabricTestFixtures;
import com.unfurl.substrate.api.BindingMode;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class CandidateValidatorTest {
    private final CandidateValidator validator = new CandidateValidator();

    @Test
    void validCandidatePassesAllGates() {
        CatalogEntry entry = FabricTestFixtures.entry("storage-s3", "storage.put");
        Need need = Need.ofRequiredCapabilities(CapabilityRequirement.requiredOf("storage.put", "^1"));

        CandidateValidity validity = validator.validate(List.of(entry), need);

        assertThat(validity.isValid()).isTrue();
        assertThat(validity.conflicts()).isEmpty();
    }

    /**
     * One component per identity (DCP HLD-C2 A.2): two selected components whose claims share an identity, here one
     * component and a launcher carrying its claim under other coordinates and bytes, fail the gate with one conflict that
     * names the identity and both, told apart by artifact hash; the typed reason carries COMPONENT_IDENTITY_AMBIGUOUS.
     */
    @Test
    void twoComponentsOfOneIdentityAreAConflict() {
        CatalogEntry foundry = FabricTestFixtures.entry("foundry", "agent.run");
        CatalogEntry launcher = new CatalogEntry(
                new com.unfurl.fabric.artifact.ArtifactDescriptor("com.unfurl:foundry-launcher:1.0.0", "jar", "test",
                        "sha256:" + "b".repeat(64), null),
                foundry.claimDescriptor(), foundry.metadata(), null);
        CatalogEntry storage = FabricTestFixtures.entry("storage-s3", "storage.put");
        Need need = Need.ofRequiredCapabilities(CapabilityRequirement.requiredOf("agent.run", "^1"));

        CandidateValidity validity = validator.validate(List.of(foundry, storage, launcher), need);

        assertThat(validity.isValid()).isFalse();
        assertThat(validity.identitiesUnique()).isFalse();
        assertThat(validity.conflicts()).filteredOn(Conflict.IdentityConflict.class::isInstance).singleElement()
                .satisfies(conflict -> {
                    Conflict.IdentityConflict identity = (Conflict.IdentityConflict) conflict;
                    assertThat(identity.identityUri()).isEqualTo("urn:unfurl:test:foundry");
                    assertThat(identity.components()).hasSize(2)
                            .anySatisfy(component -> assertThat(component).startsWith("com.unfurl:foundry:1.0.0 (sha256:"))
                            .contains("com.unfurl:foundry-launcher:1.0.0 (sha256:bbbbbbbbbbbb)");
                    assertThat(identity.detail()).contains("one component per identity").contains("remove or replace all but one");
                });
        assertThat(NoMatchExplanation.draftCauses(validity.conflicts()))
                .anySatisfy(reason -> assertThat(reason.reasonCode()).isEqualTo("COMPONENT_IDENTITY_AMBIGUOUS"));
        assertThat(validator.validate(List.of(foundry, storage), need).identitiesUnique())
                .as("different identities pass the gate").isTrue();
        CatalogEntry alias = new CatalogEntry(foundry.artifact(), foundry.claimDescriptor(), foundry.metadata(), null);
        assertThat(validator.validate(List.of(foundry, alias), need).identitiesUnique())
                .as("one artifact selected under two catalog names is one component").isTrue();
    }

    @Test
    void requiredCapabilitiesAndArtifactConstraintsAreValidityGates() {
        CatalogEntry entry = FabricTestFixtures.entry("storage-s3", "storage.put");
        Need need = new Need(
                List.of(CapabilityRequirement.requiredOf("storage.put", "^2")),
                List.of(),
                List.of(new ArtifactConstraint("com.unfurl", "storage-s3", new ArtifactVersionRange("^2"))),
                Set.of(),
                null,
                Map.of());

        CandidateValidity validity = validator.validate(List.of(entry), need);

        assertThat(validity.isValid()).isFalse();
        assertThat(validity.conflicts()).anyMatch(Conflict.VersionConflict.class::isInstance);
        assertThat(validity.conflicts()).anyMatch(Conflict.ArtifactConflict.class::isInstance);
    }

    /**
     * A needed capability that no selected component offers at all (a Studio draft without the identity provider, for
     * example) is reported as missing with its fix, not as a version conflict against a version that does not exist.
     */
    @Test
    void neededCapabilityThatNothingSelectedOffersIsMissing() {
        CatalogEntry entry = FabricTestFixtures.entry("storage-s3", "storage.put");
        Need need = Need.ofRequiredCapabilities(CapabilityRequirement.requiredOf("storage.put", "^1"),
                CapabilityRequirement.requiredOf("identity-context", "^1"));

        CandidateValidity validity = validator.validate(List.of(entry), need);

        assertThat(validity.isValid()).isFalse();
        assertThat(validity.conflicts()).singleElement().isInstanceOfSatisfying(Conflict.MissingCapabilityConflict.class,
                conflict -> assertThat(conflict.detail()).isEqualTo("the needs require identity-context ^1, but no selected "
                        + "component offers identity-context; add a component that offers it, or remove it from the needs"));
    }

    @Test
    void requiredOfferDetailsAreValidityGate() {
        CatalogEntry simpleAgent = FabricTestFixtures.entryWithOfferDetails(
                "foundry-simple",
                "agent.run",
                Map.of("execution_modes", List.of("simple")));
        Need need = Need.ofRequiredCapabilities(CapabilityRequirement.requiredOf(
                "agent.run",
                "^1",
                Map.of("execution_modes", List.of("harness"))));

        CandidateValidity validity = validator.validate(List.of(simpleAgent), need);

        assertThat(validity.isValid()).isFalse();
        assertThat(validity.conflicts()).anyMatch(Conflict.OfferDetailConflict.class::isInstance);
    }

    @Test
    void bindingPreferenceIsGateNotScoreDimension() {
        CatalogEntry entry = FabricTestFixtures.entry(
                "storage-s3", "storage.put", "1.0.0", "com.unfurl", "Unfurl",
                com.unfurl.dcp.claim.Stability.STABLE,
                com.unfurl.fabric.catalog.LifecycleStatus.ACTIVE,
                Set.of(BindingMode.IN_PROCESS), null, List.of());
        Need need = new Need(
                List.of(CapabilityRequirement.requiredOf("storage.put", "^1")),
                List.of(),
                List.of(),
                Set.of(),
                null,
                Map.of("storage.put", BindingMode.REMOTE_HTTP));

        CandidateValidity validity = validator.validate(List.of(entry), need);

        assertThat(validity.isValid()).isFalse();
        assertThat(validity.bindingsCompatible()).isFalse();
        assertThat(validity.conflicts()).anyMatch(Conflict.BindingConflict.class::isInstance);
    }

    @Test
    void unresolvedRequiredDependencyIsGateButExternallyOwnedDependenciesAreExternal() {
        CatalogEntry unresolved = FabricTestFixtures.entry(
                "storage-s3", "storage.put", "1.0.0", "com.unfurl", "Unfurl",
                com.unfurl.dcp.claim.Stability.STABLE,
                com.unfurl.fabric.catalog.LifecycleStatus.ACTIVE,
                Set.of(BindingMode.IN_PROCESS), new Dependencies(List.of("identity.validate@1")), List.of());
        CatalogEntry customerControlled = FabricTestFixtures.entry(
                "storage-s3", "storage.put", "1.0.0", "com.unfurl", "Unfurl",
                com.unfurl.dcp.claim.Stability.STABLE,
                com.unfurl.fabric.catalog.LifecycleStatus.ACTIVE,
                Set.of(BindingMode.IN_PROCESS),
                new Dependencies(List.of("identity.validate@1?owner=customer-controlled")), List.of());
        CatalogEntry hostOwned = FabricTestFixtures.entry(
                "storage-s3", "storage.put", "1.0.0", "com.unfurl", "Unfurl",
                com.unfurl.dcp.claim.Stability.STABLE,
                com.unfurl.fabric.catalog.LifecycleStatus.ACTIVE,
                Set.of(BindingMode.IN_PROCESS),
                new Dependencies(List.of("spring-ai.chat-client@1?owner=host")), List.of());
        CatalogEntry fabricOwned = FabricTestFixtures.entry(
                "storage-s3", "storage.put", "1.0.0", "com.unfurl", "Unfurl",
                com.unfurl.dcp.claim.Stability.STABLE,
                com.unfurl.fabric.catalog.LifecycleStatus.ACTIVE,
                Set.of(BindingMode.IN_PROCESS),
                new Dependencies(List.of("fabric.authoring.delegate@1?owner=fabric")), List.of());
        CatalogEntry customerIdpOwned = FabricTestFixtures.entry(
                "storage-s3", "storage.put", "1.0.0", "com.unfurl", "Unfurl",
                com.unfurl.dcp.claim.Stability.STABLE,
                com.unfurl.fabric.catalog.LifecycleStatus.ACTIVE,
                Set.of(BindingMode.IN_PROCESS),
                new Dependencies(List.of("identity-context@v1?owner=customer-idp")), List.of());
        CatalogEntry customerAuditOwned = FabricTestFixtures.entry(
                "storage-s3", "storage.put", "1.0.0", "com.unfurl", "Unfurl",
                com.unfurl.dcp.claim.Stability.STABLE,
                com.unfurl.fabric.catalog.LifecycleStatus.ACTIVE,
                Set.of(BindingMode.IN_PROCESS),
                new Dependencies(List.of("audit-sink@v1?owner=customer-audit-store")), List.of());
        Need need = Need.ofRequiredCapabilities(CapabilityRequirement.requiredOf("storage.put", "^1"));

        assertThat(validator.validate(List.of(unresolved), need).isValid()).isFalse();
        assertThat(validator.validate(List.of(customerControlled), need).isValid()).isTrue();
        assertThat(validator.validate(List.of(hostOwned), need).isValid()).isTrue();
        assertThat(validator.validate(List.of(fabricOwned), need).isValid()).isTrue();
        assertThat(validator.validate(List.of(customerIdpOwned), need).isValid()).isTrue();
        assertThat(validator.validate(List.of(customerAuditOwned), need).isValid()).isTrue();
    }

    /**
     * An optional dependency never gates (HLD-unfurl-fabric, Core Flow step 3): Flow's optional agent.run leaves a
     * Flow-only composition valid, reported as unprovided; with Foundry selected it is provided and nothing is reported.
     * The same dependency as a need still gates.
     */
    @Test
    void optionalDependencyIsSatisfiedByAbsenceAndReportedWhenUnprovided() {
        String agent = "agent.run@v1?transport=dcp";
        CatalogEntry flow = FabricTestFixtures.entry(
                "unfurl-flow", "workflow.execute", "1.0.0", "com.unfurl", "Unfurl",
                com.unfurl.dcp.claim.Stability.STABLE,
                com.unfurl.fabric.catalog.LifecycleStatus.ACTIVE,
                Set.of(BindingMode.IN_PROCESS),
                new Dependencies(List.of("workflow.contract.signed@v1?owner=fabric"), List.of(agent)), List.of());
        CatalogEntry requiresFoundry = FabricTestFixtures.entry(
                "unfurl-flow", "workflow.execute", "1.0.0", "com.unfurl", "Unfurl",
                com.unfurl.dcp.claim.Stability.STABLE,
                com.unfurl.fabric.catalog.LifecycleStatus.ACTIVE,
                Set.of(BindingMode.IN_PROCESS),
                new Dependencies(List.of(agent)), List.of());
        CatalogEntry foundry = FabricTestFixtures.entry("unfurl-foundry", "agent.run");
        Need workflowOnly = Need.ofRequiredCapabilities(CapabilityRequirement.requiredOf("workflow.execute", "^1"));

        CandidateValidity alone = validator.validate(List.of(flow), workflowOnly);

        assertThat(alone.isValid()).isTrue();
        assertThat(alone.conflicts()).isEmpty();
        assertThat(OptionalDependencies.unprovided(List.of(flow)))
                .containsExactly(new OptionalDependencies.Unprovided("com.unfurl:unfurl-flow:1.0.0", agent, "agent.run"));
        assertThat(OptionalDependencies.unprovided(List.of(flow, foundry))).isEmpty();
        assertThat(validator.validate(List.of(requiresFoundry), workflowOnly).isValid()).isFalse();
    }

    /** An externally owned optional dependency is bound by the host, so it is never reported as unprovided. */
    @Test
    void externallyOwnedOptionalDependencyIsNotReported() {
        CatalogEntry entry = FabricTestFixtures.entry(
                "storage-s3", "storage.put", "1.0.0", "com.unfurl", "Unfurl",
                com.unfurl.dcp.claim.Stability.STABLE,
                com.unfurl.fabric.catalog.LifecycleStatus.ACTIVE,
                Set.of(BindingMode.IN_PROCESS),
                new Dependencies(List.of(), List.of("audit-sink@v1?owner=customer-audit-store")), List.of());

        assertThat(OptionalDependencies.unprovided(List.of(entry))).isEmpty();
    }

    @Test
    void substrateDependenciesAreDerivedNotComponentGates() {
        CatalogEntry entry = FabricTestFixtures.entry(
                "storage-s3", "storage.put", "1.0.0", "com.unfurl", "Unfurl",
                com.unfurl.dcp.claim.Stability.STABLE,
                com.unfurl.fabric.catalog.LifecycleStatus.ACTIVE,
                Set.of(BindingMode.IN_PROCESS),
                new Dependencies(List.of("object-store@^1?substrate=true")),
                List.of());
        Need need = Need.ofRequiredCapabilities(CapabilityRequirement.requiredOf("storage.put", "^1"));

        CandidateValidity validity = validator.validate(List.of(entry), need);

        assertThat(validity.isValid()).isTrue();
        assertThat(validity.conflicts()).isEmpty();
    }

    /**
     * Identity coverage (HLD-needs-driven-identity §2a), with identity in the composition: a component whose authentication
     * port accepts neither JWT nor OIDC cannot take the identity path, so the candidate is refused with IDENTITY_UNSUPPORTED
     * naming it. Without identity-context in the composition the same component is valid (the trusted-network path).
     */
    @Test
    void identityRefusesAComponentThatCannotVerifyTokens() {
        CatalogEntry keycloak = FabricTestFixtures.entry("keycloak", "identity-context");
        CatalogEntry prometheus = withAuthentication(FabricTestFixtures.entry("prometheus", "metrics-store"), List.of(),
                List.of());
        Need withIdentity = Need.ofRequiredCapabilities(CapabilityRequirement.requiredOf("metrics-store", "^1"),
                CapabilityRequirement.requiredOf("identity-context", "^1"));

        CandidateValidity validity = validator.validate(List.of(keycloak, prometheus), withIdentity);

        assertThat(validity.isValid()).isFalse();
        assertThat(validity.identityCovered()).isFalse();
        assertThat(validity.conflicts()).filteredOn(Conflict.IdentityUnsupportedConflict.class::isInstance).singleElement()
                .satisfies(conflict -> {
                    Conflict.IdentityUnsupportedConflict unsupported = (Conflict.IdentityUnsupportedConflict) conflict;
                    assertThat(unsupported.component()).isEqualTo("com.unfurl:prometheus:1.0.0");
                    assertThat(unsupported.detail()).contains("neither JWT nor OIDC").contains("authenticating gateway");
                });
        assertThat(NoMatchExplanation.draftCauses(validity.conflicts())).anySatisfy(reason -> {
            assertThat(reason.reasonCode()).isEqualTo("IDENTITY_UNSUPPORTED");
            assertThat(reason.componentCoordinates()).isEqualTo("com.unfurl:prometheus:1.0.0");
        });

        CandidateValidity withoutIdentity = validator.validate(List.of(prometheus),
                Need.ofRequiredCapabilities(CapabilityRequirement.requiredOf("metrics-store", "^1")));
        assertThat(withoutIdentity.isValid()).as("no identity-context: the trusted-network path").isTrue();
        assertThat(withoutIdentity.identityCovered()).isTrue();
    }

    /** A component that verifies tokens and depends on identity-context is a protected service and passes, in both paths. */
    @Test
    void tokenVerifyingComponentWithIdentityDependencyPasses() {
        CatalogEntry keycloak = FabricTestFixtures.entry("keycloak", "identity-context");
        CatalogEntry grafana = withAuthentication(FabricTestFixtures.entry("grafana", "observability-dashboard"),
                List.of(AuthenticationMode.OIDC, AuthenticationMode.JWT),
                List.of("identity-context@v1?protocol=oauth2&owner=customer-idp"));
        Need need = Need.ofRequiredCapabilities(CapabilityRequirement.requiredOf("observability-dashboard", "^1"),
                CapabilityRequirement.requiredOf("identity-context", "^1"));

        assertThat(validator.validate(List.of(keycloak, grafana), need).isValid()).isTrue();
        assertThat(validator.validate(List.of(grafana), Need.ofRequiredCapabilities(
                CapabilityRequirement.requiredOf("observability-dashboard", "^1"))).isValid()).isTrue();
    }

    /** Accepting JWT without depending on identity-context would leave the component without an audience: refused. */
    @Test
    void tokenVerifyingComponentWithoutIdentityDependencyIsRefused() {
        CatalogEntry keycloak = FabricTestFixtures.entry("keycloak", "identity-context");
        CatalogEntry collector = withAuthentication(FabricTestFixtures.entry("otel-collector", "telemetry-collector"),
                List.of(AuthenticationMode.JWT), List.of());

        CandidateValidity validity = validator.validate(List.of(keycloak, collector), Need.ofRequiredCapabilities(
                CapabilityRequirement.requiredOf("telemetry-collector", "^1"),
                CapabilityRequirement.requiredOf("identity-context", "^1")));

        assertThat(validity.identityCovered()).isFalse();
        assertThat(validity.conflicts()).filteredOn(Conflict.IdentityUnsupportedConflict.class::isInstance).singleElement()
                .satisfies(conflict -> assertThat(conflict.detail()).contains("does not depend on identity-context"));
    }

    /** A component without an authentication port (a hosted component, a JDBC database) is not checked. */
    @Test
    void componentWithoutAuthenticationPortIsNotChecked() {
        CatalogEntry keycloak = FabricTestFixtures.entry("keycloak", "identity-context");
        CatalogEntry postgres = FabricTestFixtures.entry("postgresql", "relational-database");

        CandidateValidity validity = validator.validate(List.of(keycloak, postgres), Need.ofRequiredCapabilities(
                CapabilityRequirement.requiredOf("relational-database", "^1"),
                CapabilityRequirement.requiredOf("identity-context", "^1")));

        assertThat(validity.isValid()).isTrue();
        assertThat(validity.identityCovered()).isTrue();
    }

    /**
     * Fixture helper: copies an entry with an authentication port accepting {@code modes} and the given optional
     * dependencies, keeping its artifact, needs and metadata.
     */
    private static CatalogEntry withAuthentication(CatalogEntry entry, List<AuthenticationMode> modes,
                                                   List<String> optional) {
        Claim c = entry.claimDescriptor().claim();
        List<String> needs = c.dependencies() == null ? List.of() : c.dependencies().needs();
        Claim claim = new Claim(c.identity(), c.domain(), c.refusals(), new Dependencies(needs, optional), c.offers(),
                c.conflictResolution(), c.negotiationSurface(),
                new IntegrationPorts(Map.of(), new AuthenticationPort(false, modes, "test"), null, null, null, null),
                c.faults(), c.metadata());
        return new CatalogEntry(entry.artifact(), new ClaimDescriptor(claim, entry.claimDescriptor().claimHash()),
                entry.metadata(), null);
    }
}
