package com.unfurl.fabric.deploy;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

/** Factory: one stable, tenant-scoped workload identity is shared by rendering, execution and observation. */
public final class DeploymentIdentity {
    /** Derives an environment identity without ambiguous concatenation or user-controlled resource names. */
    public static String instance(String tenant, String environment) {
        return UUID.nameUUIDFromBytes((tenant + "\u0000" + environment).getBytes(StandardCharsets.UTF_8)).toString();
    }
    /** Returns the Compose project corresponding to the same environment-owned deployment instance. */
    public static String composeProject(String tenant, String environment) { return "studio-" + instance(tenant, environment); }
    /** Utility namespace has no state. */
    private DeploymentIdentity() {}
}
