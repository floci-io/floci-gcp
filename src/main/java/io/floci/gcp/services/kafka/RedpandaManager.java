package io.floci.gcp.services.kafka;

import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.api.model.ContainerNetwork;
import com.github.dockerjava.api.model.ExposedPort;
import com.github.dockerjava.api.model.Ports;
import io.floci.gcp.config.EmulatorConfig;
import io.floci.gcp.core.common.GcpResourceNames;
import io.floci.gcp.core.common.JacksonConfig;
import io.floci.gcp.core.common.JsonNodes;
import io.floci.gcp.core.common.docker.ContainerBuilder;
import io.floci.gcp.core.common.docker.ContainerDetector;
import io.floci.gcp.core.common.docker.ContainerLifecycleManager;
import io.floci.gcp.core.common.docker.ContainerLifecycleManager.ContainerInfo;
import io.floci.gcp.core.common.docker.ContainerLifecycleManager.EndpointInfo;
import io.floci.gcp.core.common.docker.ContainerLifecycleManager.ExecResult;
import io.floci.gcp.core.common.docker.ContainerSpec;
import io.floci.gcp.core.common.docker.ContainerStorageHelper;
import io.floci.gcp.services.kafka.model.StoredCluster;
import io.floci.gcp.services.kafka.model.StoredConsumerGroup;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

@ApplicationScoped
public class RedpandaManager {

    private static final Logger LOG = Logger.getLogger(RedpandaManager.class);
    private static final int KAFKA_PORT = 9092;
    private static final int ADMIN_PORT = 9644;
    /**
     * A second Kafka listener for sidecars on the Docker network (the Kafka Connect runtime). The
     * client listener advertises {@code 127.0.0.1:9092}, which a client in another container
     * resolves to itself after the bootstrap round trip; this one advertises {@link #BROKER_ALIAS},
     * which each sidecar maps to this container's address.
     */
    static final int SIDECAR_KAFKA_PORT = 29092;
    static final String BROKER_ALIAS = "floci-kafka-broker";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    /**
     * Volume-name prefix used before names were persisted. Pinned for backfill only —
     * pre-upgrade volumes must keep resolving to this exact prefix regardless of what the
     * live naming helper produces.
     */
    private static final String LEGACY_VOLUME_PREFIX = "floci-gcp-kafka-";

    private final ContainerBuilder containerBuilder;
    private final ContainerLifecycleManager lifecycleManager;
    private final ContainerDetector containerDetector;
    private final EmulatorConfig config;

    @Inject
    public RedpandaManager(ContainerBuilder containerBuilder,
                           ContainerLifecycleManager lifecycleManager,
                           ContainerDetector containerDetector,
                           EmulatorConfig config) {
        this.containerBuilder = containerBuilder;
        this.lifecycleManager = lifecycleManager;
        this.containerDetector = containerDetector;
        this.config = config;
    }

    public void startContainer(StoredCluster cluster) {
        String image = config.services().kafka().defaultImage();
        String containerName = containerName(cluster);
        LOG.infov("Starting Redpanda for Managed Kafka cluster {0} using image {1}", cluster.getName(), image);

        lifecycleManager.removeIfExists(containerName);

        List<String> cmd = new ArrayList<>(List.of(
                "redpanda", "start", "--overprovisioned", "--smp", "1",
                "--memory", "512M", "--reserve-memory", "0M",
                "--kafka-addr", "internal://0.0.0.0:" + KAFKA_PORT + ",sidecar://0.0.0.0:" + SIDECAR_KAFKA_PORT,
                "--advertise-kafka-addr", "internal://127.0.0.1:" + KAFKA_PORT
                        + ",sidecar://" + BROKER_ALIAS + ":" + SIDECAR_KAFKA_PORT));

        ContainerBuilder.Builder specBuilder = containerBuilder.newContainer(image)
                .withName(containerName)
                .withLabels(ContainerStorageHelper.resourceIdentityLabels("kafka", clusterId(cluster.getName()),
                        GcpResourceNames.parseProject(cluster.getName()),
                        GcpResourceNames.parseLocation(cluster.getName())))
                .withLogRotation()
                .withDockerNetwork(config.services().kafka().dockerNetwork());

        if (!containerDetector.isRunningInContainer()) {
            specBuilder.withDynamicPort(KAFKA_PORT).withDynamicPort(ADMIN_PORT);
        } else {
            specBuilder.withExposedPort(KAFKA_PORT).withExposedPort(ADMIN_PORT);
        }

        if (ContainerStorageHelper.isNamedVolumeMode(config)) {
            ContainerStorageHelper.applyStorage(specBuilder, lifecycleManager,
                    volumeName(cluster), "/var/lib/redpanda/data");
        } else {
            String hostDataPath = Path.of(config.storage().hostPersistentPath(), "kafka", clusterId(cluster.getName()))
                    .toAbsolutePath().toString();
            ContainerStorageHelper.ensureHostDir(hostDataPath);
            specBuilder.withBind(hostDataPath, "/var/lib/redpanda/data");
        }

        specBuilder.withCmd(cmd);
        ContainerSpec spec = specBuilder.build();

        ContainerInfo info = lifecycleManager.createAndStart(spec);
        cluster.setContainerId(info.containerId());

        EndpointInfo kafkaEndpoint = info.getEndpoint(KAFKA_PORT);
        cluster.setBootstrapAddress(kafkaEndpoint.host() + ":" + kafkaEndpoint.port());
        LOG.infov("Redpanda started. Bootstrap: {0}", cluster.getBootstrapAddress());
    }

    public boolean isReady(StoredCluster cluster) {
        if (cluster.getContainerId() == null) {
            return false;
        }
        String base = getAdminBaseUrl(cluster);
        if (base == null) {
            return false;
        }
        try {
            HttpURLConnection conn = (HttpURLConnection) URI.create(base + "/v1/node_config").toURL().openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(1000);
            conn.setReadTimeout(1000);
            return conn.getResponseCode() == 200;
        } catch (Exception e) {
            return false;
        }
    }

    public List<StoredConsumerGroup> listConsumerGroups(StoredCluster cluster, String clusterResourceName) {
        String base = getAdminBaseUrl(cluster);
        if (base == null) {
            return List.of();
        }
        try {
            HttpURLConnection conn = (HttpURLConnection) URI.create(base + "/v1/groups").toURL().openConnection();
            conn.setConnectTimeout(2000);
            conn.setReadTimeout(2000);
            if (conn.getResponseCode() != 200) {
                return List.of();
            }
            JsonNode groups = MAPPER.readTree(conn.getInputStream());
            List<StoredConsumerGroup> result = new ArrayList<>();
            for (JsonNode g : groups) {
                String groupId = JsonNodes.text(g.path("group_id"));
                if (!groupId.isEmpty()) {
                    result.add(new StoredConsumerGroup(clusterResourceName + "/consumerGroups/" + groupId));
                }
            }
            return result;
        } catch (Exception e) {
            LOG.warnv("Failed to list consumer groups from Redpanda: {0}", e.getMessage());
            return List.of();
        }
    }

    public Optional<StoredConsumerGroup> getConsumerGroup(StoredCluster cluster, String clusterResourceName,
                                                          String groupId) {
        String base = getAdminBaseUrl(cluster);
        if (base == null) {
            return Optional.empty();
        }
        try {
            HttpURLConnection conn = (HttpURLConnection) URI.create(base + "/v1/groups/" + groupId)
                    .toURL().openConnection();
            conn.setConnectTimeout(2000);
            conn.setReadTimeout(2000);
            int status = conn.getResponseCode();
            if (status == 404) {
                return Optional.empty();
            }
            if (status != 200) {
                return Optional.empty();
            }
            return Optional.of(new StoredConsumerGroup(clusterResourceName + "/consumerGroups/" + groupId));
        } catch (Exception e) {
            LOG.warnv("Failed to get consumer group {0} from Redpanda: {1}", groupId, e.getMessage());
            return Optional.empty();
        }
    }

    public void deleteConsumerGroup(StoredCluster cluster, String groupId) {
        String base = getAdminBaseUrl(cluster);
        if (base == null) {
            return;
        }
        try {
            HttpURLConnection conn = (HttpURLConnection) URI.create(base + "/v1/groups/" + groupId)
                    .toURL().openConnection();
            conn.setRequestMethod("DELETE");
            conn.setConnectTimeout(2000);
            conn.setReadTimeout(2000);
            conn.getResponseCode();
        } catch (Exception e) {
            LOG.warnv("Failed to delete consumer group {0} from Redpanda: {1}", groupId, e.getMessage());
        }
    }

    private String getAdminBaseUrl(StoredCluster cluster) {
        if (!containerDetector.isRunningInContainer()) {
            InspectContainerResponse inspect = lifecycleManager.runDockerApi("inspect Redpanda container " + cluster.getContainerId(),
                    () -> lifecycleManager.getDockerClient()
                            .inspectContainerCmd(cluster.getContainerId())
                            .exec());
            Map<ExposedPort, Ports.Binding[]> bindings = inspect.getNetworkSettings().getPorts().getBindings();
            Ports.Binding[] binding = bindings.get(ExposedPort.tcp(ADMIN_PORT));
            if (binding != null && binding.length > 0) {
                return "http://localhost:" + binding[0].getHostPortSpec();
            }
            return null;
        } else {
            String host = cluster.getBootstrapAddress().split(":")[0];
            return "http://" + host + ":" + ADMIN_PORT;
        }
    }

    /**
     * The broker container's address on its Docker network, for sidecars to map
     * {@link #BROKER_ALIAS} to. Sidecars join the same network ({@code kafka.docker-network}), so
     * that network's address is preferred; any other address the container has is the fallback.
     */
    public String brokerAddress(StoredCluster cluster) {
        InspectContainerResponse inspect = lifecycleManager.runDockerApi(
                "inspect Redpanda container " + cluster.getContainerId(),
                () -> lifecycleManager.getDockerClient().inspectContainerCmd(cluster.getContainerId()).exec());
        Map<String, ContainerNetwork> networks = inspect.getNetworkSettings().getNetworks();
        Optional<String> preferred = config.services().kafka().dockerNetwork()
                .or(() -> config.services().dockerNetwork())
                .filter(n -> networks != null && networks.containsKey(n))
                .map(n -> networks.get(n).getIpAddress());
        if (preferred.isPresent() && !preferred.get().isBlank()) {
            return preferred.get();
        }
        if (networks != null) {
            for (ContainerNetwork network : networks.values()) {
                if (network.getIpAddress() != null && !network.getIpAddress().isBlank()) {
                    return network.getIpAddress();
                }
            }
        }
        throw new IllegalStateException("Redpanda container " + cluster.getContainerId() + " has no network address");
    }

    /** Deletes topics on the broker; a topic that does not exist is not an error. */
    public void deleteTopics(StoredCluster cluster, List<String> topics) {
        if (cluster.getContainerId() == null || topics.isEmpty()) {
            return;
        }
        List<String> cmd = new ArrayList<>(List.of("rpk", "topic", "delete"));
        cmd.addAll(topics);
        ExecResult result = lifecycleManager.exec(cluster.getContainerId(), List.of(), cmd);
        if (result.exitCode() != 0) {
            LOG.warnf("Deleting topics %s on %s exited %d: %s", topics, cluster.getName(),
                    result.exitCode(), result.stderr());
        }
    }

    public void stopContainer(StoredCluster cluster) {
        if (cluster.getContainerId() == null) {
            return;
        }
        lifecycleManager.stopAndRemove(cluster.getContainerId(), null);
        LOG.infov("Redpanda container for cluster {0} stopped", cluster.getName());
    }

    public void removeClusterStorage(StoredCluster cluster) {
        ContainerStorageHelper.removeStorage(config, lifecycleManager, volumeName(cluster));
    }

    /**
     * Removes the cluster's broker container and, under the storage policy, its volume, and throws
     * when Docker cannot, where {@link #stopContainer} and {@link #removeClusterStorage} only log: a
     * delete must not report success over a broker that is still there. The container is found by
     * name, so a broker that a previous run left running is removed too.
     */
    public void removeBroker(StoredCluster cluster) {
        String containerName = containerName(cluster);
        try {
            lifecycleManager.runDockerApi("remove Redpanda container " + containerName, () -> {
                lifecycleManager.getDockerClient().removeContainerCmd(containerName).withForce(true).exec();
                return null;
            });
        } catch (NotFoundException expected) {
            // No container by that name: the broker is already gone, which is the goal.
        }
        String volumeName = volumeName(cluster);
        if (!ContainerStorageHelper.removesStorageOnDelete(config)) {
            LOG.infov("Retained Docker volume {0}. Remove manually: docker volume rm {0}", volumeName);
            return;
        }
        try {
            lifecycleManager.runDockerApi("remove Docker volume " + volumeName, () -> {
                lifecycleManager.getDockerClient().removeVolumeCmd(volumeName).exec();
                return null;
            });
        } catch (NotFoundException expected) {
            // No such volume (host-path storage, or already removed): nothing to free.
        }
        LOG.infov("Removed the Redpanda broker of Kafka cluster {0}", cluster.getName());
    }

    /**
     * Pre-upgrade clusters persisted only a {@code volumeId}; their data lives under the pinned
     * legacy name. The backfilled name is written back to the cluster, but persistence is
     * best-effort (it reaches the store only when the cluster turns ACTIVE) — the resolver is
     * deterministic, so recomputing on the next start is safe.
     */
    private String volumeName(StoredCluster cluster) {
        if (cluster.getVolumeName() != null && !cluster.getVolumeName().isBlank()) {
            return cluster.getVolumeName();
        }
        String legacy = LEGACY_VOLUME_PREFIX
                + (cluster.getVolumeId() != null ? cluster.getVolumeId() : clusterId(cluster.getName()));
        cluster.setVolumeName(legacy);
        return legacy;
    }

    private String containerName(StoredCluster cluster) {
        return ContainerStorageHelper.dockerName(config, "kafka-" + clusterId(cluster.getName()));
    }

    private static String clusterId(String name) {
        int idx = name.lastIndexOf('/');
        return idx >= 0 ? name.substring(idx + 1) : name;
    }
}
