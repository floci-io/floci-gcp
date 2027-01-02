package io.floci.gcp.core.common.docker;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.CreateContainerCmd;
import com.github.dockerjava.api.command.CreateContainerResponse;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.exception.DockerException;
import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.api.model.Bind;
import com.github.dockerjava.api.model.Capability;
import com.github.dockerjava.api.model.Container;
import com.github.dockerjava.api.model.ContainerNetwork;
import com.github.dockerjava.api.model.Device;
import com.github.dockerjava.api.model.DockerObjectAccessor;
import com.github.dockerjava.api.model.ExposedPort;
import com.github.dockerjava.api.model.HostConfig;
import com.github.dockerjava.api.model.Ports;
import com.github.dockerjava.api.model.RestartPolicy;
import io.floci.core.docker.ContainerDetector;
import io.floci.core.docker.ContainerExec;
import io.floci.gcp.config.EmulatorConfig;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.io.Closeable;
import java.io.OutputStream;
import java.time.Duration;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Shared code: other Floci emulators have their own copy. Replace this one when floci-core has it, see
 * <a href="https://github.com/floci-io/floci-core/issues/48">floci-core#48</a>.
 */
@ApplicationScoped
public class ContainerLifecycleManager {

    private static final Logger LOG = Logger.getLogger(ContainerLifecycleManager.class);
    private static final AtomicInteger DOCKER_API_THREAD = new AtomicInteger();

    private final DockerClientProducer dockerClients;
    private final ContainerDetector containerDetector;
    private final ImageCacheService imageCacheService;
    private final EmulatorConfig config;
    private final ExecutorService dockerApiExecutor = Executors.newCachedThreadPool(r -> {
        Thread thread = new Thread(r, "floci-docker-api-" + DOCKER_API_THREAD.incrementAndGet());
        thread.setDaemon(true);
        return thread;
    });

    @Inject
    public ContainerLifecycleManager(DockerClientProducer dockerClients,
                                     ContainerDetector containerDetector,
                                     ImageCacheService imageCacheService,
                                     EmulatorConfig config) {
        this.dockerClients = dockerClients;
        this.containerDetector = containerDetector;
        this.imageCacheService = imageCacheService;
        this.config = config;
    }

    @PreDestroy
    void shutdown() {
        dockerApiExecutor.shutdownNow();
    }

    public ContainerInfo createAndStart(ContainerSpec spec) {
        String containerId = create(spec);
        try {
            return startCreated(containerId, spec);
        } catch (Exception e) {
            // A failed start (e.g. host-port conflict) must not leak the created
            // container: retrying callers would accumulate Created containers and
            // fixed-name callers would hit name conflicts on the next attempt.
            removeIfExists(containerId);
            throw e;
        }
    }

    public String create(ContainerSpec spec) {
        LOG.debugv("Creating container: image={0}, name={1}", spec.image(), spec.name());

        imageCacheService.ensureImageExists(spec.image());

        HostConfig hostConfig = buildHostConfig(spec);

        CreateContainerCmd createCmd = dockerClient().createContainerCmd(spec.image())
                .withHostConfig(hostConfig);

        if (spec.name() != null) {
            createCmd.withName(spec.name());
        }
        if (spec.user() != null && !spec.user().isBlank()) {
            createCmd.withUser(spec.user());
        }
        if (spec.env() != null && !spec.env().isEmpty()) {
            createCmd.withEnv(spec.env());
        }
        if (spec.cmd() != null && !spec.cmd().isEmpty()) {
            createCmd.withCmd(spec.cmd());
        }
        if (spec.entrypoint() != null && !spec.entrypoint().isEmpty()) {
            createCmd.withEntrypoint(spec.entrypoint());
        }
        if (spec.workingDir() != null && !spec.workingDir().isBlank()) {
            createCmd.withWorkingDir(spec.workingDir());
        }
        if (spec.hostName() != null && !spec.hostName().isBlank()) {
            createCmd.withHostName(spec.hostName());
        }
        if (spec.tty()) {
            createCmd.withTty(true);
        }
        if (spec.stdinOpen()) {
            createCmd.withStdinOpen(true);
        }
        if (spec.exposedPorts() != null && !spec.exposedPorts().isEmpty()) {
            ExposedPort[] exposed = spec.exposedPorts().stream()
                    .map(ExposedPort::tcp)
                    .toArray(ExposedPort[]::new);
            createCmd.withExposedPorts(exposed);
        }
        createCmd.withLabels(mergedLabels(spec.labels()));

        CreateContainerResponse response = dockerApi("create container " + spec.name(), createCmd::exec);
        String containerId = response.getId();
        LOG.infov("Created container {0} (name={1})", containerId, spec.name());
        return containerId;
    }

    public ContainerInfo startCreated(String containerId, ContainerSpec spec) {
        // Before the start, so the entrypoint can already reach the network and its DNS server.
        if (spec.networkMode() != null && !spec.networkMode().isBlank() && spec.hasPortBindings()) {
            connectToNetwork(containerId, spec.networkMode());
        }

        dockerApi("start container " + containerId, () -> {
            dockerClient().startContainerCmd(containerId).exec();
            return null;
        });
        LOG.infov("Started container {0}", containerId);

        Map<Integer, EndpointInfo> endpoints = resolveEndpoints(containerId, spec);
        return new ContainerInfo(containerId, endpoints);
    }

    /** Attaches a container to one more network. A failure is logged, and the container keeps those it has. */
    public void connectToNetwork(String containerId, String network) {
        try {
            dockerApi("connect container " + containerId + " to network " + network, () -> {
                dockerClient().connectToNetworkCmd()
                        .withContainerId(containerId)
                        .withNetworkId(network)
                        .exec();
                return null;
            });
            LOG.debugv("Connected container {0} to network {1}", containerId, network);
        } catch (Exception e) {
            LOG.warnv("Could not connect container {0} to network {1}: {2}", containerId, network, e.getMessage());
        }
    }

    public void stopAndRemove(String containerId, Closeable logStream) {
        LOG.infov("Stopping container {0}", containerId);

        closeLogStream(logStream);

        try {
            dockerApi("stop container " + containerId, () -> {
                dockerClient().stopContainerCmd(containerId).withTimeout(5).exec();
                return null;
            });
        } catch (NotFoundException e) {
            LOG.debugv("Container {0} not found (already removed)", containerId);
            return;
        } catch (Exception e) {
            LOG.warnv("Error stopping container {0}: {1}", containerId, e.getMessage());
        }

        try {
            dockerApi("remove container " + containerId, () -> {
                dockerClient().removeContainerCmd(containerId).withForce(true).exec();
                return null;
            });
            LOG.debugv("Removed container {0}", containerId);
        } catch (NotFoundException e) {
            // Already gone
        } catch (Exception e) {
            LOG.warnv("Error removing container {0}: {1}", containerId, e.getMessage());
        }
    }

    public void forceRemove(String containerId, Closeable logStream) {
        LOG.infov("Force-removing container {0}", containerId);

        closeLogStream(logStream);

        try {
            dockerApi("force-remove container " + containerId, () -> {
                dockerClient().removeContainerCmd(containerId).withForce(true).exec();
                return null;
            });
            LOG.debugv("Force-removed container {0}", containerId);
        } catch (NotFoundException e) {
            LOG.debugv("Container {0} not found (already removed)", containerId);
        } catch (Exception e) {
            LOG.warnv("Error force-removing container {0}: {1}", containerId, e.getMessage());
        }
    }

    /**
     * Kills and removes the container, by ID or name, with the anonymous volumes its image declares, which
     * {@link #forceRemove} leaves behind. A missing container is not an error.
     */
    public void removeWithVolumes(String containerIdOrName) {
        try {
            dockerApi("remove container " + containerIdOrName, () -> {
                dockerClient().removeContainerCmd(containerIdOrName).withForce(true).withRemoveVolumes(true).exec();
                return null;
            });
            LOG.debugv("Removed container {0} and its anonymous volumes", containerIdOrName);
        } catch (NotFoundException e) {
            LOG.debugv("Container {0} not found (already removed)", containerIdOrName);
        } catch (Exception e) {
            LOG.warnv("Error removing container {0}: {1}", containerIdOrName, e.getMessage());
        }
    }

    private void closeLogStream(Closeable logStream) {
        if (logStream == null) {
            return;
        }
        try {
            logStream.close();
        } catch (Exception e) {
            LOG.debugv("Error closing log stream: {0}", e.getMessage());
        }
    }

    /**
     * Creates a named volume if it does not already exist. Idempotent — safe to call on every
     * container start. Labels the volume {@code floci=true} and
     * {@code floci_emulator=floci-gcp} so both
     * {@code docker volume prune --filter label=floci=true} (all emulators) and
     * {@code --filter label=floci_emulator=floci-gcp} (this emulator only) work.
     */
    public void ensureVolume(String volumeName) {
        if (!volumeExists(volumeName)) {
            LOG.infov("Creating Docker volume {0}", volumeName);
            dockerApi("create Docker volume " + volumeName, () -> {
                dockerClient().createVolumeCmd()
                        .withName(volumeName)
                        .withLabels(ContainerStorageHelper.defaultLabels(config))
                        .exec();
                return null;
            });
            LOG.infov("Created Docker volume {0}", volumeName);
        }
    }

    private Map<String, String> mergedLabels(Map<String, String> specLabels) {
        Map<String, String> labels = ContainerStorageHelper.defaultLabels(config);
        if (specLabels != null) {
            labels.putAll(specLabels);
        }
        return ContainerStorageHelper.withLegacyAliases(labels);
    }

    /**
     * Lists containers (running or not) matching {@code labelFilter}. When the filter names a
     * resource-identity label, the query runs again with the legacy keys and the results are merged by
     * container id, so containers created before the {@code io.floci.*} keys are found too. If only the
     * legacy query fails, the new-key results are still returned. Callers read the identity labels of
     * each result with {@link ContainerStorageHelper#labelValue}.
     */
    public List<Container> listContainersByLabels(String description, Map<String, String> labelFilter) {
        Map<String, Container> merged = new LinkedHashMap<>();
        for (Container container : listContainersWithLabels(description, labelFilter)) {
            merged.put(container.getId(), container);
        }
        Map<String, String> legacyFilter = ContainerStorageHelper.legacyLabelFilter(labelFilter);
        if (!legacyFilter.isEmpty()) {
            try {
                for (Container container : listContainersWithLabels(description + " (legacy labels)", legacyFilter)) {
                    merged.putIfAbsent(container.getId(), container);
                }
            } catch (RuntimeException e) {
                LOG.warnv("Could not {0} by legacy labels, using new-label results only: {1}", description,
                        e.getMessage());
            }
        }
        return List.copyOf(merged.values());
    }

    private List<Container> listContainersWithLabels(String description, Map<String, String> labelFilter) {
        List<Container> containers = dockerApi(description, () -> dockerClient().listContainersCmd()
                .withShowAll(true)
                .withLabelFilter(labelFilter)
                .exec());
        return containers == null ? List.of() : containers;
    }

    public void removeVolume(String volumeName) {
        try {
            LOG.infov("Removing Docker volume {0}", volumeName);
            dockerApi("remove Docker volume " + volumeName, () -> {
                dockerClient().removeVolumeCmd(volumeName).exec();
                return null;
            });
            LOG.infov("Removed Docker volume {0}", volumeName);
        } catch (NotFoundException e) {
            // Already gone
        } catch (Exception e) {
            LOG.warnv("Error removing volume {0}: {1}", volumeName, e.getMessage());
        }
    }

    public Optional<Container> findByName(String name) {
        try {
            List<Container> containers = dockerApi("list containers while searching for " + name,
                    () -> dockerClient().listContainersCmd()
                            .withShowAll(true)
                            .exec());

            for (Container c : containers) {
                String[] names = c.getNames();
                if (names == null) {
                    continue;
                }
                for (String n : names) {
                    if (n.equals("/" + name) || n.equals(name)) {
                        return Optional.of(c);
                    }
                }
            }
        } catch (Exception e) {
            LOG.debugv("Error searching for container {0}: {1}", name, e.getMessage());
        }
        return Optional.empty();
    }

    public ContainerInfo adopt(String containerId, List<Integer> ports) {
        LOG.infov("Adopting existing container {0}", containerId);

        InspectContainerResponse inspect = dockerApi("inspect container " + containerId,
                () -> dockerClient().inspectContainerCmd(containerId).exec());
        boolean running = Boolean.TRUE.equals(inspect.getState().getRunning());

        if (!running) {
            dockerApi("start adopted container " + containerId, () -> {
                dockerClient().startContainerCmd(containerId).exec();
                return null;
            });
            LOG.infov("Started adopted container {0}", containerId);
            inspect = dockerApi("inspect adopted container " + containerId,
                    () -> dockerClient().inspectContainerCmd(containerId).exec());
        }

        Map<Integer, EndpointInfo> endpoints = new HashMap<>();
        Map<Integer, Integer> publishedHostPorts = new HashMap<>();
        for (int port : ports) {
            endpoints.put(port, resolveEndpoint(inspect, port));
            OptionalInt published = readPublishedHostPort(inspect, port);
            if (published.isPresent()) {
                publishedHostPorts.put(port, published.getAsInt());
            }
        }

        return new ContainerInfo(containerId, endpoints, publishedHostPorts);
    }

    /**
     * Reads the host port a container's internal port is published on, independent of
     * whether floci-gcp itself runs inside a container. Unlike {@link #resolveEndpoint} —
     * which switches to container-IP + internal port in container mode — this always
     * reads the port binding, for URIs consumed by the host-side Docker daemon.
     */
    private static OptionalInt readPublishedHostPort(InspectContainerResponse inspect, int containerPort) {
        Ports ports = inspect.getNetworkSettings().getPorts();
        if (ports != null) {
            Ports.Binding[] binding = ports.getBindings().get(ExposedPort.tcp(containerPort));
            if (binding != null && binding.length > 0) {
                try {
                    return OptionalInt.of(Integer.parseInt(binding[0].getHostPortSpec()));
                } catch (NumberFormatException e) {
                    LOG.debugv("Unparseable host port binding for container port {0}: {1}",
                            String.valueOf(containerPort), binding[0].getHostPortSpec());
                }
            }
        }
        return OptionalInt.empty();
    }

    public void removeIfExists(String name) {
        try {
            dockerApi("remove stale container " + name, () -> {
                dockerClient().removeContainerCmd(name).withForce(true).exec();
                return null;
            });
            LOG.infov("Removed stale container {0}", name);
        } catch (NotFoundException e) {
            // Not found - normal case
        } catch (Exception e) {
            LOG.debugv("Could not remove container {0}: {1}", name, e.getMessage());
        }
    }

    public boolean isContainerRunning(String containerId) {
        try {
            InspectContainerResponse inspect = dockerApi("inspect container " + containerId,
                    () -> dockerClient().inspectContainerCmd(containerId).exec());
            return Boolean.TRUE.equals(inspect.getState().getRunning());
        } catch (NotFoundException e) {
            return false;
        } catch (Exception e) {
            LOG.warnv("Liveness check failed for container {0}: {1}", containerId, e.getMessage());
            return false;
        }
    }

    public EndpointInfo resolveEndpoint(String containerId, int containerPort) {
        InspectContainerResponse inspect = dockerApi("inspect container " + containerId,
                () -> dockerClient().inspectContainerCmd(containerId).exec());
        return resolveEndpoint(inspect, containerPort);
    }

    public EndpointInfo resolveEndpoint(String containerId, int containerPort, String preferredNetwork) {
        InspectContainerResponse inspect = dockerApi("inspect container " + containerId,
                () -> dockerClient().inspectContainerCmd(containerId).exec());
        return resolveEndpoint(inspect, containerPort, preferredNetwork);
    }

    public DockerClient getDockerClient() {
        return dockerClient();
    }

    /** See {@link DockerClientProducer#streamingClient()}. */
    public DockerClient getStreamingDockerClient() {
        return dockerClients.streamingClient();
    }

    public <T> T runDockerApi(String description, Callable<T> action) {
        return dockerApi(description, action);
    }

    public boolean volumeExists(String name) {
        if (name == null || name.isBlank()) {
            return false;
        }
        if (name.startsWith("/") || name.startsWith(".")) {
            return false;
        }
        if (name.length() >= 3 && Character.isLetter(name.charAt(0))
                && name.charAt(1) == ':' && (name.charAt(2) == '\\' || name.charAt(2) == '/')) {
            return false;
        }
        try {
            LOG.infov("Inspecting Docker volume {0}", name);
            dockerApi("inspect Docker volume " + name, () -> {
                dockerClient().inspectVolumeCmd(name).exec();
                return null;
            });
            LOG.infov("Docker volume {0} exists", name);
            return true;
        } catch (NotFoundException e) {
            LOG.infov("Docker volume {0} does not exist", name);
            return false;
        } catch (DockerException e) {
            LOG.warnv("Failed to inspect volume ''{0}'': {1}", name, e.getMessage());
            return false;
        }
    }

    private HostConfig buildHostConfig(ContainerSpec spec) {
        HostConfig hostConfig = HostConfig.newHostConfig();

        if (spec.privileged()) {
            hostConfig.withPrivileged(true);
        }
        if (spec.cgroupnsMode() != null && !spec.cgroupnsMode().isBlank()) {
            hostConfig.withCgroupnsMode(spec.cgroupnsMode());
        }
        // Supplementary groups (Docker --group-add), e.g. to give a process access to a
        // group-shared volume without changing its primary uid/gid.
        if (spec.groupAdd() != null && !spec.groupAdd().isEmpty()) {
            hostConfig.withGroupAdd(spec.groupAdd());
        }
        if (spec.securityOpts() != null && !spec.securityOpts().isEmpty()) {
            hostConfig.withSecurityOpts(spec.securityOpts());
        }

        if (spec.init() != null) {
            hostConfig.withInit(spec.init());
        }
        if (spec.devices() != null && !spec.devices().isEmpty()) {
            hostConfig.withDevices(spec.devices().stream().map(Device::parse).toArray(Device[]::new));
        }
        if (spec.unmaskedSystemPaths()) {
            // docker run turns systempaths=unconfined into these; the daemon does not know that option
            DockerObjectAccessor.overrideRawValue(hostConfig, "MaskedPaths", List.of());
            DockerObjectAccessor.overrideRawValue(hostConfig, "ReadonlyPaths", List.of());
        }
        if (spec.capAdd() != null && !spec.capAdd().isEmpty()) {
            hostConfig.withCapAdd(spec.capAdd().stream().map(Capability::valueOf).toArray(Capability[]::new));
        }
        if (spec.hasMemoryLimit()) {
            // Docker defaults the swap limit to twice the memory limit; an equal value disables swap.
            hostConfig.withMemory(spec.memoryBytes())
                    .withMemorySwap(spec.memoryBytes());
        }
        if (spec.hasCpuLimit()) {
            hostConfig.withNanoCPUs(effectiveNanoCpus(spec.nanoCpus()));
        }
        if (spec.hasPortBindings()) {
            Ports ports = new Ports();
            for (Map.Entry<Integer, Integer> entry : spec.portBindings().entrySet()) {
                int containerPort = entry.getKey();
                int hostPort = entry.getValue();
                boolean loopback = spec.loopbackPorts().contains(containerPort);
                Ports.Binding binding;
                if (hostPort == 0) {
                    // Docker picks a free host port as it binds; the port is read back after start.
                    binding = loopback ? Ports.Binding.bindIp("127.0.0.1") : Ports.Binding.empty();
                } else {
                    binding = loopback ? Ports.Binding.bindIpAndPort("127.0.0.1", hostPort) : Ports.Binding.bindPort(hostPort);
                }
                ports.bind(ExposedPort.tcp(containerPort), binding);
            }
            hostConfig.withPortBindings(ports);
        }
        if (spec.networkMode() != null && !spec.networkMode().isBlank() && !spec.hasPortBindings()) {
            hostConfig.withNetworkMode(spec.networkMode());
        }
        if (spec.mounts() != null && !spec.mounts().isEmpty()) {
            hostConfig.withMounts(spec.mounts());
        }
        if (spec.binds() != null && !spec.binds().isEmpty()) {
            hostConfig.withBinds(spec.binds().toArray(new Bind[0]));
        }
        if (spec.extraHosts() != null && !spec.extraHosts().isEmpty()) {
            hostConfig.withExtraHosts(spec.extraHosts().toArray(new String[0]));
        }
        if (spec.hasLogConfig()) {
            hostConfig.withLogConfig(spec.logConfig());
        }
        if (spec.restartPolicy() != null && !spec.restartPolicy().isBlank()) {
            hostConfig.withRestartPolicy(RestartPolicy.parse(spec.restartPolicy()));
        }
        if (spec.dnsServers() != null && !spec.dnsServers().isEmpty()) {
            hostConfig.withDns(spec.dnsServers().toArray(new String[0]));
        }

        return hostConfig;
    }

    // Docker rejects a NanoCPUs value above the host's CPU count, so clamp instead of failing the create.
    private long effectiveNanoCpus(long requested) {
        Integer hostCpus = dockerApi("docker info", () -> dockerClient().infoCmd().exec()).getNCPU();
        if (hostCpus == null || hostCpus <= 0) {
            return requested;
        }
        long hostNanoCpus = hostCpus * 1_000_000_000L;
        if (requested <= hostNanoCpus) {
            return requested;
        }
        LOG.infof("Clamping container CPU limit from %d to %d nanoCPUs to fit the %d CPUs available to Docker",
                requested, hostNanoCpus, hostCpus);
        return hostNanoCpus;
    }

    private Map<Integer, EndpointInfo> resolveEndpoints(String containerId, ContainerSpec spec) {
        if (spec.exposedPorts() == null || spec.exposedPorts().isEmpty()) {
            return Map.of();
        }

        InspectContainerResponse inspect = dockerApi("inspect container " + containerId,
                () -> dockerClient().inspectContainerCmd(containerId).exec());
        Map<Integer, EndpointInfo> endpoints = new HashMap<>();

        for (int containerPort : spec.exposedPorts()) {
            endpoints.put(containerPort, resolveEndpoint(inspect, containerPort, spec.networkMode()));
        }

        return endpoints;
    }

    private EndpointInfo resolveEndpoint(InspectContainerResponse inspect, int containerPort) {
        return resolveEndpoint(inspect, containerPort, null);
    }

    private EndpointInfo resolveEndpoint(InspectContainerResponse inspect, int containerPort, String preferredNetwork) {
        if (!containerDetector.isRunningInContainer()) {
            Map<ExposedPort, Ports.Binding[]> bindings = inspect.getNetworkSettings().getPorts().getBindings();
            Ports.Binding[] binding = bindings.get(ExposedPort.tcp(containerPort));

            if (binding != null && binding.length > 0) {
                int hostPort = Integer.parseInt(binding[0].getHostPortSpec());
                return new EndpointInfo("localhost", hostPort);
            }
            return new EndpointInfo("localhost", containerPort);
        } else {
            String containerIp = resolveContainerIp(inspect, preferredNetwork);
            return new EndpointInfo(containerIp, containerPort);
        }
    }

    private String resolveContainerIp(InspectContainerResponse inspect, String preferredNetwork) {
        Map<String, ContainerNetwork> networks = inspect.getNetworkSettings().getNetworks();
        if (networks != null) {
            if (preferredNetwork != null && networks.containsKey(preferredNetwork)) {
                String ip = networks.get(preferredNetwork).getIpAddress();
                if (ip != null && !ip.isBlank()) {
                    return ip;
                }
            }
            for (Map.Entry<String, ContainerNetwork> entry : networks.entrySet()) {
                String ip = entry.getValue().getIpAddress();
                if (ip != null && !ip.isBlank()) {
                    return ip;
                }
            }
        }
        return inspect.getNetworkSettings().getIpAddress();
    }

    /**
     * Runs a command inside a running container and returns its exit code and output.
     * Used to drive in-container CLIs (e.g. {@code psql}) without opening a network
     * connection from the emulator to the sidecar.
     */
    public ExecResult exec(String containerId, List<String> env, List<String> command) {
        return dockerApi("exec in container " + containerId, () -> {
            // The Docker API timeout bounds this call, so the exec itself waits without its own limit.
            ContainerExec.Result result = ContainerExec.runCheckedOutput(dockerClient(), containerId, env,
                    command.toArray(new String[0]), Integer.MAX_VALUE);
            return new ExecResult((int) result.exitCode(), result.stdout(), result.stderr());
        });
    }

    /**
     * Runs a long command (a guest script, for example) inside a running container, writing its output to the given
     * streams as it arrives. Unlike {@link #exec}, it is bounded by {@code timeout} rather than the Docker API
     * timeout, and a command that outlives it is reported as timed out and left running.
     */
    public ContainerExec.Result execStreaming(String containerId, List<String> env, List<String> command,
                                              Duration timeout, OutputStream stdout, OutputStream stderr) {
        return execStreaming(containerId, null, env, command, timeout, stdout, stderr);
    }

    /** As {@link #execStreaming(String, List, List, Duration, OutputStream, OutputStream)}, run as {@code user}. */
    public ContainerExec.Result execStreaming(String containerId, String user, List<String> env, List<String> command,
                                              Duration timeout, OutputStream stdout, OutputStream stderr) {
        int seconds = (int) Math.min(Integer.MAX_VALUE, Math.max(1L, timeout.toSeconds()));
        return ContainerExec.runCheckedOutput(dockerClient(), containerId, user, env, command.toArray(new String[0]), seconds,
                stdout, stderr);
    }

    private DockerClient dockerClient() {
        return dockerClients.client();
    }

    private <T> T dockerApi(String description, Callable<T> action) {
        Duration timeout = dockerClients.apiTimeout();
        Future<T> future = dockerApiExecutor.submit(action);
        try {
            return future.get(Math.max(1L, timeout.toMillis()), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            future.cancel(true);
            dockerClients.reset("Docker API timed out during " + description + " after " + timeout);
            throw new DockerApiTimeoutException(description, timeout, e);
        } catch (InterruptedException e) {
            future.cancel(true);
            Thread.currentThread().interrupt();
            dockerClients.reset("Docker API interrupted during " + description);
            throw new DockerApiTimeoutException(description, timeout, e);
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof RuntimeException runtimeException) {
                throw runtimeException;
            }
            if (cause instanceof Error error) {
                throw error;
            }
            throw new RuntimeException("Docker API call failed during " + description, cause);
        }
    }

    public static class DockerApiTimeoutException extends RuntimeException {
        DockerApiTimeoutException(String description, Duration timeout, Throwable cause) {
            super("Docker API timed out during " + description + " after " + timeout, cause);
        }
    }

    /**
     * Information about a created or adopted container.
     *
     * @param containerId the Docker container ID
     * @param endpoints map of container port to resolved endpoint (host:port for connection)
     * @param publishedHostPorts map of container port to the host port it is published on;
     *                           a port without a binding is absent
     */
    public record ContainerInfo(
            String containerId,
            Map<Integer, EndpointInfo> endpoints,
            Map<Integer, Integer> publishedHostPorts
    ) {
        public ContainerInfo(String containerId, Map<Integer, EndpointInfo> endpoints) {
            this(containerId, endpoints, Map.of());
        }

        public EndpointInfo getEndpoint(int containerPort) {
            return endpoints.get(containerPort);
        }

        /**
         * Gets the host port a container port is published on, regardless of whether
         * floci-gcp itself runs inside a container. Empty when the port has no binding.
         */
        public OptionalInt publishedHostPort(int containerPort) {
            Integer published = publishedHostPorts.get(containerPort);
            return published != null ? OptionalInt.of(published) : OptionalInt.empty();
        }
    }

    public record EndpointInfo(String host, int port) {
        @Override
        public String toString() {
            return host + ":" + port;
        }
    }

    public record ExecResult(int exitCode, String stdout, String stderr) {
    }
}
