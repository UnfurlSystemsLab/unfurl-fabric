package com.unfurl.fabric.studio;

import com.unfurl.substrate.ports.host.SecretResolver;
import java.util.List;

/** Repository port: tenant/environment provisioning with neutral host secret-reference resolution at runtime. */
public interface StudioDeploymentSecrets extends SecretResolver {
    /** Public metadata only: an opaque revision and provisioned names, never values or value-derived fingerprints. */
    record Status(String revision, List<String> configuredNames) {
        /** Freezes names so a client cannot mutate the repository view. */
        public Status { configuredNames = List.copyOf(configuredNames); }
    }
    /** Read-only availability for an environment. */
    Status status(String tenant, String environment);
    /** Revision-checked provisioning; plaintext is accepted only at this write boundary. */
    Status put(String tenant, String environment, String name, String expectedRevision, char[] value);
    /** Revision-checked removal; deletion never exposes the prior value. */
    Status remove(String tenant, String environment, String name, String expectedRevision);
}
