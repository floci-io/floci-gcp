package io.floci.gcp.services.pubsub;

import com.google.protobuf.ByteString;
import com.google.pubsub.v1.PubsubMessage;
import com.google.pubsub.v1.ReceivedMessage;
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
import java.util.Optional;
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
    private static final String OTHER_TOPIC = "projects/p1/topics/topic2";
    private static final String OTHER_SUBSCRIPTION = "projects/p1/subscriptions/sub2";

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

        GcpException cause = assertInstanceOf(GcpException.class, refused.getCause());
        assertEquals("ALREADY_EXISTS", cause.getGcpStatus());
        assertEquals("Resource already exists in the project (resource=snap1).", cause.getMessage());
    }

    @Test
    void aSnapshotThatWasReadKeepsItsValuesWhenItChanges() {
        create();
        StoredSnapshot read = service.getSnapshot(SNAPSHOT);

        updateLabels();

        assertNull(read.getLabels());
        assertEquals(Map.of("env", "a"), service.getSnapshot(SNAPSHOT).getLabels());
    }

    @Test
    void onlyOneOfTwoCreatesOfTheSameNameOnDifferentTopicsSucceeds() throws Exception {
        service.createTopic(OTHER_TOPIC);
        service.createSubscription(OTHER_SUBSCRIPTION, OTHER_TOPIC, 10);
        Rival other = beforeTheNextPut(() -> service.createSnapshot(SNAPSHOT, OTHER_SUBSCRIPTION, null));

        create();
        ExecutionException refused = assertThrows(ExecutionException.class, other::await);

        assertEquals("ALREADY_EXISTS", assertInstanceOf(GcpException.class, refused.getCause()).getGcpStatus());
        assertEquals(TOPIC, service.getSnapshot(SNAPSHOT).getTopic());
    }

    @Test
    void snapshotCreatedAgainDuringItsDeleteKeepsItsMessages() throws Exception {
        create();
        publish("retained");
        Rival createdAgain = afterTheNextDelete(this::create);

        service.deleteSnapshot(SNAPSHOT);
        createdAgain.await();

        assertEquals(List.of("retained"), pullAndAck());
        service.seek(SUBSCRIPTION, SNAPSHOT, null);
        assertEquals(List.of("retained"), pullAndAck());
    }

    @Test
    void seekToASnapshotThatIsDeletedMeanwhileKeepsTheMessages() {
        create();
        publish("kept");
        snapshots.afterNextGet = () -> service.deleteSnapshot(SNAPSHOT);

        GcpException refused = assertThrows(GcpException.class, () -> service.seek(SUBSCRIPTION, SNAPSHOT, null));

        assertNull(snapshots.afterNextGet);
        assertEquals("NOT_FOUND", refused.getGcpStatus());
        assertEquals(List.of("kept"), pullAndAck());
    }

    @Test
    void aSnapshotThatWasReadKeepsItsExpiryWhenItChanges() {
        String created = create().getExpireTime();
        StoredSnapshot read = service.getSnapshot(SNAPSHOT);

        StoredSnapshot updated = service.updateSnapshot(SNAPSHOT, null, "2026-01-03T00:00:00Z", List.of("expire_time"));

        assertEquals(created, read.getExpireTime());
        assertEquals("2026-01-03T00:00:00Z", updated.getExpireTime());
        assertEquals("2026-01-03T00:00:00Z", service.getSnapshot(SNAPSHOT).getExpireTime());
    }

    private void publish(String data) {
        service.publish(TOPIC, List.of(PubsubMessage.newBuilder().setData(ByteString.copyFromUtf8(data)).build()));
    }

    private List<String> pullAndAck() {
        List<ReceivedMessage> received = service.pull(SUBSCRIPTION, 10);
        service.acknowledge(SUBSCRIPTION, received.stream().map(ReceivedMessage::getAckId).toList());
        return received.stream().map(message -> message.getMessage().getData().toStringUtf8()).toList();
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

    private Rival afterTheNextDelete(Runnable call) {
        Rival rival = new Rival(call);
        snapshots.afterNextDelete = rival;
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

    /** Runs a step once on the calling thread, right before the next put or right after the next get or delete. */
    private static final class SnapshotStore extends InMemoryStorage<String, StoredSnapshot> {
        private volatile Runnable beforeNextPut;
        private volatile Runnable afterNextGet;
        private volatile Runnable afterNextDelete;

        @Override
        public Optional<StoredSnapshot> get(String key) {
            Optional<StoredSnapshot> found = super.get(key);
            Runnable step = afterNextGet;
            afterNextGet = null;
            if (step != null) {
                step.run();
            }
            return found;
        }

        @Override
        public void delete(String key) {
            super.delete(key);
            Runnable step = afterNextDelete;
            afterNextDelete = null;
            if (step != null) {
                step.run();
            }
        }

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
