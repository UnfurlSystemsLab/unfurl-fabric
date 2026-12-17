package com.unfurl.fabric.deploy;

import com.unfurl.deploy.spi.ApplyFailureReason;
import com.unfurl.deploy.spi.ApplyResult;
import com.unfurl.deployment.policy.DeploymentTarget;
import com.unfurl.deployment.spi.DeploymentAdapter;
import com.unfurl.fabric.studio.StudioJson;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * LLD-fabric-studio-api, embedded executor: a failed target names its classified reasons in the operation message, and
 * Studio forwards only {@code failure:<n>} observations that re-parse, so neither a backend nor a worker can pass free
 * text to the browser.
 */
class StudioDeploymentApplyTest {
    private static final DeploymentTarget TARGET =
            new DeploymentTarget("test-target", "dev", null, null, Map.of(), List.of());
    private static final ApplyFailureReason PORT = ApplyFailureReason.portInUse("foundry", "127.0.0.1", 17979);
    private static final ApplyFailureReason UNHEALTHY = ApplyFailureReason.serviceUnhealthy("redis");

    /** Re-parsing reasons appear in the message in key order and are the only failure observations kept. */
    @Test
    void namesReParsedReasonsAndDropsEverythingElse(@TempDir Path root) throws Exception {
        var observations = new HashMap<String, String>();
        observations.put("failure:2", UNHEALTHY.text());
        observations.put("failure:1", PORT.text());
        observations.put("failure:3", "PORT_IN_USE: Bind for 127.0.0.1:1 failed; PROVIDER_KEY=do-not-forward-this");
        observations.put("failure:x", PORT.text());
        observations.put("failure:0", PORT.text());
        observations.put("docker-compose", "partial");

        ApplyResult result = StudioDeploymentApply.execute(adapter(new DeploymentAdapter.Result(false, "Worker APPLY failed", observations)),
                "op-1", DeploymentAdapter.Action.APPLY, plan(root), TARGET);

        assertThat(result).isInstanceOfSatisfying(ApplyResult.Failed.class, failed -> {
            assertThat(failed.detail()).isEqualTo("Target APPLY failed: " + PORT.text() + "; " + UNHEALTHY.text()
                    + "; inspect owned resources before retrying");
            assertThat(failed.reasons()).containsExactly(PORT, UNHEALTHY);
        });
        Map<String, String> retained = StudioJson.mapper().readValue(Files.readAllBytes(root.resolve("deployment-observation.json")),
                new com.fasterxml.jackson.core.type.TypeReference<Map<String, String>>() {});
        assertThat(retained).containsOnly(Map.entry("docker-compose", "partial"),
                Map.entry("failure:1", PORT.text()), Map.entry("failure:2", UNHEALTHY.text()));
        assertThat(Files.readString(root.resolve("deployment-observation.json"))).doesNotContain("do-not-forward-this");
    }

    /** Without a re-parsing reason the message stays generic; a lifecycle action uses its own name. */
    @Test
    void staysGenericWithoutReasons(@TempDir Path root) throws Exception {
        ApplyResult result = StudioDeploymentApply.execute(adapter(new DeploymentAdapter.Result(false, "raw tool text: secret",
                Map.of("failure:1", "free text from a tool"))), "op-2", DeploymentAdapter.Action.STOP, plan(root), TARGET);

        assertThat(result).isInstanceOfSatisfying(ApplyResult.Failed.class, failed -> {
            assertThat(failed.detail()).isEqualTo("Target STOP failed; inspect owned resources before retrying");
            assertThat(failed.reasons()).isEmpty();
        });
    }

    /** The worker's refusal before any apply keeps its own message, as before. */
    @Test
    void keepsTheWorkerPreparationRefusal(@TempDir Path root) throws Exception {
        String refused = "Worker preparation refused; no target apply was attempted";

        ApplyResult result = StudioDeploymentApply.execute(adapter(new DeploymentAdapter.Result(false, refused, Map.of())),
                "op-3", DeploymentAdapter.Action.APPLY, plan(root), TARGET);

        assertThat(result).isInstanceOfSatisfying(ApplyResult.Failed.class, failed -> assertThat(failed.detail()).isEqualTo(refused));
    }

    /** At most eight reasons travel, in numeric key order, so a flood of observations cannot grow the message. */
    @Test
    void capsAndOrdersReasonsNumerically() {
        var observations = new HashMap<String, String>();
        for (int index = 1; index <= 12; index++) {
            observations.put("failure:" + index, ApplyFailureReason.serviceNotStarted("svc" + (100 + index)).text());
        }

        List<ApplyFailureReason> reasons = StudioDeploymentApply.failureReasons(observations);

        assertThat(reasons).hasSize(ApplyFailureReason.MAX_REASONS);
        assertThat(reasons.getFirst()).isEqualTo(ApplyFailureReason.serviceNotStarted("svc101"));
        assertThat(reasons.getLast()).isEqualTo(ApplyFailureReason.serviceNotStarted("svc108"));
    }

    /** A plan directory with a fresh parent, where execution writes its marker and observations. */
    private static Path plan(Path root) throws Exception {
        return Files.createDirectory(root.resolve("plan"));
    }

    /** Test double: a target that returns one fixed result for any command. */
    private static DeploymentAdapter adapter(DeploymentAdapter.Result result) {
        return new DeploymentAdapter() {
            /** Advertises apply and stop, the two actions these tests run. */
            public Descriptor descriptor() {
                return new Descriptor("test-target", "1", Set.of(Action.APPLY, Action.STOP), Set.of(), List.of());
            }
            /** Always available; availability is not under test. */
            public Availability availability(DeploymentTarget target) { return new Availability(true, "test"); }
            /** Returns the fixed result. */
            public Result execute(Command command) { return result; }
        };
    }
}
