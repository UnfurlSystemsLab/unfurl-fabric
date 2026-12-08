package com.unfurl.fabric.studio;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.io.*;
import java.util.zip.*;
import static org.assertj.core.api.Assertions.*;

/** Repository conformance: immutable content identity, tenant ownership and archive safety precede deployment. */
class FileDeploymentRuntimeInputsTest {
    /** Exact bytes materialize only for the owning tenant, and stored tampering cannot reuse a trusted reference. */
    @Test void pinsTenantRuntimeConfiguration(@TempDir Path root) throws Exception {
        var store = new FileDeploymentRuntimeInputs(new StudioStateStore(root.resolve("state.json")));
        byte[] zip = archive("profiles/application.yaml", "example: true");
        String reference = store.store("tenant", zip);
        assertThat(store.store("tenant", zip)).isEqualTo(reference);
        Path snapshot = store.materialize("tenant", reference, root.resolve("snapshot"));
        assertThat(Files.readString(snapshot.resolve("profiles/application.yaml"))).isEqualTo("example: true");
        assertThatThrownBy(() -> store.materialize("other", reference, root.resolve("other"))).hasMessageContaining("unavailable");
        try (var walk = Files.walk(root.resolve("studio-runtime-inputs"))) {
            Path stored = walk.filter(path -> path.toString().endsWith(".zip")).findFirst().orElseThrow();
            Files.write(stored, archive("profiles/application.yaml", "tampered"));
        }
        assertThatThrownBy(() -> store.materialize("tenant", reference, root.resolve("tampered"))).hasMessageContaining("hash mismatch");
    }

    /** Rejects traversal and aliases before writing an archive to retained storage. */
    @Test void rejectsUnsafeArchives(@TempDir Path root) throws Exception {
        var store = new FileDeploymentRuntimeInputs(new StudioStateStore(root.resolve("state.json")));
        for (String name : new String[] {"../outside", "/absolute", "profiles/../outside", "C:/windows", "profiles\\outside", "./alias"})
            assertThatThrownBy(() -> store.store("tenant", archive(name, "input"))).hasMessageContaining("Unsafe");
        assertThatThrownBy(() -> store.store("tenant", "not zip".getBytes())).hasMessageContaining("must contain");
        assertThat(Files.exists(root.resolve("studio-runtime-inputs"))).isFalse();
    }

    /**
     * Secret-mount convention: a file inside any folder named secrets is refused on upload and again on materialization
     * (an archive stored before the rule), while files merely named like secrets and empty secrets folders stay allowed.
     */
    @Test void refusesFilesInsideSecretsFolders(@TempDir Path root) throws Exception {
        var store = new FileDeploymentRuntimeInputs(new StudioStateStore(root.resolve("state.json")));
        for (String name : new String[] {"secrets/api-key", "quickstart/secrets/tenant-local/providers/google-api-key", "Secrets/key", "a/SECRETS/b"})
            assertThatThrownBy(() -> store.store("tenant", archive(name, "s3cr3t-content")))
                    .hasMessageContaining("inside a secrets folder").hasMessageNotContaining("s3cr3t-content");
        assertThat(Files.exists(root.resolve("studio-runtime-inputs"))).isFalse();
        String allowed = store.store("tenant", archive("notes/secrets", "plain", "config/secrets.yaml", "plain", "secrets/", null));
        Path snapshot = store.materialize("tenant", allowed, root.resolve("allowed"));
        assertThat(Files.isDirectory(snapshot.resolve("secrets"))).isTrue();
        assertThat(Files.readString(snapshot.resolve("config/secrets.yaml"))).isEqualTo("plain");
        assertThat(Files.readString(snapshot.resolve("notes/secrets"))).isEqualTo("plain");
        // An archive retained before this rule existed is refused when a deployment materializes it.
        byte[] legacy = archive("profiles/profile.yaml", "plain", "secrets/api-key", "value");
        String digest = com.unfurl.fabric.deploy.DeploymentWorkspace.hash(legacy);
        Path tenantFolder;
        try (var walk = Files.list(root.resolve("studio-runtime-inputs"))) { tenantFolder = walk.findFirst().orElseThrow(); }
        Files.write(tenantFolder.resolve(digest + ".zip"), legacy);
        assertThatThrownBy(() -> store.materialize("tenant", "sha256:" + digest, root.resolve("legacy")))
                .hasMessageContaining("inside a secrets folder");
    }

    /** Fixture factory: creates actual ZIP bytes rather than bypassing extraction validation; a null value is a directory entry. */
    private static byte[] archive(String... namesAndValues) throws IOException {
        var bytes = new ByteArrayOutputStream();
        try (var zip = new ZipOutputStream(bytes)) {
            for (int index = 0; index < namesAndValues.length; index += 2) {
                zip.putNextEntry(new ZipEntry(namesAndValues[index]));
                if (namesAndValues[index + 1] != null) zip.write(namesAndValues[index + 1].getBytes());
                zip.closeEntry();
            }
        }
        return bytes.toByteArray();
    }
}
