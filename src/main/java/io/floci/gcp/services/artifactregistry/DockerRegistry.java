package io.floci.gcp.services.artifactregistry;

import io.floci.core.docker.ContainerDetector;
import io.floci.core.docker.ContainerTeardown;
import io.floci.core.docker.RetryingTarCopier;
import io.floci.gcp.config.EmulatorConfig;
import io.floci.gcp.core.common.GcpException;
import io.floci.gcp.core.common.docker.ContainerBuilder;
import io.floci.gcp.core.common.docker.ContainerLifecycleManager;
import io.floci.gcp.core.common.docker.ContainerLifecycleManager.ContainerInfo;
import io.floci.gcp.core.common.docker.ContainerSpec;
import io.floci.gcp.core.common.docker.ContainerStorageHelper;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.bouncycastle.crypto.generators.OpenBSDBCrypt;
import org.jboss.logging.Logger;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.Base64;
import java.util.HexFormat;

/**
 * The one {@code registry:2} container that stores the images of every Docker repository. It starts on first use
 * and answers only floci-gcp, by a password that is new in every run, so that nothing skips the checks of
 * {@link DockerRegistryRoute}, which serves it on floci-gcp's own port.
 *
 * <p>Its volume holds the images. Memory mode has a volume of its own, which is removed with the container, since
 * the repositories do not survive a restart either.
 *
 * <p>Shared code: other Floci emulators have their own copy. Replace this one when floci-core has it, see
 * <a href="https://github.com/floci-io/floci-core/issues/48">floci-core#48</a>.
 */
@ApplicationScoped
public class DockerRegistry implements ContainerTeardown {

    private static final Logger LOG = Logger.getLogger(DockerRegistry.class);
    private static final String BASE_NAME = "artifact-registry";
    private static final String DATA_PATH = "/var/lib/registry";
    private static final int PORT = 5000;
    private static final Duration PING_TIMEOUT = Duration.ofSeconds(5);
    private static final Duration START_TIMEOUT = Duration.ofSeconds(30);
    private static final long START_POLL_MS = 100;
    private static final String USER = "floci-gcp";
    /** In a directory that every image has. */
    private static final String HTPASSWD_DIRECTORY = "/etc";
    private static final String HTPASSWD_FILE = "floci-gcp-htpasswd";
    /** The lowest: the registry checks the hash on every request, and a random password cannot be guessed. */
    private static final int BCRYPT_COST = 4;

    private final ContainerBuilder containerBuilder;
    private final ContainerLifecycleManager lifecycleManager;
    private final ContainerDetector containerDetector;
    private final EmulatorConfig config;
    private final HttpClient http = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(5))
            .build();
    private final String authorization;
    private final byte[] htpasswd;

    private String containerId;
    private String url;
    private boolean stopped;

    @Inject
    public DockerRegistry(ContainerBuilder containerBuilder, ContainerLifecycleManager lifecycleManager,
                          ContainerDetector containerDetector, EmulatorConfig config) {
        this.containerBuilder = containerBuilder;
        this.lifecycleManager = lifecycleManager;
        this.containerDetector = containerDetector;
        this.config = config;
        SecureRandom random = new SecureRandom();
        byte[] secret = new byte[32];
        random.nextBytes(secret);
        byte[] salt = new byte[16];
        random.nextBytes(salt);
        String password = HexFormat.of().formatHex(secret);
        this.authorization = "Basic " + Base64.getEncoder()
                .encodeToString((USER + ":" + password).getBytes(StandardCharsets.UTF_8));
        this.htpasswd = (USER + ":" + OpenBSDBCrypt.generate("2y", password.toCharArray(), salt, BCRYPT_COST) + "\n")
                .getBytes(StandardCharsets.UTF_8);
    }

    /** The {@code Authorization} header that every request to the registry needs. */
    public String authorization() {
        return authorization;
    }

    /**
     * The registry's base URL. Starts the container on first use, and again when it no longer answers. The registry
     * is asked and not Docker, whose own failures must not replace a container that is serving, and asked twice,
     * since replacing one that is only slow would break the transfers it is serving.
     */
    public synchronized String ensureReady() {
        if (stopped) {
            throw GcpException.unavailable("The registry container is shutting down");
        }
        if (url == null || !answers(url) && !answers(url)) {
            start();
        }
        return url;
    }

    /** Stores a manifest under a tag or its digest, and returns the registry's answer. */
    public HttpResponse<String> putManifest(String registryUrl, String name, String reference, String mediaType,
                                            byte[] manifest) {
        HttpRequest request = HttpRequest.newBuilder(
                        URI.create(registryUrl + "/v2/" + name + "/manifests/" + reference))
                .timeout(Duration.ofSeconds(30))
                .header("Authorization", authorization)
                .header("Content-Type", mediaType)
                .PUT(HttpRequest.BodyPublishers.ofByteArray(manifest))
                .build();
        try {
            return http.send(request, HttpResponse.BodyHandlers.ofString());
        } catch (IOException e) {
            throw GcpException.unavailable("The registry container did not store the manifest: " + e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw GcpException.unavailable("Interrupted while storing the manifest");
        }
    }

    private void start() {
        String name = ContainerStorageHelper.dockerName(config, BASE_NAME);
        LOG.infof("Starting registry container %s", name);
        lifecycleManager.removeIfExists(name);
        ContainerBuilder.Builder builder = containerBuilder
                .newContainer(config.services().artifactregistry().defaultImage())
                .withName(name)
                .withLabels(ContainerStorageHelper.resourceIdentityLabels("artifactregistry", null, null, null))
                // Upload locations without a host, so that the client stays on floci-gcp's port.
                .withEnv("REGISTRY_HTTP_RELATIVEURLS", "true")
                .withEnv("REGISTRY_AUTH", "htpasswd")
                .withEnv("REGISTRY_AUTH_HTPASSWD_REALM", "floci-gcp")
                .withEnv("REGISTRY_AUTH_HTPASSWD_PATH", HTPASSWD_DIRECTORY + "/" + HTPASSWD_FILE)
                .withDockerNetwork(config.docker().network())
                .withLogRotation();
        if (containerDetector.isRunningInContainer()) {
            builder.withExposedPort(PORT);
        } else {
            builder.withLoopbackDynamicPort(PORT);
        }
        if (ContainerStorageHelper.isNamedVolumeMode(config)) {
            if (containerId == null && isMemoryMode()) {
                // Left by a run that was killed.
                lifecycleManager.removeVolume(volumeName());
            }
            ContainerStorageHelper.applyStorage(builder, lifecycleManager, volumeName(), DATA_PATH);
        } else {
            String hostPath =
                    ContainerStorageHelper.hostResourcePath(config, "artifactregistry", "registry").toString();
            ContainerStorageHelper.ensureHostDir(hostPath);
            builder.withBind(hostPath, DATA_PATH);
        }

        url = null;
        ContainerSpec spec = builder.build();
        String created = lifecycleManager.create(spec);
        ContainerInfo container;
        try {
            RetryingTarCopier.copyBytes(lifecycleManager.getDockerClient(), created, HTPASSWD_DIRECTORY,
                    HTPASSWD_FILE, htpasswd, 0444);
            container = lifecycleManager.startCreated(created, spec);
        } catch (RuntimeException e) {
            lifecycleManager.removeIfExists(created);
            throw e;
        }
        containerId = created;
        String started = "http://" + container.getEndpoint(PORT);
        awaitReady(started);
        url = started;
        LOG.infof("Registry container is ready at %s", url);
    }

    private boolean answers(String baseUrl) {
        HttpRequest ping = HttpRequest.newBuilder(URI.create(baseUrl + "/v2/"))
                .timeout(PING_TIMEOUT)
                .header("Authorization", authorization)
                .build();
        try {
            return http.send(ping, HttpResponse.BodyHandlers.discarding()).statusCode() == 200;
        } catch (IOException e) {
            LOG.debugf("Registry container does not answer: %s", e.getMessage());
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw GcpException.unavailable("Interrupted while waiting for the registry container");
        }
    }

    private void awaitReady(String baseUrl) {
        long deadline = System.nanoTime() + START_TIMEOUT.toNanos();
        while (System.nanoTime() < deadline) {
            if (answers(baseUrl)) {
                return;
            }
            try {
                Thread.sleep(START_POLL_MS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw GcpException.unavailable("Interrupted while starting the registry container");
            }
        }
        throw GcpException.unavailable("The registry container did not answer within " + START_TIMEOUT.toSeconds()
                + " seconds");
    }

    @Override
    public synchronized void stopManagedContainers() {
        stopped = true;
        if (containerId == null) {
            return;
        }
        lifecycleManager.stopAndRemove(containerId, null);
        containerId = null;
        url = null;
        if (ContainerStorageHelper.isNamedVolumeMode(config) && isMemoryMode()) {
            lifecycleManager.removeVolume(volumeName());
        }
    }

    @PreDestroy
    void shutdown() {
        stopManagedContainers();
    }

    /** Another name in memory mode, so that such a run does not remove the images of a persistent one. */
    private String volumeName() {
        return ContainerStorageHelper.dockerName(config, isMemoryMode() ? BASE_NAME + "-memory" : BASE_NAME);
    }

    private boolean isMemoryMode() {
        return "memory".equals(config.storage().mode());
    }
}
