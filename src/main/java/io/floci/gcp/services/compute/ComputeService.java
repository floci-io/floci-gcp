package io.floci.gcp.services.compute;

import io.floci.core.json.CoreJackson;
import io.floci.core.storage.StorageFactory;
import io.floci.gcp.config.EmulatorConfig;
import io.floci.gcp.core.common.GcpException;
import io.floci.gcp.core.common.JsonNodes;
import io.floci.gcp.core.common.LocationCatalog;
import io.floci.gcp.core.common.ProjectNumbers;
import io.floci.gcp.core.common.ServiceDescriptor;
import io.floci.gcp.core.common.ServiceRegistry;
import io.floci.gcp.core.storage.ProjectAwareStorageBackend;
import io.floci.gcp.services.compute.model.ComputeOperation;
import io.floci.gcp.services.compute.model.ComputeProject;
import io.floci.gcp.services.iam.IamPolicyCodec;
import io.floci.gcp.services.iam.IamService;
import io.floci.gcp.services.iam.model.StoredPolicy;
import io.quarkus.runtime.StartupEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.regex.Pattern;

@ApplicationScoped
public class ComputeService {
    private static final ObjectMapper JSON = CoreJackson.jsonMapper();
    private static final Logger LOG = Logger.getLogger(ComputeService.class);
    private static final Pattern NAME = Pattern.compile("[a-z](?:[-a-z0-9]{0,61}[a-z0-9])?");
    private static final Pattern METADATA_KEY = Pattern.compile("[a-zA-Z0-9-_]{1,128}");
    private static final int METADATA_VALUE_MAX_BYTES = 262144;
    private static final Set<String> LABELLED = Set.of("instances", "disks", "images", "snapshots", "addresses", "forwardingRules");
    private static final Set<String> IAM_POLICY_COLLECTIONS = Set.of("instances", "disks", "images", "snapshots", "subnetworks", "resourcePolicies");
    private static final Set<String> GLOBAL_AGGREGATED_COLLECTIONS = Set.of(
            "addresses", "backendServices", "forwardingRules", "healthChecks", "sslCertificates", "sslPolicies",
            "targetHttpProxies", "targetHttpsProxies", "urlMaps");
    /** Proxy methods Compute Engine serves without the {@code global/} scope, and only there. */
    private static final Pattern UNSCOPED_ACTION = Pattern.compile(
            "targetHttps?Proxies/[^/]+/(?:setUrlMap|setSslCertificates)");
    /** Used resources for which Compute Engine's refusal to delete them is known word for word. */
    private static final Map<String, String> IN_USE_KINDS = Map.of("sslCertificates", "ssl_certificate",
            "sslPolicies", "ssl_policy", "urlMaps", "url_map", "targetHttpsProxies", "target_https_proxy",
            "targetHttpProxies", "target_http_proxy");
    private final ProjectAwareStorageBackend<ComputeProject> store;
    private final EmulatorConfig config;
    private final ServiceRegistry registry;
    private final Instance<ComputeResourceHandler> handlers;
    private final LocationCatalog locations;
    /** Instance statuses whose guest is up or coming up, so a metadata change must reach it. */
    static final Set<String> STARTED = Set.of("PROVISIONING", "STAGING", "RUNNING");
    private final ComputeInstanceRuntime runtime;
    private final ComputeImageCatalog images;
    private final IamService iamService;

    @Inject
    public ComputeService(StorageFactory factory, EmulatorConfig config, ServiceRegistry registry,
                          Instance<ComputeResourceHandler> handlers, LocationCatalog locations,
                          ComputeInstanceRuntime runtime, ComputeImageCatalog images, IamService iamService) {
        this.store = (ProjectAwareStorageBackend<ComputeProject>) factory.<ComputeProject>create("compute", "compute.json", new TypeReference<Map<String, ComputeProject>>() {});
        this.config = config;
        this.registry = registry;
        this.handlers = handlers;
        this.locations = locations;
        this.runtime = runtime;
        this.images = images;
        this.iamService = iamService;
    }
    void start(@Observes StartupEvent event) {
        config.services().compute().regions().ifPresent(allowed -> allowed.stream()
                .filter(r -> !r.isEmpty() && !locations.isRegion(r))
                .forEach(r -> LOG.warnf("Ignoring unknown region %s in floci-gcp.services.compute.regions", r)));
        registry.register(ServiceDescriptor.builder("compute").enabled(config.services().compute().enabled())
                .storageKey("compute").resourceClasses(ComputeController.class, ComputeMetadataController.class)
                .api("compute.googleapis.com", "Compute Engine API").build());
        runtime.sshKeys(this::instanceSshKeys);
        runtime.cloudInit(this::instanceCloudInit);
        runtime.reconcile(this::instanceStatus, this::instanceGuestMetadata);
        // The shared IAM endpoint (gRPC and REST) only accepts policies for Compute resources that exist.
        for (String pattern : List.of("projects/*/zones/*/instances/*", "projects/*/zones/*/disks/*",
                "projects/*/global/images/*", "projects/*/global/snapshots/*",
                "projects/*/regions/*/subnetworks/*", "projects/*/regions/*/resourcePolicies/*")) {
            iamService.registerPolicyResourceResolver(pattern, this::requireIamResourceExists);
        }
    }
    /**
     * Existence check for the shared IAM store. It reads the last saved state without taking this service's
     * monitor: delete paths hold the monitor and then the IAM policy lock, so locking here would invert the order.
     */
    private void requireIamResourceExists(String resource) {
        String[] parts = resource.split("/", 3);
        boolean exists = store.getForProject(parts[1], "state").map(saved -> saved.resources.containsKey(parts[2])).orElse(false);
        if (!exists) { throw GcpException.notFound("Resource not found: " + resource); }
    }
    /** What the metadata server needs about one instance: copies, so callers cannot change stored state. */
    public record MetadataView(ObjectNode instance, ObjectNode projectMetadata, ObjectNode subnet, String bootImage) {}

    public synchronized Optional<MetadataView> metadataView(String project, String zone, String name) {
        ComputeProject state = state(project);
        ObjectNode instance = state.resources.get("zones/" + zone + "/instances/" + name);
        if (instance == null) { return Optional.empty(); }
        String subnetwork = JsonNodes.text(instance.path("networkInterfaces").path(0).path("subnetwork"), "");
        ObjectNode subnet = subnetwork.isEmpty() ? null : state.resources.get(localPath(project, subnetwork));
        String bootImage = null;
        for (JsonNode attachment : instance.path("disks")) {
            if (!JsonNodes.asBoolean(attachment.path("boot"))) { continue; }
            ObjectNode disk = state.resources.get(localPath(project, JsonNodes.text(attachment.path("source"))));
            if (disk != null && disk.has("sourceImage")) { bootImage = JsonNodes.text(disk.path("sourceImage")); }
        }
        ObjectNode projectMetadata = state.commonInstanceMetadata == null ? object() : state.commonInstanceMetadata.deepCopy();
        return Optional.of(new MetadataView(instance.deepCopy(), projectMetadata,
                subnet == null ? object() : subnet.deepCopy(), bootImage));
    }
    /** The stored status of an instance, or null when it does not exist. */
    synchronized String instanceStatus(String project, String zone, String name) {
        ObjectNode instance = state(project).resources.get("zones/" + zone + "/instances/" + name);
        return instance == null ? null : JsonNodes.text(instance.path("status"));
    }
    /** The guest agent's ssh-keys lines for an instance now, or null with OS Login on or no such instance. */
    synchronized List<String> instanceSshKeys(String project, String zone, String name) {
        ComputeProject state = state(project);
        ObjectNode instance = state.resources.get("zones/" + zone + "/instances/" + name);
        if (instance == null) { return null; }
        return ComputeSshKeys.lines(metadataValues(instance.path("metadata")), metadataValues(commonInstanceMetadata(state)));
    }
    /**
     * What cloud-init needs for an instance's boot now, or null when it does not run: no such instance, a boot image
     * that does not ship cloud-init, or no instance {@code user-data} (project user-data is never read).
     */
    synchronized ComputeGuestScripts.CloudInit instanceCloudInit(String project, String zone, String name) {
        ComputeProject state = state(project);
        ObjectNode instance = state.resources.get("zones/" + zone + "/instances/" + name);
        if (instance == null) { return null; }
        Map<String, String> attributes = metadataValues(instance.path("metadata"));
        if (!attributes.containsKey("user-data")) { return null; }
        ObjectNode image = bootImage(state, project, instance);
        ComputeImageCatalog.CloudInit mode = image == null ? ComputeImageCatalog.CloudInit.NONE
                : images.cloudInit(JsonNodes.text(image.path("name"), null), JsonNodes.text(image.path("family"), null));
        if (mode == ComputeImageCatalog.CloudInit.NONE) { return null; }
        return new ComputeGuestScripts.CloudInit(JsonNodes.text(instance.path("id")), name, attributes.get("user-data"),
                attributes.get("user-data-encoding"), mode == ComputeImageCatalog.CloudInit.EVERY_BOOT);
    }
    /** The disk keys whose project image is recorded; for tests. */
    synchronized Set<String> recordedDiskImages(String project) {
        return Set.copyOf(state(project).diskImages.keySet());
    }
    /**
     * The image an instance's boot disk was created from, public or the project's own; a project image deleted since
     * is the name and family the disk recorded. Null when unknown.
     */
    private static ObjectNode bootImage(ComputeProject state, String project, ObjectNode instance) {
        for (JsonNode attachment : instance.path("disks")) {
            if (!JsonNodes.asBoolean(attachment.path("boot"))) { continue; }
            String diskKey = localPath(project, JsonNodes.text(attachment.path("source")));
            ObjectNode disk = state.resources.get(diskKey);
            String sourceImage = disk == null ? "" : JsonNodes.text(disk.path("sourceImage"));
            if (sourceImage.isEmpty()) { return null; }
            if (ComputePublicImages.isPublicReference(sourceImage)) { return ComputePublicImages.resolve(sourceImage).orElse(null); }
            ObjectNode image = state.resources.get(localPath(project, sourceImage));
            return image != null ? image : state.diskImages.get(diskKey);
        }
        return null;
    }
    private static Map<String, String> metadataValues(JsonNode metadata) {
        Map<String, String> values = new LinkedHashMap<>();
        for (JsonNode item : metadata.path("items")) { values.put(JsonNodes.text(item.path("key")), JsonNodes.text(item.path("value"))); }
        return values;
    }
    synchronized Map<String, String> instanceGuestMetadata(String project, String zone, String name) {
        ComputeProject state = state(project);
        ObjectNode instance = state.resources.get("zones/" + zone + "/instances/" + name);
        return instance == null ? Map.of() : guestMetadata(state, instance);
    }
    /** The metadata a guest sees: project-wide keys, each overridden by the instance key of the same name. */
    private static Map<String, String> guestMetadata(ComputeProject state, ObjectNode instance) {
        Map<String, String> metadata = new LinkedHashMap<>();
        if (state.commonInstanceMetadata != null) {
            for (JsonNode item : state.commonInstanceMetadata.path("items")) {
                metadata.put(JsonNodes.text(item.path("key")), JsonNodes.text(item.path("value")));
            }
        }
        for (JsonNode item : instance.path("metadata").path("items")) {
            metadata.put(JsonNodes.text(item.path("key")), JsonNodes.text(item.path("value")));
        }
        return Map.copyOf(metadata);
    }
    private ComputeProject state(String project) {
        if (project == null || !project.matches("[A-Za-z0-9][A-Za-z0-9:.-]{0,127}")) {
            throw GcpException.invalidArgument("Invalid project");
        }
        ComputeProject state = JSON.convertValue(store.getForProject(project, "state").orElseGet(ComputeProject::new), ComputeProject.class);
        boolean changed = false;
        long now = System.currentTimeMillis();
        for (Map.Entry<String, ComputeOperation> entry : state.operations.entrySet()) {
            ComputeOperation op = entry.getValue();
            if (!JsonNodes.text(op.response.path("status")).equals("DONE")) {
                String status = now >= op.readyAt ? "DONE" : now >= op.startedAt ? "RUNNING" : "PENDING";
                if (op.awaitRuntime) {
                    ComputeInstanceRuntime.Phase phase = runtime.phase(entry.getKey());
                    if (phase != ComputeInstanceRuntime.Phase.DONE) {
                        status = now >= op.startedAt ? "RUNNING" : "PENDING";
                        if (phase == ComputeInstanceRuntime.Phase.STAGING) { staging(state, op); }
                    } else if (status.equals("DONE")) {
                        runtime.forget(entry.getKey());
                    }
                }
                op.response.put("status", status).put("progress", status.equals("DONE") ? 100 : status.equals("RUNNING") ? 50 : 0);
                if (!status.equals("PENDING")) {
                    op.response.put("startTime", Instant.ofEpochMilli(op.startedAt).toString());
                }
                if (status.equals("DONE")) {
                    op.response.put("endTime", Instant.ofEpochMilli(op.readyAt).toString());
                    if (op.failure != null) { op.response.setAll(op.failure); }
                    op.finalStates.forEach((key, value) -> {
                        ObjectNode resource = state.resources.get(key);
                        if (resource != null) { resource.put("status", value); }
                    });
                }
                changed = true;
            }
        }
        if (changed) {
            state.operations.values().removeIf(op -> op.deleted && JsonNodes.text(op.response.path("status")).equals("DONE"));
            save(project, state);
            // The store now holds this object, so the caller, whose change may still fail, works on a copy of it.
            return JSON.convertValue(state, ComputeProject.class);
        }
        return state;
    }
    /** {@code instances.getSerialPortOutput}: ports 1 to 4, of which port 1 carries the guest scripts' output. */
    private ObjectNode serialPort(Context c, Map<String, String> query) {
        ObjectNode instance = c.require(c.key());
        int port = integer(query.getOrDefault("port", "1"), 1, 4, "port");
        long start;
        try {
            start = Long.parseLong(query.getOrDefault("start", "0"));
        } catch (NumberFormatException e) {
            throw GcpException.invalidArgument("Invalid start");
        }
        ComputeSerialPort.Output output = runtime.serialOutput(c.project, c.scope().substring(6),
                JsonNodes.text(instance.path("name")), port, start);
        return object().put("kind", "compute#serialPortOutput").put("contents", output.contents())
                .put("start", Long.toString(output.start())).put("next", Long.toString(output.next()))
                .put("selfLink", JsonNodes.text(instance.path("selfLink")) + "/serialPort");
    }
    /** Shows STAGING on the instances an unfinished operation brings to RUNNING once their container is being created. */
    private static void staging(ComputeProject state, ComputeOperation op) {
        op.finalStates.forEach((key, terminal) -> {
            ObjectNode resource = state.resources.get(key);
            if (terminal.equals("RUNNING") && resource != null && JsonNodes.text(resource.path("status")).equals("PROVISIONING")) {
                resource.put("status", "STAGING");
            }
        });
    }
    private void save(String project, ComputeProject state) {
        store.putForProject(project, "state", state);
        store.checkpoint();
    }
    private Context context(String project, String path, ComputeProject state) {
        String[] parts = path.split("/");
        int index;
        String scope;
        if (Set.of("regions", "zones").contains(parts[0]) && parts.length <= 2) {
            index = 0; scope = "";
        } else if (parts[0].equals("global") || parts[0].equals("aggregated")) {
            index = 1; scope = parts[0];
        } else if (parts.length >= 3 && Set.of("zones", "regions").contains(parts[0])) {
            index = 2; scope = parts[0] + "/" + parts[1];
        } else { throw GcpException.notFound("Unknown Compute resource path: " + path); }
        if (parts.length <= index || parts.length > index + 3) { throw GcpException.notFound("Invalid resource path"); }
        Context c = new Context(project, scope, parts[index], parts.length > index + 1 ? parts[index + 1] : null,
                parts.length > index + 2 ? parts[index + 2] : null, state);
        if (scope.startsWith("regions/") && !regions().contains(scope.substring(8))) {
            throw GcpException.notFound("Unknown region: " + scope);
        }
        if (scope.startsWith("zones/")) {
            String zone = scope.substring(6);
            // A zone the catalog does not list stays reachable while stored resources use it:
            // before the catalog, every region served synthetic -a, -b and -c zones. Inserts
            // are checked again against the catalog alone.
            if (!catalogZone(zone) && !holdsScope(state, scope)) {
                throw GcpException.notFound("Unknown zone: " + zone);
            }
        }
        return c;
    }
    private boolean catalogZone(String zone) {
        return locations.regionOfZone(zone).filter(regions()::contains).isPresent();
    }
    private static boolean holdsScope(ComputeProject state, String scope) {
        String prefix = scope + "/";
        return state.resources.keySet().stream().anyMatch(k -> k.startsWith(prefix))
                || state.operations.keySet().stream().anyMatch(k -> k.startsWith(prefix));
    }
    private List<String> regions() {
        return config.services().compute().regions().filter(r -> !r.isEmpty())
                .map(allowed -> allowed.stream().filter(locations::isRegion).toList())
                .orElseGet(locations::regions);
    }
    private ComputeResourceHandler handler(Context c) {
        return handlers.stream().filter(h -> h.handles(c.collection())).findFirst()
                .orElseThrow(() -> GcpException.unimplemented("Compute collection not implemented: " + c.collection()));
    }
    public synchronized ObjectNode get(String project, String path, Map<String, String> query) {
        if (ComputePublicImages.isPublicProject(project)) { return publicImage(project, path, query); }
        if (path.equals("global/sslPolicies/listAvailableFeatures")) {
            return ComputeSslPolicyResources.availableFeatures();
        }
        Context c = context(project, path, state(project));
        if (c.collection().equals("operations")) {
            if (c.name() != null) { return operation(c).response.deepCopy(); }
            return page(c, c.state.operations.entrySet().stream().filter(e -> !e.getValue().deleted && e.getKey().startsWith(c.scope() + "/operations/"))
                    .map(e -> e.getValue().response).toList(), query);
        }
        if (ComputeCatalog.COLLECTIONS.contains(c.collection())) {
            List<ObjectNode> values = ComputeCatalog.list(c, regions(), locations);
            if (c.name() == null) { return page(c, values, query); }
            return values.stream().filter(r -> JsonNodes.text(r.path("name")).equals(c.name())).findFirst()
                    .orElseThrow(() -> GcpException.notFound("Catalog resource not found"));
        }
        ComputeResourceHandler handler = handler(c);
        if (c.collection().equals("routes")) { ComputeRouteResources.addComputed(c); }
        if (c.collection().equals("images") && "family".equals(c.name()) && c.action != null) {
            return c.state.resources.entrySet().stream().filter(e -> e.getKey().startsWith("global/images/"))
                    .map(Map.Entry::getValue).filter(r -> JsonNodes.text(r.path("family")).equals(c.action)
                            && JsonNodes.text(r.path("status")).equals("READY") && !r.has("deprecated"))
                    .max(Comparator.comparing(r -> JsonNodes.asLong(r.path("id"))))
                    .orElseThrow(() -> GcpException.notFound("Image family not found")).deepCopy();
        }
        if (c.collection().equals("instances") && "serialPort".equals(c.action)) { return serialPort(c, query); }
        if ("getIamPolicy".equals(c.action) && IAM_POLICY_COLLECTIONS.contains(c.collection())) {
            return JSON.valueToTree(iamService.getPolicy(policyName(project, c.require(c.key()))));
        }
        if (c.action != null) { return handler.read(c, c.require(c.key()), c.action, query); }
        if (c.name() != null) { return c.require(c.key()).deepCopy(); }
        List<ObjectNode> resources = c.state.resources.entrySet().stream()
                .filter(e -> c.scope().equals("aggregated") ? isAggregatedResource(e.getKey(), c.collection())
                        : e.getKey().startsWith(c.scope() + "/" + c.collection() + "/"))
                .map(Map.Entry::getValue).toList();
        ObjectNode result = page(c, resources, query);
        // A list shows the profile of a policy, and only a get its cipher suites.
        if (c.collection().equals("sslPolicies")) {
            result.path("items").forEach(policy -> ((ObjectNode) policy).remove("enabledFeatures"));
        }
        if (c.scope().equals("aggregated")) {
            var grouped = object();
            for (JsonNode resource : result.path("items")) {
                String key = localPath(project, JsonNodes.text(resource.path("selfLink")));
                String group = key.startsWith("global/") ? "global"
                        : key.substring(0, key.indexOf('/', key.indexOf('/') + 1));
                ObjectNode entry = (ObjectNode) grouped.get(group);
                if (entry == null) { entry = grouped.putObject(group); entry.putArray(c.collection()); }
                entry.withArray(c.collection()).add(resource);
            }
            result.set("items", grouped);
            result.put("kind", "compute#" + listKind(c.collection()) + "AggregatedList");
        }
        return result;
    }
    private static boolean isAggregatedResource(String key, String collection) {
        String resource = "/" + collection + "/[^/]+";
        return key.matches("(?:zones|regions)/[^/]+" + resource)
                || (GLOBAL_AGGREGATED_COLLECTIONS.contains(collection) && key.matches("global" + resource));
    }

    /** Reads this project's networking for another service. */
    synchronized <T> T inspect(String project, Function<Context, T> read) {
        return read.apply(context(project, "global/networks", state(project)));
    }
    /** Runs another service's change to this project's networking, saved unless it throws. */
    synchronized <T> T change(String project, Function<Context, T> change) {
        Context c = context(project, "global/networks", state(project));
        T result = change.apply(c);
        save(project, c.state);
        return result;
    }
    public synchronized ObjectNode mutate(String project, String path, String verb, ObjectNode input, Map<String, String> query) {
        if (ComputePublicImages.isPublicProject(project)) {
            throw GcpException.permissionDenied("Required 'compute.images.create' permission for 'projects/" + project + "'");
        }
        if (path.startsWith("global/") && UNSCOPED_ACTION.matcher(path.substring(7)).matches()) {
            throw GcpException.notFound("Unknown Compute resource path: " + path);
        }
        if (UNSCOPED_ACTION.matcher(path).matches()) { path = "global/" + path; }
        Context c = context(project, path, state(project));
        ObjectNode body = input == null ? object() : input.deepCopy();
        c.query = query;
        if (c.collection().equals("operations")) {
            ComputeOperation op = operation(c);
            if (verb.equals("POST") && "wait".equals(c.action)) { return op.response.deepCopy(); }
            if (verb.equals("DELETE") && c.action == null) {
                // Deleting the operation handle does not cancel the resource transition.
                if (JsonNodes.text(op.response.path("status")).equals("DONE")) { c.state.operations.remove(c.key()); }
                else { op.deleted = true; }
                save(project, c.state);
                return object();
            }
            throw GcpException.unimplemented("Unsupported operations method");
        }
        ComputeResourceHandler handler = handler(c);
        if (verb.equals("DELETE") && c.collection().equals("routes")) { ComputeRouteResources.requireDeletable(c); }
        if (verb.equals("POST") && "listNetworkEndpoints".equals(c.action)) {
            if (!c.collection().equals("networkEndpointGroups")) { throw GcpException.unimplemented("Unknown action"); }
            c.require(c.key());
            ObjectNode result = page(c, c.state.endpoints.getOrDefault(c.key(), List.of()).stream()
                    .map(e -> { ObjectNode item = object(); item.set("networkEndpoint", e); return item; }).toList(), query);
            result.put("kind", "compute#networkEndpointGroupsListNetworkEndpoints");
            return result;
        }
        if (verb.equals("POST") && IAM_POLICY_COLLECTIONS.contains(c.collection())
                && ("setIamPolicy".equals(c.action) || "testIamPermissions".equals(c.action))) {
            String policyName = policyName(project, c.require(c.key()));
            return "setIamPolicy".equals(c.action) ? setIamPolicy(policyName, body) : testIamPermissions(policyName, body);
        }
        String requestId = query.get("requestId");
        String requestKey = requestKey(verb, path, requestId);
        ObjectNode prior = priorOperation(c.state, requestKey);
        if (prior != null) { return prior; }
        Change change = new Change();
        try {
            apply(change, c, handler, path, verb, body, query);
        } catch (ComputeOperationFailure failure) {
            // The change is dropped with the snapshot it was made on; only the failed operation is saved.
            ComputeProject kept = state(project);
            // The failed operation names the id the dropped resource had, so that id is not handed out again.
            kept.sequence = Math.max(kept.sequence, change.context.state.sequence);
            change.context = context(project, change.context.key(), kept);
            change.context.failure = failure.fields();
            failure.leaveTrace(change.context);
        }
        return operation(change.context, change.resource, change.operationType, requestId, requestKey);
    }
    /** What one mutation changed, known before its handler runs so that a failed operation can name it too. */
    private static final class Change {
        private Context context;
        private ObjectNode resource;
        private String operationType;

        private void set(Context context, ObjectNode resource, String operationType) {
            this.context = context;
            this.resource = resource;
            this.operationType = operationType;
        }
    }
    private void apply(Change change, Context c, ComputeResourceHandler handler, String path, String verb, ObjectNode body,
                       Map<String, String> query) {
        String project = c.project();
        ObjectNode resource;
        String operationType;
        if (verb.equals("POST") && c.name() == null) {
            name(required(body, "name"));
            c = context(project, path + "/" + JsonNodes.text(body.path("name")), c.state);
            c.query = query;
            if (c.scope().startsWith("zones/") && !catalogZone(c.scope().substring(6))) {
                throw GcpException.notFound("Unknown zone: " + c.scope().substring(6));
            }
            if (c.state.resources.containsKey(c.key())) { throw GcpException.alreadyExists("Resource already exists: " + c.key()); }
            resource = body;
            c.identify(resource);
            if (LABELLED.contains(c.collection())) {
                labels(resource.path("labels")); resource.put("labelFingerprint", fingerprint());
            }
            change.set(c, resource, "insert");
            handler.create(c, resource);
            c.put(c.key(), resource);
            operationType = "insert";
        } else {
            resource = c.require(c.key());
            // Numeric IDs resolve to the same canonical key as resource names.
            c = context(project, localPath(project, JsonNodes.text(resource.path("selfLink")))
                    + (c.action == null ? "" : "/" + c.action), c.state);
            c.query = query;
            c.ready(resource);
            if (verb.equals("DELETE") && c.action == null) {
                handler.delete(c, resource);
                c.noReferences(JsonNodes.text(resource.path("selfLink")), c.key());
                c.state.resources.remove(c.key());
                c.state.diskImages.remove(c.key());
                if (IAM_POLICY_COLLECTIONS.contains(c.collection())) { c.dropIamPolicy(c.key()); }
                operationType = "delete";
            } else if (verb.equals("POST") && "setLabels".equals(c.action) && LABELLED.contains(c.collection())) {
                checkFingerprint(resource, body, "labelFingerprint");
                labels(body.path("labels"));
                resource.set("labels", body.has("labels") ? body.get("labels") : object());
                resource.put("labelFingerprint", fingerprint());
                operationType = "setLabels";
            } else if (c.action != null && verb.equals(handler.actionVerb(c.action))) {
                operationType = handler.actionOperationType(c, c.action);
                change.set(c, resource, operationType);
                handler.action(c, resource, c.action, body, query);
            } else if ((verb.equals("PATCH") || verb.equals("PUT")) && c.action == null) {
                operationType = handler.updateOperationType(c, body, verb);
                change.set(c, resource, operationType);
                handler.update(c, resource, body, verb);
            } else { throw GcpException.unimplemented("Unsupported Compute method"); }
        }
        change.set(c, resource, operationType);
    }
    /** The policy name is canonical, so a numeric ID and a resource name reach the same policy. */
    private static String policyName(String project, ObjectNode resource) {
        return "projects/" + project + "/" + localPath(project, JsonNodes.text(resource.path("selfLink")));
    }
    /** Compute IAM policies live in the shared IAM policy store; the flat body is the API's deprecated form. */
    private ObjectNode setIamPolicy(String policyName, ObjectNode body) {
        ObjectNode policy = body.has("policy") ? requireObject(body.get("policy"), "policy") : body;
        if (policy.has("version") && !policy.get("version").isIntegralNumber()) {
            throw GcpException.invalidArgument("Policy version must be an integer");
        }
        if (policy.has("etag") && !policy.get("etag").isString()) {
            throw GcpException.invalidArgument("Policy etag must be a string");
        }
        objectArray(policy, "bindings");
        Map<String, Object> values = JSON.convertValue(policy, new TypeReference<Map<String, Object>>() {});
        StoredPolicy stored = IamPolicyCodec.fromJsonMap(values);
        return JSON.valueToTree(iamService.setPolicy(policyName, stored));
    }
    private ObjectNode testIamPermissions(String policyName, ObjectNode body) {
        List<String> requested = new ArrayList<>();
        body.path("permissions").forEach(permission -> requested.add(JsonNodes.text(permission)));
        ObjectNode result = object();
        ArrayNode granted = result.putArray("permissions");
        iamService.testPermissions(policyName, requested).forEach(granted::add);
        return result;
    }
    /**
     * Each policy goes away under its IAM policy lock together with the saved resource removal, so no policy write
     * can land between the two and survive for a recreated name. All the locks are taken up front, in the shared
     * order, because other IAM calls hold several of them too.
     */
    private void saveDroppingPolicies(String project, ComputeProject state, List<String> policies) {
        iamService.withPolicyLocks(policies, () -> {
            saveDroppingLockedPolicies(project, state, policies);
            return null;
        });
    }
    private void saveDroppingLockedPolicies(String project, ComputeProject state, List<String> policies) {
        if (policies.isEmpty()) {
            save(project, state);
            return;
        }
        iamService.deleteResourceAndPolicy(policies.getFirst(),
                () -> saveDroppingLockedPolicies(project, state, policies.subList(1, policies.size())));
    }
    public synchronized ObjectNode project(String project) {
        Context c = context(project, "global/operations", state(project));
        if (c.state.creationTimestamp == null) {
            c.state.creationTimestamp = Instant.now().toString();
            commonInstanceMetadata(c.state);
            save(project, c.state);
        }
        ObjectNode result = object().put("kind", "compute#project").put("id", ProjectNumbers.of(project))
                .put("name", project).put("creationTimestamp", c.state.creationTimestamp)
                .put("selfLink", "https://www.googleapis.com/compute/v1/projects/" + project)
                .put("defaultServiceAccount", ProjectNumbers.of(project) + "-compute@developer.gserviceaccount.com")
                .put("defaultNetworkTier", "PREMIUM").put("xpnProjectStatus", "UNSPECIFIED_XPN_PROJECT_STATUS");
        result.set("commonInstanceMetadata", commonInstanceMetadata(c.state).deepCopy());
        return result;
    }
    public synchronized ObjectNode setCommonInstanceMetadata(String project, ObjectNode input, Map<String, String> query) {
        Context c = context(project, "global/operations", state(project));
        ObjectNode body = input == null ? object() : input.deepCopy();
        String requestId = query.get("requestId");
        String requestKey = requestKey("POST", "setCommonInstanceMetadata", requestId);
        ObjectNode prior = priorOperation(c.state, requestKey);
        if (prior != null) { return prior; }
        ObjectNode current = commonInstanceMetadata(c.state);
        checkFingerprint(current, body, "fingerprint");
        metadataItems(body);
        ObjectNode replacement = object().put("kind", "compute#metadata").put("fingerprint", fingerprint());
        if (body.has("items")) { replacement.set("items", body.get("items")); }
        c.state.commonInstanceMetadata = replacement;
        if (c.state.creationTimestamp == null) { c.state.creationTimestamp = Instant.now().toString(); }
        // Project ssh-keys reach every running guest, whose agent applies them as they change, and every guest still
        // starting, whose boot may already have read the old keys.
        for (Map.Entry<String, ObjectNode> entry : c.state.resources.entrySet()) {
            if (entry.getKey().matches("zones/[^/]+/instances/[^/]+")
                    && STARTED.contains(JsonNodes.text(entry.getValue().path("status")))) {
                c.runtime(ComputeInstanceRuntime.Kind.METADATA, entry.getValue());
            }
        }
        ObjectNode target = object().put("selfLink", "https://www.googleapis.com/compute/v1/projects/" + project)
                .put("id", ProjectNumbers.of(project));
        return operation(c, target, "setCommonInstanceMetadata", requestId, requestKey);
    }
    private ObjectNode commonInstanceMetadata(ComputeProject state) {
        if (state.commonInstanceMetadata == null) {
            state.commonInstanceMetadata = object().put("kind", "compute#metadata").put("fingerprint", fingerprint());
        }
        return state.commonInstanceMetadata;
    }
    /** Validates metadata items as GCE does: a key matching [a-zA-Z0-9-_]{1,128}, a string value, no repeated key. */
    static void metadataItems(ObjectNode metadata) {
        Set<String> keys = new HashSet<>();
        for (ObjectNode item : objectArray(metadata, "items")) {
            String key = required(item, "key");
            if (!METADATA_KEY.matcher(key).matches()) { throw GcpException.invalidArgument("Invalid metadata key: " + key); }
            if (!item.path("value").isString()) { throw GcpException.invalidArgument("Missing or invalid value for metadata key " + key); }
            if (JsonNodes.text(item.path("value")).getBytes(StandardCharsets.UTF_8).length > METADATA_VALUE_MAX_BYTES) {
                throw GcpException.invalidArgument("Value for metadata key " + key + " exceeds 256 KiB");
            }
            if (!keys.add(key)) { throw GcpException.invalidArgument("Duplicate metadata key: " + key); }
        }
    }
    private static String requestKey(String verb, String path, String requestId) {
        if (requestId == null) { return null; }
        try {
            UUID id = UUID.fromString(requestId);
            if (!id.toString().equalsIgnoreCase(requestId) || id.equals(new UUID(0, 0))) { throw new IllegalArgumentException(); }
        } catch (IllegalArgumentException e) { throw GcpException.invalidArgument("requestId must be a nonzero UUID"); }
        return verb + " " + path + " " + requestId;
    }
    private static ObjectNode priorOperation(ComputeProject state, String requestKey) {
        String prior = requestKey == null ? null : state.requests.get(requestKey);
        if (prior == null) { return null; }
        ComputeOperation op = state.operations.get(prior);
        if (op != null && !op.deleted) { return op.response.deepCopy(); }
        throw GcpException.alreadyExists("The request has already completed and its operation was deleted");
    }
    private ObjectNode operation(Context c, ObjectNode resource, String operationType, String requestId, String requestKey) {
        ComputeOperation op = new ComputeOperation();
        long now = System.currentTimeMillis();
        long delay = Math.max(2, config.services().compute().operationDelayMs());
        op.startedAt = now + delay / 2;
        op.readyAt = now + delay;
        op.finalStates.putAll(c.finalStates);
        op.awaitRuntime = !c.intents.isEmpty();
        op.failure = c.failure;
        String operationName = "operation-" + UUID.randomUUID();
        String operationKey = c.scope() + "/operations/" + operationName;
        op.response = object().put("kind", "compute#operation").put("id", Long.toString(++c.state.sequence))
                .put("name", operationName).put("operationType", operationType).put("targetLink", JsonNodes.text(resource.path("selfLink")))
                .put("targetId", JsonNodes.text(resource.path("id"))).put("status", "PENDING").put("progress", 0)
                .put("insertTime", Instant.ofEpochMilli(now).toString()).put("selfLink", c.link(operationKey));
        if (c.scope().startsWith("zones/")) { op.response.put("zone", c.link(c.scope())); }
        if (c.scope().startsWith("regions/")) { op.response.put("region", c.link(c.scope())); }
        if (requestId != null) { op.response.put("clientOperationId", requestId); c.state.requests.put(requestKey, operationKey); }
        c.state.operations.put(operationKey, op);
        saveDroppingPolicies(c.project, c.state, c.droppedPolicies);
        if (op.awaitRuntime) { runtime.submit(operationKey, List.copyOf(c.intents)); }
        return op.response.deepCopy();
    }
    /** Images of a public image project are readable by every project; nothing else in it is. */
    private ObjectNode publicImage(String project, String path, Map<String, String> query) {
        String[] parts = path.split("/");
        if (parts.length >= 2 && parts[0].equals("global") && parts[1].equals("images")) {
            if (parts.length == 2) {
                return page(context(project, path, new ComputeProject()), ComputePublicImages.images(project), query);
            }
            if (parts.length == 3) {
                return ComputePublicImages.image(project, parts[2])
                        .orElseThrow(() -> GcpException.notFound("The resource 'projects/" + project + "/global/images/" + parts[2] + "' was not found"));
            }
            if (parts.length == 4 && parts[2].equals("family")) {
                return ComputePublicImages.fromFamily(project, parts[3])
                        .orElseThrow(() -> GcpException.notFound("The resource 'projects/" + project + "/global/images/family/" + parts[3] + "' was not found"));
            }
        }
        throw GcpException.permissionDenied("Required 'compute.projects.get' permission for 'projects/" + project + "'");
    }
    private ComputeOperation operation(Context c) {
        ComputeOperation op = c.state.operations.get(c.key());
        if (op == null || op.deleted) { throw GcpException.notFound("Operation not found: " + c.key()); }
        return op;
    }
    public ObjectNode page(Context c, List<ObjectNode> input, Map<String, String> query) {
        int limit = integer(query.getOrDefault("maxResults", "500"), 0, 500, "maxResults");
        if (limit == 0) { limit = 500; }
        String filter = query.getOrDefault("filter", "");
        Predicate<ObjectNode> predicate = filter(filter);
        String order = query.getOrDefault("orderBy", "name");
        if (!Set.of("name", "creationTimestamp desc").contains(order)) { throw GcpException.invalidArgument("Unsupported orderBy"); }
        Comparator<ObjectNode> comparator = Comparator.comparing(r -> JsonNodes.text(r.path(order.startsWith("creation") ? "creationTimestamp" : "name")));
        if (order.endsWith("desc")) { comparator = comparator.reversed(); }
        comparator = comparator.thenComparing(r -> JsonNodes.text(r.path("selfLink")));
        List<ObjectNode> rows = input.stream().filter(predicate).sorted(comparator).toList();
        String context = c.project + "/" + c.scope + "/" + c.collection + "|" + filter + "|" + order;
        int offset = 0;
        if (query.containsKey("pageToken") && !query.get("pageToken").isEmpty()) {
            try {
                String token = new String(Base64.getUrlDecoder().decode(query.get("pageToken")), StandardCharsets.UTF_8);
                int split = token.lastIndexOf('\n');
                if (!token.substring(0, split).equals(context)) { throw new IllegalArgumentException(); }
                offset = Integer.parseInt(token.substring(split + 1));
                if (offset < 0 || offset > rows.size()) { throw new IllegalArgumentException(); }
            } catch (RuntimeException e) { throw GcpException.invalidArgument("Invalid pageToken for this request"); }
        }
        int end = Math.min(offset + limit, rows.size());
        ObjectNode response = object().put("kind", "compute#" + listKind(c.collection) + "List");
        var items = response.putArray("items");
        rows.subList(offset, end).forEach(r -> items.add(r.deepCopy()));
        if (end < rows.size()) { response.put("nextPageToken", Base64.getUrlEncoder().withoutPadding()
                .encodeToString((context + "\n" + end).getBytes(StandardCharsets.UTF_8))); }
        return response;
    }
    private static Predicate<ObjectNode> filter(String expression) {
        if (expression.isBlank()) { return r -> true; }
        List<Predicate<ObjectNode>> conditions = new ArrayList<>();
        for (String term : expression.split("(?i)\\s+AND\\s+")) {
            var match = Pattern.compile("\\(?\\s*(name|id|status|family|labels\\.[a-z0-9_-]+)\\s*(=|!=|:)\\s*\"?([^\"()]+?)\"?\\s*\\)?").matcher(term.strip());
            if (!match.matches()) { throw GcpException.invalidArgument("Unsupported filter expression: " + term); }
            String field = match.group(1), operator = match.group(2), value = match.group(3).strip();
            conditions.add(r -> {
                JsonNode actual = field.startsWith("labels.") ? r.path("labels").path(field.substring(7)) : r.path(field);
                boolean equal = value.equals("*") ? !actual.isMissingNode() : JsonNodes.text(actual).equals(value);
                return operator.equals("!=") ? !equal : equal;
            });
        }
        return r -> conditions.stream().allMatch(p -> p.test(r));
    }
    static Map<String, String> bodyToQuery(ObjectNode body) {
        Map<String, String> query = new HashMap<>();
        body.properties().forEach(e -> query.put(e.getKey(), JsonNodes.text(e.getValue())));
        return query;
    }
    static ObjectNode requireObject(JsonNode node, String field) {
        if (!(node instanceof ObjectNode object)) {
            throw GcpException.invalidArgument(field + " must be a JSON object");
        }
        return object;
    }
    static ObjectNode objectField(ObjectNode parent, String field) {
        return parent.has(field) ? requireObject(parent.get(field), field) : parent.putObject(field);
    }
    static List<ObjectNode> objectArray(ObjectNode parent, String field) {
        JsonNode node = parent.path(field);
        if (node.isMissingNode()) { return List.of(); }
        if (!node.isArray()) { throw GcpException.invalidArgument(field + " must be a JSON array"); }
        List<ObjectNode> result = new ArrayList<>();
        for (int i = 0; i < node.size(); i++) { result.add(requireObject(node.get(i), field + "[" + i + "]")); }
        return result;
    }
    public static ObjectNode object() { return JSON.createObjectNode(); }
    private static String listKind(String collection) {
        return collection.equals("sslPolicies") ? collection : singular(collection);
    }
    static String singular(String collection) {
        return switch (collection) {
            case "addresses" -> "address"; case "targetHttpProxies" -> "targetHttpProxy";
            case "targetHttpsProxies" -> "targetHttpsProxy"; case "sslPolicies" -> "sslPolicy";
            case "urlMaps" -> "urlMap"; case "resourcePolicies" -> "resourcePolicy"; default -> collection.substring(0, collection.length() - 1);
        };
    }
    public static String required(ObjectNode body, String field) {
        JsonNode value = body.get(field);
        if (value == null || !value.isString() || JsonNodes.text(value).isBlank()) { throw GcpException.invalidArgument("Missing or invalid " + field); }
        return JsonNodes.text(value);
    }
    public static void name(String value) {
        if (!NAME.matcher(value).matches()) { throw GcpException.invalidArgument("Invalid resource name: " + value); }
    }
    public static int integer(String value, int min, int max, String field) {
        try { int n = Integer.parseInt(value); if (n >= min && n <= max) { return n; } }
        catch (NumberFormatException ignored) {}
        throw GcpException.invalidArgument("Invalid " + field);
    }
    public static String fingerprint() { return Base64.getEncoder().encodeToString(UUID.randomUUID().toString().getBytes(StandardCharsets.UTF_8)); }
    public static void checkFingerprint(ObjectNode existing, ObjectNode input, String field) {
        if (!JsonNodes.text(existing.path(field)).equals(JsonNodes.text(input.path(field))) || !input.hasNonNull(field)) {
            throw GcpException.conditionNotMet("Supplied " + field + " does not match the current resource");
        }
    }
    public static void labels(JsonNode labels) {
        if (labels.isMissingNode()) { return; }
        if (!labels.isObject() || labels.size() > 64) { throw GcpException.invalidArgument("Invalid labels"); }
        labels.properties().forEach(e -> {
            if (!e.getKey().matches("[a-z][a-z0-9_-]{0,62}") || !e.getValue().isString()
                    || !JsonNodes.text(e.getValue()).matches("[a-z0-9_-]{0,63}")) { throw GcpException.invalidArgument("Invalid label"); }
        });
    }
    static String localPath(String project, String ref) {
        String path = ref;
        int at = path.indexOf("projects/");
        if (at >= 0) {
            path = path.substring(at + 9);
            if (!path.startsWith(project + "/")) { throw GcpException.invalidArgument("Cross-project Compute references are not implemented"); }
            path = path.substring(project.length() + 1);
        }
        if (path.contains("..") || path.contains("?") || path.contains("#") || path.startsWith("/")) { throw GcpException.invalidArgument("Invalid resource reference"); }
        return path;
    }
    public final class Context {
        private final String project, scope, collection, name, action;
        public final ComputeProject state;
        private Map<String, String> finalStates = new LinkedHashMap<>();
        private List<ComputeInstanceRuntime.Intent> intents = new ArrayList<>();
        private List<String> droppedPolicies = new ArrayList<>();
        private Map<String, String> query = Map.of();
        private ObjectNode failure;
        Context(String project, String scope, String collection, String name, String action, ComputeProject state) {
            this.project = project; this.scope = scope; this.collection = collection; this.name = name; this.action = action; this.state = state;
        }
        public String project() { return project; }
        public String scope() { return scope; }
        public String collection() { return collection; }
        public String name() { return name; }
        public String option(String name, String fallback) { return query.getOrDefault(name, fallback); }
        public String key() { return (scope.isEmpty() ? "" : scope + "/") + collection + "/" + name; }
        public ObjectNode object() { return ComputeService.object(); }
        public String link(String path) { return "https://www.googleapis.com/compute/v1/projects/" + project + "/" + path; }
        public String path(String ref) { return localPath(project, ref); }
        /** Removes the IAM policy of a resource this mutation deletes, once the mutation is saved. */
        public void dropIamPolicy(String key) { droppedPolicies.add("projects/" + project + "/" + key); }
        public Context child(String path) {
            Context child = context(project, path, state);
            child.finalStates = finalStates;
            child.intents = intents;
            child.droppedPolicies = droppedPolicies;
            return child;
        }
        public ObjectNode require(String ref) {
            String key = path(ref);
            Context target = context(project, key, state);
            if (ComputeCatalog.COLLECTIONS.contains(target.collection)) {
                return ComputeCatalog.list(target, regions(), locations).stream()
                        .filter(r -> JsonNodes.text(r.path("name")).equals(target.name)).findFirst()
                        .orElseThrow(() -> GcpException.notFound("Catalog resource not found: " + ref));
            }
            ObjectNode found = state.resources.get(key);
            if (found == null && target.name != null && target.name.matches("[0-9]+")) {
                found = state.resources.entrySet().stream().filter(e -> e.getKey().startsWith(target.scope + "/" + target.collection + "/")
                        && JsonNodes.text(e.getValue().path("id")).equals(target.name)).map(Map.Entry::getValue).findFirst().orElse(null);
            }
            if (found == null) { throw GcpException.notFound("Resource not found: " + ref); }
            return found;
        }
        public ObjectNode reference(ObjectNode body, String field, String expectedCollection) {
            String ref = required(body, field);
            if (expectedCollection.equals("images") && ComputePublicImages.isPublicReference(ref)) {
                ObjectNode image = ComputePublicImages.resolve(ref)
                        .orElseThrow(() -> GcpException.notFound("The resource '" + ref + "' was not found"));
                body.put(field, JsonNodes.text(image.path("selfLink")));
                return image;
            }
            String path = path(ref);
            if (!path.contains("/" + expectedCollection + "/")) { throw GcpException.invalidArgument("Invalid " + field + " reference"); }
            ObjectNode result = require(path); ready(result);
            body.put(field, JsonNodes.text(result.path("selfLink")));
            return result;
        }
        public void put(String key, ObjectNode value) { state.resources.put(key, value); }
        public List<String> regions() { return ComputeService.this.regions(); }
        /** Gives a new resource the identity fields every Compute resource has. */
        void identify(ObjectNode resource) {
            resource.put("id", Long.toString(++state.sequence)).put("kind", "compute#" + singular(collection))
                    .put("selfLink", link(key())).put("creationTimestamp", Instant.now().toString());
            if (scope.startsWith("zones/")) { resource.put("zone", link(scope)); }
            if (scope.startsWith("regions/")) { resource.put("region", link(scope)); }
        }
        /**
         * Records a container step for an instance, run once the mutation is committed. Nothing is recorded in mock
         * mode. LAUNCH and START carry the boot image's Docker image and the machine type's vCPUs and memory.
         */
        public void runtime(ComputeInstanceRuntime.Kind kind, ObjectNode instance) {
            if (!runtime.enabled()) { return; }
            String image = null;
            int cpus = 0, memoryMb = 0;
            List<Integer> ports = List.of();
            if (kind == ComputeInstanceRuntime.Kind.LAUNCH || kind == ComputeInstanceRuntime.Kind.START) {
                ports = ComputeFirewallPorts.forInstance(state, instance);
                image = bootDockerImage(instance);
                String machine = JsonNodes.text(instance.path("machineType"));
                Optional<ComputeCatalog.MachineShape> shape = ComputeCatalog.machineShape(machine.substring(machine.lastIndexOf('/') + 1));
                if (shape.isPresent()) {
                    cpus = shape.get().cpus();
                    memoryMb = shape.get().memoryMb();
                }
            }
            String zone = JsonNodes.text(instance.path("zone"), scope);
            zone = zone.substring(zone.lastIndexOf('/') + 1);
            intents.add(new ComputeInstanceRuntime.Intent(kind, project, zone, JsonNodes.text(instance.path("name")), image,
                    cpus, memoryMb, guestMetadata(state, instance), ports));
        }
        private String bootDockerImage(ObjectNode instance) {
            ObjectNode image = bootImage(state, project, instance);
            return image == null ? images.dockerImage(null, null)
                    : images.dockerImage(JsonNodes.text(image.path("name"), null), JsonNodes.text(image.path("family"), null));
        }
        public void transition(ObjectNode resource, String initial, String terminal) {
            resource.put("status", initial);
            finalStates.put(path(JsonNodes.text(resource.path("selfLink"))), terminal);
        }
        public void ready(ObjectNode resource) {
            if (Set.of("PROVISIONING", "STAGING", "STOPPING", "CREATING", "PENDING", "DELETING").contains(JsonNodes.text(resource.path("status")))) {
                throw GcpException.failedPrecondition("Resource operation is still in progress");
            }
        }
        public void scope(String expected) {
            if (!(expected.equals("global") ? scope.equals("global") : scope.startsWith(expected + "/"))) {
                throw GcpException.invalidArgument("Invalid scope for " + collection);
            }
        }
        public void noReferences(String target, String except) {
            for (var e : state.resources.entrySet()) {
                if (!e.getKey().equals(except) && references(e.getValue(), target)) {
                    String kind = IN_USE_KINDS.get(collection);
                    if (kind != null) {
                        throw GcpException.failedPrecondition("The " + kind + " resource '"
                                + ComputeFieldErrors.relative(this, except) + "' is already being used by '"
                                + ComputeFieldErrors.relative(this, e.getKey()) + "'")
                                .withReason("resourceInUseByAnotherResource");
                    }
                    throw GcpException.failedPrecondition("Resource is in use by " + e.getKey());
                }
            }
            for (var e : state.endpoints.entrySet()) {
                if (!e.getKey().equals(except) && e.getValue().stream().anyMatch(n -> references(n, target))) {
                    throw GcpException.failedPrecondition("Resource is in use by " + e.getKey());
                }
            }
        }
        private boolean references(JsonNode node, String target) {
            if (node.isString()) { return JsonNodes.text(node).equals(target); }
            if (node.isContainer()) {
                for (var entry : node.properties()) {
                    if (Set.of("sourceDisk", "sourceImage", "sourceSnapshot", "nextHopInstance", "peerings").contains(entry.getKey())) { continue; }
                    if (references(entry.getValue(), target)) { return true; }
                }
                if (node.isArray()) { for (JsonNode value : node) { if (references(value, target)) { return true; } } }
            }
            return false;
        }
    }
}
