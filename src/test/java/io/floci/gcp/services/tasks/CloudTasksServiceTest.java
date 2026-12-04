package io.floci.gcp.services.tasks;

import com.google.cloud.tasks.v2.AppEngineRouting;
import com.google.cloud.tasks.v2.HttpMethod;
import com.google.cloud.tasks.v2.HttpTarget;
import com.google.cloud.tasks.v2.Queue;
import com.google.cloud.tasks.v2.RateLimits;
import com.google.cloud.tasks.v2.RetryConfig;
import com.google.cloud.tasks.v2.StackdriverLoggingConfig;
import com.google.protobuf.FieldMask;
import com.google.protobuf.util.Durations;
import io.floci.gcp.core.common.GcpException;
import io.floci.gcp.core.common.JacksonConfig;
import io.floci.gcp.core.storage.InMemoryStorage;
import io.floci.gcp.services.tasks.model.StoredQueue;
import io.floci.gcp.services.tasks.model.StoredTask;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.*;

class CloudTasksServiceTest {

    private CloudTasksService service;
    private static final String QUEUE = "projects/p1/locations/us-east1/queues/q1";

    private static Queue queue(String id) {
        return Queue.newBuilder().setName(id).build();
    }

    @BeforeEach
    void setUp() {
        service = new CloudTasksService(
                new InMemoryStorage<>(),
                new InMemoryStorage<>());
    }

    @Test
    void createQueueIsRunningState() {
        StoredQueue queue = service.createQueue("p1", "us-east1", queue("q1"));
        assertEquals(QUEUE, queue.getName());
        assertEquals("RUNNING", queue.getState());
    }

    @Test
    void createQueueDuplicateThrowsAlreadyExists() {
        service.createQueue("p1", "us-east1", queue("q1"));

        GcpException ex = assertThrows(GcpException.class,
                () -> service.createQueue("p1", "us-east1", queue("q1")));
        assertEquals("ALREADY_EXISTS", ex.getGcpStatus());
    }

    @Test
    void getQueueMissingThrowsNotFound() {
        GcpException ex = assertThrows(GcpException.class,
                () -> service.getQueue("projects/p1/locations/us-east1/queues/missing"));
        assertEquals("NOT_FOUND", ex.getGcpStatus());
    }

    @Test
    void pauseQueueTransitionsToPaused() {
        service.createQueue("p1", "us-east1", queue("q1"));
        StoredQueue paused = service.pauseQueue(QUEUE);
        assertEquals("PAUSED", paused.getState());
    }

    @Test
    void resumeQueueTransitionsToRunning() {
        service.createQueue("p1", "us-east1", queue("q1"));
        service.pauseQueue(QUEUE);
        StoredQueue running = service.resumeQueue(QUEUE);
        assertEquals("RUNNING", running.getState());
    }

    @Test
    void createTaskGeneratesNameWhenIdBlank() {
        service.createQueue("p1", "us-east1", queue("q1"));
        StoredTask task = service.createTask(QUEUE, null, "HTTP",
                "POST", "https://example.com", Map.of(), new byte[0], null, null, null);
        assertNotNull(task.getName());
        assertTrue(task.getName().startsWith(QUEUE + "/tasks/"));
    }

    @Test
    void getTaskMissingThrowsNotFound() {
        service.createQueue("p1", "us-east1", queue("q1"));

        GcpException ex = assertThrows(GcpException.class,
                () -> service.getTask(QUEUE + "/tasks/missing"));
        assertEquals("NOT_FOUND", ex.getGcpStatus());
    }

    @Test
    void deleteTaskRemovedFromList() {
        service.createQueue("p1", "us-east1", queue("q1"));
        StoredTask task = service.createTask(QUEUE, "t1", "HTTP",
                "POST", "https://example.com", Map.of(), new byte[0], null, null, null);

        service.deleteTask(task.getName());

        List<StoredTask> tasks = service.listTasks(QUEUE);
        assertTrue(tasks.stream().noneMatch(t -> t.getName().equals(task.getName())));
    }

    @Test
    void deleteQueueCascadesTasks() {
        service.createQueue("p1", "us-east1", queue("q1"));
        service.createTask(QUEUE, "t1", "HTTP", "POST", "https://example.com",
                Map.of(), new byte[0], null, null, null);

        service.deleteQueue(QUEUE);

        GcpException ex = assertThrows(GcpException.class, () -> service.getQueue(QUEUE));
        assertEquals("NOT_FOUND", ex.getGcpStatus());
    }

    @Test
    void purgeQueueRemovesAllTasks() {
        service.createQueue("p1", "us-east1", queue("q1"));
        service.createTask(QUEUE, "t1", "HTTP", "POST", "https://example.com",
                Map.of(), new byte[0], null, null, null);
        service.createTask(QUEUE, "t2", "HTTP", "POST", "https://example.com",
                Map.of(), new byte[0], null, null, null);

        service.purgeQueue(QUEUE);

        assertTrue(service.listTasks(QUEUE).isEmpty());
    }

    @Test
    void createQueue_unsetFields_getDocumentedDefaults() {
        service.createQueue("p1", "us-east1", queue("q1"));

        Queue stored = QueueMapper.toProto(service.getQueue(QUEUE));
        assertEquals(500.0, stored.getRateLimits().getMaxDispatchesPerSecond());
        assertEquals(1000, stored.getRateLimits().getMaxConcurrentDispatches());
        assertEquals(100, stored.getRetryConfig().getMaxAttempts());
        assertEquals(Durations.fromMillis(100), stored.getRetryConfig().getMinBackoff());
        assertEquals(Durations.fromSeconds(3600), stored.getRetryConfig().getMaxBackoff());
        assertEquals(16, stored.getRetryConfig().getMaxDoublings());
        assertFalse(stored.getRetryConfig().hasMaxRetryDuration());
        assertFalse(stored.hasStackdriverLoggingConfig());
    }

    @Test
    void createQueue_everySettableField_isStoredAndReturned() {
        Queue requested = Queue.newBuilder().setName("q1")
                .setRateLimits(RateLimits.newBuilder().setMaxDispatchesPerSecond(100).setMaxConcurrentDispatches(50))
                .setRetryConfig(RetryConfig.newBuilder().setMaxAttempts(-1)
                        .setMaxRetryDuration(Durations.fromSeconds(3024000)).setMinBackoff(Durations.fromSeconds(1))
                        .setMaxBackoff(Durations.fromSeconds(86400)).setMaxDoublings(17))
                .setStackdriverLoggingConfig(StackdriverLoggingConfig.newBuilder().setSamplingRatio(0.5))
                .setAppEngineRoutingOverride(AppEngineRouting.newBuilder().setService("payment").setVersion("test")
                        .setHost("ignored"))
                .setHttpTarget(HttpTarget.newBuilder().setHttpMethod(HttpMethod.POST))
                .build();
        service.createQueue("p1", "us-east1", requested);

        Queue stored = QueueMapper.toProto(service.getQueue(QUEUE));
        assertEquals(requested.getRateLimits().toBuilder().setMaxBurstSize(500).build(), stored.getRateLimits());
        assertEquals(requested.getRetryConfig(), stored.getRetryConfig());
        assertEquals(requested.getStackdriverLoggingConfig(), stored.getStackdriverLoggingConfig());
        assertEquals("payment", stored.getAppEngineRoutingOverride().getService());
        assertEquals("", stored.getAppEngineRoutingOverride().getHost());
        assertEquals(HttpMethod.POST, stored.getHttpTarget().getHttpMethod());
    }

    @Test
    void updateQueue_maskedPaths_changeOnlyThoseFields() {
        service.createQueue("p1", "us-east1", Queue.newBuilder().setName("q1")
                .setRetryConfig(RetryConfig.newBuilder().setMaxAttempts(7).setMaxDoublings(3)).build());

        service.updateQueue(Queue.newBuilder().setName(QUEUE)
                .setRetryConfig(RetryConfig.newBuilder().setMaxAttempts(-1).setMaxDoublings(9)).build(),
                FieldMask.newBuilder().addPaths("retry_config.max_attempts").build());

        Queue stored = QueueMapper.toProto(service.getQueue(QUEUE));
        assertEquals(-1, stored.getRetryConfig().getMaxAttempts());
        assertEquals(3, stored.getRetryConfig().getMaxDoublings());
    }

    @Test
    void updateQueue_emptyMask_replacesSettableFieldsAndKeepsOutputOnly() {
        service.createQueue("p1", "us-east1", Queue.newBuilder().setName("q1")
                .setRetryConfig(RetryConfig.newBuilder().setMaxAttempts(7))
                .setStackdriverLoggingConfig(StackdriverLoggingConfig.newBuilder().setSamplingRatio(0.5)).build());
        service.pauseQueue(QUEUE);

        service.updateQueue(Queue.newBuilder().setName(QUEUE).setState(Queue.State.RUNNING)
                .setRetryConfig(RetryConfig.newBuilder().setMaxAttempts(3)).build(), FieldMask.getDefaultInstance());

        Queue stored = QueueMapper.toProto(service.getQueue(QUEUE));
        assertEquals(3, stored.getRetryConfig().getMaxAttempts());
        assertFalse(stored.hasStackdriverLoggingConfig());
        assertEquals(Queue.State.PAUSED, stored.getState());
    }

    @Test
    void updateQueue_unknownMaskPath_throwsInvalidArgument() {
        service.createQueue("p1", "us-east1", queue("q1"));

        GcpException ex = assertThrows(GcpException.class, () -> service.updateQueue(queue(QUEUE),
                FieldMask.newBuilder().addPaths("nope").build()));
        assertEquals("INVALID_ARGUMENT", ex.getGcpStatus());
    }

    @Test
    void createQueue_nameUnderAnotherParent_throwsInvalidArgument() {
        GcpException ex = assertThrows(GcpException.class, () -> service.createQueue("p1", "us-east1",
                queue("projects/p2/locations/us-east1/queues/q1")));
        assertEquals("INVALID_ARGUMENT", ex.getGcpStatus());
    }

    @Test
    void storedQueueWrittenByAnOlderVersion_loadsWithDefaultsForNewFields() throws Exception {
        String legacy = """
                {"name":"%s","state":"RUNNING","createTime":"2026-01-01T00:00:00Z","purgeTime":null,
                 "maxDispatchesPerSecond":250.0,"maxConcurrentDispatches":10,"maxBurstSize":500,"maxAttempts":5}
                """.formatted(QUEUE);
        StoredQueue loaded = JacksonConfig.jsonMapper().readValue(legacy, StoredQueue.class);

        Queue queue = QueueMapper.toProto(loaded);
        assertEquals(250.0, queue.getRateLimits().getMaxDispatchesPerSecond());
        assertEquals(10, queue.getRateLimits().getMaxConcurrentDispatches());
        assertEquals(5, queue.getRetryConfig().getMaxAttempts());
        assertEquals(Durations.fromMillis(100), queue.getRetryConfig().getMinBackoff());
        assertEquals(Durations.fromSeconds(3600), queue.getRetryConfig().getMaxBackoff());
        assertEquals(16, queue.getRetryConfig().getMaxDoublings());
        assertFalse(queue.hasStackdriverLoggingConfig());
        assertFalse(queue.hasHttpTarget());
    }

    @Test
    void storedQueueAboveTheDocumentedLimit_stillReadsBack() throws Exception {
        String legacy = """
                {"name":"%s","state":"RUNNING","createTime":"2026-01-01T00:00:00Z",
                 "maxDispatchesPerSecond":1000.0,"maxConcurrentDispatches":10000,"maxBurstSize":500,"maxAttempts":5}
                """.formatted(QUEUE);
        StoredQueue loaded = JacksonConfig.jsonMapper().readValue(legacy, StoredQueue.class);

        Queue queue = QueueMapper.toProto(loaded);
        assertEquals(1000.0, queue.getRateLimits().getMaxDispatchesPerSecond());
        assertEquals(10000, queue.getRateLimits().getMaxConcurrentDispatches());
    }

    private void storeLegacyQueueAboveLimit() {
        service.createQueue("p1", "us-east1", queue("q1"));
        // Written by the previous release, whose gRPC path accepted any positive rate.
        service.getQueue(QUEUE).setMaxDispatchesPerSecond(1000.0);
    }

    @Test
    void updateQueue_legacyValueAboveLimitNotInMask_stillSucceedsAndKeepsIt() {
        storeLegacyQueueAboveLimit();

        service.updateQueue(Queue.newBuilder().setName(QUEUE)
                .setRetryConfig(RetryConfig.newBuilder().setMaxAttempts(3)).build(),
                FieldMask.newBuilder().addPaths("retry_config.max_attempts").build());

        Queue stored = QueueMapper.toProto(service.getQueue(QUEUE));
        assertEquals(3, stored.getRetryConfig().getMaxAttempts());
        assertEquals(1000.0, stored.getRateLimits().getMaxDispatchesPerSecond());
    }

    @Test
    void updateQueue_legacyValueAboveLimitChangedToAnotherAboveLimit_throwsInvalidArgument() {
        storeLegacyQueueAboveLimit();

        GcpException ex = assertThrows(GcpException.class, () -> service.updateQueue(Queue.newBuilder().setName(QUEUE)
                .setRateLimits(RateLimits.newBuilder().setMaxDispatchesPerSecond(2000)).build(),
                FieldMask.newBuilder().addPaths("rate_limits.max_dispatches_per_second").build()));
        assertEquals("INVALID_ARGUMENT", ex.getGcpStatus());
        assertEquals(1000.0, service.getQueue(QUEUE).getMaxDispatchesPerSecond());
    }

    @Test
    void concurrentMaskedUpdates_bothSurvive() throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            for (int round = 0; round < 200; round++) {
                String id = "race" + round;
                String name = "projects/p1/locations/us-east1/queues/" + id;
                service.createQueue("p1", "us-east1", queue(id));
                CountDownLatch start = new CountDownLatch(1);
                Future<?> rate = executor.submit(() -> {
                    start.await();
                    return service.updateQueue(Queue.newBuilder().setName(name)
                            .setRateLimits(RateLimits.newBuilder().setMaxDispatchesPerSecond(42)).build(),
                            FieldMask.newBuilder().addPaths("rate_limits.max_dispatches_per_second").build());
                });
                Future<?> retry = executor.submit(() -> {
                    start.await();
                    return service.updateQueue(Queue.newBuilder().setName(name)
                            .setRetryConfig(RetryConfig.newBuilder().setMaxAttempts(7)).build(),
                            FieldMask.newBuilder().addPaths("retry_config.max_attempts").build());
                });
                start.countDown();
                rate.get();
                retry.get();

                Queue stored = QueueMapper.toProto(service.getQueue(name));
                assertEquals(42, stored.getRateLimits().getMaxDispatchesPerSecond(), "round " + round);
                assertEquals(7, stored.getRetryConfig().getMaxAttempts(), "round " + round);
            }
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void concurrentPauseAndMaskedUpdate_bothSurvive() throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            for (int round = 0; round < 200; round++) {
                String id = "pause" + round;
                String name = "projects/p1/locations/us-east1/queues/" + id;
                service.createQueue("p1", "us-east1", queue(id));
                CountDownLatch start = new CountDownLatch(1);
                Future<?> pause = executor.submit(() -> {
                    start.await();
                    return service.pauseQueue(name);
                });
                Future<?> update = executor.submit(() -> {
                    start.await();
                    return service.updateQueue(Queue.newBuilder().setName(name)
                            .setRetryConfig(RetryConfig.newBuilder().setMaxAttempts(7)).build(),
                            FieldMask.newBuilder().addPaths("retry_config.max_attempts").build());
                });
                start.countDown();
                pause.get();
                update.get();

                StoredQueue stored = service.getQueue(name);
                assertEquals("PAUSED", stored.getState(), "round " + round);
                assertEquals(7, stored.getMaxAttempts(), "round " + round);
            }
        } finally {
            executor.shutdownNow();
        }
    }
}
