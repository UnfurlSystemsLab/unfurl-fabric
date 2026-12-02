package com.unfurl.fabric.deploy;

import com.unfurl.fabric.studio.*;
import com.unfurl.deployment.policy.DeploymentTarget;
import com.unfurl.deploy.spi.ApplyResult;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;
import static org.assertj.core.api.Assertions.*;

/** Apply bridge regressions: only requested names are resolved, dry-run creates no plaintext, and every exit cleans up. */
class StudioSecretApplyTest {
    /** Private handoff exists only during apply, contains only declared names, and is deleted after failures as well as success. */
    @Test void suppliesOnlyRequestedSecretsAndCleansUp(@TempDir Path directory) throws Exception {
        Files.writeString(directory.resolve("emit-manifest.json"), "{\"requiredSecrets\":[{\"name\":\"KEY\",\"boundComponentId\":\"foundry\",\"targetStoreHint\":\"local-compose-env\"}]}");
        var store = new FileStudioDeploymentSecrets(new StudioStateStore(directory.resolve("state.json")));
        var saved = store.put("a", "local", "KEY", "", "test-value-$\\\"".toCharArray());
        store.put("a", "local", "UNRELATED", saved.revision(), "other-private-value".toCharArray());
        var target = new DeploymentTarget("local-compose", "local", Optional.empty(), Optional.empty(), Map.of(), List.of());
        AtomicReference<Path> file = new AtomicReference<>();
        var bridge = new StudioSecretApply();
        var result = bridge.apply(directory, target, "a", "local", store, false, effective -> {
            Path path = Path.of(effective.options().get("secretsFile")); file.set(path);
            try { assertThat(Files.readString(path)).contains("KEY=").doesNotContain("UNRELATED", "other-private-value"); }
            catch (Exception failure) { throw new AssertionError(failure); }
            return new ApplyResult.Failed("deliberate process refusal");
        });
        assertThat(result).isInstanceOf(ApplyResult.Failed.class);
        assertThat(file.get()).doesNotExist();
        assertThat(file.get().getParent()).doesNotExist();
        bridge.apply(directory, target, "a", "local", store, true, effective -> {
            assertThat(effective.options()).doesNotContainKey("secretsFile");
            assertThat(effective.credentialRefs()).contains("KEY");
            return new ApplyResult.Ok(List.of(), true);
        });
        assertThatThrownBy(() -> bridge.apply(directory, target, "a", "local", store, false, effective -> {
            file.set(Path.of(effective.options().get("secretsFile"))); throw new IllegalStateException("failed process");
        })).hasMessage("failed process");
        assertThat(file.get()).doesNotExist();
        assertThat(bridge.apply(directory, target, "b", "local", store, true, effective -> { throw new AssertionError("must not apply missing secrets"); }))
                .isInstanceOf(ApplyResult.Failed.class);
    }
}
