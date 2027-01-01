package io.floci.gcp.services.pubsub;

import com.google.protobuf.ByteString;
import com.google.protobuf.Duration;
import com.google.protobuf.FieldMask;
import com.google.protobuf.Timestamp;
import com.google.pubsub.v1.CloudStorageConfig;
import com.google.pubsub.v1.CloudStorageConfig.AvroConfig;
import com.google.pubsub.v1.Encoding;
import com.google.pubsub.v1.PubsubMessage;
import com.google.pubsub.v1.ReceivedMessage;
import com.google.pubsub.v1.SchemaSettings;
import com.google.pubsub.v1.Subscription;
import com.google.pubsub.v1.Topic;
import io.floci.core.storage.InMemoryStorage;
import io.floci.gcp.core.common.GcpException;
import io.floci.gcp.services.iam.IamService;
import io.floci.gcp.services.iam.IamServices;
import io.floci.gcp.services.pubsub.model.StoredSubscription;
import io.floci.gcp.testing.ThreadStates;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PubSubCloudStorageFilesServiceTest {

    private static final String TOPIC = "projects/p1/topics/topic1";
    private static final String DEAD_LETTERS = "projects/p1/topics/dead-letters";
    private static final String SUBSCRIPTION = "projects/p1/subscriptions/sub1";
    private static final String MASK = "cloud_storage_config";
    private static final java.time.Duration MINUTE = java.time.Duration.ofMinutes(1);

    private final MutableClock clock = new MutableClock(Instant.parse("2026-01-01T00:00:00Z"));
    private final Bucket bucket = new Bucket();
    private final SubscriptionStore subscriptions = new SubscriptionStore();
    private PubSubSchemaService schemas;
    private PubSubService service;

    /** What ends the config that the open files of the subscription have. */
    private enum End {
        DELETE(service -> service.deleteSubscription(SUBSCRIPTION)),
        DETACH(service -> service.detachSubscription(SUBSCRIPTION)),
        GRPC_PULL(service -> update(service, Subscription.getDefaultInstance(), MASK)),
        GRPC_PREFIX(service -> update(service, Subscription.newBuilder().setCloudStorageConfig(
                config().setFilenamePrefix("new/")).build(), MASK + ".filename_prefix")),
        REST_PULL(service -> restUpdate(service, null, "cloudStorageConfig")),
        REST_PREFIX(service -> restUpdate(service, config().setFilenamePrefix("new/").build(),
                "cloudStorageConfig.filenamePrefix"));

        private final Consumer<PubSubService> call;

        End(Consumer<PubSubService> call) {
            this.call = call;
        }
    }

    @BeforeEach
    void setUp() {
        IamService iam = IamServices.inMemory();
        schemas = new PubSubSchemaService(new InMemoryStorage<>(), clock, iam);
        service = new PubSubService(new InMemoryStorage<>(), subscriptions, new InMemoryStorage<>(), iam,
                clock, Executors.newScheduledThreadPool(1), null, null, java.time.Duration.ZERO,
                BigQueryExportWriter.NONE, schemas, bucket);
        service.createTopic(TOPIC);
        service.createTopic(DEAD_LETTERS);
    }

    @AfterEach
    void tearDown() {
        service.shutdownExecutors();
    }

    @Test
    void fileIsWrittenOnceTheLongestTimeSinceItsFirstMessageIsOver() {
        create(config().setFilenamePrefix("a/").setFilenameSuffix(".txt"));
        publish("one");
        clock.advance(MINUTE.minusMillis(1));
        publish("two");
        service.writeDueFiles();
        assertEquals(List.of(), bucket.files());

        clock.advance(java.time.Duration.ofMillis(1));
        service.writeDueFiles();
        service.writeDueFiles();

        clock.advance(MINUTE);
        service.expireLeases();
        service.writeDueFiles();
        assertEquals(List.of("one\ntwo\n"), bucket.files());
        assertTrue(bucket.names.getFirst().matches("bucket1:a/2026-01-01T00:00:00\\+00:00_[0-9a-f]{6}\\.txt"),
                bucket.names.toString());
        assertEquals(List.of(), pullAfterTheFiles());
    }

    @Test
    void fileIsFullWithTheMostMessages() {
        create(config().setMaxMessages(1000));
        publish(IntStream.range(0, 2500).mapToObj(Integer::toString).toArray(String[]::new));

        service.writeDueFiles();

        assertEquals(List.of(1000L, 1000L), bucket.files().stream().map(file -> file.lines().count()).toList());
        assertTrue(bucket.files().getLast().startsWith("1000\n1001\n"));
        clock.advance(MINUTE);
        service.writeDueFiles();
        assertEquals(500, bucket.files().getLast().lines().count());
    }

    @Test
    void fileHasNoMoreThanTheMostBytesButALargerMessageGetsOneOfItsOwn() {
        create(config().setMaxBytes(1000));
        String line = "x".repeat(199);
        publish("y".repeat(1500), line, line, line, line, line, "z");

        service.writeDueFiles();
        assertEquals(List.of(1501, 1000), bucket.files().stream().map(String::length).toList());

        clock.advance(MINUTE);
        service.writeDueFiles();
        assertEquals("z\n", bucket.files().getLast());
    }

    @Test
    void mostBytesCountTheHeaderAndTheBlocksOfAvro() {
        create(config().setMaxBytes(1000).setAvroConfig(AvroConfig.getDefaultInstance()));
        String data = "x".repeat(200);

        publish(data, data, data, data);
        service.writeDueFiles();

        // The size that real Pub/Sub wrote for three messages of 200 bytes.
        assertEquals(List.of(859), bucket.files().stream().map(String::length).toList());
    }

    @ParameterizedTest
    @EnumSource(End.class)
    void openFileIsWrittenWhenTheSubscriptionLosesItsConfig(End end) {
        create(config().setFilenamePrefix("old/"));
        publish("one", "two");

        end.call.accept(service);

        assertEquals(List.of("one\ntwo\n"), bucket.files());
        assertTrue(bucket.names.getFirst().startsWith("bucket1:old/"), bucket.names.toString());
        clock.advance(MINUTE);
        service.writeDueFiles();
        assertEquals(1, bucket.files().size());
    }

    @Test
    void updateThatKeepsTheConfigLeavesTheFileOpen() {
        create(config());
        publish("one");

        update(service, Subscription.newBuilder().putLabels("a", "b").setCloudStorageConfig(config()).build(),
                "labels", MASK);
        assertEquals(List.of(), bucket.files());

        clock.advance(MINUTE);
        service.writeDueFiles();
        assertEquals(List.of("one\n"), bucket.files());
    }

    @Test
    void messageOfAPullSubscriptionGoesToAFileAfterItGetsABucket() {
        service.createSubscription(SUBSCRIPTION, TOPIC, 10);
        publish("one");
        update(service, Subscription.newBuilder().setCloudStorageConfig(config()).build(), MASK);

        clock.advance(MINUTE);
        service.writeDueFiles();

        assertEquals(List.of("one\n"), bucket.files());
    }

    @Test
    void messagesStayAndTheStateIsNotFoundWhileTheBucketIsMissing() {
        create(config());
        publish("one");
        bucket.missing = true;
        assertEquals(CloudStorageConfig.State.ACTIVE, state());

        clock.advance(MINUTE);
        service.writeDueFiles();
        assertEquals(CloudStorageConfig.State.NOT_FOUND, state());
        assertEquals(1, bucket.attempts);

        // The next try waits for the backoff.
        service.writeDueFiles();
        assertEquals(1, bucket.attempts);

        bucket.missing = false;
        clock.advance(MINUTE);
        service.writeDueFiles();
        assertEquals(List.of("one\n"), bucket.files());
        assertEquals(CloudStorageConfig.State.ACTIVE, state());
    }

    @Test
    void anotherBucketOrSubscriptionHasNotTheStateOfTheMissingOne() {
        create(config());
        publish("one");
        bucket.missing = true;
        clock.advance(MINUTE);
        service.writeDueFiles();
        StoredSubscription failed = service.getSubscription(SUBSCRIPTION);

        StoredSubscription moved = failed.copy();
        moved.setCloudStorageConfig(Map.of("bucket", "bucket2"));
        StoredSubscription created = failed.copy();
        created.setCreationId("other");

        assertEquals(CloudStorageConfig.State.NOT_FOUND, service.cloudStorageState(failed));
        assertEquals(CloudStorageConfig.State.ACTIVE, service.cloudStorageState(moved));
        assertEquals(CloudStorageConfig.State.ACTIVE, service.cloudStorageState(created));
    }

    @Test
    void failedMessagesGoToTheDeadLetterTopicAfterTheMostAttempts() {
        createWithDeadLetters();
        service.createSubscription("projects/p1/subscriptions/dead", DEAD_LETTERS, 10);
        publish("one");
        bucket.failure = GcpException.internal("no space");

        for (int attempt = 1; attempt <= 5; attempt++) {
            assertEquals(List.of(), pull("projects/p1/subscriptions/dead"));
            clock.advance(MINUTE);
            service.writeDueFiles();
            assertEquals(attempt, bucket.attempts);
        }

        assertEquals(List.of("one"), pull("projects/p1/subscriptions/dead"));
        bucket.failure = null;
        clock.advance(MINUTE);
        service.writeDueFiles();
        assertEquals(List.of(), bucket.files());
        assertEquals(CloudStorageConfig.State.ACTIVE, state());
    }

    @Test
    void messageThatTheDeadLetterTopicRefusesWaitsForTheBackoff() {
        createWithDeadLetters();
        schemas.create("projects/p1", "schema1", PubSubSchemaService.AVRO, "{\"type\":\"int\"}");
        bind(DEAD_LETTERS, "schema1");
        publish("one");
        bucket.failure = GcpException.internal("no space");
        for (int attempt = 1; attempt <= 5; attempt++) {
            clock.advance(MINUTE);
            service.writeDueFiles();
        }
        assertEquals(5, bucket.attempts);

        bucket.failure = null;
        service.writeDueFiles();
        assertEquals(List.of(), bucket.files());
        clock.advance(MINUTE);
        service.writeDueFiles();
        assertEquals(List.of("one\n"), bucket.files());
    }

    @Test
    void eachSchemaRevisionGetsItsOwnFileAndADeletedOneHoldsUpNoOther() {
        String fields = "{\"type\":\"record\",\"name\":\"R\",\"fields\":[{\"name\":\"a\",\"type\":\"string\"}%s]}";
        schemas.create("projects/p1", "schema1", PubSubSchemaService.AVRO, fields.formatted(""));
        String second = schemas.commit("projects/p1/schemas/schema1", "projects/p1/schemas/schema1", PubSubSchemaService.AVRO,
                fields.formatted(",{\"name\":\"b\",\"type\":\"string\",\"default\":\"\"}")).revisionId();
        bind(TOPIC, "schema1");
        create(config().setAvroConfig(AvroConfig.newBuilder().setUseTopicSchema(true)));
        publish("\u0002c\u0002m", "\u0002d", "\u0002e\u0002n", "\u0002f");

        clock.advance(MINUTE);
        service.writeDueFiles();
        assertEquals(2, bucket.files().size());
        assertTrue(bucket.files().getFirst().contains("\"b\"") && bucket.files().getFirst().contains("\u0002e\u0002n"));
        assertFalse(bucket.files().getLast().contains("\"b\"") || bucket.files().getLast().contains("\u0002e\u0002n"));
        assertTrue(bucket.files().getLast().contains("\u0002d") && bucket.files().getLast().contains("\u0002f"));

        publish("\u0002c\u0002m", "\u0002g");
        schemas.deleteRevision("projects/p1/schemas/schema1@" + second);
        clock.advance(MINUTE);
        service.writeDueFiles();
        assertEquals(3, bucket.files().size());
        assertTrue(bucket.files().getLast().contains("\u0002g"));
        assertEquals(CloudStorageConfig.State.ACTIVE, state());
    }

    @Test
    void messageWhoseSchemaDoesNotFitTheFileStaysInTheQueue() {
        String fields = "{\"type\":\"record\",\"name\":\"R\",\"fields\":[{\"name\":\"a\",\"type\":\"string\"}%s]}";
        schemas.create("projects/p1", "schema1", PubSubSchemaService.AVRO, fields.formatted(""));
        schemas.commit("projects/p1/schemas/schema1", "projects/p1/schemas/schema1", PubSubSchemaService.AVRO,
                fields.formatted(",{\"name\":\"message_id\",\"type\":\"string\",\"default\":\"\"}"));
        bind(TOPIC, "schema1", Encoding.BINARY);
        create(config().setAvroConfig(AvroConfig.newBuilder().setUseTopicSchema(true).setWriteMetadata(true)));
        publish("\u0002c\u0002m", "\u0002d");
        bind(TOPIC, "schema1", Encoding.JSON);
        publish("{\"a\":\"e\"}");

        clock.advance(MINUTE);
        service.writeDueFiles();

        assertEquals(1, bucket.files().size());
        assertTrue(bucket.files().getFirst().contains("\u0002d") && !bucket.files().getFirst().contains("\u0002m"));
        assertEquals(List.of("\u0002c\u0002m", "{\"a\":\"e\"}"), pullAfterTheFiles());
    }

    @Test
    void messagesStayInTheQueueWhileCloudStorageIsDisabled() {
        create(config());
        publish("one");
        bucket.state = CloudStorageConfig.State.PERMISSION_DENIED;
        clock.advance(MINUTE);
        service.writeDueFiles();
        assertEquals(0, bucket.attempts);
        assertEquals(CloudStorageConfig.State.PERMISSION_DENIED, state());

        assertEquals(List.of("one"), pullAfterTheFiles());
    }

    @Test
    void messagePublishedWithoutASchemaGetsThePlainAvroFormat() {
        create(config().setAvroConfig(AvroConfig.newBuilder().setUseTopicSchema(true)));
        publish("one");

        clock.advance(MINUTE);
        service.writeDueFiles();

        assertTrue(bucket.files().getFirst().contains("\"PubsubMessage\""));
    }

    @Test
    void writeHoldsNoLockAndASeekDuringItWritesTheMessageAgain() {
        create(config());
        publish("one");
        clock.advance(MINUTE);
        bucket.onWrite(() -> {
            CompletableFuture<Void> rival = CompletableFuture.runAsync(() -> {
                service.seek(SUBSCRIPTION, null, Timestamp.getDefaultInstance());
                update(service, Subscription.newBuilder().putLabels("a", "b").build(), "labels");
                service.publish(TOPIC, List.of(message("two")));
            });
            assertDoesNotThrow(() -> rival.get(10, TimeUnit.SECONDS));
        });

        service.writeDueFiles();

        assertEquals(List.of("one\n", "one\ntwo\n"), bucket.files());
        assertEquals(List.of(), pullAfterTheFiles());
    }

    @Test
    void snapshotHasTheMessagesThatWaitForAFile() {
        create(config());
        publish("one");
        service.createSnapshot("projects/p1/snapshots/snap1", SUBSCRIPTION, null);
        clock.advance(MINUTE);
        service.writeDueFiles();

        service.seek(SUBSCRIPTION, "projects/p1/snapshots/snap1", null);
        service.writeDueFiles();

        assertEquals(List.of("one\n", "one\n"), bucket.files());
    }

    @Test
    void messagePublishedAfterAnUpdateToPullGoesToNoFile() throws Exception {
        create(config().setMaxMessages(1000));
        publish("one");
        AtomicReference<Thread> updater = new AtomicReference<>();
        FutureTask<Void> updateAndPublish = new FutureTask<>(() -> {
            update(service, Subscription.getDefaultInstance(), MASK);
            publish(IntStream.range(0, 1000).mapToObj(Integer::toString).toArray(String[]::new));
            return null;
        });
        // The second read of the run is the one that a file rests on.
        subscriptions.afterRead(2, () -> {
            updater.set(new Thread(updateAndPublish));
            updater.get().start();
            assertDoesNotThrow(() -> ThreadStates.awaitBlockedOrDone(updater, updateAndPublish));
        });

        service.writeDueFiles();
        updateAndPublish.get(10, TimeUnit.SECONDS);
        service.writeDueFiles();

        assertEquals(List.of("one\n"), bucket.files());
        assertEquals("0", pull(SUBSCRIPTION).getFirst());
    }

    @Test
    void storageSubscriptionGivesNoMessagesToAPull() {
        create(config());
        publish("one");

        GcpException refused = assertThrows(GcpException.class, () -> service.pull(SUBSCRIPTION, 1));
        assertEquals("FAILED_PRECONDITION", refused.getGcpStatus());
        assertEquals("This method is not supported for this subscription type.", refused.getMessage());
        assertEquals(refused.getMessage(), assertThrows(GcpException.class,
                () -> service.modifyAckDeadline(SUBSCRIPTION, List.of("x"), 10)).getMessage());
        service.detachSubscription(SUBSCRIPTION);
        assertEquals(refused.getMessage(),
                assertThrows(GcpException.class, () -> service.pull(SUBSCRIPTION, 1)).getMessage());
    }

    private static CloudStorageConfig.Builder config() {
        return CloudStorageConfig.newBuilder().setBucket("bucket1")
                .setMaxDuration(Duration.newBuilder().setSeconds(60));
    }

    private void create(CloudStorageConfig.Builder config) {
        create(config, null);
    }

    private void createWithDeadLetters() {
        create(config(), DEAD_LETTERS);
    }

    private void create(CloudStorageConfig.Builder config, String deadLetterTopic) {
        service.createSubscription(SUBSCRIPTION, TOPIC, 0, null, false, null, null, null, null, null, null, null,
                config.build(), null, null, deadLetterTopic, 5, false, false);
    }

    private static void update(PubSubService service, Subscription change, String... paths) {
        service.updateSubscription(change.toBuilder().setName(SUBSCRIPTION).build(),
                FieldMask.newBuilder().addAllPaths(List.of(paths)).build());
    }

    private static void restUpdate(PubSubService service, CloudStorageConfig config, String path) {
        service.updateSubscription(SUBSCRIPTION, 0, null, null, null, null, null, null, null, null, null, config,
                null, null, null, null, null, List.of(path));
    }

    private void bind(String topic, String schema) {
        bind(topic, schema, Encoding.BINARY);
    }

    private void bind(String topic, String schema, Encoding encoding) {
        service.updateTopic(topic, Topic.newBuilder().setName(topic)
                .setSchemaSettings(SchemaSettings.newBuilder()
                        .setSchema("projects/p1/schemas/" + schema).setEncoding(encoding)).build(),
                FieldMask.newBuilder().addPaths("schema_settings").build());
    }

    private void publish(String... data) {
        service.publish(TOPIC, List.of(data).stream().map(PubSubCloudStorageFilesServiceTest::message).toList());
    }

    private static PubsubMessage message(String data) {
        return PubsubMessage.newBuilder().setData(ByteString.copyFromUtf8(data)).build();
    }

    private CloudStorageConfig.State state() {
        return service.cloudStorageState(service.getSubscription(SUBSCRIPTION));
    }

    private List<String> pullAfterTheFiles() {
        update(service, Subscription.getDefaultInstance(), MASK);
        return pull(SUBSCRIPTION);
    }

    private List<String> pull(String subscription) {
        return service.pull(subscription, 10).stream()
                .map(ReceivedMessage::getMessage).map(message -> message.getData().toStringUtf8()).toList();
    }

    /** Runs a hook on the thread that has just read a subscription. */
    private static final class SubscriptionStore extends InMemoryStorage<String, StoredSubscription> {
        private int readsToHook;
        private Runnable hook;

        void afterRead(int number, Runnable hook) {
            readsToHook = number;
            this.hook = hook;
        }

        @Override
        public Optional<StoredSubscription> get(String key) {
            Optional<StoredSubscription> read = super.get(key);
            if (hook != null && --readsToHook == 0) {
                Runnable due = hook;
                hook = null;
                due.run();
            }
            return read;
        }
    }

    /** Keeps the files that the service writes, and fails like a bucket does. */
    private static final class Bucket implements CloudStorageExportWriter {
        final List<String> names = new ArrayList<>();
        private final List<String> contents = new ArrayList<>();
        int attempts;
        CloudStorageConfig.State state = CloudStorageConfig.State.ACTIVE;
        boolean missing;
        GcpException failure;
        private Runnable onWrite;

        void onWrite(Runnable hook) {
            onWrite = hook;
        }

        List<String> files() {
            return contents;
        }

        @Override
        public boolean hasBucket(String bucket) {
            return !missing;
        }

        @Override
        public void write(String bucket, String object, byte[] data) {
            attempts++;
            if (onWrite != null) {
                Runnable hook = onWrite;
                onWrite = null;
                hook.run();
            }
            if (missing) {
                throw GcpException.notFound("Bucket not found: " + bucket);
            }
            if (failure != null) {
                throw failure;
            }
            names.add(bucket + ":" + object);
            contents.add(new String(data, StandardCharsets.ISO_8859_1));
        }

        @Override
        public CloudStorageConfig.State state() {
            return state;
        }
    }
}
