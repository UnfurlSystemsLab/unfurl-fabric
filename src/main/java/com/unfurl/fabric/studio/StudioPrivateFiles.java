package com.unfurl.fabric.studio;

import java.io.IOException;
import java.nio.file.*;
import java.nio.file.attribute.*;
import java.util.*;

/** Filesystem Adapter: common owner-only storage rules for signing keys and deployment secret material. */
public final class StudioPrivateFiles {
    /** Creates a confined private directory before secret bytes are written; symbolic directories are refused. */
    public static void directory(Path directory) throws IOException {
        Files.createDirectories(directory);
        if (Files.isSymbolicLink(directory)) throw new IOException("symbolic private storage is not supported");
        restrict(directory, true);
    }

    /** Applies owner-only POSIX permissions or a Windows owner ACL, refusing unsupported filesystems. */
    public static void restrict(Path path, boolean directory) throws IOException {
        PosixFileAttributeView posix = Files.getFileAttributeView(path, PosixFileAttributeView.class);
        if (posix != null) {
            posix.setPermissions(PosixFilePermissions.fromString(directory ? "rwx------" : "rw-------"));
            return;
        }
        AclFileAttributeView acl = Files.getFileAttributeView(path, AclFileAttributeView.class);
        if (acl == null) throw new IOException("owner-only permissions are unavailable");
        AclEntry.Builder entry = AclEntry.newBuilder().setType(AclEntryType.ALLOW).setPrincipal(Files.getOwner(path))
                .setPermissions(EnumSet.allOf(AclEntryPermission.class));
        if (directory) entry.setFlags(AclEntryFlag.FILE_INHERIT, AclEntryFlag.DIRECTORY_INHERIT);
        acl.setAcl(List.of(entry.build()));
    }

    /** How long a replacing write keeps retrying a target a concurrent reader holds open, and how often. */
    private static final long REPLACE_BOUND_NANOS = 2_000_000_000L;
    private static final long REPLACE_RETRY_MILLIS = 10;

    /**
     * Atomically publishes a protected complete file; callers serialize updates to an existing target. A replacing write
     * retries its atomic move while the target is held open by a reader, which Windows refuses with
     * {@link AccessDeniedException} (LLD-fabric-studio-api, deployment journals); readers never see a partial file.
     */
    public static void write(Path target, byte[] bytes, boolean replace) throws IOException {
        directory(target.getParent());
        if (Files.isSymbolicLink(target)) throw new IOException("symbolic private files are not supported");
        Path pending = Files.createTempFile(target.getParent(), "pending-", ".private");
        try {
            restrict(pending, false);
            Files.write(pending, bytes);
            if (replace) replace(pending, target);
            else Files.move(pending, target);
        } finally { Files.deleteIfExists(pending); }
    }

    /**
     * Retry Strategy: the atomic replace, attempted again every {@value #REPLACE_RETRY_MILLIS} ms while the target is
     * open elsewhere, for at most two seconds; past that bound the refusal stands.
     */
    private static void replace(Path pending, Path target) throws IOException {
        long deadline = System.nanoTime() + REPLACE_BOUND_NANOS;
        while (true) {
            try {
                Files.move(pending, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                return;
            } catch (AccessDeniedException held) {
                if (System.nanoTime() >= deadline) throw held;
                try {
                    Thread.sleep(REPLACE_RETRY_MILLIS);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw held;
                }
            }
        }
    }

    /** Utility namespace; no mutable instance state. */
    private StudioPrivateFiles() {}
}
