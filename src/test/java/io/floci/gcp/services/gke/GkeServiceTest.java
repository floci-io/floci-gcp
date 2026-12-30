package io.floci.gcp.services.gke;

import io.floci.core.json.CoreJackson;
import io.floci.core.storage.InMemoryStorage;
import io.floci.gcp.config.EmulatorConfig;
import io.floci.gcp.core.common.GcpException;
import io.floci.gcp.services.gke.model.StoredCluster;
import io.floci.gcp.services.gke.model.StoredNodePool;
import io.floci.gcp.services.gke.operations.GkeOperationService;
import io.floci.gcp.services.gke.operations.OperationType;
import io.floci.gcp.services.gke.operations.StoredOperation;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class GkeServiceTest {

    private static final String PROJECT = "test-project";
    private static final String LOCATION = "us-central1";
    private static final String DEFAULT_PROJECT = "default-project";

    @Mock
    EmulatorConfig config;
    @Mock
    EmulatorConfig.ServicesConfig services;
    @Mock
    EmulatorConfig.GkeServiceConfig gkeConfig;
    @Mock
    GkeClusterManager clusterManager;

    private GkeService service;
    private InMemoryStorage<String, StoredOperation> operationStore;
    private ClusterStore clusterStore;

    /** A cluster store that can run a hook right after a delete, to land a competing request
     * inside {@code deleteCluster} deterministically. */
    static final class ClusterStore extends InMemoryStorage<String, StoredCluster> {
        Runnable afterDelete;

        @Override
        public void delete(String key) {
            super.delete(key);
            Runnable hook = afterDelete;
            afterDelete = null;
            if (hook != null) {
                hook.run();
            }
        }
    }

    @BeforeEach
    void setUp() {
        when(config.services()).thenReturn(services);
        when(services.gke()).thenReturn(gkeConfig);
        when(gkeConfig.mock()).thenReturn(true);
        when(config.baseUrl()).thenReturn("http://localhost:4588");

        operationStore = new InMemoryStorage<>();
        GkeOperationService operationService = new GkeOperationService(operationStore, DEFAULT_PROJECT);
        clusterStore = new ClusterStore();
        service = new GkeService(clusterStore,
                new InMemoryStorage<String, StoredNodePool>(), config,
                clusterManager, operationService, null);
    }

    @Test
    void createClusterReturnsDoneOperationAndClusterIsRunning() {
        StoredOperation op = service.createCluster(PROJECT, LOCATION, Map.of("name", "my-cluster"));

        assertNotNull(op);
        assertEquals(OperationType.CREATE_CLUSTER, op.getOperationType());
        assertEquals("DONE", op.getStatus());
        assertTrue(op.getName().startsWith("operation-"));

        StoredCluster cluster = service.getCluster(PROJECT, LOCATION, "my-cluster");
        assertEquals("RUNNING", cluster.getStatus());
        assertEquals(LOCATION, cluster.getLocation());
        assertNotNull(cluster.getCurrentMasterVersion());
    }

    @Test
    void createClusterOperationStaysRunningUntilTheControlPlaneIsReady() throws Exception {
        when(gkeConfig.mock()).thenReturn(false);
        doAnswer(inv -> {
            inv.<StoredCluster>getArgument(0).setEndpoint("10.0.0.2");
            return null;
        }).when(clusterManager).startCluster(any());

        StoredOperation op = service.createCluster(PROJECT, LOCATION, Map.of("name", "real-cluster"));

        assertEquals("RUNNING", op.getStatus());
        assertNull(op.getEndTime());
        assertFalse(CoreJackson.jsonMapper().writeValueAsString(op).contains("endTime"));
        assertEquals("PROVISIONING", service.getCluster(PROJECT, LOCATION, "real-cluster").getStatus());

        service.pollReadiness();
        assertEquals("RUNNING", service.getOperation(PROJECT, LOCATION, op.getName()).getStatus());

        when(clusterManager.isReady(any())).thenReturn(true);
        doAnswer(inv -> {
            inv.<StoredCluster>getArgument(0).setCaCertificate("Y2EtZGF0YQ==");
            return null;
        }).when(clusterManager).finalizeCluster(any());
        service.pollReadiness();

        StoredOperation done = service.getOperation(PROJECT, LOCATION, op.getName());
        assertEquals("DONE", done.getStatus());
        assertNotNull(done.getEndTime());
        assertNull(done.getStatusMessage());
        assertNull(done.getError());
        StoredCluster cluster = service.getCluster(PROJECT, LOCATION, "real-cluster");
        assertEquals("RUNNING", cluster.getStatus());
        assertEquals("Y2EtZGF0YQ==", cluster.getCaCertificate());
    }

    @Test
    void createClusterOperationReportsAControlPlaneStartFailure() {
        when(gkeConfig.mock()).thenReturn(false);
        doThrow(new IllegalStateException("docker unavailable")).when(clusterManager).startCluster(any());

        StoredOperation op = service.createCluster(PROJECT, LOCATION, Map.of("name", "broken-cluster"));

        assertEquals("DONE", op.getStatus());
        assertNotNull(op.getEndTime());
        assertEquals(13, op.getError().get("code"));
        assertTrue(op.getStatusMessage().contains("docker unavailable"));
        assertEquals("ERROR", service.getCluster(PROJECT, LOCATION, "broken-cluster").getStatus());
    }

    @Test
    void deletingAProvisioningClusterFinishesItsCreateOperation() {
        when(gkeConfig.mock()).thenReturn(false);
        StoredOperation create = service.createCluster(PROJECT, LOCATION, Map.of("name", "short-lived"));

        service.deleteCluster(PROJECT, LOCATION, "short-lived");

        StoredOperation done = service.getOperation(PROJECT, LOCATION, create.getName());
        assertEquals("DONE", done.getStatus());
        assertEquals(1, done.getError().get("code"));
        assertNotNull(done.getStatusMessage());
    }

    @Test
    void createClusterFailsWhenTheControlPlaneNeverBecomesReady() {
        when(gkeConfig.mock()).thenReturn(false);
        StoredOperation op = service.createCluster(PROJECT, LOCATION, Map.of("name", "stalled"));

        service.pollReadiness();
        assertEquals("RUNNING", service.getOperation(PROJECT, LOCATION, op.getName()).getStatus());

        clusterStore.get("projects/" + PROJECT + "/locations/" + LOCATION + "/clusters/stalled").orElseThrow()
                .setCreateTime(Instant.now().minus(GkeService.STARTUP_TIMEOUT).minusSeconds(1).toString());
        service.pollReadiness();

        StoredOperation done = service.getOperation(PROJECT, LOCATION, op.getName());
        assertEquals("DONE", done.getStatus());
        assertEquals(13, done.getError().get("code"));
        assertTrue(done.getStatusMessage().contains("did not become ready"));
        StoredCluster cluster = service.getCluster(PROJECT, LOCATION, "stalled");
        assertEquals("ERROR", cluster.getStatus());
        assertEquals(done.getStatusMessage(), cluster.getStatusMessage());
    }

    @Test
    void anUnreadableCreateTimeNeverExpiresTheStartup() {
        StoredCluster cluster = new StoredCluster();
        cluster.setName("hand-edited");
        cluster.setCreateTime("yesterday");

        assertFalse(service.startupExpired(cluster));
        assertFalse(service.startupExpired(cluster));
        cluster.setCreateTime(null);
        assertFalse(service.startupExpired(cluster));
        cluster.setCreateTime(Instant.now().minus(GkeService.STARTUP_TIMEOUT).minusSeconds(1).toString());
        assertTrue(service.startupExpired(cluster));
    }

    @Test
    void createClusterFailsWhenTheControlPlaneContainerStops() {
        when(gkeConfig.mock()).thenReturn(false);
        StoredOperation op = service.createCluster(PROJECT, LOCATION, Map.of("name", "crashed"));

        when(clusterManager.isControlPlaneStopped(any())).thenReturn(true);
        service.pollReadiness();

        StoredOperation done = service.getOperation(PROJECT, LOCATION, op.getName());
        assertEquals("DONE", done.getStatus());
        assertEquals(13, done.getError().get("code"));
        assertTrue(done.getStatusMessage().contains("stopped"));
        assertEquals("ERROR", service.getCluster(PROJECT, LOCATION, "crashed").getStatus());
    }

    @Test
    void createClusterWaitsForTheCaCertificate() {
        when(gkeConfig.mock()).thenReturn(false);
        StoredOperation op = service.createCluster(PROJECT, LOCATION, Map.of("name", "no-ca"));

        when(clusterManager.isReady(any())).thenReturn(true);
        service.pollReadiness();

        assertEquals("RUNNING", service.getOperation(PROJECT, LOCATION, op.getName()).getStatus());
        assertEquals("PROVISIONING", service.getCluster(PROJECT, LOCATION, "no-ca").getStatus());
    }

    @Test
    void aReadinessPassOnADeletedClusterLeavesItsReplacementAlone() {
        when(gkeConfig.mock()).thenReturn(false);
        StoredOperation first = service.createCluster(PROJECT, LOCATION, Map.of("name", "reborn"));
        StoredOperation[] second = new StoredOperation[1];
        when(clusterManager.isReady(any())).thenAnswer(inv -> {
            if (second[0] == null) {
                service.deleteCluster(PROJECT, LOCATION, "reborn");
                second[0] = service.createCluster(PROJECT, LOCATION, Map.of("name", "reborn"));
                return true;
            }
            return false;
        });
        doAnswer(inv -> {
            inv.<StoredCluster>getArgument(0).setCaCertificate("Y2EtZGF0YQ==");
            return null;
        }).when(clusterManager).finalizeCluster(any());

        service.pollReadiness();

        assertEquals(1, service.getOperation(PROJECT, LOCATION, first.getName()).getError().get("code"));
        assertEquals("RUNNING", service.getOperation(PROJECT, LOCATION, second[0].getName()).getStatus());
        StoredCluster replacement = service.getCluster(PROJECT, LOCATION, "reborn");
        assertEquals("PROVISIONING", replacement.getStatus());
        assertEquals("", replacement.getCaCertificate());
    }

    @Test
    void aRecreateDuringDeleteKeepsItsOwnCreateOperationRunning() {
        when(gkeConfig.mock()).thenReturn(false);
        StoredOperation first = service.createCluster(PROJECT, LOCATION, Map.of("name", "racing"));
        StoredOperation[] second = new StoredOperation[1];
        clusterStore.afterDelete = () ->
                second[0] = service.createCluster(PROJECT, LOCATION, Map.of("name", "racing"));

        service.deleteCluster(PROJECT, LOCATION, "racing");

        assertEquals(1, service.getOperation(PROJECT, LOCATION, first.getName()).getError().get("code"));
        StoredOperation replacementOp = service.getOperation(PROJECT, LOCATION, second[0].getName());
        assertEquals("RUNNING", replacementOp.getStatus());
        assertNull(replacementOp.getError());
        assertEquals("PROVISIONING", service.getCluster(PROJECT, LOCATION, "racing").getStatus());
    }

    @Test
    void createClusterRejectsMissingName() {
        assertThrows(GcpException.class,
                () -> service.createCluster(PROJECT, LOCATION, Map.of()));
    }

    @Test
    void createClusterRejectsDuplicate() {
        service.createCluster(PROJECT, LOCATION, Map.of("name", "dup"));
        assertThrows(GcpException.class,
                () -> service.createCluster(PROJECT, LOCATION, Map.of("name", "dup")));
    }

    @Test
    void listClustersIsScopedToProjectAndLocation() {
        service.createCluster(PROJECT, LOCATION, Map.of("name", "a"));
        service.createCluster(PROJECT, LOCATION, Map.of("name", "b"));
        service.createCluster(PROJECT, "europe-west1", Map.of("name", "c"));

        List<StoredCluster> central = service.listClusters(PROJECT, LOCATION);
        assertEquals(2, central.size());
        assertTrue(service.listClusters("other-project", LOCATION).isEmpty());
    }

    @Test
    void listClustersWithLocationWildcardSpansAllLocationsOfProject() {
        service.createCluster(PROJECT, LOCATION, Map.of("name", "a"));
        service.createCluster(PROJECT, "europe-west1-b", Map.of("name", "b"));
        service.createCluster("other-project", LOCATION, Map.of("name", "c"));

        List<String> names = service.listClusters(PROJECT, "-").stream()
                .map(StoredCluster::getName)
                .sorted()
                .toList();
        assertEquals(List.of("a", "b"), names);
    }

    @Test
    void listOperationsWithLocationWildcardSpansAllLocations() {
        service.createCluster(PROJECT, LOCATION, Map.of("name", "op-a"));
        service.createCluster(PROJECT, "europe-west1", Map.of("name", "op-b"));

        assertEquals(1, service.listOperations(PROJECT, "europe-west1").size());
        assertEquals(2, service.listOperations(PROJECT, "-").size());
    }

    @Test
    void getOperationResolvesByName() {
        StoredOperation op = service.createCluster(PROJECT, LOCATION, Map.of("name", "with-op"));
        assertEquals(op.getName(), service.getOperation(PROJECT, LOCATION, op.getName()).getName());
    }

    @Test
    void getOperationRequiresTheOperationsLocation() {
        StoredOperation op = service.createCluster(PROJECT, LOCATION, Map.of("name", "located"));

        GcpException ex = assertThrows(GcpException.class,
                () -> service.getOperation(PROJECT, "europe-west1", op.getName()));
        assertEquals(404, ex.getHttpStatus());
        assertEquals(op.getName(), service.getOperation(PROJECT, "-", op.getName()).getName());
    }

    @Test
    void operationsAreScopedToTheirProject() {
        StoredOperation mine = service.createCluster(PROJECT, LOCATION, Map.of("name", "mine"));
        StoredOperation theirs = service.createCluster("other-project", LOCATION, Map.of("name", "theirs"));

        assertEquals(List.of(mine.getName()),
                service.listOperations(PROJECT, LOCATION).stream().map(StoredOperation::getName).toList());
        assertEquals(List.of(theirs.getName()),
                service.listOperations("other-project", LOCATION).stream().map(StoredOperation::getName).toList());

        GcpException ex = assertThrows(GcpException.class,
                () -> service.getOperation(PROJECT, LOCATION, theirs.getName()));
        assertEquals(404, ex.getHttpStatus());
        assertEquals(theirs.getName(), service.getOperation("other-project", LOCATION, theirs.getName()).getName());
    }

    @Test
    void legacyOperationWithoutSelfLinkBelongsToDefaultProject() {
        StoredOperation legacy = new StoredOperation("operation-legacy", OperationType.CREATE_CLUSTER, "DONE",
                LOCATION, "projects/x/locations/us-central1/clusters/c", null, "t", "t");
        operationStore.put(legacy.getName(), legacy);

        assertEquals(1, service.listOperations(DEFAULT_PROJECT, LOCATION).size());
        assertTrue(service.listOperations(PROJECT, LOCATION).isEmpty());
        assertEquals("operation-legacy", service.getOperation(DEFAULT_PROJECT, LOCATION, "operation-legacy").getName());
        assertThrows(GcpException.class, () -> service.getOperation(PROJECT, LOCATION, "operation-legacy"));
    }

    @Test
    void deleteClusterRemovesItAndReturnsOperation() {
        service.createCluster(PROJECT, LOCATION, Map.of("name", "to-delete"));
        StoredOperation op = service.deleteCluster(PROJECT, LOCATION, "to-delete");

        assertEquals(OperationType.DELETE_CLUSTER, op.getOperationType());
        assertThrows(GcpException.class, () -> service.getCluster(PROJECT, LOCATION, "to-delete"));
    }

    @Test
    void createClusterCreatesADefaultNodePool() {
        service.createCluster(PROJECT, LOCATION, Map.of("name", "with-default-pool"));

        List<StoredNodePool> pools = service.listNodePools(PROJECT, LOCATION, "with-default-pool");
        assertEquals(1, pools.size());
        assertEquals("default-pool", pools.get(0).getName());
        assertEquals("RUNNING", pools.get(0).getStatus());

        StoredCluster cluster = service.getCluster(PROJECT, LOCATION, "with-default-pool");
        assertEquals(1, cluster.getNodePools().size());
    }

    @Test
    void removeDefaultNodePoolThenCreateSeparatePoolMatchesTerraformPattern() {
        // Mirrors the real-world Terraform pattern: remove_default_node_pool = true
        // followed by a standalone google_container_node_pool resource.
        service.createCluster(PROJECT, LOCATION, Map.of("name", "tf-style"));
        service.deleteNodePool(PROJECT, LOCATION, "tf-style", "default-pool");
        assertTrue(service.listNodePools(PROJECT, LOCATION, "tf-style").isEmpty());

        StoredOperation op = service.createNodePool(PROJECT, LOCATION, "tf-style", Map.of(
                "name", "primary",
                "initialNodeCount", 3,
                "autoscaling", Map.of("enabled", true, "minNodeCount", 1, "maxNodeCount", 5),
                "config", Map.of("machineType", "e2-medium"),
                "management", Map.of("autoRepair", true, "autoUpgrade", true)));

        assertEquals(OperationType.CREATE_NODE_POOL, op.getOperationType());
        StoredNodePool pool = service.getNodePool(PROJECT, LOCATION, "tf-style", "primary");
        assertEquals(3, pool.getInitialNodeCount());
        assertEquals(true, pool.getAutoscaling().get("enabled"));
        assertEquals("e2-medium", pool.getConfig().get("machineType"));
    }

    @Test
    void deleteClusterCascadesToNodePools() {
        service.createCluster(PROJECT, LOCATION, Map.of("name", "cascade-delete"));
        service.deleteCluster(PROJECT, LOCATION, "cascade-delete");

        assertTrue(service.listNodePools(PROJECT, LOCATION, "cascade-delete").isEmpty());
    }

    @Test
    void aClusterSettlingToRunningReconcilesTheAgentsOfEveryPool() throws Exception {
        when(gkeConfig.mock()).thenReturn(false);
        doAnswer(inv -> {
            inv.<StoredCluster>getArgument(0).setEndpoint("10.0.0.2");
            return null;
        }).when(clusterManager).startCluster(any());
        when(clusterManager.isReady(any())).thenReturn(true);
        doAnswer(inv -> {
            inv.<StoredCluster>getArgument(0).setCaCertificate("Y2EtZGF0YQ==");
            return null;
        }).when(clusterManager).finalizeCluster(any());

        service.createCluster(PROJECT, LOCATION, Map.of("name", "with-agents"));
        service.pollReadiness();

        assertEquals("RUNNING", service.getCluster(PROJECT, LOCATION, "with-agents").getStatus());
        ArgumentCaptor<StoredNodePool> pool = ArgumentCaptor.forClass(StoredNodePool.class);
        verify(clusterManager).reconcilePoolAgents(any(), pool.capture());
        assertEquals("default-pool", pool.getValue().getName());
    }

    @Test
    void aReadinessPassOnADeletedClusterStartsNoAgents() throws Exception {
        when(gkeConfig.mock()).thenReturn(false);
        doAnswer(inv -> {
            inv.<StoredCluster>getArgument(0).setEndpoint("10.0.0.2");
            return null;
        }).when(clusterManager).startCluster(any());
        when(clusterManager.isReady(any())).thenReturn(true);
        doAnswer(inv -> {
            inv.<StoredCluster>getArgument(0).setCaCertificate("Y2EtZGF0YQ==");
            return null;
        }).when(clusterManager).finalizeCluster(any());

        service.createCluster(PROJECT, LOCATION, Map.of("name", "deleted-before-ready"));
        service.deleteCluster(PROJECT, LOCATION, "deleted-before-ready");
        service.pollReadiness();

        verify(clusterManager, never()).reconcilePoolAgents(any(), any());
    }

    @Test
    void createNodePoolOnARunningClusterStartsItsAgents() {
        service.createCluster(PROJECT, LOCATION, Map.of("name", "running-cluster"));
        when(gkeConfig.mock()).thenReturn(false);

        service.createNodePool(PROJECT, LOCATION, "running-cluster", Map.of(
                "name", "extra-pool", "initialNodeCount", 2));

        ArgumentCaptor<StoredNodePool> pool = ArgumentCaptor.forClass(StoredNodePool.class);
        verify(clusterManager).reconcilePoolAgents(any(), pool.capture());
        assertEquals("extra-pool", pool.getValue().getName());
        assertEquals(2, pool.getValue().getInitialNodeCount());
    }

    @Test
    void createNodePoolOnAProvisioningClusterLeavesTheAgentsToTheReadinessPoller() {
        when(gkeConfig.mock()).thenReturn(false);
        doAnswer(inv -> {
            inv.<StoredCluster>getArgument(0).setEndpoint("10.0.0.2");
            return null;
        }).when(clusterManager).startCluster(any());

        service.createCluster(PROJECT, LOCATION, Map.of("name", "still-coming-up"));
        service.createNodePool(PROJECT, LOCATION, "still-coming-up", Map.of("name", "early-pool"));

        verify(clusterManager, never()).reconcilePoolAgents(any(), any());
    }

    @Test
    void setNodePoolSizeOnARunningClusterReconcilesThePool() {
        service.createCluster(PROJECT, LOCATION, Map.of("name", "resize-me"));
        when(gkeConfig.mock()).thenReturn(false);

        service.setNodePoolSize(PROJECT, LOCATION, "resize-me", "default-pool",
                Map.of("nodeCount", 5));

        ArgumentCaptor<StoredNodePool> pool = ArgumentCaptor.forClass(StoredNodePool.class);
        verify(clusterManager).reconcilePoolAgents(any(), pool.capture());
        assertEquals(5, pool.getValue().getInitialNodeCount());
    }

    @Test
    void deleteNodePoolRemovesItsAgentContainers() {
        when(gkeConfig.mock()).thenReturn(false);
        doAnswer(inv -> {
            inv.<StoredCluster>getArgument(0).setEndpoint("10.0.0.2");
            return null;
        }).when(clusterManager).startCluster(any());

        service.createCluster(PROJECT, LOCATION, Map.of("name", "pool-delete"));
        service.deleteNodePool(PROJECT, LOCATION, "pool-delete", "default-pool");

        verify(clusterManager).removePoolAgents(any(), eq("default-pool"));
    }

    @Test
    void deleteClusterStopsTheServerAndThePoolAgentsTogether() {
        when(gkeConfig.mock()).thenReturn(false);
        doAnswer(inv -> {
            inv.<StoredCluster>getArgument(0).setEndpoint("10.0.0.2");
            return null;
        }).when(clusterManager).startCluster(any());

        service.createCluster(PROJECT, LOCATION, Map.of("name", "fleet-delete"));
        service.deleteCluster(PROJECT, LOCATION, "fleet-delete");

        verify(clusterManager).stopCluster(any(), eq(List.of("default-pool")));
    }

    @Test
    void shutdownStopsTheServerAndThePoolAgentsTogether() {
        when(gkeConfig.mock()).thenReturn(false);
        doAnswer(inv -> {
            inv.<StoredCluster>getArgument(0).setEndpoint("10.0.0.2");
            return null;
        }).when(clusterManager).startCluster(any());

        service.createCluster(PROJECT, LOCATION, Map.of("name", "fleet-shutdown"));
        service.shutdown();

        verify(clusterManager).stopCluster(any(), eq(List.of("default-pool")));
    }

    @Test
    void theShutdownTeardownStopsTheFleetTooAndToleratesARerun() {
        when(gkeConfig.mock()).thenReturn(false);
        doAnswer(inv -> {
            inv.<StoredCluster>getArgument(0).setEndpoint("10.0.0.2");
            return null;
        }).when(clusterManager).startCluster(any());

        service.createCluster(PROJECT, LOCATION, Map.of("name", "fleet-teardown"));
        service.stopManagedContainers();
        service.stopManagedContainers();

        verify(clusterManager, times(2)).stopCluster(any(), eq(List.of("default-pool")));
    }

    @Test
    void initReconcilesThePoolsOfClustersThatAreAlreadyRunning() {
        service.createCluster(PROJECT, LOCATION, Map.of("name", "restarted"));
        when(gkeConfig.mock()).thenReturn(false);

        service.init();

        ArgumentCaptor<StoredNodePool> pool = ArgumentCaptor.forClass(StoredNodePool.class);
        verify(clusterManager).reconcilePoolAgents(any(), pool.capture());
        assertEquals("default-pool", pool.getValue().getName());
    }

    @Test
    void thePreDestroyFallbackSkipsAFleetTheShutdownTeardownAlreadyDrained() {
        when(gkeConfig.mock()).thenReturn(false);
        doAnswer(inv -> {
            inv.<StoredCluster>getArgument(0).setEndpoint("10.0.0.2");
            return null;
        }).when(clusterManager).startCluster(any());

        service.createCluster(PROJECT, LOCATION, Map.of("name", "drained"));
        service.beginShutdown();
        service.shutdown();

        verify(clusterManager, never()).stopCluster(any(), any());
    }

    @Test
    void getNodePoolThrowsWhenMissing() {
        service.createCluster(PROJECT, LOCATION, Map.of("name", "no-such-pool"));
        assertThrows(GcpException.class,
                () -> service.getNodePool(PROJECT, LOCATION, "no-such-pool", "missing"));
    }

    @Test
    void createNodePoolRejectsDuplicateName() {
        service.createCluster(PROJECT, LOCATION, Map.of("name", "dup-pool"));
        assertThrows(GcpException.class,
                () -> service.createNodePool(PROJECT, LOCATION, "dup-pool", Map.of("name", "default-pool")));
    }

    @Test
    void setNodePoolAutoscalingUpdatesStoredValue() {
        service.createCluster(PROJECT, LOCATION, Map.of("name", "autoscale-me"));
        service.setNodePoolAutoscaling(PROJECT, LOCATION, "autoscale-me", "default-pool",
                Map.of("autoscaling", Map.of("enabled", true, "minNodeCount", 2, "maxNodeCount", 10)));

        StoredNodePool pool = service.getNodePool(PROJECT, LOCATION, "autoscale-me", "default-pool");
        assertEquals(2, pool.getAutoscaling().get("minNodeCount"));
        assertEquals(10, pool.getAutoscaling().get("maxNodeCount"));
    }

    @Test
    void setNodePoolManagementUpdatesStoredValue() {
        service.createCluster(PROJECT, LOCATION, Map.of("name", "manage-me"));
        service.setNodePoolManagement(PROJECT, LOCATION, "manage-me", "default-pool",
                Map.of("management", Map.of("autoRepair", false, "autoUpgrade", false)));

        StoredNodePool pool = service.getNodePool(PROJECT, LOCATION, "manage-me", "default-pool");
        assertEquals(false, pool.getManagement().get("autoRepair"));
    }

    @Test
    void setNodePoolSizeUpdatesNodeCount() {
        service.createCluster(PROJECT, LOCATION, Map.of("name", "resize-me"));
        service.setNodePoolSize(PROJECT, LOCATION, "resize-me", "default-pool", Map.of("nodeCount", 7));

        StoredNodePool pool = service.getNodePool(PROJECT, LOCATION, "resize-me", "default-pool");
        assertEquals(7, pool.getInitialNodeCount());
    }

    @Test
    void setLabelsUpdatesResourceLabelsAndFingerprint() {
        service.createCluster(PROJECT, LOCATION, Map.of("name", "labeled"));
        StoredCluster before = service.getCluster(PROJECT, LOCATION, "labeled");
        String oldFingerprint = before.getLabelFingerprint();

        service.setLabels(PROJECT, LOCATION, "labeled", Map.of("resourceLabels", Map.of("env", "prod")));

        StoredCluster after = service.getCluster(PROJECT, LOCATION, "labeled");
        assertEquals("prod", after.getResourceLabels().get("env"));
        assertNotEquals(oldFingerprint, after.getLabelFingerprint());
    }

    @Test
    void setNetworkPolicyStoresConfigVerbatimForReadBack() {
        service.createCluster(PROJECT, LOCATION, Map.of("name", "netpol"));
        service.setNetworkPolicy(PROJECT, LOCATION, "netpol",
                Map.of("networkPolicy", Map.of("enabled", true, "provider", "CALICO")));

        StoredCluster cluster = service.getCluster(PROJECT, LOCATION, "netpol");
        assertEquals(Map.of("enabled", true, "provider", "CALICO"), cluster.getExtraConfig().get("networkPolicy"));
    }

    @Test
    void extraConfigRoundTripsUnknownClusterFieldsFromCreation() {
        // ip_allocation_policy / private_cluster_config / workload_identity_config style blocks:
        // the emulator doesn't act on them, but must echo them back unchanged.
        service.createCluster(PROJECT, LOCATION, Map.of(
                "name", "full-config",
                "ipAllocationPolicy", Map.of("useIpAliases", true, "clusterSecondaryRangeName", "pods"),
                "privateClusterConfig", Map.of("enablePrivateNodes", true),
                "workloadIdentityConfig", Map.of("workloadPool", "test-project.svc.id.goog")));

        StoredCluster cluster = service.getCluster(PROJECT, LOCATION, "full-config");
        assertEquals(true, ((Map<?, ?>) cluster.getExtraConfig().get("ipAllocationPolicy")).get("useIpAliases"));
        assertEquals(true, ((Map<?, ?>) cluster.getExtraConfig().get("privateClusterConfig"))
                .get("enablePrivateNodes"));
        assertEquals("test-project.svc.id.goog",
                ((Map<?, ?>) cluster.getExtraConfig().get("workloadIdentityConfig")).get("workloadPool"));
    }

    @Test
    void setLoggingAndMonitoringServiceUpdateTypedFields() {
        service.createCluster(PROJECT, LOCATION, Map.of("name", "observability"));

        service.setLoggingService(PROJECT, LOCATION, "observability", Map.of("loggingService", "none"));
        service.setMonitoringService(PROJECT, LOCATION, "observability", Map.of("monitoringService", "none"));

        StoredCluster cluster = service.getCluster(PROJECT, LOCATION, "observability");
        assertEquals("none", cluster.getLoggingService());
        assertEquals("none", cluster.getMonitoringService());
    }

    @Test
    void setLegacyAbacStoresEnabledFlag() {
        service.createCluster(PROJECT, LOCATION, Map.of("name", "abac-cluster"));
        StoredOperation op = service.setLegacyAbac(PROJECT, LOCATION, "abac-cluster", Map.of("enabled", true));

        // Real GKE reports every cluster-level set* RPC as UPDATE_CLUSTER; Operation.Type has no
        // SET_LEGACY_ABAC (#228).
        assertEquals(OperationType.UPDATE_CLUSTER, op.getOperationType());
        StoredCluster cluster = service.getCluster(PROJECT, LOCATION, "abac-cluster");
        assertEquals(Map.of("enabled", true), cluster.getExtraConfig().get("legacyAbac"));
    }

    @Test
    void setMaintenancePolicyStoresPolicyAndEmptyPolicyClearsIt() {
        service.createCluster(PROJECT, LOCATION, Map.of("name", "maint-cluster"));
        service.setMaintenancePolicy(PROJECT, LOCATION, "maint-cluster",
                Map.of("maintenancePolicy", Map.of("window", Map.of("recurrence", "FREQ=WEEKLY"))));

        StoredCluster withPolicy = service.getCluster(PROJECT, LOCATION, "maint-cluster");
        assertNotNull(withPolicy.getExtraConfig().get("maintenancePolicy"));

        service.setMaintenancePolicy(PROJECT, LOCATION, "maint-cluster", Map.of("maintenancePolicy", Map.of()));
        StoredCluster cleared = service.getCluster(PROJECT, LOCATION, "maint-cluster");
        assertEquals(null, cleared.getExtraConfig().get("maintenancePolicy"));
    }

    @Test
    void ipRotationOperationsSucceedForExistingCluster() {
        service.createCluster(PROJECT, LOCATION, Map.of("name", "rotate-me"));

        StoredOperation start = service.startIpRotation(PROJECT, LOCATION, "rotate-me");
        assertEquals(OperationType.UPDATE_CLUSTER, start.getOperationType());

        StoredOperation complete = service.completeIpRotation(PROJECT, LOCATION, "rotate-me");
        assertEquals(OperationType.UPDATE_CLUSTER, complete.getOperationType());
    }

    @Test
    void nodePoolUpgradeOperationsRequireAnExistingPool() {
        service.createCluster(PROJECT, LOCATION, Map.of("name", "upgrade-me"));

        // CompleteNodePoolUpgrade returns google.protobuf.Empty, not an Operation
        // (cluster_service.proto#L382-L388), so it only has to validate and return.
        service.completeNodePoolUpgrade(PROJECT, LOCATION, "upgrade-me", "default-pool");

        StoredOperation rollback = service.rollbackNodePoolUpgrade(PROJECT, LOCATION, "upgrade-me", "default-pool");
        assertEquals(OperationType.UPGRADE_NODES, rollback.getOperationType());

        assertThrows(GcpException.class,
                () -> service.completeNodePoolUpgrade(PROJECT, LOCATION, "upgrade-me", "no-such-pool"));
    }

    @Test
    void updateMasterMovesOnlyTheControlPlaneVersion() {
        service.createCluster(PROJECT, LOCATION, Map.of("name", "upgrade-master",
                "nodePools", List.of(Map.of("name", "pool-a"), Map.of("name", "pool-b"))));
        StoredCluster before = service.getCluster(PROJECT, LOCATION, "upgrade-master");
        String nodeVersionBefore = before.getCurrentNodeVersion();
        String etagBefore = before.getEtag();

        StoredOperation op = service.updateMaster(PROJECT, LOCATION, "upgrade-master",
                Map.of("masterVersion", "1.31.5-gke.1"));

        assertEquals(OperationType.UPGRADE_MASTER, op.getOperationType());
        assertEquals("DONE", op.getStatus());
        assertTrue(op.getTargetLink().endsWith("/clusters/upgrade-master"));

        StoredCluster after = service.getCluster(PROJECT, LOCATION, "upgrade-master");
        assertEquals("1.31.5-gke.1", after.getCurrentMasterVersion());
        // Real GKE upgrades the control plane independently of node pools, so neither the
        // cluster's node version aggregate nor any pool's own version moves with the master.
        assertEquals(nodeVersionBefore, after.getCurrentNodeVersion());
        for (StoredNodePool pool : service.listNodePools(PROJECT, LOCATION, "upgrade-master")) {
            assertEquals(nodeVersionBefore, pool.getVersion());
        }
        assertEquals(before.getInitialClusterVersion(), after.getInitialClusterVersion());
        assertNotEquals(etagBefore, after.getEtag());
    }

    @Test
    void updateMasterResolvesVersionAliasesToTheAdvertisedVersion() {
        service.createCluster(PROJECT, LOCATION, Map.of("name", "alias-cluster",
                "initialClusterVersion", "1.29.0-gke.1"));
        String advertised = (String) service.getServerConfig().get("defaultClusterVersion");

        // "-" and "latest" are the aliases the proto documents for UpdateMasterRequest.master_version.
        service.updateMaster(PROJECT, LOCATION, "alias-cluster", Map.of("masterVersion", "-"));
        assertEquals(advertised, service.getCluster(PROJECT, LOCATION, "alias-cluster").getCurrentMasterVersion());

        service.updateMaster(PROJECT, LOCATION, "alias-cluster", Map.of("masterVersion", "1.29.0-gke.1"));
        service.updateMaster(PROJECT, LOCATION, "alias-cluster", Map.of("masterVersion", "latest"));
        assertEquals(advertised, service.getCluster(PROJECT, LOCATION, "alias-cluster").getCurrentMasterVersion());

        // A "1.X" / "1.X.Y" prefix of the advertised version picks that version.
        String minor = advertised.substring(0, advertised.indexOf('.', advertised.indexOf('.') + 1));
        service.updateMaster(PROJECT, LOCATION, "alias-cluster", Map.of("masterVersion", "1.29.0-gke.1"));
        service.updateMaster(PROJECT, LOCATION, "alias-cluster", Map.of("masterVersion", minor));
        assertEquals(advertised, service.getCluster(PROJECT, LOCATION, "alias-cluster").getCurrentMasterVersion());

        // A prefix that only shares leading characters is not a match ("1.3" is not "1.30"), and
        // an alias that matches no valid version has nothing to pick, so it is rejected (#231).
        String notAPrefix = minor.substring(0, minor.length() - 1);
        GcpException unmatched = assertThrows(GcpException.class,
                () -> service.updateMaster(PROJECT, LOCATION, "alias-cluster", Map.of("masterVersion", notAPrefix)));
        assertEquals(400, unmatched.getHttpStatus());
        assertEquals(advertised, service.getCluster(PROJECT, LOCATION, "alias-cluster").getCurrentMasterVersion());
    }

    @Test
    void updateMasterRejectsAVersionShapeTheFieldDoesNotDocument() {
        // master_version documents "latest", "-", "1.X", "1.X.Y" and "1.X.Y-gke.N" only. A bare
        // major is none of those, and must not be resolved just because it happens to be a
        // character prefix of the advertised version (review follow-up on #192).
        service.createCluster(PROJECT, LOCATION, Map.of("name", "shape-cluster"));
        StoredCluster before = service.getCluster(PROJECT, LOCATION, "shape-cluster");

        for (String bad : List.of("1", "1.", "v1.30", "banana", "1.30.5-gke", "1.30.5-gke.")) {
            GcpException ex = assertThrows(GcpException.class,
                    () -> service.updateMaster(PROJECT, LOCATION, "shape-cluster", Map.of("masterVersion", bad)),
                    bad);
            assertEquals(400, ex.getHttpStatus(), bad);
        }
        StoredCluster after = service.getCluster(PROJECT, LOCATION, "shape-cluster");
        assertEquals(before.getCurrentMasterVersion(), after.getCurrentMasterVersion());
        assertEquals(before.getEtag(), after.getEtag());

        // An explicit 1.X.Y-gke.N that is not the advertised version is still kept verbatim.
        service.updateMaster(PROJECT, LOCATION, "shape-cluster", Map.of("masterVersion", "1.31.5-gke.1"));
        assertEquals("1.31.5-gke.1", service.getCluster(PROJECT, LOCATION, "shape-cluster").getCurrentMasterVersion());
    }

    @Test
    void updateMasterRejectsAMissingVersionWithoutTouchingTheCluster() {
        service.createCluster(PROJECT, LOCATION, Map.of("name", "needs-version"));
        StoredCluster before = service.getCluster(PROJECT, LOCATION, "needs-version");

        GcpException missing = assertThrows(GcpException.class,
                () -> service.updateMaster(PROJECT, LOCATION, "needs-version", Map.of()));
        assertEquals(400, missing.getHttpStatus());
        GcpException blank = assertThrows(GcpException.class,
                () -> service.updateMaster(PROJECT, LOCATION, "needs-version", Map.of("masterVersion", " ")));
        assertEquals(400, blank.getHttpStatus());
        assertThrows(GcpException.class,
                () -> service.updateMaster(PROJECT, LOCATION, "needs-version", null));
        GcpException notAString = assertThrows(GcpException.class,
                () -> service.updateMaster(PROJECT, LOCATION, "needs-version", Map.of("masterVersion", 123)));
        assertEquals(400, notAString.getHttpStatus());

        StoredCluster after = service.getCluster(PROJECT, LOCATION, "needs-version");
        assertEquals(before.getCurrentMasterVersion(), after.getCurrentMasterVersion());
        assertEquals(before.getEtag(), after.getEtag());
    }

    @Test
    void updateMasterRequiresAnExistingCluster() {
        GcpException ex = assertThrows(GcpException.class,
                () -> service.updateMaster(PROJECT, LOCATION, "ghost", Map.of("masterVersion", "1.31.5-gke.1")));
        assertEquals(404, ex.getHttpStatus());
    }

    @Test
    void getServerConfigReturnsVersionAndChannelInfo() {
        Map<String, Object> config = service.getServerConfig();

        assertNotNull(config.get("defaultClusterVersion"));
        assertNotNull(config.get("validNodeVersions"));
        assertNotNull(config.get("validMasterVersions"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> channels = (List<Map<String, Object>>) config.get("channels");
        assertEquals(3, channels.size());
        assertTrue(channels.stream().anyMatch(c -> "REGULAR".equals(c.get("channel"))));
    }

    @Test
    void getJsonWebKeysReturnsEmptyKeySetForExistingCluster() {
        service.createCluster(PROJECT, LOCATION, Map.of("name", "jwks-cluster"));
        Map<String, Object> result = service.getJsonWebKeys(PROJECT, LOCATION, "jwks-cluster");
        assertEquals(List.of(), result.get("keys"));
    }

    @Test
    void getJsonWebKeysThrowsForMissingCluster() {
        assertThrows(GcpException.class, () -> service.getJsonWebKeys(PROJECT, LOCATION, "no-such-cluster"));
    }

    @Test
    void listUsableSubnetworksReturnsSyntheticDefaultEntry() {
        Map<String, Object> result = service.listUsableSubnetworks(PROJECT);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> subnetworks = (List<Map<String, Object>>) result.get("subnetworks");
        assertEquals(1, subnetworks.size());
        assertTrue(((String) subnetworks.get(0).get("subnetwork")).contains(PROJECT));
    }

    @Test
    void checkAutopilotCompatibilityReturnsNoIssues() {
        service.createCluster(PROJECT, LOCATION, Map.of("name", "autopilot-check"));
        Map<String, Object> result = service.checkAutopilotCompatibility(PROJECT, LOCATION, "autopilot-check");
        assertEquals(List.of(), result.get("issues"));
        assertNotNull(result.get("summary"));
    }

    @Test
    void fetchClusterUpgradeInfoReportsCurrentVersionAsTarget() {
        service.createCluster(PROJECT, LOCATION, Map.of("name", "upgrade-info-cluster"));
        StoredCluster cluster = service.getCluster(PROJECT, LOCATION, "upgrade-info-cluster");

        Map<String, Object> info = service.fetchClusterUpgradeInfo(PROJECT, LOCATION, "upgrade-info-cluster");
        assertEquals(cluster.getCurrentMasterVersion(), info.get("minorTargetVersion"));
        assertEquals(cluster.getCurrentMasterVersion(), info.get("patchTargetVersion"));
    }

    @Test
    void fetchNodePoolUpgradeInfoReportsCurrentVersionAsTarget() {
        service.createCluster(PROJECT, LOCATION, Map.of("name", "np-upgrade-info"));
        StoredNodePool pool = service.getNodePool(PROJECT, LOCATION, "np-upgrade-info", "default-pool");

        Map<String, Object> info = service.fetchNodePoolUpgradeInfo(PROJECT, LOCATION, "np-upgrade-info", "default-pool");
        assertEquals(pool.getVersion(), info.get("minorTargetVersion"));
    }

    @Test
    void autopilotAndFleetConfigRoundTripThroughExtraConfig() {
        // Autopilot mode and Fleet/Anthos registration aren't semantically modeled, but they
        // must round-trip exactly like every other unknown config block via extraConfig.
        service.createCluster(PROJECT, LOCATION, Map.of(
                "name", "autopilot-fleet-cluster",
                "autopilot", Map.of("enabled", true),
                "fleet", Map.of("project", "test-project")));

        StoredCluster cluster = service.getCluster(PROJECT, LOCATION, "autopilot-fleet-cluster");
        assertEquals(true, ((Map<?, ?>) cluster.getExtraConfig().get("autopilot")).get("enabled"));
        assertEquals("test-project", ((Map<?, ?>) cluster.getExtraConfig().get("fleet")).get("project"));
    }

    @Test
    void updateClusterAppliesTypedDesiredFieldsRatherThanLeavingThemStale() {
        // Regression: locations/loggingService/monitoringService are typed StoredCluster fields,
        // not extraConfig-only — clusterToJson reads them from their typed getter, which would
        // silently overwrite whatever a naive extraConfig-only merge wrote under the same key.
        service.createCluster(PROJECT, LOCATION, Map.of("name", "typed-update"));

        service.updateCluster(PROJECT, LOCATION, "typed-update", Map.of(
                "desiredLocations", List.of("us-central1-a", "us-central1-b"),
                "desiredLoggingService", "none",
                "desiredMonitoringService", "none"));

        StoredCluster cluster = service.getCluster(PROJECT, LOCATION, "typed-update");
        assertEquals(List.of("us-central1-a", "us-central1-b"), cluster.getLocations());
        assertEquals("none", cluster.getLoggingService());
        assertEquals("none", cluster.getMonitoringService());
    }

    @Test
    void createClusterWithDuplicateNodePoolNameLeavesNoPartialState() {
        // Regression: an invalid/duplicate entry partway through an explicit nodePools[] list
        // used to leave the cluster and any earlier pools persisted despite the overall create
        // failing, so a retry hit AlreadyExists instead of succeeding.
        assertThrows(GcpException.class, () -> service.createCluster(PROJECT, LOCATION, Map.of(
                "name", "partial-create",
                "nodePools", List.of(
                        Map.of("name", "pool-a"),
                        Map.of("name", "pool-a")))));

        assertThrows(GcpException.class, () -> service.getCluster(PROJECT, LOCATION, "partial-create"));
        assertTrue(service.listNodePools(PROJECT, LOCATION, "partial-create").isEmpty());

        // A retry with a valid spec must succeed — not fail with AlreadyExists against
        // leftover state from the failed attempt.
        StoredOperation op = service.createCluster(PROJECT, LOCATION, Map.of(
                "name", "partial-create",
                "nodePools", List.of(Map.of("name", "pool-a"))));
        assertEquals(OperationType.CREATE_CLUSTER, op.getOperationType());
    }

    @Test
    void startupMigratesNodePoolsEmbeddedByAPreviousVersion() {
        // Regression: clusters persisted by a floci-gcp version before node pools had their own
        // store embedded pools directly on the cluster record. Without migration, upgrading
        // silently drops that data — the new node pool store starts empty and nothing populates
        // it for a pre-existing cluster.
        StoredCluster legacyCluster = new StoredCluster();
        legacyCluster.setName("legacy-cluster");
        legacyCluster.setProject(PROJECT);
        legacyCluster.setLocation(LOCATION);
        legacyCluster.setStatus("RUNNING");
        legacyCluster.setCurrentNodeVersion("1.29.0-gke.1");
        StoredNodePool embeddedPool = new StoredNodePool();
        embeddedPool.setName("default-pool");
        embeddedPool.setStatus("RUNNING");
        legacyCluster.setNodePools(List.of(embeddedPool));

        InMemoryStorage<String, StoredCluster> clusterStore = new InMemoryStorage<>();
        clusterStore.put("projects/" + PROJECT + "/locations/" + LOCATION + "/clusters/legacy-cluster",
                legacyCluster);
        GkeOperationService operationService =
                new GkeOperationService(new InMemoryStorage<String, StoredOperation>(), DEFAULT_PROJECT);
        GkeService migratingService = new GkeService(clusterStore, new InMemoryStorage<String, StoredNodePool>(),
                config, clusterManager, operationService, null);

        migratingService.init();

        List<StoredNodePool> migrated = migratingService.listNodePools(PROJECT, LOCATION, "legacy-cluster");
        assertEquals(1, migrated.size());
        assertEquals("default-pool", migrated.get(0).getName());
        assertEquals(PROJECT, migrated.get(0).getProject());
        assertEquals(LOCATION, migrated.get(0).getLocation());
        assertEquals("legacy-cluster", migrated.get(0).getClusterId());
        assertNotNull(migrated.get(0).getSelfLink());

        // The embedded shape carried only name and status. Version, locations and node count must
        // be derived from the owning cluster, or the standalone node pool API reports null, null
        // and 0, which a refreshing client reads as real drift rather than missing legacy data.
        assertEquals(legacyCluster.getCurrentNodeVersion(), migrated.get(0).getVersion());
        assertEquals(List.of(LOCATION), migrated.get(0).getLocations());
        assertEquals(3, migrated.get(0).getInitialNodeCount());
    }

    @Test
    void readingAClusterDoesNotWriteNodePoolsBackOntoTheStoredRecord() {
        // Review finding: getCluster/listClusters attached pools to the live stored object, so a
        // stale pool snapshot was persisted on the next flush and the startup migration could
        // replay it and resurrect deleted pools. The read path must leave the record untouched.
        InMemoryStorage<String, StoredCluster> clusterStore = new InMemoryStorage<>();
        GkeOperationService operationService =
                new GkeOperationService(new InMemoryStorage<String, StoredOperation>(), DEFAULT_PROJECT);
        GkeService readService = new GkeService(clusterStore,
                new InMemoryStorage<String, StoredNodePool>(), config, clusterManager, operationService, null);
        readService.createCluster(PROJECT, LOCATION, Map.of("name", "read-only"));
        String key = "projects/" + PROJECT + "/locations/" + LOCATION + "/clusters/read-only";

        assertEquals(1, readService.getCluster(PROJECT, LOCATION, "read-only").getNodePools().size(),
                "the returned view still carries its pools");
        assertNull(clusterStore.get(key).orElseThrow().getNodePools(),
                "reading must not attach pools to the persisted record");

        readService.listClusters(PROJECT, LOCATION);
        assertNull(clusterStore.get(key).orElseThrow().getNodePools(),
                "listing must not attach pools to the persisted record either");
    }

    @Test
    void migrationResumesAfterAPartialRunAndDoesNotResurrectDeletedPools() {
        // Review finding: migration skipped a whole cluster once its pool store was non-empty, so
        // a run interrupted partway never finished, and the surviving embedded copy could bring a
        // deleted pool back. Pools migrate individually and the embedded list is cleared once done.
        StoredCluster legacy = new StoredCluster();
        legacy.setName("partial-cluster");
        legacy.setProject(PROJECT);
        legacy.setLocation(LOCATION);
        legacy.setStatus("RUNNING");
        StoredNodePool first = new StoredNodePool();
        first.setName("pool-a");
        StoredNodePool second = new StoredNodePool();
        second.setName("pool-b");
        legacy.setNodePools(List.of(first, second));

        InMemoryStorage<String, StoredCluster> clusterStore = new InMemoryStorage<>();
        String clusterKey = "projects/" + PROJECT + "/locations/" + LOCATION + "/clusters/partial-cluster";
        clusterStore.put(clusterKey, legacy);

        // Simulate a previous run that persisted only pool-a before being interrupted.
        InMemoryStorage<String, StoredNodePool> poolStore = new InMemoryStorage<>();
        StoredNodePool alreadyMigrated = new StoredNodePool();
        alreadyMigrated.setName("pool-a");
        alreadyMigrated.setProject(PROJECT);
        alreadyMigrated.setLocation(LOCATION);
        alreadyMigrated.setClusterId("partial-cluster");
        poolStore.put(clusterKey + "/nodePools/pool-a", alreadyMigrated);

        GkeOperationService operationService =
                new GkeOperationService(new InMemoryStorage<String, StoredOperation>(), DEFAULT_PROJECT);
        GkeService resuming = new GkeService(clusterStore, poolStore, config,
                clusterManager, operationService, null);
        resuming.init();

        List<String> names = resuming.listNodePools(PROJECT, LOCATION, "partial-cluster").stream()
                .map(StoredNodePool::getName).sorted().toList();
        assertEquals(List.of("pool-a", "pool-b"), names, "the interrupted run must finish");
        assertNull(clusterStore.get(clusterKey).orElseThrow().getNodePools(),
                "a migrated cluster must stop carrying embedded pools");

        // A pool deleted after migration must stay deleted across a restart.
        resuming.deleteNodePool(PROJECT, LOCATION, "partial-cluster", "pool-b");
        GkeService restarted = new GkeService(clusterStore, poolStore, config,
                clusterManager, operationService, null);
        restarted.init();

        assertEquals(List.of("pool-a"),
                restarted.listNodePools(PROJECT, LOCATION, "partial-cluster").stream()
                        .map(StoredNodePool::getName).toList(),
                "a deleted pool must not be resurrected by the embedded copy");
    }

    @Test
    void aPoolCreatedAfterANodeVersionUpdateInheritsTheClusterVersion() {
        // Review finding: a new pool defaulted its version to the build-time constant, so once a
        // cluster had been moved off it by desiredNodeVersion, the next pool created without an
        // explicit version came back on the old version while the cluster and its existing pools
        // reported the new one.
        service.createCluster(PROJECT, LOCATION, Map.of("name", "inherit-cluster"));
        service.updateCluster(PROJECT, LOCATION, "inherit-cluster",
                Map.of("desiredNodeVersion", "1.32.0-gke.7"));

        service.createNodePool(PROJECT, LOCATION, "inherit-cluster", Map.of("name", "later-pool"));

        StoredNodePool created = service.getNodePool(PROJECT, LOCATION, "inherit-cluster", "later-pool");
        assertEquals("1.32.0-gke.7", created.getVersion());

        // An explicit version on the request still wins.
        service.createNodePool(PROJECT, LOCATION, "inherit-cluster",
                Map.of("name", "pinned-pool", "version", "1.30.1-gke.2"));
        assertEquals("1.30.1-gke.2",
                service.getNodePool(PROJECT, LOCATION, "inherit-cluster", "pinned-pool").getVersion());
    }

    @Test
    void desiredNodeVersionUpdatesTheSolePoolWhenNoPoolIdIsGiven() {
        // desiredNodePoolId is only mandatory once a cluster has more than one pool, so a
        // single-pool cluster must still upgrade without it. The pool carries its own version and
        // GetNodePool reads it from the pool store, so moving only the cluster aggregate would
        // leave the pool reporting the old version to reconciliation clients.
        service.createCluster(PROJECT, LOCATION, Map.of("name", "version-cluster"));

        service.updateCluster(PROJECT, LOCATION, "version-cluster",
                Map.of("desiredNodeVersion", "1.31.5-gke.1"));

        assertEquals("1.31.5-gke.1",
                service.getCluster(PROJECT, LOCATION, "version-cluster").getCurrentNodeVersion());
        for (StoredNodePool pool : service.listNodePools(PROJECT, LOCATION, "version-cluster")) {
            assertEquals("1.31.5-gke.1", pool.getVersion(),
                    "node pool " + pool.getName() + " must report the requested version");
        }
    }

    @Test
    void desiredNodeVersionUpgradesOnlyThePoolNamedByDesiredNodePoolId() {
        // Review finding: desired_node_version targets the pool named by desired_node_pool_id.
        // Terraform's google_container_cluster sends desiredNodePoolId: "default-pool", so
        // upgrading every pool moved the versions of the standalone google_container_node_pool
        // resources nobody asked to touch, which reads as drift on the next plan.
        service.createCluster(PROJECT, LOCATION, Map.of(
                "name", "targeted-cluster",
                "nodePools", List.of(
                        Map.of("name", "default-pool", "version", "1.30.0-gke.1"),
                        Map.of("name", "workers", "version", "1.30.0-gke.1"))));

        service.updateCluster(PROJECT, LOCATION, "targeted-cluster", Map.of(
                "desiredNodePoolId", "default-pool",
                "desiredNodeVersion", "1.31.5-gke.1"));

        assertEquals("1.31.5-gke.1",
                service.getNodePool(PROJECT, LOCATION, "targeted-cluster", "default-pool").getVersion());
        assertEquals("1.30.0-gke.1",
                service.getNodePool(PROJECT, LOCATION, "targeted-cluster", "workers").getVersion(),
                "a pool the request did not name must keep its version");
    }

    @Test
    void desiredNodeVersionNeedsAPoolIdOnceThereIsMoreThanOnePool() {
        service.createCluster(PROJECT, LOCATION, Map.of(
                "name", "ambiguous-cluster",
                "nodePools", List.of(
                        Map.of("name", "default-pool", "version", "1.30.0-gke.1"),
                        Map.of("name", "workers", "version", "1.30.0-gke.1"))));

        GcpException thrown = assertThrows(GcpException.class,
                () -> service.updateCluster(PROJECT, LOCATION, "ambiguous-cluster",
                        Map.of("desiredNodeVersion", "1.31.5-gke.1")));
        assertEquals(400, thrown.getHttpStatus(),
                "an ambiguous target is a bad request, not a silent upgrade of every pool");

        // The rejection must not have half-applied. The target is resolved before anything is
        // assigned, so neither the cluster aggregate nor any pool moved.
        assertNotEquals("1.31.5-gke.1",
                service.getCluster(PROJECT, LOCATION, "ambiguous-cluster").getCurrentNodeVersion());
        for (StoredNodePool pool : service.listNodePools(PROJECT, LOCATION, "ambiguous-cluster")) {
            assertEquals("1.30.0-gke.1", pool.getVersion(),
                    "node pool " + pool.getName() + " must be untouched by a rejected update");
        }
    }

    @Test
    void desiredNodePoolIdMustNameAnExistingPool() {
        service.createCluster(PROJECT, LOCATION, Map.of("name", "unknown-target"));

        GcpException thrown = assertThrows(GcpException.class,
                () -> service.updateCluster(PROJECT, LOCATION, "unknown-target", Map.of(
                        "desiredNodePoolId", "no-such-pool",
                        "desiredNodeVersion", "1.31.5-gke.1")));
        assertEquals(404, thrown.getHttpStatus());
    }

    @Test
    void desiredNodePoolIdDoesNotLeakIntoClusterState() {
        // desiredNodePoolId routes the request; it is not Cluster state. Left in the generic
        // desired* merge it would land in extraConfig and be serialized as a `nodePoolId` field
        // the Cluster resource does not have — and Terraform sends it on every cluster update.
        service.createCluster(PROJECT, LOCATION, Map.of("name", "no-leak"));

        service.updateCluster(PROJECT, LOCATION, "no-leak", Map.of(
                "desiredNodePoolId", "default-pool",
                "desiredNodeVersion", "1.31.5-gke.1"));

        assertNull(service.getCluster(PROJECT, LOCATION, "no-leak").getExtraConfig().get("nodePoolId"));
    }

    @Test
    void updateClusterResolvesDesiredMasterVersionAliases() {
        // gcloud `container clusters upgrade C --master` sends desiredMasterVersion "-" when no
        // --cluster-version is given; stored verbatim, the cluster then reported version "-".
        service.createCluster(PROJECT, LOCATION, Map.of("name", "master-alias",
                "initialClusterVersion", "1.29.0-gke.1"));
        String advertised = (String) service.getServerConfig().get("defaultClusterVersion");

        service.updateCluster(PROJECT, LOCATION, "master-alias", Map.of("desiredMasterVersion", "-"));
        assertEquals(advertised, service.getCluster(PROJECT, LOCATION, "master-alias").getCurrentMasterVersion());

        service.updateCluster(PROJECT, LOCATION, "master-alias", Map.of("desiredMasterVersion", "1.29.0-gke.1"));
        service.updateCluster(PROJECT, LOCATION, "master-alias", Map.of("desiredMasterVersion", "latest"));
        assertEquals(advertised, service.getCluster(PROJECT, LOCATION, "master-alias").getCurrentMasterVersion());

        // An explicit version is still stored verbatim, and node versions do not move with the master.
        service.updateCluster(PROJECT, LOCATION, "master-alias", Map.of("desiredMasterVersion", "1.31.5-gke.1"));
        StoredCluster cluster = service.getCluster(PROJECT, LOCATION, "master-alias");
        assertEquals("1.31.5-gke.1", cluster.getCurrentMasterVersion());
        assertEquals("1.29.0-gke.1", cluster.getCurrentNodeVersion());
    }

    @Test
    void updateClusterRejectsNonStringVersionFieldsWithoutTouchingTheCluster() {
        // #232: both fields were read with a raw cast, so a well-formed body carrying the wrong
        // type escaped as an unmapped ClassCastException (a 500) instead of the 400 every other
        // malformed request gets. Terraform sends desiredMasterVersion on cluster updates.
        // An older explicit version, so "latest" would visibly move the node version if applied.
        service.createCluster(PROJECT, LOCATION, Map.of("name", "typed-update", "initialClusterVersion", "1.29.0-gke.1"));
        StoredCluster before = service.getCluster(PROJECT, LOCATION, "typed-update");
        String masterBefore = before.getCurrentMasterVersion();
        String nodeBefore = before.getCurrentNodeVersion();
        String etagBefore = before.getEtag();
        String poolEtagBefore = service.getNodePool(PROJECT, LOCATION, "typed-update", "default-pool").getEtag();

        for (Map<String, Object> update : List.<Map<String, Object>>of(
                Map.of("desiredMasterVersion", 123),
                Map.of("desiredNodeVersion", 123),
                Map.of("desiredNodeVersion", Map.of("v", "1")),
                Map.of("desiredNodeVersion", "latest", "desiredNodePoolId", 7),
                // A valid node version beside a bad master field: nothing may be applied.
                Map.of("desiredNodeVersion", "latest", "desiredMasterVersion", 123),
                // Same when the master value is a string the resolver rejects.
                Map.of("desiredNodeVersion", "latest", "desiredMasterVersion", "1"),
                // The two service fields in the same method, read before anything is applied.
                Map.of("desiredLoggingService", 7),
                Map.of("desiredNodeVersion", "latest", "desiredMonitoringService", Map.of("x", 1)))) {
            GcpException error = assertThrows(GcpException.class,
                    () -> service.updateCluster(PROJECT, LOCATION, "typed-update", update), update.toString());
            assertEquals(400, error.getHttpStatus(), update.toString());
            String field = update.keySet().stream().filter(k -> !(update.get(k) instanceof String)).findFirst().orElse(null);
            if (field != null) {
                assertEquals(field + " must be a string", error.getMessage());
            }
        }

        StoredCluster after = service.getCluster(PROJECT, LOCATION, "typed-update");
        assertEquals(masterBefore, after.getCurrentMasterVersion());
        assertEquals(nodeBefore, after.getCurrentNodeVersion());
        assertEquals(etagBefore, after.getEtag());
        StoredNodePool pool = service.getNodePool(PROJECT, LOCATION, "typed-update", "default-pool");
        assertEquals(nodeBefore, pool.getVersion());
        assertEquals(poolEtagBefore, pool.getEtag());

        // Blank is unset in proto3 JSON: a no-op, not a version to resolve.
        service.updateCluster(PROJECT, LOCATION, "typed-update", Map.of("desiredMasterVersion", ""));
        assertEquals(masterBefore, service.getCluster(PROJECT, LOCATION, "typed-update").getCurrentMasterVersion());
    }

    @Test
    void updateClusterResolvesDesiredNodeVersionAliasesAgainstTheMaster() {
        // desired_node_version documents the same aliases as the master field, except that "-"
        // "picks the Kubernetes master version": the cluster's control plane, not the server default.
        service.createCluster(PROJECT, LOCATION, Map.of("name", "node-alias",
                "initialClusterVersion", "1.29.0-gke.1"));
        String advertised = (String) service.getServerConfig().get("defaultClusterVersion");
        assertNotEquals(advertised, "1.29.0-gke.1");

        service.updateCluster(PROJECT, LOCATION, "node-alias", Map.of("desiredNodeVersion", "latest"));
        assertEquals(advertised, service.getCluster(PROJECT, LOCATION, "node-alias").getCurrentNodeVersion());
        assertEquals(advertised, service.getNodePool(PROJECT, LOCATION, "node-alias", "default-pool").getVersion());

        service.updateCluster(PROJECT, LOCATION, "node-alias", Map.of("desiredNodeVersion", "-"));
        StoredCluster cluster = service.getCluster(PROJECT, LOCATION, "node-alias");
        assertEquals("1.29.0-gke.1", cluster.getCurrentMasterVersion());
        assertEquals("1.29.0-gke.1", cluster.getCurrentNodeVersion());
        assertEquals("1.29.0-gke.1", service.getNodePool(PROJECT, LOCATION, "node-alias", "default-pool").getVersion());
    }

    @Test
    void startupRefreshesAggregatesPersistedByEarlierBuilds() {
        // A cluster written by a build that never recomputed the aggregate: the pool moved on to
        // the default version through UpdateNodePool, the cluster still says 1.29.0-gke.1.
        String clusterName = "projects/" + PROJECT + "/locations/" + LOCATION + "/clusters/stale";
        StoredCluster stale = new StoredCluster();
        stale.setName("stale");
        stale.setProject(PROJECT);
        stale.setLocation(LOCATION);
        stale.setCurrentMasterVersion("1.29.0-gke.1");
        stale.setCurrentNodeVersion("1.29.0-gke.1");
        InMemoryStorage<String, StoredCluster> clusterStore = new InMemoryStorage<>();
        clusterStore.put(clusterName, stale);
        InMemoryStorage<String, StoredNodePool> poolStore = new InMemoryStorage<>();
        for (String[] pool : new String[][] {{"default-pool", "1.30.5-gke.1014001"}, {"workers", "1.30.1-gke.7"}}) {
            StoredNodePool p = new StoredNodePool();
            p.setName(pool[0]);
            p.setProject(PROJECT);
            p.setLocation(LOCATION);
            p.setClusterId("stale");
            p.setVersion(pool[1]);
            poolStore.put(clusterName + "/nodePools/" + pool[0], p);
        }
        GkeService restarted = new GkeService(clusterStore, poolStore, config, clusterManager,
                new GkeOperationService(new InMemoryStorage<String, StoredOperation>(), DEFAULT_PROJECT), null);

        restarted.init();

        assertEquals("1.30.1-gke.7", restarted.getCluster(PROJECT, LOCATION, "stale").getCurrentNodeVersion());
    }

    @Test
    void updateNodePoolMovesTheClusterNodeVersionAggregate() {
        // #233: only createCluster and UpdateCluster wrote currentNodeVersion, so a pool upgraded
        // through UpdateNodePool left the cluster reporting the version no pool ran any more.
        service.createCluster(PROJECT, LOCATION, Map.of("name", "agg", "initialClusterVersion", "1.29.0-gke.1"));
        String advertised = (String) service.getServerConfig().get("defaultClusterVersion");
        assertEquals("1.29.0-gke.1", service.getCluster(PROJECT, LOCATION, "agg").getCurrentNodeVersion());

        service.updateNodePool(PROJECT, LOCATION, "agg", "default-pool", Map.of("nodeVersion", "latest"));

        assertEquals(advertised, service.getNodePool(PROJECT, LOCATION, "agg", "default-pool").getVersion());
        assertEquals(advertised, service.getCluster(PROJECT, LOCATION, "agg").getCurrentNodeVersion());
    }

    @Test
    void currentNodeVersionIsTheMinimumAcrossPools() {
        // Two pools created below the master version: the aggregate follows the pools, not the master.
        service.createCluster(PROJECT, LOCATION, Map.of("name", "min-agg", "nodePools", List.of(
                Map.of("name", "default-pool", "version", "1.30.0-gke.1"),
                Map.of("name", "workers", "version", "1.30.0-gke.1"))));
        assertEquals("1.30.0-gke.1", service.getCluster(PROJECT, LOCATION, "min-agg").getCurrentNodeVersion());

        // One pool upgraded: the aggregate stays on the pool still behind (minimum, not last write).
        service.updateNodePool(PROJECT, LOCATION, "min-agg", "workers", Map.of("nodeVersion", "1.31.5-gke.1"));
        assertEquals("1.30.0-gke.1", service.getCluster(PROJECT, LOCATION, "min-agg").getCurrentNodeVersion());
        // Same through UpdateCluster targeting the other pool: both pools now at 1.31.5, so it moves.
        service.updateCluster(PROJECT, LOCATION, "min-agg",
                Map.of("desiredNodeVersion", "1.31.5-gke.1", "desiredNodePoolId", "default-pool"));
        assertEquals("1.31.5-gke.1", service.getCluster(PROJECT, LOCATION, "min-agg").getCurrentNodeVersion());

        // A new pool on an older version lowers it; "1.9" is a string comparison trap ("1.9" > "1.31").
        service.createNodePool(PROJECT, LOCATION, "min-agg", Map.of("name", "legacy", "version", "1.9.0-gke.1"));
        assertEquals("1.9.0-gke.1", service.getCluster(PROJECT, LOCATION, "min-agg").getCurrentNodeVersion());
        // Deleting that pool raises it again.
        service.deleteNodePool(PROJECT, LOCATION, "min-agg", "legacy");
        assertEquals("1.31.5-gke.1", service.getCluster(PROJECT, LOCATION, "min-agg").getCurrentNodeVersion());
        // Deleting every pool: nothing to aggregate, the cluster keeps what it reports.
        service.deleteNodePool(PROJECT, LOCATION, "min-agg", "workers");
        service.deleteNodePool(PROJECT, LOCATION, "min-agg", "default-pool");
        assertEquals("1.31.5-gke.1", service.getCluster(PROJECT, LOCATION, "min-agg").getCurrentNodeVersion());
    }

    @Test
    void updateClusterRejectsMalformedVersionsWithoutTouchingTheCluster() {
        service.createCluster(PROJECT, LOCATION, Map.of("name", "version-shape",
                "initialClusterVersion", "1.29.0-gke.1"));
        StoredCluster before = service.getCluster(PROJECT, LOCATION, "version-shape");
        StoredNodePool poolBefore = service.getNodePool(PROJECT, LOCATION, "version-shape", "default-pool");
        String nodeVersionBefore = before.getCurrentNodeVersion();
        String masterVersionBefore = before.getCurrentMasterVersion();
        String clusterEtagBefore = before.getEtag();
        String poolVersionBefore = poolBefore.getVersion();
        String poolEtagBefore = poolBefore.getEtag();

        for (String field : List.of("desiredNodeVersion", "desiredMasterVersion")) {
            GcpException thrown = assertThrows(GcpException.class,
                    () -> service.updateCluster(PROJECT, LOCATION, "version-shape", Map.of(field, 123)));
            assertEquals(400, thrown.getHttpStatus());
            assertEquals(field + " must be a string", thrown.getMessage());
        }

        GcpException combined = assertThrows(GcpException.class,
                () -> service.updateCluster(PROJECT, LOCATION, "version-shape", Map.of(
                        "desiredNodeVersion", "1.30.0-gke.1",
                        "desiredMasterVersion", 123)));
        assertEquals("desiredMasterVersion must be a string", combined.getMessage());

        StoredCluster after = service.getCluster(PROJECT, LOCATION, "version-shape");
        StoredNodePool poolAfter = service.getNodePool(PROJECT, LOCATION, "version-shape", "default-pool");
        assertEquals(nodeVersionBefore, after.getCurrentNodeVersion());
        assertEquals(masterVersionBefore, after.getCurrentMasterVersion());
        assertEquals(clusterEtagBefore, after.getEtag());
        assertEquals(poolVersionBefore, poolAfter.getVersion());
        assertEquals(poolEtagBefore, poolAfter.getEtag());
    }

    @Test
    void updateClusterTreatsBlankVersionsAsUnset() {
        service.createCluster(PROJECT, LOCATION, Map.of("name", "blank-version",
                "initialClusterVersion", "1.29.0-gke.1"));

        for (String field : List.of("desiredNodeVersion", "desiredMasterVersion")) {
            service.updateCluster(PROJECT, LOCATION, "blank-version", Map.of(field, ""));
        }

        StoredCluster cluster = service.getCluster(PROJECT, LOCATION, "blank-version");
        assertEquals("1.29.0-gke.1", cluster.getCurrentMasterVersion());
        assertEquals("1.29.0-gke.1", cluster.getCurrentNodeVersion());
        assertEquals("1.29.0-gke.1",
                service.getNodePool(PROJECT, LOCATION, "blank-version", "default-pool").getVersion());
    }

    @Test
    void updateNodePoolResolvesNodeVersionAliasesAgainstTheMaster() {
        // UpdateNodePoolRequest.node_version documents the same aliases as desired_node_version
        // (#229): stored verbatim, GetNodePool reported "latest" or "-" as the pool's version.
        service.createCluster(PROJECT, LOCATION, Map.of("name", "pool-alias",
                "initialClusterVersion", "1.29.0-gke.1"));
        String advertised = (String) service.getServerConfig().get("defaultClusterVersion");
        assertNotEquals(advertised, "1.29.0-gke.1");

        service.updateNodePool(PROJECT, LOCATION, "pool-alias", "default-pool", Map.of("nodeVersion", "latest"));
        assertEquals(advertised, service.getNodePool(PROJECT, LOCATION, "pool-alias", "default-pool").getVersion());

        // "-" picks the cluster's master version, not the server default.
        service.updateNodePool(PROJECT, LOCATION, "pool-alias", "default-pool", Map.of("nodeVersion", "-"));
        assertEquals("1.29.0-gke.1", service.getNodePool(PROJECT, LOCATION, "pool-alias", "default-pool").getVersion());

        // A 1.X alias that matches the advertised version resolves to it; one that matches
        // nothing is rejected and leaves the pool alone (#231).
        String advertisedMinor = advertised.substring(0, advertised.indexOf('.', advertised.indexOf('.') + 1));
        service.updateNodePool(PROJECT, LOCATION, "pool-alias", "default-pool", Map.of("nodeVersion", advertisedMinor));
        assertEquals(advertised, service.getNodePool(PROJECT, LOCATION, "pool-alias", "default-pool").getVersion());
        assertEquals(400, assertThrows(GcpException.class, () -> service.updateNodePool(
                PROJECT, LOCATION, "pool-alias", "default-pool", Map.of("nodeVersion", "1.27"))).getHttpStatus());
        assertEquals(advertised, service.getNodePool(PROJECT, LOCATION, "pool-alias", "default-pool").getVersion());

        // Only upgradeSettings: the version is left alone, as before.
        service.updateNodePool(PROJECT, LOCATION, "pool-alias", "default-pool",
                Map.of("upgradeSettings", Map.of("maxSurge", 2)));
        assertEquals(advertised, service.getNodePool(PROJECT, LOCATION, "pool-alias", "default-pool").getVersion());
    }

    @Test
    void unmatchedVersionAliasesAreRejectedOnEveryVersionField() {
        // #231: "1.X" picks the highest valid version under that prefix. The emulator advertises
        // exactly one valid version, so an alias outside it has nothing to pick and used to be
        // stored verbatim, leaving a pool or cluster on a version getServerConfig() calls invalid.
        service.createCluster(PROJECT, LOCATION, Map.of("name", "unmatched"));
        StoredCluster before = service.getCluster(PROJECT, LOCATION, "unmatched");
        String masterBefore = before.getCurrentMasterVersion();
        String nodeBefore = before.getCurrentNodeVersion();
        String poolBefore = service.getNodePool(PROJECT, LOCATION, "unmatched", "default-pool").getVersion();
        String advertised = (String) service.getServerConfig().get("defaultClusterVersion");
        assertTrue(((List<?>) service.getServerConfig().get("validNodeVersions")).contains(advertised));

        for (String alias : List.of("1.27", "1.27.3", "2.0")) {
            GcpException master = assertThrows(GcpException.class,
                    () -> service.updateMaster(PROJECT, LOCATION, "unmatched", Map.of("masterVersion", alias)), alias);
            assertEquals(400, master.getHttpStatus());
            assertTrue(master.getMessage().startsWith("Invalid masterVersion \"" + alias + "\""), master.getMessage());
            assertTrue(master.getMessage().contains(advertised), "the rejection names what is valid: " + master.getMessage());

            GcpException desiredMaster = assertThrows(GcpException.class, () -> service.updateCluster(
                    PROJECT, LOCATION, "unmatched", Map.of("desiredMasterVersion", alias)), alias);
            assertTrue(desiredMaster.getMessage().startsWith("Invalid desiredMasterVersion \"" + alias + "\""));

            GcpException desiredNode = assertThrows(GcpException.class, () -> service.updateCluster(
                    PROJECT, LOCATION, "unmatched", Map.of("desiredNodeVersion", alias)), alias);
            assertTrue(desiredNode.getMessage().startsWith("Invalid desiredNodeVersion \"" + alias + "\""));

            GcpException node = assertThrows(GcpException.class, () -> service.updateNodePool(
                    PROJECT, LOCATION, "unmatched", "default-pool", Map.of("nodeVersion", alias)), alias);
            assertTrue(node.getMessage().startsWith("Invalid nodeVersion \"" + alias + "\""));
        }

        StoredCluster after = service.getCluster(PROJECT, LOCATION, "unmatched");
        assertEquals(masterBefore, after.getCurrentMasterVersion());
        assertEquals(nodeBefore, after.getCurrentNodeVersion());
        assertEquals(poolBefore, service.getNodePool(PROJECT, LOCATION, "unmatched", "default-pool").getVersion());

        // An explicit 1.X.Y-gke.N outside the advertised one is still kept verbatim: a pin, not an alias.
        service.updateNodePool(PROJECT, LOCATION, "unmatched", "default-pool", Map.of("nodeVersion", "1.27.3-gke.100"));
        assertEquals("1.27.3-gke.100", service.getNodePool(PROJECT, LOCATION, "unmatched", "default-pool").getVersion());
    }

    @Test
    void updateNodePoolRejectsInvalidVersionsWithoutTouchingThePool() {
        service.createCluster(PROJECT, LOCATION, Map.of("name", "pool-shape"));
        // Copies, not the stored object: the in-memory store hands back the live reference.
        StoredNodePool before = service.getNodePool(PROJECT, LOCATION, "pool-shape", "default-pool");
        String versionBefore = before.getVersion();
        String etagBefore = before.getEtag();

        // A bare major is a character prefix of the advertised version but not a documented
        // spelling, and a non-string used to escape as an unmapped ClassCastException (a 500).
        GcpException bareMajor = assertThrows(GcpException.class,
                () -> service.updateNodePool(PROJECT, LOCATION, "pool-shape", "default-pool", Map.of("nodeVersion", "1")));
        assertEquals(400, bareMajor.getHttpStatus());
        assertTrue(bareMajor.getMessage().startsWith("Invalid nodeVersion \"1\""), bareMajor.getMessage());
        GcpException notAString = assertThrows(GcpException.class,
                () -> service.updateNodePool(PROJECT, LOCATION, "pool-shape", "default-pool", Map.of("nodeVersion", 123)));
        assertEquals(400, notAString.getHttpStatus());

        StoredNodePool after = service.getNodePool(PROJECT, LOCATION, "pool-shape", "default-pool");
        assertEquals(versionBefore, after.getVersion());
        assertEquals(etagBefore, after.getEtag());
    }

    @Test
    void invalidVersionErrorsNameTheFieldThatCarriedThem() {
        // Review follow-up on #198: the three version fields share one resolver, and a bad
        // desiredNodeVersion used to come back as 'Invalid master version ...'.
        service.createCluster(PROJECT, LOCATION, Map.of("name", "field-name"));

        GcpException master = assertThrows(GcpException.class,
                () -> service.updateMaster(PROJECT, LOCATION, "field-name", Map.of("masterVersion", "banana")));
        assertTrue(master.getMessage().startsWith("Invalid masterVersion \"banana\""), master.getMessage());

        GcpException desiredMaster = assertThrows(GcpException.class,
                () -> service.updateCluster(PROJECT, LOCATION, "field-name", Map.of("desiredMasterVersion", "banana")));
        assertTrue(desiredMaster.getMessage().startsWith("Invalid desiredMasterVersion \"banana\""),
                desiredMaster.getMessage());

        GcpException desiredNode = assertThrows(GcpException.class,
                () -> service.updateCluster(PROJECT, LOCATION, "field-name", Map.of("desiredNodeVersion", "banana")));
        assertTrue(desiredNode.getMessage().startsWith("Invalid desiredNodeVersion \"banana\""),
                desiredNode.getMessage());
        assertEquals(400, desiredNode.getHttpStatus());
    }

    @Test
    void updateClusterMergesDesiredFieldsIntoExtraConfig() {
        service.createCluster(PROJECT, LOCATION, Map.of("name", "updatable"));

        StoredOperation op = service.updateCluster(PROJECT, LOCATION, "updatable", Map.of(
                "desiredNodeVersion", "1.31.0-gke.1",
                "desiredAddonsConfig", Map.of("httpLoadBalancing", Map.of("disabled", true))));

        assertEquals(OperationType.UPDATE_CLUSTER, op.getOperationType());
        StoredCluster cluster = service.getCluster(PROJECT, LOCATION, "updatable");
        assertEquals("1.31.0-gke.1", cluster.getCurrentNodeVersion());
        assertNotNull(cluster.getExtraConfig().get("addonsConfig"));
    }
}
