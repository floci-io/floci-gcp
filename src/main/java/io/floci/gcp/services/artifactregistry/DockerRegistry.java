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
import java.util.Optional;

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
    /** So that the many requests of a push do not each wait for a ping. */
    private static final Duration ANSWER_TRUSTED_FOR = Duration.ofSeconds(1);
    /** Asked without the type of a manifest, the registry answers that there is none. */
    private static final String MANIFEST_TYPES = String.join(",",
            "application/vnd.oci.image.index.v1+json",
            "application/vnd.oci.image.manifest.v1+json",
            "application/vnd.docker.distribution.manifest.list.v2+json",
            "application/vnd.docker.distribution.manifest.v2+json");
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
    private volatile Answer lastAnswer;

    /** That the registry answered at a URL, and the {@link System#nanoTime} it did. */
    private record Answer(String url, long time) {

        boolean isRecent() {
            return System.nanoTime() - time < ANSWER_TRUSTED_FOR.toNanos();
        }
    }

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
    public String ensureReady() {
        Answer last = lastAnswer;
        return last != null && last.isRecent() ? last.url() : askOrStart();
    }

    private synchronized String askOrStart() {
        if (stopped) {
            throw GcpException.unavailable("The registry container is shutting down");
        }
        // Another request may have asked while this one waited.
        Answer last = lastAnswer;
        if (last != null && last.isRecent()) {
            return last.url();
        }
        if (url == null || !answers(url) && !answers(url)) {
            start();
        }
        lastAnswer = new Answer(url, System.nanoTime());
        return url;
    }

    /** Makes the next request ask the registry again, after one that could not reach it. */
    public void distrustLastAnswer() {
        lastAnswer = null;
    }

    /** The digest of the manifest that a tag names, or none for a new tag. */
    public Optional<String> manifestDigest(String registryUrl, String name, String tag) {
        HttpResponse<Void> answer = send(HttpRequest.newBuilder(manifestUri(registryUrl, name, tag))
                .header("Accept", MANIFEST_TYPES)
                .method("HEAD", HttpRequest.BodyPublishers.noBody()), HttpResponse.BodyHandlers.discarding());
        return switch (answer.statusCode()) {
            // Without a digest, the tag must not look like a new one.
            case 200 -> Optional.of(answer.headers().firstValue("Docker-Content-Digest").orElseThrow(
                    () -> GcpException.unavailable("The registry container named no digest for the tag " + tag)));
            case 404 -> Optional.empty();
            default -> throw GcpException.unavailable("The registry container answered " + answer.statusCode()
                    + " for the tag " + tag);
        };
    }

    /** Stores a manifest under a tag or its digest, and returns the registry's answer. */
    public HttpResponse<String> putManifest(String registryUrl, String name, String reference, String mediaType,
                                            byte[] manifest) {
        return send(HttpRequest.newBuilder(manifestUri(registryUrl, name, reference))
                .header("Content-Type", mediaType)
                .PUT(HttpRequest.BodyPublishers.ofByteArray(manifest)), HttpResponse.BodyHandlers.ofString());
    }

    private static URI manifestUri(String registryUrl, String name, String reference) {
        return URI.create(registryUrl + "/v2/" + name + "/manifests/" + reference);
    }

    private <T> HttpResponse<T> send(HttpRequest.Builder request, HttpResponse.BodyHandler<T> body) {
        try {
            return http.send(request.timeout(Duration.ofSeconds(30)).header("Authorization", authorization).build(),
                    body);
        } catch (IOException e) {
            distrustLastAnswer();
            throw GcpException.unavailable("The registry container did not answer: " + e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw GcpException.unavailable("Interrupted while waiting for the registry container");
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
        containerId = lifecycleManager.create(spec);
        try {
            RetryingTarCopier.copyBytes(lifecycleManager.getDockerClient(), containerId, HTPASSWD_DIRECTORY,
                    HTPASSWD_FILE, htpasswd, 0444);
            ContainerInfo container = lifecycleManager.startCreated(containerId, spec);
            String started = "http://" + container.getEndpoint(PORT);
            awaitReady(started);
            url = started;
        } catch (RuntimeException e) {
            // Its ID is kept: a next start must not take the volume for one that an earlier run left.
            lifecycleManager.removeIfExists(containerId);
            throw e;
        }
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
        lastAnswer = null;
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
