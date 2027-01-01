package io.floci.gcp.services.pubsub;

import com.google.iam.v1.Binding;
import com.google.iam.v1.GetIamPolicyRequest;
import com.google.iam.v1.IAMPolicyGrpc;
import com.google.iam.v1.Policy;
import com.google.iam.v1.SetIamPolicyRequest;
import com.google.iam.v1.TestIamPermissionsRequest;
import com.google.protobuf.ByteString;
import com.google.pubsub.v1.CommitSchemaRequest;
import com.google.pubsub.v1.CreateSchemaRequest;
import com.google.pubsub.v1.DeleteSchemaRequest;
import com.google.pubsub.v1.DeleteSchemaRevisionRequest;
import com.google.pubsub.v1.Encoding;
import com.google.pubsub.v1.GetSchemaRequest;
import com.google.pubsub.v1.ListSchemaRevisionsRequest;
import com.google.pubsub.v1.ListSchemasRequest;
import com.google.pubsub.v1.ListSchemasResponse;
import com.google.pubsub.v1.RollbackSchemaRequest;
import com.google.pubsub.v1.Schema;
import com.google.pubsub.v1.SchemaServiceGrpc;
import com.google.pubsub.v1.SchemaView;
import com.google.pubsub.v1.ValidateMessageRequest;
import com.google.pubsub.v1.ValidateMessageResponse;
import com.google.pubsub.v1.ValidateSchemaRequest;
import com.google.pubsub.v1.ValidateSchemaResponse;
import io.floci.gcp.core.common.ProjectNumbers;
import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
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
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.anEmptyMap;
import static org.hamcrest.Matchers.anyOf;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.matchesPattern;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;
import static org.hamcrest.Matchers.startsWith;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The shapes and the texts are what Pub/Sub answered to the same requests. */
@QuarkusTest
class PubSubSchemaIntegrationTest {

    private static final String V1 = """
            {"type": "record", "name": "State", "fields": [{"name": "name", "type": "string"}]}""";
    private static final String V2 = """
            {"type": "record", "name": "State", "fields": [{"name": "name", "type": "string"},
             {"name": "population", "type": "long", "default": 0}]}""";
    private static final String REVISION_ID = "[0-9a-f]{8}";

    @TestHTTPResource
    URI endpoint;

    private ManagedChannel channel;
    private SchemaServiceGrpc.SchemaServiceBlockingStub schemas;

    @BeforeEach
    void openChannel() {
        channel = ManagedChannelBuilder.forAddress(endpoint.getHost(), endpoint.getPort()).usePlaintext().build();
        schemas = SchemaServiceGrpc.newBlockingStub(channel).withDeadlineAfter(30, TimeUnit.SECONDS);
    }

    @AfterEach
    void closeChannel() throws InterruptedException {
        channel.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
    }

    @Test
    void schemaIsCreatedReadCommittedRolledBackAndDeletedOverGrpc() {
        String parent = "projects/pubsub-schema-grpc";
        String name = parent + "/schemas/states";

        Schema created = schemas.createSchema(CreateSchemaRequest.newBuilder().setParent(parent)
                .setSchemaId("states").setSchema(avro(V1).setName("ignored")).build());

        assertEquals(name, created.getName());
        assertEquals(Schema.Type.AVRO, created.getType());
        assertEquals(V1, created.getDefinition());
        assertTrue(created.getRevisionId().matches(REVISION_ID), created.getRevisionId());
        assertEquals(0, created.getRevisionCreateTime().getNanos() % 1_000_000);
        assertTrue(created.getRevisionCreateTime().getSeconds() > 0);

        assertEquals(created, schemas.getSchema(GetSchemaRequest.newBuilder().setName(name).build()));
        assertEquals(created.toBuilder().clearDefinition().build(),
                schemas.getSchema(GetSchemaRequest.newBuilder().setName(name).setView(SchemaView.BASIC).build()));

        Schema committed = schemas.commitSchema(CommitSchemaRequest.newBuilder().setName(name)
                .setSchema(avro(V2).setName(name)).build());

        assertEquals(name + "@" + committed.getRevisionId(), committed.getName());
        assertEquals(V2, committed.getDefinition());
        assertEquals(V2, schemas.getSchema(GetSchemaRequest.newBuilder().setName(name).build()).getDefinition());
        assertEquals(created.toBuilder().setName(name + "@" + created.getRevisionId()).build(), schemas.getSchema(
                GetSchemaRequest.newBuilder().setName(name + "@" + created.getRevisionId()).build()));

        List<Schema> revisions = schemas.listSchemaRevisions(
                ListSchemaRevisionsRequest.newBuilder().setName(name).build()).getSchemasList();
        assertEquals(List.of(committed.toBuilder().clearDefinition().build(),
                created.toBuilder().setName(name + "@" + created.getRevisionId()).clearDefinition().build()),
                revisions);
        assertEquals(List.of(V2, V1), schemas.listSchemaRevisions(ListSchemaRevisionsRequest.newBuilder()
                .setName(name).setView(SchemaView.FULL).build()).getSchemasList().stream()
                .map(Schema::getDefinition).toList());

        Schema rolledBack = schemas.rollbackSchema(RollbackSchemaRequest.newBuilder().setName(name)
                .setRevisionId(created.getRevisionId()).build());

        assertEquals(V1, rolledBack.getDefinition());
        assertEquals(name + "@" + rolledBack.getRevisionId(), rolledBack.getName());

        Schema deleted = schemas.deleteSchemaRevision(DeleteSchemaRevisionRequest.newBuilder()
                .setName(name + "@" + rolledBack.getRevisionId()).build());

        assertEquals(rolledBack.toBuilder().clearDefinition().build(), deleted);
        assertEquals(committed.getRevisionId(),
                schemas.getSchema(GetSchemaRequest.newBuilder().setName(name).build()).getRevisionId());

        ListSchemasResponse basic = schemas.listSchemas(ListSchemasRequest.newBuilder().setParent(parent).build());
        assertEquals(List.of(committed.toBuilder().setName(name).clearDefinition().build()), basic.getSchemasList());
        assertEquals(List.of(V2), schemas.listSchemas(ListSchemasRequest.newBuilder().setParent(parent)
                .setView(SchemaView.FULL).build()).getSchemasList().stream().map(Schema::getDefinition).toList());

        schemas.deleteSchema(DeleteSchemaRequest.newBuilder().setName(name).build());

        assertRefused(Status.Code.NOT_FOUND, "Resource not found (resource=" + name + ").",
                () -> schemas.getSchema(GetSchemaRequest.newBuilder().setName(name).build()));
        assertEquals(0, schemas.listSchemas(ListSchemasRequest.newBuilder().setParent(parent).build())
                .getSchemasCount());
    }

    @Test
    void refusalsCarryTheStatusAndTheTextOverGrpc() {
        String parent = "projects/pubsub-schema-grpc-refusals";
        String name = parent + "/schemas/states";
        schemas.createSchema(CreateSchemaRequest.newBuilder().setParent(parent).setSchemaId("states")
                .setSchema(avro(V1)).build());

        assertRefused(Status.Code.ALREADY_EXISTS, "Resource already exists in the project (resource=" + name + ").",
                () -> schemas.createSchema(CreateSchemaRequest.newBuilder().setParent(parent).setSchemaId("states")
                        .setSchema(avro(V1)).build()));
        assertRefused(Status.Code.INVALID_ARGUMENT, "The schema's type must be specified.",
                () -> schemas.createSchema(CreateSchemaRequest.newBuilder().setParent(parent).setSchemaId("other")
                        .setSchema(Schema.newBuilder().setDefinition(V1)).build()));
        assertRefused(Status.Code.INVALID_ARGUMENT, "The schema's type must be specified.",
                () -> schemas.createSchema(CreateSchemaRequest.newBuilder().setParent(parent).setSchemaId("other")
                        .setSchema(Schema.newBuilder().setTypeValue(99).setDefinition(V1)).build()));
        assertRefused(Status.Code.UNIMPLEMENTED, "floci-gcp supports AVRO schemas only, not PROTOCOL_BUFFER.",
                () -> schemas.createSchema(CreateSchemaRequest.newBuilder().setParent(parent).setSchemaId("other")
                        .setSchema(Schema.newBuilder().setType(Schema.Type.PROTOCOL_BUFFER)
                                .setDefinition("syntax = \"proto3\"; message M {}")).build()));
        assertRefused(Status.Code.FAILED_PRECONDITION, "Compatibility checking failed to commit a schema revision "
                + "for (schema=\"" + name + "\"). (reason=\"Revision is incompatible with previous revision: "
                + schemas.getSchema(GetSchemaRequest.newBuilder().setName(name).build()).getRevisionId()
                + ". Failed with error: Types do not match.). Refer to https://cloud.google.com/pubsub/docs/schemas "
                + "for more information.",
                () -> schemas.commitSchema(CommitSchemaRequest.newBuilder().setName(name)
                        .setSchema(avro("\"string\"").setName(name)).build()));
    }

    @Test
    void schemaAndMessageAreValidatedOverGrpc() {
        String parent = "projects/pubsub-schema-grpc-validate";
        schemas.createSchema(CreateSchemaRequest.newBuilder().setParent(parent).setSchemaId("states")
                .setSchema(avro(V1)).build());

        assertEquals(ValidateSchemaResponse.getDefaultInstance(), schemas.validateSchema(
                ValidateSchemaRequest.newBuilder().setParent(parent).setSchema(avro(V1)).build()));
        assertRefused(Status.Code.INVALID_ARGUMENT,
                "AVRO schema definition is not valid: Tried to parse invalid JSON.",
                () -> schemas.validateSchema(ValidateSchemaRequest.newBuilder().setParent(parent)
                        .setSchema(avro("not json")).build()));

        assertEquals(ValidateMessageResponse.getDefaultInstance(), schemas.validateMessage(
                ValidateMessageRequest.newBuilder().setParent(parent).setName(parent + "/schemas/states")
                        .setEncoding(Encoding.JSON).setMessage(ByteString.copyFromUtf8("{\"name\": \"Alaska\"}"))
                        .build()));
        assertEquals(ValidateMessageResponse.getDefaultInstance(), schemas.validateMessage(
                ValidateMessageRequest.newBuilder().setParent(parent).setSchema(avro(V1))
                        .setEncoding(Encoding.BINARY).setMessage(ByteString.copyFrom(new byte[] {2, 'A'})).build()));
        assertRefused(Status.Code.INVALID_ARGUMENT,
                "Invalid data in message: Field was not found in JSON object: name.",
                () -> schemas.validateMessage(ValidateMessageRequest.newBuilder().setParent(parent)
                        .setSchema(avro(V1)).setEncoding(Encoding.JSON)
                        .setMessage(ByteString.copyFromUtf8("{}")).build()));
        assertRefused(Status.Code.INVALID_ARGUMENT, "You have passed an invalid argument to the service "
                + "(argument=Invalid message encoding type: ENCODING_UNSPECIFIED).",
                () -> schemas.validateMessage(ValidateMessageRequest.newBuilder().setParent(parent)
                        .setSchema(avro(V1)).setMessage(ByteString.copyFromUtf8("{}")).build()));
        assertRefused(Status.Code.INVALID_ARGUMENT, "You have passed an invalid argument to the service "
                + "(argument=Must provide either a schema name or an inline Schema object.).",
                () -> schemas.validateMessage(ValidateMessageRequest.newBuilder().setParent(parent)
                        .setEncoding(Encoding.JSON).setMessage(ByteString.copyFromUtf8("{}")).build()));
    }

    @Test
    void schemaIsCreatedReadCommittedRolledBackAndDeletedOverRest() {
        String project = "pubsub-schema-rest";
        String base = "/v1/projects/" + project + "/schemas";
        String name = "projects/" + project + "/schemas/states";

        String first = rest().contentType("application/json")
                .body(Map.of("name", "ignored", "type", "AVRO", "definition", V1))
                .when().post(base + "?schemaId=states")
                .then().statusCode(200)
                .body("name", equalTo(name))
                .body("type", equalTo("AVRO"))
                .body("definition", equalTo(V1))
                .body("revisionId", matchesPattern(REVISION_ID))
                .body("revisionCreateTime", matchesPattern("\\d{4}-\\d\\d-\\d\\dT\\d\\d:\\d\\d:\\d\\d(\\.\\d{3})?Z"))
                .extract().path("revisionId");

        rest().when().get(base + "/states")
                .then().statusCode(200).body("definition", equalTo(V1)).body("revisionId", equalTo(first));
        rest().when().get(base + "/states?view=BASIC")
                .then().statusCode(200).body("$", not(hasKey("definition"))).body("name", equalTo(name));

        String second = rest().contentType("application/json")
                .body(Map.of("schema", Map.of("name", name, "type", "AVRO", "definition", V2)))
                .when().post(base + "/states:commit")
                .then().statusCode(200)
                .body("definition", equalTo(V2))
                .extract().path("revisionId");
        rest().when().get(base + "/states@" + first)
                .then().statusCode(200).body("name", equalTo(name + "@" + first)).body("definition", equalTo(V1));

        rest().when().get(base + "/states:listRevisions")
                .then().statusCode(200)
                .body("schemas.name", contains(name + "@" + second, name + "@" + first))
                .body("schemas[0]", not(hasKey("definition")));
        rest().when().get(base + "/states:listRevisions?view=FULL&pageSize=1")
                .then().statusCode(200)
                .body("schemas.definition", contains(V2))
                .body("$", hasKey("nextPageToken"));

        String third = rest().contentType("application/json").body(Map.of("revisionId", first))
                .when().post(base + "/states:rollback")
                .then().statusCode(200)
                .body("definition", equalTo(V1))
                .extract().path("revisionId");
        rest().when().delete(base + "/states@" + third + ":deleteRevision")
                .then().statusCode(200)
                .body("name", equalTo(name + "@" + third))
                .body("$", not(hasKey("definition")));
        // The revision is read from the path only.
        refusedOverRest(rest().when().delete(base + "/states:deleteRevision?revisionId=" + second), 400,
                "INVALID_ARGUMENT", "Request contains an invalid argument.");

        rest().when().get(base)
                .then().statusCode(200)
                .body("schemas.name", contains(name))
                .body("schemas.revisionId", contains(second))
                .body("schemas[0]", not(hasKey("definition")));
        rest().when().get(base + "?view=FULL")
                .then().statusCode(200).body("schemas.definition", contains(V2));

        rest().when().delete(base + "/states").then().statusCode(200).body("$", anEmptyMap());
        refusedOverRest(rest().when().delete(base + "/states"), 404, "NOT_FOUND",
                "Resource not found (resource=" + name + ").");
        rest().when().get(base).then().statusCode(200).body("$", anEmptyMap());
    }

    @Test
    void rollbackReadsTheRevisionIdByItsProtoNameOverRest() {
        String base = "/v1/projects/schema-rest-names/schemas";
        String first = rest().contentType("application/json").body(Map.of("type", "AVRO", "definition", V1))
                .when().post(base + "?schemaId=states")
                .then().statusCode(200).extract().path("revisionId");
        rest().contentType("application/json").body(Map.of("schema", Map.of(
                        "name", "projects/schema-rest-names/schemas/states", "type", "AVRO", "definition", V2)))
                .when().post(base + "/states:commit").then().statusCode(200);

        rest().contentType("application/json").body(Map.of("revision_id", first))
                .when().post(base + "/states:rollback")
                .then().statusCode(200).body("definition", equalTo(V1));
        refusedOverRest(rest().contentType("application/json").body(Map.of("revision_id", 12))
                        .when().post(base + "/states:rollback"), 400, "INVALID_ARGUMENT",
                "Invalid value at 'revision_id' (TYPE_STRING), 12");
    }

    @Test
    void schemaAndMessageAreValidatedOverRest() {
        String project = "pubsub-schema-rest-validate";
        String base = "/v1/projects/" + project + "/schemas";
        String name = "projects/" + project + "/schemas/states";
        rest().contentType("application/json").body(Map.of("type", "AVRO", "definition", V1))
                .when().post(base + "?schemaId=states").then().statusCode(200);

        rest().contentType("application/json").body(Map.of("schema", Map.of("type", "AVRO", "definition", V1)))
                .when().post(base + ":validate").then().statusCode(200).body("$", anEmptyMap());
        refusedOverRest(rest().contentType("application/json")
                .body(Map.of("schema", Map.of("type", "AVRO", "definition", "not json")))
                .when().post(base + ":validate"), 400, "INVALID_ARGUMENT",
                "AVRO schema definition is not valid: Tried to parse invalid JSON.");

        rest().contentType("application/json")
                .body(Map.of("name", name, "encoding", "JSON", "message", base64("{\"name\": \"Alaska\"}")))
                .when().post(base + ":validateMessage").then().statusCode(200).body("$", anEmptyMap());
        String urlSafe = base64("{\"name\": \"~~~???>>>\"}").replace('+', '-').replace('/', '_');
        assertTrue(urlSafe.contains("-") || urlSafe.contains("_"), urlSafe);
        rest().contentType("application/json").body(Map.of("name", name, "encoding", "JSON", "message", urlSafe))
                .when().post(base + ":validateMessage").then().statusCode(200);
        refusedOverRest(rest().contentType("application/json")
                .body(Map.of("name", name, "encoding", "JSON", "message", base64("{}")))
                .when().post(base + ":validateMessage"), 400, "INVALID_ARGUMENT",
                "Invalid data in message: Field was not found in JSON object: name.");
        // A request without a message is checked as an empty one.
        refusedOverRest(rest().contentType("application/json").body(Map.of("name", name, "encoding", "JSON"))
                .when().post(base + ":validateMessage"), 400, "INVALID_ARGUMENT",
                "Invalid data in message: Tried to parse invalid JSON..");
        refusedOverRest(rest().contentType("application/json")
                .body(Map.of("name", name, "encoding", "JSON", "message", "!!!"))
                .when().post(base + ":validateMessage"), 400, "INVALID_ARGUMENT",
                "Invalid value at 'message' (TYPE_BYTES), Base64 decoding failed for \"!!!\"");
        refusedOverRest(rest().contentType("application/json")
                .body("{\"name\": \"" + name + "\", \"schema\": {\"type\": \"AVRO\"}, \"encoding\": \"JSON\"}")
                .when().post(base + ":validateMessage"), 400, "INVALID_ARGUMENT",
                "Invalid value (oneof), oneof field 'schema_spec' is already set. Cannot set 'schema'");
    }

    @Test
    void schemaNamedByTheProjectNumberIsFoundOverBothTransports() {
        String project = "pubsub-schema-number";
        String name = "projects/" + project + "/schemas/states";
        String byNumber = "projects/" + ProjectNumbers.of(project) + "/schemas/states";
        String base = "/v1/projects/" + ProjectNumbers.of(project) + "/schemas";
        String message = base64("{\"name\": \"Alaska\"}");
        rest().contentType("application/json").body(Map.of("type", "AVRO", "definition", V1))
                .when().post("/v1/projects/" + project + "/schemas?schemaId=states").then().statusCode(200);

        rest().contentType("application/json")
                .body(Map.of("schema", Map.of("name", byNumber, "type", "AVRO", "definition", V1)))
                .when().post(base + "/states:commit")
                .then().statusCode(200).body("name", startsWith(name + "@"));
        rest().contentType("application/json").body(Map.of("name", byNumber, "encoding", "JSON", "message", message))
                .when().post(base + ":validateMessage").then().statusCode(200);

        assertTrue(schemas.commitSchema(CommitSchemaRequest.newBuilder().setName(byNumber)
                .setSchema(avro(V1).setName(byNumber)).build()).getName().startsWith(name + "@"));
        assertDoesNotThrow(() -> schemas.validateMessage(ValidateMessageRequest.newBuilder()
                .setParent("projects/" + ProjectNumbers.of(project)).setName(byNumber).setEncoding(Encoding.JSON)
                .setMessage(ByteString.copyFromUtf8("{\"name\": \"Alaska\"}")).build()));
    }

    @Test
    void enumIsReadByNameInAnyCaseOrByNumberOverRest() {
        String project = "pubsub-schema-rest-enums";
        String base = "/v1/projects/" + project + "/schemas";

        rest().contentType("application/json").body(Map.of("type", "avro", "definition", V1))
                .when().post(base + "?schemaId=by-lower-name").then().statusCode(200).body("type", equalTo("AVRO"));
        rest().contentType("application/json").body(Map.of("type", 2, "definition", V1))
                .when().post(base + "?schemaId=by-number").then().statusCode(200).body("type", equalTo("AVRO"));
        rest().contentType("application/json").body(Map.of("type", "2", "definition", V1))
                .when().post(base + "?schemaId=by-number-text").then().statusCode(200).body("type", equalTo("AVRO"));
        rest().contentType("application/json").body(Map.of("type", "+2", "definition", V1))
                .when().post(base + "?schemaId=by-signed-text").then().statusCode(200).body("type", equalTo("AVRO"));
        for (String number : List.of("3", "-1", "1000000000", "99999999999999999999")) {
            refusedOverRest(rest().contentType("application/json").body(Map.of("type", number, "definition", V1))
                    .when().post(base + "?schemaId=by-unknown-text"), 400, "INVALID_ARGUMENT",
                    "Invalid value at 'schema.type' (type.googleapis.com/google.pubsub.v1.Schema.Type), \"" + number
                            + "\"");
        }
        // A number the enum does not have reads as unspecified when it is not in a string.
        refusedOverRest(rest().contentType("application/json").body(Map.of("type", 99, "definition", V1))
                .when().post(base + "?schemaId=by-unknown-number"), 400, "INVALID_ARGUMENT",
                "The schema's type must be specified.");
        refusedOverRest(rest().contentType("application/json").body(Map.of("type", "NOPE", "definition", V1))
                .when().post(base + "?schemaId=by-unknown-name"), 400, "INVALID_ARGUMENT",
                "Invalid value at 'schema.type' (type.googleapis.com/google.pubsub.v1.Schema.Type), \"NOPE\"");

        rest().when().get(base + "/by-number?view=1").then().statusCode(200).body("$", not(hasKey("definition")));
        rest().when().get(base + "/by-number?view=basic").then().statusCode(200)
                .body("$", not(hasKey("definition")));
        refusedOverRest(rest().when().get(base + "/by-number?view=3"), 400, "INVALID_ARGUMENT",
                "Invalid value at 'view' (type.googleapis.com/google.pubsub.v1.SchemaView), \"3\"");
        refusedOverRest(rest().when().get(base + "/by-number?view=NOPE"), 400, "INVALID_ARGUMENT",
                "Invalid value at 'view' (type.googleapis.com/google.pubsub.v1.SchemaView), \"NOPE\"");
        refusedOverRest(rest().contentType("application/json")
                .body(Map.of("schema", Map.of("type", "AVRO", "definition", V1), "encoding", "NOPE"))
                .when().post(base + ":validateMessage"), 400, "INVALID_ARGUMENT",
                "Invalid value at 'encoding' (type.googleapis.com/google.pubsub.v1.Encoding), \"NOPE\"");
    }

    @Test
    void bodyThatDoesNotFitASchemaIsRefusedOverRest() {
        String base = "/v1/projects/pubsub-schema-rest-bodies/schemas";

        refusedOverRest(rest().contentType("application/json").body(Map.of("type", "AVRO", "definition", 5))
                .when().post(base + "?schemaId=states"), 400, "INVALID_ARGUMENT",
                "Invalid value at 'schema.definition' (TYPE_STRING), 5");
        refusedOverRest(rest().contentType("application/json")
                .body(Map.of("type", "AVRO", "definition", V1, "bogus", 1))
                .when().post(base + "?schemaId=states"), 400, "INVALID_ARGUMENT",
                "Invalid JSON payload received. Unknown name \"bogus\" at 'schema': Cannot find field.");
        refusedOverRest(rest().contentType("application/json").body(Map.of("type", "AVRO", "definition", V1))
                .when().post(base), 400, "INVALID_ARGUMENT",
                "Invalid resource name given (name=projects/pubsub-schema-rest-bodies/schemas/). Refer to "
                        + "https://cloud.google.com/pubsub/docs/pubsub-basics#resource_names for more information.");
        refusedOverRest(rest().contentType("application/json").body(Map.of())
                .when().post(base + "/states:commit"), 400, "INVALID_ARGUMENT",
                "Invalid resource name given (name=). Refer to "
                        + "https://cloud.google.com/pubsub/docs/pubsub-basics#resource_names for more information.");
    }

    @Test
    void percentEncodedAtSignInThePathDoesNotNameARevisionOverRest() {
        String project = "pubsub-schema-rest-encoded";
        String base = "/v1/projects/" + project + "/schemas";
        String revision = rest().contentType("application/json").body(Map.of("type", "AVRO", "definition", V1))
                .when().post(base + "?schemaId=states").then().statusCode(200).extract().path("revisionId");

        rest().when().get(base + "/states@" + revision).then().statusCode(200);
        refusedOverRest(rest().when().get(base + "/states%40" + revision), 404,
                "NOT_FOUND", "Resource not found (resource=projects/" + project + "/schemas/states%40" + revision
                        + ").");
    }

    @Test
    void policyOfASchemaIsReadSetAndTestedOverGrpcAndRest() {
        String project = "pubsub-schema-policy";
        String name = "projects/" + project + "/schemas/states";
        String member = "serviceAccount:reader@" + project + ".iam.gserviceaccount.com";
        IAMPolicyGrpc.IAMPolicyBlockingStub iam = IAMPolicyGrpc.newBlockingStub(channel)
                .withDeadlineAfter(30, TimeUnit.SECONDS);
        String revision = schemas.createSchema(CreateSchemaRequest.newBuilder().setParent("projects/" + project)
                .setSchemaId("states").setSchema(avro(V1)).build()).getRevisionId();

        Policy fresh = iam.getIamPolicy(GetIamPolicyRequest.newBuilder().setResource(name).build());
        assertEquals("ACAB", fresh.getEtag().toStringUtf8());
        assertEquals(0, fresh.getBindingsCount());
        rest().when().get("/v1/" + name + ":getIamPolicy").then().statusCode(200).body("etag", equalTo("ACAB"));

        String etag = rest().contentType("application/json")
                .body(Map.of("policy", Map.of("bindings", List.of(Map.of(
                        "role", "roles/pubsub.viewer", "members", List.of(member))))))
                .when().post("/v1/" + name + ":setIamPolicy").then().statusCode(200)
                .body("bindings[0].role", equalTo("roles/pubsub.viewer"))
                .body("bindings[0].members", contains(member))
                .body("etag", not(equalTo("ACAB"))).extract().path("etag");
        Policy stored = iam.getIamPolicy(GetIamPolicyRequest.newBuilder().setResource(name).build());
        assertEquals(etag, stored.getEtag().toStringUtf8());
        assertEquals(List.of(member), stored.getBindings(0).getMembersList());

        Policy editor = Policy.newBuilder().setEtag(stored.getEtag()).addBindings(Binding.newBuilder()
                .setRole("roles/pubsub.editor").addMembers(member)).build();
        iam.setIamPolicy(SetIamPolicyRequest.newBuilder().setResource(name).setPolicy(editor).build());
        StatusRuntimeException stale = assertThrows(StatusRuntimeException.class, () -> iam.setIamPolicy(
                SetIamPolicyRequest.newBuilder().setResource(name).setPolicy(editor).build()));
        assertEquals(Status.Code.ABORTED, stale.getStatus().getCode());
        rest().when().get("/v1/" + name + ":getIamPolicy").then().statusCode(200)
                .body("bindings[0].role", equalTo("roles/pubsub.editor"));

        List<String> asked = List.of("pubsub.schemas.get", "pubsub.schemas.commit");
        assertEquals(asked, iam.testIamPermissions(TestIamPermissionsRequest.newBuilder().setResource(name)
                .addAllPermissions(asked).build()).getPermissionsList());
        rest().contentType("application/json").body(Map.of("permissions", asked))
                .when().post("/v1/" + name + ":testIamPermissions").then().statusCode(200)
                .body("permissions", equalTo(asked));

        String missing = "projects/" + project + "/schemas/missing";
        String notFound = "Resource not found (resource=" + missing + ").";
        assertRefused(Status.Code.NOT_FOUND, notFound,
                () -> iam.getIamPolicy(GetIamPolicyRequest.newBuilder().setResource(missing).build()));
        assertRefused(Status.Code.NOT_FOUND, notFound, () -> iam.setIamPolicy(
                SetIamPolicyRequest.newBuilder().setResource(missing).setPolicy(editor).build()));
        refusedOverRest(rest().when().get("/v1/" + missing + ":getIamPolicy"), 404, "NOT_FOUND", notFound);
        refusedOverRest(rest().contentType("application/json").body(Map.of("policy", Map.of()))
                .when().post("/v1/" + missing + ":setIamPolicy"), 404, "NOT_FOUND", notFound);

        String pinned = name + "@" + revision;
        String invalid = "Invalid resource name given (name=" + pinned + "). Refer to "
                + "https://cloud.google.com/pubsub/docs/pubsub-basics#resource_names for more information.";
        assertRefused(Status.Code.INVALID_ARGUMENT, invalid,
                () -> iam.getIamPolicy(GetIamPolicyRequest.newBuilder().setResource(pinned).build()));
        assertRefused(Status.Code.INVALID_ARGUMENT, invalid, () -> iam.setIamPolicy(
                SetIamPolicyRequest.newBuilder().setResource(pinned).setPolicy(editor).build()));
        assertRefused(Status.Code.INVALID_ARGUMENT, invalid, () -> iam.testIamPermissions(
                TestIamPermissionsRequest.newBuilder().setResource(pinned).addAllPermissions(asked).build()));
        refusedOverRest(rest().when().get("/v1/" + pinned + ":getIamPolicy"), 400, "INVALID_ARGUMENT", invalid);
        refusedOverRest(rest().contentType("application/json").body(Map.of("policy", Map.of()))
                .when().post("/v1/" + pinned + ":setIamPolicy"), 400, "INVALID_ARGUMENT", invalid);
        refusedOverRest(rest().contentType("application/json").body(Map.of("permissions", asked))
                .when().post("/v1/" + pinned + ":testIamPermissions"), 400, "INVALID_ARGUMENT", invalid);

        schemas.deleteSchema(DeleteSchemaRequest.newBuilder().setName(name).build());
        assertRefused(Status.Code.NOT_FOUND, "Resource not found (resource=" + name + ").",
                () -> iam.getIamPolicy(GetIamPolicyRequest.newBuilder().setResource(name).build()));
        schemas.createSchema(CreateSchemaRequest.newBuilder().setParent("projects/" + project)
                .setSchemaId("states").setSchema(avro(V1)).build());
        rest().when().get("/v1/" + name + ":getIamPolicy").then().statusCode(200)
                .body("etag", equalTo("ACAB")).body("bindings", anyOf(nullValue(), hasSize(0)));
    }

    /** RestAssured would escape the colon of a custom verb and the at sign of a revision. */
    private static RequestSpecification rest() {
        return given().urlEncodingEnabled(false);
    }

    private static Schema.Builder avro(String definition) {
        return Schema.newBuilder().setType(Schema.Type.AVRO).setDefinition(definition);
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
