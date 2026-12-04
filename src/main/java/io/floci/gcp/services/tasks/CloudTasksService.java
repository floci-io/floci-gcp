package io.floci.gcp.services.tasks;

import com.google.cloud.tasks.v2.Queue;
import com.google.protobuf.FieldMask;
import io.floci.gcp.config.EmulatorConfig;
import io.floci.gcp.core.common.GcpException;
import io.floci.gcp.core.common.LocationCatalog;
import io.floci.gcp.core.common.ServiceDescriptor;
import io.floci.gcp.core.common.ServiceProtocol;
import io.floci.gcp.core.common.ServiceRegistry;
import io.floci.gcp.core.storage.StorageBackend;
import io.floci.gcp.core.storage.StorageFactory;
import io.floci.gcp.lifecycle.GrpcServerManager;
import io.floci.gcp.services.tasks.model.StoredQueue;
import io.floci.gcp.services.tasks.model.StoredTask;
import io.quarkus.runtime.StartupEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.type.TypeReference;

import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@ApplicationScoped
public class CloudTasksService {

    private static final Logger LOG = Logger.getLogger(CloudTasksService.class);

    private static final int LOCK_STRIPES = 256;

    // Striped locks keyed by full queue name. Every mutation of a queue record (create, update, pause, resume,
    // purge, delete) runs check-read-modify-write under one lock and never calls another locked method while
    // holding it, so there is no lock nesting and no lock order to violate. Task methods are not locked.
    private final Object[] locks = createLocks();

    private final StorageBackend<String, StoredQueue> queueStore;
    private final StorageBackend<String, StoredTask> taskStore;

    private final ServiceRegistry serviceRegistry;
    private final EmulatorConfig config;
    private final GrpcServerManager grpcServerManager;
    private final LocationCatalog locations;

    @Inject
    public CloudTasksService(ServiceRegistry serviceRegistry, EmulatorConfig config,
            StorageFactory storageFactory, GrpcServerManager grpcServerManager, LocationCatalog locations) {
        this.serviceRegistry = serviceRegistry;
        this.locations = locations;
        this.config = config;
        this.grpcServerManager = grpcServerManager;
        this.queueStore = storageFactory.createGlobal("cloudtasks-queues", "cloudtasks-queues.json",
                new TypeReference<Map<String, StoredQueue>>() {});
        this.taskStore = storageFactory.createGlobal("cloudtasks-tasks", "cloudtasks-tasks.json",
                new TypeReference<Map<String, StoredTask>>() {});
    }

    CloudTasksService(StorageBackend<String, StoredQueue> queueStore,
            StorageBackend<String, StoredTask> taskStore) {
        this.queueStore = queueStore;
        this.taskStore = taskStore;
        this.serviceRegistry = null;
        this.config = null;
        this.grpcServerManager = null;
        this.locations = LocationCatalog.lenient();
    }

    void onStart(@Observes StartupEvent ev) {
        serviceRegistry.register(ServiceDescriptor.builder("cloudtasks")
                .enabled(config.services().cloudtasks().enabled())
                .storageKey("cloudtasks")
                .protocol(ServiceProtocol.GRPC)
                .resourceClasses(CloudTasksController.class, CloudTasksHttpController.class)
                .api("cloudtasks.googleapis.com", "Cloud Tasks API")
                .build());
        grpcServerManager.bind(new CloudTasksController(this));
    }

    // ── Queues ─────────────────────────────────────────────────────────────────

    /**
     * Creates a queue. {@code requested.name} is the full queue name, which must sit under
     * {@code projects/{project}/locations/{location}/queues/}, or a bare queue id. Settable fields the request
     * leaves unset get GCP's defaults; output-only fields in the request are ignored.
     */
    public StoredQueue createQueue(String project, String location, Queue requested) {
        locations.requireLocation(location, LocationCatalog.Kind.REGION);
        String parent = "projects/" + project + "/locations/" + location;
        String queueId = queueId(parent, requested.getName());
        String name = parent + "/queues/" + queueId;
        LOG.infof("createQueue name=%s", name);
        Queue normalized = QueueMapper.normalize(requested);
        synchronized (lock(name)) {
            if (queueStore.get(name).isPresent()) {
                throw GcpException.alreadyExists("Queue already exists: " + name);
            }
            StoredQueue queue = new StoredQueue(name, Instant.now().toString());
            QueueMapper.copySettableFields(normalized, queue);
            queueStore.put(name, queue);
            return queue;
        }
    }

    public StoredQueue getQueue(String name) {
        LOG.debugf("getQueue name=%s", name);
        return queueStore.get(name)
                .orElseThrow(() -> GcpException.notFound("Queue not found: " + name));
    }

    public List<StoredQueue> listQueues(String project, String location) {
        LOG.debugf("listQueues project=%s location=%s", project, location);
        locations.requireListLocation(location, LocationCatalog.Kind.REGION);
        String prefix = "projects/" + project + "/locations/" + location + "/queues/";
        return queueStore.scan(k -> k.startsWith(prefix));
    }

    /**
     * Updates a queue from {@code requested}, whose name identifies it. An empty mask replaces every settable
     * field, as the API documents; otherwise only the masked fields change.
     */
    public StoredQueue updateQueue(Queue requested, FieldMask mask) {
        String name = requested.getName();
        LOG.infof("updateQueue name=%s", name);
        FieldMask validMask = QueueMapper.validMask(mask);
        synchronized (lock(name)) {
            StoredQueue queue = queueStore.get(name)
                    .orElseThrow(() -> GcpException.notFound("Queue not found: " + name));
            Queue updated = QueueMapper.applyUpdate(QueueMapper.toProto(queue), requested, validMask);
            QueueMapper.copySettableFields(updated, queue);
            queueStore.put(name, queue);
            return queue;
        }
    }

    public void deleteQueue(String name) {
        LOG.infof("deleteQueue name=%s", name);
        synchronized (lock(name)) {
            if (queueStore.get(name).isEmpty()) {
                throw GcpException.notFound("Queue not found: " + name);
            }
            String taskPrefix = name + "/tasks/";
            taskStore.scan(k -> k.startsWith(taskPrefix)).forEach(t -> taskStore.delete(t.getName()));
            queueStore.delete(name);
        }
    }

    public StoredQueue purgeQueue(String name) {
        LOG.infof("purgeQueue name=%s", name);
        synchronized (lock(name)) {
            StoredQueue queue = queueStore.get(name)
                    .orElseThrow(() -> GcpException.notFound("Queue not found: " + name));
            String taskPrefix = name + "/tasks/";
            taskStore.scan(k -> k.startsWith(taskPrefix)).forEach(t -> taskStore.delete(t.getName()));
            queue.setPurgeTime(Instant.now().toString());
            queueStore.put(name, queue);
            return queue;
        }
    }

    public StoredQueue pauseQueue(String name) {
        LOG.infof("pauseQueue name=%s", name);
        synchronized (lock(name)) {
            StoredQueue queue = queueStore.get(name)
                    .orElseThrow(() -> GcpException.notFound("Queue not found: " + name));
            queue.setState("PAUSED");
            queueStore.put(name, queue);
            return queue;
        }
    }

    public StoredQueue resumeQueue(String name) {
        LOG.infof("resumeQueue name=%s", name);
        synchronized (lock(name)) {
            StoredQueue queue = queueStore.get(name)
                    .orElseThrow(() -> GcpException.notFound("Queue not found: " + name));
            queue.setState("RUNNING");
            queueStore.put(name, queue);
            return queue;
        }
    }

    // ── Tasks ──────────────────────────────────────────────────────────────────

    public StoredTask createTask(String queueName, String taskId, String taskType,
            String httpMethod, String url, Map<String, String> headers, byte[] body,
            String appEngineHttpMethod, String relativeUri, String scheduleTime) {
        if (queueStore.get(queueName).isEmpty()) {
            throw GcpException.notFound("Queue not found: " + queueName);
        }
        String id = (taskId != null && !taskId.isBlank()) ? taskId : UUID.randomUUID().toString();
        String name = queueName + "/tasks/" + id;
        LOG.infof("createTask name=%s", name);
        if (taskStore.get(name).isPresent()) {
            throw GcpException.alreadyExists("Task already exists: " + name);
        }
        StoredTask task = new StoredTask();
        task.setName(name);
        task.setCreateTime(Instant.now().toString());
        task.setScheduleTime(scheduleTime != null ? scheduleTime : Instant.now().toString());
        task.setTaskType(taskType);
        task.setHttpMethod(httpMethod);
        task.setUrl(url);
        task.setHeaders(headers);
        task.setBody(body);
        task.setAppEngineHttpMethod(appEngineHttpMethod);
        task.setRelativeUri(relativeUri);
        taskStore.put(name, task);
        return task;
    }

    public StoredTask getTask(String name) {
        LOG.debugf("getTask name=%s", name);
        return taskStore.get(name)
                .orElseThrow(() -> GcpException.notFound("Task not found: " + name));
    }

    public List<StoredTask> listTasks(String queueName) {
        LOG.debugf("listTasks queue=%s", queueName);
        if (queueStore.get(queueName).isEmpty()) {
            throw GcpException.notFound("Queue not found: " + queueName);
        }
        String prefix = queueName + "/tasks/";
        return taskStore.scan(k -> k.startsWith(prefix));
    }

    public void deleteTask(String name) {
        LOG.infof("deleteTask name=%s", name);
        if (taskStore.get(name).isEmpty()) {
            throw GcpException.notFound("Task not found: " + name);
        }
        taskStore.delete(name);
    }

    public StoredTask runTask(String name) {
        LOG.infof("runTask name=%s", name);
        StoredTask task = taskStore.get(name)
                .orElseThrow(() -> GcpException.notFound("Task not found: " + name));
        task.setDispatchCount(task.getDispatchCount() + 1);
        taskStore.put(name, task);
        return task;
    }

    private Object lock(String queueName) {
        return locks[Math.floorMod(queueName.hashCode(), locks.length)];
    }

    private static Object[] createLocks() {
        Object[] stripes = new Object[LOCK_STRIPES];
        Arrays.setAll(stripes, ignored -> new Object());
        return stripes;
    }

    private static String queueId(String parent, String name) {
        if (name == null || name.isBlank()) {
            throw GcpException.invalidArgument("Queue name is required");
        }
        String prefix = parent + "/queues/";
        String id = name.contains("/") ? (name.startsWith(prefix) ? name.substring(prefix.length()) : null) : name;
        if (id == null || id.isEmpty() || id.contains("/")) {
            throw GcpException.invalidArgument("Queue name must be " + prefix + "QUEUE_ID, got: " + name);
        }
        return id;
    }
}
