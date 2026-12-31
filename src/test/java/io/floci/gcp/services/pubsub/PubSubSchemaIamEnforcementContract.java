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
import com.google.pubsub.v1.RollbackSchemaRequest;
import com.google.pubsub.v1.Schema;
import com.google.pubsub.v1.SchemaServiceGrpc;
import com.google.pubsub.v1.ValidateMessageRequest;
import com.google.pubsub.v1.ValidateSchemaRequest;
import io.floci.gcp.core.common.GcpException;
import io.floci.gcp.core.common.ProjectNumbers;
import io.floci.gcp.core.common.ProjectRegistry;
import io.floci.gcp.services.credentials.CredentialTokenService;
import io.floci.gcp.services.iam.IamService;
import io.floci.gcp.services.iam.model.StoredPolicy;
import io.grpc.Channel;
import io.grpc.ClientInterceptors;
import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import io.grpc.Metadata;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.MetadataUtils;
import io.quarkus.test.common.http.TestHTTPResource;
import io.restassured.response.Response;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

abstract class PubSubSchemaIamEnforcementContract {

    private static final String AVRO = "AVRO";
    private static final String DEFINITION =
            "{\"type\":\"record\",\"name\":\"State\",\"fields\":[{\"name\":\"name\",\"type\":\"string\"}]}";
    private static final String WIDER = "{\"type\":\"record\",\"name\":\"State\",\"fields\":["
            + "{\"name\":\"name\",\"type\":\"string\"},{\"name\":\"capital\",\"type\":\"string\",\"default\":\"\"}]}";

    @Inject
    PubSubSchemaService schemas;
    @Inject
    IamService policies;
    @Inject
    CredentialTokenService tokens;
    @Inject
    ProjectRegistry projects;
    @TestHTTPResource
    URI endpoint;

    String project;
    String member;
    String credential;
    ManagedChannel channel;
    Channel caller;

    abstract boolean enforced();

    @BeforeEach
    void setup() {
        project = "projects/schema-iam-" + UUID.randomUUID().toString().substring(0, 8);
        String email = "reader@" + project.substring("projects/".length()) + ".iam.gserviceaccount.com";
        member = "serviceAccount:" + email;
        credential = "Bearer " + tokens.mintImpersonatedToken(email, Instant.now().plusSeconds(300)).getTokenValue();
        channel = ManagedChannelBuilder.forAddress(endpoint.getHost(), endpoint.getPort()).usePlaintext().build();
        Metadata headers = new Metadata();
        headers.put(Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER), credential);
        caller = ClientInterceptors.intercept(channel, MetadataUtils.newAttachHeadersInterceptor(headers));
    }

    @AfterEach
    void closeChannel() throws InterruptedException {
        channel.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
    }

    @Test
    void aViewerOfOneSchemaReadsItAndChangesNothing() {
        String granted = create("granted");
        String sibling = create("sibling");
        String first = schemas.get(granted).revisionId();
        grant(granted, "roles/pubsub.viewer", null);
        SchemaServiceGrpc.SchemaServiceBlockingStub stub = stub();

        assertEquals(first, stub.getSchema(GetSchemaRequest.newBuilder().setName(granted).build()).getRevisionId());
        assertEquals(1, stub.listSchemaRevisions(ListSchemaRevisionsRequest.newBuilder().setName(granted).build())
                .getSchemasCount());
        rest().get("/v1/" + granted).then().statusCode(200).body("revisionId", equalTo(first));
        rest().get("/v1/" + granted + ":listRevisions").then().statusCode(200);

        CommitSchemaRequest commit = CommitSchemaRequest.newBuilder().setName(granted)
                .setSchema(Schema.newBuilder().setName(granted).setType(Schema.Type.AVRO).setDefinition(WIDER)).build();
        RollbackSchemaRequest rollback = RollbackSchemaRequest.newBuilder().setName(granted).setRevisionId(first).build();
        if (enforced()) {
            assertDenied(() -> stub.commitSchema(commit));
            assertDenied(() -> stub.rollbackSchema(rollback));
            assertDenied(() -> stub.deleteSchemaRevision(DeleteSchemaRevisionRequest.newBuilder()
                    .setName(granted + "@" + first).build()));
            assertDenied(() -> stub.deleteSchema(DeleteSchemaRequest.newBuilder().setName(granted).build()));
            assertDenied(() -> stub.getSchema(GetSchemaRequest.newBuilder().setName(sibling).build()));
            assertDenied(() -> stub.listSchemaRevisions(ListSchemaRevisionsRequest.newBuilder().setName(sibling).build()));
            restDenied(rest().body(Map.of("schema", Map.of("type", AVRO, "definition", WIDER)))
                    .post("/v1/" + granted + ":commit"));
            restDenied(rest().body(Map.of("revisionId", first)).post("/v1/" + granted + ":rollback"));
            restDenied(rest().delete("/v1/" + granted + "@" + first + ":deleteRevision"));
            restDenied(rest().delete("/v1/" + granted));
            restDenied(rest().get("/v1/" + sibling));
            restDenied(rest().get("/v1/" + sibling + ":listRevisions"));
            assertEquals(List.of(first), schemas.listRevisions(granted).stream()
                    .map(PubSubSchemaService.Revision::revisionId).toList());
        } else {
            String second = stub.commitSchema(commit).getRevisionId();
            stub.rollbackSchema(rollback);
            stub.deleteSchemaRevision(DeleteSchemaRevisionRequest.newBuilder().setName(granted + "@" + second).build());
            stub.getSchema(GetSchemaRequest.newBuilder().setName(sibling).build());
            rest().delete("/v1/" + sibling).then().statusCode(200);
            stub.deleteSchema(DeleteSchemaRequest.newBuilder().setName(granted).build());
        }
    }

    @Test
    void aRevisionIsReadAndDeletedWithThePermissionsOfItsSchema() {
        String schema = create("pinned");
        String first = schemas.get(schema).revisionId();
        String second = schemas.commit(schema, schema, AVRO, WIDER).revisionId();
        grant(schema, "roles/pubsub.viewer", null);
        SchemaServiceGrpc.SchemaServiceBlockingStub stub = stub();

        assertEquals(first, stub.getSchema(GetSchemaRequest.newBuilder().setName(schema + "@" + first).build())
                .getRevisionId());
        rest().get("/v1/" + schema + "@" + first).then().statusCode(200).body("revisionId", equalTo(first));
        if (enforced()) {
            assertDenied(() -> stub.deleteSchemaRevision(DeleteSchemaRevisionRequest.newBuilder()
                    .setName(schema + "@" + first).build()));
            restDenied(rest().delete("/v1/" + schema + "@" + first + ":deleteRevision"));
            assertEquals(2, schemas.listRevisions(schema).size());
        }
        grant(schema, "roles/pubsub.editor", null);
        stub.deleteSchemaRevision(DeleteSchemaRevisionRequest.newBuilder().setName(schema + "@" + first).build());
        assertEquals(List.of(second), schemas.listRevisions(schema).stream()
                .map(PubSubSchemaService.Revision::revisionId).toList());
    }

    @Test
    void createListAndValidateAreDecidedOnTheProject() {
        String existing = create("existing");
        grant(existing, "roles/pubsub.admin", null);
        SchemaServiceGrpc.SchemaServiceBlockingStub stub = stub();
        Schema schema = Schema.newBuilder().setType(Schema.Type.AVRO).setDefinition(DEFINITION).build();
        CreateSchemaRequest create = CreateSchemaRequest.newBuilder().setParent(project).setSchemaId("by-grpc")
                .setSchema(schema).build();
        ListSchemasRequest list = ListSchemasRequest.newBuilder().setParent(project).build();
        ValidateSchemaRequest validate = ValidateSchemaRequest.newBuilder().setParent(project).setSchema(schema).build();
        ValidateMessageRequest validateMessage = ValidateMessageRequest.newBuilder().setParent(project)
                .setSchema(schema).setEncoding(Encoding.JSON)
                .setMessage(ByteString.copyFromUtf8("{\"name\":\"Alaska\"}")).build();
        Map<String, Object> restSchema = Map.of("type", AVRO, "definition", DEFINITION);

        if (enforced()) {
            // A grant on one schema says nothing about its project.
            assertDenied(() -> stub.createSchema(create));
            assertDenied(() -> stub.listSchemas(list));
            assertDenied(() -> stub.validateSchema(validate));
            assertDenied(() -> stub.validateMessage(validateMessage));
            restDenied(rest().body(restSchema).post("/v1/" + project + "/schemas?schemaId=by-rest"));
            restDenied(rest().get("/v1/" + project + "/schemas"));
            restDenied(rest().body(Map.of("schema", restSchema)).post("/v1/" + project + "/schemas:validate"));
            restDenied(rest().body(Map.of("schema", restSchema, "encoding", "JSON", "message", "e30="))
                    .post("/v1/" + project + "/schemas:validateMessage"));
            assertThrows(GcpException.class, () -> schemas.get(project + "/schemas/by-grpc"));
            assertThrows(GcpException.class, () -> schemas.get(project + "/schemas/by-rest"));
        }

        grant(project, "roles/pubsub.viewer", null);
        assertEquals(1, stub.listSchemas(list).getSchemasCount());
        stub.validateSchema(validate);
        stub.validateMessage(validateMessage);
        rest().get("/v1/" + project + "/schemas").then().statusCode(200);
        rest().body(Map.of("schema", restSchema)).post("/v1/" + project + "/schemas:validate")
                .then().statusCode(200);
        if (enforced()) {
            assertDenied(() -> stub.createSchema(create));
            restDenied(rest().body(restSchema).post("/v1/" + project + "/schemas?schemaId=by-rest"));
            assertThrows(GcpException.class, () -> schemas.get(project + "/schemas/by-grpc"));
        }

        grant(project, "roles/pubsub.editor", null);
        stub.createSchema(create);
        rest().body(restSchema).post("/v1/" + project + "/schemas?schemaId=by-rest").then().statusCode(200);
        schemas.get(project + "/schemas/by-grpc");
        schemas.get(project + "/schemas/by-rest");
    }

    @Test
    void aConditionOnTheProjectPolicyLimitsTheGrantToOneSchema() {
        String allowed = create("allowed");
        String excluded = create("excluded");
        grant(project, "roles/pubsub.editor", "resource.name == '" + allowed + "'");
        SchemaServiceGrpc.SchemaServiceBlockingStub stub = stub();

        stub.getSchema(GetSchemaRequest.newBuilder().setName(allowed).build());
        rest().get("/v1/" + allowed).then().statusCode(200);
        stub.commitSchema(commit(allowed));
        if (enforced()) {
            assertDenied(() -> stub.getSchema(GetSchemaRequest.newBuilder().setName(excluded).build()));
            assertDenied(() -> stub.commitSchema(commit(excluded)));
            restDenied(rest().get("/v1/" + excluded));
            restDenied(rest().delete("/v1/" + excluded));
            assertEquals(1, schemas.listRevisions(excluded).size());
        } else {
            stub.commitSchema(commit(excluded));
        }
    }

    @Test
    void aCommitNeedsThePermissionOnTheSchemaItChanges() {
        String granted = create("commit-granted");
        String other = create("commit-other");
        grant(granted, "roles/pubsub.editor", null);
        SchemaServiceGrpc.SchemaServiceBlockingStub stub = stub();
        CommitSchemaRequest commit = commit(other).toBuilder().setName(granted).build();
        Map<String, Object> body = Map.of("schema", Map.of("name", other, "type", AVRO, "definition", WIDER));

        if (enforced()) {
            assertDenied(() -> stub.commitSchema(commit));
            restDenied(rest().body(body).post("/v1/" + granted + ":commit"));
            assertEquals(1, schemas.listRevisions(other).size());
        } else {
            stub.commitSchema(commit);
            rest().body(body).post("/v1/" + granted + ":commit").then().statusCode(200);
            assertEquals(3, schemas.listRevisions(other).size());
        }
        assertEquals(1, schemas.listRevisions(granted).size());
    }

    @Test
    void aCommitThatNamesTheProjectByNumberIsDecidedOnTheSameSchema() {
        String granted = create("commit-by-number");
        grant(granted, "roles/pubsub.editor", null);
        String id = project.substring("projects/".length());
        projects.observe(id);
        String byNumber = "projects/" + ProjectNumbers.of(id) + "/schemas/commit-by-number";

        stub().commitSchema(commit(byNumber));
        rest().body(Map.of("schema", Map.of("name", byNumber, "type", AVRO, "definition", WIDER)))
                .post("/v1/" + byNumber + ":commit").then().statusCode(200);

        assertEquals(3, schemas.listRevisions(granted).size());
    }

    @Test
    void aCommitWithoutAUsableSchemaNameIsRefusedForTheName() {
        String granted = create("commit-no-name");
        grant(granted, "roles/pubsub.editor", null);

        StatusRuntimeException refused = assertThrows(StatusRuntimeException.class, () -> stub().commitSchema(
                CommitSchemaRequest.newBuilder().setName(granted).setSchema(
                        Schema.newBuilder().setType(Schema.Type.AVRO).setDefinition(WIDER)).build()));
        assertEquals(Status.Code.INVALID_ARGUMENT, refused.getStatus().getCode());
        rest().body(Map.of("schema", Map.of("name", "nope", "type", AVRO, "definition", WIDER)))
                .post("/v1/" + granted + ":commit").then().statusCode(400);
    }

    @Test
    void aConditionOnTheResourceTypeMatchesASchema() {
        String schema = create("typed");
        grant(project, "roles/pubsub.viewer", "resource.type == 'pubsub.googleapis.com/Schema'");
        SchemaServiceGrpc.SchemaServiceBlockingStub stub = stub();

        stub.getSchema(GetSchemaRequest.newBuilder().setName(schema).build());
        if (enforced()) {
            // The list is decided on the project, which is no schema.
            assertDenied(() -> stub.listSchemas(ListSchemasRequest.newBuilder().setParent(project).build()));
        }
    }

    @Test
    void aGrantInOneProjectGivesNothingInAnother() {
        String other = "projects/schema-iam-other-" + UUID.randomUUID().toString().substring(0, 8);
        String theirs = other + "/schemas/theirs";
        schemas.create(other, "theirs", AVRO, DEFINITION);
        grant(project, "roles/pubsub.admin", null);
        SchemaServiceGrpc.SchemaServiceBlockingStub stub = stub();

        stub.listSchemas(ListSchemasRequest.newBuilder().setParent(project).build());
        if (enforced()) {
            assertDenied(() -> stub.getSchema(GetSchemaRequest.newBuilder().setName(theirs).build()));
            assertDenied(() -> stub.listSchemas(ListSchemasRequest.newBuilder().setParent(other).build()));
            assertDenied(() -> stub.deleteSchema(DeleteSchemaRequest.newBuilder().setName(theirs).build()));
            restDenied(rest().get("/v1/" + theirs));
            restDenied(rest().delete("/v1/" + theirs));
            schemas.get(theirs);
        } else {
            stub.getSchema(GetSchemaRequest.newBuilder().setName(theirs).build());
        }
    }

    @Test
    void aSchemaOfADomainScopedProjectIsCheckedLikeOthers() {
        String domainProject = "projects/example.com:schema-iam-" + UUID.randomUUID().toString().substring(0, 8);
        String granted = domainProject + "/schemas/granted";
        String sibling = domainProject + "/schemas/sibling";
        schemas.create(domainProject, "granted", AVRO, DEFINITION);
        schemas.create(domainProject, "sibling", AVRO, DEFINITION);
        grant(granted, "roles/pubsub.editor", null);
        SchemaServiceGrpc.SchemaServiceBlockingStub stub = stub();

        stub.getSchema(GetSchemaRequest.newBuilder().setName(granted).build());
        rest().get("/v1/" + granted).then().statusCode(200);
        rest().get("/v1/" + granted + ":getIamPolicy").then().statusCode(200)
                .body("bindings[0].role", equalTo("roles/pubsub.editor"));
        if (enforced()) {
            assertDenied(() -> stub.getSchema(GetSchemaRequest.newBuilder().setName(sibling).build()));
            restDenied(rest().get("/v1/" + sibling));
            restDenied(rest().get("/v1/" + domainProject + "/schemas"));
        }
    }

    @Test
    void anEncodedRevisionMarkInAPathIsCheckedOnTheSchemaItNames() {
        String plain = create("marked");
        String encoded = create("marked%40a1b2c3d4");
        grant(plain, "roles/pubsub.editor", null);

        if (enforced()) {
            restDenied(rest().get("/v1/" + encoded));
            restDenied(rest().get("/v1/" + encoded + ":getIamPolicy"));
            restDenied(rest().delete("/v1/" + encoded));
            schemas.get(encoded);
        }
        schemas.delete(plain);
        create("marked");
        grant(encoded, "roles/pubsub.editor", null);
        rest().get("/v1/" + encoded).then().statusCode(200).body("name", equalTo(encoded));
        rest().delete("/v1/" + encoded).then().statusCode(200);
        schemas.get(plain);
        assertThrows(GcpException.class, () -> schemas.get(encoded));
    }

    @Test
    void thePolicyMethodsRefuseTheSchemaCollectionAsAName() {
        IAMPolicyGrpc.IAMPolicyBlockingStub iam = IAMPolicyGrpc.newBlockingStub(caller)
                .withDeadlineAfter(5, TimeUnit.SECONDS);
        for (String name : List.of(project + "/schemas", project + "/schemas/")) {
            assertInvalidName(name, () -> iam.getIamPolicy(GetIamPolicyRequest.newBuilder().setResource(name).build()));
            assertInvalidName(name, () -> iam.setIamPolicy(SetIamPolicyRequest.newBuilder().setResource(name).build()));
            assertInvalidName(name, () -> iam.testIamPermissions(TestIamPermissionsRequest.newBuilder()
                    .setResource(name).addPermissions("pubsub.schemas.get").build()));
        }
    }

    private static void assertInvalidName(String name, Runnable call) {
        StatusRuntimeException refused = assertThrows(StatusRuntimeException.class, call::run);
        assertEquals(Status.Code.INVALID_ARGUMENT, refused.getStatus().getCode(), refused.getMessage());
        assertTrue(refused.getStatus().getDescription().startsWith("Invalid resource name given (name=" + name + ")"),
                refused.getStatus().getDescription());
    }

    @Test
    void anEditorReadsThePolicyOfASchemaAndOnlyAnAdminWritesIt() {
        String schema = create("policy");
        IAMPolicyGrpc.IAMPolicyBlockingStub iam = IAMPolicyGrpc.newBlockingStub(caller)
                .withDeadlineAfter(5, TimeUnit.SECONDS);
        Policy wanted = Policy.newBuilder().addBindings(Binding.newBuilder()
                .setRole("roles/pubsub.admin").addMembers(member)).build();
        Map<String, Object> restWanted = Map.of("policy", Map.of("bindings", List.of(Map.of(
                "role", "roles/pubsub.admin", "members", List.of(member)))));

        grant(schema, "roles/pubsub.viewer", null);
        if (enforced()) {
            assertDenied(() -> iam.getIamPolicy(GetIamPolicyRequest.newBuilder().setResource(schema).build()));
            restDenied(rest().get("/v1/" + schema + ":getIamPolicy"));
        }

        grant(schema, "roles/pubsub.editor", null);
        assertEquals("roles/pubsub.editor", iam.getIamPolicy(GetIamPolicyRequest.newBuilder()
                .setResource(schema).build()).getBindings(0).getRole());
        rest().get("/v1/" + schema + ":getIamPolicy").then().statusCode(200)
                .body("bindings[0].role", equalTo("roles/pubsub.editor"));
        if (enforced()) {
            // An editor must not be able to make itself an admin.
            assertDenied(() -> iam.setIamPolicy(SetIamPolicyRequest.newBuilder().setResource(schema)
                    .setPolicy(wanted).build()));
            restDenied(rest().body(restWanted).post("/v1/" + schema + ":setIamPolicy"));
            assertEquals("roles/pubsub.editor", policies.getPolicy(schema).getBindings().getFirst().get("role"));
        }

        grant(schema, "roles/pubsub.admin", null);
        iam.setIamPolicy(SetIamPolicyRequest.newBuilder().setResource(schema).setPolicy(wanted).build());
        rest().body(restWanted).post("/v1/" + schema + ":setIamPolicy").then().statusCode(200)
                .body("bindings[0].role", equalTo("roles/pubsub.admin"));
    }

    @Test
    void testIamPermissionsAnswersWithWhatTheCallerHoldsOnTheSchema() {
        String schema = create("tested");
        grant(schema, "roles/pubsub.viewer", null);
        List<String> asked = List.of("pubsub.schemas.get", "pubsub.schemas.commit", "pubsub.schemas.listRevisions",
                "pubsub.schemas.attach");
        List<String> held = enforced() ? List.of("pubsub.schemas.get", "pubsub.schemas.listRevisions") : asked;

        assertEquals(held, IAMPolicyGrpc.newBlockingStub(caller).withDeadlineAfter(5, TimeUnit.SECONDS)
                .testIamPermissions(TestIamPermissionsRequest.newBuilder().setResource(schema)
                        .addAllPermissions(asked).build()).getPermissionsList());
        rest().body(Map.of("permissions", asked)).post("/v1/" + schema + ":testIamPermissions")
                .then().statusCode(200).body("permissions", equalTo(held));
    }

    @Test
    void aPolicyMethodRefusesANameWithARevisionWhateverTheCallerHolds() {
        String schema = create("named");
        String pinned = schema + "@" + schemas.get(schema).revisionId();
        IAMPolicyGrpc.IAMPolicyBlockingStub iam = IAMPolicyGrpc.newBlockingStub(caller)
                .withDeadlineAfter(5, TimeUnit.SECONDS);

        StatusRuntimeException refused = assertThrows(StatusRuntimeException.class,
                () -> iam.getIamPolicy(GetIamPolicyRequest.newBuilder().setResource(pinned).build()));
        assertEquals(Status.Code.INVALID_ARGUMENT, refused.getStatus().getCode());
        assertTrue(refused.getStatus().getDescription().startsWith("Invalid resource name given (name=" + pinned),
                refused.getStatus().getDescription());
        rest().get("/v1/" + pinned + ":getIamPolicy").then().statusCode(400)
                .body("error.status", equalTo("INVALID_ARGUMENT"));
        rest().body(Map.of("policy", Map.of())).post("/v1/" + pinned + ":setIamPolicy").then().statusCode(400)
                .body("error.status", equalTo("INVALID_ARGUMENT"));
    }

    @Test
    void aSchemaMadeAgainDoesNotInheritTheGrantsOfTheDeletedOne() {
        String schema = create("reused");
        grant(schema, "roles/pubsub.viewer", null);
        SchemaServiceGrpc.SchemaServiceBlockingStub stub = stub();
        stub.getSchema(GetSchemaRequest.newBuilder().setName(schema).build());

        schemas.delete(schema);
        create("reused");

        if (enforced()) {
            assertDenied(() -> stub.getSchema(GetSchemaRequest.newBuilder().setName(schema).build()));
            restDenied(rest().get("/v1/" + schema));
        } else {
            stub.getSchema(GetSchemaRequest.newBuilder().setName(schema).build());
        }
    }

    private String create(String id) {
        schemas.create(project, id, AVRO, DEFINITION);
        return project + "/schemas/" + id;
    }

    private static CommitSchemaRequest commit(String schema) {
        return CommitSchemaRequest.newBuilder().setName(schema)
                .setSchema(Schema.newBuilder().setName(schema).setType(Schema.Type.AVRO).setDefinition(WIDER)).build();
    }

    private SchemaServiceGrpc.SchemaServiceBlockingStub stub() {
        return SchemaServiceGrpc.newBlockingStub(caller).withDeadlineAfter(5, TimeUnit.SECONDS);
    }

    private RequestSpecification rest() {
        return given().urlEncodingEnabled(false).header("Authorization", credential).contentType("application/json");
    }

    private static void assertDenied(Runnable call) {
        StatusRuntimeException denied = assertThrows(StatusRuntimeException.class, call::run);
        assertEquals(Status.Code.PERMISSION_DENIED, denied.getStatus().getCode(), denied.getStatus().getDescription());
    }

    private static void restDenied(Response response) {
        response.then().statusCode(403).body("error.status", equalTo("PERMISSION_DENIED"));
    }

    private void grant(String resource, String role, String expression) {
        StoredPolicy policy = new StoredPolicy();
        if (expression == null) {
            policy.setBindings(List.of(Map.of("role", role, "members", List.of(member))));
        } else {
            policy.setVersion(3);
            policy.setBindings(List.of(Map.of("role", role, "members", List.of(member),
                    "condition", Map.of("title", "scope", "expression", expression))));
        }
        policies.setPolicy(resource, policy);
    }
}
