package com.unfurl.fabric.deploy;

import com.unfurl.dcp.authoredconfig.ConfigurationManifest;
import com.unfurl.dcp.authoredconfig.ConfigurationManifestCodec;
import com.unfurl.dcp.authoredconfig.ExportEnvelope;
import com.unfurl.deploy.spi.AuthoredConfigurationDelivery;
import com.unfurl.deployment.spi.ConfigurationExportReader.Answer;
import com.unfurl.deployment.spi.ConfigurationExportReader.Component;
import com.unfurl.deployment.spi.ConfigurationExportReader.Status;
import com.unfurl.fabric.signing.FabricContractSigner;
import com.unfurl.fabric.signing.SigningKeyLoader;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.spec.ECGenParameterSpec;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Tests the configuration export builder (Fabric HLD-authored-configuration-export sections 5 and 7.3): the same answers
 * give the same archive byte for byte, laid out and stamped as section 5.3 says, with a signed manifest pinned to the root
 * contract that the emitter's folder checks accept; components are ordered by claim, the undeclared are listed; and each
 * failing answer refuses the whole export with its code, naming every failing component.
 */
class ConfigurationExportBuilderTest {
    /** A really signed frozen root contract, as a deployment's DCP runtime bundle holds it. */
    private static final byte[] ROOT = com.unfurl.deploy.spi.ConfigurationExportFixture.ROOT;
    private static final ConfigurationManifest.Source SOURCE = new ConfigurationManifest.Source("deployment-1", "dev", "e".repeat(64));
    private static final ConfigurationExportBuilder.Declared FOUNDRY = new ConfigurationExportBuilder.Declared("urn:unfurl:foundry", "0.1.0", "foundry-authored@1");
    private static final ConfigurationExportBuilder.Declared CATALOG = new ConfigurationExportBuilder.Declared("urn:unfurl:catalog", "0.1.0", "catalog-views@1");
    private static final List<ConfigurationManifest.NotExportable> FLOW = List.of(
            new ConfigurationManifest.NotExportable("urn:unfurl:flow", "0.1.0", ConfigurationManifest.NotExportable.NOT_DECLARED));
    private static final KeyPair KEYS = keyPair();
    private static final FabricContractSigner SIGNER = new FabricContractSigner(KEYS.getPrivate(), "SHA256withECDSA",
            SigningKeyLoader.fingerprintOf(KEYS.getPublic()));

    @TempDir
    Path dir;

    /** Same answers, same bytes; the layout, order, stamps and manifest are section 5's, and the folder checks accept it. */
    @Test
    void buildsADeterministicSignedExport() throws Exception {
        List<ConfigurationExportBuilder.Declared> declared = List.of(FOUNDRY, CATALOG);
        List<Answer> answers = List.of(ok(FOUNDRY, Map.of("agents/b.json", "{\"b\":1}", "agents/a.json", "{\"a\":1}")),
                ok(CATALOG, Map.of("views/main.json", "{\"v\":1}")));

        var built = new ConfigurationExportBuilder().build("acme", ROOT, SOURCE, declared, FLOW, answers, SIGNER);
        var again = new ConfigurationExportBuilder().build("acme", ROOT, SOURCE, declared, FLOW, answers, SIGNER);

        assertThat(again.manifest()).isEqualTo(built.manifest());
        List<String> names = new ArrayList<>();
        try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(built.archive()))) {
            for (ZipEntry entry; (entry = zip.getNextEntry()) != null; ) {
                names.add(entry.getName());
                assertThat(entry.getTimeLocal()).isEqualTo(LocalDateTime.of(1980, 1, 1, 0, 0, 2));
                assertThat(entry.getExtra()).isNull();
                assertThat(entry.getMethod()).isEqualTo(ZipEntry.DEFLATED);
                Path target = dir.resolve("unpacked").resolve(entry.getName());
                Files.createDirectories(target.getParent());
                Files.write(target, zip.readAllBytes());
            }
        }
        assertThat(names).as("the catalog's claim orders first, so it is c1").containsExactly(
                "components/c1/views/main.json", "components/c2/agents/a.json", "components/c2/agents/b.json", "manifest.json");
        ConfigurationManifest manifest = AuthoredConfigurationDelivery.check(dir.resolve("unpacked"), "the export");
        assertThat(manifest).isEqualTo(built.manifest());
        assertThat(manifest.contractHash()).isEqualTo(ConfigurationManifestCodec.rootContractHash(ROOT));
        assertThat(manifest.notExportable()).isEqualTo(FLOW);
        assertThat(built.manifestSha256()).isEqualTo(DeploymentWorkspace.hash(Files.readAllBytes(dir.resolve("unpacked/manifest.json"))));
        assertThat(built.components()).extracting(ConfigurationExportBuilder.ComponentOutcome::claimUri, ConfigurationExportBuilder.ComponentOutcome::state,
                        ConfigurationExportBuilder.ComponentOutcome::files)
                .containsExactly(org.assertj.core.groups.Tuple.tuple("urn:unfurl:catalog", ConfigurationExportBuilder.State.INCLUDED, 1),
                        org.assertj.core.groups.Tuple.tuple("urn:unfurl:foundry", ConfigurationExportBuilder.State.INCLUDED, 2),
                        org.assertj.core.groups.Tuple.tuple("urn:unfurl:flow", ConfigurationExportBuilder.State.NOT_DECLARED, 0));
        assertThat(built.components().get(1).bundleDigest()).isEqualTo(ConfigurationManifestCodec.bundleDigest(manifest.components().get(1)));
        assertThat(ConfigurationManifestCodec.read(Files.readAllBytes(dir.resolve("unpacked/manifest.json"))).signature().signerKeyId())
                .isEqualTo(SIGNER.keyFingerprint());
    }

    /** A deployment with no declaring component still exports: everything is listed as not exportable. */
    @Test
    void exportsADeploymentWithNothingDeclared() {
        var built = new ConfigurationExportBuilder().build("acme", ROOT, SOURCE, List.of(), FLOW, List.of(), SIGNER);
        assertThat(built.manifest().components()).isEmpty();
        assertThat(built.manifest().notExportable()).isEqualTo(FLOW);
    }

    /** Each failing answer is its 7.3 code; the refusal carries the first failing component's code and names every failure. */
    @Test
    void refusesWithTheCodeOfEveryFailingComponent() {
        var builder = new ConfigurationExportBuilder();
        assertRefused(builder, Answer.without(component(FOUNDRY), Status.UNMAPPED), ConfigurationExportBuilder.SERVICE_UNMAPPED);
        assertRefused(builder, Answer.status(component(FOUNDRY), 403), ConfigurationExportBuilder.UNAUTHORIZED);
        assertRefused(builder, Answer.status(component(FOUNDRY), 500), ConfigurationExportBuilder.UNREACHABLE);
        assertRefused(builder, Answer.without(component(FOUNDRY), Status.TIMEOUT), ConfigurationExportBuilder.UNREACHABLE);
        assertRefused(builder, Answer.without(component(FOUNDRY), Status.UNREACHABLE), ConfigurationExportBuilder.UNREACHABLE);
        assertRefused(builder, Answer.without(component(FOUNDRY), Status.TOO_LARGE), ConfigurationExportBuilder.TOO_LARGE);
        Answer otherTenant = Answer.ok(component(FOUNDRY), ExportEnvelope.of("foundry-authored@1", "other", Map.of()).encode());
        assertRefused(builder, otherTenant, ConfigurationExportBuilder.INVALID);

        assertThatThrownBy(() -> builder.build("acme", ROOT, SOURCE, List.of(FOUNDRY, CATALOG), List.of(),
                List.of(Answer.without(component(FOUNDRY), Status.UNMAPPED), Answer.status(component(CATALOG), 401)), SIGNER))
                .isInstanceOfSatisfying(ConfigurationExportBuilder.Refused.class, refused -> {
                    assertThat(refused.code()).as("the catalog orders first").isEqualTo(ConfigurationExportBuilder.UNAUTHORIZED);
                    assertThat(refused.getMessage()).contains("urn:unfurl:catalog@0.1.0", "(and 1 more)");
                    assertThat(refused.components()).extracting(ConfigurationExportBuilder.ComponentOutcome::code)
                            .containsExactly(ConfigurationExportBuilder.UNAUTHORIZED, ConfigurationExportBuilder.SERVICE_UNMAPPED);
                });
    }

    private static void assertRefused(ConfigurationExportBuilder builder, Answer answer, String code) {
        assertThatThrownBy(() -> builder.build("acme", ROOT, SOURCE, List.of(FOUNDRY), List.of(), List.of(answer), SIGNER))
                .isInstanceOfSatisfying(ConfigurationExportBuilder.Refused.class, refused -> {
                    assertThat(refused.code()).isEqualTo(code);
                    assertThat(refused.components()).singleElement().extracting(ConfigurationExportBuilder.ComponentOutcome::state)
                            .isEqualTo(ConfigurationExportBuilder.State.FAILED);
                });
    }

    private static Answer ok(ConfigurationExportBuilder.Declared declared, Map<String, String> files) {
        TreeMap<String, byte[]> bytes = new TreeMap<>();
        files.forEach((path, content) -> bytes.put(path, content.getBytes(StandardCharsets.UTF_8)));
        return Answer.ok(component(declared), ExportEnvelope.of(declared.format(), "acme", bytes).encode());
    }

    private static Component component(ConfigurationExportBuilder.Declared declared) {
        return new Component(declared.claimUri(), declared.claimVersion(), "svc", "/export", declared.format());
    }

    private static KeyPair keyPair() {
        try {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
            generator.initialize(new ECGenParameterSpec("secp256r1"));
            return generator.generateKeyPair();
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }
}
