package io.floci.gcp.services.pubsub;

import com.google.protobuf.ByteString;
import com.google.protobuf.FieldMask;
import com.google.protobuf.util.Timestamps;
import com.google.pubsub.v1.AcknowledgeRequest;
import com.google.pubsub.v1.ModifyAckDeadlineRequest;
import com.google.pubsub.v1.PubsubMessage;
import com.google.pubsub.v1.ReceivedMessage;
import com.google.pubsub.v1.StreamingPullRequest;
import com.google.pubsub.v1.StreamingPullResponse;
import com.google.pubsub.v1.Subscription;
import com.google.pubsub.v1.UpdateSubscriptionRequest;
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
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PubSubStreamingPullFlowControlTest {

    private static final String TOPIC = "projects/p1/topics/t1";
    private static final String SUBSCRIPTION = "projects/p1/subscriptions/s1";
    private static final String ORDERED_SUBSCRIPTION = "projects/p1/subscriptions/ordered";
    private static final String SNAPSHOT = "projects/p1/snapshots/snap";
    private static final int MAX_RESPONSE_BYTES = 4096;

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
    void seekToATimeThatMakesLeasedMessagesUnackedAgainWakesTheStream() {
        publish(8, 10);
        Stream stream = open(SUBSCRIPTION, 3, 0);

        service.seek(SUBSCRIPTION, null, Timestamps.fromMillis(clock.instant().toEpochMilli()));

        assertEquals(List.of(3, 3), responseSizes(stream));
        assertEquals(messageIds(stream).subList(0, 3), messageIds(stream).subList(3, 6));
    }

    @Test
    void seekToASnapshotWakesTheStream() {
        publish(8, 10);
        service.createSnapshot(SNAPSHOT, SUBSCRIPTION, Map.of());
        Stream stream = open(SUBSCRIPTION, 3, 0);

        service.seek(SUBSCRIPTION, SNAPSHOT, null);

        assertEquals(List.of(3, 3), responseSizes(stream));
        assertEquals(messageIds(stream).subList(0, 3), messageIds(stream).subList(3, 6));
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
    void streamStopsOnceItHoldsMaxOutstandingBytesOrMore() {
        publish(6, 1000);

        assertEquals(3, open(SUBSCRIPTION, 0, 2500).messages().size());
        assertEquals(2, open(SUBSCRIPTION, 0, 2000).messages().size());
    }

    @Test
    void streamGoesOnOnceItHoldsLessThanMaxOutstandingBytes() {
        publish(8, 1000);
        Stream stream = open(SUBSCRIPTION, 0, 2500);
        assertEquals(3, stream.messages().size());

        stream.requests.onNext(StreamingPullRequest.newBuilder()
                .addAckIds(stream.messages().get(0).getAckId()).build());
        assertEquals(4, stream.messages().size());

        stream.requests.onNext(StreamingPullRequest.newBuilder()
                .addAckIds(stream.messages().get(1).getAckId())
                .addAckIds(stream.messages().get(2).getAckId()).build());
        assertEquals(6, stream.messages().size());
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
    void streamWithoutFlowControlGetsAWholeBacklog() {
        publish(2500, 1);

        Stream stream = open(SUBSCRIPTION, 0, 0);

        assertEquals(2500, stream.messages().size());
        assertTrue(largestResponse(stream) <= MAX_RESPONSE_BYTES, "largest response: " + largestResponse(stream));
    }

    @Test
    void responseSerializesToFourKilobytesAtMost() {
        publish(10, 1000);

        Stream stream = open(SUBSCRIPTION, 0, 0);

        assertEquals(List.of(3, 3, 3, 1), responseSizes(stream));
        assertTrue(largestResponse(stream) <= MAX_RESPONSE_BYTES, "largest response: " + largestResponse(stream));
    }

    @Test
    void responseOfMessagesThatAreMostlyOverheadSerializesToFourKilobytesAtMost() {
        String deadLetterTopic = "projects/p1/topics/dead";
        String subscription = "projects/p1/subscriptions/overhead";
        service.createTopic(deadLetterTopic);
        service.createSubscription(subscription, TOPIC, 60, null, false, null, null, null,
                null, null, null, deadLetterTopic, 5, true, false);
        List<PubsubMessage> messages = new ArrayList<>();
        for (int i = 0; i < 300; i++) {
            PubsubMessage.Builder message = PubsubMessage.newBuilder().setOrderingKey("k" + i % 7);
            for (int attribute = 0; attribute < i % 12; attribute++) {
                message.putAttributes("a" + attribute, "");
            }
            messages.add(message.build());
        }
        service.publish(TOPIC, messages);

        Stream stream = open(subscription, 0, 0);

        assertEquals(300, stream.messages().size());
        assertTrue(stream.responses.size() < 60, "responses: " + responseSizes(stream));
        assertTrue(largestResponse(stream) <= MAX_RESPONSE_BYTES, "largest response: " + largestResponse(stream));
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
    void subscriptionOnALaterRequestAbortsTheStream() {
        service.createSubscription("projects/p1/subscriptions/other", TOPIC, 10);
        publish(8, 10);
        for (String later : List.of(SUBSCRIPTION, "projects/p1/subscriptions/other")) {
            Stream stream = open(SUBSCRIPTION, 3, 0);
            int held = stream.messages().size();

            stream.requests.onNext(StreamingPullRequest.newBuilder().setSubscription(later).build());

            StatusRuntimeException error = (StatusRuntimeException) stream.error.get();
            assertEquals(Status.Code.INVALID_ARGUMENT, error.getStatus().getCode());
            assertEquals("You must only set the subscription on the initial request.",
                    error.getStatus().getDescription());
            assertEquals(held, stream.messages().size());
        }
        assertEquals(8, service.pull("projects/p1/subscriptions/other", 10).size());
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
    void ackThatRemovesItsLeaseAfterAFullStreamCheckedStillWakesTheStream() throws Exception {
        publish(2, 10);
        Stream stream = open(SUBSCRIPTION, 1, 0);
        assertEquals(1, stream.messages().size());
        CountDownLatch ackStarted = new CountDownLatch(1);
        CountDownLatch releaseAck = new CountDownLatch(1);
        // acknowledge reads the clock before it removes a lease.
        clock.onNextRead(() -> {
            ackStarted.countDown();
            await(releaseAck);
        });

        try (ExecutorService executor = Executors.newSingleThreadExecutor()) {
            try {
                Future<?> ack = executor.submit(() -> ack(stream, 0));
                assertTrue(ackStarted.await(5, TimeUnit.SECONDS));
                service.notifyListeners(SUBSCRIPTION);
                assertEquals(1, stream.messages().size(), "the stream got more while it still held its lease");
                releaseAck.countDown();
                ack.get(5, TimeUnit.SECONDS);
            } finally {
                releaseAck.countDown();
            }
        }

        assertEquals(List.of(1, 1), responseSizes(stream));
    }

    @Test
    void ackDuringAStreamPullMakesRoomInThatPull() throws Exception {
        // The ack takes no lock. It removes its lease and then waits to wake the stream that is pulling.
        Stream stream = duringAStreamPull(pulling -> ack(pulling, 1));

        assertEquals(List.of(3, 2), responseSizes(stream));
    }

    @Test
    void nackDuringAStreamPullWaitsAndThenMakesRoom() throws Exception {
        Stream stream = duringAStreamPull(pulling -> controller.modifyAckDeadline(
                ModifyAckDeadlineRequest.newBuilder().setSubscription(SUBSCRIPTION)
                        .addAckIds(pulling.messages().get(1).getAckId()).setAckDeadlineSeconds(0).build(),
                new Events<>(new ArrayList<>(), "nack")));

        // The pull releases the lease lock after each message, so the nack makes room during it or after
        // it. One ack and one nack let the stream of 3 have 5 messages either way.
        assertEquals(5, stream.messages().size());
    }

    @Test
    void leaseExpiryDuringAStreamPullWaitsAndThenMakesRoom() throws Exception {
        Stream stream = duringAStreamPull(pulling -> {
            clock.advance(Duration.ofSeconds(11));
            service.expireLeases();
        });

        // As for the nack: one ack and two expired leases let the stream of 3 have 6 messages.
        assertEquals(6, stream.messages().size());
    }

    @Test
    void seekDuringAStreamPullWaitsAndThenMakesRoom() throws Exception {
        Stream stream = duringAStreamPull(pulling -> service.seek(SUBSCRIPTION, null,
                Timestamps.fromMillis(clock.instant().plusSeconds(60).toEpochMilli())));
        assertEquals(List.of(3, 1), responseSizes(stream));

        publish(4, 10);

        assertEquals(List.of(3, 1, 1, 1, 1), responseSizes(stream));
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

        awaitMessages(next, 2);
        assertEquals(List.of("m1", "m2"), next.messages().stream()
                .map(received -> received.getMessage().getData().toStringUtf8()).toList());
    }

    @Test
    void streamOpenedBeforeOrderingWasTurnedOnStillHandsOverWhenItCloses() throws Exception {
        Stream oldest = open(SUBSCRIPTION, 1, 0);
        Stream next = open(SUBSCRIPTION, 0, 0);
        controller.updateSubscription(UpdateSubscriptionRequest.newBuilder()
                .setSubscription(Subscription.newBuilder().setName(SUBSCRIPTION).setEnableMessageOrdering(true))
                .setUpdateMask(FieldMask.newBuilder().addPaths("enable_message_ordering"))
                .build(), new Events<>(new ArrayList<>(), "update"));
        for (int i = 0; i < 3; i++) {
            service.publish(TOPIC, List.of(PubsubMessage.newBuilder()
                    .setData(ByteString.copyFromUtf8("m" + i)).setOrderingKey("k").build()));
        }
        assertEquals(1, oldest.messages().size());
        assertTrue(next.messages().isEmpty());

        oldest.requests.onCompleted();

        awaitMessages(next, 2);
        assertEquals(List.of("m1", "m2"), next.messages().stream()
                .map(received -> received.getMessage().getData().toStringUtf8()).toList());
    }

    /**
     * A stream of 3 holds the first 3 of 6 messages. An ack of the first makes its pull go on, and the pull
     * stops after it took the fourth message from the queue and before it leased it, with the lease lock
     * held. {@code competing} then runs on another thread, and the pull goes on once that thread waits for
     * a Pub/Sub lock.
     */
    private Stream duringAStreamPull(Consumer<Stream> competing) throws Exception {
        publish(6, 10);
        Stream stream = open(SUBSCRIPTION, 3, 0);
        assertEquals(List.of(3), responseSizes(stream));
        CountDownLatch pullTookAMessage = new CountDownLatch(1);
        CountDownLatch releasePull = new CountDownLatch(1);
        // The ack reads the clock, and the pull it wakes reads it next.
        clock.onNextRead(() -> clock.onNextRead(() -> {
            pullTookAMessage.countDown();
            await(releasePull);
        }));
        AtomicReference<Thread> competingThread = new AtomicReference<>();

        try (ExecutorService executor = Executors.newFixedThreadPool(2)) {
            try {
                Future<?> pull = executor.submit(() -> ack(stream, 0));
                assertTrue(pullTookAMessage.await(5, TimeUnit.SECONDS));
                Future<?> other = executor.submit(() -> {
                    competingThread.set(Thread.currentThread());
                    competing.accept(stream);
                });
                awaitBlockedOnAPubSubLock(competingThread);
                assertFalse(other.isDone());
                releasePull.countDown();
                pull.get(5, TimeUnit.SECONDS);
                other.get(5, TimeUnit.SECONDS);
            } finally {
                releasePull.countDown();
            }
        }
        assertNull(stream.error.get());
        return stream;
    }

    private void ack(Stream stream, int index) {
        controller.acknowledge(AcknowledgeRequest.newBuilder().setSubscription(SUBSCRIPTION)
                .addAckIds(stream.messages().get(index).getAckId()).build(), new Events<>(new ArrayList<>(), "ack"));
    }

    private static void awaitBlockedOnAPubSubLock(AtomicReference<Thread> worker) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!isBlockedOnAPubSubLock(worker.get())) {
            assertTrue(System.nanoTime() < deadline, "the competing call never waited for the pull");
            Thread.onSpinWait();
        }
    }

    private static boolean isBlockedOnAPubSubLock(Thread thread) {
        if (thread == null || thread.getState() != Thread.State.BLOCKED) {
            return false;
        }
        StackTraceElement[] stack = thread.getStackTrace();
        return stack.length > 0 && (stack[0].getClassName().equals(PubSubService.class.getName())
                || stack[0].getClassName().equals(PubSubSubscriberController.class.getName()));
    }

    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(5, TimeUnit.SECONDS));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
    }

    // The next stream is woken from the lease expiry executor, so its messages arrive a moment later.
    private static void awaitMessages(Stream stream, int count) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (stream.messages().size() < count && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
    }

    private static List<Integer> responseSizes(Stream stream) {
        return stream.responses.stream().map(StreamingPullResponse::getReceivedMessagesCount).toList();
    }

    private static int largestResponse(Stream stream) {
        return stream.responses.stream().mapToInt(StreamingPullResponse::getSerializedSize).max().orElse(0);
    }

    private static List<String> messageIds(Stream stream) {
        return stream.messages().stream().map(received -> received.getMessage().getMessageId()).toList();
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
