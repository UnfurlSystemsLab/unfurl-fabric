package com.unfurl.fabric.studio;

import com.unfurl.fabric.signing.FabricContractSigner;
import java.nio.file.Path;
import java.util.Optional;

/** Repository port: supplies tenant keys to the existing DCP signer without exposing private material to HTTP. */
public interface StudioSigningKeys {
    /** Public value object: status and downloadable public identity, never private bytes or filesystem paths. */
    record Status(boolean configured, String source, String fingerprint, String publicKeyPem, boolean trusted,
                  boolean trustManagedByOperator) {}
    /** Returns the tenant's public identity, or an explicit unconfigured status. */
    Status status(String tenant);
    /** Provisions a durable identity once; repeated requests do not rotate it. */
    Status generate(String tenant);
    /** Approves exactly the displayed public fingerprint in the tenant trust directory. */
    Status trust(String tenant, String fingerprint);
    /** Adapts the tenant identity to the existing Fabric/DCP signer. */
    Optional<FabricContractSigner> signer(String tenant);
    /** Names private storage for internal freshness hashing only, never an HTTP response. */
    Path keyPath(String tenant);
    /** Names a tenant trust directory only after explicit approval. */
    Path trustDirectory(String tenant);
}
