package com.unfurl.fabric.deploy;

import java.io.*;
import java.nio.file.*;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.util.*;

/** Value Object factory: derives confined shared-workspace paths and content identities without accepting caller paths. */
public final class DeploymentWorkspace {
    /** Canonical request identity shared by controller and destination journals, independent of JSON property ordering. */
    public static String invocationIdentity(com.unfurl.deployment.spi.DeploymentWorker.Invocation invocation) throws IOException {
        var mapper = com.unfurl.fabric.studio.StudioJson.mapper().copy()
                .configure(com.fasterxml.jackson.databind.SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, true)
                .configure(com.fasterxml.jackson.databind.MapperFeature.SORT_PROPERTIES_ALPHABETICALLY, true);
        var tree = mapper.valueToTree(invocation);
        if (invocation.action() == com.unfurl.deployment.spi.DeploymentAdapter.Action.APPLY) ((com.fasterxml.jackson.databind.node.ObjectNode) tree).remove("action");
        return hash(mapper.writeValueAsBytes(tree));
    }
    /** Derives the existing Studio tenant/environment storage key, preserving previously journaled paths. */
    public static Path environment(Path stateRoot, String tenant, String environment) {
        return stateRoot.resolve("studio-deployments").resolve(hash(tenant.getBytes(StandardCharsets.UTF_8)))
                .resolve(hash(environment.getBytes(StandardCharsets.UTF_8)));
    }
    /** Derives an operation folder using a canonical UUID, never unchecked HTTP path text. */
    public static Path operation(Path stateRoot, String tenant, String environment, String id) {
        return environment(stateRoot, tenant, environment).resolve(UUID.fromString(id).toString());
    }
    /**
     * Deletes a temporary folder, deepest entries first, without following links out of it. A failure to delete is
     * reported, never ignored. Shared by Studio's temporary folders and the command line's unpacked inputs.
     */
    public static void deleteTree(Path root) throws IOException {
        try (var walk = Files.walk(root)) {
            for (Path path : walk.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
        }
    }
    /** Refuses traversal and every symbolic path component before reading a shared artifact or credential. */
    public static Path confined(Path root, Path candidate) throws IOException {
        root = root.toAbsolutePath().normalize(); candidate = candidate.toAbsolutePath().normalize();
        if (!candidate.startsWith(root)) throw new IOException("Path is outside the execution workspace");
        Path cursor = root;
        if (Files.isSymbolicLink(cursor)) throw new IOException("Symbolic workspace paths are refused");
        for (Path part : root.relativize(candidate)) {
            cursor = cursor.resolve(part);
            if (Files.isSymbolicLink(cursor)) throw new IOException("Symbolic workspace paths are refused");
        }
        return candidate;
    }
    /** Streams a canonical directory digest; symlinks and excessive trees fail rather than escaping resource limits. */
    public static String digest(Path root) throws IOException {
        MessageDigest digest = digest(); long bytes = 0;
        try (var paths = Files.walk(root, 64)) {
            var entries = paths.sorted(Comparator.comparing(path -> root.relativize(path).toString().replace('\\', '/'))).limit(10001).toList();
            if (entries.size() > 10000) throw new IOException("Execution plan has too many files");
            for (Path path : entries) {
                confined(root, path);
                if (Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
                    if (root.relativize(path).getNameCount() >= 64) throw new IOException("Execution plan is too deep");
                    continue;
                }
                if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Unsupported execution artifact");
                MessageDigest file = digest();
                try (InputStream input = Files.newInputStream(path)) {
                    byte[] buffer = new byte[65536]; int count;
                    while ((count = input.read(buffer)) >= 0) {
                        bytes += count;
                        if (bytes > 1_073_741_824L) throw new IOException("Execution plan exceeds its byte limit");
                        file.update(buffer, 0, count);
                    }
                }
                digest.update((root.relativize(path).toString().replace('\\', '/') + "|" + HexFormat.of().formatHex(file.digest()) + "\n").getBytes(StandardCharsets.UTF_8));
            }
        }
        return HexFormat.of().formatHex(digest.digest());
    }
    /** Computes protocol metadata identities without printing the source bytes. */
    public static String hash(byte[] bytes) { return HexFormat.of().formatHex(digest().digest(bytes)); }
    /** Creates the mandated digest algorithm or fails if the runtime cannot provide it. */
    private static MessageDigest digest() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }
    /** Utility namespace, not an execution service. */
    private DeploymentWorkspace() {}
}
