package io.floci.gcp.services.pubsub;

import com.google.protobuf.ByteString;
import com.google.protobuf.FieldMask;
import com.google.protobuf.Timestamp;
import com.google.protobuf.util.Durations;
import com.google.pubsub.v1.BigQueryConfig;
import com.google.pubsub.v1.ListTopicSnapshotsRequest;
import com.google.pubsub.v1.ListTopicSnapshotsResponse;
import com.google.pubsub.v1.PubsubMessage;
import com.google.pubsub.v1.PushConfig;
import com.google.pubsub.v1.ReceivedMessage;
import com.google.pubsub.v1.RetryPolicy;
import com.google.pubsub.v1.Subscription;
import com.google.pubsub.v1.Topic;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpServer;
import io.floci.core.json.CoreJackson;
import io.floci.core.storage.InMemoryStorage;
import io.floci.gcp.core.common.GcpException;
import io.floci.gcp.services.iam.IamService;
import io.floci.gcp.services.iam.IamServices;
import io.floci.gcp.services.iam.model.StoredPolicy;
import io.floci.gcp.services.iamcredentials.IamCredentialsService;
import io.floci.gcp.services.iamcredentials.IamCredentialsServices;
import io.floci.gcp.services.pubsub.model.StoredSnapshot;
import io.floci.gcp.services.pubsub.model.StoredSubscription;
import io.floci.gcp.services.pubsub.model.StoredTopic;
import io.floci.gcp.testing.ThreadStates;
import io.grpc.stub.StreamObserver;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

class PubSubServiceTest {

    private PubSubService service;
    private IamService iamService;
    private InMemoryStorage<String, StoredTopic> topicStore;
    private InMemoryStorage<String, StoredSubscription> subStore;
    private InMemoryStorage<String, StoredSnapshot> snapshotStore;
    private MutableClock clock;
    /** Push retries really fire after this, whatever delay the service asked for, so retry tests run fast. */
    private static final Duration PUSH_RETRY_DELAY = Duration.ofMillis(50);
    private static final long NO_RETRY_WAIT_MS = 5 * PUSH_RETRY_DELAY.toMillis();
    private static final Duration PUSH_TIMEOUT = Duration.ofSeconds(10);
    private RecordingRetryExecutor retryExecutor;

    /** Records the delay each push retry was scheduled with, then fires it after {@link #PUSH_RETRY_DELAY}. */
    private static final class RecordingRetryExecutor extends ScheduledThreadPoolExecutor {
        final List<Duration> delays = Collections.synchronizedList(new ArrayList<>());

        RecordingRetryExecutor() {
            super(1);
        }

        @Override
        public ScheduledFuture<?> schedule(Runnable command, long delay, TimeUnit unit) {
            delays.add(Duration.of(delay, unit.toChronoUnit()));
            return super.schedule(command, PUSH_RETRY_DELAY.toMillis(), TimeUnit.MILLISECONDS);
        }
    }

    @BeforeEach
    void setUp() {
        topicStore = new InMemoryStorage<>();
        subStore = new InMemoryStorage<>();
        snapshotStore = new InMemoryStorage<>();
        iamService = IamServices.inMemory();
        clock = new MutableClock(Instant.parse("2026-01-01T00:00:00Z"));
        service = newService(PUSH_TIMEOUT);
    }

    private PubSubService newService(Duration pushTimeout) {
        retryExecutor = new RecordingRetryExecutor();
        return new PubSubService(
                topicStore,
                subStore,
                snapshotStore,
                iamService,
                clock,
                retryExecutor,
                pushTimeout);
    }

    @AfterEach
    void tearDown() {
        service.shutdownExecutors();
    }

    @Test
    void createTopicStoredAndRetrievable() {
        service.createTopic("projects/p1/topics/topic1");

        StoredTopic topic = service.getTopic("projects/p1/topics/topic1");
        assertEquals("projects/p1/topics/topic1", topic.getName());
    }

    @Test
    void badResourceNameIsRefusedByEveryMethod() {
        service.createTopic(TOPIC);
        service.createSubscription(SUB, TOPIC, 10);
        String topic = "projects/p1/topics/ab";
        String sub = "projects/p1/subscriptions/ab";
        String snapshot = "projects/p1/snapshots/ab";
        Map<String, String> badLabels = Map.of("BAD", "x");
        FieldMask noMask = FieldMask.getDefaultInstance();

        assertBadName(topic, () -> service.createTopic(topic, badLabels, "1s"));
        assertBadName(topic, () -> service.getTopic(topic));
        assertBadName(topic, () -> service.updateTopic(topic, badLabels, null, null, List.of()));
        assertBadName(topic, () -> service.updateTopic(topic,
                Topic.newBuilder().putAllLabels(badLabels).build(), noMask));
        assertBadName(topic, () -> service.deleteTopic(topic));
        assertBadName(topic, () -> service.publishRequest(topic, List.of()));
        assertBadName(topic, () -> service.listTopicSubscriptions(topic));
        assertBadName(topic, () -> service.listTopicSnapshots(topic));

        assertBadName(sub, () -> service.createSubscription(sub, "projects/p1/topics/missing", 1));
        assertBadName(topic, () -> service.createSubscription(sub, topic, 1));
        assertBadName(sub, () -> service.getSubscription(sub));
        assertBadName(sub, () -> service.updateSubscription(
                Subscription.newBuilder().setName(sub).putAllLabels(badLabels).build(), noMask));
        assertBadName(sub, () -> service.updateSubscription(sub, 0, badLabels, null, null, null, null, null, null, null,
                null, null, null, null, null, null, List.of()));
        assertBadName(sub, () -> service.deleteSubscription(sub));
        assertBadName(sub, () -> service.detachSubscription(sub));
        assertBadName(sub, () -> service.modifyPushConfig(sub, "", null));
        assertBadName(sub, () -> service.pull(sub, 0));
        assertBadName(sub, () -> service.acknowledge(sub, List.of()));
        assertBadName(sub, () -> service.modifyAckDeadline(sub, List.of(), 9999));
        assertBadName(sub, () -> service.seek(sub, null, null));

        assertBadName(sub, () -> service.createSnapshot(snapshot, sub, badLabels));
        assertBadName(snapshot, () -> service.createSnapshot(snapshot, SUB, badLabels));
        assertBadName(snapshot, () -> service.getSnapshot(snapshot));
        assertBadName(snapshot, () -> service.updateSnapshot(snapshot, badLabels, List.of()));
        assertBadName(snapshot, () -> service.deleteSnapshot(snapshot));

        assertEquals(1, service.listTopics("p1").size());
        assertEquals(1, service.listSubscriptions("p1").size());
        assertTrue(service.listSnapshots("p1").isEmpty());
    }

    @Test
    void emptyNameOfANewSubscriptionIsNotReportedAsBad() {
        GcpException missing = assertThrows(GcpException.class,
                () -> service.createSubscription("", "projects/p1/topics/missing", 10));

        assertEquals("NOT_FOUND", missing.getGcpStatus());
    }

    private static void assertBadName(String name, Executable call) {
        GcpException refused = assertThrows(GcpException.class, call);
        assertEquals("INVALID_ARGUMENT", refused.getGcpStatus());
        assertEquals("Invalid resource name given (name=" + name + "). Refer to"
                + " https://cloud.google.com/pubsub/docs/pubsub-basics#resource_names for more information.",
                refused.getMessage());
    }

    @Test
    void resourcesSavedUnderABadNameStayUsable() {
        String oldTopic = "projects/p1/topics/t1";
        String oldSub = "projects/p1/subscriptions/s1";
        topicStore.put(oldTopic, new StoredTopic(oldTopic));
        subStore.put(oldSub, new StoredSubscription(oldSub, oldTopic, 10));

        assertBadName(oldTopic, () -> service.createTopic(oldTopic));
        assertBadName(oldSub, () -> service.createSubscription(oldSub, oldTopic, 10));
        service.createSubscription(SUB, oldTopic, 10);
        service.createTopic(TOPIC);
        createSubscriptionWithDeadLetterTopic("projects/p1/subscriptions/worker", TOPIC, oldTopic);
        service.publishRequest(oldTopic, List.of(PubsubMessage.newBuilder()
                .setData(ByteString.copyFromUtf8("a")).build()));

        String ackId = service.pull(oldSub, 1).getFirst().getAckId();
        service.modifyAckDeadline(oldSub, List.of(ackId), 20);
        service.acknowledge(oldSub, List.of(ackId));
        service.createSnapshot("projects/p1/snapshots/backup", oldSub, null);
        service.updateTopic(oldTopic, Map.of("team", "a"), null, null, List.of("labels"));
        assertEquals(Map.of("team", "a"), service.getTopic(oldTopic).getLabels());
        service.deleteSubscription(oldSub);
        service.deleteTopic(oldTopic);

        assertBadName(oldSub, () -> service.getSubscription(oldSub));
        assertBadName(oldTopic, () -> service.getTopic(oldTopic));
    }

    private void saveSubscriptionNamed(String name) {
        StoredSubscription saved = new StoredSubscription(name, TOPIC, 10);
        saved.setTopicCreationId(service.getTopic(TOPIC).getCreationId());
        subStore.put(name, saved);
    }

    private void createSubscriptionWithDeadLetterTopic(String name, String topic, String deadLetterTopic) {
        service.createSubscription(name, topic, 10, null, false, null, null, null, null, null, null, null, null, null,
                deadLetterTopic, 5, false, false);
    }

    @Test
    void createTopicDuplicateThrowsAlreadyExists() {
        service.createTopic("projects/p1/topics/topic1");

        GcpException ex = assertThrows(GcpException.class,
                () -> service.createTopic("projects/p1/topics/topic1"));
        assertEquals("ALREADY_EXISTS", ex.getGcpStatus());
    }

    @Test
    void getTopicMissingThrowsNotFound() {
        GcpException ex = assertThrows(GcpException.class,
                () -> service.getTopic("projects/p1/topics/missing"));
        assertEquals("NOT_FOUND", ex.getGcpStatus());
    }

    @Test
    void listTopicsFiltersByProject() {
        service.createTopic("projects/p1/topics/topic-a");
        service.createTopic("projects/p1/topics/topic-b");
        service.createTopic("projects/p2/topics/topic-c");

        List<StoredTopic> topics = service.listTopics("p1");
        assertEquals(2, topics.size());
        assertTrue(topics.stream().allMatch(t -> t.getName().startsWith("projects/p1")));
    }

    @Test
    void deleteTopicCascadesSubscriptions() {
        service.createTopic("projects/p1/topics/topic1");
        service.createSubscription("projects/p1/subscriptions/sub1", "projects/p1/topics/topic1", 10);

        service.deleteTopic("projects/p1/topics/topic1");

        assertThrows(GcpException.class, () -> service.getTopic("projects/p1/topics/topic1"));
        List<StoredSubscription> subs = service.listSubscriptions("projects/p1");
        assertTrue(subs.stream().noneMatch(s -> s.getName().equals("projects/p1/subscriptions/sub1")));
    }

    @Test
    void createSubscriptionOnMissingTopicThrowsNotFound() {
        GcpException ex = assertThrows(GcpException.class,
                () -> service.createSubscription("projects/p1/subscriptions/sub1",
                        "projects/p1/topics/missing", 10));
        assertEquals("NOT_FOUND", ex.getGcpStatus());
    }

    @Test
    void publishToMissingTopicThrowsNotFound() {
        GcpException ex = assertThrows(GcpException.class,
                () -> service.publish("projects/p1/topics/missing",
                        List.of(PubsubMessage.newBuilder().setData(ByteString.copyFromUtf8("hi")).build())));
        assertEquals("NOT_FOUND", ex.getGcpStatus());
    }

    @Test
    void pullReturnsPublishedMessages() {
        service.createTopic("projects/p1/topics/topic1");
        service.createSubscription("projects/p1/subscriptions/sub1", "projects/p1/topics/topic1", 10);

        List<String> ids = service.publish("projects/p1/topics/topic1",
                List.of(PubsubMessage.newBuilder().setData(ByteString.copyFromUtf8("hello")).build()));
        assertFalse(ids.isEmpty());

        List<ReceivedMessage> messages = service.pull("projects/p1/subscriptions/sub1", 10);
        assertEquals(1, messages.size());
        assertEquals("hello", messages.get(0).getMessage().getData().toStringUtf8());
    }

    @Test
    void publishSkipsSubscriptionWhoseFilterDoesNotMatch() {
        service.createTopic("projects/p1/topics/topic1");
        createFilteredSubscription("projects/p1/subscriptions/sub1", "projects/p1/topics/topic1",
                "attributes.event_type = \"match\"");

        service.publish("projects/p1/topics/topic1", List.of(message("body", "event_type", "nomatch")));

        assertTrue(service.pull("projects/p1/subscriptions/sub1", 10).isEmpty());
    }

    @Test
    void publishDeliversToSubscriptionWhoseFilterMatches() {
        service.createTopic("projects/p1/topics/topic1");
        createFilteredSubscription("projects/p1/subscriptions/sub1", "projects/p1/topics/topic1",
                "attributes.event_type = \"match\"");

        service.publish("projects/p1/topics/topic1", List.of(message("body", "event_type", "match")));

        List<ReceivedMessage> messages = service.pull("projects/p1/subscriptions/sub1", 10);
        assertEquals(1, messages.size());
        assertEquals("body", messages.get(0).getMessage().getData().toStringUtf8());
    }

    @Test
    void publishDeliversEveryMessageToSubscriptionWithoutFilter() {
        service.createTopic("projects/p1/topics/topic1");
        service.createSubscription("projects/p1/subscriptions/sub1", "projects/p1/topics/topic1", 10);

        service.publish("projects/p1/topics/topic1", List.of(
                message("first", "event_type", "a"),
                message("second", "event_type", "b"),
                PubsubMessage.newBuilder().setData(ByteString.copyFromUtf8("third")).build()));

        assertEquals(3, service.pull("projects/p1/subscriptions/sub1", 10).size());
    }

    @Test
    void publishFansOutIndependentlyPerSubscriptionFilter() {
        service.createTopic("projects/p1/topics/topic1");
        createFilteredSubscription("projects/p1/subscriptions/matching", "projects/p1/topics/topic1",
                "attributes.event_type = \"a\"");
        createFilteredSubscription("projects/p1/subscriptions/other", "projects/p1/topics/topic1",
                "attributes.event_type = \"b\"");
        service.createSubscription("projects/p1/subscriptions/unfiltered", "projects/p1/topics/topic1", 10);

        service.publish("projects/p1/topics/topic1", List.of(message("body", "event_type", "a")));

        assertEquals(1, service.pull("projects/p1/subscriptions/matching", 10).size());
        assertTrue(service.pull("projects/p1/subscriptions/other", 10).isEmpty());
        assertEquals(1, service.pull("projects/p1/subscriptions/unfiltered", 10).size());
    }

    @Test
    void createSubscriptionRejectsUnparseableFilter() {
        service.createTopic("projects/p1/topics/topic1");

        GcpException ex = assertThrows(GcpException.class,
                () -> createFilteredSubscription("projects/p1/subscriptions/sub1",
                        "projects/p1/topics/topic1", "this is not a filter ((("));
        assertEquals("INVALID_ARGUMENT", ex.getGcpStatus());
        assertThrows(GcpException.class, () -> service.getSubscription("projects/p1/subscriptions/sub1"));
    }

    @Test
    void createSubscriptionRejectsFilterOverTheByteLimit() {
        service.createTopic("projects/p1/topics/topic1");
        String filter = "attributes.name = \"" + "x".repeat(300) + "\"";

        GcpException ex = assertThrows(GcpException.class,
                () -> createFilteredSubscription("projects/p1/subscriptions/sub1",
                        "projects/p1/topics/topic1", filter));
        assertEquals("INVALID_ARGUMENT", ex.getGcpStatus());
    }

    @Test
    void createSubscriptionStoresValidFilter() {
        service.createTopic("projects/p1/topics/topic1");
        createFilteredSubscription("projects/p1/subscriptions/sub1", "projects/p1/topics/topic1",
                "attributes.event_type = \"a\"");

        assertEquals("attributes.event_type = \"a\"",
                service.getSubscription("projects/p1/subscriptions/sub1").getFilter());
    }

    @Test
    void createSubscriptionKeepsAnEmptyExpirationPolicy() {
        service.createTopic("projects/p1/topics/topic1");

        StoredSubscription created = service.createSubscription("projects/p1/subscriptions/sub1",
                "projects/p1/topics/topic1", 10, null, false, null, null, null, null, Map.of(), null, null, 0,
                false, false);

        assertEquals(Map.of(), created.getExpirationPolicy());
        assertEquals(Map.of(), service.getSubscription("projects/p1/subscriptions/sub1").getExpirationPolicy());
    }

    @Test
    void createSubscriptionRefusesATtlUnderADayAndARetentionAboveTheTtl() {
        service.createTopic("projects/p1/topics/topic1");

        GcpException tooSmall = assertThrows(GcpException.class, () -> service.createSubscription(
                "projects/p1/subscriptions/sub1", "projects/p1/topics/topic1", 10, null, false, null, null, null, null,
                Map.of("ttl", "3600s"), null, null, 0, false, false));
        assertEquals("The value for expiration duration is too small. You passed 1h in the request, but the"
                + " minimum value is 24h.", tooSmall.getMessage());
        GcpException aboveTheTtl = assertThrows(GcpException.class, () -> service.createSubscription(
                "projects/p1/subscriptions/sub1", "projects/p1/topics/topic1", 10, null, false, "172800s", null, null,
                null, Map.of("ttl", "86400s"), null, null, 0, false, false));
        assertEquals("The subscription's message retention duration (172800 seconds) cannot be greater than the"
                + " TTL in the subscription's expiration policy (86400 seconds), since messages cannot be retained"
                + " past subscription expiration.", aboveTheTtl.getMessage());
        assertThrows(GcpException.class, () -> service.getSubscription("projects/p1/subscriptions/sub1"));
    }

    @Test
    void createSubscriptionWithoutAnExpirationPolicyKeepsNone() {
        service.createTopic("projects/p1/topics/topic1");

        service.createSubscription("projects/p1/subscriptions/sub1", "projects/p1/topics/topic1", 10);

        assertNull(service.getSubscription("projects/p1/subscriptions/sub1").getExpirationPolicy());
    }

    @Test
    void updateSubscriptionToAnEmptyExpirationPolicyKeepsItEmpty() {
        service.createTopic("projects/p1/topics/topic1");
        service.createSubscription("projects/p1/subscriptions/sub1", "projects/p1/topics/topic1", 10, null, false,
                null, null, null, null, Map.of("ttl", "86400s"), null, null, 0, false, false);

        service.updateSubscription("projects/p1/subscriptions/sub1", 0, null, null, null, null, null, null,
                Map.of(), null, null, null, null, List.of("expiration_policy"));

        assertEquals(Map.of(), service.getSubscription("projects/p1/subscriptions/sub1").getExpirationPolicy());
    }

    @Test
    void subscriptionStoredWithAPushEndpointAndExactlyOnceDeliveryCanStillChangeOtherFields() {
        String name = "projects/p1/subscriptions/sub1";
        service.createTopic("projects/p1/topics/topic1");
        service.createSubscription(name, "projects/p1/topics/topic1", 10);
        // A version without the check could store this.
        StoredSubscription saved = subStore.get(name).orElseThrow();
        saved.setPushEndpoint("http://127.0.0.1:1/hook");
        saved.setEnableExactlyOnceDelivery(true);
        subStore.put(name, saved);

        service.updateSubscription(name, 0, Map.of("env", "local"), null, null, null, null, null, null, null, null,
                null, null, List.of("labels"));
        assertEquals(Map.of("env", "local"), service.getSubscription(name).getLabels());
        service.updateSubscription(Subscription.newBuilder().setName(name).putLabels("env", "ci").build(),
                FieldMask.newBuilder().addPaths("labels").build());
        assertEquals(Map.of("env", "ci"), service.getSubscription(name).getLabels());
    }

    static Stream<Arguments> exactlyOnceDeliveryAgainstPushOrBigQuery() {
        List<SubscriptionChange> exactlyOnce = List.of(
                new SubscriptionChange("exactly-once by gRPC update", true, false, s -> s.updateSubscription(
                        Subscription.newBuilder().setName(RACED_SUB).setEnableExactlyOnceDelivery(true).build(),
                        FieldMask.newBuilder().addPaths("enable_exactly_once_delivery").build())),
                new SubscriptionChange("exactly-once by REST update", true, false, s -> s.updateSubscription(
                        RACED_SUB, 0, null, null, null, null, null, null, null, null, null, null, true,
                        List.of("enableExactlyOnceDelivery"))));
        List<SubscriptionChange> delivery = List.of(
                new SubscriptionChange("push by gRPC update", false, false, s -> s.updateSubscription(
                        Subscription.newBuilder().setName(RACED_SUB)
                                .setPushConfig(PushConfig.newBuilder().setPushEndpoint(RACED_HOOK)).build(),
                        FieldMask.newBuilder().addPaths("push_config").build())),
                new SubscriptionChange("push by REST update", false, false, s -> s.updateSubscription(
                        RACED_SUB, 0, null, null, null, null, RACED_HOOK, null, null, null, null, null, null,
                        List.of("pushConfig"))),
                new SubscriptionChange("push by ModifyPushConfig", false, false,
                        s -> s.modifyPushConfig(RACED_SUB, RACED_HOOK, null)),
                new SubscriptionChange("BigQuery by REST update", false, true, s -> s.updateSubscription(
                        RACED_SUB, 0, null, null, null, null, null, Map.of("table", "p1.d1.t1"), null, null, null,
                        null, null, List.of("bigqueryConfig"))));
        return exactlyOnce.stream().flatMap(on -> delivery.stream().flatMap(
                to -> Stream.of(Arguments.of(on, to), Arguments.of(to, on))));
    }

    @ParameterizedTest(name = "{0}, then {1}")
    @MethodSource("exactlyOnceDeliveryAgainstPushOrBigQuery")
    void changeThatWouldPairExactlyOnceDeliveryWithPushOrBigQueryWaitsForTheOtherAndIsRefused(
            SubscriptionChange first, SubscriptionChange second) throws Exception {
        PausableSubscriptionStore store = new PausableSubscriptionStore();
        service.shutdownExecutors();
        subStore = store;
        service = newService(PUSH_TIMEOUT);
        service.createTopic("projects/p1/topics/topic1");
        service.createSubscription(RACED_SUB, "projects/p1/topics/topic1", 10);
        store.armPause();

        try (ExecutorService executor = Executors.newFixedThreadPool(2)) {
            // The first call has passed the check and has not stored its change yet.
            Future<?> firstCall = executor.submit(() -> first.call().accept(service));
            AtomicReference<Thread> secondThread = new AtomicReference<>();
            Future<?> secondCall;
            try {
                assertTrue(store.entered.await(5, TimeUnit.SECONDS), first + " never reached its put");
                secondCall = executor.submit(() -> {
                    secondThread.set(Thread.currentThread());
                    second.call().accept(service);
                });
                ThreadStates.awaitBlockedOrDone(secondThread, secondCall);
                assertFalse(secondCall.isDone(), second + " ran while " + first + " held the subscription");
            } finally {
                store.release.countDown();
            }
            firstCall.get(5, TimeUnit.SECONDS);
            ExecutionException refused = assertThrows(ExecutionException.class,
                    () -> secondCall.get(5, TimeUnit.SECONDS));
            GcpException cause = assertInstanceOf(GcpException.class, refused.getCause());
            assertEquals("INVALID_ARGUMENT", cause.getGcpStatus());
            assertEquals("A subscription cannot have " + (first.bigQuery() || second.bigQuery() ? "bigquery" : "push")
                    + " config set with exactly once delivery configured.", cause.getMessage());
        }

        StoredSubscription stored = service.getSubscription(RACED_SUB);
        assertEquals(first.exactlyOnce(), stored.isEnableExactlyOnceDelivery());
        assertEquals(!first.exactlyOnce() && !first.bigQuery(), stored.hasPushEndpoint());
        assertEquals(first.bigQuery(), stored.getBigQueryConfig() != null);
    }

    @Test
    void updateSubscriptionRejectsChangingTheFilter() {
        service.createTopic("projects/p1/topics/topic1");
        createFilteredSubscription("projects/p1/subscriptions/sub1", "projects/p1/topics/topic1",
                "attributes.event_type = \"a\"");

        GcpException ex = assertThrows(GcpException.class,
                () -> service.updateSubscription("projects/p1/subscriptions/sub1", 0, null, null, null,
                        "attributes.event_type = \"b\"", null, null, null, null, null, null, null,
                        List.of("filter")));
        assertEquals("INVALID_ARGUMENT", ex.getGcpStatus());
        assertEquals("attributes.event_type = \"a\"",
                service.getSubscription("projects/p1/subscriptions/sub1").getFilter());
    }

    @Test
    void updateSubscriptionRejectsRemovingTheFilter() {
        service.createTopic("projects/p1/topics/topic1");
        createFilteredSubscription("projects/p1/subscriptions/sub1", "projects/p1/topics/topic1",
                "attributes.event_type = \"a\"");

        GcpException ex = assertThrows(GcpException.class,
                () -> service.updateSubscription("projects/p1/subscriptions/sub1", 0, null, null, null,
                        "", null, null, null, null, null, null, null, List.of("filter")));
        assertEquals("INVALID_ARGUMENT", ex.getGcpStatus());
        assertEquals("attributes.event_type = \"a\"",
                service.getSubscription("projects/p1/subscriptions/sub1").getFilter());
    }

    @Test
    void updateSubscriptionRejectsAddingAFilterToAnUnfilteredSubscription() {
        service.createTopic("projects/p1/topics/topic1");
        service.createSubscription("projects/p1/subscriptions/sub1", "projects/p1/topics/topic1", 10);

        GcpException ex = assertThrows(GcpException.class,
                () -> service.updateSubscription("projects/p1/subscriptions/sub1", 0, null, null, null,
                        "attributes.event_type = \"a\"", null, null, null, null, null, null, null,
                        List.of("filter")));
        assertEquals("INVALID_ARGUMENT", ex.getGcpStatus());
        assertNull(service.getSubscription("projects/p1/subscriptions/sub1").getFilter());
    }

    @Test
    void updateSubscriptionRejectsTheFilterInTheMaskEvenWhenTheValueIsUnchanged() {
        service.createTopic("projects/p1/topics/topic1");
        createFilteredSubscription("projects/p1/subscriptions/sub1", "projects/p1/topics/topic1",
                "attributes.event_type = \"a\"");

        GcpException ex = assertThrows(GcpException.class,
                () -> service.updateSubscription("projects/p1/subscriptions/sub1", 0,
                        Map.of("env", "local"), null, null, "attributes.event_type = \"a\"", null, null,
                        null, null, null, null, null, List.of("filter", "labels")));
        assertEquals("INVALID_ARGUMENT", ex.getGcpStatus());

        StoredSubscription unchanged = service.getSubscription("projects/p1/subscriptions/sub1");
        assertEquals("attributes.event_type = \"a\"", unchanged.getFilter());
        assertNull(unchanged.getLabels());
    }

    @Test
    void updateSubscriptionIgnoresAFilterOutsideTheUpdateMask() {
        service.createTopic("projects/p1/topics/topic1");
        createFilteredSubscription("projects/p1/subscriptions/sub1", "projects/p1/topics/topic1",
                "attributes.event_type = \"a\"");

        StoredSubscription updated = service.updateSubscription("projects/p1/subscriptions/sub1", 0,
                Map.of("env", "local"), null, null, "attributes.event_type = \"ignored\"", null, null,
                null, null, null, null, null, List.of("labels"));

        assertEquals("local", updated.getLabels().get("env"));
        assertEquals("attributes.event_type = \"a\"", updated.getFilter());
    }

    @Test
    void badLabelIsRefusedBeforeTheOtherChecksOfTheService() {
        service.createTopic(TOPIC);
        service.createSubscription(SUB, TOPIC, 20);
        service.createSnapshot(SNAP, SUB, null);
        Map<String, String> bad = Map.of("Team", "a");
        List<String> labelsLeftOut = List.of("bogus");
        FieldMask noPaths = FieldMask.getDefaultInstance();

        assertBadLabel(() -> service.createTopic(TOPIC, bad, "1s"));
        assertBadLabel(() -> service.updateTopic(TOPIC + "x", bad, "1s", null, labelsLeftOut));
        assertBadLabel(() -> service.updateTopic(TOPIC + "x", Topic.newBuilder().putAllLabels(bad).build(), noPaths));
        assertBadLabel(() -> service.createSubscription(SUB, TOPIC + "x", 700, bad, false, "1s", "((", null, null,
                null, null, null, null, null, null, 0, false, false));
        assertBadLabel(() -> service.updateSubscription(SUB + "x", 700, bad, null, "1s", null, null, null, null, null,
                null, null, null, null, null, null, labelsLeftOut));
        assertBadLabel(() -> service.updateSubscription(Subscription.newBuilder().setName(SUB + "x")
                .putAllLabels(bad).setRetryPolicy(RetryPolicy.newBuilder()
                        .setMinimumBackoff(Durations.fromSeconds(700))).build(), noPaths));
        assertBadLabel(() -> service.createSnapshot(SNAP, SUB + "x", bad));
        assertBadLabel(() -> service.updateSnapshot(SNAP + "x", bad, List.of()));
    }

    private static void assertBadLabel(Runnable request) {
        GcpException refused = assertThrows(GcpException.class, request::run);
        assertEquals("INVALID_ARGUMENT", refused.getGcpStatus());
        assertTrue(refused.getMessage().contains("(argument=Invalid labels: Invalid field \"labels\"; key \"Team\""),
                refused.getMessage());
    }

    @Test
    void updateWithoutAMaskIsRefusedAfterTheLookupAndChangesNothing() {
        service.createTopic(TOPIC, Map.of("env", "a"), null);
        service.createSubscription(SUB, TOPIC, 20);
        service.createSnapshot(SNAPSHOT, SUB, Map.of("env", "a"));
        String none = "projects/p1/subscriptions/none";

        for (List<String> noPaths : Arrays.asList(null, List.<String>of())) {
            assertMaskRequired("Subscription", () -> updateLabels(SUB, noPaths));
            assertNotFound(() -> updateLabels(none, noPaths));
            assertMaskRequired("Topic", () -> service.updateTopic(TOPIC, Map.of("env", "b"), "1s", null, noPaths));
            assertNotFound(() -> service.updateTopic(TOPIC + "x", null, null, null, noPaths));
        }
        assertMaskRequired("Snapshot", () -> service.updateSnapshot(SNAPSHOT, Map.of("env", "b"), List.of()));
        assertNotFound(() -> service.updateSnapshot(SNAPSHOT + "x", null, List.of()));
        FieldMask noPaths = FieldMask.getDefaultInstance();
        assertMaskRequired("Subscription", () -> service.updateSubscription(
                Subscription.newBuilder().setName(SUB).setAckDeadlineSeconds(700).build(), noPaths));
        assertNotFound(() -> service.updateSubscription(Subscription.newBuilder().setName(none).build(), noPaths));
        assertMaskRequired("Topic", () -> service.updateTopic(TOPIC, Topic.newBuilder().putLabels("env", "b").build(),
                noPaths));
        assertNotFound(() -> service.updateTopic(TOPIC + "x", Topic.getDefaultInstance(), noPaths));

        assertNull(service.getSubscription(SUB).getLabels());
        assertEquals(20, service.getSubscription(SUB).getAckDeadlineSeconds());
        assertEquals(Map.of("env", "a"), service.getTopic(TOPIC).getLabels());
        assertEquals(Map.of("env", "a"), service.getSnapshot(SNAPSHOT).getLabels());
    }

    private void updateLabels(String subscription, List<String> maskPaths) {
        service.updateSubscription(subscription, 0, Map.of("env", "b"), null, null, null, null, null, null, null,
                null, null, null, maskPaths);
    }

    private static void assertMaskRequired(String resource, Runnable update) {
        GcpException refused = assertThrows(GcpException.class, update::run);
        assertEquals("INVALID_ARGUMENT", refused.getGcpStatus());
        assertEquals("The update_mask in the Update" + resource + "Request must be set, and must contain a non-empty"
                + " paths list.", refused.getMessage());
    }

    private static void assertNotFound(Runnable update) {
        assertEquals("NOT_FOUND", assertThrows(GcpException.class, update::run).getGcpStatus());
    }

    @Test
    void updateSubscriptionViaFieldMaskIgnoresAFilterOutsideTheUpdateMask() {
        service.createTopic("projects/p1/topics/topic1");
        createFilteredSubscription("projects/p1/subscriptions/sub1", "projects/p1/topics/topic1",
                "attributes.event_type = \"a\"");

        StoredSubscription updated = service.updateSubscription(
                com.google.pubsub.v1.Subscription.newBuilder()
                        .setName("projects/p1/subscriptions/sub1")
                        .setFilter("attributes.event_type = \"ignored\"")
                        .putLabels("env", "local")
                        .build(),
                com.google.protobuf.FieldMask.newBuilder().addPaths("labels").build());

        assertEquals("local", updated.getLabels().get("env"));
        assertEquals("attributes.event_type = \"a\"", updated.getFilter());
    }

    @Test
    void updateSubscriptionViaFieldMaskRejectsChangingTheFilter() {
        service.createTopic("projects/p1/topics/topic1");
        createFilteredSubscription("projects/p1/subscriptions/sub1", "projects/p1/topics/topic1",
                "attributes.event_type = \"a\"");

        GcpException ex = assertThrows(GcpException.class,
                () -> service.updateSubscription(
                        com.google.pubsub.v1.Subscription.newBuilder()
                                .setName("projects/p1/subscriptions/sub1")
                                .setFilter("attributes.event_type = \"b\"")
                                .build(),
                        com.google.protobuf.FieldMask.newBuilder().addPaths("filter").build()));
        assertEquals("INVALID_ARGUMENT", ex.getGcpStatus());
        assertEquals("attributes.event_type = \"a\"",
                service.getSubscription("projects/p1/subscriptions/sub1").getFilter());
    }

    @Test
    void updateSubscriptionViaFieldMaskRejectsTheFilterInTheMaskEvenWhenTheValueIsUnchanged() {
        service.createTopic("projects/p1/topics/topic1");
        createFilteredSubscription("projects/p1/subscriptions/sub1", "projects/p1/topics/topic1",
                "attributes.event_type = \"a\"");

        GcpException ex = assertThrows(GcpException.class,
                () -> service.updateSubscription(
                        com.google.pubsub.v1.Subscription.newBuilder()
                                .setName("projects/p1/subscriptions/sub1")
                                .setFilter("attributes.event_type = \"a\"")
                                .setAckDeadlineSeconds(30)
                                .build(),
                        com.google.protobuf.FieldMask.newBuilder()
                                .addPaths("filter")
                                .addPaths("ack_deadline_seconds")
                                .build()));
        assertEquals("INVALID_ARGUMENT", ex.getGcpStatus());
        assertEquals(10, service.getSubscription("projects/p1/subscriptions/sub1").getAckDeadlineSeconds());
    }

    @Test
    void rejectedUpdateLeavesEarlierFieldsUnchanged() {
        service.createTopic("projects/p1/topics/topic1");
        service.createSubscription("projects/p1/subscriptions/sub1", "projects/p1/topics/topic1", 10);

        assertThrows(GcpException.class,
                () -> service.updateSubscription("projects/p1/subscriptions/sub1", 30,
                        Map.of("env", "local"), null, null, "attributes.event_type = \"a\"", null, null,
                        null, null, null, null, null,
                        List.of("ackDeadlineSeconds", "labels", "filter")));

        StoredSubscription unchanged = service.getSubscription("projects/p1/subscriptions/sub1");
        assertEquals(10, unchanged.getAckDeadlineSeconds());
        assertNull(unchanged.getLabels());
        assertNull(unchanged.getFilter());
    }

    @Test
    void rejectedUpdateViaFieldMaskLeavesEarlierFieldsUnchanged() {
        service.createTopic("projects/p1/topics/topic1");
        service.createSubscription("projects/p1/subscriptions/sub1", "projects/p1/topics/topic1", 10);

        assertThrows(GcpException.class,
                () -> service.updateSubscription(
                        com.google.pubsub.v1.Subscription.newBuilder()
                                .setName("projects/p1/subscriptions/sub1")
                                .setAckDeadlineSeconds(30)
                                .putLabels("env", "local")
                                .setFilter("attributes.event_type = \"a\"")
                                .build(),
                        com.google.protobuf.FieldMask.newBuilder()
                                .addPaths("ack_deadline_seconds")
                                .addPaths("labels")
                                .addPaths("filter")
                                .build()));

        StoredSubscription unchanged = service.getSubscription("projects/p1/subscriptions/sub1");
        assertEquals(10, unchanged.getAckDeadlineSeconds());
        assertNull(unchanged.getLabels());
        assertNull(unchanged.getFilter());
    }

    @Test
    void updateSubscriptionDoesNotValidateFilterOutsideTheUpdateMask() {
        service.createTopic("projects/p1/topics/topic1");
        StoredSubscription corrupted =
                new StoredSubscription("projects/p1/subscriptions/sub1", "projects/p1/topics/topic1", 10);
        corrupted.setFilter("this is not a filter (((");
        subStore.put(corrupted.getName(), corrupted);

        StoredSubscription updated = service.updateSubscription("projects/p1/subscriptions/sub1", 0,
                Map.of("env", "local"), null, null, null, null, null, null, null, null, null, null,
                List.of("labels"));

        assertEquals("local", updated.getLabels().get("env"));
        assertEquals("this is not a filter (((", updated.getFilter());
    }

    @Test
    void publishTreatsPersistedUnparseableFilterAsNoMatchWithoutFailing() {
        service.createTopic("projects/p1/topics/topic1");
        service.createSubscription("projects/p1/subscriptions/healthy", "projects/p1/topics/topic1", 10);

        StoredSubscription corrupted =
                new StoredSubscription("projects/p1/subscriptions/corrupted", "projects/p1/topics/topic1", 10);
        corrupted.setTopicCreationId(service.getTopic("projects/p1/topics/topic1").getCreationId());
        corrupted.setFilter("this is not a filter (((");
        subStore.put(corrupted.getName(), corrupted);

        service.publish("projects/p1/topics/topic1", List.of(message("body", "event_type", "a")));

        assertEquals(1, service.pull("projects/p1/subscriptions/healthy", 10).size());
        assertTrue(service.pull("projects/p1/subscriptions/corrupted", 10).isEmpty());
    }

    @Test
    void acknowledgeRemovesMessageFromQueue() {
        service.createTopic("projects/p1/topics/topic1");
        service.createSubscription("projects/p1/subscriptions/sub1", "projects/p1/topics/topic1", 10);
        service.publish("projects/p1/topics/topic1",
                List.of(PubsubMessage.newBuilder().setData(ByteString.copyFromUtf8("msg")).build()));

        List<ReceivedMessage> first = service.pull("projects/p1/subscriptions/sub1", 10);
        assertFalse(first.isEmpty());

        service.acknowledge("projects/p1/subscriptions/sub1",
                List.of(first.get(0).getAckId()));

        List<ReceivedMessage> second = service.pull("projects/p1/subscriptions/sub1", 10);
        assertTrue(second.isEmpty());
    }

    // ── ModifyAckDeadline ──────────────────────────────────────────────────────

    @Test
    void modifyAckDeadlineWithZeroRequeuesTheMessageForTheNextPull() {
        service.createTopic("projects/p1/topics/topic1");
        service.createSubscription("projects/p1/subscriptions/sub1", "projects/p1/topics/topic1", 10);
        service.publish("projects/p1/topics/topic1",
                List.of(PubsubMessage.newBuilder().setData(ByteString.copyFromUtf8("msg")).build()));
        List<ReceivedMessage> first = service.pull("projects/p1/subscriptions/sub1", 10);
        assertEquals(1, first.size());
        assertTrue(service.pull("projects/p1/subscriptions/sub1", 10).isEmpty());

        service.modifyAckDeadline("projects/p1/subscriptions/sub1", List.of(first.get(0).getAckId()), 0);

        List<ReceivedMessage> redelivered = service.pull("projects/p1/subscriptions/sub1", 10);
        assertEquals(1, redelivered.size());
        assertEquals(first.get(0).getMessage().getMessageId(), redelivered.get(0).getMessage().getMessageId());
        assertNotEquals(first.get(0).getAckId(), redelivered.get(0).getAckId());
        assertTrue(service.pull("projects/p1/subscriptions/sub1", 10).isEmpty());
    }

    @Test
    void modifyAckDeadlineWithPositiveDeadlineKeepsTheMessageOutstanding() {
        service.createTopic("projects/p1/topics/topic1");
        service.createSubscription("projects/p1/subscriptions/sub1", "projects/p1/topics/topic1", 10);
        service.publish("projects/p1/topics/topic1",
                List.of(PubsubMessage.newBuilder().setData(ByteString.copyFromUtf8("msg")).build()));
        String ackId = service.pull("projects/p1/subscriptions/sub1", 10).get(0).getAckId();

        service.modifyAckDeadline("projects/p1/subscriptions/sub1", List.of(ackId), 600);
        assertTrue(service.pull("projects/p1/subscriptions/sub1", 10).isEmpty());

        service.modifyAckDeadline("projects/p1/subscriptions/sub1", List.of(ackId), 0);
        assertEquals(1, service.pull("projects/p1/subscriptions/sub1", 10).size());
    }

    @Test
    void modifyAckDeadlineRequeuesNackedMessagesInPublishOrderAheadOfTheBacklog() {
        service.createTopic("projects/p1/topics/topic1");
        service.createSubscription("projects/p1/subscriptions/sub1", "projects/p1/topics/topic1", 10);
        service.publish("projects/p1/topics/topic1", List.of(
                PubsubMessage.newBuilder().setData(ByteString.copyFromUtf8("m1")).build(),
                PubsubMessage.newBuilder().setData(ByteString.copyFromUtf8("m2")).build(),
                PubsubMessage.newBuilder().setData(ByteString.copyFromUtf8("m3")).build()));
        List<ReceivedMessage> first = service.pull("projects/p1/subscriptions/sub1", 2);
        assertEquals(List.of("m1", "m2"), first.stream()
                .map(m -> m.getMessage().getData().toStringUtf8()).toList());

        service.modifyAckDeadline("projects/p1/subscriptions/sub1",
                List.of(first.get(1).getAckId(), first.get(0).getAckId()), 0);

        assertEquals(List.of("m1", "m2", "m3"), service.pull("projects/p1/subscriptions/sub1", 10).stream()
                .map(m -> m.getMessage().getData().toStringUtf8()).toList());
    }

    @Test
    void modifyAckDeadlineRequeuesSeparateNacksInPublishOrder() {
        service.createTopic("projects/p1/topics/topic1");
        service.createSubscription("projects/p1/subscriptions/sub1", "projects/p1/topics/topic1", 10);
        service.publish("projects/p1/topics/topic1", List.of(
                PubsubMessage.newBuilder().setData(ByteString.copyFromUtf8("m1")).build(),
                PubsubMessage.newBuilder().setData(ByteString.copyFromUtf8("m2")).build(),
                PubsubMessage.newBuilder().setData(ByteString.copyFromUtf8("m3")).build(),
                PubsubMessage.newBuilder().setData(ByteString.copyFromUtf8("m4")).build()));
        List<ReceivedMessage> first = service.pull("projects/p1/subscriptions/sub1", 3);
        assertEquals(List.of("m1", "m2", "m3"), dataOf(first));

        // Clients can nack the messages of one pull in separate requests.
        for (ReceivedMessage message : first) {
            service.modifyAckDeadline("projects/p1/subscriptions/sub1", List.of(message.getAckId()), 0);
        }

        assertEquals(List.of("m1", "m2", "m3", "m4"),
                dataOf(service.pull("projects/p1/subscriptions/sub1", 10)));
    }

    @Test
    void modifyAckDeadlineIgnoresAcknowledgedAndUnknownAckIds() {
        service.createTopic("projects/p1/topics/topic1");
        service.createSubscription("projects/p1/subscriptions/sub1", "projects/p1/topics/topic1", 10);
        service.publish("projects/p1/topics/topic1",
                List.of(PubsubMessage.newBuilder().setData(ByteString.copyFromUtf8("msg")).build()));
        String ackId = service.pull("projects/p1/subscriptions/sub1", 10).get(0).getAckId();
        service.acknowledge("projects/p1/subscriptions/sub1", List.of(ackId));

        service.modifyAckDeadline("projects/p1/subscriptions/sub1",
                List.of(ackId, AckId.create("projects/p1/subscriptions/sub1")), 0);

        assertTrue(service.pull("projects/p1/subscriptions/sub1", 10).isEmpty());
    }

    @Test
    void listTopicSubscriptionsSkipsDetachedSubscriptionsAndRejectsAMissingTopic() {
        service.createTopic("projects/p1/topics/topic1");
        service.createSubscription("projects/p1/subscriptions/sub1", "projects/p1/topics/topic1", 10);
        service.createSubscription("projects/p1/subscriptions/sub2", "projects/p1/topics/topic1", 10);

        service.detachSubscription("projects/p1/subscriptions/sub1");

        assertEquals(List.of("projects/p1/subscriptions/sub2"),
                service.listTopicSubscriptions("projects/p1/topics/topic1"));
        GcpException missing = assertThrows(GcpException.class,
                () -> service.listTopicSubscriptions("projects/p1/topics/missing"));
        assertEquals("NOT_FOUND", missing.getGcpStatus());
    }

    @Test
    void modifyAckDeadlineAfterDetachDoesNotResurrectTheMessage() {
        service.createTopic("projects/p1/topics/topic1");
        service.createSubscription("projects/p1/subscriptions/sub1", "projects/p1/topics/topic1", 10);
        service.publish("projects/p1/topics/topic1",
                List.of(PubsubMessage.newBuilder().setData(ByteString.copyFromUtf8("msg")).build()));
        String ackId = service.pull("projects/p1/subscriptions/sub1", 10).get(0).getAckId();
        service.detachSubscription("projects/p1/subscriptions/sub1");

        // What a nack does that passed the detached check just before the detach.
        service.applyAckDeadline("projects/p1/subscriptions/sub1", List.of(ackId), 0).run();

        assertNothingLeftOnceAttachedAgain("projects/p1/subscriptions/sub1");
    }

    // Undoes the detach in the store, which no request can do, to see what is left to pull.
    private void assertNothingLeftOnceAttachedAgain(String subscription) {
        StoredSubscription stored = subStore.get(subscription).orElseThrow();
        stored.setDetached(false);
        subStore.put(subscription, stored);
        assertTrue(service.pull(subscription, 10).isEmpty());
    }

    // ── Ack deadline expiry ────────────────────────────────────────────────────

    @Test
    void unackedMessageIsRedeliveredOnceTheAckDeadlinePasses() {
        service.createTopic("projects/p1/topics/topic1");
        service.createSubscription("projects/p1/subscriptions/sub1", "projects/p1/topics/topic1", 10);
        service.publish("projects/p1/topics/topic1",
                List.of(PubsubMessage.newBuilder().setData(ByteString.copyFromUtf8("msg")).build()));
        ReceivedMessage first = service.pull("projects/p1/subscriptions/sub1", 10).get(0);

        clock.advance(Duration.ofSeconds(9));
        service.expireLeases();
        assertTrue(service.pull("projects/p1/subscriptions/sub1", 10).isEmpty());

        clock.advance(Duration.ofSeconds(1));
        service.expireLeases();
        List<ReceivedMessage> redelivered = service.pull("projects/p1/subscriptions/sub1", 10);
        assertEquals(1, redelivered.size());
        assertEquals(first.getMessage().getMessageId(), redelivered.get(0).getMessage().getMessageId());
        assertNotEquals(first.getAckId(), redelivered.get(0).getAckId());
    }

    @Test
    void ackedMessageIsNotRedeliveredAfterTheAckDeadline() {
        service.createTopic("projects/p1/topics/topic1");
        service.createSubscription("projects/p1/subscriptions/sub1", "projects/p1/topics/topic1", 10);
        service.publish("projects/p1/topics/topic1",
                List.of(PubsubMessage.newBuilder().setData(ByteString.copyFromUtf8("msg")).build()));
        String ackId = service.pull("projects/p1/subscriptions/sub1", 10).get(0).getAckId();
        service.acknowledge("projects/p1/subscriptions/sub1", List.of(ackId));

        clock.advance(Duration.ofSeconds(10));
        service.expireLeases();

        assertTrue(service.pull("projects/p1/subscriptions/sub1", 10).isEmpty());
    }

    @Test
    void acknowledgeWithAnExpiredAckIdStillRedeliversTheMessage() {
        service.createTopic("projects/p1/topics/topic1");
        service.createSubscription("projects/p1/subscriptions/sub1", "projects/p1/topics/topic1", 10);
        service.publish("projects/p1/topics/topic1",
                List.of(PubsubMessage.newBuilder().setData(ByteString.copyFromUtf8("msg")).build()));
        String ackId = service.pull("projects/p1/subscriptions/sub1", 10).get(0).getAckId();

        clock.advance(Duration.ofSeconds(10));
        service.acknowledge("projects/p1/subscriptions/sub1", List.of(ackId));
        service.expireLeases();

        assertEquals(1, service.pull("projects/p1/subscriptions/sub1", 10).size());
    }

    @Test
    void acknowledgeWithTheFirstAckIdDoesNotDropTheRedeliveredMessage() {
        service.createTopic("projects/p1/topics/topic1");
        service.createSubscription("projects/p1/subscriptions/sub1", "projects/p1/topics/topic1", 10);
        service.publish("projects/p1/topics/topic1",
                List.of(PubsubMessage.newBuilder().setData(ByteString.copyFromUtf8("msg")).build()));
        String firstAckId = service.pull("projects/p1/subscriptions/sub1", 10).get(0).getAckId();
        clock.advance(Duration.ofSeconds(10));
        service.expireLeases();
        String secondAckId = service.pull("projects/p1/subscriptions/sub1", 10).get(0).getAckId();

        service.acknowledge("projects/p1/subscriptions/sub1", List.of(firstAckId));
        service.modifyAckDeadline("projects/p1/subscriptions/sub1", List.of(secondAckId), 0);

        assertEquals(1, service.pull("projects/p1/subscriptions/sub1", 10).size());
    }

    @Test
    void modifyAckDeadlineExtendsTheLeaseFromNow() {
        service.createTopic("projects/p1/topics/topic1");
        service.createSubscription("projects/p1/subscriptions/sub1", "projects/p1/topics/topic1", 10);
        service.publish("projects/p1/topics/topic1",
                List.of(PubsubMessage.newBuilder().setData(ByteString.copyFromUtf8("msg")).build()));
        String ackId = service.pull("projects/p1/subscriptions/sub1", 10).get(0).getAckId();
        clock.advance(Duration.ofSeconds(5));
        service.modifyAckDeadline("projects/p1/subscriptions/sub1", List.of(ackId), 30);

        clock.advance(Duration.ofSeconds(29));
        service.expireLeases();
        assertTrue(service.pull("projects/p1/subscriptions/sub1", 10).isEmpty());

        clock.advance(Duration.ofSeconds(1));
        service.expireLeases();
        assertEquals(1, service.pull("projects/p1/subscriptions/sub1", 10).size());
    }

    @Test
    void modifyAckDeadlineCanShortenTheLease() {
        service.createTopic("projects/p1/topics/topic1");
        service.createSubscription("projects/p1/subscriptions/sub1", "projects/p1/topics/topic1", 60);
        service.publish("projects/p1/topics/topic1",
                List.of(PubsubMessage.newBuilder().setData(ByteString.copyFromUtf8("msg")).build()));
        String ackId = service.pull("projects/p1/subscriptions/sub1", 10).get(0).getAckId();

        service.modifyAckDeadline("projects/p1/subscriptions/sub1", List.of(ackId), 3);
        clock.advance(Duration.ofSeconds(3));
        service.expireLeases();

        assertEquals(1, service.pull("projects/p1/subscriptions/sub1", 10).size());
    }

    @Test
    void modifyAckDeadlineDoesNotReviveAnExpiredLease() {
        service.createTopic("projects/p1/topics/topic1");
        service.createSubscription("projects/p1/subscriptions/sub1", "projects/p1/topics/topic1", 10);
        service.publish("projects/p1/topics/topic1",
                List.of(PubsubMessage.newBuilder().setData(ByteString.copyFromUtf8("msg")).build()));
        String ackId = service.pull("projects/p1/subscriptions/sub1", 10).get(0).getAckId();

        clock.advance(Duration.ofSeconds(10));
        service.modifyAckDeadline("projects/p1/subscriptions/sub1", List.of(ackId), 600);
        service.expireLeases();

        assertEquals(1, service.pull("projects/p1/subscriptions/sub1", 10).size());
    }

    @Test
    void changingTheSubscriptionAckDeadlineKeepsTheDeadlineOfMessagesAlreadyPulled() {
        service.createTopic("projects/p1/topics/topic1");
        service.createSubscription("projects/p1/subscriptions/sub1", "projects/p1/topics/topic1", 10);
        service.publish("projects/p1/topics/topic1",
                List.of(PubsubMessage.newBuilder().setData(ByteString.copyFromUtf8("msg")).build()));
        service.pull("projects/p1/subscriptions/sub1", 10);

        service.updateSubscription("projects/p1/subscriptions/sub1", 60, null, null, null, null, null,
                null, null, null, null, null, null, List.of("ackDeadlineSeconds"));
        clock.advance(Duration.ofSeconds(10));
        service.expireLeases();

        assertEquals(1, service.pull("projects/p1/subscriptions/sub1", 10).size());
    }

    @Test
    void streamAckDeadlineReplacesTheSubscriptionAckDeadline() {
        service.createTopic("projects/p1/topics/topic1");
        service.createSubscription("projects/p1/subscriptions/sub1", "projects/p1/topics/topic1", 60);
        service.publish("projects/p1/topics/topic1",
                List.of(PubsubMessage.newBuilder().setData(ByteString.copyFromUtf8("msg")).build()));
        service.pull("projects/p1/subscriptions/sub1", 10, 20);

        clock.advance(Duration.ofSeconds(20));
        service.expireLeases();

        assertEquals(1, service.pull("projects/p1/subscriptions/sub1", 10).size());
    }

    @Test
    void streamAckDeadlineUnderTenSecondsIsTreatedAsTen() {
        service.createTopic("projects/p1/topics/topic1");
        service.createSubscription("projects/p1/subscriptions/sub1", "projects/p1/topics/topic1", 60);
        service.publish("projects/p1/topics/topic1",
                List.of(PubsubMessage.newBuilder().setData(ByteString.copyFromUtf8("msg")).build()));
        service.pull("projects/p1/subscriptions/sub1", 10, 5);

        clock.advance(Duration.ofSeconds(9));
        service.expireLeases();
        assertTrue(service.pull("projects/p1/subscriptions/sub1", 10).isEmpty());

        clock.advance(Duration.ofSeconds(1));
        service.expireLeases();
        assertEquals(1, service.pull("projects/p1/subscriptions/sub1", 10).size());
    }

    @Test
    void expiredMessagesAreRedeliveredInPublishOrderAheadOfTheBacklog() {
        service.createTopic("projects/p1/topics/topic1");
        service.createSubscription("projects/p1/subscriptions/sub1", "projects/p1/topics/topic1", 10);
        service.publish("projects/p1/topics/topic1", List.of(
                PubsubMessage.newBuilder().setData(ByteString.copyFromUtf8("m1")).build(),
                PubsubMessage.newBuilder().setData(ByteString.copyFromUtf8("m2")).build(),
                PubsubMessage.newBuilder().setData(ByteString.copyFromUtf8("m3")).build()));
        service.pull("projects/p1/subscriptions/sub1", 2);

        clock.advance(Duration.ofSeconds(10));
        service.expireLeases();

        assertEquals(List.of("m1", "m2", "m3"), service.pull("projects/p1/subscriptions/sub1", 10).stream()
                .map(m -> m.getMessage().getData().toStringUtf8()).toList());
    }

    @Test
    void leaseExpiryWakesStreamingListenersOnlyWhenSomethingExpired() {
        service.createTopic("projects/p1/topics/topic1");
        service.createSubscription("projects/p1/subscriptions/sub1", "projects/p1/topics/topic1", 10);
        service.publish("projects/p1/topics/topic1",
                List.of(PubsubMessage.newBuilder().setData(ByteString.copyFromUtf8("msg")).build()));
        service.pull("projects/p1/subscriptions/sub1", 10);
        AtomicInteger wakeups = new AtomicInteger();
        Runnable unregister = service.registerMessageListener("projects/p1/subscriptions/sub1",
                wakeups::incrementAndGet);

        service.expireLeases();
        assertEquals(0, wakeups.get());

        clock.advance(Duration.ofSeconds(10));
        service.expireLeases();
        assertEquals(1, wakeups.get());

        service.expireLeases();
        assertEquals(1, wakeups.get());
        unregister.run();
    }

    @Test
    void leaseExpiryAfterDeleteAndRecreateDoesNotLeakIntoTheNewSubscription() {
        service.createTopic("projects/p1/topics/topic1");
        service.createSubscription("projects/p1/subscriptions/sub1", "projects/p1/topics/topic1", 10);
        service.publish("projects/p1/topics/topic1",
                List.of(PubsubMessage.newBuilder().setData(ByteString.copyFromUtf8("old")).build()));
        service.pull("projects/p1/subscriptions/sub1", 10);
        service.deleteSubscription("projects/p1/subscriptions/sub1");
        service.createSubscription("projects/p1/subscriptions/sub1", "projects/p1/topics/topic1", 10);

        clock.advance(Duration.ofSeconds(10));
        service.expireLeases();

        assertTrue(service.pull("projects/p1/subscriptions/sub1", 10).isEmpty());
    }

    @Test
    void leaseExpiryAfterDetachDoesNotResurrectTheMessage() {
        service.createTopic("projects/p1/topics/topic1");
        service.createSubscription("projects/p1/subscriptions/sub1", "projects/p1/topics/topic1", 10);
        service.publish("projects/p1/topics/topic1",
                List.of(PubsubMessage.newBuilder().setData(ByteString.copyFromUtf8("msg")).build()));
        service.pull("projects/p1/subscriptions/sub1", 10);
        service.detachSubscription("projects/p1/subscriptions/sub1");

        clock.advance(Duration.ofSeconds(10));
        service.expireLeases();

        assertNothingLeftOnceAttachedAgain("projects/p1/subscriptions/sub1");
    }

    @Test
    void deliveryAttemptCountsNacksAndExpiredDeadlines() {
        service.createTopic("projects/p1/topics/topic1");
        service.createTopic("projects/p1/topics/dlq");
        createDeadLetterSubscription("projects/p1/subscriptions/sub1", "projects/p1/topics/dlq", 10);
        publish("msg");

        ReceivedMessage first = pullOne("projects/p1/subscriptions/sub1");
        assertEquals(1, first.getDeliveryAttempt());
        service.modifyAckDeadline("projects/p1/subscriptions/sub1", List.of(first.getAckId()), 0);
        assertEquals(2, pullOne("projects/p1/subscriptions/sub1").getDeliveryAttempt());
        clock.advance(Duration.ofSeconds(60));
        service.expireLeases();
        assertEquals(3, pullOne("projects/p1/subscriptions/sub1").getDeliveryAttempt());
    }

    @Test
    void deliveryAttemptStaysZeroWithoutADeadLetterPolicy() {
        service.createTopic("projects/p1/topics/topic1");
        service.createSubscription("projects/p1/subscriptions/sub1", "projects/p1/topics/topic1", 60);
        publish("msg");

        ReceivedMessage first = pullOne("projects/p1/subscriptions/sub1");
        assertEquals(0, first.getDeliveryAttempt());
        service.modifyAckDeadline("projects/p1/subscriptions/sub1", List.of(first.getAckId()), 0);
        assertEquals(0, pullOne("projects/p1/subscriptions/sub1").getDeliveryAttempt());
    }

    @Test
    void deliveryAttemptIsCountedPerSubscription() {
        service.createTopic("projects/p1/topics/topic1");
        service.createTopic("projects/p1/topics/dlq");
        createDeadLetterSubscription("projects/p1/subscriptions/sub1", "projects/p1/topics/dlq", 5);
        createDeadLetterSubscription("projects/p1/subscriptions/sub2", "projects/p1/topics/dlq", 5);
        publish("msg");

        for (int i = 0; i < 2; i++) {
            service.modifyAckDeadline("projects/p1/subscriptions/sub1",
                    List.of(pullOne("projects/p1/subscriptions/sub1").getAckId()), 0);
        }

        assertEquals(3, pullOne("projects/p1/subscriptions/sub1").getDeliveryAttempt());
        assertEquals(1, pullOne("projects/p1/subscriptions/sub2").getDeliveryAttempt());
    }

    @Test
    void nackedMessageMovesToTheDeadLetterTopicAfterMaxDeliveryAttempts() {
        service.createTopic("projects/p1/topics/topic1");
        service.createTopic("projects/p1/topics/dlq");
        service.createSubscription("projects/p1/subscriptions/dlq-sub", "projects/p1/topics/dlq", 60);
        createDeadLetterSubscription("projects/p1/subscriptions/sub1", "projects/p1/topics/dlq", 5);
        service.publish("projects/p1/topics/topic1", List.of(PubsubMessage.newBuilder()
                .setData(ByteString.copyFromUtf8("msg"))
                .putAttributes("k", "v")
                .setOrderingKey("key1")
                .build()));

        PubsubMessage original = null;
        for (int attempt = 1; attempt <= 5; attempt++) {
            ReceivedMessage received = pullOne("projects/p1/subscriptions/sub1");
            assertEquals(attempt, received.getDeliveryAttempt());
            original = received.getMessage();
            service.modifyAckDeadline("projects/p1/subscriptions/sub1", List.of(received.getAckId()), 0);
        }

        assertTrue(service.pull("projects/p1/subscriptions/sub1", 10).isEmpty());
        List<ReceivedMessage> dead = service.pull("projects/p1/subscriptions/dlq-sub", 10);
        assertEquals(1, dead.size());
        assertEquals(0, dead.get(0).getDeliveryAttempt());
        PubsubMessage deadLetter = dead.get(0).getMessage();
        assertNotEquals(original.getMessageId(), deadLetter.getMessageId());
        assertEquals("msg", deadLetter.getData().toStringUtf8());
        assertEquals("key1", deadLetter.getOrderingKey());
        Map<String, String> attributes = deadLetter.getAttributesMap();
        assertEquals(5, attributes.size());
        assertEquals("v", attributes.get("k"));
        assertEquals("5", attributes.get("CloudPubSubDeadLetterSourceDeliveryCount"));
        assertEquals("sub1", attributes.get("CloudPubSubDeadLetterSourceSubscription"));
        assertEquals("p1", attributes.get("CloudPubSubDeadLetterSourceSubscriptionProject"));
        String sourcePublishTime = attributes.get("CloudPubSubDeadLetterSourceTopicPublishTime");
        assertTrue(sourcePublishTime.matches("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}\\.\\d{3}\\+00:00"),
                sourcePublishTime);
        Instant publishTime = Instant.ofEpochSecond(
                original.getPublishTime().getSeconds(), original.getPublishTime().getNanos());
        assertEquals(publishTime.truncatedTo(ChronoUnit.MILLIS), OffsetDateTime.parse(sourcePublishTime).toInstant());
    }

    @Test
    void expiredMessageMovesToTheDeadLetterTopicAfterMaxDeliveryAttempts() {
        service.createTopic("projects/p1/topics/topic1");
        service.createTopic("projects/p1/topics/dlq");
        service.createSubscription("projects/p1/subscriptions/dlq-sub", "projects/p1/topics/dlq", 60);
        createDeadLetterSubscription("projects/p1/subscriptions/sub1", "projects/p1/topics/dlq", 5);
        publish("msg");

        for (int attempt = 1; attempt <= 5; attempt++) {
            assertEquals(attempt, pullOne("projects/p1/subscriptions/sub1").getDeliveryAttempt());
            clock.advance(Duration.ofSeconds(60));
            service.expireLeases();
        }

        assertTrue(service.pull("projects/p1/subscriptions/sub1", 10).isEmpty());
        List<ReceivedMessage> dead = service.pull("projects/p1/subscriptions/dlq-sub", 10);
        assertEquals(1, dead.size());
        assertEquals("5", dead.get(0).getMessage().getAttributesMap().get("CloudPubSubDeadLetterSourceDeliveryCount"));
    }

    @Test
    void deliveryAttemptKeepsCountingWhileTheDeadLetterTopicIsMissing() {
        service.createTopic("projects/p1/topics/topic1");
        service.createTopic("projects/p1/topics/dlq");
        createDeadLetterSubscription("projects/p1/subscriptions/sub1", "projects/p1/topics/dlq", 5);
        service.deleteTopic("projects/p1/topics/dlq");
        publish("msg");

        for (int attempt = 1; attempt <= 7; attempt++) {
            ReceivedMessage received = pullOne("projects/p1/subscriptions/sub1");
            assertEquals(attempt, received.getDeliveryAttempt());
            service.modifyAckDeadline("projects/p1/subscriptions/sub1", List.of(received.getAckId()), 0);
        }
    }

    @Test
    void deadLetterTopicDeletedBeforeForwardingRedeliversTheMessage() {
        AtomicReference<String> deleteOnNextGet = new AtomicReference<>();
        InMemoryStorage<String, StoredTopic> topicStore = new InMemoryStorage<>() {
            @Override
            public Optional<StoredTopic> get(String key) {
                Optional<StoredTopic> topic = super.get(key);
                if (key.equals(deleteOnNextGet.get())) {
                    deleteOnNextGet.set(null);
                    delete(key);
                }
                return topic;
            }
        };
        service.shutdownExecutors();
        service = new PubSubService(topicStore, subStore, new InMemoryStorage<>(), iamService, clock);
        service.createTopic("projects/p1/topics/topic1");
        service.createTopic("projects/p1/topics/dlq");
        createDeadLetterSubscription("projects/p1/subscriptions/sub1", "projects/p1/topics/dlq", 5);
        publish("msg");
        for (int attempt = 1; attempt <= 4; attempt++) {
            service.modifyAckDeadline("projects/p1/subscriptions/sub1",
                    List.of(pullOne("projects/p1/subscriptions/sub1").getAckId()), 0);
        }
        ReceivedMessage last = pullOne("projects/p1/subscriptions/sub1");
        assertEquals(5, last.getDeliveryAttempt());

        // The threshold check still sees the topic, and the publish after it does not.
        deleteOnNextGet.set("projects/p1/topics/dlq");
        service.modifyAckDeadline("projects/p1/subscriptions/sub1", List.of(last.getAckId()), 0);

        assertNull(deleteOnNextGet.get());
        assertTrue(topicStore.get("projects/p1/topics/dlq").isEmpty());
        ReceivedMessage redelivered = pullOne("projects/p1/subscriptions/sub1");
        assertEquals("msg", redelivered.getMessage().getData().toStringUtf8());
        assertEquals(6, redelivered.getDeliveryAttempt());
    }

    @Test
    void seekKeepsTheDeliveryAttempt() {
        service.createTopic("projects/p1/topics/topic1");
        service.createTopic("projects/p1/topics/dlq");
        createDeadLetterSubscription("projects/p1/subscriptions/sub1", "projects/p1/topics/dlq", 5);
        publish("msg");
        service.modifyAckDeadline("projects/p1/subscriptions/sub1",
                List.of(pullOne("projects/p1/subscriptions/sub1").getAckId()), 0);
        assertEquals(2, pullOne("projects/p1/subscriptions/sub1").getDeliveryAttempt());

        service.seek("projects/p1/subscriptions/sub1", null, secondsFromNow(-60));

        assertEquals(3, pullOne("projects/p1/subscriptions/sub1").getDeliveryAttempt());
    }

    @Test
    void maxDeliveryAttemptsDefaultsToFive() {
        service.createTopic("projects/p1/topics/topic1");
        service.createTopic("projects/p1/topics/dlq");
        createDeadLetterSubscription("projects/p1/subscriptions/sub1", "projects/p1/topics/dlq", 0);
        assertEquals(5, service.getSubscription("projects/p1/subscriptions/sub1").getMaxDeliveryAttempts());

        service.createSubscription("projects/p1/subscriptions/sub2", "projects/p1/topics/topic1", 60);
        StoredSubscription updated = service.updateSubscription(com.google.pubsub.v1.Subscription.newBuilder()
                        .setName("projects/p1/subscriptions/sub2")
                        .setDeadLetterPolicy(com.google.pubsub.v1.DeadLetterPolicy.newBuilder()
                                .setDeadLetterTopic("projects/p1/topics/dlq"))
                        .build(),
                com.google.protobuf.FieldMask.newBuilder().addPaths("dead_letter_policy").build());
        assertEquals("projects/p1/topics/dlq", updated.getDeadLetterTopic());
        assertEquals(5, updated.getMaxDeliveryAttempts());
    }

    @Test
    void updateWithoutADeadLetterPolicyInTheMaskRemovesIt() {
        service.createTopic("projects/p1/topics/topic1");
        service.createTopic("projects/p1/topics/dlq");
        createDeadLetterSubscription("projects/p1/subscriptions/sub1", "projects/p1/topics/dlq", 5);

        StoredSubscription updated = service.updateSubscription(com.google.pubsub.v1.Subscription.newBuilder()
                        .setName("projects/p1/subscriptions/sub1")
                        .build(),
                com.google.protobuf.FieldMask.newBuilder().addPaths("dead_letter_policy").build());

        assertNull(updated.getDeadLetterTopic());
        publish("msg");
        assertEquals(0, pullOne("projects/p1/subscriptions/sub1").getDeliveryAttempt());
    }

    @Test
    void subscriptionSavedWithZeroMaxDeliveryAttemptsDeadLettersAfterFive() {
        service.createTopic("projects/p1/topics/topic1");
        service.createTopic("projects/p1/topics/dlq");
        service.createSubscription("projects/p1/subscriptions/dlq-sub", "projects/p1/topics/dlq", 60);
        service.createSubscription("projects/p1/subscriptions/sub1", "projects/p1/topics/topic1", 60);
        StoredSubscription saved = subStore.get("projects/p1/subscriptions/sub1").orElseThrow();
        saved.setDeadLetterTopic("projects/p1/topics/dlq");
        saved.setMaxDeliveryAttempts(0);
        subStore.put("projects/p1/subscriptions/sub1", saved);
        publish("msg");

        for (int attempt = 1; attempt <= 4; attempt++) {
            service.modifyAckDeadline("projects/p1/subscriptions/sub1",
                    List.of(pullOne("projects/p1/subscriptions/sub1").getAckId()), 0);
            assertTrue(service.pull("projects/p1/subscriptions/dlq-sub", 10).isEmpty());
        }
        service.modifyAckDeadline("projects/p1/subscriptions/sub1",
                List.of(pullOne("projects/p1/subscriptions/sub1").getAckId()), 0);

        assertEquals(1, service.pull("projects/p1/subscriptions/dlq-sub", 10).size());
    }

    private void createDeadLetterSubscription(String name, String deadLetterTopic, int maxDeliveryAttempts) {
        service.createSubscription(name, "projects/p1/topics/topic1", 60, null, false, null, null, null,
                null, null, null, deadLetterTopic, maxDeliveryAttempts, false, false);
    }

    private void publish(String data) {
        service.publish("projects/p1/topics/topic1",
                List.of(PubsubMessage.newBuilder().setData(ByteString.copyFromUtf8(data)).build()));
    }

    private ReceivedMessage pullOne(String subscription) {
        List<ReceivedMessage> received = service.pull(subscription, 1);
        assertEquals(1, received.size(), "expected one message on " + subscription);
        return received.get(0);
    }

    @Test
    void modifyAckDeadlineRejectsADeadlineOutsideZeroToSixHundredSeconds() {
        service.createTopic("projects/p1/topics/topic1");
        service.createSubscription("projects/p1/subscriptions/sub1", "projects/p1/topics/topic1", 10);

        GcpException tooLong = assertThrows(GcpException.class,
                () -> service.modifyAckDeadline("projects/p1/subscriptions/sub1", List.of("ack"), 601));
        assertEquals("INVALID_ARGUMENT", tooLong.getGcpStatus());
        assertEquals("Invalid ack deadline given (ack_deadline=601). "
                + "The ack deadline must be between 0 and 600 seconds.", tooLong.getMessage());

        GcpException negative = assertThrows(GcpException.class,
                () -> service.modifyAckDeadline("projects/p1/subscriptions/sub1", List.of("ack"), -1));
        assertEquals("INVALID_ARGUMENT", negative.getGcpStatus());
        assertEquals("Invalid ack deadline given (ack_deadline=-1). "
                + "The ack deadline must be between 0 and 600 seconds.", negative.getMessage());
    }

    @Test
    void modifyAckDeadlineRejectsAnEmptyAckIdList() {
        service.createTopic("projects/p1/topics/topic1");
        service.createSubscription("projects/p1/subscriptions/sub1", "projects/p1/topics/topic1", 10);

        GcpException ex = assertThrows(GcpException.class,
                () -> service.modifyAckDeadline("projects/p1/subscriptions/sub1", List.of(), 10));
        assertEquals("INVALID_ARGUMENT", ex.getGcpStatus());
        assertEquals("You have not specified an ack ID in the request.", ex.getMessage());
    }

    @Test
    void modifyAckDeadlineOnMissingSubscriptionThrowsNotFound() {
        GcpException ex = assertThrows(GcpException.class,
                () -> service.modifyAckDeadline("projects/p1/subscriptions/missing", List.of("ack"), 0));
        assertEquals("NOT_FOUND", ex.getGcpStatus());
    }

    @Test
    void ackRequestsAreCheckedForIdsThenTheSubscriptionThenTheDeadlineThenEachId() {
        String subscription = "projects/p1/subscriptions/sub1";
        String missing = "projects/p1/subscriptions/missing";
        service.createTopic("projects/p1/topics/topic1");
        service.createSubscription(subscription, "projects/p1/topics/topic1", 10);
        String noIds = "You have not specified an ack ID in the request.";
        String notFound = "Resource not found (resource=missing).";
        String malformed = "You have passed an invalid ack ID to the service (ack_id=x).";

        assertRefused("INVALID_ARGUMENT", noIds, () -> service.acknowledge(missing, List.of()));
        assertRefused("INVALID_ARGUMENT", noIds, () -> service.modifyAckDeadline(missing, List.of(), 601));
        assertRefused("NOT_FOUND", notFound, () -> service.acknowledge(missing, List.of("x")));
        assertRefused("NOT_FOUND", notFound, () -> service.modifyAckDeadline(missing, List.of("x"), 601));
        assertRefused("INVALID_ARGUMENT", "Invalid ack deadline given (ack_deadline=601). The ack deadline must be"
                + " between 0 and 600 seconds.", () -> service.modifyAckDeadline(subscription, List.of("x"), 601));
        assertRefused("INVALID_ARGUMENT", malformed, () -> service.acknowledge(subscription, List.of("x")));
        assertRefused("INVALID_ARGUMENT", malformed,
                () -> service.modifyAckDeadline(subscription, List.of("x"), 10));
    }

    @Test
    void ackRequestWithOneBadIdChangesNoLease() {
        String subscription = "projects/p1/subscriptions/sub1";
        String other = "projects/p1/subscriptions/sub2";
        service.createTopic("projects/p1/topics/topic1");
        service.createSubscription(subscription, "projects/p1/topics/topic1", 10);
        service.createSubscription(other, "projects/p1/topics/topic1", 10);
        service.publish("projects/p1/topics/topic1",
                List.of(PubsubMessage.newBuilder().setData(ByteString.copyFromUtf8("msg")).build()));
        String ackId = pullOne(subscription).getAckId();
        String foreign = pullOne(other).getAckId();
        String malformedError = "You have passed an invalid ack ID to the service (ack_id=x).";
        String foreignError = "You have passed a subscription that does not belong to the given ack ID (resource="
                + subscription + ").";

        assertRefused("INVALID_ARGUMENT", malformedError,
                () -> service.modifyAckDeadline(subscription, List.of(ackId, "x"), 0));
        assertRefused("INVALID_ARGUMENT", foreignError,
                () -> service.modifyAckDeadline(subscription, List.of(ackId, foreign), 0));
        assertTrue(service.pull(subscription, 10).isEmpty(), "a refused nack must not release the message");
        assertRefused("INVALID_ARGUMENT", malformedError,
                () -> service.acknowledge(subscription, List.of(ackId, "x")));
        assertRefused("INVALID_ARGUMENT", foreignError,
                () -> service.acknowledge(subscription, List.of(ackId, foreign)));

        service.modifyAckDeadline(subscription, List.of(ackId), 0);
        assertEquals("msg", pullOne(subscription).getMessage().getData().toStringUtf8());
    }

    @Test
    void missingOrTakenNameIsReportedByItsId() {
        String topic = "projects/p1/topics/no-topic";
        String subscription = "projects/p1/subscriptions/no-sub";
        String snapshot = "projects/p1/snapshots/no-snap";
        FieldMask labels = FieldMask.newBuilder().addPaths("labels").build();
        service.createTopic(TOPIC);
        service.createSubscription(SUB, TOPIC, 10);
        service.createSnapshot(SNAPSHOT, SUB, null);

        assertNotFound("no-topic",
                () -> service.getTopic(topic),
                () -> service.deleteTopic(topic),
                () -> service.updateTopic(topic, Topic.getDefaultInstance(), labels),
                () -> service.publishRequest(topic, List.of(message("x", "key", "value"))),
                () -> service.publish(topic, List.of(message("x", "key", "value"))),
                () -> service.listTopicSubscriptions(topic),
                () -> service.createSubscription(subscription, topic, 10));
        assertNotFound("no-sub",
                () -> service.getSubscription(subscription),
                () -> service.deleteSubscription(subscription),
                () -> service.updateSubscription(Subscription.newBuilder().setName(subscription).build(), labels),
                () -> service.modifyPushConfig(subscription, PushConfig.getDefaultInstance()),
                () -> service.detachSubscription(subscription),
                () -> service.pull(subscription, 1),
                () -> service.seek(subscription, null, Timestamp.getDefaultInstance()),
                () -> service.seek(subscription, snapshot, null),
                () -> service.createSnapshot(snapshot, subscription, null));
        assertNotFound("no-snap",
                () -> service.seek(SUB, snapshot, null),
                () -> service.getSnapshot(snapshot),
                () -> service.deleteSnapshot(snapshot));
        assertRefused("ALREADY_EXISTS", "Resource already exists in the project (resource=topic1).",
                () -> service.createTopic(TOPIC));
        assertRefused("ALREADY_EXISTS", "Resource already exists in the project (resource=sub1).",
                () -> service.createSubscription(SUB, topic, 10));
        assertRefused("ALREADY_EXISTS", "Resource already exists in the project (resource=snap).",
                () -> service.createSnapshot(SNAPSHOT, subscription, null));
    }

    private static void assertNotFound(String id, Runnable... requests) {
        for (Runnable request : requests) {
            assertRefused("NOT_FOUND", "Resource not found (resource=" + id + ").", request);
        }
    }

    private static void assertRefused(String status, String message, Runnable request) {
        GcpException refused = assertThrows(GcpException.class, request::run);
        assertEquals(status, refused.getGcpStatus());
        assertEquals(message, refused.getMessage());
    }

    // ── IAM policies ───────────────────────────────────────────────────────────

    @Test
    void topicPolicyRoundTripsWithBindingOrderPreserved() {
        service.createTopic("projects/p1/topics/topic1");

        StoredPolicy policy = new StoredPolicy();
        policy.setBindings(List.of(
                Map.of("role", "roles/pubsub.publisher", "members", List.of("serviceAccount:a@p1.iam.gserviceaccount.com")),
                Map.of("role", "roles/pubsub.viewer", "members", List.of("user:b@example.com", "user:c@example.com"))));
        iamService.setPolicy("projects/p1/topics/topic1", policy);

        StoredPolicy read = iamService.getPolicy("projects/p1/topics/topic1");
        assertEquals(2, read.getBindings().size());
        assertEquals("roles/pubsub.publisher", read.getBindings().get(0).get("role"));
        assertEquals("roles/pubsub.viewer", read.getBindings().get(1).get("role"));
        assertEquals(List.of("user:b@example.com", "user:c@example.com"), read.getBindings().get(1).get("members"));
    }

    @Test
    void subscriptionPolicyIndependentOfTopicWithSameShortName() {
        service.createTopic("projects/p1/topics/shared");
        service.createSubscription("projects/p1/subscriptions/shared", "projects/p1/topics/shared", 10);

        StoredPolicy policy = new StoredPolicy();
        policy.setBindings(List.of(Map.of("role", "roles/pubsub.subscriber", "members", List.of("user:s@example.com"))));
        iamService.setPolicy("projects/p1/subscriptions/shared", policy);

        assertTrue(iamService.getPolicy("projects/p1/topics/shared").getBindings().isEmpty());
        assertEquals(1, iamService.getPolicy("projects/p1/subscriptions/shared").getBindings().size());
    }

    @Test
    void unsetPolicyOnExistingTopicReturnsEmptyNotError() {
        service.createTopic("projects/p1/topics/topic1");

        StoredPolicy policy = iamService.getPolicy("projects/p1/topics/topic1");
        assertTrue(policy.getBindings().isEmpty());
        assertEquals("ACAB", policy.getEtag());
    }

    @Test
    void policyOnMissingTopicIsNotFound() {
        GcpException get = assertThrows(GcpException.class,
                () -> iamService.getPolicy("projects/p1/topics/missing"));
        assertEquals(404, get.getHttpStatus());

        GcpException set = assertThrows(GcpException.class,
                () -> iamService.setPolicy("projects/p1/topics/missing", new StoredPolicy()));
        assertEquals(404, set.getHttpStatus());
    }

    @Test
    void policiesAreProjectScoped() {
        service.createTopic("projects/p1/topics/topic");
        service.createTopic("projects/p2/topics/topic");

        StoredPolicy policy = new StoredPolicy();
        policy.setBindings(List.of(Map.of("role", "roles/pubsub.publisher", "members", List.of("user:p1@example.com"))));
        iamService.setPolicy("projects/p1/topics/topic", policy);

        assertEquals(1, iamService.getPolicy("projects/p1/topics/topic").getBindings().size());
        assertTrue(iamService.getPolicy("projects/p2/topics/topic").getBindings().isEmpty());
    }

    @Test
    void deletingTopicClearsPolicySoRecreateStartsEmpty() {
        service.createTopic("projects/p1/topics/topic1");
        StoredPolicy policy = new StoredPolicy();
        policy.setBindings(List.of(Map.of("role", "roles/pubsub.publisher", "members", List.of("user:x@example.com"))));
        iamService.setPolicy("projects/p1/topics/topic1", policy);

        service.deleteTopic("projects/p1/topics/topic1");
        service.createTopic("projects/p1/topics/topic1");

        assertTrue(iamService.getPolicy("projects/p1/topics/topic1").getBindings().isEmpty());
    }

    @Test
    void deletingSubscriptionClearsPolicy() {
        service.createTopic("projects/p1/topics/topic1");
        service.createSubscription("projects/p1/subscriptions/sub1", "projects/p1/topics/topic1", 10);
        StoredPolicy policy = new StoredPolicy();
        policy.setBindings(List.of(Map.of("role", "roles/pubsub.subscriber", "members", List.of("user:x@example.com"))));
        iamService.setPolicy("projects/p1/subscriptions/sub1", policy);

        service.deleteSubscription("projects/p1/subscriptions/sub1");
        service.createSubscription("projects/p1/subscriptions/sub1", "projects/p1/topics/topic1", 10);

        assertTrue(iamService.getPolicy("projects/p1/subscriptions/sub1").getBindings().isEmpty());
    }

    @Test
    void conditionBlockRoundTripsUnchanged() {
        service.createTopic("projects/p1/topics/topic1");

        Map<String, Object> condition = Map.of(
                "expression", "request.time < timestamp('2030-01-01T00:00:00Z')",
                "title", "expiry",
                "description", "temporary grant",
                "location", "policy.tf:12");
        StoredPolicy policy = new StoredPolicy();
        policy.setBindings(List.of(Map.of(
                "role", "roles/pubsub.publisher",
                "members", List.of("user:x@example.com"),
                "condition", condition)));
        iamService.setPolicy("projects/p1/topics/topic1", policy);

        StoredPolicy read = iamService.getPolicy("projects/p1/topics/topic1");
        assertEquals(condition, read.getBindings().get(0).get("condition"));
    }

    private void createFilteredSubscription(String name, String topic, String filter) {
        service.createSubscription(name, topic, 10, null, false, null, filter,
                null, null, null, null, null, 0, false, false);
    }

    private static PubsubMessage message(String data, String attributeKey, String attributeValue) {
        return PubsubMessage.newBuilder()
                .setData(ByteString.copyFromUtf8(data))
                .putAttributes(attributeKey, attributeValue)
                .build();
    }

    @Test
    void failedPushDeliveryIsRetried() throws Exception {
        java.util.concurrent.atomic.AtomicInteger attempts =
                new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.CountDownLatch retryLatch =
                new java.util.concurrent.CountDownLatch(1);

        HttpServer server = HttpServer.create(
                new InetSocketAddress("127.0.0.1", 0), 0);

        server.createContext("/hook", exchange -> {
            int attempt = attempts.incrementAndGet();
            exchange.getRequestBody().readAllBytes();

            if (attempt == 1) {
                exchange.sendResponseHeaders(500, -1);
            } else {
                retryLatch.countDown();
                exchange.sendResponseHeaders(204, -1);
            }

            exchange.close();
        });

        server.start();

        try {
            service.createTopic("projects/p/topics/retry");

            String endpoint = "http" + "://" + "localhost:"
                    + server.getAddress().getPort()
                    + "/hook";

            service.createSubscription(
                    "projects/p/subscriptions/retry",
                    "projects/p/topics/retry",
                    10,
                    null,
                    false,
                    null,
                    null,
                    endpoint,
                    null,
                    null,
                    null,
                    null,
                    0,
                    false,
                    false);

            PubsubMessage message = PubsubMessage.newBuilder()
                    .setData(ByteString.copyFromUtf8("retry-body"))
                    .build();

            service.publish(
                    "projects/p/topics/retry",
                    List.of(message));

            assertTrue(
                    retryLatch.await(5, java.util.concurrent.TimeUnit.SECONDS),
                    "Timed out waiting for push retry");

            assertEquals(2, attempts.get());

            assertEquals(
                    0,
                    service.pull(
                            "projects/p/subscriptions/retry",
                            10).size());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void failedPushDeliveryDoesNotRetryAfterSubscriptionDeletion() throws Exception {
        java.util.concurrent.atomic.AtomicInteger attempts =
                new java.util.concurrent.atomic.AtomicInteger();

        java.util.concurrent.CountDownLatch firstAttempt =
                new java.util.concurrent.CountDownLatch(1);

        HttpServer server = HttpServer.create(
                new InetSocketAddress("127.0.0.1", 0), 0);

        server.createContext("/hook", exchange -> {
            attempts.incrementAndGet();
            exchange.getRequestBody().readAllBytes();
            firstAttempt.countDown();
            exchange.sendResponseHeaders(500, -1);
            exchange.close();
        });

        server.start();

        try {
            service.createTopic("projects/p/topics/retry-delete");

            String endpoint = "http" + "://" + "localhost:"
                    + server.getAddress().getPort()
                    + "/hook";

            String subscription = "projects/p/subscriptions/retry-delete";

            service.createSubscription(
                    subscription,
                    "projects/p/topics/retry-delete",
                    10,
                    null,
                    false,
                    null,
                    null,
                    endpoint,
                    null,
                    null,
                    null,
                    null,
                    0,
                    false,
                    false);

            PubsubMessage message = PubsubMessage.newBuilder()
                    .setData(ByteString.copyFromUtf8("retry-delete-body"))
                    .build();

            service.publish(
                    "projects/p/topics/retry-delete",
                    List.of(message));

            assertTrue(
                    firstAttempt.await(5, java.util.concurrent.TimeUnit.SECONDS),
                    "Timed out waiting for initial push delivery");

            service.deleteSubscription(subscription);

            Thread.sleep(NO_RETRY_WAIT_MS);

            assertEquals(1, attempts.get(),
                    "Deleted subscription must not receive a scheduled retry");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void failedPushDeliveryDoesNotRetryAfterSubscriptionDetachment() throws Exception {
        java.util.concurrent.atomic.AtomicInteger attempts =
                new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.CountDownLatch firstAttempt =
                new java.util.concurrent.CountDownLatch(1);
        HttpServer server = HttpServer.create(
                new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/hook", exchange -> {
            attempts.incrementAndGet();
            exchange.getRequestBody().readAllBytes();
            firstAttempt.countDown();
            exchange.sendResponseHeaders(500, -1);
            exchange.close();
        });
        server.start();
        try {
            service.createTopic("projects/p/topics/retry-detach");
            String endpoint = "http" + "://" + "localhost:"
                    + server.getAddress().getPort()
                    + "/hook";
            String subscription = "projects/p/subscriptions/retry-detach";
            service.createSubscription(
                    subscription,
                    "projects/p/topics/retry-detach",
                    10,
                    null,
                    false,
                    null,
                    null,
                    endpoint,
                    null,
                    null,
                    null,
                    null,
                    0,
                    false,
                    false);
            PubsubMessage message = PubsubMessage.newBuilder()
                    .setData(ByteString.copyFromUtf8("retry-detach-body"))
                    .build();
            service.publish(
                    "projects/p/topics/retry-detach",
                    List.of(message));
            assertTrue(
                    firstAttempt.await(5, java.util.concurrent.TimeUnit.SECONDS),
                    "Timed out waiting for initial push delivery");

            service.detachSubscription(subscription);

            Thread.sleep(NO_RETRY_WAIT_MS);

            assertEquals(1, attempts.get(),
                    "Detached subscription must not receive a scheduled retry");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void pushDeliveryEnvelopeContainsBothIdentityFieldVariants() throws Exception {
        CountDownLatch received = new CountDownLatch(1);
        AtomicReference<String> requestBody = new AtomicReference<>();

        HttpServer server = HttpServer.create(
                new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/hook", exchange -> {
            requestBody.set(new String(
                    exchange.getRequestBody().readAllBytes(),
                    java.nio.charset.StandardCharsets.UTF_8));
            received.countDown();
            exchange.sendResponseHeaders(204, -1);
            exchange.close();
        });
        server.start();

        try {
            service.createTopic("projects/p/topics/envelope-fields");
            String endpoint = "http" + "://" + "localhost:"
                    + server.getAddress().getPort() + "/hook";
            String subscription = "projects/p/subscriptions/envelope-fields";

            service.createSubscription(
                    subscription,
                    "projects/p/topics/envelope-fields",
                    10,
                    null,
                    false,
                    null,
                    null,
                    endpoint,
                    null,
                    null,
                    null,
                    null,
                    0,
                    false,
                    false);

            PubsubMessage message = PubsubMessage.newBuilder()
                    .setData(ByteString.copyFromUtf8("envelope-body"))
                    .build();

            service.publish(
                    "projects/p/topics/envelope-fields",
                    List.of(message));

            assertTrue(
                    received.await(5, TimeUnit.SECONDS),
                    "Timed out waiting for push delivery");

            JsonNode root =
                    CoreJackson.jsonMapper()
                            .readTree(requestBody.get());
            JsonNode pushedMessage =
                    root.get("message");

            assertEquals(
                    pushedMessage.get("messageId").asString(),
                    pushedMessage.get("message_id").asString());
            assertEquals(
                    pushedMessage.get("publishTime").asString(),
                    pushedMessage.get("publish_time").asString());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void pushDeliveryRetriesForNonAcknowledgement2xxStatus() throws Exception {
        AtomicInteger attempts = new AtomicInteger();
        CountDownLatch firstAttempt = new CountDownLatch(1);

        HttpServer server = HttpServer.create(
                new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/hook", exchange -> {
            attempts.incrementAndGet();
            exchange.getRequestBody().readAllBytes();
            firstAttempt.countDown();
            exchange.sendResponseHeaders(203, -1);
            exchange.close();
        });
        server.start();

        try {
            service.createTopic("projects/p/topics/non-ack-2xx");
            String endpoint = "http" + "://" + "localhost:"
                    + server.getAddress().getPort() + "/hook";
            String subscription = "projects/p/subscriptions/non-ack-2xx";

            service.createSubscription(
                    subscription,
                    "projects/p/topics/non-ack-2xx",
                    10,
                    null,
                    false,
                    null,
                    null,
                    endpoint,
                    null,
                    null,
                    null,
                    null,
                    0,
                    false,
                    false);

            PubsubMessage message = PubsubMessage.newBuilder()
                    .setData(ByteString.copyFromUtf8("non-ack-2xx"))
                    .build();

            service.publish(
                    "projects/p/topics/non-ack-2xx",
                    List.of(message));

            assertTrue(
                    firstAttempt.await(5, TimeUnit.SECONDS),
                    "Timed out waiting for initial push delivery");

            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (attempts.get() < 2 && System.nanoTime() < deadline) {
                Thread.sleep(10);
            }

            assertTrue(
                    attempts.get() >= 2,
                    "A 203 response must trigger a retry");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void failedPushDeliveryDoesNotRetryToReplacementSubscription() throws Exception {
        java.util.concurrent.atomic.AtomicInteger oldAttempts =
                new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.atomic.AtomicInteger replacementAttempts =
                new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.CountDownLatch firstAttempt =
                new java.util.concurrent.CountDownLatch(1);

        HttpServer oldServer = HttpServer.create(
                new InetSocketAddress("127.0.0.1", 0), 0);
        oldServer.createContext("/hook", exchange -> {
            oldAttempts.incrementAndGet();
            exchange.getRequestBody().readAllBytes();
            firstAttempt.countDown();
            exchange.sendResponseHeaders(500, -1);
            exchange.close();
        });

        HttpServer replacementServer = HttpServer.create(
                new InetSocketAddress("127.0.0.1", 0), 0);
        replacementServer.createContext("/hook", exchange -> {
            replacementAttempts.incrementAndGet();
            exchange.getRequestBody().readAllBytes();
            exchange.sendResponseHeaders(204, -1);
            exchange.close();
        });

        oldServer.start();
        replacementServer.start();

        try {
            service.createTopic("projects/p/topics/retry-replacement");

            String oldEndpoint = "http" + "://" + "localhost:"
                    + oldServer.getAddress().getPort()
                    + "/hook";
            String replacementEndpoint = "http" + "://" + "localhost:"
                    + replacementServer.getAddress().getPort()
                    + "/hook";
            String subscription =
                    "projects/p/subscriptions/retry-replacement";

            service.createSubscription(
                    subscription,
                    "projects/p/topics/retry-replacement",
                    10,
                    null,
                    false,
                    null,
                    null,
                    oldEndpoint,
                    null,
                    null,
                    null,
                    null,
                    0,
                    false,
                    false);

            PubsubMessage message = PubsubMessage.newBuilder()
                    .setData(ByteString.copyFromUtf8("retry-replacement-body"))
                    .build();

            service.publish(
                    "projects/p/topics/retry-replacement",
                    List.of(message));

            assertTrue(
                    firstAttempt.await(5, java.util.concurrent.TimeUnit.SECONDS),
                    "Timed out waiting for initial push delivery");

            service.deleteSubscription(subscription);

            service.createSubscription(
                    subscription,
                    "projects/p/topics/retry-replacement",
                    10,
                    null,
                    false,
                    null,
                    null,
                    replacementEndpoint,
                    null,
                    null,
                    null,
                    null,
                    0,
                    false,
                    false);

            Thread.sleep(NO_RETRY_WAIT_MS);

            assertEquals(1, oldAttempts.get(),
                    "Original subscription should only receive the initial attempt");
            assertEquals(0, replacementAttempts.get(),
                    "Replacement subscription must not receive a retry for the old subscription");
        } finally {
            oldServer.stop(0);
            replacementServer.stop(0);
        }
    }

    private record PushedRequest(Headers headers, String body) {}

    private String pushAndGetAuthorization(PubSubService.PushOidcToken oidcToken, AtomicReference<String> endpointUsed)
            throws Exception {
        return pushAndCapture(oidcToken, endpointUsed).headers().getFirst("Authorization");
    }

    private PushedRequest pushAndCapture(PubSubService.PushOidcToken oidcToken, AtomicReference<String> endpointUsed)
            throws Exception {
        return pushAndCapture(oidcToken, null, endpointUsed,
                PubsubMessage.newBuilder().setData(ByteString.copyFromUtf8("body")).build());
    }

    private PushedRequest pushAndCapture(PubSubService.PushOidcToken oidcToken, Map<String, Object> wrapper,
            AtomicReference<String> endpointUsed, PubsubMessage message) throws Exception {
        return pushAndCapture(oidcToken, wrapper, endpointUsed, message, UnaryOperator.identity());
    }

    private PushedRequest pushAndCapture(PubSubService.PushOidcToken oidcToken, Map<String, Object> wrapper,
            AtomicReference<String> endpointUsed, PubsubMessage message, UnaryOperator<String> pushEndpoint)
            throws Exception {
        AtomicReference<PushedRequest> received = new AtomicReference<>();
        CountDownLatch delivered = new CountDownLatch(1);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/hook", exchange -> {
            received.set(new PushedRequest(exchange.getRequestHeaders(),
                    new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)));
            exchange.sendResponseHeaders(204, -1);
            exchange.close();
            delivered.countDown();
        });
        server.start();
        PubSubService withCredentials = new PubSubService(new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), iamService, clock, new RecordingRetryExecutor(), PUSH_TIMEOUT,
                credentials());
        try {
            String endpoint = "http://127.0.0.1:" + server.getAddress().getPort() + "/hook";
            endpointUsed.set(endpoint);
            withCredentials.createTopic("projects/p/topics/topic");
            withCredentials.createSubscription("projects/p/subscriptions/sub", "projects/p/topics/topic", 10, null,
                    false, null, null, pushEndpoint.apply(endpoint), oidcToken, null, wrapper, null, null, null, null, 0, false, false);
            withCredentials.publish("projects/p/topics/topic", List.of(message));
            assertTrue(delivered.await(5, TimeUnit.SECONDS), "Timed out waiting for push delivery");
        } finally {
            server.stop(0);
            withCredentials.shutdownExecutors();
        }
        return received.get();
    }

    private static JsonNode bearerClaims(String authorization) throws Exception {
        assertNotNull(authorization, "push request carried no Authorization header");
        assertTrue(authorization.startsWith("Bearer "), authorization);
        String jwt = authorization.substring("Bearer ".length());
        return CoreJackson.jsonMapper().readTree(Base64.getUrlDecoder().decode(jwt.split("\\.")[1]));
    }

    private IamCredentialsService credentials() {
        return IamCredentialsServices.over(iamService, clock);
    }

    @Test
    void pushReachesAnEndpointThatIsNotAPlainUriAndNamesItInTheTokenWithoutTheWhiteSpace() throws Exception {
        AtomicReference<String> endpoint = new AtomicReference<>();

        PushedRequest pushed = pushAndCapture(
                new PubSubService.PushOidcToken("taltap@appspot.gserviceaccount.com", null), null, endpoint,
                PubsubMessage.newBuilder().setData(ByteString.copyFromUtf8("body")).build(),
                url -> " " + url + "/<a>%zz\n");

        assertEquals(endpoint.get() + "/<a>%zz",
                bearerClaims(pushed.headers().getFirst("Authorization")).get("aud").asString());
    }

    // Java reads no host from 127.1, as from a Docker Compose name with an underscore, and resolves it without DNS.
    @Test
    void pushReachesAHostThatJavaReadsNoHostFrom() throws Exception {
        PushedRequest pushed = pushAndCapture(null, null, new AtomicReference<>(),
                PubsubMessage.newBuilder().setData(ByteString.copyFromUtf8("body")).build(),
                url -> url.replace("127.0.0.1", "127.1"));

        assertEquals("body", new String(Base64.getDecoder().decode(CoreJackson.jsonMapper().readTree(pushed.body())
                .path("message").path("data").asString()), StandardCharsets.UTF_8));
    }

    @Test
    void pushWithOidcTokenSendsBearer() throws Exception {
        JsonNode claims = bearerClaims(pushAndGetAuthorization(new PubSubService.PushOidcToken(
                "taltap@appspot.gserviceaccount.com", "https://supply-api.taltap.run"), new AtomicReference<>()));

        assertEquals("https://supply-api.taltap.run", claims.get("aud").asString());
        assertEquals("taltap@appspot.gserviceaccount.com", claims.get("email").asString());
    }

    @Test
    void pushWithOidcTokenWithoutAudienceUsesEndpoint() throws Exception {
        AtomicReference<String> endpoint = new AtomicReference<>();

        JsonNode claims = bearerClaims(pushAndGetAuthorization(
                new PubSubService.PushOidcToken("taltap@appspot.gserviceaccount.com", null), endpoint));

        assertEquals(endpoint.get(), claims.get("aud").asString());
    }

    @Test
    void pushWithoutOidcTokenSendsNoAuthorization() throws Exception {
        assertNull(pushAndGetAuthorization(null, new AtomicReference<>()));
    }

    // GCP never offers h2c on a push; servers such as uvicorn drop the body of an h2c Upgrade request.
    @Test
    void pushToPlainHttpEndpointDoesNotOfferH2cUpgrade() throws Exception {
        PushedRequest pushed = pushAndCapture(null, new AtomicReference<>());

        assertNull(pushed.headers().getFirst("Upgrade"));
        assertNull(pushed.headers().getFirst("HTTP2-Settings"));
        String data = CoreJackson.jsonMapper().readTree(pushed.body()).path("message").path("data").asString();
        assertEquals("body", new String(Base64.getDecoder().decode(data), StandardCharsets.UTF_8));
    }

    @Test
    void pushWithoutAWrapperSendsTheDataAloneAsTheBody() throws Exception {
        PushedRequest pushed = pushAndCapture(null, Map.of("noWrapper", Map.of()), new AtomicReference<>(),
                PubsubMessage.newBuilder().setData(ByteString.copyFromUtf8("{\"a\": 1}"))
                        .putAttributes("Content-Type", "application/json").putAttributes("color", "red").build());

        assertEquals("{\"a\": 1}", pushed.body());
        assertNull(pushed.headers().getFirst("Content-Type"));
        assertNull(pushed.headers().getFirst("color"));
        assertEquals(List.of(), pushed.headers().keySet().stream()
                .filter(name -> name.toLowerCase(Locale.ROOT).startsWith("x-goog-")).toList());
    }

    @Test
    void pushWithoutAWrapperWritesTheMetadataAndTheAttributesAsHeaders() throws Exception {
        PushedRequest pushed = pushAndCapture(
                new PubSubService.PushOidcToken("taltap@appspot.gserviceaccount.com", null),
                Map.of("noWrapper", Map.of("writeMetadata", true)), new AtomicReference<>(),
                PubsubMessage.newBuilder().setData(ByteString.copyFromUtf8("text")).setOrderingKey("key-1")
                        .putAttributes("Content-Type", "text/plain").putAttributes("color", "red")
                        .putAttributes("Authorization", "mine").putAttributes("x-goog-pubsub-message-id", "mine")
                        .putAttributes("no header", "a").putAttributes("host", "elsewhere").build());

        assertEquals("text", pushed.body());
        assertEquals(List.of("text/plain"), pushed.headers().get("Content-Type"));
        assertEquals(List.of("red"), pushed.headers().get("color"));
        assertEquals("projects/p/subscriptions/sub", pushed.headers().getFirst("x-goog-pubsub-subscription-name"));
        assertEquals("key-1", pushed.headers().getFirst("x-goog-pubsub-ordering-key"));
        assertEquals(clock.instant(), Instant.parse(pushed.headers().getFirst("x-goog-pubsub-publish-time")));
        // The attributes do not replace what Pub/Sub writes, and those that cannot be a header are left out.
        assertEquals(1, pushed.headers().get("x-goog-pubsub-message-id").size());
        assertNotEquals("mine", pushed.headers().getFirst("x-goog-pubsub-message-id"));
        assertEquals(1, pushed.headers().get("Authorization").size());
        assertEquals("taltap@appspot.gserviceaccount.com",
                bearerClaims(pushed.headers().getFirst("Authorization")).get("email").asString());
        assertTrue(pushed.headers().getFirst("Host").startsWith("127.0.0.1:"));
    }

    @Test
    void pushWithoutAWrapperWritesNoOrderingKeyHeaderForAMessageWithoutOne() throws Exception {
        PushedRequest pushed = pushAndCapture(null, Map.of("noWrapper", Map.of("writeMetadata", true)),
                new AtomicReference<>(), PubsubMessage.newBuilder().putAttributes("color", "red").build());

        assertEquals("", pushed.body());
        assertNotNull(pushed.headers().getFirst("x-goog-pubsub-message-id"));
        assertNull(pushed.headers().getFirst("x-goog-pubsub-ordering-key"));
    }

    @Test
    void pushWithThePubSubWrapperSendsTheEnvelope() throws Exception {
        PushedRequest pushed = pushAndCapture(null, Map.of("pubsubWrapper", Map.of()), new AtomicReference<>(),
                PubsubMessage.newBuilder().setData(ByteString.copyFromUtf8("body")).build());

        assertEquals("application/json", pushed.headers().getFirst("Content-Type"));
        assertTrue(CoreJackson.jsonMapper().readTree(pushed.body()).has("message"));
    }

    private final List<Long> pushArrivalsNanos = Collections.synchronizedList(new ArrayList<>());
    private final List<String> pushBodies = Collections.synchronizedList(new ArrayList<>());
    private final CountDownLatch firstPushArrived = new CountDownLatch(1);
    private final CountDownLatch releasePushHandlers = new CountDownLatch(1);
    private ExecutorService pushServerExecutor;

    // A handler holding for holdMs waits on a latch that cleanup releases, so none outlives the test.
    private HttpServer failingPushServer(AtomicInteger hits, long holdMs) throws Exception {
        pushServerExecutor = Executors.newCachedThreadPool();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(pushServerExecutor);
        server.createContext("/hook", exchange -> {
            pushBodies.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            hits.incrementAndGet();
            pushArrivalsNanos.add(System.nanoTime());
            firstPushArrived.countDown();
            try {
                if (holdMs > 0) {
                    releasePushHandlers.await(holdMs, TimeUnit.MILLISECONDS);
                }
                exchange.sendResponseHeaders(503, -1);
            } catch (InterruptedException | IOException ignored) {
                // The client gave up on this request.
            } finally {
                exchange.close();
            }
        });
        server.start();
        return server;
    }

    private void stopPushServer(HttpServer server) {
        releasePushHandlers.countDown();
        server.stop(0);
        pushServerExecutor.shutdownNow();
    }

    private void createPushSubscription(HttpServer server, Map<String, Object> retryPolicy,
            String deadLetterTopic, int maxDeliveryAttempts) {
        boolean belowMinimum = maxDeliveryAttempts > 0 && maxDeliveryAttempts < 5;
        service.createSubscription("projects/p1/subscriptions/push", "projects/p1/topics/topic1", 10, null, false,
                null, null, "http://localhost:" + server.getAddress().getPort() + "/hook", null, null, retryPolicy,
                deadLetterTopic, belowMinimum ? 5 : maxDeliveryAttempts, false, false);
        if (belowMinimum) {
            // Fewer attempts than a request may ask for keep these tests short.
            StoredSubscription saved = subStore.get("projects/p1/subscriptions/push").orElseThrow();
            saved.setMaxDeliveryAttempts(maxDeliveryAttempts);
            subStore.put("projects/p1/subscriptions/push", saved);
        }
    }

    private void awaitRetries(int count) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (retryExecutor.delays.size() < count && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertTrue(retryExecutor.delays.size() >= count, "retries scheduled: " + retryExecutor.delays);
    }

    private void awaitPushSettled(String messageId) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (service.pendingPushDeliveries("projects/p1/subscriptions/push", messageId) != 0
                && System.nanoTime() < deadline) {
            Thread.sleep(5);
        }
        assertEquals(0, service.pendingPushDeliveries("projects/p1/subscriptions/push", messageId));
    }

    private String publishAndGetId(String data) {
        return service.publish("projects/p1/topics/topic1",
                List.of(PubsubMessage.newBuilder().setData(ByteString.copyFromUtf8(data)).build())).get(0);
    }

    @Test
    void pendingPushRetryStopsAfterSwitchToEmptyPushConfig() throws Exception {
        service.createTopic(TOPIC);
        AtomicInteger hits = new AtomicInteger();
        HttpServer server = failingPushServer(hits, 0);
        CountDownLatch releaseRetry = new CountDownLatch(1);
        try {
            // Hold the scheduler's only worker until the failed push has queued its retry.
            retryExecutor.submit(() -> releaseRetry.await(30, TimeUnit.SECONDS));
            createPushSubscription(server, null, null, 0);
            String messageId = publishAndGetId("m");
            awaitRetries(1);

            service.modifyPushConfig("projects/p1/subscriptions/push", PushConfig.getDefaultInstance());
            releaseRetry.countDown();

            awaitPushSettled(messageId);
            assertEquals(1, hits.get());
            assertEquals(1, retryExecutor.delays.size());
        } finally {
            releaseRetry.countDown();
            stopPushServer(server);
        }
    }

    @Test
    void pushRetryUsesRetryPolicyBackoff() throws Exception {
        service.createTopic("projects/p1/topics/topic1");
        AtomicInteger hits = new AtomicInteger();
        HttpServer server = failingPushServer(hits, 0);
        try {
            createPushSubscription(server, Map.of("minimumBackoff", "10s", "maximumBackoff", "600s"), null, 0);

            publish("m");
            awaitRetries(3);

            assertEquals(List.of(Duration.ofSeconds(10), Duration.ofSeconds(20), Duration.ofSeconds(40)),
                    List.copyOf(retryExecutor.delays).subList(0, 3));
            assertEquals(600_000_000_000L, SubscriptionRetryPolicy.pushBackoffNanos(
                    Map.of("minimumBackoff", "10s", "maximumBackoff", "600s"), 200));
        } finally {
            stopPushServer(server);
        }
    }

    @Test
    void pushRetryWithoutRetryPolicyUsesPushBackoff() throws Exception {
        service.createTopic("projects/p1/topics/topic1");
        AtomicInteger hits = new AtomicInteger();
        HttpServer server = failingPushServer(hits, 0);
        try {
            createPushSubscription(server, null, null, 0);

            publish("m");
            awaitRetries(1);

            assertEquals(Duration.ofMillis(100), retryExecutor.delays.get(0));
            assertEquals(60_000_000_000L, SubscriptionRetryPolicy.pushBackoffNanos(null, 200));
        } finally {
            stopPushServer(server);
        }
    }

    @Test
    void pushRetryWithZeroMinimumBackoffUsesPushBackoff() throws Exception {
        service.createTopic("projects/p1/topics/topic1");
        AtomicInteger hits = new AtomicInteger();
        HttpServer server = failingPushServer(hits, 0);
        try {
            createPushSubscription(server, Map.of("minimumBackoff", "0s", "maximumBackoff", "600s"), null, 0);

            publish("m");
            awaitRetries(3);

            assertEquals(List.of(Duration.ofMillis(100), Duration.ofMillis(200), Duration.ofMillis(400)),
                    List.copyOf(retryExecutor.delays).subList(0, 3));
        } finally {
            stopPushServer(server);
        }
    }

    @Test
    void pushFailureDeadLettersAfterMaxDeliveryAttempts() throws Exception {
        service.createTopic("projects/p1/topics/topic1");
        service.createTopic("projects/p1/topics/dlq");
        service.createSubscription("projects/p1/subscriptions/dlq-sub", "projects/p1/topics/dlq", 60);
        AtomicInteger hits = new AtomicInteger();
        HttpServer server = failingPushServer(hits, 0);
        try {
            createPushSubscription(server, null, "projects/p1/topics/dlq", 5);

            String messageId = publishAndGetId("m");
            awaitPushSettled(messageId);

            assertEquals(5, hits.get());
            ReceivedMessage dead = pullOne("projects/p1/subscriptions/dlq-sub");
            Map<String, String> attributes = dead.getMessage().getAttributesMap();
            assertEquals("push", attributes.get("CloudPubSubDeadLetterSourceSubscription"));
            assertEquals("5", attributes.get("CloudPubSubDeadLetterSourceDeliveryCount"));
            Thread.sleep(NO_RETRY_WAIT_MS);
            assertEquals(5, hits.get(), "no further push after dead-lettering");
            assertEquals(0, service.pendingPushDeliveries("projects/p1/subscriptions/push", messageId));
        } finally {
            stopPushServer(server);
        }
    }

    @Test
    void pushSubscriptionDeletedDuringFinalAttemptIsNotDeadLettered() throws Exception {
        service.createTopic("projects/p1/topics/topic1");
        service.createTopic("projects/p1/topics/dlq");
        service.createSubscription("projects/p1/subscriptions/dlq-sub", "projects/p1/topics/dlq", 60);
        HttpServer server = failingPushServer(new AtomicInteger(), 30_000);
        try {
            createPushSubscription(server, null, "projects/p1/topics/dlq", 1);
            String messageId = publishAndGetId("m");
            assertTrue(firstPushArrived.await(10, TimeUnit.SECONDS));

            service.deleteSubscription("projects/p1/subscriptions/push");
            releasePushHandlers.countDown();
            assertTrue(service.drainPushDeliveries(Duration.ofSeconds(10)), "the final attempt ended");

            assertEquals(0, service.pull("projects/p1/subscriptions/dlq-sub", 10).size());
            assertEquals(0, service.pendingPushDeliveries("projects/p1/subscriptions/push", messageId));
        } finally {
            stopPushServer(server);
        }
    }

    @Test
    void pushSubscriptionDetachedDuringFinalAttemptIsNotDeadLettered() throws Exception {
        service.createTopic("projects/p1/topics/topic1");
        service.createTopic("projects/p1/topics/dlq");
        service.createSubscription("projects/p1/subscriptions/dlq-sub", "projects/p1/topics/dlq", 60);
        HttpServer server = failingPushServer(new AtomicInteger(), 30_000);
        try {
            createPushSubscription(server, null, "projects/p1/topics/dlq", 1);
            String messageId = publishAndGetId("m");
            assertTrue(firstPushArrived.await(10, TimeUnit.SECONDS));

            service.detachSubscription("projects/p1/subscriptions/push");
            releasePushHandlers.countDown();
            assertTrue(service.drainPushDeliveries(Duration.ofSeconds(10)), "the final attempt ended");

            assertEquals(0, service.pull("projects/p1/subscriptions/dlq-sub", 10).size());
            assertEquals(0, service.pendingPushDeliveries("projects/p1/subscriptions/push", messageId));
        } finally {
            stopPushServer(server);
        }
    }

    @Test
    void pushBackoffBelowOneMillisecondTakesThePushBackoffInstead() {
        Map<String, Object> policy = Map.of("minimumBackoff", "0.0005s", "maximumBackoff", "1s");

        long first = SubscriptionRetryPolicy.pushBackoffNanos(policy, 1);
        long second = SubscriptionRetryPolicy.pushBackoffNanos(policy, 2);

        assertEquals(100_000_000L, first);
        assertEquals(200_000_000L, second);
        assertEquals(60_000_000_000L, SubscriptionRetryPolicy.pushBackoffNanos(policy, 100));
    }

    @Test
    void pushBackoffIsTheLargerOfRetryPolicyAndPushBackoff() {
        Map<String, Object> policy = Map.of("minimumBackoff", "0.15s", "maximumBackoff", "1s");

        assertEquals(150_000_000L, SubscriptionRetryPolicy.pushBackoffNanos(policy, 1));
        assertEquals(1_000_000_000L, SubscriptionRetryPolicy.pushBackoffNanos(policy, 4));
        assertEquals(3_200_000_000L, SubscriptionRetryPolicy.pushBackoffNanos(policy, 6));
    }

    @Test
    void pushTimeoutCountsAsFailedAttempt() throws Exception {
        service.shutdownExecutors();
        service = newService(Duration.ofMillis(200));
        service.createTopic("projects/p1/topics/topic1");
        service.createTopic("projects/p1/topics/dlq");
        service.createSubscription("projects/p1/subscriptions/dlq-sub", "projects/p1/topics/dlq", 60);
        AtomicInteger hits = new AtomicInteger();
        HttpServer server = failingPushServer(hits, 3000);
        try {
            createPushSubscription(server, null, "projects/p1/topics/dlq", 2);

            long publishedAtNanos = System.nanoTime();
            String messageId = publishAndGetId("m");
            awaitPushSettled(messageId);

            // Correct code retries after the timeout plus the retry delay; an overlapping retry would come after the
            // retry delay alone.
            assertEquals(2, pushArrivalsNanos.size());
            assertTrue(pushArrivalsNanos.get(1) - publishedAtNanos >= Duration.ofMillis(200).toNanos(),
                    "the retry waited for the previous attempt to time out");
            assertEquals(1, retryExecutor.delays.size(), "the first timeout was retried");
            ReceivedMessage dead = pullOne("projects/p1/subscriptions/dlq-sub");
            assertEquals("2", dead.getMessage().getAttributesMap().get("CloudPubSubDeadLetterSourceDeliveryCount"));
        } finally {
            stopPushServer(server);
        }
    }

    @Test
    void pushRequestTimeoutFollowsTheSubscriptionAckDeadline() {
        service.shutdownExecutors();
        service = newService(null);
        service.createTopic("projects/p1/topics/topic1");
        service.createSubscription("projects/p1/subscriptions/push", "projects/p1/topics/topic1", 45, null, false,
                null, null, "http://localhost:1/hook", null, null, null, null, 0, false, false);

        StoredSubscription subscription = service.getSubscription("projects/p1/subscriptions/push");

        assertEquals(Duration.ofSeconds(45), service.pushRequestTimeout(subscription));
    }

    @Test
    void pushRequestTimeoutStaysWithinTheAckDeadlineRange() {
        service.shutdownExecutors();
        service = newService(null);
        service.createTopic("projects/p1/topics/topic1");
        service.createSubscription("projects/p1/subscriptions/push", "projects/p1/topics/topic1", 600, null, false,
                null, null, "http://localhost:1/hook", null, null, null, null, 0, false, false);

        // No request stores this deadline. A subscription saved before the range was checked can have it.
        StoredSubscription subscription = service.getSubscription("projects/p1/subscriptions/push");
        subscription.setAckDeadlineSeconds(3600);

        assertEquals(Duration.ofSeconds(600), service.pushRequestTimeout(subscription));
    }

    @Test
    void pushSettlesOnTheStatusWithoutWaitingForAStalledBody() throws Exception {
        service.createTopic("projects/p1/topics/topic1");
        pushServerExecutor = Executors.newCachedThreadPool();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(pushServerExecutor);
        server.createContext("/hook", exchange -> {
            exchange.getRequestBody().readAllBytes();
            exchange.sendResponseHeaders(200, 10);
            exchange.getResponseBody().flush();
            try {
                releasePushHandlers.await(30, TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
                // The test is over.
            } finally {
                exchange.close();
            }
        });
        server.start();
        try {
            createPushSubscription(server, null, null, 0);

            String messageId = publishAndGetId("m");

            awaitPushSettled(messageId);
        } finally {
            stopPushServer(server);
        }
    }

    @Test
    void pushBodyCarriesDeliveryAttemptWithDeadLetterPolicy() throws Exception {
        service.createTopic("projects/p1/topics/topic1");
        service.createTopic("projects/p1/topics/dlq");
        HttpServer server = failingPushServer(new AtomicInteger(), 0);
        try {
            createPushSubscription(server, null, "projects/p1/topics/dlq", 3);

            String messageId = publishAndGetId("m");
            awaitPushSettled(messageId);

            List<Integer> attempts = new ArrayList<>();
            for (String body : List.copyOf(pushBodies)) {
                attempts.add(CoreJackson.jsonMapper().readTree(body).get("deliveryAttempt").asInt());
            }
            assertEquals(List.of(1, 2, 3), attempts);
        } finally {
            stopPushServer(server);
        }
    }

    @Test
    void pushBodyOmitsDeliveryAttemptWithoutDeadLetterPolicy() throws Exception {
        service.createTopic("projects/p1/topics/topic1");
        HttpServer server = failingPushServer(new AtomicInteger(), 0);
        try {
            createPushSubscription(server, null, null, 0);

            publishAndGetId("m");

            assertTrue(firstPushArrived.await(5, TimeUnit.SECONDS), "Timed out waiting for push delivery");
            JsonNode root = CoreJackson.jsonMapper().readTree(pushBodies.get(0));
            assertTrue(root.has("message"));
            assertFalse(root.has("deliveryAttempt"));
        } finally {
            stopPushServer(server);
        }
    }

    @Test
    void pushDeadLetterToTopicWithoutSubscriptionDropsMessage() throws Exception {
        service.createTopic("projects/p1/topics/topic1");
        service.createTopic("projects/p1/topics/dlq");
        AtomicInteger hits = new AtomicInteger();
        HttpServer server = failingPushServer(hits, 0);
        try {
            createPushSubscription(server, null, "projects/p1/topics/dlq", 2);

            String messageId = publishAndGetId("m");
            awaitPushSettled(messageId);
            Thread.sleep(NO_RETRY_WAIT_MS);

            assertEquals(2, hits.get());
        } finally {
            stopPushServer(server);
        }
    }

    @Test
    void pushSubscriptionDeliversMessageToPushEndpoint() throws Exception {
        AtomicReference<String> body = new AtomicReference<>();
        java.util.concurrent.CountDownLatch deliveryLatch =
                new java.util.concurrent.CountDownLatch(1);

        HttpServer server = HttpServer.create(
                new InetSocketAddress("127.0.0.1", 0), 0);

        server.createContext("/hook", exchange -> {
            body.set(new String(
                    exchange.getRequestBody().readAllBytes(),
                    StandardCharsets.UTF_8));
            deliveryLatch.countDown();
            exchange.sendResponseHeaders(204, -1);
            exchange.close();
        });

        server.start();

        try {
            service.createTopic("projects/p/topics/topic");

            String endpoint = "http" + "://" + "localhost:"
                    + server.getAddress().getPort()
                    + "/hook";

            service.createSubscription(
                    "projects/p/subscriptions/sub",
                    "projects/p/topics/topic",
                    10,
                    null,
                    false,
                    null,
                    null,
                    endpoint,
                    null,
                    null,
                    null,
                    null,
                    0,
                    false,
                    false);

            PubsubMessage message = PubsubMessage.newBuilder()
                    .setData(ByteString.copyFromUtf8("body"))
                    .putAttributes("key", "value")
                    .setOrderingKey("orders")
                    .build();

            service.publish("projects/p/topics/topic", List.of(message));

            assertTrue(
                    deliveryLatch.await(5, java.util.concurrent.TimeUnit.SECONDS),
                    "Timed out waiting for push delivery");
            assertNotNull(body.get());

            JsonNode envelope = CoreJackson.jsonMapper().readTree(body.get());

            assertEquals(
                    "Ym9keQ==",
                    envelope.get("message").get("data").asString());
            assertEquals(
                    "value",
                    envelope.get("message")
                            .get("attributes")
                            .get("key")
                            .asString());
            assertEquals(
                    "projects/p/subscriptions/sub",
                    envelope.get("subscription").asString());
            assertTrue(envelope.get("message").has("messageId"));
            assertTrue(envelope.get("message").has("publishTime"));
            assertEquals(
                    "orders",
                    envelope.get("message").get("orderingKey").asString());

            assertEquals(
                    0,
                    service.pull(
                            "projects/p/subscriptions/sub",
                            10).size());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void seekToTimePurgesMessagesPublishedBeforeIt() {
        service.createTopic("projects/p1/topics/topic1");
        service.createSubscription("projects/p1/subscriptions/sub1", "projects/p1/topics/topic1", 10);

        service.publish("projects/p1/topics/topic1",
                List.of(PubsubMessage.newBuilder().setData(ByteString.copyFromUtf8("old")).build()));

        Timestamp seekTime = Timestamp.newBuilder()
                .setSeconds(clock.instant().getEpochSecond() + 60)
                .build();
        service.seek("projects/p1/subscriptions/sub1", null, seekTime);

        service.publish("projects/p1/topics/topic1",
                List.of(PubsubMessage.newBuilder().setData(ByteString.copyFromUtf8("new")).build()));

        List<ReceivedMessage> messages = service.pull("projects/p1/subscriptions/sub1", 10);
        assertEquals(1, messages.size());
        assertEquals("new", messages.get(0).getMessage().getData().toStringUtf8());
    }

    @Test
    void seekToPastTimeRedeliversUnackedMessagesPublishedAfterIt() {
        service.createTopic("projects/p1/topics/topic1");
        service.createSubscription("projects/p1/subscriptions/sub1", "projects/p1/topics/topic1", 10);

        Timestamp seekTime = Timestamp.newBuilder()
                .setSeconds(clock.instant().getEpochSecond() - 60)
                .build();
        service.publish("projects/p1/topics/topic1",
                List.of(PubsubMessage.newBuilder().setData(ByteString.copyFromUtf8("in-flight")).build()));
        assertEquals(1, service.pull("projects/p1/subscriptions/sub1", 10).size());

        service.seek("projects/p1/subscriptions/sub1", null, seekTime);

        List<ReceivedMessage> messages = service.pull("projects/p1/subscriptions/sub1", 10);
        assertEquals(1, messages.size());
        assertEquals("in-flight", messages.get(0).getMessage().getData().toStringUtf8());
    }

    @Test
    void ackBeforeSeekKeepsMessageAcknowledged() {
        service.createTopic("projects/p1/topics/topic1");
        service.createSubscription("projects/p1/subscriptions/sub1", "projects/p1/topics/topic1", 10);
        service.publish("projects/p1/topics/topic1",
                List.of(PubsubMessage.newBuilder().setData(ByteString.copyFromUtf8("acked")).build()));
        List<ReceivedMessage> first = service.pull("projects/p1/subscriptions/sub1", 10);
        service.acknowledge("projects/p1/subscriptions/sub1", List.of(first.get(0).getAckId()));

        service.seek("projects/p1/subscriptions/sub1", null, secondsFromNow(-60));

        assertEquals(0, service.pull("projects/p1/subscriptions/sub1", 10).size());
    }

    @Test
    void ackAfterSeekWithOldAckIdDoesNotDropRedeliveredMessage() {
        service.createTopic("projects/p1/topics/topic1");
        service.createSubscription("projects/p1/subscriptions/sub1", "projects/p1/topics/topic1", 10);
        service.publish("projects/p1/topics/topic1",
                List.of(PubsubMessage.newBuilder().setData(ByteString.copyFromUtf8("m")).build()));
        String oldAckId = service.pull("projects/p1/subscriptions/sub1", 10).get(0).getAckId();

        service.seek("projects/p1/subscriptions/sub1", null, secondsFromNow(-60));
        service.acknowledge("projects/p1/subscriptions/sub1", List.of(oldAckId));

        List<ReceivedMessage> again = service.pull("projects/p1/subscriptions/sub1", 10);
        assertEquals(1, again.size());
        assertNotEquals(oldAckId, again.get(0).getAckId());
    }

    @Test
    void seekThatRequeuesMessagesWakesStreamingListeners() {
        service.createTopic("projects/p1/topics/topic1");
        service.createSubscription("projects/p1/subscriptions/sub1", "projects/p1/topics/topic1", 10);
        service.publish("projects/p1/topics/topic1",
                List.of(PubsubMessage.newBuilder().setData(ByteString.copyFromUtf8("m")).build()));
        service.pull("projects/p1/subscriptions/sub1", 10);
        AtomicInteger wakeups = new AtomicInteger();
        Runnable unregister = service.registerMessageListener("projects/p1/subscriptions/sub1",
                wakeups::incrementAndGet);

        service.seek("projects/p1/subscriptions/sub1", null, secondsFromNow(60));
        assertEquals(0, wakeups.get());

        service.publish("projects/p1/topics/topic1",
                List.of(PubsubMessage.newBuilder().setData(ByteString.copyFromUtf8("n")).build()));
        service.pull("projects/p1/subscriptions/sub1", 10);
        wakeups.set(0);
        service.seek("projects/p1/subscriptions/sub1", null, secondsFromNow(-60));
        assertEquals(1, wakeups.get());
        unregister.run();
    }

    @Test
    void seekWithOutOfRangeTimeIsRejectedAndKeepsInFlightMessage() {
        service.createTopic("projects/p1/topics/topic1");
        service.createSubscription("projects/p1/subscriptions/sub1", "projects/p1/topics/topic1", 10);
        service.publish("projects/p1/topics/topic1",
                List.of(PubsubMessage.newBuilder().setData(ByteString.copyFromUtf8("m")).build()));
        assertEquals(1, service.pull("projects/p1/subscriptions/sub1", 10).size());

        Timestamp invalid = Timestamp.newBuilder().setSeconds(Long.MAX_VALUE).build();
        assertThrows(GcpException.class, () -> service.seek("projects/p1/subscriptions/sub1", null, invalid));

        assertEquals(0, service.pull("projects/p1/subscriptions/sub1", 10).size());
        service.seek("projects/p1/subscriptions/sub1", null, secondsFromNow(-60));
        assertEquals(1, service.pull("projects/p1/subscriptions/sub1", 10).size());
    }

    @Test
    void seekToPastTimeRedeliversInPublishOrder() {
        service.createTopic("projects/p1/topics/topic1");
        service.createSubscription("projects/p1/subscriptions/sub1", "projects/p1/topics/topic1", 10);
        List<PubsubMessage> batch = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            batch.add(PubsubMessage.newBuilder().setData(ByteString.copyFromUtf8("o" + i)).build());
        }
        service.publish("projects/p1/topics/topic1", batch);
        service.publish("projects/p1/topics/topic1",
                List.of(PubsubMessage.newBuilder().setData(ByteString.copyFromUtf8("o8")).build()));
        assertEquals(9, service.pull("projects/p1/subscriptions/sub1", 10).size());

        service.seek("projects/p1/subscriptions/sub1", null, secondsFromNow(-60));

        List<String> redelivered = service.pull("projects/p1/subscriptions/sub1", 10).stream()
                .map(m -> m.getMessage().getData().toStringUtf8())
                .toList();
        assertEquals(List.of("o0", "o1", "o2", "o3", "o4", "o5", "o6", "o7", "o8"), redelivered);
    }

    @Test
    void seekToExactPublishTimeKeepsTheMessage() {
        service.createTopic("projects/p1/topics/topic1");
        service.createSubscription("projects/p1/subscriptions/sub1", "projects/p1/topics/topic1", 10);
        service.publish("projects/p1/topics/topic1",
                List.of(PubsubMessage.newBuilder().setData(ByteString.copyFromUtf8("at")).build()));
        Timestamp publishTime = service.pull("projects/p1/subscriptions/sub1", 10).get(0).getMessage().getPublishTime();

        service.seek("projects/p1/subscriptions/sub1", null, publishTime);

        List<ReceivedMessage> messages = service.pull("projects/p1/subscriptions/sub1", 10);
        assertEquals(1, messages.size());
        assertEquals("at", messages.get(0).getMessage().getData().toStringUtf8());
    }

    @Test
    void seekDuringAPullStillDropsTheMessageThePullTookFromTheQueue() throws Exception {
        service.createTopic("projects/p1/topics/topic1");
        service.createSubscription("projects/p1/subscriptions/sub1", "projects/p1/topics/topic1", 10);
        service.publish("projects/p1/topics/topic1",
                List.of(PubsubMessage.newBuilder().setData(ByteString.copyFromUtf8("old")).build()));
        CountDownLatch pullTookTheMessage = new CountDownLatch(1);
        CountDownLatch releasePull = new CountDownLatch(1);
        // pull reads the clock after taking the message from the queue and before leasing it.
        clock.onNextRead(() -> {
            pullTookTheMessage.countDown();
            await(releasePull);
        });
        AtomicReference<Thread> seekThread = new AtomicReference<>();

        try (ExecutorService executor = Executors.newFixedThreadPool(2)) {
            try {
                Future<List<ReceivedMessage>> pull =
                        executor.submit(() -> service.pull("projects/p1/subscriptions/sub1", 10));
                assertTrue(pullTookTheMessage.await(5, TimeUnit.SECONDS));
                Future<?> seek = executor.submit(() -> {
                    seekThread.set(Thread.currentThread());
                    service.seek("projects/p1/subscriptions/sub1", null, secondsFromNow(60));
                });
                awaitSeekDoneOrBlocked(seekThread, seek);
                releasePull.countDown();
                assertEquals(1, pull.get(5, TimeUnit.SECONDS).size());
                seek.get(5, TimeUnit.SECONDS);
            } finally {
                releasePull.countDown();
            }
        }

        clock.advance(Duration.ofSeconds(10));
        service.expireLeases();
        assertTrue(service.pull("projects/p1/subscriptions/sub1", 10).isEmpty());
    }

    @Test
    void seekWaitsForALeaseExpiryInProgressAndDropsWhatItRequeued() throws Exception {
        service.createTopic("projects/p1/topics/topic1");
        service.createSubscription("projects/p1/subscriptions/sub1", "projects/p1/topics/topic1", 10);
        service.publish("projects/p1/topics/topic1",
                List.of(PubsubMessage.newBuilder().setData(ByteString.copyFromUtf8("old")).build()));
        service.pull("projects/p1/subscriptions/sub1", 10);
        clock.advance(Duration.ofSeconds(10));
        CountDownLatch expiryStarted = new CountDownLatch(1);
        CountDownLatch releaseExpiry = new CountDownLatch(1);
        clock.onNextRead(() -> {
            expiryStarted.countDown();
            await(releaseExpiry);
        });
        AtomicReference<Thread> seekThread = new AtomicReference<>();

        try (ExecutorService executor = Executors.newFixedThreadPool(2)) {
            try {
                Future<?> expiry = executor.submit(service::expireLeases);
                assertTrue(expiryStarted.await(5, TimeUnit.SECONDS));
                Future<?> seek = executor.submit(() -> {
                    seekThread.set(Thread.currentThread());
                    service.seek("projects/p1/subscriptions/sub1", null, secondsFromNow(60));
                });
                awaitSeekDoneOrBlocked(seekThread, seek);
                assertFalse(seek.isDone(), "seek ran while the expiry sweep was moving leases");
                releaseExpiry.countDown();
                expiry.get(5, TimeUnit.SECONDS);
                seek.get(5, TimeUnit.SECONDS);
            } finally {
                releaseExpiry.countDown();
            }
        }

        assertTrue(service.pull("projects/p1/subscriptions/sub1", 10).isEmpty());
    }

    // ── Deleted topic ──────────────────────────────────────────────────────────

    private static final String NEW_SUB = "projects/p1/subscriptions/sub2";
    private static final String ON_DELETED_TOPIC = "The operation could not be completed because the requested"
            + " subscription is attached to a deleted topic.";

    private static String anotherTopic(String subscriptionTopic, String snapshotTopic) {
        return "The subscription's topic (" + subscriptionTopic + ") is different from that of the snapshot ("
                + snapshotTopic + "); they must match in order for Seek work. Note that if a topic is deleted and"
                + " then re-created with the same name, it is considered a distinct topic for these purposes.";
    }

    private String servedTopicOfSubscription(String name) {
        return service.servedTopic(service.getSubscription(name));
    }

    private void acknowledgeAll(String subscription) {
        service.acknowledge(subscription,
                service.pull(subscription, 10).stream().map(ReceivedMessage::getAckId).toList());
    }

    @Test
    void subscriptionOfADeletedTopicIsNotOnATopicCreatedAgainWithItsName() {
        service.createTopic(TOPIC);
        service.createSubscription(SUB, TOPIC, 10);
        publish("before");
        assertEquals(TOPIC, servedTopicOfSubscription(SUB));

        service.deleteTopic(TOPIC);

        assertEquals(PubSubService.DELETED_TOPIC, servedTopicOfSubscription(SUB));
        ReceivedMessage kept = pullOne(SUB);
        assertEquals("before", kept.getMessage().getData().toStringUtf8());
        service.acknowledge(SUB, List.of(kept.getAckId()));

        service.createTopic(TOPIC);
        service.createSubscription(NEW_SUB, TOPIC, 10);
        publish("after");

        assertEquals(PubSubService.DELETED_TOPIC, servedTopicOfSubscription(SUB));
        assertEquals(TOPIC, servedTopicOfSubscription(NEW_SUB));
        assertEquals(List.of(NEW_SUB), service.listTopicSubscriptions(TOPIC));
        assertTrue(service.pull(SUB, 10).isEmpty());
        assertEquals(List.of("after"), dataOf(service.pull(NEW_SUB, 10)));
    }

    @Test
    void snapshotOfADeletedTopicIsNotOnATopicCreatedAgainWithItsName() {
        service.createTopic(TOPIC);
        service.createSubscription(SUB, TOPIC, 10);
        publish("kept");
        service.createSnapshot(SNAPSHOT, SUB, null);
        assertEquals(TOPIC, service.servedTopic(service.getSnapshot(SNAPSHOT)));

        service.deleteTopic(TOPIC);
        assertEquals(PubSubService.DELETED_TOPIC, service.servedTopic(service.getSnapshot(SNAPSHOT)));

        service.createTopic(TOPIC);
        service.createSubscription(NEW_SUB, TOPIC, 10);
        publish("later");

        assertEquals(PubSubService.DELETED_TOPIC, service.servedTopic(service.getSnapshot(SNAPSHOT)));
        assertTrue(service.listTopicSnapshots(TOPIC).isEmpty());
        GcpException e = assertThrows(GcpException.class, () -> service.seek(NEW_SUB, SNAPSHOT, null));
        assertEquals("FAILED_PRECONDITION", e.getGcpStatus());
        assertEquals(anotherTopic(TOPIC, TOPIC), e.getMessage());
        // The old subscription is on the topic of the snapshot, which got nothing published since.
        acknowledgeAll(SUB);
        service.seek(SUB, SNAPSHOT, null);
        assertEquals(List.of("kept"), dataOf(service.pull(SUB, 10)));
    }

    @ParameterizedTest(name = "topic created again: {0}")
    @ValueSource(booleans = {false, true})
    void snapshotAndDetachOfASubscriptionOnADeletedTopicAreRefused(boolean createdAgain) {
        service.createTopic(TOPIC);
        service.createSubscription(SUB, TOPIC, 10);
        service.deleteTopic(TOPIC);
        if (createdAgain) {
            service.createTopic(TOPIC);
        }

        GcpException snapshot = assertThrows(GcpException.class, () -> service.createSnapshot(SNAPSHOT, SUB, null));
        GcpException detach = assertThrows(GcpException.class, () -> service.detachSubscription(SUB));

        assertEquals("FAILED_PRECONDITION", snapshot.getGcpStatus());
        assertEquals(ON_DELETED_TOPIC, snapshot.getMessage());
        assertTrue(service.listSnapshots("p1").isEmpty());
        assertEquals("NOT_FOUND", detach.getGcpStatus());
        assertEquals("Resource not found (resource=topic1).", detach.getMessage());
        assertFalse(service.getSubscription(SUB).isDetached());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void detachedSubscriptionRefusesWhatNeedsItsMessages(boolean topicDeleted) {
        service.createTopic(TOPIC);
        service.createSubscription(SUB, TOPIC, 10);
        service.createSnapshot(SNAPSHOT, SUB, null);
        publish("leased");
        String ackId = service.pull(SUB, 1).getFirst().getAckId();
        service.detachSubscription(SUB);
        if (topicDeleted) {
            service.deleteTopic(TOPIC);
        }

        assertDetached(() -> service.pull(SUB, 1));
        for (String id : List.of(ackId, "x")) {
            assertDetached(() -> service.acknowledge(SUB, List.of(id)));
            assertDetached(() -> service.modifyAckDeadline(SUB, List.of(id), 10));
        }
        assertDetached(() -> service.modifyAckDeadline(SUB, List.of(ackId), 601));
        assertDetached(() -> service.seek(SUB, null, secondsFromNow(-60)));
        assertDetached(() -> service.seek(SUB, SNAPSHOT, null));
        assertDetached(() -> service.seek(SUB, "projects/p1/snapshots/missing", null));
        assertDetached(() -> service.seek(SUB, null, null));
        assertDetached(() -> service.createSnapshot("projects/p1/snapshots/other", SUB, null));
        assertDetached(() -> service.createSnapshot(null, SUB, null));
        assertDetached(() -> service.detachSubscription(SUB));
        assertEquals(1, service.listSnapshots("p1").size());
    }

    @Test
    void detachedSubscriptionChecksTheRequestFirst() {
        service.createTopic(TOPIC);
        service.createSubscription(SUB, TOPIC, 10);
        service.createSnapshot(SNAPSHOT, SUB, null);
        service.detachSubscription(SUB);

        assertEquals("INVALID_ARGUMENT", refusal(() -> service.pull(SUB, 0)).getGcpStatus());
        assertEquals("INVALID_ARGUMENT", refusal(() -> service.acknowledge(SUB, List.of())).getGcpStatus());
        assertEquals("INVALID_ARGUMENT", refusal(() -> service.modifyAckDeadline(SUB, List.of(), 10)).getGcpStatus());
        assertEquals("INVALID_ARGUMENT",
                refusal(() -> service.createSnapshot(SNAPSHOT, SUB, Map.of("BAD", "x"))).getGcpStatus());
        assertEquals("ALREADY_EXISTS", refusal(() -> service.createSnapshot(SNAPSHOT, SUB, null)).getGcpStatus());
    }

    @Test
    void detachedSubscriptionCanStillBeChangedAndDeleted() {
        service.createTopic(TOPIC);
        service.createSubscription(SUB, TOPIC, 10);
        service.detachSubscription(SUB);

        service.modifyPushConfig(SUB, PushConfig.newBuilder().setPushEndpoint("https://example.com/push").build());
        assertEquals("https://example.com/push", service.getSubscription(SUB).getPushEndpoint());
        assertTrue(service.getSubscription(SUB).isDetached());
        service.deleteSubscription(SUB);

        assertEquals("NOT_FOUND", refusal(() -> service.getSubscription(SUB)).getGcpStatus());
    }

    private static GcpException refusal(Executable call) {
        return assertThrows(GcpException.class, call);
    }

    private static void assertDetached(Executable call) {
        GcpException refused = refusal(call);
        assertEquals("FAILED_PRECONDITION", refused.getGcpStatus());
        assertEquals("This method is not supported on detached subscriptions.", refused.getMessage());
    }

    @Test
    void detachedSubscriptionNamesTheDeletedTopicAfterItsTopicIsDeleted() {
        service.createTopic(TOPIC);
        service.createSubscription(SUB, TOPIC, 10);
        service.detachSubscription(SUB);
        assertEquals(TOPIC, servedTopicOfSubscription(SUB));

        service.deleteTopic(TOPIC);

        assertEquals(PubSubService.DELETED_TOPIC, servedTopicOfSubscription(SUB));
        assertTrue(service.getSubscription(SUB).isDetached());
    }

    @Test
    void subscriptionStoredByAnOlderReleaseStaysOnItsTopicUntilTheTopicIsDeleted() {
        String otherTopic = "projects/p1/topics/other";
        topicStore.put(TOPIC, new StoredTopic(TOPIC));
        topicStore.put(otherTopic, new StoredTopic(otherTopic));
        subStore.put(SUB, new StoredSubscription(SUB, TOPIC, 10));

        publish("old");
        service.publish(otherTopic, List.of(PubsubMessage.newBuilder()
                .setData(ByteString.copyFromUtf8("elsewhere")).build()));

        assertEquals(TOPIC, servedTopicOfSubscription(SUB));
        assertEquals(List.of(SUB), service.listTopicSubscriptions(TOPIC));
        assertTrue(service.listTopicSubscriptions(otherTopic).isEmpty());
        assertEquals(List.of("old"), dataOf(service.pull(SUB, 10)));
        snapshotStore.put(SNAPSHOT, new StoredSnapshot(SNAPSHOT, otherTopic, clock.instant().plus(
                Duration.ofDays(7)).toString()));
        assertEquals("FAILED_PRECONDITION",
                assertThrows(GcpException.class, () -> service.seek(SUB, SNAPSHOT, null)).getGcpStatus());
        assertNull(service.createSubscription(NEW_SUB, TOPIC, 10).getTopicCreationId());

        service.deleteTopic(TOPIC);
        service.createTopic(TOPIC);

        assertEquals(PubSubService.DELETED_TOPIC, servedTopicOfSubscription(SUB));
        assertEquals(PubSubService.DELETED_TOPIC, servedTopicOfSubscription(NEW_SUB));
    }

    @Test
    void subscriptionAndSnapshotKeepTheTopicTheyWereCreatedOnThroughStorage() {
        ObjectMapper mapper = CoreJackson.jsonMapper();
        service.createTopic(TOPIC);
        service.createSubscription(SUB, TOPIC, 10);
        service.createSnapshot(SNAPSHOT, SUB, null);
        service.updateTopic(TOPIC, Map.of("team", "a"), null, null, List.of("labels"));

        StoredTopic topic = mapper.readValue(mapper.writeValueAsString(service.getTopic(TOPIC)), StoredTopic.class);
        StoredSubscription subscription = mapper.readValue(
                mapper.writeValueAsString(service.getSubscription(SUB)), StoredSubscription.class);
        StoredSnapshot snapshot = mapper.readValue(
                mapper.writeValueAsString(service.getSnapshot(SNAPSHOT)), StoredSnapshot.class);

        assertNotNull(topic.getCreationId());
        assertEquals(topic.getCreationId(), subscription.getTopicCreationId());
        assertEquals(topic.getCreationId(), snapshot.getTopicCreationId());
    }

    @ParameterizedTest(name = "topic created again: {0}")
    @ValueSource(booleans = {false, true})
    void subscriptionCreatedWhileItsTopicIsDeletedIsOnTheDeletedTopic(boolean createdAgain) {
        InterleavingStore<StoredSubscription> store = new InterleavingStore<>();
        service.shutdownExecutors();
        subStore = store;
        service = newService(PUSH_TIMEOUT);
        service.createTopic(TOPIC);
        // The create has found the topic and has not stored the subscription yet.
        store.beforeNextPut = () -> {
            service.deleteTopic(TOPIC);
            if (createdAgain) {
                service.createTopic(TOPIC);
            }
        };

        service.createSubscription(SUB, TOPIC, 10);

        assertNull(store.beforeNextPut);
        assertEquals(PubSubService.DELETED_TOPIC, servedTopicOfSubscription(SUB));
        if (createdAgain) {
            assertTrue(service.listTopicSubscriptions(TOPIC).isEmpty());
            publish("later");
            assertTrue(service.pull(SUB, 10).isEmpty());
        }
    }

    @ParameterizedTest(name = "topic created again: {0}")
    @ValueSource(booleans = {false, true})
    void snapshotCreatedWhileItsTopicIsDeletedIsOnTheDeletedTopic(boolean createdAgain) {
        InterleavingStore<StoredSnapshot> store = new InterleavingStore<>();
        service.shutdownExecutors();
        snapshotStore = store;
        service = newService(PUSH_TIMEOUT);
        service.createTopic(TOPIC);
        service.createSubscription(SUB, TOPIC, 10);
        // The create has found the subscription on its topic and has not stored the snapshot yet.
        store.beforeNextPut = () -> {
            service.deleteTopic(TOPIC);
            if (createdAgain) {
                service.createTopic(TOPIC);
            }
        };

        StoredSnapshot snapshot = service.createSnapshot(SNAPSHOT, SUB, null);

        assertNull(store.beforeNextPut);
        assertEquals(PubSubService.DELETED_TOPIC, service.servedTopic(snapshot));
        if (createdAgain) {
            assertTrue(service.listTopicSnapshots(TOPIC).isEmpty());
            publish("later");
            service.seek(SUB, SNAPSHOT, null);
            assertTrue(service.pull(SUB, 10).isEmpty());
        }
    }

    @ParameterizedTest(name = "subscription deleted: {0}")
    @ValueSource(booleans = {false, true})
    void snapshotIsRefusedWhenItsSubscriptionIsDetachedOrDeletedBeforeTheMessagesAreCopied(boolean deleted) {
        InterleavingStore<StoredTopic> store = new InterleavingStore<>();
        service.shutdownExecutors();
        topicStore = store;
        service = newService(PUSH_TIMEOUT);
        service.createTopic(TOPIC);
        service.createSubscription(SUB, TOPIC, 10);
        publish("unacked");
        // The create has found the subscription attached and has not copied its messages yet.
        store.afterNextGet = () -> {
            if (deleted) {
                service.deleteSubscription(SUB);
            } else {
                service.detachSubscription(SUB);
            }
        };

        GcpException refused = refusal(() -> service.createSnapshot(SNAPSHOT, SUB, null));

        assertNull(store.afterNextGet);
        assertEquals(deleted ? "NOT_FOUND" : "FAILED_PRECONDITION", refused.getGcpStatus());
        assertTrue(service.listSnapshots("p1").isEmpty());
    }

    @Test
    void messagePublishedWhileItsTopicIsDeletedAndCreatedAgainGoesToTheDeletedTopic() {
        InterleavingStore<StoredTopic> store = new InterleavingStore<>();
        service.shutdownExecutors();
        topicStore = store;
        service = newService(PUSH_TIMEOUT);
        service.createTopic(TOPIC);
        service.createSubscription(SUB, TOPIC, 10);
        service.createSnapshot(SNAPSHOT, SUB, null);
        // The publish has found the topic and has not looked for its subscriptions and snapshots yet.
        store.afterNextGet = () -> {
            service.deleteTopic(TOPIC);
            service.createTopic(TOPIC);
            service.createSubscription(NEW_SUB, TOPIC, 10);
        };

        publish("raced");

        assertNull(store.afterNextGet);
        assertTrue(service.pull(NEW_SUB, 10).isEmpty());
        List<ReceivedMessage> received = service.pull(SUB, 10);
        assertEquals(List.of("raced"), dataOf(received));
        // The snapshot of the deleted topic retained it too.
        service.acknowledge(SUB, received.stream().map(ReceivedMessage::getAckId).toList());
        service.seek(SUB, SNAPSHOT, null);
        assertEquals(List.of("raced"), dataOf(service.pull(SUB, 10)));
    }

    @Test
    void topicCreateWaitsForAnotherCreateOfItsNameAndIsRefused() throws Exception {
        PausableTopicStore store = pausableTopicStore();
        store.armPause();

        ExecutionException refused = assertThrows(ExecutionException.class, () -> secondWaitsForFirst(store,
                () -> service.createTopic(TOPIC), () -> service.createTopic(TOPIC)));

        GcpException cause = assertInstanceOf(GcpException.class, refused.getCause());
        assertEquals("ALREADY_EXISTS", cause.getGcpStatus());
        service.createSubscription(SUB, TOPIC, 10);
        assertEquals(TOPIC, servedTopicOfSubscription(SUB));
    }

    static Stream<Arguments> topicUpdates() {
        return Stream.of(
                Arguments.of("update with a proto mask", (Consumer<PubSubService>) pubSub -> pubSub.updateTopic(TOPIC,
                        Topic.newBuilder().putLabels("team", "a").build(),
                        FieldMask.newBuilder().addPaths("labels").build())),
                Arguments.of("update with mask paths", (Consumer<PubSubService>) pubSub -> pubSub.updateTopic(TOPIC,
                        Map.of("team", "a"), null, null, List.of("labels"))));
    }

    static Stream<Arguments> changesOfASubscription() {
        List<String> paths = List.of("ack_deadline_seconds", "labels", "push_config", "retain_acked_messages",
                "message_retention_duration", "expiration_policy", "retry_policy", "dead_letter_policy");
        return Stream.of(
                Arguments.of("update with a proto mask", (Consumer<PubSubService>) pubSub -> pubSub.updateSubscription(
                        Subscription.newBuilder().setName(SUB).build(),
                        FieldMask.newBuilder().addAllPaths(paths).build())),
                Arguments.of("update with mask paths", (Consumer<PubSubService>) pubSub -> pubSub.updateSubscription(
                        SUB, 0, null, false, null, null, null, null, null, null, null, null, null, paths)),
                Arguments.of("modifyPushConfig", (Consumer<PubSubService>) pubSub -> pubSub.modifyPushConfig(
                        SUB, PushConfig.getDefaultInstance())),
                Arguments.of("detach", (Consumer<PubSubService>) pubSub -> pubSub.detachSubscription(SUB)));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("changesOfASubscription")
    void aSubscriptionThatWasReadKeepsItsValuesWhenItChanges(String name, Consumer<PubSubService> change) {
        service.shutdownExecutors();
        service = new PubSubService(new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                iamService, clock, new RecordingRetryExecutor(), PUSH_TIMEOUT, credentials());
        String deadLetterTopic = "projects/p1/topics/dead";
        service.createTopic(TOPIC);
        service.createTopic(deadLetterTopic);
        service.createSubscription(SUB, TOPIC, 20, Map.of("env", "a"), true, "86400s", null,
                "https://example.com/push", new PubSubService.PushOidcToken("push@p1.iam.gserviceaccount.com", "audience"),
                null, Map.of("noWrapper", Map.of("writeMetadata", true)), null, Map.of("ttl", "172800s"), Map.of("minimumBackoff", "20s"),
                deadLetterTopic, 6, false, false);
        ObjectMapper mapper = CoreJackson.jsonMapper();
        StoredSubscription read = service.getSubscription(SUB);
        JsonNode before = mapper.valueToTree(read);

        change.accept(service);

        assertEquals(before, mapper.<JsonNode>valueToTree(read));
        assertNotEquals(before, mapper.<JsonNode>valueToTree(service.getSubscription(SUB)));
    }

    static Stream<Arguments> topicUpdatesThatClear() {
        List<String> paths = List.of("labels", "message_retention_duration", "message_storage_policy");
        return Stream.of(
                Arguments.of("update with a proto mask", (Consumer<PubSubService>) pubSub -> pubSub.updateTopic(TOPIC,
                        Topic.getDefaultInstance(), FieldMask.newBuilder().addAllPaths(paths).build())),
                Arguments.of("update with mask paths", (Consumer<PubSubService>) pubSub -> pubSub.updateTopic(TOPIC,
                        null, null, null, paths)));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("topicUpdatesThatClear")
    void aTopicThatWasReadKeepsItsValuesWhenAnUpdateClearsThem(String name, Consumer<PubSubService> update) {
        Map<String, Object> regions = Map.of("allowedPersistenceRegions", List.of("us-central1"));
        service.createTopic(TOPIC, Map.of("env", "a"), "600s", regions);
        StoredTopic read = service.getTopic(TOPIC);

        update.accept(service);

        assertEquals(Map.of("env", "a"), read.getLabels());
        assertEquals("600s", read.getMessageRetentionDuration());
        assertEquals(regions, read.getMessageStoragePolicy());
        StoredTopic now = service.getTopic(TOPIC);
        assertNull(now.getLabels());
        assertNull(now.getMessageRetentionDuration());
        assertNull(now.getMessageStoragePolicy());
        assertEquals(read.getCreationId(), now.getCreationId());
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("topicUpdates")
    void topicDeleteWaitsForAnUpdateSoTheUpdateCannotStoreTheTopicAgain(String name, Consumer<PubSubService> update)
            throws Exception {
        PausableTopicStore store = pausableTopicStore();
        service.createTopic(TOPIC);
        service.createSubscription(SUB, TOPIC, 10);
        store.armPause();

        secondWaitsForFirst(store, () -> update.accept(service), () -> service.deleteTopic(TOPIC));

        assertThrows(GcpException.class, () -> service.getTopic(TOPIC));
        service.createTopic(TOPIC);
        service.createSubscription(NEW_SUB, TOPIC, 10);
        assertEquals(PubSubService.DELETED_TOPIC, servedTopicOfSubscription(SUB));
        assertEquals(TOPIC, servedTopicOfSubscription(NEW_SUB));
    }

    private PausableTopicStore pausableTopicStore() {
        PausableTopicStore store = new PausableTopicStore();
        service.shutdownExecutors();
        topicStore = store;
        service = newService(PUSH_TIMEOUT);
        return store;
    }

    /** Starts the second call while the first is inside its put, and checks that it waits. */
    private static void secondWaitsForFirst(PausableTopicStore store, Runnable first, Runnable second)
            throws Exception {
        try (ExecutorService executor = Executors.newFixedThreadPool(2)) {
            Future<?> firstCall = executor.submit(first);
            AtomicReference<Thread> secondThread = new AtomicReference<>();
            Future<?> secondCall;
            try {
                assertTrue(store.entered.await(5, TimeUnit.SECONDS), "the first call never reached its put");
                secondCall = executor.submit(() -> {
                    secondThread.set(Thread.currentThread());
                    second.run();
                });
                ThreadStates.awaitBlockedOrDone(secondThread, secondCall);
                assertFalse(secondCall.isDone(), "the second call ran while the first held the topic");
            } finally {
                store.release.countDown();
            }
            firstCall.get(5, TimeUnit.SECONDS);
            secondCall.get(5, TimeUnit.SECONDS);
        }
    }

    /** Holds one put until the test releases it. */
    private static final class PausableTopicStore extends InMemoryStorage<String, StoredTopic> {
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        private final AtomicBoolean armed = new AtomicBoolean();

        void armPause() {
            armed.set(true);
        }

        @Override
        public void put(String key, StoredTopic value) {
            if (armed.compareAndSet(true, false)) {
                entered.countDown();
                await(release);
            }
            super.put(key, value);
        }
    }

    /** Runs a step once on the calling thread, right before the next write or right after the next read. */
    private static final class InterleavingStore<V> extends InMemoryStorage<String, V> {
        Runnable beforeNextPut;
        Runnable afterNextGet;

        @Override
        public void put(String key, V value) {
            Runnable step = beforeNextPut;
            beforeNextPut = null;
            if (step != null) {
                step.run();
            }
            super.put(key, value);
        }

        @Override
        public Optional<V> get(String key) {
            Optional<V> value = super.get(key);
            Runnable step = afterNextGet;
            afterNextGet = null;
            if (step != null) {
                step.run();
            }
            return value;
        }
    }

    // ── Seek to a snapshot ─────────────────────────────────────────────────────

    private static final String TOPIC = "projects/p1/topics/topic1";
    private static final String SUB = "projects/p1/subscriptions/sub1";
    private static final String SNAP = "projects/p1/snapshots/label-checks";
    private static final String SNAPSHOT = "projects/p1/snapshots/snap";

    @Test
    void snapshotCreatedWithoutANameIsNamedAfterItsSubscription() {
        service.createTopic(TOPIC);
        service.createSubscription(SUB, TOPIC, 10);
        publish("a");

        StoredSnapshot unnamed = service.createSnapshot("", SUB, Map.of("team", "a"));
        StoredSnapshot other = service.createSnapshot(null, SUB, null);

        assertTrue(unnamed.getName().matches("projects/p1/snapshots/sub1-[0-9a-f]{16}"), unnamed.getName());
        assertTrue(other.getName().matches("projects/p1/snapshots/sub1-[0-9a-f]{16}"), other.getName());
        assertNotEquals(unnamed.getName(), other.getName());
        assertEquals(TOPIC, unnamed.getTopic());
        assertEquals(Map.of("team", "a"), service.getSnapshot(unnamed.getName()).getLabels());
        service.acknowledge(SUB, List.of(pullOne(SUB).getAckId()));
        service.seek(SUB, unnamed.getName(), null);
        assertEquals(List.of("a"), dataOf(service.pull(SUB, 10)));
    }

    @Test
    void snapshotCreatedWithoutANameSkipsANameThatIsTaken() {
        Iterator<Long> suffixes = List.of(1L, 1L, 1L, 2L).iterator();
        service.shutdownExecutors();
        retryExecutor = new RecordingRetryExecutor();
        service = new PubSubService(new InMemoryStorage<>(), subStore, new InMemoryStorage<>(), iamService, clock,
                retryExecutor, null) {
            @Override
            long snapshotSuffix() {
                return suffixes.next();
            }
        };
        service.createTopic(TOPIC);
        service.createSubscription(SUB, TOPIC, 10);

        assertEquals("projects/p1/snapshots/sub1-0000000000000001", service.createSnapshot("", SUB, null).getName());
        assertEquals("projects/p1/snapshots/sub1-0000000000000002", service.createSnapshot("", SUB, null).getName());
        assertFalse(suffixes.hasNext());
    }

    @Test
    void snapshotWithoutANameNeedsASubscriptionThatExistsInAProject() {
        service.createTopic(TOPIC);
        saveSubscriptionNamed("odd");

        GcpException missing = assertThrows(GcpException.class,
                () -> service.createSnapshot("", "projects/p1/subscriptions/none", null));
        assertEquals("NOT_FOUND", missing.getGcpStatus());
        GcpException noProject = assertThrows(GcpException.class, () -> service.createSnapshot("", "odd", null));
        assertEquals("INVALID_ARGUMENT", noProject.getGcpStatus());
        assertTrue(service.listSnapshots("p1").isEmpty());
    }

    @Test
    void seekToSnapshotRestoresMessagesAckedSinceIt() {
        service.createTopic(TOPIC);
        service.createSubscription(SUB, TOPIC, 10);
        publish("a");
        publish("b");
        service.createSnapshot(SNAPSHOT, SUB, null);
        service.acknowledge(SUB, service.pull(SUB, 10).stream().map(ReceivedMessage::getAckId).toList());
        assertTrue(service.pull(SUB, 10).isEmpty());

        service.seek(SUB, SNAPSHOT, null);

        assertEquals(List.of("a", "b"), dataOf(service.pull(SUB, 10)));
    }

    @Test
    void seekToSnapshotRestoresMessagesForPullWithEmptyPushConfig() {
        service.createTopic(TOPIC);
        service.createSubscription(SUB, TOPIC, 10);
        service.modifyPushConfig(SUB, PushConfig.getDefaultInstance());
        publish("a");
        publish("b");
        service.createSnapshot(SNAPSHOT, SUB, null);
        service.acknowledge(SUB, service.pull(SUB, 10).stream().map(ReceivedMessage::getAckId).toList());
        assertTrue(service.pull(SUB, 10).isEmpty());

        service.seek(SUB, SNAPSHOT, null);

        assertEquals(List.of("a", "b"), dataOf(service.pull(SUB, 10)));
    }

    @Test
    void seekToSnapshotIncludesLaterPublishesAndNotMessagesAckedBeforeIt() {
        service.createTopic(TOPIC);
        service.createSubscription(SUB, TOPIC, 10);
        publish("before");
        service.acknowledge(SUB, List.of(pullOne(SUB).getAckId()));
        service.createSnapshot(SNAPSHOT, SUB, null);
        publish("after");
        service.acknowledge(SUB, List.of(pullOne(SUB).getAckId()));

        service.seek(SUB, SNAPSHOT, null);

        assertEquals(List.of("after"), dataOf(service.pull(SUB, 10)));
    }

    @Test
    void seekToSnapshotMakesInFlightMessagesUnackedAndKeepsTheirDeliveryAttempt() {
        service.createTopic(TOPIC);
        service.createTopic("projects/p1/topics/dlq");
        createDeadLetterSubscription(SUB, "projects/p1/topics/dlq", 5);
        publish("msg");
        assertEquals(1, pullOne(SUB).getDeliveryAttempt());
        service.createSnapshot(SNAPSHOT, SUB, null);

        service.seek(SUB, SNAPSHOT, null);

        assertEquals(2, pullOne(SUB).getDeliveryAttempt());
        assertTrue(service.pull(SUB, 10).isEmpty());
    }

    @Test
    void seekToSnapshotAppliesTheSeekingSubscriptionsFilter() {
        service.createTopic(TOPIC);
        service.createSubscription(SUB, TOPIC, 10);
        createFilteredSubscription("projects/p1/subscriptions/red", TOPIC, "attributes.color = \"red\"");
        service.createSnapshot(SNAPSHOT, SUB, null);
        service.publish(TOPIC, List.of(message("r", "color", "red"), message("b", "color", "blue")));
        service.acknowledge("projects/p1/subscriptions/red",
                List.of(pullOne("projects/p1/subscriptions/red").getAckId()));

        service.seek("projects/p1/subscriptions/red", SNAPSHOT, null);

        assertEquals(List.of("r"), dataOf(service.pull("projects/p1/subscriptions/red", 10)));
    }

    @Test
    void seekToASnapshotOfAnotherTopicIsRejected() {
        service.createTopic(TOPIC);
        service.createTopic("projects/p1/topics/other");
        service.createSubscription(SUB, TOPIC, 10);
        service.createSubscription("projects/p1/subscriptions/other", "projects/p1/topics/other", 10);
        service.createSnapshot(SNAPSHOT, "projects/p1/subscriptions/other", null);
        publish("kept");

        GcpException e = assertThrows(GcpException.class, () -> service.seek(SUB, SNAPSHOT, null));

        assertEquals("FAILED_PRECONDITION", e.getGcpStatus());
        assertEquals(anotherTopic(TOPIC, "projects/p1/topics/other"), e.getMessage());
        assertEquals(List.of("kept"), dataOf(service.pull(SUB, 10)));
    }

    @Test
    void seekToAnExpiredOrDeletedSnapshotIsNotFound() {
        service.createTopic(TOPIC);
        service.createSubscription(SUB, TOPIC, 10);
        service.createSnapshot(SNAPSHOT, SUB, null);
        clock.advance(Duration.ofDays(7).plusSeconds(1));
        assertRefused("NOT_FOUND", "Resource not found (resource=snap).", () -> service.seek(SUB, SNAPSHOT, null));

        service.createSnapshot("projects/p1/snapshots/gone", SUB, null);
        service.deleteSnapshot("projects/p1/snapshots/gone");
        assertEquals("NOT_FOUND", assertThrows(GcpException.class,
                () -> service.seek(SUB, "projects/p1/snapshots/gone", null)).getGcpStatus());
    }

    @Test
    void deletingAMissingSnapshotIsNotFound() {
        assertEquals("NOT_FOUND",
                assertThrows(GcpException.class, () -> service.deleteSnapshot(SNAPSHOT)).getGcpStatus());
    }

    @Test
    void snapshotExpiryFollowsTheOldestUnackedMessage() {
        service.createTopic(TOPIC);
        service.createSubscription(SUB, TOPIC, 10);
        Instant published = clock.instant();
        publish("old");
        clock.advance(Duration.ofDays(2));

        service.createSubscription("projects/p1/subscriptions/empty", TOPIC, 10);

        StoredSnapshot snapshot = service.createSnapshot(SNAPSHOT, SUB, null);
        StoredSnapshot empty = service.createSnapshot("projects/p1/snapshots/empty",
                "projects/p1/subscriptions/empty", null);

        assertEquals(published.plus(Duration.ofDays(7)), Instant.parse(snapshot.getExpireTime()));
        assertEquals(clock.instant().plus(Duration.ofDays(7)), Instant.parse(empty.getExpireTime()));
    }

    @Test
    void aSnapshotThatWouldExpireWithinTheHourIsRefused() {
        service.createTopic(TOPIC);
        service.createSubscription(SUB, TOPIC, 10);
        publish("ancient");
        clock.advance(Duration.ofDays(7).minusMinutes(30));

        GcpException e = assertThrows(GcpException.class, () -> service.createSnapshot(SNAPSHOT, SUB, null));

        assertEquals("FAILED_PRECONDITION", e.getGcpStatus());
        assertTrue(service.listSnapshots("p1").isEmpty());
    }

    @Test
    void listTopicSnapshotsNamesTheSnapshotsOnATopic() {
        service.createTopic(TOPIC);
        service.createTopic("projects/p1/topics/other");
        service.createSubscription(SUB, TOPIC, 10);
        service.createSubscription("projects/p1/subscriptions/other", "projects/p1/topics/other", 10);
        service.createSnapshot(SNAPSHOT, SUB, null);
        service.createSnapshot("projects/p1/snapshots/other", "projects/p1/subscriptions/other", null);

        assertEquals(List.of(SNAPSHOT), service.listTopicSnapshots(TOPIC));
        assertEquals("NOT_FOUND", assertThrows(GcpException.class,
                () -> service.listTopicSnapshots("projects/p1/topics/missing")).getGcpStatus());
    }

    @Test
    void seekNeedsATargetAndAnAttachedSubscription() {
        service.createTopic(TOPIC);
        service.createSubscription(SUB, TOPIC, 10);
        assertEquals("INVALID_ARGUMENT",
                assertThrows(GcpException.class, () -> service.seek(SUB, null, null)).getGcpStatus());

        service.detachSubscription(SUB);
        assertEquals("FAILED_PRECONDITION", assertThrows(GcpException.class,
                () -> service.seek(SUB, null, secondsFromNow(-60))).getGcpStatus());
    }

    @Test
    void aPublishDuringASnapshotSeekWaitsForItAndIsDeliveredOnce() throws Exception {
        service.createTopic(TOPIC);
        service.createSubscription(SUB, TOPIC, 10);
        service.createSnapshot(SNAPSHOT, SUB, null);
        publish("before");
        Thread publisher = new Thread(() -> publish("during"));

        synchronized (service.topicLock(TOPIC)) {
            publisher.start();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (publisher.getState() != Thread.State.BLOCKED && System.nanoTime() < deadline) {
                Thread.onSpinWait();
            }
            assertEquals(Thread.State.BLOCKED, publisher.getState(), "publish must wait for the topic lock");
            service.seek(SUB, SNAPSHOT, null);
        }
        publisher.join(5_000);

        assertEquals(List.of("before", "during"), dataOf(service.pull(SUB, 10)));
    }

    @Test
    void aSnapshotOfAPushSubscriptionCapturesMessagesStillAwaitingAcknowledgement() throws Exception {
        List<String> pushed = Collections.synchronizedList(new ArrayList<>());
        AtomicBoolean accept = new AtomicBoolean();
        CountDownLatch rejected = new CountDownLatch(1);
        CountDownLatch replayed = new CountDownLatch(2);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/hook", exchange -> {
            JsonNode envelope = CoreJackson.jsonMapper().readTree(exchange.getRequestBody());
            String data = new String(Base64.getDecoder().decode(
                    envelope.path("message").path("data").asString()), StandardCharsets.UTF_8);
            if (accept.get()) {
                pushed.add(data);
                exchange.sendResponseHeaders(204, -1);
                replayed.countDown();
            } else {
                exchange.sendResponseHeaders(500, -1);
                rejected.countDown();
            }
            exchange.close();
        });
        server.start();
        try {
            service.createTopic(TOPIC);
            service.createSubscription(SUB, TOPIC, 10, null, false, null, null,
                    "http://127.0.0.1:" + server.getAddress().getPort() + "/hook",
                    null, null, null, null, 0, false, false);
            publish("unacked");
            assertTrue(rejected.await(10, TimeUnit.SECONDS));

            service.createSnapshot(SNAPSHOT, SUB, null);
            accept.set(true);
            service.seek(SUB, SNAPSHOT, null);

            assertTrue(replayed.await(10, TimeUnit.SECONDS), "retried and replayed: " + pushed);
            assertEquals(List.of("unacked", "unacked"), List.copyOf(pushed));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void aPushMessageStaysCapturedWhileAnotherDeliveryOfItIsInFlight() throws Exception {
        AtomicInteger requests = new AtomicInteger();
        CountDownLatch firstArrived = new CountDownLatch(1);
        CountDownLatch releaseFirst = new CountDownLatch(1);
        CountDownLatch secondDone = new CountDownLatch(1);
        CountDownLatch thirdArrived = new CountDownLatch(1);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newCachedThreadPool());
        server.createContext("/hook", exchange -> {
            exchange.getRequestBody().readAllBytes();
            int request = requests.incrementAndGet();
            if (request == 1) {
                firstArrived.countDown();
                await(releaseFirst);
            }
            exchange.sendResponseHeaders(204, -1);
            exchange.close();
            if (request == 2) {
                secondDone.countDown();
            } else if (request == 3) {
                thirdArrived.countDown();
            }
        });
        server.start();
        try {
            service.createTopic(TOPIC);
            service.createSubscription(SUB, TOPIC, 10, null, false, null, null,
                    "http://127.0.0.1:" + server.getAddress().getPort() + "/hook",
                    null, null, null, null, 0, false, false);
            service.createSnapshot(SNAPSHOT, SUB, null);
            String messageId = service.publish(TOPIC, List.of(PubsubMessage.newBuilder()
                    .setData(ByteString.copyFromUtf8("twice")).build())).getFirst();
            assertTrue(firstArrived.await(10, TimeUnit.SECONDS));
            // The publish's delivery is held open; the seek pushes the same message again and that one is acked.
            service.seek(SUB, SNAPSHOT, null);
            assertTrue(secondDone.await(10, TimeUnit.SECONDS));
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (service.pendingPushDeliveries(SUB, messageId) != 1 && System.nanoTime() < deadline) {
                Thread.onSpinWait();
            }
            assertEquals(1, service.pendingPushDeliveries(SUB, messageId), "only the held delivery is in flight");

            service.createSnapshot("projects/p1/snapshots/in-flight", SUB, null);
            releaseFirst.countDown();
            service.seek(SUB, "projects/p1/snapshots/in-flight", null);

            assertTrue(thirdArrived.await(10, TimeUnit.SECONDS), "the message still in flight was captured");
        } finally {
            releaseFirst.countDown();
            server.stop(0);
        }
    }

    @Test
    void aSnapshotTakenBeforeAnyPullAfterARestartCapturesTheQueue() {
        service.createTopic(TOPIC);
        service.createSubscription(SUB, TOPIC, 10);
        PubSubService restarted = new PubSubService(topicStore, subStore, new InMemoryStorage<>(),
                iamService, clock);
        try {
            restarted.publish(TOPIC, List.of(PubsubMessage.newBuilder()
                    .setData(ByteString.copyFromUtf8("queued")).build()));
            restarted.createSnapshot(SNAPSHOT, SUB, null);
            restarted.acknowledge(SUB, restarted.pull(SUB, 10).stream().map(ReceivedMessage::getAckId).toList());

            restarted.seek(SUB, SNAPSHOT, null);

            assertEquals(List.of("queued"), dataOf(restarted.pull(SUB, 10)));
        } finally {
            restarted.shutdownExecutors();
        }
    }

    @Test
    void listTopicSnapshotsOverGrpcPages() {
        service.createTopic(TOPIC);
        service.createSubscription(SUB, TOPIC, 10);
        service.createSnapshot("projects/p1/snapshots/snap-a", SUB, null);
        service.createSnapshot("projects/p1/snapshots/snap-b", SUB, null);
        PubSubPublisherController controller = new PubSubPublisherController(service);
        List<ListTopicSnapshotsResponse> responses = new ArrayList<>();
        StreamObserver<ListTopicSnapshotsResponse> observer = new StreamObserver<>() {
            @Override public void onNext(ListTopicSnapshotsResponse value) { responses.add(value); }
            @Override public void onError(Throwable t) { throw new AssertionError(t); }
            @Override public void onCompleted() { }
        };

        controller.listTopicSnapshots(ListTopicSnapshotsRequest.newBuilder().setTopic(TOPIC).setPageSize(1).build(),
                observer);
        controller.listTopicSnapshots(ListTopicSnapshotsRequest.newBuilder().setTopic(TOPIC).setPageSize(1)
                .setPageToken(responses.get(0).getNextPageToken()).build(), observer);

        assertEquals(1, responses.get(0).getSnapshotsCount());
        assertFalse(responses.get(0).getNextPageToken().isEmpty());
        assertEquals(1, responses.get(1).getSnapshotsCount());
        assertNotEquals(responses.get(0).getSnapshots(0), responses.get(1).getSnapshots(0));
    }

    @Test
    void seekToSnapshotPushesTheRestoredMessagesToAPushSubscription() throws Exception {
        List<String> pushed = Collections.synchronizedList(new ArrayList<>());
        CountDownLatch twice = new CountDownLatch(2);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/hook", exchange -> {
            JsonNode envelope = CoreJackson.jsonMapper().readTree(exchange.getRequestBody());
            pushed.add(new String(Base64.getDecoder().decode(
                    envelope.path("message").path("data").asString()), StandardCharsets.UTF_8));
            exchange.sendResponseHeaders(204, -1);
            exchange.close();
            twice.countDown();
        });
        server.start();
        try {
            service.createTopic(TOPIC);
            service.createSubscription(SUB, TOPIC, 10, null, false, null, null,
                    "http://127.0.0.1:" + server.getAddress().getPort() + "/hook",
                    null, null, null, null, 0, false, false);
            service.createSnapshot(SNAPSHOT, SUB, null);
            publish("pushed");

            service.seek(SUB, SNAPSHOT, null);

            assertTrue(twice.await(10, TimeUnit.SECONDS), "pushed on publish and again on seek: " + pushed);
            assertEquals(List.of("pushed", "pushed"), List.copyOf(pushed));
        } finally {
            server.stop(0);
        }
    }

    private static List<String> dataOf(List<ReceivedMessage> messages) {
        return messages.stream().map(m -> m.getMessage().getData().toStringUtf8()).toList();
    }

    private static void awaitSeekDoneOrBlocked(AtomicReference<Thread> seekThread, Future<?> seek) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!seek.isDone() && !isBlockedInSeek(seekThread.get())) {
            assertTrue(System.nanoTime() < deadline, "seek neither finished nor waited for the lease lock");
            Thread.onSpinWait();
        }
    }

    private static boolean isBlockedInSeek(Thread thread) {
        if (thread == null || thread.getState() != Thread.State.BLOCKED) {
            return false;
        }
        StackTraceElement[] stack = thread.getStackTrace();
        return stack.length > 0
                && stack[0].getClassName().equals(PubSubService.class.getName())
                && stack[0].getMethodName().equals("seek");
    }

    private static final String BQ_SUB = "projects/p1/subscriptions/sub-bq";
    private static final String BQ_TOPIC = "projects/p1/topics/topic1";
    private static final String PUSH_WITH_BIGQUERY =
            "A subscription cannot have push config set with bigquery config configured.";

    /** Records the tables it is asked about and answers, or fails, as told. */
    private static final class RecordingExportWriter implements BigQueryExportWriter {
        final List<String> validated = Collections.synchronizedList(new ArrayList<>());
        volatile RuntimeException failure;
        volatile BigQueryConfig.State state = BigQueryConfig.State.ACTIVE;

        @Override
        public BigQueryConfig.State validate(String subscription, BigQueryExportConfig config) {
            validated.add(config.table());
            if (failure != null) {
                throw failure;
            }
            return state;
        }
    }

    private RecordingExportWriter useExportWriter() {
        RecordingExportWriter writer = new RecordingExportWriter();
        service.shutdownExecutors();
        retryExecutor = new RecordingRetryExecutor();
        service = new PubSubService(new InMemoryStorage<>(), subStore, new InMemoryStorage<>(), iamService, clock,
                retryExecutor, PUSH_TIMEOUT, null, Duration.ZERO, writer);
        service.createTopic(BQ_TOPIC);
        return writer;
    }

    private StoredSubscription createBigQuerySubscription(Map<String, Object> bigQueryConfig) {
        return service.createSubscription(BQ_SUB, BQ_TOPIC, 10, null, false, null, null, null, bigQueryConfig, null,
                null, null, 0, false, false);
    }

    private StoredSubscription createPushSubscription() {
        return service.createSubscription(BQ_SUB, BQ_TOPIC, 10, null, false, null, null, RACED_HOOK, null, null,
                null, null, 0, false, false);
    }

    private static Subscription grpcBigQuery(String table) {
        return Subscription.newBuilder().setName(BQ_SUB)
                .setBigqueryConfig(BigQueryConfig.newBuilder().setTable(table).setWriteMetadata(true)).build();
    }

    private void grpcUpdate(Subscription subscription, String... paths) {
        service.updateSubscription(subscription, FieldMask.newBuilder().addAllPaths(List.of(paths)).build());
    }

    private void restUpdate(String pushEndpoint, Map<String, Object> bigQueryConfig, String... paths) {
        service.updateSubscription(BQ_SUB, 0, null, null, null, null, pushEndpoint, bigQueryConfig, null, null, null,
                null, null, List.of(paths));
    }

    private static GcpException refused(Executable call) {
        return assertThrows(GcpException.class, call);
    }

    @Test
    void createBigQuerySubscriptionStoresTheKnownKeysChecksTheTableAndStartsActive() {
        RecordingExportWriter writer = useExportWriter();
        Map<String, Object> sent = new LinkedHashMap<>();
        sent.put("table", "p1.d1.t1");
        sent.put("useTableSchema", true);
        sent.put("state", "SCHEMA_MISMATCH");
        sent.put("somethingElse", 1);

        StoredSubscription created = createBigQuerySubscription(sent);

        assertEquals(Map.of("table", "p1.d1.t1", "useTableSchema", true), created.getBigQueryConfig());
        assertEquals(List.of("p1.d1.t1"), writer.validated);
        assertEquals(BigQueryConfig.State.ACTIVE, service.bigQueryState(created));
        assertEquals(created.getBigQueryConfig(), service.getSubscription(BQ_SUB).getBigQueryConfig());
    }

    @Test
    void createWithAnEmptyBigQueryConfigIsAPullSubscriptionAndAsksNothingOfBigQuery() {
        RecordingExportWriter writer = useExportWriter();

        assertNull(createBigQuerySubscription(Map.of("state", "ACTIVE")).getBigQueryConfig());
        assertNull(service.getSubscription(BQ_SUB).getBigQueryConfig());
        assertEquals(List.of(), writer.validated);
    }

    @Test
    void createRefusesBothSchemaOptionsAndAMalformedTableBeforeAskingBigQuery() {
        RecordingExportWriter writer = useExportWriter();

        GcpException both = refused(() -> createBigQuerySubscription(
                Map.of("table", "p1.d1.t1", "useTopicSchema", true, "useTableSchema", true)));
        GcpException malformed = refused(() -> createBigQuerySubscription(Map.of("table", "d1.t1")));
        GcpException noTable = refused(() -> createBigQuerySubscription(Map.of("writeMetadata", true)));

        assertEquals("INVALID_ARGUMENT", both.getGcpStatus());
        assertEquals("INVALID_ARGUMENT", malformed.getGcpStatus());
        assertEquals("INVALID_ARGUMENT", noTable.getGcpStatus());
        assertEquals(List.of(), writer.validated);
        assertThrows(GcpException.class, () -> service.getSubscription(BQ_SUB));
    }

    @Test
    void createRefusesPushTogetherWithBigQueryBeforeAskingBigQuery() {
        RecordingExportWriter writer = useExportWriter();

        GcpException e = refused(() -> service.createSubscription(BQ_SUB, BQ_TOPIC, 10, null, false, null, null,
                RACED_HOOK, Map.of("table", "p1.d1.t1"), null, null, null, 0, false, false));

        assertEquals("INVALID_ARGUMENT", e.getGcpStatus());
        assertEquals(PUSH_WITH_BIGQUERY, e.getMessage());
        assertEquals(List.of(), writer.validated);
        assertThrows(GcpException.class, () -> service.getSubscription(BQ_SUB));
    }

    @Test
    void createWithAnEmptyPushEndpointAndBigQueryIsAccepted() {
        useExportWriter();

        StoredSubscription created = service.createSubscription(BQ_SUB, BQ_TOPIC, 10, null, false, null, null, "",
                Map.of("table", "p1.d1.t1"), null, null, null, 0, false, false);

        assertEquals("p1.d1.t1", created.getBigQueryConfig().get("table"));
    }

    @Test
    void createReportsWhatTheTableCheckThrowsAndStoresNothing() {
        RecordingExportWriter writer = useExportWriter();
        writer.failure = GcpException.notFound("The BigQuery table or dataset specified cannot be found.");

        GcpException missing = refused(() -> createBigQuerySubscription(Map.of("table", "p1.d1.t1")));
        writer.failure = GcpException.invalidArgument("schema");
        GcpException mismatch = refused(() -> createBigQuerySubscription(Map.of("table", "p1.d1.t1")));

        assertEquals("NOT_FOUND", missing.getGcpStatus());
        assertEquals("The BigQuery table or dataset specified cannot be found.", missing.getMessage());
        assertEquals("INVALID_ARGUMENT", mismatch.getGcpStatus());
        assertThrows(GcpException.class, () -> service.getSubscription(BQ_SUB));
        assertEquals(BigQueryConfig.State.ACTIVE, service.bigQueryState(new StoredSubscription(BQ_SUB, BQ_TOPIC, 10)));
    }

    @Test
    void createChecksTheTopicAndExactlyOnceDeliveryBeforeTheTable() {
        RecordingExportWriter writer = useExportWriter();

        GcpException noTopic = refused(() -> service.createSubscription(BQ_SUB, "projects/p1/topics/gone", 10, null,
                false, null, null, null, Map.of("table", "p1.d1.t1"), null, null, null, 0, false, false));
        GcpException exactlyOnce = refused(() -> service.createSubscription(BQ_SUB, BQ_TOPIC, 10, null, false,
                null, null, null, Map.of("table", "p1.d1.t1"), null, null, null, 0, false, true));

        assertEquals("NOT_FOUND", noTopic.getGcpStatus());
        assertEquals("Resource not found (resource=gone).", noTopic.getMessage());
        assertEquals("A subscription cannot have bigquery config set with exactly once delivery configured.",
                exactlyOnce.getMessage());
        assertEquals(List.of(), writer.validated);
    }

    @Test
    void aBigQuerySubscriptionIsInThePermissionDeniedStateWhileThereIsNoBigQuery() {
        RecordingExportWriter writer = useExportWriter();
        writer.state = BigQueryConfig.State.PERMISSION_DENIED;

        StoredSubscription created = createBigQuerySubscription(Map.of("table", "p1.d1.t1"));

        assertEquals(BigQueryConfig.State.PERMISSION_DENIED, service.bigQueryState(created));
        assertEquals(BigQueryConfig.State.PERMISSION_DENIED, service.bigQueryState(service.getSubscription(BQ_SUB)));
    }

    @Test
    void theStateBelongsToTheIncarnationAndGoesWithTheSubscription() {
        RecordingExportWriter writer = useExportWriter();
        writer.state = BigQueryConfig.State.PERMISSION_DENIED;
        createBigQuerySubscription(Map.of("table", "p1.d1.t1"));
        service.deleteSubscription(BQ_SUB);
        writer.state = BigQueryConfig.State.ACTIVE;

        StoredSubscription recreated = createBigQuerySubscription(Map.of("table", "p1.d1.t1"));
        assertEquals(BigQueryConfig.State.ACTIVE, service.bigQueryState(recreated));

        writer.state = BigQueryConfig.State.PERMISSION_DENIED;
        restUpdate(null, Map.of("table", "p1.d1.t2"), "bigqueryConfig");
        StoredSubscription current = service.getSubscription(BQ_SUB);
        assertEquals(BigQueryConfig.State.PERMISSION_DENIED, service.bigQueryState(current));
        // Another incarnation under the name does not see it, and detaching drops it.
        assertEquals(BigQueryConfig.State.ACTIVE, service.bigQueryState(new StoredSubscription(BQ_SUB, BQ_TOPIC, 10)));
        service.detachSubscription(BQ_SUB);
        assertEquals(BigQueryConfig.State.ACTIVE, service.bigQueryState(service.getSubscription(BQ_SUB)));
    }

    @Test
    void grpcUpdateStoresTheMaskedBigQueryConfigAfterCheckingItsTable() {
        RecordingExportWriter writer = useExportWriter();
        service.createSubscription(BQ_SUB, BQ_TOPIC, 10);

        grpcUpdate(grpcBigQuery("p1.d1.t1"), "bigquery_config");

        assertEquals(Map.of("table", "p1.d1.t1", "writeMetadata", true),
                service.getSubscription(BQ_SUB).getBigQueryConfig());
        assertEquals(List.of("p1.d1.t1"), writer.validated);
        grpcUpdate(grpcBigQuery("p1.d1.t2"), "bigquery_config");
        assertEquals("p1.d1.t2", service.getSubscription(BQ_SUB).getBigQueryConfig().get("table"));
        assertEquals(List.of("p1.d1.t1", "p1.d1.t2"), writer.validated);
    }

    @Test
    void grpcUpdateOutsideTheMaskLeavesTheBigQueryConfigAndNeverAsksBigQuery() {
        RecordingExportWriter writer = useExportWriter();
        createBigQuerySubscription(Map.of("table", "p1.d1.t1"));
        writer.validated.clear();

        grpcUpdate(grpcBigQuery("p1.d1.other").toBuilder().putLabels("env", "ci").build(), "labels");

        assertEquals(Map.of("table", "p1.d1.t1"), service.getSubscription(BQ_SUB).getBigQueryConfig());
        assertEquals(Map.of("env", "ci"), service.getSubscription(BQ_SUB).getLabels());
        assertEquals(List.of(), writer.validated);
    }

    @Test
    void grpcUpdateThatClearsTheBigQueryConfigMakesAPullSubscription() {
        RecordingExportWriter writer = useExportWriter();
        writer.state = BigQueryConfig.State.PERMISSION_DENIED;
        createBigQuerySubscription(Map.of("table", "p1.d1.t1"));
        writer.validated.clear();

        grpcUpdate(Subscription.newBuilder().setName(BQ_SUB).build(), "bigquery_config");

        StoredSubscription stored = service.getSubscription(BQ_SUB);
        assertNull(stored.getBigQueryConfig());
        assertEquals(BigQueryConfig.State.ACTIVE, service.bigQueryState(stored));
        assertEquals(List.of(), writer.validated);
    }

    @Test
    void anUpdateWithAnInvalidOrMissingTableChangesNothing() {
        RecordingExportWriter writer = useExportWriter();
        createBigQuerySubscription(Map.of("table", "p1.d1.t1"));
        Map<String, Object> before = service.getSubscription(BQ_SUB).getBigQueryConfig();

        GcpException both = refused(() -> restUpdate(null,
                Map.of("table", "p1.d1.t2", "useTopicSchema", true, "useTableSchema", true), "bigqueryConfig"));
        GcpException malformed = refused(() -> grpcUpdate(grpcBigQuery("t2"), "bigquery_config"));
        writer.failure = GcpException.notFound("The BigQuery table or dataset specified cannot be found.");
        GcpException missing = refused(() -> grpcUpdate(grpcBigQuery("p1.d1.t2"), "bigquery_config"));
        writer.failure = GcpException.invalidArgument("schema");
        GcpException mismatch = refused(() -> restUpdate(null, Map.of("table", "p1.d1.t2"), "bigqueryConfig"));

        assertEquals("INVALID_ARGUMENT", both.getGcpStatus());
        assertEquals("INVALID_ARGUMENT", malformed.getGcpStatus());
        assertEquals("NOT_FOUND", missing.getGcpStatus());
        assertEquals("INVALID_ARGUMENT", mismatch.getGcpStatus());
        assertEquals(before, service.getSubscription(BQ_SUB).getBigQueryConfig());
    }

    @Test
    void restUpdateStoresOnlyTheKnownKeysOfTheMaskedConfig() {
        RecordingExportWriter writer = useExportWriter();
        service.createSubscription(BQ_SUB, BQ_TOPIC, 10);

        restUpdate(null, Map.of("table", "p1.d1.t1", "state", "NOT_FOUND"), "bigqueryConfig");
        assertEquals(Map.of("table", "p1.d1.t1"), service.getSubscription(BQ_SUB).getBigQueryConfig());

        restUpdate(null, Map.of("table", "p1.d1.t2", "dropUnknownFields", true, "x", 1), "bigqueryConfig");
        assertEquals(Map.of("table", "p1.d1.t2", "dropUnknownFields", true),
                service.getSubscription(BQ_SUB).getBigQueryConfig());
        assertEquals(List.of("p1.d1.t1", "p1.d1.t2"), writer.validated);

        restUpdate(null, null, "bigqueryConfig");
        assertNull(service.getSubscription(BQ_SUB).getBigQueryConfig());
    }

    private Map<String, Object> richBigQueryConfig() {
        Map<String, Object> config = new LinkedHashMap<>();
        config.put("table", "p1.d1.t1");
        config.put("useTableSchema", true);
        config.put("dropUnknownFields", true);
        config.put("serviceAccountEmail", "sa@x");
        return config;
    }

    @Test
    void grpcChildMaskChangesOnlyTheNamedFieldAndKeepsTheTableAndTheOtherFlags() {
        RecordingExportWriter writer = useExportWriter();
        createBigQuerySubscription(richBigQueryConfig());
        writer.validated.clear();

        // The request carries another table, which the mask does not name.
        grpcUpdate(grpcBigQuery("p1.d1.other"), "bigquery_config.write_metadata");

        Map<String, Object> expected = richBigQueryConfig();
        expected.put("writeMetadata", true);
        assertEquals(expected, service.getSubscription(BQ_SUB).getBigQueryConfig());
        assertEquals(List.of("p1.d1.t1"), writer.validated);
    }

    @Test
    void grpcChildMaskOnTheTableAloneKeepsTheStoredFlags() {
        RecordingExportWriter writer = useExportWriter();
        createBigQuerySubscription(richBigQueryConfig());
        writer.validated.clear();

        grpcUpdate(grpcBigQuery("p1.d1.t2"), "bigquery_config.table");

        Map<String, Object> expected = richBigQueryConfig();
        expected.put("table", "p1.d1.t2");
        assertEquals(expected, service.getSubscription(BQ_SUB).getBigQueryConfig());
        assertEquals(List.of("p1.d1.t2"), writer.validated);
    }

    @Test
    void grpcMaskOfTheOutputOnlyStateChangesNothingAndNeverClearsTheConfig() {
        RecordingExportWriter writer = useExportWriter();
        writer.state = BigQueryConfig.State.PERMISSION_DENIED;
        createBigQuerySubscription(richBigQueryConfig());
        writer.validated.clear();
        writer.state = BigQueryConfig.State.ACTIVE;

        grpcUpdate(Subscription.newBuilder().setName(BQ_SUB).build(), "bigquery_config.state");

        StoredSubscription stored = service.getSubscription(BQ_SUB);
        assertEquals(richBigQueryConfig(), stored.getBigQueryConfig());
        assertEquals(BigQueryConfig.State.PERMISSION_DENIED, service.bigQueryState(stored));
        assertEquals(List.of(), writer.validated);
    }

    @Test
    void grpcChildMaskOnASubscriptionWithoutAConfigMergesOntoAnEmptyOne() {
        RecordingExportWriter writer = useExportWriter();
        service.createSubscription(BQ_SUB, BQ_TOPIC, 10);

        GcpException noTable = refused(() -> grpcUpdate(grpcBigQuery("p1.d1.t1"), "bigquery_config.write_metadata"));
        assertEquals("INVALID_ARGUMENT", noTable.getGcpStatus());
        assertNull(service.getSubscription(BQ_SUB).getBigQueryConfig());
        assertEquals(List.of(), writer.validated);

        grpcUpdate(grpcBigQuery("p1.d1.t1"), "bigquery_config.table");

        assertEquals(Map.of("table", "p1.d1.t1"), service.getSubscription(BQ_SUB).getBigQueryConfig());
    }

    @Test
    void grpcChildMaskThatLeavesNoValidTableIsRefusedAndChangesNothing() {
        useExportWriter();
        createBigQuerySubscription(richBigQueryConfig());

        GcpException e = refused(() -> grpcUpdate(
                Subscription.newBuilder().setName(BQ_SUB).setBigqueryConfig(BigQueryConfig.getDefaultInstance()).build(),
                "bigquery_config.table"));

        assertEquals("INVALID_ARGUMENT", e.getGcpStatus());
        assertEquals(richBigQueryConfig(), service.getSubscription(BQ_SUB).getBigQueryConfig());
    }

    @Test
    void restChildMaskChangesOnlyTheNamedFieldAndKeepsTheTableAndTheOtherFlags() {
        RecordingExportWriter writer = useExportWriter();
        createBigQuerySubscription(richBigQueryConfig());
        writer.validated.clear();

        // The body carries another table, which the mask does not name; both spellings of the mask are read.
        restUpdate(null, Map.of("table", "p1.d1.other", "writeMetadata", true), "bigqueryConfig.writeMetadata");

        Map<String, Object> expected = richBigQueryConfig();
        expected.put("writeMetadata", true);
        assertEquals(expected, service.getSubscription(BQ_SUB).getBigQueryConfig());
        restUpdate(null, Map.of("writeMetadata", false), "bigquery_config.write_metadata");
        assertEquals(richBigQueryConfig(), service.getSubscription(BQ_SUB).getBigQueryConfig());
        assertEquals(List.of("p1.d1.t1", "p1.d1.t1"), writer.validated);
    }

    @Test
    void restChildMaskOnTheTableAloneKeepsTheStoredFlags() {
        RecordingExportWriter writer = useExportWriter();
        createBigQuerySubscription(richBigQueryConfig());
        writer.validated.clear();

        restUpdate(null, Map.of("table", "p1.d1.t2", "writeMetadata", true), "bigqueryConfig.table");

        Map<String, Object> expected = richBigQueryConfig();
        expected.put("table", "p1.d1.t2");
        assertEquals(expected, service.getSubscription(BQ_SUB).getBigQueryConfig());
        assertEquals(List.of("p1.d1.t2"), writer.validated);
    }

    @Test
    void restMaskOfTheOutputOnlyStateChangesNothingAndNeverClearsTheConfig() {
        RecordingExportWriter writer = useExportWriter();
        createBigQuerySubscription(richBigQueryConfig());
        writer.validated.clear();

        restUpdate(null, Map.of("state", "ACTIVE"), "bigqueryConfig.state");
        restUpdate(null, null, "bigqueryConfig.state");

        assertEquals(richBigQueryConfig(), service.getSubscription(BQ_SUB).getBigQueryConfig());
        assertEquals(List.of(), writer.validated);
    }

    @Test
    void restChildMaskOnASubscriptionWithoutAConfigMergesOntoAnEmptyOne() {
        RecordingExportWriter writer = useExportWriter();
        service.createSubscription(BQ_SUB, BQ_TOPIC, 10);

        GcpException noTable = refused(() -> restUpdate(null, Map.of("writeMetadata", true),
                "bigqueryConfig.writeMetadata"));
        assertEquals("INVALID_ARGUMENT", noTable.getGcpStatus());
        assertNull(service.getSubscription(BQ_SUB).getBigQueryConfig());
        assertEquals(List.of(), writer.validated);

        restUpdate(null, Map.of("table", "p1.d1.t1"), "bigqueryConfig.table");

        assertEquals(Map.of("table", "p1.d1.t1"), service.getSubscription(BQ_SUB).getBigQueryConfig());
    }

    @Test
    void aRootMaskStillReplacesTheWholeConfigAndAnUnsentRootClearsIt() {
        useExportWriter();
        createBigQuerySubscription(richBigQueryConfig());

        restUpdate(null, Map.of("table", "p1.d1.t2"), "bigqueryConfig");
        assertEquals(Map.of("table", "p1.d1.t2"), service.getSubscription(BQ_SUB).getBigQueryConfig());

        grpcUpdate(Subscription.newBuilder().setName(BQ_SUB).build(), "bigquery_config");
        assertNull(service.getSubscription(BQ_SUB).getBigQueryConfig());
    }

    @Test
    void aStoredConfigOfAnOlderVersionWithNoKnownKeyStillCountsAsBigQueryForAPushUpdate() {
        useExportWriter();
        createBigQuerySubscription(Map.of("table", "p1.d1.t1"));
        // A version that kept the state in the map.
        StoredSubscription legacy = subStore.get(BQ_SUB).orElseThrow();
        legacy.setBigQueryConfig(new LinkedHashMap<>(Map.of("state", "ACTIVE")));
        subStore.put(BQ_SUB, legacy);

        GcpException grpc = refused(() -> grpcUpdate(Subscription.newBuilder().setName(BQ_SUB)
                .setPushConfig(PushConfig.newBuilder().setPushEndpoint(RACED_HOOK)).build(), "push_config"));
        GcpException rest = refused(() -> restUpdate(RACED_HOOK, null, "pushConfig"));
        GcpException modify = refused(() -> service.modifyPushConfig(BQ_SUB, RACED_HOOK, null));

        assertEquals("INVALID_ARGUMENT", grpc.getGcpStatus());
        assertEquals(PUSH_WITH_BIGQUERY, grpc.getMessage());
        assertEquals(PUSH_WITH_BIGQUERY, rest.getMessage());
        assertEquals(PUSH_WITH_BIGQUERY, modify.getMessage());
        assertFalse(service.getSubscription(BQ_SUB).hasPushEndpoint());
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("endsOfASubscription")
    void aRecreateDuringADeleteOrDetachWaitsAndKeepsItsState(
            String name, Consumer<PubSubService> end) throws Exception {
        PausableSubscriptionStore store = new PausableSubscriptionStore();
        RecordingExportWriter writer = useExportWriter();
        service.shutdownExecutors();
        subStore = store;
        service = new PubSubService(new InMemoryStorage<>(), subStore, new InMemoryStorage<>(), iamService, clock,
                new RecordingRetryExecutor(), PUSH_TIMEOUT, null, Duration.ZERO, writer);
        service.createTopic(BQ_TOPIC);
        createBigQuerySubscription(Map.of("table", "p1.d1.t1"));
        store.armEndPause();

        try (ExecutorService executor = Executors.newFixedThreadPool(2)) {
            // The end has removed the subscription from the store and not its state yet.
            Future<?> endCall = executor.submit(() -> end.accept(service));
            AtomicReference<Thread> recreating = new AtomicReference<>();
            Future<?> recreate;
            try {
                assertTrue(store.endEntered.await(5, TimeUnit.SECONDS), name + " never reached the store");
                writer.state = BigQueryConfig.State.PERMISSION_DENIED;
                recreate = executor.submit(() -> {
                    recreating.set(Thread.currentThread());
                    if (name.equals("detach")) {
                        service.deleteSubscription(BQ_SUB);
                    }
                    createBigQuerySubscription(Map.of("table", "p1.d1.t1"));
                });
                ThreadStates.awaitBlockedOrDone(recreating, recreate);
                assertFalse(recreate.isDone());
            } finally {
                store.endRelease.countDown();
            }
            endCall.get(5, TimeUnit.SECONDS);
            recreate.get(5, TimeUnit.SECONDS);
        }

        assertEquals(BigQueryConfig.State.PERMISSION_DENIED, service.bigQueryState(service.getSubscription(BQ_SUB)));
    }

    static Stream<Arguments> endsOfASubscription() {
        return Stream.of(
                Arguments.of("delete", (Consumer<PubSubService>) s -> s.deleteSubscription(BQ_SUB)),
                Arguments.of("detach", (Consumer<PubSubService>) s -> s.detachSubscription(BQ_SUB)));
    }

    @Test
    void updateThatSetsBigQueryOnAPushSubscriptionIsRefusedUnlessItClearsThePushEndpoint() {
        RecordingExportWriter writer = useExportWriter();
        createPushSubscription();

        GcpException grpc = refused(() -> grpcUpdate(grpcBigQuery("p1.d1.t1"), "bigquery_config"));
        GcpException rest = refused(() -> restUpdate(null, Map.of("table", "p1.d1.t1"), "bigqueryConfig"));

        assertEquals("INVALID_ARGUMENT", grpc.getGcpStatus());
        assertEquals(PUSH_WITH_BIGQUERY, grpc.getMessage());
        assertEquals(PUSH_WITH_BIGQUERY, rest.getMessage());
        assertEquals(List.of(), writer.validated);
        assertNull(service.getSubscription(BQ_SUB).getBigQueryConfig());
        assertEquals(RACED_HOOK, service.getSubscription(BQ_SUB).getPushEndpoint());

        // The same update takes the push endpoint away.
        grpcUpdate(grpcBigQuery("p1.d1.t1").toBuilder().setPushConfig(PushConfig.getDefaultInstance()).build(),
                "bigquery_config", "push_config");
        StoredSubscription stored = service.getSubscription(BQ_SUB);
        assertEquals("p1.d1.t1", stored.getBigQueryConfig().get("table"));
        assertFalse(stored.hasPushEndpoint());
    }

    @Test
    void restUpdateThatSetsBigQueryAndClearsThePushEndpointIsAccepted() {
        useExportWriter();
        createPushSubscription();

        restUpdate("", Map.of("table", "p1.d1.t1"), "bigqueryConfig", "pushConfig");

        StoredSubscription stored = service.getSubscription(BQ_SUB);
        assertEquals("p1.d1.t1", stored.getBigQueryConfig().get("table"));
        assertFalse(stored.hasPushEndpoint());
    }

    @Test
    void updateThatSetsAPushEndpointOnABigQuerySubscriptionIsRefusedUnlessItClearsTheConfig() {
        RecordingExportWriter writer = useExportWriter();
        createBigQuerySubscription(Map.of("table", "p1.d1.t1"));
        writer.validated.clear();

        GcpException grpc = refused(() -> grpcUpdate(Subscription.newBuilder().setName(BQ_SUB)
                .setPushConfig(PushConfig.newBuilder().setPushEndpoint(RACED_HOOK)).build(), "push_config"));
        GcpException rest = refused(() -> restUpdate(RACED_HOOK, null, "pushConfig"));
        GcpException whole = refused(() -> restUpdate(RACED_HOOK, Map.of("table", "p1.d1.t1")));

        assertEquals(PUSH_WITH_BIGQUERY, grpc.getMessage());
        assertEquals(PUSH_WITH_BIGQUERY, rest.getMessage());
        assertEquals("INVALID_ARGUMENT", whole.getGcpStatus());
        // A push change does not look the table up again.
        assertEquals(List.of(), writer.validated);
        assertFalse(service.getSubscription(BQ_SUB).hasPushEndpoint());
        assertEquals("p1.d1.t1", service.getSubscription(BQ_SUB).getBigQueryConfig().get("table"));

        // The same update takes the BigQuery config away.
        restUpdate(RACED_HOOK, null, "pushConfig", "bigqueryConfig");
        StoredSubscription stored = service.getSubscription(BQ_SUB);
        assertNull(stored.getBigQueryConfig());
        assertEquals(RACED_HOOK, stored.getPushEndpoint());
    }

    @Test
    void anUpdateThatLeavesPushAndBigQueryAloneIsNotRefusedForAStoredPair() {
        useExportWriter();
        createBigQuerySubscription(Map.of("table", "p1.d1.t1"));
        // A version without the check could store this.
        StoredSubscription saved = subStore.get(BQ_SUB).orElseThrow();
        saved.setPushEndpoint(RACED_HOOK);
        subStore.put(BQ_SUB, saved);

        grpcUpdate(Subscription.newBuilder().setName(BQ_SUB).putLabels("env", "ci").build(), "labels");

        assertEquals(Map.of("env", "ci"), service.getSubscription(BQ_SUB).getLabels());
    }

    @Test
    void modifyPushConfigWithAnEndpointOnABigQuerySubscriptionIsRefused() {
        useExportWriter();
        createBigQuerySubscription(Map.of("table", "p1.d1.t1"));

        GcpException e = refused(() -> service.modifyPushConfig(BQ_SUB, RACED_HOOK, null));
        GcpException viaProto = refused(() -> service.modifyPushConfig(BQ_SUB,
                PushConfig.newBuilder().setPushEndpoint(RACED_HOOK).build()));

        assertEquals("INVALID_ARGUMENT", e.getGcpStatus());
        assertEquals(PUSH_WITH_BIGQUERY, e.getMessage());
        assertEquals(PUSH_WITH_BIGQUERY, viaProto.getMessage());
        assertFalse(service.getSubscription(BQ_SUB).hasPushEndpoint());
        // An empty endpoint is a pull configuration, which a BigQuery subscription keeps.
        service.modifyPushConfig(BQ_SUB, "", null);
        assertEquals("p1.d1.t1", service.getSubscription(BQ_SUB).getBigQueryConfig().get("table"));
    }

    static Stream<Arguments> pushAgainstBigQuery() {
        List<SubscriptionChange> bigQuery = List.of(
                new SubscriptionChange("BigQuery by gRPC update", false, true, s -> s.updateSubscription(
                        grpcBigQuery("p1.d1.t1").toBuilder().setName(RACED_SUB).build(),
                        FieldMask.newBuilder().addPaths("bigquery_config").build())),
                new SubscriptionChange("BigQuery by REST update", false, true, s -> s.updateSubscription(
                        RACED_SUB, 0, null, null, null, null, null, Map.of("table", "p1.d1.t1"), null, null, null,
                        null, null, List.of("bigqueryConfig"))));
        List<SubscriptionChange> push = List.of(
                new SubscriptionChange("push by ModifyPushConfig", false, false,
                        s -> s.modifyPushConfig(RACED_SUB, RACED_HOOK, null)),
                new SubscriptionChange("push by gRPC update", false, false, s -> s.updateSubscription(
                        Subscription.newBuilder().setName(RACED_SUB)
                                .setPushConfig(PushConfig.newBuilder().setPushEndpoint(RACED_HOOK)).build(),
                        FieldMask.newBuilder().addPaths("push_config").build())),
                new SubscriptionChange("push by REST update", false, false, s -> s.updateSubscription(
                        RACED_SUB, 0, null, null, null, null, RACED_HOOK, null, null, null, null, null, null,
                        List.of("pushConfig"))));
        return bigQuery.stream().flatMap(b -> push.stream().flatMap(
                p -> Stream.of(Arguments.of(b, p), Arguments.of(p, b))));
    }

    @ParameterizedTest(name = "{0}, then {1}")
    @MethodSource("pushAgainstBigQuery")
    void changeThatWouldPairPushWithBigQueryWaitsForTheOtherAndIsRefused(
            SubscriptionChange first, SubscriptionChange second) throws Exception {
        PausableSubscriptionStore store = new PausableSubscriptionStore();
        service.shutdownExecutors();
        subStore = store;
        service = newService(PUSH_TIMEOUT);
        service.createTopic("projects/p1/topics/topic1");
        service.createSubscription(RACED_SUB, "projects/p1/topics/topic1", 10);
        store.armPause();

        try (ExecutorService executor = Executors.newFixedThreadPool(2)) {
            // The first call has passed the check and has not stored its change yet.
            Future<?> firstCall = executor.submit(() -> first.call().accept(service));
            AtomicReference<Thread> secondThread = new AtomicReference<>();
            Future<?> secondCall;
            try {
                assertTrue(store.entered.await(5, TimeUnit.SECONDS), first + " never reached its put");
                secondCall = executor.submit(() -> {
                    secondThread.set(Thread.currentThread());
                    second.call().accept(service);
                });
                ThreadStates.awaitBlockedOrDone(secondThread, secondCall);
                assertFalse(secondCall.isDone(), second + " ran while " + first + " held the subscription");
            } finally {
                store.release.countDown();
            }
            firstCall.get(5, TimeUnit.SECONDS);
            ExecutionException refused = assertThrows(ExecutionException.class,
                    () -> secondCall.get(5, TimeUnit.SECONDS));
            GcpException cause = assertInstanceOf(GcpException.class, refused.getCause());
            assertEquals("INVALID_ARGUMENT", cause.getGcpStatus());
            assertEquals(PUSH_WITH_BIGQUERY, cause.getMessage());
        }

        StoredSubscription stored = service.getSubscription(RACED_SUB);
        assertEquals(first.bigQuery(), stored.getBigQueryConfig() != null);
        assertEquals(!first.bigQuery(), stored.hasPushEndpoint());
    }

    private static final String RACED_SUB = "projects/p1/subscriptions/raced";
    private static final String RACED_HOOK = "http://127.0.0.1:1/hook";

    /** A call that turns exactly-once delivery on, or one that sets a push endpoint or a BigQuery config. */
    private record SubscriptionChange(String name, boolean exactlyOnce, boolean bigQuery,
            Consumer<PubSubService> call) {
        @Override
        public String toString() {
            return name;
        }
    }

    /**
     * Subscription store that behaves like a persistent backend: reads and writes hand out deep copies, so a
     * stale copy held by a paused writer stays stale. The first put after {@link #armPause()} signals
     * {@link #entered} and waits for {@link #release} before storing.
     */
    private static final class PausableSubscriptionStore extends InMemoryStorage<String, StoredSubscription> {
        private static final ObjectMapper MAPPER = CoreJackson.jsonMapper();

        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final CountDownLatch endEntered = new CountDownLatch(1);
        final CountDownLatch endRelease = new CountDownLatch(1);
        private final AtomicBoolean armed = new AtomicBoolean();
        private final AtomicBoolean endArmed = new AtomicBoolean();

        void armPause() {
            armed.set(true);
        }

        /** Pauses the first delete after it has removed the entry, or the first detaching put after it stored it. */
        void armEndPause() {
            endArmed.set(true);
        }

        @Override
        public void delete(String key) {
            super.delete(key);
            pauseEnd();
        }

        private void pauseEnd() {
            if (endArmed.compareAndSet(true, false)) {
                endEntered.countDown();
                try {
                    assertTrue(endRelease.await(5, TimeUnit.SECONDS), "paused end was never released");
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(e);
                }
            }
        }

        @Override
        public void put(String key, StoredSubscription value) {
            if (armed.compareAndSet(true, false)) {
                entered.countDown();
                try {
                    assertTrue(release.await(5, TimeUnit.SECONDS), "paused put was never released");
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(e);
                }
            }
            super.put(key, copy(value));
            if (value.isDetached()) {
                pauseEnd();
            }
        }

        @Override
        public Optional<StoredSubscription> get(String key) {
            return super.get(key).map(PausableSubscriptionStore::copy);
        }

        @Override
        public List<StoredSubscription> scan(Predicate<String> keyFilter) {
            return super.scan(keyFilter).stream().map(PausableSubscriptionStore::copy).toList();
        }

        private static StoredSubscription copy(StoredSubscription subscription) {
            return MAPPER.readValue(MAPPER.writeValueAsString(subscription), StoredSubscription.class);
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(5, TimeUnit.SECONDS));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
    }

    private Timestamp secondsFromNow(long seconds) {
        return Timestamp.newBuilder().setSeconds(clock.instant().getEpochSecond() + seconds).build();
    }
}
