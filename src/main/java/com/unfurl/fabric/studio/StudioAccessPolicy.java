package com.unfurl.fabric.studio;

/** Authorization Strategy: separates tenant membership from permission to execute infrastructure changes. */
public final class StudioAccessPolicy {
    private final boolean enforceTenantMembership;

    public StudioAccessPolicy(boolean enforceTenantMembership) {
        this.enforceTenantMembership = enforceTenantMembership;
    }

    public StudioAccessDecision authorize(StudioPrincipal principal) {
        if (!enforceTenantMembership) {
            return StudioAccessDecision.allow();
        }
        if (principal.assertedTenant().isBlank() || !principal.routeTenant().equals(principal.assertedTenant())) {
            return StudioAccessDecision.deny("tenant header does not match route tenant");
        }
        if (principal.userId().isBlank()) {
            return StudioAccessDecision.deny("authenticated Studio user is required");
        }
        if (!principal.tenantMemberships().contains(principal.routeTenant())) {
            return StudioAccessDecision.deny("Studio user is not a member of route tenant");
        }
        return StudioAccessDecision.allow();
    }

    /** Authorization Strategy: trusted-network Studio keeps its existing path; authenticated deployments require an explicit platform operator. */
    public StudioAccessDecision authorizeDeployment(StudioPrincipal principal) {
        StudioAccessDecision membership = authorize(principal);
        if (!membership.allowed() || !enforceTenantMembership) return membership;
        String configured = System.getProperty("unfurl.studio.deployment.operators",
                System.getenv().getOrDefault("UNFURL_STUDIO_DEPLOYMENT_OPERATORS", ""));
        boolean operator = java.util.Arrays.stream(configured.split(",")).map(String::trim)
                .anyMatch(user -> !user.isEmpty() && user.equals(principal.userId()));
        return operator ? StudioAccessDecision.allow() : StudioAccessDecision.deny("Deployment requires a platform-authorized Studio operator");
    }
}
