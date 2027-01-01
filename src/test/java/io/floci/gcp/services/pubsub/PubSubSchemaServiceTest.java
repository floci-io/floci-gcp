package io.floci.gcp.services.pubsub;

import io.floci.core.storage.InMemoryStorage;
import io.floci.gcp.core.common.GcpException;
import io.floci.gcp.services.iam.IamServices;
import io.floci.gcp.services.pubsub.PubSubSchemaService.Revision;
import io.floci.gcp.services.pubsub.model.StoredSchema;
import io.floci.gcp.services.pubsub.model.StoredSchemaRevision;
import io.floci.gcp.services.pubsub.model.StoredSchemaSettings;
import io.floci.gcp.testing.ThreadStates;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Comparator;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The texts and the order of the checks are what Pub/Sub answered to the same requests. */
class PubSubSchemaServiceTest {

    private static final String PARENT = "projects/p1";
    private static final String NAME = PARENT + "/schemas/states";
    private static final String AVRO = "AVRO";
    private static final String V1 = """
            {"type": "record", "name": "State", "fields": [{"name": "name", "type": "string"}]}""";
    private static final String V2 = """
            {"type": "record", "name": "State", "fields": [{"name": "name", "type": "string"},
             {"name": "population", "type": "long", "default": 0}]}""";
    private static final String INCOMPATIBLE = """
            {"type": "record", "name": "State", "fields": [{"name": "name", "type": "string"},
             {"name": "capital", "type": "string"}]}""";
    private static final String NAME_HELP =
            " Refer to https://cloud.google.com/pubsub/docs/pubsub-basics#resource_names for more information.";
    private static final String SCHEMA_HELP =
            " Refer to https://cloud.google.com/pubsub/docs/schemas for more information.";
    private static final Duration PATIENCE = Duration.ofSeconds(10);

    private final MutableClock clock = new MutableClock(Instant.parse("2026-01-01T00:00:00.123456Z"));
    private final AtomicInteger made = new AtomicInteger();
    private final Queue<String> nextIds = new ArrayDeque<>();
    private PubSubSchemaService service;

    @BeforeEach
    void setUp() {
        service = new PubSubSchemaService(new InMemoryStorage<>(), clock, IamServices.inMemory(), this::nextId);
    }

    private String nextId() {
        String forced = nextIds.poll();
        return forced != null ? forced : String.format("%08x", made.incrementAndGet());
    }

    @Test
    void createReturnsTheFirstRevisionUnderThePlainName() {
        Revision created = service.create(PARENT, "states", AVRO, V1);

        assertEquals(new Revision(NAME, AVRO, "00000001", V1, "2026-01-01T00:00:00.123Z"), created);
        assertEquals(created, service.get(NAME));
    }

    @Test
    void createRefusesANameThatExists() {
        service.create(PARENT, "states", AVRO, V1);

        assertRefused("ALREADY_EXISTS", "Resource already exists in the project (resource=" + NAME + ").",
                () -> service.create(PARENT, "states", AVRO, V2));
    }

    @ParameterizedTest
    @ValueSource(strings = {"ab", "1states", "googstates", "GOOGstates", "Googstates", "states/x", "",
            "states x", "states@x"})
    void createRefusesAnIdThatIsNotAResourceId(String id) {
        assertRefused("INVALID_ARGUMENT", "Invalid resource name given (name=" + PARENT + "/schemas/" + id + ")."
                + NAME_HELP, () -> service.create(PARENT, id, AVRO, V1));
    }

    @ParameterizedTest
    @ValueSource(strings = {"ab", "googstates", "GOOGstates", "Googstates"})
    void everyMethodRefusesAnIdThatIsNotAResourceId(String id) {
        String name = PARENT + "/schemas/" + id;
        String pinned = name + "@00000001";

        assertInvalidName(name, () -> service.get(name));
        assertInvalidName(pinned, () -> service.get(pinned));
        assertInvalidName(name, () -> service.listRevisions(name));
        assertInvalidName(name, () -> service.commit(name, name, AVRO, V1));
        assertInvalidName(name, () -> service.rollback(name, "00000001"));
        assertInvalidName(pinned, () -> service.deleteRevision(pinned));
        assertInvalidName(name, () -> service.delete(name));
        assertInvalidName(name, () -> service.requireForPolicy(name));
        assertInvalidName(name, () -> service.validateMessage(PARENT, name, null, null, AvroMessages.Encoding.JSON,
                "{}".getBytes(StandardCharsets.UTF_8)));
        assertInvalidName(name, () -> service.bind("projects/p1/topics/topic1", null,
                new TopicSchemaSettings.Values(name, "JSON", "", ""), TopicSchemaSettings.Named.ALL));
    }

    @Test
    void aSchemaSavedUnderGoogInAnotherCaseStaysUsableUntilItIsDeleted() {
        InMemoryStorage<String, StoredSchema> store = new InMemoryStorage<>();
        String name = PARENT + "/schemas/GOOGstates";
        StoredSchema saved = new StoredSchema(name, AVRO);
        saved.setRevisions(List.of(new StoredSchemaRevision("aaaaaaaa", V1, "2026-01-01T00:00:00Z")));
        store.put(name, saved);
        service = new PubSubSchemaService(store, clock, IamServices.inMemory(), this::nextId);

        assertEquals("aaaaaaaa", service.get(name).revisionId());
        assertEquals("aaaaaaaa", service.get(name + "@aaaaaaaa").revisionId());
        String second = service.commit(name, name, AVRO, V2).revisionId();
        String third = service.rollback(name, "aaaaaaaa").revisionId();
        service.deleteRevision(name + "@" + second);
        assertEquals(List.of(third, "aaaaaaaa"),
                service.listRevisions(name).stream().map(Revision::revisionId).toList());
        service.requireForPolicy(name);
        service.validateMessage(PARENT, name, null, null, AvroMessages.Encoding.JSON,
                "{\"name\": \"Alaska\"}".getBytes(StandardCharsets.UTF_8));
        assertEquals(name, service.bind("projects/p1/topics/topic1", null,
                new TopicSchemaSettings.Values(name, "JSON", "", ""), TopicSchemaSettings.Named.ALL).getSchema());

        service.delete(name);

        assertInvalidName(name, () -> service.get(name));
        assertInvalidName(name, () -> service.create(PARENT, "GOOGstates", AVRO, V1));
    }

    @Test
    void createTakesAnIdOfUpTo255Characters() {
        service.create(PARENT, "a".repeat(255), AVRO, V1);

        assertRefused("INVALID_ARGUMENT", "Invalid resource name given (name=" + PARENT + "/schemas/"
                + "a".repeat(256) + ")." + NAME_HELP, () -> service.create(PARENT, "a".repeat(256), AVRO, V1));
    }

    @Test
    void createRefusesAParentThatIsNotAProject() {
        assertRefused("INVALID_ARGUMENT", "Invalid resource name given (name=p1/schemas/states)." + NAME_HELP,
                () -> service.create("p1", "states", AVRO, V1));
    }

    @Test
    void createChecksTheIdThenTheTypeThenTheDefinitionThenTheName() {
        service.create(PARENT, "states", AVRO, V1);

        assertRefused("INVALID_ARGUMENT", "Invalid resource name given (name=" + PARENT + "/schemas/ab)."
                + NAME_HELP, () -> service.create(PARENT, "ab", "TYPE_UNSPECIFIED", "not json"));
        assertRefused("INVALID_ARGUMENT", "The schema's type must be specified.",
                () -> service.create(PARENT, "states", "TYPE_UNSPECIFIED", "not json"));
        assertRefused("INVALID_ARGUMENT", "AVRO schema definition is not valid: Tried to parse invalid JSON.",
                () -> service.create(PARENT, "states", AVRO, "not json"));
    }

    /** floci's own answer: Pub/Sub takes Protocol Buffer schemas. */
    @Test
    void protocolBufferSchemaIsUnimplemented() {
        assertRefused("UNIMPLEMENTED", "floci-gcp supports AVRO schemas only, not PROTOCOL_BUFFER.",
                () -> service.create(PARENT, "states", "PROTOCOL_BUFFER", "syntax = \"proto3\"; message M {}"));
        assertRefused("UNIMPLEMENTED", "floci-gcp supports AVRO schemas only, not PROTOCOL_BUFFER.",
                () -> service.validateSchema(PARENT, "PROTOCOL_BUFFER", "syntax = \"proto3\"; message M {}"));
    }

    @Test
    void getTakesARevisionAfterTheNameAndAnswersUnderThatName() {
        service.create(PARENT, "states", AVRO, V1);
        service.commit(NAME, NAME, AVRO, V2);

        assertEquals(new Revision(NAME, AVRO, "00000002", V2, "2026-01-01T00:00:00.123Z"), service.get(NAME));
        assertEquals(new Revision(NAME + "@00000001", AVRO, "00000001", V1, "2026-01-01T00:00:00.123Z"),
                service.get(NAME + "@00000001"));
    }

    @Test
    void getReportsWhatItDidNotFindUnderTheNameItWasGiven() {
        service.create(PARENT, "states", AVRO, V1);

        assertRefused("NOT_FOUND", "Resource not found (resource=" + PARENT + "/schemas/missing).",
                () -> service.get(PARENT + "/schemas/missing"));
        assertRefused("NOT_FOUND", "Resource not found (resource=" + NAME + "@deadbeef).",
                () -> service.get(NAME + "@deadbeef"));
        assertRefused("INVALID_ARGUMENT", "Invalid resource name given (name=" + NAME + "@)." + NAME_HELP,
                () -> service.get(NAME + "@"));
        assertRefused("INVALID_ARGUMENT", "Invalid resource name given (name=bogus)." + NAME_HELP,
                () -> service.get("bogus"));
    }

    @Test
    void listReturnsTheNewestRevisionOfEachSchemaOfTheProject() {
        service.create(PARENT, "states", AVRO, V1);
        service.create(PARENT, "cities", AVRO, V1);
        service.create("projects/p2", "elsewhere", AVRO, V1);
        service.commit(NAME, NAME, AVRO, V2);

        assertEquals(List.of(PARENT + "/schemas/cities@00000002", NAME + "@00000004"),
                service.list(PARENT).stream().map(schema -> schema.name() + "@" + schema.revisionId()).toList());
        assertRefused("INVALID_ARGUMENT", "Invalid resource name given (name=bogus)." + NAME_HELP,
                () -> service.list("bogus"));
    }

    @Test
    void listRevisionsIsNewestFirstAndNamesEachRevision() {
        service.create(PARENT, "states", AVRO, V1);
        service.commit(NAME, NAME, AVRO, V2);

        List<String> expected = List.of(NAME + "@00000002", NAME + "@00000001");
        assertEquals(expected, service.listRevisions(NAME).stream().map(Revision::name).toList());
        assertEquals(expected, service.listRevisions(NAME + "@00000001").stream().map(Revision::name).toList());
        assertRefused("NOT_FOUND", "Resource not found (resource=" + PARENT + "/schemas/missing).",
                () -> service.listRevisions(PARENT + "/schemas/missing"));
    }

    @Test
    void commitAddsARevisionEvenForTheSameDefinition() {
        service.create(PARENT, "states", AVRO, V1);

        Revision committed = service.commit(NAME, NAME, AVRO, V1);

        assertEquals(new Revision(NAME + "@00000002", AVRO, "00000002", V1, "2026-01-01T00:00:00.123Z"), committed);
        assertEquals(2, service.listRevisions(NAME).size());
    }

    @Test
    void commitGoesToTheSchemaThatTheBodyNamesAndIgnoresARevisionAfterIt() {
        service.create(PARENT, "states", AVRO, V1);
        service.create(PARENT, "cities", AVRO, V1);
        String cities = PARENT + "/schemas/cities";

        Revision committed = service.commit(NAME, cities + "@deadbeef", AVRO, V2);

        assertEquals(cities + "@00000003", committed.name());
        assertEquals(1, service.listRevisions(NAME).size());
        assertEquals(2, service.listRevisions(cities).size());
        assertEquals(cities + "@00000004", service.commit("bogus", cities, AVRO, V1).name());
    }

    @Test
    void commitReportsAMissingSchemaUnderTheNameOfTheRequest() {
        service.create(PARENT, "states", AVRO, V1);

        assertRefused("NOT_FOUND", "Resource not found (resource=" + NAME + ").",
                () -> service.commit(NAME, PARENT + "/schemas/missing", AVRO, V2));
        assertRefused("INVALID_ARGUMENT", "Invalid resource name given (name=)." + NAME_HELP,
                () -> service.commit(NAME, "", AVRO, V2));
    }

    @Test
    void commitRefusesADefinitionThatDoesNotFitTheNewestRevision() {
        service.create(PARENT, "states", AVRO, V1);

        assertRefused("FAILED_PRECONDITION", "Compatibility checking failed to commit a schema revision for "
                + "(schema=\"" + NAME + "\"). (reason=\"Revision is incompatible with previous revision: 00000001. "
                + "Failed with error: Presence of non-optional field capital is inconsistent.)." + SCHEMA_HELP,
                () -> service.commit(NAME, NAME, AVRO, INCOMPATIBLE));
        assertEquals(1, service.listRevisions(NAME).size());
    }

    @Test
    void schemaHoldsTwentyRevisionsAndTheLimitIsCheckedAfterTheDefinitionAndBeforeTheFit() {
        service.create(PARENT, "states", AVRO, V1);
        for (int number = 2; number <= PubSubSchemaService.MOST_REVISIONS; number++) {
            service.commit(NAME, NAME, AVRO, number % 2 == 0 ? V2 : V1);
        }
        String exhausted = "You have exceeded your revisions per schema quota (schema=\"" + NAME + "\"). "
                + "Refer to https://cloud.google.com/pubsub/quotas for more information.";

        assertRefused("RESOURCE_EXHAUSTED", exhausted, () -> service.commit(NAME, NAME, AVRO, V1));
        assertRefused("RESOURCE_EXHAUSTED", exhausted, () -> service.commit(NAME, NAME, AVRO, INCOMPATIBLE));
        assertRefused("RESOURCE_EXHAUSTED", exhausted, () -> service.rollback(NAME, "00000001"));
        assertRefused("INVALID_ARGUMENT", "AVRO schema definition is not valid: Tried to parse invalid JSON.",
                () -> service.commit(NAME, NAME, AVRO, "x"));
        assertRefused("NOT_FOUND", "Resource not found (resource=" + NAME + ").",
                () -> service.rollback(NAME, "deadbeef"));
        assertEquals(PubSubSchemaService.MOST_REVISIONS, service.listRevisions(NAME).size());
    }

    @Test
    void rollbackAddsARevisionWithTheDefinitionOfAnOlderOne() {
        service.create(PARENT, "states", AVRO, V1);
        service.commit(NAME, NAME, AVRO, V2);

        Revision rolledBack = service.rollback(NAME, "00000001");

        assertEquals(new Revision(NAME + "@00000003", AVRO, "00000003", V1, "2026-01-01T00:00:00.123Z"), rolledBack);
        assertEquals(V1, service.get(NAME).definition());
        assertEquals(3, service.listRevisions(NAME).size());
    }

    @Test
    void rollbackRefusesTheNewestRevisionAndOneItDoesNotHave() {
        service.create(PARENT, "states", AVRO, V1);
        service.commit(NAME, NAME, AVRO, V2);

        assertRefused("FAILED_PRECONDITION", "Cannot rollback to the latest revision: (schema=\"" + NAME
                + "@00000001\")." + SCHEMA_HELP, () -> service.rollback(NAME + "@00000001", "00000002"));
        assertRefused("NOT_FOUND", "Resource not found (resource=" + NAME + ").",
                () -> service.rollback(NAME, "deadbeef"));
        assertRefused("INVALID_ARGUMENT", "Request contains an invalid argument.", () -> service.rollback(NAME, ""));
        assertRefused("NOT_FOUND", "Resource not found (resource=" + PARENT + "/schemas/missing).",
                () -> service.rollback(PARENT + "/schemas/missing", "deadbeef"));
        assertRefused("INVALID_ARGUMENT", "Invalid resource name given (name=bogus)." + NAME_HELP,
                () -> service.rollback("bogus", "00000001"));
    }

    @Test
    void deleteRevisionRemovesOneRevisionAndTheNextNewestBecomesTheSchema() {
        service.create(PARENT, "states", AVRO, V1);
        service.commit(NAME, NAME, AVRO, V2);

        Revision deleted = service.deleteRevision(NAME + "@00000002");

        assertEquals(NAME + "@00000002", deleted.name());
        assertEquals("00000001", service.get(NAME).revisionId());
        assertEquals(1, service.listRevisions(NAME).size());
    }

    @Test
    void deleteRevisionNeedsARevisionAndKeepsTheLastOne() {
        service.create(PARENT, "states", AVRO, V1);
        String onlyOne = "This schema contains only one revision, which can only be deleted by deleting the parent "
                + "schema: (schema=\"%s\")." + SCHEMA_HELP;

        assertRefused("INVALID_ARGUMENT", "Request contains an invalid argument.", () -> service.deleteRevision(NAME));
        assertRefused("FAILED_PRECONDITION", onlyOne.formatted(NAME + "@00000001"),
                () -> service.deleteRevision(NAME + "@00000001"));
        assertRefused("FAILED_PRECONDITION", onlyOne.formatted(NAME + "@deadbeef"),
                () -> service.deleteRevision(NAME + "@deadbeef"));
        service.commit(NAME, NAME, AVRO, V2);
        assertRefused("NOT_FOUND", "Resource not found (resource=" + NAME + "@deadbeef).",
                () -> service.deleteRevision(NAME + "@deadbeef"));
        assertRefused("NOT_FOUND", "Resource not found (resource=" + PARENT + "/schemas/missing@deadbeef).",
                () -> service.deleteRevision(PARENT + "/schemas/missing@deadbeef"));
        assertRefused("INVALID_ARGUMENT", "Invalid resource name given (name=bogus@00000001)." + NAME_HELP,
                () -> service.deleteRevision("bogus@00000001"));
    }

    @Test
    void deleteRemovesTheSchemaAndRefusesANameWithARevision() {
        service.create(PARENT, "states", AVRO, V1);

        assertRefused("INVALID_ARGUMENT", "Invalid resource name given (name=" + NAME + "@00000001)." + NAME_HELP,
                () -> service.delete(NAME + "@00000001"));
        service.delete(NAME);

        assertRefused("NOT_FOUND", "Resource not found (resource=" + NAME + ").", () -> service.get(NAME));
        assertRefused("NOT_FOUND", "Resource not found (resource=" + NAME + ").", () -> service.delete(NAME));
        assertEquals(NAME, service.create(PARENT, "states", AVRO, V2).name());
    }

    @Test
    void validateSchemaChecksTheParentThenTheTypeThenTheDefinition() {
        service.validateSchema(PARENT, AVRO, V1);

        assertRefused("INVALID_ARGUMENT", "Request contains an invalid argument.",
                () -> service.validateSchema("bogus", AVRO, V1));
        assertRefused("INVALID_ARGUMENT", "The schema's type must be specified.",
                () -> service.validateSchema(PARENT, null, V1));
        assertRefused("INVALID_ARGUMENT", "AVRO schema definition is not valid: Tried to parse invalid JSON.",
                () -> service.validateSchema(PARENT, AVRO, "not json"));
    }

    @Test
    void validateMessageUsesTheNamedSchemaOrRevisionOrTheGivenDefinition() {
        service.create(PARENT, "states", AVRO, V2);
        service.commit(NAME, NAME, AVRO, V1);
        byte[] withoutPopulation = "{\"name\": \"Alaska\"}".getBytes(StandardCharsets.UTF_8);

        service.validateMessage(PARENT, NAME, null, null, AvroMessages.Encoding.JSON, withoutPopulation);
        service.validateMessage(PARENT, "", AVRO, V1, AvroMessages.Encoding.JSON, withoutPopulation);
        service.validateMessage(PARENT, "", AVRO, V1, AvroMessages.Encoding.BINARY, new byte[] {2, 'A'});
        assertRefused("INVALID_ARGUMENT", "Invalid data in message: Field was not found in JSON object: population.",
                () -> service.validateMessage(PARENT, NAME + "@00000001", null, null, AvroMessages.Encoding.JSON,
                        withoutPopulation));
        assertRefused("NOT_FOUND", "Resource not found (resource=" + NAME + "@deadbeef).",
                () -> service.validateMessage(PARENT, NAME + "@deadbeef", null, null, AvroMessages.Encoding.JSON,
                        withoutPopulation));
    }

    @Test
    void validateMessageChecksTheParentThenTheEncodingThenTheSchema() {
        byte[] message = "{}".getBytes(StandardCharsets.UTF_8);
        String noEncoding = "You have passed an invalid argument to the service (argument=Invalid message encoding "
                + "type: ENCODING_UNSPECIFIED).";

        assertRefused("INVALID_ARGUMENT", "Invalid resource name given (name=bogus)." + NAME_HELP,
                () -> service.validateMessage("bogus", "", null, null, null, message));
        assertRefused("INVALID_ARGUMENT", noEncoding,
                () -> service.validateMessage(PARENT, "", null, null, null, message));
        assertRefused("INVALID_ARGUMENT", noEncoding,
                () -> service.validateMessage(PARENT, PARENT + "/schemas/missing", null, null, null, message));
        assertRefused("INVALID_ARGUMENT", noEncoding,
                () -> service.validateMessage(PARENT, "", AVRO, "x", null, message));
        assertRefused("INVALID_ARGUMENT", "You have passed an invalid argument to the service (argument=Must provide "
                + "either a schema name or an inline Schema object.).",
                () -> service.validateMessage(PARENT, "", null, null, AvroMessages.Encoding.JSON, message));
        assertRefused("INVALID_ARGUMENT", "The schema's type must be specified.",
                () -> service.validateMessage(PARENT, "", "TYPE_UNSPECIFIED", V1, AvroMessages.Encoding.JSON, message));
        assertRefused("INVALID_ARGUMENT", "Invalid resource name given (name=bogus)." + NAME_HELP,
                () -> service.validateMessage(PARENT, "bogus", null, null, AvroMessages.Encoding.JSON, message));
    }

    @Test
    void revisionIdThatTheSchemaAlreadyHasIsDrawnAgain() {
        service.create(PARENT, "states", AVRO, V1);
        nextIds.add("00000001");
        nextIds.add("0000abcd");

        assertEquals("0000abcd", service.commit(NAME, NAME, AVRO, V2).revisionId());
    }

    /** Without the lock both creates would find the name free, and the second would replace the first schema. */
    @Test
    void createThatStartsDuringAnotherOfTheSameNameWaitsForItAndIsRefused() throws Exception {
        AtomicReference<String> refusal = new AtomicReference<>();
        Paused first = pauseAtNextClockRead(() -> service.create(PARENT, "states", AVRO, V1));

        Thread second = start(() -> {
            try {
                service.create(PARENT, "states", AVRO, V2);
            } catch (GcpException e) {
                refusal.set(e.getGcpStatus());
            }
        });
        ThreadStates.awaitBlocked(second);
        first.resume();
        second.join(PATIENCE);

        assertNull(first.failure.get());
        assertEquals("ALREADY_EXISTS", refusal.get());
        assertEquals(List.of(V1), service.listRevisions(NAME).stream().map(Revision::definition).toList());
    }

    /**
     * The first commit stops inside the service, at the point where it has read the schema and not yet written
     * it. Without the lock the second commit would read the same record, and one of the two revisions would be lost.
     */
    @Test
    void commitThatStartsDuringAnotherWaitsForItAndBothRevisionsAreKept() throws Exception {
        service.create(PARENT, "states", AVRO, V1);
        Paused first = pauseAtNextClockRead(() -> service.commit(NAME, NAME, AVRO, V2));

        Thread second = start(() -> service.commit(NAME, NAME, AVRO, V1));
        ThreadStates.awaitBlocked(second);
        first.resume();
        second.join(PATIENCE);

        assertEquals(List.of(V1, V2, V1), service.listRevisions(NAME).reversed().stream()
                .map(Revision::definition).toList());
    }

    /** Without the lock the commit would write back the schema that the delete had just removed. */
    @Test
    void deleteThatStartsDuringACommitWaitsForItAndTheSchemaStaysDeleted() throws Exception {
        service.create(PARENT, "states", AVRO, V1);
        Paused commit = pauseAtNextClockRead(() -> service.commit(NAME, NAME, AVRO, V2));

        Thread delete = start(() -> service.delete(NAME));
        ThreadStates.awaitBlocked(delete);
        commit.resume();
        delete.join(PATIENCE);

        assertNull(commit.failure.get());
        assertRefused("NOT_FOUND", "Resource not found (resource=" + NAME + ").", () -> service.get(NAME));
    }

    /** Without the lock the rollback would write back the revision that the delete had just removed. */
    @Test
    void deleteRevisionThatStartsDuringARollbackWaitsForItAndTheRevisionStaysDeleted() throws Exception {
        service.create(PARENT, "states", AVRO, V1);
        service.commit(NAME, NAME, AVRO, V2);
        Paused rollback = pauseAtNextClockRead(() -> service.rollback(NAME, "00000001"));

        Thread deleteRevision = start(() -> service.deleteRevision(NAME + "@00000001"));
        ThreadStates.awaitBlocked(deleteRevision);
        rollback.resume();
        deleteRevision.join(PATIENCE);

        assertEquals(List.of("00000003", "00000002"),
                service.listRevisions(NAME).stream().map(Revision::revisionId).toList());
    }

    /** Runs the call on its own thread and returns once it holds the service lock, stopped at its clock read. */
    private Paused pauseAtNextClockRead(Runnable call) throws InterruptedException {
        CountDownLatch reached = new CountDownLatch(1);
        CountDownLatch resumed = new CountDownLatch(1);
        clock.onNextRead(() -> {
            reached.countDown();
            try {
                assertTrue(resumed.await(PATIENCE.toSeconds(), TimeUnit.SECONDS));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
        });
        Paused paused = new Paused(resumed);
        paused.thread = start(() -> {
            try {
                call.run();
            } catch (RuntimeException e) {
                paused.failure.set(e);
            }
        });
        assertTrue(reached.await(PATIENCE.toSeconds(), TimeUnit.SECONDS));
        return paused;
    }

    private static Thread start(Runnable call) {
        Thread thread = new Thread(call);
        thread.start();
        return thread;
    }

    private static final class Paused {
        private final CountDownLatch resumed;
        private final AtomicReference<RuntimeException> failure = new AtomicReference<>();
        private Thread thread;

        private Paused(CountDownLatch resumed) {
            this.resumed = resumed;
        }

        void resume() throws InterruptedException {
            resumed.countDown();
            thread.join(PATIENCE);
        }
    }

    @Test
    void aRecordStoredWithoutRevisionNumbersKeepsTheOrderOfItsRevisions() {
        InMemoryStorage<String, StoredSchema> store = new InMemoryStorage<>();
        StoredSchema stored = new StoredSchema(NAME, AVRO);
        stored.setRevisions(List.of(new StoredSchemaRevision("aaaaaaaa", V1, "2026-01-01T00:00:00Z"),
                new StoredSchemaRevision("bbbbbbbb", V2, "2026-01-01T00:00:01Z")));
        store.put(NAME, stored);
        service = new PubSubSchemaService(store, clock, IamServices.inMemory(), this::nextId);
        StoredSchemaSettings last = service.bind("projects/p1/topics/topic1", null,
                new TopicSchemaSettings.Values(NAME, "JSON", "", "bbbbbbbb"), TopicSchemaSettings.Named.ALL);
        assertRefused("INVALID_ARGUMENT", "You have passed an invalid argument to the service (argument=Last "
                + "revision: aaaaaaaais older than first revision: bbbbbbbb).",
                () -> service.bind("projects/p1/topics/topic2", null,
                        new TopicSchemaSettings.Values(NAME, "JSON", "bbbbbbbb", "aaaaaaaa"),
                        TopicSchemaSettings.Named.ALL));

        String third = service.commit(NAME, NAME, AVRO, V2).revisionId();
        service.deleteRevision(NAME + "@bbbbbbbb");

        List<Long> orders =
                store.get(NAME).orElseThrow().getRevisions().stream().map(StoredSchemaRevision::getOrder).toList();
        assertEquals(1L, orders.getFirst());
        assertTrue(orders.getLast() > 2L, orders.toString());
        assertEquals(new TopicSchemaSettings.Values(NAME, "JSON", "", "_deleted-schema-revision_"),
                service.shown(last));
        assertEquals(List.of("aaaaaaaa"),
                service.revisionsFor(last, List.of("{\"name\": \"Alaska\"}".getBytes(StandardCharsets.UTF_8))));
        assertRefused("INVALID_ARGUMENT", "You have passed an invalid argument to the service (argument=Last "
                + "revision: aaaaaaaais older than first revision: " + third + ").",
                () -> service.bind("projects/p1/topics/topic2", null,
                        new TopicSchemaSettings.Values(NAME, "JSON", third, "aaaaaaaa"),
                        TopicSchemaSettings.Named.ALL));
    }

    @Test
    void aRevisionMadeAfterARestartSortsAfterTheStoredOnesWhileTheClockStandsStill() {
        InMemoryStorage<String, StoredSchema> store = new InMemoryStorage<>();
        service = new PubSubSchemaService(store, clock, IamServices.inMemory(), this::nextId);
        service.create(PARENT, "states", AVRO, V1);
        service.commit(NAME, NAME, AVRO, V2);

        service = new PubSubSchemaService(store, clock, IamServices.inMemory(), this::nextId);
        service.commit(NAME, NAME, AVRO, V2);
        service.create(PARENT, "others", AVRO, V1);

        List<Long> orders = store.scan(key -> true).stream()
                .sorted(Comparator.comparing(StoredSchema::getName).reversed())
                .flatMap(schema -> schema.getRevisions().stream()).map(StoredSchemaRevision::getOrder).toList();
        assertEquals(4, orders.size());
        assertEquals(orders.stream().sorted().distinct().toList(), orders);
    }

    private static void assertInvalidName(String name, Runnable call) {
        assertRefused("INVALID_ARGUMENT", "Invalid resource name given (name=" + name + ")." + NAME_HELP, call);
    }

    private static void assertRefused(String status, String message, Runnable call) {
        GcpException thrown = assertThrows(GcpException.class, call::run);
        assertEquals(message, thrown.getMessage());
        assertEquals(status, thrown.getGcpStatus());
    }
}
