package com.unfurl.fabric.deploy;

import com.unfurl.deploy.core.EmitterBootstrap;
import com.unfurl.deployment.spi.DeploymentAdapters;
import java.net.InetSocketAddress;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.CountDownLatch;

/** Composition Root: starts a dedicated execution host from operator-owned configuration, independently of Studio. */
public final class DeploymentWorkerMain {
    /** Boots explicitly scoped adapters and transport authentication; startup never deploys an application. */
    public static void main(String[] args) throws Exception {
        if (args.length == 1 && args[0].equals("--check")) {
            var worker = new HttpDeploymentWorker(java.net.URI.create("http://127.0.0.1:" + required("UNFURL_WORKER_PORT")),
                    Path.of(required("UNFURL_WORKER_TOKEN_FILE")), true);
            boolean ready = worker.health().available();
            if (!ready) System.exit(1);
            return;
        }
        if (args.length != 0) throw new IllegalArgumentException("Unknown worker startup argument");
        Path root = Path.of(required("UNFURL_WORKER_STATE_ROOT")).toAbsolutePath().normalize();
        Path credentials = Path.of(required("UNFURL_WORKER_CREDENTIAL_ROOT")).toAbsolutePath().normalize();
        Path token = DeploymentWorkspace.confined(credentials, Path.of(required("UNFURL_WORKER_TOKEN_FILE")));
        if (!Files.isDirectory(root) || !Files.isDirectory(credentials)) throw new IllegalArgumentException("Worker platform directories are required");
        WorkerCredentials.provision(token);
        Set<String> tenants = values(required("UNFURL_WORKER_TENANTS"));
        Set<String> kinds = values(required("UNFURL_WORKER_KINDS"));
        var installed = new EmitterBootstrap().deploymentAdapters();
        var adapters = new DeploymentAdapters(kinds.stream().map(installed::require).toList());
        String deliveryMode = required("UNFURL_WORKER_DELIVERY");
        if (!deliveryMode.equals("native") && !deliveryMode.equals("named-volume")) throw new IllegalArgumentException("Explicit worker delivery mode is required");
        ComposeWorkerDelivery compose = deliveryMode.equals("named-volume")
                ? new ComposeWorkerDelivery(root, required("UNFURL_WORKER_VOLUME")) : ComposeWorkerDelivery.nativePaths(root);
        if (deliveryMode.equals("named-volume")) DockerWorkerWorkspace.verify(root, required("UNFURL_WORKER_VOLUME"));
        var server = new DeploymentWorkerServer(new InetSocketAddress(required("UNFURL_WORKER_BIND"),
                Integer.parseInt(required("UNFURL_WORKER_PORT"))), root, credentials, tenants,
                () -> readToken(token), adapters, (plan, target) -> {
                    if (!target.kind().equals("local-compose")) return target;
                    try { return compose.prepare(plan, target); }
                    catch (java.io.IOException failure) { throw new IllegalStateException("Worker delivery refused"); }
                });
        Runtime.getRuntime().addShutdownHook(new Thread(server::close, "deployment-worker-shutdown"));
        server.start();
        new CountDownLatch(1).await();
    }
    /** Reads operator-required settings without unsafe defaults for network or authorization scope. */
    private static String required(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) throw new IllegalArgumentException("Missing worker setting: " + name);
        return value;
    }
    /** Parses explicit allowlists; empty entries refuse startup rather than broadening authorization. */
    private static Set<String> values(String text) {
        var values = Arrays.stream(text.split(",", -1)).map(String::trim).toList();
        if (values.stream().anyMatch(String::isBlank)) throw new IllegalArgumentException("Empty worker scope");
        return Set.copyOf(values);
    }
    /** Credential supplier: reloads rotation without exposing file contents in runtime diagnostics. */
    private static String readToken(Path token) {
        try { return WorkerCredentials.read(token); }
        catch (java.io.IOException unavailable) { throw new IllegalStateException("Worker credential unavailable"); }
    }
    /** Static composition root only. */
    private DeploymentWorkerMain() {}
}
