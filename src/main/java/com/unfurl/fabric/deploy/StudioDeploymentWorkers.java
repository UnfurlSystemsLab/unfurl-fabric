package com.unfurl.fabric.deploy;

import com.unfurl.deployment.spi.*;
import com.unfurl.deployment.policy.DeploymentTarget;
import com.unfurl.fabric.studio.StudioJson;
import java.net.URI;
import java.nio.file.Path;
import java.util.*;

/** Strategy Factory: binds platform-owned worker profiles to existing target adapters without catalog registration. */
public final class StudioDeploymentWorkers {
    /** Platform configuration only: browser target options select an ID, never these credential or endpoint values. */
    public record Profile(String id, URI endpoint, Path tokenFile, boolean trustedNetwork, Set<String> kinds) {
        /** Rejects incomplete or ambiguous registrations at host startup. */
        public Profile {
            if (id == null || !id.matches("[a-zA-Z0-9_-]{1,64}") || tokenFile == null || !tokenFile.isAbsolute())
                throw new IllegalArgumentException("Invalid execution worker profile");
            kinds = Set.copyOf(kinds);
            if (kinds.isEmpty()) throw new IllegalArgumentException("Worker target kinds are required");
            new HttpDeploymentWorker(endpoint, tokenFile, trustedNetwork);
        }
    }
    private final Path root;
    private final Map<String, Profile> profiles;

    /** Factory: parses host configuration once; malformed configuration refuses startup rather than silently using local execution. */
    public static StudioDeploymentWorkers configured(Path root) {
        String value = System.getProperty("unfurl.studio.deployment.workers", System.getenv("UNFURL_STUDIO_DEPLOYMENT_WORKERS"));
        try {
            return new StudioDeploymentWorkers(root, value == null || value.isBlank() ? List.of()
                    : Arrays.asList(StudioJson.mapper().readValue(value, Profile[].class)));
        } catch (Exception invalid) { throw new IllegalArgumentException("Invalid platform execution worker configuration"); }
    }
    /** Creates a fixed profile registry against the controller's actual durable storage root. */
    public StudioDeploymentWorkers(Path root, List<Profile> profiles) {
        this.root = root == null ? null : root.toAbsolutePath().normalize();
        var values = new HashMap<String, Profile>();
        for (Profile profile : profiles) if (values.putIfAbsent(profile.id(), profile) != null)
            throw new IllegalArgumentException("Duplicate execution worker ID");
        this.profiles = Map.copyOf(values);
    }
    /** Projector: adds worker selection to target schemas when this platform actually has workers installed. */
    public DeploymentAdapter.Descriptor descriptor(DeploymentAdapter.Descriptor source) {
        if (profiles.values().stream().noneMatch(profile -> profile.kinds().contains(source.kind()))) return source;
        var inputs = new ArrayList<>(source.inputs());
        inputs.add(new DeploymentAdapter.Input("executionWorker", "Execution worker ID", false, false));
        return new DeploymentAdapter.Descriptor(source.kind(), source.version(), source.actions(), source.shapes(), inputs);
    }
    /** Factory: testing requires an explicit installed worker; it never falls back to executing requests on Studio. */
    public HttpDeploymentWorker functionalWorker(DeploymentTarget target) {
        Profile profile = profiles.get(target.options().get("executionWorker"));
        if (profile == null || !profile.kinds().contains(target.kind()) || root == null)
            throw new IllegalArgumentException("An authorized execution worker is required for functional testing");
        return new HttpDeploymentWorker(profile.endpoint(), profile.tokenFile(), profile.trustedNetwork());
    }
    /**
     * Selects exactly the requested execution location; unknown IDs and unsupported kinds never fall back locally. The
     * local adapter is decorated so an apply that cannot observe the authored-configuration seed says so
     * ({@link ConfigurationSeedObservations#withoutWorker}).
     */
    public DeploymentAdapter select(DeploymentAdapter local, String tenant, String environment, DeploymentTarget target) {
        String id = target.options().get("executionWorker");
        if (id == null || id.isBlank()) return ConfigurationSeedObservations.withoutWorker(local);
        Profile profile = profiles.get(id);
        if (profile == null || !profile.kinds().contains(target.kind()) || root == null)
            throw new IllegalArgumentException("Selected execution worker is not installed for this target");
        var worker = new HttpDeploymentWorker(profile.endpoint(), profile.tokenFile(), profile.trustedNetwork());
        var scope = new DeploymentWorker.Environment(tenant, environment);
        return new DeploymentAdapter() {
            /** Projects the installed target contract; execution location does not change application semantics. */
            public Descriptor descriptor() { return StudioDeploymentWorkers.this.descriptor(local.descriptor()); }
            /** Probes the selected destination rather than requiring tools in the Studio container. */
            public Availability availability(DeploymentTarget selected) { return worker.availability(scope, selected); }
            /** Pins the exact emitted tree and derived operation path before authenticated dispatch. */
            public Result execute(Command command) throws Exception {
                DeploymentWorker.Invocation invocation;
                try {
                    if (!descriptor().actions().contains(command.action()))
                        return new Result(false, "Worker action refused before dispatch", Map.of("refusalCode", "WORKER_ACTION_UNSUPPORTED"));
                    Path expected = DeploymentWorkspace.operation(root, tenant, environment, command.operationId()).resolve("out");
                    if (!command.directory().equals(expected))
                        return new Result(false, "Worker workspace refused before dispatch", Map.of("refusalCode", "WORKER_WORKSPACE_MISMATCH"));
                    DeploymentWorkspace.confined(root, expected);
                    invocation = new DeploymentWorker.Invocation(scope, command.operationId(), command.target(), DeploymentWorkspace.digest(expected), command.action());
                    com.unfurl.fabric.studio.StudioPrivateFiles.write(expected.getParent().resolve("worker-dispatch.json"),
                            StudioJson.mapper().writeValueAsBytes(Map.of("fingerprint", DeploymentWorkspace.invocationIdentity(invocation))), false);
                } catch (Exception refused) {
                    // No request has left this process; private preparation errors cannot imply uncertain target effects.
                    return new Result(false, "Worker preparation refused before dispatch", Map.of("refusalCode", "WORKER_PREPARATION_REFUSED"));
                }
                return worker.execute(invocation);
            }
        };
    }
}
