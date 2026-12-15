package io.floci.gcp.test;

import com.google.api.client.http.javanet.NetHttpTransport;
import com.google.api.client.json.gson.GsonFactory;
import com.google.api.gax.core.NoCredentialsProvider;
import com.google.api.gax.grpc.GrpcTransportChannel;
import com.google.api.gax.rpc.FixedTransportChannelProvider;
import com.google.api.gax.rpc.InvalidArgumentException;
import com.google.api.gax.rpc.NotFoundException;
import com.google.api.gax.rpc.TransportChannelProvider;
import com.google.api.services.pubsub.Pubsub;
import com.google.cloud.pubsub.v1.Publisher;
import com.google.cloud.pubsub.v1.SchemaServiceClient;
import com.google.cloud.pubsub.v1.SchemaServiceSettings;
import com.google.cloud.pubsub.v1.SubscriptionAdminClient;
import com.google.cloud.pubsub.v1.SubscriptionAdminSettings;
import com.google.cloud.pubsub.v1.TopicAdminClient;
import com.google.cloud.pubsub.v1.TopicAdminSettings;
import com.google.protobuf.ByteString;
import com.google.protobuf.FieldMask;
import com.google.pubsub.v1.CommitSchemaRequest;
import com.google.pubsub.v1.Encoding;
import com.google.pubsub.v1.ProjectName;
import com.google.pubsub.v1.PubsubMessage;
import com.google.pubsub.v1.PushConfig;
import com.google.pubsub.v1.ReceivedMessage;
import com.google.pubsub.v1.Schema;
import com.google.pubsub.v1.SchemaName;
import com.google.pubsub.v1.SchemaSettings;
import com.google.pubsub.v1.SubscriptionName;
import com.google.pubsub.v1.Topic;
import com.google.pubsub.v1.TopicName;
import com.google.pubsub.v1.UpdateTopicRequest;
import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PubSubTopicSchemaTest {

    private static final String PROJECT_ID = TestFixtures.projectId();
    private static final String STATE = """
            {"type": "record", "name": "State", "fields": [
              {"name": "name", "type": "string"}, {"name": "post_abbr", "type": "string"}]}""";
    private static final String STATE_WITH_POPULATION = """
            {"type": "record", "name": "State", "fields": [
              {"name": "name", "type": "string"}, {"name": "post_abbr", "type": "string"},
              {"name": "population", "type": "long", "default": 0}]}""";
    private static final String ALASKA = "{\"name\": \"Alaska\", \"post_abbr\": \"AK\"}";
    private static final String ALASKA_POPULATION = "{\"name\": \"Alaska\", \"post_abbr\": \"AK\", \"population\": 7}";
    // "Alaska" then "AK" in Avro binary, each after its length.
    private static final byte[] ALASKA_BINARY = {12, 'A', 'l', 'a', 's', 'k', 'a', 4, 'A', 'K'};

    private static ManagedChannel channel;
    private static TransportChannelProvider channelProvider;
    private static SchemaServiceClient schemas;
    private static TopicAdminClient topics;
    private static SubscriptionAdminClient subscriptions;

    private final Deque<Runnable> cleanups = new ArrayDeque<>();

    @BeforeAll
    static void setUp() throws IOException {
        String emulatorHost = System.getenv().getOrDefault("PUBSUB_EMULATOR_HOST", "localhost:4588");
        channel = ManagedChannelBuilder.forTarget(emulatorHost).usePlaintext().build();
        channelProvider = FixedTransportChannelProvider.create(GrpcTransportChannel.create(channel));
        schemas = SchemaServiceClient.create(SchemaServiceSettings.newBuilder()
                .setTransportChannelProvider(channelProvider)
                .setCredentialsProvider(NoCredentialsProvider.create()).build());
        topics = TopicAdminClient.create(TopicAdminSettings.newBuilder()
                .setTransportChannelProvider(channelProvider)
                .setCredentialsProvider(NoCredentialsProvider.create()).build());
        subscriptions = SubscriptionAdminClient.create(SubscriptionAdminSettings.newBuilder()
                .setTransportChannelProvider(channelProvider)
                .setCredentialsProvider(NoCredentialsProvider.create()).build());
    }

    @AfterAll
    static void tearDown() throws Exception {
        if (subscriptions != null) {
            subscriptions.close();
        }
        if (topics != null) {
            topics.close();
        }
        if (schemas != null) {
            schemas.close();
        }
        if (channel != null) {
            channel.shutdownNow();
            channel.awaitTermination(5, TimeUnit.SECONDS);
        }
    }

    @AfterEach
    void deleteResources() {
        for (Runnable cleanup : cleanups) {
            try {
                cleanup.run();
            } catch (NotFoundException expected) {
                // The test deleted it, or did not get to create it.
            }
        }
    }

    @Test
    void topicWithASchemaChecksWhatIsPublished() throws Exception {
        SchemaName schema = uniqueSchema("topic-schema");
        TopicName topic = uniqueTopic("topic-with-schema");
        SubscriptionName subscription = uniqueSubscription("sub-with-schema");
        String first = schemas.createSchema(ProjectName.of(PROJECT_ID), avro(STATE).build(), schema.getSchema())
                .getRevisionId();
        String second = schemas.commitSchema(CommitSchemaRequest.newBuilder().setName(schema.toString())
                .setSchema(avro(STATE_WITH_POPULATION).setName(schema.toString())).build()).getRevisionId();
        SchemaSettings settings = SchemaSettings.newBuilder().setSchema(schema.toString())
                .setEncoding(Encoding.JSON).setFirstRevisionId(first).build();

        Topic created = topics.createTopic(
                Topic.newBuilder().setName(topic.toString()).setSchemaSettings(settings).build());

        assertThat(created.getSchemaSettings()).isEqualTo(settings);
        assertThat(topics.getTopic(topic).getSchemaSettings()).isEqualTo(settings);

        subscriptions.createSubscription(subscription, topic, PushConfig.getDefaultInstance(), 10);
        Publisher publisher = Publisher.newBuilder(topic).setChannelProvider(channelProvider)
                .setCredentialsProvider(NoCredentialsProvider.create()).build();
        try {
            publisher.publish(message(ALASKA_POPULATION.getBytes(UTF_8))).get(10, TimeUnit.SECONDS);
            publisher.publish(message(ALASKA.getBytes(UTF_8))).get(10, TimeUnit.SECONDS);
            assertThatThrownBy(() -> publisher.publish(message("{\"name\": \"Alaska\"}".getBytes(UTF_8)))
                    .get(10, TimeUnit.SECONDS))
                    .isInstanceOf(ExecutionException.class)
                    .hasCauseInstanceOf(InvalidArgumentException.class)
                    .hasMessageContaining("Invalid data in message: Message failed schema validation.");
        } finally {
            publisher.shutdown();
            publisher.awaitTermination(10, TimeUnit.SECONDS);
        }

        List<ReceivedMessage> received = subscriptions.pull(subscription, 10).getReceivedMessagesList();
        assertThat(received).extracting(message -> message.getMessage().getAttributesMap()).containsExactly(
                Map.of("googclient_schemaname", schema.toString(), "googclient_schemaencoding", "JSON",
                        "googclient_schemarevisionid", second),
                Map.of("googclient_schemaname", schema.toString(), "googclient_schemaencoding", "JSON",
                        "googclient_schemarevisionid", first));
    }

    @Test
    void schemaSettingsAreUpdatedByMaskAndCleared() {
        SchemaName schema = uniqueSchema("topic-schema-update");
        TopicName topic = uniqueTopic("topic-schema-update");
        String first = schemas.createSchema(ProjectName.of(PROJECT_ID), avro(STATE).build(), schema.getSchema())
                .getRevisionId();
        topics.createTopic(topic);
        SchemaSettings binary = SchemaSettings.newBuilder().setSchema(schema.toString())
                .setEncoding(Encoding.BINARY).build();

        assertThatThrownBy(() -> update(topic, SchemaSettings.newBuilder().setSchema(schema.toString()).build(),
                "schema_settings")).isInstanceOf(InvalidArgumentException.class)
                .hasMessageContaining("must include both the name and the encoding");
        assertThatThrownBy(() -> update(topic, binary.toBuilder()
                .setSchema(SchemaName.of(PROJECT_ID, "missing-schema").toString()).build(), "schema_settings"))
                .isInstanceOf(NotFoundException.class);

        assertThat(update(topic, binary, "schema_settings").getSchemaSettings()).isEqualTo(binary);
        assertThat(update(topic, SchemaSettings.newBuilder().setLastRevisionId(first).build(),
                "schema_settings.last_revision_id").getSchemaSettings())
                .isEqualTo(binary.toBuilder().setLastRevisionId(first).build());
        topics.publish(topic, List.of(message(ALASKA_BINARY)));
        assertThatThrownBy(() -> topics.publish(topic, List.of(message(ALASKA.getBytes(UTF_8)))))
                .isInstanceOf(InvalidArgumentException.class);

        Topic cleared = topics.updateTopic(UpdateTopicRequest.newBuilder()
                .setTopic(Topic.newBuilder().setName(topic.toString()))
                .setUpdateMask(FieldMask.newBuilder().addPaths("schema_settings")).build());

        assertThat(cleared.hasSchemaSettings()).isFalse();
        topics.publish(topic, List.of(message(ALASKA.getBytes(UTF_8))));
    }

    @Test
    void topicOfADeletedSchemaRefusesToPublish() {
        SchemaName schema = uniqueSchema("topic-schema-deleted");
        TopicName topic = uniqueTopic("topic-schema-deleted");
        schemas.createSchema(ProjectName.of(PROJECT_ID), avro(STATE).build(), schema.getSchema());
        topics.createTopic(Topic.newBuilder().setName(topic.toString()).setSchemaSettings(
                SchemaSettings.newBuilder().setSchema(schema.toString()).setEncoding(Encoding.JSON)).build());

        schemas.deleteSchema(schema);

        assertThat(topics.getTopic(topic).getSchemaSettings().getSchema()).isEqualTo("_deleted-schema_");
        assertThatThrownBy(() -> topics.publish(topic, List.of(message(ALASKA.getBytes(UTF_8)))))
                .isInstanceOf(NotFoundException.class)
                .hasMessageContaining("The schema associated with the topic has been deleted.");
    }

    @Test
    void schemaSettingsWrittenOverRestReadBackOverGrpc() throws IOException {
        Pubsub rest = new Pubsub.Builder(new NetHttpTransport(), GsonFactory.getDefaultInstance(), null)
                .setRootUrl(TestFixtures.endpoint() + "/").setApplicationName("pubsub-topic-schema-rest").build();
        SchemaName schema = uniqueSchema("topic-schema-rest");
        TopicName topic = uniqueTopic("topic-schema-rest");
        String first = schemas.createSchema(ProjectName.of(PROJECT_ID), avro(STATE).build(), schema.getSchema())
                .getRevisionId();

        // The REST model types are qualified: they share their names with the imported gRPC ones.
        com.google.api.services.pubsub.model.Topic created = rest.projects().topics().create(topic.toString(),
                new com.google.api.services.pubsub.model.Topic().setSchemaSettings(
                        new com.google.api.services.pubsub.model.SchemaSettings()
                                .setSchema(schema.toString()).setEncoding("JSON"))).execute();

        assertThat(created.getSchemaSettings().getSchema()).isEqualTo(schema.toString());
        assertThat(created.getSchemaSettings().getEncoding()).isEqualTo("JSON");
        assertThat(topics.getTopic(topic).getSchemaSettings()).isEqualTo(SchemaSettings.newBuilder()
                .setSchema(schema.toString()).setEncoding(Encoding.JSON).build());

        com.google.api.services.pubsub.model.Topic updated = rest.projects().topics().patch(topic.toString(),
                new com.google.api.services.pubsub.model.UpdateTopicRequest()
                        .setTopic(new com.google.api.services.pubsub.model.Topic().setSchemaSettings(
                                new com.google.api.services.pubsub.model.SchemaSettings().setLastRevisionId(first)))
                        .setUpdateMask("schemaSettings.lastRevisionId")).execute();

        assertThat(updated.getSchemaSettings().getLastRevisionId()).isEqualTo(first);
        assertThat(topics.getTopic(topic).getSchemaSettings().getLastRevisionId()).isEqualTo(first);
        assertThat(rest.projects().topics().publish(topic.toString(),
                new com.google.api.services.pubsub.model.PublishRequest().setMessages(List.of(
                        new com.google.api.services.pubsub.model.PubsubMessage().encodeData(ALASKA.getBytes(UTF_8)))))
                .execute().getMessageIds()).hasSize(1);
        assertThatThrownBy(() -> rest.projects().topics().publish(topic.toString(),
                new com.google.api.services.pubsub.model.PublishRequest().setMessages(List.of(
                        new com.google.api.services.pubsub.model.PubsubMessage().encodeData("{}".getBytes(UTF_8)))))
                .execute()).hasMessageContaining("Message failed schema validation");
    }

    private SchemaName uniqueSchema(String prefix) {
        SchemaName name = SchemaName.of(PROJECT_ID, TestFixtures.uniqueName(prefix));
        cleanups.push(() -> schemas.deleteSchema(name));
        return name;
    }

    private TopicName uniqueTopic(String prefix) {
        TopicName name = TopicName.of(PROJECT_ID, TestFixtures.uniqueName(prefix));
        cleanups.push(() -> topics.deleteTopic(name));
        return name;
    }

    private SubscriptionName uniqueSubscription(String prefix) {
        SubscriptionName name = SubscriptionName.of(PROJECT_ID, TestFixtures.uniqueName(prefix));
        cleanups.push(() -> subscriptions.deleteSubscription(name));
        return name;
    }

    private static Topic update(TopicName topic, SchemaSettings settings, String... paths) {
        return topics.updateTopic(UpdateTopicRequest.newBuilder()
                .setTopic(Topic.newBuilder().setName(topic.toString()).setSchemaSettings(settings))
                .setUpdateMask(FieldMask.newBuilder().addAllPaths(List.of(paths))).build());
    }

    private static PubsubMessage message(byte[] data) {
        return PubsubMessage.newBuilder().setData(ByteString.copyFrom(data)).build();
    }

    private static Schema.Builder avro(String definition) {
        return Schema.newBuilder().setType(Schema.Type.AVRO).setDefinition(definition);
    }
}
