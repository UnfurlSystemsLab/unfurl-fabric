package com.unfurl.fabric.compile;

import com.unfurl.fabric.catalog.CatalogEntry;
import com.unfurl.fabric.catalog.ClaimDescriptor;
import com.unfurl.fabric.signing.FabricContractSigner;
import com.unfurl.fabric.signing.SigningKeyLoader;
import com.unfurl.fabric.signing.SigningTestFixtures;
import com.unfurl.fabric.testing.FabricTestFixtures;
import org.junit.jupiter.api.Test;
import java.io.ByteArrayInputStream;
import java.util.*;
import java.util.zip.ZipInputStream;
import static org.assertj.core.api.Assertions.*;

/** Runtime-bundle regressions: multiple selected artifacts can share one claim URI without duplicate ZIP filenames. */
class DcpRuntimeBundleWriterTest {
    /** Identical claims are bundled once while distinct claims at the same URI retain their independently pinned bytes. */
    @Test void disambiguatesUriCollisionsAndDeduplicatesIdenticalClaims() throws Exception {
        CatalogEntry first = pinned(FabricTestFixtures.entry("storage-s3", "storage.put"), "a".repeat(64));
        CatalogEntry second = pinned(FabricTestFixtures.entry("storage-s3", "storage.get"), "b".repeat(64));
        var pair = SigningTestFixtures.generateEcKeyPair();
        var signer = new FabricContractSigner(pair.getPrivate(), "SHA256withECDSA", SigningKeyLoader.fingerprintOf(pair.getPublic()));
        var writer = new DcpRuntimeBundleWriter();
        byte[] bundle = writer.write(SigningTestFixtures.sampleCompiledContract(), List.of(first, second, first), signer, signer.keyFingerprint());
        Map<String, String> claims = claimEntries(bundle);
        assertThat(claims).hasSize(2);
        assertThat(claims.keySet()).allSatisfy(name -> assertThat(name).contains("--").endsWith(".claim.json"));
        assertThat(String.join("\n", claims.values())).contains("storage.put", "storage.get");
        assertThat(claimEntries(writer.write(SigningTestFixtures.sampleCompiledContract(), List.of(first, first), signer, signer.keyFingerprint())))
                .hasSize(1).allSatisfy((name, content) -> assertThat(name).doesNotContain("--"));
    }

    /** Fixture Adapter: gives a synthetic claim its distinct canonical pin without changing its identity URI. */
    private static CatalogEntry pinned(CatalogEntry entry, String hash) {
        return new CatalogEntry(entry.artifact(), new ClaimDescriptor(entry.claimDescriptor().claim(), hash), entry.metadata(), entry.componentShapeProfile(), entry.localPath());
    }

    /** ZIP reader: enumerates only claims, and checks entry names are unique across the complete archive. */
    private static Map<String, String> claimEntries(byte[] bytes) throws Exception {
        Map<String, String> claims = new TreeMap<>();
        Set<String> names = new HashSet<>();
        try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(bytes))) {
            for (var entry = zip.getNextEntry(); entry != null; entry = zip.getNextEntry()) {
                assertThat(names.add(entry.getName())).isTrue();
                if (entry.getName().startsWith("claims/")) claims.put(entry.getName(), new String(zip.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8));
            }
        }
        return claims;
    }
}
