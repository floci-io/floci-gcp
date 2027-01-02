package io.floci.gcp.services.cloudrun;

import com.google.cloud.run.v2.Container;
import com.google.cloud.run.v2.EnvVar;
import com.google.cloud.run.v2.Revision;
import com.google.cloud.run.v2.Volume;
import com.google.cloud.run.v2.VolumeMount;
import io.floci.core.docker.ContainerTeardown;
import io.floci.core.docker.RetryingTarCopier;
import io.floci.core.storage.StorageBackend;
import io.floci.core.storage.StorageFactory;
import io.floci.gcp.config.EmulatorConfig;
import io.floci.gcp.core.common.GcpException;
import io.floci.gcp.core.common.docker.ContainerBuilder;
import io.floci.gcp.core.common.docker.ContainerLifecycleManager;
import io.floci.gcp.core.common.docker.ContainerSpec;
import io.floci.gcp.core.common.docker.ContainerStorageHelper;
import io.floci.gcp.services.artifactregistry.ArtifactRegistryService;
import io.floci.gcp.services.cloudrun.model.CloudRunRuntimeInstance;
import io.floci.gcp.services.cloudrun.model.CloudRunRuntimeVolumeMount;
import io.floci.gcp.services.gcs.GcsService;
import io.floci.gcp.services.gcs.model.GcsObjectMeta;
import io.floci.gcp.services.gcs.model.GcsObjectPreconditions;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.type.TypeReference;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReadWriteLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;
import java.util.stream.Stream;

@ApplicationScoped
public class CloudRunRuntimeService implements ContainerTeardown {

    private static final Logger LOG = Logger.getLogger(CloudRunRuntimeService.class);
    private static final String GCS_VOLUME_HELPER_IMAGE = "alpine:3.20";
    private static final String GCS_VOLUME_HELPER_MOUNT = "/floci-gcs-volume";
    private static final int TAR_BLOCK_SIZE = 512;
    static final String SERVICE_TOKEN = "cloudrun";
    /**
     * Full resource name of the revision, job task or instance a workload container runs. Cloud Run's own
     * restart sweeps need it to tell workload kinds apart and to find the parent; {@code io.floci.resource-id}
     * carries only the short name.
     */
    static final String RESOURCE_NAME_LABEL = "io.floci.cloudrun.resource-name";

    private final StorageBackend<String, CloudRunRuntimeInstance> runtimeStore;
    private final ContainerBuilder containerBuilder;
    private final ContainerLifecycleManager lifecycleManager;
    private final EmulatorConfig config;
    private final GcsService gcsService;
    private final UnaryOperator<String> pullAddress;
    private final CloudRunSecretEnvironment secrets;
    /** Docker calls one start makes under {@code startLock}: create, start, network connect, remove on failure. */
    private static final int DOCKER_CALLS_PER_START = 4;
    /** Set when teardown begins with {@code memory} storage; no service container starts after it. */
    private volatile boolean closed;
    /** Held shared while a start creates its container and records it; teardown takes it exclusively. */
    private final ReadWriteLock startLock = new ReentrantReadWriteLock();

    @Inject
    public CloudRunRuntimeService(StorageFactory storageFactory,
                                  ContainerBuilder containerBuilder,
                                  ContainerLifecycleManager lifecycleManager,
                                  EmulatorConfig config,
                                  GcsService gcsService,
                                  ArtifactRegistryService artifactRegistry,
                                  CloudRunSecretEnvironment secrets) {
        this(storageFactory.createGlobal("cloudrun-runtime-instances", "cloudrun-runtime-instances.json",
                        new TypeReference<Map<String, CloudRunRuntimeInstance>>() {}),
                containerBuilder, lifecycleManager, config, gcsService, artifactRegistry::pullAddress, secrets);
    }

    CloudRunRuntimeService(StorageBackend<String, CloudRunRuntimeInstance> runtimeStore,
                           ContainerBuilder containerBuilder,
                           ContainerLifecycleManager lifecycleManager,
                           EmulatorConfig config) {
        this(runtimeStore, containerBuilder, lifecycleManager, config, null);
    }

    CloudRunRuntimeService(StorageBackend<String, CloudRunRuntimeInstance> runtimeStore,
                           ContainerBuilder containerBuilder,
                           ContainerLifecycleManager lifecycleManager,
                           EmulatorConfig config,
                           GcsService gcsService) {
        this(runtimeStore, containerBuilder, lifecycleManager, config, gcsService, UnaryOperator.identity());
    }

    CloudRunRuntimeService(StorageBackend<String, CloudRunRuntimeInstance> runtimeStore,
                           ContainerBuilder containerBuilder,
                           ContainerLifecycleManager lifecycleManager,
                           EmulatorConfig config,
                           GcsService gcsService,
                           UnaryOperator<String> pullAddress) {
        this(runtimeStore, containerBuilder, lifecycleManager, config, gcsService, pullAddress, null);
    }

    CloudRunRuntimeService(StorageBackend<String, CloudRunRuntimeInstance> runtimeStore,
                           ContainerBuilder containerBuilder,
                           ContainerLifecycleManager lifecycleManager,
                           EmulatorConfig config,
                           GcsService gcsService,
                           UnaryOperator<String> pullAddress,
                           CloudRunSecretEnvironment secrets) {
        this.runtimeStore = runtimeStore;
        this.containerBuilder = containerBuilder;
        this.lifecycleManager = lifecycleManager;
        this.config = config;
        this.gcsService = gcsService;
        this.pullAddress = pullAddress;
        this.secrets = secrets;
    }

    /** An image of a local Artifact Registry repository as Docker can pull it now, any other image unchanged. */
    String pullAddress(String image) {
        return pullAddress.apply(image);
    }

    public void initialize() {
        // Forces CDI proxy initialization on the request thread before background runtime work starts.
        containerBuilder.newContainer("scratch");
        lifecycleManager.getDockerClient().versionCmd();
    }

    void checkSecretAccess(String project, Revision revision, EnvVar env) {
        secrets.checkAccess(project, revision, env);
    }

    public CloudRunRuntimeInstance start(String project, String location,
                                         com.google.cloud.run.v2.Service service,
                                         Revision revision) {
        validateSupported(revision);
        if (config.services().cloudrun().mock()) {
            throw GcpException.unimplemented("Cloud Run execution mock mode does not start runtime containers");
        }

        com.google.cloud.run.v2.Container container = revision.getContainers(0);
        boolean hasSecrets = container.getEnvList().stream().anyMatch(EnvVar::hasValueSource);
        try {
            return startContainer(project, location, service, revision, container, hasSecrets);
        } catch (RuntimeException e) {
            if (!hasSecrets || e instanceof StartupFailure) {
                throw e;
            }
            // Docker and cleanup exceptions can include the environment. The caller logs and persists this error.
            throw GcpException.internal("Cloud Run container startup with secret environment variables failed");
        }
    }

    /** Only failures from secret lookup and local lifecycle checks may cross the Docker redaction boundary. */
    static final class StartupFailure extends GcpException {
        private StartupFailure(GcpException error) {
            super(error);
        }
    }

    private void requireOpen(boolean hasSecrets) {
        if (closed) {
            GcpException failure = GcpException.unavailable("Cloud Run runtime not started: the emulator is shutting down");
            throw hasSecrets ? new StartupFailure(failure) : failure;
        }
    }

    private CloudRunRuntimeInstance startContainer(String project, String location,
                                                    com.google.cloud.run.v2.Service service, Revision revision,
                                                    Container container, boolean hasSecrets) {
        int containerPort = ingressPort(container);
        String containerName = containerName(service.getName(), revision);
        List<CloudRunRuntimeVolumeMount> gcsVolumeMounts = prepareGcsVolumeMounts(revision, container);

        String containerId = null;
        try {
            // Fails when the image is not in its repository, and the volumes must not stay then.
            ContainerSpec spec = buildSpec(project, location, service, revision, container, containerPort,
                    containerName, gcsVolumeMounts);
            ContainerLifecycleManager.EndpointInfo endpoint;
            CloudRunRuntimeInstance starting;
            // The container and its record appear together for teardown; see stopManagedContainers.
            startLock.readLock().lock();
            try {
                requireOpen(hasSecrets);
                ContainerLifecycleManager.ContainerInfo info = lifecycleManager.createAndStart(spec);
                containerId = info.containerId();
                // Teardown may have stopped waiting during creation. The failure path removes the container.
                requireOpen(hasSecrets);
                endpoint = info.getEndpoint(containerPort);
                if (endpoint == null) {
                    throw GcpException.internal("Cloud Run runtime did not expose port " + containerPort);
                }
                starting = instance(project, location, service, revision, container,
                        info.containerId(), containerPort, spec.networkMode(), endpoint, "STARTING", null,
                        gcsVolumeMounts);
                runtimeStore.put(revision.getName(), starting);
            } finally {
                startLock.readLock().unlock();
            }
            try {
                waitForReady(endpoint, config.services().cloudrun().execution().startupTimeout());
            } catch (GcpException failure) {
                throw hasSecrets ? new StartupFailure(failure) : failure;
            }
            CloudRunRuntimeInstance ready = starting.withStatus("READY", null);
            runtimeStore.put(revision.getName(), ready);
            LOG.infof("Cloud Run runtime ready service=%s revision=%s endpoint=%s",
                    service.getName(), revision.getName(), endpoint);
            return ready;
        } catch (RuntimeException e) {
            try {
                if (containerId != null) {
                    lifecycleManager.forceRemove(containerId, null);
                }
            } finally {
                deleteMaterializedGcsVolumes(gcsVolumeMounts);
            }
            throw e;
        }
    }

    public void stopService(String serviceName) {
        stopInstances(serviceInstances(serviceName));
    }

    List<CloudRunRuntimeInstance> serviceInstances(String serviceName) {
        String prefix = serviceName + "/revisions/";
        return List.copyOf(runtimeStore.keys()).stream()
                .filter(key -> key.startsWith(prefix))
                .map(runtimeStore::get)
                .flatMap(Optional::stream)
                .toList();
    }

    List<CloudRunRuntimeInstance> serviceInstancesExcept(String serviceName, String keepRevisionName) {
        return serviceInstances(serviceName).stream()
                .filter(instance -> !instance.revisionName().equals(keepRevisionName))
                .toList();
    }

    void stopInstances(List<CloudRunRuntimeInstance> instances) {
        for (CloudRunRuntimeInstance instance : List.copyOf(instances)) {
            stopInstance(instance);
        }
    }

    public void stopOtherRevisions(String serviceName, String keepRevisionName) {
        stopInstances(serviceInstancesExcept(serviceName, keepRevisionName));
    }

    /**
     * Removes the service revision containers this process started when the runtime records do not outlive it
     * ({@code memory} storage): no later process could re-adopt them through {@link #getReady}. With persistent
     * storage they keep running for the next process to pick up again. Once {@code closed} is set no start creates a
     * container, and taking {@code startLock} waits for one already creating its container and record, so the
     * snapshot below includes every container this process started while the Docker daemon answers; past that wait,
     * teardown logs that a container may be left running.
     */
    @Override
    public void stopManagedContainers() {
        if (config.services().cloudrun().mock() || !"memory".equals(config.storage().mode())) {
            return;
        }
        closed = true;
        boolean quiet = false;
        try {
            quiet = startLock.writeLock().tryLock(
                    DOCKER_CALLS_PER_START * config.docker().apiTimeout().toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if (!quiet) {
            LOG.warn("A Cloud Run service container was still starting at shutdown and may be left running");
        }
        try {
            stopInstances(runtimeRecords(key -> key.contains("/services/")));
        } finally {
            if (quiet) {
                startLock.writeLock().unlock();
            }
        }
    }

    /**
     * Removes the service revision containers of this emulator (same {@code floci_emulator} and
     * {@code floci_namespace} labels, and owned by this deployment) that no runtime record references, which are
     * the ones a previous process left behind. A container with a record is kept for {@link #getReady} to
     * re-adopt. Returns how many were removed.
     */
    int removeLeftoverServiceContainers() {
        Map<String, String> filter = workloadFilter(config);
        String namespace = filter.get("floci_namespace");
        Set<String> recorded = new HashSet<>();
        for (CloudRunRuntimeInstance instance : runtimeRecords(key -> true)) {
            if (instance.containerId() != null) {
                recorded.add(instance.containerId());
            }
        }
        List<com.github.dockerjava.api.model.Container> containers;
        try {
            containers = lifecycleManager.listContainersByLabels("list Cloud Run service containers", filter);
        } catch (Exception e) {
            LOG.warnf(e, "Could not list leftover Cloud Run service containers");
            return 0;
        }
        int removed = 0;
        for (com.github.dockerjava.api.model.Container container : containers) {
            Map<String, String> labels = container.getLabels() == null ? Map.of() : container.getLabels();
            String resource = Objects.requireNonNullElse(workloadResourceName(labels), "");
            if (!resource.contains("/services/") || recorded.contains(container.getId())
                    || !Objects.equals(namespace, labels.get("floci_namespace"))
                    || !ContainerStorageHelper.ownedBy(config, labels)
                    || !isRemovableWorkload(container.getId(), labels)) {
                continue;
            }
            LOG.infof("Removing Cloud Run service container left by a previous emulator process "
                    + "container=%s revision=%s", container.getId(), resource);
            lifecycleManager.forceRemove(container.getId(), null);
            removed++;
        }
        return removed;
    }

    public Optional<CloudRunRuntimeInstance> getReady(String revisionName) {
        Optional<CloudRunRuntimeInstance> stored = runtimeStore.get(revisionName);
        if (stored.isEmpty() || !stored.get().ready()) {
            return Optional.empty();
        }

        CloudRunRuntimeInstance instance = stored.get();
        if (instance.containerId() == null || instance.containerId().isBlank()
                || !lifecycleManager.isContainerRunning(instance.containerId())) {
            runtimeStore.delete(revisionName);
            return Optional.empty();
        }

        try {
            ContainerLifecycleManager.EndpointInfo endpoint = lifecycleManager.resolveEndpoint(
                    instance.containerId(), instance.ingressContainerPort(), instance.dockerNetwork());
            CloudRunRuntimeInstance refreshed = instance.withEndpoint(endpoint.host(), endpoint.port());
            if (!refreshed.equals(instance)) {
                runtimeStore.put(revisionName, refreshed);
            }
            return Optional.of(refreshed);
        } catch (RuntimeException e) {
            LOG.debugf(e, "Cloud Run runtime endpoint lookup failed revision=%s", revisionName);
            return Optional.empty();
        }
    }

    Optional<CloudRunRuntimeInstance> runtimeRecord(String key) {
        return runtimeStore.get(key);
    }

    void saveRuntimeRecord(String key, CloudRunRuntimeInstance instance) {
        runtimeStore.put(key, instance);
    }

    List<CloudRunRuntimeInstance> runtimeRecords(Predicate<String> keyFilter) {
        return List.copyOf(runtimeStore.keys()).stream()
                .filter(keyFilter)
                .map(runtimeStore::get)
                .flatMap(Optional::stream)
                .toList();
    }

    void markFailed(String revisionName, String message) {
        runtimeStore.get(revisionName)
                .map(instance -> instance.withStatus("FAILED", message))
                .ifPresent(instance -> runtimeStore.put(revisionName, instance));
    }

    ContainerSpec buildSpec(String project, String location,
                            com.google.cloud.run.v2.Service service,
                            Revision revision,
                            com.google.cloud.run.v2.Container container,
                            int containerPort,
                            String containerName) {
        return buildSpec(project, location, service, revision, container, containerPort, containerName, List.of());
    }

    ContainerSpec buildSpec(String project, String location,
                            com.google.cloud.run.v2.Service service,
                            Revision revision,
                            com.google.cloud.run.v2.Container container,
                            int containerPort,
                            String containerName,
                            List<CloudRunRuntimeVolumeMount> gcsVolumeMounts) {
        Map<String, String> injectedEnv = new LinkedHashMap<>();
        for (EnvVar env : container.getEnvList()) {
            if (env.hasValueSource()) {
                try {
                    injectedEnv.put(env.getName(), secrets.resolve(project, revision, env));
                } catch (GcpException failure) {
                    throw new StartupFailure(failure);
                }
            }
        }
        injectedEnv.put("PORT", Integer.toString(containerPort));
        injectedEnv.put("K_SERVICE", lastSegment(service.getName()));
        injectedEnv.put("K_REVISION", lastSegment(revision.getName()));
        injectedEnv.put("K_CONFIGURATION", lastSegment(service.getName()));
        return buildWorkloadSpec(project, location, revision.getName(), containerName, container, injectedEnv,
                containerPort, gcsVolumeMounts);
    }

    /**
     * Builds the Docker spec for any Cloud Run workload container. {@code injectedEnv} is applied after the
     * container's own env, so emulator-provided variables win. {@code publishedPort} is null for workloads
     * that expose no port (job tasks, worker pool instances).
     */
    ContainerSpec buildWorkloadSpec(String project, String location,
                                    String resourceName,
                                    String containerName,
                                    Container container,
                                    Map<String, String> injectedEnv,
                                    Integer publishedPort,
                                    List<CloudRunRuntimeVolumeMount> gcsVolumeMounts) {
        Map<String, String> env = new LinkedHashMap<>();
        for (EnvVar envVar : container.getEnvList()) {
            env.put(envVar.getName(), envVar.getValue());
        }
        env.putAll(injectedEnv);

        ContainerBuilder.Builder builder = containerBuilder.newContainer(pullAddress(container.getImage()))
                .withName(containerName);
        if (publishedPort != null) {
            builder.withLoopbackDynamicPort(publishedPort);
        }
        builder.withDockerNetwork(Optional.empty())
                .withHostDockerInternalOnLinux()
                .withEmbeddedDns()
                .withLogRotation()
                .withLabels(workloadLabels(project, location, resourceName))
                .withLabels(Map.of(ContainerStorageHelper.OWNER_LABEL, ContainerStorageHelper.ownerIdentity(config)))
                .withSecurityOpts(configuredSecurityOpts());

        builder.withEnv(env.entrySet().stream()
                .map(e -> e.getKey() + "=" + e.getValue())
                .toList());
        if (!container.getCommandList().isEmpty()) {
            builder.withEntrypoint(container.getCommandList());
        }
        if (!container.getArgsList().isEmpty()) {
            builder.withCmd(container.getArgsList());
        }
        if (!container.getWorkingDir().isBlank()) {
            builder.withWorkingDir(container.getWorkingDir());
        }
        CloudRunResourceLimits limits = CloudRunResourceLimits.of(container);
        if (limits.memoryBytes() != null) {
            builder.withMemoryBytes(limits.memoryBytes());
        }
        if (limits.nanoCpus() != null) {
            builder.withNanoCpus(limits.nanoCpus());
        }
        for (CloudRunRuntimeVolumeMount mount : gcsVolumeMounts) {
            if (mount.volumeName() != null && !mount.volumeName().isBlank()) {
                builder.withNamedVolume(mount.volumeName(), mount.mountPath(), mount.readOnly());
            } else if (mount.readOnly()) {
                builder.withReadOnlyBind(mount.hostPath(), mount.mountPath());
            } else {
                builder.withBind(mount.hostPath(), mount.mountPath());
            }
        }
        return builder.build();
    }

    private void stopInstance(CloudRunRuntimeInstance instance) {
        try {
            try {
                if (instance.containerId() != null && !instance.containerId().isBlank()) {
                    lifecycleManager.forceRemove(instance.containerId(), null);
                }
            } catch (Exception e) {
                LOG.warnf(e, "Cloud Run runtime container cleanup failed revision=%s container=%s",
                        instance.revisionName(), instance.containerId());
            }
        } finally {
            cleanupGcsVolumeMounts(instance.gcsVolumeMounts());
            runtimeStore.get(instance.revisionName())
                    .filter(current -> sameRuntime(current, instance))
                    .ifPresent(current -> runtimeStore.delete(instance.revisionName()));
        }
    }

    private static boolean sameRuntime(CloudRunRuntimeInstance current, CloudRunRuntimeInstance expected) {
        return Objects.equals(current.containerId(), expected.containerId())
                && current.createTimeMillis() == expected.createTimeMillis();
    }

    static void validateSupported(Revision revision) {
        validateSupported(revision.getContainersList(), revision.getVolumesList(), true);
    }

    /**
     * Docker-mode constraints shared by every Cloud Run workload (services, job tasks, worker pools,
     * instances): exactly one container, GCS volumes only, at most one port, parseable resources.limits.
     */
    static void validateSupported(List<Container> containers, List<Volume> volumeList) {
        validateSupported(containers, volumeList, false);
    }

    private static void validateSupported(List<Container> containers, List<Volume> volumeList, boolean service) {
        if (containers.size() != 1) {
            throw GcpException.invalidArgument("Cloud Run execution supports exactly one container");
        }
        Map<String, Volume> volumes = new HashMap<>();
        for (Volume volume : volumeList) {
            if (volume.getName().isBlank()) {
                throw GcpException.invalidArgument("Cloud Run execution volume name is required");
            }
            if (!volume.hasGcs()) {
                throw GcpException.invalidArgument("Cloud Run execution supports only GCS volumes");
            }
            if (volume.getGcs().getBucket().isBlank()) {
                throw GcpException.invalidArgument("Cloud Run execution GCS volume bucket is required");
            }
            if (volume.getGcs().getMountOptionsCount() > 0) {
                throw GcpException.invalidArgument("Cloud Run execution does not support GCS volume mountOptions");
            }
            volumes.put(volume.getName(), volume);
        }
        Container container = containers.get(0);
        if (container.getImage().isBlank()) {
            throw GcpException.invalidArgument("Cloud Run execution requires a container image");
        }
        if (container.getPortsCount() > 1) {
            throw GcpException.invalidArgument("Cloud Run execution supports at most one container port");
        }
        CloudRunResourceLimits.of(container);
        if (container.getEnvList().stream().anyMatch(EnvVar::hasValueSource)) {
            if (!service) {
                throw GcpException.invalidArgument("Cloud Run execution does not support env valueSource");
            }
            CloudRunSecretEnvironment.validateVariables(container.getEnvList());
        }
        for (VolumeMount volumeMount : container.getVolumeMountsList()) {
            if (volumeMount.getName().isBlank()) {
                throw GcpException.invalidArgument("Cloud Run execution volume mount name is required");
            }
            if (!volumes.containsKey(volumeMount.getName())) {
                throw GcpException.invalidArgument("Cloud Run execution volume mount references unknown volume: "
                        + volumeMount.getName());
            }
            if (volumeMount.getMountPath().isBlank() || !volumeMount.getMountPath().startsWith("/")) {
                throw GcpException.invalidArgument("Cloud Run execution volume mount path must be absolute");
            }
        }
    }

    private int ingressPort(com.google.cloud.run.v2.Container container) {
        if (container.getPortsCount() == 0 || container.getPorts(0).getContainerPort() == 0) {
            return config.services().cloudrun().execution().defaultPort();
        }
        return container.getPorts(0).getContainerPort();
    }

    private CloudRunRuntimeInstance instance(String project, String location,
                                             com.google.cloud.run.v2.Service service,
                                             Revision revision,
                                             com.google.cloud.run.v2.Container container,
                                             String containerId,
                                             int containerPort,
                                             String dockerNetwork,
                                             ContainerLifecycleManager.EndpointInfo endpoint,
                                             String status,
                                             String lastError,
                                             List<CloudRunRuntimeVolumeMount> gcsVolumeMounts) {
        long now = System.currentTimeMillis();
        long requestTimeoutMillis = requestTimeout(revision).toMillis();
        return new CloudRunRuntimeInstance(project, location, service.getName(), revision.getName(),
                container.getImage(), containerId, containerPort, ingressH2c(container), dockerNetwork, endpoint.host(),
                endpoint.port(), service.getUri(), status, now, now, lastError, requestTimeoutMillis, gcsVolumeMounts);
    }

    static boolean ingressH2c(com.google.cloud.run.v2.Container container) {
        return container.getPortsCount() > 0 && "h2c".equals(container.getPorts(0).getName());
    }

    List<CloudRunRuntimeVolumeMount> prepareGcsVolumeMounts(Revision revision,
                                                            com.google.cloud.run.v2.Container container) {
        return prepareGcsVolumeMounts(revision.getName(), revision.getVolumesList(), container);
    }

    /**
     * Materializes the GCS volumes referenced by {@code container} for the workload {@code resourceName}.
     * Release them with {@link #releaseGcsVolumeMounts(List)} once the container is gone.
     */
    List<CloudRunRuntimeVolumeMount> prepareGcsVolumeMounts(String resourceName, List<Volume> volumeList,
                                                            Container container) {
        return prepareGcsVolumeMounts(resourceName, volumeList, container, null);
    }

    /**
     * Like {@link #prepareGcsVolumeMounts(String, List, Container)}, but also records, for
     * every materialized volume, the generation and MD5 of each object copied into it. Release the result with
     * {@link #releaseMergingGcsVolumeMounts(GcsVolumeMounts)}, which merges the volume back into the bucket instead
     * of mirroring it, so several workloads writing the same bucket prefix concurrently keep each other's changes.
     */
    GcsVolumeMounts prepareMergingGcsVolumeMounts(String resourceName, List<Volume> volumeList,
                                                  Container container) {
        Map<String, Map<String, GcsSnapshotObject>> snapshots = new HashMap<>();
        List<CloudRunRuntimeVolumeMount> mounts = prepareGcsVolumeMounts(resourceName, volumeList, container,
                snapshots);
        return new GcsVolumeMounts(mounts, Map.copyOf(snapshots));
    }

    private List<CloudRunRuntimeVolumeMount> prepareGcsVolumeMounts(
            String resourceName, List<Volume> volumeList, Container container,
            Map<String, Map<String, GcsSnapshotObject>> snapshots) {
        if (container.getVolumeMountsCount() == 0) {
            return List.of();
        }
        if (gcsService == null) {
            throw GcpException.unavailable("Cloud Run execution GCS volumes require Cloud Storage service");
        }

        Map<String, Volume> volumes = new HashMap<>();
        for (Volume volume : volumeList) {
            volumes.put(volume.getName(), volume);
        }

        Map<String, MaterializedGcsVolume> materialized = new HashMap<>();
        List<CloudRunRuntimeVolumeMount> mounts = new ArrayList<>();
        try {
            for (VolumeMount volumeMount : container.getVolumeMountsList()) {
                Volume volume = volumes.get(volumeMount.getName());
                String objectPrefix = normalizeVolumeSubPath(volumeMount.getSubPath());
                String key = volume.getName() + "\0" + objectPrefix;
                MaterializedGcsVolume source = materialized.get(key);
                if (source == null) {
                    Map<String, GcsSnapshotObject> snapshot = snapshots == null ? null : new HashMap<>();
                    source = materializeGcsVolume(volume.getGcs().getBucket(), objectPrefix,
                            volume.getGcs().getReadOnly(), resourceName, volume.getName(), snapshot);
                    materialized.put(key, source);
                    if (snapshots != null) {
                        snapshots.put(source.volumeName(), Map.copyOf(snapshot));
                    }
                }
                mounts.add(new CloudRunRuntimeVolumeMount(source.bucket(), source.objectPrefix(), source.volumeName(),
                        null, null, volumeMount.getMountPath(), source.readOnly()));
            }
            return List.copyOf(mounts);
        } catch (RuntimeException e) {
            deleteMaterializedGcsVolumes(mounts);
            materialized.values().forEach(source -> lifecycleManager.removeVolume(source.volumeName()));
            throw e;
        }
    }

    private MaterializedGcsVolume materializeGcsVolume(String bucket, String objectPrefix, boolean readOnly,
                                                       String revisionName, String volumeName,
                                                       Map<String, GcsSnapshotObject> snapshot) {
        String dockerVolumeName = ContainerStorageHelper.dockerName(config,
                "cloudrun-gcs-" + sanitize(lastSegment(revisionName))
                        + "-" + sanitize(volumeName) + "-" + UUID.randomUUID());
        try {
            gcsService.getBucket(bucket);
            lifecycleManager.ensureVolume(dockerVolumeName);
            copyGcsSnapshotToVolume(bucket, objectPrefix, dockerVolumeName, snapshot);
            return new MaterializedGcsVolume(bucket, objectPrefix, dockerVolumeName, readOnly);
        } catch (RuntimeException e) {
            lifecycleManager.removeVolume(dockerVolumeName);
            throw e;
        }
    }

    private void copyGcsSnapshotToVolume(String bucket, String objectPrefix, String volumeName,
                                         Map<String, GcsSnapshotObject> snapshot) {
        byte[] tar = gcsVolumeTar(bucket, objectPrefix, snapshot);
        withGcsVolumeHelper(volumeName, helperId -> lifecycleManager.runDockerApi(
                "copy GCS snapshot to Docker volume " + volumeName, () -> {
                    RetryingTarCopier.copyArchive(lifecycleManager.getDockerClient(), helperId,
                            GCS_VOLUME_HELPER_MOUNT, "GCS snapshot for " + volumeName, tar);
                    return null;
                }));
    }

    /**
     * Writes writable GCS volumes back to the bucket and removes the materialized copies.
     */
    void releaseGcsVolumeMounts(List<CloudRunRuntimeVolumeMount> mounts) {
        cleanupGcsVolumeMounts(mounts);
    }

    /**
     * Merges writable volumes prepared by {@link #prepareMergingGcsVolumeMounts} back into their buckets and removes
     * the materialized copies. See {@link #mergeWritableGcsVolumeFiles} for the merge rules. Every materialized
     * copy is removed even when a merge fails, in which case the remaining volumes are still merged and the
     * returned message describes the failures.
     *
     * @return the reason some writable volume could not be written back, or empty when every merge succeeded
     */
    Optional<String> releaseMergingGcsVolumeMounts(GcsVolumeMounts volumes) {
        if (volumes == null || volumes.mounts().isEmpty()) {
            return Optional.empty();
        }
        List<String> failures = new ArrayList<>();
        Set<String> syncedVolumes = new HashSet<>();
        try {
            for (CloudRunRuntimeVolumeMount mount : volumes.mounts()) {
                if (!mount.readOnly() && mount.volumeName() != null && !mount.volumeName().isBlank()
                        && syncedVolumes.add(mount.volumeName())) {
                    try {
                        mergeWritableGcsVolumeFiles(mount, copyVolumeFiles(mount.volumeName()),
                                volumes.snapshots().getOrDefault(mount.volumeName(), Map.of()));
                    } catch (Exception e) {
                        LOG.warnf(e, "Cloud Run GCS volume merge failed bucket=%s volume=%s",
                                mount.bucket(), mount.volumeName());
                        failures.add("bucket " + mount.bucket() + ": "
                                + (e.getMessage() == null ? e.toString() : e.getMessage()));
                    }
                }
            }
        } finally {
            deleteMaterializedGcsVolumes(volumes.mounts());
        }
        return failures.isEmpty() ? Optional.empty() : Optional.of(String.join("; ", failures));
    }

    /**
     * Writes the files of one writable volume back to its bucket prefix without touching changes made by others
     * since the volume was materialized: a file is uploaded only when it is new or its content differs from the
     * snapshot, and an object is deleted only when it was in the snapshot, is missing from {@code files}, and its
     * bucket generation still equals the snapshot generation. Objects created by other writers are never deleted.
     */
    void mergeWritableGcsVolumeFiles(CloudRunRuntimeVolumeMount mount, Map<String, byte[]> files,
                                     Map<String, GcsSnapshotObject> snapshot) {
        if (gcsService == null) {
            return;
        }
        Set<String> diskObjects = new HashSet<>();
        for (Map.Entry<String, byte[]> file : files.entrySet()) {
            String objectName = prefixedObjectName(mount.objectPrefix(), file.getKey());
            diskObjects.add(objectName);
            GcsSnapshotObject before = snapshot.get(objectName);
            if (before != null && before.md5().equals(md5(file.getValue()))) {
                continue;
            }
            gcsService.putObject(mount.bucket(), objectName, "application/octet-stream", file.getValue(),
                    config.effectiveBaseUrl());
        }
        for (Map.Entry<String, GcsSnapshotObject> object : snapshot.entrySet()) {
            if (diskObjects.contains(object.getKey())) {
                continue;
            }
            try {
                gcsService.deleteObject(mount.bucket(), object.getKey(), new GcsObjectPreconditions(
                        Long.parseLong(object.getValue().generation()), null, null, null));
            } catch (GcpException e) {
                LOG.debugf("Keeping GCS object changed since the volume snapshot bucket=%s object=%s: %s",
                        mount.bucket(), object.getKey(), e.getMessage());
            }
        }
    }

    private void cleanupGcsVolumeMounts(List<CloudRunRuntimeVolumeMount> mounts) {
        if (mounts == null || mounts.isEmpty()) {
            return;
        }
        Set<String> syncedRoots = new HashSet<>();
        for (CloudRunRuntimeVolumeMount mount : mounts) {
            String syncKey = mount.volumeName() != null && !mount.volumeName().isBlank()
                    ? mount.volumeName()
                    : mount.rootPath();
            if (!mount.readOnly() && syncKey != null && syncedRoots.add(syncKey)) {
                syncWritableGcsVolume(mount);
            }
        }
        deleteMaterializedGcsVolumes(mounts);
    }

    private void syncWritableGcsVolume(CloudRunRuntimeVolumeMount mount) {
        if (mount.volumeName() != null && !mount.volumeName().isBlank()) {
            syncWritableNamedGcsVolume(mount);
            return;
        }
        syncWritableHostGcsVolume(mount);
    }

    private void syncWritableNamedGcsVolume(CloudRunRuntimeVolumeMount mount) {
        if (gcsService == null) {
            return;
        }
        try {
            Map<String, byte[]> files = copyVolumeFiles(mount.volumeName());
            Set<String> diskObjects = new HashSet<>();
            for (Map.Entry<String, byte[]> file : files.entrySet()) {
                String objectName = prefixedObjectName(mount.objectPrefix(), file.getKey());
                diskObjects.add(objectName);
                gcsService.putObject(mount.bucket(), objectName, "application/octet-stream",
                        file.getValue(), config.effectiveBaseUrl());
            }
            for (GcsObjectMeta object : gcsService.listObjects(mount.bucket())) {
                if (isInObjectPrefix(object.getName(), mount.objectPrefix())
                        && !diskObjects.contains(object.getName())) {
                    gcsService.deleteObject(mount.bucket(), object.getName());
                }
            }
        } catch (Exception e) {
            LOG.warnf(e, "Cloud Run GCS volume sync failed bucket=%s volume=%s",
                    mount.bucket(), mount.volumeName());
        }
    }

    private void syncWritableHostGcsVolume(CloudRunRuntimeVolumeMount mount) {
        if (gcsService == null || mount.rootPath() == null || mount.rootPath().isBlank()) {
            return;
        }
        Path root = Path.of(mount.rootPath());
        if (!Files.isDirectory(root)) {
            return;
        }
        try {
            Set<String> diskObjects = new HashSet<>();
            try (Stream<Path> paths = Files.walk(root)) {
                for (Path path : paths.filter(p -> Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)).toList()) {
                    String objectName = prefixedObjectName(mount.objectPrefix(),
                            root.relativize(path).toString().replace('\\', '/'));
                    diskObjects.add(objectName);
                    String contentType = Files.probeContentType(path);
                    gcsService.putObject(mount.bucket(), objectName,
                            contentType != null ? contentType : "application/octet-stream",
                            Files.readAllBytes(path), config.effectiveBaseUrl());
                }
            }
            for (GcsObjectMeta object : gcsService.listObjects(mount.bucket())) {
                if (isInObjectPrefix(object.getName(), mount.objectPrefix())
                        && !diskObjects.contains(object.getName())) {
                    gcsService.deleteObject(mount.bucket(), object.getName());
                }
            }
        } catch (Exception e) {
            LOG.warnf(e, "Cloud Run GCS volume sync failed bucket=%s root=%s", mount.bucket(), mount.rootPath());
        }
    }

    private void deleteMaterializedGcsVolumes(List<CloudRunRuntimeVolumeMount> mounts) {
        Set<String> deletedRoots = new HashSet<>();
        for (CloudRunRuntimeVolumeMount mount : mounts) {
            if (mount.volumeName() != null && !mount.volumeName().isBlank()) {
                if (deletedRoots.add(mount.volumeName())) {
                    lifecycleManager.removeVolume(mount.volumeName());
                }
            } else if (mount.rootPath() != null && deletedRoots.add(mount.rootPath())) {
                deleteDirectory(Path.of(mount.rootPath()));
            }
        }
    }

    private void deleteDirectory(Path root) {
        if (root == null || !Files.exists(root)) {
            return;
        }
        try (Stream<Path> paths = Files.walk(root)) {
            paths.sorted(Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException e) {
                    LOG.debugf(e, "Could not delete Cloud Run GCS volume path=%s", path);
                }
            });
        } catch (IOException e) {
            LOG.debugf(e, "Could not delete Cloud Run GCS volume root=%s", root);
        }
    }

    /**
     * Builds the tar archive of the objects under {@code objectPrefix}. When {@code snapshot} is not null, records
     * the generation and MD5 of every file object archived. The generation is read before the bytes, so a
     * concurrent overwrite can only make the recorded generation older than the archived content, which makes a
     * later merge keep the object rather than delete it.
     */
    byte[] gcsVolumeTar(String bucket, String objectPrefix, Map<String, GcsSnapshotObject> snapshot) {
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            for (GcsObjectMeta object : gcsService.listObjects(bucket)) {
                Optional<String> entryName = strippedObjectName(object.getName(), objectPrefix);
                if (entryName.isEmpty() || entryName.get().isBlank()) {
                    continue;
                }
                if (object.getName().endsWith("/")) {
                    writeTarEntry(out, entryName.get(), new byte[0], true);
                } else if (snapshot == null) {
                    writeTarEntry(out, entryName.get(), gcsService.getObjectData(bucket, object.getName()), false);
                } else {
                    writeSnapshotTarEntry(out, bucket, object.getName(), entryName.get(), snapshot);
                }
            }
            out.write(new byte[TAR_BLOCK_SIZE * 2]);
            return out.toByteArray();
        } catch (IOException e) {
            throw GcpException.internal("Cloud Run execution could not prepare GCS volume archive: "
                    + e.getMessage());
        }
    }

    private void writeSnapshotTarEntry(ByteArrayOutputStream out, String bucket, String objectName, String entryName,
                                       Map<String, GcsSnapshotObject> snapshot) throws IOException {
        byte[] data;
        String generation;
        try {
            generation = gcsService.getObjectMeta(bucket, objectName).getGeneration();
            data = gcsService.getObjectData(bucket, objectName);
        } catch (GcpException e) {
            if (e.getHttpStatus() != 404) {
                throw e;
            }
            LOG.debugf("GCS object deleted while materializing volume bucket=%s object=%s", bucket, objectName);
            return;
        }
        writeTarEntry(out, entryName, data, false);
        if (generation != null) {
            snapshot.put(objectName, new GcsSnapshotObject(generation, md5(data)));
        }
    }

    private static String md5(byte[] data) {
        try {
            return Base64.getEncoder().encodeToString(MessageDigest.getInstance("MD5").digest(data));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("MD5 is not available", e);
        }
    }

    private Map<String, byte[]> copyVolumeFiles(String volumeName) {
        Map<String, byte[]> files = new HashMap<>();
        withGcsVolumeHelper(volumeName, helperId -> files.putAll(lifecycleManager.runDockerApi(
                "copy Docker volume files from " + volumeName, () -> {
                    try (InputStream in = lifecycleManager.getDockerClient()
                            .copyArchiveFromContainerCmd(helperId, GCS_VOLUME_HELPER_MOUNT + "/.")
                            .exec()) {
                        return readTarFiles(in);
                    }
                })));
        return files;
    }

    private void withGcsVolumeHelper(String volumeName, VolumeHelperAction action) {
        String helperName = ContainerStorageHelper.dockerName(config, "cloudrun-gcs-volume-" + UUID.randomUUID());
        String helperId = null;
        try {
            ContainerSpec helper = containerBuilder.newContainer(GCS_VOLUME_HELPER_IMAGE)
                    .withName(helperName)
                    .withNamedVolume(volumeName, GCS_VOLUME_HELPER_MOUNT)
                    .withLogRotation()
                    .build();
            helperId = lifecycleManager.create(helper);
            action.accept(helperId);
        } catch (IOException e) {
            throw GcpException.internal("Cloud Run execution could not copy GCS volume archive: "
                    + e.getMessage());
        } finally {
            if (helperId != null) {
                removeGcsVolumeHelper(helperId);
            } else {
                lifecycleManager.removeIfExists(helperName);
            }
        }
    }

    private void removeGcsVolumeHelper(String helperId) {
        try {
            lifecycleManager.forceRemove(helperId, null);
        } catch (Exception e) {
            LOG.debugf(e, "Could not remove Cloud Run GCS volume helper container=%s", helperId);
        }
    }

    private static void writeTarEntry(ByteArrayOutputStream out, String entryName, byte[] data, boolean directory)
            throws IOException {
        String normalized = normalizeArchiveEntryName(entryName, directory);
        if (normalized.isBlank()) {
            return;
        }
        byte[] header = new byte[TAR_BLOCK_SIZE];
        TarName tarName = tarName(normalized);
        writeUtf8(header, 0, 100, tarName.name());
        writeOctal(header, 100, 8, directory ? 0755 : 0644);
        writeOctal(header, 108, 8, 0);
        writeOctal(header, 116, 8, 0);
        writeOctal(header, 124, 12, directory ? 0 : data.length);
        writeOctal(header, 136, 12, System.currentTimeMillis() / 1000);
        Arrays.fill(header, 148, 156, (byte) ' ');
        header[156] = (byte) (directory ? '5' : '0');
        writeUtf8(header, 257, 6, "ustar");
        writeUtf8(header, 263, 2, "00");
        writeUtf8(header, 345, 155, tarName.prefix());

        long checksum = 0;
        for (byte b : header) {
            checksum += b & 0xff;
        }
        writeChecksum(header, checksum);

        out.write(header);
        if (!directory && data.length > 0) {
            out.write(data);
            int padding = TAR_BLOCK_SIZE - (data.length % TAR_BLOCK_SIZE);
            if (padding < TAR_BLOCK_SIZE) {
                out.write(new byte[padding]);
            }
        }
    }

    private static Map<String, byte[]> readTarFiles(InputStream in) throws IOException {
        Map<String, byte[]> files = new HashMap<>();
        while (true) {
            byte[] header = readBlock(in);
            if (header == null || isZeroBlock(header)) {
                break;
            }
            String name = readString(header, 0, 100);
            String prefix = readString(header, 345, 155);
            if (!prefix.isBlank()) {
                name = prefix + "/" + name;
            }
            long size = parseOctal(header, 124, 12);
            byte type = header[156];
            byte[] data = in.readNBytes(Math.toIntExact(size));
            skipFully(in, padding(size));
            if ((type == 0 || type == '0') && size >= 0) {
                String normalized = normalizeArchiveEntryName(name, false);
                if (!normalized.isBlank()) {
                    files.put(normalized, data);
                }
            }
        }
        return files;
    }

    private static byte[] readBlock(InputStream in) throws IOException {
        byte[] block = in.readNBytes(TAR_BLOCK_SIZE);
        if (block.length == 0) {
            return null;
        }
        if (block.length != TAR_BLOCK_SIZE) {
            throw new IOException("short tar header");
        }
        return block;
    }

    private static boolean isZeroBlock(byte[] block) {
        for (byte b : block) {
            if (b != 0) {
                return false;
            }
        }
        return true;
    }

    private static int padding(long size) {
        int remainder = (int) (size % TAR_BLOCK_SIZE);
        return remainder == 0 ? 0 : TAR_BLOCK_SIZE - remainder;
    }

    private static void skipFully(InputStream in, int bytes) throws IOException {
        int remaining = bytes;
        while (remaining > 0) {
            long skipped = in.skip(remaining);
            if (skipped <= 0) {
                if (in.read() < 0) {
                    throw new IOException("short tar padding");
                }
                skipped = 1;
            }
            remaining -= (int) skipped;
        }
    }

    private static void writeUtf8(byte[] target, int offset, int length, String value) {
        if (value == null || value.isBlank()) {
            return;
        }
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        System.arraycopy(bytes, 0, target, offset, Math.min(length, bytes.length));
    }

    private static void writeOctal(byte[] target, int offset, int length, long value) {
        String octal = Long.toOctalString(value);
        int start = offset + length - octal.length() - 1;
        if (start < offset) {
            throw GcpException.invalidArgument("Cloud Run GCS volume archive value is too large");
        }
        Arrays.fill(target, offset, offset + length, (byte) '0');
        byte[] bytes = octal.getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(bytes, 0, target, start, bytes.length);
        target[offset + length - 1] = 0;
    }

    private static void writeChecksum(byte[] target, long checksum) {
        String octal = Long.toOctalString(checksum);
        if (octal.length() > 6) {
            throw GcpException.invalidArgument("Cloud Run GCS volume archive checksum is too large");
        }
        Arrays.fill(target, 148, 156, (byte) '0');
        byte[] bytes = octal.getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(bytes, 0, target, 154 - bytes.length, bytes.length);
        target[154] = 0;
        target[155] = (byte) ' ';
    }

    private static long parseOctal(byte[] source, int offset, int length) {
        long value = 0;
        for (int i = offset; i < offset + length; i++) {
            byte b = source[i];
            if (b == 0 || b == ' ') {
                continue;
            }
            if (b < '0' || b > '7') {
                break;
            }
            value = value * 8 + (b - '0');
        }
        return value;
    }

    private static String readString(byte[] source, int offset, int length) {
        int end = offset;
        int limit = offset + length;
        while (end < limit && source[end] != 0) {
            end++;
        }
        return new String(source, offset, end - offset, StandardCharsets.UTF_8);
    }

    private static TarName tarName(String entryName) {
        byte[] nameBytes = entryName.getBytes(StandardCharsets.UTF_8);
        if (nameBytes.length <= 100) {
            return new TarName(entryName, "");
        }
        for (int slash = entryName.lastIndexOf('/'); slash > 0; slash = entryName.lastIndexOf('/', slash - 1)) {
            String prefix = entryName.substring(0, slash);
            String name = entryName.substring(slash + 1);
            if (prefix.getBytes(StandardCharsets.UTF_8).length <= 155
                    && name.getBytes(StandardCharsets.UTF_8).length <= 100) {
                return new TarName(name, prefix);
            }
        }
        throw GcpException.invalidArgument("Cloud Run GCS volume object name is too long: " + entryName);
    }

    private static Optional<String> strippedObjectName(String objectName, String objectPrefix) {
        validateArchivePath(objectName, "object name");
        if (objectPrefix == null || objectPrefix.isBlank()) {
            return Optional.of(objectName);
        }
        String prefix = objectPrefix.endsWith("/") ? objectPrefix : objectPrefix + "/";
        if (!objectName.startsWith(prefix)) {
            return Optional.empty();
        }
        return Optional.of(objectName.substring(prefix.length()));
    }

    private static boolean isInObjectPrefix(String objectName, String objectPrefix) {
        return strippedObjectName(objectName, objectPrefix).isPresent();
    }

    private static String prefixedObjectName(String objectPrefix, String entryName) {
        String normalizedEntry = normalizeArchiveEntryName(entryName, false);
        if (objectPrefix == null || objectPrefix.isBlank()) {
            return normalizedEntry;
        }
        return objectPrefix + "/" + normalizedEntry;
    }

    private static String normalizeVolumeSubPath(String subPath) {
        if (subPath == null || subPath.isBlank() || ".".equals(subPath)) {
            return "";
        }
        validateArchivePath(subPath, "subPath");
        String normalized = Path.of(subPath).normalize().toString().replace('\\', '/');
        return ".".equals(normalized) ? "" : normalized;
    }

    private static String normalizeArchiveEntryName(String entryName, boolean directory) {
        String normalized = entryName == null ? "" : entryName;
        while (normalized.startsWith("./")) {
            normalized = normalized.substring(2);
        }
        if (normalized.isBlank() || ".".equals(normalized) || "./".equals(normalized)) {
            return "";
        }
        validateArchivePath(normalized, "archive entry");
        normalized = Path.of(normalized).normalize().toString().replace('\\', '/');
        if (directory && !normalized.endsWith("/")) {
            normalized += "/";
        }
        return normalized;
    }

    private static void validateArchivePath(String value, String description) {
        if (value == null || value.isBlank() || value.indexOf('\0') >= 0) {
            throw GcpException.invalidArgument("Cloud Run GCS volume " + description + " is invalid: " + value);
        }
        Path path = Path.of(value).normalize();
        if (path.isAbsolute() || path.startsWith("..")) {
            throw GcpException.invalidArgument("Cloud Run GCS volume " + description + " escapes bucket root: "
                    + value);
        }
    }

    private record MaterializedGcsVolume(String bucket, String objectPrefix, String volumeName, boolean readOnly) {}

    /** Materialized GCS volume mounts and, per Docker volume name, the objects copied into that volume. */
    record GcsVolumeMounts(List<CloudRunRuntimeVolumeMount> mounts,
                           Map<String, Map<String, GcsSnapshotObject>> snapshots) {
        static final GcsVolumeMounts EMPTY = new GcsVolumeMounts(List.of(), Map.of());
    }

    /** The generation and base64 MD5 of an object as copied into a materialized volume. */
    record GcsSnapshotObject(String generation, String md5) {}

    private record TarName(String name, String prefix) {}

    @FunctionalInterface
    private interface VolumeHelperAction {
        void accept(String containerId) throws IOException;
    }

    private Duration requestTimeout(Revision revision) {
        if (revision.hasTimeout() && (revision.getTimeout().getSeconds() > 0 || revision.getTimeout().getNanos() > 0)) {
            return Duration.ofSeconds(revision.getTimeout().getSeconds(), revision.getTimeout().getNanos());
        }
        return config.services().cloudrun().execution().requestTimeout();
    }

    void waitForReady(ContainerLifecycleManager.EndpointInfo endpoint, Duration timeout) {
        long deadline = System.nanoTime() + timeout.toNanos();
        RuntimeException last = null;
        while (System.nanoTime() < deadline) {
            try (Socket socket = new Socket()) {
                socket.connect(new InetSocketAddress(endpoint.host(), endpoint.port()), 500);
                return;
            } catch (Exception e) {
                last = new RuntimeException(e);
                try {
                    Thread.sleep(250);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw GcpException.unavailable("Cloud Run runtime startup interrupted");
                }
            }
        }
        String detail = endpoint.toString();
        if (last != null && last.getCause() != null && last.getCause().getMessage() != null) {
            detail = last.getCause().getMessage();
        }
        throw GcpException.unavailable("Cloud Run runtime did not become ready before timeout: " + detail);
    }

    private String containerName(String serviceName, Revision revision) {
        String name = "cloudrun-" + sanitize(lastSegment(serviceName))
                + "-" + sanitize(lastSegment(revision.getName()));
        if (!revision.getUid().isBlank()) {
            name = name + "-" + sanitize(revision.getUid());
        }
        return ContainerStorageHelper.dockerName(config, name);
    }

    static Map<String, String> workloadLabels(String project, String location, String resourceName) {
        Map<String, String> labels = ContainerStorageHelper.resourceIdentityLabels(
                SERVICE_TOKEN, lastSegment(resourceName), project, location);
        labels.put(RESOURCE_NAME_LABEL, resourceName);
        return labels;
    }

    private List<String> configuredSecurityOpts() {
        return config.services().cloudrun().execution().securityOpts().orElse(List.of()).stream()
                .map(String::strip)
                .filter(opt -> !opt.isEmpty())
                .toList();
    }

    /**
     * Full resource name of the workload behind a container, read from {@link #RESOURCE_NAME_LABEL}. A container
     * created before the {@code io.floci.*} keys carries only the legacy resource label, which held the full name;
     * it is used only when the container has no {@code io.floci.resource-id}, whose legacy alias is the short name.
     */
    static String workloadResourceName(Map<String, String> labels) {
        if (labels == null) {
            return null;
        }
        String resourceName = labels.get(RESOURCE_NAME_LABEL);
        if (resourceName != null || labels.containsKey(ContainerStorageHelper.RESOURCE_ID_LABEL)) {
            return resourceName;
        }
        return ContainerStorageHelper.labelValue(labels, ContainerStorageHelper.RESOURCE_ID_LABEL);
    }

    /** Docker label filter for the Cloud Run workload containers of this emulator, spelled with the new keys. */
    static Map<String, String> workloadFilter(EmulatorConfig config) {
        Map<String, String> filter = new LinkedHashMap<>(ContainerStorageHelper.defaultLabels(config));
        filter.put(ContainerStorageHelper.SERVICE_LABEL, SERVICE_TOKEN);
        return filter;
    }

    /**
     * Whether a listed container may be removed as a Cloud Run workload: it is labelled {@code cloudrun} and none
     * of its identity labels disagrees with its legacy alias. A disagreement means something outside Floci
     * relabelled the container, so it is left alone and a warning is logged.
     */
    static boolean isRemovableWorkload(String containerId, Map<String, String> labels) {
        List<String> conflicts = ContainerStorageHelper.conflictingAliases(labels);
        if (!conflicts.isEmpty()) {
            LOG.warnf("Leaving container %s alone: labels %s disagree with their legacy aliases", containerId,
                    conflicts);
            return false;
        }
        return SERVICE_TOKEN.equals(ContainerStorageHelper.labelValue(labels, ContainerStorageHelper.SERVICE_LABEL));
    }

    /**
     * Docker container name for a Cloud Run workload, built from sanitized name parts.
     */
    String workloadContainerName(String... parts) {
        StringBuilder name = new StringBuilder("cloudrun");
        for (String part : parts) {
            name.append('-').append(sanitize(part));
        }
        return ContainerStorageHelper.dockerName(config, name.toString());
    }

    static String sanitize(String value) {
        return value.replaceAll("[^A-Za-z0-9_.-]", "-");
    }

    static String lastSegment(String name) {
        int slash = name.lastIndexOf('/');
        return slash < 0 ? name : name.substring(slash + 1);
    }
}
