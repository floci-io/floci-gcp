package io.floci.gcp.services.compute;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.BuildImageResultCallback;
import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.api.model.BuildResponseItem;
import com.github.dockerjava.api.model.Info;
import io.floci.core.docker.FlociLabels;
import io.floci.core.docker.RetryingTarCopier;
import io.floci.gcp.config.EmulatorConfig;
import io.floci.gcp.core.common.docker.ContainerBuilder;
import io.floci.gcp.core.common.docker.ContainerLifecycleManager;
import io.floci.gcp.core.common.docker.ContainerStorageHelper;
import io.floci.gcp.core.common.docker.ImageCacheService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import org.jboss.logging.Logger;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.Deque;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.TimeUnit;

/**
 * The images Compute instances boot: the catalog's distribution image plus systemd, sshd and the units in
 * {@code compute/guest}, and Docker for the ones that ship it. Each is built on first use and then reused, under a
 * tag that changes with the recipe.
 *
 * <p>Shared code: floci (AWS) builds images from classpath recipes too. Move the build to floci-core, see
 * <a href="https://github.com/floci-io/floci-core/issues/48">floci-core#48</a>.
 */
@ApplicationScoped
public class ComputeGuestImages {
    private static final Logger LOG = Logger.getLogger(ComputeGuestImages.class);
    static final String REPOSITORY = "floci-gcp-compute-guest";
    static final Duration BUILD_TIMEOUT = Duration.ofMinutes(15);
    /** The first release with {@code --security-opt writable-cgroups}, which lets systemd run unprivileged. */
    private static final int MINIMUM_DOCKER_MAJOR = 28;
    private static final List<String> RECIPE = List.of("Dockerfile", "install.sh", "floci-metadata.service",
            "floci-metadata.sh", "floci-power.sh", "floci-power.conf",
            "floci-ssh-host-keys.service", "docker.sh", "floci-docker.service", "floci-docker.sh");

    private final EmulatorConfig config;
    private final ContainerBuilder containerBuilder;
    private final ContainerLifecycleManager lifecycleManager;
    private final ImageCacheService imageCache;
    private final Map<String, Object> locks = new ConcurrentHashMap<>();
    /** Builds that failed, by tag: not tried again until the emulator restarts, as each attempt takes minutes. */
    private final Map<String, String> failed = new ConcurrentHashMap<>();
    /** Why this Docker daemon cannot run systemd guests, empty when it can; null until asked. */
    private volatile String unsupported;

    @Inject
    public ComputeGuestImages(EmulatorConfig config, ContainerBuilder containerBuilder,
                              ContainerLifecycleManager lifecycleManager, ImageCacheService imageCache) {
        this.config = config;
        this.containerBuilder = containerBuilder;
        this.lifecycleManager = lifecycleManager;
        this.imageCache = imageCache;
    }

    /**
     * The systemd image for {@code base}, building it first if needed, or null when systemd guests are switched off.
     * {@code beforeBuild} runs before building it or waiting for another caller's build, both of which take minutes.
     * Throws {@link IllegalStateException} with the
     * reason when this Docker daemon cannot run systemd guests or the build fails.
     */
    public String imageFor(String base, boolean docker, Runnable beforeBuild) {
        if (!config.services().compute().systemd()) {
            return null;
        }
        String problem = unsupported();
        if (!problem.isEmpty()) {
            throw new IllegalStateException(problem);
        }
        Map<String, byte[]> recipe = recipe();
        // Under the configured image registry base, as every image floci-gcp creates a container from is.
        String tag = resolve(tag(base, docker, recipe));
        if (exists(tag)) {
            return tag;
        }
        beforeBuild.run();
        synchronized (locks.computeIfAbsent(tag, key -> new Object())) {
            if (exists(tag)) {
                return tag;
            }
            String earlier = failed.get(tag);
            if (earlier != null) {
                throw new IllegalStateException(earlier);
            }
            try {
                build(resolve(base), tag, docker, recipe);
            } catch (RuntimeException e) {
                String reason = "Could not build the systemd image for " + base + ": " + e.getMessage();
                failed.put(tag, reason);
                throw new IllegalStateException(reason, e);
            }
            return tag;
        }
    }

    private String resolve(String image) {
        return containerBuilder.newContainer(image).build().image();
    }

    private String unsupported() {
        String known = unsupported;
        if (known != null) {
            return known;
        }
        Info info = lifecycleManager.runDockerApi("read Docker info",
                () -> lifecycleManager.getDockerClient().infoCmd().exec());
        unsupported = unsupported(info.getServerVersion(), info.getCGroupVersion(), info.getSecurityOptions());
        return unsupported;
    }

    static String unsupported(String serverVersion, String cgroupVersion, List<String> securityOptions) {
        int major = 0;
        if (serverVersion != null && serverVersion.matches("\\d+\\..*")) {
            major = Integer.parseInt(serverVersion.substring(0, serverVersion.indexOf('.')));
        }
        if (major < MINIMUM_DOCKER_MAJOR) {
            return "systemd guests need Docker " + MINIMUM_DOCKER_MAJOR + " or newer, this is " + serverVersion;
        }
        if (!"2".equals(cgroupVersion)) {
            return "systemd guests need cgroup v2 on the Docker host";
        }
        // Docker refuses writable-cgroups with either of them
        if (securityOptions != null
                && (securityOptions.contains("name=rootless") || securityOptions.contains("name=userns"))) {
            return "systemd guests need a Docker daemon without rootless mode and userns-remap";
        }
        return "";
    }

    private boolean exists(String tag) {
        try {
            lifecycleManager.runDockerApi("inspect image " + tag,
                    () -> lifecycleManager.getDockerClient().inspectImageCmd(tag).exec());
            return true;
        } catch (NotFoundException e) {
            return false;
        }
    }

    private void build(String base, String tag, boolean withDocker, Map<String, byte[]> recipe) {
        imageCache.ensureImageExists(base);
        LOG.infof("Building Compute guest image %s from %s; this happens once and takes a few minutes", tag, base);
        DockerClient docker = lifecycleManager.getStreamingDockerClient();
        // The end of the build's output says why it failed, which the daemon's error does not.
        Deque<String> tail = new ConcurrentLinkedDeque<>();
        try (BuildImageResultCallback progress = new BuildImageResultCallback() {
            @Override
            public void onNext(BuildResponseItem item) {
                if (item.getStream() != null) {
                    LOG.debug(item.getStream().stripTrailing());
                    tail.add(item.getStream());
                    if (tail.size() > 20) {
                        tail.poll();
                    }
                }
                super.onNext(item);
            }
        }) {
            // Not through runDockerApi: its timeout is for single API calls, not for a build.
            docker.buildImageCmd(new ByteArrayInputStream(tar(recipe)))
                    .withTags(Set.of(tag))
                    .withBuildArg("BASE", base)
                    .withBuildArg("FLOCI_DOCKER", withDocker ? "true" : "")
                    // Without the namespace label: containers inherit an image's labels, and every namespace shares it.
                    .withLabels(FlociLabels.defaultLabels(ContainerStorageHelper.CLOUD, null))
                    // So that removing the image fetches current packages.
                    .withNoCache(true)
                    .withForcerm(true)
                    .exec(progress)
                    .awaitImageId(BUILD_TIMEOUT.toSeconds(), TimeUnit.SECONDS);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (RuntimeException e) {
            // Docker colors a step's stderr, which would put escape codes in the log.
            LOG.warnf("Last output of the failed build of %s:%n%s", tag,
                    String.join("", tail).replaceAll("\u001B\\[[0-9;]*m", "").stripTrailing());
            throw e;
        }
        LOG.infof("Built Compute guest image %s", tag);
    }

    static String tag(String base, boolean docker, Map<String, byte[]> recipe) {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
        digest.update(base.getBytes(StandardCharsets.UTF_8));
        recipe.values().forEach(digest::update);
        // The base stays readable in the tag, which allows a narrower set of characters than an image reference.
        String slug = (docker ? base + "-docker" : base).replaceAll("[^A-Za-z0-9_.-]", "-");
        String hash = HexFormat.of().formatHex(digest.digest()).substring(0, 12);
        return REPOSITORY + ":" + slug.substring(Math.max(0, slug.length() - 100)).replaceFirst("^[.-]+", "") + "-" + hash;
    }

    static Map<String, byte[]> recipe() {
        Map<String, byte[]> files = new LinkedHashMap<>();
        for (String file : RECIPE) {
            try (InputStream in = ComputeGuestImages.class.getResourceAsStream("/compute/guest/" + file)) {
                if (in == null) {
                    throw new IllegalStateException("Missing classpath resource compute/guest/" + file);
                }
                files.put(file, in.readAllBytes());
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
        return files;
    }

    private static byte[] tar(Map<String, byte[]> files) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (TarArchiveOutputStream tar = RetryingTarCopier.newTarStream(bytes)) {
            for (Map.Entry<String, byte[]> file : files.entrySet()) {
                RetryingTarCopier.putEntry(tar, file.getKey(), file.getValue(), 0644);
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return bytes.toByteArray();
    }
}
