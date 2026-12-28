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
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PubSubStreamDeliveryServiceTest {

    private static final String TOPIC = "projects/p1/topics/topic1";
    private static final String SUBSCRIPTION = "projects/p1/subscriptions/sub1";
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
    void streamPullGetsNothingWhileThePublishCallRunsHoweverLongItTakes() {
        List<String> gotDuringThePublish = new CopyOnWriteArrayList<>();
        Runnable unregister = service.registerMessageListener(SUBSCRIPTION, () -> {
            clock.advance(DELAY.multipliedBy(2));
            gotDuringThePublish.addAll(data(streamPull()));
        });

        service.publish(TOPIC, List.of(message("first"), message("second")));
        unregister.run();

        assertEquals(List.of(), gotDuringThePublish);
        assertTrue(streamPull().isEmpty());
        clock.advance(DELAY.minusMillis(1));
        assertTrue(streamPull().isEmpty());

        clock.advance(Duration.ofMillis(1));
        assertEquals(List.of("first", "second"), data(streamPull()));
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
    void streamPullDeliversAMessageNackedAfterAUnaryPullAtOnce() {
        publish("fresh");
        ReceivedMessage pulled = service.pull(SUBSCRIPTION, 10).getFirst();
        service.modifyAckDeadline(SUBSCRIPTION, List.of(pulled.getAckId()), 0);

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
    void wakeThatStopsAtAHeldMessageLeavesTheNextWakePending() throws Exception {
        Duration gap = DELAY.dividedBy(2);
        List<String> delivered = new CopyOnWriteArrayList<>();
        CountDownLatch first = new CountDownLatch(1);
        CountDownLatch second = new CountDownLatch(1);
        service.registerMessageListener(SUBSCRIPTION, () -> {
            for (String data : data(streamPull())) {
                delivered.add(data);
                ("first".equals(data) ? first : second).countDown();
            }
        });

        publish("first");
        clock.advance(gap);
        publish("second");
        clock.advance(DELAY.minus(gap));
        assertTrue(first.await(5, TimeUnit.SECONDS), "no wake-up for the first message");
        assertEquals(List.of("first"), delivered);

        clock.advance(gap);
        assertTrue(second.await(5, TimeUnit.SECONDS), "the wake that stopped at the held message left none pending");
        assertEquals(List.of("first", "second"), delivered);
    }

    @Test
    void dueWakeIsDeliveredWhileAStreamOfAnotherSubscriptionIsBusy() throws Exception {
        String otherTopic = "projects/p1/topics/topic2";
        String otherSubscription = "projects/p1/subscriptions/sub2";
        service.createTopic(otherTopic);
        service.createSubscription(otherSubscription, otherTopic, 10);
        AtomicBoolean published = new AtomicBoolean();
        CountDownLatch busy = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch delivered = new CountDownLatch(1);
        service.registerMessageListener(SUBSCRIPTION, () -> {
            streamPull();
            if (published.get()) {
                busy.countDown();
                try {
                    release.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        });
        service.registerMessageListener(otherSubscription, () -> {
            if (!streamPull(otherSubscription).isEmpty()) {
                delivered.countDown();
            }
        });

        publish("fresh");
        published.set(true);
        clock.advance(DELAY);
        assertTrue(busy.await(5, TimeUnit.SECONDS), "the first subscription was not woken");

        service.publish(otherTopic, List.of(message("other")));
        clock.advance(DELAY);
        assertTrue(delivered.await(5, TimeUnit.SECONDS), "the busy stream held up the wake of another subscription");
        release.countDown();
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
        service.publish(TOPIC, List.of(message(data)));
    }

    private static PubsubMessage message(String data) {
        return PubsubMessage.newBuilder().setData(ByteString.copyFromUtf8(data)).build();
    }

    private List<ReceivedMessage> streamPull() {
        return streamPull(SUBSCRIPTION);
    }

    private List<ReceivedMessage> streamPull(String subscription) {
        return service.pullForStream(subscription, 0, 10, null, new StreamFlowControl(0, 0)).messages();
    }

    private static List<String> data(List<ReceivedMessage> messages) {
        return messages.stream().map(message -> message.getMessage().getData().toStringUtf8()).toList();
    }
}
