package io.floci.gcp.services.pubsub;

import io.floci.gcp.core.common.GcpException;
import org.apache.avro.Schema;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.params.provider.Arguments.arguments;

/** Every expectation here is what Pub/Sub answered to ValidateMessage for the same schema and message. */
class AvroJsonMessageTest {

    private static final String ACCEPTED = null;
    private static final String INVALID_JSON = "Tried to parse invalid JSON..";
    private static final String OUT_OF_RANGE = "JSON number would go outside of valid range for schema..";

    private static final Schema ALL_TYPES = AvroDefinition.parse("""
            {"type": "record", "name": "All", "namespace": "ns", "fields": [
              {"name": "n", "type": "null"},
              {"name": "b", "type": "boolean"},
              {"name": "i", "type": "int"},
              {"name": "l", "type": "long"},
              {"name": "f", "type": "float"},
              {"name": "d", "type": "double"},
              {"name": "y", "type": "bytes"},
              {"name": "s", "type": "string"},
              {"name": "e", "type": {"type": "enum", "name": "Color", "symbols": ["RED", "GREEN"]}},
              {"name": "x", "type": {"type": "fixed", "name": "Four", "size": 4}},
              {"name": "a", "type": {"type": "array", "items": "int"}},
              {"name": "m", "type": {"type": "map", "values": "long"}},
              {"name": "r", "type": {"type": "record", "name": "Inner", "fields": [{"name": "v", "type": "string"}]}},
              {"name": "u", "type": ["null", "int", "Inner", "Color"]}]}
            """);
    private static final Schema TWO_STRINGS = AvroDefinition.parse("""
            {"type": "record", "name": "R", "fields": [{"name": "a", "type": "string"}, {"name": "b", "type": "string"}]}
            """);
    private static final String ENUM_WITH_DEFAULT =
            "{\"type\": \"enum\", \"name\": \"E\", \"symbols\": [\"A\", \"B\"], \"default\": \"A\"}";

    @Test
    void messageWithEveryFieldOfItsTypeIsAccepted() {
        assertAnswer(ACCEPTED, ALL_TYPES, message(Map.of()));
    }

    @ParameterizedTest(name = "{0} = {1}")
    @MethodSource("fieldValues")
    void fieldValueIsCheckedAgainstTheTypeOfItsField(String field, String value, String refusal) {
        assertAnswer(refusal, ALL_TYPES, message(Map.of(field, value)));
    }

    static Stream<Arguments> fieldValues() {
        return Stream.of(
                arguments("n", "0", mismatch("number_unsigned", "null")),
                arguments("n", "\"null\"", mismatch("string", "null")),
                arguments("n", "false", mismatch("boolean", "null")),
                arguments("n", "{\"x\": 1}", mismatch("object", "null")),
                arguments("b", "\"true\"", mismatch("string", "boolean")),
                arguments("b", "1", mismatch("number_unsigned", "boolean")),
                arguments("b", "null", mismatch("null", "boolean")),
                arguments("i", "\"1\"", mismatch("string", "number_integer")),
                arguments("i", "1.0", mismatch("number_float", "number_integer")),
                arguments("i", "1.5", mismatch("number_float", "number_integer")),
                arguments("i", "2147483647", ACCEPTED),
                arguments("i", "2147483648", OUT_OF_RANGE),
                arguments("i", "-2147483649", OUT_OF_RANGE),
                arguments("i", "true", mismatch("boolean", "number_integer")),
                arguments("i", "null", mismatch("null", "number_integer")),
                arguments("i", "[1]", mismatch("array", "number_integer")),
                arguments("i", "1e2", mismatch("number_float", "number_integer")),
                arguments("i", "1.0", mismatch("number_float", "number_integer")),
                arguments("l", "1.5", mismatch("number_float", "number_integer")),
                arguments("l", "\"2\"", mismatch("string", "number_integer")),
                arguments("l", "9223372036854775807", ACCEPTED),
                arguments("l", "9223372036854775808", OUT_OF_RANGE),
                arguments("l", "1e3", mismatch("number_float", "number_integer")),
                arguments("l", "2.0", mismatch("number_float", "number_integer")),
                arguments("l", "-1", ACCEPTED),
                arguments("f", "1", ACCEPTED),
                arguments("f", "\"1.5\"", mismatch("string", "number_float")),
                arguments("f", "null", mismatch("null", "number_float")),
                arguments("f", "1e400", INVALID_JSON),
                arguments("f", "true", mismatch("boolean", "number_float")),
                arguments("f", "-3", ACCEPTED),
                arguments("d", "3", ACCEPTED),
                arguments("d", "\"NaN\"", mismatch("string", "number_float")),
                arguments("d", "true", mismatch("boolean", "number_float")),
                arguments("d", "1e400", INVALID_JSON),
                arguments("d", "null", mismatch("null", "number_float")),
                arguments("y", "\"\\u00ff\"", ACCEPTED),
                arguments("y", "\"\\u0100\"", "Bytes field contained a utf-8 codepoint above 255.."),
                arguments("y", "5", mismatch("number_unsigned", "string")),
                arguments("y", "[1]", mismatch("array", "string")),
                arguments("y", "\"\"", ACCEPTED),
                arguments("s", "5", mismatch("number_unsigned", "string")),
                arguments("s", "null", mismatch("null", "string")),
                arguments("s", "[\"a\"]", mismatch("array", "string")),
                arguments("s", "\"\"", ACCEPTED),
                arguments("e", "\"BLUE\"", "Invalid enum index without default value: Color."),
                arguments("e", "0", mismatch("number_unsigned", "string")),
                arguments("e", "null", mismatch("null", "string")),
                arguments("e", "\"red\"", "Invalid enum index without default value: Color."),
                arguments("x", "\"abc\"", "Fixed bytes were not of the correct size.."),
                arguments("x", "\"abcde\"", "Fixed bytes were not of the correct size.."),
                arguments("x", "\"\\u0100bcd\"", "Bytes field contained a utf-8 codepoint above 255.."),
                arguments("x", "4", mismatch("number_unsigned", "string")),
                arguments("x", "\"\\u00ff\\u00ff\\u00ff\\u00ff\"", ACCEPTED),
                arguments("a", "[1, \"2\"]", mismatch("string", "number_integer")),
                arguments("a", "{}", mismatch("object", "array")),
                arguments("a", "\"x\"", mismatch("string", "array")),
                arguments("a", "[1.5]", mismatch("number_float", "number_integer")),
                arguments("a", "[]", ACCEPTED),
                arguments("a", "[null]", mismatch("null", "number_integer")),
                arguments("m", "{\"k\": \"v\"}", mismatch("string", "number_integer")),
                arguments("m", "[]", mismatch("array", "object")),
                arguments("m", "{\"k\": null}", mismatch("null", "number_integer")),
                arguments("m", "{}", ACCEPTED),
                arguments("m", "\"x\"", mismatch("string", "object")),
                arguments("r", "{}", "Field was not found in JSON object: v."),
                arguments("r", "{\"v\": 1}", mismatch("number_unsigned", "string")),
                arguments("r", "\"z\"", mismatch("string", "object")),
                arguments("r", "{\"v\": \"z\", \"extra\": 1}", ACCEPTED),
                arguments("r", "null", mismatch("null", "object")),
                arguments("r", "[]", mismatch("array", "object")),
                arguments("u", "5", mismatch("number_unsigned", "object")),
                arguments("u", "{\"int\": 5}", ACCEPTED),
                arguments("u", "{\"int\": \"5\"}", mismatch("string", "number_integer")),
                arguments("u", "{\"Inner\": {\"v\": \"z\"}}", ACCEPTED),
                arguments("u", "{\"ns.Inner\": {\"v\": \"z\"}}", ACCEPTED),
                arguments("u", "{\"Color\": \"RED\"}", ACCEPTED),
                arguments("u", "{\"ns.Color\": \"RED\"}", ACCEPTED),
                arguments("u", "{\"string\": \"x\"}", "Invalid union kind: string."),
                arguments("u", "{\"int\": 5, \"extra\": 1}", "More than one key in object for union.."),
                arguments("u", "{}", "More than one key in object for union.."),
                arguments("u", "{\"null\": null}", ACCEPTED),
                arguments("u", "\"RED\"", mismatch("string", "object")),
                arguments("u", "{\"ns.Color\": \"BLUE\"}", "Invalid enum index without default value: Color."),
                arguments("u", "{\"ns.Inner\": {}}", "Field was not found in JSON object: v."),
                arguments("u", "[]", mismatch("array", "object")));
    }

    @Test
    void everyFieldMustBePresentAndTheFirstMissingOneIsNamed() {
        assertAnswer("Field was not found in JSON object: a.", TWO_STRINGS, "{\"b\": \"y\"}");
        assertAnswer("Field was not found in JSON object: a.", TWO_STRINGS, "{}");
        assertAnswer("Field was not found in JSON object: b.", TWO_STRINGS, "{\"a\": \"x\"}");
    }

    @Test
    void fieldWithADefaultMustStillBePresent() {
        Schema optional = AvroDefinition.parse("""
                {"type": "record", "name": "R", "fields": [{"name": "nick", "type": ["null", "string"], "default": null}]}
                """);

        assertAnswer("Field was not found in JSON object: nick.", optional, "{}");
        assertAnswer(ACCEPTED, optional, "{\"nick\": null}");
    }

    @Test
    void keyOrderDuplicateKeysAndKeysTheSchemaDoesNotNameAreNotChecked() {
        assertAnswer(ACCEPTED, TWO_STRINGS, "{\"b\": \"y\", \"a\": \"x\"}");
        assertAnswer(ACCEPTED, TWO_STRINGS, "{\"a\": \"x\", \"a\": \"z\", \"b\": \"y\"}");
        assertAnswer(ACCEPTED, TWO_STRINGS, "{\"a\": \"x\", \"b\": \"y\", \"extra\": 1}");
    }

    @Test
    void textThatIsNotOneJsonValueIsInvalidJson() {
        assertAnswer(INVALID_JSON, TWO_STRINGS, "not json");
        assertAnswer(INVALID_JSON, TWO_STRINGS, "");
        assertAnswer(INVALID_JSON, TWO_STRINGS, "{\"a\": \"x\", \"b\": \"y\"} {}");
    }

    @Test
    void whitespaceAndAByteOrderMarkAroundTheValueAreAccepted() {
        assertAnswer(ACCEPTED, TWO_STRINGS, " \n{\"a\": \"x\", \"b\": \"y\"}\n");
        assertAnswer(ACCEPTED, TWO_STRINGS, "\uFEFF{\"a\": \"x\", \"b\": \"y\"}");
    }

    @Test
    void schemaOtherThanARecordChecksTheWholeMessage() {
        assertAnswer(ACCEPTED, schema("\"string\""), "\"abc\"");
        assertAnswer(mismatch("number_unsigned", "string"), schema("\"string\""), "5");
        assertAnswer(ACCEPTED, schema("\"int\""), "5");
        assertAnswer(ACCEPTED, schema("{\"type\": \"array\", \"items\": \"string\"}"), "[\"a\"]");
        assertAnswer(ACCEPTED, schema("{\"type\": \"map\", \"values\": \"int\"}"), "{\"\": 1}");
    }

    @Test
    void unionValueNamesItsBranchAndABareNullStandsForTheNullBranch() {
        Schema nullable = schema("[\"null\", \"string\"]");

        assertAnswer(ACCEPTED, nullable, "null");
        assertAnswer(ACCEPTED, nullable, "{\"string\": \"a\"}");
        assertAnswer(mismatch("string", "object"), nullable, "\"a\"");
        assertAnswer("Invalid union kind: null.", schema("[\"int\", \"string\"]"), "null");
    }

    @Test
    void enumWithADefaultAcceptsASymbolItDoesNotHave() {
        assertAnswer(ACCEPTED, schema(ENUM_WITH_DEFAULT), "\"Z\"");
        assertAnswer(ACCEPTED, schema(ENUM_WITH_DEFAULT), "\"B\"");
    }

    @Test
    void integerPastSixtyFourBitsCountsAsAFloat() {
        String past = "1000000000000000000000000000000";

        assertAnswer(mismatch("number_float", "number_integer"), schema("\"int\""), past);
        assertAnswer(mismatch("number_float", "number_integer"), schema("\"long\""), past);
        assertAnswer(mismatch("number_float", "number_integer"), schema("\"long\""), "-9223372036854775809");
        assertAnswer(ACCEPTED, schema("\"long\""), "-9223372036854775808");
        assertAnswer(ACCEPTED, schema("\"double\""), past);
        assertAnswer(ACCEPTED, schema("\"float\""), "1e39");
    }

    @Test
    void numberThatFitsNoDoubleMakesTheMessageInvalidJsonWhateverTheSchemaExpects() {
        String huge = "1" + "0".repeat(400);
        String largestPowerOfTen = "1" + "0".repeat(308);

        for (String type : List.of("double", "float", "int", "long", "string", "boolean")) {
            assertAnswer(INVALID_JSON, recordOf(type), "{\"v\": " + huge + "}");
        }
        assertAnswer(INVALID_JSON, recordOf("double"), "{\"v\": -" + huge + "}");
        assertAnswer(INVALID_JSON, recordOf("double"), "{\"v\": " + huge + ".0}");
        assertAnswer(INVALID_JSON, recordOf("double"), "{\"v\": 2" + "0".repeat(308) + "}");
        assertAnswer(ACCEPTED, recordOf("double"), "{\"v\": " + largestPowerOfTen + "}");
        assertAnswer(ACCEPTED, recordOf("double"), "{\"v\": 18446744073709551616}");
        assertAnswer(INVALID_JSON, recordOf("string"), "{\"v\": \"x\", \"extra\": " + huge + "}");
        assertAnswer(INVALID_JSON, recordOf("string"), "{\"v\": \"x\", \"extra\": {\"a\": [" + huge + "]}}");
        assertAnswer(ACCEPTED, recordOf("string"), "{\"v\": \"x\", \"extra\": " + largestPowerOfTen + "}");
    }

    @Test
    void negativeIntegerIsNamedNumberInteger() {
        assertAnswer(mismatch("number_integer", "boolean"), schema("\"boolean\""), "-1");
        assertAnswer(mismatch("number_integer", "string"), schema("\"string\""), "-5");
    }

    private static void assertAnswer(String refusal, Schema schema, String message) {
        byte[] data = message.getBytes(StandardCharsets.UTF_8);
        if (refusal == null) {
            assertDoesNotThrow(() -> AvroJsonMessage.validate(schema, data), message);
            return;
        }
        GcpException thrown = assertThrows(GcpException.class, () -> AvroJsonMessage.validate(schema, data), message);
        assertEquals("INVALID_ARGUMENT", thrown.getGcpStatus());
        assertEquals("Invalid data in message: " + refusal, thrown.getMessage());
    }

    private static String mismatch(String given, String expected) {
        return "JSON object with type " + given + " does not match schema which expected " + expected + ".";
    }

    private static Schema schema(String definition) {
        return AvroDefinition.parse(definition);
    }

    private static Schema recordOf(String type) {
        return schema("{\"type\": \"record\", \"name\": \"R\", \"fields\": [{\"name\": \"v\", \"type\": \""
                + type + "\"}]}");
    }

    /** A message that fits {@link #ALL_TYPES}, with the given fields replaced by the given JSON text. */
    private static String message(Map<String, String> replaced) {
        Map<String, String> fields = new LinkedHashMap<>();
        fields.put("n", "null");
        fields.put("b", "true");
        fields.put("i", "1");
        fields.put("l", "2");
        fields.put("f", "1.5");
        fields.put("d", "2.5");
        fields.put("y", "\"ab\"");
        fields.put("s", "\"x\"");
        fields.put("e", "\"RED\"");
        fields.put("x", "\"abcd\"");
        fields.put("a", "[1, 2]");
        fields.put("m", "{\"k\": 3}");
        fields.put("r", "{\"v\": \"z\"}");
        fields.put("u", "null");
        fields.putAll(replaced);
        return fields.entrySet().stream()
                .map(field -> "\"" + field.getKey() + "\": " + field.getValue())
                .collect(Collectors.joining(", ", "{", "}"));
    }
}
