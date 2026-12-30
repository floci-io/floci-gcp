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
import org.mockito.InOrder;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class GkeClusterManagerNodeTest {

    private ContainerLifecycleManager lifecycleManager;
    private DockerClient docker;
    private ContainerBuilder containerBuilder;
    private ContainerBuilder.Builder builder;
    private InspectContainerResponse server;
    private EmulatorConfig config;
    private DockerHostResolver dockerHostResolver;
    private GkeClusterManager manager;

    @BeforeEach
    void setUp() {
        lifecycleManager = mock(ContainerLifecycleManager.class);
        docker = mock(DockerClient.class, RETURNS_DEEP_STUBS);
        server = mock(InspectContainerResponse.class, RETURNS_DEEP_STUBS);
        when(lifecycleManager.getDockerClient()).thenReturn(docker);
        when(docker.inspectContainerCmd("server").exec()).thenReturn(server);
        when(server.getConfig().getImage()).thenReturn("rancher/k3s:server");
        when(server.getNetworkSettings().getNetworks())
                .thenReturn(Map.of("bridge", new ContainerNetwork().withIpv4Address("172.17.0.10")));
        when(lifecycleManager.exec(anyString(), anyList(), anyList())).thenReturn(new ExecResult(0, "token\n", ""));
        builder = mock(ContainerBuilder.Builder.class, RETURNS_SELF);
        containerBuilder = mock(ContainerBuilder.class);
        when(containerBuilder.newContainer(any())).thenReturn(builder);
        config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.docker().resourceNamespace()).thenReturn(Optional.empty());
        dockerHostResolver = mock(DockerHostResolver.class);
        manager = new GkeClusterManager(containerBuilder, lifecycleManager, mock(ContainerDetector.class),
                new PortAllocator(), dockerHostResolver, config);
    }

    @Test
    void reconcileStartsOneAgentPerPoolNode() {
        manager.reconcileAgents(cluster(), List.of(pool("a", 2)), () -> false);

        verify(lifecycleManager).exec("server", List.of(), List.of("kubectl", "delete", "--ignore-not-found",
                "--namespace", "kube-system", "node/gke-c1-a-0", "secret/gke-c1-a-0.node-password.k3s",
                "node/gke-c1-a-1", "secret/gke-c1-a-1.node-password.k3s"));
        verify(builder).withCmd(List.of("agent", "--server", "https://172.17.0.10:6443", "--token", "token",
                "--node-name", "gke-c1-a-1", "--node-label=cloud.google.com/gke-nodepool=a"));
        verify(lifecycleManager, times(2)).startCreated(any(), any());
        verify(containerBuilder, times(2)).newContainer("rancher/k3s:server");
        // The next pass finds the agents by their labels.
        ArgumentCaptor<Map<String, String>> labels = ArgumentCaptor.captor();
        verify(builder, times(2)).withLabels(labels.capture());
        ArgumentCaptor<Map<String, String>> filter = ArgumentCaptor.captor();
        verify(lifecycleManager).listContainersByLabels(anyString(), filter.capture());
        assertTrue(labels.getValue().entrySet().containsAll(filter.getValue().entrySet()));
    }

    @Test
    void noMoreAgentsStartOnceThePassIsAbandoned() {
        AtomicBoolean abandoned = new AtomicBoolean();
        when(lifecycleManager.create(any())).thenAnswer(invocation -> {
            abandoned.set(true);
            return "agent";
        });

        manager.reconcileAgents(cluster(), List.of(pool("a", 3)), abandoned::get);

        verify(lifecycleManager).create(any());
    }

    @Test
    void reconcileReplacesAnAgentWhosePoolHasOtherLabelsNow() {
        agents(agent("old", "gke-c1-a-0", "running"));
        StoredNodePool pool = pool("a", 1);
        pool.setConfig(Map.of("labels", Map.of("team", "data")));

        manager.reconcileAgents(cluster(), List.of(pool), () -> false);

        verify(lifecycleManager).removeWithVolumes("old");
        verify(lifecycleManager).startCreated(any(), any());
    }

    @Test
    void aClusterWithoutAContainerHasNoNodeAndAsksDockerNothing() {
        StoredCluster cluster = cluster();
        cluster.setContainerId(null);

        assertTrue(manager.podBehind(cluster, "172.17.0.10", 40000, "172.17.0.1", 4588).isEmpty());

        verifyNoInteractions(lifecycleManager);
    }

    @Test
    void reconcileReplacesStoppedAgentsAndRemovesTheOnesNoPoolAsksFor() {
        agents(agent("keep", "gke-c1-a-0", "running"), agent("stopped", "gke-c1-a-1", "exited"),
                agent("extra", "gke-c1-gone-0", "running"));

        manager.reconcileAgents(cluster(), List.of(pool("a", 2)), () -> false);

        // The nodes are deleted first, so a failure leaves the containers for the next pass.
        InOrder order = inOrder(lifecycleManager);
        order.verify(lifecycleManager).exec("server", List.of(), List.of("kubectl", "delete", "--ignore-not-found",
                "--namespace", "kube-system", "node/gke-c1-a-1", "secret/gke-c1-a-1.node-password.k3s",
                "node/gke-c1-gone-0", "secret/gke-c1-gone-0.node-password.k3s"));
        order.verify(lifecycleManager).removeWithVolumes("stopped");
        order.verify(lifecycleManager).removeWithVolumes("extra");
        verify(lifecycleManager, never()).removeWithVolumes("keep");
        verify(lifecycleManager).startCreated(any(), any());
    }

    @Test
    void agentsJoinTheServersNetworksAndRedirectMetadataRequests() {
        // A network named before "bridge", listed first as Docker does.
        Map<String, ContainerNetwork> networks = new LinkedHashMap<>();
        networks.put("app_default", new ContainerNetwork().withIpv4Address("172.20.0.10"));
        networks.put("bridge", new ContainerNetwork().withIpv4Address("172.17.0.10"));
        when(server.getNetworkSettings().getNetworks()).thenReturn(networks);
        when(lifecycleManager.create(any())).thenReturn("agent");
        InspectContainerResponse agent = mock(InspectContainerResponse.class, RETURNS_DEEP_STUBS);
        when(agent.getNetworkSettings().getNetworks()).thenReturn(Map.of("bridge", new ContainerNetwork()));
        when(docker.inspectContainerCmd("agent").exec()).thenReturn(agent);
        when(config.services().compute().enabled()).thenReturn(true);
        when(config.services().compute().metadataServer().enabled()).thenReturn(true);
        when(dockerHostResolver.resolve()).thenReturn("host.docker.internal");
        StoredCluster cluster = cluster();
        cluster.setExtraConfig(Map.of("workloadIdentityConfig", Map.of("workloadPool", "p1.svc.id.goog")));

        manager.reconcileAgents(cluster, List.of(pool("a", 1)), () -> false);

        verify(builder).withCmd(argThat((List<String> cmd) -> cmd.contains("https://172.17.0.10:6443")));
        verify(lifecycleManager).connectToNetwork("agent", "app_default");
        verify(lifecycleManager, never()).connectToNetwork("agent", "bridge");
        verify(lifecycleManager).exec(eq("agent"), anyList(),
                argThat(command -> command.contains("redirect-metadata")));
    }

    @Test
    void reconcileOfAConvergedClusterRunsNothingInIt() {
        agents(agent("keep", "gke-c1-a-0", "running"));

        manager.reconcileAgents(cluster(), List.of(pool("a", 1)), () -> false);

        verify(lifecycleManager, never()).exec(anyString(), anyList(), anyList());
        verify(lifecycleManager, never()).create(any());
    }

    @Test
    void reconcileStartsNothingWhileTheServerIsDown() {
        when(server.getNetworkSettings().getNetworks())
                .thenReturn(Map.of("bridge", new ContainerNetwork().withIpv4Address("")));

        manager.reconcileAgents(cluster(), List.of(pool("a", 1)), () -> false);

        verify(lifecycleManager, never()).exec(anyString(), anyList(), anyList());
        verify(lifecycleManager, never()).create(any());
    }

    @Test
    void stopClusterRemovesTheAgentsBeforeTheServer() {
        agents(agent("agent-1", "gke-c1-a-0", "running"));

        manager.stopCluster(cluster());

        InOrder order = inOrder(lifecycleManager);
        order.verify(lifecycleManager).removeWithVolumes("agent-1");
        order.verify(lifecycleManager).removeWithVolumes("server");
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
        when(container.getLabels()).thenReturn(Map.of(GkeClusterManager.NODE_NAME_LABEL, node,
                GkeClusterManager.NODE_CONFIG_LABEL, "--node-label=cloud.google.com/gke-nodepool=a"));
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
