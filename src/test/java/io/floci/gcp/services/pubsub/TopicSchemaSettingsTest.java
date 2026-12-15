package io.floci.gcp.services.pubsub;

import io.floci.gcp.core.common.GcpException;
import io.floci.gcp.services.pubsub.TopicSchemaSettings.Values;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** The REST form of topic schema settings. The refusal texts are the ones real Pub/Sub answered. */
class TopicSchemaSettingsTest {

    private static final String SCHEMA = "projects/p1/schemas/states";

    @Test
    void readsTheSettingsOfARestTopic() {
        Map<String, Object> topic = Map.of("schemaSettings", Map.of("schema", SCHEMA, "encoding", "JSON",
                "firstRevisionId", "aaaaaaaa", "lastRevisionId", "bbbbbbbb"));

        assertEquals(new Values(SCHEMA, "JSON", "aaaaaaaa", "bbbbbbbb"), TopicSchemaSettings.fromRest(topic, ""));
    }

    @Test
    void readsTheProtoFieldNamesToo() {
        Map<String, Object> topic = Map.of("schema_settings", Map.of("schema", SCHEMA, "encoding", "BINARY",
                "first_revision_id", "aaaaaaaa", "last_revision_id", "bbbbbbbb"));

        assertEquals(new Values(SCHEMA, "BINARY", "aaaaaaaa", "bbbbbbbb"), TopicSchemaSettings.fromRest(topic, ""));
    }

    @Test
    void readsATopicWithoutSettingsAsNone() {
        Map<String, Object> withNull = new HashMap<>();
        withNull.put("schemaSettings", null);

        assertNull(TopicSchemaSettings.fromRest(Map.of("labels", Map.of()), ""));
        assertNull(TopicSchemaSettings.fromRest(withNull, ""));
        assertNull(TopicSchemaSettings.fromRest(null, ""));
    }

    @Test
    void readsEmptySettingsAsSettingsWithNothingSet() {
        assertEquals(new Values("", "", "", ""), TopicSchemaSettings.fromRest(Map.of("schemaSettings", Map.of()), ""));
    }

    @Test
    void readsTheEncodingByNumberAndInAnyCase() {
        assertEquals("BINARY", encodingOf(2));
        assertEquals("JSON", encodingOf("json"));
        assertEquals("", encodingOf("ENCODING_UNSPECIFIED"));
        assertEquals("", encodingOf(0));
    }

    @Test
    void refusesAnEncodingThatIsNoValue() {
        assertRefused("Invalid value at 'schema_settings.encoding' (type.googleapis.com/google.pubsub.v1.Encoding), "
                + "\"NOPE\"", Map.of("schemaSettings", Map.of("encoding", "NOPE")), "");
    }

    @Test
    void refusesAKeyThatIsNoField() {
        assertRefused("Invalid JSON payload received. Unknown name \"bogus\" at 'topic.schema_settings': "
                + "Cannot find field.", Map.of("schemaSettings", Map.of("schema", SCHEMA, "bogus", 1)), "topic");
    }

    @Test
    void refusesSettingsThatAreNoObject() {
        assertRefused("Invalid value at 'topic.schema_settings' (type.googleapis.com/google.pubsub.v1.SchemaSettings),"
                + " \"x\"", Map.of("schemaSettings", "x"), "topic");
    }

    @Test
    void takesEachFieldFromTheLaterSpellingThatHasItWhenABodyHasBoth() {
        Map<String, Object> full = Map.of("schema", SCHEMA, "encoding", "JSON", "firstRevisionId", "aaaaaaaa",
                "lastRevisionId", "bbbbbbbb");
        Map<String, Object> nothing = new LinkedHashMap<>();
        nothing.put("schema", null);
        nothing.put("encoding", null);
        nothing.put("firstRevisionId", null);
        nothing.put("lastRevisionId", null);
        Values asInFull = new Values(SCHEMA, "JSON", "aaaaaaaa", "bbbbbbbb");

        assertEquals(new Values(SCHEMA + "2", "BINARY", "cccccccc", "dddddddd"),
                both(full, Map.of("schema", SCHEMA + "2", "encoding", "BINARY", "first_revision_id", "cccccccc",
                        "last_revision_id", "dddddddd")));
        assertEquals(new Values(SCHEMA, "BINARY", "aaaaaaaa", "bbbbbbbb"), both(full, Map.of("encoding", "BINARY")));
        assertEquals(asInFull, both(Map.of("encoding", "BINARY"), full));
        assertEquals(asInFull, both(full, Map.of()));
        assertEquals(asInFull, both(full, nothing));
        assertEquals(asInFull, both(full, null));
        assertEquals(asInFull, both(null, full));
        assertEquals(new Values("", "", "aaaaaaaa", "bbbbbbbb"),
                both(full, Map.of("schema", "", "encoding", "ENCODING_UNSPECIFIED")));
    }

    @Test
    void takesTheLaterSpellingOfARevision() {
        Map<String, Object> revisions = new LinkedHashMap<>();
        revisions.put("firstRevisionId", "aaaaaaaa");
        revisions.put("first_revision_id", "bbbbbbbb");

        assertEquals("bbbbbbbb",
                TopicSchemaSettings.fromRest(Map.of("schemaSettings", revisions), "").firstRevisionId());
    }

    @Test
    void refusesAListWhereOneValueGoes() {
        assertRefused("Invalid JSON payload received. Unknown name \"schemaSettings\": Proto field is not "
                + "repeating, cannot start list.", Map.of("schemaSettings", List.of()), "");
        assertRefused("Invalid JSON payload received. Unknown name \"schema\" at 'schema_settings': Proto field is "
                + "not repeating, cannot start list.", Map.of("schemaSettings", Map.of("schema", List.of(SCHEMA))), "");
    }

    @Test
    void refusesAnObjectWhereAScalarGoes() {
        assertRefused("Invalid value at 'schema_settings' (schema), Starting an object on a scalar field",
                Map.of("schemaSettings", Map.of("schema", Map.of())), "");
        assertRefused("Invalid value at 'schema_settings' (encoding), Starting an object on a scalar field",
                Map.of("schemaSettings", Map.of("encoding", Map.of())), "");
    }

    @Test
    void refusesANumberWhereTextGoes() {
        assertRefused("Invalid value at 'schema_settings.schema' (TYPE_STRING), 5",
                Map.of("schemaSettings", Map.of("schema", 5)), "");
        assertRefused("Invalid value at 'schema_settings.first_revision_id' (TYPE_STRING), 5",
                Map.of("schemaSettings", Map.of("firstRevisionId", 5)), "");
        assertRefused("Invalid value at 'schema_settings' (type.googleapis.com/google.pubsub.v1.SchemaSettings), 5",
                Map.of("schemaSettings", 5), "");
    }

    @Test
    void writesOnlyTheRevisionsThatAreSet() {
        assertEquals(Map.of("schema", SCHEMA, "encoding", "JSON"),
                TopicSchemaSettings.toRest(new Values(SCHEMA, "JSON", "", "")));
        assertEquals(Map.of("schema", SCHEMA, "encoding", "JSON", "firstRevisionId", "aaaaaaaa", "lastRevisionId",
                "bbbbbbbb"), TopicSchemaSettings.toRest(new Values(SCHEMA, "JSON", "aaaaaaaa", "bbbbbbbb")));
    }

    private static String encodingOf(Object encoding) {
        return TopicSchemaSettings.fromRest(Map.of("schemaSettings", Map.of("encoding", encoding)), "").encoding();
    }

    private static void assertRefused(String message, Map<String, Object> topic, String topicPath) {
        GcpException thrown = assertThrows(GcpException.class, () -> TopicSchemaSettings.fromRest(topic, topicPath));
        assertEquals(message, thrown.getMessage());
        assertEquals("INVALID_ARGUMENT", thrown.getGcpStatus());
    }

    private static Values both(Map<String, Object> jsonNamed, Map<String, Object> protoNamed) {
        Map<String, Object> topic = new LinkedHashMap<>();
        topic.put("schemaSettings", jsonNamed);
        topic.put("schema_settings", protoNamed);
        return TopicSchemaSettings.fromRest(topic, "");
    }
}
