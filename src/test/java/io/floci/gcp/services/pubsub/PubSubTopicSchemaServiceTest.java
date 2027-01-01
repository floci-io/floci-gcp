package io.floci.gcp.services.pubsub;

import com.google.protobuf.ByteString;
import com.google.protobuf.FieldMask;
import com.google.pubsub.v1.Encoding;
import com.google.pubsub.v1.PubsubMessage;
import com.google.pubsub.v1.ReceivedMessage;
import com.google.pubsub.v1.SchemaSettings;
import com.google.pubsub.v1.Topic;
import io.floci.core.storage.InMemoryStorage;
import io.floci.gcp.core.common.GcpException;
import io.floci.gcp.services.iam.IamService;
import io.floci.gcp.services.iam.IamServices;
import io.floci.gcp.services.pubsub.TopicSchemaSettings.Values;
import io.floci.gcp.services.pubsub.model.StoredSchemaSettings;
import io.floci.gcp.services.pubsub.model.StoredTopic;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Schema settings on a topic. The expected texts are the ones real Pub/Sub answered in us-central1. */
class PubSubTopicSchemaServiceTest {

    private static final String PARENT = "projects/p1";
    private static final String SCHEMA = PARENT + "/schemas/states";
    private static final String OTHER_SCHEMA = PARENT + "/schemas/names";
    private static final String TOPIC = PARENT + "/topics/topic1";
    private static final String SUBSCRIPTION = PARENT + "/subscriptions/sub1";
    private static final String AVRO = "AVRO";
    private static final String NAME = "{\"name\": \"name\", \"type\": \"string\"}";
    private static final String ABBR = "{\"name\": \"post_abbr\", \"type\": \"string\"}";
    private static final String POPULATION = "{\"name\": \"population\", \"type\": \"long\", \"default\": 0}";
    private static final String CAPITAL = "{\"name\": \"capital\", \"type\": \"string\", \"default\": \"\"}";
    private static final byte[] ALASKA = utf8("{\"name\": \"Alaska\", \"post_abbr\": \"AK\"}");
    private static final byte[] ALASKA_POPULATION =
            utf8("{\"name\": \"Alaska\", \"post_abbr\": \"AK\", \"population\": 7}");
    private static final byte[] ALASKA_CAPITAL =
            utf8("{\"name\": \"Alaska\", \"post_abbr\": \"AK\", \"population\": 7, \"capital\": \"Juneau\"}");
    private static final byte[] ALASKA_BINARY = {0x0c, 'A', 'l', 'a', 's', 'k', 'a', 0x04, 'A', 'K'};
    private static final String NOT_VALID = "Invalid data in message: Message failed schema validation.";
    private static final String DELETED = "The schema associated with the topic has been deleted.";
    private static final String DELETED_SCHEMA = "_deleted-schema_";
    private static final String DELETED_REVISION = "_deleted-schema-revision_";

    private final AtomicInteger made = new AtomicInteger();
    private final InMemoryStorage<String, StoredTopic> topics = new InMemoryStorage<>();
    private PubSubSchemaService schemas;
    private PubSubService service;
    private String r1;
    private String r2;

    @BeforeEach
    void setUp() {
        MutableClock clock = new MutableClock(Instant.parse("2026-01-01T00:00:00Z"));
        IamService iam = IamServices.inMemory();
        schemas = new PubSubSchemaService(new InMemoryStorage<>(), clock, iam,
                () -> String.format("%08x", made.incrementAndGet()));
        service = new PubSubService(topics, new InMemoryStorage<>(), new InMemoryStorage<>(),
                iam, clock, Executors.newScheduledThreadPool(1), null, null, Duration.ZERO,
                BigQueryExportWriter.NONE, schemas);
        r1 = schemas.create(PARENT, "states", AVRO, record(NAME, ABBR)).revisionId();
        r2 = schemas.commit(SCHEMA, SCHEMA, AVRO, record(NAME, ABBR, POPULATION)).revisionId();
    }

    @AfterEach
    void tearDown() {
        service.shutdownExecutors();
    }

    // ── Create ─────────────────────────────────────────────────────────────────

    @Test
    void createKeepsTheSettingsAndShowsThem() {
        create(new Values(SCHEMA, "JSON", r1, r2));

        assertEquals(new Values(SCHEMA, "JSON", r1, r2), shown());
    }

    @Test
    void createWithoutSettingsShowsNone() {
        service.createTopic(TOPIC);

        assertNull(shown());
    }

    @Test
    void createRefusesSettingsWithoutTheNameOrTheEncoding() {
        String both = "Schema settings for the topic " + TOPIC + " must include both the name and the encoding.";

        assertRefused("INVALID_ARGUMENT", both, () -> create(new Values("", "JSON", "", "")));
        assertRefused("INVALID_ARGUMENT", both, () -> create(new Values(SCHEMA, "", "", "")));
        assertRefused("INVALID_ARGUMENT", both, () -> create(new Values("", "", "", "")));
        assertRefused("NOT_FOUND", "Resource not found (resource=topic1).", () -> service.getTopic(TOPIC));
    }

    @Test
    void createRefusesASchemaNameThatIsNotAResourceName() {
        for (String name : List.of("bogus", DELETED_SCHEMA)) {
            assertRefused("INVALID_ARGUMENT", "Invalid resource name given (name=" + name + "). Refer to "
                    + "https://cloud.google.com/pubsub/docs/pubsub-basics#resource_names for more information.",
                    () -> create(json(name)));
        }
    }

    @Test
    void createRefusesARevisionInTheSchemaName() {
        assertRefused("INVALID_ARGUMENT", "Request contains an invalid argument.",
                () -> create(json(SCHEMA + "@" + r1)));
    }

    @Test
    void createRefusesASchemaThatDoesNotExist() {
        String missing = PARENT + "/schemas/missing";

        assertRefused("NOT_FOUND", "Resource not found (resource=" + missing + ").", () -> create(json(missing)));
        // Pub/Sub looks for the schema before it compares the revisions.
        assertRefused("NOT_FOUND", "Resource not found (resource=" + missing + ").",
                () -> create(new Values(missing, "JSON", r2, r1)));
    }

    @Test
    void createRefusesARevisionTheSchemaDoesNotHave() {
        String ofAnother = schemas.create(PARENT, "names", AVRO, record(NAME)).revisionId();

        assertRefusedLike("NOT_FOUND", "Resource not found \\(resource=schema_id: \\d+revision_id: deadbeef\\)\\.",
                () -> create(new Values(SCHEMA, "JSON", "deadbeef", "cafebabe")));
        assertRefusedLike("NOT_FOUND", "Resource not found \\(resource=schema_id: \\d+revision_id: cafebabe\\)\\.",
                () -> create(new Values(SCHEMA, "JSON", "", "cafebabe")));
        assertRefusedLike("NOT_FOUND",
                "Resource not found \\(resource=schema_id: \\d+revision_id: " + ofAnother + "\\)\\.",
                () -> create(new Values(SCHEMA, "JSON", ofAnother, "")));
    }

    @Test
    void createRefusesAFirstRevisionNewerThanTheLast() {
        assertRefused("INVALID_ARGUMENT", "You have passed an invalid argument to the service (argument=Last revision: "
                + r1 + "is older than first revision: " + r2 + ").", () -> create(new Values(SCHEMA, "JSON", r2, r1)));
    }

    @Test
    void createTakesTheSameRevisionAsFirstAndLast() {
        create(new Values(SCHEMA, "JSON", r2, r2));

        assertEquals(new Values(SCHEMA, "JSON", r2, r2), shown());
    }

    @Test
    void createReportsATopicThatExistsBeforeItsSettings() {
        service.createTopic(TOPIC);

        String exists = "Resource already exists in the project (resource=topic1).";
        assertRefused("ALREADY_EXISTS", exists, () -> create(new Values(SCHEMA, "", "", "")));
        assertRefused("ALREADY_EXISTS", exists, () -> create(json("bogus")));
    }

    // ── Publish ────────────────────────────────────────────────────────────────

    @Test
    void publishNamesTheNewestRevisionEachMessageFits() {
        create(json(SCHEMA));
        subscribe();

        publish(ALASKA_POPULATION, ALASKA);

        List<ReceivedMessage> received = service.pull(SUBSCRIPTION, 10);
        assertEquals(List.of(schemaAttributes("JSON", r2), schemaAttributes("JSON", r1)), attributes(received));
        assertEquals(ByteString.copyFrom(ALASKA_POPULATION), received.getFirst().getMessage().getData());
    }

    @Test
    void publishRefusesEveryMessageWhenOneDoesNotFit() {
        create(json(SCHEMA));
        subscribe();

        assertRefused("INVALID_ARGUMENT", NOT_VALID, () -> publish(ALASKA, utf8("{\"name\": \"Alaska\"}")));
        assertRefused("INVALID_ARGUMENT", NOT_VALID, () -> publish(utf8("not json")));
        assertRefused("INVALID_ARGUMENT", NOT_VALID, () -> publish(ALASKA_BINARY));

        assertTrue(service.pull(SUBSCRIPTION, 10).isEmpty());
    }

    @Test
    void publishRefusesAMessageWithAttributesAndNoData() {
        create(json(SCHEMA));

        assertRefused("INVALID_ARGUMENT", NOT_VALID, () -> service.publish(TOPIC,
                List.of(PubsubMessage.newBuilder().putAttributes("k", "v").build())));
    }

    @Test
    void publishKeepsASchemaNameFromThePublisherAndReplacesTheOtherTwo() {
        create(json(SCHEMA));
        subscribe();

        service.publish(TOPIC, List.of(PubsubMessage.newBuilder().setData(ByteString.copyFrom(ALASKA))
                .putAttributes("googclient_schemaname", "mine")
                .putAttributes("googclient_schemaencoding", "BINARY")
                .putAttributes("googclient_schemarevisionid", "mine")
                .putAttributes("other", "kept").build()));

        assertEquals(List.of(Map.of("googclient_schemaname", "mine", "googclient_schemaencoding", "JSON",
                "googclient_schemarevisionid", r1, "other", "kept")), attributes(service.pull(SUBSCRIPTION, 10)));
    }

    @Test
    void publishTriesOnlyTheRevisionsInTheRange() {
        create(new Values(SCHEMA, "JSON", "", r1));
        subscribe();

        // Avro reads past the field the first revision does not have.
        publish(ALASKA_POPULATION);

        assertEquals(List.of(schemaAttributes("JSON", r1)), attributes(service.pull(SUBSCRIPTION, 10)));
        update(new Values(SCHEMA, "JSON", r2, r2), "schema_settings");
        assertRefused("INVALID_ARGUMENT", NOT_VALID, () -> publish(ALASKA));
    }

    @Test
    void publishChecksABinaryMessage() {
        create(new Values(SCHEMA, "BINARY", "", ""));
        subscribe();

        publish(ALASKA_BINARY);

        assertEquals(List.of(schemaAttributes("BINARY", r1)), attributes(service.pull(SUBSCRIPTION, 10)));
        assertRefused("INVALID_ARGUMENT", NOT_VALID, () -> publish(ALASKA));
    }

    @Test
    void deadLetterThatDoesNotFitTheSchemaStaysOnItsSubscriptionAndTheOthersAreForwarded() {
        String source = PARENT + "/topics/source";
        String deadLetters = PARENT + "/subscriptions/dead-letters";
        create(json(SCHEMA));
        service.createSubscription(deadLetters, TOPIC, 10);
        service.createTopic(source);
        service.createSubscription(SUBSCRIPTION, source, 60, null, false, null, null, null,
                null, null, null, TOPIC, 5, false, false);
        service.publish(source, messages(utf8("{}"), ALASKA));

        for (int attempt = 1; attempt <= 5; attempt++) {
            List<String> ackIds = service.pull(SUBSCRIPTION, 10).stream().map(ReceivedMessage::getAckId).toList();
            assertEquals(2, ackIds.size());
            service.modifyAckDeadline(SUBSCRIPTION, ackIds, 0);
        }

        assertEquals(List.of(ByteString.copyFrom(ALASKA)), data(service.pull(deadLetters, 10)));
        assertEquals(List.of(ByteString.copyFromUtf8("{}")), data(service.pull(SUBSCRIPTION, 10)));
    }

    @Test
    void deadLetterKeepsTheSchemaNameOfItsSourceTopic() {
        String source = PARENT + "/topics/source";
        String deadLetters = PARENT + "/subscriptions/dead-letters";
        String deadRevision = schemas.create(PARENT, "names", AVRO, record(NAME, ABBR)).revisionId();
        create(new Values(OTHER_SCHEMA, "JSON", "", ""));
        service.createSubscription(deadLetters, TOPIC, 10);
        service.createTopic(source, null, null, null, new Values(SCHEMA, "JSON", r1, r1));
        service.createSubscription(SUBSCRIPTION, source, 60, null, false, null, null, null,
                null, null, null, TOPIC, 5, false, false);
        service.publish(source, messages(ALASKA));

        for (int attempt = 1; attempt <= 5; attempt++) {
            service.modifyAckDeadline(SUBSCRIPTION,
                    List.of(service.pull(SUBSCRIPTION, 1).getFirst().getAckId()), 0);
        }

        Map<String, String> attributes = attributes(service.pull(deadLetters, 10)).getFirst();
        assertEquals(SCHEMA, attributes.get("googclient_schemaname"));
        assertEquals(deadRevision, attributes.get("googclient_schemarevisionid"));
    }

    @Test
    void publishKeepsToTheSettingsItReadWhenAnUpdateClearsThemMeanwhile() {
        create(json(SCHEMA));
        subscribe();
        topics.put(TOPIC, new ClearedAfterOneRead(service.getTopic(TOPIC)));

        publish(ALASKA);

        assertEquals(SCHEMA, service.pull(SUBSCRIPTION, 1).getFirst().getMessage()
                .getAttributesOrThrow("googclient_schemaname"));
    }

    @Test
    void shownSettingsAreTheOnesReadWhenAnUpdateClearsThemMeanwhile() {
        create(json(SCHEMA));

        assertEquals(json(SCHEMA), service.shownSchemaSettings(new ClearedAfterOneRead(service.getTopic(TOPIC))));
    }

    @Test
    void publishToATopicWithoutSettingsAddsNothing() {
        service.createTopic(TOPIC);
        subscribe();

        publish(utf8("anything"));

        assertEquals(List.of(Map.of()), attributes(service.pull(SUBSCRIPTION, 10)));
    }

    // ── Update ─────────────────────────────────────────────────────────────────

    @Test
    void aTopicThatWasReadKeepsItsSettingsWhenAnUpdateClearsThem() {
        create(json(SCHEMA));
        StoredTopic read = service.getTopic(TOPIC);

        update(null, "schema_settings");

        assertEquals(json(SCHEMA), service.shownSchemaSettings(read));
        assertNull(shown());
    }

    @Test
    void updateOfTheWholeSettingsReplacesThem() {
        create(new Values(SCHEMA, "JSON", r1, r2));

        update(new Values(SCHEMA, "BINARY", "", ""), "schema_settings");

        assertEquals(new Values(SCHEMA, "BINARY", "", ""), shown());
    }

    @Test
    void updateOfTheWholeSettingsAddsThemToATopicWithout() {
        service.createTopic(TOPIC);

        update(json(SCHEMA), "schema_settings");

        assertEquals(json(SCHEMA), shown());
    }

    @Test
    void updateOfTheWholeSettingsWithNoneInTheRequestClearsThem() {
        create(json(SCHEMA));

        update(null, "schema_settings");

        assertNull(shown());
        publish(utf8("anything"));
    }

    @Test
    void updateRefusesSettingsWithoutTheNameOrTheEncoding() {
        create(json(SCHEMA));
        String both = "Schema settings for the topic " + TOPIC + " must include both the name and the encoding.";

        assertRefused("INVALID_ARGUMENT", both, () -> update(new Values("", "", "", ""), "schema_settings"));
        assertRefused("INVALID_ARGUMENT", both, () -> update(new Values(SCHEMA, "", "", ""), "schema_settings"));
        assertRefused("INVALID_ARGUMENT", both,
                () -> update(new Values("", "", "", ""), "schema_settings.encoding"));
        assertEquals(json(SCHEMA), shown());
    }

    @Test
    void updateOfOneFieldKeepsTheOthers() {
        create(json(SCHEMA));

        update(new Values("", "BINARY", "", ""), "schema_settings.encoding");
        assertEquals(new Values(SCHEMA, "BINARY", "", ""), shown());

        update(new Values("", "", r2, ""), "schema_settings.first_revision_id");
        assertEquals(new Values(SCHEMA, "BINARY", r2, ""), shown());

        update(new Values("", "", "", r2), "schema_settings.last_revision_id");
        assertEquals(new Values(SCHEMA, "BINARY", r2, r2), shown());

        update(null, "schema_settings.first_revision_id", "schema_settings.last_revision_id");
        assertEquals(new Values(SCHEMA, "BINARY", "", ""), shown());
    }

    @Test
    void updateOfTheSchemaAloneBindsTheTopicToTheOtherSchema() {
        create(json(SCHEMA));
        String q1 = schemas.create(PARENT, "names", AVRO, record(NAME)).revisionId();
        subscribe();

        update(new Values(OTHER_SCHEMA, "", "", ""), "schema_settings.schema");

        assertEquals(json(OTHER_SCHEMA), shown());
        publish(utf8("{\"name\": \"Alaska\"}"));
        assertEquals(List.of(Map.of("googclient_schemaencoding", "JSON", "googclient_schemaname", OTHER_SCHEMA,
                "googclient_schemarevisionid", q1)), attributes(service.pull(SUBSCRIPTION, 10)));
    }

    @Test
    void updateOfTheSchemaAloneKeepsTheRevisionsAndTheirPlace() {
        create(new Values(SCHEMA, "JSON", r1, r2));
        service.createTopic(PARENT + "/topics/first", null, null, null, new Values(SCHEMA, "JSON", r1, ""));
        String q1 = schemas.create(PARENT, "names", AVRO, record(NAME)).revisionId();
        Topic other = Topic.newBuilder().setSchemaSettings(SchemaSettings.newBuilder().setSchema(OTHER_SCHEMA)).build();
        FieldMask schemaOnly = FieldMask.newBuilder().addPaths("schema_settings.schema").build();

        service.updateTopic(TOPIC, other, schemaOnly);
        service.updateTopic(PARENT + "/topics/first", other, schemaOnly);

        // The other schema has neither revision, and its own one is newer than both.
        assertEquals(new Values(OTHER_SCHEMA, "JSON", DELETED_REVISION, DELETED_REVISION), shown());
        assertRefused("INVALID_ARGUMENT", NOT_VALID, () -> publish(utf8("{\"name\": \"Alaska\"}")));
        service.createSubscription(PARENT + "/subscriptions/first", PARENT + "/topics/first", 10);
        service.publish(PARENT + "/topics/first", messages(utf8("{\"name\": \"Alaska\"}")));
        assertEquals(List.of(Map.of("googclient_schemaencoding", "JSON", "googclient_schemaname", OTHER_SCHEMA,
                "googclient_schemarevisionid", q1)), attributes(service.pull(PARENT + "/subscriptions/first", 10)));

        update(new Values(SCHEMA, "", "", ""), "schema_settings.schema");

        assertEquals(new Values(SCHEMA, "JSON", r1, r2), shown());
        publish(ALASKA, ALASKA_POPULATION);
    }

    @Test
    void updateOfTheSchemaWithItsRevisionsLooksThemUpInTheOtherSchema() {
        create(new Values(SCHEMA, "JSON", r1, r2));
        String q1 = schemas.create(PARENT, "names", AVRO, record(NAME)).revisionId();

        update(new Values(OTHER_SCHEMA, "", q1, ""), "schema_settings.schema", "schema_settings.first_revision_id",
                "schema_settings.last_revision_id");

        assertEquals(new Values(OTHER_SCHEMA, "JSON", q1, ""), shown());
        assertRefusedLike("NOT_FOUND", "Resource not found \\(resource=schema_id: \\d+revision_id: " + r1 + "\\)\\.",
                () -> update(new Values(OTHER_SCHEMA, "", r1, ""), "schema_settings.schema",
                        "schema_settings.first_revision_id"));
    }

    @Test
    void updateOfOneFieldOnATopicWithoutSettingsNeedsTheNameAndTheEncoding() {
        service.createTopic(TOPIC);
        String both = "Schema settings for the topic " + TOPIC + " must include both the name and the encoding.";

        assertRefused("INVALID_ARGUMENT", both, () -> update(json(SCHEMA), "schema_settings.encoding"));
        assertRefused("INVALID_ARGUMENT", both, () -> update(json(SCHEMA), "schema_settings.schema"));

        update(json(SCHEMA), "schema_settings.schema", "schema_settings.encoding");
        assertEquals(json(SCHEMA), shown());
    }

    @Test
    void updateRefusesRevisionsLikeCreate() {
        create(new Values(SCHEMA, "JSON", r2, r2));

        assertRefused("INVALID_ARGUMENT", "You have passed an invalid argument to the service (argument=Last revision: "
                + r1 + "is older than first revision: " + r2 + ").", () -> update(new Values("", "", r2, r1),
                        "schema_settings.first_revision_id", "schema_settings.last_revision_id"));
        assertRefusedLike("NOT_FOUND", "Resource not found \\(resource=schema_id: \\d+revision_id: deadbeef\\)\\.",
                () -> update(new Values("", "", "deadbeef", ""), "schema_settings.first_revision_id"));
        assertRefused("NOT_FOUND", "Resource not found (resource=" + PARENT + "/schemas/missing).",
                () -> update(new Values(PARENT + "/schemas/missing", "", "", ""), "schema_settings.schema"));
        assertEquals(new Values(SCHEMA, "JSON", r2, r2), shown());
    }

    @Test
    void updateNamesOnlyTheRevisionsOfTheRequestWhenTheFirstIsNewerThanTheLast() {
        create(new Values(SCHEMA, "JSON", r1, r1));

        assertRefused("INVALID_ARGUMENT", "You have passed an invalid argument to the service (argument=Last revision: "
                + "is older than first revision: " + r2 + ").",
                () -> update(new Values("", "", r2, ""), "schema_settings.first_revision_id"));
        assertEquals(new Values(SCHEMA, "JSON", r1, r1), shown());
    }

    @Test
    void updateRefusesAPathUnderTheSettingsThatIsNoField() {
        create(json(SCHEMA));

        assertRefused("INVALID_ARGUMENT", "Invalid update_mask provided in the UpdateTopicRequest: "
                + "'schema_settings.bogus' is not a known Topic field. Note that field paths must be of the form "
                + "'push_config' rather than 'pushConfig'.", () -> update(json(SCHEMA), "schema_settings.bogus"));
    }

    @Test
    void updateWithAnotherMaskLeavesTheSettingsAlone() {
        create(json(SCHEMA));

        update(new Values(OTHER_SCHEMA, "BINARY", "", ""), "labels");

        assertEquals(json(SCHEMA), shown());
    }

    @Test
    void aRefusedUpdateChangesNothing() {
        create(json(SCHEMA));
        Topic request = Topic.newBuilder().setName(TOPIC).putLabels("k", "v")
                .setSchemaSettings(SchemaSettings.newBuilder().setSchema(PARENT + "/schemas/missing")
                        .setEncoding(Encoding.JSON)).build();

        assertThrows(GcpException.class, () -> service.updateTopic(TOPIC, request,
                FieldMask.newBuilder().addPaths("labels").addPaths("schema_settings").build()));
        assertThrows(GcpException.class, () -> service.updateTopic(TOPIC, Map.of("k", "v"), null, null,
                json(PARENT + "/schemas/missing"), List.of("labels", "schemaSettings")));

        assertNull(service.getTopic(TOPIC).getLabels());
        assertEquals(json(SCHEMA), shown());
    }

    @Test
    void restUpdateTakesMaskPathsInBothSpellings() {
        create(json(SCHEMA));

        service.updateTopic(TOPIC, null, null, null, new Values("", "", r1, ""),
                List.of("schemaSettings.firstRevisionId"));
        service.updateTopic(TOPIC, null, null, null, new Values("", "", "", r2),
                List.of("schema_settings.last_revision_id"));
        assertEquals(new Values(SCHEMA, "JSON", r1, r2), shown());

        service.updateTopic(TOPIC, null, null, null, null, List.of("schemaSettings"));
        assertNull(shown());
    }

    // ── Changes to the schema of a topic ───────────────────────────────────────

    @Test
    void aNewRevisionIsUsedAtOnce() {
        create(json(SCHEMA));
        subscribe();
        String r3 = schemas.commit(SCHEMA, SCHEMA, AVRO, record(NAME, ABBR, POPULATION, CAPITAL)).revisionId();

        publish(ALASKA_CAPITAL);

        assertEquals(List.of(schemaAttributes("JSON", r3)), attributes(service.pull(SUBSCRIPTION, 10)));
    }

    @Test
    void aDeletedRevisionIsNoLongerTried() {
        create(json(SCHEMA));
        schemas.deleteRevision(SCHEMA + "@" + r1);

        assertRefused("INVALID_ARGUMENT", NOT_VALID, () -> publish(ALASKA));
        publish(ALASKA_POPULATION);
    }

    @Test
    void aTopicKeepsItsRangeWhenARevisionItNamesIsDeleted() {
        String r3 = schemas.commit(SCHEMA, SCHEMA, AVRO, record(NAME, ABBR, POPULATION, CAPITAL)).revisionId();
        create(new Values(SCHEMA, "JSON", r2, ""));
        service.createTopic(PARENT + "/topics/last", null, null, null, new Values(SCHEMA, "JSON", "", r2));
        subscribe();

        schemas.deleteRevision(SCHEMA + "@" + r2);

        assertEquals(new Values(SCHEMA, "JSON", DELETED_REVISION, ""), shown());
        assertEquals(new Values(SCHEMA, "JSON", "", DELETED_REVISION),
                service.shownSchemaSettings(service.getTopic(PARENT + "/topics/last")));
        // The first revision is older than the deleted start of the range, the third is newer than its deleted end.
        assertRefused("INVALID_ARGUMENT", NOT_VALID, () -> publish(ALASKA));
        publish(ALASKA_CAPITAL);
        assertEquals(List.of(schemaAttributes("JSON", r3)), attributes(service.pull(SUBSCRIPTION, 10)));
        service.createSubscription(PARENT + "/subscriptions/last", PARENT + "/topics/last", 10);
        service.publish(PARENT + "/topics/last", messages(ALASKA_CAPITAL));
        assertEquals(List.of(schemaAttributes("JSON", r1)),
                attributes(service.pull(PARENT + "/subscriptions/last", 10)));
    }

    @Test
    void aTopicWithEveryRevisionOfItsRangeDeletedRefusesEachMessage() {
        String r3 = schemas.commit(SCHEMA, SCHEMA, AVRO, record(NAME, ABBR, POPULATION, CAPITAL)).revisionId();
        create(new Values(SCHEMA, "JSON", r3, ""));

        schemas.deleteRevision(SCHEMA + "@" + r3);

        assertRefused("INVALID_ARGUMENT", NOT_VALID, () -> publish(ALASKA_POPULATION));
    }

    @Test
    void anUpdateKeepsADeletedRevisionTheTopicNamesAndCreateRefusesIt() {
        create(new Values(SCHEMA, "JSON", "", r1));
        schemas.deleteRevision(SCHEMA + "@" + r1);

        update(new Values("", "BINARY", "", ""), "schema_settings.encoding");
        update(new Values(SCHEMA, "JSON", "", r1), "schema_settings");

        assertEquals(new Values(SCHEMA, "JSON", "", DELETED_REVISION), shown());
        assertRefusedLike("NOT_FOUND", "Resource not found \\(resource=schema_id: \\d+revision_id: " + r1 + "\\)\\.",
                () -> service.createTopic(PARENT + "/topics/topic2", null, null, null,
                        new Values(SCHEMA, "JSON", r1, "")));
    }

    @Test
    void aTopicOfADeletedSchemaShowsMarkersAndRefusesToPublish() {
        create(new Values(SCHEMA, "JSON", r1, r2));

        schemas.delete(SCHEMA);

        assertEquals(new Values(DELETED_SCHEMA, "JSON", DELETED_REVISION, DELETED_REVISION), shown());
        assertRefused("NOT_FOUND", DELETED, () -> publish(ALASKA));
        assertRefused("NOT_FOUND", DELETED, () -> publish(utf8("anything")));
    }

    @Test
    void aTopicStaysWithItsDeletedSchemaWhenTheNameIsUsedAgain() {
        create(json(SCHEMA));
        schemas.delete(SCHEMA);

        schemas.create(PARENT, "states", AVRO, record(NAME, ABBR));

        assertEquals(json(DELETED_SCHEMA), shown());
        assertRefused("NOT_FOUND", DELETED, () -> publish(ALASKA));
        service.createTopic(PARENT + "/topics/topic2", null, null, null, json(SCHEMA));
        service.publish(PARENT + "/topics/topic2", messages(ALASKA));
    }

    @Test
    void updatesOfATopicWhoseSchemaIsDeleted() {
        create(json(SCHEMA));
        schemas.delete(SCHEMA);

        update(new Values("", "BINARY", "", ""), "schema_settings.encoding");
        assertEquals(new Values(DELETED_SCHEMA, "BINARY", "", ""), shown());
        update(null, "labels");
        assertEquals(new Values(DELETED_SCHEMA, "BINARY", "", ""), shown());

        assertRefusedLike("NOT_FOUND", "Resource not found \\(resource=schema_id: \\d+revision_id: " + r2 + "\\)\\.",
                () -> update(new Values("", "", r2, ""), "schema_settings.first_revision_id"));
        assertRefused("NOT_FOUND", "Resource not found (resource=" + SCHEMA + ").",
                () -> update(json(SCHEMA), "schema_settings"));
        assertRefused("INVALID_ARGUMENT", "Invalid resource name given (name=" + DELETED_SCHEMA + "). Refer to "
                + "https://cloud.google.com/pubsub/docs/pubsub-basics#resource_names for more information.",
                () -> update(json(DELETED_SCHEMA), "schema_settings"));
    }

    @Test
    void aTopicOfADeletedSchemaWorksAgainOnceItNamesASchemaThatExists() {
        create(json(SCHEMA));
        schemas.delete(SCHEMA);
        schemas.create(PARENT, "states", AVRO, record(NAME, ABBR));

        update(json(SCHEMA), "schema_settings");

        assertEquals(json(SCHEMA), shown());
        publish(ALASKA);
    }

    @Test
    void theSettingsOfADeletedSchemaCanBeCleared() {
        create(json(SCHEMA));
        schemas.delete(SCHEMA);

        update(null, "schema_settings");

        assertNull(shown());
        publish(utf8("anything"));
    }

    private void create(Values settings) {
        service.createTopic(TOPIC, null, null, null, settings);
    }

    private void update(Values requested, String... paths) {
        Topic.Builder topic = Topic.newBuilder().setName(TOPIC);
        if (requested != null) {
            topic.setSchemaSettings(SchemaSettings.newBuilder()
                    .setSchema(requested.schema())
                    .setEncoding(requested.encoding().isEmpty()
                            ? Encoding.ENCODING_UNSPECIFIED : Encoding.valueOf(requested.encoding()))
                    .setFirstRevisionId(requested.firstRevisionId())
                    .setLastRevisionId(requested.lastRevisionId()));
        }
        service.updateTopic(TOPIC, topic.build(), FieldMask.newBuilder().addAllPaths(Arrays.asList(paths)).build());
    }

    private Values shown() {
        return service.shownSchemaSettings(service.getTopic(TOPIC));
    }

    private void subscribe() {
        service.createSubscription(SUBSCRIPTION, TOPIC, 10);
    }

    private void publish(byte[]... data) {
        service.publish(TOPIC, messages(data));
    }

    private static List<PubsubMessage> messages(byte[]... data) {
        return Arrays.stream(data)
                .map(bytes -> PubsubMessage.newBuilder().setData(ByteString.copyFrom(bytes)).build())
                .toList();
    }

    private static List<ByteString> data(List<ReceivedMessage> received) {
        return received.stream().map(message -> message.getMessage().getData()).toList();
    }

    private static List<Map<String, String>> attributes(List<ReceivedMessage> received) {
        return received.stream().map(message -> message.getMessage().getAttributesMap()).toList();
    }

    private static Map<String, String> schemaAttributes(String encoding, String revisionId) {
        return Map.of("googclient_schemaencoding", encoding, "googclient_schemaname", SCHEMA,
                "googclient_schemarevisionid", revisionId);
    }

    private static Values json(String schema) {
        return new Values(schema, "JSON", "", "");
    }

    private static String record(String... fields) {
        return "{\"type\": \"record\", \"name\": \"State\", \"fields\": [" + String.join(", ", fields) + "]}";
    }

    private static byte[] utf8(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    private static void assertRefused(String status, String message, Runnable call) {
        GcpException thrown = assertThrows(GcpException.class, call::run);
        assertEquals(message, thrown.getMessage());
        assertEquals(status, thrown.getGcpStatus());
    }

    private static void assertRefusedLike(String status, String pattern, Runnable call) {
        GcpException thrown = assertThrows(GcpException.class, call::run);
        assertTrue(thrown.getMessage().matches(pattern), thrown.getMessage());
        assertEquals(status, thrown.getGcpStatus());
    }

    /** A live topic whose settings another thread clears right after the first read. */
    private static final class ClearedAfterOneRead extends StoredTopic {

        private ClearedAfterOneRead(StoredTopic topic) {
            super(topic.getName());
            setCreationId(topic.getCreationId());
            setSchemaSettings(topic.getSchemaSettings());
        }

        @Override
        public StoredSchemaSettings getSchemaSettings() {
            StoredSchemaSettings settings = super.getSchemaSettings();
            setSchemaSettings(null);
            return settings;
        }
    }
}
