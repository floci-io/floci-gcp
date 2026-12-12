package io.floci.gcp.services.pubsub;

import com.google.protobuf.ByteString;
import com.google.protobuf.util.Timestamps;
import com.google.pubsub.v1.AcknowledgeRequest;
import com.google.pubsub.v1.PubsubMessage;
import com.google.pubsub.v1.ReceivedMessage;
import com.google.pubsub.v1.StreamingPullRequest;
import com.google.pubsub.v1.StreamingPullResponse;
import com.google.pubsub.v1.Subscription;
import io.floci.core.storage.InMemoryStorage;
import io.floci.gcp.services.iam.IamServices;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.StreamObserver;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PubSubStreamingPullFlowControlTest {

    private static final String TOPIC = "projects/p1/topics/t1";
    private static final String SUBSCRIPTION = "projects/p1/subscriptions/s1";
    private static final String ORDERED_SUBSCRIPTION = "projects/p1/subscriptions/ordered";

    private PubSubService service;
    private PubSubSubscriberController controller;
    private MutableClock clock;

    @BeforeEach
    void setUp() {
        clock = new MutableClock(Instant.parse("2026-01-01T00:00:00Z"));
        service = new PubSubService(new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                IamServices.inMemory(), clock);
        controller = new PubSubSubscriberController(service);
        service.createTopic(TOPIC);
        service.createSubscription(SUBSCRIPTION, TOPIC, 10);
    }

    @AfterEach
    void tearDown() {
        service.shutdownExecutors();
    }

    @Test
    void streamStopsAtMaxOutstandingMessagesAndGoesOnAfterAUnaryAck() {
        publish(8, 10);
        Stream stream = open(SUBSCRIPTION, 3, 0);
        assertEquals(3, stream.messages().size());

        controller.acknowledge(AcknowledgeRequest.newBuilder().setSubscription(SUBSCRIPTION)
                .addAckIds(stream.messages().get(0).getAckId())
                .addAckIds(stream.messages().get(1).getAckId())
                .build(), new Events<>(new ArrayList<>(), "ack"));

        assertEquals(5, stream.messages().size());
        assertNull(stream.error.get());
    }

    @Test
    void streamGoesOnAfterAnAckOnTheStream() {
        publish(8, 10);
        Stream stream = open(SUBSCRIPTION, 3, 0);

        stream.requests.onNext(StreamingPullRequest.newBuilder()
                .addAckIds(stream.messages().get(0).getAckId()).build());

        assertEquals(4, stream.messages().size());
    }

    @Test
    void streamGetsANackedMessageAgainWithinItsLimit() {
        publish(8, 10);
        Stream stream = open(SUBSCRIPTION, 3, 0);
        ReceivedMessage nacked = stream.messages().get(1);

        stream.requests.onNext(StreamingPullRequest.newBuilder()
                .addModifyDeadlineAckIds(nacked.getAckId()).addModifyDeadlineSeconds(0).build());

        assertEquals(4, stream.messages().size());
        assertEquals(nacked.getMessage().getMessageId(), stream.messages().get(3).getMessage().getMessageId());
    }

    @Test
    void streamGoesOnAfterALeaseExpires() {
        publish(8, 10);
        Stream stream = open(SUBSCRIPTION, 3, 0);

        clock.advance(Duration.ofSeconds(11));
        service.expireLeases();

        assertEquals(6, stream.messages().size());
    }

    @Test
    void streamGoesOnAfterASeekDropsItsLeases() {
        publish(8, 10);
        Stream stream = open(SUBSCRIPTION, 3, 0);

        service.seek(SUBSCRIPTION, null, Timestamps.fromMillis(clock.instant().plusSeconds(60).toEpochMilli()));
        publish(4, 10);

        assertEquals(6, stream.messages().size());
    }

    @Test
    void streamGoesOnAfterItsMessageIsDeadLettered() {
        String deadLetterTopic = "projects/p1/topics/dead";
        String subscription = "projects/p1/subscriptions/dead-lettering";
        service.createTopic(deadLetterTopic);
        service.createSubscription(subscription, TOPIC, 60, null, false, null, null, null,
                null, null, null, deadLetterTopic, 5, false, false);
        publish(2, 10);
        Stream stream = open(subscription, 1, 0);
        String firstId = stream.messages().get(0).getMessage().getMessageId();

        for (int attempt = 0; attempt < 5; attempt++) {
            ReceivedMessage received = stream.messages().get(attempt);
            assertEquals(firstId, received.getMessage().getMessageId());
            service.modifyAckDeadline(subscription, List.of(received.getAckId()), 0);
        }

        assertEquals(6, stream.messages().size());
        assertNotEquals(firstId, stream.messages().get(5).getMessage().getMessageId());
    }

    @Test
    void streamStopsBeforeAMessageWouldPassMaxOutstandingBytes() {
        publish(6, 1000);

        Stream stream = open(SUBSCRIPTION, 0, 2500);

        assertEquals(2, stream.messages().size());
    }

    @Test
    void streamGetsOneMessageOverMaxOutstandingBytesWhenItHoldsNone() {
        publish(6, 1000);

        Stream stream = open(SUBSCRIPTION, 0, 3);

        assertEquals(1, stream.messages().size());
    }

    @Test
    void streamGetsAMessagePublishedLaterOnlyWhileItHasRoom() {
        Stream stream = open(SUBSCRIPTION, 2, 0);

        publish(3, 10);

        assertEquals(2, stream.messages().size());
        assertEquals(1, service.pull(SUBSCRIPTION, 10).size());
    }

    @Test
    void streamWithoutFlowControlGetsABacklogOverOneResponse() {
        publish(2500, 1);

        Stream stream = open(SUBSCRIPTION, 0, 0);

        assertEquals(List.of(1000, 1000, 500), responseSizes(stream));
    }

    @Test
    void responsesStayUnderFourKilobytesOfMessages() {
        publish(10, 1000);

        Stream stream = open(SUBSCRIPTION, 0, 0);

        assertEquals(List.of(4, 4, 2), responseSizes(stream));
    }

    @Test
    void aMessageOverFourKilobytesGoesInAResponseOfItsOwn() {
        publish(2, 5000);
        publish(1, 10);

        Stream stream = open(SUBSCRIPTION, 0, 0);

        assertEquals(List.of(1, 1, 1), responseSizes(stream));
    }

    @Test
    void negativeLimitsMeanNoLimit() {
        publish(5, 10);

        Stream stream = open(SUBSCRIPTION, -1, -1);

        assertEquals(5, stream.messages().size());
    }

    @Test
    void flowControlOnALaterRequestAbortsTheStream() {
        Stream stream = open(SUBSCRIPTION, 3, 0);

        stream.requests.onNext(StreamingPullRequest.newBuilder().setMaxOutstandingMessages(7).build());

        StatusRuntimeException error = (StatusRuntimeException) stream.error.get();
        assertEquals(Status.Code.INVALID_ARGUMENT, error.getStatus().getCode());
        assertEquals("You must only set max_outstanding_messages and max_outstanding_bytes on the initial request.",
                error.getStatus().getDescription());
    }

    @Test
    void unaryAckAnswersBeforeTheStreamGetsMore() {
        publish(2, 10);
        List<String> events = new CopyOnWriteArrayList<>();
        Stream stream = open(SUBSCRIPTION, 1, 0, events);
        events.clear();

        controller.acknowledge(AcknowledgeRequest.newBuilder().setSubscription(SUBSCRIPTION)
                .addAckIds(stream.messages().get(0).getAckId()).build(), new Events<>(events, "ack"));

        assertEquals(List.of("ack next", "ack completed", "stream next"), events);
    }

    @Test
    void orderedSubscriptionSendsOnlyToItsOldestStreamAndTheNextTakesOver() throws Exception {
        controller.createSubscription(Subscription.newBuilder().setName(ORDERED_SUBSCRIPTION).setTopic(TOPIC)
                .setEnableMessageOrdering(true).build(), new Events<>(new ArrayList<>(), "create"));
        Stream oldest = open(ORDERED_SUBSCRIPTION, 1, 0);
        Stream next = open(ORDERED_SUBSCRIPTION, 0, 0);

        for (int i = 0; i < 3; i++) {
            service.publish(TOPIC, List.of(PubsubMessage.newBuilder()
                    .setData(ByteString.copyFromUtf8("m" + i)).setOrderingKey("k").build()));
        }
        assertEquals(1, oldest.messages().size());
        assertTrue(next.messages().isEmpty());

        oldest.requests.onCompleted();

        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (next.messages().size() < 2 && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertEquals(List.of("m1", "m2"), next.messages().stream()
                .map(received -> received.getMessage().getData().toStringUtf8()).toList());
    }

    private static List<Integer> responseSizes(Stream stream) {
        return stream.responses.stream().map(StreamingPullResponse::getReceivedMessagesCount).toList();
    }

    private void publish(int count, int bytes) {
        List<PubsubMessage> messages = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            messages.add(PubsubMessage.newBuilder().setData(ByteString.copyFrom(new byte[bytes])).build());
        }
        service.publish(TOPIC, messages);
    }

    private Stream open(String subscription, long maxMessages, long maxBytes) {
        return open(subscription, maxMessages, maxBytes, new CopyOnWriteArrayList<>());
    }

    private Stream open(String subscription, long maxMessages, long maxBytes, List<String> events) {
        Stream stream = new Stream(events);
        stream.requests = controller.streamingPull(stream);
        stream.requests.onNext(StreamingPullRequest.newBuilder().setSubscription(subscription)
                .setStreamAckDeadlineSeconds(10)
                .setMaxOutstandingMessages(maxMessages).setMaxOutstandingBytes(maxBytes).build());
        return stream;
    }

    private static class Events<T> implements StreamObserver<T> {
        private final List<String> events;
        private final String name;
        final AtomicReference<Throwable> error = new AtomicReference<>();

        Events(List<String> events, String name) {
            this.events = events;
            this.name = name;
        }

        @Override
        public void onNext(T value) {
            events.add(name + " next");
        }

        @Override
        public void onError(Throwable t) {
            error.set(t);
        }

        @Override
        public void onCompleted() {
            events.add(name + " completed");
        }
    }

    private static final class Stream extends Events<StreamingPullResponse> {
        private final List<StreamingPullResponse> responses = new CopyOnWriteArrayList<>();
        private StreamObserver<StreamingPullRequest> requests;

        Stream(List<String> events) {
            super(events, "stream");
        }

        @Override
        public void onNext(StreamingPullResponse response) {
            responses.add(response);
            super.onNext(response);
        }

        List<ReceivedMessage> messages() {
            return responses.stream().flatMap(response -> response.getReceivedMessagesList().stream()).toList();
        }
    }
}
