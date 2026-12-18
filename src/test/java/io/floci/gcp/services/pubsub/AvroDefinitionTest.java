package io.floci.gcp.services.pubsub;

import io.floci.gcp.core.common.GcpException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AvroDefinitionTest {

    private static final String NOT_VALID = "AVRO schema definition is not valid: ";

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"type\": \"record\", \"name\": \"R\", \"fields\": [{\"name\": \"a\", \"type\": \"string\"}]}",
            "{\"type\": \"record\", \"name\": \"R\", \"fields\": []}",
            "\"string\"",
            "{\"type\": \"string\"}",
            "{\"type\": \"array\", \"items\": \"string\"}",
            "{\"type\": \"enum\", \"name\": \"E\", \"symbols\": [\"A\", \"B\"]}",
            "[\"null\", \"string\"]",
            // Pub/Sub does not check that a default fits its field.
            "{\"type\": \"record\", \"name\": \"R\", \"fields\": [{\"name\": \"a\", \"type\": \"long\", \"default\": \"x\"}]}"})
    void definitionThatPubSubAcceptsIsParsed(String definition) {
        assertDoesNotThrow(() -> AvroDefinition.parse(definition));
    }

    @Test
    void emptyDefinitionHasItsOwnText() {
        assertEquals("Invalid schema definition: Avro schema did not specify a text definition: .",
                refusal(""));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "not json",
            "{\"type\": \"string\"} trailing",
            "syntax = \"proto3\"; message M { string a = 1; }"})
    void textThatIsNotOneJsonValueIsInvalidJson(String definition) {
        assertEquals(NOT_VALID + "Tried to parse invalid JSON.", refusal(definition));
    }

    @Test
    void numberThatFitsNoDoubleMakesTheDefinitionInvalidJson() {
        String huge = "1" + "0".repeat(400);
        String withDefault = "{\"type\": \"record\", \"name\": \"R\", \"fields\": "
                + "[{\"name\": \"v\", \"type\": \"double\", \"default\": %s}]}";
        String withExtra = "{\"type\": \"record\", \"name\": \"R\", \"extra\": %s, \"fields\": "
                + "[{\"name\": \"v\", \"type\": \"double\"}]}";

        for (String number : List.of("1e400", huge, "2" + "0".repeat(308))) {
            assertEquals(NOT_VALID + "Tried to parse invalid JSON.", refusal(withDefault.formatted(number)), number);
        }
        for (String value : List.of("1e400", huge, "{\"a\": [" + huge + "]}")) {
            assertEquals(NOT_VALID + "Tried to parse invalid JSON.", refusal(withExtra.formatted(value)), value);
        }
        assertDoesNotThrow(() -> AvroDefinition.parse(withDefault.formatted("1" + "0".repeat(308))));
        assertDoesNotThrow(() -> AvroDefinition.parse(withExtra.formatted("1")));
    }

    @Test
    void unionWithoutABranchIsRefused() {
        assertEquals(NOT_VALID + "Union cannot be empty: []", refusal("[]"));
        assertEquals(NOT_VALID + "Union cannot be empty: []",
                refusal("{\"type\": \"record\", \"name\": \"R\", \"fields\": [{\"name\": \"a\", \"type\": []}]}"));
    }

    /** The reason after the prefix is the Avro library's own, not the one Pub/Sub prints. */
    @ParameterizedTest
    @ValueSource(strings = {
            "5",
            "{}",
            "{\"type\": \"record\", \"name\": \"R\", \"fields\": [{\"name\": \"a\", \"type\": \"nope\"}]}",
            "{\"type\": \"record\", \"name\": \"R\", \"fields\": [{\"name\": \"a\", \"type\": \"string\"},"
                    + " {\"name\": \"a\", \"type\": \"string\"}]}",
            "{\"type\": \"record\", \"name\": \"R\"}",
            "{\"type\": \"record\", \"fields\": []}",
            "{\"type\": \"record\", \"name\": \"R\", \"fields\": [{\"name\": \"1a\", \"type\": \"string\"}]}",
            "{\"type\": \"record\", \"name\": \"R\", \"fields\": [{\"name\": \"a\"}]}",
            "\"enum\"",
            "{\"type\": \"array\", \"items\": \"enum\"}",
            "{\"type\": \"record\", \"name\": \"R\", \"fields\": [\"a\"]}"})
    void definitionThatPubSubRefusesIsRefusedWithItsPrefix(String definition) {
        assertTrue(refusal(definition).startsWith(NOT_VALID), refusal(definition));
    }

    /** Pub/Sub accepts this one and does not look at the order. */
    @Test
    void unknownFieldOrderIsRefusedAsAnInvalidDefinition() {
        String text = refusal("{\"type\": \"record\", \"name\": \"R\", \"fields\": "
                + "[{\"name\": \"a\", \"type\": \"int\", \"order\": \"bogus\"}]}");
        assertTrue(text.startsWith(NOT_VALID), text);
    }

    private static String refusal(String definition) {
        GcpException thrown = assertThrows(GcpException.class, () -> AvroDefinition.parse(definition));
        assertEquals("INVALID_ARGUMENT", thrown.getGcpStatus());
        return thrown.getMessage();
    }
}
