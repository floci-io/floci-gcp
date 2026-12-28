package io.floci.gcp.services.pubsub;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.Optional;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.params.provider.Arguments.arguments;

/** Each row of {@link #commits()} is what Pub/Sub answered to a commit of the second definition after the first. */
class AvroCompatibilityTest {

    private static final String ACCEPTED = null;
    private static final String TYPES_DIFFER = "Types do not match.";
    private static final String NO_UNION_BRANCH = "No compatible type in union for type";

    private static final String A = field("a", "\"string\"");
    private static final String N = field("n", "\"int\"");
    private static final String E = field("e", enumOf("E", "A", "B"));
    private static final String O = "{\"name\": \"o\", \"type\": \"string\", \"default\": \"x\"}";
    private static final String BASE = record("R", A, N, E, O);
    private static final String INNER = record("I", field("v", "\"string\""));
    private static final String INNER_GROWN = record("I", field("v", "\"string\""), field("w", "\"int\""));

    @ParameterizedTest(name = "{0}")
    @MethodSource("commits")
    void commitIsAcceptedOrRefusedWithTheReasonPubSubGives(String change, String previous, String next,
            String reason) {
        Optional<String> conflict = AvroCompatibility.conflict(AvroDefinition.parse(previous),
                AvroDefinition.parse(next));

        assertEquals(Optional.ofNullable(reason), conflict);
    }

    static Stream<Arguments> commits() {
        return Stream.of(
                arguments("add a field with a default", BASE,
                        record("R", A, N, E, O, "{\"name\": \"p\", \"type\": \"long\", \"default\": 1}"), ACCEPTED),
                arguments("add a field without a default", BASE, record("R", A, N, E, O, field("p", "\"long\"")),
                        "Presence of non-optional field p is inconsistent."),
                arguments("remove a field without a default", BASE, record("R", A, E, O),
                        "Presence of non-optional field n is inconsistent."),
                arguments("remove a field with a default", BASE, record("R", A, N, E), ACCEPTED),
                arguments("int to long", BASE, record("R", A, field("n", "\"long\""), E, O),
                        "Field n has type mismatch: Types do not match."),
                arguments("string to bytes", BASE, record("R", field("a", "\"bytes\""), N, E, O), ACCEPTED),
                arguments("rename the record", BASE, record("S", A, N, E, O),
                        "Type name .R does not match or has no alias for .S"),
                arguments("add an enum symbol", BASE, record("R", A, N, field("e", enumOf("E", "A", "B", "C")), O),
                        "Field e has type mismatch: Symbol C missing"),
                arguments("remove an enum symbol", BASE, record("R", A, N, field("e", enumOf("E", "A")), O),
                        "Field e has type mismatch: Symbol B missing"),
                arguments("reorder the fields", BASE, record("R", O, E, N, A), ACCEPTED),
                arguments("add a doc", BASE, BASE.replace("\"name\": \"R\"", "\"name\": \"R\", \"doc\": \"hello\""),
                        ACCEPTED),
                arguments("add a namespace", BASE,
                        BASE.replace("\"name\": \"R\"", "\"name\": \"R\", \"namespace\": \"ns\""),
                        "Type name .R does not match or has no alias for ns.R"),
                arguments("drop the default of a field", BASE, record("R", A, N, E, field("o", "\"string\"")),
                        ACCEPTED),
                arguments("record to string", BASE, "\"string\"", TYPES_DIFFER),
                arguments("int to a nullable int", BASE, record("R", A, field("n", "[\"null\", \"int\"]"), E, O),
                        "Field n has type mismatch: Types do not match."),
                arguments("change a default value", BASE,
                        record("R", A, N, E, "{\"name\": \"o\", \"type\": \"string\", \"default\": \"y\"}"), ACCEPTED),
                arguments("add an alias to a field", BASE,
                        record("R", "{\"name\": \"a\", \"type\": \"string\", \"aliases\": [\"z\"]}", N, E, O),
                        ACCEPTED),
                arguments("rename a field that has a default", BASE,
                        record("R", A, N, E, "{\"name\": \"q\", \"type\": \"string\", \"default\": \"x\"}"), ACCEPTED),
                arguments("string schema to bytes", "\"string\"", "\"bytes\"", ACCEPTED),
                arguments("int schema to long", "\"int\"", "\"long\"", TYPES_DIFFER),
                arguments("long schema to int", "\"long\"", "\"int\"", TYPES_DIFFER),
                arguments("float to double", "\"float\"", "\"double\"", TYPES_DIFFER),
                arguments("reorder the symbols of an enum", enumOf("E", "A", "B"), enumOf("E", "B", "A"), ACCEPTED),
                arguments("add a field with a default to an empty record", record("R"),
                        record("R", "{\"name\": \"p\", \"type\": \"long\", \"default\": 1}"), ACCEPTED),
                arguments("rename the record, with an alias to the old name", record("R", A),
                        "{\"type\": \"record\", \"name\": \"S\", \"aliases\": [\"R\"], \"fields\": [" + A + "]}",
                        "Type name .R does not match or has no alias for .S"),
                arguments("rename a field without a default, with an alias to the old name", record("R", A),
                        record("R", "{\"name\": \"b\", \"type\": \"string\", \"aliases\": [\"a\"]}"),
                        "Presence of non-optional field b is inconsistent."),
                arguments("fixed size", fixed(2), fixed(3), "Fixed sizes do not agree: 3 vs. 2"),
                arguments("union gets a branch", "[\"null\", \"string\"]", "[\"null\", \"string\", \"int\"]",
                        NO_UNION_BRANCH),
                arguments("union loses a branch", "[\"null\", \"string\", \"int\"]", "[\"null\", \"string\"]",
                        NO_UNION_BRANCH),
                arguments("union branch order", "[\"null\", \"string\"]", "[\"string\", \"null\"]", ACCEPTED),
                arguments("union branch type", "[\"null\", \"int\"]", "[\"null\", \"long\"]", NO_UNION_BRANCH),
                arguments("record in a union gets a field", "[\"null\", " + INNER + "]",
                        "[\"null\", " + INNER_GROWN + "]", NO_UNION_BRANCH),
                arguments("map value type", "{\"type\": \"map\", \"values\": \"int\"}",
                        "{\"type\": \"map\", \"values\": \"long\"}", TYPES_DIFFER),
                arguments("array item type", "{\"type\": \"array\", \"items\": \"int\"}",
                        "{\"type\": \"array\", \"items\": \"string\"}", TYPES_DIFFER),
                arguments("nested record gets a field without a default", record("R", field("r", INNER)),
                        record("R", field("r", INNER_GROWN)),
                        "Field r has type mismatch: Presence of non-optional field w is inconsistent."),
                arguments("record in an array gets a field", "{\"type\": \"array\", \"items\": " + INNER + "}",
                        "{\"type\": \"array\", \"items\": " + INNER_GROWN + "}",
                        "Presence of non-optional field w is inconsistent."),
                arguments("rename an enum", enumOf("E", "A", "B"), enumOf("G", "A", "B"),
                        "Type name .E does not match or has no alias for .G"),
                arguments("enum gets a default and a symbol", enumOf("E", "A", "B"),
                        "{\"type\": \"enum\", \"name\": \"E\", \"symbols\": [\"A\", \"B\", \"C\"], \"default\": \"A\"}",
                        "Symbol C missing"),
                arguments("string to a logical type", "\"string\"",
                        "{\"type\": \"string\", \"logicalType\": \"uuid\"}", ACCEPTED));
    }

    @Test
    void typeThatContainsItselfIsComparedWithoutLooping() {
        String list = record("L", field("next", "[\"null\", \"L\"]"));
        String grown = record("L", field("next", "[\"null\", \"L\"]"), field("value", "\"int\""));

        assertEquals(Optional.empty(), AvroCompatibility.conflict(AvroDefinition.parse(list),
                AvroDefinition.parse(list)));
        assertEquals(Optional.of("Presence of non-optional field value is inconsistent."),
                AvroCompatibility.conflict(AvroDefinition.parse(list), AvroDefinition.parse(grown)));
    }

    @Test
    @Timeout(30)
    void typeThatManyFieldsUseIsComparedOnce() {
        String shared = AvroBinaryMessageTest.doubling(40, "\"int\"");
        String changed = AvroBinaryMessageTest.doubling(40, "\"long\"");

        assertEquals(Optional.empty(), AvroCompatibility.conflict(AvroDefinition.parse(shared),
                AvroDefinition.parse(shared)));
        assertEquals(Optional.of("Field a has type mismatch: ".repeat(40) + "Types do not match."),
                AvroCompatibility.conflict(AvroDefinition.parse(shared), AvroDefinition.parse(changed)));
    }

    @Test
    @Timeout(30)
    void unionsInsideUnionsAreComparedOnce() {
        String ints = nestedUnions(60, "\"int\"");

        assertEquals(Optional.empty(), AvroCompatibility.conflict(AvroDefinition.parse(ints),
                AvroDefinition.parse(ints)));
        assertEquals(Optional.of(NO_UNION_BRANCH), AvroCompatibility.conflict(AvroDefinition.parse(ints),
                AvroDefinition.parse(nestedUnions(60, "\"long\""))));
    }

    @Test
    void changeInATypeThatContainsItselfThroughAnotherIsFound() {
        String inner = "{\"type\": \"record\", \"name\": \"Inner\", \"fields\": [{\"name\": \"outer\", \"type\": "
                + "[\"null\", \"Outer\"]}]}";
        String previous = "[" + record("Outer", field("inner", inner), field("n", "\"int\"")) + ", \"Inner\"]";
        String next = "[" + record("Outer", field("inner", inner), field("n", "\"long\"")) + ", \"Inner\"]";

        assertEquals(Optional.of("No compatible type in union for type"),
                AvroCompatibility.conflict(AvroDefinition.parse(previous), AvroDefinition.parse(next)));
    }

    private static String nestedUnions(int depth, String innermost) {
        return "[\"null\", {\"type\": \"array\", \"items\": ".repeat(depth) + innermost + "}]".repeat(depth);
    }

    private static String record(String name, String... fields) {
        return "{\"type\": \"record\", \"name\": \"" + name + "\", \"fields\": [" + String.join(", ", fields) + "]}";
    }

    private static String field(String name, String type) {
        return "{\"name\": \"" + name + "\", \"type\": " + type + "}";
    }

    private static String enumOf(String name, String... symbols) {
        return "{\"type\": \"enum\", \"name\": \"" + name + "\", \"symbols\": [\""
                + String.join("\", \"", symbols) + "\"]}";
    }

    private static String fixed(int size) {
        return "{\"type\": \"fixed\", \"name\": \"F\", \"size\": " + size + "}";
    }
}
