package io.floci.gcp.services.gke;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.async.ResultCallback;
import com.github.dockerjava.api.command.CopyArchiveToContainerCmd;
import com.github.dockerjava.api.command.ExecCreateCmd;
import com.github.dockerjava.api.command.ExecCreateCmdResponse;
import com.github.dockerjava.api.command.ExecStartCmd;
import com.github.dockerjava.api.model.Frame;
import com.github.dockerjava.api.model.StreamType;
import com.sun.net.httpserver.HttpServer;
import io.floci.core.docker.ContainerDetector;
import io.floci.core.docker.DockerHostResolver;
import io.floci.gcp.config.EmulatorConfig;
import io.floci.gcp.core.common.docker.ContainerBuilder;
import io.floci.gcp.core.common.docker.ContainerLifecycleManager;
import io.floci.gcp.core.common.docker.PortAllocator;
import io.floci.gcp.services.gke.model.StoredCluster;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A real cluster gets GKE's BackendConfig, FrontendConfig and ServiceAttachment CRDs: the bundled
 * manifest defines them as ingress-gce registers them on GKE, it lands in k3s's auto-deploy
 * manifests dir before k3s starts, and the cluster is ready only once k3s has established them.
 */
class GkeClusterManagerCrdsTest {

    private ContainerLifecycleManager lifecycleManager;
    private DockerClient docker;
    private CopyArchiveToContainerCmd copyCmd;
    private CopyArchiveToContainerCmd tarCopyCmd;
    private EmulatorConfig config;
    private int port;

    @BeforeEach
    void setUp() throws Exception {
        try (ServerSocket socket = new ServerSocket(0)) {
            port = socket.getLocalPort();
        }
        lifecycleManager = mock(ContainerLifecycleManager.class);
        docker = mock(DockerClient.class);
        copyCmd = mock(CopyArchiveToContainerCmd.class);
        tarCopyCmd = mock(CopyArchiveToContainerCmd.class);
        when(lifecycleManager.getDockerClient()).thenReturn(docker);
        when(docker.copyArchiveToContainerCmd(anyString())).thenReturn(copyCmd);
        when(copyCmd.withRemotePath(anyString())).thenReturn(copyCmd);
        when(copyCmd.withHostResource(anyString())).thenReturn(copyCmd);
        when(copyCmd.withTarInputStream(any())).thenReturn(tarCopyCmd);
        when(lifecycleManager.create(any())).thenReturn("container-1");
        config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().gke().defaultImage()).thenReturn("rancher/k3s:test");
        when(config.services().gke().apiServerBasePort()).thenReturn(port);
        when(config.services().gke().apiServerMaxPort()).thenReturn(port);
        when(config.docker().resourceNamespace()).thenReturn(Optional.empty());
    }

    @Test
    void bundledManifestDefinesTheGkeCrdsAsIngressGceRegistersThem() {
        List<Map<String, Object>> crds = bundledCrds();

        assertEquals(3, crds.size());
        assertCrd(crds.get(0), "backendconfigs.cloud.google.com", "cloud.google.com", "BackendConfig",
                List.of("bc"), List.of("v1", "v1beta1"), null);
        assertCrd(crds.get(1), "frontendconfigs.networking.gke.io", "networking.gke.io", "FrontendConfig",
                null, List.of("v1beta1"), null);
        assertCrd(crds.get(2), "serviceattachments.networking.gke.io", "networking.gke.io", "ServiceAttachment",
                null, List.of("v1", "v1beta1"), "v1beta1");
    }

    @Test
    void startClusterWritesTheCrdManifestIntoTheK3sManifestsDirBeforeK3sStarts() throws Exception {
        ArgumentCaptor<InputStream> tar = ArgumentCaptor.forClass(InputStream.class);

        manager().startCluster(cluster());

        InOrder order = inOrder(lifecycleManager, copyCmd, tarCopyCmd);
        order.verify(lifecycleManager).create(any());
        order.verify(copyCmd).withRemotePath(GkeClusterManager.K3S_DATA_DIR);
        order.verify(copyCmd).withTarInputStream(tar.capture());
        order.verify(tarCopyCmd).exec();
        order.verify(lifecycleManager).startCreated(anyString(), any());

        try (TarArchiveInputStream entries = new TarArchiveInputStream(tar.getValue())) {
            TarArchiveEntry entry = entries.getNextEntry();
            assertEquals("server/manifests/floci-gke-crds.yaml", entry.getName());
            assertEquals(0644, entry.getMode());
            assertArrayEquals(GkeClusterManager.gkeCrdsManifest(), entries.readAllBytes());
            assertNull(entries.getNextEntry());
        }
    }

    @Test
    void failedCrdCopyFailsTheStartAndRemovesTheContainer() {
        when(tarCopyCmd.exec()).thenThrow(new IllegalStateException("daemon refused the archive"));
        StoredCluster cluster = cluster();

        RuntimeException failure = assertThrows(RuntimeException.class, () -> manager().startCluster(cluster));

        assertTrue(failure.getMessage().contains("daemon refused the archive"), failure.getMessage());
        verify(lifecycleManager, never()).startCreated(anyString(), any());
        verify(lifecycleManager).stopAndRemove("container-1", null);
        assertNull(cluster.getContainerId());
        assertEquals(0, cluster.getHostPort());
    }

    @Test
    void readinessWaitsForTheCrdsTheManifestDefines() {
        List<String> bundled = new ArrayList<>();
        for (Map<String, Object> crd : bundledCrds()) {
            bundled.add((String) ((Map<?, ?>) crd.get("metadata")).get("name"));
        }

        assertEquals(bundled, GkeClusterManager.GKE_CRD_NAMES);
        assertArrayEquals(new String[]{"kubectl", "wait", "--for=condition=established", "--timeout=0s",
                        "crd/backendconfigs.cloud.google.com", "crd/frontendconfigs.networking.gke.io",
                        "crd/serviceattachments.networking.gke.io"},
                GkeClusterManager.waitForGkeCrdsCommand());
    }

    @Test
    void crdsCountAsEstablishedOnlyWhenKubectlReportsEveryOne() {
        String backend = "customresourcedefinition.apiextensions.k8s.io/backendconfigs.cloud.google.com condition met\n";
        String frontend = "customresourcedefinition.apiextensions.k8s.io/frontendconfigs.networking.gke.io condition met\n";
        String attachment = "customresourcedefinition.apiextensions.k8s.io/serviceattachments.networking.gke.io"
                + " condition met\n";

        assertTrue(GkeClusterManager.allGkeCrdsEstablished(backend + frontend + attachment));
        assertFalse(GkeClusterManager.allGkeCrdsEstablished(backend + frontend
                + "Error from server (NotFound): customresourcedefinitions.apiextensions.k8s.io"
                + " \"serviceattachments.networking.gke.io\" not found\n"));
        assertFalse(GkeClusterManager.allGkeCrdsEstablished(backend + frontend
                + "error: timed out waiting for the condition on"
                + " customresourcedefinitions/serviceattachments.networking.gke.io\n"));
        assertFalse(GkeClusterManager.allGkeCrdsEstablished(""));
    }

    @Test
    void clusterIsReadyOnlyOnceTheApiServerIsLiveAndEveryCrdIsEstablished() throws Exception {
        String backend = "customresourcedefinition.apiextensions.k8s.io/backendconfigs.cloud.google.com condition met\n";
        String frontend = "customresourcedefinition.apiextensions.k8s.io/frontendconfigs.networking.gke.io condition met\n";
        String attachment = "customresourcedefinition.apiextensions.k8s.io/serviceattachments.networking.gke.io"
                + " condition met\n";
        int[] livez = {200};
        HttpServer apiServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        apiServer.createContext("/livez", exchange -> {
            exchange.sendResponseHeaders(livez[0], -1);
            exchange.close();
        });
        apiServer.start();
        try {
            StoredCluster cluster = cluster();
            cluster.setContainerId("container-1");
            cluster.setEndpoint("http://127.0.0.1:" + apiServer.getAddress().getPort());
            GkeClusterManager manager = manager();

            execOutput(backend + frontend);
            assertFalse(manager.isReady(cluster), "a CRD is not established yet");

            execOutput(backend + frontend + attachment);
            assertTrue(manager.isReady(cluster));

            livez[0] = 500;
            assertFalse(manager.isReady(cluster), "the API server is not live");
        } finally {
            apiServer.stop(0);
        }
    }

    /** Makes every exec in container-1 print {@code output} and complete. */
    @SuppressWarnings("unchecked")
    private void execOutput(String output) {
        ExecCreateCmd create = mock(ExecCreateCmd.class);
        when(docker.execCreateCmd("container-1")).thenReturn(create);
        when(create.withCmd(any(String[].class))).thenReturn(create);
        when(create.withAttachStdout(true)).thenReturn(create);
        when(create.withAttachStderr(true)).thenReturn(create);
        ExecCreateCmdResponse response = mock(ExecCreateCmdResponse.class);
        when(response.getId()).thenReturn("exec-1");
        when(create.exec()).thenReturn(response);
        ExecStartCmd start = mock(ExecStartCmd.class);
        when(docker.execStartCmd("exec-1")).thenReturn(start);
        doAnswer(invocation -> {
            ResultCallback.Adapter<Frame> callback = invocation.getArgument(0);
            callback.onNext(new Frame(StreamType.STDOUT, output.getBytes(StandardCharsets.UTF_8)));
            callback.onComplete();
            return callback;
        }).when(start).exec(any());
    }

    @SuppressWarnings("unchecked")
    private static void assertCrd(Map<String, Object> crd, String name, String group, String kind,
                                  List<String> shortNames, List<String> versions, String deprecated) {
        assertEquals("apiextensions.k8s.io/v1", crd.get("apiVersion"));
        assertEquals("CustomResourceDefinition", crd.get("kind"));
        assertEquals(name, ((Map<String, Object>) crd.get("metadata")).get("name"));
        Map<String, Object> spec = (Map<String, Object>) crd.get("spec");
        assertEquals(group, spec.get("group"));
        assertEquals("Namespaced", spec.get("scope"));
        Map<String, Object> names = (Map<String, Object>) spec.get("names");
        assertEquals(kind, names.get("kind"));
        assertEquals(kind + "List", names.get("listKind"));
        assertEquals(shortNames, names.get("shortNames"));

        List<String> served = new ArrayList<>();
        for (Map<String, Object> version : (List<Map<String, Object>>) spec.get("versions")) {
            String versionName = (String) version.get("name");
            served.add(versionName);
            assertEquals(true, version.get("served"), versionName);
            // The first version ingress-gce lists is its storage version.
            assertEquals(versionName.equals(versions.get(0)), version.get("storage"), versionName);
            assertEquals(versionName.equals(deprecated), Boolean.TRUE.equals(version.get("deprecated")),
                    versionName);
            Map<String, Object> schema = (Map<String, Object>)
                    ((Map<String, Object>) version.get("schema")).get("openAPIV3Schema");
            assertNotNull(schema, versionName);
            assertTrue(((Map<String, Object>) schema.get("properties")).containsKey("spec"), versionName);
        }
        assertEquals(versions, served);
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> bundledCrds() {
        List<Map<String, Object>> crds = new ArrayList<>();
        Yaml yaml = new Yaml(new SafeConstructor(new LoaderOptions()));
        for (Object document : yaml.loadAll(new String(GkeClusterManager.gkeCrdsManifest(), StandardCharsets.UTF_8))) {
            if (document != null) {
                crds.add((Map<String, Object>) document);
            }
        }
        return crds;
    }

    private GkeClusterManager manager() {
        return new GkeClusterManager(mock(ContainerBuilder.class, RETURNS_DEEP_STUBS), lifecycleManager,
                mock(ContainerDetector.class), new PortAllocator(), mock(DockerHostResolver.class), config);
    }

    private static StoredCluster cluster() {
        StoredCluster cluster = new StoredCluster();
        cluster.setName("c1");
        cluster.setProject("p1");
        return cluster;
    }
}
