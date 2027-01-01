package io.floci.gcp.services.gke;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.async.ResultCallback;
import com.github.dockerjava.api.command.ExecCreateCmdResponse;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.api.model.Container;
import com.github.dockerjava.api.model.ContainerNetwork;
import com.github.dockerjava.api.model.Frame;
import io.floci.core.docker.ContainerDetector;
import io.floci.core.docker.DockerHostResolver;
import io.floci.core.docker.FlociLabels;
import io.floci.core.docker.RetryingTarCopier;
import io.floci.core.json.CoreJackson;
import io.floci.gcp.config.EmulatorConfig;
import io.floci.gcp.core.common.GcpException;
import io.floci.gcp.core.common.JsonNodes;
import io.floci.gcp.core.common.docker.ContainerBuilder;
import io.floci.gcp.core.common.docker.ContainerLifecycleManager;
import io.floci.gcp.core.common.docker.ContainerLifecycleManager.ContainerInfo;
import io.floci.gcp.core.common.docker.ContainerSpec;
import io.floci.gcp.core.common.docker.ContainerStorageHelper;
import io.floci.gcp.core.common.docker.PortAllocator;
import io.floci.gcp.services.gke.model.StoredCluster;
import io.floci.gcp.services.gke.model.StoredNodePool;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Manages the Docker lifecycle of {@code rancher/k3s} containers for real-mode GKE clusters: a server
 * container per cluster, and an agent container per node of every node pool. Mirrors the sibling AWS
 * emulator's EKS cluster manager: it talks to the Docker daemon via the docker-java API (no
 * {@code k3d}/{@code docker} CLI in the image) and spawns k3s as sibling containers. Not used when
 * {@code floci-gcp.services.gke.mock=true}.
 */
@ApplicationScoped
public class GkeClusterManager {

    private static final Logger LOG = Logger.getLogger(GkeClusterManager.class);
    private static final int K3S_API_SERVER_PORT = 6443;
    private static final String ENDPOINT_MODE_NETWORK = "network";

    /**
     * Volume-name prefix used before names were persisted. Pinned for backfill only —
     * pre-upgrade volumes must keep resolving to this exact prefix regardless of what the
     * live naming helper produces.
     */
    private static final String LEGACY_VOLUME_PREFIX = "floci-gke-";

    private static final String WEBHOOK_CONFIG_DIR = "/etc";
    private static final String WEBHOOK_CONFIG_FILE = "gke-token-webhook.yaml";
    private static final String WEBHOOK_CONFIG_PATH = WEBHOOK_CONFIG_DIR + "/" + WEBHOOK_CONFIG_FILE;

    private static final String K3S_NODE_TOKEN_PATH = "/var/lib/rancher/k3s/server/node-token";
    /** The container label that holds the Kubernetes node name of an agent. */
    static final String NODE_NAME_LABEL = FlociLabels.key("node-name");
    /** The container label that holds the flags an agent took from its node pool. */
    static final String NODE_CONFIG_LABEL = FlociLabels.key("node-config");
    /** A Kubernetes node name is a DNS label. */
    private static final int NODE_NAME_MAX_LENGTH = 63;

    /** The k3s data dir, the mount point of the cluster's named volume. */
    static final String K3S_DATA_DIR = "/var/lib/rancher/k3s";
    /** k3s applies every manifest under its data dir's {@code server/manifests} at startup. */
    static final String GKE_CRDS_MANIFEST = "server/manifests/floci-gke-crds.yaml";
    static final String GKE_CRDS_RESOURCE = "gke/gke-crds.yaml";
    /** The CRDs in {@link #GKE_CRDS_RESOURCE}, which GKE has in place by the time a cluster is RUNNING. */
    static final List<String> GKE_CRD_NAMES = List.of(
            "backendconfigs.cloud.google.com",
            "frontendconfigs.networking.gke.io",
            "serviceattachments.networking.gke.io");

    static final String METADATA_DNS_MANIFEST = "server/manifests/floci-gke-metadata-dns.yaml";
    static final String METADATA_DNS_RESOURCE = "gke/gke-metadata-dns.yaml";
    /**
     * Sends the pods' requests for the metadata address to floci-gcp ({@code $1}:{@code $2}), as GKE redirects them
     * to its own metadata server on every node. A host name resolves from the container's hosts file, where Docker
     * writes {@code host.docker.internal}. Pods on the host network do not pass PREROUTING, so they are not
     * redirected, as on GKE.
     */
    static final String METADATA_REDIRECT_SCRIPT = """
            target=$1
            case "$target" in
              *[!0-9.]*) target=$(awk -v name="$1" '$2 == name && $1 ~ /^[0-9.]+$/ {print $1; exit}' /etc/hosts) ;;
            esac
            [ -n "$target" ] || { echo "no IPv4 address for $1" >&2; exit 1; }
            rule="PREROUTING -d 169.254.169.254/32 -p tcp --dport 80 -j DNAT --to-destination $target:$2"
            iptables -t nat -C $rule 2>/dev/null || iptables -t nat -A $rule
            """;
    private static final Pattern CONNTRACK_SOURCE = Pattern.compile("^tcp\\s.*?\\bsrc=(\\S+)", Pattern.MULTILINE);
    private static final ObjectMapper JSON = CoreJackson.jsonMapper();

    private final ContainerBuilder containerBuilder;
    private final ContainerLifecycleManager lifecycleManager;
    private final ContainerDetector containerDetector;
    private final PortAllocator portAllocator;
    private final DockerHostResolver dockerHostResolver;
    private final EmulatorConfig config;

    @Inject
    public GkeClusterManager(ContainerBuilder containerBuilder,
                             ContainerLifecycleManager lifecycleManager,
                             ContainerDetector containerDetector,
                             PortAllocator portAllocator,
                             DockerHostResolver dockerHostResolver,
                             EmulatorConfig config) {
        this.containerBuilder = containerBuilder;
        this.lifecycleManager = lifecycleManager;
        this.containerDetector = containerDetector;
        this.portAllocator = portAllocator;
        this.dockerHostResolver = dockerHostResolver;
        this.config = config;
    }

    /**
     * Starts a k3s container for the given cluster, setting its container id, host port and
     * endpoints. The cluster status stays {@code PROVISIONING} until {@link #isReady} returns
     * true and {@link #finalizeCluster} extracts the CA.
     */
    public void startCluster(StoredCluster cluster) {
        String image = config.services().gke().defaultImage();
        String containerName = serverContainerName(cluster);

        LOG.infov("Starting k3s container for GKE cluster {0} using image {1}",
                cluster.getName(), image);

        int hostPort = portAllocator.allocate(
                config.services().gke().apiServerBasePort(),
                config.services().gke().apiServerMaxPort());
        cluster.setHostPort(hostPort);
        try {
            launchContainer(cluster, image, containerName, hostPort);
        } catch (RuntimeException e) {
            removeFailedContainer(cluster);
            portAllocator.release(hostPort);
            cluster.setHostPort(0);
            throw e;
        }
    }

    /**
     * A container this start created would keep the published port, so it goes before the port is reused,
     * together with the volume: with no container ID left, stopCluster would never remove it.
     */
    private void removeFailedContainer(StoredCluster cluster) {
        if (cluster.getContainerId() == null) {
            return;
        }
        try {
            lifecycleManager.removeWithVolumes(cluster.getContainerId());
            lifecycleManager.removeVolume(volumeName(cluster));
        } catch (RuntimeException e) {
            LOG.warnv("Could not remove k3s container {0} after a failed start of cluster {1}: {2}",
                    cluster.getContainerId(), cluster.getName(), e.getMessage());
        }
        cluster.setContainerId(null);
    }

    private void launchContainer(StoredCluster cluster, String image, String containerName, int hostPort) {
        lifecycleManager.removeWithVolumes(containerName);
        // Agents left by an earlier server of this name hold its token, and would never join this one.
        listAgents(cluster).forEach(agent -> lifecycleManager.removeWithVolumes(agent.getId()));

        // A named Docker volume (not a host bind mount) for the k3s data dir: bind mounts to a
        // macOS host path make kine's unix socket chmod fail (EINVAL); named volumes live in the
        // Docker VM's Linux filesystem. k3s v1.34+ manages embedded SQLite (kine) internally.
        String volumeName = volumeName(cluster);
        cluster.setVolumeName(volumeName);
        lifecycleManager.ensureVolume(volumeName);

        List<String> serverArgs = new ArrayList<>(List.of(
                "server", "--disable=traefik", "--tls-san=localhost"));

        // Wire a token-authentication webhook so the bearer token from gke-gcloud-auth-plugin
        // (i.e. `gcloud container clusters get-credentials` + kubectl) is validated by floci-gcp
        // and mapped to cluster-admin — the native GKE auth flow. The kubeconfig is streamed into
        // the container via the Docker API (not bind-mounted) so it works in Docker-in-Docker.
        String webhookLocalFile = writeWebhookKubeconfig(cluster.getName());
        ContainerBuilder.Builder specBuilder = containerBuilder.newContainer(image)
                .withName(containerName)
                .withEnv("K3S_KUBECONFIG_MODE", "644")
                .withPortBinding(K3S_API_SERVER_PORT, hostPort)
                .withNamedVolume(volumeName, K3S_DATA_DIR)
                .withLabels(ContainerStorageHelper.resourceIdentityLabels(
                        "gke", cluster.getName(), cluster.getProject(), cluster.getLocation()))
                .withDockerNetwork(config.services().gke().dockerNetwork())
                .withPrivileged(true)
                .withLogRotation();
        boolean servesMetadata = servesMetadata(cluster);
        if (webhookLocalFile != null || servesMetadata) {
            specBuilder.withHostDockerInternalOnLinux();
        }
        if (webhookLocalFile != null) {
            serverArgs.add("--kube-apiserver-arg=authentication-token-webhook-config-file=" + WEBHOOK_CONFIG_PATH);
            serverArgs.add("--kube-apiserver-arg=authentication-token-webhook-version=v1");
            serverArgs.add("--kube-apiserver-arg=authentication-token-webhook-cache-ttl=30s");
        }
        ContainerSpec spec = specBuilder.withCmd(serverArgs).build();

        // create -> inject webhook kubeconfig and GKE CRDs -> start, so both exist before k3s boots.
        String containerId = lifecycleManager.create(spec);
        cluster.setContainerId(containerId);
        if (webhookLocalFile != null) {
            copyWebhookIntoContainer(containerId, webhookLocalFile, cluster.getName());
        }
        copyGkeCrdsIntoContainer(containerId);
        if (servesMetadata) {
            RetryingTarCopier.copyBytes(lifecycleManager.getDockerClient(), containerId, K3S_DATA_DIR,
                    METADATA_DNS_MANIFEST, bundledManifest(METADATA_DNS_RESOURCE), 0644);
        }
        ContainerInfo info = lifecycleManager.startCreated(containerId, spec);

        cluster.setEndpoint(resolvePublicEndpoint(
                containerDetector.isRunningInContainer(),
                config.services().gke().endpointMode(),
                containerName, hostPort));

        if (containerDetector.isRunningInContainer()) {
            ContainerLifecycleManager.EndpointInfo ep = info.getEndpoint(K3S_API_SERVER_PORT);
            cluster.setInternalEndpoint(ep != null
                    ? "https://" + ep.host() + ":" + ep.port()
                    : "https://localhost:" + hostPort);
        } else {
            cluster.setInternalEndpoint("https://localhost:" + hostPort);
        }

        LOG.infov("k3s container {0} started for cluster {1} on port {2}",
                containerId, cluster.getName(), String.valueOf(hostPort));
    }

    /**
     * Polls the k3s API server's /livez endpoint, then checks that k3s has established the GKE CRDs,
     * which it applies a few seconds after the API server comes up.
     */
    public boolean isReady(StoredCluster cluster) {
        String endpoint = cluster.getInternalEndpoint() != null
                ? cluster.getInternalEndpoint()
                : cluster.getEndpoint();
        if (endpoint == null || cluster.getContainerId() == null) {
            return false;
        }
        try {
            HttpURLConnection conn = (HttpURLConnection) URI.create(endpoint + "/livez").toURL().openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(2000);
            conn.setReadTimeout(2000);
            if (conn instanceof javax.net.ssl.HttpsURLConnection https) {
                disableSslVerification(https);
            }
            int code = conn.getResponseCode();
            if (code != 200 && code != 401 && code != 403) {
                return false;
            }
        } catch (Exception e) {
            return false;
        }
        return gkeCrdsEstablished(cluster);
    }

    private boolean gkeCrdsEstablished(StoredCluster cluster) {
        try {
            return allGkeCrdsEstablished(execInContainer(cluster.getContainerId(), waitForGkeCrdsCommand()));
        } catch (Exception e) {
            LOG.debugf("Could not check the GKE CRDs of cluster %s yet: %s", cluster.getName(), e.getMessage());
            return false;
        }
    }

    /** {@code kubectl wait} with a zero timeout checks each CRD once and does not block. */
    static String[] waitForGkeCrdsCommand() {
        List<String> cmd = new ArrayList<>(List.of("kubectl", "wait", "--for=condition=established", "--timeout=0s"));
        for (String name : GKE_CRD_NAMES) {
            cmd.add("crd/" + name);
        }
        return cmd.toArray(String[]::new);
    }

    static boolean allGkeCrdsEstablished(String kubectlWaitOutput) {
        List<String> lines = kubectlWaitOutput.lines().map(String::trim).toList();
        return GKE_CRD_NAMES.stream().allMatch(name -> lines.contains(
                "customresourcedefinition.apiextensions.k8s.io/" + name + " condition met"));
    }

    /**
     * Whether the cluster's k3s container is gone or no longer running, for example after a
     * crash or after a restart removed it. A Docker error other than not-found counts as still
     * running, so a transient daemon hiccup never fails a create; the startup deadline covers it.
     */
    public boolean isControlPlaneStopped(StoredCluster cluster) {
        if (cluster.getContainerId() == null) {
            return true;
        }
        try {
            InspectContainerResponse inspect = lifecycleManager.getDockerClient()
                    .inspectContainerCmd(cluster.getContainerId()).exec();
            return !Boolean.TRUE.equals(inspect.getState().getRunning());
        } catch (NotFoundException e) {
            return true;
        } catch (Exception e) {
            LOG.debugv("Could not inspect k3s container of cluster {0}: {1}", cluster.getName(), e.getMessage());
            return false;
        }
    }

    /** Extracts the kubeconfig CA from the running k3s container and sets it on the cluster. */
    public void finalizeCluster(StoredCluster cluster) {
        String containerId = cluster.getContainerId();
        if (containerId == null) {
            return;
        }
        try {
            String kubeconfigYaml = execInContainer(containerId,
                    new String[]{"cat", "/etc/rancher/k3s/k3s.yaml"});
            String caData = extractYamlField(kubeconfigYaml, "certificate-authority-data");
            if (caData != null) {
                cluster.setCaCertificate(caData.trim());
            }
            LOG.infov("Finalized GKE cluster {0} with CA data extracted", cluster.getName());
        } catch (Exception e) {
            LOG.warnv("Could not extract kubeconfig for cluster {0}: {1}",
                    cluster.getName(), e.getMessage());
        }
        if (servesMetadata(cluster)) {
            redirectMetadataRequests(cluster, containerId);
        }
    }

    /**
     * Whether the cluster's pods get a metadata server, which GKE runs in clusters with a workload identity pool.
     * It is the same server as the one of the Compute instances, and off when that one is.
     */
    private boolean servesMetadata(StoredCluster cluster) {
        return cluster.workloadPool() != null && config.services().compute().enabled()
                && config.services().compute().metadataServer().enabled();
    }

    private void redirectMetadataRequests(StoredCluster cluster, String nodeContainerId) {
        try {
            runInNode(cluster, nodeContainerId, List.of("sh", "-c", METADATA_REDIRECT_SCRIPT, "redirect-metadata",
                    dockerHostResolver.resolve(), String.valueOf(config.port())));
        } catch (RuntimeException e) {
            LOG.warnv("The metadata server is not reachable from the pods of cluster {0}: {1}",
                    cluster.getName(), e.getMessage());
        }
    }

    /**
     * The pod at the other end of a connection that floci-gcp ({@code serverAddress}) accepted from the cluster's
     * node, or empty when the connection comes from elsewhere or from a pod on the host network. The node
     * masquerades its pods, so all of them arrive with its address; its connection tracking table still has the
     * address of the pod that opened each connection.
     *
     * @throws GcpException INTERNAL when the pod cannot be read, for example because the control plane is down or
     *     the pod's address is not in its status yet
     */
    Optional<GkePod> podBehind(StoredCluster cluster, String nodeAddress, int nodePort,
                               String serverAddress, int serverPort) {
        Optional<String> node = nodeAt(cluster, nodeAddress);
        if (node.isEmpty()) {
            return Optional.empty();
        }
        Matcher source = CONNTRACK_SOURCE.matcher(runInNode(cluster, node.get(), List.of("conntrack", "-L", "-p", "tcp",
                "--reply-src", serverAddress, "--reply-port-src", String.valueOf(serverPort),
                "--reply-dst", nodeAddress, "--reply-port-dst", String.valueOf(nodePort))));
        if (!source.find() || nodeAddress.equals(source.group(1))) {
            return Optional.empty();
        }
        JsonNode pod = podAt(cluster, source.group(1));
        return Optional.of(new GkePod(JsonNodes.text(pod.path("spec").path("nodeName")),
                JsonNodes.text(pod.path("metadata").path("namespace")),
                JsonNodes.text(pod.path("spec").path("serviceAccountName"))));
    }

    /**
     * The pod's Kubernetes service account as it is now.
     *
     * @throws GcpException INTERNAL when it cannot be read
     */
    GkeServiceAccount serviceAccountOf(StoredCluster cluster, GkePod pod) {
        JsonNode account = kubectlJson(cluster, "get", "serviceaccount", pod.serviceAccount(),
                "--namespace", pod.namespace()).path("metadata");
        Map<String, String> annotations = new LinkedHashMap<>();
        account.path("annotations").properties()
                .forEach(entry -> annotations.put(entry.getKey(), JsonNodes.text(entry.getValue())));
        return new GkeServiceAccount(JsonNodes.text(account.path("uid")), annotations);
    }

    /** A finished pod keeps its address in its status after another pod got it, so only live pods count. */
    private JsonNode podAt(StoredCluster cluster, String address) {
        JsonNode pods = kubectlJson(cluster, "get", "pods", "--all-namespaces", "--field-selector",
                "status.podIP=" + address + ",status.phase!=Succeeded,status.phase!=Failed").path("items");
        if (pods.size() != 1) {
            throw GcpException.internal("Found " + pods.size() + " running pods with the address " + address
                    + " in cluster " + cluster.getName());
        }
        return pods.get(0);
    }

    /** The container of the cluster's node, server or agent, that has the address. */
    private Optional<String> nodeAt(StoredCluster cluster, String address) {
        if (cluster.getContainerId() == null) {
            // A mock or failed cluster has no nodes, and may have no Docker to ask.
            return Optional.empty();
        }
        if (serverAddresses(cluster).contains(address)) {
            return Optional.of(cluster.getContainerId());
        }
        return listAgents(cluster).stream()
                .filter(agent -> agent.getNetworkSettings().getNetworks().values().stream()
                        .anyMatch(network -> address.equals(network.getIpAddress())))
                .map(Container::getId)
                .findFirst();
    }

    private List<String> serverAddresses(StoredCluster cluster) {
        return addresses(serverNetworks(cluster));
    }

    /**
     * The address agents join the server at: on Docker's default network when it has one, which the server was on
     * when k3s made its certificate.
     */
    private static Optional<String> joinAddress(Map<String, ContainerNetwork> networks) {
        return Optional.ofNullable(networks.get("bridge"))
                .map(ContainerNetwork::getIpAddress)
                .filter(address -> !address.isBlank())
                .or(() -> addresses(networks).stream().findFirst());
    }

    private static List<String> addresses(Map<String, ContainerNetwork> networks) {
        return networks.values().stream()
                .map(ContainerNetwork::getIpAddress)
                .filter(address -> address != null && !address.isBlank())
                .toList();
    }

    /** The networks of the server container, by name. Empty once it is gone. */
    private Map<String, ContainerNetwork> serverNetworks(StoredCluster cluster) {
        if (cluster.getContainerId() == null) {
            return Map.of();
        }
        try {
            return networksOf(cluster.getContainerId());
        } catch (NotFoundException e) {
            LOG.debugv("The k3s container of cluster {0} is gone", cluster.getName());
            return Map.of();
        }
    }

    private Map<String, ContainerNetwork> networksOf(String containerId) {
        return lifecycleManager.getDockerClient().inspectContainerCmd(containerId).exec()
                .getNetworkSettings().getNetworks();
    }

    private JsonNode kubectlJson(StoredCluster cluster, String... args) {
        List<String> command = new ArrayList<>(List.of("kubectl"));
        command.addAll(List.of(args));
        command.addAll(List.of("--output", "json"));
        try {
            return JSON.readTree(runInNode(cluster, command));
        } catch (JacksonException e) {
            throw GcpException.internal("Unreadable kubectl output in cluster " + cluster.getName() + ": "
                    + e.getMessage());
        }
    }

    /** Runs the command in the server container. */
    private String runInNode(StoredCluster cluster, List<String> command) {
        return runInNode(cluster, cluster.getContainerId(), command);
    }

    private String runInNode(StoredCluster cluster, String nodeContainerId, List<String> command) {
        ContainerLifecycleManager.ExecResult result = lifecycleManager.exec(nodeContainerId, List.of(), command);
        if (result.exitCode() != 0) {
            throw GcpException.internal(command.getFirst() + " failed in cluster " + cluster.getName() + ": "
                    + result.stderr().trim());
        }
        return result.stdout();
    }

    /** Removes the cluster's agent containers, its k3s server container and the server's data volume. */
    public void stopCluster(StoredCluster cluster) {
        if (cluster.getContainerId() == null) {
            return;
        }
        listAgents(cluster).forEach(agent -> lifecycleManager.removeWithVolumes(agent.getId()));
        lifecycleManager.removeWithVolumes(cluster.getContainerId());
        lifecycleManager.removeVolume(volumeName(cluster));
        if (cluster.getHostPort() > 0) {
            portAllocator.release(cluster.getHostPort());
        }
        LOG.infov("Stopped k3s container for cluster {0}", cluster.getName());
    }

    /**
     * Brings the cluster's agent containers in line with its node pools: one running agent per pool node. Agents
     * that stopped, that no pool asks for, or whose pool has other labels or taints now are removed with their
     * Kubernetes nodes, and the missing ones start. Nothing starts while the k3s server is not running, or once
     * {@code abandoned} says that something waits to remove the cluster's containers.
     */
    void reconcileAgents(StoredCluster cluster, List<StoredNodePool> pools, BooleanSupplier abandoned) {
        Map<String, StoredNodePool> missing = new LinkedHashMap<>();
        for (StoredNodePool pool : pools) {
            for (int index = 0; index < pool.getInitialNodeCount(); index++) {
                missing.put(nodeName(cluster, pool.getName(), index), pool);
            }
        }
        List<Container> stale = new ArrayList<>();
        for (Container agent : listAgents(cluster)) {
            String node = agent.getLabels().get(NODE_NAME_LABEL);
            StoredNodePool pool = missing.get(node);
            if ("running".equals(agent.getState()) && pool != null
                    && nodeConfig(pool).equals(agent.getLabels().get(NODE_CONFIG_LABEL))) {
                missing.remove(node);
            } else {
                stale.add(agent);
            }
        }
        if (stale.isEmpty() && missing.isEmpty()) {
            return;
        }
        Map<String, ContainerNetwork> serverNetworks = serverNetworks(cluster);
        Optional<String> serverAddress = joinAddress(serverNetworks);
        if (serverAddress.isEmpty()) {
            return;
        }
        // The nodes go before the containers: a running agent does not register its node again, and when the
        // deletion fails, the containers stay for the next pass to find.
        Set<String> forgotten = new LinkedHashSet<>(missing.keySet());
        stale.forEach(agent -> forgotten.add(agent.getLabels().get(NODE_NAME_LABEL)));
        forgetNodes(cluster, forgotten);
        for (Container agent : stale) {
            LOG.infov("Removing the {0} k3s agent of node {1} on cluster {2}",
                    agent.getState(), agent.getLabels().get(NODE_NAME_LABEL), cluster.getName());
            lifecycleManager.removeWithVolumes(agent.getId());
        }
        if (missing.isEmpty()) {
            return;
        }
        String token = runInNode(cluster, List.of("cat", K3S_NODE_TOKEN_PATH)).trim();
        String serverUrl = "https://" + serverAddress.get() + ":" + K3S_API_SERVER_PORT;
        // The server's image, so that a server kept across an upgrade never gets agents of a newer release.
        String image = lifecycleManager.getDockerClient().inspectContainerCmd(cluster.getContainerId()).exec()
                .getConfig().getImage();
        for (Map.Entry<String, StoredNodePool> entry : missing.entrySet()) {
            if (abandoned.getAsBoolean()) {
                return;
            }
            String node = entry.getKey();
            startAgent(cluster, node, entry.getValue(), image,
                    agentCmd(entry.getValue(), node, serverUrl, token), serverNetworks.keySet());
        }
    }

    /**
     * Deletes the nodes, with the password secrets k3s keeps for them: the server rejects an agent that joins under
     * a name it holds another password for.
     */
    private void forgetNodes(StoredCluster cluster, Set<String> nodes) {
        List<String> command = new ArrayList<>(List.of(
                "kubectl", "delete", "--ignore-not-found", "--namespace", "kube-system"));
        for (String node : nodes) {
            command.add("node/" + node);
            command.add("secret/" + node + ".node-password.k3s");
        }
        runInNode(cluster, command);
    }

    /**
     * Starts an agent on the server's networks: Docker's default one, and the configured or detected one the server
     * joined after it. A node that fails to start is logged and left to the next reconciliation.
     */
    private void startAgent(StoredCluster cluster, String node, StoredNodePool pool, String image, List<String> cmd,
                            Set<String> networks) {
        String containerName = serverContainerName(cluster) + "." + node;
        LOG.infov("Starting k3s agent container {0}", containerName);
        Map<String, String> labels = agentLabels(cluster);
        labels.put(NODE_NAME_LABEL, node);
        labels.put(NODE_CONFIG_LABEL, nodeConfig(pool));
        String containerId = null;
        try {
            lifecycleManager.removeWithVolumes(containerName);
            ContainerSpec spec = containerBuilder.newContainer(image)
                    .withName(containerName)
                    .withCmd(cmd)
                    .withLabels(labels)
                    // The metadata redirect script resolves this name.
                    .withHostDockerInternalOnLinux()
                    .withPrivileged(true)
                    .withLogRotation()
                    .build();
            containerId = lifecycleManager.create(spec);
            lifecycleManager.startCreated(containerId, spec);
            Set<String> joined = networksOf(containerId).keySet();
            for (String network : networks) {
                if (!joined.contains(network)) {
                    lifecycleManager.connectToNetwork(containerId, network);
                }
            }
        } catch (RuntimeException e) {
            LOG.warnv("Could not start k3s agent container {0}: {1}", containerName, e.getMessage());
            if (containerId != null) {
                lifecycleManager.removeWithVolumes(containerId);
            }
            return;
        }
        if (servesMetadata(cluster)) {
            redirectMetadataRequests(cluster, containerId);
        }
    }

    static List<String> agentCmd(StoredNodePool pool, String node, String serverUrl, String token) {
        List<String> cmd = new ArrayList<>(List.of(
                "agent", "--server", serverUrl, "--token", token, "--node-name", node));
        cmd.addAll(poolFlags(pool));
        return cmd;
    }

    private static String nodeConfig(StoredNodePool pool) {
        return String.join(" ", poolFlags(pool));
    }

    /** The k3s flags for the labels and taints of a pool's nodes. */
    private static List<String> poolFlags(StoredNodePool pool) {
        // The first is the label GKE puts on every node, which workloads select a pool by.
        List<String> flags = new ArrayList<>(List.of("--node-label=cloud.google.com/gke-nodepool=" + pool.getName()));
        Map<String, Object> nodeConfig = pool.getConfig() == null ? Map.of() : pool.getConfig();
        if (nodeConfig.get("labels") instanceof Map<?, ?> labels) {
            labels.forEach((key, value) -> flags.add("--node-label=" + key + "=" + value));
        }
        if (nodeConfig.get("taints") instanceof List<?> taints) {
            for (Object entry : taints) {
                if (entry instanceof Map<?, ?> taint && taint.get("key") != null) {
                    String effect = taintEffect(taint.get("effect"));
                    if (effect != null) {
                        // An empty value is left out of the JSON.
                        flags.add("--node-taint=" + taint.get("key") + "="
                                + Objects.toString(taint.get("value"), "") + ":" + effect);
                    }
                }
            }
        }
        return flags;
    }

    /**
     * The Kubernetes spelling of a GKE {@code NodeTaint.effect}, or null. The GAPIC REST clients send enums as
     * numbers ({@code $alt=json;enum-encoding=int}), gcloud and Terraform as names.
     */
    static String taintEffect(Object gkeEffect) {
        return switch (String.valueOf(gkeEffect)) {
            case "NO_SCHEDULE", "1" -> "NoSchedule";
            case "PREFER_NO_SCHEDULE", "2" -> "PreferNoSchedule";
            case "NO_EXECUTE", "3" -> "NoExecute";
            default -> null;
        };
    }

    /** A name too long for Kubernetes is cut, and ends in a hash that keeps it distinct. */
    static String nodeName(StoredCluster cluster, String poolName, int index) {
        String name = "gke-" + cluster.getName() + "-" + poolName + "-" + index;
        return name.length() <= NODE_NAME_MAX_LENGTH ? name
                : name.substring(0, NODE_NAME_MAX_LENGTH - 9) + "-" + String.format("%08x", name.hashCode());
    }

    private String serverContainerName(StoredCluster cluster) {
        return ContainerStorageHelper.dockerName(config, "gke-" + cluster.getProject() + "-" + cluster.getName());
    }

    /** The labels that find a cluster's agents. The owner label keeps another deployment's out. */
    private Map<String, String> agentLabels(StoredCluster cluster) {
        Map<String, String> labels = new LinkedHashMap<>(ContainerStorageHelper.resourceIdentityLabels(
                "gke", cluster.getName(), cluster.getProject(), cluster.getLocation()));
        labels.put(ContainerStorageHelper.OWNER_LABEL, ContainerStorageHelper.ownerIdentity(config));
        return labels;
    }

    private List<Container> listAgents(StoredCluster cluster) {
        return lifecycleManager.listContainersByLabels(
                "list the k3s agents of cluster " + cluster.getName(), agentLabels(cluster));
    }

    /**
     * Resolves the k3s data volume name. Pre-upgrade clusters used an unscoped
     * {@code floci-gke-<cluster>} name; an existing volume under that name is adopted so its
     * data survives the rename. New volumes are project-scoped, which also keeps clusters with
     * the same id in different projects apart. Long namespace+project+cluster combinations can
     * exceed the 63-character DNS label limit for in-network resolution of the container name.
     */
    String volumeName(StoredCluster cluster) {
        if (cluster.getVolumeName() != null && !cluster.getVolumeName().isBlank()) {
            return cluster.getVolumeName();
        }
        String legacy = LEGACY_VOLUME_PREFIX + cluster.getName();
        if (lifecycleManager.volumeExists(legacy)) {
            return legacy;
        }
        return ContainerStorageHelper.resourceName(config, "gke", null,
                cluster.getProject() + "-" + cluster.getName());
    }

    /** The raw k3s kubeconfig (server URL unmodified), for the internal kubeconfig endpoint. */
    public String kubeConfig(StoredCluster cluster) {
        if (cluster.getContainerId() == null) {
            return "";
        }
        try {
            return execInContainer(cluster.getContainerId(),
                    new String[]{"cat", "/etc/rancher/k3s/k3s.yaml"});
        } catch (Exception e) {
            LOG.warnv("Could not read kubeconfig for cluster {0}: {1}",
                    cluster.getName(), e.getMessage());
            return "";
        }
    }

    /**
     * The cluster's public {@code endpoint} — a bare {@code host:port} with no scheme, matching real
     * GKE (whose endpoint is a bare host). {@code gcloud container clusters get-credentials} prepends
     * {@code https://}, so a scheme here would produce a malformed {@code https://https://...} server.
     */
    static String resolvePublicEndpoint(boolean inContainer, String endpointMode,
                                        String containerName, int hostPort) {
        if (inContainer && ENDPOINT_MODE_NETWORK.equalsIgnoreCase(endpointMode)) {
            return containerName + ":" + K3S_API_SERVER_PORT;
        }
        return "localhost:" + hostPort;
    }

    /** floci-gcp's GKE token-webhook URL, reachable from inside the k3s container. */
    String webhookUrl() {
        return "http://" + dockerHostResolver.resolve() + ":" + config.port() + GkeTokenWebhookController.PATH;
    }

    /**
     * Writes the token-webhook kubeconfig (pointing the k3s API server's webhook at floci-gcp) to a
     * temp file and returns its path, or {@code null} if it could not be written (the caller then
     * skips the webhook so cluster creation still succeeds).
     */
    String writeWebhookKubeconfig(String clusterName) {
        try {
            Path dir = Files.createTempDirectory("floci-gke-webhook-");
            Path file = dir.resolve(WEBHOOK_CONFIG_FILE);
            Files.writeString(file, buildWebhookKubeconfig(webhookUrl()));
            return file.toString();
        } catch (IOException e) {
            LOG.warnv("GKE token-webhook disabled for cluster {0}: could not write kubeconfig: {1}",
                    clusterName, e.getMessage());
            return null;
        }
    }

    /** Streams the webhook kubeconfig into the (created, not-yet-started) k3s container at /etc. */
    private void copyWebhookIntoContainer(String containerId, String localFile, String clusterName) {
        try {
            RetryingTarCopier.copyHostResource(lifecycleManager.getDockerClient(), containerId,
                    WEBHOOK_CONFIG_DIR, localFile);
        } catch (Exception e) {
            LOG.warnv("GKE token-webhook may not authenticate for cluster {0}: could not copy kubeconfig "
                    + "into the k3s container: {1}", clusterName, e.getMessage());
        }
    }

    /**
     * Writes the GKE CRDs (BackendConfig, FrontendConfig, ServiceAttachment) into k3s's auto-deploy
     * manifests dir on the cluster's volume, so objects of those kinds apply as they do on GKE. Unlike
     * the webhook copy, a failure fails the start: {@link #isReady} waits for these CRDs.
     */
    private void copyGkeCrdsIntoContainer(String containerId) {
        RetryingTarCopier.copyBytes(lifecycleManager.getDockerClient(), containerId, K3S_DATA_DIR,
                GKE_CRDS_MANIFEST, gkeCrdsManifest(), 0644);
    }

    static byte[] gkeCrdsManifest() {
        return bundledManifest(GKE_CRDS_RESOURCE);
    }

    static byte[] bundledManifest(String resource) {
        try (InputStream in = GkeClusterManager.class.getClassLoader().getResourceAsStream(resource)) {
            if (in == null) {
                throw new IllegalStateException("Missing bundled resource " + resource);
            }
            return in.readAllBytes();
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot read " + resource, e);
        }
    }

    static String buildWebhookKubeconfig(String serverUrl) {
        return """
                apiVersion: v1
                kind: Config
                clusters:
                - name: floci-token-webhook
                  cluster:
                    server: %s
                users:
                - name: floci-token-webhook
                contexts:
                - name: floci-token-webhook
                  context:
                    cluster: floci-token-webhook
                    user: floci-token-webhook
                current-context: floci-token-webhook
                """.formatted(serverUrl);
    }

    private String execInContainer(String containerId, String[] cmd) throws Exception {
        DockerClient dockerClient = lifecycleManager.getDockerClient();
        ExecCreateCmdResponse exec = dockerClient
                .execCreateCmd(containerId)
                .withCmd(cmd)
                .withAttachStdout(true)
                .withAttachStderr(true)
                .exec();

        StringBuilder output = new StringBuilder();
        boolean completed = dockerClient.execStartCmd(exec.getId())
                .exec(new ResultCallback.Adapter<Frame>() {
                    @Override
                    public void onNext(Frame frame) {
                        output.append(new String(frame.getPayload(), StandardCharsets.UTF_8));
                    }
                })
                .awaitCompletion(10, TimeUnit.SECONDS);

        if (!completed) {
            throw new RuntimeException("exec timed out in container " + containerId);
        }
        return output.toString();
    }

    private String extractYamlField(String yaml, String fieldName) {
        for (String line : yaml.split("\n")) {
            String trimmed = line.trim();
            if (trimmed.startsWith(fieldName + ":")) {
                return trimmed.substring(fieldName.length() + 1).trim();
            }
        }
        return null;
    }

    @SuppressWarnings("java:S4830")
    private void disableSslVerification(javax.net.ssl.HttpsURLConnection conn) {
        try {
            javax.net.ssl.TrustManager[] trustAll = new javax.net.ssl.TrustManager[]{
                new javax.net.ssl.X509TrustManager() {
                    public java.security.cert.X509Certificate[] getAcceptedIssuers() {
                        return null;
                    }

                    public void checkClientTrusted(java.security.cert.X509Certificate[] c, String a) {
                    }

                    public void checkServerTrusted(java.security.cert.X509Certificate[] c, String a) {
                    }
                }
            };
            javax.net.ssl.SSLContext sc = javax.net.ssl.SSLContext.getInstance("TLS");
            sc.init(null, trustAll, new java.security.SecureRandom());
            conn.setSSLSocketFactory(sc.getSocketFactory());
            conn.setHostnameVerifier((h, s) -> true);
        } catch (Exception e) {
            LOG.debugv("Could not disable SSL verification: {0}", e.getMessage());
        }
    }
}
