package io.floci.gcp.services.cloudrun;

import com.github.dockerjava.api.model.MountType;
import com.google.cloud.run.v2.Container;
import com.google.cloud.run.v2.ContainerPort;
import com.google.cloud.run.v2.EmptyDirVolumeSource;
import com.google.cloud.run.v2.EnvVar;
import com.google.cloud.run.v2.EnvVarSource;
import com.google.cloud.run.v2.GCSVolumeSource;
import com.google.cloud.run.v2.ResourceRequirements;
import com.google.cloud.run.v2.Revision;
import com.google.cloud.run.v2.SecretKeySelector;
import com.google.cloud.run.v2.Service;
import com.google.cloud.run.v2.Volume;
import com.google.cloud.run.v2.VolumeMount;
import io.floci.core.docker.DockerHostResolver;
import io.floci.core.storage.InMemoryStorage;
import io.floci.gcp.config.EmulatorConfig;
import io.floci.gcp.core.common.GcpException;
import io.floci.gcp.core.common.ProjectRegistry;
import io.floci.gcp.core.common.dns.EmbeddedDnsServer;
import io.floci.gcp.core.common.docker.ContainerBuilder;
import io.floci.gcp.core.common.docker.ContainerLifecycleManager;
import io.floci.gcp.core.common.docker.ContainerSpec;
import io.floci.gcp.core.common.docker.ContainerStorageHelper;
import io.floci.gcp.services.cloudrun.model.CloudRunRuntimeInstance;
import io.floci.gcp.services.cloudrun.model.CloudRunRuntimeVolumeMount;
import io.floci.gcp.services.gcs.GcsService;
import io.floci.gcp.services.gcs.GcsServiceFixtures;
import io.floci.gcp.services.gcs.model.GcsObjectMeta;
import io.floci.gcp.services.iam.IamService;
import io.floci.gcp.services.iam.authorization.IamAuthorizationService;
import io.floci.gcp.services.secretmanager.SecretManagerService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.UnaryOperator;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class CloudRunRuntimeServiceTest {

    private EmulatorConfig config;
    private ContainerLifecycleManager lifecycleManager;
    private CloudRunRuntimeService runtimeService;
    private EmbeddedDnsServer embeddedDnsServer;

    @BeforeEach
    void setUp() {
        config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.docker().network()).thenReturn(Optional.empty());
        when(config.services().cloudrun().mock()).thenReturn(false);
        when(config.services().cloudrun().execution().defaultPort()).thenReturn(8080);
        when(config.services().cloudrun().execution().startupTimeout()).thenReturn(Duration.ofSeconds(1));
        when(config.services().cloudrun().execution().requestTimeout()).thenReturn(Duration.ofSeconds(300));
        when(config.effectiveBaseUrl()).thenReturn("http://localhost:4588");
        when(config.docker().logMaxSize()).thenReturn("10m");
        when(config.docker().logMaxFile()).thenReturn("3");
        when(config.docker().resourceNamespace()).thenReturn(Optional.empty());
        when(config.docker().apiTimeout()).thenReturn(Duration.ofSeconds(30));

        DockerHostResolver dockerHostResolver = mock(DockerHostResolver.class);
        when(dockerHostResolver.isLinuxHost()).thenReturn(false);
        embeddedDnsServer = mock(EmbeddedDnsServer.class);
        ContainerBuilder containerBuilder = new ContainerBuilder(config, dockerHostResolver, embeddedDnsServer);
        lifecycleManager = mock(ContainerLifecycleManager.class);
        runtimeService = new CloudRunRuntimeService(new InMemoryStorage<>(), containerBuilder,
                lifecycleManager, config);
    }

    @Test
    void rejectsBinaryValuesThatDockerCannotRepresent() {
        ProjectRegistry projects = mock(ProjectRegistry.class);
        when(projects.canonicalResourceName(anyString())).thenReturn("projects/p1/secrets/token");
        SecretManagerService secrets = mock(SecretManagerService.class);
        CloudRunSecretEnvironment environment = new CloudRunSecretEnvironment(projects, secrets,
                mock(IamService.class), mock(IamAuthorizationService.class));
        Revision revision = secretRevision("token", "1");
        for (byte[] bytes : List.of(new byte[]{0}, new byte[]{(byte) 0xff})) {
            when(secrets.accessSecretPayload(anyString(), any())).thenReturn(bytes);
            assertThrows(GcpException.class, () -> environment.resolve("p1", revision, revision.getContainers(0).getEnv(0)));
        }
    }

    @Test
    void secretSelectorsAreOnlySupportedOnServiceRevisions() {
        Revision valid = secretRevision("projects/other-project/secrets/token", "latest");
        CloudRunRuntimeService.validateSupported(valid);
        assertThrows(GcpException.class, () -> CloudRunRuntimeService.validateSupported(
                valid.getContainersList(), valid.getVolumesList()));
        for (String name : List.of("", "projects//secrets/key", "bad key", "token/versions/1",
                "projects/p/secrets/key/versions/latest", "projects/p/locations/us/secrets/key")) {
            assertThrows(GcpException.class, () -> CloudRunRuntimeService.validateSupported(secretRevision(name, "1")));
        }
        for (String version : List.of("", "0", "-1", "prod", "1/2")) {
            assertThrows(GcpException.class, () -> CloudRunRuntimeService.validateSupported(secretRevision("key", version)));
        }
        EnvVar unsupported = EnvVar.newBuilder().setName("TOKEN").setValueSource(EnvVarSource.getDefaultInstance()).build();
        assertThrows(GcpException.class, () -> CloudRunSecretEnvironment.validateVariables(List.of(unsupported)));
    }

    @Test
    void startupErrorsDiscardDockerDiagnosticsAndRemoveAllocatedContainer() {
        CloudRunSecretEnvironment secrets = mock(CloudRunSecretEnvironment.class);
        CloudRunRuntimeService runtime = new CloudRunRuntimeService(new InMemoryStorage<>(), containerBuilder(),
                lifecycleManager, config, null, UnaryOperator.identity(), secrets);
        Revision revision = secretRevision("token", "1");
        when(secrets.resolve(anyString(), any(), any())).thenReturn("synthetic-marker");
        ContainerLifecycleManager.ContainerInfo info = mock(ContainerLifecycleManager.ContainerInfo.class);
        when(info.containerId()).thenReturn("allocated");
        when(info.getEndpoint(8080)).thenThrow(GcpException.internal("TOKEN=synthetic-marker"));
        when(lifecycleManager.createAndStart(any())).thenReturn(info);

        GcpException failure = assertThrows(GcpException.class,
                () -> runtime.start("p1", "us-central1", service(), revision));

        assertFalse(failure.getMessage().contains("synthetic-marker"));
        assertNull(failure.getCause());
        verify(lifecycleManager).forceRemove("allocated", null);
        assertTrue(runtime.serviceInstances(service().getName()).isEmpty());
    }

    @Test
    void secretStartupReportsReadinessTimeoutWithoutExposingValues() {
        CloudRunSecretEnvironment secrets = mock(CloudRunSecretEnvironment.class);
        CloudRunRuntimeService runtime = new CloudRunRuntimeService(new InMemoryStorage<>(), containerBuilder(),
                lifecycleManager, config, null, UnaryOperator.identity(), secrets);
        when(secrets.resolve(anyString(), any(), any())).thenReturn("synthetic-marker");
        when(config.services().cloudrun().execution().startupTimeout()).thenReturn(Duration.ZERO);
        when(lifecycleManager.createAndStart(any())).thenReturn(new ContainerLifecycleManager.ContainerInfo(
                "allocated", Map.of(8080, new ContainerLifecycleManager.EndpointInfo("127.0.0.1", 1))));

        GcpException failure = assertThrows(GcpException.class,
                () -> runtime.start("p1", "us-central1", service(), secretRevision("token", "1")));

        assertEquals("UNAVAILABLE", failure.getGcpStatus());
        assertTrue(failure.getMessage().contains("timeout"));
        assertFalse(failure.getMessage().contains("synthetic-marker"));
        verify(lifecycleManager).forceRemove("allocated", null);
    }

    private static Revision secretRevision(String secret, String version) {
        Revision.Builder builder = revision().toBuilder();
        builder.getContainersBuilder(0).addEnv(EnvVar.newBuilder().setName("TOKEN")
                .setValueSource(EnvVarSource.newBuilder().setSecretKeyRef(SecretKeySelector.newBuilder()
                        .setSecret(secret).setVersion(version))));
        return builder.build();
    }

    @Test
    void buildSpecMapsCloudRunContainerAndSystemEnvWins() {
        Service service = Service.newBuilder()
                .setName("projects/p1/locations/us-central1/services/svc")
                .build();
        Revision revision = Revision.newBuilder()
                .setName(service.getName() + "/revisions/svc-00001")
                .addContainers(Container.newBuilder()
                        .setImage("gcr.io/p1/svc:latest")
                        .addEnv(EnvVar.newBuilder().setName("USER_ENV").setValue("value"))
                        .addEnv(EnvVar.newBuilder().setName("PORT").setValue("9999"))
                        .addCommand("/app/server")
                        .addArgs("--debug")
                        .setWorkingDir("/workspace")
                        .addPorts(ContainerPort.newBuilder().setContainerPort(9090)))
                .build();

        ContainerSpec spec = runtimeService.buildSpec("p1", "us-central1", service, revision,
                revision.getContainers(0), 9090, "container-name");

        assertEquals("gcr.io/p1/svc:latest", spec.image());
        assertEquals("container-name", spec.name());
        assertEquals(0, spec.portBindings().get(9090));
        assertEquals("/workspace", spec.workingDir());
        assertEquals("/app/server", spec.entrypoint().get(0));
        assertEquals("--debug", spec.cmd().get(0));
        assertTrue(spec.env().contains("USER_ENV=value"));
        assertTrue(spec.env().contains("PORT=9090"));
        assertFalse(spec.env().contains("PORT=9999"));
        assertTrue(spec.env().contains("K_SERVICE=svc"));
        assertTrue(spec.env().contains("K_REVISION=svc-00001"));
        assertEquals(Map.of(
                "io.floci", "gcp",
                "io.floci.service", "cloudrun",
                "io.floci.resource-id", "svc-00001",
                "io.floci.project", "p1",
                "io.floci.location", "us-central1",
                "io.floci.cloudrun.resource-name", revision.getName(),
                ContainerStorageHelper.OWNER_LABEL, ContainerStorageHelper.ownerIdentity(config)), spec.labels());
    }

    @Test
    void buildSpecUsesTheEmbeddedDnsServer() {
        when(embeddedDnsServer.getServerIp()).thenReturn(Optional.of("172.18.0.2"));
        when(config.dns().containerFallbackEnabled()).thenReturn(true);
        when(config.dns().containerFallbackServers()).thenReturn(List.of("8.8.8.8"));
        Service service = Service.newBuilder()
                .setName("projects/p1/locations/us-central1/services/svc")
                .build();
        Revision revision = Revision.newBuilder()
                .setName(service.getName() + "/revisions/svc-00001")
                .addContainers(Container.newBuilder().setImage("gcr.io/p1/svc:latest"))
                .build();

        ContainerSpec spec = runtimeService.buildSpec("p1", "us-central1", service, revision,
                revision.getContainers(0), 8080, "container-name");

        assertEquals(List.of("172.18.0.2", "8.8.8.8"), spec.dnsServers());
    }

    @Test
    void buildSpecAppliesResourceLimitsToTheServiceContainer() {
        Service service = Service.newBuilder()
                .setName("projects/p1/locations/us-central1/services/svc")
                .build();
        Revision revision = Revision.newBuilder()
                .setName(service.getName() + "/revisions/svc-00001")
                .addContainers(Container.newBuilder()
                        .setImage("gcr.io/p1/svc:latest")
                        .setResources(ResourceRequirements.newBuilder()
                                .putLimits("cpu", "1")
                                .putLimits("memory", "256Mi")))
                .build();

        ContainerSpec spec = runtimeService.buildSpec("p1", "us-central1", service, revision,
                revision.getContainers(0), 8080, "container-name");

        assertEquals(268_435_456L, spec.memoryBytes());
        assertEquals(1_000_000_000L, spec.nanoCpus());
    }

    @Test
    void buildWorkloadSpecAppliesResourceLimitsToPortlessWorkloads() {
        Container container = Container.newBuilder()
                .setImage("gcr.io/p1/job:latest")
                .setResources(ResourceRequirements.newBuilder()
                        .putLimits("cpu", "1")
                        .putLimits("memory", "256Mi"))
                .build();

        ContainerSpec spec = runtimeService.buildWorkloadSpec("p1", "us-central1",
                "projects/p1/locations/us-central1/jobs/job/executions/job-abc/tasks/0", "task-container",
                container, Map.of(), null, List.of());

        assertEquals(268_435_456L, spec.memoryBytes());
        assertEquals(1_000_000_000L, spec.nanoCpus());
    }

    @Test
    void buildWorkloadSpecLeavesLimitsUnsetWhenTheContainerHasNone() {
        Container container = Container.newBuilder()
                .setImage("gcr.io/p1/job:latest")
                .build();

        ContainerSpec spec = runtimeService.buildWorkloadSpec("p1", "us-central1",
                "projects/p1/locations/us-central1/jobs/job/executions/job-abc/tasks/0", "task-container",
                container, Map.of(), null, List.of());

        assertEquals("gcr.io/p1/job:latest", spec.image());
        assertNull(spec.memoryBytes());
        assertNull(spec.nanoCpus());
    }

    @Test
    void validateSupportedRejectsAnUnparseableResourceLimit() {
        Container container = Container.newBuilder()
                .setImage("gcr.io/p1/svc:latest")
                .setResources(ResourceRequirements.newBuilder().putLimits("memory", "abc"))
                .build();

        GcpException ex = assertThrows(GcpException.class,
                () -> CloudRunRuntimeService.validateSupported(List.of(container), List.of()));

        assertEquals("INVALID_ARGUMENT", ex.getGcpStatus());
        assertEquals("Invalid value for resources.limits.memory: abc", ex.getMessage());
    }

    @Test
    void workloadIngressPortIsPublishedOnLoopbackOnly() {
        Container container = Container.newBuilder().setImage("gcr.io/p1/app:latest").build();

        ContainerSpec spec = runtimeService.buildWorkloadSpec("p1", "us-central1",
                "projects/p1/locations/us-central1/instances/app", "container-name", container, Map.of(),
                8080, List.of());

        assertEquals(List.of(8080), spec.loopbackPorts());
    }

    @Test
    void workloadSpecUsesDockerDefaultSecurityProfileUnlessConfigured() {
        Container container = Container.newBuilder().setImage("alpine:3.22").build();

        ContainerSpec spec = runtimeService.buildWorkloadSpec("p1", "us-central1",
                "projects/p1/locations/us-central1/jobs/userns", "task-0", container, Map.of(), null, List.of());

        assertEquals(List.of(), spec.securityOpts());
    }

    @Test
    void workloadSpecAppliesConfiguredSecurityOpts() {
        when(config.services().cloudrun().execution().securityOpts())
                .thenReturn(Optional.of(List.of("seccomp=unconfined", " apparmor=unconfined", " ")));
        Container container = Container.newBuilder().setImage("alpine:3.22").build();

        ContainerSpec spec = runtimeService.buildWorkloadSpec("p1", "us-central1",
                "projects/p1/locations/us-central1/jobs/userns", "task-0", container, Map.of(), null, List.of());

        assertEquals(List.of("seccomp=unconfined", "apparmor=unconfined"), spec.securityOpts());
    }

    @Test
    void ingressUsesHttp11ByDefaultAndH2cWhenExplicitlyConfigured() {
        Container defaultContainer = Container.newBuilder()
                .addPorts(ContainerPort.newBuilder().setContainerPort(8080))
                .build();
        Container h2cContainer = Container.newBuilder()
                .addPorts(ContainerPort.newBuilder().setName("h2c").setContainerPort(8080))
                .build();

        assertFalse(CloudRunRuntimeService.ingressH2c(defaultContainer));
        assertTrue(CloudRunRuntimeService.ingressH2c(h2cContainer));
    }

    @Test
    void aLocalArtifactRegistryImageIsNotLookedForInTheMirror() {
        when(config.docker().imageRegistryBase()).thenReturn(Optional.of("mirror.example.com"));
        CloudRunRuntimeService service = new CloudRunRuntimeService(new InMemoryStorage<>(), containerBuilder(),
                lifecycleManager, config, null, image -> image.replace("us-docker.pkg.dev/p1/app/web:v1",
                        "localhost:4588/us-docker.pkg.dev/p1/app/web@sha256:1"));

        assertEquals("localhost:4588/us-docker.pkg.dev/p1/app/web@sha256:1",
                imageOf(service, "us-docker.pkg.dev/p1/app/web:v1"));
        assertEquals("mirror.example.com/busybox", imageOf(service, "busybox"));
    }

    private static String imageOf(CloudRunRuntimeService service, String image) {
        return service.buildWorkloadSpec("p1", "us-central1", "resource", "container",
                Container.newBuilder().setImage(image).build(), Map.of(), null, List.of()).image();
    }

    @Test
    void aStartWhoseImageIsMissingRemovesItsVolumes() {
        CloudRunRuntimeService service = new CloudRunRuntimeService(new InMemoryStorage<>(), containerBuilder(),
                lifecycleManager, config, mock(GcsService.class), image -> {
                    throw GcpException.notFound("Image '" + image + "' not found.");
                });
        Revision revision = revision().toBuilder()
                .addVolumes(Volume.newBuilder().setName("site")
                        .setGcs(GCSVolumeSource.newBuilder().setBucket("b").setReadOnly(true)))
                .setContainers(0, Container.newBuilder().setImage("missing")
                        .addVolumeMounts(VolumeMount.newBuilder().setName("site").setMountPath("/site")))
                .build();

        GcpException missing = assertThrows(GcpException.class,
                () -> service.start("p1", "us-central1", service(), revision));

        assertEquals("Image 'missing' not found.", missing.getMessage());
        verify(lifecycleManager).ensureVolume(startsWith("floci-gcp-cloudrun-gcs-"));
        verify(lifecycleManager).removeVolume(startsWith("floci-gcp-cloudrun-gcs-"));
    }

    @Test
    void buildSpecMountsReadOnlyGcsVolumeSnapshot() {
        CloudRunRuntimeService service = new CloudRunRuntimeService(new InMemoryStorage<>(), containerBuilder(),
                lifecycleManager, config);
        Service cloudRunService = Service.newBuilder()
                .setName("projects/p1/locations/us-central1/services/svc")
                .build();
        Revision revision = Revision.newBuilder()
                .setName(cloudRunService.getName() + "/revisions/svc-00001")
                .addContainers(Container.newBuilder()
                        .setImage("nginx:latest"))
                .build();
        List<CloudRunRuntimeVolumeMount> mounts = List.of(new CloudRunRuntimeVolumeMount(
                "site-bucket", "", "floci-gcp-cloudrun-gcs-test", null, null,
                "/usr/share/nginx/html", true));

        ContainerSpec spec = service.buildSpec("p1", "us-central1", cloudRunService, revision,
                revision.getContainers(0), 8080, "container-name", mounts);

        assertTrue(spec.binds().isEmpty());
        assertEquals(1, spec.mounts().size());
        assertEquals(MountType.VOLUME, spec.mounts().get(0).getType());
        assertEquals("floci-gcp-cloudrun-gcs-test", spec.mounts().get(0).getSource());
        assertEquals("/usr/share/nginx/html", spec.mounts().get(0).getTarget());
        assertEquals(Boolean.TRUE, spec.mounts().get(0).getReadOnly());
        assertEquals(Boolean.TRUE, spec.mounts().get(0).getVolumeOptions().getNoCopy());
    }

    @Test
    void stopInstancesSyncsWritableGcsVolumeBeforeDeletingSnapshot() throws Exception {
        GcsService gcsService = mock(GcsService.class);
        when(gcsService.listObjects("site-bucket")).thenReturn(List.of(object("old.txt")));
        CloudRunRuntimeService service = new CloudRunRuntimeService(new InMemoryStorage<>(), containerBuilder(),
                lifecycleManager, config, gcsService);
        Path root = Files.createTempDirectory("cloudrun-gcs-test-");
        Files.writeString(root.resolve("new.txt"), "new content");
        List<CloudRunRuntimeVolumeMount> mounts = List.of(new CloudRunRuntimeVolumeMount(
                "site-bucket", root.toString(), root.toString(), "/data", false));

        service.stopInstances(List.of(instance("projects/p1/locations/us-central1/services/svc/revisions/svc-00001",
                12345, "container-id", 1, mounts)));

        verify(gcsService).putObject(eq("site-bucket"), eq("new.txt"), anyString(),
                argThat(bytes -> Arrays.equals(bytes, "new content".getBytes(StandardCharsets.UTF_8))),
                eq("http://localhost:4588"));
        verify(gcsService).deleteObject("site-bucket", "old.txt");
        assertFalse(Files.exists(root));
    }

    @Test
    void mergingWriteBackKeepsObjectsWrittenByConcurrentAttempts() {
        GcsService gcsService = GcsServiceFixtures.inMemory("p1");
        gcsService.createBucket("out-bucket", "p1", "http://localhost:4588", Map.of());
        String seedGeneration = gcsService.putObject("out-bucket", "seed.txt", "text/plain", bytes("seed"),
                "http://localhost:4588").getGeneration();
        CloudRunRuntimeService service = new CloudRunRuntimeService(new InMemoryStorage<>(), containerBuilder(),
                lifecycleManager, config, gcsService);
        Map<String, CloudRunRuntimeService.GcsSnapshotObject> first = new HashMap<>();
        Map<String, CloudRunRuntimeService.GcsSnapshotObject> second = new HashMap<>();
        service.gcsVolumeTar("out-bucket", "", first);
        service.gcsVolumeTar("out-bucket", "", second);

        service.mergeWritableGcsVolumeFiles(writableMount("out-bucket", "", "task0"),
                Map.of("seed.txt", bytes("seed"), "task-0.txt", bytes("zero")), first);
        service.mergeWritableGcsVolumeFiles(writableMount("out-bucket", "", "task1"),
                Map.of("seed.txt", bytes("seed"), "task-1.txt", bytes("one")), second);

        assertEquals(List.of("seed.txt", "task-0.txt", "task-1.txt"), objectNames(gcsService, "out-bucket"));
        assertEquals("zero", text(gcsService, "out-bucket", "task-0.txt"));
        assertEquals("one", text(gcsService, "out-bucket", "task-1.txt"));
        assertEquals(seedGeneration, gcsService.getObjectMeta("out-bucket", "seed.txt").getGeneration(),
                "an unchanged file is not uploaded again");
    }

    @Test
    void mergingWriteBackDeletesOnlySnapshotObjectsNobodyChanged() {
        GcsService gcsService = GcsServiceFixtures.inMemory("p1");
        gcsService.createBucket("out-bucket", "p1", "http://localhost:4588", Map.of());
        for (String name : List.of("out/removed.txt", "out/overwritten.txt", "out/edited.txt", "other.txt")) {
            gcsService.putObject("out-bucket", name, "text/plain", bytes("old"), "http://localhost:4588");
        }
        CloudRunRuntimeService service = new CloudRunRuntimeService(new InMemoryStorage<>(), containerBuilder(),
                lifecycleManager, config, gcsService);
        Map<String, CloudRunRuntimeService.GcsSnapshotObject> snapshot = new HashMap<>();
        service.gcsVolumeTar("out-bucket", "out", snapshot);
        assertEquals(Set.of("out/removed.txt", "out/overwritten.txt", "out/edited.txt"), snapshot.keySet());
        gcsService.putObject("out-bucket", "out/overwritten.txt", "text/plain", bytes("concurrent"),
                "http://localhost:4588");
        gcsService.putObject("out-bucket", "out/created.txt", "text/plain", bytes("concurrent"),
                "http://localhost:4588");

        service.mergeWritableGcsVolumeFiles(writableMount("out-bucket", "out", "task0"),
                Map.of("edited.txt", bytes("new")), snapshot);

        assertEquals(List.of("other.txt", "out/created.txt", "out/edited.txt", "out/overwritten.txt"),
                objectNames(gcsService, "out-bucket"));
        assertEquals("new", text(gcsService, "out-bucket", "out/edited.txt"));
        assertEquals("concurrent", text(gcsService, "out-bucket", "out/overwritten.txt"));
    }

    @Test
    void mergingReleaseReportsAFailedUploadAndStillRemovesEveryVolume() {
        GcsService gcsService = mock(GcsService.class);
        when(gcsService.putObject(eq("fail-bucket"), anyString(), anyString(), any(byte[].class), anyString()))
                .thenThrow(GcpException.internal("upload failed"));
        doReturn(Map.of("out.txt", bytes("output"))).when(lifecycleManager).runDockerApi(anyString(), any());
        CloudRunRuntimeService service = new CloudRunRuntimeService(new InMemoryStorage<>(), containerBuilder(),
                lifecycleManager, config, gcsService);
        CloudRunRuntimeService.GcsVolumeMounts volumes = new CloudRunRuntimeService.GcsVolumeMounts(List.of(
                writableMount("fail-bucket", "", "vol-fail"),
                writableMount("ok-bucket", "", "vol-ok"),
                new CloudRunRuntimeVolumeMount("ro-bucket", "", "vol-ro", null, null, "/in", true)), Map.of());

        Optional<String> failure = service.releaseMergingGcsVolumeMounts(volumes);

        assertEquals(Optional.of("bucket fail-bucket: upload failed"), failure);
        verify(gcsService).putObject(eq("ok-bucket"), eq("out.txt"), anyString(),
                argThat(data -> Arrays.equals(data, bytes("output"))), eq("http://localhost:4588"));
        verify(lifecycleManager).removeVolume("vol-fail");
        verify(lifecycleManager).removeVolume("vol-ok");
        verify(lifecycleManager).removeVolume("vol-ro");
    }

    @Test
    void mergingReleaseReportsNothingWhenEveryWriteBackSucceeds() {
        GcsService gcsService = mock(GcsService.class);
        doReturn(Map.of("out.txt", bytes("output"))).when(lifecycleManager).runDockerApi(anyString(), any());
        CloudRunRuntimeService service = new CloudRunRuntimeService(new InMemoryStorage<>(), containerBuilder(),
                lifecycleManager, config, gcsService);

        Optional<String> failure = service.releaseMergingGcsVolumeMounts(new CloudRunRuntimeService.GcsVolumeMounts(
                List.of(writableMount("ok-bucket", "", "vol-ok")), Map.of()));

        assertTrue(failure.isEmpty());
        verify(lifecycleManager).removeVolume("vol-ok");
    }

    @Test
    void unsupportedContainerShapesFailBeforeDocker() {
        Service service = Service.newBuilder()
                .setName("projects/p1/locations/us-central1/services/svc")
                .build();
        Revision revision = Revision.newBuilder()
                .setName(service.getName() + "/revisions/svc-00001")
                .addContainers(Container.newBuilder().setImage("gcr.io/p1/one"))
                .addContainers(Container.newBuilder().setImage("gcr.io/p1/two"))
                .build();

        GcpException ex = assertThrows(GcpException.class,
                () -> runtimeService.start("p1", "us-central1", service, revision));

        assertEquals("INVALID_ARGUMENT", ex.getGcpStatus());
    }

    @Test
    void unsupportedVolumeShapesFailBeforeDocker() {
        Revision nonGcsVolume = Revision.newBuilder()
                .addVolumes(Volume.newBuilder()
                        .setName("cache")
                        .setEmptyDir(EmptyDirVolumeSource.newBuilder()))
                .addContainers(Container.newBuilder()
                        .setImage("gcr.io/p1/svc:latest")
                        .addVolumeMounts(VolumeMount.newBuilder()
                                .setName("cache")
                                .setMountPath("/cache")))
                .build();
        Revision unknownMount = Revision.newBuilder()
                .addVolumes(Volume.newBuilder()
                        .setName("site")
                        .setGcs(GCSVolumeSource.newBuilder().setBucket("site-bucket")))
                .addContainers(Container.newBuilder()
                        .setImage("gcr.io/p1/svc:latest")
                        .addVolumeMounts(VolumeMount.newBuilder()
                                .setName("missing")
                                .setMountPath("/site")))
                .build();
        Revision mountOptions = Revision.newBuilder()
                .addVolumes(Volume.newBuilder()
                        .setName("site")
                        .setGcs(GCSVolumeSource.newBuilder()
                                .setBucket("site-bucket")
                                .addMountOptions("implicit-dirs")))
                .addContainers(Container.newBuilder()
                        .setImage("gcr.io/p1/svc:latest")
                        .addVolumeMounts(VolumeMount.newBuilder()
                                .setName("site")
                                .setMountPath("/site")))
                .build();

        assertEquals("INVALID_ARGUMENT", assertThrows(GcpException.class,
                () -> CloudRunRuntimeService.validateSupported(nonGcsVolume)).getGcpStatus());
        assertEquals("INVALID_ARGUMENT", assertThrows(GcpException.class,
                () -> CloudRunRuntimeService.validateSupported(unknownMount)).getGcpStatus());
        assertEquals("INVALID_ARGUMENT", assertThrows(GcpException.class,
                () -> CloudRunRuntimeService.validateSupported(mountOptions)).getGcpStatus());
    }

    @Test
    void startUsesRevisionUidInContainerNameAndDoesNotRemoveStaleNameSynchronously() {
        when(config.services().cloudrun().execution().startupTimeout()).thenReturn(Duration.ofMillis(1));
        when(lifecycleManager.createAndStart(argThat(spec -> spec.name().endsWith("-revision-uid"))))
                .thenReturn(new ContainerLifecycleManager.ContainerInfo("new-container-id",
                        Map.of(8080, new ContainerLifecycleManager.EndpointInfo("127.0.0.1", 1))));
        Service service = Service.newBuilder()
                .setName("projects/p1/locations/us-central1/services/svc")
                .build();
        Revision revision = Revision.newBuilder()
                .setName(service.getName() + "/revisions/svc-00001")
                .setUid("revision-uid")
                .addContainers(Container.newBuilder().setImage("gcr.io/p1/svc:latest"))
                .build();

        assertThrows(GcpException.class, () -> runtimeService.start("p1", "us-central1", service, revision));

        verify(lifecycleManager, never()).removeIfExists(anyString());
        verify(lifecycleManager).forceRemove("new-container-id", null);
    }

    @Test
    void getReadyDropsStaleRuntimeRecordWhenContainerIsGone() {
        InMemoryStorage<String, CloudRunRuntimeInstance> store = new InMemoryStorage<>();
        String revision = "projects/p1/locations/us-central1/services/svc/revisions/svc-00001";
        store.put(revision, instance(revision, 12345));
        CloudRunRuntimeService service = new CloudRunRuntimeService(store, mock(ContainerBuilder.class),
                lifecycleManager, config);
        when(lifecycleManager.isContainerRunning("container-id")).thenReturn(false);

        assertTrue(service.getReady(revision).isEmpty());
        assertTrue(store.get(revision).isEmpty());
    }

    @Test
    void stopInstancesOnlyDeletesMatchingRuntimeSnapshot() {
        InMemoryStorage<String, CloudRunRuntimeInstance> store = new InMemoryStorage<>();
        String revision = "projects/p1/locations/us-central1/services/svc/revisions/svc-00001";
        CloudRunRuntimeInstance oldInstance = instance(revision, 12345, "old-container-id", 1);
        CloudRunRuntimeInstance replacement = instance(revision, 23456, "new-container-id", 2);
        store.put(revision, oldInstance);
        CloudRunRuntimeService service = new CloudRunRuntimeService(store, mock(ContainerBuilder.class),
                lifecycleManager, config);
        List<CloudRunRuntimeInstance> snapshot = service.serviceInstances("projects/p1/locations/us-central1/services/svc");
        store.put(revision, replacement);

        service.stopInstances(snapshot);

        verify(lifecycleManager).forceRemove("old-container-id", null);
        assertEquals("new-container-id", store.get(revision).orElseThrow().containerId());
    }

    @Test
    void stopInstancesDeletesMatchingRuntimeSnapshotWhenDockerCleanupFails() {
        InMemoryStorage<String, CloudRunRuntimeInstance> store = new InMemoryStorage<>();
        String revision = "projects/p1/locations/us-central1/services/svc/revisions/svc-00001";
        CloudRunRuntimeInstance instance = instance(revision, 12345, "container-id", 1);
        store.put(revision, instance);
        CloudRunRuntimeService service = new CloudRunRuntimeService(store, mock(ContainerBuilder.class),
                lifecycleManager, config);
        doThrow(new RuntimeException("docker cleanup failed"))
                .when(lifecycleManager).forceRemove("container-id", null);

        service.stopInstances(List.of(instance));

        assertTrue(store.get(revision).isEmpty());
    }

    @Test
    void getReadyRefreshesEndpointFromDockerBeforeReturningRuntime() {
        InMemoryStorage<String, CloudRunRuntimeInstance> store = new InMemoryStorage<>();
        String revision = "projects/p1/locations/us-central1/services/svc/revisions/svc-00001";
        store.put(revision, instance(revision, 12345));
        CloudRunRuntimeService service = new CloudRunRuntimeService(store, mock(ContainerBuilder.class),
                lifecycleManager, config);
        when(lifecycleManager.isContainerRunning("container-id")).thenReturn(true);
        when(lifecycleManager.resolveEndpoint("container-id", 8080, null))
                .thenReturn(new ContainerLifecycleManager.EndpointInfo("localhost", 23456));

        CloudRunRuntimeInstance ready = service.getReady(revision).orElseThrow();

        assertEquals("localhost", ready.endpointHost());
        assertEquals(23456, ready.endpointPort());
        assertEquals(23456, store.get(revision).orElseThrow().endpointPort());
    }

    @Test
    void getReadyRefreshesEndpointUsingStoredDockerNetwork() {
        InMemoryStorage<String, CloudRunRuntimeInstance> store = new InMemoryStorage<>();
        String revision = "projects/p1/locations/us-central1/services/svc/revisions/svc-00001";
        store.put(revision, new CloudRunRuntimeInstance("p1", "us-central1",
                "projects/p1/locations/us-central1/services/svc", revision,
                "gcr.io/p1/svc:latest", "container-id", 8080, "compat-net", "172.18.0.4", 80,
                "http://floci-gcp:4588/run/v2/projects/p1/locations/us-central1/services/svc",
                "READY", 1, 1, null, 300_000));
        CloudRunRuntimeService service = new CloudRunRuntimeService(store, mock(ContainerBuilder.class),
                lifecycleManager, config);
        when(lifecycleManager.isContainerRunning("container-id")).thenReturn(true);
        when(lifecycleManager.resolveEndpoint("container-id", 8080, "compat-net"))
                .thenReturn(new ContainerLifecycleManager.EndpointInfo("172.18.0.4", 80));

        CloudRunRuntimeInstance ready = service.getReady(revision).orElseThrow();

        assertEquals("172.18.0.4", ready.endpointHost());
        verify(lifecycleManager).resolveEndpoint("container-id", 8080, "compat-net");
    }

    private static CloudRunRuntimeInstance instance(String revision, int endpointPort) {
        return instance(revision, endpointPort, "container-id", 1);
    }

    private static CloudRunRuntimeInstance instance(String revision, int endpointPort,
                                                   String containerId, long createTimeMillis) {
        return instance(revision, endpointPort, containerId, createTimeMillis, List.of());
    }

    private static CloudRunRuntimeInstance instance(String revision, int endpointPort,
                                                   String containerId, long createTimeMillis,
                                                   List<CloudRunRuntimeVolumeMount> mounts) {
        return new CloudRunRuntimeInstance("p1", "us-central1",
                "projects/p1/locations/us-central1/services/svc", revision,
                "gcr.io/p1/svc:latest", containerId, 8080, null, "127.0.0.1", endpointPort,
                "http://localhost:4588/run/v2/projects/p1/locations/us-central1/services/svc",
                "READY", createTimeMillis, createTimeMillis, null, 300_000, mounts);
    }

    @Test
    void startupSweepRemovesOnlyOwnedServiceContainersWithoutARuntimeRecord() {
        InMemoryStorage<String, CloudRunRuntimeInstance> store = new InMemoryStorage<>();
        String recordedRevision = "projects/p1/locations/us-central1/services/svc/revisions/svc-00002";
        store.put(recordedRevision, instance(recordedRevision, 8080, "recorded", 1));
        CloudRunRuntimeService service = new CloudRunRuntimeService(store, containerBuilder(), lifecycleManager,
                config);
        String revisions = "projects/p1/locations/us-central1/services/svc/revisions/";
        String owner = ContainerStorageHelper.ownerIdentity(config);
        List<com.github.dockerjava.api.model.Container> containers = List.of(
                dockerContainer("orphan", revisions + "svc-00001", owner),
                dockerContainer("recorded", recordedRevision, owner),
                dockerContainer("foreign", revisions + "svc-00003", "other-floci/4588"),
                dockerContainer("pool", "projects/p1/locations/us-central1/workerPools/pool/revisions/pool-1", owner));
        when(lifecycleManager.listContainersByLabels(anyString(), anyMap())).thenReturn(containers);

        assertEquals(1, service.removeLeftoverServiceContainers());

        verify(lifecycleManager).forceRemove("orphan", null);
        verify(lifecycleManager, never()).forceRemove(eq("recorded"), any());
        verify(lifecycleManager, never()).forceRemove(eq("foreign"), any());
        verify(lifecycleManager, never()).forceRemove(eq("pool"), any());
    }

    @Test
    void shutdownRemovesServiceContainersWhenTheRecordsDoNotOutliveTheProcess() {
        InMemoryStorage<String, CloudRunRuntimeInstance> store = new InMemoryStorage<>();
        String revision = "projects/p1/locations/us-central1/services/svc/revisions/svc-00001";
        store.put(revision, instance(revision, 8080, "service-container", 1));
        CloudRunRuntimeService service = new CloudRunRuntimeService(store, containerBuilder(), lifecycleManager,
                config);
        when(config.storage().mode()).thenReturn("memory");

        service.stopManagedContainers();

        verify(lifecycleManager).forceRemove("service-container", null);
        assertTrue(store.get(revision).isEmpty());
    }

    @Test
    void shutdownKeepsServiceContainersForTheNextProcessWithPersistentStorage() {
        InMemoryStorage<String, CloudRunRuntimeInstance> store = new InMemoryStorage<>();
        String revision = "projects/p1/locations/us-central1/services/svc/revisions/svc-00001";
        store.put(revision, instance(revision, 8080, "service-container", 1));
        CloudRunRuntimeService service = new CloudRunRuntimeService(store, containerBuilder(), lifecycleManager,
                config);
        when(config.storage().mode()).thenReturn("persistent");

        service.stopManagedContainers();

        verify(lifecycleManager, never()).forceRemove(anyString(), any());
        assertTrue(store.get(revision).isPresent());
    }

    @Test
    void teardownWaitsForAServiceContainerStillStartingAndRemovesIt() throws Exception {
        when(config.storage().mode()).thenReturn("memory");
        when(config.services().cloudrun().execution().startupTimeout()).thenReturn(Duration.ofSeconds(30));
        CountDownLatch creating = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ContainerLifecycleManager.ContainerInfo created = new ContainerLifecycleManager.ContainerInfo(
                "starting-container", Map.of(8080, new ContainerLifecycleManager.EndpointInfo("127.0.0.1", 1)));
        when(lifecycleManager.createAndStart(any())).thenAnswer(invocation -> {
            creating.countDown();
            release.await(10, TimeUnit.SECONDS);
            return created;
        });
        Thread starter = new Thread(() -> {
            try {
                runtimeService.start("p1", "us-central1", service(), revision());
            } catch (RuntimeException expected) {
                // The readiness wait ends when the test interrupts it.
            }
        });
        starter.start();
        assertTrue(creating.await(5, TimeUnit.SECONDS));

        Thread teardown = new Thread(runtimeService::stopManagedContainers);
        teardown.start();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (teardown.isAlive() && teardown.getState() != Thread.State.TIMED_WAITING
                && System.nanoTime() < deadline) {
            Thread.onSpinWait();
        }
        release.countDown();
        teardown.join(15_000);

        // Removed exactly once: the start sees teardown began and removes its own container before recording it.
        // The start removes it on its own thread, so wait for it rather than for teardown alone.
        verify(lifecycleManager, timeout(5_000)).forceRemove("starting-container", null);
        starter.interrupt();
        starter.join(15_000);
    }

    @Test
    void aStartThatOutlastsTeardownsWaitRemovesItsOwnContainer() throws Exception {
        when(config.storage().mode()).thenReturn("memory");
        when(config.docker().apiTimeout()).thenReturn(Duration.ofMillis(1));
        CountDownLatch creating = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        when(lifecycleManager.createAndStart(any())).thenAnswer(invocation -> {
            creating.countDown();
            release.await(10, TimeUnit.SECONDS);
            return new ContainerLifecycleManager.ContainerInfo("late-container",
                    Map.of(8080, new ContainerLifecycleManager.EndpointInfo("127.0.0.1", 1)));
        });
        Thread starter = new Thread(() -> {
            try {
                runtimeService.start("p1", "us-central1", service(), revision());
            } catch (RuntimeException expected) {
                // The start fails once it sees teardown began.
            }
        });
        starter.start();
        assertTrue(creating.await(5, TimeUnit.SECONDS));

        runtimeService.stopManagedContainers();
        verify(lifecycleManager, never()).forceRemove(any(), any());
        release.countDown();
        starter.join(15_000);

        verify(lifecycleManager).forceRemove("late-container", null);
    }

    @Test
    void noServiceContainerStartsOnceTeardownBegan() {
        when(config.storage().mode()).thenReturn("memory");
        runtimeService.stopManagedContainers();

        GcpException e = assertThrows(GcpException.class,
                () -> runtimeService.start("p1", "us-central1", service(), revision()));

        assertTrue(e.getMessage().contains("shutting down"), e.getMessage());
        verify(lifecycleManager, never()).createAndStart(any());
    }

    private static Service service() {
        return Service.newBuilder().setName("projects/p1/locations/us-central1/services/svc").build();
    }

    private static Revision revision() {
        return Revision.newBuilder()
                .setName("projects/p1/locations/us-central1/services/svc/revisions/svc-00001")
                .setUid("revision-uid")
                .addContainers(Container.newBuilder().setImage("gcr.io/p1/svc:latest"))
                .build();
    }

    private static com.github.dockerjava.api.model.Container dockerContainer(String id, String resourceName,
                                                                            String owner) {
        com.github.dockerjava.api.model.Container container = mock(com.github.dockerjava.api.model.Container.class);
        when(container.getId()).thenReturn(id);
        when(container.getLabels()).thenReturn(Map.of(
                "floci_emulator", "floci-gcp",
                ContainerStorageHelper.SERVICE_LABEL, "cloudrun",
                "io.floci.cloudrun.resource-name", resourceName,
                ContainerStorageHelper.OWNER_LABEL, owner));
        return container;
    }

    private ContainerBuilder containerBuilder() {
        DockerHostResolver dockerHostResolver = mock(DockerHostResolver.class);
        when(dockerHostResolver.isLinuxHost()).thenReturn(false);
        EmbeddedDnsServer embeddedDnsServer = mock(EmbeddedDnsServer.class);
        return new ContainerBuilder(config, dockerHostResolver, embeddedDnsServer);
    }

    private static CloudRunRuntimeVolumeMount writableMount(String bucket, String objectPrefix, String volume) {
        return new CloudRunRuntimeVolumeMount(bucket, objectPrefix, volume, null, null, "/out", false);
    }

    private static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    private static String text(GcsService gcsService, String bucket, String object) {
        return new String(gcsService.getObjectData(bucket, object), StandardCharsets.UTF_8);
    }

    private static List<String> objectNames(GcsService gcsService, String bucket) {
        return gcsService.listObjects(bucket).stream().map(GcsObjectMeta::getName).sorted().toList();
    }

    private static GcsObjectMeta object(String name) {
        GcsObjectMeta object = new GcsObjectMeta();
        object.setName(name);
        return object;
    }
}
