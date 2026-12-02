package com.unfurl.fabric.cli;

import com.unfurl.fabric.studio.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import static org.assertj.core.api.Assertions.*;

/** CLI integration: Studio-provisioned values participate in actual apply prechecking without entering CLI output. */
class FabricCliStudioSecretsTest {
    /** Dry-run resolves an explicit saved scope; missing and cross-tenant scopes refuse before apply. */
    @Test void usesScopedStudioSecretsForApply(@TempDir Path dir) throws Exception {
        Path statePath = dir.resolve("state.json");
        var state = new StudioStateStore(statePath);
        var service = new StudioCatalogService(state, null);
        var environment = StudioJson.mapper().readValue("{\"expectedRevision\":0,\"target\":{\"kind\":\"local-compose\",\"environment\":\"local\"},\"bindings\":{}}", StudioDeploymentEnvironmentRequest.class);
        service.saveDeploymentEnvironment("a", "local", environment);
        service.saveDeploymentSecret("a", "local", "CREDENTIAL_KEY", "", "synthetic-value-not-for-output".toCharArray());
        Path target = dir.resolve("target.yaml");
        Files.writeString(target, "kind: local-compose\nenvironment: local\noptions: {}\ncredentialRefs: []\n");
        Files.writeString(dir.resolve("emit-manifest.json"), "{\"requiredSecrets\":[{\"name\":\"CREDENTIAL_KEY\",\"boundComponentId\":\"foundry\",\"targetStoreHint\":\"local-compose-env\"}]}");
        var result = CliTestFixtures.run("apply", "--plan", dir.toString(), "--target", target.toString(), "--dry-run",
                "--studio-tenant", "a", "--studio-environment", "local", "--studio-state-path", statePath.toString());
        assertThat(result.exitCode()).as(result.stderr()).isZero();
        assertThat(result.stdout() + result.stderr()).doesNotContain("synthetic-value-not-for-output");
        var wrongTenant = CliTestFixtures.run("apply", "--plan", dir.toString(), "--target", target.toString(), "--dry-run",
                "--studio-tenant", "b", "--studio-environment", "local", "--studio-state-path", statePath.toString());
        assertThat(wrongTenant.exitCode()).isNotZero();
        var incomplete = CliTestFixtures.run("apply", "--plan", dir.toString(), "--target", target.toString(), "--dry-run", "--studio-environment", "local");
        assertThat(incomplete.exitCode()).isNotZero();
    }
}
