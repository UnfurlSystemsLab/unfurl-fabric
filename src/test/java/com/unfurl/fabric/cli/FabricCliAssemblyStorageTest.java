package com.unfurl.fabric.cli;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import com.unfurl.fabric.assembly.AssemblyStorageService;
import com.unfurl.fabric.signing.SigningTestFixtures;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.util.*;
import java.util.jar.JarFile;
import static org.assertj.core.api.Assertions.assertThat;

/** Integration tests: exercise real compile/sign/source/release/binding commands using isolated catalog artifacts and offline keys. */
class FabricCliAssemblyStorageTest {
    private static final String URI = "urn:unfurl:assembly:test-composite";
    private static final ObjectMapper YAML = new ObjectMapper(new YAMLFactory());
    /** Complete identity inputs, required whenever the needs selected the identity provider; the audience names the fixture's Foundry provider. */
    private static final List<String> IDENTITY_FLAGS = List.of(
            "--identity-issuer", "https://idp.example.com/realms/acme",
            "--identity-audiences", "urn:unfurl:test:agent.run=foundry",
            "--identity-tenant-claim", "tenant", "--identity-roles-claim", "roles", "--identity-permissions-claim", "permissions",
            "--identity-token-endpoint-ref", "config://acme/identity/token-endpoint",
            "--identity-verification-keys-ref", "config://acme/identity/verification-keys",
            "--identity-client-credentials-ref", "secret://acme/identity/flow-client");

    /** Release forks preserve signed source/pins, survive restart, remain editable, and reject tampered or foreign inputs. */
    @ParameterizedTest @ValueSource(booleans = {false, true})
    void forksVerifiedReleaseIntoEditableStudioDraft(boolean withIdentity, @TempDir Path dir) throws Exception {
        Fixture f = fixture(dir, "foundry-only", withIdentity, true);
        assertOk(publish(f));
        byte[] originalManifest = Files.readAllBytes(release(f).resolve("manifest.json"));
        String previousConfig = System.getProperty("unfurl.studio.publishedAssemblies");
        String previousTrust = System.getProperty("unfurl.studio.trust.keysDir");
        try {
            String config = new ObjectMapper().writeValueAsString(List.of(Map.of("tenantId", "tenant-a", "id", "foundry",
                    "repository", f.repository().toString(), "uri", URI, "version", "1.0.0")));
            System.setProperty("unfurl.studio.publishedAssemblies", config);
            System.setProperty("unfurl.studio.trust.keysDir", f.trust().toString());
            var state = new com.unfurl.fabric.studio.StudioStateStore(dir.resolve("studio.json"));
            var service = new com.unfurl.fabric.studio.StudioCatalogService(state, null);
            assertThat(service.publishedAssemblies("tenant-a")).hasSize(1);
            assertThat(service.publishedAssemblies("tenant-b")).isEmpty();
            var request = new com.unfurl.fabric.studio.StudioPublishedAssemblies.ForkRequest("foundry", "Extended Foundry");
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> service.forkPublishedAssembly("tenant-b", "new", request))
                    .hasMessageContaining("RELEASE_UNKNOWN");
            // Exercise the real HTTP adapters as well as the application service.
            com.unfurl.fabric.studio.StudioDraftSession session;
            try (var server = new com.unfurl.fabric.studio.StudioServer("127.0.0.1", 0, service)) {
                server.start();
                String base = "http://127.0.0.1:" + server.port() + "/studio/tenants/tenant-a";
                var http = java.net.http.HttpClient.newHttpClient();
                var listing = http.send(java.net.http.HttpRequest.newBuilder(java.net.URI.create(base + "/published-assemblies"))
                        .GET().build(), java.net.http.HttpResponse.BodyHandlers.ofString());
                assertThat(listing.statusCode()).as(listing.body()).isEqualTo(200);
                assertThat(listing.body()).doesNotContain(f.repository().toString());
                var opened = http.send(java.net.http.HttpRequest.newBuilder(java.net.URI.create(base + "/assemblies/extended/fork-release"))
                        .header("Content-Type", "application/json")
                        .POST(java.net.http.HttpRequest.BodyPublishers.ofString("{\"releaseId\":\"foundry\",\"displayName\":\"Extended Foundry\"}"))
                        .build(), java.net.http.HttpResponse.BodyHandlers.ofString());
                assertThat(opened.statusCode()).as(opened.body()).isEqualTo(201);
                session = service.draftSession("tenant-a", "extended", new ObjectMapper().readTree(opened.body()).path("session").path("sessionId").asText());
            }
            int catalogSize = service.listCatalogVisuals("tenant-a").entries().size();
            // Read persisted state directly: listFiles would itself materialize a missing version and hide this regression.
            var persisted = state.load();
            assertThat(persisted.catalogSnapshotsByTenant().get("tenant-a").entrySet()).anySatisfy(item -> {
                assertThat(item.getValue().catalogHash()).isEqualTo(session.baseCatalogHash());
                assertThat(persisted.filesByTenant().get("tenant-a").get(item.getKey()).version()).isPositive();
            });
            var reused = service.forkPublishedAssembly("tenant-a", "second-fork", request).session();
            assertThat(service.listCatalogVisuals("tenant-a").entries()).hasSize(catalogSize);
            assertThat(reused.intentLog().stream().filter(event -> event.type().equals("ADD_COMPONENT")).map(event -> event.payload().get("catalogEntryId")).toList())
                    .containsExactlyElementsOf(session.intentLog().stream().filter(event -> event.type().equals("ADD_COMPONENT")).map(event -> event.payload().get("catalogEntryId")).toList());
            assertThat(session.compileRecords()).isEmpty();
            assertThat(session.intentLog()).anyMatch(event -> event.type().equals("ADD_COMPONENT"));
            assertThat(service.releaseOrigin("tenant-a", "extended")).containsEntry("uri", URI)
                    .containsEntry("needsYaml", Files.readString(f.needs()));
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> service.forkPublishedAssembly("tenant-a", "extended", request))
                    .hasMessageContaining("ASSEMBLY_EXISTS");
            var restored = new com.unfurl.fabric.studio.StudioCatalogService(state, null);
            assertThat(restored.releaseOrigin("tenant-a", "extended")).isEqualTo(service.releaseOrigin("tenant-a", "extended"));
            var compiled = restored.compileCandidate("tenant-a", "extended", session.sessionId(),
                    new com.unfurl.fabric.studio.StudioCompileDraftCandidateRequest("tenant-a", "extended", session.sessionId(),
                            session.sceneRevision(), false, null));
            assertThat(compiled.status()).as(String.valueOf(compiled)).isEqualTo("COMPILED");
            // Extend the restored Foundry flavour with an ordinary catalog component and compile the new inventory.
            CliTestFixtures.writeCatalogJar(f.catalog(), "flow-new.jar", "workflow.execute", "workflow.execute");
            completeAdmissionManifest(f.catalog().resolve("flow-new.jar"));
            var admission = restored.admit("tenant-a", new com.unfurl.fabric.studio.StudioCatalogAdmissionRequest("extended",
                    List.of(new com.unfurl.fabric.studio.StudioComponentArtifactDraft("flow-new.jar", "", "",
                            Base64.getEncoder().encodeToString(Files.readAllBytes(f.catalog().resolve("flow-new.jar")))))));
            assertThat(admission.status()).isEqualTo("VERIFIED");
            var add = new com.unfurl.fabric.studio.StudioIntentRequest();
            add.baseRevision = session.sceneRevision(); add.type = "ADD_COMPONENT";
            add.put("catalogEntryId", "uploaded:flow-new.jar");
            assertThat(restored.applyIntent("tenant-a", "extended", session.sessionId(), add).status()).isEqualTo("VALID");
            var extended = restored.compileCandidate("tenant-a", "extended", session.sessionId(),
                    new com.unfurl.fabric.studio.StudioCompileDraftCandidateRequest("tenant-a", "extended", session.sessionId(),
                            session.sceneRevision() + 1, false, null));
            assertThat(extended.status()).as(String.valueOf(extended)).isEqualTo("COMPILED");
            // Different bytes under the same claim identity cannot silently replace a released pin.
            Path conflict = dir.resolve("conflict.jar");
            Files.copy(f.catalog().resolve("agent.run.jar"), conflict);
            Files.write(conflict, new byte[]{1}, StandardOpenOption.APPEND);
            assertThat(restored.admit("tenant-a", new com.unfurl.fabric.studio.StudioCatalogAdmissionRequest("extended",
                    List.of(new com.unfurl.fabric.studio.StudioComponentArtifactDraft("conflict.jar", "", "",
                            Base64.getEncoder().encodeToString(Files.readAllBytes(conflict)))))).status()).isEqualTo("VERIFIED");
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> restored.forkPublishedAssembly("tenant-a", "conflict", request))
                    .hasMessageContaining("RELEASE_ARTIFACT_CONFLICT");
            assertThat(restored.releaseOrigin("tenant-a", "conflict")).isEmpty();
            // Re-admit changed bytes at a released entry id: projection must recover, execution must refuse.
            String releasedId = session.intentLog().stream().filter(event -> event.type().equals("ADD_COMPONENT"))
                    .map(event -> event.payload().get("catalogEntryId").toString())
                    .filter(id -> restored.listCatalogVisuals("tenant-a").entries().stream().anyMatch(entry -> entry.catalogEntryId().equals(id)
                            && entry.catalogManifest().contains("agent.run"))).findFirst().orElseThrow();
            assertThat(restored.admit("tenant-a", new com.unfurl.fabric.studio.StudioCatalogAdmissionRequest("extended",
                    List.of(new com.unfurl.fabric.studio.StudioComponentArtifactDraft(releasedId.substring("uploaded:".length()), "", "",
                            Base64.getEncoder().encodeToString(Files.readAllBytes(conflict)))))).status()).isEqualTo("VERIFIED");
            var driftedProjection = restored.dynamicDcpProjection("tenant-a", "extended", session.sessionId());
            assertThat(driftedProjection.warnings()).anyMatch(warning -> warning.contains("RELEASE_ARTIFACT_DRIFT"));
            assertThat(restored.compileCandidate("tenant-a", "extended", session.sessionId(),
                    new com.unfurl.fabric.studio.StudioCompileDraftCandidateRequest("tenant-a", "extended", session.sessionId(),
                            session.sceneRevision() + 1, false, null)).reason()).isEqualTo("RELEASE_ARTIFACT_DRIFT");
            assertThat(restored.resolveDeployment(new com.unfurl.fabric.studio.StudioDeploymentResolveRequest(null, null, null,
                    "", false, null, "tenant-a", "extended", session.sessionId(), "", "")).reason()).isEqualTo("RELEASE_ARTIFACT_DRIFT");
            Object originalPins = restored.releaseOrigin("tenant-a", "extended").get("artifactPins");
            var remove = new com.unfurl.fabric.studio.StudioIntentRequest();
            remove.type = "REMOVE_COMPONENT"; remove.baseRevision = session.sceneRevision() + 1;
            remove.put("catalogEntryId", releasedId);
            assertThat(restored.applyIntent("tenant-a", "extended", session.sessionId(), remove).status()).isEqualTo("VALID");
            var readd = new com.unfurl.fabric.studio.StudioIntentRequest();
            readd.type = "ADD_COMPONENT"; readd.baseRevision = session.sceneRevision() + 2;
            readd.put("catalogEntryId", releasedId);
            assertThat(restored.applyIntent("tenant-a", "extended", session.sessionId(), readd).status()).isEqualTo("VALID");
            assertThat(restored.dynamicDcpProjection("tenant-a", "extended", session.sessionId()).warnings())
                    .noneMatch(warning -> warning.contains("RELEASE_ARTIFACT_DRIFT"));
            assertThat(restored.compileCandidate("tenant-a", "extended", session.sessionId(),
                    new com.unfurl.fabric.studio.StudioCompileDraftCandidateRequest("tenant-a", "extended", session.sessionId(),
                            session.sceneRevision() + 3, false, null)).status()).isEqualTo("COMPILED");
            assertThat(restored.releaseOrigin("tenant-a", "extended").get("artifactPins")).isEqualTo(originalPins);
            var replace = new com.unfurl.fabric.studio.StudioIntentRequest();
            replace.type = "REPLACE_COMPONENT"; replace.baseRevision = reused.sceneRevision();
            replace.put("oldCatalogEntryId", releasedId); replace.put("newCatalogEntryId", releasedId);
            assertThat(restored.applyIntent("tenant-a", "second-fork", reused.sessionId(), replace).status()).isEqualTo("VALID");
            var afterRestart = new com.unfurl.fabric.studio.StudioCatalogService(state, null);
            assertThat(afterRestart.dynamicDcpProjection("tenant-a", "second-fork", reused.sessionId()).warnings())
                    .noneMatch(warning -> warning.contains("RELEASE_ARTIFACT_DRIFT"));
            // Make the state destination unwritable only after construction; jar staging can still complete.
            Path blocked = dir.resolve("blocked.json");
            var failing = new com.unfurl.fabric.studio.StudioCatalogService(new com.unfurl.fabric.studio.StudioStateStore(blocked), null);
            Files.createDirectory(blocked);
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> failing.forkPublishedAssembly("tenant-a", "rollback", request))
                    .isInstanceOf(IllegalStateException.class);
            assertThat(failing.releaseOrigin("tenant-a", "rollback")).isEmpty();
            Files.delete(blocked);
            assertThat(failing.listCatalogVisuals("tenant-a").entries()).noneMatch(entry -> entry.catalogEntryId().startsWith("uploaded:release-"));
            assertThat(Files.readAllBytes(release(f).resolve("manifest.json"))).isEqualTo(originalManifest);
            Files.writeString(release(f).resolve("source/definition.yaml"), "tampered");
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> restored.forkPublishedAssembly("tenant-a", "tampered", request))
                    .hasMessageContaining("hash mismatch");
            assertThat(restored.releaseOrigin("tenant-a", "tampered")).isEmpty();
        } finally {
            if (previousConfig == null) System.clearProperty("unfurl.studio.publishedAssemblies");
            else System.setProperty("unfurl.studio.publishedAssemblies", previousConfig);
            if (previousTrust == null) System.clearProperty("unfurl.studio.trust.keysDir");
            else System.setProperty("unfurl.studio.trust.keysDir", previousTrust);
        }
    }

    /** Verify all three families survive publication/reload; randomized signing retries retain exact original release bytes. */
    @ParameterizedTest @ValueSource(strings = {"flow-only", "foundry-only", "flow-foundry"})
    void publishesVerifiesAndRetriesWithoutReplacingBytes(String family, @TempDir Path dir) throws Exception {
        Fixture fixture = fixture(dir, family);
        assertOk(publish(fixture));
        Path manifest = release(fixture).resolve("manifest.json");
        byte[] before = Files.readAllBytes(manifest);
        assertOk(publish(fixture));
        assertThat(Files.readAllBytes(manifest)).isEqualTo(before);
        assertOk(verify(fixture));
        Files.writeString(fixture.source().resolve("definition.yaml"), "\n# changed source bytes\n", StandardOpenOption.APPEND);
        assertThat(publish(fixture).exitCode()).isNotZero();
        assertThat(Files.readAllBytes(manifest)).isEqualTo(before);
        assertOk(verify(fixture));
    }

    /** Verify retained artifacts and source bytes cannot be modified without failing offline release authentication. */
    @ParameterizedTest @ValueSource(strings = {"source/definition.yaml", "compiled/signed.yaml", "compiled/substrate.yaml", "manifest.json"})
    void detectsTampering(String path, @TempDir Path dir) throws Exception {
        Fixture fixture = fixture(dir, "flow-foundry");
        assertOk(publish(fixture));
        Files.writeString(release(fixture).resolve(path), "tampered");
        assertThat(verify(fixture).exitCode()).isNotZero();
    }

    /** Even a valid compiler signature cannot authorize a missing referenced contract in a published release. */
    @Test void rejectsIncompleteSignedClosure(@TempDir Path dir) throws Exception {
        Fixture fixture = fixture(dir, "flow-foundry");
        var codec = new com.unfurl.fabric.signing.SignedFabricContractCodec();
        var original = codec.parse(Files.readAllBytes(fixture.signed())).contract();
        var incomplete = new com.unfurl.fabric.compiler.CompiledContract(original.contract(), List.of(), original.selections(),
                original.audit(), original.substrateProfileHash(), original.bindingPlan(), null);
        var privateKey = com.unfurl.fabric.signing.SigningKeyLoader.loadPrivateKey(fixture.privateKey());
        var publicKey = com.unfurl.fabric.signing.SigningKeyLoader.loadPublicKey(fixture.publicKey());
        var signer = new com.unfurl.fabric.signing.FabricContractSigner(privateKey.key(), privateKey.signatureAlgorithm(), publicKey.fingerprint());
        Files.write(fixture.signed(), codec.write(signer.signCompiledContract(incomplete)));
        assertThat(publish(fixture).exitCode()).isNotZero();
        assertThat(Files.exists(release(fixture))).isFalse();
    }

    /** Artifact bytes are pinned independently of filenames, and family changes cannot relabel the selected runtime. */
    @Test void rejectsArtifactDriftAndWrongFamily(@TempDir Path dir) throws Exception {
        Fixture fixture = fixture(dir, "flow-only");
        Path wrongSource = dir.resolve("assemblies/foundry-only/test");
        Files.createDirectories(wrongSource.getParent()); Files.move(fixture.source(), wrongSource);
        Fixture wrong = new Fixture(dir, wrongSource, fixture.catalog(), fixture.needs(), fixture.signed(), fixture.profile(),
                fixture.privateKey(), fixture.publicKey(), fixture.trust(), fixture.repository());
        assertThat(publish(wrong).exitCode()).isNotZero();
        Files.move(wrongSource, fixture.source());
        Files.write(fixture.catalog().resolve("workflow.execute.jar"), new byte[]{1}, StandardOpenOption.APPEND);
        assertThat(publish(fixture).exitCode()).isNotZero();
        assertThat(Files.exists(release(fixture))).isFalse();
    }

    /** Verify deployment bindings are immutable, environment-specific, reloaded independently, and reject foreign/secret-bearing inputs. */
    @Test void storesSeparateEnvironmentBindingsAndRejectsInvalidInputs(@TempDir Path dir) throws Exception {
        Fixture fixture = fixture(dir, "flow-foundry");
        assertOk(publish(fixture));
        for (String env : List.of("dev", "prod")) {
            Path bindings = dir.resolve(env + ".yaml");
            // The fixture's needs require identity-context, so both environments need the identity inputs.
            List<String> argv = new ArrayList<>(List.of("runtime-bindings", "--signed-contract", fixture.signed().toString(),
                    "--catalog", fixture.catalog().toString(), "--out", bindings.toString(), "--tenant", "acme", "--environment", env));
            argv.addAll(IDENTITY_FLAGS);
            assertOk(CliTestFixtures.run(argv.toArray(String[]::new)));
            assertOk(bind(fixture, bindings, env));
            assertOk(bind(fixture, bindings, env));
            assertOk(CliTestFixtures.run("assembly-verify-binding", "--repository", fixture.repository().toString(),
                    "--deployment-repository", dir.resolve("deployments").toString(), "--uri", URI, "--version", "1.0.0",
                    "--tenant", "acme", "--environment", env, "--revision", "r1", "--trust-keys", fixture.trust().toString()));
        }
        assertThat(bind(fixture, dir.resolve("dev.yaml"), "prod").exitCode()).isNotZero();
        ObjectNode wrapper = (ObjectNode) YAML.readTree(Files.readAllBytes(dir.resolve("dev.yaml")));
        ObjectNode binding = (ObjectNode) wrapper.path("runtime_binding_set").path("runtime_bindings").get(0);
        ((ObjectNode) binding.path("configuration").path("values")).put("password", "inline-credential");
        Path unsafe = dir.resolve("unsafe.yaml"); YAML.writeValue(unsafe.toFile(), wrapper);
        assertThat(bind(fixture, unsafe, "dev").exitCode()).isNotZero();
        binding.remove("configuration"); binding.put("contract_id", "urn:foreign:contract");
        YAML.writeValue(unsafe.toFile(), wrapper);
        assertThat(bind(fixture, unsafe, "dev").exitCode()).isNotZero();
        assertOk(verify(fixture));
    }

    /**
     * Identity follows the needs, not the family (HLD-needs-driven-identity §6): a Foundry-bearing release whose needs omit
     * identity-context publishes, and binds to production with no identity inputs, as a lightweight deployment.
     */
    @ParameterizedTest @ValueSource(strings = {"foundry-only", "flow-foundry"})
    void foundryFamiliesWithoutIdentityInTheirNeedsPublishAndBind(String family, @TempDir Path dir) throws Exception {
        Fixture fixture = fixture(dir, family, false);
        assertOk(publish(fixture));
        Path bindings = dir.resolve("prod.yaml");
        assertOk(CliTestFixtures.run("runtime-bindings", "--signed-contract", fixture.signed().toString(),
                "--catalog", fixture.catalog().toString(), "--out", bindings.toString(), "--tenant", "acme", "--environment", "prod"));
        assertOk(bind(fixture, bindings, "prod"));
    }

    /**
     * Admission re-checks the identity binding, so removing a field from a generated identity binding by hand cannot slip an
     * incomplete identity binding into a deployment, in any environment.
     */
    @Test void bindRefusesAnIncompleteIdentityBinding(@TempDir Path dir) throws Exception {
        Fixture fixture = fixture(dir, "flow-foundry", true);
        assertOk(publish(fixture));
        Path bindings = dir.resolve("dev.yaml");
        List<String> argv = new ArrayList<>(List.of("runtime-bindings", "--signed-contract", fixture.signed().toString(),
                "--catalog", fixture.catalog().toString(), "--out", bindings.toString(), "--tenant", "acme", "--environment", "dev"));
        argv.addAll(IDENTITY_FLAGS);
        assertOk(CliTestFixtures.run(argv.toArray(String[]::new)));
        ObjectNode wrapper = (ObjectNode) YAML.readTree(Files.readAllBytes(bindings));
        for (var binding : wrapper.path("runtime_binding_set").path("runtime_bindings")) {
            if ("identity-context".equals(binding.at("/configuration/values/capability").asText())) {
                ((ObjectNode) binding.path("configuration").path("values")).remove("issuer");
            }
        }
        Path edited = dir.resolve("edited.yaml"); YAML.writeValue(edited.toFile(), wrapper);

        CliTestFixtures.CliRun run = bind(fixture, edited, "dev");

        assertThat(run.exitCode()).isNotZero();
        assertThat(run.stderr()).contains("is incomplete", "configuration.values.issuer: required");
    }

    /**
     * Regression: admission checks audience coverage against the protected services recorded in the signed release, so a
     * hand-edited binding whose only audience is the identity provider's, with none for Foundry, is refused.
     */
    @Test void bindRefusesAnIdentityBindingWithoutTheProtectedServiceAudience(@TempDir Path dir) throws Exception {
        Fixture fixture = fixture(dir, "flow-foundry", true);
        assertOk(publish(fixture));
        Path bindings = dir.resolve("dev.yaml");
        List<String> argv = new ArrayList<>(List.of("runtime-bindings", "--signed-contract", fixture.signed().toString(),
                "--catalog", fixture.catalog().toString(), "--out", bindings.toString(), "--tenant", "acme", "--environment", "dev"));
        argv.addAll(IDENTITY_FLAGS);
        assertOk(CliTestFixtures.run(argv.toArray(String[]::new)));
        ObjectNode wrapper = (ObjectNode) YAML.readTree(Files.readAllBytes(bindings));
        for (var binding : wrapper.path("runtime_binding_set").path("runtime_bindings")) {
            if ("identity-context".equals(binding.at("/configuration/values/capability").asText())) {
                ((ObjectNode) binding.path("configuration").path("values")).putObject("audiences")
                        .put(CliTestFixtures.IDENTITY_PROVIDER_URI, "keycloak");
            }
        }
        Path edited = dir.resolve("edited.yaml"); YAML.writeValue(edited.toFile(), wrapper);

        CliTestFixtures.CliRun run = bind(fixture, edited, "dev");

        assertThat(run.exitCode()).isNotZero();
        assertThat(run.stderr()).contains("is incomplete", "no audience for urn:unfurl:test:agent.run",
                CliTestFixtures.IDENTITY_PROVIDER_URI + " does not need identity-context");
    }

    /** Ensure wrong keys, unknown profile constraints, substrate drift and unsafe release locators cannot create a release. */
    @Test void rejectsInvalidPublicationInputs(@TempDir Path dir) throws Exception {
        Fixture fixture = fixture(dir, "flow-only");
        Files.writeString(fixture.source().resolve("profiles/default.yaml"), "forbiddenCapabilities: [tool.call]\n", StandardOpenOption.APPEND);
        assertThat(publish(fixture).exitCode()).isNotZero();
        Files.copy(fixture.needs(), fixture.source().resolve("profiles/default.yaml"), StandardCopyOption.REPLACE_EXISTING);
        byte[] profile = Files.readAllBytes(fixture.profile());
        Files.writeString(fixture.profile(), "invalid: profile");
        assertThat(publish(fixture).exitCode()).isNotZero();
        Files.write(fixture.profile(), profile);
        var wrong = SigningTestFixtures.generateEcKeyPair();
        SigningTestFixtures.writePublicKeyPem(fixture.trust(), "pub.pem", wrong.getPublic());
        assertThat(publish(fixture).exitCode()).isNotZero();
        assertThat(Files.exists(release(fixture))).isFalse();
        assertThat(CliTestFixtures.run("assembly-verify", "--repository", fixture.repository().toString(), "--uri", URI,
                "--version", "../../outside", "--trust-keys", fixture.trust().toString()).exitCode()).isNotZero();
    }

    /**
     * Setup real compiler inputs, then initialize a publisher source using an existing catalog manifest and needs document. The
     * Foundry-bearing families ask for identity by default so the identity path is exercised; nothing forces it.
     */
    private Fixture fixture(Path dir, String family) throws Exception {
        return fixture(dir, family, !family.equals("flow-only"));
    }

    /**
     * Setup variant: optionally adds identity-context to the needs, which selects the identity provider component
     * (HLD-needs-driven-identity §4). The runtime component stays first so the source definition is built from it.
     */
    private Fixture fixture(Path dir, String family, boolean withIdentity) throws Exception {
        return fixture(dir, family, withIdentity, false);
    }

    /** Strict admission fixtures add the required DCP metadata/refusals before compilation hashes their bytes. */
    private Fixture fixture(Path dir, String family, boolean withIdentity, boolean strictAdmission) throws Exception {
        Path catalog = dir.resolve("catalog");
        List<String> runtimes = family.equals("flow-only") ? List.of("workflow.execute")
                : family.equals("foundry-only") ? List.of("agent.run") : List.of("workflow.execute", "agent.run");
        for (String capability : runtimes) {
            // The Foundry stand-in depends on identity-context like the real claim, so it is the protected service.
            if (capability.equals("agent.run")) CliTestFixtures.writeFoundryJar(catalog, capability + ".jar");
            else CliTestFixtures.writeCatalogJar(catalog, capability + ".jar", capability, capability);
        }
        List<String> capabilities = new ArrayList<>(runtimes);
        if (withIdentity) {
            CliTestFixtures.writeIdentityProviderJar(catalog);
            capabilities.add("identity-context");
        }
        if (strictAdmission) {
            try (var jars = Files.list(catalog)) {
                for (Path jar : jars.filter(path -> path.toString().endsWith(".jar")).toList()) completeAdmissionManifest(jar);
            }
        }
        Path needs = dir.resolve("needs.yaml");
        StringBuilder text = new StringBuilder("requiredCapabilities:\n");
        for (String capability : capabilities) text.append("  - capability: ").append(capability).append("\n    capabilityVersion: ^1\n");
        Files.writeString(needs, text);
        Path compiled = dir.resolve("compiled.yaml");
        assertOk(CliTestFixtures.run("compile", "--catalog", catalog.toString(), "--needs", needs.toString(), "--out", compiled.toString()));
        var pair = SigningTestFixtures.generateEcKeyPair();
        Path privateKey = SigningTestFixtures.writePrivateKeyPem(dir, "private.pem", pair.getPrivate());
        Path publicKey = SigningTestFixtures.writePublicKeyPem(dir, "public.pem", pair.getPublic());
        Path trust = dir.resolve("trust"); Files.createDirectories(trust);
        SigningTestFixtures.writePublicKeyPem(trust, "pub.pem", pair.getPublic());
        Path signed = dir.resolve("signed.yaml");
        assertOk(CliTestFixtures.run("sign", "--contract", compiled.toString(), "--key", privateKey.toString(), "--public-key", publicKey.toString(), "--out", signed.toString()));
        ObjectNode definition;
        try (JarFile jar = new JarFile(catalog.resolve(capabilities.get(0) + ".jar").toFile())) {
            definition = (ObjectNode) YAML.readTree(jar.getInputStream(jar.getJarEntry("META-INF/unfurl-catalog.yaml")));
        }
        ObjectNode claim = (ObjectNode) definition.get("claim");
        ((ObjectNode) claim.get("identity")).put("uri", URI).put("name", "Test composite");
        claim.putObject("metadata").put("dcp_version", "0.2.0").put("claim_version", "1.0.0");
        claim.putArray("refusals").addObject().put("concern", "workflow-execution-hosting").put("rationale", "The owning runtime hosts all execution");
        Path definitionFile = dir.resolve("definition.yaml"); YAML.writeValue(definitionFile.toFile(), definition);
        assertOk(CliTestFixtures.run("assembly-init", "--workspace", dir.toString(), "--family", family, "--name", "test",
                "--definition", definitionFile.toString(), "--needs", needs.toString(), "--profile", "default"));
        return new Fixture(dir, dir.resolve("assemblies").resolve(family).resolve("test"), catalog, needs, signed,
                CliSupport.defaultProfilePath(compiled), privateKey, publicKey, trust, dir.resolve("releases"));
    }

    /** Fixture Adapter: writes fully admissible component manifests while retaining every other jar resource. */
    private void completeAdmissionManifest(Path path) throws Exception {
        Map<String, byte[]> files = new LinkedHashMap<>();
        try (JarFile jar = new JarFile(path.toFile())) {
            for (var entry : jar.stream().filter(item -> !item.isDirectory()).toList()) {
                files.put(entry.getName(), jar.getInputStream(entry).readAllBytes());
            }
        }
        String manifest = "META-INF/unfurl-catalog.yaml";
        ObjectNode wrapper = (ObjectNode) YAML.readTree(files.get(manifest));
        ObjectNode claim = (ObjectNode) wrapper.path("claim");
        claim.putObject("metadata").put("dcp_version", "0.2.0")
                .put("claim_version", claim.path("identity").path("version").asText());
        if (claim.path("refusals").isEmpty()) claim.putArray("refusals").addObject()
                .put("concern", "unrelated-workload-hosting").put("rationale", "The owning runtime hosts unrelated execution");
        files.put(manifest, YAML.writeValueAsBytes(wrapper));
        try (var out = new java.util.jar.JarOutputStream(Files.newOutputStream(path))) {
            for (var entry : files.entrySet()) {
                out.putNextEntry(new java.util.jar.JarEntry(entry.getKey())); out.write(entry.getValue()); out.closeEntry();
            }
        }
    }

    /** Command helper: publish all required real inputs to the isolated local repository. */
    private CliTestFixtures.CliRun publish(Fixture f) {
        return CliTestFixtures.run("assembly-publish", "--source", f.source().toString(), "--profile", "default", "--version", "1.0.0",
                "--signed-contract", f.signed().toString(), "--substrate-profile", f.profile().toString(), "--catalog", f.catalog().toString(),
                "--repository", f.repository().toString(), "--key", f.privateKey().toString(), "--public-key", f.publicKey().toString(), "--trust-keys", f.trust().toString());
    }

    /** Command helper: offline release verification uses only the saved bundle and pinned public keys. */
    private CliTestFixtures.CliRun verify(Fixture f) {
        return CliTestFixtures.run("assembly-verify", "--repository", f.repository().toString(), "--uri", URI, "--version", "1.0.0", "--trust-keys", f.trust().toString());
    }

    /** Command helper: deployment-owner admission of caller-supplied bindings for one scoped revision. */
    private CliTestFixtures.CliRun bind(Fixture f, Path bindings, String env) {
        return CliTestFixtures.run("assembly-bind", "--repository", f.repository().toString(), "--deployment-repository", f.dir().resolve("deployments").toString(),
                "--uri", URI, "--version", "1.0.0", "--tenant", "acme", "--environment", env, "--revision", "r1", "--bindings", bindings.toString(),
                "--key", f.privateKey().toString(), "--public-key", f.publicKey().toString(), "--trust-keys", f.trust().toString());
    }

    /** Locator helper: use production key construction so tests inspect the actual stored bundle. */
    private Path release(Fixture f) throws Exception { return f.repository().resolve(AssemblyStorageService.releaseKey(URI, "1.0.0")); }

    /** Assertion helper: surface command diagnostics at the failing lifecycle boundary. */
    private void assertOk(CliTestFixtures.CliRun run) { assertThat(run.exitCode()).withFailMessage(run.stderr()).isZero(); }

    /** Value Object: paths belonging to one independently compiled and signed test assembly. */
    private record Fixture(Path dir, Path source, Path catalog, Path needs, Path signed, Path profile,
                           Path privateKey, Path publicKey, Path trust, Path repository) { }
}
