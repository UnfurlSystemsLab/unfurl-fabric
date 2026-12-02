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

    /** Fixture factory: creates actual ZIP bytes rather than bypassing extraction validation. */
    private static byte[] archive(String name, String value) throws IOException {
        var bytes = new ByteArrayOutputStream();
        try (var zip = new ZipOutputStream(bytes)) { zip.putNextEntry(new ZipEntry(name)); zip.write(value.getBytes()); zip.closeEntry(); }
        return bytes.toByteArray();
    }
}
