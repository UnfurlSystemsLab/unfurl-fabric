package com.unfurl.fabric.studio;

import com.unfurl.substrate.ports.host.SecretResolver;
import java.util.List;

/**
 * Repository port: tenant/environment provisioning with neutral host secret-reference resolution at runtime.
 *
 * <p>A value is keyed by a launcher variable name (an ENV request) or by a {@code secret://<tenant>/<path>} reference
 * of the environment's tenant (a FILE request, unfurl-deploy-emitter HLD-E3 §5); {@code configuredNames} lists both.
 */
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
    /**
     * Environment-scoped read of one value by its key, a variable name or a reference: the one read both kinds of key
     * share at apply, so a reference never needs a second, nested reference grammar.
     *
     * @return the value, owned and erased by the caller, or empty when the environment holds none for the key
     * @throws IllegalArgumentException when the key is neither a valid name nor a reference of the tenant
     */
    java.util.Optional<com.unfurl.substrate.ports.host.SecretValue> resolveEntry(String tenant, String environment, String key);
}
