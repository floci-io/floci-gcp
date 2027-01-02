package io.floci.gcp.core.common.docker;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.core.DefaultDockerClientConfig;
import com.github.dockerjava.core.DockerClientImpl;
import com.github.dockerjava.httpclient5.ApacheDockerHttpClient;
import io.floci.core.docker.DockerClients;
import io.floci.gcp.config.EmulatorConfig;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Produces;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.io.IOException;
import java.time.Duration;
import java.util.function.UnaryOperator;

/**
 * Shared code: other Floci emulators have their own copy. Replace this one when floci-core has it, see
 * <a href="https://github.com/floci-io/floci-core/issues/48">floci-core#48</a>.
 */
@ApplicationScoped
public class DockerClientProducer implements DockerClients {

    private static final Logger LOG = Logger.getLogger(DockerClientProducer.class);

    private final EmulatorConfig config;
    private final Object lock = new Object();
    private volatile DockerClient dockerClient;
    private DockerClient streamingClient;

    @Inject
    public DockerClientProducer(EmulatorConfig config) {
        this.config = config;
    }

    static String normalizeDockerHost(String dockerHost) {
        if (dockerHost == null || dockerHost.isEmpty()) {
            return dockerHost;
        }
        String lower = dockerHost.toLowerCase();
        if (lower.startsWith("tcp://") || lower.startsWith("unix://") || lower.startsWith("npipe://")) {
            return dockerHost;
        }
        String normalized = "tcp://" + dockerHost;
        LOG.infov("Docker host ''{0}'' has no URI scheme; normalizing to ''{1}''", dockerHost, normalized);
        return normalized;
    }

    static String resolveEffectiveDockerHost(String configuredHost, String dockerHostEnv) {
        String normalizedEnvHost = normalizeDockerHost(dockerHostEnv);
        if ("unix:///var/run/docker.sock".equals(configuredHost)
                && normalizedEnvHost != null && !normalizedEnvHost.isBlank()) {
            return normalizedEnvHost;
        }
        return normalizeDockerHost(configuredHost);
    }

    private static DefaultDockerClientConfig.Builder createDockerConfigBuilder() {
        try {
            return DefaultDockerClientConfig.createDefaultConfigBuilder();
        } catch (IllegalArgumentException e) {
            LOG.warnv("Could not initialize Docker config from environment "
                    + "(DOCKER_HOST env var may be missing a URI scheme): {0}. "
                    + "Using configured host.", e.getMessage());
            return new DefaultDockerClientConfig.Builder();
        }
    }

    @Produces
    @ApplicationScoped
    public DockerClient dockerClient() {
        return client();
    }

    @Override
    public DockerClient client() {
        DockerClient existing = dockerClient;
        if (existing != null) {
            return existing;
        }
        synchronized (lock) {
            if (dockerClient == null) {
                // Each call here gets an answer within the API timeout, on a bounded pool.
                dockerClient = createDockerClient(builder -> builder.maxConnections(100)
                        .responseTimeout(config.docker().apiTimeout()));
            }
            return dockerClient;
        }
    }

    /**
     * The client for what stays quiet as long as a container or a build does, log follows and image builds: no
     * response timeout, which would cut them off over TCP, and no cap on connections, as each follow holds one.
     * {@link #reset} leaves it alone, so an API call that timed out does not cut every follow.
     */
    public DockerClient streamingClient() {
        synchronized (lock) {
            if (streamingClient == null) {
                streamingClient = createDockerClient(UnaryOperator.identity());
            }
            return streamingClient;
        }
    }

    public Duration apiTimeout() {
        return config.docker().apiTimeout();
    }

    public void reset(String reason) {
        reset(reason, true);
    }

    private void reset(String reason, boolean warn) {
        DockerClient stale;
        synchronized (lock) {
            stale = dockerClient;
            dockerClient = null;
        }
        if (stale == null) {
            return;
        }
        if (warn) {
            LOG.warnv("Resetting DockerClient: {0}", reason);
        } else {
            LOG.debugv("Closing DockerClient: {0}", reason);
        }
        try {
            stale.close();
        } catch (IOException e) {
            LOG.debugv("Error closing stale DockerClient: {0}", e.getMessage());
        }
    }

    @PreDestroy
    void close() {
        reset("floci-gcp shutdown", false);
        synchronized (lock) {
            if (streamingClient != null) {
                try {
                    streamingClient.close();
                } catch (IOException e) {
                    LOG.debugv("Error closing the streaming DockerClient: {0}", e.getMessage());
                }
                streamingClient = null;
            }
        }
    }

    private DockerClient createDockerClient(UnaryOperator<ApacheDockerHttpClient.Builder> limits) {
        String dockerHost = resolveEffectiveDockerHost(
                config.docker().dockerHost(), System.getenv("DOCKER_HOST"));
        LOG.infov("Creating DockerClient for host: {0}", dockerHost);

        DefaultDockerClientConfig.Builder builder = createDockerConfigBuilder();
        builder.withDockerHost(dockerHost);
        config.docker().dockerConfigPath().ifPresent(path -> {
            LOG.infov("Using Docker config path: {0}", path);
            builder.withDockerConfig(path);
        });
        DefaultDockerClientConfig clientConfig = builder.build();

        ApacheDockerHttpClient httpClient = limits.apply(new ApacheDockerHttpClient.Builder()
                .dockerHost(clientConfig.getDockerHost())
                .connectionTimeout(Duration.ofSeconds(30)))
                .build();

        return DockerClientImpl.getInstance(clientConfig, httpClient);
    }
}
