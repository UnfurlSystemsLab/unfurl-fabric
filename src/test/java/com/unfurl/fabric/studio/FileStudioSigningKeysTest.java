package com.unfurl.fabric.studio;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.nio.file.attribute.*;
import static org.assertj.core.api.Assertions.*;

/** Repository regressions: generated identity persistence, isolation, explicit approval and secret filesystem protection. */
class FileStudioSigningKeysTest {
    /** Host settings retain precedence and can never be replaced or trusted implicitly through tenant setup. */
    @Test void preservesOperatorSigningAndTrustSettings(@TempDir Path directory) throws Exception {
        StudioStateStore state = new StudioStateStore(directory.resolve("state.json"));
        FileStudioSigningKeys keys = new FileStudioSigningKeys(state);
        var tenantKey = keys.generate("tenant");
        var hostKey = keys.generate("host");
        Path privatePem = directory.resolve("operator-private.pem");
        Path publicPem = directory.resolve("operator-public.pem");
        Files.writeString(privatePem, "-----BEGIN PRIVATE KEY-----\n" + Files.readAllLines(keys.keyPath("host")).get(0) + "\n-----END PRIVATE KEY-----\n");
        Files.writeString(publicPem, hostKey.publicKeyPem());
        String previousPrivate = System.getProperty("unfurl.studio.signing.privateKey");
        String previousPublic = System.getProperty("unfurl.studio.signing.publicKey");
        String previousTrust = System.getProperty("unfurl.studio.trust.keysDir");
        try {
            System.setProperty("unfurl.studio.signing.privateKey", privatePem.toString());
            System.setProperty("unfurl.studio.signing.publicKey", publicPem.toString());
            StudioCatalogService service = new StudioCatalogService(state, null);
            assertThat(service.signingKey("tenant").source()).isEqualTo("OPERATOR");
            assertThat(service.signingKey("tenant").fingerprint()).isEqualTo(hostKey.fingerprint());
            assertThatThrownBy(() -> service.generateSigningKey("tenant")).hasMessageContaining("OPERATOR_MANAGED");
            assertThatThrownBy(() -> service.trustSigningKey("tenant", tenantKey.fingerprint())).hasMessageContaining("OPERATOR_MANAGED");
            System.clearProperty("unfurl.studio.signing.privateKey");
            System.clearProperty("unfurl.studio.signing.publicKey");
            System.setProperty("unfurl.studio.trust.keysDir", directory.resolve("operator-trust").toString());
            assertThat(service.signingKey("tenant").source()).isEqualTo("TENANT");
            assertThat(service.signingKey("tenant").trustManagedByOperator()).isTrue();
            assertThatThrownBy(() -> service.trustSigningKey("tenant", tenantKey.fingerprint())).hasMessageContaining("OPERATOR_MANAGED");
        } finally {
            restore("unfurl.studio.signing.privateKey", previousPrivate);
            restore("unfurl.studio.signing.publicKey", previousPublic);
            restore("unfurl.studio.trust.keysDir", previousTrust);
        }
    }

    /** Test cleanup: restore operator settings without leaking process-global configuration between scenarios. */
    private static void restore(String name, String value) {
        if (value == null) System.clearProperty(name); else System.setProperty(name, value);
    }
    /** A key is durable and idempotent, has no implicit trust, and can only approve its exact public fingerprint. */
    @Test void persistsAndSeparatelyApprovesTenantIdentity(@TempDir Path directory) throws Exception {
        StudioStateStore state = new StudioStateStore(directory.resolve("state.json"));
        FileStudioSigningKeys keys = new FileStudioSigningKeys(state);
        assertThat(keys.status("a").configured()).isFalse();
        var generated = keys.generate("a");
        assertThat(generated.configured()).isTrue();
        assertThat(generated.trusted()).isFalse();
        assertThat(generated.publicKeyPem()).contains("BEGIN PUBLIC KEY").doesNotContain("PRIVATE");
        assertThat(keys.generate("a")).isEqualTo(generated);
        assertThat(keys.status("b").configured()).isFalse();
        assertThat(keys.generate("../b").fingerprint()).isNotEqualTo(generated.fingerprint());
        assertThat(keys.keyPath("../b")).startsWith(directory.resolve("studio-signing"));
        assertThatThrownBy(() -> keys.trust("a", "wrong")).hasMessageContaining("FINGERPRINT_MISMATCH");
        assertThat(keys.trustDirectory("a")).isNull();
        assertThat(keys.trust("a", generated.fingerprint()).trusted()).isTrue();
        FileStudioSigningKeys restarted = new FileStudioSigningKeys(state);
        assertThat(restarted.status("a").fingerprint()).isEqualTo(generated.fingerprint());
        assertThat(restarted.status("a").trusted()).isTrue();
        assertThat(restarted.signer("a").orElseThrow().keyFingerprint()).isEqualTo(generated.fingerprint());
        assertThat(restarted.signer("b")).isEmpty();
        var posix = Files.getFileAttributeView(keys.keyPath("a"), PosixFileAttributeView.class);
        if (posix != null) assertThat(posix.readAttributes().permissions()).isEqualTo(PosixFilePermissions.fromString("rw-------"));
        else assertThat(Files.getFileAttributeView(keys.keyPath("a"), AclFileAttributeView.class).getAcl())
                .allSatisfy(entry -> assertThat(entry.principal()).isEqualTo(Files.getOwner(keys.keyPath("a"))));
        assertThat(StudioJson.mapper().writeValueAsString(state.load())).doesNotContain("PRIVATE", "identity.key", generated.publicKeyPem());
        Files.writeString(keys.keyPath("a"), "corrupt");
        assertThatThrownBy(() -> restarted.signer("a")).hasMessageContaining("SIGNING_KEY_UNAVAILABLE");
    }

    /** An ephemeral server must not imply that a key survives restart. */
    @Test void refusesEphemeralProvisioning() {
        assertThatThrownBy(() -> new FileStudioSigningKeys(null).generate("a")).hasMessageContaining("SIGNING_STORAGE_REQUIRED");
    }
}
