package com.unfurl.fabric.studio;

import com.unfurl.deployment.spi.DeploymentRuntimeInputs;
import com.unfurl.fabric.deploy.DeploymentWorkspace;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.zip.*;

/** Repository Adapter: private content-addressed runtime ZIP storage; extraction never follows caller paths or links. */
final class FileDeploymentRuntimeInputs implements DeploymentRuntimeInputs {
    static final int MAX_ARCHIVE = 16 * 1024 * 1024;
    private final Path root;

    /** Uses durable tenant storage; ephemeral Studio hosts explicitly refuse configuration uploads. */
    FileDeploymentRuntimeInputs(StudioStateStore store) {
        root = store == null ? null : store.path().toAbsolutePath().getParent().resolve("studio-runtime-inputs");
    }

    /** Validates before retention, and treats identical tenant uploads as an idempotent immutable write. */
    public synchronized String store(String tenant, byte[] archive) throws IOException {
        if (archive.length == 0 || archive.length > MAX_ARCHIVE) throw invalid("Archive must be 1..16 MiB");
        entries(archive, null);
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
        entries(bytes, destination);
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

    /** Bounded ZIP reader: rejects traversal, duplicates, path aliases, oversized expansion and empty/non-ZIP input. */
    private static void entries(byte[] bytes, Path destination) throws IOException {
        Set<String> names = new HashSet<>(); long total = 0; int files = 0;
        try (var zip = new ZipInputStream(new ByteArrayInputStream(bytes))) {
            ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                String name = entry.getName();
                if (name.endsWith("/")) name = name.substring(0, name.length() - 1);
                if (names.size() >= 5000 || name.length() > 512 || !names.add(name)
                        || Arrays.stream(name.split("/", -1)).anyMatch(part -> !part.matches("[A-Za-z0-9_.-]+") || part.equals(".") || part.equals(".."))
                        || name.split("/").length > 32) throw invalid("Unsafe or duplicate archive entry");
                Path output = destination == null ? null : DeploymentWorkspace.confined(destination, destination.resolve(name));
                if (entry.isDirectory()) { if (output != null) Files.createDirectories(output); continue; }
                // Secret-mount convention (LLD-deployment-lifecycle): secret values use the secret port, never a runtime input.
                if (insideSecretsFolder(name)) throw invalid("Runtime input contains a file inside a secrets folder; enter secret values in deployment secrets");
                files++;
                if (output != null) Files.createDirectories(output.getParent());
                try (OutputStream out = output == null ? OutputStream.nullOutputStream() : Files.newOutputStream(output, StandardOpenOption.CREATE_NEW)) {
                    byte[] buffer = new byte[16384]; int count;
                    while ((count = zip.read(buffer)) != -1) {
                        total += count;
                        if (total > 64 * 1024 * 1024L) throw invalid("Expanded runtime input exceeds 64 MiB");
                        out.write(buffer, 0, count);
                    }
                }
            }
        }
        if (files == 0) throw invalid("Runtime ZIP must contain configuration files");
    }

    /**
     * Guard: whether a file sits inside a folder named {@code secrets} in any letter case, the platform's secret-mount
     * convention. Only folders count, so a file merely named {@code secrets} is ordinary configuration, and an empty
     * {@code secrets/} directory entry carries no value and is allowed.
     */
    static boolean insideSecretsFolder(String name) {
        String[] parts = name.split("/");
        for (int index = 0; index < parts.length - 1; index++) if (parts[index].equalsIgnoreCase("secrets")) return true;
        return false;
    }

    /** Produces a stable diagnostic without echoing configuration contents. */
    private static IOException invalid(String message) { return new IOException("RUNTIME_INPUT_INVALID: " + message); }
}
