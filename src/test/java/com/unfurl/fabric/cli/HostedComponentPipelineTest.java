package com.unfurl.fabric.cli;

import com.unfurl.dcp.contract.CompositionContract;
import com.unfurl.dcp.contract.Party;
import com.unfurl.deployment.domain.ComponentHost;
import com.unfurl.fabric.catalog.CatalogEntry;
import com.unfurl.fabric.catalog.CatalogScanReport;
import com.unfurl.fabric.catalog.CatalogScanner;
import com.unfurl.fabric.catalog.SkippedEntry;
import com.unfurl.fabric.compile.ContractCompiler;
import com.unfurl.fabric.compiler.CompiledContract;
import com.unfurl.fabric.matcher.CandidateScore;
import com.unfurl.fabric.matcher.CompositionCandidate;
import com.unfurl.fabric.needs.CapabilityRequirement;
import com.unfurl.fabric.needs.Need;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.OutputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Tests Fabric's hosted-component pipeline (HLD-in-process-component-hosting §3–§5) on real jars: scan indexes
 * companions and refuses unresolvable ones, deployment resolution places the hosted component on the host, and compile
 * names the host as consumer, pins the companions, and refuses a pinned jar that shadows the host's shared API.
 */
class HostedComponentPipelineTest {
    private static final String SHAPE = "com.unfurl.foundry.substrate.offers.ToolCapabilityRegistrar";
    private static final String HOST = "com.example:agent-host:1.0.0";
    private static final String HOSTED = "com.example:broker-adapter:1.0.0";
    private static final String COMPANION = "com.example:broker-http:1.0.0";

    @TempDir Path catalog;

    /** The hosted component is placed on the only candidate host, names it as consumer and pins its companion. */
    @Test
    void placesTheHostedComponentAndPinsItsCompanions() throws Exception {
        writeHost();
        writeHosted(List.of(COMPANION));
        Path companion = companion("broker-http-1.0.0.jar", COMPANION, Map.of("com/example/http/Client.class", new byte[]{1}));
        Files.copy(companion, catalog.resolve("broker-http-copy.jar"));

        CatalogScanReport scan = new CatalogScanner().scan(catalog);
        assertThat(scan.catalog().entries()).hasSize(2);
        assertThat(scan.catalog().companions()).containsOnlyKeys(COMPANION);
        assertThat(scan.catalog().companions().get(COMPANION).copies()).hasSize(2);
        assertThat(scan.skippedEntries()).isEmpty();

        CompiledContract compiled = CliSupport.compileCandidate(candidate(scan.catalog().entries()), need(), "EXACT").contract();

        assertThat(compiled.bindingPlan().entries()).filteredOn(entry -> entry.componentId().equals(HOSTED))
                .extracting(entry -> entry.host()).containsOnly(Optional.of(new ComponentHost.InternalHost(HOST)));
        CompositionContract hosted = child(compiled, "broker.read");
        assertThat(hosted.parties().consumer()).isEqualTo(new Party(URI.create("urn:example:agent-host"), "1.0.0"));
        assertThat(hosted.metadata().extensions().get(ContractCompiler.EXT_COMPANION_ARTIFACTS)).isEqualTo(List.of(Map.of(
                "coordinates", COMPANION, "sha256", scan.catalog().companions().get(COMPANION).sha256())));
        CompositionContract hostEdge = child(compiled, "agent.run");
        assertThat(hostEdge.parties().consumer()).isNotEqualTo(hosted.parties().consumer());
        assertThat(hostEdge.metadata().extensions()).doesNotContainKey(ContractCompiler.EXT_COMPANION_ARTIFACTS);

        // verify --catalog: a pinned companion rebuilt with other bytes, or removed, is drift (§10).
        var drift = new com.unfurl.fabric.verify.CatalogDriftChecker();
        assertThat(drift.check(compiled, scan.catalog()).clean()).isTrue();
        Files.delete(catalog.resolve("broker-http-copy.jar"));
        companion("broker-http-1.0.0.jar", COMPANION, Map.of("com/example/http/Client.class", new byte[]{2}));
        assertThat(drift.check(compiled, new CatalogScanner().scan(catalog).catalog()).hashDrifts())
                .extracting(com.unfurl.fabric.verify.CatalogDriftReport.DriftEntry::coordinates).containsExactly(COMPANION);
        Files.delete(catalog.resolve("broker-http-1.0.0.jar"));
        assertThat(drift.check(compiled, new CatalogScanner().scan(catalog).catalog()).missingFromCatalog())
                .extracting(com.unfurl.fabric.verify.CatalogDriftReport.MissingEntry::coordinates).contains(COMPANION);
    }

    /** Different bytes under one companion's coordinates, or a missing companion, make the hosted entry unselectable. */
    @Test
    void refusesConflictingAndMissingCompanions(@TempDir Path work) throws Exception {
        writeHost();
        writeHosted(List.of(COMPANION, "com.example:absent:1.0.0"));
        companion("broker-http-a.jar", COMPANION, Map.of("a.txt", new byte[]{1}));
        companion("broker-http-b.jar", COMPANION, Map.of("a.txt", new byte[]{2}));

        CatalogScanReport scan = new CatalogScanner().scan(catalog);

        assertThat(scan.catalog().entries()).extracting(entry -> entry.artifact().coordinates()).containsExactly(HOST);
        assertThat(scan.catalog().companions()).doesNotContainKey(COMPANION);
        assertThat(scan.skippedEntries()).singleElement().satisfies(skip -> {
            assertThat(skip.reason()).isEqualTo(SkippedEntry.SkipReason.COMPANION_UNRESOLVED);
            assertThat(skip.detail()).startsWith("CATALOG_COMPANION_CONFLICT: " + COMPANION + " has different bytes in ")
                    .contains("broker-http-a.jar", "broker-http-b.jar");
        });

        Files.delete(catalog.resolve("broker-http-b.jar"));
        assertThat(new CatalogScanner().scan(catalog).skippedEntries()).singleElement()
                .satisfies(skip -> assertThat(skip.detail()).isEqualTo("CATALOG_COMPANION_MISSING: the catalog has no companion com.example:absent:1.0.0"));

        // plan says why the hosted component is not a candidate (HLD-in-process-component-hosting §10).
        Path needs = Files.writeString(work.resolve("needs.yaml"),
                "requiredCapabilities:\n  - capability: agent.run\n    capabilityVersion: ^1\n");
        var plan = CliTestFixtures.run("plan", "--catalog", catalog.toString(), "--needs", needs.toString());
        assertThat(plan.stdout()).contains("companions missing: broker-adapter.jar CATALOG_COMPANION_MISSING: the catalog has no "
                + "companion com.example:absent:1.0.0");
    }

    /** A manifest-less jar needs exactly one pom.properties to be a companion candidate. */
    @Test
    void reportsJarsThatAreNotCompanionCandidates() throws Exception {
        writeJar(catalog.resolve("plain.jar"), Map.of("x.txt", new byte[]{1}));
        Map<String, byte[]> shaded = new LinkedHashMap<>();
        shaded.put("META-INF/maven/a/one/pom.properties", pom("a", "one", "1").getBytes(StandardCharsets.UTF_8));
        shaded.put("META-INF/maven/b/two/pom.properties", pom("b", "two", "1").getBytes(StandardCharsets.UTF_8));
        writeJar(catalog.resolve("shaded.jar"), shaded);

        // Incomplete files count too: one complete plus one incomplete is still two, and a lone incomplete one is refused.
        Map<String, byte[]> halfShaded = new LinkedHashMap<>();
        halfShaded.put("META-INF/maven/a/one/pom.properties", pom("a", "one", "1").getBytes(StandardCharsets.UTF_8));
        halfShaded.put("META-INF/maven/b/two/pom.properties", "groupId=b\nartifactId=two\n".getBytes(StandardCharsets.UTF_8));
        writeJar(catalog.resolve("half-shaded.jar"), halfShaded);
        writeJar(catalog.resolve("incomplete.jar"), Map.of("META-INF/maven/c/three/pom.properties",
                "groupId=c\nartifactId=three\nversion=\n".getBytes(StandardCharsets.UTF_8)));

        CatalogScanReport scan = new CatalogScanner().scan(catalog);

        assertThat(scan.catalog().companions()).isEmpty();
        assertThat(scan.skippedEntries()).extracting(entry -> entry.jarPath().getFileName() + " " + entry.detail())
                .anySatisfy(detail -> assertThat(detail).startsWith("plain.jar").contains("it has 0 pom.properties entries"))
                .anySatisfy(detail -> assertThat(detail).startsWith("shaded.jar").contains("it has 2 pom.properties entries"))
                .anySatisfy(detail -> assertThat(detail).startsWith("half-shaded.jar").contains("it has 2 pom.properties entries"))
                .anySatisfy(detail -> assertThat(detail).startsWith("incomplete.jar")
                        .contains("its pom.properties lacks groupId, artifactId or version"));
    }

    /** A pinned jar with classes in a package the host shares is refused at compile, as the host would at startup. */
    @Test
    void refusesACompanionThatShadowsTheHostsSharedApi() throws Exception {
        writeHost();
        writeHosted(List.of(COMPANION));
        companion("broker-http-1.0.0.jar", COMPANION, Map.of("com/unfurl/dcp/host/Evil.class", new byte[]{1}));

        CatalogScanReport scan = new CatalogScanner().scan(catalog);

        assertThatThrownBy(() -> CliSupport.compileCandidate(candidate(scan.catalog().entries()), need(), "EXACT"))
                .hasMessageContaining("COMPANION_SHADOWS_SHARED_API: " + COMPANION)
                .hasMessageContaining("com/unfurl/dcp/host/Evil.class");
    }

    /**
     * One contract per edge (HLD-in-process-component-hosting §4.1): the broker adapter needs the record store, both
     * placed on the agent host. The store's offer, needed only by the adapter, has one contract naming the adapter as
     * consumer and no root contract; the adapter's offer, asked for by the needs and needed by nobody, keeps its root
     * contract consumed by the host.
     */
    @Test
    void writesOneContractPerEdgeForComponentsOnOneHost() throws Exception {
        writeHost();
        writeHostedNeeding(List.of("record.store@v1"));
        writeStore();

        CatalogScanReport scan = new CatalogScanner().scan(catalog);
        CompiledContract compiled = CliSupport.compileCandidate(candidate(scan.catalog().entries()), need(), "EXACT").contract();

        List<CompositionContract> store = children(compiled, "record.store");
        assertThat(store).singleElement().satisfies(edge -> {
            assertThat(edge.parties().consumer()).isEqualTo(new Party(URI.create("urn:example:broker-adapter"), "1.0.0"));
            assertThat(edge.metadata().extensions().get(ContractCompiler.EXT_NEEDED_BY)).isEqualTo(List.of("urn:example:broker-adapter"));
        });
        assertThat(children(compiled, "broker.read")).singleElement()
                .satisfies(root -> assertThat(root.parties().consumer()).isEqualTo(new Party(URI.create("urn:example:agent-host"), "1.0.0")));
    }

    /**
     * An offer the needs ask for and a component needs has two contracts: the root one consumed by the provider's host
     * and the component edge, with distinct ids and the same {@code neededBy}.
     */
    @Test
    void writesARootContractBesideTheEdgeWhenTheNeedsAskForTheOffer() throws Exception {
        writeHost();
        writeHostedNeeding(List.of("record.store@v1"));
        writeStore();

        CatalogScanReport scan = new CatalogScanner().scan(catalog);
        Need need = Need.ofRequiredCapabilities(CapabilityRequirement.requiredOf("broker.read", "^1"),
                CapabilityRequirement.requiredOf("record.store", "^1"));
        CompiledContract compiled = CliSupport.compileCandidate(candidate(scan.catalog().entries()), need, "EXACT").contract();

        List<CompositionContract> store = children(compiled, "record.store");
        assertThat(store).extracting(contract -> contract.parties().consumer().claimUri().toString())
                .containsExactly("urn:example:agent-host", "urn:example:broker-adapter");
        assertThat(store).extracting(CompositionContract::contractId).doesNotHaveDuplicates();
        assertThat(store).extracting(contract -> contract.metadata().extensions().get(ContractCompiler.EXT_NEEDED_BY))
                .containsOnly(List.of("urn:example:broker-adapter"));
    }

    /**
     * When the root consumer is itself a dependent (the host needs the store it hosts, and the needs ask for the store),
     * its edge contract serves it: one contract for the offer, never two for the same offer and consumer.
     */
    @Test
    void writesNoRootContractBesideTheRootConsumersOwnEdge() throws Exception {
        writeJar(catalog.resolve("agent-host.jar"), Map.of(CatalogScanner_MANIFEST, manifest("urn:example:agent-host", HOST,
                "agent.run", "REMOTE_HTTP", "  component_host:\n    registrar_shape: " + SHAPE
                        + "\n    shared_api_prefixes: [com.unfurl.foundry.substrate.]\n", List.of("record.store@v1"))
                .getBytes(StandardCharsets.UTF_8)));
        writeHosted(List.of());
        writeStore();

        CatalogScanReport scan = new CatalogScanner().scan(catalog);
        Need need = Need.ofRequiredCapabilities(CapabilityRequirement.requiredOf("broker.read", "^1"),
                CapabilityRequirement.requiredOf("record.store", "^1"));
        CompiledContract compiled = CliSupport.compileCandidate(candidate(scan.catalog().entries()), need, "EXACT").contract();

        assertThat(children(compiled, "record.store")).singleElement().satisfies(edge -> {
            assertThat(edge.parties().consumer()).isEqualTo(new Party(URI.create("urn:example:agent-host"), "1.0.0"));
            assertThat(ContractCompiler.isComponentEdge(edge)).isTrue();
        });
    }

    /** A service of its own cannot reach an in-process provider, so compile refuses the edge, naming it. */
    @Test
    void refusesAComponentEdgeThatLeavesTheProvidersHost() throws Exception {
        writeHost();
        writeHosted(List.of());
        writeStore();
        writeJar(catalog.resolve("dashboard.jar"), Map.of(CatalogScanner_MANIFEST, manifest("urn:example:dashboard",
                "com.example:dashboard:1.0.0", "dashboard.view", "REMOTE_HTTP", "", List.of("record.store@v1"))
                .getBytes(StandardCharsets.UTF_8)));

        CatalogScanReport scan = new CatalogScanner().scan(catalog);

        assertThatThrownBy(() -> CliSupport.compileCandidate(candidate(scan.catalog().entries()), need(), "EXACT"))
                .hasMessageContaining("HOST_PLACEMENT_INVALID: urn:example:record-store (record.store) is in-process on "
                        + HOST + " but its consumer urn:example:dashboard runs as a service of its own");
    }

    /**
     * Through the CLI, a component edge's binding names its consumer and, in {@code provider_instance.host}, the host;
     * the root contract's binding names the host as consumer and carries no {@code host}, as before. The planner selects
     * only what the needs ask for, so the store is in the needs and its offer has both contracts.
     */
    @Test
    void bindsAComponentEdgeWithItsConsumerAndHost(@TempDir Path work) throws Exception {
        writeHost();
        writeHostedNeeding(List.of("record.store@v1"));
        writeStore();
        Path needs = Files.writeString(work.resolve("needs.yaml"), """
                requiredCapabilities:
                  - capability: broker.read
                    capabilityVersion: ^1
                  - capability: agent.run
                    capabilityVersion: ^1
                  - capability: record.store
                    capabilityVersion: ^1
                """);
        Path compiled = work.resolve("compiled.yaml");
        assertExit(0, CliTestFixtures.run("compile", "--catalog", catalog.toString(), "--needs", needs.toString(), "--out", compiled.toString()));
        var keys = com.unfurl.fabric.signing.SigningTestFixtures.generateEcKeyPair();
        Path privateKey = com.unfurl.fabric.signing.SigningTestFixtures.writePrivateKeyPem(work, "key.pem", keys.getPrivate());
        Path publicKey = com.unfurl.fabric.signing.SigningTestFixtures.writePublicKeyPem(work, "pub.pem", keys.getPublic());
        Path signed = work.resolve("signed.yaml");
        assertExit(0, CliTestFixtures.run("sign", "--contract", compiled.toString(), "--key", privateKey.toString(),
                "--public-key", publicKey.toString(), "--out", signed.toString()));
        Path bindings = work.resolve("runtime-binding.yaml");
        assertExit(0, CliTestFixtures.run("runtime-bindings", "--signed-contract", signed.toString(), "--out", bindings.toString(),
                "--catalog", catalog.toString(), "--service-base-url", "urn:example:agent-host=http://agent-host:7979"));

        var set = com.unfurl.dcp.runtimebinding.RuntimeBindingCodec.read(Files.readAllBytes(bindings));
        var store = set.runtimeBindings().stream()
                .filter(binding -> binding.providerInstance().componentUri().equals(URI.create("urn:example:record-store")))
                .collect(java.util.stream.Collectors.toMap(binding -> binding.consumerInstance().componentUri().toString(),
                        binding -> binding));
        assertThat(store).containsOnlyKeys("urn:example:broker-adapter", "urn:example:agent-host");
        var edge = store.get("urn:example:broker-adapter");
        assertThat(edge.consumerInstance().instanceName()).isEqualTo("urn-example-broker-adapter");
        assertThat(edge.providerInstance().host())
                .isEqualTo(new com.unfurl.dcp.runtimebinding.ProviderHost(URI.create("urn:example:agent-host"), "1.0.0"));
        assertThat(store.get("urn:example:agent-host").providerInstance().host()).isNull();
        assertThat(edge.contractId()).isNotEqualTo(store.get("urn:example:agent-host").contractId());
        var adapter = set.runtimeBindings().stream()
                .filter(binding -> binding.providerInstance().componentUri().equals(URI.create("urn:example:broker-adapter")))
                .toList();
        assertThat(adapter).singleElement().satisfies(root -> {
            assertThat(root.consumerInstance().componentUri()).isEqualTo(URI.create("urn:example:agent-host"));
            assertThat(root.providerInstance().host()).isNull();
        });
    }

    /** With two hosts and no policy, placement is ambiguous and nothing is compiled. */
    @Test
    void refusesAnAmbiguousHost() throws Exception {
        writeHost();
        writeJar(catalog.resolve("other-host.jar"), Map.of(CatalogScanner_MANIFEST, hostManifest("urn:example:other-host",
                "com.example:other-host:1.0.0", "other.run").getBytes(StandardCharsets.UTF_8)));
        writeHosted(List.of());

        CatalogScanReport scan = new CatalogScanner().scan(catalog);

        assertThatThrownBy(() -> CliSupport.compileCandidate(candidate(scan.catalog().entries()), need(), "EXACT"))
                .hasMessageContaining("HOST_PLACEMENT_AMBIGUOUS");
    }

    private static final String CatalogScanner_MANIFEST = "META-INF/unfurl-catalog.yaml";
    private static final String PACKAGED_CONFIG = """
            config_version: 1
            schema:
              maxRows:    { type: integer, min: 1, max: 1000, source: packaged, override: tighten, stricter: lower }
              region:     { type: string, source: packaged }
              accountRef: { type: string, source: deployment }
              sessionRef: { type: secret-ref, source: deployment }
            defaults:
              maxRows: 100
              region: ap-south
            """;

    /**
     * The CLI end to end: compile places and pins, {@code sign --dcp-runtime-bundle} writes verifiable frozen child
     * contracts, and {@code runtime-bindings --component-config} writes an IN_PROCESS binding consumed by the host that
     * DCP's strict codec reads back, with the deployment values typed by the packaged schema.
     */
    @Test
    void writesSignedBundleAndInProcessBindingsThroughTheCli(@TempDir Path work) throws Exception {
        writeHost();
        writeHosted(List.of(), PACKAGED_CONFIG);
        Path needs = Files.writeString(work.resolve("needs.yaml"), """
                requiredCapabilities:
                  - capability: broker.read
                    capabilityVersion: ^1
                  - capability: agent.run
                    capabilityVersion: ^1
                """);
        Path compiled = work.resolve("compiled.yaml");
        assertExit(0, CliTestFixtures.run("compile", "--catalog", catalog.toString(), "--needs", needs.toString(), "--out", compiled.toString()));

        var keys = com.unfurl.fabric.signing.SigningTestFixtures.generateEcKeyPair();
        Path privateKey = com.unfurl.fabric.signing.SigningTestFixtures.writePrivateKeyPem(work, "key.pem", keys.getPrivate());
        Path publicKey = com.unfurl.fabric.signing.SigningTestFixtures.writePublicKeyPem(work, "pub.pem", keys.getPublic());
        Path signed = work.resolve("signed.yaml");
        Path bundle = work.resolve("bundle.zip");
        assertExit(0, CliTestFixtures.run("sign", "--contract", compiled.toString(), "--key", privateKey.toString(),
                "--public-key", publicKey.toString(), "--out", signed.toString(),
                "--dcp-runtime-bundle", bundle.toString(), "--catalog", catalog.toString()));

        // The bundle's frozen child contracts verify against the signing key, exactly as a host loads them.
        Path frozen = Files.createDirectories(work.resolve("frozen"));
        try (var zip = new java.util.zip.ZipFile(bundle.toFile())) {
            for (var entry : java.util.Collections.list(zip.entries())) {
                if (entry.getName().startsWith("contracts/frozen/")) {
                    Files.write(frozen.resolve(Path.of(entry.getName()).getFileName().toString()), zip.getInputStream(entry).readAllBytes());
                }
            }
            assertThat(zip.getEntry("claims/urn-example-broker-adapter.claim.json")).isNotNull();
            Files.write(work.resolve("root.frozen.json"),
                    zip.getInputStream(zip.getEntry(com.unfurl.fabric.compile.DcpRuntimeBundleWriter.ROOT_ENTRY)).readAllBytes());
        }
        Path trust = copyKey(publicKey, Files.createDirectories(work.resolve("trust")));
        var verified = com.unfurl.dcp.host.VerifiedContracts.loadDirectory(frozen,
                new com.unfurl.dcp.trust.VerificationKeyPemLoader().loadDirectory(trust));
        assertThat(verified.all()).hasSize(2);
        // The signed root pins exactly these children, so a host can verify the set, not only each contract.
        var composition = com.unfurl.dcp.host.VerifiedComposition.loadDirectory(work.resolve("root.frozen.json"), frozen,
                new com.unfurl.dcp.trust.VerificationKeyPemLoader().loadDirectory(trust));
        assertThat(composition.children().all()).hasSize(2);
        assertThat(composition.childrenFor("agent.run")).hasSize(1);
        var hostedContract = verified.all().stream().filter(c -> c.contract().binding().providerCapability().equals("broker.read"))
                .findFirst().orElseThrow();
        assertThat(hostedContract.contract().parties().consumer().claimUri()).isEqualTo(URI.create("urn:example:agent-host"));

        Path bindings = work.resolve("runtime-binding.yaml");
        assertExit(0, CliTestFixtures.run("runtime-bindings", "--signed-contract", signed.toString(), "--out", bindings.toString(),
                "--catalog", catalog.toString(), "--service-base-url", "urn:example:agent-host=http://agent-host:7979",
                "--component-config", "urn:example:broker-adapter#accountRef=primary-equity",
                "--component-config", "urn:example:broker-adapter#sessionRef=secret://demo/broker/session",
                "--component-config", "urn:example:broker-adapter#maxRows=50"));

        var set = com.unfurl.dcp.runtimebinding.RuntimeBindingCodec.read(Files.readAllBytes(bindings));
        var binding = set.byContractId().get(hostedContract.contract().contractId());
        assertThat(binding.providerInstance().deploymentKind()).isEqualTo(com.unfurl.dcp.runtimebinding.DeploymentKind.IN_PROCESS);
        assertThat(binding.providerInstance().baseUrl()).isNull();
        assertThat(binding.consumerInstance().componentUri()).isEqualTo(URI.create("urn:example:agent-host"));
        assertThat(binding.configuration().values()).containsEntry("accountRef", "primary-equity")
                .containsEntry("sessionRef", "secret://demo/broker/session").containsEntry("maxRows", 50)
                .doesNotContainKey("region");

        // plan and explain-deployment show the placement (HLD-in-process-component-hosting §10).
        var plan = CliTestFixtures.run("plan", "--catalog", catalog.toString(), "--needs", needs.toString());
        assertThat(plan.stdout()).contains("hosted: " + HOSTED + " by " + HOST,
                "deployment keys: urn:example:broker-adapter requires accountRef (string), sessionRef (secret-ref); "
                        + "may change maxRows (tighten)");
        var explained = CliTestFixtures.run("explain-deployment", "--contract", signed.toString());
        assertThat(explained.stdout()).contains("  host=" + HOST, "  companionArtifacts=[]", "  host=<none>");
        var verify = CliTestFixtures.run("verify", "--contract", signed.toString(), "--trust-keys", trust.toString(),
                "--catalog", catalog.toString());
        assertThat(verify.stdout()).contains("catalogClean=true");

        // emit hands the catalog to the emitter for the admitted-component overlay (§8), and refuses to run without it.
        Path profile = CliSupport.defaultProfilePath(compiled);
        Path out = work.resolve("emit");
        var emitted = CliTestFixtures.run("deploy", "--targets", "local,remote", "--contract", signed.toString(), "--profile",
                profile.toString(), "--trust-keys", trust.toString(), "--out", out.toString(), "--runtime-binding",
                bindings.toString(), "--dcp-runtime-bundle", bundle.toString(), "--catalog", catalog.toString());
        assertExit(0, emitted);
        assertThat(Files.readString(out.resolve("local-compose/local-compose-artifact.txt")))
                .contains("componentArtifactsPath=" + catalog.toAbsolutePath());
        assertThat(emitted.stdout()).contains("operatorDelivery=" + out.resolve("local-compose/hosted-exports/com-example-agent-host-1-0-0")
                .toAbsolutePath().normalize() + " host=" + HOST + "@test (not mounted or started: deliver it to that host)");
        var noCatalog = CliTestFixtures.run("emit", "--target", "local", "--contract", signed.toString(), "--profile",
                profile.toString(), "--trust-keys", trust.toString(), "--out", work.resolve("emit2").toString());
        assertThat(noCatalog.exitCode()).isNotZero();
        assertThat(noCatalog.stderr()).contains("--catalog must name the catalog folder");
    }


    /**
     * Studio's tool gateway applies the same hosting rules as the CLI (LLD-fabric-studio-api, <em>Tool gateway</em>):
     * {@code fabric.runtime-binding-generate} needs the catalog and valid deployment values, and
     * {@code fabric.foundry-root-assemble} writes the admitted overlay into the Foundry root it builds.
     */
    @Test
    void studioToolGatewayBindsAndAssemblesHostedComponents(@TempDir Path work) throws Exception {
        String foundry = "com.unfurl.foundry:unfurl-foundry:1.0.0";
        writeJar(catalog.resolve("foundry.jar"), Map.of(CatalogScanner_MANIFEST,
                hostManifest("urn:unfurl:foundry", foundry, "agent.run").getBytes(StandardCharsets.UTF_8)));
        writeHosted(List.of(), PACKAGED_CONFIG);
        Path needs = Files.writeString(work.resolve("needs.yaml"),
                "requiredCapabilities:\n  - capability: broker.read\n    capabilityVersion: ^1\n  - capability: agent.run\n    capabilityVersion: ^1\n");
        Path compiled = work.resolve("compiled.yaml");
        assertExit(0, CliTestFixtures.run("compile", "--catalog", catalog.toString(), "--needs", needs.toString(), "--out", compiled.toString()));
        var keys = com.unfurl.fabric.signing.SigningTestFixtures.generateEcKeyPair();
        Path publicKey = com.unfurl.fabric.signing.SigningTestFixtures.writePublicKeyPem(work, "pub.pem", keys.getPublic());
        Path signed = work.resolve("signed.yaml");
        Path bundle = work.resolve("bundle.zip");
        assertExit(0, CliTestFixtures.run("sign", "--contract", compiled.toString(),
                "--key", com.unfurl.fabric.signing.SigningTestFixtures.writePrivateKeyPem(work, "key.pem", keys.getPrivate()).toString(),
                "--public-key", publicKey.toString(), "--out", signed.toString(),
                "--dcp-runtime-bundle", bundle.toString(), "--catalog", catalog.toString()));
        var gateway = new com.unfurl.fabric.studio.StudioToolGateway(new com.unfurl.fabric.studio.StudioCatalogService(),
                com.unfurl.fabric.studio.StudioJson.mapper());
        Path bindings = work.resolve("runtime-binding.yaml");

        var noCatalog = gateway.execute(new com.unfurl.fabric.studio.StudioToolCallRequest("b", "fabric.runtime-binding-generate",
                Map.of("signedCompiledContractPath", signed.toString(), "runtimeBindingPath", bindings.toString()), Map.of()));
        assertThat(noCatalog.output()).containsEntry("status", "GAP");
        // The catalog is always required (HLD-api-documentation-artifacts §4.0), hosted components or not.
        assertThat(String.valueOf(noCatalog.output())).contains("catalogPath");
        var missingValues = gateway.execute(new com.unfurl.fabric.studio.StudioToolCallRequest("b", "fabric.runtime-binding-generate",
                Map.of("signedCompiledContractPath", signed.toString(), "runtimeBindingPath", bindings.toString(),
                        "catalogPath", catalog.toString()), Map.of()));
        assertThat(String.valueOf(missingValues.output())).contains("GAP", "CONFIG_REQUIRED_MISSING [accountRef]");
        assertThat(bindings).doesNotExist();

        var bound = gateway.execute(new com.unfurl.fabric.studio.StudioToolCallRequest("b", "fabric.runtime-binding-generate",
                Map.of("signedCompiledContractPath", signed.toString(), "runtimeBindingPath", bindings.toString(),
                        "catalogPath", catalog.toString(),
                        "serviceBaseUrls", Map.of("urn:unfurl:foundry", "http://foundry:7979"), "componentConfig", List.of(
                                "urn:example:broker-adapter#accountRef=primary-equity",
                                "urn:example:broker-adapter#sessionRef=secret://demo/broker/session")), Map.of()));
        assertThat(bound.output()).containsEntry("status", "PASS");
        var set = com.unfurl.dcp.runtimebinding.RuntimeBindingCodec.read(Files.readAllBytes(bindings));
        assertThat(set.runtimeBindings()).anySatisfy(binding -> {
            assertThat(binding.providerInstance().deploymentKind()).isEqualTo(com.unfurl.dcp.runtimebinding.DeploymentKind.IN_PROCESS);
            assertThat(binding.configuration().values()).containsEntry("accountRef", "primary-equity");
        });

        Path source = Files.createDirectories(work.resolve("foundry-source"));
        Files.createDirectories(source.resolve("profiles"));
        Files.writeString(source.resolve("profiles/foundry-runtime-profile.yaml"),
                "bindings:\n  - kind: TOOL_REGISTRY_SOURCE\n    adapter: dcp-admitted-components\n    config: {path: admitted}\n");
        Files.createDirectories(source.resolve("agents"));
        Files.createDirectories(source.resolve("prompts"));
        Files.createDirectories(source.resolve("registries"));
        Files.writeString(source.resolve("agents/a.agent.yaml"), "id: a\n");
        Files.writeString(source.resolve("prompts/a.md"), "prompt\n");
        Files.writeString(source.resolve("registries/tools.yaml"), "tools: []\n");
        Path trust = copyKey(publicKey, Files.createDirectories(work.resolve("trust")));
        Path root = work.resolve("foundry-root");
        var assembled = gateway.execute(new com.unfurl.fabric.studio.StudioToolCallRequest("r", "fabric.foundry-root-assemble",
                Map.of("outputDir", root.toString(), "foundrySourceRoot", source.toString(), "signedContractPath", signed.toString(),
                        "runtimeBindingPath", bindings.toString(), "signedCompiledContractPath", signed.toString(),
                        "catalogPath", catalog.toString(), "dcpRuntimeBundlePath", bundle.toString(), "trustKeysPath", trust.toString()),
                Map.of()));
        assertThat(assembled.output()).as(String.valueOf(assembled.output())).containsEntry("status", "PASS");
        assertThat(String.valueOf(assembled.output())).contains("dcp-admitted-components", "urn:unfurl:foundry");
        assertThat(root.resolve("admitted/components/broker-adapter.jar")).exists();
        assertThat(root.resolve("profiles/foundry-runtime-profile.yaml"))
                .hasContent(Files.readString(source.resolve("profiles/foundry-runtime-profile.yaml")));
        assertThat(root.resolve("admitted/trust-keys/pub.pem")).exists();
        try (var frozen = Files.list(root.resolve("admitted/contracts/frozen"))) {
            assertThat(frozen.map(path -> path.getFileName().toString())).singleElement()
                    .satisfies(name -> assertThat(name).startsWith("broker-read-"));
        }
    }

    /** Deployment values that break the packaged schema are refused before any binding is written, all at once. */
    @Test
    void refusesComponentConfigurationThePackagedSchemaForbids(@TempDir Path work) throws Exception {
        writeHost();
        writeHosted(List.of(), PACKAGED_CONFIG);
        Path needs = Files.writeString(work.resolve("needs.yaml"),
                "requiredCapabilities:\n  - capability: broker.read\n    capabilityVersion: ^1\n  - capability: agent.run\n    capabilityVersion: ^1\n");
        Path compiled = work.resolve("compiled.yaml");
        assertExit(0, CliTestFixtures.run("compile", "--catalog", catalog.toString(), "--needs", needs.toString(), "--out", compiled.toString()));
        var keys = com.unfurl.fabric.signing.SigningTestFixtures.generateEcKeyPair();
        Path signed = work.resolve("signed.yaml");
        assertExit(0, CliTestFixtures.run("sign", "--contract", compiled.toString(),
                "--key", com.unfurl.fabric.signing.SigningTestFixtures.writePrivateKeyPem(work, "k.pem", keys.getPrivate()).toString(),
                "--public-key", com.unfurl.fabric.signing.SigningTestFixtures.writePublicKeyPem(work, "p.pem", keys.getPublic()).toString(),
                "--out", signed.toString()));
        Path bindings = work.resolve("runtime-binding.yaml");

        var refused = CliTestFixtures.run("runtime-bindings", "--signed-contract", signed.toString(), "--out", bindings.toString(),
                "--catalog", catalog.toString(),
                "--component-config", "urn:example:broker-adapter#sessionRef=hunter2-inline",
                "--component-config", "urn:example:broker-adapter#maxRows=5000",
                "--component-config", "urn:example:broker-adapter#region=eu-west",
                "--component-config", "urn:example:other#x=1");
        assertThat(refused.exitCode()).isNotZero();
        assertThat(refused.stderr()).contains("CONFIG_REQUIRED_MISSING [accountRef]", "CONFIG_INVALID [maxRows]",
                "CONFIG_KEY_FIXED [region]", "CONFIG_SECRET_INLINE [sessionRef]", "names urn:example:other, which is not a hosted component")
                .doesNotContain("hunter2-inline");
        assertThat(bindings).doesNotExist();

        var noCatalog = CliTestFixtures.run("runtime-bindings", "--signed-contract", signed.toString(), "--out", bindings.toString());
        assertThat(noCatalog.stderr()).contains("--catalog is required");
    }

    private static Path copyKey(Path publicKey, Path directory) throws IOException {
        Files.copy(publicKey, directory.resolve("pub.pem"), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        return directory;
    }

    private static void assertExit(int expected, CliTestFixtures.CliRun run) {
        assertThat(run.exitCode()).as(run.stderr()).isEqualTo(expected);
    }

    private void writeHost() throws IOException {
        writeJar(catalog.resolve("agent-host.jar"), Map.of(CatalogScanner_MANIFEST,
                hostManifest("urn:example:agent-host", HOST, "agent.run").getBytes(StandardCharsets.UTF_8)));
    }

    private void writeHosted(List<String> companions) throws IOException {
        writeHosted(companions, null);
    }

    /** Writes the broker adapter, hosted and without companions, with the given claim needs. */
    private void writeHostedNeeding(List<String> needs) throws IOException {
        String manifest = manifest("urn:example:broker-adapter", HOSTED, "broker.read", "IN_PROCESS",
                "  hosted_activation:\n    registrar_shapes: [" + SHAPE + "]\n    companions: []\n", needs);
        writeJar(catalog.resolve("broker-adapter.jar"), Map.of(CatalogScanner_MANIFEST, manifest.getBytes(StandardCharsets.UTF_8)));
    }

    /** Writes a hosted record store offering {@code record.store}, placed like the adapter. */
    private void writeStore() throws IOException {
        String manifest = manifest("urn:example:record-store", "com.example:record-store:1.0.0", "record.store", "IN_PROCESS",
                "  hosted_activation:\n    registrar_shapes: [" + SHAPE + "]\n    companions: []\n");
        writeJar(catalog.resolve("record-store.jar"), Map.of(CatalogScanner_MANIFEST, manifest.getBytes(StandardCharsets.UTF_8)));
    }

    /** Writes the hosted component's jar, with a packaged {@code META-INF/unfurl-config.yaml} when one is given. */
    private void writeHosted(List<String> companions, String packagedConfig) throws IOException {
        String list = companions.isEmpty() ? "[]" : "[" + String.join(", ", companions) + "]";
        String manifest = manifest("urn:example:broker-adapter", HOSTED, "broker.read", "IN_PROCESS",
                "  hosted_activation:\n    registrar_shapes: [" + SHAPE + "]\n    companions: " + list + "\n");
        Map<String, byte[]> entries = new LinkedHashMap<>();
        entries.put(CatalogScanner_MANIFEST, manifest.getBytes(StandardCharsets.UTF_8));
        if (packagedConfig != null) entries.put("META-INF/unfurl-config.yaml", packagedConfig.getBytes(StandardCharsets.UTF_8));
        writeJar(catalog.resolve("broker-adapter.jar"), entries);
    }

    private static String hostManifest(String uri, String coordinates, String capability) {
        // A remote host: its DCP base URL is the operator's --service-base-url, never guessed (HLD-api-documentation-
        // artifacts §4.1; HLD-D §6.2b).
        return manifest(uri, coordinates, capability, "REMOTE_HTTP",
                "  component_host:\n    registrar_shape: " + SHAPE + "\n    shared_api_prefixes: [com.unfurl.foundry.substrate.]\n");
    }

    private Path companion(String fileName, String coordinates, Map<String, byte[]> extra) throws IOException {
        String[] parts = coordinates.split(":");
        Map<String, byte[]> entries = new LinkedHashMap<>(extra);
        entries.put("META-INF/maven/" + parts[0] + "/" + parts[1] + "/pom.properties",
                pom(parts[0], parts[1], parts[2]).getBytes(StandardCharsets.UTF_8));
        return writeJar(catalog.resolve(fileName), entries);
    }

    private static String pom(String group, String artifact, String version) {
        return "groupId=" + group + "\nartifactId=" + artifact + "\nversion=" + version + "\n";
    }

    private static Path writeJar(Path file, Map<String, byte[]> entries) throws IOException {
        try (OutputStream out = Files.newOutputStream(file); JarOutputStream jar = new JarOutputStream(out)) {
            for (Map.Entry<String, byte[]> entry : entries.entrySet()) {
                jar.putNextEntry(new JarEntry(entry.getKey()));
                jar.write(entry.getValue());
                jar.closeEntry();
            }
        }
        return file;
    }

    /** Every child contract of a capability, in compile order (per offer: the root contract, then each consumer's). */
    private static List<CompositionContract> children(CompiledContract compiled, String capability) {
        return compiled.childContracts().stream().filter(c -> c.binding().providerCapability().equals(capability)).toList();
    }

    private static CompositionContract child(CompiledContract compiled, String capability) {
        return compiled.childContracts().stream().filter(c -> c.binding().providerCapability().equals(capability)).findFirst().orElseThrow();
    }

    private static Need need() {
        return Need.ofRequiredCapabilities(CapabilityRequirement.requiredOf("broker.read", "^1"));
    }

    private static CompositionCandidate candidate(List<CatalogEntry> entries) {
        return new CompositionCandidate(CompositionCandidate.computeId(entries), entries, Set.of("broker.read"), Set.of(),
                List.of(), List.of(), CandidateScore.of(0, 5, 10, 5, 30, 30, 0, 0));
    }

    /** A schema-valid manifest with one offer and the given extra catalog lines. */
    private static String manifest(String uri, String coordinates, String capability, String mode, String catalogExtra) {
        return manifest(uri, coordinates, capability, mode, catalogExtra, List.of());
    }

    /** As above, with the claim's needs. */
    private static String manifest(String uri, String coordinates, String capability, String mode, String catalogExtra,
                                   List<String> needs) {
        return """
                claim:
                  identity:
                    uri: %s
                    name: test component
                    kind: COMPONENT
                    version: 1.0.0
                    publisher: Unfurl
                  domain:
                    summary: test
                    concerns:
                      - concern: primary
                        description: primary concern
                    boundary_principles:
                      - "deterministic boundary"
                  refusals:
                    - concern: identity-management
                      rationale: not our concern
                      owned_by: customer-idp
                  dependencies:
                    needs: %s
                  offers:
                    - capability: %s
                      description: example offer
                      consumer_access: ANY
                      stability: STABLE
                      version: 1.0.0
                      metered: false
                  faults:
                    emitted: []
                catalog:
                  lifecycle:
                    status: ACTIVE
                  artifact:
                    coordinates: %s
                    packaging: jar
                    source: catalog
                  binding:
                    default_mode: %s
                    supported_modes: [%s]
                %s""".formatted(uri, needs.isEmpty() ? "[]" : "[\"" + String.join("\", \"", needs) + "\"]",
                capability, coordinates, mode, mode, catalogExtra);
    }
}
