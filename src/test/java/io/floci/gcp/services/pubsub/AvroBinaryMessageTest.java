package io.floci.gcp.services.pubsub;

import io.floci.gcp.core.common.GcpException;
import org.apache.avro.Schema;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Unless a test says otherwise, an expectation is what Pub/Sub answered to ValidateMessage for the same bytes. */
class AvroBinaryMessageTest {

    private static final String ACCEPTED = null;
    private static final String TWO_STRINGS = """
            {"type": "record", "name": "R", "fields": [{"name": "a", "type": "string"}, {"name": "b", "type": "string"}]}
            """;
    private static final String ENUM = "{\"type\": \"enum\", \"name\": \"E\", \"symbols\": [\"A\", \"B\"]}";
    private static final String ENUM_WITH_DEFAULT =
            "{\"type\": \"enum\", \"name\": \"E\", \"symbols\": [\"A\", \"B\"], \"default\": \"A\"}";
    // "Alaska" then "AK", each after its length.
    private static final String ALASKA_AK = "0c416c61736b6104414b";

    @Test
    void recordIsItsFieldsInOrder() {
        assertAnswer(ACCEPTED, TWO_STRINGS, ALASKA_AK);
    }

    @Test
    void dataThatEndsEarlyNamesWhatWasBeingReadAndHowMuchIsLeft() {
        assertAnswer("Ran out of data while parsing bytes, needed bytes: 2, available bytes: 1.", TWO_STRINGS,
                ALASKA_AK.substring(0, ALASKA_AK.length() - 2));
        assertAnswer("Ran out of data while parsing long, needed bytes: 9, available bytes: 0.", TWO_STRINGS, "");
        assertAnswer("Ran out of data while parsing bool, needed bytes: 1, available bytes: 0.", "\"boolean\"", "");
        assertAnswer("Ran out of data while parsing fixed, needed bytes: 2, available bytes: 1.",
                "{\"type\": \"fixed\", \"name\": \"F\", \"size\": 2}", "01");
    }

    @Test
    void floatOrDoubleThatEndsEarlyReportsNoBytesLeft() {
        assertAnswer("Ran out of data while parsing float, needed bytes: 4, available bytes: 0.", "\"float\"", "0102");
        assertAnswer("Ran out of data while parsing double, needed bytes: 8, available bytes: 0.", "\"double\"",
                "0102");
    }

    @Test
    void bytesAfterTheValueAreRefused() {
        assertAnswer("Too much data to parse for schema..", TWO_STRINGS, ALASKA_AK + "00");
    }

    @Test
    void jsonTextSentAsBinaryReadsAsANegativeLength() {
        String json = HexFormat.of().formatHex("{\"a\": \"x\", \"b\": \"y\"}".getBytes(StandardCharsets.UTF_8));

        assertAnswer("Invalid length: -62.", TWO_STRINGS, json);
    }

    @Test
    void enumIndexMustBeASymbolUnlessTheEnumHasADefault() {
        assertAnswer("Invalid enum index without default value for E: 2.", ENUM, "04");
        assertAnswer("Invalid length: -1.", ENUM, "01");
        assertAnswer(ACCEPTED, ENUM_WITH_DEFAULT, "0a");
    }

    @Test
    void unionIndexMustBeABranch() {
        assertAnswer("Got invalid index for union of size 2: 4.", "[\"null\", \"string\"]", "08");
    }

    @Test
    void booleanIsZeroOrOne() {
        assertAnswer("Invalid boolean value: 2.", "\"boolean\"", "02");
    }

    @Test
    void intLongerThanFiveBytesOrPastThirtyTwoBitsRunsOutOfData() {
        String ranOut = "Ran out of data while parsing int, needed bytes: 5, available bytes: 0.";

        assertAnswer(ranOut, "\"int\"", "ffffffffffffffffffff01");
        assertAnswer(ranOut, "\"int\"", "8080808020");
    }

    @Test
    void stringMustBeUtf8AndTheBytesAreEchoedInBase64() {
        assertAnswer("Invalid UTF-8 data in string field: /w==.", "\"string\"", "02ff");
        assertAnswer(ACCEPTED, "\"string\"", "06616263");
        assertAnswer(ACCEPTED, "\"bytes\"", "04fffe");
    }

    @Test
    void arrayAndMapAreBlocksAndANegativeCountCarriesTheBlockSize() {
        assertAnswer(ACCEPTED, "{\"type\": \"array\", \"items\": \"int\"}", "01020200");
        assertAnswer(ACCEPTED, "{\"type\": \"map\", \"values\": \"int\"}", "02026b0600");
    }

    @Test
    void blockSizeIsNotCheckedAndTheSmallestCountIsRefused() {
        String ints = "{\"type\": \"array\", \"items\": \"int\"}";
        String map = "{\"type\": \"map\", \"values\": \"int\"}";

        assertAnswer(ACCEPTED, ints, "01010a00");
        assertAnswer(ACCEPTED, ints, "01120a00");
        assertAnswer(ACCEPTED, map, "010902610a00");
        assertAnswer("Minimum long is not a valid block size..", ints, "ffffffffffffffffff010000");
        assertAnswer("Minimum long is not a valid block size..", map, "ffffffffffffffffff010000");
    }

    @Test
    void arrayItemThatTakesNoBytesIsRefused() {
        String nulls = "{\"type\": \"array\", \"items\": \"null\"}";
        String refusal = "Parsing array entry failed to consume any data..";

        assertAnswer(ACCEPTED, nulls, "00");
        assertAnswer(refusal, nulls, "0600");
        assertAnswer(refusal, nulls, "050000");
        assertAnswer(refusal, nulls, "feffffffffffffffff01");
    }

    /** floci's own limit: Pub/Sub was not asked how deep a message may nest. */
    @Test
    void messageThatNestsWithoutEndIsRefusedBeforeTheStackRunsOut() {
        String list = "{\"type\": \"record\", \"name\": \"L\", \"fields\": [{\"name\": \"next\", \"type\": [\"null\", \"L\"]}]}";
        ByteArrayOutputStream nested = new ByteArrayOutputStream();
        for (int level = 0; level < 100_000; level++) {
            nested.write(2);
        }
        nested.write(0);

        GcpException thrown = assertThrows(GcpException.class,
                () -> AvroBinaryMessage.validate(AvroDefinition.parse(list), nested.toByteArray()));

        assertEquals("INVALID_ARGUMENT", thrown.getGcpStatus());
    }

    /** floci's own limit: each record here holds the next one twice, so an empty message stands for 2^40 values. */
    @Test
    void recordsThatHoldEachOtherManyTimesAreRefusedInsteadOfReadWithoutEnd() {
        GcpException thrown = assertThrows(GcpException.class,
                () -> AvroBinaryMessage.validate(AvroDefinition.parse(doubling(40, "\"null\"")), new byte[0]));

        assertEquals("INVALID_ARGUMENT", thrown.getGcpStatus());
    }

    /** A record that holds a record twice, which holds the next one twice, down to the given leaf type. */
    static String doubling(int levels, String leaf) {
        String type = leaf;
        for (int level = levels; level > 0; level--) {
            type = "{\"type\": \"record\", \"name\": \"L" + level + "\", \"fields\": [{\"name\": \"a\", \"type\": "
                    + type + "}, {\"name\": \"b\", \"type\": " + (level == levels ? leaf : "\"L" + (level + 1) + "\"")
                    + "}]}";
        }
        return type;
    }

    private static void assertAnswer(String refusal, String definition, String hex) {
        Schema schema = AvroDefinition.parse(definition);
        byte[] data = HexFormat.of().parseHex(hex);
        if (refusal == null) {
            assertDoesNotThrow(() -> AvroBinaryMessage.validate(schema, data), hex);
            return;
        }
        GcpException thrown = assertThrows(GcpException.class, () -> AvroBinaryMessage.validate(schema, data), hex);
        assertEquals("INVALID_ARGUMENT", thrown.getGcpStatus());
        assertEquals("Invalid data in message: " + refusal, thrown.getMessage());
    }
}
