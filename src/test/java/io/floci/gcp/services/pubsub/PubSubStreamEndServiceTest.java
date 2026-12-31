package io.floci.gcp.services.pubsub;

import com.google.protobuf.ByteString;
import com.google.protobuf.FieldMask;
import com.google.protobuf.Timestamp;
import com.google.pubsub.v1.PubsubMessage;
import com.google.pubsub.v1.PushConfig;
import com.google.pubsub.v1.ReceivedMessage;
import com.google.pubsub.v1.StreamingPullRequest;
import com.google.pubsub.v1.StreamingPullResponse;
import com.google.pubsub.v1.Subscription;
import io.floci.core.storage.InMemoryStorage;
import io.floci.gcp.core.common.GcpException;
import io.floci.gcp.services.iam.IamServices;
import io.floci.gcp.services.pubsub.model.StoredSubscription;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PubSubStreamEndServiceTest {

    private static final String TOPIC = "projects/p1/topics/topic1";
    private static final String SUBSCRIPTION = "projects/p1/subscriptions/sub1";

    private final SubscriptionStore subscriptions = new SubscriptionStore();
    private PubSubService service;

    @BeforeEach
    void setUp() {
        service = new PubSubService(new InMemoryStorage<>(), subscriptions, new InMemoryStorage<>(),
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
    void everyOpenStreamEndsWhenTheSubscriptionIsDeleted() throws Exception {
        Stream first = open();
        Stream second = open();

        service.deleteSubscription(SUBSCRIPTION);

        first.assertEnded(Status.Code.NOT_FOUND, "Resource not found (resource=" + SUBSCRIPTION + ").");
        second.assertEnded(Status.Code.NOT_FOUND, "Resource not found (resource=" + SUBSCRIPTION + ").");
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 20})
    void streamThatChangesADeadlineBeforeItHearsOfTheDeleteEndsAlike(int ackDeadlineSeconds) throws Exception {
        Stream stream = open();
        // Only the stored subscription, or the delete would end the stream first.
        subscriptions.delete(SUBSCRIPTION);

        stream.requests.onNext(StreamingPullRequest.newBuilder()
                .addModifyDeadlineAckIds(AckId.create(SUBSCRIPTION))
                .addModifyDeadlineSeconds(ackDeadlineSeconds).build());

        stream.assertEnded(Status.Code.NOT_FOUND, "Resource not found (resource=" + SUBSCRIPTION + ").");
    }

    @Test
    void openStreamEndsWhenTheSubscriptionIsDetached() throws Exception {
        Stream stream = open();

        service.detachSubscription(SUBSCRIPTION);

        stream.assertEnded(Status.Code.FAILED_PRECONDITION,
                "This method is not supported on detached subscriptions.");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void streamOfADeletedSubscriptionGetsNothingOfTheOneCreatedAfterIt(boolean ordered) throws Exception {
        service.deleteSubscription(SUBSCRIPTION);
        create(ordered);
        Stream old = open();

        service.deleteSubscription(SUBSCRIPTION);
        create(ordered);
        Stream current = open();
        publish("new");
        old.requests.onNext(StreamingPullRequest.getDefaultInstance());

        old.assertEnded(Status.Code.NOT_FOUND, "Resource not found (resource=" + SUBSCRIPTION + ").");
        assertTrue(old.received.isEmpty());
        // On an ordered subscription the next stream is woken once the old one has left.
        assertEquals("new", current.first.get(5, TimeUnit.SECONDS));
        assertFalse(current.ended.isDone());
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 2})
    void pullOfAStreamGetsNothingOfASubscriptionCreatedAgainMeanwhile(int reads) {
        PubSubService.MessageListener stream = () -> { };
        service.registerMessageListener(SUBSCRIPTION, stream);
        // A pull reads the subscription before it takes the queue and once more after it.
        subscriptions.afterReads(reads, () -> {
            service.deleteSubscription(SUBSCRIPTION);
            create(false);
            publish("new");
        });

        List<ReceivedMessage> duringTheChange = reads == 2 ? pullFor(stream) : List.of();
        GcpException ended = assertThrows(GcpException.class, () -> pullFor(stream));

        assertTrue(duringTheChange.isEmpty());
        assertEquals("NOT_FOUND", ended.getGcpStatus());
        assertEquals(1, service.pull(SUBSCRIPTION, 1).size());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void earlierStreamKeepsNothingFromAStreamOfTheSubscriptionCreatedAgain(boolean ordered) {
        PubSubService.MessageListener earlier = () -> { };
        PubSubService.MessageListener current = () -> { };
        service.registerMessageListener(SUBSCRIPTION, earlier);
        service.deleteSubscription(SUBSCRIPTION);
        create(ordered);
        service.registerMessageListener(SUBSCRIPTION, current);
        publish("new");

        assertEquals(1, pullFor(current).size());
        GcpException ended = assertThrows(GcpException.class, () -> pullFor(earlier));
        assertEquals("NOT_FOUND", ended.getGcpStatus());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void streamThatOpensDuringTheDeleteEnds(boolean createdAgain) throws Exception {
        // The stream has read the subscription, and is not among the open streams yet.
        subscriptions.afterReads(1, () -> {
            service.deleteSubscription(SUBSCRIPTION);
            if (createdAgain) {
                create(false);
            }
        });

        Stream stream = open();

        stream.assertEnded(Status.Code.NOT_FOUND, "Resource not found (resource=" + SUBSCRIPTION + ").");
    }

    @Test
    void changesThatKeepTheSubscriptionKeepItsStream() throws Exception {
        List<Consumer<PubSubService>> changes = List.of(
                pubSub -> pubSub.modifyPushConfig(SUBSCRIPTION, PushConfig.getDefaultInstance()),
                pubSub -> pubSub.updateSubscription(Subscription.newBuilder().setName(SUBSCRIPTION)
                        .putLabels("a", "b").build(), FieldMask.newBuilder().addPaths("labels").build()),
                pubSub -> pubSub.seek(SUBSCRIPTION, null, Timestamp.getDefaultInstance()));
        Stream stream = open();

        changes.forEach(change -> change.accept(service));
        publish("after");
        service.deleteTopic(TOPIC);
        stream.requests.onNext(StreamingPullRequest.getDefaultInstance());

        assertEquals("after", stream.first.get(5, TimeUnit.SECONDS));
        assertFalse(stream.ended.isDone());
    }

    private void create(boolean ordered) {
        service.createSubscription(SUBSCRIPTION, TOPIC, 10, null, false, null, null, null, null, null, null, null,
                null, 0, ordered, false);
    }

    private List<ReceivedMessage> pullFor(PubSubService.MessageListener stream) {
        return service.pullForStream(SUBSCRIPTION, 0, 10, stream, new StreamFlowControl(0, 0)).messages();
    }

    private void publish(String data) {
        service.publish(TOPIC, List.of(PubsubMessage.newBuilder().setData(ByteString.copyFromUtf8(data)).build()));
    }

    private Stream open() {
        Stream stream = new Stream();
        stream.requests = new PubSubSubscriberController(service).streamingPull(stream);
        stream.requests.onNext(StreamingPullRequest.newBuilder().setSubscription(SUBSCRIPTION)
                .setStreamAckDeadlineSeconds(10).build());
        return stream;
    }

    private static final class Stream implements StreamObserver<StreamingPullResponse> {
        private final List<ReceivedMessage> received = new CopyOnWriteArrayList<>();
        private final CompletableFuture<String> first = new CompletableFuture<>();
        private final CompletableFuture<Status> ended = new CompletableFuture<>();
        private StreamObserver<StreamingPullRequest> requests;

        @Override
        public void onNext(StreamingPullResponse response) {
            received.addAll(response.getReceivedMessagesList());
            first.complete(response.getReceivedMessages(0).getMessage().getData().toStringUtf8());
        }

        @Override
        public void onError(Throwable error) {
            ended.complete(Status.fromThrowable(error));
        }

        @Override
        public void onCompleted() {
            ended.complete(Status.OK);
        }

        private void assertEnded(Status.Code code, String description) throws Exception {
            Status status = ended.get(5, TimeUnit.SECONDS);
            assertEquals(code, status.getCode());
            assertEquals(description, status.getDescription());
        }
    }

    /** Runs a step once on the reading thread, right after the given number of reads. */
    private static final class SubscriptionStore extends InMemoryStorage<String, StoredSubscription> {
        private int readsLeft;
        private Runnable step;

        private void afterReads(int reads, Runnable step) {
            this.readsLeft = reads;
            this.step = step;
        }

        @Override
        public Optional<StoredSubscription> get(String key) {
            Optional<StoredSubscription> value = super.get(key);
            if (step != null && --readsLeft == 0) {
                Runnable due = step;
                step = null;
                due.run();
            }
            return value;
        }
    }
}
