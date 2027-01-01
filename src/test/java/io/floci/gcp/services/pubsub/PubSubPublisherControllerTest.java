package io.floci.gcp.services.pubsub;

import com.google.protobuf.ByteString;
import com.google.protobuf.Duration;
import com.google.protobuf.FieldMask;
import com.google.pubsub.v1.GetTopicRequest;
import com.google.pubsub.v1.ListTopicsRequest;
import com.google.pubsub.v1.ListTopicsResponse;
import com.google.pubsub.v1.MessageStoragePolicy;
import com.google.pubsub.v1.PublishRequest;
import com.google.pubsub.v1.PublishResponse;
import com.google.pubsub.v1.PubsubMessage;
import com.google.pubsub.v1.Topic;
import com.google.pubsub.v1.UpdateTopicRequest;
import io.floci.core.storage.InMemoryStorage;
import io.floci.gcp.core.common.GcpException;
import io.floci.gcp.services.iam.IamServices;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PubSubPublisherControllerTest {

    private static final String TOPIC = "projects/p1/topics/topic1";
    private static final Duration THREE_DAYS = Duration.newBuilder().setSeconds(259200).build();
    private static final MessageStoragePolicy REGIONAL = MessageStoragePolicy.newBuilder()
            .addAllowedPersistenceRegions("us-central1").addAllowedPersistenceRegions("us-east1")
            .setEnforceInTransit(true).build();

    private PubSubService service;
    private PubSubPublisherController controller;

    @BeforeEach
    void setUp() {
        service = new PubSubService(
                new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                IamServices.inMemory(),
                new MutableClock(Instant.parse("2026-01-01T00:00:00Z")));
        controller = new PubSubPublisherController(service);
    }

    @Test
    void createTopicKeepsAndReturnsLabelsAndMessageRetention() {
        Topic created = createTopic(Topic.newBuilder().setName(TOPIC)
                .putLabels("env", "local").setMessageRetentionDuration(THREE_DAYS).build());

        assertEquals(Map.of("env", "local"), created.getLabelsMap());
        assertEquals(THREE_DAYS, created.getMessageRetentionDuration());
        assertEquals(Map.of("env", "local"), service.getTopic(TOPIC).getLabels());
        assertEquals("259200s", service.getTopic(TOPIC).getMessageRetentionDuration());
    }

    @Test
    void createTopicWithoutOptionalFieldsReturnsOnlyTheName() {
        Topic created = createTopic(Topic.newBuilder().setName(TOPIC).build());

        assertEquals(Topic.newBuilder().setName(TOPIC).build(), created);
    }

    @Test
    void getTopicReturnsLabelsAndMessageRetention() {
        service.createTopic(TOPIC, Map.of("env", "local"), "259200s");
        Recorder<Topic> recorder = new Recorder<>();

        controller.getTopic(GetTopicRequest.newBuilder().setTopic(TOPIC).build(), recorder);

        assertEquals(Map.of("env", "local"), recorder.only().getLabelsMap());
        assertEquals(THREE_DAYS, recorder.only().getMessageRetentionDuration());
    }

    @Test
    void listTopicsReturnsLabelsAndMessageRetention() {
        service.createTopic(TOPIC, Map.of("env", "local"), "259200s");
        Recorder<ListTopicsResponse> recorder = new Recorder<>();

        controller.listTopics(ListTopicsRequest.newBuilder().setProject("projects/p1").build(), recorder);

        Topic listed = recorder.only().getTopics(0);
        assertEquals(Map.of("env", "local"), listed.getLabelsMap());
        assertEquals(THREE_DAYS, listed.getMessageRetentionDuration());
    }

    @Test
    void updateTopicReturnsTheUpdatedFields() {
        service.createTopic(TOPIC);

        Topic updated = updateTopic(Topic.newBuilder().setName(TOPIC)
                .putLabels("env", "local").setMessageRetentionDuration(THREE_DAYS).build(),
                "labels", "message_retention_duration");

        assertEquals(Map.of("env", "local"), updated.getLabelsMap());
        assertEquals(THREE_DAYS, updated.getMessageRetentionDuration());
    }

    @Test
    void updateTopicClearsMessageRetentionNamedInTheMaskButNotSet() {
        service.createTopic(TOPIC, Map.of("env", "local"), "259200s");

        Topic updated = updateTopic(Topic.newBuilder().setName(TOPIC).build(), "message_retention_duration");

        assertFalse(updated.hasMessageRetentionDuration());
        assertEquals(Map.of("env", "local"), updated.getLabelsMap());
        assertNull(service.getTopic(TOPIC).getMessageRetentionDuration());
    }

    @Test
    void fractionalMessageRetentionSurvivesCreateAndUpdate() {
        Duration created = Duration.newBuilder().setSeconds(600).setNanos(500_000_000).build();
        Duration updated = Duration.newBuilder().setSeconds(900).setNanos(250_000_000).build();

        assertEquals(created, createTopic(Topic.newBuilder().setName(TOPIC)
                .setMessageRetentionDuration(created).build()).getMessageRetentionDuration());
        assertEquals(updated, updateTopic(Topic.newBuilder().setName(TOPIC)
                .setMessageRetentionDuration(updated).build(), "message_retention_duration")
                .getMessageRetentionDuration());

        Recorder<Topic> recorder = new Recorder<>();
        controller.getTopic(GetTopicRequest.newBuilder().setTopic(TOPIC).build(), recorder);
        assertEquals(updated, recorder.only().getMessageRetentionDuration());
        assertEquals("900.250s", service.getTopic(TOPIC).getMessageRetentionDuration());
    }

    @Test
    void malformedMessageRetentionIsRejectedAndChangesNothing() {
        Duration malformed = Duration.newBuilder().setSeconds(600).setNanos(1_000_000_000).build();

        Recorder<Topic> create = new Recorder<>();
        controller.createTopic(Topic.newBuilder().setName(TOPIC)
                .setMessageRetentionDuration(malformed).build(), create);
        assertEquals(Status.Code.INVALID_ARGUMENT, create.failure());
        assertEquals("You have passed an invalid argument to the service (argument=message_retention).",
                create.description());
        assertThrows(GcpException.class, () -> service.getTopic(TOPIC));

        service.createTopic(TOPIC, null, "259200s");
        Recorder<Topic> update = new Recorder<>();
        controller.updateTopic(UpdateTopicRequest.newBuilder()
                .setTopic(Topic.newBuilder().setName(TOPIC).setMessageRetentionDuration(malformed))
                .setUpdateMask(FieldMask.newBuilder().addPaths("message_retention_duration")).build(), update);
        assertEquals(Status.Code.INVALID_ARGUMENT, update.failure());
        assertEquals("You have passed an invalid argument to the service (argument=message_retention).",
                update.description());
        assertEquals("259200s", service.getTopic(TOPIC).getMessageRetentionDuration());

        Topic relabelled = updateTopic(Topic.newBuilder().setName(TOPIC).putLabels("env", "ci")
                .setMessageRetentionDuration(malformed).build(), "labels");
        assertEquals(Map.of("env", "ci"), relabelled.getLabelsMap());
        assertEquals(THREE_DAYS, relabelled.getMessageRetentionDuration());

        Recorder<Topic> missing = new Recorder<>();
        controller.updateTopic(UpdateTopicRequest.newBuilder()
                .setTopic(Topic.newBuilder().setName("projects/p1/topics/missing")
                        .setMessageRetentionDuration(malformed))
                .setUpdateMask(FieldMask.newBuilder().addPaths("message_retention_duration")).build(), missing);
        assertEquals(Status.Code.NOT_FOUND, missing.failure());
    }

    @Test
    void createTopicRefusesABadLabelBeforeTheMessageRetention() {
        Recorder<Topic> create = new Recorder<>();
        controller.createTopic(Topic.newBuilder().setName(TOPIC).putLabels("", "a")
                .setMessageRetentionDuration(Duration.newBuilder().setSeconds(1)).build(), create);
        assertEquals(Status.Code.INVALID_ARGUMENT, create.failure());
        assertEquals("You have passed an invalid argument to the service (argument=Invalid labels: Invalid field"
                + " \"labels\"; key is empty).", create.description());
    }

    @Test
    void createTopicRefusesAMessageRetentionOutsideTheRangeBeforeItLooksForTheTopic() {
        Recorder<Topic> create = new Recorder<>();
        controller.createTopic(Topic.newBuilder().setName(TOPIC)
                .setMessageRetentionDuration(Duration.newBuilder().setSeconds(1)).build(), create);
        assertEquals(Status.Code.INVALID_ARGUMENT, create.failure());
        assertEquals("The value for message retention duration is out of bounds. You passed 1s in the request,"
                + " but the value must be between 10m and 744h.", create.description());
        assertThrows(GcpException.class, () -> service.getTopic(TOPIC));

        Recorder<Topic> zero = new Recorder<>();
        controller.createTopic(Topic.newBuilder().setName(TOPIC)
                .setMessageRetentionDuration(Duration.getDefaultInstance()).build(), zero);
        assertEquals(Status.Code.INVALID_ARGUMENT, zero.failure());

        service.createTopic(TOPIC);
        Recorder<Topic> existing = new Recorder<>();
        controller.createTopic(Topic.newBuilder().setName(TOPIC)
                .setMessageRetentionDuration(Duration.newBuilder().setSeconds(744 * 3600 + 1)).build(), existing);
        assertEquals(Status.Code.INVALID_ARGUMENT, existing.failure());
    }

    @Test
    void updateTopicChecksTheMessageRetentionRangeOnlyWhenTheMaskNamesIt() {
        service.createTopic(TOPIC, Map.of("env", "local"), "259200s");
        Topic fiveMinutes = Topic.newBuilder().setName(TOPIC)
                .setMessageRetentionDuration(Duration.newBuilder().setSeconds(300)).build();

        Recorder<Topic> update = new Recorder<>();
        controller.updateTopic(UpdateTopicRequest.newBuilder().setTopic(fiveMinutes)
                .setUpdateMask(FieldMask.newBuilder().addPaths("labels").addPaths("message_retention_duration"))
                .build(), update);
        assertEquals(Status.Code.INVALID_ARGUMENT, update.failure());
        assertEquals("The value for message retention duration is out of bounds. You passed 5m in the request,"
                + " but the value must be between 10m and 744h.", update.description());
        assertEquals("259200s", service.getTopic(TOPIC).getMessageRetentionDuration());
        assertEquals(Map.of("env", "local"), service.getTopic(TOPIC).getLabels());

        Topic relabelled = updateTopic(fiveMinutes.toBuilder().putLabels("env", "ci").build(), "labels");
        assertEquals(THREE_DAYS, relabelled.getMessageRetentionDuration());
        assertEquals(Map.of("env", "ci"), relabelled.getLabelsMap());

        Recorder<Topic> missing = new Recorder<>();
        controller.updateTopic(UpdateTopicRequest.newBuilder()
                .setTopic(fiveMinutes.toBuilder().setName("projects/p1/topics/missing"))
                .setUpdateMask(FieldMask.newBuilder().addPaths("message_retention_duration")).build(), missing);
        assertEquals(Status.Code.NOT_FOUND, missing.failure());
    }

    private static final String KEY = "projects/p1/locations/us-central1/keyRings/ring/cryptoKeys/key";

    @Test
    void kmsKeyNameIsKeptOnCreateAndChangedOnlyByItsMask() {
        assertEquals(KEY, createTopic(Topic.newBuilder().setName(TOPIC).setKmsKeyName(KEY).build()).getKmsKeyName());
        Recorder<Topic> get = new Recorder<>();
        controller.getTopic(GetTopicRequest.newBuilder().setTopic(TOPIC).build(), get);
        assertEquals(KEY, get.only().getKmsKeyName());

        Topic other = Topic.newBuilder().setName(TOPIC).setKmsKeyName(KEY + "2").build();
        assertEquals(KEY, updateTopic(other.toBuilder().setKmsKeyName("key").build(), "labels").getKmsKeyName());
        assertEquals(KEY + "2", updateTopic(other, "kms_key_name").getKmsKeyName());
        assertEquals("", updateTopic(Topic.newBuilder().setName(TOPIC).build(), "kms_key_name").getKmsKeyName());
        assertNull(service.getTopic(TOPIC).getKmsKeyName());
    }

    @Test
    void malformedKmsKeyNameIsRefusedBeforeTheRetentionAndChangesNothing() {
        Topic.Builder malformed = Topic.newBuilder().setName(TOPIC).setKmsKeyName("key")
                .setMessageRetentionDuration(Duration.newBuilder().setSeconds(1));
        Recorder<Topic> create = new Recorder<>();
        controller.createTopic(malformed.build(), create);
        assertTrue(create.error.getMessage().contains("a Cloud KMS CryptoKey was invalid"), create.error.getMessage());

        createTopic(Topic.newBuilder().setName(TOPIC).setKmsKeyName(KEY).build());
        Recorder<Topic> update = new Recorder<>();
        controller.updateTopic(UpdateTopicRequest.newBuilder().setTopic(malformed)
                .setUpdateMask(FieldMask.newBuilder().addPaths("kms_key_name")).build(), update);
        assertEquals(Status.Code.INVALID_ARGUMENT, update.failure());
        assertEquals(KEY, service.getTopic(TOPIC).getKmsKeyName());
    }

    @Test
    void messageStoragePolicyIsKeptOnCreateAndReturnedByGetAndList() {
        Topic created = createTopic(Topic.newBuilder().setName(TOPIC).setMessageStoragePolicy(REGIONAL).build());

        assertEquals(REGIONAL, created.getMessageStoragePolicy());
        Recorder<Topic> get = new Recorder<>();
        controller.getTopic(GetTopicRequest.newBuilder().setTopic(TOPIC).build(), get);
        assertEquals(REGIONAL, get.only().getMessageStoragePolicy());
        Recorder<ListTopicsResponse> list = new Recorder<>();
        controller.listTopics(ListTopicsRequest.newBuilder().setProject("projects/p1").build(), list);
        assertEquals(REGIONAL, list.only().getTopics(0).getMessageStoragePolicy());
    }

    @Test
    void messageStoragePolicyChildMaskReplacesTheWholePolicy() {
        createTopic(Topic.newBuilder().setName(TOPIC).setMessageStoragePolicy(REGIONAL).build());
        MessageStoragePolicy requested = MessageStoragePolicy.newBuilder()
                .addAllowedPersistenceRegions("europe-west1").build();

        assertEquals(requested, updateTopic(Topic.newBuilder().setName(TOPIC)
                .setMessageStoragePolicy(requested).build(), "message_storage_policy.allowed_persistence_regions")
                .getMessageStoragePolicy());
        assertEquals(REGIONAL, updateTopic(Topic.newBuilder().setName(TOPIC)
                .setMessageStoragePolicy(REGIONAL).build(), "message_storage_policy.enforce_in_transit")
                .getMessageStoragePolicy());
    }

    @Test
    void messageStoragePolicyWithoutRegionsIsRejectedAndChangesNothing() {
        MessageStoragePolicy noRegions = MessageStoragePolicy.newBuilder().setEnforceInTransit(true).build();

        Recorder<Topic> create = new Recorder<>();
        controller.createTopic(Topic.newBuilder().setName(TOPIC).setMessageStoragePolicy(noRegions).build(), create);
        assertEquals(Status.Code.INVALID_ARGUMENT, create.failure());
        assertThrows(GcpException.class, () -> service.getTopic(TOPIC));

        createTopic(Topic.newBuilder().setName(TOPIC).putLabels("env", "local")
                .setMessageStoragePolicy(REGIONAL).build());
        for (MessageStoragePolicy policy : List.of(noRegions, MessageStoragePolicy.getDefaultInstance())) {
            Recorder<Topic> update = new Recorder<>();
            controller.updateTopic(UpdateTopicRequest.newBuilder()
                    .setTopic(Topic.newBuilder().setName(TOPIC).putLabels("env", "ci")
                            .setMessageStoragePolicy(policy))
                    .setUpdateMask(FieldMask.newBuilder().addPaths("labels").addPaths("message_storage_policy"))
                    .build(), update);
            assertEquals(Status.Code.INVALID_ARGUMENT, update.failure());
        }
        assertEquals(Map.of("env", "local"), service.getTopic(TOPIC).getLabels());
        assertEquals(REGIONAL,
                TopicMessageStoragePolicy.toProto(service.getTopic(TOPIC).getMessageStoragePolicy()));
    }

    @Test
    void messageStoragePolicyRegionsAreKeptSortedAndWithoutDuplicates() {
        Topic created = createTopic(Topic.newBuilder().setName(TOPIC).setMessageStoragePolicy(
                MessageStoragePolicy.newBuilder()
                        .addAllowedPersistenceRegions("us-east1").addAllowedPersistenceRegions("us-central1")).build());
        assertEquals(List.of("us-central1", "us-east1"),
                created.getMessageStoragePolicy().getAllowedPersistenceRegionsList());

        Topic updated = updateTopic(Topic.newBuilder().setName(TOPIC).setMessageStoragePolicy(
                MessageStoragePolicy.newBuilder()
                        .addAllowedPersistenceRegions("us-west1").addAllowedPersistenceRegions("us-east1")
                        .addAllowedPersistenceRegions("us-central1").addAllowedPersistenceRegions("us-east1")).build(),
                "message_storage_policy");
        assertEquals(List.of("us-central1", "us-east1", "us-west1"),
                updated.getMessageStoragePolicy().getAllowedPersistenceRegionsList());
    }

    @Test
    void messageStoragePolicyIsCheckedAfterTheRetentionAndAfterTheTopicIsLookedUp() {
        MessageStoragePolicy noRegions = MessageStoragePolicy.getDefaultInstance();
        Duration oneSecond = Duration.newBuilder().setSeconds(1).build();

        Recorder<Topic> missing = new Recorder<>();
        controller.updateTopic(UpdateTopicRequest.newBuilder()
                .setTopic(Topic.newBuilder().setName(TOPIC).setMessageStoragePolicy(noRegions))
                .setUpdateMask(FieldMask.newBuilder().addPaths("message_storage_policy")).build(), missing);
        assertEquals(Status.Code.NOT_FOUND, missing.failure());

        createTopic(Topic.newBuilder().setName(TOPIC).setMessageStoragePolicy(REGIONAL).build());
        Recorder<Topic> exists = new Recorder<>();
        controller.createTopic(Topic.newBuilder().setName(TOPIC).setMessageStoragePolicy(noRegions).build(), exists);
        assertEquals(Status.Code.ALREADY_EXISTS, exists.failure());

        Recorder<Topic> retentionFirst = new Recorder<>();
        controller.updateTopic(UpdateTopicRequest.newBuilder()
                .setTopic(Topic.newBuilder().setName(TOPIC).setMessageRetentionDuration(oneSecond)
                        .setMessageStoragePolicy(noRegions))
                .setUpdateMask(FieldMask.newBuilder()
                        .addPaths("message_storage_policy").addPaths("message_retention_duration")).build(),
                retentionFirst);
        assertEquals("The value for message retention duration is out of bounds. You passed 1s in the request,"
                + " but the value must be between 10m and 744h.", retentionFirst.description());
    }

    @Test
    void maskPathUnderTheStoragePolicyThatNamesNoFieldIsRefused() {
        MessageStoragePolicy other = MessageStoragePolicy.newBuilder().addAllowedPersistenceRegions("us-west1").build();
        Recorder<Topic> missing = new Recorder<>();
        controller.updateTopic(UpdateTopicRequest.newBuilder()
                .setTopic(Topic.newBuilder().setName(TOPIC).setMessageStoragePolicy(other))
                .setUpdateMask(FieldMask.newBuilder().addPaths("message_storage_policy.bogus")).build(), missing);
        assertEquals(Status.Code.NOT_FOUND, missing.failure());

        createTopic(Topic.newBuilder().setName(TOPIC).setMessageStoragePolicy(REGIONAL).build());
        for (String path : List.of("message_storage_policy.bogus",
                "message_storage_policy.allowed_persistence_regions.0")) {
            Recorder<Topic> update = new Recorder<>();
            controller.updateTopic(UpdateTopicRequest.newBuilder()
                    .setTopic(Topic.newBuilder().setName(TOPIC)
                            .setMessageStoragePolicy(MessageStoragePolicy.getDefaultInstance()))
                    .setUpdateMask(FieldMask.newBuilder().addPaths("message_storage_policy").addPaths(path))
                    .build(), update);
            assertEquals(Status.Code.INVALID_ARGUMENT, update.failure());
            assertEquals("Invalid update_mask provided in the UpdateTopicRequest: '" + path
                    + "' is not a known Topic field. Note that field paths must be of the form 'push_config'"
                    + " rather than 'pushConfig'.", update.description());
        }

        Recorder<Topic> retentionFirst = new Recorder<>();
        controller.updateTopic(UpdateTopicRequest.newBuilder()
                .setTopic(Topic.newBuilder().setName(TOPIC).setMessageStoragePolicy(other)
                        .setMessageRetentionDuration(Duration.newBuilder().setSeconds(1)))
                .setUpdateMask(FieldMask.newBuilder()
                        .addPaths("message_storage_policy.bogus").addPaths("message_retention_duration")).build(),
                retentionFirst);
        assertEquals("The value for message retention duration is out of bounds. You passed 1s in the request,"
                + " but the value must be between 10m and 744h.", retentionFirst.description());
        assertEquals(REGIONAL,
                TopicMessageStoragePolicy.toProto(service.getTopic(TOPIC).getMessageStoragePolicy()));
    }

    @Test
    void messageStoragePolicyMaskReplacesThePolicyAndClearsItWhenNotSet() {
        createTopic(Topic.newBuilder().setName(TOPIC).putLabels("env", "local")
                .setMessageStoragePolicy(REGIONAL).build());
        MessageStoragePolicy replacement = MessageStoragePolicy.newBuilder()
                .addAllowedPersistenceRegions("us-west1").build();

        assertEquals(replacement, updateTopic(Topic.newBuilder().setName(TOPIC)
                .setMessageStoragePolicy(replacement).build(), "message_storage_policy").getMessageStoragePolicy());
        assertEquals(replacement, updateTopic(Topic.newBuilder().setName(TOPIC).build(), "labels")
                .getMessageStoragePolicy());

        Topic cleared = updateTopic(Topic.newBuilder().setName(TOPIC).build(), "message_storage_policy");
        assertFalse(cleared.hasMessageStoragePolicy());
        assertNull(service.getTopic(TOPIC).getMessageStoragePolicy());
    }

    @Test
    void messageStoragePolicyIsSharedWithTheRestStoredForm() {
        service.createTopic(TOPIC, null, null, Map.of(
                "allowedPersistenceRegions", List.of("us-central1", "us-east1"), "enforceInTransit", true));
        Recorder<Topic> recorder = new Recorder<>();

        controller.getTopic(GetTopicRequest.newBuilder().setTopic(TOPIC).build(), recorder);

        assertEquals(REGIONAL, recorder.only().getMessageStoragePolicy());
    }

    private Topic createTopic(Topic request) {
        Recorder<Topic> recorder = new Recorder<>();
        controller.createTopic(request, recorder);
        return recorder.only();
    }

    private Topic updateTopic(Topic topic, String... maskPaths) {
        Recorder<Topic> recorder = new Recorder<>();
        controller.updateTopic(UpdateTopicRequest.newBuilder().setTopic(topic)
                .setUpdateMask(FieldMask.newBuilder().addAllPaths(List.of(maskPaths))).build(), recorder);
        return recorder.only();
    }

    @Test
    void publishRefusesARequestWithAnEmptyMessageAndStoresNoneOfItsMessages() {
        String subscription = "projects/p1/subscriptions/sub1";
        service.createTopic(TOPIC);
        service.createSubscription(subscription, TOPIC, 10);
        PubsubMessage valid = PubsubMessage.newBuilder().setData(ByteString.copyFromUtf8("x")).build();

        Recorder<PublishResponse> refused = new Recorder<>();
        controller.publish(PublishRequest.newBuilder().setTopic(TOPIC)
                .addMessages(valid).addMessages(PubsubMessage.getDefaultInstance()).build(), refused);

        assertEquals(Status.Code.INVALID_ARGUMENT, refused.failure());
        assertEquals("One or more messages in the publish request is empty. Each message must contain either"
                + " non-empty data, or at least one attribute.", refused.description());
        assertEquals(List.of(), service.pull(subscription, 10));

        Recorder<PublishResponse> published = new Recorder<>();
        controller.publish(PublishRequest.newBuilder().setTopic(TOPIC).addMessages(valid).build(), published);
        assertEquals(1, published.only().getMessageIdsCount());
        assertEquals(1, service.pull(subscription, 10).size());
    }

    @Test
    void publishReportsAMissingTopicBeforeARequestWithoutMessages() {
        Recorder<PublishResponse> missing = new Recorder<>();
        controller.publish(PublishRequest.newBuilder().setTopic(TOPIC).build(), missing);
        assertEquals(Status.Code.NOT_FOUND, missing.failure());

        service.createTopic(TOPIC);
        Recorder<PublishResponse> refused = new Recorder<>();
        controller.publish(PublishRequest.newBuilder().setTopic(TOPIC).build(), refused);
        assertEquals(Status.Code.INVALID_ARGUMENT, refused.failure());
        assertEquals("The value for message_count is too small. You passed 0 in the request, but the minimum"
                + " value is 1.", refused.description());
    }

    private static final class Recorder<T> implements StreamObserver<T> {
        private final List<T> values = new ArrayList<>();
        private Throwable error;

        @Override
        public void onNext(T value) {
            values.add(value);
        }

        @Override
        public void onError(Throwable t) {
            error = t;
        }

        @Override
        public void onCompleted() {
        }

        T only() {
            assertNull(error);
            assertEquals(1, values.size());
            return values.getFirst();
        }

        Status.Code failure() {
            assertNotNull(error);
            return Status.fromThrowable(error).getCode();
        }

        String description() {
            assertNotNull(error);
            return Status.fromThrowable(error).getDescription();
        }
    }
}
