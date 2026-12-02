package com.unfurl.fabric.studio;

import org.junit.jupiter.api.Test;
import java.util.Set;
import static org.assertj.core.api.Assertions.*;

/** Optional identity access paths: platform execution permission does not weaken authenticated tenant boundaries. */
class StudioDeploymentAuthorizationTest {
    /** Trusted-network operation remains available; authenticated membership alone does not authorize infrastructure changes. */
    @Test void requiresAnAuthorizedMemberWhenIdentityIsEnforced() {
        String before = System.getProperty("unfurl.studio.deployment.operators");
        try {
            System.setProperty("unfurl.studio.deployment.operators", "operator");
            var policy = new StudioAccessPolicy(true);
            assertThat(policy.authorizeDeployment(new StudioPrincipal("operator", "tenant", "tenant", Set.of("tenant"))).allowed()).isTrue();
            assertThat(policy.authorizeDeployment(new StudioPrincipal("viewer", "tenant", "tenant", Set.of("tenant"))).allowed()).isFalse();
            assertThat(policy.authorizeDeployment(new StudioPrincipal("operator", "tenant", "tenant", Set.of("other"))).allowed()).isFalse();
            assertThat(new StudioAccessPolicy(false).authorizeDeployment(new StudioPrincipal("", "tenant", "", Set.of())).allowed()).isTrue();
        } finally {
            if (before == null) System.clearProperty("unfurl.studio.deployment.operators");
            else System.setProperty("unfurl.studio.deployment.operators", before);
        }
    }
}
