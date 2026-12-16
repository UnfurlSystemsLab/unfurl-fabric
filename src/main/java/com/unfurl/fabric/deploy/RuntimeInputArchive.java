package com.unfurl.fabric.deploy;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Specification and bounded extractor for a runtime-input ZIP (unfurl-deployment LLD-deployment-lifecycle, D-SEQ): the
 * one reader of the bounds every runtime input obeys, shared by Studio's runtime-input store and by
 * {@code fabric emit --configuration} (Fabric HLD-authored-configuration-export section 11), so an export a command line
 * reads is held to exactly the rules Studio stores it under.
 *
 * <p>Rules: 1..16 MiB archive; at most 5000 entries, each name at most 512 characters and 32 segments of
 * {@code [A-Za-z0-9_.-]+}, never {@code .} or {@code ..}, never twice; at most 64 MiB expanded; no file inside a folder
 * named {@code secrets} in any letter case (secret values use the secret port); at least one file. Extraction never
 * follows caller paths or links and refuses to overwrite.
 */
public final class RuntimeInputArchive {
    /** The largest archive, in bytes. */
    public static final int MAX_ARCHIVE = 16 * 1024 * 1024;
    /** The largest expanded size, in bytes. */
    public static final long MAX_EXPANDED = 64L * 1024 * 1024;
    /** The most entries. */
    public static final int MAX_ENTRIES = 5000;

    private RuntimeInputArchive() {
    }

    /**
     * Checks an archive against every rule without writing anything.
     *
     * @throws IOException {@code RUNTIME_INPUT_INVALID} naming the broken rule, never the content
     */
    public static void check(byte[] archive) throws IOException {
        read(archive, null);
    }

    /**
     * Checks an archive and extracts it into {@code destination}, which must exist and be empty of the archive's names.
     *
     * @return {@code destination}
     * @throws IOException {@code RUNTIME_INPUT_INVALID} naming the broken rule; files already written stay for the caller
     *                     to delete with its folder
     */
    public static Path extract(byte[] archive, Path destination) throws IOException {
        read(archive, destination);
        return destination;
    }

    /**
     * Guard: whether a file sits inside a folder named {@code secrets} in any letter case, the platform's secret-mount
     * convention. Only folders count, so a file merely named {@code secrets} is ordinary configuration, and an empty
     * {@code secrets/} directory entry carries no value and is allowed.
     */
    public static boolean insideSecretsFolder(String name) {
        String[] parts = name.split("/");
        for (int index = 0; index < parts.length - 1; index++) if (parts[index].equalsIgnoreCase("secrets")) return true;
        return false;
    }

    /** Bounded ZIP reader: rejects traversal, duplicates, path aliases, oversized expansion and empty/non-ZIP input. */
    private static void read(byte[] bytes, Path destination) throws IOException {
        if (bytes == null || bytes.length == 0 || bytes.length > MAX_ARCHIVE) throw invalid("Archive must be 1..16 MiB");
        Set<String> names = new HashSet<>(); long total = 0; int files = 0;
        try (var zip = new ZipInputStream(new ByteArrayInputStream(bytes))) {
            ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                String name = entry.getName();
                if (name.endsWith("/")) name = name.substring(0, name.length() - 1);
                if (names.size() >= MAX_ENTRIES || name.length() > 512 || !names.add(name)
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
                        if (total > MAX_EXPANDED) throw invalid("Expanded runtime input exceeds 64 MiB");
                        out.write(buffer, 0, count);
                    }
                }
            }
        }
        if (files == 0) throw invalid("Runtime ZIP must contain configuration files");
    }

    /** Produces a stable diagnostic without echoing configuration contents. */
    private static IOException invalid(String message) { return new IOException("RUNTIME_INPUT_INVALID: " + message); }
}
