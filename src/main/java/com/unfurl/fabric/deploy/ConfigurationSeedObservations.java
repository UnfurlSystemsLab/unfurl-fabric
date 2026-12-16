package com.unfurl.fabric.deploy;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.unfurl.dcp.authoredconfig.AuthoredConfigurationException;
import com.unfurl.dcp.authoredconfig.SeedStatus;
import com.unfurl.deployment.policy.DeploymentTarget;
import com.unfurl.deployment.spi.ConfigurationExportReader;
import com.unfurl.deployment.spi.DeploymentAdapter;
import com.unfurl.deployment.spi.DeploymentWorker;
import com.unfurl.fabric.studio.StudioJson;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;

/**
 * Observer for the authored-configuration seed (unfurl-fabric HLD-authored-configuration-export section 9.3;
 * LLD-deployment-lifecycle, D-CX <em>Seed status after APPLY</em>): after a successful {@code APPLY} of a plan that carries
 * {@value #REQUEST_FILE}, each requested component's DCP A.16 {@code seed_status_path} is read once and its
 * {@link SeedStatus} becomes deployment observations.
 *
 * <ul>
 *   <li>{@code configurationSeed.<service>}: the state, with {@code .bundleDigest} and {@code .recordedDigest} when present;</li>
 *   <li>{@code configurationSeed.<service>} = {@value #UNOBSERVED} with {@code configurationSeed.<service>.reason}: the D-CX
 *       answer code, {@value #INVALID} for an answer outside DCP's shape, {@value #NO_PRINCIPAL} when identity is in the
 *       contract and no export principal is bound (nothing is sent), or {@value #NO_WORKER} for an apply without an
 *       execution worker;</li>
 *   <li>{@code configurationSeed} = {@value #REQUEST_INVALID} for a request that cannot be used. A service's keys always
 *       carry a suffix, so this one never collides with them.</li>
 * </ul>
 *
 * <p>It is observation only: nothing here throws into the apply, and no answer changes its result. A body is parsed
 * into the three DCP fields and dropped; no content is kept.</p>
 */
public final class ConfigurationSeedObservations {
    /** The request's file in the emitted plan, pinned by the plan's digest. */
    public static final String REQUEST_FILE = "configuration-seed-request.json";
    /** The observations' key prefix. */
    public static final String PREFIX = "configurationSeed";
    /** The state of a component whose seed could not be observed. */
    public static final String UNOBSERVED = "UNOBSERVED";
    /** Reason: the answer was outside DCP's {@link SeedStatus} shape. */
    public static final String INVALID = "INVALID";
    /** Reason: identity is in the contract and the platform binds no export principal for the service. */
    public static final String NO_PRINCIPAL = "NO_PRINCIPAL";
    /** Reason: the apply ran without an execution worker, which alone holds the endpoint mapping. */
    public static final String NO_WORKER = "NO_WORKER";
    /** The single observation for a request that cannot be used. */
    public static final String REQUEST_INVALID = "REQUEST_INVALID";
    /** The request's size bound, as D-CX's export request. */
    static final int MAX_REQUEST = 65536;
    private static final String CONTEXT_FILE = "functional-context.json";
    private static final ObjectMapper STRICT = StudioJson.mapper().copy().enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    private ConfigurationSeedObservations() {
    }

    /**
     * Worker step after a successful {@code APPLY}: reads the plan's request and each component's seed status through the
     * platform's endpoint mapping for the invocation's scope.
     *
     * @param invocation  the {@code APPLY} invocation
     * @param plan        its plan folder
     * @param credentials the worker's credential root; export principals live under {@code test-principals}, as D-CX's
     * @return the observations, empty when the plan has no request
     */
    public static Map<String, String> observe(DeploymentWorker.Invocation invocation, Path plan, Path credentials) {
        Map<String, HttpFunctionalTestRunner.Endpoint> endpoints;
        try {
            endpoints = WorkerServiceEndpoints.forScope(invocation.scope());
        } catch (Exception unbound) {
            endpoints = null;
        }
        return observe(invocation.scope().tenant(), invocation.target(), plan, credentials.resolve("test-principals"), endpoints);
    }

    /**
     * Template Method: request, identity, principal check, one bounded read per component, then the DCP parse.
     *
     * @param endpoints the platform's mapping for the scope, or null when it cannot be read (every component is then
     *                  {@code UNMAPPED}: nothing can be sent)
     */
    static Map<String, String> observe(String tenant, DeploymentTarget target, Path plan, Path principals,
                                       Map<String, HttpFunctionalTestRunner.Endpoint> endpoints) {
        Optional<ConfigurationExportReader.Request> request;
        boolean identity;
        try {
            request = request(plan, target);
            if (request.isEmpty()) return Map.of();
            identity = identity(plan);
        } catch (Exception unusable) {
            return Map.of(PREFIX, REQUEST_INVALID);
        }
        Map<String, String> observations = new TreeMap<>();
        Map<String, HttpFunctionalTestRunner.Endpoint> mapped = endpoints == null ? Map.of() : endpoints;
        List<ConfigurationExportReader.Component> readable = new ArrayList<>();
        for (ConfigurationExportReader.Component component : request.get().components()) {
            HttpFunctionalTestRunner.Endpoint endpoint = mapped.get(component.service());
            if (identity && endpoint != null && !principalBound(principals, endpoint)) {
                unobserved(observations, component.service(), NO_PRINCIPAL);
            } else {
                readable.add(component);
            }
        }
        if (readable.isEmpty()) return observations;
        List<ConfigurationExportReader.Answer> answers;
        try {
            answers = HttpConfigurationExportReader.seedStatus(tenant, mapped, principals, identity)
                    .read(new ConfigurationExportReader.Request(1, readable), () -> false);
        } catch (Exception unavailable) {
            // The reader turns every per-component failure into an answer; reaching here means it could not start at all.
            readable.forEach(component -> unobserved(observations, component.service(), ConfigurationExportReader.Status.UNREACHABLE.name()));
            return observations;
        }
        for (int index = 0; index < answers.size(); index++) {
            record(observations, readable.get(index).service(), answers.get(index));
        }
        return observations;
    }

    /**
     * The observations for an apply that cannot read: each requested service {@value #UNOBSERVED} with {@code reason}, or
     * {@value #REQUEST_INVALID}; empty when the plan has no request.
     */
    static Map<String, String> unobserved(Path plan, DeploymentTarget target, String reason) {
        try {
            Optional<ConfigurationExportReader.Request> request = request(plan, target);
            Map<String, String> observations = new TreeMap<>();
            request.ifPresent(value -> value.components().forEach(component -> unobserved(observations, component.service(), reason)));
            return observations;
        } catch (Exception unusable) {
            return Map.of(PREFIX, REQUEST_INVALID);
        }
    }

    /**
     * Decorator: the local adapter Studio uses when no execution worker is selected. A successful {@code APPLY} of a plan
     * with a request gains {@value #NO_WORKER} observations; every other call is the adapter's own.
     */
    public static DeploymentAdapter withoutWorker(DeploymentAdapter local) {
        Objects.requireNonNull(local, "local");
        return new DeploymentAdapter() {
            /** The local adapter's contract, unchanged. */
            @Override
            public Descriptor descriptor() {
                return local.descriptor();
            }

            /** The local adapter's probe, unchanged. */
            @Override
            public Availability availability(DeploymentTarget target) {
                return local.availability(target);
            }

            /** Runs the action; a successful {@code APPLY} adds the seed's {@value #NO_WORKER} observations. */
            @Override
            public Result execute(Command command) throws Exception {
                Result result = local.execute(command);
                if (!result.successful() || command.action() != Action.APPLY) return result;
                Map<String, String> seed = unobserved(command.directory(), command.target(), NO_WORKER);
                if (seed.isEmpty()) return result;
                Map<String, String> resources = new HashMap<>(result.resources());
                resources.putAll(seed);
                return new Result(true, result.message(), resources);
            }
        };
    }

    /**
     * The plan's request, read strictly within {@value #MAX_REQUEST} bytes; each service must be one the plan emitted.
     *
     * @return empty when the plan has no request
     * @throws IOException              when the file cannot be read
     * @throws IllegalArgumentException when it is over its bound, malformed, or names a service the plan did not emit
     */
    static Optional<ConfigurationExportReader.Request> request(Path plan, DeploymentTarget target) throws IOException {
        Path file = plan.resolve(REQUEST_FILE);
        if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) return Optional.empty();
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.size(file) > MAX_REQUEST) {
            throw new IllegalArgumentException("Seed status request unusable");
        }
        ConfigurationExportReader.Request request = STRICT.readValue(Files.readAllBytes(file), ConfigurationExportReader.Request.class);
        Set<String> services = EmittedServices.byAlias(plan, target.kind()).keySet();
        if (request.components().stream().anyMatch(component -> !services.contains(component.service()))) {
            throw new IllegalArgumentException("Seed status service must name a service in the plan");
        }
        return Optional.of(request);
    }

    /** Whether the signed composition carries identity, as Studio recorded it in the plan beside the request. */
    private static boolean identity(Path plan) throws IOException {
        JsonNode context = STRICT.readTree(Files.readAllBytes(plan.resolve(CONTEXT_FILE)));
        if (!context.path("identity").isBoolean()) throw new IllegalArgumentException("Signed identity context unavailable");
        return context.path("identity").asBoolean();
    }

    /** Whether the endpoint names a readable bearer token: with identity, nothing is sent without one. */
    private static boolean principalBound(Path principals, HttpFunctionalTestRunner.Endpoint endpoint) {
        if (endpoint.bearerTokenFile() == null) return false;
        try {
            WorkerServiceEndpoints.bearerToken(principals, endpoint);
            return true;
        } catch (Exception unavailable) {
            return false;
        }
    }

    /** One answer as observations: the parsed status, or {@value #UNOBSERVED} with its reason. */
    private static void record(Map<String, String> observations, String service, ConfigurationExportReader.Answer answer) {
        if (answer.status() != ConfigurationExportReader.Status.OK) {
            unobserved(observations, service, answer.status().name());
            return;
        }
        SeedStatus status;
        try {
            status = SeedStatus.parse(answer.body());
        } catch (AuthoredConfigurationException outsideShape) {
            unobserved(observations, service, INVALID);
            return;
        }
        String key = PREFIX + "." + service;
        observations.put(key, status.state().name());
        if (status.bundleDigest() != null) observations.put(key + ".bundleDigest", status.bundleDigest());
        if (status.recordedDigest() != null) observations.put(key + ".recordedDigest", status.recordedDigest());
    }

    /** A service whose seed was not observed, and why. */
    private static void unobserved(Map<String, String> observations, String service, String reason) {
        observations.put(PREFIX + "." + service, UNOBSERVED);
        observations.put(PREFIX + "." + service + ".reason", reason);
    }
}
