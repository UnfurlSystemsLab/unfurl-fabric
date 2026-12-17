package com.unfurl.fabric.studio;

import com.unfurl.deployment.spi.DeploymentRuntimeInputs;
import com.unfurl.fabric.deploy.DeploymentWorkspace;
import java.io.*;
import java.nio.file.*;
import java.util.*;

/**
 * Repository Adapter: private content-addressed runtime ZIP storage; every archive is checked and extracted by
 * {@link com.unfurl.fabric.deploy.RuntimeInputArchive}, which never follows caller paths or links.
 */
final class FileDeploymentRuntimeInputs implements DeploymentRuntimeInputs {
    static final int MAX_ARCHIVE = com.unfurl.fabric.deploy.RuntimeInputArchive.MAX_ARCHIVE;
    private final Path root;

    /** Uses durable tenant storage; ephemeral Studio hosts explicitly refuse configuration uploads. */
    FileDeploymentRuntimeInputs(StudioStateStore store) {
        root = store == null ? null : store.path().toAbsolutePath().getParent().resolve("studio-runtime-inputs");
    }

    /** Validates before retention, and treats identical tenant uploads as an idempotent immutable write. */
    public synchronized String store(String tenant, byte[] archive) throws IOException {
        if (archive.length == 0 || archive.length > MAX_ARCHIVE) throw invalid("Archive must be 1..16 MiB");
        com.unfurl.fabric.deploy.RuntimeInputArchive.check(archive);
        String reference = "sha256:" + DeploymentWorkspace.hash(archive);
        Path file = archive(tenant, reference);
        StudioPrivateFiles.directory(file.getParent());
        if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) StudioPrivateFiles.write(file, archive, false);
        else if (!DeploymentWorkspace.hash(Files.readAllBytes(file)).equals(reference.substring(7))) throw invalid("Stored input failed verification");
        return reference;
    }

    /** Rechecks tenant ownership, stored bytes and every ZIP member before creating a fresh snapshot. */
    public Path materialize(String tenant, String reference, Path destination) throws IOException {
        Path file = archive(tenant, reference);
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.size(file) > MAX_ARCHIVE) throw invalid("Runtime input is unavailable for this tenant");
        byte[] bytes = Files.readAllBytes(file);
        if (!DeploymentWorkspace.hash(bytes).equals(reference.substring(7))) throw invalid("Runtime input hash mismatch");
        Files.createDirectory(destination); StudioPrivateFiles.restrict(destination, true);
        com.unfurl.fabric.deploy.RuntimeInputArchive.extract(bytes, destination);
        return destination;
    }

    /** Derives a tenant key and content filename; reference parsing refuses all filesystem syntax. */
    private Path archive(String tenant, String reference) throws IOException {
        if (root == null) throw invalid("Durable Studio storage is required");
        if (reference == null || !reference.matches("sha256:[a-f0-9]{64}")) throw invalid("Expected sha256 runtime input reference");
        Path file = root.resolve(DeploymentWorkspace.hash(tenant.getBytes(java.nio.charset.StandardCharsets.UTF_8)))
                .resolve(reference.substring(7) + ".zip");
        return DeploymentWorkspace.confined(root, file);
    }

    /** Produces a stable diagnostic without echoing configuration contents. */
    private static IOException invalid(String message) { return new IOException("RUNTIME_INPUT_INVALID: " + message); }
}
