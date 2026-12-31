package io.floci.gcp.services.pubsub;

import com.google.protobuf.ByteString;
import com.google.protobuf.FieldMask;
import com.google.pubsub.v1.PubsubMessage;
import com.google.pubsub.v1.PushConfig;
import com.google.pubsub.v1.Subscription;
import io.floci.core.json.CoreJackson;
import io.floci.core.storage.InMemoryStorage;
import io.floci.gcp.core.common.GcpException;
import io.floci.gcp.services.iam.IamServices;
import io.floci.gcp.services.pubsub.model.StoredSubscription;
import io.floci.gcp.testing.ThreadStates;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PubSubSubscriptionLockServiceTest {

    private static final String TOPIC = "projects/p1/topics/topic1";
    private static final String SUBSCRIPTION = "projects/p1/subscriptions/sub1";

    private final SubscriptionStore subscriptions = new SubscriptionStore();
    private PubSubService service;

    /** The calls that read a subscription, change it and store it again. */
    private enum Change {
        GRPC_UPDATE(service -> service.updateSubscription(
                Subscription.newBuilder().setName(SUBSCRIPTION).setAckDeadlineSeconds(20).build(),
                FieldMask.newBuilder().addPaths("ack_deadline_seconds").build())),
        REST_UPDATE(service -> service.updateSubscription(
                SUBSCRIPTION, 20, null, null, null, null, null, null, null, null, null, null, null,
                List.of("ackDeadlineSeconds"))),
        MODIFY_PUSH_CONFIG(service -> service.modifyPushConfig(SUBSCRIPTION, PushConfig.getDefaultInstance()));

        private final Consumer<PubSubService> call;

        Change(Consumer<PubSubService> call) {
            this.call = call;
        }
    }

    @BeforeEach
    void setUp() {
        service = new PubSubService(new InMemoryStorage<>(), subscriptions, new InMemoryStorage<>(),
                IamServices.inMemory(), new MutableClock(Instant.parse("2026-01-01T00:00:00Z")),
                Executors.newScheduledThreadPool(1), null, null, Duration.ZERO);
        service.createTopic(TOPIC);
    }

    @AfterEach
    void tearDown() {
        service.shutdownExecutors();
    }

    @ParameterizedTest
    @EnumSource(Change.class)
    void subscriptionDeletedDuringAChangeStaysDeleted(Change change) throws Exception {
        create();
        Rival delete = beforeTheNextPut(() -> service.deleteSubscription(SUBSCRIPTION));

        change.call.accept(service);
        delete.await();

        assertThrows(GcpException.class, () -> service.getSubscription(SUBSCRIPTION));
    }

    @ParameterizedTest
    @EnumSource(Change.class)
    void subscriptionDetachedDuringAChangeStaysDetached(Change change) throws Exception {
        create();
        Rival detach = beforeTheNextPut(() -> service.detachSubscription(SUBSCRIPTION));

        change.call.accept(service);
        detach.await();

        assertTrue(service.getSubscription(SUBSCRIPTION).isDetached());
    }

    @Test
    void subscriptionDeletedDuringADetachStaysDeleted() throws Exception {
        create();
        Rival delete = beforeTheNextPut(() -> service.deleteSubscription(SUBSCRIPTION));

        service.detachSubscription(SUBSCRIPTION);
        delete.await();

        assertThrows(GcpException.class, () -> service.getSubscription(SUBSCRIPTION));
    }

    @Test
    void onlyOneOfTwoCreatesOfTheSameNameSucceeds() throws Exception {
        Rival other = beforeTheNextPut(this::create);

        StoredSubscription created = create();
        ExecutionException refused = assertThrows(ExecutionException.class, other::await);

        assertEquals("ALREADY_EXISTS", assertInstanceOf(GcpException.class, refused.getCause()).getGcpStatus());
        assertEquals(created.getCreationId(), service.getSubscription(SUBSCRIPTION).getCreationId());
    }

    @Test
    void subscriptionCreatedDuringADeleteKeepsItsMessages() throws Exception {
        create();
        Rival create = afterTheNextDelete(() -> {
            create();
            service.publish(TOPIC, List.of(PubsubMessage.newBuilder()
                    .setData(ByteString.copyFromUtf8("new")).build()));
        });

        service.deleteSubscription(SUBSCRIPTION);
        create.await();

        assertEquals(1, service.pull(SUBSCRIPTION, 10).size());
    }

    private StoredSubscription create() {
        return service.createSubscription(SUBSCRIPTION, TOPIC, 10);
    }

    private Rival beforeTheNextPut(Runnable call) {
        Rival rival = new Rival(call);
        subscriptions.beforeNextPut = rival;
        return rival;
    }

    private Rival afterTheNextDelete(Runnable call) {
        Rival rival = new Rival(call);
        subscriptions.afterNextDelete = rival;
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

    /**
     * Runs a step once on the calling thread, right before the next put or right after the next delete. Hands out
     * copies like a persistent backend, so what a paused call has read stays as it was.
     */
    private static final class SubscriptionStore extends InMemoryStorage<String, StoredSubscription> {
        private static final ObjectMapper MAPPER = CoreJackson.jsonMapper();

        private volatile Runnable beforeNextPut;
        private volatile Runnable afterNextDelete;

        @Override
        public void put(String key, StoredSubscription value) {
            Runnable step = beforeNextPut;
            beforeNextPut = null;
            if (step != null) {
                step.run();
            }
            super.put(key, value);
        }

        @Override
        public Optional<StoredSubscription> get(String key) {
            return super.get(key).map(stored ->
                    MAPPER.readValue(MAPPER.writeValueAsString(stored), StoredSubscription.class));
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
    }
}
