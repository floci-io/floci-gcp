package io.floci.gcp.test;

import com.google.api.gax.core.NoCredentialsProvider;
import com.google.cloud.location.GetLocationRequest;
import com.google.cloud.location.ListLocationsRequest;
import com.google.cloud.location.Location;
import com.google.cloud.tasks.v2.*;
import com.google.protobuf.ByteString;
import com.google.protobuf.FieldMask;
import com.google.protobuf.util.Durations;
import org.junit.jupiter.api.*;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class CloudTasksTest {

    private static final String PROJECT_ID = TestFixtures.projectId();
    private static final String LOCATION = "us-central1";
    private static final String QUEUE_ID = TestFixtures.uniqueName("test-queue");
    private static final String TASK_URL = "http://localhost:8080/worker";

    private static CloudTasksClient client;
    private static String queueName;
    private static String taskName;

    // The HttpJson transport reaches the same service over the v2 REST API.
    private static final String REST_QUEUE_ID = TestFixtures.uniqueName("rest-queue");
    private static CloudTasksClient restClient;
    private static String restQueueName;
    private static String restTaskName;

    @BeforeAll
    static void setUp() throws IOException {
        client = TestFixtures.cloudTasksClient();
        queueName = "projects/" + PROJECT_ID + "/locations/" + LOCATION + "/queues/" + QUEUE_ID;
        restClient = CloudTasksClient.create(CloudTasksSettings.newHttpJsonBuilder()
                .setEndpoint(TestFixtures.endpoint())
                .setCredentialsProvider(NoCredentialsProvider.create())
                .build());
        restQueueName = "projects/" + PROJECT_ID + "/locations/" + LOCATION + "/queues/" + REST_QUEUE_ID;
    }

    @AfterAll
    static void tearDown() {
        if (client != null) {
            client.close();
        }
        if (restClient != null) {
            restClient.close();
        }
    }

    @Test
    @Order(1)
    void createQueue() {
        LocationName parent = LocationName.of(PROJECT_ID, LOCATION);

        Queue queue = Queue.newBuilder()
                .setName(queueName)
                .setRateLimits(RateLimits.newBuilder()
                        .setMaxDispatchesPerSecond(100)
                        .setMaxConcurrentDispatches(10)
                        .build())
                .setRetryConfig(RetryConfig.newBuilder()
                        .setMaxAttempts(5)
                        .build())
                .build();

        Queue created = client.createQueue(parent, queue);
        assertThat(created.getName()).isEqualTo(queueName);
        assertThat(created.getState()).isEqualTo(Queue.State.RUNNING);
    }

    @Test
    @Order(2)
    void getQueue() {
        Queue queue = client.getQueue(queueName);
        assertThat(queue.getName()).isEqualTo(queueName);
        assertThat(queue.getState()).isEqualTo(Queue.State.RUNNING);
        assertThat(queue.getRateLimits().getMaxDispatchesPerSecond()).isEqualTo(100.0);
        assertThat(queue.getRetryConfig().getMaxAttempts()).isEqualTo(5);
    }

    @Test
    @Order(3)
    void listQueues() {
        LocationName parent = LocationName.of(PROJECT_ID, LOCATION);
        List<Queue> queues = new ArrayList<>();
        client.listQueues(parent).iterateAll().forEach(queues::add);

        assertThat(queues).isNotEmpty();
        assertThat(queues).anyMatch(q -> q.getName().equals(queueName));
    }

    @Test
    @Order(4)
    void createTask() {
        QueueName parent = QueueName.of(PROJECT_ID, LOCATION, QUEUE_ID);

        Task task = Task.newBuilder()
                .setHttpRequest(HttpRequest.newBuilder()
                        .setUrl(TASK_URL)
                        .setHttpMethod(HttpMethod.POST)
                        .setBody(ByteString.copyFromUtf8("{\"job\":\"process\"}"))
                        .putHeaders("Content-Type", "application/json")
                        .build())
                .build();

        Task created = client.createTask(parent, task);
        taskName = created.getName();

        assertThat(taskName).contains(QUEUE_ID);
        assertThat(created.getHttpRequest().getUrl()).isEqualTo(TASK_URL);
        assertThat(created.getHttpRequest().getHttpMethod()).isEqualTo(HttpMethod.POST);
    }

    @Test
    @Order(5)
    void getTask() {
        Task task = client.getTask(taskName);
        assertThat(task.getName()).isEqualTo(taskName);
        assertThat(task.getHttpRequest().getUrl()).isEqualTo(TASK_URL);
        assertThat(task.getDispatchCount()).isEqualTo(0);
    }

    @Test
    @Order(6)
    void listTasks() {
        QueueName parent = QueueName.of(PROJECT_ID, LOCATION, QUEUE_ID);
        List<Task> tasks = new ArrayList<>();
        client.listTasks(parent).iterateAll().forEach(tasks::add);

        assertThat(tasks).isNotEmpty();
        assertThat(tasks).anyMatch(t -> t.getName().equals(taskName));
    }

    @Test
    @Order(7)
    void pauseQueue() {
        Queue paused = client.pauseQueue(queueName);
        assertThat(paused.getState()).isEqualTo(Queue.State.PAUSED);
    }

    @Test
    @Order(8)
    void resumeQueue() {
        Queue resumed = client.resumeQueue(queueName);
        assertThat(resumed.getState()).isEqualTo(Queue.State.RUNNING);
    }

    @Test
    @Order(9)
    void deleteTask() {
        client.deleteTask(taskName);

        QueueName parent = QueueName.of(PROJECT_ID, LOCATION, QUEUE_ID);
        List<Task> tasks = new ArrayList<>();
        client.listTasks(parent).iterateAll().forEach(tasks::add);

        assertThat(tasks).noneMatch(t -> t.getName().equals(taskName));
    }

    @Test
    @Order(10)
    void deleteQueue() {
        client.deleteQueue(queueName);

        LocationName parent = LocationName.of(PROJECT_ID, LOCATION);
        List<Queue> queues = new ArrayList<>();
        client.listQueues(parent).iterateAll().forEach(queues::add);

        assertThat(queues).noneMatch(q -> q.getName().equals(queueName));
    }

    @Test
    @Order(11)
    void listAndGetLocations() {
        List<String> ids = new ArrayList<>();
        client.listLocations(ListLocationsRequest.newBuilder()
                        .setName("projects/" + PROJECT_ID).build())
                .iterateAll().forEach(location -> ids.add(location.getLocationId()));
        assertThat(ids).contains(LOCATION);

        Location location = client.getLocation(
                GetLocationRequest.newBuilder()
                        .setName("projects/" + PROJECT_ID + "/locations/" + LOCATION).build());
        assertThat(location.getName()).isEqualTo("projects/" + PROJECT_ID + "/locations/" + LOCATION);
    }

    // ── HttpJson (REST) transport ──────────────────────────────────────────────

    @Test
    @Order(12)
    void restCreateQueue() {
        Queue created = restClient.createQueue(LocationName.of(PROJECT_ID, LOCATION), Queue.newBuilder()
                .setName(restQueueName)
                .setRateLimits(RateLimits.newBuilder().setMaxDispatchesPerSecond(100).setMaxConcurrentDispatches(50))
                .setRetryConfig(RetryConfig.newBuilder().setMaxAttempts(-1)
                        .setMaxRetryDuration(Durations.fromSeconds(3024000)).setMinBackoff(Durations.fromSeconds(1))
                        .setMaxBackoff(Durations.fromSeconds(86400)).setMaxDoublings(17))
                .setStackdriverLoggingConfig(StackdriverLoggingConfig.newBuilder().setSamplingRatio(0.5))
                .setAppEngineRoutingOverride(AppEngineRouting.newBuilder().setService("payment").setVersion("test"))
                .build());

        assertThat(created.getName()).isEqualTo(restQueueName);
        assertThat(created.getState()).isEqualTo(Queue.State.RUNNING);
        assertThat(created.getRetryConfig().getMaxAttempts()).isEqualTo(-1);
    }

    @Test
    @Order(13)
    void restGetQueue() {
        Queue queue = restClient.getQueue(restQueueName);

        assertThat(queue.getRateLimits().getMaxDispatchesPerSecond()).isEqualTo(100.0);
        assertThat(queue.getRateLimits().getMaxConcurrentDispatches()).isEqualTo(50);
        assertThat(queue.getRetryConfig().getMaxAttempts()).isEqualTo(-1);
        assertThat(queue.getRetryConfig().getMaxRetryDuration()).isEqualTo(Durations.fromSeconds(3024000));
        assertThat(queue.getRetryConfig().getMinBackoff()).isEqualTo(Durations.fromSeconds(1));
        assertThat(queue.getRetryConfig().getMaxBackoff()).isEqualTo(Durations.fromSeconds(86400));
        assertThat(queue.getRetryConfig().getMaxDoublings()).isEqualTo(17);
        assertThat(queue.getStackdriverLoggingConfig().getSamplingRatio()).isEqualTo(0.5);
        assertThat(queue.getAppEngineRoutingOverride().getService()).isEqualTo("payment");
        assertThat(queue.getAppEngineRoutingOverride().getVersion()).isEqualTo("test");
    }

    @Test
    @Order(14)
    void restUpdateQueue() {
        Queue updated = restClient.updateQueue(Queue.newBuilder().setName(restQueueName)
                .setRateLimits(RateLimits.newBuilder().setMaxDispatchesPerSecond(10))
                .build(), FieldMask.newBuilder().addPaths("rate_limits.max_dispatches_per_second").build());

        assertThat(updated.getRateLimits().getMaxDispatchesPerSecond()).isEqualTo(10.0);
        assertThat(updated.getRateLimits().getMaxConcurrentDispatches()).isEqualTo(50);
        assertThat(updated.getRetryConfig().getMaxAttempts()).isEqualTo(-1);
    }

    @Test
    @Order(15)
    void restListQueues() {
        List<Queue> queues = new ArrayList<>();
        restClient.listQueues(LocationName.of(PROJECT_ID, LOCATION)).iterateAll().forEach(queues::add);

        assertThat(queues).anyMatch(q -> q.getName().equals(restQueueName));
    }

    @Test
    @Order(16)
    void restCreateGetAndListTask() {
        QueueName parent = QueueName.of(PROJECT_ID, LOCATION, REST_QUEUE_ID);
        Task created = restClient.createTask(parent, Task.newBuilder()
                .setHttpRequest(HttpRequest.newBuilder()
                        .setUrl(TASK_URL)
                        .setHttpMethod(HttpMethod.POST)
                        .setBody(ByteString.copyFromUtf8("{\"job\":\"process\"}"))
                        .putHeaders("Content-Type", "application/json"))
                .build());
        restTaskName = created.getName();

        assertThat(restTaskName).contains(REST_QUEUE_ID);
        assertThat(created.getHttpRequest().getBody().toStringUtf8()).isEqualTo("{\"job\":\"process\"}");

        Task fetched = restClient.getTask(restTaskName);
        assertThat(fetched.getHttpRequest().getUrl()).isEqualTo(TASK_URL);
        assertThat(fetched.getHttpRequest().getHttpMethod()).isEqualTo(HttpMethod.POST);

        List<Task> tasks = new ArrayList<>();
        restClient.listTasks(parent).iterateAll().forEach(tasks::add);
        assertThat(tasks).anyMatch(t -> t.getName().equals(restTaskName));
    }

    @Test
    @Order(17)
    void restPauseResumeAndPurgeQueue() {
        assertThat(restClient.pauseQueue(restQueueName).getState()).isEqualTo(Queue.State.PAUSED);
        assertThat(restClient.resumeQueue(restQueueName).getState()).isEqualTo(Queue.State.RUNNING);

        Queue purged = restClient.purgeQueue(restQueueName);
        assertThat(purged.hasPurgeTime()).isTrue();

        List<Task> tasks = new ArrayList<>();
        restClient.listTasks(QueueName.of(PROJECT_ID, LOCATION, REST_QUEUE_ID)).iterateAll().forEach(tasks::add);
        assertThat(tasks).isEmpty();
    }

    @Test
    @Order(18)
    void restDeleteTaskAndQueue() {
        QueueName parent = QueueName.of(PROJECT_ID, LOCATION, REST_QUEUE_ID);
        Task task = restClient.createTask(parent, Task.newBuilder()
                .setHttpRequest(HttpRequest.newBuilder().setUrl(TASK_URL))
                .build());
        restClient.deleteTask(task.getName());

        List<Task> tasks = new ArrayList<>();
        restClient.listTasks(parent).iterateAll().forEach(tasks::add);
        assertThat(tasks).noneMatch(t -> t.getName().equals(task.getName()));

        restClient.deleteQueue(restQueueName);
        List<Queue> queues = new ArrayList<>();
        restClient.listQueues(LocationName.of(PROJECT_ID, LOCATION)).iterateAll().forEach(queues::add);
        assertThat(queues).noneMatch(q -> q.getName().equals(restQueueName));
    }
}
