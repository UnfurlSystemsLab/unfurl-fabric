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

    /**
     * HLD-E3 §6.1: a FILE request is read by its reference and handed over under its handoff variable, beside the ENV
     * launcher variable, with the store's revision; the handoff never carries an unrequested value.
     */
    @Test void handsOverFileRequestsByVariableWithTheRevision(@TempDir Path directory) throws Exception {
        Files.writeString(directory.resolve("emit-manifest.json"), "{\"requiredSecrets\":["
                + "{\"boundComponentId\":\"foundry\",\"form\":\"ENV\",\"reference\":\"UNFURL_FOUNDRY_CREDENTIAL_KEY\"},"
                + "{\"boundComponentId\":\"unfurl-foundry\",\"form\":\"FILE\",\"mountPath\":\"/opt/unfurl/foundry/secrets\","
                + "\"reference\":\"secret://a/providers/gemini\"}]}");
        var store = new FileStudioDeploymentSecrets(new StudioStateStore(directory.resolve("state.json")));
        var first = store.put("a", "local", "UNFURL_FOUNDRY_CREDENTIAL_KEY", "", "synthetic-credential".toCharArray());
        var second = store.put("a", "local", "secret://a/providers/gemini", first.revision(), "synthetic-provider".toCharArray());
        store.put("a", "local", "secret://a/providers/unrequested", second.revision(), "synthetic-other".toCharArray());
        String revision = store.status("a", "local").revision();
        var target = new DeploymentTarget("local-compose", "local", Optional.empty(), Optional.empty(), Map.of(), List.of());
        AtomicReference<String> handoff = new AtomicReference<>();
        var bridge = new StudioSecretApply();

        var result = bridge.apply(directory, target, "a", "local", store, false, effective -> {
            try { handoff.set(Files.readString(Path.of(effective.options().get("secretsFile")))); }
            catch (Exception failure) { throw new AssertionError(failure); }
            return new ApplyResult.Ok(List.of(), false);
        });

        assertThat(result).isInstanceOf(ApplyResult.Ok.class);
        assertThat(handoff.get()).isEqualTo("UNFURL_FOUNDRY_CREDENTIAL_KEY=\"synthetic-credential\"\n"
                + "UNFURL_SECRET__A__PROVIDERS__GEMINI=\"synthetic-provider\"\n"
                + "UNFURL_SECRET_REVISION=\"" + revision + "\"\n");
        bridge.apply(directory, target, "a", "local", store, true, effective -> {
            assertThat(effective.credentialRefs()).containsExactlyInAnyOrder("UNFURL_FOUNDRY_CREDENTIAL_KEY",
                    "UNFURL_SECRET__A__PROVIDERS__GEMINI", "UNFURL_SECRET_REVISION");
            return new ApplyResult.Ok(List.of(), true);
        });
    }

    /** A missing reference is named and nothing is applied; a plan naming another tenant's reference is refused (principle 6). */
    @Test void refusesMissingAndForeignReferences(@TempDir Path directory) throws Exception {
        var store = new FileStudioDeploymentSecrets(new StudioStateStore(directory.resolve("state.json")));
        var target = new DeploymentTarget("local-compose", "local", Optional.empty(), Optional.empty(), Map.of(), List.of());
        Files.writeString(directory.resolve("emit-manifest.json"), "{\"requiredSecrets\":[{\"boundComponentId\":\"f\","
                + "\"form\":\"FILE\",\"mountPath\":\"/opt/s\",\"reference\":\"secret://a/providers/missing\"}]}");
        assertThat(new StudioSecretApply().apply(directory, target, "a", "local", store, false,
                effective -> { throw new AssertionError("must not apply"); }))
                .isEqualTo(new ApplyResult.Failed("unbound Studio deployment secrets: secret://a/providers/missing"));
        Files.writeString(directory.resolve("emit-manifest.json"), "{\"requiredSecrets\":[{\"boundComponentId\":\"f\","
                + "\"form\":\"FILE\",\"mountPath\":\"/opt/s\",\"reference\":\"secret://b/providers/key\"}]}");
        assertThat(new StudioSecretApply().apply(directory, target, "a", "local", store, false,
                effective -> { throw new AssertionError("must not apply"); }))
                .isEqualTo(new ApplyResult.Failed("this plan's secret references name another tenant"));
    }
}
