package io.floci.gcp.services.pubsub;

import com.google.protobuf.ByteString;
import com.google.pubsub.v1.PubsubMessage;
import com.google.pubsub.v1.ReceivedMessage;
import com.google.pubsub.v1.StreamingPullRequest;
import com.google.pubsub.v1.StreamingPullResponse;
import io.floci.core.storage.InMemoryStorage;
import io.floci.gcp.services.iam.IamServices;
import io.grpc.stub.StreamObserver;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PubSubStreamDeliveryServiceTest {

    private static final String TOPIC = "projects/p1/topics/t1";
    private static final String SUBSCRIPTION = "projects/p1/subscriptions/s1";
    private static final Duration DELAY = Duration.ofMillis(100);

    private MutableClock clock;
    private PubSubService service;

    @BeforeEach
    void setUp() {
        clock = new MutableClock(Instant.parse("2026-01-01T00:00:00Z"));
        service = new PubSubService(new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                IamServices.inMemory(), clock, Executors.newScheduledThreadPool(1), null, null, DELAY);
        service.createTopic(TOPIC);
        service.createSubscription(SUBSCRIPTION, TOPIC, 10);
    }

    @AfterEach
    void tearDown() {
        service.shutdownExecutors();
    }

    @Test
    void streamPullHoldsAMessageUntilTheDelayAfterItsPublish() {
        publish("fresh");

        assertTrue(streamPull().isEmpty());
        clock.advance(DELAY.minusMillis(1));
        assertTrue(streamPull().isEmpty());

        clock.advance(Duration.ofMillis(1));
        assertEquals(List.of("fresh"), data(streamPull()));
    }

    @Test
    void unaryPullReturnsAMessageRightAfterItsPublish() {
        publish("fresh");

        assertEquals(List.of("fresh"), data(service.pull(SUBSCRIPTION, 10)));
    }

    @Test
    void streamPullDeliversARedeliveryAheadOfAHeldMessage() {
        publish("old");
        clock.advance(DELAY);
        ReceivedMessage old = streamPull().getFirst();
        publish("fresh");
        service.modifyAckDeadline(SUBSCRIPTION, List.of(old.getAckId()), 0);

        assertEquals(List.of("old"), data(streamPull()));

        clock.advance(DELAY);
        assertEquals(List.of("fresh"), data(streamPull()));
    }

    @Test
    void streamPullDeliversAMessageStampedAheadOfTheClock() {
        publish("fresh");
        clock.advance(Duration.ofHours(-1));

        assertEquals(List.of("fresh"), data(streamPull()));
    }

    @Test
    void heldMessageWakesTheListenersOnceItIsDue() throws Exception {
        CountDownLatch delivered = new CountDownLatch(1);
        service.registerMessageListener(SUBSCRIPTION, () -> {
            if (!streamPull().isEmpty()) {
                delivered.countDown();
            }
        });

        publish("fresh");
        assertEquals(1, delivered.getCount(), "the listener ran during the publish and got nothing");

        clock.advance(DELAY);
        assertTrue(delivered.await(5, TimeUnit.SECONDS), "no wake-up after the delay");
    }

    @Test
    void streamingPullGetsAMessageOnlyAfterTheDelay() {
        List<StreamingPullResponse> responses = new CopyOnWriteArrayList<>();
        StreamObserver<StreamingPullRequest> requests = new PubSubSubscriberController(service)
                .streamingPull(new StreamObserver<>() {
                    @Override
                    public void onNext(StreamingPullResponse response) {
                        responses.add(response);
                    }

                    @Override
                    public void onError(Throwable t) {
                    }

                    @Override
                    public void onCompleted() {
                    }
                });
        requests.onNext(StreamingPullRequest.newBuilder().setSubscription(SUBSCRIPTION)
                .setStreamAckDeadlineSeconds(10).build());

        publish("fresh");
        assertTrue(responses.isEmpty());

        clock.advance(DELAY);
        requests.onNext(StreamingPullRequest.getDefaultInstance());
        assertEquals(1, responses.size());
        assertEquals(List.of("fresh"), data(responses.getFirst().getReceivedMessagesList()));
        requests.onCompleted();
    }

    private void publish(String data) {
        service.publish(TOPIC, List.of(PubsubMessage.newBuilder().setData(ByteString.copyFromUtf8(data)).build()));
    }

    private List<ReceivedMessage> streamPull() {
        return service.pullForStream(SUBSCRIPTION, 0, 10, null, new StreamFlowControl(0, 0)).messages();
    }

    private static List<String> data(List<ReceivedMessage> messages) {
        return messages.stream().map(message -> message.getMessage().getData().toStringUtf8()).toList();
    }
}
