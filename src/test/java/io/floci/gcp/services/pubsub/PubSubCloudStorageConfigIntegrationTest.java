package io.floci.gcp.services.pubsub;

import com.google.protobuf.FieldMask;
import com.google.protobuf.util.Durations;
import com.google.pubsub.v1.BigQueryConfig;
import com.google.pubsub.v1.CloudStorageConfig;
import com.google.pubsub.v1.CloudStorageConfig.AvroConfig;
import com.google.pubsub.v1.GetSubscriptionRequest;
import com.google.pubsub.v1.ModifyPushConfigRequest;
import com.google.pubsub.v1.PublisherGrpc;
import com.google.pubsub.v1.PushConfig;
import com.google.pubsub.v1.SubscriberGrpc;
import com.google.pubsub.v1.Subscription;
import com.google.pubsub.v1.Topic;
import com.google.pubsub.v1.UpdateSubscriptionRequest;
import io.floci.gcp.core.common.ProjectNumbers;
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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.net.URI;
import java.util.HashMap;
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
import static org.junit.jupiter.api.Assertions.assertTrue;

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
    private static final String JSON_SCHEMA = "Cloud Storage subscriptions with Avro output format and use_topic_schema"
            + " enabled cannot have JSON topic message encoding. The message encoding must be BINARY.";
    private static final AvroConfig TOPIC_SCHEMA = AvroConfig.newBuilder().setUseTopicSchema(true).build();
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
        assertEquals(AvroConfig.newBuilder().setWriteMetadata(true).build(),
                stored.getAvroConfig());
        assertEquals(CloudStorageConfig.State.ACTIVE, stored.getState());
    }

    // Real Pub/Sub shows one, although a request cannot set both.
    @Test
    void responseHasAPushConfigLikeThatOfAPullSubscription() {
        rest("PUT", "{'topic':'" + topic + "','cloudStorageConfig':{'bucket':'" + bucket + "'}}")
                .statusCode(200).body("pushConfig", equalTo(Map.of()));
        given().when().get("/v1/" + name).then().statusCode(200).body("pushConfig", equalTo(Map.of()));
        rest("PATCH", "{'updateMask':'labels','subscription':{'labels':{'a':'b'}}}").statusCode(200)
                .body("pushConfig", equalTo(Map.of("attributes", Map.of("x-goog-version", "v1"))));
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

        Subscription push = update(Subscription.newBuilder().setPushConfig(PUSH),
                "push_config", "cloud_storage_config");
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

    @Test
    void everyUpdateChecksTheBucketAgain() {
        stub().createSubscription(subscription(config()));
        given().when().delete("/storage/v1/b/" + bucket).then().statusCode(204);
        String gone = "Cloud Pub/Sub did not have the necessary permissions configured to access the provided bucket "
                + bucket + " (or the bucket may not exist). Please verify that the service account service-"
                + ProjectNumbers.of(PROJECT) + "@gcp-sa-pubsub.iam.gserviceaccount.com was granted the Storage Legacy"
                + " Bucket Reader and Storage Object Creator roles for the provided bucket. These roles must be granted"
                + " at the bucket level, not the project level. If you must grant roles at the project level, you may"
                + " instead grant the Storage Admin role for the project containing the provided bucket.";
        Status.Code precondition = Status.Code.FAILED_PRECONDITION;

        assertRefused(precondition, gone, () -> update(Subscription.newBuilder().putLabels("a", "1"), "labels"));
        assertRefused(precondition, gone,
                () -> update(Subscription.newBuilder().setCloudStorageConfig(config()), "cloud_storage_config"));
        assertRefused(precondition, gone, () -> stub().modifyPushConfig(
                ModifyPushConfigRequest.newBuilder().setSubscription(name).build()));
        for (String body : List.of("{'subscription':{'labels':{'a':'1'}},'updateMask':'labels'}",
                "{'subscription':{'cloudStorageConfig':{'maxDuration':'61s'}},"
                        + "'updateMask':'cloudStorageConfig.maxDuration'}")) {
            rest("PATCH", body).statusCode(400).body("error.status", equalTo("FAILED_PRECONDITION"))
                    .body("error.message", equalTo(gone));
        }

        assertUpdateInvalid("Invalid ack deadline given (ack_deadline=5). The ack deadline must be between 10 and 600"
                + " seconds.", Subscription.newBuilder().setAckDeadlineSeconds(5), "ack_deadline_seconds");
        assertUpdateInvalid("The value for Cloud Storage file batching bytes is out of bounds. You passed 1 in the"
                + " request, but the value must be between 1000 and 10737418240.",
                Subscription.newBuilder().setCloudStorageConfig(config().setMaxBytes(1)),
                "cloud_storage_config.max_bytes");
        assertRefused(Status.Code.PERMISSION_DENIED, "Caller does not have permission storage.objects.create on Cloud"
                + " Storage bucket " + missing + ", or the bucket does not exist.",
                () -> update(Subscription.newBuilder().setCloudStorageConfig(config().setBucket(missing)),
                        "cloud_storage_config.bucket"));
        assertEquals(0, stored().getLabelsCount());

        Subscription pull = update(Subscription.newBuilder().putLabels("a", "2"), "labels", "cloud_storage_config");
        assertFalse(pull.hasCloudStorageConfig());
        assertEquals(Map.of("a", "2"), pull.getLabelsMap());
    }

    @Test
    void topicSchemaNeedsTheBinaryEncoding() {
        bindSchema("{'type':'record','name':'State','fields':[{'name':'name','type':'string'}]}", "JSON");

        assertRefused(Status.Code.INVALID_ARGUMENT, JSON_SCHEMA, create(config().setAvroConfig(TOPIC_SCHEMA)));
        assertInvalid(JSON_SCHEMA, subscription(config().setAvroConfig(TOPIC_SCHEMA)).toBuilder()
                .setAckDeadlineSeconds(5));
        assertInvalid("The value for Cloud Storage file batching messages is too small. You passed 1 in the request,"
                + " but the minimum value is 1000.",
                subscription(config().setAvroConfig(TOPIC_SCHEMA).setMaxMessages(1)).toBuilder());
        rest("PUT", "{'topic':'" + topic + "','cloudStorageConfig':{'bucket':'" + bucket
                + "','avroConfig':{'useTopicSchema':true}}}")
                .statusCode(400).body("error.message", equalTo(JSON_SCHEMA));

        stub().createSubscription(subscription(config().setAvroConfig(AvroConfig.getDefaultInstance())));
        Subscription.Builder topicSchema =
                Subscription.newBuilder().setCloudStorageConfig(config().setAvroConfig(TOPIC_SCHEMA));
        assertUpdateInvalid(JSON_SCHEMA, topicSchema, "cloud_storage_config.avro_config.use_topic_schema");

        encode("BINARY");
        assertEquals(TOPIC_SCHEMA, update(topicSchema, "cloud_storage_config.avro_config.use_topic_schema")
                .getCloudStorageConfig().getAvroConfig());
        encode("JSON");
        assertUpdateInvalid(JSON_SCHEMA, Subscription.newBuilder().putLabels("a", "1"), "labels");
        assertRefused(Status.Code.INVALID_ARGUMENT, JSON_SCHEMA, () -> stub().modifyPushConfig(
                ModifyPushConfigRequest.newBuilder().setSubscription(name).build()));

        given().when().delete("/v1/" + topic).then().statusCode(200);
        assertEquals(Map.of("a", "1"),
                update(Subscription.newBuilder().putLabels("a", "1"), "labels").getLabelsMap());

        given().contentType("application/json").body("{}").when().put("/v1/" + topic).then().statusCode(200);
        encode("JSON");
        assertEquals(Map.of("a", "2"),
                update(Subscription.newBuilder().putLabels("a", "2"), "labels").getLabelsMap());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            {'type':'record','name':'R','fields':[{'name':'subscription_name','type':'string'}]}      | false
            {'type':'record','name':'R','fields':[{'name':'message_id','type':'long'}]}               | false
            {'type':'record','name':'R','fields':[{'name':'publish_time','type':'string'}]}           | false
            {'type':'record','name':'R','fields':[{'name':'attributes','type':'string'}]}             | false
            {'type':'map','values':'string'}                                                          | false
            {'type':'record','name':'R','fields':[{'name':'data','type':'string'}]}                   | true
            {'type':'record','name':'R','fields':[{'name':'MESSAGE_ID','type':'string'}]}             | true
            """, quoteCharacter = '`')
    void metadataNeedsARecordWithoutItsFieldNames(String definition, boolean accepted) {
        bindSchema(definition, "BINARY");
        stub().createSubscription(subscription(config().setAvroConfig(TOPIC_SCHEMA)));
        Subscription.Builder metadata = Subscription.newBuilder()
                .setCloudStorageConfig(config().setAvroConfig(TOPIC_SCHEMA.toBuilder().setWriteMetadata(true)));
        String mask = "cloud_storage_config.avro_config.write_metadata";

        if (accepted) {
            assertTrue(update(metadata, mask).getCloudStorageConfig().getAvroConfig().getWriteMetadata());
        } else {
            assertUpdateInvalid("Request contains an invalid argument.", metadata, mask);
        }
    }

    @Test
    void oneUsableRevisionInTheRangeOfTheTopicIsEnough() {
        String clashing = "{'type':'record','name':'R','fields':[{'name':'a','type':'string'},"
                + "{'name':'message_id','type':'string','default':''}]}";
        String usable = "{'type':'record','name':'R','fields':[{'name':'a','type':'string'}]}";
        bindSchema(usable, "BINARY");
        String second = given().urlEncodingEnabled(false).contentType("application/json")
                .body(Map.of("schema", Map.of(
                        "name", schema(), "type", "AVRO", "definition", clashing.replace('\'', '"'))))
                .when().post("/v1/" + schema() + ":commit").then().statusCode(200).extract().path("revisionId");
        AvroConfig metadata = TOPIC_SCHEMA.toBuilder().setWriteMetadata(true).build();
        stub().createSubscription(subscription(config().setAvroConfig(metadata)));
        Subscription.Builder labels = Subscription.newBuilder().putLabels("a", "1");

        encode(Map.of("encoding", "BINARY", "lastRevisionId", second));
        update(labels, "labels");
        encode(Map.of("encoding", "BINARY", "firstRevisionId", second));
        assertUpdateInvalid("Request contains an invalid argument.", labels, "labels");
        Subscription.Builder topicSchema =
                Subscription.newBuilder().setCloudStorageConfig(config().setAvroConfig(TOPIC_SCHEMA));
        update(topicSchema, "cloud_storage_config");

        given().when().delete("/v1/" + schema()).then().statusCode(200);
        assertUpdateInvalid("Request contains an invalid argument.", labels, "labels");
        assertUpdateInvalid("Request contains an invalid argument.", topicSchema, "cloud_storage_config");
    }

    private String schema() {
        return "projects/" + PROJECT + "/schemas/schema-" + id;
    }

    private void bindSchema(String definition, String encoding) {
        given().contentType("application/json")
                .body(Map.of("type", "AVRO", "definition", definition.replace('\'', '"')))
                .when().post("/v1/projects/" + PROJECT + "/schemas?schemaId=schema-" + id).then().statusCode(200);
        encode(encoding);
    }

    private void encode(String encoding) {
        encode(Map.of("encoding", encoding));
    }

    private void encode(Map<String, String> settings) {
        Map<String, String> bound = new HashMap<>(settings);
        bound.put("schema", schema());
        given().contentType("application/json")
                .body(Map.of("updateMask", "schemaSettings", "topic", Map.of("schemaSettings", bound)))
                .when().patch("/v1/" + topic).then().statusCode(200);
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
            assertUpdateInvalid(message, change, mask);
        }
    }

    private void assertUpdateInvalid(String message, Subscription.Builder change, String mask) {
        assertRefused(Status.Code.INVALID_ARGUMENT, message, () -> update(change, mask));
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
