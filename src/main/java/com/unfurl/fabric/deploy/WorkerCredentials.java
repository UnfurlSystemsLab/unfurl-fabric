package com.unfurl.fabric.deploy;

import com.unfurl.fabric.studio.StudioPrivateFiles;
import java.nio.file.*;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Base64;

/** Secret adapter: maintains a private platform credential file, never an application catalog or browser value. */
public final class WorkerCredentials {
    /** Provisions one random credential only at explicit worker startup; concurrent startup never replaces an existing key. */
    public static void provision(Path path) throws java.io.IOException {
        if (Files.exists(path, LinkOption.NOFOLLOW_LINKS)) { read(path); return; }
        byte[] random = new byte[32]; new SecureRandom().nextBytes(random);
        byte[] encoded = Base64.getUrlEncoder().withoutPadding().encode(random);
        try { StudioPrivateFiles.write(path, encoded, false); }
        catch (FileAlreadyExistsException race) { read(path); }
        finally { java.util.Arrays.fill(random, (byte) 0); java.util.Arrays.fill(encoded, (byte) 0); }
    }
    /** Reads a validated credential without exposing paths or contents in exception diagnostics. */
    public static String read(Path path) throws java.io.IOException {
        if (Files.isSymbolicLink(path) || !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || Files.size(path) > 256)
            throw new java.io.IOException("Worker credential is unavailable");
        String token = Files.readString(path, StandardCharsets.US_ASCII).trim();
        if (!token.matches("[A-Za-z0-9_-]{43}")) throw new java.io.IOException("Worker credential is invalid");
        return token;
    }
    /** Utility namespace with no retained plaintext credential state. */
    private WorkerCredentials() {}
}
