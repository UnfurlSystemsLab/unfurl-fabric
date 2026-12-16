package com.unfurl.fabric.studio;

import com.fasterxml.jackson.core.type.TypeReference;
import com.unfurl.substrate.ports.host.SecretValue;
import com.unfurl.substrate.policy.ExecutionContext;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.*;
import java.util.*;

/** Encrypted Repository Adapter: AES-GCM scoped secrets outside Studio state, exposed through SecretResolver only. */
public final class FileStudioDeploymentSecrets implements StudioDeploymentSecrets {
    private final Path root;
    private final SecureRandom random = new SecureRandom();

    /** Factory: durable state determines the separate secret directory; ephemeral servers cannot provision values. */
    public FileStudioDeploymentSecrets(StudioStateStore state) {
        root = state == null ? null : state.path().toAbsolutePath().getParent().resolve("studio-deployment-secrets");
    }

    /** Reads authenticated availability metadata; decryption remains internal and no value is returned. */
    @Override public synchronized Status status(String tenant, String environment) {
        Payload payload = read(tenant, environment);
        return new Status(payload.revision, payload.values.keySet().stream().sorted().toList());
    }

    /** Stores one value after input and revision checks; ciphertext publication is atomic and no value is returned. */
    @Override public synchronized Status put(String tenant, String environment, String name, String expectedRevision, char[] value) {
        validateKey(tenant, name);
        if (value == null || value.length == 0 || value.length > 16384) throw invalid();
        for (char character : value) if (character == '\0' || character == '\r' || character == '\n') throw invalid();
        String text = new String(value);
        if (!StandardCharsets.UTF_8.newEncoder().canEncode(text)) throw invalid();
        byte[] encoded = text.getBytes(StandardCharsets.UTF_8);
        try { if (encoded.length > 16384) throw invalid(); } finally { Arrays.fill(encoded, (byte) 0); }
        Payload payload = checked(tenant, environment, expectedRevision);
        payload.values.put(name, text);
        if (payload.values.size() > 128) throw new IllegalArgumentException("SECRET_LIMIT_REACHED: an environment supports at most 128 secret names");
        save(tenant, environment, payload);
        return status(tenant, environment);
    }

    /** Removes one provisioned name, retaining an opaque revision even when the environment becomes empty. */
    @Override public synchronized Status remove(String tenant, String environment, String name, String expectedRevision) {
        validateKey(tenant, name);
        Payload payload = checked(tenant, environment, expectedRevision);
        payload.values.remove(name);
        save(tenant, environment, payload);
        return status(tenant, environment);
    }

    /** Exact-reference resolution requires the caller's tenant and never falls back to process environment variables. */
    @Override public synchronized Optional<SecretValue> resolve(String reference, ExecutionContext context) {
        if (context == null || context.tenantId() == null || reference == null) return Optional.empty();
        String prefix = "secret://" + context.tenantId() + "/deployment-environments/";
        if (!reference.startsWith(prefix)) return Optional.empty();
        String[] parts = reference.substring(prefix.length()).split("/", -1);
        if (parts.length != 2) return Optional.empty();
        validateName(parts[1]);
        String value = read(context.tenantId(), parts[0]).values.get(parts[1]);
        return value == null ? Optional.empty() : Optional.of(new SecretValue(value.toCharArray()));
    }

    /** Environment-scoped read by key (a name or a reference of the tenant); decryption stays internal. */
    @Override public synchronized Optional<SecretValue> resolveEntry(String tenant, String environment, String key) {
        validateKey(tenant, key);
        String value = read(tenant, environment).values.get(key);
        return value == null ? Optional.empty() : Optional.of(new SecretValue(value.toCharArray()));
    }

    /** Validates a Compose environment name without ever including a submitted value in an exception. */
    public static void validateName(String name) {
        if (name == null || !name.matches("[A-Z_][A-Z0-9_]{0,127}")) throw invalid();
    }

    /**
     * Validates a store key: a launcher variable name, or a {@code secret://<tenant>/<path>} reference (HLD-E3 §5) whose
     * tenant is the scope's, so one tenant can never key a value under another tenant's reference.
     */
    public static void validateKey(String tenant, String key) {
        if (com.unfurl.deploy.spi.SecretReference.isReference(key)) {
            com.unfurl.deploy.spi.SecretReference reference;
            try { reference = com.unfurl.deploy.spi.SecretReference.parse(key); }
            catch (IllegalArgumentException malformed) { throw invalid(); }
            if (!reference.tenant().equals(tenant) || !reference.text().equals(key)) throw invalid();
            return;
        }
        validateName(key);
    }

    /** Opaque revision guard: prevents two editors from silently overwriting or deleting each other's provisioned values. */
    private Payload checked(String tenant, String environment, String expectedRevision) {
        if (root == null) throw new IllegalArgumentException("SECRET_STORAGE_REQUIRED: durable Studio state is required");
        Payload payload = read(tenant, environment);
        if (!payload.revision.equals(expectedRevision)) throw new Conflict();
        return payload;
    }

    /** Reads and authenticates a scoped envelope; decoding failures are sanitized so plaintext never enters errors/logs. */
    private Payload read(String tenant, String environment) {
        Path path = path(tenant, environment);
        if (path == null || !Files.exists(path)) return new Payload("", new TreeMap<>());
        byte[] plaintext = null;
        byte[] key = null;
        try {
            if (Files.isSymbolicLink(path)) throw new GeneralSecurityException();
            var envelope = StudioJson.mapper().readTree(Files.readAllBytes(path));
            key = master(false);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"),
                    new GCMParameterSpec(128, Base64.getDecoder().decode(envelope.path("nonce").asText())));
            cipher.updateAAD(scope(tenant, environment));
            plaintext = cipher.doFinal(Base64.getDecoder().decode(envelope.path("ciphertext").asText()));
            Map<String, String> values = StudioJson.mapper().readValue(plaintext, new TypeReference<Map<String, String>>() {});
            String revision = envelope.path("revision").asText();
            if (revision.isBlank()) throw new GeneralSecurityException();
            return new Payload(revision, new TreeMap<>(values));
        } catch (Exception failure) { throw unavailable(); }
        finally {
            if (plaintext != null) Arrays.fill(plaintext, (byte) 0);
            if (key != null) Arrays.fill(key, (byte) 0);
        }
    }

    /** Encrypts a complete environment map, binding the ciphertext to its tenant/environment to prevent copied-file reuse. */
    private void save(String tenant, String environment, Payload payload) {
        byte[] plaintext = null;
        byte[] key = null;
        try {
            key = master(true);
            byte[] nonce = new byte[12]; random.nextBytes(nonce);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, nonce));
            cipher.updateAAD(scope(tenant, environment));
            plaintext = StudioJson.mapper().writeValueAsBytes(payload.values);
            byte[] ciphertext = cipher.doFinal(plaintext);
            byte[] envelope = StudioJson.mapper().writeValueAsBytes(Map.of("revision", UUID.randomUUID().toString(),
                    "nonce", Base64.getEncoder().encodeToString(nonce), "ciphertext", Base64.getEncoder().encodeToString(ciphertext)));
            StudioPrivateFiles.write(path(tenant, environment), envelope, true);
        } catch (Exception failure) { throw unavailable(); }
        finally {
            if (plaintext != null) Arrays.fill(plaintext, (byte) 0);
            if (key != null) Arrays.fill(key, (byte) 0);
        }
    }

    /** Loads the owner-only local master key; only a provisioning write can create it and no existing key is overwritten. */
    private byte[] master(boolean create) throws Exception {
        Path target = root.resolve("master.key");
        if (!Files.exists(target) && create) {
            // Losing a master key must never silently create a replacement that strands existing ciphertext.
            if (Files.isDirectory(root)) try (var existing = Files.walk(root)) {
                if (existing.anyMatch(path -> path.getFileName().toString().equals("secrets.enc"))) throw new GeneralSecurityException();
            }
            byte[] generated = new byte[32]; random.nextBytes(generated);
            try { StudioPrivateFiles.write(target, generated, false); }
            catch (FileAlreadyExistsException concurrent) { /* Another process provisioned the same shared store first. */ }
            finally { Arrays.fill(generated, (byte) 0); }
        }
        if (Files.isSymbolicLink(target)) throw new GeneralSecurityException();
        byte[] key = Files.readAllBytes(target);
        if (key.length != 32) { Arrays.fill(key, (byte) 0); throw new GeneralSecurityException(); }
        return key;
    }

    /** Hash-partitions both scopes so untrusted route values cannot become path traversal. */
    private Path path(String tenant, String environment) {
        if (tenant == null || tenant.isBlank() || environment == null || !environment.matches("[a-z0-9][a-z0-9-]{0,62}"))
            throw new IllegalArgumentException("SECRET_SCOPE_INVALID: tenant and deployment environment are required");
        if (root == null) return null;
        return root.resolve(hash(tenant)).resolve(hash(environment)).resolve("secrets.enc");
    }

    /** Provides unambiguous authenticated associated data for an exact environment scope. */
    private static byte[] scope(String tenant, String environment) { return (tenant + "\0" + environment).getBytes(StandardCharsets.UTF_8); }

    /** Standard SHA-256 partition; this hash depends on scope names, never on secret values. */
    private static String hash(String value) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8))); }
        catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }

    /** Value-free validation refusal; no input is interpolated into the message. */
    private static IllegalArgumentException invalid() { return new IllegalArgumentException("SECRET_INPUT_INVALID: use a valid environment-variable name or a secret://<tenant>/<path> reference of this tenant, and a nonempty single-line value up to 16 KiB"); }
    /** Sanitized storage failure deliberately carries no cause that could contain plaintext JSON. */
    private static IllegalStateException unavailable() { return new IllegalStateException("SECRET_STORAGE_UNAVAILABLE: deployment secrets could not be read or saved"); }

    /** Internal mutable working copy; its redacted string form prevents accidental logging of values. */
    private static final class Payload {
        private final String revision;
        private final Map<String, String> values;
        /** Captures one decrypted revision for a single scoped operation. */
        private Payload(String revision, Map<String, String> values) { this.revision = revision; this.values = values; }
        /** Redaction invariant: debugger/log formatting never reveals the values. */
        @Override public String toString() { return "DeploymentSecrets[redacted]"; }
    }

    /** Optimistic-concurrency signal with no secret data. */
    public static final class Conflict extends IllegalArgumentException {
        /** Names the stale edit without echoing either revision or any value. */
        public Conflict() { super("SECRET_REVISION_CONFLICT: secret settings changed; refresh before saving"); }
    }
}
