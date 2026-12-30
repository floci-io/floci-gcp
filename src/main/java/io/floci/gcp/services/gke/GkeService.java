package io.floci.gcp.services.gke;

import io.floci.core.docker.ContainerTeardown;
import io.floci.core.lifecycle.Resettable;
import io.floci.core.storage.StorageBackend;
import io.floci.core.storage.StorageFactory;
import io.floci.gcp.config.EmulatorConfig;
import io.floci.gcp.core.common.GcpException;
import io.floci.gcp.core.common.LocationCatalog;
import io.floci.gcp.core.common.ServiceDescriptor;
import io.floci.gcp.core.common.ServiceProtocol;
import io.floci.gcp.core.common.ServiceRegistry;
import io.floci.gcp.services.gke.model.StoredCluster;
import io.floci.gcp.services.gke.model.StoredNodePool;
import io.floci.gcp.services.gke.operations.GkeOperationService;
import io.floci.gcp.services.gke.operations.OperationType;
import io.floci.gcp.services.gke.operations.StoredOperation;
import io.grpc.Status;
import io.quarkus.runtime.StartupEvent;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.type.TypeReference;

import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

@ApplicationScoped
public class GkeService implements ContainerTeardown, Resettable {

    private static final Logger LOG = Logger.getLogger(GkeService.class);

    private static final String DEFAULT_MASTER_VERSION = "1.30.5-gke.1014001";
    private static final String DEFAULT_NODE_POOL_NAME = "default-pool";
    private static final Pattern VALID_CLUSTER_NAME =
            Pattern.compile("^[a-z](?:[a-z0-9-]{0,38}[a-z0-9])?$");
    /** {@code 1.X} / {@code 1.X.Y}: the two prefix aliases a version field documents. */
    private static final Pattern VERSION_PREFIX_ALIAS = Pattern.compile("^\\d+\\.\\d+(?:\\.\\d+)?$");
    /** {@code 1.X.Y-gke.N}: an explicit GKE version. */
    private static final Pattern EXPLICIT_VERSION = Pattern.compile("^\\d+\\.\\d+\\.\\d+-gke\\.\\d+$");
    private static final Pattern VALID_NODE_POOL_NAME =
            Pattern.compile("^[a-z](?:[a-z0-9-]{0,38}[a-z0-9])?$");
    /** How long a k3s control plane may stay {@code PROVISIONING} before its create fails. It
     * counts from {@code createTime}, so it also covers pulling the image on a first start. */
    static final Duration STARTUP_TIMEOUT = Duration.ofMinutes(10);

    /** Cluster-level fields with dedicated typed storage — everything else in a create/update
     * body is stored verbatim under {@link StoredCluster#getExtraConfig()}. */
    private static final List<String> TYPED_CLUSTER_FIELDS = List.of(
            "name", "description", "initialClusterVersion", "network", "subnetwork",
            "clusterIpv4Cidr", "locations", "resourceLabels", "loggingService", "monitoringService",
            "nodePools", "initialNodeCount", "nodeConfig");

    private final StorageBackend<String, StoredCluster> clusterStore;
    private final StorageBackend<String, StoredNodePool> nodePoolStore;
    private final EmulatorConfig config;
    private final GkeClusterManager clusterManager;
    private final GkeOperationService operationService;
    private final ServiceRegistry serviceRegistry;
    private final LocationCatalog locations;
    /** Serializes the writes that settle a cluster's lifecycle (storing a new cluster, deleting
     * one, and the readiness poller's outcome) so a pass that read an older record never writes
     * over a deleted or recreated one. Never held across Docker calls. */
    private final Object lifecycleLock = new Object();
    /** One lock per cluster keeps its node reconciliation apart from the delete, reset and shutdown that remove its
     * containers, so no agent starts for a cluster that is going away. Taken before {@link #lifecycleLock}. */
    private final Map<String, Object> nodeLocks = new ConcurrentHashMap<>();
    /** Clusters whose containers are being removed: a pass that holds their lock starts no more agents. */
    private final Set<String> tearingDown = ConcurrentHashMap.newKeySet();
    /** Apart from the poller: starting agents takes seconds, which would hold up the create operations. */
    private final ScheduledExecutorService nodeReconciler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "gke-node-reconciler");
        t.setDaemon(true);
        return t;
    });
    /** Create operations whose cluster has an unreadable {@code createTime}, already logged once. */
    private final Set<String> unreadableCreateTimes = ConcurrentHashMap.newKeySet();
    private final ScheduledExecutorService poller = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "gke-readiness-poller");
        t.setDaemon(true);
        return t;
    });

    @Inject
    public GkeService(StorageFactory storageFactory,
                      EmulatorConfig config,
                      GkeClusterManager clusterManager,
                      GkeOperationService operationService,
                      ServiceRegistry serviceRegistry,
                      LocationCatalog locations) {
        this(storageFactory.createGlobal("gke", "gke-clusters.json",
                        new TypeReference<Map<String, StoredCluster>>() {
                        }),
                storageFactory.createGlobal("gke", "gke-node-pools.json",
                        new TypeReference<Map<String, StoredNodePool>>() {
                        }),
                config, clusterManager, operationService, serviceRegistry, locations);
    }

    GkeService(StorageBackend<String, StoredCluster> clusterStore,
               StorageBackend<String, StoredNodePool> nodePoolStore,
               EmulatorConfig config,
               GkeClusterManager clusterManager,
               GkeOperationService operationService,
               ServiceRegistry serviceRegistry) {
        this(clusterStore, nodePoolStore, config, clusterManager, operationService, serviceRegistry,
                LocationCatalog.lenient());
    }

    GkeService(StorageBackend<String, StoredCluster> clusterStore,
               StorageBackend<String, StoredNodePool> nodePoolStore,
               EmulatorConfig config,
               GkeClusterManager clusterManager,
               GkeOperationService operationService,
               ServiceRegistry serviceRegistry,
               LocationCatalog locations) {
        this.locations = locations;
        this.clusterStore = clusterStore;
        this.nodePoolStore = nodePoolStore;
        this.config = config;
        this.clusterManager = clusterManager;
        this.operationService = operationService;
        this.serviceRegistry = serviceRegistry;
    }

    void onStart(@Observes StartupEvent ev) {
        serviceRegistry.register(ServiceDescriptor.builder("gke")
                .enabled(config.services().gke().enabled())
                .storageKey("gke")
                .protocol(ServiceProtocol.REST)
                .hostToken("container")
                .pathPrefix("/container")
                .apiVersions("v1", "v1beta1")
                .resourceClasses(KubernetesController.class, KubernetesProjectController.class)
                .api("container.googleapis.com", "Kubernetes Engine API")
                .build());
    }

    @PostConstruct
    public void init() {
        migrateEmbeddedNodePools();
        refreshPersistedNodeVersionAggregates();
        if (!mock()) {
            poller.scheduleAtFixedRate(this::pollReadiness, 2, 3, TimeUnit.SECONDS);
            // The first pass also repairs the nodes of clusters whose containers kept running across a restart.
            nodeReconciler.scheduleWithFixedDelay(this::reconcileNodes, 2, 30, TimeUnit.SECONDS);
        }
    }

    /** Clusters persisted by a floci-gcp version before node pools had their own store embedded
     * their pools directly on the cluster record (just {@code name}/{@code status}, nothing
     * else). Without this, those pools would simply vanish after an upgrade — the node pool
     * store starts empty and nothing would ever populate it for a pre-existing cluster. Backfills
     * the fields the embedded shape never had — project/location/clusterId/selfLink/etag/status,
     * plus version/locations/initialNodeCount derived from the owning cluster — moves each pool
     * into the node pool store, then clears the embedded list so the cluster records that it has
     * been migrated. Idempotent and resumable: pools already present in the store are skipped
     * individually, so an interrupted run finishes on the next startup, and a pool deleted after
     * migration is not resurrected. */
    private void migrateEmbeddedNodePools() {
        for (StoredCluster cluster : clusterStore.scan(k -> true)) {
            List<StoredNodePool> embedded = cluster.getNodePools();
            if (embedded == null || embedded.isEmpty()) {
                continue;
            }
            int migrated = 0;
            for (StoredNodePool pool : embedded) {
                if (pool.getName() == null || pool.getName().isBlank()) {
                    continue;
                }
                String poolKey = nodePoolKey(
                        cluster.getProject(), cluster.getLocation(), cluster.getName(), pool.getName());
                if (nodePoolStore.get(poolKey).isPresent()) {
                    continue;
                }
                pool.setProject(cluster.getProject());
                pool.setLocation(cluster.getLocation());
                pool.setClusterId(cluster.getName());
                if (pool.getSelfLink() == null) {
                    pool.setSelfLink(nodePoolSelfLink(
                            cluster.getProject(), cluster.getLocation(), cluster.getName(), pool.getName()));
                }
                if (pool.getEtag() == null) {
                    pool.setEtag(newFingerprint());
                }
                if (pool.getStatus() == null) {
                    pool.setStatus("RUNNING");
                }
                if (pool.getInstanceGroupUrls() == null) {
                    pool.setInstanceGroupUrls(List.of());
                }
                if (pool.getConditions() == null) {
                    pool.setConditions(List.of());
                }
                // The embedded shape carried only name and status, so version, locations and
                // initialNodeCount arrive unset. Left alone they would surface through the
                // standalone node pool API as null, null and 0, which reads to a refreshing
                // client as real drift rather than as missing legacy data. Derive them from the
                // owning cluster, which is where a pool created today gets them from anyway.
                if (pool.getVersion() == null) {
                    pool.setVersion(cluster.getCurrentNodeVersion() != null
                            ? cluster.getCurrentNodeVersion() : DEFAULT_MASTER_VERSION);
                }
                if (pool.getLocations() == null || pool.getLocations().isEmpty()) {
                    pool.setLocations(cluster.getLocations() != null && !cluster.getLocations().isEmpty()
                            ? List.copyOf(cluster.getLocations())
                            : List.of(cluster.getLocation()));
                }
                if (pool.getInitialNodeCount() <= 0) {
                    pool.setInitialNodeCount(
                            cluster.getInitialNodeCount() > 0 ? cluster.getInitialNodeCount() : 3);
                }
                nodePoolStore.put(poolKey, pool);
                migrated++;
            }
            // Clearing the embedded list is what marks this cluster migrated, and it has to be
            // the marker rather than "the pool store has entries for this cluster": that signal
            // is erased by a later DeleteNodePool, which would let the stale embedded copy
            // resurrect a deleted pool on the next startup. Per-pool skipping above plus this
            // clear also make an interrupted migration resumable — whatever is still embedded is
            // exactly what has not been moved yet.
            cluster.setNodePools(null);
            clusterStore.put(
                    clusterKey(cluster.getProject(), cluster.getLocation(), cluster.getName()), cluster);
            if (migrated > 0) {
                LOG.infov("Migrated {0} embedded node pool(s) for cluster {1} to the node pool store",
                        migrated, cluster.getName());
            }
        }
    }

    /** Removes the containers of every cluster when the records go with the process, unless they are to keep
     * running. Runs during the shutdown event, before bean destruction takes away the executor of Docker calls. */
    @Override
    public void stopManagedContainers() {
        // Not shutdownNow: an interrupted Docker call resets the client that the removal below needs.
        poller.shutdown();
        nodeReconciler.shutdown();
        // Clusters that outlive a restart keep their containers: nothing would start them again.
        if (config.services().gke().keepRunningOnShutdown() || !"memory".equals(config.storage().mode())) {
            LOG.info("Leaving the k3s containers of GKE clusters running");
            return;
        }
        removeClusterContainers();
    }

    /** A state reset wipes the cluster records, so their containers go with them. */
    @Override
    public void clear() {
        removeClusterContainers();
    }

    private void removeClusterContainers() {
        if (mock()) {
            return;
        }
        for (StoredCluster cluster : clusterStore.scan(k -> true)) {
            tearDown(clusterKey(cluster.getProject(), cluster.getLocation(), cluster.getName()), () -> {
                try {
                    clusterManager.stopCluster(cluster);
                } catch (RuntimeException e) {
                    LOG.warnv("Could not remove the containers of GKE cluster {0}: {1}",
                            cluster.getName(), e.getMessage());
                }
            });
        }
    }

    /** Removes containers of a cluster under its node lock, ending a pass that is starting agents under it. */
    private void tearDown(String clusterKey, Runnable removal) {
        tearingDown.add(clusterKey);
        try {
            synchronized (nodeLock(clusterKey)) {
                removal.run();
            }
        } finally {
            tearingDown.remove(clusterKey);
        }
    }

    private Object nodeLock(String clusterKey) {
        return nodeLocks.computeIfAbsent(clusterKey, key -> new Object());
    }

    @PreDestroy
    public void shutdown() {
        poller.shutdownNow();
        nodeReconciler.shutdownNow();
    }

    /**
     * Brings the k3s agents of every running cluster in line with its node pools. Runs on its own thread, after
     * each change and every 30 seconds, which replaces agents that stopped and retries failed starts and removals.
     */
    void reconcileNodes() {
        for (StoredCluster seen : clusterStore.scan(k -> true)) {
            if (nodeReconciler.isShutdown()) {
                return;
            }
            String key = clusterKey(seen.getProject(), seen.getLocation(), seen.getName());
            synchronized (nodeLock(key)) {
                try {
                    clusterStore.get(key)
                            .filter(cluster -> "RUNNING".equals(cluster.getStatus()))
                            .ifPresent(cluster -> clusterManager.reconcileAgents(cluster, pooledNodes(cluster),
                                    () -> tearingDown.contains(key)));
                } catch (RuntimeException e) {
                    LOG.warnv("Could not reconcile the nodes of GKE cluster {0}: {1}",
                            seen.getName(), e.getMessage());
                }
            }
        }
    }

    /**
     * The pools that are to run as agent containers. With node agents off there are none, which also removes the
     * agents a run with them on left behind.
     */
    private List<StoredNodePool> pooledNodes(StoredCluster cluster) {
        return config.services().gke().nodeAgents()
                ? listNodePools(cluster.getProject(), cluster.getLocation(), cluster.getName())
                : List.of();
    }

    private void reconcileNodesSoon() {
        if (!mock() && !nodeReconciler.isShutdown()) {
            nodeReconciler.execute(this::reconcileNodes);
        }
    }

    // ── Clusters ─────────────────────────────────────────────────────────────

    public StoredOperation createCluster(String project, String location, Map<String, Object> clusterMap) {
        if (clusterMap == null) {
            throw GcpException.invalidArgument("Missing root 'cluster' object");
        }
        locations.requireLocation(location, LocationCatalog.Kind.REGION, LocationCatalog.Kind.ZONE);
        String name = (String) clusterMap.get("name");
        if (name == null || name.isBlank()) {
            throw GcpException.invalidArgument("Cluster name is required");
        }
        if (!VALID_CLUSTER_NAME.matcher(name).matches()) {
            throw GcpException.invalidArgument(
                    "Invalid cluster name: '" + name + "'. Must match " + VALID_CLUSTER_NAME.pattern());
        }
        logIgnoredBetaFields("cluster " + name, GkeBetaFields.setOnCluster(clusterMap));
        String key = clusterKey(project, location, name);
        if (clusterStore.get(key).isPresent()) {
            throw GcpException.alreadyExists("Already exists: cluster " + name);
        }
        // Validate every explicit node pool spec up front — before the cluster or any pool is
        // persisted — so an invalid/duplicate name partway through the list can't leave a
        // half-created cluster behind that a retry then finds AlreadyExists against.
        validateNodePoolSpecs(clusterMap.get("nodePools"));

        StoredCluster cluster = new StoredCluster();
        cluster.setName(name);
        cluster.setProject(project);
        cluster.setLocation(location);
        cluster.setZone(location);
        cluster.setDescription(stringField(clusterMap, "description", null));
        cluster.setCreateTime(Instant.now().toString());
        cluster.setCurrentMasterVersion(stringField(clusterMap, "initialClusterVersion", DEFAULT_MASTER_VERSION));
        // Seeds the pools created below; refreshCurrentNodeVersion then derives the aggregate
        // from them, so pools created with an explicit older version are reflected.
        cluster.setCurrentNodeVersion(cluster.getCurrentMasterVersion());
        cluster.setInitialClusterVersion(cluster.getCurrentMasterVersion());
        Object initialNodeCount = clusterMap.get("initialNodeCount");
        cluster.setInitialNodeCount(initialNodeCount instanceof Number n ? n.intValue() : 3);
        cluster.setNetwork(stringField(clusterMap, "network", "default"));
        cluster.setSubnetwork(stringField(clusterMap, "subnetwork", "default"));
        cluster.setClusterIpv4Cidr(stringField(clusterMap, "clusterIpv4Cidr", "10.0.0.0/14"));
        cluster.setLocations(stringListField(clusterMap, "locations", List.of(location)));
        cluster.setLoggingService(stringField(clusterMap, "loggingService", "logging.googleapis.com/kubernetes"));
        cluster.setMonitoringService(
                stringField(clusterMap, "monitoringService", "monitoring.googleapis.com/kubernetes"));
        cluster.setResourceLabels(labels(clusterMap));
        cluster.setLabelFingerprint(newFingerprint());
        cluster.setCaCertificate("");
        cluster.setSelfLink(clusterSelfLink(project, location, name));
        cluster.setEtag(newFingerprint());
        cluster.setExtraConfig(extraFields(clusterMap, TYPED_CLUSTER_FIELDS));

        StoredOperation op;
        String startFailure = null;
        if (mock()) {
            cluster.setStatus("RUNNING");
            cluster.setEndpoint("127.0.0.1");
            op = operationService.createOperation(project, location, name, OperationType.CREATE_CLUSTER);
            cluster.setCreateOperation(op.getName());
        } else {
            cluster.setStatus("PROVISIONING");
            // CREATE_CLUSTER: "The cluster should be assumed to be unusable until the operation
            // finishes" (cluster_service.proto), so the operation stays RUNNING until the readiness
            // poller has the endpoint and CA in place. It exists before the cluster is stored so
            // the poller can never finish the cluster ahead of it.
            op = operationService.createRunningOperation(project, location, name, OperationType.CREATE_CLUSTER);
            cluster.setCreateOperation(op.getName());
            try {
                clusterManager.startCluster(cluster);
            } catch (Exception e) {
                LOG.errorv("Failed to start k3s container for cluster {0}: {1}", name, e.getMessage());
                cluster.setStatus("ERROR");
                startFailure = "Failed to start the control plane for cluster " + name + ": " + e.getMessage();
            }
        }

        synchronized (lifecycleLock) {
            clusterStore.put(key, cluster);
        }
        createInitialNodePools(project, location, name, clusterMap);
        refreshCurrentNodeVersion(project, location, name, cluster);

        if (startFailure == null) {
            return op;
        }
        operationService.completeOperation(op.getName(), operationError(Status.Code.INTERNAL, startFailure));
        return operationService.getOperation(project, location, op.getName());
    }

    private static Map<String, Object> operationError(Status.Code code, String message) {
        return Map.of("code", code.value(), "message", message);
    }

    /** Returns a detached copy carrying the cluster's node pools. The store hands back the live
     * record, so attaching pools to it directly would write a stale pool snapshot back to disk on
     * the next flush — which the startup migration could then replay, resurrecting deleted pools.
     * The read path has to stay side-effect free. */
    public StoredCluster getCluster(String project, String location, String clusterId) {
        StoredCluster stored = clusterStore.get(clusterKey(project, location, clusterId))
                .orElseThrow(() -> GcpException.notFound("Not found: cluster " + clusterId));
        return withNodePools(stored);
    }

    public List<StoredCluster> listClusters(String project, String location) {
        locations.requireListLocation(location, LocationCatalog.Kind.REGION, LocationCatalog.Kind.ZONE);
        return clusterStore.scan(k -> true).stream()
                .filter(c -> project.equals(c.getProject()) && ("-".equals(location) || location.equals(c.getLocation())))
                .map(this::withNodePools)
                .toList();
    }

    /** Every cluster, of any project, whose pods Workload Identity Federation for GKE gives an identity. */
    List<StoredCluster> workloadIdentityClusters() {
        return clusterStore.scan(k -> true).stream()
                .filter(cluster -> cluster.workloadPool() != null)
                .toList();
    }

    private StoredCluster withNodePools(StoredCluster stored) {
        StoredCluster view = new StoredCluster(stored);
        view.setNodePools(listNodePools(stored.getProject(), stored.getLocation(), stored.getName()));
        return view;
    }

    public StoredOperation deleteCluster(String project, String location, String clusterId) {
        String key = clusterKey(project, location, clusterId);
        StoredCluster cluster = clusterStore.get(key)
                .orElseThrow(() -> GcpException.notFound("Not found: cluster " + clusterId));
        tearDown(key, () -> {
            if (!mock()) {
                clusterManager.stopCluster(cluster);
            }
            for (StoredNodePool pool : listNodePools(project, location, clusterId)) {
                nodePoolStore.delete(nodePoolKey(project, location, clusterId, pool.getName()));
            }
            synchronized (lifecycleLock) {
                clusterStore.delete(key);
                operationService.completeOperation(cluster.getCreateOperation(), operationError(Status.Code.CANCELLED,
                        "Cluster " + clusterId + " was deleted before it finished creating"));
            }
        });
        return operationService.createOperation(project, location, clusterId, OperationType.DELETE_CLUSTER);
    }

    /** Generic {@code UpdateCluster} — {@code desired*} fields that back one of
     * {@link StoredCluster}'s own typed fields (locations, logging/monitoring service, node/master
     * version) are applied to that field directly; everything else merges into extraConfig.
     * Typed fields can't just flow through the generic extraConfig merge below: {@code
     * clusterToJson} always reads them from their typed getter, which would silently overwrite
     * whatever the merge wrote under the same JSON key, making the update a no-op that still
     * reports success. */
    public StoredOperation updateCluster(String project, String location, String clusterId,
                                         Map<String, Object> updateMap) {
        StoredCluster cluster = requireCluster(project, location, clusterId);
        if (updateMap != null) {
            // Both version fields are read through optionalStringField, not a cast: Terraform sends
            // desiredMasterVersion on cluster updates, and {"update": {"desiredMasterVersion": 123}}
            // must be a 400 in the GCP error shape, not an unmapped ClassCastException (a 500).
            // Every rejection path for both fields runs before the first mutation: `cluster` and
            // the pools are the live stored objects, so a body carrying a valid desiredNodeVersion
            // and a bad desiredMasterVersion must not leave the node version behind on a 400.
            String desiredNodeVersion = optionalStringField(updateMap, "desiredNodeVersion");
            String desiredMasterVersion = optionalStringField(updateMap, "desiredMasterVersion");
            String desiredLoggingService = optionalStringField(updateMap, "desiredLoggingService");
            String desiredMonitoringService = optionalStringField(updateMap, "desiredMonitoringService");
            List<StoredNodePool> targets = desiredNodeVersion == null ? List.of()
                    : nodeVersionUpdateTargets(project, location, clusterId, updateMap);
            String nodeVersion = desiredNodeVersion == null ? null
                    : resolveNodeVersion("desiredNodeVersion", desiredNodeVersion, cluster);
            // Same aliases as UpdateMaster; gcloud sends "-" here for `clusters upgrade --master`
            // without --cluster-version, which stored verbatim left the cluster reporting "-".
            String masterVersion = desiredMasterVersion == null ? null
                    : resolveMasterVersion("desiredMasterVersion", desiredMasterVersion);
            if (nodeVersion != null) {
                // The pool carries its own `version`, and GetNodePool/ListNodePools read it from
                // the pool store, so moving only the cluster aggregate would report the new
                // version on the cluster while the pool still reported the old one.
                for (StoredNodePool pool : targets) {
                    pool.setVersion(nodeVersion);
                    pool.setEtag(newFingerprint());
                    nodePoolStore.put(nodePoolKey(project, location, clusterId, pool.getName()), pool);
                }
                // currentNodeVersion is the minimum across pools, not the last version written:
                // upgrading one pool of two leaves the aggregate on the other's version.
                cluster.setCurrentNodeVersion(
                        GkeVersions.minimum(poolVersions(project, location, clusterId)).orElse(nodeVersion));
            }
            if (masterVersion != null) {
                cluster.setCurrentMasterVersion(masterVersion);
            }
            if (updateMap.get("desiredLocations") != null) {
                cluster.setLocations(stringListField(updateMap, "desiredLocations", cluster.getLocations()));
            }
            if (desiredLoggingService != null) {
                cluster.setLoggingService(desiredLoggingService);
            }
            if (desiredMonitoringService != null) {
                cluster.setMonitoringService(desiredMonitoringService);
            }

            Map<String, Object> stripped = stripPrefix(updateMap, "desired");
            // Already applied above to their typed field — drop so they aren't also duplicated,
            // inertly but pointlessly, into extraConfig under the same key.
            stripped.remove("nodeVersion");
            stripped.remove("nodePoolId");
            stripped.remove("masterVersion");
            stripped.remove("locations");
            stripped.remove("loggingService");
            stripped.remove("monitoringService");
            mergeExtraConfig(cluster, stripped);
        }
        touch(cluster);
        clusterStore.put(clusterKey(project, location, clusterId), cluster);
        return operationService.createOperation(project, location, clusterId, OperationType.UPDATE_CLUSTER);
    }

    /** {@code ClusterManager.UpdateMaster} ({@code POST .../clusters/{id}:updateMaster}).
     *
     * <p>Only the control plane moves: real GKE upgrades the master independently of node
     * pools, so {@code currentNodeVersion} and every pool's own {@code version} are left
     * untouched, unlike {@code UpdateCluster} with {@code desiredNodeVersion}. The proto marks
     * {@code master_version} REQUIRED, so an absent, blank or non-string value is rejected
     * before the cluster is touched. Reported as {@code UPGRADE_MASTER}, the
     * {@code Operation.Type} real GKE uses for a master upgrade. */
    public StoredOperation updateMaster(String project, String location, String clusterId,
                                        Map<String, Object> body) {
        StoredCluster cluster = requireCluster(project, location, clusterId);
        // stringField, not a cast: a syntactically valid body such as {"masterVersion": 123}
        // must come back as 400 INVALID_ARGUMENT, not as an unmapped ClassCastException.
        String masterVersion = body == null ? null : stringField(body, "masterVersion", null);
        if (masterVersion == null) {
            throw GcpException.invalidArgument("masterVersion is required and must be a string");
        }
        cluster.setCurrentMasterVersion(resolveMasterVersion("masterVersion", masterVersion));
        touch(cluster);
        clusterStore.put(clusterKey(project, location, clusterId), cluster);
        return operationService.createOperation(project, location, clusterId, OperationType.UPGRADE_MASTER);
    }

    public StoredOperation setLabels(String project, String location, String clusterId,
                                     Map<String, Object> body) {
        StoredCluster cluster = requireCluster(project, location, clusterId);
        cluster.setResourceLabels(labels(body));
        cluster.setLabelFingerprint(newFingerprint());
        touch(cluster);
        clusterStore.put(clusterKey(project, location, clusterId), cluster);
        return operationService.createOperation(project, location, clusterId, OperationType.SET_LABELS);
    }

    public StoredOperation setMasterAuth(String project, String location, String clusterId,
                                         Map<String, Object> body) {
        StoredCluster cluster = requireCluster(project, location, clusterId);
        putExtraConfig(cluster, "masterAuth", body == null ? null : body.get("update"));
        touch(cluster);
        clusterStore.put(clusterKey(project, location, clusterId), cluster);
        return operationService.createOperation(project, location, clusterId, OperationType.SET_MASTER_AUTH);
    }

    public StoredOperation setNetworkPolicy(String project, String location, String clusterId,
                                            Map<String, Object> body) {
        StoredCluster cluster = requireCluster(project, location, clusterId);
        putExtraConfig(cluster, "networkPolicy", body == null ? null : body.get("networkPolicy"));
        touch(cluster);
        clusterStore.put(clusterKey(project, location, clusterId), cluster);
        return operationService.createOperation(project, location, clusterId, OperationType.SET_NETWORK_POLICY);
    }

    public StoredOperation setAddonsConfig(String project, String location, String clusterId,
                                           Map<String, Object> body) {
        StoredCluster cluster = requireCluster(project, location, clusterId);
        putExtraConfig(cluster, "addonsConfig", body == null ? null : body.get("addonsConfig"));
        touch(cluster);
        clusterStore.put(clusterKey(project, location, clusterId), cluster);
        return operationService.createOperation(project, location, clusterId, OperationType.UPDATE_CLUSTER);
    }

    public StoredOperation setLoggingService(String project, String location, String clusterId,
                                             Map<String, Object> body) {
        StoredCluster cluster = requireCluster(project, location, clusterId);
        cluster.setLoggingService(body == null ? null : (String) body.get("loggingService"));
        touch(cluster);
        clusterStore.put(clusterKey(project, location, clusterId), cluster);
        return operationService.createOperation(project, location, clusterId, OperationType.UPDATE_CLUSTER);
    }

    public StoredOperation setMonitoringService(String project, String location, String clusterId,
                                                Map<String, Object> body) {
        StoredCluster cluster = requireCluster(project, location, clusterId);
        cluster.setMonitoringService(body == null ? null : (String) body.get("monitoringService"));
        touch(cluster);
        clusterStore.put(clusterKey(project, location, clusterId), cluster);
        return operationService.createOperation(project, location, clusterId, OperationType.UPDATE_CLUSTER);
    }

    public StoredOperation setLocations(String project, String location, String clusterId,
                                        Map<String, Object> body) {
        StoredCluster cluster = requireCluster(project, location, clusterId);
        cluster.setLocations(stringListField(body == null ? Map.of() : body, "locations", cluster.getLocations()));
        touch(cluster);
        clusterStore.put(clusterKey(project, location, clusterId), cluster);
        return operationService.createOperation(project, location, clusterId, OperationType.UPDATE_CLUSTER);
    }

    public StoredOperation setLegacyAbac(String project, String location, String clusterId,
                                        Map<String, Object> body) {
        StoredCluster cluster = requireCluster(project, location, clusterId);
        boolean enabled = body != null && Boolean.TRUE.equals(body.get("enabled"));
        putExtraConfig(cluster, "legacyAbac", Map.of("enabled", enabled));
        touch(cluster);
        clusterStore.put(clusterKey(project, location, clusterId), cluster);
        return operationService.createOperation(project, location, clusterId, OperationType.UPDATE_CLUSTER);
    }

    /** An empty {@code maintenancePolicy} in the request clears the existing policy, matching
     * real GKE's documented semantics for this RPC. */
    public StoredOperation setMaintenancePolicy(String project, String location, String clusterId,
                                                Map<String, Object> body) {
        StoredCluster cluster = requireCluster(project, location, clusterId);
        Object policy = body == null ? null : body.get("maintenancePolicy");
        putExtraConfig(cluster, "maintenancePolicy", (policy instanceof Map<?, ?> m && !m.isEmpty()) ? policy : null);
        touch(cluster);
        clusterStore.put(clusterKey(project, location, clusterId), cluster);
        return operationService.createOperation(project, location, clusterId, OperationType.SET_MAINTENANCE_POLICY);
    }

    /** floci-gcp does not serve a real dual-cert rotation window — there is no live client
     * traffic to migrate off the old certificate, so this only acknowledges the request
     * (bumping the fingerprint/etag) rather than performing an actual CA rotation. */
    public StoredOperation startIpRotation(String project, String location, String clusterId) {
        StoredCluster cluster = requireCluster(project, location, clusterId);
        touch(cluster);
        clusterStore.put(clusterKey(project, location, clusterId), cluster);
        return operationService.createOperation(project, location, clusterId, OperationType.UPDATE_CLUSTER);
    }

    public StoredOperation completeIpRotation(String project, String location, String clusterId) {
        requireCluster(project, location, clusterId);
        return operationService.createOperation(project, location, clusterId, OperationType.UPDATE_CLUSTER);
    }

    /** {@code CompleteNodePoolUpgrade} returns {@code google.protobuf.Empty}, not an Operation
     * (cluster_service.proto#L382-L388) — unlike {@code RollbackNodePoolUpgrade}, which really
     * does return one. No real node-version upgrade is in flight in this emulator (every agent
     * container runs the single supported version), so this is a validated acknowledgment with
     * no state to change and no operation to report. */
    public void completeNodePoolUpgrade(String project, String location, String clusterId,
                                        String nodePoolId) {
        requireNodePool(project, location, clusterId, nodePoolId);
    }

    public StoredOperation rollbackNodePoolUpgrade(String project, String location, String clusterId,
                                                   String nodePoolId) {
        requireNodePool(project, location, clusterId, nodePoolId);
        return operationService.createNodePoolOperation(
                project, location, clusterId, nodePoolId, OperationType.UPGRADE_NODES);
    }

    /** {@code container.v1.ClusterManager.GetServerConfig} — the version/channel info gcloud
     * and some SDKs check before create/upgrade calls. Versions are pinned to this emulator's
     * single supported master/node version; there is no real multi-version fleet to report. */
    public Map<String, Object> getServerConfig() {
        Map<String, Object> config = new HashMap<>();
        config.put("defaultClusterVersion", DEFAULT_MASTER_VERSION);
        config.put("validNodeVersions", List.of(DEFAULT_MASTER_VERSION));
        config.put("defaultImageType", "COS_CONTAINERD");
        config.put("validImageTypes", List.of("COS_CONTAINERD", "UBUNTU_CONTAINERD"));
        config.put("validMasterVersions", List.of(DEFAULT_MASTER_VERSION));
        config.put("channels", List.of(
                releaseChannelConfig("RAPID"),
                releaseChannelConfig("REGULAR"),
                releaseChannelConfig("STABLE")));
        return config;
    }

    private Map<String, Object> releaseChannelConfig(String channel) {
        Map<String, Object> config = new HashMap<>();
        config.put("channel", channel);
        config.put("defaultVersion", DEFAULT_MASTER_VERSION);
        config.put("validVersions", List.of(DEFAULT_MASTER_VERSION));
        config.put("upgradeTargetVersion", DEFAULT_MASTER_VERSION);
        return config;
    }

    /** {@code GetJSONWebKeys} — floci-gcp does not issue real, independently-verifiable
     * workload-identity tokens (any bearer token is accepted, per the emulator's auth-bypass
     * model), so there is no real signing key to expose. Returns an empty key set rather than a
     * fabricated key, since a fabricated key would misleadingly imply real token verification is
     * possible against it. */
    public Map<String, Object> getJsonWebKeys(String project, String location, String clusterId) {
        requireCluster(project, location, clusterId);
        return Map.of("keys", List.of());
    }

    /** {@code ListUsableSubnetworks} — floci-gcp does not emulate Compute Engine/VPC, so there is
     * no real subnetwork inventory. Returns the single synthetic "default" network/subnetwork
     * every cluster in this emulator already defaults to, for tools that expect at least one
     * usable entry rather than an empty list. */
    public Map<String, Object> listUsableSubnetworks(String project) {
        Map<String, Object> subnetwork = new HashMap<>();
        subnetwork.put("subnetwork", "projects/" + project + "/regions/us-central1/subnetworks/default");
        subnetwork.put("network", "projects/" + project + "/global/networks/default");
        subnetwork.put("ipCidrRange", "10.0.0.0/20");
        subnetwork.put("secondaryIpRanges", List.of());
        Map<String, Object> result = new HashMap<>();
        result.put("subnetworks", List.of(subnetwork));
        return result;
    }

    /** {@code CheckAutopilotCompatibility} — floci-gcp does not perform real Autopilot
     * compatibility analysis (no real node scheduling, no policy engine); reports no issues
     * rather than fabricating findings it cannot actually verify. */
    public Map<String, Object> checkAutopilotCompatibility(String project, String location, String clusterId) {
        requireCluster(project, location, clusterId);
        Map<String, Object> result = new HashMap<>();
        result.put("issues", List.of());
        result.put("summary", "No compatibility issues found (floci-gcp does not perform real Autopilot "
                + "compatibility analysis; this cluster's configuration was not evaluated against a real "
                + "policy engine)");
        return result;
    }

    /** {@code FetchClusterUpgradeInfo} — floci-gcp has a single fixed master version, so there is
     * never a real upgrade target; reports the current version as both current and target with no
     * upgrade pending, rather than fabricating an upgrade path that doesn't exist. */
    public Map<String, Object> fetchClusterUpgradeInfo(String project, String location, String clusterId) {
        StoredCluster cluster = requireCluster(project, location, clusterId);
        return upgradeInfo(cluster.getCurrentMasterVersion());
    }

    public Map<String, Object> fetchNodePoolUpgradeInfo(String project, String location, String clusterId,
                                                        String nodePoolId) {
        StoredNodePool pool = requireNodePool(project, location, clusterId, nodePoolId);
        return upgradeInfo(pool.getVersion());
    }

    private Map<String, Object> upgradeInfo(String currentVersion) {
        Map<String, Object> info = new HashMap<>();
        info.put("minorTargetVersion", currentVersion);
        info.put("patchTargetVersion", currentVersion);
        info.put("autoUpgradeStatus", List.of());
        info.put("pausedReason", List.of());
        info.put("upgradeDetails", List.of());
        return info;
    }

    // ── Node pools ───────────────────────────────────────────────────────────

    public StoredOperation createNodePool(String project, String location, String clusterId,
                                          Map<String, Object> nodePoolMap) {
        StoredCluster cluster = requireCluster(project, location, clusterId);
        StoredNodePool pool = createNodePoolInternal(project, location, clusterId, nodePoolMap);
        logIgnoredBetaFields("node pool " + pool.getName(), GkeBetaFields.setOnNodePool(nodePoolMap));
        refreshCurrentNodeVersion(project, location, clusterId, cluster);
        reconcileNodesSoon();
        return operationService.createNodePoolOperation(
                project, location, clusterId, pool.getName(), OperationType.CREATE_NODE_POOL);
    }

    public StoredNodePool getNodePool(String project, String location, String clusterId, String nodePoolId) {
        return nodePoolStore.get(nodePoolKey(project, location, clusterId, nodePoolId))
                .orElseThrow(() -> GcpException.notFound("Not found: nodePool " + nodePoolId));
    }

    public List<StoredNodePool> listNodePools(String project, String location, String clusterId) {
        return nodePoolStore.scan(k -> true).stream()
                .filter(p -> project.equals(p.getProject()) && location.equals(p.getLocation())
                        && clusterId.equals(p.getClusterId()))
                .toList();
    }

    public StoredOperation deleteNodePool(String project, String location, String clusterId, String nodePoolId) {
        String key = nodePoolKey(project, location, clusterId, nodePoolId);
        if (nodePoolStore.get(key).isEmpty()) {
            throw GcpException.notFound("Not found: nodePool " + nodePoolId);
        }
        nodePoolStore.delete(key);
        reconcileNodesSoon();
        clusterStore.get(clusterKey(project, location, clusterId))
                .ifPresent(cluster -> refreshCurrentNodeVersion(project, location, clusterId, cluster));
        return operationService.createNodePoolOperation(
                project, location, clusterId, nodePoolId, OperationType.DELETE_NODE_POOL);
    }

    /** {@code ClusterManager.UpdateNodePool} ({@code PUT .../nodePools/{id}}).
     *
     * <p>{@code node_version} documents the same aliases as {@code desired_node_version}
     * ({@code "latest"}, {@code "-"}, {@code "1.X"}, {@code "1.X.Y"}), so it goes through the
     * same resolver: stored verbatim, a pool upgraded with {@code "latest"} or {@code "-"} read
     * back that alias as its version. The resolver needs the cluster because {@code "-"} picks
     * its master version, and the request is resolved before the pool is mutated so a rejected
     * value leaves the pool exactly as it was. */
    public StoredOperation updateNodePool(String project, String location, String clusterId, String nodePoolId,
                                          Map<String, Object> body) {
        StoredCluster cluster = requireCluster(project, location, clusterId);
        StoredNodePool pool = requireNodePool(project, location, clusterId, nodePoolId);
        if (body != null) {
            String nodeVersion = optionalStringField(body, "nodeVersion");
            if (nodeVersion != null) {
                pool.setVersion(resolveNodeVersion("nodeVersion", nodeVersion, cluster));
            }
            if (body.get("upgradeSettings") != null) {
                pool.setUpgradeSettings(asMap(body.get("upgradeSettings")));
            }
        }
        pool.setEtag(newFingerprint());
        nodePoolStore.put(nodePoolKey(project, location, clusterId, nodePoolId), pool);
        refreshCurrentNodeVersion(project, location, clusterId, cluster);
        return operationService.createNodePoolOperation(
                project, location, clusterId, nodePoolId, OperationType.UPGRADE_NODES);
    }

    public StoredOperation setNodePoolAutoscaling(String project, String location, String clusterId,
                                                  String nodePoolId, Map<String, Object> body) {
        StoredNodePool pool = requireNodePool(project, location, clusterId, nodePoolId);
        pool.setAutoscaling(asMap(body == null ? null : body.get("autoscaling")));
        pool.setEtag(newFingerprint());
        nodePoolStore.put(nodePoolKey(project, location, clusterId, nodePoolId), pool);
        return operationService.createNodePoolOperation(
                project, location, clusterId, nodePoolId, OperationType.UPDATE_CLUSTER);
    }

    public StoredOperation setNodePoolManagement(String project, String location, String clusterId,
                                                 String nodePoolId, Map<String, Object> body) {
        StoredNodePool pool = requireNodePool(project, location, clusterId, nodePoolId);
        pool.setManagement(asMap(body == null ? null : body.get("management")));
        pool.setEtag(newFingerprint());
        nodePoolStore.put(nodePoolKey(project, location, clusterId, nodePoolId), pool);
        return operationService.createNodePoolOperation(
                project, location, clusterId, nodePoolId, OperationType.SET_NODE_POOL_MANAGEMENT);
    }

    public StoredOperation setNodePoolSize(String project, String location, String clusterId,
                                           String nodePoolId, Map<String, Object> body) {
        StoredNodePool pool = requireNodePool(project, location, clusterId, nodePoolId);
        Object nodeCount = body == null ? null : body.get("nodeCount");
        if (nodeCount == null) {
            // Proto3 JSON leaves a zero out, so a resize to 0 arrives without a count.
            pool.setInitialNodeCount(0);
        } else if (nodeCount instanceof Number n) {
            pool.setInitialNodeCount(n.intValue());
        }
        pool.setEtag(newFingerprint());
        nodePoolStore.put(nodePoolKey(project, location, clusterId, nodePoolId), pool);
        reconcileNodesSoon();
        return operationService.createNodePoolOperation(
                project, location, clusterId, nodePoolId, OperationType.SET_NODE_POOL_SIZE);
    }

    // ── Operations ───────────────────────────────────────────────────────────

    public List<StoredOperation> listOperations(String project, String location) {
        return operationService.listOperations(project, location);
    }

    public StoredOperation getOperation(String project, String location, String operationId) {
        return operationService.getOperation(project, location, operationId);
    }

    public String kubeConfig(String project, String location, String clusterId) {
        StoredCluster cluster = getCluster(project, location, clusterId);
        return mock() ? "" : clusterManager.kubeConfig(cluster);
    }

    // ── Internal ─────────────────────────────────────────────────────────────

    /** Validates every entry of an explicit {@code nodePools[]} create-time spec — name present,
     * pattern-valid, and unique within the list — without persisting anything, so a bad entry
     * partway through the list can be rejected before the cluster or any earlier pool exists. */
    private void validateNodePoolSpecs(Object requestedPools) {
        if (!(requestedPools instanceof List<?> list) || list.isEmpty()) {
            return;
        }
        Set<String> seen = new HashSet<>();
        for (Object poolObj : list) {
            if (!(poolObj instanceof Map<?, ?> poolMap)) {
                throw GcpException.invalidArgument("Each entry in 'nodePools' must be an object");
            }
            Object nameObj = poolMap.get("name");
            if (!(nameObj instanceof String poolName) || poolName.isBlank()) {
                throw GcpException.invalidArgument("Node pool name is required");
            }
            if (!VALID_NODE_POOL_NAME.matcher(poolName).matches()) {
                throw GcpException.invalidArgument(
                        "Invalid node pool name: '" + poolName + "'. Must match " + VALID_NODE_POOL_NAME.pattern());
            }
            if (!seen.add(poolName)) {
                throw GcpException.alreadyExists("Already exists: nodePool " + poolName);
            }
        }
    }

    private void createInitialNodePools(String project, String location, String clusterName,
                                        Map<String, Object> clusterMap) {
        Object requestedPools = clusterMap.get("nodePools");
        if (requestedPools instanceof List<?> list && !list.isEmpty()) {
            for (Object poolObj : list) {
                createNodePoolInternal(project, location, clusterName, (Map<String, Object>) poolObj);
            }
            return;
        }

        Map<String, Object> defaultPool = new HashMap<>();
        defaultPool.put("name", DEFAULT_NODE_POOL_NAME);
        Object initialNodeCount = clusterMap.get("initialNodeCount");
        defaultPool.put("initialNodeCount", initialNodeCount != null ? initialNodeCount : 3);
        Object nodeConfig = clusterMap.get("nodeConfig");
        if (nodeConfig != null) {
            defaultPool.put("config", nodeConfig);
        }
        createNodePoolInternal(project, location, clusterName, defaultPool);
    }

    @SuppressWarnings("unchecked")
    private StoredNodePool createNodePoolInternal(String project, String location, String clusterId,
                                                  Map<String, Object> poolMap) {
        if (poolMap == null) {
            throw GcpException.invalidArgument("Missing node pool object");
        }
        String name = (String) poolMap.get("name");
        if (name == null || name.isBlank()) {
            throw GcpException.invalidArgument("Node pool name is required");
        }
        if (!VALID_NODE_POOL_NAME.matcher(name).matches()) {
            throw GcpException.invalidArgument(
                    "Invalid node pool name: '" + name + "'. Must match " + VALID_NODE_POOL_NAME.pattern());
        }
        String key = nodePoolKey(project, location, clusterId, name);
        if (nodePoolStore.get(key).isPresent()) {
            throw GcpException.alreadyExists("Already exists: nodePool " + name);
        }

        StoredNodePool pool = new StoredNodePool();
        pool.setName(name);
        pool.setProject(project);
        pool.setLocation(location);
        pool.setClusterId(clusterId);
        Object initialNodeCount = poolMap.get("initialNodeCount");
        pool.setInitialNodeCount(initialNodeCount instanceof Number n ? n.intValue() : 3);
        pool.setLocations(stringListField(poolMap, "locations", List.of(location)));
        // Default the version from the owning cluster, not the build-time constant: after an
        // UpdateCluster carrying desiredNodeVersion, the cluster and its existing pools have
        // moved off DEFAULT_MASTER_VERSION, and a pool created afterwards without an explicit
        // version would otherwise come back on the old one and read as drift.
        String clusterNodeVersion = clusterStore.get(clusterKey(project, location, clusterId))
                .map(StoredCluster::getCurrentNodeVersion)
                .filter(v -> v != null && !v.isBlank())
                .orElse(DEFAULT_MASTER_VERSION);
        pool.setVersion(stringField(poolMap, "version", clusterNodeVersion));
        pool.setStatus("RUNNING");
        pool.setSelfLink(nodePoolSelfLink(project, location, clusterId, name));
        pool.setEtag(newFingerprint());
        pool.setInstanceGroupUrls(List.of());
        pool.setConditions(List.of());
        pool.setConfig(asMap(poolMap.get("config")));
        pool.setAutoscaling(asMap(poolMap.get("autoscaling")));
        pool.setManagement(asMap(poolMap.get("management")));
        pool.setUpgradeSettings(asMap(poolMap.get("upgradeSettings")));
        pool.setPlacementPolicy(asMap(poolMap.get("placementPolicy")));
        pool.setNetworkConfig(asMap(poolMap.get("networkConfig")));

        nodePoolStore.put(key, pool);
        return pool;
    }

    private StoredCluster requireCluster(String project, String location, String clusterId) {
        return clusterStore.get(clusterKey(project, location, clusterId))
                .orElseThrow(() -> GcpException.notFound("Not found: cluster " + clusterId));
    }

    /**
     * {@code Cluster.currentNodeVersion} is an aggregate over the pools: "the minimum version of
     * all nodes" (cluster_service.proto, {@code Cluster.current_node_version}). Recomputed from the
     * stored pools whenever the pool set or a pool's version changes, so the cluster never reports
     * a version no pool runs. A cluster with no pools keeps whatever it already reports.
     */
    private void refreshCurrentNodeVersion(String project, String location, String clusterId, StoredCluster cluster) {
        GkeVersions.minimum(poolVersions(project, location, clusterId)).ifPresent(minimum -> {
            if (!minimum.equals(cluster.getCurrentNodeVersion())) {
                cluster.setCurrentNodeVersion(minimum);
                clusterStore.put(clusterKey(project, location, clusterId), cluster);
            }
        });
    }

    private List<String> poolVersions(String project, String location, String clusterId) {
        return listNodePools(project, location, clusterId).stream().map(StoredNodePool::getVersion).toList();
    }

    /** Clusters persisted by a build that wrote {@code currentNodeVersion} only from
     * {@code CreateCluster} and {@code UpdateCluster} may carry a stale aggregate. One pass at
     * startup, after the embedded pools have moved into the pool store, brings every cluster to
     * the minimum over its pools, so a read after the upgrade is right without waiting for the
     * next pool mutation. Idempotent: a cluster already at the minimum is not rewritten. */
    private void refreshPersistedNodeVersionAggregates() {
        for (StoredCluster cluster : clusterStore.scan(k -> true)) {
            if (cluster.getProject() == null || cluster.getLocation() == null || cluster.getName() == null) {
                continue;
            }
            refreshCurrentNodeVersion(cluster.getProject(), cluster.getLocation(), cluster.getName(), cluster);
        }
    }

    private StoredNodePool requireNodePool(String project, String location, String clusterId, String nodePoolId) {
        return nodePoolStore.get(nodePoolKey(project, location, clusterId, nodePoolId))
                .orElseThrow(() -> GcpException.notFound("Not found: nodePool " + nodePoolId));
    }

    /** Resolves the version spellings {@code master_version} accepts (cluster_service.proto,
     * {@code UpdateMasterRequest}): {@code "latest"} and {@code "-"} pick the highest valid and
     * the default version respectively, and {@code "1.X"} / {@code "1.X.Y"} pick the highest
     * valid version under that prefix. {@link #getServerConfig()} advertises exactly one valid
     * master version, so every alias that matches it resolves to it. An explicit
     * {@code 1.X.Y-gke.N} that is not the advertised one is kept verbatim, as {@code createCluster}
     * and {@code UpdateCluster} already do, so clients pinning a specific version keep working
     * against the emulator. A {@code 1.X} / {@code 1.X.Y} alias that matches no valid version is
     * rejected (#231): the alias means "the highest valid version under this prefix", and when
     * there is none there is nothing to pick, so storing it would make the emulator report a
     * version its own {@code getServerConfig()} does not consider valid.
     *
     * <p>Anything outside those five shapes is rejected. The prefix test alone would also accept
     * a bare major ({@code "1"} is a character prefix of {@code "1.30..."}), which the field does
     * not document and real GKE rejects. {@code field} is the request field the value came from
     * (four callers share this), so the rejection names the field the client actually sent. */
    private static String resolveMasterVersion(String field, String requested) {
        if ("latest".equals(requested) || "-".equals(requested)) {
            return DEFAULT_MASTER_VERSION;
        }
        if (VERSION_PREFIX_ALIAS.matcher(requested).matches()) {
            if (DEFAULT_MASTER_VERSION.startsWith(requested + ".")
                    || DEFAULT_MASTER_VERSION.startsWith(requested + "-")) {
                return DEFAULT_MASTER_VERSION;
            }
            throw GcpException.invalidArgument("Invalid " + field + " \"" + requested
                    + "\": no valid version matches this alias (valid: " + DEFAULT_MASTER_VERSION + ")");
        }
        if (EXPLICIT_VERSION.matcher(requested).matches()) {
            return requested;
        }
        throw GcpException.invalidArgument("Invalid " + field + " \"" + requested
                + "\": expected \"latest\", \"-\", \"1.X\", \"1.X.Y\" or \"1.X.Y-gke.N\"");
    }

    /** {@code desired_node_version} documents the same spellings as {@code master_version}
     * with one difference: {@code "-"} "picks the Kubernetes master version", the cluster's
     * current control plane version, not the server default that {@code "-"} means on the master
     * field. The proto allows one {@code ClusterUpdate} field per request, so this reads the
     * master version as stored, not one the same request might also be changing. */
    private static String resolveNodeVersion(String field, String requested, StoredCluster cluster) {
        return "-".equals(requested) ? cluster.getCurrentMasterVersion() : resolveMasterVersion(field, requested);
    }

    /** The node pools an {@code UpdateCluster} carrying {@code desiredNodeVersion} upgrades.
     *
     * <p>{@code desired_node_version} upgrades the single pool named by {@code
     * desired_node_pool_id}, which the proto makes "mandatory if 'desired_node_version' ... is
     * specified and there is more than one node pool on the cluster". Terraform's
     * {@code google_container_cluster} sends {@code desiredNodePoolId: "default-pool"}, so
     * upgrading every pool would move the versions of the standalone {@code
     * google_container_node_pool} resources nobody asked to touch, and show up as drift on the
     * next plan.
     *
     * <p>The fallback to the sole pool is what lets the field stay optional in the single-pool
     * case the proto carves out; with several pools and no id there is no defensible target, so
     * the request is rejected rather than guessed at. */
    private List<StoredNodePool> nodeVersionUpdateTargets(String project, String location, String clusterId,
            Map<String, Object> updateMap) {
        String desiredNodePoolId = optionalStringField(updateMap, "desiredNodePoolId");
        if (desiredNodePoolId != null) {
            return List.of(requireNodePool(project, location, clusterId, desiredNodePoolId));
        }
        List<StoredNodePool> pools = listNodePools(project, location, clusterId);
        if (pools.size() > 1) {
            throw GcpException.invalidArgument(
                    "desiredNodePoolId is required when desiredNodeVersion is specified and the "
                            + "cluster has more than one node pool");
        }
        return pools;
    }

    private void touch(StoredCluster cluster) {
        cluster.setLabelFingerprint(newFingerprint());
        cluster.setEtag(newFingerprint());
    }

    private void putExtraConfig(StoredCluster cluster, String key, Object value) {
        Map<String, Object> extra = cluster.getExtraConfig();
        if (extra == null) {
            extra = new HashMap<>();
        } else {
            extra = new HashMap<>(extra);
        }
        if (value == null) {
            extra.remove(key);
        } else {
            extra.put(key, value);
        }
        cluster.setExtraConfig(extra);
    }

    private void mergeExtraConfig(StoredCluster cluster, Map<String, Object> updates) {
        if (updates == null || updates.isEmpty()) {
            return;
        }
        Map<String, Object> extra = cluster.getExtraConfig();
        extra = extra == null ? new HashMap<>() : new HashMap<>(extra);
        extra.putAll(updates);
        cluster.setExtraConfig(extra);
    }

    void pollReadiness() {
        for (StoredCluster cluster : clusterStore.scan(k -> true)) {
            if ("PROVISIONING".equals(cluster.getStatus())) {
                try {
                    pollCluster(cluster);
                } catch (Exception e) {
                    LOG.errorv(e, "Error polling readiness of GKE cluster {0}", cluster.getName());
                }
            }
        }
    }

    /**
     * One readiness pass. The Docker and HTTP checks run on a copy without the lock, and only the
     * outcome is written, under {@link #lifecycleLock}, to the record that is current by then.
     */
    private void pollCluster(StoredCluster seen) {
        StoredCluster probe = new StoredCluster(seen);
        if (clusterManager.isReady(probe)) {
            clusterManager.finalizeCluster(probe);
            if (probe.getCaCertificate() != null && !probe.getCaCertificate().isBlank()) {
                settle(seen, probe.getCaCertificate(), null);
                return;
            }
        } else if (clusterManager.isControlPlaneStopped(probe)) {
            settle(seen, null, "The control plane of cluster " + seen.getName() + " stopped before it became ready");
            return;
        }
        if (startupExpired(seen)) {
            settle(seen, null, "The control plane of cluster " + seen.getName() + " did not become ready within "
                    + STARTUP_TIMEOUT.toMinutes() + " minutes");
        }
    }

    /** Moves a still-provisioning cluster to {@code RUNNING} (with its CA) or, given a failure, to
     * {@code ERROR}, and finishes the create operation recorded on it. A pass whose cluster was
     * deleted, recreated or settled meanwhile writes nothing. */
    private void settle(StoredCluster seen, String caCertificate, String failure) {
        String key = clusterKey(seen.getProject(), seen.getLocation(), seen.getName());
        synchronized (lifecycleLock) {
            Optional<StoredCluster> current = clusterStore.get(key);
            if (current.isEmpty()
                    || !Objects.equals(current.get().getCreateOperation(), seen.getCreateOperation())
                    || !"PROVISIONING".equals(current.get().getStatus())) {
                return;
            }
            StoredCluster cluster = current.get();
            if (failure == null) {
                cluster.setCaCertificate(caCertificate);
                cluster.setStatus("RUNNING");
            } else {
                cluster.setStatus("ERROR");
                cluster.setStatusMessage(failure);
            }
            clusterStore.put(key, cluster);
            operationService.completeOperation(cluster.getCreateOperation(),
                    failure == null ? null : operationError(Status.Code.INTERNAL, failure));
        }
        if (failure == null) {
            LOG.infov("GKE cluster {0} is now RUNNING", seen.getName());
            reconcileNodesSoon();
        } else {
            LOG.warnv("GKE cluster {0} failed to start: {1}", seen.getName(), failure);
        }
    }

    /** A cluster without a readable {@code createTime} is never expired: the emulator always
     * writes an RFC3339 instant, so only a hand-edited store gets here, and failing a create that
     * may still be starting is worse than waiting. The stopped-container check still applies. */
    boolean startupExpired(StoredCluster cluster) {
        Instant created = null;
        if (cluster.getCreateTime() != null) {
            try {
                created = Instant.parse(cluster.getCreateTime());
            } catch (DateTimeParseException e) {
                // Logged below, once per cluster.
            }
        }
        if (created == null) {
            if (unreadableCreateTimes.add(cluster.getCreateOperation() + "|" + cluster.getName())) {
                LOG.warnv("Cluster {0} has an unreadable createTime \"{1}\"; its startup deadline is not enforced",
                        cluster.getName(), cluster.getCreateTime());
            }
            return false;
        }
        return created.plus(STARTUP_TIMEOUT).isBefore(Instant.now());
    }

    private boolean mock() {
        return config.services().gke().mock();
    }

    private static String clusterKey(String project, String location, String name) {
        return "projects/" + project + "/locations/" + location + "/clusters/" + name;
    }

    private static String nodePoolKey(String project, String location, String clusterId, String nodePoolId) {
        return clusterKey(project, location, clusterId) + "/nodePools/" + nodePoolId;
    }

    private static void logIgnoredBetaFields(String resource, List<String> fields) {
        if (!fields.isEmpty()) {
            LOG.debugv("Ignoring v1beta1 fields not modelled by the emulator on {0}: {1}", resource, fields);
        }
    }

    private String clusterSelfLink(String project, String location, String name) {
        return config.baseUrl() + "/container/v1/" + clusterKey(project, location, name);
    }

    private String nodePoolSelfLink(String project, String location, String clusterId, String name) {
        return config.baseUrl() + "/container/v1/" + nodePoolKey(project, location, clusterId, name);
    }

    private static String newFingerprint() {
        return UUID.randomUUID().toString().replace("-", "").substring(0, 16);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, String> labels(Map<String, Object> map) {
        if (map == null) {
            return Map.of();
        }
        Object labels = map.containsKey("resourceLabels") ? map.get("resourceLabels") : map.get("labels");
        if (labels instanceof Map<?, ?> m) {
            Map<String, String> result = new HashMap<>();
            m.forEach((k, v) -> result.put(String.valueOf(k), String.valueOf(v)));
            return result;
        }
        return Map.of();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object value) {
        if (value instanceof Map<?, ?> m) {
            Map<String, Object> result = new HashMap<>();
            m.forEach((k, v) -> result.put(String.valueOf(k), v));
            return result;
        }
        return null;
    }

    @SuppressWarnings("unchecked")
    private static List<String> stringListField(Map<String, Object> map, String field, List<String> fallback) {
        Object v = map.get(field);
        if (v instanceof List<?> list) {
            List<String> result = new ArrayList<>();
            for (Object o : list) {
                result.add(String.valueOf(o));
            }
            return result;
        }
        return fallback;
    }

    private static String stringField(Map<String, Object> map, String field, String fallback) {
        Object v = map.get(field);
        return v instanceof String s && !s.isBlank() ? s : fallback;
    }

    /** An optional string field: absent or blank is {@code null} (proto3 JSON treats {@code ""}
     * as unset), and a value of another type is a 400 naming the field, where a raw cast escaped
     * as an unmapped {@code ClassCastException} and a 500. */
    private static String optionalStringField(Map<String, Object> map, String field) {
        Object v = map.get(field);
        if (v != null && !(v instanceof String)) {
            throw GcpException.invalidArgument(field + " must be a string");
        }
        return stringField(map, field, null);
    }

    /** Everything in {@code map} not in {@code typedFields}, stored verbatim for read-back fidelity. */
    private static Map<String, Object> extraFields(Map<String, Object> map, List<String> typedFields) {
        Map<String, Object> extra = new HashMap<>(map);
        typedFields.forEach(extra::remove);
        return extra;
    }

    /** Strips a leading {@code desired} prefix from ClusterUpdate field names, lower-camel-casing
     * the remainder to match the equivalent Cluster field name (e.g. {@code desiredAddonsConfig}
     * -&gt; {@code addonsConfig}). */
    private static Map<String, Object> stripPrefix(Map<String, Object> map, String prefix) {
        Map<String, Object> result = new HashMap<>();
        map.forEach((k, v) -> {
            if (k.startsWith(prefix) && k.length() > prefix.length()) {
                String rest = k.substring(prefix.length());
                String unwrapped = Character.toLowerCase(rest.charAt(0)) + rest.substring(1);
                result.put(unwrapped, v);
            }
        });
        return result;
    }
}
