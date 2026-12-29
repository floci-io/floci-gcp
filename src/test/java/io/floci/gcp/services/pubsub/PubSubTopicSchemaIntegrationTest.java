package io.floci.gcp.services.pubsub;

import com.google.protobuf.ByteString;
import com.google.protobuf.FieldMask;
import com.google.pubsub.v1.CommitSchemaRequest;
import com.google.pubsub.v1.CreateSchemaRequest;
import com.google.pubsub.v1.DeleteSchemaRequest;
import com.google.pubsub.v1.Encoding;
import com.google.pubsub.v1.GetTopicRequest;
import com.google.pubsub.v1.ListTopicsRequest;
import com.google.pubsub.v1.PublishRequest;
import com.google.pubsub.v1.PublisherGrpc;
import com.google.pubsub.v1.PubsubMessage;
import com.google.pubsub.v1.PullRequest;
import com.google.pubsub.v1.PullResponse;
import com.google.pubsub.v1.Schema;
import com.google.pubsub.v1.SchemaServiceGrpc;
import com.google.pubsub.v1.SchemaSettings;
import com.google.pubsub.v1.SubscriberGrpc;
import com.google.pubsub.v1.Subscription;
import com.google.pubsub.v1.Topic;
import com.google.pubsub.v1.UpdateTopicRequest;
import io.floci.gcp.core.common.ProjectNumbers;
import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.http.ContentType;
import io.restassured.response.Response;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Schema settings on a topic. The shapes and the texts are what Pub/Sub answered to the same requests. */
@QuarkusTest
class PubSubTopicSchemaIntegrationTest {

    private static final String V1 = """
            {"type": "record", "name": "State", "fields": [{"name": "name", "type": "string"}]}""";
    private static final String V2 = """
            {"type": "record", "name": "State", "fields": [{"name": "name", "type": "string"},
             {"name": "population", "type": "long", "default": 0}]}""";
    private static final String ALASKA = "{\"name\": \"Alaska\"}";
    private static final String ALASKA_POPULATION = "{\"name\": \"Alaska\", \"population\": 7}";
    private static final String NOT_VALID = "Invalid data in message: Message failed schema validation.";

    @TestHTTPResource
    URI endpoint;

    private ManagedChannel channel;
    private SchemaServiceGrpc.SchemaServiceBlockingStub schemas;
    private PublisherGrpc.PublisherBlockingStub publisher;
    private SubscriberGrpc.SubscriberBlockingStub subscriber;

    @BeforeEach
    void openChannel() {
        channel = ManagedChannelBuilder.forAddress(endpoint.getHost(), endpoint.getPort()).usePlaintext().build();
        schemas = SchemaServiceGrpc.newBlockingStub(channel).withDeadlineAfter(30, TimeUnit.SECONDS);
        publisher = PublisherGrpc.newBlockingStub(channel).withDeadlineAfter(30, TimeUnit.SECONDS);
        subscriber = SubscriberGrpc.newBlockingStub(channel).withDeadlineAfter(30, TimeUnit.SECONDS);
    }

    @AfterEach
    void closeChannel() throws InterruptedException {
        channel.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
    }

    @Test
    void topicWithASchemaChecksWhatIsPublishedOverGrpc() {
        String project = "projects/pubsub-topic-schema-grpc";
        String schema = project + "/schemas/states";
        String topic = project + "/topics/states";
        String subscription = project + "/subscriptions/states";
        String r1 = createSchema(project, "states", V1);
        String r2 = commit(schema, V2);

        SchemaSettings settings = SchemaSettings.newBuilder().setSchema(schema).setEncoding(Encoding.JSON)
                .setFirstRevisionId(r1).build();
        Topic created = publisher.createTopic(Topic.newBuilder().setName(topic).setSchemaSettings(settings).build());

        assertEquals(settings, created.getSchemaSettings());
        assertEquals(settings, publisher.getTopic(GetTopicRequest.newBuilder().setTopic(topic).build())
                .getSchemaSettings());
        assertEquals(List.of(settings), publisher.listTopics(ListTopicsRequest.newBuilder().setProject(project)
                .build()).getTopicsList().stream().map(Topic::getSchemaSettings).toList());

        subscriber.createSubscription(Subscription.newBuilder().setName(subscription).setTopic(topic).build());
        publisher.publish(PublishRequest.newBuilder().setTopic(topic)
                .addMessages(message(ALASKA_POPULATION)).addMessages(message(ALASKA)).build());
        assertRefused(Status.Code.INVALID_ARGUMENT, NOT_VALID, () -> publisher.publish(PublishRequest.newBuilder()
                .setTopic(topic).addMessages(message(ALASKA)).addMessages(message("{\"name\": 5}")).build()));

        PullResponse pulled = subscriber.pull(
                PullRequest.newBuilder().setSubscription(subscription).setMaxMessages(10).build());
        assertEquals(List.of(schemaAttributes(schema, "JSON", r2), schemaAttributes(schema, "JSON", r1)),
                pulled.getReceivedMessagesList().stream()
                        .map(received -> received.getMessage().getAttributesMap()).toList());
    }

    @Test
    void schemaSettingsAreUpdatedByMaskOverGrpc() {
        String project = "projects/pubsub-topic-schema-update";
        String schema = project + "/schemas/states";
        String topic = project + "/topics/states";
        String r1 = createSchema(project, "states", V1);
        publisher.createTopic(Topic.newBuilder().setName(topic).build());

        assertRefused(Status.Code.INVALID_ARGUMENT, "Schema settings for the topic " + topic
                + " must include both the name and the encoding.", () -> update(topic,
                        SchemaSettings.newBuilder().setSchema(schema).build(), "schema_settings"));
        assertRefused(Status.Code.NOT_FOUND, "Resource not found (resource=" + project + "/schemas/missing).",
                () -> update(topic, SchemaSettings.newBuilder().setSchema(project + "/schemas/missing")
                        .setEncoding(Encoding.JSON).build(), "schema_settings"));
        assertRefused(Status.Code.INVALID_ARGUMENT, "Invalid update_mask provided in the UpdateTopicRequest: "
                + "'schema_settings.bogus' is not a known Topic field. Note that field paths must be of the form "
                + "'push_config' rather than 'pushConfig'.",
                () -> update(topic, SchemaSettings.getDefaultInstance(), "schema_settings.bogus"));

        SchemaSettings json = SchemaSettings.newBuilder().setSchema(schema).setEncoding(Encoding.JSON).build();
        assertEquals(json, update(topic, json, "schema_settings").getSchemaSettings());
        assertEquals(json.toBuilder().setEncoding(Encoding.BINARY).setLastRevisionId(r1).build(),
                update(topic, SchemaSettings.newBuilder().setEncoding(Encoding.BINARY).setLastRevisionId(r1).build(),
                        "schema_settings.encoding", "schema_settings.last_revision_id").getSchemaSettings());

        Topic cleared = publisher.updateTopic(UpdateTopicRequest.newBuilder()
                .setTopic(Topic.newBuilder().setName(topic))
                .setUpdateMask(FieldMask.newBuilder().addPaths("schema_settings")).build());
        assertFalse(cleared.hasSchemaSettings());
    }

    @Test
    void topicOfADeletedSchemaShowsTheMarkerAndRefusesToPublish() {
        String project = "projects/pubsub-topic-schema-deleted";
        String schema = project + "/schemas/states";
        String topic = project + "/topics/states";
        String r1 = createSchema(project, "states", V1);
        publisher.createTopic(Topic.newBuilder().setName(topic).setSchemaSettings(SchemaSettings.newBuilder()
                .setSchema(schema).setEncoding(Encoding.JSON).setLastRevisionId(r1)).build());

        schemas.deleteSchema(DeleteSchemaRequest.newBuilder().setName(schema).build());
        createSchema(project, "states", V1);

        assertEquals(SchemaSettings.newBuilder().setSchema("_deleted-schema_").setEncoding(Encoding.JSON)
                        .setLastRevisionId("_deleted-schema-revision_").build(),
                publisher.getTopic(GetTopicRequest.newBuilder().setTopic(topic).build()).getSchemaSettings());
        rest().get("/v1/" + topic).then().statusCode(200)
                .body("schemaSettings", equalTo(Map.of("schema", "_deleted-schema_", "encoding", "JSON",
                        "lastRevisionId", "_deleted-schema-revision_")));
        assertRefused(Status.Code.NOT_FOUND, "The schema associated with the topic has been deleted.",
                () -> publisher.publish(PublishRequest.newBuilder().setTopic(topic)
                        .addMessages(message(ALASKA)).build()));
        refusedOverRest(rest().contentType(ContentType.JSON)
                        .body(Map.of("messages", List.of(Map.of("data", base64(ALASKA)))))
                        .post("/v1/" + topic + ":publish"),
                404, "NOT_FOUND", "The schema associated with the topic has been deleted.");
    }

    @Test
    void topicWithASchemaIsCreatedUpdatedAndPublishedToOverRest() {
        String project = "projects/pubsub-topic-schema-rest";
        String schema = project + "/schemas/states";
        String topic = project + "/topics/states";
        String subscription = project + "/subscriptions/states";
        String r1 = createSchema(project, "states", V1);
        String r2 = commit(schema, V2);

        rest().contentType(ContentType.JSON)
                .body(Map.of("schemaSettings", Map.of("schema", schema, "encoding", "JSON", "lastRevisionId", r1)))
                .put("/v1/" + topic).then().statusCode(200)
                .body("schemaSettings", equalTo(Map.of("schema", schema, "encoding", "JSON", "lastRevisionId", r1)));
        assertEquals(SchemaSettings.newBuilder().setSchema(schema).setEncoding(Encoding.JSON).setLastRevisionId(r1)
                .build(), publisher.getTopic(GetTopicRequest.newBuilder().setTopic(topic).build()).getSchemaSettings());
        rest().get("/v1/" + project + "/topics").then().statusCode(200)
                .body("topics.schemaSettings.schema", equalTo(List.of(schema)));

        patch(topic, Map.of("lastRevisionId", ""), "schemaSettings.lastRevisionId").then().statusCode(200)
                .body("schemaSettings", equalTo(Map.of("schema", schema, "encoding", "JSON")));
        patch(topic, Map.of("first_revision_id", r2), "schema_settings.first_revision_id").then().statusCode(200)
                .body("schemaSettings", equalTo(Map.of("schema", schema, "encoding", "JSON", "firstRevisionId", r2)));
        patch(topic, Map.of("schema", schema, "encoding", 1), "schemaSettings").then().statusCode(200)
                .body("schemaSettings", equalTo(Map.of("schema", schema, "encoding", "JSON")));

        rest().contentType(ContentType.JSON).body(Map.of("topic", topic)).put("/v1/" + subscription)
                .then().statusCode(200);
        rest().contentType(ContentType.JSON)
                .body(Map.of("messages", List.of(Map.of("data", base64(ALASKA)))))
                .post("/v1/" + topic + ":publish").then().statusCode(200).body("messageIds", hasSize(1));
        refusedOverRest(rest().contentType(ContentType.JSON)
                        .body(Map.of("messages", List.of(Map.of("data", base64("{}")))))
                        .post("/v1/" + topic + ":publish"), 400, "INVALID_ARGUMENT", NOT_VALID);
        rest().contentType(ContentType.JSON).body(Map.of("maxMessages", 10))
                .post("/v1/" + subscription + ":pull").then().statusCode(200)
                .body("receivedMessages", hasSize(1))
                .body("receivedMessages[0].message.attributes", equalTo(schemaAttributes(schema, "JSON", r1)));

        Map<String, Object> noSettings = new HashMap<>();
        noSettings.put("schemaSettings", null);
        rest().contentType(ContentType.JSON).body(Map.of("topic", noSettings, "updateMask", "schemaSettings"))
                .patch("/v1/" + topic).then().statusCode(200).body("$", not(hasKey("schemaSettings")));
    }

    @Test
    void schemaNamedByTheProjectNumberIsStoredByTheProjectIdOverBothTransports() {
        String id = "pubsub-topic-schema-number";
        String schema = "projects/" + id + "/schemas/states";
        String byNumber = "projects/" + ProjectNumbers.of(id) + "/schemas/states";
        String base = "/v1/projects/" + id + "/topics/";
        createSchema("projects/" + id, "states", V1);
        Map<String, Object> settings = Map.of("schemaSettings", Map.of("schema", byNumber, "encoding", "JSON"));

        rest().contentType(ContentType.JSON).body(settings)
                .when().put(base + "rest").then().statusCode(200).body("schemaSettings.schema", equalTo(schema));
        rest().contentType(ContentType.JSON).body(Map.of("topic", settings, "updateMask", "schemaSettings"))
                .when().patch(base + "rest").then().statusCode(200).body("schemaSettings.schema", equalTo(schema));

        Topic created = publisher.createTopic(Topic.newBuilder().setName("projects/" + id + "/topics/grpc")
                .setSchemaSettings(SchemaSettings.newBuilder().setSchema(byNumber).setEncoding(Encoding.JSON))
                .build());
        assertEquals(schema, created.getSchemaSettings().getSchema());
    }

    @Test
    void restRefusesSchemaSettingsItCannotRead() {
        String project = "projects/pubsub-topic-schema-refused";
        String schema = project + "/schemas/states";
        String topic = project + "/topics/states";
        createSchema(project, "states", V1);
        String both = "Schema settings for the topic " + topic + " must include both the name and the encoding.";

        refusedOverRest(put(topic, Map.of()), 400, "INVALID_ARGUMENT", both);
        refusedOverRest(put(topic, Map.of("schema", schema, "encoding", "ENCODING_UNSPECIFIED")), 400,
                "INVALID_ARGUMENT", both);
        refusedOverRest(put(topic, Map.of("schema", schema, "encoding", "NOPE")), 400, "INVALID_ARGUMENT",
                "Invalid value at 'schema_settings.encoding' (type.googleapis.com/google.pubsub.v1.Encoding), "
                        + "\"NOPE\"");
        refusedOverRest(put(topic, Map.of("schema", project + "/schemas/missing", "encoding", "JSON")), 404,
                "NOT_FOUND", "Resource not found (resource=" + project + "/schemas/missing).");
        rest().get("/v1/" + topic).then().statusCode(404);

        put(topic, Map.of("schema", schema, "encoding", "JSON")).then().statusCode(200);
        refusedOverRest(patch(topic, Map.of("schema", schema, "encoding", "JSON", "bogus", 1), "schemaSettings"),
                400, "INVALID_ARGUMENT", "Invalid JSON payload received. Unknown name \"bogus\" at "
                        + "'topic.schema_settings': Cannot find field.");
        refusedOverRest(rest().contentType(ContentType.JSON)
                        .body(Map.of("topic", Map.of("schemaSettings", "x"), "updateMask", "schemaSettings"))
                        .patch("/v1/" + topic), 400, "INVALID_ARGUMENT",
                "Invalid value at 'topic.schema_settings' (type.googleapis.com/google.pubsub.v1.SchemaSettings), "
                        + "\"x\"");
        // The text prints the name as sent.
        refusedOverRest(rest().contentType(ContentType.JSON)
                        .body(Map.of("topic", Map.of("schema_settings", List.of()), "updateMask", "schemaSettings"))
                        .patch("/v1/" + topic), 400, "INVALID_ARGUMENT", "Invalid JSON payload received. Unknown name"
                        + " \"schema_settings\" at 'topic': Proto field is not repeating, cannot start list.");
        refusedOverRest(patch(topic, Map.of("encoding", "ENCODING_UNSPECIFIED"), "schemaSettings.encoding"), 400,
                "INVALID_ARGUMENT", both);
    }

    private String createSchema(String project, String id, String definition) {
        return schemas.createSchema(CreateSchemaRequest.newBuilder().setParent(project).setSchemaId(id)
                .setSchema(Schema.newBuilder().setType(Schema.Type.AVRO).setDefinition(definition)).build())
                .getRevisionId();
    }

    private String commit(String schema, String definition) {
        return schemas.commitSchema(CommitSchemaRequest.newBuilder().setName(schema).setSchema(
                Schema.newBuilder().setName(schema).setType(Schema.Type.AVRO).setDefinition(definition)).build())
                .getRevisionId();
    }

    private Topic update(String topic, SchemaSettings settings, String... paths) {
        return publisher.updateTopic(UpdateTopicRequest.newBuilder()
                .setTopic(Topic.newBuilder().setName(topic).setSchemaSettings(settings))
                .setUpdateMask(FieldMask.newBuilder().addAllPaths(List.of(paths))).build());
    }

    private static Response put(String topic, Map<String, Object> schemaSettings) {
        return rest().contentType(ContentType.JSON).body(Map.of("schemaSettings", schemaSettings)).put("/v1/" + topic);
    }

    private static Response patch(String topic, Map<String, Object> schemaSettings, String updateMask) {
        return rest().contentType(ContentType.JSON)
                .body(Map.of("topic", Map.of("schemaSettings", schemaSettings), "updateMask", updateMask))
                .patch("/v1/" + topic);
    }

    private static PubsubMessage message(String data) {
        return PubsubMessage.newBuilder().setData(ByteString.copyFromUtf8(data)).build();
    }

    private static Map<String, String> schemaAttributes(String schema, String encoding, String revisionId) {
        return Map.of("googclient_schemaencoding", encoding, "googclient_schemaname", schema,
                "googclient_schemarevisionid", revisionId);
    }

    /** RestAssured would escape the colon of a custom verb. */
    private static RequestSpecification rest() {
        return given().urlEncodingEnabled(false);
    }

    private static String base64(String text) {
        return Base64.getEncoder().encodeToString(text.getBytes(StandardCharsets.UTF_8));
    }

    private static void assertRefused(Status.Code code, String description, Executable call) {
        StatusRuntimeException refused = assertThrows(StatusRuntimeException.class, call);
        assertEquals(description, refused.getStatus().getDescription());
        assertEquals(code, refused.getStatus().getCode());
    }

    private static void refusedOverRest(Response response, int code, String status, String message) {
        ValidatableResponse then = response.then();
        then.body("error.message", equalTo(message));
        then.statusCode(code).body("error.status", equalTo(status)).body("error.code", equalTo(code));
    }
}
