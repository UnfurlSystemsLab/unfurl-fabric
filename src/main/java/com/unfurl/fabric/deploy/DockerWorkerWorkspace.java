package com.unfurl.fabric.deploy;

import com.unfurl.fabric.studio.StudioJson;
import com.unfurl.fabric.studio.StudioPrivateFiles;
import java.nio.file.*;
import java.util.concurrent.TimeUnit;

/** Infrastructure Adapter: verifies the worker and workload daemon refer to the same declared operation volume. */
final class DockerWorkerWorkspace {
    /** Refuses mismatched engines, names or subpaths before advertising a named-volume execution host. */
    static void verify(Path root, String volume) throws Exception {
        String container = System.getenv("HOSTNAME");
        if (container == null || !container.matches("[a-f0-9]{12,64}")) throw new IllegalArgumentException("Container worker identity is required");
        Path output = Files.createTempFile("unfurl-worker-mounts-", ".json");
        Process process = null;
        try {
            StudioPrivateFiles.restrict(output, false);
            process = new ProcessBuilder("docker", "inspect", "--format", "{{json .HostConfig.Mounts}}", container)
                    .redirectOutput(output.toFile()).redirectError(ProcessBuilder.Redirect.DISCARD).start();
            if (!process.waitFor(10, TimeUnit.SECONDS) || process.exitValue() != 0 || Files.size(output) > 65536)
                throw new IllegalStateException("Worker workspace volume could not be verified");
            var mounts = StudioJson.mapper().readTree(Files.readAllBytes(output));
            boolean matched = false;
            for (var mount : mounts) if (mount.path("Type").asText().equals("volume")
                    && mount.path("Source").asText().equals(volume)
                    && mount.path("Target").asText().equals(root.resolve("studio-deployments").toString())
                    && mount.path("VolumeOptions").path("Subpath").asText().equals("studio-deployments")) matched = true;
            if (!matched) throw new IllegalArgumentException("Worker workspace volume mapping does not match the execution daemon");
        } finally { if (process != null && process.isAlive()) process.destroyForcibly(); Files.deleteIfExists(output); }
    }
    /** Infrastructure utility, never a catalog plugin. */
    private DockerWorkerWorkspace() {}
}
