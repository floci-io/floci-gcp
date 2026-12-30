package io.floci.gcp.services.gke;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.async.ResultCallback;
import com.github.dockerjava.api.command.ExecCreateCmd;
import com.github.dockerjava.api.command.ExecCreateCmdResponse;
import com.github.dockerjava.api.command.ExecStartCmd;
import com.github.dockerjava.api.model.Container;
import com.github.dockerjava.api.model.Frame;
import com.github.dockerjava.api.model.StreamType;
import io.floci.core.docker.ContainerDetector;
import io.floci.core.docker.DockerHostResolver;
import io.floci.core.docker.FlociLabels;
import io.floci.gcp.config.EmulatorConfig;
import io.floci.gcp.core.common.docker.ContainerBuilder;
import io.floci.gcp.core.common.docker.ContainerLifecycleManager;
import io.floci.gcp.core.common.docker.ContainerSpec;
import io.floci.gcp.core.common.docker.PortAllocator;
import io.floci.gcp.services.gke.model.StoredCluster;
import io.floci.gcp.services.gke.model.StoredNodePool;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.ArgumentMatchers;
import org.mockito.InOrder;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The agent containers behind a node pool's node count: what starts them, what they run, and
 * what takes them down. The Docker daemon is mocked throughout, as in {@code GkeClusterManagerPortTest}.
 */
class GkeClusterManagerAgentTest {

    private static final String TOKEN = "K10test-token::node:0123456789abcdef";

    private ContainerLifecycleManager lifecycleManager;
    private ContainerBuilder containerBuilder;
    private ContainerBuilder.Builder specBuilder;
    private EmulatorConfig config;
    private GkeClusterManager manager;

    @BeforeEach
    void setUp() {
        lifecycleManager = mock(ContainerLifecycleManager.class);
        when(lifecycleManager.listContainersByLabels(anyString(), any())).thenReturn(List.of());
        specBuilder = selfReturningBuilder();
        containerBuilder = mock(ContainerBuilder.class);
        when(containerBuilder.newContainer(anyString())).thenReturn(specBuilder);
        when(containerBuilder.effectiveNetwork(any())).thenReturn(Optional.of("floci-net"));

        config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().gke().defaultImage()).thenReturn("rancher/k3s:test");
        when(config.docker().resourceNamespace()).thenReturn(Optional.empty());
        manager = new GkeClusterManager(containerBuilder, lifecycleManager,
                mock(ContainerDetector.class), new PortAllocator(), mock(DockerHostResolver.class), config);
    }

    @Test
    void reconcileStartsTheMissingAgentsOfAReadyServer() throws Exception {
        tokenReadable(TOKEN);
        StoredCluster cluster = clusterReady();
        StoredNodePool pool = pool(3);

        manager.reconcilePoolAgents(cluster, pool);

        ArgumentCaptor<List<String>> cmd = ArgumentCaptor.forClass(List.class);
        verify(specBuilder, times(3)).withCmd(cmd.capture());
        List<String> agentCmd = cmd.getValue();
        assertTrue(agentCmd.contains("agent"), agentCmd.toString());
        assertTrue(agentCmd.contains("--server"), agentCmd.toString());
        assertTrue(agentCmd.contains("https://floci-gcp-gke-p1-c1:6443"), agentCmd.toString());
        assertTrue(agentCmd.contains(TOKEN), agentCmd.toString());
        assertTrue(agentCmd.contains("--node-name"), agentCmd.toString());
        assertTrue(agentCmd.contains("gke-c1-pool-2"), agentCmd.toString());
        verify(lifecycleManager, times(3)).createAndStart(any(ContainerSpec.class));
    }

    @Test
    void agentsJoinThroughTheDockerHostWhenNoNetworkIsInEffect() throws Exception {
        tokenReadable(TOKEN);
        when(containerBuilder.effectiveNetwork(any())).thenReturn(Optional.empty());
        StoredCluster cluster = clusterReady();

        assertEquals("https://host.docker.internal:6550", manager.agentServerUrl(cluster));
    }

    @Test
    void agentsJoinByServerContainerNameOnASharedNetwork() {
        assertEquals("https://floci-gcp-gke-p1-c1:6443", manager.agentServerUrl(cluster()));
    }

    @Test
    void agentsJoinThroughTheDockerHostOnTheDefaultBridgeNetwork() throws Exception {
        when(containerBuilder.effectiveNetwork(any())).thenReturn(Optional.of("bridge"));

        assertEquals("https://host.docker.internal:6550", manager.agentServerUrl(clusterReady()));
    }

    @Test
    void agentsJoinThroughTheDockerHostWhenTheServerNameExceedsTheDnsLabelLimit() {
        StoredCluster longNamed = clusterReady();
        longNamed.setProject("p".repeat(30));
        longNamed.setName("c".repeat(60));

        assertEquals("https://host.docker.internal:6550", manager.agentServerUrl(longNamed));
    }

    @Test
    void aStartingAgentDropsItsNodesPasswordSecretSoTheServerTakesItBack() throws Exception {
        ExecCreateCmd createCmd = tokenReadable(TOKEN);
        StoredCluster cluster = clusterReady();

        manager.reconcilePoolAgents(cluster, pool(2));

        ArgumentCaptor<String[]> execCmd = ArgumentCaptor.forClass(String[].class);
        verify(createCmd, times(3)).withCmd(execCmd.capture());
        List<String[]> commands = execCmd.getAllValues();
        assertEquals("cat", commands.get(0)[0]);
        for (int i = 0; i < 2; i++) {
            String[] secretDrop = commands.get(i + 1);
            assertEquals("kubectl", secretDrop[0]);
            assertEquals("gke-c1-pool-" + i + ".node-password.k3s", secretDrop[5]);
            assertTrue(List.of(secretDrop).contains("--ignore-not-found"), List.of(secretDrop).toString());
        }
    }

    @Test
    void removingAPoolDropsItsNodesPasswordSecrets() throws Exception {
        ExecCreateCmd createCmd = tokenReadable(TOKEN);
        StoredCluster cluster = clusterReady();
        Container existing = agent("agent-1", 1, "running");
        when(lifecycleManager.listContainersByLabels(anyString(), any()))
                .thenReturn(List.of(existing));

        manager.removePoolAgents(cluster, "pool");

        ArgumentCaptor<String[]> execCmd = ArgumentCaptor.forClass(String[].class);
        verify(createCmd).withCmd(execCmd.capture());
        assertEquals("gke-c1-pool-1.node-password.k3s", execCmd.getValue()[5]);
    }

    @Test
    void anUnreadableNodeTokenStartsNothing() {
        StoredCluster cluster = clusterReady();
        when(lifecycleManager.getDockerClient()).thenReturn(null);

        manager.reconcilePoolAgents(cluster, pool(3));

        verify(lifecycleManager, never()).createAndStart(any(ContainerSpec.class));
    }

    @Test
    void reconcileReplacesStoppedAgentsAndRemovesThoseBeyondTheCount() throws Exception {
        tokenReadable(TOKEN);
        StoredCluster cluster = clusterReady();
        List<Container> existing = List.of(
                agent("agent-0", 0, "running"),
                agent("agent-1", 1, "exited"),
                agent("agent-2", 2, "running"),
                agent("agent-3", 3, "running"));
        when(lifecycleManager.listContainersByLabels(anyString(), any())).thenReturn(existing);

        manager.reconcilePoolAgents(cluster, pool(2));

        verify(lifecycleManager).stopAndRemove("agent-1", null);
        verify(lifecycleManager).stopAndRemove("agent-2", null);
        verify(lifecycleManager).stopAndRemove("agent-3", null);
        verify(lifecycleManager, times(1)).createAndStart(any(ContainerSpec.class));
    }

    @Test
    void aZeroNodeCountRemovesEveryAgentOfThePool() throws Exception {
        tokenReadable(TOKEN);
        StoredCluster cluster = clusterReady();
        List<Container> existing = List.of(agent("agent-0", 0, "running"));
        when(lifecycleManager.listContainersByLabels(anyString(), any())).thenReturn(existing);

        manager.reconcilePoolAgents(cluster, pool(0));

        verify(lifecycleManager).stopAndRemove("agent-0", null);
        verify(lifecycleManager, never()).createAndStart(any(ContainerSpec.class));
    }

    @Test
    void removePoolAgentsStopsEveryAgentWhateverItsIndex() {
        StoredCluster cluster = clusterReady();
        List<Container> existing = List.of(agent("agent-0", 0, "running"), agent("agent-5", 5, "running"));
        when(lifecycleManager.listContainersByLabels(anyString(), any())).thenReturn(existing);

        manager.removePoolAgents(cluster, "pool");

        verify(lifecycleManager).stopAndRemove("agent-0", null);
        verify(lifecycleManager).stopAndRemove("agent-5", null);
    }

    @Test
    void stopClusterRemovesThePoolsAgentsBeforeTheServer() {
        StoredCluster cluster = clusterReady();
        List<Container> existing = List.of(agent("agent-0", 0, "running"));
        when(lifecycleManager.listContainersByLabels(anyString(), any())).thenReturn(existing);
        when(config.services().gke().keepRunningOnShutdown()).thenReturn(false);

        manager.stopCluster(cluster, List.of("pool"));

        InOrder order = inOrder(lifecycleManager);
        order.verify(lifecycleManager).stopAndRemove("agent-0", null);
        order.verify(lifecycleManager).stopAndRemove("server-1", null);
    }

    @Test
    void aClusterLeftRunningKeepsItsAgents() {
        StoredCluster cluster = clusterReady();
        when(config.services().gke().keepRunningOnShutdown()).thenReturn(true);

        manager.stopCluster(cluster, List.of("pool"));

        verify(lifecycleManager, never()).stopAndRemove(anyString(), any());
        verify(lifecycleManager, never()).listContainersByLabels(anyString(), any());
    }

    @Test
    void agentLabelsCarryThePoolAndIndexNextToTheClusterIdentity() {
        Map<String, String> labels = GkeClusterManager.agentLabels(cluster(), "pool", 2);

        assertEquals("gcp", labels.get("io.floci"));
        assertEquals("gke", labels.get("io.floci.service"));
        assertEquals("c1", labels.get("io.floci.resource-id"));
        assertEquals("p1", labels.get("io.floci.project"));
        assertEquals("pool", labels.get(GkeClusterManager.NODE_POOL_LABEL));
        assertEquals("2", labels.get(GkeClusterManager.NODE_INDEX_LABEL));
    }

    @Test
    void poolAgentsAreListedThroughTheEmulatorsOwnLabels() throws Exception {
        when(config.docker().resourceNamespace()).thenReturn(Optional.of("other-deployment"));
        tokenReadable(TOKEN);

        manager.reconcilePoolAgents(clusterReady(), pool(1));

        ArgumentCaptor<Map<String, String>> filter = ArgumentCaptor.forClass(Map.class);
        verify(lifecycleManager).listContainersByLabels(anyString(), filter.capture());
        assertEquals("floci-gcp", filter.getValue().get(FlociLabels.EMULATOR));
        assertEquals("other-deployment", filter.getValue().get(FlociLabels.RESOURCE_NAMESPACE));
        assertEquals("pool", filter.getValue().get(GkeClusterManager.NODE_POOL_LABEL));
    }

    @Test
    void agentContainerNamesAreDeterministicAndIndexed() {
        assertEquals("floci-gcp-gke-p1-c1-pool-agent-1",
                manager.agentContainerName(cluster(), "pool", 1));
    }

    @Test
    void nodeNamesPastTheDnsLabelLimitAreCutAndEndInAHashOfTheFullName() {
        StoredCluster longNamed = cluster();
        longNamed.setName("c".repeat(40));

        String node = GkeClusterManager.nodeName(longNamed, "p".repeat(40), 0);

        assertEquals(63, node.length());
        assertTrue(node.startsWith("gke-"), node);
        assertTrue(node.matches("[a-z0-9-]+"), node);
        assertNotEquals(GkeClusterManager.nodeName(longNamed, "p".repeat(40), 1), node);
        assertNotEquals(GkeClusterManager.nodeName(longNamed, "q".repeat(40), 0), node);
    }

    @Test
    void nodeConfigLabelsAndTaintsMapOntoK3sAgentFlags() {
        StoredNodePool pool = pool(1);
        pool.setConfig(Map.of(
                "labels", Map.of("team", "platform"),
                "taints", List.of(
                        Map.of("key", "workload", "value", "batch", "effect", "NO_SCHEDULE"),
                        Map.of("key", "broken", "value", "x", "effect", "EFFECT_UNSPECIFIED"))));

        List<String> cmd = GkeClusterManager.agentCmd(cluster(), pool, 0, "https://server:6443", TOKEN);

        assertTrue(cmd.contains("--node-label=team=platform"), cmd.toString());
        assertTrue(cmd.contains("--node-taint=workload=batch:NoSchedule"), cmd.toString());
        assertFalse(cmd.stream().anyMatch(flag -> flag.startsWith("--node-taint=broken")), cmd.toString());
    }

    @Test
    void taintEffectsMapToTheirKubernetesSpellings() {
        assertEquals("NoSchedule", GkeClusterManager.taintEffect("NO_SCHEDULE"));
        assertEquals("PreferNoSchedule", GkeClusterManager.taintEffect("PREFER_NO_SCHEDULE"));
        assertEquals("NoExecute", GkeClusterManager.taintEffect("NO_EXECUTE"));
        assertNull(GkeClusterManager.taintEffect("EFFECT_UNSPECIFIED"));
        assertNull(GkeClusterManager.taintEffect(null));
    }

    @Test
    void aClusterWithoutAServerContainerHasNoNodeToken() {
        assertNull(manager.readNodeToken(cluster()));
    }

    @Test
    void aFailedAgentStartIsLoggedNotThrownAndTheNextAgentStillStarts() throws Exception {
        tokenReadable(TOKEN);
        StoredCluster cluster = clusterReady();
        when(lifecycleManager.createAndStart(any(ContainerSpec.class)))
                .thenThrow(new RuntimeException("docker daemon down"));

        manager.reconcilePoolAgents(cluster, pool(2));

        verify(lifecycleManager, times(2)).createAndStart(any(ContainerSpec.class));
    }

    /**
     * Wires the mocked Docker client so the server-container exec of {@code cat node-token}
     * returns {@code token}: the exec is created, its output frames are pushed to the callback
     * the manager registers, and the callback reports completion.
     */
    private ExecCreateCmd tokenReadable(String token) throws Exception {
        DockerClient dockerClient = mock(DockerClient.class);
        ExecCreateCmd createCmd = mock(ExecCreateCmd.class);
        ExecStartCmd startCmd = mock(ExecStartCmd.class);
        ExecCreateCmdResponse execResponse = mock(ExecCreateCmdResponse.class);
        when(lifecycleManager.getDockerClient()).thenReturn(dockerClient);
        when(dockerClient.execCreateCmd("server-1")).thenReturn(createCmd);
        when(createCmd.withCmd(any(String[].class))).thenReturn(createCmd);
        when(createCmd.withAttachStdout(true)).thenReturn(createCmd);
        when(createCmd.withAttachStderr(true)).thenReturn(createCmd);
        when(createCmd.exec()).thenReturn(execResponse);
        when(execResponse.getId()).thenReturn("exec-1");
        when(dockerClient.execStartCmd("exec-1")).thenReturn(startCmd);
        when(startCmd.exec(any(ResultCallback.Adapter.class))).thenAnswer(invocation -> {
            ResultCallback.Adapter<Frame> callback = invocation.getArgument(0);
            callback.onNext(new Frame(StreamType.RAW, (token + "\n").getBytes(StandardCharsets.UTF_8)));
            callback.onComplete();
            return callback;
        });
        return createCmd;
    }

    private static ContainerBuilder.Builder selfReturningBuilder() {
        ContainerBuilder.Builder builder = mock(ContainerBuilder.Builder.class);
        when(builder.withName(anyString())).thenReturn(builder);
        when(builder.withCmd(ArgumentMatchers.<List<String>>any())).thenReturn(builder);
        when(builder.withLabels(any())).thenReturn(builder);
        when(builder.withDockerNetwork(any())).thenReturn(builder);
        when(builder.withHostDockerInternalOnLinux()).thenReturn(builder);
        when(builder.withPrivileged(true)).thenReturn(builder);
        when(builder.withLogRotation()).thenReturn(builder);
        when(builder.build()).thenReturn(mock(ContainerSpec.class));
        return builder;
    }

    private static StoredCluster clusterReady() {
        StoredCluster cluster = cluster();
        cluster.setContainerId("server-1");
        cluster.setHostPort(6550);
        return cluster;
    }

    private static StoredCluster cluster() {
        StoredCluster cluster = new StoredCluster();
        cluster.setName("c1");
        cluster.setProject("p1");
        cluster.setLocation("us-central1");
        return cluster;
    }

    private static StoredNodePool pool(int nodeCount) {
        StoredNodePool pool = new StoredNodePool();
        pool.setName("pool");
        pool.setProject("p1");
        pool.setLocation("us-central1");
        pool.setClusterId("c1");
        pool.setInitialNodeCount(nodeCount);
        return pool;
    }

    private static Container agent(String id, int index, String state) {
        Container container = mock(Container.class);
        when(container.getId()).thenReturn(id);
        when(container.getState()).thenReturn(state);
        when(container.getLabels()).thenReturn(Map.of(
                GkeClusterManager.NODE_POOL_LABEL, "pool",
                GkeClusterManager.NODE_INDEX_LABEL, String.valueOf(index)));
        return container;
    }
}
