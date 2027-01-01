package io.floci.gcp.services.pubsub;

import com.google.protobuf.ByteString;
import com.google.protobuf.Empty;
import com.google.protobuf.FieldMask;
import com.google.protobuf.Timestamp;
import com.google.protobuf.util.Durations;
import com.google.pubsub.v1.AcknowledgeRequest;
import com.google.pubsub.v1.BigQueryConfig;
import com.google.pubsub.v1.CreateSnapshotRequest;
import com.google.pubsub.v1.DeadLetterPolicy;
import com.google.pubsub.v1.ExpirationPolicy;
import com.google.pubsub.v1.GetSnapshotRequest;
import com.google.pubsub.v1.GetSubscriptionRequest;
import com.google.pubsub.v1.ListSnapshotsRequest;
import com.google.pubsub.v1.ListSnapshotsResponse;
import com.google.pubsub.v1.ListSubscriptionsRequest;
import com.google.pubsub.v1.ListSubscriptionsResponse;
import com.google.pubsub.v1.ModifyAckDeadlineRequest;
import com.google.pubsub.v1.ModifyPushConfigRequest;
import com.google.pubsub.v1.PubsubMessage;
import com.google.pubsub.v1.PullRequest;
import com.google.pubsub.v1.PullResponse;
import com.google.pubsub.v1.PushConfig;
import com.google.pubsub.v1.ReceivedMessage;
import com.google.pubsub.v1.RetryPolicy;
import com.google.pubsub.v1.SeekRequest;
import com.google.pubsub.v1.SeekResponse;
import com.google.pubsub.v1.Snapshot;
import com.google.pubsub.v1.StreamingPullRequest;
import com.google.pubsub.v1.StreamingPullResponse;
import com.google.pubsub.v1.Subscription;
import com.google.pubsub.v1.Topic;
import com.google.pubsub.v1.UpdateSnapshotRequest;
import com.google.pubsub.v1.UpdateSubscriptionRequest;
import io.floci.core.storage.InMemoryStorage;
import io.floci.gcp.core.common.GcpException;
import io.floci.gcp.services.iam.IamServices;
import io.floci.gcp.services.iam.authorization.IamGrpcDeliveryAuthorization;
import io.floci.gcp.services.iamcredentials.IamCredentialsServices;
import io.floci.gcp.services.pubsub.model.StoredSubscription;
import io.grpc.Context;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.StreamObserver;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;

class PubSubSubscriberControllerTest {

    private PubSubService service;
    private PubSubSubscriberController controller;
    private MutableClock clock;

    @BeforeEach
    void setUp() {
        clock = new MutableClock(Instant.parse("2026-01-01T00:00:00Z"));
        service = new PubSubService(
                new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                IamServices.inMemory(),
                clock);
        controller = new PubSubSubscriberController(service);
    }

    @Test
    void cancelledContextPreventsLateRequestsFromRegisteringAListener() throws Exception {
        PubSubService observed = spy(service);
        Context.CancellableContext context = Context.current().withCancellation();
        RecordingObserver<StreamingPullResponse> responses = new RecordingObserver<>();
        StreamObserver<StreamingPullRequest> requests = context.call(
                () -> new PubSubSubscriberController(observed).streamingPull(responses));
        context.cancel(null);

        requests.onNext(StreamingPullRequest.newBuilder()
                .setSubscription("projects/p1/subscriptions/sub1").build());

        verify(observed, never()).registerMessageListener(any(), any());
        assertTrue(responses.values.isEmpty());
        assertNull(responses.error.get());
    }

    @Test
    void contextCancellationUnregistersListenerAndPreservesOutstandingLease() throws Exception {
        String topic = "projects/p1/topics/topic1";
        String subscription = "projects/p1/subscriptions/sub1";
        service.createTopic(topic);
        service.createSubscription(subscription, topic, 10);
        PubSubService observed = spy(service);
        AtomicInteger unregisters = new AtomicInteger();
        doAnswer(invocation -> {
            Runnable unregister = (Runnable) invocation.callRealMethod();
            return (Runnable) () -> {
                unregister.run();
                unregisters.incrementAndGet();
            };
        }).when(observed).registerMessageListener(eq(subscription), any());
        Context.CancellableContext context = Context.current().withCancellation();
        RecordingObserver<StreamingPullResponse> responses = new RecordingObserver<>();
        StreamObserver<StreamingPullRequest> requests = context.call(
                () -> new PubSubSubscriberController(observed).streamingPull(responses));
        requests.onNext(StreamingPullRequest.newBuilder().setSubscription(subscription)
                .setStreamAckDeadlineSeconds(10).build());
        observed.publish(topic, List.of(PubsubMessage.newBuilder().setData(ByteString.copyFromUtf8("unacked")).build()));
        ReceivedMessage first = responses.values.getFirst().getReceivedMessages(0);

        context.cancel(null);
        requests.onNext(StreamingPullRequest.newBuilder().setSubscription(subscription).build());
        requests.onError(Status.CANCELLED.asException());
        requests.onCompleted();
        assertEquals(1, unregisters.get(), "cleanup should run exactly once");

        observed.publish(topic, List.of(PubsubMessage.newBuilder().setData(ByteString.copyFromUtf8("recovery")).build()));
        assertEquals(1, responses.values.size(), "the cancelled stream must not consume newly published messages");
        List<ReceivedMessage> recovery = observed.pull(subscription, 10);
        assertEquals(1, recovery.size());
        assertEquals("recovery", recovery.getFirst().getMessage().getData().toStringUtf8());
        observed.acknowledge(subscription, List.of(recovery.getFirst().getAckId()));
        assertTrue(observed.pull(subscription, 10).isEmpty());

        clock.advance(Duration.ofSeconds(10));
        observed.expireLeases();
        List<ReceivedMessage> redelivery = observed.pull(subscription, 10);
        assertEquals(1, redelivery.size());
        assertEquals(first.getMessage().getMessageId(), redelivery.getFirst().getMessage().getMessageId());
        assertNotEquals(first.getAckId(), redelivery.getFirst().getAckId());
    }

    @Test
    void cancellationDuringListenerRegistrationStillUnregistersTheListener() throws Exception {
        String topic = "projects/p1/topics/topic1";
        String subscription = "projects/p1/subscriptions/sub1";
        service.createTopic(topic);
        service.createSubscription(subscription, topic, 10);
        PubSubService observed = spy(service);
        CountDownLatch registered = new CountDownLatch(1);
        CountDownLatch finishRegistration = new CountDownLatch(1);
        CountDownLatch cancellationStarted = new CountDownLatch(1);
        AtomicInteger unregisters = new AtomicInteger();
        doAnswer(invocation -> {
            Runnable unregister = (Runnable) invocation.callRealMethod();
            registered.countDown();
            assertTrue(finishRegistration.await(5, TimeUnit.SECONDS));
            return (Runnable) () -> {
                unregister.run();
                unregisters.incrementAndGet();
            };
        }).when(observed).registerMessageListener(eq(subscription), any());
        Context.CancellableContext context = Context.current().withCancellation();
        context.addListener(ignored -> cancellationStarted.countDown(), Runnable::run);
        RecordingObserver<StreamingPullResponse> responses = new RecordingObserver<>();
        StreamObserver<StreamingPullRequest> requests = context.call(
                () -> new PubSubSubscriberController(observed).streamingPull(responses));
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<?> registration = executor.submit(() -> requests.onNext(
                    StreamingPullRequest.newBuilder().setSubscription(subscription).build()));
            try {
                assertTrue(registered.await(5, TimeUnit.SECONDS));
                Future<?> cancellation = executor.submit(() -> context.cancel(null));
                assertTrue(cancellationStarted.await(5, TimeUnit.SECONDS));
                finishRegistration.countDown();
                registration.get(5, TimeUnit.SECONDS);
                cancellation.get(5, TimeUnit.SECONDS);
                assertEquals(1, unregisters.get());
                observed.publish(topic, List.of(PubsubMessage.newBuilder()
                        .setData(ByteString.copyFromUtf8("recovery")).build()));
                assertTrue(responses.values.isEmpty());
                assertEquals(1, observed.pull(subscription, 10).size());
            } finally {
                finishRegistration.countDown();
                context.cancel(null);
            }
        }
    }

    @Test
    void streamingPullReceivesMessagePublishedAfterStreamOpens() throws Exception {
        String topic = "projects/p1/topics/topic1";
        String subscription = "projects/p1/subscriptions/sub1";
        service.createTopic(topic);
        service.createSubscription(subscription, topic, 10);

        RecordingObserver<StreamingPullResponse> responseObserver = new RecordingObserver<>();
        StreamObserver<StreamingPullRequest> requestObserver = controller.streamingPull(responseObserver);

        requestObserver.onNext(StreamingPullRequest.newBuilder()
                .setSubscription(subscription)
                .build());

        service.publish(topic, List.of(PubsubMessage.newBuilder()
                .setData(ByteString.copyFromUtf8("hello"))
                .putAttributes("source", "streaming-pull-test")
                .build()));

        assertTrue(responseObserver.awaitValue(), "streaming pull should deliver published message");
        assertNull(responseObserver.error.get());
        StreamingPullResponse response = responseObserver.values.get(0);
        assertEquals(1, response.getReceivedMessagesCount());
        assertEquals("hello", response.getReceivedMessages(0).getMessage().getData().toStringUtf8());
        assertEquals("streaming-pull-test",
                response.getReceivedMessages(0).getMessage().getAttributesOrThrow("source"));

        requestObserver.onCompleted();
    }

    @Test
    void streamingPullUsesDeliveryAuthorizationForRequestsAndPublishedMessages() throws Exception {
        String topic = "projects/p1/topics/delivery-check";
        String subscription = "projects/p1/subscriptions/delivery-check";
        service.createTopic(topic);
        service.createSubscription(subscription, topic, 10);
        AtomicInteger checks = new AtomicInteger();
        Context context = IamGrpcDeliveryAuthorization.withDelivery(Context.current(), (resource, delivery) -> {
            assertEquals(subscription, resource);
            checks.incrementAndGet();
            delivery.run();
        });
        Context previous = context.attach();
        try {
            RecordingObserver<StreamingPullResponse> responses = new RecordingObserver<>();
            StreamObserver<StreamingPullRequest> requests = controller.streamingPull(responses);
            requests.onNext(StreamingPullRequest.newBuilder().setSubscription(subscription).build());
            assertEquals(1, checks.get());

            service.publish(topic, List.of(PubsubMessage.newBuilder()
                    .setData(ByteString.copyFromUtf8("published")).build()));
            assertTrue(responses.awaitValue());
            assertEquals(2, checks.get());

            requests.onNext(StreamingPullRequest.getDefaultInstance());
            assertEquals(3, checks.get());
            requests.onCompleted();
        } finally {
            context.detach(previous);
        }
    }

    @Test
    void streamingPullDoesNotAcknowledgeAfterDeliveryAuthorizationIsRevoked() throws Exception {
        String topic = "projects/p1/topics/ack-revoked";
        String subscription = "projects/p1/subscriptions/ack-revoked";
        PubSubService observed = spy(service);
        observed.createTopic(topic);
        observed.createSubscription(subscription, topic, 10);
        observed.publish(topic, List.of(PubsubMessage.newBuilder()
                .setData(ByteString.copyFromUtf8("delivered")).build()));
        AtomicBoolean allowed = new AtomicBoolean(true);
        Context context = IamGrpcDeliveryAuthorization.withDelivery(Context.current(), (resource, delivery) -> {
            assertEquals(subscription, resource);
            if (!allowed.get()) {
                throw GcpException.permissionDenied("subscription revoked");
            }
            delivery.run();
        });
        Context previous = context.attach();
        try {
            RecordingObserver<StreamingPullResponse> responses = new RecordingObserver<>();
            StreamObserver<StreamingPullRequest> requests =
                    new PubSubSubscriberController(observed).streamingPull(responses);
            requests.onNext(StreamingPullRequest.newBuilder().setSubscription(subscription).build());
            assertTrue(responses.awaitValue());
            String ackId = responses.values.getFirst().getReceivedMessages(0).getAckId();

            allowed.set(false);
            requests.onNext(StreamingPullRequest.newBuilder().addAckIds(ackId)
                    .addModifyDeadlineAckIds(ackId).addModifyDeadlineSeconds(0).build());

            assertEquals(Status.Code.PERMISSION_DENIED, Status.fromThrowable(responses.error.get()).getCode());
            verify(observed, never()).applyAcks(eq(subscription), anyList());
            verify(observed, never()).applyAckDeadline(eq(subscription), anyList(), anyInt());
        } finally {
            context.detach(previous);
        }
    }

    @Test
    void streamingPullOnlyReceivesMessagesMatchingTheSubscriptionFilter() throws Exception {
        String topic = "projects/p1/topics/topic1";
        String subscription = "projects/p1/subscriptions/sub1";
        service.createTopic(topic);
        service.createSubscription(subscription, topic, 10, null, false, null,
                "attributes.event_type = \"match\"", null, null, null, null, null, 0, false, false);

        RecordingObserver<StreamingPullResponse> responseObserver = new RecordingObserver<>();
        StreamObserver<StreamingPullRequest> requestObserver = controller.streamingPull(responseObserver);

        requestObserver.onNext(StreamingPullRequest.newBuilder()
                .setSubscription(subscription)
                .build());

        service.publish(topic, List.of(PubsubMessage.newBuilder()
                .setData(ByteString.copyFromUtf8("dropped"))
                .putAttributes("event_type", "nomatch")
                .build()));

        assertTrue(responseObserver.staysBelow(1),
                "streaming pull should not deliver a message the filter excludes");

        service.publish(topic, List.of(PubsubMessage.newBuilder()
                .setData(ByteString.copyFromUtf8("delivered"))
                .putAttributes("event_type", "match")
                .build()));

        assertTrue(responseObserver.awaitValue(), "streaming pull should deliver the matching message");
        assertNull(responseObserver.error.get());
        StreamingPullResponse response = responseObserver.values.get(0);
        assertEquals(1, response.getReceivedMessagesCount());
        assertEquals("delivered", response.getReceivedMessages(0).getMessage().getData().toStringUtf8());

        requestObserver.onCompleted();
    }

    @Test
    void modifyAckDeadlineOverGrpcWithZeroRedeliversTheMessageOnTheNextPull() {
        String topic = "projects/p1/topics/topic1";
        String subscription = "projects/p1/subscriptions/sub1";
        service.createTopic(topic);
        service.createSubscription(subscription, topic, 10);
        service.publish(topic, List.of(PubsubMessage.newBuilder()
                .setData(ByteString.copyFromUtf8("hello"))
                .build()));
        List<ReceivedMessage> first = service.pull(subscription, 1);
        assertEquals(1, first.size());
        assertTrue(service.pull(subscription, 1).isEmpty());

        RecordingObserver<Empty> responseObserver = new RecordingObserver<>();
        controller.modifyAckDeadline(ModifyAckDeadlineRequest.newBuilder()
                .setSubscription(subscription)
                .addAckIds(first.get(0).getAckId())
                .setAckDeadlineSeconds(0)
                .build(), responseObserver);

        assertNull(responseObserver.error.get());
        assertEquals(1, responseObserver.values.size());
        List<ReceivedMessage> redelivered = service.pull(subscription, 1);
        assertEquals(1, redelivered.size());
        assertEquals("hello", redelivered.get(0).getMessage().getData().toStringUtf8());
        assertEquals(first.get(0).getMessage().getMessageId(), redelivered.get(0).getMessage().getMessageId());
    }

    @Test
    void acknowledgeOverGrpcRefusesAMalformedAckIdAndAMissingSubscription() {
        String topic = "projects/p1/topics/topic1";
        String subscription = "projects/p1/subscriptions/sub1";
        service.createTopic(topic);
        service.createSubscription(subscription, topic, 10);

        RecordingObserver<Empty> malformed = new RecordingObserver<>();
        controller.acknowledge(AcknowledgeRequest.newBuilder()
                .setSubscription(subscription).addAckIds("x").build(), malformed);
        RecordingObserver<Empty> missing = new RecordingObserver<>();
        controller.acknowledge(AcknowledgeRequest.newBuilder()
                .setSubscription("projects/p1/subscriptions/missing").addAckIds("x").build(), missing);

        Status status = Status.fromThrowable(malformed.error.get());
        assertEquals(Status.Code.INVALID_ARGUMENT, status.getCode());
        assertEquals("You have passed an invalid ack ID to the service (ack_id=x).", status.getDescription());
        assertTrue(malformed.values.isEmpty());
        assertEquals(Status.Code.NOT_FOUND, Status.fromThrowable(missing.error.get()).getCode());
        assertTrue(missing.values.isEmpty());
    }

    @Test
    void modifyAckDeadlineOverGrpcRejectsADeadlineOverTenMinutes() {
        String topic = "projects/p1/topics/topic1";
        String subscription = "projects/p1/subscriptions/sub1";
        service.createTopic(topic);
        service.createSubscription(subscription, topic, 10);

        RecordingObserver<Empty> responseObserver = new RecordingObserver<>();
        controller.modifyAckDeadline(ModifyAckDeadlineRequest.newBuilder()
                .setSubscription(subscription)
                .addAckIds("some-ack-id")
                .setAckDeadlineSeconds(601)
                .build(), responseObserver);

        Status status = ((StatusRuntimeException) responseObserver.error.get()).getStatus();
        assertEquals(Status.Code.INVALID_ARGUMENT, status.getCode());
        assertEquals("Invalid ack deadline given (ack_deadline=601). "
                + "The ack deadline must be between 0 and 600 seconds.", status.getDescription());
        assertTrue(responseObserver.values.isEmpty());
    }

    @Test
    void streamingPullNackRedeliversTheMessageOnTheStream() throws Exception {
        String topic = "projects/p1/topics/topic1";
        String subscription = "projects/p1/subscriptions/sub1";
        service.createTopic(topic);
        service.createSubscription(subscription, topic, 10);

        RecordingObserver<StreamingPullResponse> responseObserver = new RecordingObserver<>();
        StreamObserver<StreamingPullRequest> requestObserver = controller.streamingPull(responseObserver);
        requestObserver.onNext(StreamingPullRequest.newBuilder()
                .setSubscription(subscription)
                .build());
        service.publish(topic, List.of(PubsubMessage.newBuilder()
                .setData(ByteString.copyFromUtf8("retry me"))
                .build()));
        assertTrue(responseObserver.awaitValues(1), "streaming pull should deliver the published message");
        ReceivedMessage first = responseObserver.values.get(0).getReceivedMessages(0);

        requestObserver.onNext(StreamingPullRequest.newBuilder()
                .addModifyDeadlineAckIds(first.getAckId())
                .addModifyDeadlineSeconds(0)
                .build());

        assertTrue(responseObserver.awaitValues(2), "a nack over the stream should redeliver the message");
        assertNull(responseObserver.error.get());
        StreamingPullResponse redelivered = responseObserver.values.get(1);
        assertEquals(1, redelivered.getReceivedMessagesCount());
        assertEquals(first.getMessage().getMessageId(), redelivered.getReceivedMessages(0).getMessage().getMessageId());
        assertNotEquals(first.getAckId(), redelivered.getReceivedMessages(0).getAckId());

        requestObserver.onCompleted();
    }

    @Test
    void streamingPullNackDoesNotDeadlockWithAnotherStreamWaitingForPolicyLock() throws Exception {
        String topic = "projects/p1/topics/concurrent-nack";
        String subscription = "projects/p1/subscriptions/concurrent-nack";
        service.createTopic(topic);
        service.createSubscription(subscription, topic, 10);

        Object policyLock = new Object();
        CountDownLatch policyHeld = new CountDownLatch(1);
        CountDownLatch requestWaitingForPolicy = new CountDownLatch(1);
        AtomicReference<Thread> requestThread = new AtomicReference<>();
        AtomicReference<Thread> nackThread = new AtomicReference<>();
        Context context = IamGrpcDeliveryAuthorization.withDelivery(Context.current(), (resource, delivery) -> {
            assertEquals(subscription, resource);
            if (Thread.currentThread() == requestThread.get()) {
                requestWaitingForPolicy.countDown();
            }
            synchronized (policyLock) {
                if (Thread.currentThread() == nackThread.get()) {
                    policyHeld.countDown();
                    try {
                        if (!requestWaitingForPolicy.await(2, TimeUnit.SECONDS)) {
                            throw new AssertionError("request did not reach policy authorization");
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new AssertionError(e);
                    }
                }
                delivery.run();
            }
        });
        Context previous = context.attach();
        RecordingObserver<StreamingPullResponse> firstResponses = new RecordingObserver<>();
        RecordingObserver<StreamingPullResponse> secondResponses = new RecordingObserver<>();
        StreamObserver<StreamingPullRequest> first;
        StreamObserver<StreamingPullRequest> second;
        try {
            first = controller.streamingPull(firstResponses);
            second = controller.streamingPull(secondResponses);
            first.onNext(StreamingPullRequest.newBuilder().setSubscription(subscription).build());
            second.onNext(StreamingPullRequest.newBuilder().setSubscription(subscription).build());
        } finally {
            context.detach(previous);
        }

        service.publish(topic, List.of(PubsubMessage.newBuilder()
                .setData(ByteString.copyFromUtf8("retry me")).build()));
        assertEquals(1, firstResponses.values.size());
        String ackId = firstResponses.values.getFirst().getReceivedMessages(0).getAckId();
        AtomicReference<Throwable> workerError = new AtomicReference<>();
        Thread pendingNack = Thread.ofVirtual().start(() -> {
            try {
                nackThread.set(Thread.currentThread());
                second.onNext(StreamingPullRequest.newBuilder()
                        .addModifyDeadlineAckIds(ackId).addModifyDeadlineSeconds(0).build());
            } catch (Throwable t) {
                workerError.set(t);
            }
        });
        assertTrue(policyHeld.await(2, TimeUnit.SECONDS));
        Thread pendingRequest = Thread.ofVirtual().start(() -> {
            try {
                requestThread.set(Thread.currentThread());
                first.onNext(StreamingPullRequest.getDefaultInstance());
            } catch (Throwable t) {
                workerError.set(t);
            }
        });

        pendingNack.join(2000);
        pendingRequest.join(2000);
        assertFalse(pendingNack.isAlive(), "nack listener must not wait on the other stream's delivery lock");
        assertFalse(pendingRequest.isAlive(), "pending stream request must finish after the policy lock is released");
        assertNull(workerError.get());
        assertEquals(1, firstResponses.values.size());
        assertEquals(1, secondResponses.values.size());
        assertNull(firstResponses.error.get());
        assertNull(secondResponses.error.get());
        first.onCompleted();
        second.onCompleted();
    }

    @Test
    void streamingPullNackNotifiesListenersAfterAuthorizationReturns() throws Exception {
        String topic = "projects/p1/topics/deferred-nack";
        String subscription = "projects/p1/subscriptions/deferred-nack";
        service.createTopic(topic);
        service.createSubscription(subscription, topic, 10);
        Object policyLock = new Object();
        Context context = IamGrpcDeliveryAuthorization.withDelivery(Context.current(), (resource, delivery) -> {
            synchronized (policyLock) {
                delivery.run();
            }
        });
        Context previous = context.attach();
        RecordingObserver<StreamingPullResponse> responses = new RecordingObserver<>();
        StreamObserver<StreamingPullRequest> requests;
        try {
            requests = controller.streamingPull(responses);
            requests.onNext(StreamingPullRequest.newBuilder().setSubscription(subscription).build());
        } finally {
            context.detach(previous);
        }
        service.publish(topic, List.of(PubsubMessage.newBuilder().setData(ByteString.copyFromUtf8("retry")).build()));
        assertEquals(1, responses.values.size());
        String ackId = responses.values.getFirst().getReceivedMessages(0).getAckId();
        AtomicBoolean listenerCalled = new AtomicBoolean(false);
        AtomicBoolean listenerHeldPolicyLock = new AtomicBoolean(true);
        Runnable unregister = service.registerMessageListener(subscription, () -> {
            listenerCalled.set(true);
            listenerHeldPolicyLock.set(Thread.holdsLock(policyLock));
        });

        requests.onNext(StreamingPullRequest.newBuilder()
                .addModifyDeadlineAckIds(ackId).addModifyDeadlineSeconds(0).build());

        assertTrue(listenerCalled.get());
        assertFalse(listenerHeldPolicyLock.get());
        assertNull(responses.error.get());
        unregister.run();
        requests.onCompleted();
    }

    @Test
    void streamingPullLeaseExtensionKeepsTheMessageOutstanding() throws Exception {
        String topic = "projects/p1/topics/topic1";
        String subscription = "projects/p1/subscriptions/sub1";
        service.createTopic(topic);
        service.createSubscription(subscription, topic, 10);

        RecordingObserver<StreamingPullResponse> responseObserver = new RecordingObserver<>();
        StreamObserver<StreamingPullRequest> requestObserver = controller.streamingPull(responseObserver);
        requestObserver.onNext(StreamingPullRequest.newBuilder()
                .setSubscription(subscription)
                .setStreamAckDeadlineSeconds(60)
                .build());
        service.publish(topic, List.of(PubsubMessage.newBuilder()
                .setData(ByteString.copyFromUtf8("keep me"))
                .build()));
        assertTrue(responseObserver.awaitValues(1), "streaming pull should deliver the published message");

        requestObserver.onNext(StreamingPullRequest.newBuilder()
                .addModifyDeadlineAckIds(responseObserver.values.get(0).getReceivedMessages(0).getAckId())
                .addModifyDeadlineSeconds(60)
                .build());

        assertTrue(responseObserver.staysBelow(2), "a lease extension must not redeliver the message");
        assertNull(responseObserver.error.get());
        assertTrue(service.pull(subscription, 10).isEmpty());

        requestObserver.onCompleted();
    }

    @Test
    void streamingPullReportsDeliveryAttemptsAndForwardsTheDeadLetterToAStream() throws Exception {
        String topic = "projects/p1/topics/topic1";
        String deadLetterTopic = "projects/p1/topics/dlq";
        String subscription = "projects/p1/subscriptions/sub1";
        String deadLetterSubscription = "projects/p1/subscriptions/dlq-sub";
        service.createTopic(topic);
        service.createTopic(deadLetterTopic);
        service.createSubscription(deadLetterSubscription, deadLetterTopic, 60);
        createDeadLetterSubscription(subscription, topic, deadLetterTopic);

        RecordingObserver<StreamingPullResponse> deadLetters = new RecordingObserver<>();
        StreamObserver<StreamingPullRequest> deadLetterStream = controller.streamingPull(deadLetters);
        deadLetterStream.onNext(StreamingPullRequest.newBuilder().setSubscription(deadLetterSubscription).build());
        RecordingObserver<StreamingPullResponse> responses = new RecordingObserver<>();
        StreamObserver<StreamingPullRequest> stream = controller.streamingPull(responses);
        stream.onNext(StreamingPullRequest.newBuilder().setSubscription(subscription).build());
        service.publish(topic, List.of(PubsubMessage.newBuilder().setData(ByteString.copyFromUtf8("msg")).build()));

        for (int attempt = 1; attempt <= 5; attempt++) {
            assertTrue(responses.awaitValues(attempt), "delivery " + attempt + " should reach the stream");
            ReceivedMessage received = responses.values.get(attempt - 1).getReceivedMessages(0);
            assertEquals(attempt, received.getDeliveryAttempt());
            stream.onNext(StreamingPullRequest.newBuilder()
                    .addModifyDeadlineAckIds(received.getAckId())
                    .addModifyDeadlineSeconds(0)
                    .build());
        }

        assertTrue(deadLetters.awaitValue(), "the dead letter should reach the dead-letter stream");
        assertEquals("5", deadLetters.values.get(0).getReceivedMessages(0).getMessage()
                .getAttributesMap().get("CloudPubSubDeadLetterSourceDeliveryCount"));
        assertTrue(responses.staysBelow(6), "a dead-lettered message must not come back on the source stream");
        assertNull(responses.error.get());
        stream.onCompleted();
        deadLetterStream.onCompleted();
    }

    @Test
    void streamingPullForwardsDeadLettersAfterReleasingTheStreamLock() throws Exception {
        String topic = "projects/p1/topics/topic1";
        String deadLetterTopic = "projects/p1/topics/dlq";
        String subscription = "projects/p1/subscriptions/sub1";
        String deadLetterSubscription = "projects/p1/subscriptions/dlq-sub";
        service.createTopic(topic);
        service.createTopic(deadLetterTopic);
        service.createSubscription(deadLetterSubscription, deadLetterTopic, 60);
        createDeadLetterSubscription(subscription, topic, deadLetterTopic);
        RecordingObserver<StreamingPullResponse> responses = new RecordingObserver<>();
        StreamObserver<StreamingPullRequest> stream = controller.streamingPull(responses);
        stream.onNext(StreamingPullRequest.newBuilder().setSubscription(subscription).build());
        AtomicReference<String> streamLock = new AtomicReference<>("the dead letter was never published");

        try (ExecutorService executor = Executors.newSingleThreadExecutor()) {
            // A delivery on the dead-letter subscription can take another stream's lock. If the forwarding
            // stream still held its own, two streams that dead-letter into each other's topics would deadlock.
            service.registerMessageListener(deadLetterSubscription, () -> {
                Future<?> otherRequest = executor.submit(() -> stream.onNext(StreamingPullRequest.getDefaultInstance()));
                try {
                    otherRequest.get(5, TimeUnit.SECONDS);
                    streamLock.set("free");
                } catch (TimeoutException e) {
                    streamLock.set("held while forwarding the dead letter");
                } catch (Exception e) {
                    streamLock.set(e.toString());
                }
            });
            service.publish(topic, List.of(PubsubMessage.newBuilder()
                    .setData(ByteString.copyFromUtf8("msg")).build()));
            for (int attempt = 1; attempt <= 5; attempt++) {
                assertTrue(responses.awaitValues(attempt), "delivery " + attempt + " should reach the stream");
                stream.onNext(StreamingPullRequest.newBuilder()
                        .addModifyDeadlineAckIds(responses.values.get(attempt - 1).getReceivedMessages(0).getAckId())
                        .addModifyDeadlineSeconds(0)
                        .build());
            }
        }

        assertEquals("free", streamLock.get());
        stream.onCompleted();
    }

    private void createDeadLetterSubscription(String subscription, String topic, String deadLetterTopic) {
        service.createSubscription(subscription, topic, 60, null, false, null, null, null,
                null, null, null, deadLetterTopic, 5, false, false);
    }

    @Test
    void streamingPullRedeliversOnTheStreamOnceTheStreamAckDeadlinePasses() throws Exception {
        String topic = "projects/p1/topics/topic1";
        String subscription = "projects/p1/subscriptions/sub1";
        service.createTopic(topic);
        service.createSubscription(subscription, topic, 60);

        RecordingObserver<StreamingPullResponse> responseObserver = new RecordingObserver<>();
        StreamObserver<StreamingPullRequest> requestObserver = controller.streamingPull(responseObserver);
        requestObserver.onNext(StreamingPullRequest.newBuilder()
                .setSubscription(subscription)
                .setStreamAckDeadlineSeconds(10)
                .build());
        service.publish(topic, List.of(PubsubMessage.newBuilder()
                .setData(ByteString.copyFromUtf8("expire me"))
                .build()));
        assertTrue(responseObserver.awaitValues(1), "streaming pull should deliver the published message");
        ReceivedMessage first = responseObserver.values.get(0).getReceivedMessages(0);

        clock.advance(Duration.ofSeconds(9));
        service.expireLeases();
        assertTrue(responseObserver.staysBelow(2), "the message must stay leased until the stream deadline");

        clock.advance(Duration.ofSeconds(1));
        service.expireLeases();
        assertTrue(responseObserver.awaitValues(2), "an expired lease should be redelivered on the stream");
        assertNull(responseObserver.error.get());
        ReceivedMessage redelivered = responseObserver.values.get(1).getReceivedMessages(0);
        assertEquals(first.getMessage().getMessageId(), redelivered.getMessage().getMessageId());
        assertNotEquals(first.getAckId(), redelivered.getAckId());

        requestObserver.onCompleted();
    }

    @Test
    void streamingPullAppliesAStreamAckDeadlineChangedOnALaterRequest() throws Exception {
        String topic = "projects/p1/topics/topic1";
        String subscription = "projects/p1/subscriptions/sub1";
        service.createTopic(topic);
        service.createSubscription(subscription, topic, 60);

        RecordingObserver<StreamingPullResponse> responseObserver = new RecordingObserver<>();
        StreamObserver<StreamingPullRequest> requestObserver = controller.streamingPull(responseObserver);
        requestObserver.onNext(StreamingPullRequest.newBuilder()
                .setSubscription(subscription)
                .setStreamAckDeadlineSeconds(60)
                .build());
        requestObserver.onNext(StreamingPullRequest.newBuilder()
                .setStreamAckDeadlineSeconds(10)
                .build());
        service.publish(topic, List.of(PubsubMessage.newBuilder()
                .setData(ByteString.copyFromUtf8("expire me"))
                .build()));
        assertTrue(responseObserver.awaitValues(1), "streaming pull should deliver the published message");

        clock.advance(Duration.ofSeconds(10));
        service.expireLeases();

        assertTrue(responseObserver.awaitValues(2), "the updated stream deadline should apply");
        requestObserver.onCompleted();
    }

    @Test
    void streamingPullLeaseOutlivesTheStreamUntilItsDeadline() throws Exception {
        String topic = "projects/p1/topics/topic1";
        String subscription = "projects/p1/subscriptions/sub1";
        service.createTopic(topic);
        service.createSubscription(subscription, topic, 10);

        RecordingObserver<StreamingPullResponse> responseObserver = new RecordingObserver<>();
        StreamObserver<StreamingPullRequest> requestObserver = controller.streamingPull(responseObserver);
        requestObserver.onNext(StreamingPullRequest.newBuilder()
                .setSubscription(subscription)
                .setStreamAckDeadlineSeconds(60)
                .build());
        service.publish(topic, List.of(PubsubMessage.newBuilder()
                .setData(ByteString.copyFromUtf8("crashed consumer"))
                .build()));
        assertTrue(responseObserver.awaitValues(1), "streaming pull should deliver the published message");
        requestObserver.onCompleted();

        clock.advance(Duration.ofSeconds(59));
        service.expireLeases();
        assertTrue(service.pull(subscription, 10).isEmpty());

        clock.advance(Duration.ofSeconds(1));
        service.expireLeases();
        assertEquals(1, service.pull(subscription, 10).size());
    }

    @Test
    void streamingPullAbortsWithInvalidArgumentWhenModifyDeadlineListsDiffer() {
        String topic = "projects/p1/topics/topic1";
        String subscription = "projects/p1/subscriptions/sub1";
        service.createTopic(topic);
        service.createSubscription(subscription, topic, 10);

        RecordingObserver<StreamingPullResponse> responseObserver = new RecordingObserver<>();
        StreamObserver<StreamingPullRequest> requestObserver = controller.streamingPull(responseObserver);
        requestObserver.onNext(StreamingPullRequest.newBuilder()
                .setSubscription(subscription)
                .build());

        requestObserver.onNext(StreamingPullRequest.newBuilder()
                .addModifyDeadlineAckIds("ack-1")
                .addModifyDeadlineAckIds("ack-2")
                .addModifyDeadlineSeconds(0)
                .build());

        Throwable error = responseObserver.error.get();
        assertNotNull(error);
        assertEquals(Status.Code.INVALID_ARGUMENT, ((StatusRuntimeException) error).getStatus().getCode());
    }

    @Test
    void streamRequestWithABadAckOrDeadlineEndsTheStreamAndAppliesNothing() {
        String topic = "projects/p1/topics/topic1";
        String subscription = "projects/p1/subscriptions/sub1";
        service.createTopic(topic);
        service.createSubscription(subscription, topic, 600);
        service.publish(topic, List.of(PubsubMessage.newBuilder().setData(ByteString.copyFromUtf8("kept")).build()));
        String ackId = service.pull(subscription, 1).getFirst().getAckId();
        String badId = "You have passed an invalid ack ID to the service (ack_id=x).";
        String badDeadline = "Invalid ack deadline given (ack_deadline=601). The ack deadline must be between 0 and"
                + " 600 seconds.";
        String badCount = "Invalid arguments provided: the number of ack ids to modify must be equal to the number"
                + " of ack deadlines.";

        assertStreamEnds(subscription, badId, streamAcks(List.of(ackId, "x"), List.of(), List.of()));
        assertStreamEnds(subscription, badId, streamAcks(List.of(ackId), List.of("x"), List.of(20)));
        assertStreamEnds(subscription, badDeadline, streamAcks(List.of(ackId), List.of(ackId), List.of(601)));
        assertStreamEnds(subscription, badCount, streamAcks(List.of(ackId), List.of(ackId), List.of()));
        assertStreamEnds(subscription, badCount, streamAcks(List.of(), List.of(), List.of(20)));
        // The acks are checked first, then the two lists, then each deadline with its ack ID.
        assertStreamEnds(subscription, badId, streamAcks(List.of("x"), List.of(ackId), List.of()));
        assertStreamEnds(subscription, badCount, streamAcks(List.of(), List.of("x"), List.of()));
        assertStreamEnds(subscription, badDeadline, streamAcks(List.of(), List.of("x"), List.of(601)));
        assertStreamEnds(subscription, badDeadline, streamAcks(List.of(), List.of(ackId, "x"), List.of(20, 601)));
        assertStreamEnds(subscription, badId, streamAcks(List.of(), List.of("x", ackId), List.of(20, 601)));
        assertTrue(service.pull(subscription, 10).isEmpty(), "the message must still be leased");

        service.modifyAckDeadline(subscription, List.of(ackId), 0);
        assertEquals(1, service.pull(subscription, 10).size(), "no refused request may ack the message");
    }

    @Test
    void firstStreamRequestWithABadAckIdEndsTheStreamUnlessTheSubscriptionIsMissing() {
        String topic = "projects/p1/topics/topic1";
        String subscription = "projects/p1/subscriptions/sub1";
        service.createTopic(topic);
        service.createSubscription(subscription, topic, 600);

        RecordingObserver<StreamingPullResponse> refused = new RecordingObserver<>();
        controller.streamingPull(refused).onNext(StreamingPullRequest.newBuilder()
                .setSubscription(subscription).addAckIds("x").build());
        RecordingObserver<StreamingPullResponse> missing = new RecordingObserver<>();
        controller.streamingPull(missing).onNext(StreamingPullRequest.newBuilder()
                .setSubscription("projects/p1/subscriptions/missing").addAckIds("x").build());

        Status badId = Status.fromThrowable(refused.error.get());
        assertEquals(Status.Code.INVALID_ARGUMENT, badId.getCode());
        assertEquals("You have passed an invalid ack ID to the service (ack_id=x).", badId.getDescription());
        assertEquals(Status.Code.NOT_FOUND, Status.fromThrowable(missing.error.get()).getCode());
    }

    @Test
    void ackIdOfAnotherSubscriptionOnAStreamIsIgnored() {
        String topic = "projects/p1/topics/topic1";
        String subscription = "projects/p1/subscriptions/sub1";
        String other = "projects/p1/subscriptions/sub2";
        service.createTopic(topic);
        service.createSubscription(subscription, topic, 600);
        service.createSubscription(other, topic, 600);
        service.publish(topic, List.of(PubsubMessage.newBuilder().setData(ByteString.copyFromUtf8("one")).build()));
        String own = service.pull(subscription, 1).getFirst().getAckId();
        String foreign = service.pull(other, 1).getFirst().getAckId();

        RecordingObserver<StreamingPullResponse> responses = new RecordingObserver<>();
        StreamObserver<StreamingPullRequest> requests = controller.streamingPull(responses);
        requests.onNext(StreamingPullRequest.newBuilder().setSubscription(subscription).build());
        requests.onNext(streamAcks(List.of(foreign), List.of(foreign), List.of(0)));
        requests.onNext(streamAcks(List.of(foreign, own), List.of(), List.of()));

        assertNull(responses.error.get());
        requests.onCompleted();
        service.modifyAckDeadline(subscription, List.of(own), 0);
        assertTrue(service.pull(subscription, 10).isEmpty(), "the ack next to the foreign ID must count");
        assertTrue(service.pull(other, 10).isEmpty(), "the other subscription must keep its lease");
        service.modifyAckDeadline(other, List.of(foreign), 0);
        assertEquals(1, service.pull(other, 10).size());
    }

    private void assertStreamEnds(String subscription, String message, StreamingPullRequest request) {
        RecordingObserver<StreamingPullResponse> responses = new RecordingObserver<>();
        StreamObserver<StreamingPullRequest> requests = controller.streamingPull(responses);
        requests.onNext(StreamingPullRequest.newBuilder().setSubscription(subscription).build());
        assertNull(responses.error.get());

        requests.onNext(request);

        Status status = Status.fromThrowable(responses.error.get());
        assertEquals(Status.Code.INVALID_ARGUMENT, status.getCode());
        assertEquals(message, status.getDescription());
        assertTrue(responses.values.isEmpty());
    }

    private static StreamingPullRequest streamAcks(List<String> ackIds, List<String> modifiedIds,
            List<Integer> deadlines) {
        return StreamingPullRequest.newBuilder().addAllAckIds(ackIds).addAllModifyDeadlineAckIds(modifiedIds)
                .addAllModifyDeadlineSeconds(deadlines).build();
    }

    @Test
    void createSubscriptionOverGrpcStoresTheFilter() {
        service.createTopic("projects/p1/topics/topic1");

        RecordingObserver<Subscription> responseObserver = new RecordingObserver<>();
        controller.createSubscription(Subscription.newBuilder()
                .setName("projects/p1/subscriptions/sub1")
                .setTopic("projects/p1/topics/topic1")
                .setAckDeadlineSeconds(10)
                .setFilter("attributes.event_type = \"match\"")
                .build(), responseObserver);

        assertNull(responseObserver.error.get());
        assertEquals("attributes.event_type = \"match\"", responseObserver.values.get(0).getFilter());
        assertEquals("attributes.event_type = \"match\"",
                service.getSubscription("projects/p1/subscriptions/sub1").getFilter());
    }

    @Test
    void createSubscriptionOverGrpcStoresTheDeadLetterPolicy() {
        service.createTopic("projects/p1/topics/topic1");
        service.createTopic("projects/p1/topics/dlq");

        RecordingObserver<Subscription> responseObserver = new RecordingObserver<>();
        controller.createSubscription(Subscription.newBuilder()
                .setName("projects/p1/subscriptions/sub1")
                .setTopic("projects/p1/topics/topic1")
                .setDeadLetterPolicy(DeadLetterPolicy.newBuilder().setDeadLetterTopic("projects/p1/topics/dlq"))
                .build(), responseObserver);

        assertNull(responseObserver.error.get());
        assertEquals("projects/p1/topics/dlq", responseObserver.values.get(0).getDeadLetterPolicy().getDeadLetterTopic());
        assertEquals(5, responseObserver.values.get(0).getDeadLetterPolicy().getMaxDeliveryAttempts());
        assertEquals("projects/p1/topics/dlq",
                service.getSubscription("projects/p1/subscriptions/sub1").getDeadLetterTopic());
    }

    @Test
    void createSubscriptionOverGrpcStoresOrderingExactlyOnceAndRetryPolicy() {
        service.createTopic("projects/p1/topics/topic1");

        RecordingObserver<Subscription> responseObserver = new RecordingObserver<>();
        controller.createSubscription(Subscription.newBuilder()
                .setName("projects/p1/subscriptions/sub1")
                .setTopic("projects/p1/topics/topic1")
                .setEnableMessageOrdering(true)
                .setEnableExactlyOnceDelivery(true)
                .setRetryPolicy(RetryPolicy.newBuilder()
                        // Qualified: com.google.protobuf.Duration clashes with the imported java.time.Duration.
                        .setMinimumBackoff(com.google.protobuf.Duration.newBuilder().setSeconds(1))
                        .setMaximumBackoff(com.google.protobuf.Duration.newBuilder().setSeconds(5).setNanos(500_000_000)))
                .build(), responseObserver);

        assertNull(responseObserver.error.get());
        Subscription created = responseObserver.values.get(0);
        assertTrue(created.getEnableMessageOrdering());
        assertTrue(created.getEnableExactlyOnceDelivery());
        assertEquals(1, created.getRetryPolicy().getMinimumBackoff().getSeconds());
        assertEquals(5, created.getRetryPolicy().getMaximumBackoff().getSeconds());
        assertEquals(500_000_000, created.getRetryPolicy().getMaximumBackoff().getNanos());

        RecordingObserver<Subscription> getObserver = new RecordingObserver<>();
        controller.getSubscription(GetSubscriptionRequest.newBuilder()
                .setSubscription("projects/p1/subscriptions/sub1").build(), getObserver);
        assertNull(getObserver.error.get());
        assertEquals(created, getObserver.values.get(0));
        assertEquals(Map.of("minimumBackoff", "1s", "maximumBackoff", "5.500s"),
                service.getSubscription("projects/p1/subscriptions/sub1").getRetryPolicy());
    }

    @Test
    void createSubscriptionOverGrpcPreservesStorageAndRetentionSettings() {
        service.createTopic("projects/p1/topics/topic1");

        RecordingObserver<Subscription> createObserver = new RecordingObserver<>();
        controller.createSubscription(Subscription.newBuilder()
                .setName("projects/p1/subscriptions/sub1")
                .setTopic("projects/p1/topics/topic1")
                .putLabels("team", "analytics")
                .setRetainAckedMessages(true)
                .setMessageRetentionDuration(com.google.protobuf.Duration.newBuilder().setSeconds(604800))
                .setBigqueryConfig(BigQueryConfig.newBuilder()
                        .setTable("p1.dataset.events")
                        .setUseTableSchema(true)
                        .setWriteMetadata(true)
                        .setDropUnknownFields(true)
                        .setServiceAccountEmail("writer@p1.iam.gserviceaccount.com"))
                .setExpirationPolicy(ExpirationPolicy.newBuilder()
                        .setTtl(com.google.protobuf.Duration.newBuilder().setSeconds(2678400)))
                .build(), createObserver);

        assertNull(createObserver.error.get());
        Subscription created = createObserver.values.get(0);
        assertEquals(Map.of("team", "analytics"), created.getLabelsMap());
        assertTrue(created.getRetainAckedMessages());
        assertEquals(604800, created.getMessageRetentionDuration().getSeconds());
        assertEquals("p1.dataset.events", created.getBigqueryConfig().getTable());
        assertTrue(created.getBigqueryConfig().getUseTableSchema());
        assertTrue(created.getBigqueryConfig().getWriteMetadata());
        assertTrue(created.getBigqueryConfig().getDropUnknownFields());
        assertEquals("writer@p1.iam.gserviceaccount.com",
                created.getBigqueryConfig().getServiceAccountEmail());
        assertEquals(BigQueryConfig.State.ACTIVE, created.getBigqueryConfig().getState());
        assertEquals(2678400, created.getExpirationPolicy().getTtl().getSeconds());
        assertEquals(Map.of(
                "table", "p1.dataset.events",
                "useTableSchema", true,
                "writeMetadata", true,
                "dropUnknownFields", true,
                "serviceAccountEmail", "writer@p1.iam.gserviceaccount.com"),
                service.getSubscription("projects/p1/subscriptions/sub1").getBigQueryConfig());

        RecordingObserver<Subscription> getObserver = new RecordingObserver<>();
        controller.getSubscription(GetSubscriptionRequest.newBuilder()
                .setSubscription("projects/p1/subscriptions/sub1").build(), getObserver);
        assertNull(getObserver.error.get());
        assertEquals(created, getObserver.values.get(0));
    }

    @Test
    void getSubscriptionOverGrpcReturnsAServiceAccountStoredOverRest() {
        service.createTopic("projects/p1/topics/topic1");
        service.createSubscription("projects/p1/subscriptions/sub1", "projects/p1/topics/topic1", 10,
                null, false, null, null, null,
                Map.of("table", "p1.dataset.events", "serviceAccountEmail", "writer@p1.iam.gserviceaccount.com"),
                null, null, null, 0, false, false);

        RecordingObserver<Subscription> responseObserver = new RecordingObserver<>();
        controller.getSubscription(GetSubscriptionRequest.newBuilder()
                .setSubscription("projects/p1/subscriptions/sub1").build(), responseObserver);

        assertNull(responseObserver.error.get());
        assertEquals("writer@p1.iam.gserviceaccount.com",
                responseObserver.values.get(0).getBigqueryConfig().getServiceAccountEmail());
    }

    @Test
    void getSubscriptionOverGrpcReturnsARetryPolicyStoredOverRest() {
        service.createTopic("projects/p1/topics/topic1");
        service.createSubscription("projects/p1/subscriptions/sub1", "projects/p1/topics/topic1", 10,
                null, false, null, null, null, null, null,
                Map.of("minimumBackoff", "2s", "maximumBackoff", "30s"), null, 0, false, false);

        RecordingObserver<Subscription> responseObserver = new RecordingObserver<>();
        controller.getSubscription(GetSubscriptionRequest.newBuilder()
                .setSubscription("projects/p1/subscriptions/sub1").build(), responseObserver);

        assertNull(responseObserver.error.get());
        RetryPolicy policy = responseObserver.values.get(0).getRetryPolicy();
        assertEquals(2, policy.getMinimumBackoff().getSeconds());
        assertEquals(30, policy.getMaximumBackoff().getSeconds());
    }

    @Test
    void createSubscriptionOverGrpcKeepsAnEmptyExpirationPolicy() {
        service.createTopic("projects/p1/topics/topic1");

        RecordingObserver<Subscription> responseObserver = new RecordingObserver<>();
        controller.createSubscription(Subscription.newBuilder()
                .setName("projects/p1/subscriptions/sub1")
                .setTopic("projects/p1/topics/topic1")
                .setExpirationPolicy(ExpirationPolicy.getDefaultInstance())
                .build(), responseObserver);

        assertNull(responseObserver.error.get());
        assertTrue(responseObserver.values.get(0).hasExpirationPolicy());
        assertFalse(responseObserver.values.get(0).getExpirationPolicy().hasTtl());
        assertEquals(Map.of(), service.getSubscription("projects/p1/subscriptions/sub1").getExpirationPolicy());
    }

    @Test
    void updateSubscriptionOverGrpcReplacesTheExpirationPolicy() {
        service.createTopic("projects/p1/topics/topic1");
        service.createSubscription("projects/p1/subscriptions/sub1", "projects/p1/topics/topic1", 10, null, false,
                null, null, null, null, Map.of("ttl", "86400s"), null, null, 0, false, false);

        RecordingObserver<Subscription> responseObserver = new RecordingObserver<>();
        controller.updateSubscription(UpdateSubscriptionRequest.newBuilder()
                .setSubscription(Subscription.newBuilder()
                        .setName("projects/p1/subscriptions/sub1")
                        .setExpirationPolicy(ExpirationPolicy.getDefaultInstance()))
                .setUpdateMask(FieldMask.newBuilder().addPaths("expiration_policy"))
                .build(), responseObserver);

        assertNull(responseObserver.error.get());
        assertTrue(responseObserver.values.get(0).hasExpirationPolicy());
        assertFalse(responseObserver.values.get(0).getExpirationPolicy().hasTtl());
        assertEquals(Map.of(), service.getSubscription("projects/p1/subscriptions/sub1").getExpirationPolicy());
    }

    @Test
    void updateSubscriptionOverGrpcReplacesTheRetryPolicy() {
        service.createTopic("projects/p1/topics/topic1");
        service.createSubscription("projects/p1/subscriptions/sub1", "projects/p1/topics/topic1", 10);

        RecordingObserver<Subscription> responseObserver = new RecordingObserver<>();
        controller.updateSubscription(UpdateSubscriptionRequest.newBuilder()
                .setSubscription(Subscription.newBuilder()
                        .setName("projects/p1/subscriptions/sub1")
                        .setRetryPolicy(RetryPolicy.newBuilder()
                                .setMinimumBackoff(com.google.protobuf.Duration.newBuilder().setSeconds(3))))
                .setUpdateMask(FieldMask.newBuilder().addPaths("retry_policy"))
                .build(), responseObserver);

        assertNull(responseObserver.error.get());
        assertEquals(3, responseObserver.values.get(0).getRetryPolicy().getMinimumBackoff().getSeconds());
        assertEquals(600, responseObserver.values.get(0).getRetryPolicy().getMaximumBackoff().getSeconds());
        assertEquals(Map.of("minimumBackoff", "3s", "maximumBackoff", "600s"),
                service.getSubscription("projects/p1/subscriptions/sub1").getRetryPolicy());
    }

    @Test
    void retryPolicyOutOfRangeIsRefusedOverGrpcBeforeTheSubscriptionIsLookedUp() {
        service.createTopic("projects/p1/topics/topic1");
        service.createSubscription("projects/p1/subscriptions/sub1", "projects/p1/topics/topic1", 10);
        RetryPolicy tooLong = RetryPolicy.newBuilder()
                .setMinimumBackoff(com.google.protobuf.Duration.newBuilder().setSeconds(601)).build();
        String outOfBounds = "The value for minimum_backoff is out of bounds. You passed 10m1s in the request,"
                + " but the value must be between 0 and 10m.";

        RecordingObserver<Subscription> existing = new RecordingObserver<>();
        controller.createSubscription(Subscription.newBuilder().setName("projects/p1/subscriptions/sub1")
                .setTopic("projects/p1/topics/topic1").setRetryPolicy(tooLong).build(), existing);
        assertEquals(Status.Code.INVALID_ARGUMENT, Status.fromThrowable(existing.error.get()).getCode());
        assertEquals(outOfBounds, Status.fromThrowable(existing.error.get()).getDescription());

        RecordingObserver<Subscription> missing = new RecordingObserver<>();
        controller.updateSubscription(UpdateSubscriptionRequest.newBuilder()
                .setSubscription(Subscription.newBuilder().setName("projects/p1/subscriptions/missing")
                        .setRetryPolicy(tooLong))
                .setUpdateMask(FieldMask.newBuilder().addPaths("retry_policy")).build(), missing);
        assertEquals(Status.Code.INVALID_ARGUMENT, Status.fromThrowable(missing.error.get()).getCode());

        RecordingObserver<Subscription> unmasked = new RecordingObserver<>();
        controller.updateSubscription(UpdateSubscriptionRequest.newBuilder()
                .setSubscription(Subscription.newBuilder().setName("projects/p1/subscriptions/sub1")
                        .putLabels("env", "ci")
                        .setRetryPolicy(RetryPolicy.newBuilder()
                                .setMinimumBackoff(com.google.protobuf.Duration.newBuilder().setSeconds(100))
                                .setMaximumBackoff(com.google.protobuf.Duration.newBuilder().setSeconds(50))))
                .setUpdateMask(FieldMask.newBuilder().addPaths("labels")).build(), unmasked);
        assertEquals(Status.Code.INVALID_ARGUMENT, Status.fromThrowable(unmasked.error.get()).getCode());
        assertEquals("The specified maximum_backoff 50s cannot be smaller than minimum_backoff 1m40s.",
                Status.fromThrowable(unmasked.error.get()).getDescription());
        assertNull(service.getSubscription("projects/p1/subscriptions/sub1").getLabels());
        assertNull(service.getSubscription("projects/p1/subscriptions/sub1").getRetryPolicy());
    }

    @Test
    void backoffThatIsNotAValidDurationIsRefusedOnAnUpdateThatOnlyNamesLabels() {
        service.createTopic("projects/p1/topics/topic1");
        service.createSubscription("projects/p1/subscriptions/sub1", "projects/p1/topics/topic1", 10);

        RecordingObserver<Subscription> update = new RecordingObserver<>();
        controller.updateSubscription(UpdateSubscriptionRequest.newBuilder()
                .setSubscription(Subscription.newBuilder().setName("projects/p1/subscriptions/sub1")
                        .putLabels("env", "ci")
                        .setRetryPolicy(RetryPolicy.newBuilder().setMinimumBackoff(
                                com.google.protobuf.Duration.newBuilder().setSeconds(1).setNanos(-5))))
                .setUpdateMask(FieldMask.newBuilder().addPaths("labels")).build(), update);

        assertEquals(Status.Code.INVALID_ARGUMENT, Status.fromThrowable(update.error.get()).getCode());
        assertEquals("You have passed an invalid argument to the service (argument=minimum_backoff).",
                Status.fromThrowable(update.error.get()).getDescription());
        assertNull(service.getSubscription("projects/p1/subscriptions/sub1").getLabels());
    }

    @Test
    void retryPolicyStoredByAnOlderBuildCanBeSentBackWithAnUpdateThatOnlyNamesLabels() {
        service.createTopic("projects/p1/topics/topic1");
        service.createSubscription("projects/p1/subscriptions/sub1", "projects/p1/topics/topic1", 10,
                null, false, null, null, null, null, null,
                Map.of("minimumBackoff", "10s", "maximumBackoff", "5s"), null, 0, false, false);

        RecordingObserver<Subscription> get = new RecordingObserver<>();
        controller.getSubscription(GetSubscriptionRequest.newBuilder()
                .setSubscription("projects/p1/subscriptions/sub1").build(), get);
        Subscription served = get.values.get(0);
        assertEquals(5, served.getRetryPolicy().getMinimumBackoff().getSeconds());
        assertEquals(5, served.getRetryPolicy().getMaximumBackoff().getSeconds());

        RecordingObserver<Subscription> update = new RecordingObserver<>();
        controller.updateSubscription(UpdateSubscriptionRequest.newBuilder()
                .setSubscription(served.toBuilder().putLabels("env", "ci"))
                .setUpdateMask(FieldMask.newBuilder().addPaths("labels")).build(), update);
        assertNull(update.error.get());
        assertEquals(Map.of("env", "ci"), update.values.get(0).getLabelsMap());
    }

    @Test
    void updateSubscriptionOverGrpcLowersTheDefaultMinimumToASmallMaximum() {
        service.createTopic("projects/p1/topics/topic1");
        service.createSubscription("projects/p1/subscriptions/sub1", "projects/p1/topics/topic1", 10);

        RecordingObserver<Subscription> responseObserver = new RecordingObserver<>();
        controller.updateSubscription(UpdateSubscriptionRequest.newBuilder()
                .setSubscription(Subscription.newBuilder()
                        .setName("projects/p1/subscriptions/sub1")
                        .setRetryPolicy(RetryPolicy.newBuilder()
                                .setMaximumBackoff(com.google.protobuf.Duration.newBuilder().setSeconds(5))))
                .setUpdateMask(FieldMask.newBuilder().addPaths("retry_policy"))
                .build(), responseObserver);

        assertNull(responseObserver.error.get());
        assertEquals(5, responseObserver.values.get(0).getRetryPolicy().getMinimumBackoff().getSeconds());
        assertEquals(5, responseObserver.values.get(0).getRetryPolicy().getMaximumBackoff().getSeconds());
    }

    @Test
    void createSubscriptionRefusesAMessageRetentionOutsideTheRangeBeforeItLooksForTheSubscription() {
        service.createTopic("projects/p1/topics/topic1");
        Subscription named = Subscription.newBuilder().setName("projects/p1/subscriptions/sub1")
                .setTopic("projects/p1/topics/topic1").build();

        RecordingObserver<Subscription> create = new RecordingObserver<>();
        controller.createSubscription(named.toBuilder()
                .setMessageRetentionDuration(com.google.protobuf.Duration.newBuilder().setSeconds(1)).build(), create);
        assertEquals(Status.Code.INVALID_ARGUMENT, Status.fromThrowable(create.error.get()).getCode());
        assertEquals("The value for message retention duration is out of bounds. You passed 1s in the request,"
                + " but the value must be between 10m and 744h.",
                Status.fromThrowable(create.error.get()).getDescription());
        assertThrows(GcpException.class, () -> service.getSubscription("projects/p1/subscriptions/sub1"));

        RecordingObserver<Subscription> zero = new RecordingObserver<>();
        controller.createSubscription(named.toBuilder()
                .setMessageRetentionDuration(com.google.protobuf.Duration.getDefaultInstance()).build(), zero);
        assertEquals(Status.Code.INVALID_ARGUMENT, Status.fromThrowable(zero.error.get()).getCode());

        RecordingObserver<Subscription> malformed = new RecordingObserver<>();
        controller.createSubscription(named.toBuilder().setMessageRetentionDuration(
                com.google.protobuf.Duration.newBuilder().setSeconds(700).setNanos(-5)).build(), malformed);
        assertEquals(Status.Code.INVALID_ARGUMENT, Status.fromThrowable(malformed.error.get()).getCode());
        assertEquals("You have passed an invalid argument to the service (argument=message_retention).",
                Status.fromThrowable(malformed.error.get()).getDescription());

        service.createSubscription("projects/p1/subscriptions/sub1", "projects/p1/topics/topic1", 10);
        RecordingObserver<Subscription> existing = new RecordingObserver<>();
        controller.createSubscription(named.toBuilder().setMessageRetentionDuration(
                com.google.protobuf.Duration.newBuilder().setSeconds(744 * 3600 + 1)).build(), existing);
        assertEquals(Status.Code.INVALID_ARGUMENT, Status.fromThrowable(existing.error.get()).getCode());

        RecordingObserver<Subscription> bounds = new RecordingObserver<>();
        controller.createSubscription(named.toBuilder().setName("projects/p1/subscriptions/shortest")
                .setMessageRetentionDuration(com.google.protobuf.Duration.newBuilder().setSeconds(600)).build(), bounds);
        controller.createSubscription(named.toBuilder().setName("projects/p1/subscriptions/longest")
                .setMessageRetentionDuration(com.google.protobuf.Duration.newBuilder().setSeconds(744 * 3600)).build(),
                bounds);
        assertNull(bounds.error.get());
        assertEquals(2, bounds.values.size());
    }

    @Test
    void updateSubscriptionChecksTheMessageRetentionRangeOnlyWhenTheMaskNamesIt() {
        service.createTopic("projects/p1/topics/topic1");
        service.createSubscription("projects/p1/subscriptions/sub1", "projects/p1/topics/topic1", 10);
        Subscription fiveMinutes = Subscription.newBuilder().setName("projects/p1/subscriptions/sub1")
                .putLabels("env", "ci")
                .setMessageRetentionDuration(com.google.protobuf.Duration.newBuilder().setSeconds(300)).build();

        RecordingObserver<Subscription> update = new RecordingObserver<>();
        controller.updateSubscription(UpdateSubscriptionRequest.newBuilder().setSubscription(fiveMinutes)
                .setUpdateMask(FieldMask.newBuilder().addPaths("labels").addPaths("message_retention_duration"))
                .build(), update);
        assertEquals(Status.Code.INVALID_ARGUMENT, Status.fromThrowable(update.error.get()).getCode());
        assertEquals("The value for message retention duration is out of bounds. You passed 5m in the request,"
                + " but the value must be between 10m and 744h.",
                Status.fromThrowable(update.error.get()).getDescription());
        assertNull(service.getSubscription("projects/p1/subscriptions/sub1").getLabels());
        assertEquals("604800s",
                service.getSubscription("projects/p1/subscriptions/sub1").getMessageRetentionDuration());

        RecordingObserver<Subscription> relabelled = new RecordingObserver<>();
        controller.updateSubscription(UpdateSubscriptionRequest.newBuilder().setSubscription(fiveMinutes)
                .setUpdateMask(FieldMask.newBuilder().addPaths("labels")).build(), relabelled);
        assertNull(relabelled.error.get());
        assertEquals(Map.of("env", "ci"), relabelled.values.get(0).getLabelsMap());
        assertEquals("604800s",
                service.getSubscription("projects/p1/subscriptions/sub1").getMessageRetentionDuration());

        RecordingObserver<Subscription> missing = new RecordingObserver<>();
        controller.updateSubscription(UpdateSubscriptionRequest.newBuilder()
                .setSubscription(fiveMinutes.toBuilder().setName("projects/p1/subscriptions/missing"))
                .setUpdateMask(FieldMask.newBuilder().addPaths("message_retention_duration")).build(), missing);
        assertEquals(Status.Code.NOT_FOUND, Status.fromThrowable(missing.error.get()).getCode());

        Subscription malformed = fiveMinutes.toBuilder().setMessageRetentionDuration(
                com.google.protobuf.Duration.newBuilder().setSeconds(700).setNanos(-5)).build();
        RecordingObserver<Subscription> refused = new RecordingObserver<>();
        controller.updateSubscription(UpdateSubscriptionRequest.newBuilder().setSubscription(malformed)
                .setUpdateMask(FieldMask.newBuilder().addPaths("message_retention_duration")).build(), refused);
        assertEquals("You have passed an invalid argument to the service (argument=message_retention).",
                Status.fromThrowable(refused.error.get()).getDescription());
        RecordingObserver<Subscription> ignored = new RecordingObserver<>();
        controller.updateSubscription(UpdateSubscriptionRequest.newBuilder().setSubscription(malformed)
                .setUpdateMask(FieldMask.newBuilder().addPaths("labels")).build(), ignored);
        assertNull(ignored.error.get());
    }

    @Test
    void subscriptionWithoutAMessageRetentionGetsSevenDaysOrItsShorterTtl() {
        service.createTopic("projects/p1/topics/topic1");
        Subscription named = Subscription.newBuilder().setTopic("projects/p1/topics/topic1").build();

        RecordingObserver<Subscription> created = new RecordingObserver<>();
        controller.createSubscription(named.toBuilder().setName("projects/p1/subscriptions/bare").build(), created);
        controller.createSubscription(named.toBuilder().setName("projects/p1/subscriptions/three-days")
                .setExpirationPolicy(ExpirationPolicy.newBuilder().setTtl(Durations.fromDays(3))).build(), created);
        controller.createSubscription(named.toBuilder().setName("projects/p1/subscriptions/never")
                .setExpirationPolicy(ExpirationPolicy.getDefaultInstance()).build(), created);
        assertNull(created.error.get());
        assertEquals(Durations.fromDays(7), created.values.get(0).getMessageRetentionDuration());
        assertEquals(Durations.fromDays(3), created.values.get(1).getMessageRetentionDuration());
        assertEquals(Durations.fromDays(7), created.values.get(2).getMessageRetentionDuration());

        RecordingObserver<Subscription> longerTtl = new RecordingObserver<>();
        controller.updateSubscription(UpdateSubscriptionRequest.newBuilder()
                .setSubscription(Subscription.newBuilder().setName("projects/p1/subscriptions/three-days"))
                .setUpdateMask(FieldMask.newBuilder().addPaths("expiration_policy")).build(), longerTtl);
        assertEquals(Durations.fromDays(31), longerTtl.values.get(0).getExpirationPolicy().getTtl());
        assertEquals(Durations.fromDays(3), longerTtl.values.get(0).getMessageRetentionDuration());
    }

    private static final String EXPIRING_SUB = "projects/p1/subscriptions/expiring";
    private static final String UNKNOWN_PATH = "Invalid update_mask provided in the UpdateSubscriptionRequest: '%s' is"
            + " not a known Subscription field. Note that field paths must be of the form 'push_config' rather than"
            + " 'pushConfig'.";
    private static final String TTL_TOO_SMALL = "The value for expiration duration is too small. You passed %s in"
            + " the request, but the minimum value is 24h.";
    private static final String RETENTION_ABOVE_TTL = "The subscription's message retention duration (%d seconds)"
            + " cannot be greater than the TTL in the subscription's expiration policy (%d seconds), since messages"
            + " cannot be retained past subscription expiration.";

    private static ExpirationPolicy.Builder ttlSeconds(long seconds) {
        return ExpirationPolicy.newBuilder().setTtl(Durations.fromSeconds(seconds));
    }

    private static ExpirationPolicy.Builder ttlDays(long days) {
        return ttlSeconds(days * 86400);
    }

    private static ExpirationPolicy.Builder ttlThatIsNotADuration() {
        return ExpirationPolicy.newBuilder().setTtl(Durations.fromSeconds(90000).toBuilder().setNanos(-5));
    }

    private RecordingObserver<Subscription> createExpiring(Subscription.Builder subscription) {
        RecordingObserver<Subscription> created = new RecordingObserver<>();
        if (subscription.getName().isEmpty()) {
            subscription.setName(EXPIRING_SUB);
        }
        if (subscription.getTopic().isEmpty()) {
            subscription.setTopic("projects/p1/topics/topic1");
        }
        controller.createSubscription(subscription.build(), created);
        return created;
    }

    private RecordingObserver<Subscription> updateExpiring(Subscription.Builder subscription, String... paths) {
        RecordingObserver<Subscription> updated = new RecordingObserver<>();
        controller.updateSubscription(UpdateSubscriptionRequest.newBuilder()
                .setSubscription(subscription.getName().isEmpty() ? subscription.setName(EXPIRING_SUB) : subscription)
                .setUpdateMask(FieldMask.newBuilder().addAllPaths(List.of(paths))).build(), updated);
        return updated;
    }

    private static void assertRefused(RecordingObserver<?> observer, String description) {
        Status status = Status.fromThrowable(observer.error.get());
        assertEquals(Status.Code.INVALID_ARGUMENT, status.getCode());
        assertEquals(description, status.getDescription());
    }

    @Test
    void subscriptionWithoutAnExpirationPolicyIsServedWithThirtyOneDays() {
        service.createTopic("projects/p1/topics/topic1");
        Subscription created = createExpiring(Subscription.newBuilder()).values.get(0);
        assertEquals(ttlDays(31).build(), created.getExpirationPolicy());
        RecordingObserver<Subscription> read = new RecordingObserver<>();
        controller.getSubscription(GetSubscriptionRequest.newBuilder().setSubscription(EXPIRING_SUB).build(), read);
        assertEquals(ttlDays(31).build(), read.values.get(0).getExpirationPolicy());

        Subscription tenDays = updateExpiring(Subscription.newBuilder()
                .setExpirationPolicy(ttlDays(10)), "expiration_policy.ttl").values.get(0);
        assertEquals(ttlDays(10).build(), tenDays.getExpirationPolicy());
        // The TTL alone is unset, so the subscription never expires.
        Subscription never = updateExpiring(Subscription.newBuilder(), "expiration_policy.ttl").values.get(0);
        assertTrue(never.hasExpirationPolicy());
        assertFalse(never.getExpirationPolicy().hasTtl());
        Subscription back = updateExpiring(Subscription.newBuilder(), "expiration_policy").values.get(0);
        assertEquals(ttlDays(31).build(), back.getExpirationPolicy());
        updateExpiring(Subscription.newBuilder().setExpirationPolicy(ttlDays(10)), "expiration_policy");
        // The whole policy wins over the TTL alone, in either order.
        Subscription both = updateExpiring(Subscription.newBuilder(),
                "expiration_policy.ttl", "expiration_policy").values.get(0);
        assertEquals(ttlDays(31).build(), both.getExpirationPolicy());
        updateExpiring(Subscription.newBuilder().setExpirationPolicy(ttlDays(10)), "expiration_policy");
        Subscription bothReversed = updateExpiring(Subscription.newBuilder(),
                "expiration_policy", "expiration_policy.ttl").values.get(0);
        assertEquals(ttlDays(31).build(), bothReversed.getExpirationPolicy());
        Subscription eightDays = updateExpiring(Subscription.newBuilder()
                .setExpirationPolicy(ttlDays(8)), "expiration_policy.ttl.seconds").values.get(0);
        assertEquals(ttlDays(8).build(), eightDays.getExpirationPolicy());
        updateExpiring(Subscription.newBuilder(), "expiration_policy");

        for (String unknown : List.of("expiration_policy.bogus", "expiration_policy.ttl.bogus",
                "expiration_policy.ttl.seconds.bogus", "expiration_policy.ttl.")) {
            for (ExpirationPolicy policy : List.of(ttlDays(10).build(), ttlSeconds(3600).build())) {
                assertRefused(updateExpiring(Subscription.newBuilder().setExpirationPolicy(policy)
                        .putLabels("a", "b"), "labels", "expiration_policy", unknown), UNKNOWN_PATH.formatted(unknown));
            }
            assertRefused(updateExpiring(Subscription.newBuilder(), unknown), UNKNOWN_PATH.formatted(unknown));
        }
        StoredSubscription stored = service.getSubscription(EXPIRING_SUB);
        assertNull(stored.getExpirationPolicy());
        assertNull(stored.getLabels());
    }

    @Test
    void updateOfTheSecondsOrTheNanosOfTheTtlKeepsTheOtherPart() {
        service.createTopic("projects/p1/topics/topic1");
        createExpiring(Subscription.newBuilder().setMessageRetentionDuration(Durations.fromDays(1)));
        String seconds = "expiration_policy.ttl.seconds";
        String nanos = "expiration_policy.ttl.nanos";
        Subscription.Builder sixDays = Subscription.newBuilder().setExpirationPolicy(ttl(6 * 86400, 250_000_000));

        assertEquals(ttl(31 * 86400, 250_000_000).build(), policyAfter(sixDays, nanos));
        assertEquals(ttl(6 * 86400, 250_000_000).build(), policyAfter(sixDays, seconds));

        ExpirationPolicy base = ttl(3 * 86400, 500_000_000).build();
        assertEquals(base, policyAfter(Subscription.newBuilder().setExpirationPolicy(base), "expiration_policy"));
        // The check is on the TTL that the update would leave.
        assertRefused(updateExpiring(Subscription.newBuilder().setExpirationPolicy(ttlSeconds(3600)), seconds),
                TTL_TOO_SMALL.formatted("1h0.5s"));
        assertRefused(updateExpiring(Subscription.newBuilder(), seconds), TTL_TOO_SMALL.formatted("500ms"));
        assertRefused(updateExpiring(Subscription.newBuilder().setExpirationPolicy(ttl(6 * 86400, -5)), nanos),
                "You have passed an invalid argument to the service (argument=expiration_duration).");
        assertRefused(updateExpiring(Subscription.newBuilder().setExpirationPolicy(ttlDays(4))
                .setMessageRetentionDuration(Durations.fromDays(5)), seconds, "message_retention_duration"),
                RETENTION_ABOVE_TTL.formatted(432000, 345600));
        assertEquals(Map.of("ttl", "259200.500s"), service.getSubscription(EXPIRING_SUB).getExpirationPolicy());

        assertEquals(ttl(6 * 86400, 500_000_000).build(), policyAfter(
                Subscription.newBuilder().setExpirationPolicy(ttl(6 * 86400, -5)), seconds));
        assertEquals(ttlDays(6).build(), policyAfter(Subscription.newBuilder(), nanos));
        assertEquals(ttl(6 * 86400, 250_000_000).build(), policyAfter(sixDays, seconds, nanos));
        // The whole TTL wins over a part of it.
        assertEquals(ExpirationPolicy.getDefaultInstance(),
                policyAfter(Subscription.newBuilder(), seconds, "expiration_policy.ttl"));

        assertRefused(updateExpiring(sixDays.clone(), nanos), TTL_TOO_SMALL.formatted("250ms"));
        assertEquals(ttlDays(6).build(), policyAfter(sixDays, seconds));
    }

    private ExpirationPolicy policyAfter(Subscription.Builder update, String... paths) {
        return updateExpiring(update.clone(), paths).values.get(0).getExpirationPolicy();
    }

    private static ExpirationPolicy.Builder ttl(long seconds, int nanos) {
        return ExpirationPolicy.newBuilder().setTtl(Durations.fromSeconds(seconds).toBuilder().setNanos(nanos));
    }

    @Test
    void expirationTtlUnderADayIsRefusedBeforeTheOtherChecksOfACreate() {
        service.createTopic("projects/p1/topics/topic1");
        service.createSubscription("projects/p1/subscriptions/taken", "projects/p1/topics/topic1", 10);
        Subscription.Builder hour = Subscription.newBuilder().setExpirationPolicy(ttlSeconds(3600));
        String refused = TTL_TOO_SMALL.formatted("1h");

        assertRefused(createExpiring(hour.clone()), refused);
        assertRefused(createExpiring(hour.clone().setName("projects/p1/subscriptions/taken")), refused);
        assertRefused(createExpiring(hour.clone().setTopic("projects/p1/topics/missing")), refused);
        assertRefused(createExpiring(hour.clone().setMessageRetentionDuration(Durations.fromSeconds(1))), refused);
        assertRefused(createExpiring(hour.clone().setMessageRetentionDuration(Durations.fromDays(2))), refused);
        assertRefused(createExpiring(hour.clone().setRetryPolicy(
                RetryPolicy.newBuilder().setMinimumBackoff(Durations.fromMinutes(11)))), refused);
        assertRefused(createExpiring(hour.clone().setFilter("((")), refused);

        assertRefused(createExpiring(Subscription.newBuilder().setExpirationPolicy(ttlSeconds(86399))),
                TTL_TOO_SMALL.formatted("23h59m59s"));
        assertRefused(createExpiring(Subscription.newBuilder().setExpirationPolicy(ttlSeconds(0))),
                TTL_TOO_SMALL.formatted("0"));
        assertRefused(createExpiring(Subscription.newBuilder().setExpirationPolicy(ttlSeconds(-5))),
                TTL_TOO_SMALL.formatted("-5s"));
        Subscription.Builder notADuration = Subscription.newBuilder().setExpirationPolicy(ttlThatIsNotADuration());
        assertRefused(createExpiring(notADuration.clone().setMessageRetentionDuration(Durations.fromSeconds(1))),
                "You have passed an invalid argument to the service (argument=expiration_duration).");
        assertThrows(GcpException.class, () -> service.getSubscription(EXPIRING_SUB));

        Subscription day = createExpiring(Subscription.newBuilder()
                .setExpirationPolicy(ttlDays(1))).values.get(0);
        assertEquals(Durations.fromHours(24), day.getExpirationPolicy().getTtl());
        assertEquals(Durations.fromHours(24), day.getMessageRetentionDuration());
    }

    @Test
    void messageRetentionAboveTheExpirationTtlIsRefusedOnCreate() {
        service.createTopic("projects/p1/topics/topic1");
        service.createSubscription("projects/p1/subscriptions/taken", "projects/p1/topics/topic1", 10);
        Subscription.Builder twoDaysUnderOne = Subscription.newBuilder()
                .setExpirationPolicy(ttlDays(1)).setMessageRetentionDuration(Durations.fromDays(2));
        String refused = RETENTION_ABOVE_TTL.formatted(172800, 86400);

        assertRefused(createExpiring(twoDaysUnderOne.clone()), refused);
        assertRefused(createExpiring(twoDaysUnderOne.clone().setName("projects/p1/subscriptions/taken")), refused);
        assertRefused(createExpiring(twoDaysUnderOne.clone().setTopic("projects/p1/topics/missing")), refused);
        assertRefused(createExpiring(twoDaysUnderOne.clone().setFilter("((")), refused);
        assertRefused(createExpiring(twoDaysUnderOne.clone().setRetryPolicy(
                RetryPolicy.newBuilder().setMinimumBackoff(Durations.fromMinutes(11)))), refused);
        // The range of the retention comes first.
        assertRefused(createExpiring(twoDaysUnderOne.clone().setMessageRetentionDuration(Durations.fromHours(800))),
                "The value for message retention duration is out of bounds. You passed 800h in the request, "
                        + "but the value must be between 10m and 744h.");
        // Parts of a second count, and the text drops them.
        assertRefused(createExpiring(Subscription.newBuilder()
                .setExpirationPolicy(ExpirationPolicy.newBuilder().setTtl(Durations.fromMillis(86_400_500)))
                .setMessageRetentionDuration(Durations.fromMillis(86_400_600))),
                RETENTION_ABOVE_TTL.formatted(86400, 86400));
        assertThrows(GcpException.class, () -> service.getSubscription(EXPIRING_SUB));

        Subscription never = createExpiring(Subscription.newBuilder()
                .setExpirationPolicy(ExpirationPolicy.getDefaultInstance())
                .setMessageRetentionDuration(Durations.fromDays(31))).values.get(0);
        assertEquals(Durations.fromDays(31), never.getMessageRetentionDuration());
        Subscription defaulted = createExpiring(Subscription.newBuilder().setName(EXPIRING_SUB + "-default")
                .setMessageRetentionDuration(Durations.fromDays(31))).values.get(0);
        assertEquals(Durations.fromDays(31), defaulted.getMessageRetentionDuration());
    }

    @Test
    void updateChecksTheExpirationTtlAndTheRetentionAgainstItOnlyWhenTheMaskNamesThem() {
        service.createTopic("projects/p1/topics/topic1");
        createExpiring(Subscription.newBuilder().setExpirationPolicy(ttlDays(3))
                .setMessageRetentionDuration(Durations.fromDays(1)));
        Subscription.Builder hour = Subscription.newBuilder().setExpirationPolicy(ttlSeconds(3600));

        RecordingObserver<Subscription> missing = updateExpiring(
                hour.clone().setName("projects/p1/subscriptions/missing"), "expiration_policy");
        assertEquals(Status.Code.NOT_FOUND, Status.fromThrowable(missing.error.get()).getCode());
        assertRefused(updateExpiring(hour.clone(), "expiration_policy"), TTL_TOO_SMALL.formatted("1h"));
        assertRefused(updateExpiring(hour.clone(), "expiration_policy.ttl"), TTL_TOO_SMALL.formatted("1h"));
        // The TTL comes before the range of the retention, and the retry policy before both.
        assertRefused(updateExpiring(hour.clone().setMessageRetentionDuration(Durations.fromSeconds(1)),
                "expiration_policy", "message_retention_duration"), TTL_TOO_SMALL.formatted("1h"));
        assertRefused(updateExpiring(hour.clone().setRetryPolicy(RetryPolicy.newBuilder()
                .setMinimumBackoff(Durations.fromMinutes(11))), "expiration_policy", "retry_policy"),
                "The value for minimum_backoff is out of bounds. You passed 11m in the request, "
                        + "but the value must be between 0 and 10m.");
        assertRefused(updateExpiring(Subscription.newBuilder().setExpirationPolicy(ttlThatIsNotADuration()),
                "expiration_policy"),
                "You have passed an invalid argument to the service (argument=expiration_duration).");

        assertRefused(updateExpiring(Subscription.newBuilder().setMessageRetentionDuration(Durations.fromDays(5)),
                "message_retention_duration"), RETENTION_ABOVE_TTL.formatted(432000, 259200));
        assertRefused(updateExpiring(Subscription.newBuilder().setMessageRetentionDuration(Durations.fromHours(800)),
                "message_retention_duration"),
                "The value for message retention duration is out of bounds. You passed 800h in the request, "
                        + "but the value must be between 10m and 744h.");
        Subscription.Builder retentionThatIsNotADuration = Subscription.newBuilder().setExpirationPolicy(ttlDays(3))
                .setMessageRetentionDuration(Durations.fromSeconds(700).toBuilder().setNanos(-5));
        Subscription policyOnly = updateExpiring(retentionThatIsNotADuration.clone(), "expiration_policy")
                .values.get(0);
        assertEquals(Durations.fromDays(1), policyOnly.getMessageRetentionDuration());
        assertRefused(updateExpiring(retentionThatIsNotADuration.clone(), "message_retention_duration"),
                "You have passed an invalid argument to the service (argument=message_retention).");
        Subscription labelsOnly = updateExpiring(hour.clone().setMessageRetentionDuration(Durations.fromDays(5))
                .putLabels("a", "b"), "labels").values.get(0);
        assertEquals(Durations.fromDays(3), labelsOnly.getExpirationPolicy().getTtl());
        assertEquals(Durations.fromDays(1), labelsOnly.getMessageRetentionDuration());

        Subscription both = updateExpiring(Subscription.newBuilder().setExpirationPolicy(ttlDays(5))
                .setMessageRetentionDuration(Durations.fromDays(4)),
                "expiration_policy", "message_retention_duration").values.get(0);
        assertEquals(Durations.fromDays(4), both.getMessageRetentionDuration());
        assertRefused(updateExpiring(Subscription.newBuilder().setExpirationPolicy(ttlDays(2)),
                "expiration_policy"), RETENTION_ABOVE_TTL.formatted(345600, 172800));
        StoredSubscription stored = service.getSubscription(EXPIRING_SUB);
        assertEquals(Map.of("ttl", "432000s"), stored.getExpirationPolicy());
        assertEquals("345600s", stored.getMessageRetentionDuration());

        // An unset retention follows the TTL of the same request, and no TTL means no limit.
        Subscription shorter = updateExpiring(Subscription.newBuilder().setExpirationPolicy(ttlDays(2)),
                "expiration_policy", "message_retention_duration").values.get(0);
        assertEquals(Durations.fromDays(2), shorter.getMessageRetentionDuration());
        Subscription never = updateExpiring(Subscription.newBuilder()
                .setExpirationPolicy(ExpirationPolicy.getDefaultInstance())
                .setMessageRetentionDuration(Durations.fromDays(31)),
                "expiration_policy", "message_retention_duration").values.get(0);
        assertFalse(never.getExpirationPolicy().hasTtl());
        assertEquals(Durations.fromDays(31), never.getMessageRetentionDuration());
        Subscription back = updateExpiring(Subscription.newBuilder(), "expiration_policy").values.get(0);
        assertEquals(Durations.fromDays(31), back.getExpirationPolicy().getTtl());
    }

    @Test
    void subscriptionStoredWithATtlUnderADayIsServedAndTakesOtherUpdates() {
        service.createTopic("projects/p1/topics/topic1");
        createExpiring(Subscription.newBuilder());
        // An earlier release took any TTL.
        service.getSubscription(EXPIRING_SUB).setExpirationPolicy(Map.of("ttl", "3600s"));

        Subscription labelled = updateExpiring(Subscription.newBuilder().putLabels("a", "b"), "labels").values.get(0);
        assertEquals(Durations.fromHours(1), labelled.getExpirationPolicy().getTtl());
        assertEquals(Durations.fromDays(7), labelled.getMessageRetentionDuration());
        assertRefused(updateExpiring(Subscription.newBuilder().setMessageRetentionDuration(Durations.fromDays(2)),
                "message_retention_duration"), RETENTION_ABOVE_TTL.formatted(172800, 3600));
        Subscription day = updateExpiring(Subscription.newBuilder().setExpirationPolicy(ttlDays(8)),
                "expiration_policy").values.get(0);
        assertEquals(Durations.fromDays(8), day.getExpirationPolicy().getTtl());
    }

    @Test
    void updateSubscriptionThatNamesTheMessageRetentionWithoutAValueRestoresTheDefault() {
        service.createTopic("projects/p1/topics/topic1");
        RecordingObserver<Subscription> created = new RecordingObserver<>();
        controller.createSubscription(Subscription.newBuilder()
                .setName("projects/p1/subscriptions/sub1").setTopic("projects/p1/topics/topic1")
                .setExpirationPolicy(ExpirationPolicy.newBuilder().setTtl(Durations.fromDays(3)))
                .setMessageRetentionDuration(Durations.fromDays(1)).build(), created);
        assertEquals(Durations.fromDays(1), created.values.get(0).getMessageRetentionDuration());
        Subscription.Builder unset = Subscription.newBuilder().setName("projects/p1/subscriptions/sub1");

        RecordingObserver<Subscription> underTheTtl = new RecordingObserver<>();
        controller.updateSubscription(UpdateSubscriptionRequest.newBuilder().setSubscription(unset)
                .setUpdateMask(FieldMask.newBuilder().addPaths("message_retention_duration")).build(), underTheTtl);
        assertEquals(Durations.fromDays(3), underTheTtl.values.get(0).getMessageRetentionDuration());

        RecordingObserver<Subscription> shorterTtl = new RecordingObserver<>();
        controller.updateSubscription(UpdateSubscriptionRequest.newBuilder()
                .setSubscription(unset.clone()
                        .setExpirationPolicy(ExpirationPolicy.newBuilder().setTtl(Durations.fromDays(2))))
                .setUpdateMask(FieldMask.newBuilder()
                        .addPaths("message_retention_duration").addPaths("expiration_policy")).build(), shorterTtl);
        assertEquals(Durations.fromDays(2), shorterTtl.values.get(0).getMessageRetentionDuration());

        RecordingObserver<Subscription> bothUnset = new RecordingObserver<>();
        controller.updateSubscription(UpdateSubscriptionRequest.newBuilder().setSubscription(unset)
                .setUpdateMask(FieldMask.newBuilder()
                        .addPaths("message_retention_duration").addPaths("expiration_policy")).build(), bothUnset);
        assertEquals(Durations.fromDays(7), bothUnset.values.get(0).getMessageRetentionDuration());
        assertEquals("604800s",
                service.getSubscription("projects/p1/subscriptions/sub1").getMessageRetentionDuration());
    }

    @Test
    void subscriptionStoredWithoutAMessageRetentionKeepsItsDefaultWhenTheTtlChanges() {
        service.createTopic("projects/p1/topics/topic1");
        for (String name : List.of("projects/p1/subscriptions/grpc", "projects/p1/subscriptions/rest")) {
            controller.createSubscription(Subscription.newBuilder().setName(name).setTopic("projects/p1/topics/topic1")
                    .setExpirationPolicy(ExpirationPolicy.newBuilder().setTtl(Durations.fromDays(3))).build(),
                    new RecordingObserver<>());
            // A release before the default was stored left the field empty.
            service.getSubscription(name).setMessageRetentionDuration(null);
        }

        RecordingObserver<Subscription> refused = new RecordingObserver<>();
        controller.updateSubscription(UpdateSubscriptionRequest.newBuilder()
                .setSubscription(Subscription.newBuilder().setName("projects/p1/subscriptions/grpc")
                        .setExpirationPolicy(ExpirationPolicy.newBuilder().setTtl(Durations.fromDays(31))))
                .setUpdateMask(FieldMask.newBuilder()
                        .addPaths("expiration_policy").addPaths("push_config.bogus")).build(), refused);
        assertEquals(Status.Code.INVALID_ARGUMENT, Status.fromThrowable(refused.error.get()).getCode());
        controller.updateSubscription(UpdateSubscriptionRequest.newBuilder()
                .setSubscription(Subscription.newBuilder().setName("projects/p1/subscriptions/grpc")
                        .putLabels("team", "data"))
                .setUpdateMask(FieldMask.newBuilder().addPaths("labels")).build(), new RecordingObserver<>());
        assertNull(service.getSubscription("projects/p1/subscriptions/grpc").getMessageRetentionDuration());

        RecordingObserver<Subscription> updated = new RecordingObserver<>();
        controller.updateSubscription(UpdateSubscriptionRequest.newBuilder()
                .setSubscription(Subscription.newBuilder().setName("projects/p1/subscriptions/grpc")
                        .setExpirationPolicy(ExpirationPolicy.newBuilder().setTtl(Durations.fromDays(31))))
                .setUpdateMask(FieldMask.newBuilder().addPaths("expiration_policy")).build(), updated);
        assertEquals(Durations.fromDays(3), updated.values.get(0).getMessageRetentionDuration());

        service.updateSubscription("projects/p1/subscriptions/rest", 0, null, null, null, null, null, null,
                Map.of("ttl", "2678400s"), null, null, null, null, List.of("expirationPolicy"));
        assertEquals("259200s",
                service.getSubscription("projects/p1/subscriptions/rest").getMessageRetentionDuration());
    }

    @Test
    void subscriptionStoredWithoutAMessageRetentionIsServedWithTheDefault() {
        service.createTopic("projects/p1/topics/topic1");
        service.createSubscription("projects/p1/subscriptions/sub1", "projects/p1/topics/topic1", 10);
        // A release before the default was stored left the field empty.
        service.getSubscription("projects/p1/subscriptions/sub1").setMessageRetentionDuration(null);

        RecordingObserver<Subscription> read = new RecordingObserver<>();
        controller.getSubscription(GetSubscriptionRequest.newBuilder()
                .setSubscription("projects/p1/subscriptions/sub1").build(), read);
        assertEquals(Durations.fromDays(7), read.values.get(0).getMessageRetentionDuration());
    }

    @Test
    void pullRefusesACountThatIsNotPositiveBeforeItLooksForTheSubscription() {
        service.createTopic("projects/p1/topics/topic1");
        service.createSubscription("projects/p1/subscriptions/sub1", "projects/p1/topics/topic1", 10);
        service.publish("projects/p1/topics/topic1",
                List.of(PubsubMessage.newBuilder().putAttributes("k", "v").build()));

        for (String subscription : List.of("projects/p1/subscriptions/sub1", "projects/p1/subscriptions/missing")) {
            for (int count : List.of(0, -1)) {
                RecordingObserver<PullResponse> refused = new RecordingObserver<>();
                controller.pull(PullRequest.newBuilder()
                        .setSubscription(subscription).setMaxMessages(count).build(), refused);
                Status status = Status.fromThrowable(refused.error.get());
                assertEquals(Status.Code.INVALID_ARGUMENT, status.getCode());
                assertEquals("You have passed an invalid argument to the service (argument=max_messages).",
                        status.getDescription());
            }
        }
        RecordingObserver<PullResponse> missing = new RecordingObserver<>();
        controller.pull(PullRequest.newBuilder()
                .setSubscription("projects/p1/subscriptions/missing").setMaxMessages(1).build(), missing);
        assertEquals(Status.Code.NOT_FOUND, Status.fromThrowable(missing.error.get()).getCode());

        // A refused pull leased nothing, and a count above what is there is no error.
        RecordingObserver<PullResponse> pulled = new RecordingObserver<>();
        controller.pull(PullRequest.newBuilder()
                .setSubscription("projects/p1/subscriptions/sub1").setMaxMessages(Integer.MAX_VALUE).build(), pulled);
        assertNull(pulled.error.get());
        assertEquals(1, pulled.values.get(0).getReceivedMessagesCount());
    }

    @Test
    void updateSubscriptionKeepsTheFractionOfAMessageRetention() {
        service.createTopic("projects/p1/topics/topic1");
        service.createSubscription("projects/p1/subscriptions/sub1", "projects/p1/topics/topic1", 10);
        com.google.protobuf.Duration retention =
                com.google.protobuf.Duration.newBuilder().setSeconds(700).setNanos(250_000_000).build();

        RecordingObserver<Subscription> update = new RecordingObserver<>();
        controller.updateSubscription(UpdateSubscriptionRequest.newBuilder()
                .setSubscription(Subscription.newBuilder().setName("projects/p1/subscriptions/sub1")
                        .setMessageRetentionDuration(retention))
                .setUpdateMask(FieldMask.newBuilder().addPaths("message_retention_duration")).build(), update);

        assertNull(update.error.get());
        assertEquals(retention, update.values.get(0).getMessageRetentionDuration());
        assertEquals("700.250s",
                service.getSubscription("projects/p1/subscriptions/sub1").getMessageRetentionDuration());
    }

    @Test
    void createSubscriptionOverGrpcKeepsAnEmptyRetryPolicyWithItsDefaults() {
        service.createTopic("projects/p1/topics/topic1");

        RecordingObserver<Subscription> withPolicy = new RecordingObserver<>();
        controller.createSubscription(Subscription.newBuilder()
                .setName("projects/p1/subscriptions/with-policy")
                .setTopic("projects/p1/topics/topic1")
                .setRetryPolicy(RetryPolicy.getDefaultInstance())
                .build(), withPolicy);
        RecordingObserver<Subscription> withoutPolicy = new RecordingObserver<>();
        controller.createSubscription(Subscription.newBuilder()
                .setName("projects/p1/subscriptions/without-policy")
                .setTopic("projects/p1/topics/topic1")
                .build(), withoutPolicy);

        assertNull(withPolicy.error.get());
        Subscription created = withPolicy.values.get(0);
        assertTrue(created.hasRetryPolicy());
        assertEquals(10, created.getRetryPolicy().getMinimumBackoff().getSeconds());
        assertEquals(600, created.getRetryPolicy().getMaximumBackoff().getSeconds());
        assertNull(withoutPolicy.error.get());
        assertFalse(withoutPolicy.values.get(0).hasRetryPolicy());
        assertNull(service.getSubscription("projects/p1/subscriptions/without-policy").getRetryPolicy());
    }

    @Test
    void createSubscriptionOverGrpcRejectsUnparseableFilter() {
        service.createTopic("projects/p1/topics/topic1");

        RecordingObserver<Subscription> responseObserver = new RecordingObserver<>();
        controller.createSubscription(Subscription.newBuilder()
                .setName("projects/p1/subscriptions/sub1")
                .setTopic("projects/p1/topics/topic1")
                .setAckDeadlineSeconds(10)
                .setFilter("this is not a filter (((")
                .build(), responseObserver);

        Throwable error = responseObserver.error.get();
        assertNotNull(error);
        assertEquals(Status.Code.INVALID_ARGUMENT,
                ((StatusRuntimeException) error).getStatus().getCode());
        assertTrue(responseObserver.values.isEmpty());
    }

    @Test
    void seekOverGrpcWithTimeDropsMessagesPublishedBeforeIt() {
        String topic = "projects/p1/topics/topic1";
        String subscription = "projects/p1/subscriptions/sub1";
        service.createTopic(topic);
        service.createSubscription(subscription, topic, 10);
        service.publish(topic, List.of(PubsubMessage.newBuilder()
                .setData(ByteString.copyFromUtf8("before"))
                .build()));

        RecordingObserver<SeekResponse> responseObserver = new RecordingObserver<>();
        controller.seek(SeekRequest.newBuilder()
                .setSubscription(subscription)
                .setTime(Timestamp.newBuilder().setSeconds(Instant.now().getEpochSecond() + 60))
                .build(), responseObserver);

        assertNull(responseObserver.error.get());
        assertEquals(1, responseObserver.values.size());
        assertTrue(service.pull(subscription, 10).isEmpty(), "a message published before the seek time is acknowledged");
    }

    @Test
    void seekOverGrpcWithInvalidTimeReturnsOneLineInvalidArgument() {
        String topic = "projects/p1/topics/topic1";
        String subscription = "projects/p1/subscriptions/sub1";
        service.createTopic(topic);
        service.createSubscription(subscription, topic, 10);

        RecordingObserver<SeekResponse> responseObserver = new RecordingObserver<>();
        controller.seek(SeekRequest.newBuilder()
                .setSubscription(subscription)
                .setTime(Timestamp.newBuilder().setSeconds(1L << 62))
                .build(), responseObserver);

        Status status = ((StatusRuntimeException) responseObserver.error.get()).getStatus();
        assertEquals(Status.Code.INVALID_ARGUMENT, status.getCode());
        assertEquals("Invalid seek time: seconds=4611686018427387904 nanos=0", status.getDescription());
    }

    @Test
    void emptyPushConfigRoundTripsAndStillAllowsPullDelivery() {
        String topic = "projects/p1/topics/topic1";
        String name = "projects/p1/subscriptions/sub1";
        service.createTopic(topic);
        Subscription.Builder subscription = Subscription.newBuilder().setTopic(topic).setName(name);
        RecordingObserver<Subscription> created = new RecordingObserver<>();
        controller.createSubscription(subscription.setPushConfig(PushConfig.getDefaultInstance()).build(), created);
        assertTrue(created.values.getFirst().hasPushConfig());

        RecordingObserver<Subscription> fetched = new RecordingObserver<>();
        controller.getSubscription(GetSubscriptionRequest.newBuilder().setSubscription(name).build(), fetched);
        assertTrue(fetched.values.getFirst().hasPushConfig());
        assertEquals(PushConfig.getDefaultInstance(), fetched.values.getFirst().getPushConfig());

        service.publish(topic, List.of(PubsubMessage.newBuilder().setData(ByteString.copyFromUtf8("pull")).build()));
        assertEquals("pull", service.pull(name, 1).getFirst().getMessage().getData().toStringUtf8());

        RecordingObserver<Subscription> omitted = new RecordingObserver<>();
        controller.createSubscription(subscription.clearPushConfig().setName(name + "-omitted").build(), omitted);
        assertFalse(omitted.values.getFirst().hasPushConfig());
    }

    private static final String ATTRIBUTES_SUB = "projects/p1/subscriptions/attrs";
    private static final String VERSION = "x-goog-version";

    private RecordingObserver<Subscription> updateAttributesSub(Subscription.Builder subscription, String... paths) {
        RecordingObserver<Subscription> updated = new RecordingObserver<>();
        controller.updateSubscription(UpdateSubscriptionRequest.newBuilder()
                .setSubscription(subscription.setName(ATTRIBUTES_SUB))
                .setUpdateMask(FieldMask.newBuilder().addAllPaths(List.of(paths))).build(), updated);
        return updated;
    }

    private Map<String, String> updatedPushAttributes(Subscription.Builder subscription, String... paths) {
        RecordingObserver<Subscription> updated = updateAttributesSub(subscription, paths);
        assertNull(updated.error.get());
        return updated.values.get(0).getPushConfig().getAttributesMap();
    }

    private static Subscription.Builder withPushAttribute(String key, String value) {
        return Subscription.newBuilder().setPushConfig(PushConfig.newBuilder().putAttributes(key, value));
    }

    private static Subscription.Builder withLabel(String key) {
        return Subscription.newBuilder().putLabels(key, "x");
    }

    private RecordingObserver<Subscription> createAttributesSub(PushConfig.Builder pushConfig) {
        RecordingObserver<Subscription> created = new RecordingObserver<>();
        controller.createSubscription(Subscription.newBuilder().setName(ATTRIBUTES_SUB)
                .setTopic("projects/p1/topics/topic1").setPushConfig(pushConfig).build(), created);
        return created;
    }

    private static void assertRefusedVersion(RecordingObserver<?> observer, String version) {
        Status status = Status.fromThrowable(observer.error.get());
        assertEquals(Status.Code.INVALID_ARGUMENT, status.getCode());
        assertEquals("Invalid push endpoint version given in push config (version=" + version + ").",
                status.getDescription());
    }

    @Test
    void pushAttributesOfAPullSubscriptionAreReturnedByTheUpdateThatNamesThemAndNotKept() {
        service.createTopic("projects/p1/topics/topic1");
        RecordingObserver<Subscription> created = createAttributesSub(
                PushConfig.newBuilder().putAttributes(VERSION, "v1beta1"));
        assertTrue(created.values.get(0).getPushConfig().getAttributesMap().isEmpty());

        assertEquals(Map.of(VERSION, "v1beta1"), updatedPushAttributes(
                withPushAttribute(VERSION, "V1BETA1").putLabels("team", "data"), "labels", "push_config.attributes"));
        assertEquals(Map.of("team", "data"), service.getSubscription(ATTRIBUTES_SUB).getLabels());
        assertEquals(Map.of(VERSION, "v1beta2"),
                updatedPushAttributes(withPushAttribute(VERSION, "v1beta2"), "push_config"));
        assertEquals(Map.of("foo", "bar", VERSION, "v1"),
                updatedPushAttributes(withPushAttribute("foo", "bar"), "push_config.attributes"));
        assertEquals(Map.of("X-Goog-Version", "v1beta1", VERSION, "v1"),
                updatedPushAttributes(withPushAttribute("X-Goog-Version", "v1beta1"), "push_config.attributes"));
        assertEquals(Map.of(VERSION, "v1"), updatedPushAttributes(withLabel("a"), "labels"));
        // A mask that leaves the attributes alone reads none from the request.
        assertEquals(Map.of(VERSION, "v1"),
                updatedPushAttributes(withPushAttribute(VERSION, "v9").putLabels("b", "x"), "labels"));

        RecordingObserver<Subscription> read = new RecordingObserver<>();
        controller.getSubscription(GetSubscriptionRequest.newBuilder().setSubscription(ATTRIBUTES_SUB).build(), read);
        assertTrue(read.values.get(0).getPushConfig().getAttributesMap().isEmpty());
        assertNull(service.getSubscription(ATTRIBUTES_SUB).getPushEndpointVersion());
    }

    @Test
    void pushEndpointVersionOfAPushSubscriptionIsKeptAndReturnedByCreateAndUpdate() {
        service.createTopic("projects/p1/topics/topic1");
        RecordingObserver<Subscription> created = createAttributesSub(PushConfig.newBuilder()
                .setPushEndpoint("http://127.0.0.1:1/hook").putAttributes(VERSION, "V1BETA2").putAttributes("foo", "bar"));
        assertEquals(Map.of(VERSION, "v1beta2"), created.values.get(0).getPushConfig().getAttributesMap());

        RecordingObserver<Subscription> read = new RecordingObserver<>();
        controller.getSubscription(GetSubscriptionRequest.newBuilder().setSubscription(ATTRIBUTES_SUB).build(), read);
        assertEquals("http://127.0.0.1:1/hook", read.values.get(0).getPushConfig().getPushEndpoint());
        assertTrue(read.values.get(0).getPushConfig().getAttributesMap().isEmpty());

        assertEquals(Map.of(VERSION, "v1beta2"), updatedPushAttributes(withLabel("a"), "labels"));
        assertEquals(Map.of(VERSION, "v1beta2"), updatedPushAttributes(Subscription.newBuilder().setPushConfig(
                PushConfig.newBuilder().setPushEndpoint("http://127.0.0.1:1/other")), "push_config.push_endpoint"));
        assertEquals(Map.of(VERSION, "v1beta1"),
                updatedPushAttributes(withPushAttribute(VERSION, "v1beta1"), "push_config.attributes"));
        assertEquals("http://127.0.0.1:1/other", service.getSubscription(ATTRIBUTES_SUB).getPushEndpoint());
        assertEquals(Map.of(VERSION, "v1beta1"), updatedPushAttributes(withLabel("b"), "labels"));
        assertEquals(Map.of("foo", "bar", VERSION, "v1"),
                updatedPushAttributes(withPushAttribute("foo", "bar"), "push_config.attributes"));
        assertEquals(Map.of(VERSION, "v1"), updatedPushAttributes(withLabel("c"), "labels"));

        updatedPushAttributes(withPushAttribute(VERSION, "v1beta1"), "push_config.attributes");
        // The whole push config is replaced, so the version goes back to the default.
        assertEquals(Map.of(VERSION, "v1"), updatedPushAttributes(Subscription.newBuilder().setPushConfig(
                PushConfig.newBuilder().setPushEndpoint("http://127.0.0.1:1/hook")), "push_config"));
        assertEquals(Map.of(VERSION, "v1"), updatedPushAttributes(withLabel("d"), "labels"));
    }

    @Test
    void modifyPushConfigKeepsTheEndpointVersionOfAPushSubscriptionOnly() {
        service.createTopic("projects/p1/topics/topic1");
        createAttributesSub(PushConfig.newBuilder().setPushEndpoint("http://127.0.0.1:1/hook"));
        assertEquals(Map.of(VERSION, "v1"), updatedPushAttributes(withLabel("a"), "labels"));

        controller.modifyPushConfig(ModifyPushConfigRequest.newBuilder().setSubscription(ATTRIBUTES_SUB)
                .setPushConfig(PushConfig.newBuilder().setPushEndpoint("http://127.0.0.1:1/hook")
                        .putAttributes(VERSION, "v1beta1")).build(), new RecordingObserver<>());
        assertEquals(Map.of(VERSION, "v1beta1"), updatedPushAttributes(withLabel("b"), "labels"));

        controller.modifyPushConfig(ModifyPushConfigRequest.newBuilder().setSubscription(ATTRIBUTES_SUB)
                .setPushConfig(PushConfig.newBuilder().setPushEndpoint("http://127.0.0.1:1/hook")).build(),
                new RecordingObserver<>());
        assertEquals(Map.of(VERSION, "v1"), updatedPushAttributes(withLabel("c"), "labels"));

        // Attributes without an endpoint make it a pull subscription, which keeps no version.
        controller.modifyPushConfig(ModifyPushConfigRequest.newBuilder().setSubscription(ATTRIBUTES_SUB)
                .setPushConfig(PushConfig.newBuilder().putAttributes(VERSION, "v1beta1")).build(),
                new RecordingObserver<>());
        assertFalse(service.getSubscription(ATTRIBUTES_SUB).hasPushEndpoint());
        assertNull(service.getSubscription(ATTRIBUTES_SUB).getPushEndpointVersion());
        assertEquals(Map.of(VERSION, "v1"), updatedPushAttributes(withLabel("d"), "labels"));
    }

    @Test
    void unknownPushEndpointVersionIsRefusedAfterTheOtherChecksAndChangesNothing() {
        service.createTopic("projects/p1/topics/topic1");
        for (String version : List.of("v9", "")) {
            assertRefusedVersion(createAttributesSub(PushConfig.newBuilder().putAttributes(VERSION, version)), version);
            assertRefusedVersion(createAttributesSub(PushConfig.newBuilder()
                    .setPushEndpoint("http://127.0.0.1:1/hook").putAttributes(VERSION, version)), version);
        }
        assertThrows(GcpException.class, () -> service.getSubscription(ATTRIBUTES_SUB));
        RecordingObserver<Subscription> missingTopic = new RecordingObserver<>();
        controller.createSubscription(Subscription.newBuilder().setName(ATTRIBUTES_SUB)
                .setTopic("projects/p1/topics/missing")
                .setPushConfig(PushConfig.newBuilder().putAttributes(VERSION, "v9")).build(), missingTopic);
        assertEquals(Status.Code.NOT_FOUND, Status.fromThrowable(missingTopic.error.get()).getCode());

        createAttributesSub(PushConfig.newBuilder().setPushEndpoint("http://127.0.0.1:1/hook")
                .putAttributes(VERSION, "v1beta1"));
        assertEquals(Status.Code.ALREADY_EXISTS, Status.fromThrowable(createAttributesSub(
                PushConfig.newBuilder().putAttributes(VERSION, "v9")).error.get()).getCode());

        for (String path : List.of("push_config.attributes", "push_config")) {
            assertRefusedVersion(updateAttributesSub(withPushAttribute(VERSION, "v9").putLabels("a", "x"),
                    "labels", path), "v9");
        }
        RecordingObserver<Subscription> retention = updateAttributesSub(withPushAttribute(VERSION, "v9")
                .setMessageRetentionDuration(Durations.fromSeconds(1)),
                "push_config.attributes", "message_retention_duration");
        assertEquals("The value for message retention duration is out of bounds. You passed 1s in the request, "
                + "but the value must be between 10m and 744h.",
                Status.fromThrowable(retention.error.get()).getDescription());
        RecordingObserver<Subscription> missing = new RecordingObserver<>();
        controller.updateSubscription(UpdateSubscriptionRequest.newBuilder()
                .setSubscription(withPushAttribute(VERSION, "v9").setName("projects/p1/subscriptions/missing"))
                .setUpdateMask(FieldMask.newBuilder().addPaths("push_config.attributes")).build(), missing);
        assertEquals(Status.Code.NOT_FOUND, Status.fromThrowable(missing.error.get()).getCode());

        RecordingObserver<Empty> modified = new RecordingObserver<>();
        controller.modifyPushConfig(ModifyPushConfigRequest.newBuilder().setSubscription(ATTRIBUTES_SUB)
                .setPushConfig(PushConfig.newBuilder().setPushEndpoint("http://127.0.0.1:1/other")
                        .putAttributes(VERSION, "v9")).build(), modified);
        assertRefusedVersion(modified, "v9");
        RecordingObserver<Empty> modifiedMissing = new RecordingObserver<>();
        controller.modifyPushConfig(ModifyPushConfigRequest.newBuilder()
                .setSubscription("projects/p1/subscriptions/missing")
                .setPushConfig(PushConfig.newBuilder().putAttributes(VERSION, "v9")).build(), modifiedMissing);
        assertEquals(Status.Code.NOT_FOUND, Status.fromThrowable(modifiedMissing.error.get()).getCode());

        StoredSubscription stored = service.getSubscription(ATTRIBUTES_SUB);
        assertEquals("http://127.0.0.1:1/hook", stored.getPushEndpoint());
        assertEquals("v1beta1", stored.getPushEndpointVersion());
        assertNull(stored.getLabels());
    }

    // The order of the checks is that of real Pub/Sub, which reads the version first on an update only.
    @Test
    void pushEndpointThatIsNotAUrlIsRefusedAndChangesNothing() {
        String refused = "Invalid push endpoint given (endpoint=abc). Refer to"
                + " https://cloud.google.com/pubsub/subscriber#create for more information.";
        String refusedVersion = "Invalid push endpoint version given in push config (version=v9).";
        PushConfig abc = PushConfig.newBuilder().setPushEndpoint("abc").build();
        PushConfig abcWithVersion = abc.toBuilder().putAttributes(VERSION, "v9").build();
        Subscription create = Subscription.newBuilder().setName(ATTRIBUTES_SUB)
                .setTopic("projects/p1/topics/topic1").setPushConfig(abcWithVersion).setAckDeadlineSeconds(700).build();
        RecordingObserver<Subscription> missingTopic = new RecordingObserver<>();
        controller.createSubscription(create, missingTopic);
        assertEquals(Status.Code.NOT_FOUND, Status.fromThrowable(missingTopic.error.get()).getCode());
        service.createTopic("projects/p1/topics/topic1");
        RecordingObserver<Subscription> created = new RecordingObserver<>();
        controller.createSubscription(create, created);
        assertRefused(created, refused);
        assertThrows(GcpException.class, () -> service.getSubscription(ATTRIBUTES_SUB));

        createAttributesSub(PushConfig.newBuilder().setPushEndpoint("http://127.0.0.1:1/hook"));
        for (String path : List.of("push_config", "push_config.push_endpoint")) {
            assertRefused(updateAttributesSub(Subscription.newBuilder().setPushConfig(abc).putLabels("a", "x"),
                    "labels", path), refused);
        }
        assertRefused(updateAttributesSub(Subscription.newBuilder().setPushConfig(abcWithVersion), "push_config"),
                refusedVersion);
        assertRefused(modifyAttributesSub(abc), refused);
        assertRefused(modifyAttributesSub(abcWithVersion), refusedVersion);
        StoredSubscription stored = service.getSubscription(ATTRIBUTES_SUB);
        assertEquals("http://127.0.0.1:1/hook", stored.getPushEndpoint());
        assertNull(stored.getLabels());
    }

    @Test
    void pushEndpointThatTheMaskDoesNotNameIsNotChecked() {
        service.createTopic("projects/p1/topics/topic1");
        createAttributesSub(PushConfig.newBuilder().setPushEndpoint("http://127.0.0.1:1/hook"));
        // An earlier release stored any text.
        service.getSubscription(ATTRIBUTES_SUB).setPushEndpoint("abc");

        updatedPushAttributes(withPushAttribute(VERSION, "v1beta1"), "push_config.attributes");

        assertEquals("v1beta1", service.getSubscription(ATTRIBUTES_SUB).getPushEndpointVersion());
        assertEquals("abc", service.getSubscription(ATTRIBUTES_SUB).getPushEndpoint());
    }

    private RecordingObserver<Empty> modifyAttributesSub(PushConfig pushConfig) {
        RecordingObserver<Empty> observer = new RecordingObserver<>();
        controller.modifyPushConfig(ModifyPushConfigRequest.newBuilder()
                .setSubscription(ATTRIBUTES_SUB).setPushConfig(pushConfig).build(), observer);
        return observer;
    }

    @Test
    void pushSubscriptionStoredWithoutAnEndpointVersionIsServedWithV1() {
        service.createTopic("projects/p1/topics/topic1");
        createAttributesSub(PushConfig.newBuilder().setPushEndpoint("http://127.0.0.1:1/hook"));
        // A release before the version was kept left the field empty.
        service.getSubscription(ATTRIBUTES_SUB).setPushEndpointVersion(null);

        assertEquals(Map.of(VERSION, "v1"), updatedPushAttributes(withLabel("a"), "labels"));
        assertEquals(Map.of(VERSION, "v1"), updatedPushAttributes(Subscription.newBuilder().setPushConfig(
                PushConfig.newBuilder().setPushEndpoint("http://127.0.0.1:1/other")), "push_config.push_endpoint"));
    }

    private PubSubSubscriberController controllerWithOidcPush() {
        service = new PubSubService(new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                IamServices.inMemory(), clock, Executors.newScheduledThreadPool(1), Duration.ofSeconds(10),
                IamCredentialsServices.over(IamServices.inMemory(), clock));
        service.createTopic("projects/p1/topics/topic1");
        return new PubSubSubscriberController(service);
    }

    private static Subscription oidcSubscription(PushConfig.OidcToken.Builder oidcToken) {
        return Subscription.newBuilder()
                .setName("projects/p1/subscriptions/sub1")
                .setTopic("projects/p1/topics/topic1")
                .setPushConfig(PushConfig.newBuilder()
                        .setPushEndpoint("http://127.0.0.1:1/hook")
                        .setOidcToken(oidcToken))
                .build();
    }

    @Test
    void createSubscriptionOverGrpcStoresAndReturnsThePushOidcToken() {
        PubSubSubscriberController oidc = controllerWithOidcPush();
        RecordingObserver<Subscription> created = new RecordingObserver<>();

        oidc.createSubscription(oidcSubscription(PushConfig.OidcToken.newBuilder()
                .setServiceAccountEmail("sa@p.iam.gserviceaccount.com")), created);

        assertNull(created.error.get());
        PushConfig pushConfig = created.values.get(0).getPushConfig();
        assertEquals("sa@p.iam.gserviceaccount.com", pushConfig.getOidcToken().getServiceAccountEmail());
        assertEquals("", pushConfig.getOidcToken().getAudience());
        assertEquals("sa@p.iam.gserviceaccount.com",
                service.getSubscription("projects/p1/subscriptions/sub1").getPushOidcServiceAccountEmail());
        assertNull(service.getSubscription("projects/p1/subscriptions/sub1").getPushOidcAudience());
    }

    @Test
    void updateSubscriptionOverGrpcWithPushConfigMaskReplacesAndClearsThePushOidcToken() {
        PubSubSubscriberController oidc = controllerWithOidcPush();
        oidc.createSubscription(oidcSubscription(PushConfig.OidcToken.newBuilder()
                .setServiceAccountEmail("sa@p.iam.gserviceaccount.com").setAudience("https://aud.test")),
                new RecordingObserver<>());
        assertEquals("https://aud.test",
                service.getSubscription("projects/p1/subscriptions/sub1").getPushOidcAudience());

        RecordingObserver<Subscription> updated = new RecordingObserver<>();
        oidc.updateSubscription(UpdateSubscriptionRequest.newBuilder()
                .setSubscription(Subscription.newBuilder()
                        .setName("projects/p1/subscriptions/sub1")
                        .setPushConfig(PushConfig.newBuilder().setPushEndpoint("http://127.0.0.1:1/hook")))
                .setUpdateMask(FieldMask.newBuilder().addPaths("push_config"))
                .build(), updated);

        assertNull(updated.error.get());
        assertFalse(updated.values.get(0).getPushConfig().hasOidcToken());
        assertNull(service.getSubscription("projects/p1/subscriptions/sub1").getPushOidcServiceAccountEmail());
        assertNull(service.getSubscription("projects/p1/subscriptions/sub1").getPushOidcAudience());
    }

    @Test
    void modifyPushConfigOverGrpcSetsAndClearsThePushOidcToken() {
        PubSubSubscriberController oidc = controllerWithOidcPush();
        oidc.createSubscription(oidcSubscription(PushConfig.OidcToken.newBuilder()
                .setServiceAccountEmail("sa@p.iam.gserviceaccount.com")), new RecordingObserver<>());

        oidc.modifyPushConfig(ModifyPushConfigRequest.newBuilder()
                .setSubscription("projects/p1/subscriptions/sub1")
                .setPushConfig(PushConfig.newBuilder()
                        .setPushEndpoint("http://127.0.0.1:1/other")
                        .setOidcToken(PushConfig.OidcToken.newBuilder()
                                .setServiceAccountEmail("other@p.iam.gserviceaccount.com")
                                .setAudience("https://other.test")))
                .build(), new RecordingObserver<>());
        assertEquals("other@p.iam.gserviceaccount.com",
                service.getSubscription("projects/p1/subscriptions/sub1").getPushOidcServiceAccountEmail());
        assertEquals("https://other.test",
                service.getSubscription("projects/p1/subscriptions/sub1").getPushOidcAudience());

        oidc.modifyPushConfig(ModifyPushConfigRequest.newBuilder()
                .setSubscription("projects/p1/subscriptions/sub1")
                .setPushConfig(PushConfig.newBuilder().setPushEndpoint("http://127.0.0.1:1/other"))
                .build(), new RecordingObserver<>());
        assertNull(service.getSubscription("projects/p1/subscriptions/sub1").getPushOidcServiceAccountEmail());
        assertNull(service.getSubscription("projects/p1/subscriptions/sub1").getPushOidcAudience());
    }

    @Test
    void pushWrapperIsStoredReturnedAndChangedByItsMasksOverGrpc() {
        service.createTopic("projects/p1/topics/topic1");
        PushConfig unwrapped = PushConfig.newBuilder().setPushEndpoint("http://127.0.0.1:1/hook")
                .setNoWrapper(PushConfig.NoWrapper.newBuilder().setWriteMetadata(true)).build();
        RecordingObserver<Subscription> created = new RecordingObserver<>();
        controller.createSubscription(Subscription.newBuilder().setName("projects/p1/subscriptions/sub1")
                .setTopic("projects/p1/topics/topic1").setPushConfig(unwrapped).build(), created);
        assertNull(created.error.get());
        assertEquals(unwrapped.getNoWrapper(), created.values.get(0).getPushConfig().getNoWrapper());
        assertEquals(unwrapped, servedPushConfig());

        assertNull(updatePushConfig(controller, PushConfig.newBuilder(), "push_config.no_wrapper.write_metadata")
                .error.get());
        assertEquals(unwrapped.toBuilder().setNoWrapper(PushConfig.NoWrapper.getDefaultInstance()).build(),
                servedPushConfig());

        assertInvalidArgument("Cannot set push wrapper without an existing push endpoint or setting a push endpoint.",
                updatePushConfig(controller, PushConfig.newBuilder(), "push_config.push_endpoint"));
        assertEquals("http://127.0.0.1:1/hook", servedPushConfig().getPushEndpoint());

        assertNull(updatePushConfig(controller, PushConfig.newBuilder()
                .setPubsubWrapper(PushConfig.PubsubWrapper.getDefaultInstance()), "push_config.pubsub_wrapper")
                .error.get());
        assertTrue(servedPushConfig().hasPubsubWrapper());

        RecordingObserver<Empty> refused = new RecordingObserver<>();
        controller.modifyPushConfig(ModifyPushConfigRequest.newBuilder()
                .setSubscription("projects/p1/subscriptions/sub1")
                .setPushConfig(unwrapped.toBuilder().clearPushEndpoint()).build(), refused);
        assertInvalidArgument("Cannot set push wrapper without an existing push endpoint or setting a push endpoint.",
                refused);
        controller.modifyPushConfig(ModifyPushConfigRequest.newBuilder()
                .setSubscription("projects/p1/subscriptions/sub1").setPushConfig(unwrapped).build(),
                new RecordingObserver<>());
        assertEquals(unwrapped, servedPushConfig());
        controller.modifyPushConfig(ModifyPushConfigRequest.newBuilder()
                .setSubscription("projects/p1/subscriptions/sub1").build(), new RecordingObserver<>());
        assertEquals(PushConfig.WrapperCase.WRAPPER_NOT_SET, servedPushConfig().getWrapperCase());
    }

    private PushConfig servedPushConfig() {
        RecordingObserver<Subscription> got = new RecordingObserver<>();
        controller.getSubscription(GetSubscriptionRequest.newBuilder()
                .setSubscription("projects/p1/subscriptions/sub1").build(), got);
        return got.values.get(0).getPushConfig();
    }

    private static void assertInvalidArgument(String description, RecordingObserver<?> observer) {
        assertInvalidArgument(observer);
        assertEquals(description, Status.fromThrowable(observer.error.get()).getDescription());
    }

    private static void assertInvalidArgument(RecordingObserver<?> observer) {
        assertEquals(Status.Code.INVALID_ARGUMENT,
                ((StatusRuntimeException) observer.error.get()).getStatus().getCode());
    }

    private static final String NO_ENDPOINT_FOR_TOKEN =
            "You have passed an invalid argument to the service (argument=PushConfig::push_endpoint).";
    private static final String NO_ACCOUNT_FOR_TOKEN = "Request contains an invalid argument.";

    @Test
    void createSubscriptionOverGrpcRejectsAnOidcTokenWithoutAServiceAccountOrAnEndpoint() {
        PubSubSubscriberController oidc = controllerWithOidcPush();
        PushConfig.OidcToken.Builder audienceOnly = PushConfig.OidcToken.newBuilder().setAudience("https://aud.test");
        Map<Subscription, String> refused = Map.of(
                oidcSubscription(audienceOnly), NO_ACCOUNT_FOR_TOKEN,
                // Checked before the ack deadline and the endpoint version, as in real Pub/Sub.
                oidcSubscription(audienceOnly).toBuilder().setAckDeadlineSeconds(700).build(), NO_ACCOUNT_FOR_TOKEN,
                withPushConfig(PushConfig.newBuilder().setPushEndpoint("http://127.0.0.1:1/hook")
                        .setOidcToken(audienceOnly).putAttributes(VERSION, "v9")), NO_ACCOUNT_FOR_TOKEN,
                withPushConfig(PushConfig.newBuilder().setPushEndpoint("abc").setOidcToken(audienceOnly)),
                "Invalid push endpoint given (endpoint=abc). Refer to"
                        + " https://cloud.google.com/pubsub/subscriber#create for more information.",
                oidcSubscription(PushConfig.OidcToken.newBuilder().setServiceAccountEmail("  ")),
                "You have passed an invalid argument to the service"
                        + " (argument=PushConfig::oidc_token::service_account_email).",
                withPushConfig(PushConfig.newBuilder().setOidcToken(audienceOnly)), NO_ENDPOINT_FOR_TOKEN,
                withPushConfig(PushConfig.newBuilder().setOidcToken(PushConfig.OidcToken.newBuilder()
                        .setServiceAccountEmail("sa@p.iam.gserviceaccount.com"))), NO_ENDPOINT_FOR_TOKEN);

        refused.forEach((subscription, message) -> {
            RecordingObserver<Subscription> created = new RecordingObserver<>();
            oidc.createSubscription(subscription, created);
            assertRefused(created, message);
        });
        assertThrows(GcpException.class, () -> service.getSubscription("projects/p1/subscriptions/sub1"));
    }

    private static Subscription withPushConfig(PushConfig.Builder pushConfig) {
        return Subscription.newBuilder().setName("projects/p1/subscriptions/sub1")
                .setTopic("projects/p1/topics/topic1").setPushConfig(pushConfig).build();
    }

    @Test
    void emptyOidcTokenCountsAsNoToken() {
        PubSubSubscriberController oidc = controllerWithOidcPush();
        PushConfig.OidcToken empty = PushConfig.OidcToken.getDefaultInstance();
        RecordingObserver<Subscription> created = new RecordingObserver<>();
        oidc.createSubscription(oidcSubscription(empty.toBuilder()), created);
        assertFalse(created.values.get(0).getPushConfig().hasOidcToken());

        for (String path : List.of("push_config.oidc_token", "push_config.oidc_token.service_account_email",
                "push_config.oidc_token.audience")) {
            assertNull(updatePushConfig(oidc, PushConfig.newBuilder().setOidcToken(empty), path).error.get(), path);
        }
        // Without an endpoint too.
        RecordingObserver<Empty> modified = new RecordingObserver<>();
        oidc.modifyPushConfig(ModifyPushConfigRequest.newBuilder().setSubscription("projects/p1/subscriptions/sub1")
                .setPushConfig(PushConfig.newBuilder().setOidcToken(empty)).build(), modified);
        assertNull(modified.error.get());
        assertFalse(service.getSubscription("projects/p1/subscriptions/sub1").hasPushEndpoint());
    }

    @Test
    void oidcTokenIsRefusedWhenAnUpdateLeavesItWithoutAnEndpointOrAnAccount() {
        PubSubSubscriberController oidc = controllerWithOidcPush();
        oidc.createSubscription(withPushConfig(PushConfig.newBuilder()), new RecordingObserver<>());
        PushConfig.OidcToken token = PushConfig.OidcToken.newBuilder()
                .setServiceAccountEmail("sa@p.iam.gserviceaccount.com").build();
        for (String path : List.of("push_config", "push_config.oidc_token",
                "push_config.oidc_token.service_account_email")) {
            assertRefused(updatePushConfig(oidc, PushConfig.newBuilder().setOidcToken(token), path),
                    NO_ENDPOINT_FOR_TOKEN);
        }
        RecordingObserver<Empty> modified = new RecordingObserver<>();
        oidc.modifyPushConfig(ModifyPushConfigRequest.newBuilder().setSubscription("projects/p1/subscriptions/sub1")
                .setPushConfig(PushConfig.newBuilder().setOidcToken(token)).build(), modified);
        assertRefused(modified, NO_ENDPOINT_FOR_TOKEN);

        PushConfig.Builder push = PushConfig.newBuilder().setPushEndpoint("http://127.0.0.1:1/hook");
        assertNull(updatePushConfig(oidc, push, "push_config").error.get());
        push.setOidcToken(PushConfig.OidcToken.newBuilder().setAudience("https://aud.test"));
        for (String path : List.of("push_config", "push_config.oidc_token", "push_config.oidc_token.audience")) {
            assertRefused(updatePushConfig(oidc, push, path), NO_ACCOUNT_FOR_TOKEN);
        }
        // The version comes first on an update.
        assertRefused(updatePushConfig(oidc, push.putAttributes(VERSION, "v9"), "push_config"),
                "Invalid push endpoint version given in push config (version=v9).");
        assertNull(service.getSubscription("projects/p1/subscriptions/sub1").getPushOidcAudience());
    }

    @Test
    void removingOnlyThePushEndpointIsRefusedWhileAnOidcTokenIsLeft() {
        PubSubSubscriberController oidc = controllerWithOidcSubscription();

        assertRefused(updatePushConfig(oidc, PushConfig.newBuilder(), "push_config.push_endpoint"),
                NO_ENDPOINT_FOR_TOKEN);
        assertTrue(service.getSubscription("projects/p1/subscriptions/sub1").hasPushEndpoint());

        assertNull(updatePushConfig(oidc, PushConfig.newBuilder(), "push_config.push_endpoint",
                "push_config.oidc_token").error.get());
        assertFalse(service.getSubscription("projects/p1/subscriptions/sub1").hasPushEndpoint());
    }

    @Test
    void storedOidcTokenWithoutAnEndpointDoesNotBlockAnUpdateThatDoesNotNameIt() {
        PubSubSubscriberController oidc = controllerWithOidcSubscription();
        // An earlier release stored a token without an endpoint.
        service.getSubscription("projects/p1/subscriptions/sub1").setPushEndpoint(null);

        for (String path : List.of("push_config.attributes", "push_config.push_endpoint")) {
            assertNull(updatePushConfig(oidc, PushConfig.newBuilder().putAttributes(VERSION, "v1beta1"), path)
                    .error.get(), path);
        }
    }

    @Test
    void updateSubscriptionOverGrpcRejectsAnOidcTokenWithoutAServiceAccountEmailAndChangesNothing() {
        PubSubSubscriberController oidc = controllerWithOidcPush();
        oidc.createSubscription(oidcSubscription(PushConfig.OidcToken.newBuilder()
                .setServiceAccountEmail("sa@p.iam.gserviceaccount.com")), new RecordingObserver<>());

        RecordingObserver<Subscription> updated = new RecordingObserver<>();
        oidc.updateSubscription(UpdateSubscriptionRequest.newBuilder()
                .setSubscription(Subscription.newBuilder()
                        .setName("projects/p1/subscriptions/sub1")
                        .setAckDeadlineSeconds(55)
                        .setPushConfig(PushConfig.newBuilder()
                                .setPushEndpoint("http://127.0.0.1:1/other")
                                .setOidcToken(PushConfig.OidcToken.newBuilder().setAudience("https://aud.test"))))
                .setUpdateMask(FieldMask.newBuilder().addPaths("ack_deadline_seconds").addPaths("push_config"))
                .build(), updated);

        assertInvalidArgument(updated);
        StoredSubscription stored = service.getSubscription("projects/p1/subscriptions/sub1");
        assertEquals("http://127.0.0.1:1/hook", stored.getPushEndpoint());
        assertEquals("sa@p.iam.gserviceaccount.com", stored.getPushOidcServiceAccountEmail());
        assertEquals(10, stored.getAckDeadlineSeconds());
    }

    private PubSubSubscriberController controllerWithOidcSubscription() {
        PubSubSubscriberController oidc = controllerWithOidcPush();
        oidc.createSubscription(oidcSubscription(PushConfig.OidcToken.newBuilder()
                .setServiceAccountEmail("sa@p.iam.gserviceaccount.com").setAudience("https://aud.test")),
                new RecordingObserver<>());
        return oidc;
    }

    private static RecordingObserver<Subscription> updatePushConfig(PubSubSubscriberController oidc,
            PushConfig.Builder pushConfig, String... maskPaths) {
        RecordingObserver<Subscription> updated = new RecordingObserver<>();
        oidc.updateSubscription(UpdateSubscriptionRequest.newBuilder()
                .setSubscription(Subscription.newBuilder()
                        .setName("projects/p1/subscriptions/sub1")
                        .setAckDeadlineSeconds(55)
                        .setPushConfig(pushConfig))
                .setUpdateMask(FieldMask.newBuilder().addAllPaths(List.of(maskPaths)))
                .build(), updated);
        return updated;
    }

    @Test
    void updateSubscriptionOverGrpcWithAudienceMaskChangesOnlyTheAudience() {
        PubSubSubscriberController oidc = controllerWithOidcSubscription();

        RecordingObserver<Subscription> updated = updatePushConfig(oidc, PushConfig.newBuilder()
                .setOidcToken(PushConfig.OidcToken.newBuilder().setAudience("https://new.test")),
                "push_config.oidc_token.audience");

        assertNull(updated.error.get());
        PushConfig pushConfig = updated.values.get(0).getPushConfig();
        assertEquals("http://127.0.0.1:1/hook", pushConfig.getPushEndpoint());
        assertEquals("sa@p.iam.gserviceaccount.com", pushConfig.getOidcToken().getServiceAccountEmail());
        assertEquals("https://new.test", pushConfig.getOidcToken().getAudience());
    }

    @Test
    void updateSubscriptionOverGrpcWithEndpointMaskKeepsThePushOidcToken() {
        PubSubSubscriberController oidc = controllerWithOidcSubscription();

        RecordingObserver<Subscription> updated = updatePushConfig(oidc,
                PushConfig.newBuilder().setPushEndpoint("http://127.0.0.1:1/other"), "push_config.push_endpoint");

        assertNull(updated.error.get());
        PushConfig pushConfig = updated.values.get(0).getPushConfig();
        assertEquals("http://127.0.0.1:1/other", pushConfig.getPushEndpoint());
        assertEquals("sa@p.iam.gserviceaccount.com", pushConfig.getOidcToken().getServiceAccountEmail());
        assertEquals("https://aud.test", pushConfig.getOidcToken().getAudience());
    }

    @Test
    void updateSubscriptionOverGrpcWithOidcTokenMaskReplacesTheTokenAndKeepsTheEndpoint() {
        PubSubSubscriberController oidc = controllerWithOidcSubscription();

        RecordingObserver<Subscription> updated = updatePushConfig(oidc, PushConfig.newBuilder()
                .setPushEndpoint("http://127.0.0.1:1/other")
                .setOidcToken(PushConfig.OidcToken.newBuilder()
                        .setServiceAccountEmail("other@p.iam.gserviceaccount.com")),
                "push_config.oidc_token");

        assertNull(updated.error.get());
        StoredSubscription stored = service.getSubscription("projects/p1/subscriptions/sub1");
        assertEquals("http://127.0.0.1:1/hook", stored.getPushEndpoint());
        assertEquals("other@p.iam.gserviceaccount.com", stored.getPushOidcServiceAccountEmail());
        assertNull(stored.getPushOidcAudience());
    }

    @Test
    void updateSubscriptionOverGrpcRejectsAnUnsupportedPushConfigChildMaskAndChangesNothing() {
        PubSubSubscriberController oidc = controllerWithOidcSubscription();

        RecordingObserver<Subscription> updated = updatePushConfig(oidc,
                PushConfig.newBuilder().setPushEndpoint("http://127.0.0.1:1/other"),
                "ack_deadline_seconds", "push_config.foo");

        assertInvalidArgument(updated);
        StoredSubscription stored = service.getSubscription("projects/p1/subscriptions/sub1");
        assertEquals("http://127.0.0.1:1/hook", stored.getPushEndpoint());
        assertEquals("sa@p.iam.gserviceaccount.com", stored.getPushOidcServiceAccountEmail());
        assertEquals("https://aud.test", stored.getPushOidcAudience());
        assertEquals(10, stored.getAckDeadlineSeconds());
    }

    @Test
    void modifyPushConfigOverGrpcRejectsAnOidcTokenWithoutAServiceAccountEmailAndChangesNothing() {
        PubSubSubscriberController oidc = controllerWithOidcPush();
        oidc.createSubscription(oidcSubscription(PushConfig.OidcToken.newBuilder()
                .setServiceAccountEmail("sa@p.iam.gserviceaccount.com")), new RecordingObserver<>());

        RecordingObserver<Empty> modified = new RecordingObserver<>();
        oidc.modifyPushConfig(ModifyPushConfigRequest.newBuilder()
                .setSubscription("projects/p1/subscriptions/sub1")
                .setPushConfig(PushConfig.newBuilder()
                        .setPushEndpoint("http://127.0.0.1:1/other")
                        .setOidcToken(PushConfig.OidcToken.newBuilder().setServiceAccountEmail(" ")))
                .build(), modified);

        assertInvalidArgument(modified);
        StoredSubscription stored = service.getSubscription("projects/p1/subscriptions/sub1");
        assertEquals("http://127.0.0.1:1/hook", stored.getPushEndpoint());
        assertEquals("sa@p.iam.gserviceaccount.com", stored.getPushOidcServiceAccountEmail());
    }

    private static final String BQ_SUB = "projects/p1/subscriptions/sub-bq";

    /** A controller over a service whose BigQuery check answers {@code state}, or throws {@code failure}. */
    private PubSubSubscriberController controllerWithBigQuery(BigQueryConfig.State state, GcpException failure) {
        service = new PubSubService(new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                IamServices.inMemory(), clock, Executors.newScheduledThreadPool(1), Duration.ofSeconds(10), null,
                Duration.ZERO, (subscription, config) -> {
                    if (failure != null) {
                        throw failure;
                    }
                    return state;
                });
        service.createTopic("projects/p1/topics/topic1");
        return new PubSubSubscriberController(service);
    }

    private static Subscription bigQuerySubscription(BigQueryConfig.Builder config) {
        return Subscription.newBuilder().setName(BQ_SUB).setTopic("projects/p1/topics/topic1")
                .setBigqueryConfig(config).build();
    }

    @Test
    void aBigQuerySubscriptionIsReportedActiveOverGrpcOnCreateGetAndList() {
        PubSubSubscriberController bigQuery = controllerWithBigQuery(BigQueryConfig.State.ACTIVE, null);

        RecordingObserver<Subscription> created = new RecordingObserver<>();
        bigQuery.createSubscription(bigQuerySubscription(table()), created);
        RecordingObserver<Subscription> fetched = new RecordingObserver<>();
        bigQuery.getSubscription(GetSubscriptionRequest.newBuilder().setSubscription(BQ_SUB).build(), fetched);

        assertNull(created.error.get());
        assertEquals(BigQueryConfig.State.ACTIVE, created.values.get(0).getBigqueryConfig().getState());
        assertEquals(Subscription.State.ACTIVE, created.values.get(0).getState());
        assertEquals(created.values.get(0), fetched.values.get(0));
    }

    @Test
    void aBigQuerySubscriptionWithoutBigQueryIsPermissionDeniedAndInResourceError() {
        PubSubSubscriberController bigQuery = controllerWithBigQuery(BigQueryConfig.State.PERMISSION_DENIED, null);

        RecordingObserver<Subscription> created = new RecordingObserver<>();
        bigQuery.createSubscription(bigQuerySubscription(table()), created);
        RecordingObserver<Subscription> fetched = new RecordingObserver<>();
        bigQuery.getSubscription(GetSubscriptionRequest.newBuilder().setSubscription(BQ_SUB).build(), fetched);
        RecordingObserver<ListSubscriptionsResponse> listed = new RecordingObserver<>();
        bigQuery.listSubscriptions(ListSubscriptionsRequest.newBuilder().setProject("projects/p1").build(), listed);

        assertNull(created.error.get());
        for (Subscription subscription : List.of(created.values.get(0), fetched.values.get(0),
                listed.values.get(0).getSubscriptions(0))) {
            assertEquals(BigQueryConfig.State.PERMISSION_DENIED, subscription.getBigqueryConfig().getState());
            assertEquals(Subscription.State.RESOURCE_ERROR, subscription.getState());
            assertEquals("p1.dataset.table", subscription.getBigqueryConfig().getTable());
        }
    }

    @Test
    void aSubscriptionWithoutBigQueryIsActive() {
        service.createTopic("projects/p1/topics/topic1");

        RecordingObserver<Subscription> created = new RecordingObserver<>();
        controller.createSubscription(Subscription.newBuilder().setName("projects/p1/subscriptions/pull")
                .setTopic("projects/p1/topics/topic1").build(), created);

        assertNull(created.error.get());
        assertEquals(Subscription.State.ACTIVE, created.values.get(0).getState());
        assertFalse(created.values.get(0).hasBigqueryConfig());
    }

    @Test
    void updateOverGrpcStoresTheMaskedBigQueryConfigAndReportsItsState() {
        PubSubSubscriberController bigQuery = controllerWithBigQuery(BigQueryConfig.State.ACTIVE, null);
        RecordingObserver<Subscription> created = new RecordingObserver<>();
        bigQuery.createSubscription(Subscription.newBuilder().setName(BQ_SUB).setTopic("projects/p1/topics/topic1")
                .build(), created);

        RecordingObserver<Subscription> updated = new RecordingObserver<>();
        bigQuery.updateSubscription(UpdateSubscriptionRequest.newBuilder()
                .setSubscription(Subscription.newBuilder().setName(BQ_SUB).setBigqueryConfig(
                        table().setUseTopicSchema(true).setWriteMetadata(true)))
                .setUpdateMask(FieldMask.newBuilder().addPaths("bigquery_config")).build(), updated);

        assertNull(updated.error.get());
        assertEquals(Map.of("table", "p1.dataset.table", "useTopicSchema", true, "writeMetadata", true),
                service.getSubscription(BQ_SUB).getBigQueryConfig());
        BigQueryConfig config = updated.values.get(0).getBigqueryConfig();
        assertEquals("p1.dataset.table", config.getTable());
        assertTrue(config.getUseTopicSchema());
        assertEquals(BigQueryConfig.State.ACTIVE, config.getState());
        assertEquals(Subscription.State.ACTIVE, updated.values.get(0).getState());
    }

    @Test
    void checksOfABigQueryConfigAreInvalidArgumentOrNotFoundOverGrpc() {
        PubSubSubscriberController bigQuery = controllerWithBigQuery(BigQueryConfig.State.ACTIVE, null);

        RecordingObserver<Subscription> both = new RecordingObserver<>();
        bigQuery.createSubscription(bigQuerySubscription(table().setUseTopicSchema(true).setUseTableSchema(true)),
                both);
        RecordingObserver<Subscription> malformed = new RecordingObserver<>();
        bigQuery.createSubscription(bigQuerySubscription(BigQueryConfig.newBuilder().setTable("dataset.table")),
                malformed);
        RecordingObserver<Subscription> withPush = new RecordingObserver<>();
        bigQuery.createSubscription(bigQuerySubscription(table()).toBuilder().setPushConfig(pushed()).build(),
                withPush);

        assertInvalidArgument(both);
        assertInvalidArgument(malformed);
        assertRefused(withPush, "A subscription cannot have push config set with bigquery config configured.");

        PubSubSubscriberController missing = controllerWithBigQuery(BigQueryConfig.State.ACTIVE,
                GcpException.notFound("The BigQuery table or dataset specified cannot be found."));
        RecordingObserver<Subscription> notFound = new RecordingObserver<>();
        missing.createSubscription(bigQuerySubscription(table()), notFound);
        Status status = Status.fromThrowable(notFound.error.get());
        assertEquals(Status.Code.NOT_FOUND, status.getCode());
        assertEquals("The BigQuery table or dataset specified cannot be found.", status.getDescription());
    }

    @Test
    void modifyPushConfigWithAnEndpointOnABigQuerySubscriptionIsInvalidArgumentOverGrpc() {
        PubSubSubscriberController bigQuery = controllerWithBigQuery(BigQueryConfig.State.ACTIVE, null);
        bigQuery.createSubscription(bigQuerySubscription(table()), new RecordingObserver<>());

        RecordingObserver<Empty> modified = new RecordingObserver<>();
        bigQuery.modifyPushConfig(ModifyPushConfigRequest.newBuilder().setSubscription(BQ_SUB)
                .setPushConfig(pushed()).build(), modified);

        assertRefused(modified, "A subscription cannot have push config set with bigquery config configured.");
        assertFalse(service.getSubscription(BQ_SUB).hasPushEndpoint());
    }

    private static final String ONCE_SUB = "projects/p1/subscriptions/once";
    private static final String PUSH_WITH_EXACTLY_ONCE =
            "A subscription cannot have push config set with exactly once delivery configured.";
    private static final String BIGQUERY_WITH_EXACTLY_ONCE =
            "A subscription cannot have bigquery config set with exactly once delivery configured.";
    private static final String BACKOFF_OUT_OF_BOUNDS = "The value for minimum_backoff is out of bounds. You passed"
            + " 11m40s in the request, but the value must be between 0 and 10m.";
    private static final String RETENTION_OUT_OF_BOUNDS = "The value for message retention duration is out of"
            + " bounds. You passed 1s in the request, but the value must be between 10m and 744h.";

    private static Subscription.Builder exactlyOnce() {
        return Subscription.newBuilder().setEnableExactlyOnceDelivery(true);
    }

    private static PushConfig.Builder pushed() {
        return PushConfig.newBuilder().setPushEndpoint("http://127.0.0.1:1/hook");
    }

    private static PushConfig.Builder pushedWithoutAccountAndWithAnUnknownVersion() {
        return pushed().setOidcToken(PushConfig.OidcToken.getDefaultInstance()).putAttributes(VERSION, "v9");
    }

    private static BigQueryConfig.Builder table() {
        return BigQueryConfig.newBuilder().setTable("p1.dataset.table");
    }

    private static RetryPolicy.Builder backoffOfSevenHundredSeconds() {
        return RetryPolicy.newBuilder().setMinimumBackoff(Durations.fromSeconds(700));
    }

    private RecordingObserver<Subscription> createOnce(Subscription.Builder subscription) {
        RecordingObserver<Subscription> created = new RecordingObserver<>();
        if (subscription.getTopic().isEmpty()) {
            subscription.setTopic("projects/p1/topics/topic1");
        }
        controller.createSubscription(subscription.setName(ONCE_SUB).build(), created);
        return created;
    }

    private RecordingObserver<Subscription> updateOnce(Subscription.Builder subscription, String... paths) {
        RecordingObserver<Subscription> updated = new RecordingObserver<>();
        controller.updateSubscription(UpdateSubscriptionRequest.newBuilder()
                .setSubscription(subscription.setName(ONCE_SUB))
                .setUpdateMask(FieldMask.newBuilder().addAllPaths(List.of(paths))).build(), updated);
        return updated;
    }

    private RecordingObserver<Empty> modifyPushConfig(String subscription, PushConfig.Builder pushConfig) {
        RecordingObserver<Empty> modified = new RecordingObserver<>();
        controller.modifyPushConfig(ModifyPushConfigRequest.newBuilder()
                .setSubscription(subscription).setPushConfig(pushConfig).build(), modified);
        return modified;
    }

    @Test
    void pushOrBigQueryDeliveryWithExactlyOnceDeliveryIsRefusedOnCreate() {
        service.createTopic("projects/p1/topics/topic1");

        assertRefused(createOnce(exactlyOnce().setPushConfig(pushed())), PUSH_WITH_EXACTLY_ONCE);
        assertRefused(createOnce(exactlyOnce().setBigqueryConfig(table())), BIGQUERY_WITH_EXACTLY_ONCE);
        assertRefused(createOnce(exactlyOnce().setPushConfig(pushed()).setBigqueryConfig(table())),
                PUSH_WITH_EXACTLY_ONCE);
        // Before the filter, the OIDC account, the endpoint version and the lookup of the topic.
        assertRefused(createOnce(exactlyOnce().setTopic("projects/p1/topics/none").setFilter("bogus ::")
                .setPushConfig(pushedWithoutAccountAndWithAnUnknownVersion())), PUSH_WITH_EXACTLY_ONCE);
        // After the retention, the expiration policy and the retry policy.
        assertRefused(createOnce(exactlyOnce().setPushConfig(pushed())
                .setMessageRetentionDuration(Durations.fromSeconds(1))), RETENTION_OUT_OF_BOUNDS);
        assertRefused(createOnce(exactlyOnce().setPushConfig(pushed()).setExpirationPolicy(ttlSeconds(3600))),
                "The value for expiration duration is too small. You passed 1h in the request, but the minimum"
                        + " value is 24h.");
        assertRefused(createOnce(exactlyOnce().setPushConfig(pushed())
                .setRetryPolicy(backoffOfSevenHundredSeconds())), BACKOFF_OUT_OF_BOUNDS);
        assertThrows(GcpException.class, () -> service.getSubscription(ONCE_SUB));

        // Attributes alone make no push subscription.
        Subscription created = createOnce(exactlyOnce()
                .setPushConfig(PushConfig.newBuilder().putAttributes(VERSION, "v1"))).values.get(0);
        assertTrue(created.getEnableExactlyOnceDelivery());
        // Before the lookup of the name.
        assertRefused(createOnce(exactlyOnce().setPushConfig(pushed())), PUSH_WITH_EXACTLY_ONCE);
    }

    @Test
    void modifyPushConfigRefusesAnEndpointOnASubscriptionWithExactlyOnceDelivery() {
        service.createTopic("projects/p1/topics/topic1");
        createOnce(exactlyOnce());

        assertRefused(modifyPushConfig(ONCE_SUB, pushed()), PUSH_WITH_EXACTLY_ONCE);
        // Before the OIDC account and the endpoint version.
        assertRefused(modifyPushConfig(ONCE_SUB, pushedWithoutAccountAndWithAnUnknownVersion()),
                PUSH_WITH_EXACTLY_ONCE);
        assertFalse(service.getSubscription(ONCE_SUB).hasPushEndpoint());

        assertNull(modifyPushConfig(ONCE_SUB, PushConfig.newBuilder()).error.get());
        assertNull(modifyPushConfig(ONCE_SUB, PushConfig.newBuilder().putAttributes(VERSION, "v1")).error.get());
        assertEquals(Status.Code.NOT_FOUND, Status.fromThrowable(
                modifyPushConfig("projects/p1/subscriptions/none", pushed()).error.get()).getCode());
    }

    @Test
    void updateThatLeavesPushOrBigQueryDeliveryWithExactlyOnceDeliveryIsRefused() {
        service.createTopic("projects/p1/topics/topic1");
        createOnce(exactlyOnce());
        Subscription.Builder push = Subscription.newBuilder().setPushConfig(pushed());

        assertRefused(updateOnce(push.clone(), "push_config"), PUSH_WITH_EXACTLY_ONCE);
        assertRefused(updateOnce(push.clone(), "push_config.push_endpoint"), PUSH_WITH_EXACTLY_ONCE);
        assertRefused(updateOnce(Subscription.newBuilder().setBigqueryConfig(table()), "bigquery_config"),
                BIGQUERY_WITH_EXACTLY_ONCE);
        // Before the OIDC account and the endpoint version.
        assertRefused(updateOnce(Subscription.newBuilder()
                .setPushConfig(pushedWithoutAccountAndWithAnUnknownVersion()), "push_config"), PUSH_WITH_EXACTLY_ONCE);
        // After the retry policy and the retention.
        assertRefused(updateOnce(push.clone().setRetryPolicy(backoffOfSevenHundredSeconds()),
                "push_config", "retry_policy"), BACKOFF_OUT_OF_BOUNDS);
        assertRefused(updateOnce(push.clone().setMessageRetentionDuration(Durations.fromSeconds(1)),
                "push_config", "message_retention_duration"), RETENTION_OUT_OF_BOUNDS);
        assertFalse(service.getSubscription(ONCE_SUB).hasPushEndpoint());

        // A push config outside the mask is not read.
        assertNull(updateOnce(push.clone().putLabels("a", "b"), "labels").error.get());
        assertFalse(service.getSubscription(ONCE_SUB).hasPushEndpoint());

        // One request can turn exactly-once delivery off and set an endpoint, and the other way round.
        Subscription pushing = updateOnce(push.clone(), "enable_exactly_once_delivery", "push_config").values.get(0);
        assertFalse(pushing.getEnableExactlyOnceDelivery());
        assertEquals("http://127.0.0.1:1/hook", pushing.getPushConfig().getPushEndpoint());
        assertRefused(updateOnce(exactlyOnce(), "enable_exactly_once_delivery"), PUSH_WITH_EXACTLY_ONCE);
        assertRefused(updateOnce(exactlyOnce().setPushConfig(pushed()), "enable_exactly_once_delivery", "push_config"),
                PUSH_WITH_EXACTLY_ONCE);
        assertNull(updateOnce(Subscription.newBuilder(), "enable_exactly_once_delivery").error.get());
        Subscription pulling = updateOnce(exactlyOnce(), "enable_exactly_once_delivery", "push_config").values.get(0);
        assertTrue(pulling.getEnableExactlyOnceDelivery());
        assertTrue(pulling.getPushConfig().getPushEndpoint().isEmpty());
    }

    @Test
    void exactlyOnceDeliveryOutsideTheMaskIsNotReadWhenAnUpdateSetsAnEndpoint() {
        service.createTopic("projects/p1/topics/topic1");
        createOnce(Subscription.newBuilder());

        Subscription pushing = updateOnce(exactlyOnce().setPushConfig(pushed()), "push_config").values.get(0);

        assertFalse(pushing.getEnableExactlyOnceDelivery());
        assertEquals("http://127.0.0.1:1/hook", pushing.getPushConfig().getPushEndpoint());
    }

    @Test
    void exactlyOnceDeliveryIsRefusedOnASubscriptionThatDeliversToBigQuery() {
        service.createTopic("projects/p1/topics/topic1");
        createOnce(Subscription.newBuilder().setBigqueryConfig(table()));

        // Not probed on Pub/Sub, where a BigQuery subscription needs a real table.
        assertRefused(updateOnce(exactlyOnce(), "enable_exactly_once_delivery"), BIGQUERY_WITH_EXACTLY_ONCE);
        // A masked config that is sent keeps the subscription a BigQuery one.
        assertRefused(updateOnce(exactlyOnce().setBigqueryConfig(table()), "enable_exactly_once_delivery",
                "bigquery_config"), BIGQUERY_WITH_EXACTLY_ONCE);
        assertFalse(service.getSubscription(ONCE_SUB).isEnableExactlyOnceDelivery());
        assertNotNull(service.getSubscription(ONCE_SUB).getBigQueryConfig());
        // One that is masked and not sent clears it, as an update over REST does.
        assertNull(updateOnce(exactlyOnce(), "enable_exactly_once_delivery", "bigquery_config").error.get());
        assertTrue(service.getSubscription(ONCE_SUB).isEnableExactlyOnceDelivery());
        assertNull(service.getSubscription(ONCE_SUB).getBigQueryConfig());
    }

    private static String badAckDeadline(int seconds) {
        return "Invalid ack deadline given (ack_deadline=" + seconds + "). The ack deadline must be between 10 and"
                + " 600 seconds.";
    }

    private static Subscription.Builder ackDeadline(int seconds) {
        return Subscription.newBuilder().setAckDeadlineSeconds(seconds);
    }

    @Test
    void createRefusesAnAckDeadlineOutsideTenToSixHundredSeconds() {
        service.createTopic("projects/p1/topics/topic1");
        service.createTopic(DEAD_LETTER_TOPIC);

        for (int seconds : List.of(-1, 1, 9, 601, Integer.MAX_VALUE)) {
            assertRefused(createOnce(ackDeadline(seconds)), badAckDeadline(seconds));
        }
        // Before the filter.
        assertRefused(createOnce(ackDeadline(700).setFilter("bogus ::")), badAckDeadline(700));
        // After the dead letter policy and the lookup of the topic.
        assertRefused(createOnce(ackDeadline(5).setDeadLetterPolicy(deadLetterPolicy(DEAD_LETTER_TOPIC, 3))),
                tooFewAttempts(3));
        assertNotFound(createOnce(ackDeadline(700).setTopic("projects/p1/topics/none")),
                "Resource not found (resource=none).");
        // After the retry policy and the check of exactly-once delivery.
        assertRefused(createOnce(ackDeadline(5).setRetryPolicy(backoffOfSevenHundredSeconds())),
                BACKOFF_OUT_OF_BOUNDS);
        assertRefused(createOnce(ackDeadline(5).setEnableExactlyOnceDelivery(true).setPushConfig(pushed())),
                PUSH_WITH_EXACTLY_ONCE);
        assertThrows(GcpException.class, () -> service.getSubscription(ONCE_SUB));

        assertEquals(600, createOnce(ackDeadline(600)).values.get(0).getAckDeadlineSeconds());
        // After the lookup of the name.
        assertEquals(Status.Code.ALREADY_EXISTS,
                Status.fromThrowable(createOnce(ackDeadline(700)).error.get()).getCode());
        service.deleteSubscription(ONCE_SUB);
        assertEquals(10, createOnce(ackDeadline(10)).values.get(0).getAckDeadlineSeconds());
    }

    @Test
    void createStoresTenSecondsForASubscriptionThatNamesNoAckDeadline() {
        service.createTopic("projects/p1/topics/topic1");

        assertEquals(10, createOnce(Subscription.newBuilder()).values.get(0).getAckDeadlineSeconds());
        assertEquals(10, service.getSubscription(ONCE_SUB).getAckDeadlineSeconds());
    }

    @Test
    void updateRefusesAnAckDeadlineOutsideTenToSixHundredSeconds() {
        service.createTopic("projects/p1/topics/topic1");
        service.createTopic(DEAD_LETTER_TOPIC);
        createOnce(ackDeadline(45));

        for (int seconds : List.of(-1, 9, 601)) {
            assertRefused(updateOnce(ackDeadline(seconds), "ack_deadline_seconds"), badAckDeadline(seconds));
        }
        // Before the retention and the dead letter policy.
        assertRefused(updateOnce(ackDeadline(5).setMessageRetentionDuration(Durations.fromSeconds(1)),
                "ack_deadline_seconds", "message_retention_duration"), badAckDeadline(5));
        assertRefused(updateOnce(ackDeadline(5).setDeadLetterPolicy(deadLetterPolicy(DEAD_LETTER_TOPIC, 3)),
                "ack_deadline_seconds", "dead_letter_policy"), badAckDeadline(5));
        // After the retry policy, the lookup of the subscription and the paths of the mask.
        assertRefused(updateOnce(ackDeadline(5).setRetryPolicy(backoffOfSevenHundredSeconds()),
                "ack_deadline_seconds"), BACKOFF_OUT_OF_BOUNDS);
        RecordingObserver<Subscription> missing = new RecordingObserver<>();
        controller.updateSubscription(UpdateSubscriptionRequest.newBuilder()
                .setSubscription(ackDeadline(5).setName("projects/p1/subscriptions/none"))
                .setUpdateMask(FieldMask.newBuilder().addPaths("ack_deadline_seconds")).build(), missing);
        assertEquals(Status.Code.NOT_FOUND, Status.fromThrowable(missing.error.get()).getCode());
        assertRefused(updateOnce(ackDeadline(5), "ack_deadline_seconds", "dead_letter_policy.bogus"),
                unknownSubscriptionField("dead_letter_policy.bogus"));
        assertRefused(updateOnce(ackDeadline(5).setFilter("attributes:x"), "ack_deadline_seconds", "filter"),
                "Invalid update_mask provided in the UpdateSubscriptionRequest: the 'filter' field in the"
                        + " Subscription is not mutable.");
        assertEquals(45, service.getSubscription(ONCE_SUB).getAckDeadlineSeconds());

        // A deadline outside the mask is not read.
        Subscription labelled = updateOnce(ackDeadline(700).putLabels("team", "a"), "labels").values.get(0);
        assertEquals(Map.of("team", "a"), labelled.getLabelsMap());
        assertEquals(45, labelled.getAckDeadlineSeconds());
        assertEquals(600, updateOnce(ackDeadline(600), "ack_deadline_seconds").values.get(0).getAckDeadlineSeconds());
        assertEquals(10, updateOnce(ackDeadline(10), "ack_deadline_seconds").values.get(0).getAckDeadlineSeconds());
    }

    @Test
    void updateStoresTenSecondsForAnAckDeadlineThatTheMaskNamesAndTheRequestDoesNot() {
        service.createTopic("projects/p1/topics/topic1");
        createOnce(ackDeadline(45));

        Subscription updated = updateOnce(Subscription.newBuilder(), "ack_deadline_seconds").values.get(0);

        assertEquals(10, updated.getAckDeadlineSeconds());
        assertEquals(10, service.getSubscription(ONCE_SUB).getAckDeadlineSeconds());
    }

    @Test
    void defaultAckDeadlineFollowsTheExactlyOnceFlagOfTheRequest() {
        service.createTopic("projects/p1/topics/topic1");
        Subscription.Builder exactlyOnce = Subscription.newBuilder().setEnableExactlyOnceDelivery(true);

        assertEquals(60, createOnce(exactlyOnce).values.get(0).getAckDeadlineSeconds());
        assertEquals(10, ackDeadlineAfter(Subscription.newBuilder(), "ack_deadline_seconds"));
        assertEquals(10, ackDeadlineAfter(Subscription.newBuilder(), "enable_exactly_once_delivery"));
        assertFalse(service.getSubscription(ONCE_SUB).isEnableExactlyOnceDelivery());
        assertEquals(10, ackDeadlineAfter(exactlyOnce, "enable_exactly_once_delivery"));
        assertTrue(service.getSubscription(ONCE_SUB).isEnableExactlyOnceDelivery());
        assertEquals(60, ackDeadlineAfter(exactlyOnce, "ack_deadline_seconds"));
        assertEquals(30, ackDeadlineAfter(ackDeadline(30).setEnableExactlyOnceDelivery(true), "ack_deadline_seconds"));
        assertEquals(30, ackDeadlineAfter(Subscription.newBuilder(), "enable_exactly_once_delivery"));
        // The flag counts for the default without being in the mask, and is not stored then.
        assertEquals(60, ackDeadlineAfter(exactlyOnce, "ack_deadline_seconds"));
        assertFalse(service.getSubscription(ONCE_SUB).isEnableExactlyOnceDelivery());

        service.deleteSubscription(ONCE_SUB);
        assertEquals(20, createOnce(ackDeadline(20).setEnableExactlyOnceDelivery(true)).values.get(0)
                .getAckDeadlineSeconds());
    }

    private int ackDeadlineAfter(Subscription.Builder change, String path) {
        int answered = updateOnce(change.clone(), path).values.get(0).getAckDeadlineSeconds();
        assertEquals(answered, service.getSubscription(ONCE_SUB).getAckDeadlineSeconds());
        return answered;
    }

    private Subscription served(String name) {
        RecordingObserver<Subscription> read = new RecordingObserver<>();
        controller.getSubscription(GetSubscriptionRequest.newBuilder().setSubscription(name).build(), read);
        return read.values.get(0);
    }

    private static void assertActiveWithTopicRetention(Subscription subscription, long seconds) {
        assertEquals(Subscription.State.ACTIVE, subscription.getState());
        assertEquals(Durations.fromSeconds(seconds), subscription.getTopicMessageRetentionDuration());
    }

    @Test
    void subscriptionIsServedAsActiveWithTheRetentionItsTopicHasNow() {
        String topic = "projects/p1/topics/topic1";
        service.createTopic(topic, null, "600s");

        assertActiveWithTopicRetention(createOnce(Subscription.newBuilder()).values.get(0), 600);
        assertActiveWithTopicRetention(served(ONCE_SUB), 600);
        RecordingObserver<ListSubscriptionsResponse> listed = new RecordingObserver<>();
        controller.listSubscriptions(ListSubscriptionsRequest.newBuilder().setProject("projects/p1").build(), listed);
        assertActiveWithTopicRetention(listed.values.get(0).getSubscriptions(0), 600);
        assertActiveWithTopicRetention(
                updateOnce(Subscription.newBuilder().putLabels("team", "a"), "labels").values.get(0), 600);

        service.updateTopic(topic, null, "1200s", null, List.of("message_retention_duration"));
        assertActiveWithTopicRetention(served(ONCE_SUB), 1200);

        service.updateTopic(topic, null, null, null, List.of("message_retention_duration"));
        assertEquals(Subscription.State.ACTIVE, served(ONCE_SUB).getState());
        assertFalse(served(ONCE_SUB).hasTopicMessageRetentionDuration());
    }

    @Test
    void subscriptionOfATopicWithoutRetentionIsServedWithoutATopicRetention() {
        service.createTopic("projects/p1/topics/topic1");

        Subscription created = createOnce(Subscription.newBuilder()).values.get(0);

        assertEquals(Subscription.State.ACTIVE, created.getState());
        assertFalse(created.hasTopicMessageRetentionDuration());
    }

    @Test
    void subscriptionOfATopicWhoseStoredRetentionIsNotADurationIsServedWithoutATopicRetention() {
        service.createTopic("projects/p1/topics/topic1", null, "soon");

        Subscription created = createOnce(Subscription.newBuilder()).values.get(0);

        assertEquals(Subscription.State.ACTIVE, created.getState());
        assertFalse(created.hasTopicMessageRetentionDuration());
        assertFalse(served(ONCE_SUB).hasTopicMessageRetentionDuration());
    }

    @Test
    void badLabelIsRefusedBeforeTheOtherChecksOfACreateOverGrpc() {
        RecordingObserver<Subscription> created = new RecordingObserver<>();
        controller.createSubscription(Subscription.newBuilder().setName(ONCE_SUB).setTopic("projects/p1/topics/topic1")
                .putLabels("", "a").setMessageRetentionDuration(Durations.fromSeconds(1))
                .setExpirationPolicy(ExpirationPolicy.newBuilder().setTtl(Durations.fromSeconds(60)))
                .build(), created);

        assertInvalidArgument("You have passed an invalid argument to the service (argument=Invalid labels: Invalid"
                + " field \"labels\"; key is empty).", created);
    }

    @Test
    void maskOfOneBackoffKeepsTheOtherOverGrpc() {
        service.createTopic("projects/p1/topics/topic1");
        createOnce(Subscription.newBuilder().setRetryPolicy(retryPolicy(20, 100)));
        Subscription.Builder change = Subscription.newBuilder().setRetryPolicy(retryPolicy(30, 200));

        assertNull(updateOnce(change, "retry_policy.minimum_backoff").error.get());
        assertEquals(retryPolicy(30, 100), served(ONCE_SUB).getRetryPolicy());

        assertNull(updateOnce(Subscription.newBuilder(), "retry_policy.maximum_backoff").error.get());
        assertEquals(retryPolicy(30, 600), served(ONCE_SUB).getRetryPolicy());

        assertNull(updateOnce(change, "retry_policy").error.get());
        assertEquals(retryPolicy(30, 200), served(ONCE_SUB).getRetryPolicy());

        assertNull(updateOnce(Subscription.newBuilder(), "retry_policy").error.get());
        assertFalse(served(ONCE_SUB).hasRetryPolicy());
    }

    private static RetryPolicy retryPolicy(int minimumSeconds, int maximumSeconds) {
        return RetryPolicy.newBuilder().setMinimumBackoff(Durations.fromSeconds(minimumSeconds))
                .setMaximumBackoff(Durations.fromSeconds(maximumSeconds)).build();
    }

    @Test
    void updateMaskIsReadAsProtoFieldPathsAndCheckedBeforeTheValuesOverGrpc() {
        service.createTopic("projects/p1/topics/topic1");
        createOnce(Subscription.newBuilder());
        String invalid = "Invalid update_mask provided in the UpdateSubscriptionRequest: ";
        Subscription.Builder change = Subscription.newBuilder().setAckDeadlineSeconds(700).putLabels("team", "a");

        assertInvalidArgument(invalid + "'ackDeadlineSeconds' is not a known Subscription field. Note that field paths"
                + " must be of the form 'push_config' rather than 'pushConfig'.",
                updateOnce(change, "labels", "ackDeadlineSeconds"));
        assertInvalidArgument(invalid + "the 'topic' field in the Subscription is not mutable.",
                updateOnce(change, "ack_deadline_seconds", "topic"));
        assertInvalidArgument("The update_mask in the UpdateSubscriptionRequest must be set, and must contain a"
                + " non-empty paths list.", updateOnce(change));
        assertEquals(10, served(ONCE_SUB).getAckDeadlineSeconds());
        assertEquals(0, served(ONCE_SUB).getLabelsCount());
    }

    @Test
    void snapshotUpdateChangesOnlyTheLabelsOverGrpc() {
        service.createTopic("projects/p1/topics/topic1");
        createOnce(Subscription.newBuilder());
        String name = "projects/p1/snapshots/kept";
        String expireTime = service.createSnapshot(name, ONCE_SUB, null).getExpireTime();
        String invalid = "Invalid update_mask provided in the UpdateSnapshotRequest: ";

        assertInvalidArgument("The update_mask in the UpdateSnapshotRequest must be set, and must contain a non-empty"
                + " paths list.", updateSnapshot(name));
        assertInvalidArgument(invalid + "the 'expire_time' field in the Snapshot is not mutable.",
                updateSnapshot(name, "labels", "expire_time"));
        assertInvalidArgument(invalid + "'expireTime' is not a known Snapshot field. Note that field paths must be of"
                + " the form 'push_config' rather than 'pushConfig'.", updateSnapshot(name, "labels", "expireTime"));
        // Pub/Sub accepts a path below the field and stores nothing for it.
        assertNull(updateSnapshot(name, "expire_time.seconds").error.get());
        assertNull(service.getSnapshot(name).getLabels());

        assertNull(updateSnapshot(name, "labels").error.get());
        assertEquals(Map.of("team", "a"), service.getSnapshot(name).getLabels());
        assertEquals(expireTime, service.getSnapshot(name).getExpireTime());
    }

    private RecordingObserver<Snapshot> updateSnapshot(String name, String... paths) {
        RecordingObserver<Snapshot> updated = new RecordingObserver<>();
        controller.updateSnapshot(UpdateSnapshotRequest.newBuilder()
                .setSnapshot(Snapshot.newBuilder().setName(name).putLabels("team", "a")
                        .setExpireTime(Timestamp.newBuilder().setSeconds(4_000_000_000L)))
                .setUpdateMask(FieldMask.newBuilder().addAllPaths(List.of(paths))).build(), updated);
        return updated;
    }

    @Test
    void streamingPullOnADetachedSubscriptionIsRefused() {
        service.createTopic("projects/p1/topics/topic1");
        createOnce(Subscription.newBuilder());
        service.detachSubscription(ONCE_SUB);

        RecordingObserver<StreamingPullResponse> responses = new RecordingObserver<>();
        controller.streamingPull(responses).onNext(StreamingPullRequest.newBuilder().setSubscription(ONCE_SUB)
                .setStreamAckDeadlineSeconds(10).build());

        Status refused = Status.fromThrowable(responses.error.get());
        assertEquals(Status.Code.FAILED_PRECONDITION, refused.getCode());
        assertEquals("This method is not supported on detached subscriptions.", refused.getDescription());
    }

    @Test
    void subscriptionLosesTheTopicRetentionWhenItsTopicIsDeletedAndKeepsItWhenDetached() {
        String topic = "projects/p1/topics/topic1";
        service.createTopic(topic, null, "600s");
        createOnce(Subscription.newBuilder());

        service.detachSubscription(ONCE_SUB);
        assertActiveWithTopicRetention(served(ONCE_SUB), 600);

        service.deleteTopic(topic);
        assertEquals(Subscription.State.ACTIVE, served(ONCE_SUB).getState());
        assertFalse(served(ONCE_SUB).hasTopicMessageRetentionDuration());
    }

    @Test
    void createSnapshotOverGrpcWithoutANameAnswersTheNameItGave() {
        service.createTopic("projects/p1/topics/topic1");
        createOnce(Subscription.newBuilder());

        RecordingObserver<Snapshot> created = new RecordingObserver<>();
        controller.createSnapshot(CreateSnapshotRequest.newBuilder()
                .setSubscription(ONCE_SUB).putLabels("team", "a").build(), created);

        Snapshot snapshot = created.values.get(0);
        assertTrue(snapshot.getName().matches("projects/p1/snapshots/once-[0-9a-f]{16}"), snapshot.getName());
        assertEquals("projects/p1/topics/topic1", snapshot.getTopic());
        assertEquals(Map.of("team", "a"), snapshot.getLabelsMap());
        RecordingObserver<Snapshot> read = new RecordingObserver<>();
        controller.getSnapshot(GetSnapshotRequest.newBuilder().setSnapshot(snapshot.getName()).build(), read);
        assertEquals(snapshot, read.values.get(0));

        RecordingObserver<Snapshot> missing = new RecordingObserver<>();
        controller.createSnapshot(CreateSnapshotRequest.newBuilder()
                .setSubscription("projects/p1/subscriptions/none").build(), missing);
        assertNotFound(missing, "Resource not found (resource=none).");
    }

    @Test
    void subscriptionAndSnapshotOfADeletedTopicAreServedWithTheDeletedTopicName() {
        String topic = "projects/p1/topics/topic1";
        String snapshot = "projects/p1/snapshots/kept";
        service.createTopic(topic, null, "600s");
        createOnce(Subscription.newBuilder());
        service.createSnapshot(snapshot, ONCE_SUB, null);

        service.deleteTopic(topic);
        // A topic with the same name is another topic.
        service.createTopic(topic, null, "600s");

        assertEquals("_deleted-topic_", served(ONCE_SUB).getTopic());
        assertFalse(served(ONCE_SUB).hasTopicMessageRetentionDuration());
        RecordingObserver<ListSubscriptionsResponse> subscriptions = new RecordingObserver<>();
        controller.listSubscriptions(
                ListSubscriptionsRequest.newBuilder().setProject("projects/p1").build(), subscriptions);
        assertEquals("_deleted-topic_", subscriptions.values.get(0).getSubscriptions(0).getTopic());
        assertEquals("_deleted-topic_",
                updateOnce(Subscription.newBuilder().putLabels("team", "a"), "labels").values.get(0).getTopic());
        RecordingObserver<Snapshot> read = new RecordingObserver<>();
        controller.getSnapshot(GetSnapshotRequest.newBuilder().setSnapshot(snapshot).build(), read);
        assertEquals("_deleted-topic_", read.values.get(0).getTopic());
        RecordingObserver<ListSnapshotsResponse> snapshots = new RecordingObserver<>();
        controller.listSnapshots(ListSnapshotsRequest.newBuilder().setProject("projects/p1").build(), snapshots);
        assertEquals("_deleted-topic_", snapshots.values.get(0).getSnapshots(0).getTopic());

        RecordingObserver<Snapshot> refused = new RecordingObserver<>();
        controller.createSnapshot(CreateSnapshotRequest.newBuilder()
                .setName("projects/p1/snapshots/late").setSubscription(ONCE_SUB).build(), refused);
        Status status = Status.fromThrowable(refused.error.get());
        assertEquals(Status.Code.FAILED_PRECONDITION, status.getCode());
        assertEquals("The operation could not be completed because the requested subscription is attached to a"
                + " deleted topic.", status.getDescription());
    }

    private static final String DEAD_LETTER_TOPIC = "projects/p1/topics/dlq";
    private static final String ATTEMPTS_PATH = "dead_letter_policy.max_delivery_attempts";
    private static final String DEAD_LETTER_TOPIC_PATH = "dead_letter_policy.dead_letter_topic";

    private static Subscription.Builder deadLettering(String topic, int maxDeliveryAttempts) {
        return Subscription.newBuilder().setDeadLetterPolicy(deadLetterPolicy(topic, maxDeliveryAttempts));
    }

    private static DeadLetterPolicy.Builder deadLetterPolicy(String topic, int maxDeliveryAttempts) {
        return DeadLetterPolicy.newBuilder().setDeadLetterTopic(topic).setMaxDeliveryAttempts(maxDeliveryAttempts);
    }

    private static String tooFewAttempts(int attempts) {
        return "The value for max_delivery_attempts is too small. You passed " + attempts
                + " in the request, but the minimum value is 5.";
    }

    private static String tooManyAttempts(int attempts) {
        return "The value for max_delivery_attempts is too large. You passed " + attempts
                + " in the request, but the maximum value is 100.";
    }

    private static String badDeadLetterTopic(String name) {
        return "Invalid resource name given (dead_letter_topic=" + name + "). Refer to"
                + " https://cloud.google.com/pubsub/docs/pubsub-basics#resource_names for more information.";
    }

    private static String unknownSubscriptionField(String path) {
        return "Invalid update_mask provided in the UpdateSubscriptionRequest: '" + path + "' is not a known"
                + " Subscription field. Note that field paths must be of the form 'push_config' rather than"
                + " 'pushConfig'.";
    }

    @Test
    void badResourceNameIsRefusedBeforeTheOtherChecksOverGrpc() {
        String refused = "Invalid resource name given (name=%s). Refer to"
                + " https://cloud.google.com/pubsub/docs/pubsub-basics#resource_names for more information.";
        RecordingObserver<Topic> topic = new RecordingObserver<>();
        new PubSubPublisherController(service).createTopic(Topic.newBuilder().setName("projects/p1/topics/ab")
                .putLabels("BAD", "x").build(), topic);
        assertRefused(topic, refused.formatted("projects/p1/topics/ab"));

        Subscription request = Subscription.newBuilder().setName("projects/p1/subscriptions/ab")
                .setTopic("projects/p1/topics/missing").putLabels("BAD", "x").build();
        RecordingObserver<Subscription> subscription = new RecordingObserver<>();
        controller.createSubscription(request, subscription);
        assertRefused(subscription, refused.formatted("projects/p1/subscriptions/ab"));

        RecordingObserver<Subscription> badTopic = new RecordingObserver<>();
        controller.createSubscription(request.toBuilder().setTopic("bad").build(), badTopic);
        assertRefused(badTopic, refused.formatted("bad"));
    }

    @Test
    void firstStreamRequestWithoutASubscriptionEndsTheStream() {
        service.createTopic("projects/p1/topics/topic1");
        service.createSubscription("", "projects/p1/topics/topic1", 10);
        RecordingObserver<StreamingPullResponse> responses = new RecordingObserver<>();
        controller.streamingPull(responses).onNext(
                StreamingPullRequest.newBuilder().setStreamAckDeadlineSeconds(10).build());

        assertRefused(responses, "Invalid resource name given (name=). Refer to"
                + " https://cloud.google.com/pubsub/docs/pubsub-basics#resource_names for more information.");
    }

    private static void assertNotFound(RecordingObserver<?> observer, String description) {
        Status status = Status.fromThrowable(observer.error.get());
        assertEquals(Status.Code.NOT_FOUND, status.getCode());
        assertEquals(description, status.getDescription());
    }

    @Test
    void deadLetterPolicyWithABadTopicOrAttemptsOutOfRangeIsRefusedOnCreate() {
        service.createTopic("projects/p1/topics/topic1");
        service.createTopic(DEAD_LETTER_TOPIC);

        for (int attempts : List.of(-1, 1, 4)) {
            assertRefused(createOnce(deadLettering(DEAD_LETTER_TOPIC, attempts)), tooFewAttempts(attempts));
        }
        assertRefused(createOnce(deadLettering(DEAD_LETTER_TOPIC, 101)), tooManyAttempts(101));
        // A policy without a topic.
        assertRefused(createOnce(Subscription.newBuilder().setDeadLetterPolicy(DeadLetterPolicy.getDefaultInstance())),
                badDeadLetterTopic(""));
        assertRefused(createOnce(deadLettering("", 7)), badDeadLetterTopic(""));
        // The name before the attempts, and the attempts before the lookup of the dead letter topic.
        assertRefused(createOnce(deadLettering("bad", 3)), badDeadLetterTopic("bad"));
        assertRefused(createOnce(deadLettering("projects/p1/topics/none", 3)), tooFewAttempts(3));
        assertNotFound(createOnce(deadLettering("projects/p1/topics/none", 5)),
                "Resource not found (resource=none).");
        // Before the filter, the OIDC account and the lookup of the topic.
        assertRefused(createOnce(deadLettering(DEAD_LETTER_TOPIC, 3).setTopic("projects/p1/topics/none")
                .setFilter("bogus ::").setPushConfig(pushed().setOidcToken(PushConfig.OidcToken.getDefaultInstance()))),
                tooFewAttempts(3));
        assertNotFound(createOnce(deadLettering("projects/p1/topics/none", 5).setTopic("projects/p1/topics/gone")),
                "Resource not found (resource=none).");
        // After the retry policy and the check of exactly-once delivery.
        assertRefused(createOnce(deadLettering(DEAD_LETTER_TOPIC, 3).setRetryPolicy(backoffOfSevenHundredSeconds())),
                BACKOFF_OUT_OF_BOUNDS);
        assertRefused(createOnce(deadLettering(DEAD_LETTER_TOPIC, 3).setEnableExactlyOnceDelivery(true)
                .setPushConfig(pushed())), PUSH_WITH_EXACTLY_ONCE);
        assertThrows(GcpException.class, () -> service.getSubscription(ONCE_SUB));

        Subscription created = createOnce(deadLettering(DEAD_LETTER_TOPIC, 100)).values.get(0);
        assertEquals(deadLetterPolicy(DEAD_LETTER_TOPIC, 100).build(), created.getDeadLetterPolicy());
        // Before the lookup of the name.
        assertRefused(createOnce(deadLettering(DEAD_LETTER_TOPIC, 3)), tooFewAttempts(3));
        assertNotFound(createOnce(deadLettering("projects/p1/topics/none", 5)),
                "Resource not found (resource=none).");
    }

    @Test
    void createStoresFiveAttemptsForADeadLetterPolicyThatNamesNone() {
        service.createTopic("projects/p1/topics/topic1");
        service.createTopic(DEAD_LETTER_TOPIC);

        Subscription created = createOnce(deadLettering(DEAD_LETTER_TOPIC, 0)).values.get(0);

        assertEquals(deadLetterPolicy(DEAD_LETTER_TOPIC, 5).build(), created.getDeadLetterPolicy());
    }

    @Test
    void updateRefusesADeadLetterPolicyWithABadTopicOrAttemptsOutOfRange() {
        service.createTopic("projects/p1/topics/topic1");
        service.createTopic(DEAD_LETTER_TOPIC);
        createOnce(Subscription.newBuilder());

        assertRefused(updateOnce(deadLettering(DEAD_LETTER_TOPIC, 3), "dead_letter_policy"), tooFewAttempts(3));
        assertRefused(updateOnce(deadLettering(DEAD_LETTER_TOPIC, 101), "dead_letter_policy"), tooManyAttempts(101));
        assertRefused(updateOnce(Subscription.newBuilder()
                .setDeadLetterPolicy(DeadLetterPolicy.getDefaultInstance()), "dead_letter_policy"),
                badDeadLetterTopic(""));
        assertRefused(updateOnce(deadLettering("bad", 3), "dead_letter_policy"), badDeadLetterTopic("bad"));
        assertRefused(updateOnce(deadLettering("projects/p1/topics/none", 3), "dead_letter_policy"),
                tooFewAttempts(3));
        assertNotFound(updateOnce(deadLettering("projects/p1/topics/none", 5), "dead_letter_policy"),
                "Resource not found (resource=none).");
        // The attempts alone leave a policy without a topic.
        assertRefused(updateOnce(deadLettering("", 7), ATTEMPTS_PATH), badDeadLetterTopic(""));
        assertRefused(updateOnce(deadLettering(DEAD_LETTER_TOPIC, 7), "dead_letter_policy.bogus"),
                unknownSubscriptionField("dead_letter_policy.bogus"));
        // Over gRPC a path in JSON spelling names no field.
        assertRefused(updateOnce(deadLettering(DEAD_LETTER_TOPIC, 7), "deadLetterPolicy"),
                unknownSubscriptionField("deadLetterPolicy"));
        // Before the OIDC account.
        assertRefused(updateOnce(deadLettering(DEAD_LETTER_TOPIC, 3)
                .setPushConfig(pushed().setOidcToken(PushConfig.OidcToken.getDefaultInstance())),
                "dead_letter_policy", "push_config"), tooFewAttempts(3));
        // After the retry policy and the lookup of the subscription.
        assertRefused(updateOnce(deadLettering(DEAD_LETTER_TOPIC, 3).setRetryPolicy(backoffOfSevenHundredSeconds()),
                "dead_letter_policy"), BACKOFF_OUT_OF_BOUNDS);
        RecordingObserver<Subscription> missing = new RecordingObserver<>();
        controller.updateSubscription(UpdateSubscriptionRequest.newBuilder()
                .setSubscription(deadLettering(DEAD_LETTER_TOPIC, 3).setName("projects/p1/subscriptions/none"))
                .setUpdateMask(FieldMask.newBuilder().addPaths("dead_letter_policy")).build(), missing);
        assertEquals(Status.Code.NOT_FOUND, Status.fromThrowable(missing.error.get()).getCode());
        assertNull(service.getSubscription(ONCE_SUB).getDeadLetterTopic());
        assertNull(service.getSubscription(ONCE_SUB).getPushEndpoint());

        // A policy outside the mask is not read.
        Subscription labelled = updateOnce(deadLettering("bad", 3).putLabels("team", "a"), "labels").values.get(0);
        assertEquals(Map.of("team", "a"), labelled.getLabelsMap());
        assertFalse(labelled.hasDeadLetterPolicy());
    }

    @Test
    void updateAfterTheCheckOfExactlyOnceDeliveryChecksTheDeadLetterPolicy() {
        service.createTopic("projects/p1/topics/topic1");
        service.createTopic(DEAD_LETTER_TOPIC);
        createOnce(exactlyOnce());

        assertRefused(updateOnce(deadLettering(DEAD_LETTER_TOPIC, 3).setPushConfig(pushed()),
                "dead_letter_policy", "push_config"), PUSH_WITH_EXACTLY_ONCE);
    }

    @Test
    void updateChangesTheFieldOfTheDeadLetterPolicyThatAChildPathNames() {
        service.createTopic("projects/p1/topics/topic1");
        service.createTopic(DEAD_LETTER_TOPIC);
        service.createTopic("projects/p1/topics/other");
        createOnce(Subscription.newBuilder());

        // The topic alone gives a policy with the default attempts.
        Subscription updated = updateOnce(deadLettering(DEAD_LETTER_TOPIC, 50), DEAD_LETTER_TOPIC_PATH).values.get(0);
        assertEquals(deadLetterPolicy(DEAD_LETTER_TOPIC, 5).build(), updated.getDeadLetterPolicy());

        assertRefused(updateOnce(deadLettering("", 3), ATTEMPTS_PATH), tooFewAttempts(3));
        assertRefused(updateOnce(deadLettering("", 101), ATTEMPTS_PATH), tooManyAttempts(101));
        updated = updateOnce(deadLettering("projects/p1/topics/other", 9), ATTEMPTS_PATH).values.get(0);
        assertEquals(deadLetterPolicy(DEAD_LETTER_TOPIC, 9).build(), updated.getDeadLetterPolicy());

        assertRefused(updateOnce(Subscription.newBuilder(), DEAD_LETTER_TOPIC_PATH), badDeadLetterTopic(""));
        assertRefused(updateOnce(deadLettering("bad", 50), DEAD_LETTER_TOPIC_PATH), badDeadLetterTopic("bad"));
        assertNotFound(updateOnce(deadLettering("projects/p1/topics/none", 50), DEAD_LETTER_TOPIC_PATH),
                "Resource not found (resource=none).");
        updated = updateOnce(deadLettering("projects/p1/topics/other", 50), DEAD_LETTER_TOPIC_PATH).values.get(0);
        assertEquals(deadLetterPolicy("projects/p1/topics/other", 9).build(), updated.getDeadLetterPolicy());

        updated = updateOnce(deadLettering(DEAD_LETTER_TOPIC, 14), ATTEMPTS_PATH, DEAD_LETTER_TOPIC_PATH)
                .values.get(0);
        assertEquals(deadLetterPolicy(DEAD_LETTER_TOPIC, 14).build(), updated.getDeadLetterPolicy());
        // Over gRPC a path in JSON spelling names no field, and the policy stays.
        for (String path : List.of("deadLetterPolicy", "deadLetterPolicy.maxDeliveryAttempts",
                "dead_letter_policy.maxDeliveryAttempts", "deadLetterPolicy.bogus")) {
            assertRefused(updateOnce(deadLettering("projects/p1/topics/other", 30), "labels", path),
                    unknownSubscriptionField(path));
        }
        assertEquals(DEAD_LETTER_TOPIC, service.getSubscription(ONCE_SUB).getDeadLetterTopic());
        assertEquals(14, service.getSubscription(ONCE_SUB).getMaxDeliveryAttempts());
        // A request without a policy has zero attempts, which stand for the default.
        updated = updateOnce(Subscription.newBuilder(), ATTEMPTS_PATH).values.get(0);
        assertEquals(deadLetterPolicy(DEAD_LETTER_TOPIC, 5).build(), updated.getDeadLetterPolicy());

        updated = updateOnce(deadLettering(DEAD_LETTER_TOPIC, 0), "dead_letter_policy").values.get(0);
        assertEquals(deadLetterPolicy(DEAD_LETTER_TOPIC, 5).build(), updated.getDeadLetterPolicy());
        updated = updateOnce(deadLettering(DEAD_LETTER_TOPIC, 100), "dead_letter_policy").values.get(0);
        assertEquals(deadLetterPolicy(DEAD_LETTER_TOPIC, 100).build(), updated.getDeadLetterPolicy());
        // The whole policy wins over a child path, and without a policy in the request it goes.
        updated = updateOnce(Subscription.newBuilder(), ATTEMPTS_PATH, "dead_letter_policy").values.get(0);
        assertFalse(updated.hasDeadLetterPolicy());
        assertNull(service.getSubscription(ONCE_SUB).getDeadLetterTopic());
        // The attempts went with the policy.
        updated = updateOnce(deadLettering(DEAD_LETTER_TOPIC, 50), DEAD_LETTER_TOPIC_PATH).values.get(0);
        assertEquals(deadLetterPolicy(DEAD_LETTER_TOPIC, 5).build(), updated.getDeadLetterPolicy());
    }

    private static final class RecordingObserver<T> implements StreamObserver<T> {
        private final List<T> values = new CopyOnWriteArrayList<>();
        private final AtomicReference<Throwable> error = new AtomicReference<>();

        @Override
        public void onNext(T value) {
            values.add(value);
        }

        @Override
        public void onError(Throwable t) {
            error.set(t);
        }

        @Override
        public void onCompleted() {}

        private boolean awaitValue() throws InterruptedException {
            return awaitValues(1);
        }

        /**
         * True when fewer than {@code count} responses arrived. Stream delivery runs on the thread that publishes,
         * nacks or expires leases, so anything due has already arrived; the short window only guards against a
         * delivery that turned asynchronous.
         */
        private boolean staysBelow(int count) throws InterruptedException {
            Thread.sleep(100);
            return values.size() < count;
        }

        private boolean awaitValues(int count) throws InterruptedException {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(1);
            while (values.size() < count) {
                if (System.nanoTime() >= deadline) {
                    return false;
                }
                Thread.sleep(10);
            }
            return true;
        }
    }
}
