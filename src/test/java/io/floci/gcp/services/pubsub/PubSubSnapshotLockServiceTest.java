package io.floci.gcp.services.pubsub;

import io.floci.core.storage.InMemoryStorage;
import io.floci.gcp.core.common.GcpException;
import io.floci.gcp.services.iam.IamServices;
import io.floci.gcp.services.pubsub.model.StoredSnapshot;
import io.floci.gcp.testing.ThreadStates;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class PubSubSnapshotLockServiceTest {

    private static final String TOPIC = "projects/p1/topics/topic1";
    private static final String SUBSCRIPTION = "projects/p1/subscriptions/sub1";
    private static final String SNAPSHOT = "projects/p1/snapshots/snap1";

    private final SnapshotStore snapshots = new SnapshotStore();
    private PubSubService service;

    @BeforeEach
    void setUp() {
        service = new PubSubService(new InMemoryStorage<>(), new InMemoryStorage<>(), snapshots,
                IamServices.inMemory(), new MutableClock(Instant.parse("2026-01-01T00:00:00Z")),
                Executors.newScheduledThreadPool(1), null, null, Duration.ZERO);
        service.createTopic(TOPIC);
        service.createSubscription(SUBSCRIPTION, TOPIC, 10);
    }

    @AfterEach
    void tearDown() {
        service.shutdownExecutors();
    }

    @Test
    void snapshotDeletedDuringAnUpdateStaysDeleted() throws Exception {
        create();
        Rival delete = beforeTheNextPut(() -> service.deleteSnapshot(SNAPSHOT));

        updateLabels();
        delete.await();

        assertThrows(GcpException.class, () -> service.getSnapshot(SNAPSHOT));
    }

    @Test
    void onlyOneOfTwoCreatesOfTheSameNameSucceeds() throws Exception {
        Rival other = beforeTheNextPut(this::create);

        create();
        ExecutionException refused = assertThrows(ExecutionException.class, other::await);

        assertEquals("ALREADY_EXISTS", assertInstanceOf(GcpException.class, refused.getCause()).getGcpStatus());
    }

    @Test
    void aSnapshotThatWasReadKeepsItsValuesWhenItChanges() {
        create();
        StoredSnapshot read = service.getSnapshot(SNAPSHOT);

        updateLabels();

        assertNull(read.getLabels());
        assertEquals(Map.of("env", "a"), service.getSnapshot(SNAPSHOT).getLabels());
    }

    private StoredSnapshot create() {
        return service.createSnapshot(SNAPSHOT, SUBSCRIPTION, null);
    }

    private void updateLabels() {
        service.updateSnapshot(SNAPSHOT, Map.of("env", "a"), null, List.of("labels"));
    }

    private Rival beforeTheNextPut(Runnable call) {
        Rival rival = new Rival(call);
        snapshots.beforeNextPut = rival;
        return rival;
    }

    /** A call of another thread that starts in the middle of the tested one and gets as far as it can. */
    private static final class Rival implements Runnable {
        private final CompletableFuture<Void> done = new CompletableFuture<>();
        private final Thread thread;

        private Rival(Runnable call) {
            thread = Thread.ofPlatform().daemon().unstarted(() -> {
                try {
                    call.run();
                    done.complete(null);
                } catch (Throwable t) {
                    done.completeExceptionally(t);
                }
            });
        }

        @Override
        public void run() {
            thread.start();
            try {
                ThreadStates.awaitBlockedOrDone(thread);
            } catch (InterruptedException e) {
                throw new AssertionError(e);
            }
        }

        private void await() throws Exception {
            assertNotEquals(Thread.State.NEW, thread.getState(), "the tested call never reached the step");
            done.get(5, TimeUnit.SECONDS);
        }
    }

    /** Runs a step once on the calling thread, right before the next put. */
    private static final class SnapshotStore extends InMemoryStorage<String, StoredSnapshot> {
        private volatile Runnable beforeNextPut;

        @Override
        public void put(String key, StoredSnapshot value) {
            Runnable step = beforeNextPut;
            beforeNextPut = null;
            if (step != null) {
                step.run();
            }
            super.put(key, value);
        }
    }
}
