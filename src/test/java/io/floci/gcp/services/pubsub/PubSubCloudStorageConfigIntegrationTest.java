package io.floci.gcp.services.pubsub;

import com.google.protobuf.FieldMask;
import com.google.protobuf.util.Durations;
import com.google.pubsub.v1.BigQueryConfig;
import com.google.pubsub.v1.CloudStorageConfig;
import com.google.pubsub.v1.GetSubscriptionRequest;
import com.google.pubsub.v1.ModifyPushConfigRequest;
import com.google.pubsub.v1.PublisherGrpc;
import com.google.pubsub.v1.PushConfig;
import com.google.pubsub.v1.SubscriberGrpc;
import com.google.pubsub.v1.Subscription;
import com.google.pubsub.v1.Topic;
import com.google.pubsub.v1.UpdateSubscriptionRequest;
import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

// The statuses and texts are those of real Pub/Sub.
@QuarkusTest
class PubSubCloudStorageConfigIntegrationTest {

    private static final String PROJECT = "pubsub-storage-config";
    private static final String NO_SECOND_DESTINATION = "Cannot create a subscription with multiple configurations."
            + " Only at most one of %s, CloudStorageConfig can be specified.";
    private static final String NO_EXACTLY_ONCE =
            "A subscription cannot have cloud storage config set with exactly once delivery configured.";
    private static final String NO_BUCKET =
            "You have passed an invalid argument to the service (argument=CloudStorageConfig::bucket).";
    private static final PushConfig PUSH = PushConfig.newBuilder().setPushEndpoint("http://127.0.0.1:1/hook").build();

    @TestHTTPResource
    URI endpoint;

    private final String id = "s" + UUID.randomUUID().toString().substring(0, 8);
    private final String topic = "projects/" + PROJECT + "/topics/" + id;
    private final String name = "projects/" + PROJECT + "/subscriptions/" + id;
    private final String bucket = "bucket-" + id;
    private final String missing = "missing-" + id;
    private ManagedChannel channel;
    private SubscriberGrpc.SubscriberBlockingStub subscriber;

    @BeforeEach
    void createTopicAndBucket() {
        channel = ManagedChannelBuilder.forAddress(endpoint.getHost(), endpoint.getPort()).usePlaintext().build();
        PublisherGrpc.newBlockingStub(channel).withDeadlineAfter(30, TimeUnit.SECONDS)
                .createTopic(Topic.newBuilder().setName(topic).build());
        subscriber = SubscriberGrpc.newBlockingStub(channel);
        given().contentType("application/json").body("{\"name\": \"" + bucket + "\"}")
                .when().post("/storage/v1/b?project=" + PROJECT).then().statusCode(200);
    }

    @AfterEach
    void closeChannel() {
        channel.shutdownNow();
    }

    @Test
    void createdConfigHasItsDefaultsAndSetsTheAckDeadline() {
        Subscription created = stub().createSubscription(subscription(config().setMaxBytes(5000)));

        assertEquals(config().setMaxBytes(5000).setMaxDuration(Durations.fromSeconds(300))
                .setTextConfig(CloudStorageConfig.TextConfig.getDefaultInstance())
                .setState(CloudStorageConfig.State.ACTIVE).build(), created.getCloudStorageConfig());
        assertEquals(300, created.getAckDeadlineSeconds());
        assertEquals(Subscription.State.ACTIVE, created.getState());
        assertEquals(created, stored());
        given().when().get("/v1/" + name).then().statusCode(200)
                .body("ackDeadlineSeconds", equalTo(300))
                .body("state", equalTo("ACTIVE"))
                .body("cloudStorageConfig.bucket", equalTo(bucket))
                .body("cloudStorageConfig.textConfig", equalTo(Map.of()))
                .body("cloudStorageConfig.maxDuration", equalTo("300s"))
                .body("cloudStorageConfig.maxBytes", equalTo("5000"))
                .body("cloudStorageConfig.maxMessages", nullValue())
                .body("cloudStorageConfig.state", equalTo("ACTIVE"));
    }

    @Test
    void restCreateKeepsTheConfigAndDropsASentState() {
        rest("PUT", "{'topic':'" + topic + "','ackDeadlineSeconds':20,'cloudStorageConfig':{'bucket':'" + bucket
                + "','avro_config':{'write_metadata':true},'max_duration':'60s','state':'NOT_FOUND'}}")
                .statusCode(200)
                .body("ackDeadlineSeconds", equalTo(60))
                .body("cloudStorageConfig.avroConfig.writeMetadata", equalTo(true))
                .body("cloudStorageConfig.textConfig", nullValue())
                .body("cloudStorageConfig.state", equalTo("ACTIVE"));

        CloudStorageConfig stored = stored().getCloudStorageConfig();
        assertEquals(CloudStorageConfig.AvroConfig.newBuilder().setWriteMetadata(true).build(),
                stored.getAvroConfig());
        assertEquals(CloudStorageConfig.State.ACTIVE, stored.getState());
    }

    @Test
    void createNeedsABucketThatExistsAndChecksItBeforeTheRanges() {
        Status.Code denied = Status.Code.PERMISSION_DENIED;
        String noAccess = "Caller does not have permission storage.objects.create on Cloud Storage bucket " + missing
                + ", or the bucket does not exist.";

        assertRefused(Status.Code.INVALID_ARGUMENT, NO_BUCKET, create(config().setBucket("")));
        assertRefused(denied, noAccess, create(config().setBucket(missing).setMaxBytes(1)));
        assertRefused(denied, noAccess, () -> stub().createSubscription(
                subscription(config().setBucket(missing)).toBuilder().setAckDeadlineSeconds(700).build()));
        assertRefused(Status.Code.INVALID_ARGUMENT, "The value for Cloud Storage file batching duration is out of"
                + " bounds. You passed 30s in the request, but the value must be between 1m and 10m.",
                () -> stub().createSubscription(subscription(config().setMaxDuration(Durations.fromSeconds(30)))
                        .toBuilder().setAckDeadlineSeconds(700).build()));
        rest("PUT", "{'topic':'" + topic + "','cloudStorageConfig':{'bucket':'" + missing + "'}}")
                .statusCode(403).body("error.message", equalTo(noAccess));
        assertRefused(Status.Code.NOT_FOUND, "Resource not found (resource=" + id + ").", this::stored);
    }

    @Test
    void createChecksTheTopicAndTheDeadLetterNameBeforeTheBucket() {
        assertRefused(Status.Code.NOT_FOUND, "Resource not found (resource=none-" + id + ").",
                () -> stub().createSubscription(subscription(config().setBucket(missing)).toBuilder()
                        .setTopic("projects/" + PROJECT + "/topics/none-" + id).build()));
        rest("PUT", "{'topic':'" + topic + "','deadLetterPolicy':{'deadLetterTopic':'bad'},"
                + "'cloudStorageConfig':{'bucket':'" + missing + "'}}")
                .statusCode(400).body("error.message", equalTo("Invalid resource name given (dead_letter_topic=bad)."
                        + " Refer to https://cloud.google.com/pubsub/docs/pubsub-basics#resource_names for more"
                        + " information."));
    }

    @Test
    void createTakesNoOtherDestinationAndNoExactlyOnceDelivery() {
        Subscription valid = subscription(config());
        BigQueryConfig bigQuery = BigQueryConfig.newBuilder().setTable("p.d.t").build();

        assertInvalid(NO_SECOND_DESTINATION.formatted("PushConfig"), valid.toBuilder().setPushConfig(PUSH));
        assertInvalid(NO_SECOND_DESTINATION.formatted("PushConfig"),
                valid.toBuilder().setPushConfig(PushConfig.getDefaultInstance()));
        assertInvalid(NO_SECOND_DESTINATION.formatted("BigQueryConfig"), valid.toBuilder().setBigqueryConfig(bigQuery));
        assertInvalid(NO_SECOND_DESTINATION.formatted("PushConfig, BigQueryConfig"),
                valid.toBuilder().setPushConfig(PUSH).setBigqueryConfig(bigQuery));
        assertInvalid(NO_EXACTLY_ONCE, valid.toBuilder().setEnableExactlyOnceDelivery(true));
        assertInvalid("A subscription cannot have push config set with exactly once delivery configured.",
                valid.toBuilder().setEnableExactlyOnceDelivery(true).setPushConfig(PUSH));
        assertInvalid(NO_BUCKET, subscription(config().setBucket("")).toBuilder().setEnableExactlyOnceDelivery(true));
        for (String other : List.of("'pushConfig':{}", "'pushConfig':{'attributes':{}}")) {
            rest("PUT", "{'topic':'" + topic + "'," + other + ",'cloudStorageConfig':{'bucket':'" + bucket + "'}}")
                    .statusCode(400).body("error.message", equalTo(NO_SECOND_DESTINATION.formatted("PushConfig")));
        }
        rest("PUT", "{'topic':'" + topic + "','bigqueryConfig':{},'cloudStorageConfig':{'bucket':'" + bucket + "'}}")
                .statusCode(400).body("error.message", equalTo(NO_SECOND_DESTINATION.formatted("BigQueryConfig")));
    }

    @Test
    void updateOfOneFieldKeepsTheOthersOverBothTransports() {
        stub().createSubscription(subscription(config().setMaxBytes(5000)));

        Subscription updated = update(Subscription.newBuilder().setCloudStorageConfig(CloudStorageConfig.newBuilder()
                .setMaxDuration(Durations.fromSeconds(61))), "cloud_storage_config.max_duration");
        assertEquals(61, updated.getAckDeadlineSeconds());
        assertEquals(5000, updated.getCloudStorageConfig().getMaxBytes());

        rest("PATCH", "{'subscription':{'cloudStorageConfig':{'avroConfig':{'writeMetadata':true}}},"
                + "'updateMask':'cloudStorageConfig.avroConfig.writeMetadata'}")
                .statusCode(200)
                .body("ackDeadlineSeconds", equalTo(61))
                .body("cloudStorageConfig.maxBytes", equalTo("5000"))
                .body("cloudStorageConfig.avroConfig.writeMetadata", equalTo(true));
    }

    @Test
    void ackDeadlineOfAnUpdateIsCheckedAndThenIgnored() {
        stub().createSubscription(subscription(config()));

        assertEquals(300, update(Subscription.newBuilder().setAckDeadlineSeconds(20), "ack_deadline_seconds")
                .getAckDeadlineSeconds());
        rest("PATCH", "{'subscription':{'ackDeadlineSeconds':20},'updateMask':'ackDeadlineSeconds'}")
                .statusCode(200).body("ackDeadlineSeconds", equalTo(300));
        rest("PATCH", "{'subscription':{'ackDeadlineSeconds':700},'updateMask':'ackDeadlineSeconds'}")
                .statusCode(400);
    }

    @Test
    void maskOfTheConfigWithoutAConfigMakesAPullSubscription() {
        stub().createSubscription(subscription(config()));

        Subscription pull = update(Subscription.newBuilder(), "cloud_storage_config");
        assertFalse(pull.hasCloudStorageConfig());
        assertEquals(300, pull.getAckDeadlineSeconds());

        rest("PATCH", "{'subscription':{'cloudStorageConfig':{'bucket':'" + bucket + "','maxDuration':'60s'}},"
                + "'updateMask':'cloudStorageConfig'}")
                .statusCode(200).body("cloudStorageConfig.bucket", equalTo(bucket));
        rest("PATCH", "{'subscription':{},'updateMask':'cloudStorageConfig'}")
                .statusCode(200)
                .body("cloudStorageConfig", nullValue())
                .body("ackDeadlineSeconds", equalTo(60));
    }

    @Test
    void refusedUpdateLeavesTheConfig() {
        Subscription created = stub().createSubscription(subscription(config()));
        Subscription.Builder push = Subscription.newBuilder().setPushConfig(PUSH);
        Subscription.Builder exactlyOnce = Subscription.newBuilder().setEnableExactlyOnceDelivery(true);

        for (String transport : List.of("gRPC", "REST")) {
            boolean rest = transport.equals("REST");
            assertUpdateInvalid(rest, NO_SECOND_DESTINATION.formatted("PushConfig"), push, "push_config",
                    "{'pushConfig':{'pushEndpoint':'http://127.0.0.1:1/hook'}}");
            assertUpdateInvalid(rest, NO_EXACTLY_ONCE, exactlyOnce, "enable_exactly_once_delivery",
                    "{'enableExactlyOnceDelivery':true}");
            assertUpdateInvalid(rest, NO_BUCKET, Subscription.newBuilder()
                    .setCloudStorageConfig(CloudStorageConfig.getDefaultInstance()), "cloud_storage_config",
                    "{'cloudStorageConfig':{}}");
            assertUpdateInvalid(rest, NO_SECOND_DESTINATION.formatted("BigQueryConfig"), Subscription.newBuilder()
                    .setBigqueryConfig(BigQueryConfig.newBuilder().setTable("p.d.t")), "bigquery_config",
                    "{'bigqueryConfig':{'table':'p.d.t'}}");
            assertUpdateInvalid(rest, "Invalid update_mask provided in the UpdateSubscriptionRequest: the"
                    + " 'cloud_storage_config.state' field in the Subscription is not mutable.",
                    Subscription.newBuilder(), "cloud_storage_config.state", "{}");
        }
        assertRefused(Status.Code.INVALID_ARGUMENT, NO_SECOND_DESTINATION.formatted("PushConfig"),
                () -> stub().modifyPushConfig(ModifyPushConfigRequest.newBuilder()
                        .setSubscription(name).setPushConfig(PUSH).build()));
        stub().modifyPushConfig(ModifyPushConfigRequest.newBuilder().setSubscription(name).build());

        assertEquals(created.getCloudStorageConfig(), stored().getCloudStorageConfig());
        assertEquals("", stored().getPushConfig().getPushEndpoint());
    }

    @Test
    void oneUpdateSwitchesBetweenAPushEndpointAndABucket() {
        stub().createSubscription(subscription(config()));

        Subscription push = update(Subscription.newBuilder().setPushConfig(PUSH), "push_config", "cloud_storage_config");
        assertFalse(push.hasCloudStorageConfig());
        assertEquals(PUSH.getPushEndpoint(), push.getPushConfig().getPushEndpoint());
        assertRefused(Status.Code.INVALID_ARGUMENT, NO_SECOND_DESTINATION.formatted("PushConfig"),
                () -> update(Subscription.newBuilder().setCloudStorageConfig(config()), "cloud_storage_config"));
        rest("PATCH", "{'subscription':{'cloudStorageConfig':{'bucket':'" + bucket + "'}},"
                + "'updateMask':'cloudStorageConfig'}")
                .statusCode(400).body("error.message", equalTo(NO_SECOND_DESTINATION.formatted("PushConfig")));

        Subscription export = update(Subscription.newBuilder().setCloudStorageConfig(config()),
                "push_config", "cloud_storage_config");
        assertEquals(bucket, export.getCloudStorageConfig().getBucket());
        assertEquals("", export.getPushConfig().getPushEndpoint());
    }

    private CloudStorageConfig.Builder config() {
        return CloudStorageConfig.newBuilder().setBucket(bucket);
    }

    private Subscription subscription(CloudStorageConfig.Builder config) {
        return Subscription.newBuilder().setName(name).setTopic(topic).setCloudStorageConfig(config).build();
    }

    private SubscriberGrpc.SubscriberBlockingStub stub() {
        return subscriber.withDeadlineAfter(30, TimeUnit.SECONDS);
    }

    private Subscription stored() {
        return stub().getSubscription(GetSubscriptionRequest.newBuilder().setSubscription(name).build());
    }

    private Subscription update(Subscription.Builder change, String... paths) {
        return stub().updateSubscription(UpdateSubscriptionRequest.newBuilder()
                .setSubscription(change.clone().setName(name))
                .setUpdateMask(FieldMask.newBuilder().addAllPaths(List.of(paths))).build());
    }

    private Executable create(CloudStorageConfig.Builder config) {
        return () -> stub().createSubscription(subscription(config));
    }

    private void assertInvalid(String message, Subscription.Builder subscription) {
        assertRefused(Status.Code.INVALID_ARGUMENT, message, () -> stub().createSubscription(subscription.build()));
    }

    private void assertUpdateInvalid(boolean rest, String message, Subscription.Builder change, String mask,
            String json) {
        if (rest) {
            rest("PATCH", "{'subscription':" + json + ",'updateMask':'" + mask + "'}")
                    .statusCode(400).body("error.message", equalTo(message));
        } else {
            assertRefused(Status.Code.INVALID_ARGUMENT, message, () -> update(change, mask));
        }
    }

    private static void assertRefused(Status.Code code, String message, Executable call) {
        StatusRuntimeException refused = assertThrows(StatusRuntimeException.class, call);
        assertEquals(message, refused.getStatus().getDescription());
        assertEquals(code, refused.getStatus().getCode());
    }

    private ValidatableResponse rest(String method, String body) {
        return given().contentType("application/json").body(body.replace('\'', '"'))
                .when().request(method, "/v1/" + name).then();
    }
}
