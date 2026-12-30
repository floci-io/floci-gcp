package io.floci.gcp.services.gke;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.CopyArchiveToContainerCmd;
import com.github.dockerjava.api.command.InspectContainerCmd;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.model.Container;
import com.github.dockerjava.api.model.ContainerNetwork;
import io.floci.core.docker.ContainerDetector;
import io.floci.core.docker.DockerHostResolver;
import io.floci.gcp.config.EmulatorConfig;
import io.floci.gcp.core.common.GcpException;
import io.floci.gcp.core.common.docker.ContainerBuilder;
import io.floci.gcp.core.common.docker.ContainerLifecycleManager;
import io.floci.gcp.core.common.docker.ContainerLifecycleManager.ExecResult;
import io.floci.gcp.core.common.docker.PortAllocator;
import io.floci.gcp.services.gke.model.StoredCluster;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

import java.io.InputStream;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockingDetails;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * What the metadata server needs from a k3s node: the redirect of the metadata address, its name in the cluster's
 * DNS, and the pod behind a connection. The conntrack lines were captured from {@code rancher/k3s:v1.37.2-k3s1}.
 */
class GkeClusterManagerMetadataTest {

    private static final String NODE = "172.17.0.10";
    private static final String FLOCI = "172.17.0.9";
    private static final String POD = "10.42.0.5";
    private static final String TRACKED = "tcp      6 86398 ESTABLISHED src=" + POD + " dst=169.254.169.254 sport=50372 "
            + "dport=80 src=172.17.0.9 dst=172.17.0.10 sport=4588 dport=6327 [ASSURED] mark=0 use=1\n";
    private static final String ONE_POD = """
            {"items": [{"metadata": {"namespace": "backup", "name": "velero-0"},
              "spec": {"serviceAccountName": "velero", "nodeName": "node-1"}}]}
            """;
    private static final String ACCOUNT = """
            {"metadata": {"name": "velero", "namespace": "backup", "uid": "0f6f4c4b",
              "annotations": {"iam.gke.io/gcp-service-account": "velero@p1.iam.gserviceaccount.com"}}}
            """;

    private ContainerLifecycleManager lifecycleManager;
    private DockerHostResolver hostResolver;
    private CopyArchiveToContainerCmd copyCmd;
    private InspectContainerCmd inspect;
    private EmulatorConfig config;

    @BeforeEach
    void setUp() throws Exception {
        int port;
        try (ServerSocket socket = new ServerSocket(0)) {
            port = socket.getLocalPort();
        }
        lifecycleManager = mock(ContainerLifecycleManager.class);
        DockerClient docker = mock(DockerClient.class, RETURNS_DEEP_STUBS);
        copyCmd = mock(CopyArchiveToContainerCmd.class);
        when(lifecycleManager.getDockerClient()).thenReturn(docker);
        when(lifecycleManager.create(any())).thenReturn("container-1");
        when(lifecycleManager.exec(anyString(), anyList(), anyList())).thenReturn(new ExecResult(0, "", ""));
        when(docker.copyArchiveToContainerCmd(anyString())).thenReturn(copyCmd);
        when(copyCmd.withRemotePath(anyString())).thenReturn(copyCmd);
        when(copyCmd.withHostResource(anyString())).thenReturn(copyCmd);
        when(copyCmd.withTarInputStream(any())).thenReturn(copyCmd);
        InspectContainerResponse container = mock(InspectContainerResponse.class, RETURNS_DEEP_STUBS);
        inspect = mock(InspectContainerCmd.class);
        when(docker.inspectContainerCmd("container-1")).thenReturn(inspect);
        when(inspect.exec()).thenReturn(container);
        when(container.getNetworkSettings().getNetworks())
                .thenReturn(Map.of("bridge", new ContainerNetwork().withIpv4Address(NODE)));
        hostResolver = mock(DockerHostResolver.class);
        when(hostResolver.resolve()).thenReturn(FLOCI);
        config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.port()).thenReturn(4588);
        when(config.services().compute().enabled()).thenReturn(true);
        when(config.services().compute().metadataServer().enabled()).thenReturn(true);
        when(config.services().gke().defaultImage()).thenReturn("rancher/k3s:test");
        when(config.services().gke().apiServerBasePort()).thenReturn(port);
        when(config.services().gke().apiServerMaxPort()).thenReturn(port);
        when(config.docker().resourceNamespace()).thenReturn(Optional.empty());
    }

    @Test
    void theMetadataNameIsAddedToTheClusterDnsOfAWorkloadIdentityCluster() throws Exception {
        assertEquals(List.of(GkeClusterManager.GKE_CRDS_MANIFEST, GkeClusterManager.METADATA_DNS_MANIFEST),
                manifestsCopiedBy(cluster("p1.svc.id.goog")));

        Map<String, Object> configMap = new Yaml(new SafeConstructor(new LoaderOptions())).load(new String(
                GkeClusterManager.bundledManifest(GkeClusterManager.METADATA_DNS_RESOURCE), StandardCharsets.UTF_8));
        assertEquals(Map.of("name", "coredns-custom", "namespace", "kube-system"), configMap.get("metadata"));
        assertTrue(configMap.get("data").toString().contains("169.254.169.254 metadata.google.internal"));
    }

    @Test
    void aClusterWithoutAWorkloadPoolIsLeftAlone() throws Exception {
        assertEquals(List.of(GkeClusterManager.GKE_CRDS_MANIFEST), manifestsCopiedBy(cluster(null)));

        manager().finalizeCluster(running(null));
        verify(lifecycleManager, never()).exec(anyString(), anyList(), anyList());
    }

    @Test
    void theClusterIsLeftAloneWhenTheMetadataServerIsDisabled() {
        when(config.services().compute().metadataServer().enabled()).thenReturn(false);

        manager().finalizeCluster(running("p1.svc.id.goog"));

        verify(lifecycleManager, never()).exec(anyString(), anyList(), anyList());
    }

    @Test
    void aReadyClusterSendsMetadataRequestsToFloci() {
        manager().finalizeCluster(running("p1.svc.id.goog"));

        verify(lifecycleManager).exec("container-1", List.of(), List.of("sh", "-c",
                GkeClusterManager.METADATA_REDIRECT_SCRIPT, "redirect-metadata", FLOCI, "4588"));
    }

    @Test
    void aFailedRedirectDoesNotFailTheCluster() {
        when(lifecycleManager.exec(anyString(), anyList(), anyList())).thenReturn(new ExecResult(1, "", "no iptables"));

        manager().finalizeCluster(running("p1.svc.id.goog"));

        verify(lifecycleManager).exec(anyString(), anyList(), anyList());
    }

    @Test
    void thePodIsTheOneThatOpenedTheConnectionTheNodeMasquerades() {
        onExec("conntrack", TRACKED);
        onExec("pods", ONE_POD);

        assertEquals(new GkePod("node-1", "backup", "velero"), podBehind(NODE).orElseThrow());

        verify(inspect, times(1)).exec();
        verify(lifecycleManager).exec("container-1", List.of(), List.of("conntrack", "-L", "-p", "tcp",
                "--reply-src", FLOCI, "--reply-port-src", "4588", "--reply-dst", NODE, "--reply-port-dst", "6327"));
        verify(lifecycleManager).exec("container-1", List.of(), List.of("kubectl", "get", "pods", "--all-namespaces",
                "--field-selector", "status.podIP=" + POD + ",status.phase!=Succeeded,status.phase!=Failed",
                "--output", "json"));
    }

    @Test
    void theServiceAccountOfThePodIsReadFromTheCluster() {
        onExec("serviceaccount", ACCOUNT);
        assertEquals(new GkeServiceAccount("0f6f4c4b",
                Map.of("iam.gke.io/gcp-service-account", "velero@p1.iam.gserviceaccount.com")), serviceAccount());
        verify(lifecycleManager).exec("container-1", List.of(), List.of("kubectl", "get", "serviceaccount", "velero",
                "--namespace", "backup", "--output", "json"));

        onExec("serviceaccount", "{\"metadata\": {\"name\": \"velero\", \"uid\": \"u1\"}}");
        assertEquals(new GkeServiceAccount("u1", Map.of()), serviceAccount());
    }

    private GkeServiceAccount serviceAccount() {
        return manager().serviceAccountOf(running("p1.svc.id.goog"), new GkePod("node-1", "backup", "velero"));
    }

    @Test
    void theHostNameIsMappedOnceForTheRedirectAlsoWithoutTheWebhook() {
        assertEquals(1, hostMappings("p1.svc.id.goog", false));
        assertEquals(1, hostMappings("p1.svc.id.goog", true));
        assertEquals(1, hostMappings(null, true));
        assertEquals(0, hostMappings(null, false));
    }

    private long hostMappings(String workloadPool, boolean webhook) {
        ContainerBuilder.Builder spec = mock(ContainerBuilder.Builder.class, RETURNS_SELF);
        ContainerBuilder builder = mock(ContainerBuilder.class);
        when(builder.newContainer(anyString())).thenReturn(spec);
        PortAllocator ports = mock(PortAllocator.class);
        GkeClusterManager manager = new GkeClusterManager(builder, lifecycleManager, mock(ContainerDetector.class),
                ports, hostResolver, config) {
            @Override
            String writeWebhookKubeconfig(String clusterName) {
                return webhook ? super.writeWebhookKubeconfig(clusterName) : null;
            }
        };
        manager.startCluster(cluster(workloadPool));
        return mockingDetails(spec).getInvocations().stream()
                .filter(call -> call.getMethod().getName().equals("withHostDockerInternalOnLinux")).count();
    }

    @Test
    void anAddressOutsideTheClusterIsNoPod() {
        assertTrue(podBehind("172.17.0.99").isEmpty());

        verify(inspect, times(1)).exec();
        verify(lifecycleManager, never()).exec(anyString(), anyList(), anyList());
    }

    @Test
    void aPodOnAnAgentNodeIsLookedUpInThatNodesConnectionTable() {
        Container agent = mock(Container.class, RETURNS_DEEP_STUBS);
        when(agent.getId()).thenReturn("agent-1");
        when(agent.getNetworkSettings().getNetworks())
                .thenReturn(Map.of("bridge", new ContainerNetwork().withIpv4Address("172.17.0.11")));
        when(lifecycleManager.listContainersByLabels(anyString(), anyMap())).thenReturn(List.of(agent));
        when(lifecycleManager.exec(eq("agent-1"), anyList(), anyList()))
                .thenReturn(new ExecResult(0, TRACKED.replace(NODE, "172.17.0.11"), ""));
        onExec("pods", ONE_POD);

        assertEquals(new GkePod("node-1", "backup", "velero"), podBehind("172.17.0.11").orElseThrow());
    }

    @Test
    void anUntrackedConnectionIsNoPod() {
        assertTrue(podBehind(NODE).isEmpty());
    }

    @Test
    void aPodOnTheHostNetworkIsNotIdentified() {
        onExec("conntrack", TRACKED.replace(POD, NODE));

        assertTrue(podBehind(NODE).isEmpty());
        verify(lifecycleManager, never()).exec(anyString(), anyList(), argThat(command -> command.contains("pods")));
    }

    @Test
    void anAddressNoSinglePodHoldsIsAnErrorTheClientRetries() {
        onExec("conntrack", TRACKED);
        onExec("pods", "{\"items\": []}");
        assertEquals(500, assertThrows(GcpException.class, () -> podBehind(NODE)).getHttpStatus());

        onExec("pods", "{\"items\": [{\"metadata\": {}}, {\"metadata\": {}}]}");
        assertEquals(500, assertThrows(GcpException.class, () -> podBehind(NODE)).getHttpStatus());
    }

    @Test
    void anUnavailableControlPlaneIsAnErrorTheClientRetries() {
        onExec("conntrack", TRACKED);
        when(lifecycleManager.exec(anyString(), anyList(), argThat(command -> command != null && command.contains("pods"))))
                .thenReturn(new ExecResult(1, "", "connection refused"));

        GcpException error = assertThrows(GcpException.class, () -> podBehind(NODE));

        assertEquals(500, error.getHttpStatus());
        assertTrue(error.getMessage().contains("connection refused"), error.getMessage());
    }

    @Test
    void workloadPoolReadsTheStoredConfig() {
        assertEquals("p1.svc.id.goog", cluster("p1.svc.id.goog").workloadPool());
        StoredCluster cluster = cluster(null);
        assertEquals(null, cluster.workloadPool());
        cluster.setExtraConfig(Map.of("workloadIdentityConfig", Map.of()));
        assertEquals(null, cluster.workloadPool());
        cluster.setExtraConfig(Map.of("workloadIdentityConfig", Map.of("workloadPool", "")));
        assertEquals(null, cluster.workloadPool());
        assertFalse(new StoredCluster(cluster("p1.svc.id.goog")).workloadPool().isEmpty());
    }

    private Optional<GkePod> podBehind(String nodeAddress) {
        return manager().podBehind(running("p1.svc.id.goog"), nodeAddress, 6327, FLOCI, 4588);
    }

    private void onExec(String word, String stdout) {
        when(lifecycleManager.exec(eq("container-1"), anyList(),
                argThat(command -> command != null && command.contains(word))))
                .thenReturn(new ExecResult(0, stdout, ""));
    }

    private List<String> manifestsCopiedBy(StoredCluster cluster) throws Exception {
        manager().startCluster(cluster);
        ArgumentCaptor<InputStream> tars = ArgumentCaptor.forClass(InputStream.class);
        verify(copyCmd, atLeastOnce()).withTarInputStream(tars.capture());
        List<String> names = new ArrayList<>();
        for (InputStream tar : tars.getAllValues()) {
            try (TarArchiveInputStream entries = new TarArchiveInputStream(tar)) {
                names.add(entries.getNextEntry().getName());
            }
        }
        return names;
    }

    private GkeClusterManager manager() {
        return new GkeClusterManager(mock(ContainerBuilder.class, RETURNS_DEEP_STUBS), lifecycleManager,
                mock(ContainerDetector.class), new PortAllocator(), hostResolver, config);
    }

    private static StoredCluster running(String workloadPool) {
        StoredCluster cluster = cluster(workloadPool);
        cluster.setContainerId("container-1");
        return cluster;
    }

    private static StoredCluster cluster(String workloadPool) {
        StoredCluster cluster = new StoredCluster();
        cluster.setName("c1");
        cluster.setProject("p1");
        if (workloadPool != null) {
            cluster.setExtraConfig(Map.of("workloadIdentityConfig", Map.of("workloadPool", workloadPool)));
        }
        return cluster;
    }
}
