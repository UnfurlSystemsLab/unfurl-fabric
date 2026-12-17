package com.unfurl.fabric.studio;

import com.unfurl.substrate.policy.ExecutionContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.util.*;
import static org.assertj.core.api.Assertions.*;

/** Encrypted store regressions: write-only metadata, durability, revision checks, scope isolation and authentication. */
class FileStudioDeploymentSecretsTest {
    /** Persists encrypted values, resolves only an exact tenant/environment reference, and survives server restart. */
    @Test void provisionsWithoutPlaintextPersistenceOrMetadata(@TempDir Path directory) throws Exception {
        var state = new StudioStateStore(directory.resolve("state.json"));
        var store = new FileStudioDeploymentSecrets(state);
        String value = "secret-test-key-$'\\-kept-private";
        assertThat(store.status("tenant-a", "local").revision()).isEmpty();
        var saved = store.put("tenant-a", "local", "CREDENTIAL_KEY", "", value.toCharArray());
        assertThat(saved.configuredNames()).containsExactly("CREDENTIAL_KEY");
        assertThat(StudioJson.mapper().writeValueAsString(saved)).doesNotContain(value);
        try (var paths = Files.walk(directory)) {
            for (Path file : paths.filter(Files::isRegularFile).toList())
                assertThat(new String(Files.readAllBytes(file), java.nio.charset.StandardCharsets.UTF_8)).doesNotContain(value);
        }
        var restarted = new FileStudioDeploymentSecrets(state);
        var context = new ExecutionContext("tenant-a", null, List.of(), List.of(), null, null, Map.of(), Map.of());
        try (var handle = restarted.resolve("secret://tenant-a/deployment-environments/local/CREDENTIAL_KEY", context).orElseThrow()) {
            assertThat(handle.reveal()).isEqualTo(value.toCharArray());
        }
        assertThat(restarted.resolve("secret://tenant-b/deployment-environments/local/CREDENTIAL_KEY", context)).isEmpty();
        assertThat(restarted.resolve("secret://tenant-a/deployment-environments/other/CREDENTIAL_KEY", context)).isEmpty();
        assertThat(restarted.resolve("secret://tenant-a/deployment-environments/local/CREDENTIAL_KEY", ExecutionContext.empty())).isEmpty();
        assertThatThrownBy(() -> restarted.put("tenant-a", "local", "CREDENTIAL_KEY", "", "replacement".toCharArray()))
                .isInstanceOf(FileStudioDeploymentSecrets.Conflict.class);
        assertThatThrownBy(() -> restarted.remove("tenant-a", "local", "CREDENTIAL_KEY", "stale"))
                .isInstanceOf(FileStudioDeploymentSecrets.Conflict.class);
        var removed = restarted.remove("tenant-a", "local", "CREDENTIAL_KEY", saved.revision());
        assertThat(removed.configuredNames()).isEmpty();
        assertThat(removed.revision()).isNotEqualTo(saved.revision()).isNotBlank();
    }

    /** Tampering and cross-environment copied ciphertext fail without including plaintext or cryptographic exception details. */
    @Test void authenticatesCiphertextAndScope(@TempDir Path directory) throws Exception {
        var state = new StudioStateStore(directory.resolve("state.json"));
        var store = new FileStudioDeploymentSecrets(state);
        store.put("a", "first", "KEY", "", "first-value".toCharArray());
        store.put("a", "second", "KEY", "", "second-value".toCharArray());
        List<Path> files;
        try (var paths = Files.walk(directory)) { files = paths.filter(path -> path.getFileName().toString().equals("secrets.enc")).toList(); }
        Files.copy(files.get(0), files.get(1), StandardCopyOption.REPLACE_EXISTING);
        boolean firstFails = false;
        try { store.status("a", "first"); } catch (IllegalStateException expected) { firstFails = true; }
        if (!firstFails) assertThatThrownBy(() -> store.status("a", "second")).hasMessageContaining("SECRET_STORAGE_UNAVAILABLE").hasNoCause();
        Files.writeString(files.get(0), "invalid confidential content");
        assertThatThrownBy(() -> { store.status("a", "first"); store.status("a", "second"); })
                .hasMessageNotContaining("confidential").hasNoCause();
    }

    /** Validation never echoes submitted content, and ephemeral provisioning cannot pretend to persist a runtime key. */
    @Test void refusesInvalidAndEphemeralValues(@TempDir Path directory) {
        var store = new FileStudioDeploymentSecrets(new StudioStateStore(directory.resolve("state.json")));
        assertThatThrownBy(() -> store.put("a", "local", "BAD-NAME", "", "private".toCharArray())).hasMessageNotContaining("private");
        assertThatThrownBy(() -> store.put("a", "local", "KEY", "", "private\nvalue".toCharArray())).hasMessageNotContaining("private");
        assertThatThrownBy(() -> new FileStudioDeploymentSecrets(null).put("a", "local", "KEY", "", "private".toCharArray()))
                .hasMessageContaining("SECRET_STORAGE_REQUIRED");
    }

    /** A missing encryption master key must not be silently regenerated while any encrypted environment remains. */
    @Test void refusesToReplaceMissingMasterKey(@TempDir Path directory) throws Exception {
        var store = new FileStudioDeploymentSecrets(new StudioStateStore(directory.resolve("state.json")));
        store.put("a", "local", "KEY", "", "existing-value".toCharArray());
        Path master = directory.resolve("studio-deployment-secrets/master.key");
        Files.delete(master);
        assertThatThrownBy(() -> store.put("a", "other", "KEY", "", "new-value".toCharArray()))
                .hasMessageContaining("SECRET_STORAGE_UNAVAILABLE");
        assertThat(master).doesNotExist();
    }

    /** HLD-E3 §5: a value may be keyed by a reference of the scope's tenant, read back only through resolveEntry. */
    @Test void keysValuesByReferenceOfTheTenant(@TempDir Path directory) throws Exception {
        var store = new FileStudioDeploymentSecrets(new StudioStateStore(directory.resolve("state.json")));
        var saved = store.put("tenant-a", "local", "secret://tenant-a/providers/gemini", "", "synthetic-key".toCharArray());
        assertThat(saved.configuredNames()).containsExactly("secret://tenant-a/providers/gemini");
        try (var value = store.resolveEntry("tenant-a", "local", "secret://tenant-a/providers/gemini").orElseThrow()) {
            assertThat(value.reveal()).isEqualTo("synthetic-key".toCharArray());
        }
        assertThat(store.resolveEntry("tenant-a", "other", "secret://tenant-a/providers/gemini")).isEmpty();
        for (String refused : List.of("secret://tenant-b/providers/gemini", "secret://tenant-a/../x", "secret://tenant-a/a//b",
                "lower-case-name")) {
            assertThatThrownBy(() -> store.put("tenant-a", "local", refused, saved.revision(), "v".toCharArray()))
                    .hasMessageStartingWith("SECRET_INPUT_INVALID").hasMessageNotContaining(refused);
            assertThatThrownBy(() -> store.resolveEntry("tenant-a", "local", refused)).hasMessageStartingWith("SECRET_INPUT_INVALID");
        }
        var removed = store.remove("tenant-a", "local", "secret://tenant-a/providers/gemini", saved.revision());
        assertThat(removed.configuredNames()).isEmpty();
    }
}
