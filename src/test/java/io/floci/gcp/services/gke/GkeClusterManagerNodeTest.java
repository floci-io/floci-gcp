package io.floci.gcp.services.gke;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.model.Container;
import com.github.dockerjava.api.model.ContainerNetwork;
import io.floci.core.docker.ContainerDetector;
import io.floci.core.docker.DockerHostResolver;
import io.floci.gcp.config.EmulatorConfig;
import io.floci.gcp.core.common.docker.ContainerBuilder;
import io.floci.gcp.core.common.docker.ContainerLifecycleManager;
import io.floci.gcp.core.common.docker.ContainerLifecycleManager.ExecResult;
import io.floci.gcp.core.common.docker.PortAllocator;
import io.floci.gcp.services.gke.model.StoredCluster;
import io.floci.gcp.services.gke.model.StoredNodePool;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class GkeClusterManagerNodeTest {

    private ContainerLifecycleManager lifecycleManager;
    private ContainerBuilder.Builder builder;
    private InspectContainerResponse server;
    private GkeClusterManager manager;

    @BeforeEach
    void setUp() {
        lifecycleManager = mock(ContainerLifecycleManager.class);
        DockerClient docker = mock(DockerClient.class, RETURNS_DEEP_STUBS);
        server = mock(InspectContainerResponse.class, RETURNS_DEEP_STUBS);
        when(lifecycleManager.getDockerClient()).thenReturn(docker);
        when(docker.inspectContainerCmd("server").exec()).thenReturn(server);
        when(server.getNetworkSettings().getNetworks())
                .thenReturn(Map.of("bridge", new ContainerNetwork().withIpv4Address("172.17.0.10")));
        when(lifecycleManager.exec(anyString(), anyList(), anyList())).thenReturn(new ExecResult(0, "token\n", ""));
        builder = mock(ContainerBuilder.Builder.class, RETURNS_SELF);
        ContainerBuilder containerBuilder = mock(ContainerBuilder.class);
        when(containerBuilder.newContainer(any())).thenReturn(builder);
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.docker().resourceNamespace()).thenReturn(Optional.empty());
        manager = new GkeClusterManager(containerBuilder, lifecycleManager, mock(ContainerDetector.class),
                new PortAllocator(), mock(DockerHostResolver.class), config);
    }

    @Test
    void reconcileStartsOneAgentPerPoolNode() {
        manager.reconcileAgents(cluster(), List.of(pool("a", 2)));

        verify(lifecycleManager).exec("server", List.of(), List.of("kubectl", "delete", "--ignore-not-found",
                "--namespace", "kube-system", "node/gke-c1-a-0", "secret/gke-c1-a-0.node-password.k3s",
                "node/gke-c1-a-1", "secret/gke-c1-a-1.node-password.k3s"));
        verify(builder).withCmd(List.of("agent", "--server", "https://172.17.0.10:6443", "--token", "token",
                "--node-name", "gke-c1-a-1", "--node-label=cloud.google.com/gke-nodepool=a"));
        verify(lifecycleManager, times(2)).startCreated(any(), any());
    }

    @Test
    void reconcileReplacesStoppedAgentsAndRemovesTheOnesNoPoolAsksFor() {
        agents(agent("keep", "gke-c1-a-0", "running"), agent("stopped", "gke-c1-a-1", "exited"),
                agent("extra", "gke-c1-gone-0", "running"));

        manager.reconcileAgents(cluster(), List.of(pool("a", 2)));

        verify(lifecycleManager).removeWithVolumes("stopped");
        verify(lifecycleManager).removeWithVolumes("extra");
        verify(lifecycleManager, never()).removeWithVolumes("keep");
        verify(lifecycleManager).exec("server", List.of(), List.of("kubectl", "delete", "--ignore-not-found",
                "--namespace", "kube-system", "node/gke-c1-a-1", "secret/gke-c1-a-1.node-password.k3s",
                "node/gke-c1-gone-0", "secret/gke-c1-gone-0.node-password.k3s"));
        verify(lifecycleManager).startCreated(any(), any());
    }

    @Test
    void reconcileOfAConvergedClusterRunsNothingInIt() {
        agents(agent("keep", "gke-c1-a-0", "running"));

        manager.reconcileAgents(cluster(), List.of(pool("a", 1)));

        verify(lifecycleManager, never()).exec(anyString(), anyList(), anyList());
        verify(lifecycleManager, never()).create(any());
    }

    @Test
    void reconcileStartsNothingWhileTheServerIsDown() {
        when(server.getNetworkSettings().getNetworks())
                .thenReturn(Map.of("bridge", new ContainerNetwork().withIpv4Address("")));

        manager.reconcileAgents(cluster(), List.of(pool("a", 1)));

        verify(lifecycleManager, never()).exec(anyString(), anyList(), anyList());
        verify(lifecycleManager, never()).create(any());
    }

    @Test
    void stopClusterRemovesTheAgentsBeforeTheServer() {
        agents(agent("agent-1", "gke-c1-a-0", "running"));

        manager.stopCluster(cluster());

        verify(lifecycleManager).removeWithVolumes("agent-1");
        verify(lifecycleManager).removeWithVolumes("server");
    }

    @Test
    void nodeConfigLabelsAndTaintsBecomeAgentFlags() {
        StoredNodePool pool = pool("a", 1);
        pool.setConfig(Map.of("labels", Map.of("team", "data"), "taints", List.of(
                Map.of("key", "gpu", "value", "true", "effect", "NO_SCHEDULE"),
                // The Java SDK's REST transport: numeric enum, empty value left out.
                Map.of("key", "spot", "effect", 3),
                Map.of("key", "bad", "value", "x", "effect", "EFFECT_UNSPECIFIED"))));

        List<String> cmd = GkeClusterManager.agentCmd(pool, "n", "https://s:6443", "t");

        assertEquals(List.of("--node-label=team=data", "--node-taint=gpu=true:NoSchedule",
                "--node-taint=spot=:NoExecute"), cmd.subList(8, cmd.size()));
    }

    @Test
    void longNodeNamesAreCutToADnsLabelAndStayDistinct() {
        StoredCluster cluster = cluster();
        cluster.setName("c".repeat(40));
        String pool = "p".repeat(40);

        String first = GkeClusterManager.nodeName(cluster, pool, 0);

        assertEquals(63, first.length());
        assertNotEquals(first, GkeClusterManager.nodeName(cluster, pool, 1));
    }

    private void agents(Container... containers) {
        when(lifecycleManager.listContainersByLabels(anyString(), anyMap())).thenReturn(List.of(containers));
    }

    private static Container agent(String id, String node, String state) {
        Container container = mock(Container.class);
        when(container.getId()).thenReturn(id);
        when(container.getState()).thenReturn(state);
        when(container.getLabels()).thenReturn(Map.of(GkeClusterManager.NODE_NAME_LABEL, node));
        return container;
    }

    private static StoredCluster cluster() {
        StoredCluster cluster = new StoredCluster();
        cluster.setName("c1");
        cluster.setProject("p1");
        cluster.setLocation("us-central1");
        cluster.setContainerId("server");
        return cluster;
    }

    private static StoredNodePool pool(String name, int nodes) {
        StoredNodePool pool = new StoredNodePool();
        pool.setName(name);
        pool.setInitialNodeCount(nodes);
        return pool;
    }
}
