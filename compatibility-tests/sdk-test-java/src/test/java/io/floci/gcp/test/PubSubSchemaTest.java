package io.floci.gcp.test;

import com.google.api.client.googleapis.json.GoogleJsonResponseException;
import com.google.api.client.http.javanet.NetHttpTransport;
import com.google.api.client.json.gson.GsonFactory;
import com.google.api.gax.core.NoCredentialsProvider;
import com.google.api.gax.grpc.GrpcTransportChannel;
import com.google.api.gax.rpc.AlreadyExistsException;
import com.google.api.gax.rpc.FailedPreconditionException;
import com.google.api.gax.rpc.FixedTransportChannelProvider;
import com.google.api.gax.rpc.InvalidArgumentException;
import com.google.api.gax.rpc.NotFoundException;
import com.google.api.services.pubsub.Pubsub;
import com.google.cloud.pubsub.v1.SchemaServiceClient;
import com.google.cloud.pubsub.v1.SchemaServiceSettings;
import com.google.iam.v1.Binding;
import com.google.iam.v1.GetIamPolicyRequest;
import com.google.iam.v1.Policy;
import com.google.iam.v1.SetIamPolicyRequest;
import com.google.iam.v1.TestIamPermissionsRequest;
import com.google.protobuf.ByteString;
import com.google.pubsub.v1.CommitSchemaRequest;
import com.google.pubsub.v1.DeleteSchemaRevisionRequest;
import com.google.pubsub.v1.Encoding;
import com.google.pubsub.v1.GetSchemaRequest;
import com.google.pubsub.v1.ListSchemaRevisionsRequest;
import com.google.pubsub.v1.ListSchemasRequest;
import com.google.pubsub.v1.ProjectName;
import com.google.pubsub.v1.RollbackSchemaRequest;
import com.google.pubsub.v1.Schema;
import com.google.pubsub.v1.SchemaName;
import com.google.pubsub.v1.SchemaView;
import com.google.pubsub.v1.ValidateMessageRequest;
import com.google.pubsub.v1.ValidateSchemaRequest;
import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PubSubSchemaTest {

    private static final String PROJECT_ID = TestFixtures.projectId();
    private static final String STATE = """
            {"type": "record", "name": "State", "namespace": "utilities", "fields": [
              {"name": "name", "type": "string"}, {"name": "post_abbr", "type": "string"}]}""";
    private static final String STATE_WITH_POPULATION = """
            {"type": "record", "name": "State", "namespace": "utilities", "fields": [
              {"name": "name", "type": "string"}, {"name": "post_abbr", "type": "string"},
              {"name": "population", "type": "long", "default": 0}]}""";
    private static final String STATE_WITH_CAPITAL = """
            {"type": "record", "name": "State", "namespace": "utilities", "fields": [
              {"name": "name", "type": "string"}, {"name": "post_abbr", "type": "string"},
              {"name": "capital", "type": "string"}]}""";
    private static final String ALASKA = "{\"name\": \"Alaska\", \"post_abbr\": \"AK\"}";
    // "Alaska" then "AK" in Avro binary, each after its length.
    private static final byte[] ALASKA_BINARY = {12, 'A', 'l', 'a', 's', 'k', 'a', 4, 'A', 'K'};

    private static ManagedChannel channel;
    private static SchemaServiceClient schemas;

    private final List<SchemaName> used = new ArrayList<>();

    @BeforeAll
    static void setUp() throws IOException {
        String emulatorHost = System.getenv().getOrDefault("PUBSUB_EMULATOR_HOST", "localhost:4588");
        channel = ManagedChannelBuilder.forTarget(emulatorHost).usePlaintext().build();
        schemas = SchemaServiceClient.create(SchemaServiceSettings.newBuilder()
                .setTransportChannelProvider(FixedTransportChannelProvider.create(GrpcTransportChannel.create(channel)))
                .setCredentialsProvider(NoCredentialsProvider.create())
                .build());
    }

    @AfterAll
    static void tearDown() throws Exception {
        if (schemas != null) {
            schemas.close();
        }
        if (channel != null) {
            channel.shutdownNow();
            channel.awaitTermination(5, TimeUnit.SECONDS);
        }
    }

    @AfterEach
    void deleteSchemas() {
        for (SchemaName name : used) {
            try {
                schemas.deleteSchema(name);
            } catch (NotFoundException expected) {
                // The test deleted it, or did not get to create it.
            }
        }
    }

    @Test
    void schemaIsCreatedReadListedAndDeleted() {
        SchemaName name = uniqueSchema("schema-crud");

        Schema created = schemas.createSchema(ProjectName.of(PROJECT_ID), avro(STATE).build(), name.getSchema());

        assertThat(created.getName()).isEqualTo(name.toString());
        assertThat(created.getType()).isEqualTo(Schema.Type.AVRO);
        assertThat(created.getDefinition()).isEqualTo(STATE);
        assertThat(created.getRevisionId()).matches("[0-9a-f]{8}");
        assertThat(created.hasRevisionCreateTime()).isTrue();
        assertThat(schemas.getSchema(name)).isEqualTo(created);
        assertThat(schemas.getSchema(GetSchemaRequest.newBuilder().setName(name.toString())
                .setView(SchemaView.BASIC).build())).isEqualTo(created.toBuilder().clearDefinition().build());
        assertThat(listed(SchemaView.SCHEMA_VIEW_UNSPECIFIED))
                .contains(created.toBuilder().clearDefinition().build());
        assertThat(listed(SchemaView.FULL)).contains(created);
        assertThatThrownBy(() -> schemas.createSchema(ProjectName.of(PROJECT_ID), avro(STATE).build(),
                name.getSchema())).isInstanceOf(AlreadyExistsException.class);

        schemas.deleteSchema(name);

        assertThatThrownBy(() -> schemas.getSchema(name)).isInstanceOf(NotFoundException.class);
        assertThat(listed(SchemaView.SCHEMA_VIEW_UNSPECIFIED)).extracting(Schema::getName)
                .doesNotContain(name.toString());
    }

    @Test
    void revisionsAreCommittedListedRolledBackAndDeleted() {
        SchemaName name = uniqueSchema("schema-revisions");
        Schema first = schemas.createSchema(ProjectName.of(PROJECT_ID), avro(STATE).build(), name.getSchema());

        Schema second = schemas.commitSchema(CommitSchemaRequest.newBuilder().setName(name.toString())
                .setSchema(avro(STATE_WITH_POPULATION).setName(name.toString())).build());

        assertThat(second.getName()).isEqualTo(name + "@" + second.getRevisionId());
        assertThat(second.getRevisionId()).isNotEqualTo(first.getRevisionId());
        assertThat(schemas.getSchema(name).getDefinition()).isEqualTo(STATE_WITH_POPULATION);
        assertThat(schemas.getSchema(name + "@" + first.getRevisionId()).getDefinition()).isEqualTo(STATE);
        assertThat(revisionIds(name)).containsExactly(second.getRevisionId(), first.getRevisionId());
        assertThatThrownBy(() -> schemas.commitSchema(CommitSchemaRequest.newBuilder().setName(name.toString())
                .setSchema(avro(STATE_WITH_CAPITAL).setName(name.toString())).build()))
                .isInstanceOf(FailedPreconditionException.class)
                .hasMessageContaining("Presence of non-optional field capital is inconsistent.");

        Schema third = schemas.rollbackSchema(RollbackSchemaRequest.newBuilder().setName(name.toString())
                .setRevisionId(first.getRevisionId()).build());

        assertThat(third.getDefinition()).isEqualTo(STATE);
        assertThat(revisionIds(name))
                .containsExactly(third.getRevisionId(), second.getRevisionId(), first.getRevisionId());

        Schema deleted = schemas.deleteSchemaRevision(DeleteSchemaRevisionRequest.newBuilder()
                .setName(name + "@" + third.getRevisionId()).build());

        assertThat(deleted.getRevisionId()).isEqualTo(third.getRevisionId());
        assertThat(revisionIds(name)).containsExactly(second.getRevisionId(), first.getRevisionId());
        assertThat(schemas.getSchema(name).getRevisionId()).isEqualTo(second.getRevisionId());
    }

    @Test
    void schemaAndMessagesAreValidated() {
        SchemaName name = uniqueSchema("schema-validate");
        String parent = ProjectName.of(PROJECT_ID).toString();
        schemas.createSchema(ProjectName.of(PROJECT_ID), avro(STATE).build(), name.getSchema());

        schemas.validateSchema(ValidateSchemaRequest.newBuilder().setParent(parent).setSchema(avro(STATE)).build());
        assertThatThrownBy(() -> schemas.validateSchema(ValidateSchemaRequest.newBuilder().setParent(parent)
                .setSchema(avro("{\"type\": \"record\", \"name\": \"State\"")).build()))
                .isInstanceOf(InvalidArgumentException.class)
                .hasMessageContaining("AVRO schema definition is not valid: Tried to parse invalid JSON.");

        schemas.validateMessage(ValidateMessageRequest.newBuilder().setParent(parent).setName(name.toString())
                .setEncoding(Encoding.JSON).setMessage(ByteString.copyFromUtf8(ALASKA)).build());
        schemas.validateMessage(ValidateMessageRequest.newBuilder().setParent(parent).setName(name.toString())
                .setEncoding(Encoding.BINARY).setMessage(ByteString.copyFrom(ALASKA_BINARY)).build());
        schemas.validateMessage(ValidateMessageRequest.newBuilder().setParent(parent).setSchema(avro(STATE))
                .setEncoding(Encoding.JSON).setMessage(ByteString.copyFromUtf8(ALASKA)).build());
        assertThatThrownBy(() -> schemas.validateMessage(ValidateMessageRequest.newBuilder().setParent(parent)
                .setName(name.toString()).setEncoding(Encoding.JSON)
                .setMessage(ByteString.copyFromUtf8("{\"name\": \"Alaska\"}")).build()))
                .isInstanceOf(InvalidArgumentException.class)
                .hasMessageContaining("Invalid data in message: Field was not found in JSON object: post_abbr.");
        assertThatThrownBy(() -> schemas.validateMessage(ValidateMessageRequest.newBuilder().setParent(parent)
                .setName(name.toString()).setEncoding(Encoding.BINARY)
                .setMessage(ByteString.copyFromUtf8(ALASKA)).build()))
                .isInstanceOf(InvalidArgumentException.class)
                .hasMessageContaining("Invalid data in message:");
    }

    @Test
    void schemaIdThatPubSubDoesNotAllowIsRefused() {
        SchemaName bad = SchemaName.of(PROJECT_ID, TestFixtures.uniqueName("Google-schema"));
        try {
            assertThatThrownBy(() -> schemas.createSchema(ProjectName.of(PROJECT_ID), avro(STATE).build(),
                    bad.getSchema()))
                    .isInstanceOf(InvalidArgumentException.class).hasMessageContaining("Invalid resource name given");
            assertThatThrownBy(() -> schemas.getSchema(bad))
                    .isInstanceOf(InvalidArgumentException.class).hasMessageContaining("Invalid resource name given");
        } finally {
            try {
                schemas.deleteSchema(bad);
            } catch (InvalidArgumentException expected) {
                // Only there when the create was not refused.
            }
        }
    }

    @Test
    void schemaWrittenOverGrpcReadsBackOverRestAndTheOtherWay() throws IOException {
        Pubsub rest = new Pubsub.Builder(new NetHttpTransport(), GsonFactory.getDefaultInstance(), null)
                .setRootUrl(TestFixtures.endpoint() + "/").setApplicationName("pubsub-schema-rest").build();
        String parent = ProjectName.of(PROJECT_ID).toString();
        SchemaName name = uniqueSchema("schema-rest");

        // The REST model types are qualified: they share their names with the imported gRPC ones.
        com.google.api.services.pubsub.model.Schema created = rest.projects().schemas()
                .create(parent, new com.google.api.services.pubsub.model.Schema().setType("AVRO").setDefinition(STATE))
                .setSchemaId(name.getSchema()).execute();

        Schema overGrpc = schemas.getSchema(name);
        assertThat(created.getName()).isEqualTo(name.toString());
        assertThat(created.getRevisionId()).isEqualTo(overGrpc.getRevisionId());
        assertThat(overGrpc.getDefinition()).isEqualTo(STATE);

        Schema second = schemas.commitSchema(CommitSchemaRequest.newBuilder().setName(name.toString())
                .setSchema(avro(STATE_WITH_POPULATION).setName(name.toString())).build());

        assertThat(rest.projects().schemas().get(name.toString()).execute().getDefinition())
                .isEqualTo(STATE_WITH_POPULATION);
        assertThat(rest.projects().schemas().listRevisions(name.toString()).execute().getSchemas())
                .extracting(com.google.api.services.pubsub.model.Schema::getRevisionId)
                .containsExactly(second.getRevisionId(), created.getRevisionId());
        // The message has no population, so it fits the first revision only.
        assertThat(rest.projects().schemas().validateMessage(parent,
                new com.google.api.services.pubsub.model.ValidateMessageRequest()
                        .setName(name + "@" + created.getRevisionId()).setEncoding("JSON")
                        .setMessage(Base64.getEncoder().encodeToString(ALASKA.getBytes(UTF_8))))
                .execute()).isEmpty();

        rest.projects().schemas().delete(name.toString()).execute();

        assertThatThrownBy(() -> schemas.getSchema(name)).isInstanceOf(NotFoundException.class);
    }

    @Test
    void policyOfASchemaIsSetAndReadOverGrpcAndRest() throws IOException {
        Pubsub rest = new Pubsub.Builder(new NetHttpTransport(), GsonFactory.getDefaultInstance(), null)
                .setRootUrl(TestFixtures.endpoint() + "/").setApplicationName("pubsub-schema-policy").build();
        SchemaName name = uniqueSchema("schema-policy");
        String member = "serviceAccount:schema-reader@" + PROJECT_ID + ".iam.gserviceaccount.com";
        GetIamPolicyRequest read = GetIamPolicyRequest.newBuilder().setResource(name.toString()).build();
        schemas.createSchema(ProjectName.of(PROJECT_ID), avro(STATE).build(), name.getSchema());

        Policy fresh = schemas.getIamPolicy(read);
        assertThat(fresh.getBindingsList()).isEmpty();

        Policy written = schemas.setIamPolicy(SetIamPolicyRequest.newBuilder().setResource(name.toString())
                .setPolicy(fresh.toBuilder().addBindings(Binding.newBuilder()
                        .setRole("roles/pubsub.viewer").addMembers(member))).build());
        assertThat(written.getBindings(0).getRole()).isEqualTo("roles/pubsub.viewer");

        // The REST model types are qualified: they share their names with the imported gRPC ones.
        com.google.api.services.pubsub.model.Policy overRest =
                rest.projects().schemas().getIamPolicy(name.toString()).execute();
        assertThat(overRest.getBindings()).singleElement().satisfies(binding -> {
            assertThat(binding.getRole()).isEqualTo("roles/pubsub.viewer");
            assertThat(binding.getMembers()).containsExactly(member);
        });
        overRest.getBindings().getFirst().setRole("roles/pubsub.editor");
        rest.projects().schemas().setIamPolicy(name.toString(),
                new com.google.api.services.pubsub.model.SetIamPolicyRequest().setPolicy(overRest)).execute();
        assertThat(schemas.getIamPolicy(read).getBindings(0).getRole()).isEqualTo("roles/pubsub.editor");

        // The etag the REST client sent is no longer the current one.
        assertThatThrownBy(() -> rest.projects().schemas().setIamPolicy(name.toString(),
                new com.google.api.services.pubsub.model.SetIamPolicyRequest().setPolicy(overRest)).execute())
                .isInstanceOfSatisfying(GoogleJsonResponseException.class,
                        error -> assertThat(error.getStatusCode()).isEqualTo(409));

        List<String> asked = List.of("pubsub.schemas.get", "pubsub.schemas.commit");
        assertThat(schemas.testIamPermissions(TestIamPermissionsRequest.newBuilder().setResource(name.toString())
                .addAllPermissions(asked).build()).getPermissionsList()).containsExactlyElementsOf(asked);
        assertThat(rest.projects().schemas().testIamPermissions(name.toString(),
                new com.google.api.services.pubsub.model.TestIamPermissionsRequest().setPermissions(asked))
                .execute().getPermissions()).containsExactlyElementsOf(asked);

        schemas.deleteSchema(name);

        assertThatThrownBy(() -> schemas.getIamPolicy(read)).isInstanceOf(NotFoundException.class);
    }

    private SchemaName uniqueSchema(String prefix) {
        SchemaName name = SchemaName.of(PROJECT_ID, TestFixtures.uniqueName(prefix));
        used.add(name);
        return name;
    }

    private static Schema.Builder avro(String definition) {
        return Schema.newBuilder().setType(Schema.Type.AVRO).setDefinition(definition);
    }

    private static List<Schema> listed(SchemaView view) {
        List<Schema> found = new ArrayList<>();
        schemas.listSchemas(ListSchemasRequest.newBuilder().setParent(ProjectName.of(PROJECT_ID).toString())
                .setView(view).build()).iterateAll().forEach(found::add);
        return found;
    }

    private static List<String> revisionIds(SchemaName name) {
        List<String> ids = new ArrayList<>();
        schemas.listSchemaRevisions(ListSchemaRevisionsRequest.newBuilder().setName(name.toString()).build())
                .iterateAll().forEach(schema -> ids.add(schema.getRevisionId()));
        return ids;
    }
}
