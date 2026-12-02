package com.unfurl.fabric.studio;

import com.unfurl.fabric.signing.FabricContractSigner;
import com.unfurl.fabric.signing.SigningKeyLoader;
import java.nio.file.*;
import java.nio.file.attribute.*;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.security.spec.*;
import java.util.*;

/** Filesystem Adapter: durable, owner-restricted tenant keys, separate from snapshots and export storage. */
public final class FileStudioSigningKeys implements StudioSigningKeys {
    private final Path root;

    /** Factory adapter: a state-backed server stores keys beside state; an ephemeral server refuses provisioning. */
    public FileStudioSigningKeys(StudioStateStore state) {
        root = state == null ? null : state.path().toAbsolutePath().getParent().resolve("studio-signing");
    }

    /** Returns public status by decoding the durable key pair; corrupt material is an explicit error. */
    @Override public synchronized Status status(String tenant) {
        KeyPair pair = read(tenant);
        if (pair == null) return new Status(false, "NONE", "", "", false, false);
        return new Status(true, "TENANT", SigningKeyLoader.fingerprintOf(pair.getPublic()),
                pem("PUBLIC KEY", pair.getPublic().getEncoded()), trustDirectory(tenant) != null, false);
    }

    /** Generates once using P-256; publishes a complete pair by rename, with no overwrite of an existing identity. */
    @Override public synchronized Status generate(String tenant) {
        if (root == null) throw new IllegalArgumentException("SIGNING_STORAGE_REQUIRED: durable Studio state is required");
        if (Files.exists(keyPath(tenant))) return status(tenant);
        Path temporary = null;
        try {
            secureDirectory(root);
            Path directory = keyPath(tenant).getParent();
            secureDirectory(directory);
            KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
            generator.initialize(new ECGenParameterSpec("secp256r1"));
            KeyPair pair = generator.generateKeyPair();
            temporary = Files.createTempFile(directory, "pending-", ".key");
            restrict(temporary, false);
            // A single complete file keeps public and private halves atomic across process restarts.
            Files.writeString(temporary, Base64.getEncoder().encodeToString(pair.getPrivate().getEncoded()) + "\n"
                    + Base64.getEncoder().encodeToString(pair.getPublic().getEncoded()), StandardCharsets.US_ASCII);
            try { Files.move(temporary, keyPath(tenant)); }
            catch (FileAlreadyExistsException concurrentProvision) { /* Another process provisioned the identity first. */ }
            return status(tenant);
        } catch (Exception failure) {
            throw new IllegalStateException("SIGNING_KEY_UNAVAILABLE: signing key could not be provisioned", failure);
        } finally {
            if (temporary != null) try { Files.deleteIfExists(temporary); } catch (java.io.IOException ignored) { /* No material is returned. */ }
        }
    }

    /** Writes only the explicitly approved public key to a separate verification directory; never self-trusts at generation. */
    @Override public synchronized Status trust(String tenant, String fingerprint) {
        Status current = status(tenant);
        if (!current.configured() || !current.fingerprint().equals(fingerprint))
            throw new IllegalArgumentException("SIGNING_FINGERPRINT_MISMATCH: approve the current signing fingerprint");
        try {
            Path directory = keyPath(tenant).getParent().resolve("trust");
            secureDirectory(directory);
            Path destination = directory.resolve("public.pem");
            if (!Files.exists(destination)) {
                Path temporary = Files.createTempFile(directory, "pending-", ".pem");
                try {
                    restrict(temporary, false);
                    Files.writeString(temporary, current.publicKeyPem(), StandardCharsets.US_ASCII);
                    Files.move(temporary, destination);
                } finally { Files.deleteIfExists(temporary); }
            }
            return status(tenant);
        } catch (java.io.IOException failure) {
            throw new IllegalStateException("SIGNING_TRUST_UNAVAILABLE: public key approval could not be stored", failure);
        }
    }

    /** Supplies the same existing signer used by operator-configured compile and DCP runtime bundles. */
    @Override public synchronized Optional<FabricContractSigner> signer(String tenant) {
        KeyPair pair = read(tenant);
        return pair == null ? Optional.empty() : Optional.of(new FabricContractSigner(pair.getPrivate(),
                "SHA256withECDSA", SigningKeyLoader.fingerprintOf(pair.getPublic())));
    }

    /** Hash-partitions tenant storage, preventing route identifiers from becoming filesystem paths. */
    @Override public Path keyPath(String tenant) {
        if (root == null) return null;
        try {
            String partition = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(tenant.getBytes(StandardCharsets.UTF_8)));
            return root.resolve(partition).resolve("identity.key");
        } catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }

    /** Returns only an independently persisted public approval; private key presence alone is never trust. */
    @Override public Path trustDirectory(String tenant) {
        Path key = keyPath(tenant);
        Path directory = key == null ? null : key.getParent().resolve("trust");
        return directory != null && Files.isRegularFile(directory.resolve("public.pem")) ? directory : null;
    }

    /** Reconstructs the PKCS#8/X.509 pair and checks its signature before allowing it to sign contracts. */
    private KeyPair read(String tenant) {
        Path path = keyPath(tenant);
        if (path == null || !Files.exists(path)) return null;
        try {
            if (Files.isSymbolicLink(path)) throw new GeneralSecurityException("symbolic key file");
            List<String> lines = Files.readAllLines(path, StandardCharsets.US_ASCII);
            if (lines.size() != 2) throw new GeneralSecurityException("invalid pair");
            KeyFactory factory = KeyFactory.getInstance("EC");
            KeyPair pair = new KeyPair(factory.generatePublic(new X509EncodedKeySpec(Base64.getDecoder().decode(lines.get(1)))),
                    factory.generatePrivate(new PKCS8EncodedKeySpec(Base64.getDecoder().decode(lines.get(0)))));
            Signature signature = Signature.getInstance("SHA256withECDSA");
            byte[] probe = "Studio signing key validation".getBytes(StandardCharsets.US_ASCII);
            signature.initSign(pair.getPrivate()); signature.update(probe); byte[] signed = signature.sign();
            signature.initVerify(pair.getPublic()); signature.update(probe);
            if (!signature.verify(signed)) throw new GeneralSecurityException("mismatched pair");
            return pair;
        } catch (Exception failure) {
            throw new IllegalStateException("SIGNING_KEY_UNAVAILABLE: stored signing key could not be read", failure);
        }
    }

    /** Formats the public identity for independent verification and public-key download. */
    private static String pem(String type, byte[] encoded) {
        return "-----BEGIN " + type + "-----\n" + Base64.getMimeEncoder(64, new byte[]{'\n'}).encodeToString(encoded)
                + "\n-----END " + type + "-----\n";
    }

    /** Creates private signing storage through the shared owner-only filesystem adapter. */
    private static void secureDirectory(Path directory) throws java.io.IOException {
        StudioPrivateFiles.directory(directory);
    }

    /** Applies the shared owner-only permission rule before writing signing key bytes. */
    private static void restrict(Path path, boolean directory) throws java.io.IOException {
        StudioPrivateFiles.restrict(path, directory);
    }
}
