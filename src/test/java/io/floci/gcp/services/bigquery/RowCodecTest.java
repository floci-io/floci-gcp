package io.floci.gcp.services.bigquery;

import io.floci.core.json.CoreJackson;
import io.floci.gcp.core.common.GcpException;
import io.floci.gcp.services.bigquery.model.ErrorProto;
import io.floci.gcp.services.bigquery.model.TableCell;
import io.floci.gcp.services.bigquery.model.TableFieldSchema;
import io.floci.gcp.services.bigquery.model.TableSchema;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.Duration;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RowCodecTest {

    private static List<ErrorProto> normalize(Object value, Map<String, Object> out) {
        TableFieldSchema field = new TableFieldSchema();
        field.setName("n");
        field.setType("INTEGER");
        return RowCodec.normalizeRow(new TableSchema(List.of(field)), Map.of("n", value), false, out);
    }

    private static Object storedJson(Object value, boolean nativeJson) {
        TableFieldSchema field = new TableFieldSchema();
        field.setName("j");
        field.setType("JSON");
        Map<String, Object> out = new LinkedHashMap<>();
        List<ErrorProto> errors = RowCodec.normalizeRow(
                new TableSchema(List.of(field)), Map.of("j", value), false, nativeJson, out);
        assertTrue(errors.isEmpty(), String.valueOf(errors));
        return out.get("j");
    }

    @Test
    void ndjsonLoadStoresEachValueAsItsJsonValue() {
        Map<String, Object> object = new LinkedHashMap<>();
        object.put("id", 10);
        object.put("name", "Alice");

        assertEquals("20", storedJson(20, true));
        assertEquals("\"This is a string\"", storedJson("This is a string", true));
        assertEquals("{\"id\":10,\"name\":\"Alice\"}", storedJson(object, true));
        assertEquals("\"{\\\"looks\\\": \\\"like json\\\"}\"", storedJson("{\"looks\": \"like json\"}", true));
        assertEquals("[1,2]", storedJson(List.of(1, 2), true));
    }

    @Test
    void nullRepeatedCellEncodesAsEmptyArray() {
        TableFieldSchema tags = new TableFieldSchema();
        tags.setName("tags");
        tags.setType("STRING");
        tags.setMode("REPEATED");
        TableFieldSchema name = new TableFieldSchema();
        name.setName("name");
        name.setType("STRING");
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("tags", null);
        row.put("name", null);

        List<TableCell> cells = RowCodec.encodeRow(new TableSchema(List.of(tags, name)), row,
                RowCodec.TimestampFormat.ISO8601_STRING).getF();

        assertEquals(List.of(), cells.get(0).getV());
        assertEquals(null, cells.get(1).getV());
    }

    @Test
    void insertAllJsonStringsStayJsonText() {
        assertEquals("{\"a\": 1}", storedJson("{\"a\": 1}", false));
    }

    @Test
    @SuppressWarnings("unchecked")
    void ndjsonLoadStoresNestedJsonAsTextAndStagesItAsJson() throws Exception {
        TableFieldSchema child = new TableFieldSchema();
        child.setName("j");
        child.setType("JSON");
        TableFieldSchema rec = new TableFieldSchema();
        rec.setName("rec");
        rec.setType("RECORD");
        rec.setFields(List.of(child));
        TableFieldSchema arr = new TableFieldSchema();
        arr.setName("arr");
        arr.setType("JSON");
        arr.setMode("REPEATED");
        TableFieldSchema top = new TableFieldSchema();
        top.setName("top");
        top.setType("JSON");
        TableSchema schema = new TableSchema(List.of(rec, arr, top));

        Map<String, Object> out = new LinkedHashMap<>();
        List<ErrorProto> errors = RowCodec.normalizeRow(schema, Map.of("rec", Map.of("j", 20),
                "arr", List.of(20, "This is a string", Map.of("a", 1)), "top", 20), false, true, out);

        assertTrue(errors.isEmpty(), String.valueOf(errors));
        assertEquals("20", ((Map<String, Object>) out.get("rec")).get("j"));
        assertEquals(List.of("20", "\"This is a string\"", "{\"a\":1}"), out.get("arr"));

        ObjectMapper json = CoreJackson.jsonMapper();
        Map<String, Object> staged = RowCodec.stagingRow(schema, out);
        assertEquals(json.readTree("20"), ((Map<String, Object>) staged.get("rec")).get("j"));
        assertEquals(List.of(json.readTree("20"), json.readTree("\"This is a string\""), json.readTree("{\"a\":1}")),
                staged.get("arr"));
        assertEquals("20", staged.get("top"));
    }

    @Test
    void integersInRangeAreKept() {
        for (Object value : List.of(Long.MAX_VALUE, Long.MIN_VALUE, 7, new BigDecimal("42"), new BigInteger("-3"), 5.0)) {
            Map<String, Object> out = new LinkedHashMap<>();
            assertTrue(normalize(value, out).isEmpty(), String.valueOf(value));
            assertEquals(new BigDecimal(value.toString()).longValueExact(), out.get("n"), String.valueOf(value));
        }
    }

    @Test
    void integersOutsideInt64AreRejectedNotWrapped() {
        for (Object value : List.of(new BigDecimal("18446744073709551615"), new BigInteger("9223372036854775808"),
                1e19, Double.POSITIVE_INFINITY)) {
            List<ErrorProto> errors = normalize(value, new LinkedHashMap<>());
            assertEquals(1, errors.size(), String.valueOf(value));
            assertTrue(errors.get(0).getMessage().contains("Cannot convert value to integer"),
                    errors.get(0).getMessage());
        }
    }

    @Test
    void namelessSchemaFieldsAreRejected() {
        TableFieldSchema field = new TableFieldSchema();
        field.setType("STRING");
        GcpException e = assertThrows(
                GcpException.class,
                () -> RowCodec.normalizeSchema(new TableSchema(List.of(field)))
        );
        assertTrue(e.getMessage().contains("name cannot be empty"), e.getMessage());
        assertEquals("invalid", e.getReason());

        field.setName(" ");
        e = assertThrows(
                GcpException.class,
                () -> RowCodec.normalizeSchema(new TableSchema(List.of(field)))
        );
        assertTrue(e.getMessage().contains("name cannot be empty"), e.getMessage());
        assertEquals("invalid", e.getReason());
    }

    @Test
    void invalidTimestampsAreRejected() {
        TableFieldSchema field = new TableFieldSchema();
        field.setName("ts");
        field.setType("TIMESTAMP");

        // Valid timestamp should not return an error
        Map<String, Object> out = new LinkedHashMap<>();
        List<ErrorProto> errors = RowCodec.normalizeRow(new TableSchema(List.of(field)), Map.of("ts", "2023-10-01 12:00:00"), false, out);
        assertTrue(errors.isEmpty(), "Valid timestamp should be accepted");

        // Valid timestamp without seconds
        out.clear();
        errors = RowCodec.normalizeRow(new TableSchema(List.of(field)), Map.of("ts", "2023-10-01 12:00"), false, out);
        assertTrue(errors.isEmpty(), "Valid timestamp without seconds should be accepted");

        // Valid timestamp with slash separator
        out.clear();
        errors = RowCodec.normalizeRow(new TableSchema(List.of(field)), Map.of("ts", "2023/10/01 12:00:00"), false, out);
        assertTrue(errors.isEmpty(), "Valid timestamp with slash should be accepted");

        // Invalid timestamp (out of bounds year 10000 string) should return an error
        out.clear();
        errors = RowCodec.normalizeRow(new TableSchema(List.of(field)), Map.of("ts", "99999-01-01 00:00:00"), false, out);
        assertEquals(1, errors.size(), "Invalid timestamp should be rejected");
        assertTrue(errors.get(0).getMessage().contains("Could not parse"), errors.get(0).getMessage());

        // Invalid timestamp (out of bounds epoch seconds year 10000) should return an error
        out.clear();
        errors = RowCodec.normalizeRow(new TableSchema(List.of(field)), Map.of("ts", "253402300800"), false, out);
        assertEquals(1, errors.size(), "Invalid timestamp epoch seconds should be rejected");
        assertTrue(errors.get(0).getMessage().contains("out of supported range"), errors.get(0).getMessage());

        // Invalid timestamp (out of bounds year 0) should return an error
        out.clear();
        errors = RowCodec.normalizeRow(new TableSchema(List.of(field)), Map.of("ts", "0000-12-31 23:59:59"), false, out);
        assertEquals(1, errors.size(), "Invalid timestamp year 0 should be rejected");
        assertTrue(errors.get(0).getMessage().contains("out of supported range"), errors.get(0).getMessage());

        // Invalid timestamp (out of bounds below minimum year 1 epoch) should return an error
        out.clear();
        errors = RowCodec.normalizeRow(new TableSchema(List.of(field)), Map.of("ts", "-62135596801"), false, out);
        assertEquals(1, errors.size(), "Invalid timestamp below minimum year 1 epoch should be rejected");
        assertTrue(errors.get(0).getMessage().contains("out of supported range"), errors.get(0).getMessage());

        // Completely unparseable timestamp should return parse error
        out.clear();
        errors = RowCodec.normalizeRow(new TableSchema(List.of(field)), Map.of("ts", "not a date"), false, out);
        assertEquals(1, errors.size(), "Unparseable timestamp should be rejected");
        assertTrue(errors.get(0).getMessage().contains("Could not parse"), errors.get(0).getMessage());
    }

    @Test
    void unparseablePersistentTimestampsDoNotCrashReads() {
        // Simulates a bad timestamp inserted before write-time validation was added
        String bad = "99999-01-01 00:00:00";
        assertEquals(bad, RowCodec.encodeTimestamp(bad, RowCodec.TimestampFormat.ISO8601_STRING));
        assertEquals(bad, RowCodec.encodeTimestamp(bad, RowCodec.TimestampFormat.FLOAT64));
        assertEquals(bad, RowCodec.encodeTimestamp(bad, RowCodec.TimestampFormat.INT64));
    }

    @Test
    void validTimestampsAreNormalizedToIsoString() {
        TableFieldSchema field = new TableFieldSchema();
        field.setName("ts");
        field.setType("TIMESTAMP");

        String expected = "2023-10-01T12:00:00.000000Z";
        for (String input : List.of(
                "2023-10-01 12:00 UTC",
                "2023-10-01 14:00+02:00",
                "2023-10-01T12:00Z",
                "2023-10-01 14:00:00 +02:00"
        )) {
            Map<String, Object> out = new LinkedHashMap<>();
            List<ErrorProto> errors = RowCodec.normalizeRow(new TableSchema(List.of(field)), Map.of("ts", input), false, out);
            assertTrue(errors.isEmpty(), "Input should be accepted: " + input);
            assertEquals(expected, out.get("ts"), "Input should be normalized to ISO string: " + input);
        }
    }
    @Test
    void stagingRowNormalizesTimestampsAndPreservesOthers() {
        TableFieldSchema tsField = new TableFieldSchema();
        tsField.setName("ts");
        tsField.setType("TIMESTAMP");

        TableFieldSchema strField = new TableFieldSchema();
        strField.setName("s");
        strField.setType("STRING");

        TableFieldSchema nestedField = new TableFieldSchema();
        nestedField.setName("nested");
        nestedField.setType("RECORD");
        nestedField.setFields(List.of(tsField));

        TableFieldSchema repeatedField = new TableFieldSchema();
        repeatedField.setName("arr");
        repeatedField.setType("TIMESTAMP");
        repeatedField.setMode("REPEATED");

        TableSchema schema = new TableSchema(List.of(tsField, strField, nestedField, repeatedField));

        Map<String, Object> input = new HashMap<>();
        input.put("ts", "2023-10-01 12:00 UTC");
        input.put("s", "hello");
        input.put("nested", Map.of("ts", "1704164645.5"));
        input.put("arr", Arrays.asList("2023-10-01 14:00+02:00", null, "not a date"));

        Map<String, Object> output = RowCodec.stagingRow(schema, input);

        assertEquals("2023-10-01T12:00:00.000000Z", output.get("ts"));
        assertEquals("hello", output.get("s"));

        @SuppressWarnings("unchecked")
        Map<String, Object> nested = (Map<String, Object>) output.get("nested");
        assertEquals("2024-01-02T03:04:05.500000Z", nested.get("ts"));

        @SuppressWarnings("unchecked")
        List<Object> arr = (List<Object>) output.get("arr");
        assertEquals("2023-10-01T12:00:00.000000Z", arr.get(0));
        assertNull(arr.get(1));
        assertEquals("not a date", arr.get(2)); // unparseable falls back to original text
    }

    // ── Parameterized types: maxLength, precision, scale, roundingMode ──

    private static TableFieldSchema constrained(String type, String maxLength, String precision, String scale,
                                                String roundingMode) {
        TableFieldSchema field = new TableFieldSchema();
        field.setName("c");
        field.setType(type);
        field.setMaxLength(maxLength);
        field.setPrecision(precision);
        field.setScale(scale);
        field.setRoundingMode(roundingMode);
        return field;
    }

    private static TableFieldSchema normalizedField(TableFieldSchema field) {
        return RowCodec.normalizeSchema(new TableSchema(List.of(field))).getFields().get(0);
    }

    private static String invalidSchemaMessage(TableFieldSchema field) {
        GcpException e = assertThrows(GcpException.class, () -> RowCodec.normalizeSchema(new TableSchema(List.of(field))));
        assertEquals(400, e.getHttpStatus());
        assertEquals("invalid", e.getReason());
        return e.getMessage();
    }

    /** Writes one value through normalizeRow; returns the stored value, or the error message if rejected. */
    private static Object write(TableFieldSchema field, Object value) {
        TableFieldSchema schemaField = normalizedField(field);
        Map<String, Object> out = new LinkedHashMap<>();
        List<ErrorProto> errors = RowCodec.normalizeRow(new TableSchema(List.of(schemaField)),
                Map.of("c", value), false, out);
        return errors.isEmpty() ? out.get("c") : "ERROR: " + errors.get(0).getMessage();
    }

    @Test
    void constraintsAreKeptFromStringsAndNumbers() {
        TableFieldSchema fromStrings = normalizedField(constrained("STRING", "10", null, null, null));
        assertEquals("10", fromStrings.getMaxLength());

        TableFieldSchema fromNumbers = CoreJackson.jsonMapper().readValue(
                "{\"name\":\"c\",\"type\":\"NUMERIC\",\"precision\":10,\"scale\":2,\"roundingMode\":\"ROUND_HALF_EVEN\"}",
                TableFieldSchema.class);
        TableFieldSchema kept = normalizedField(fromNumbers);
        assertEquals("10", kept.getPrecision());
        assertEquals("2", kept.getScale());
        assertEquals("ROUND_HALF_EVEN", kept.getRoundingMode());

        TableFieldSchema longMax = CoreJackson.jsonMapper().readValue(
                "{\"name\":\"c\",\"type\":\"BYTES\",\"maxLength\":\"1048576\"}", TableFieldSchema.class);
        assertEquals("1048576", normalizedField(longMax).getMaxLength());
    }

    @Test
    void constraintsAreNormalizedToCanonicalStrings() {
        TableFieldSchema field = normalizedField(constrained("NUMERIC", null, " 010 ", "02", null));
        assertEquals("10", field.getPrecision());
        assertEquals("2", field.getScale());
    }

    @Test
    void absentConstraintsStayNull() {
        TableFieldSchema field = normalizedField(constrained("NUMERIC", null, null, null, null));
        assertNull(field.getMaxLength());
        assertNull(field.getPrecision());
        assertNull(field.getScale());
        assertNull(field.getRoundingMode());
    }

    @Test
    void constraintsSurviveInsideRecordsAndSerialization() {
        TableFieldSchema record = new TableFieldSchema();
        record.setName("r");
        record.setType("RECORD");
        record.setFields(List.of(constrained("STRING", "3", null, null, null)));
        TableFieldSchema normalized = normalizedField(record);
        assertEquals("3", normalized.getFields().get(0).getMaxLength());
        assertTrue(CoreJackson.jsonMapper().writeValueAsString(normalized).contains("\"maxLength\":\"3\""));
    }

    @Test
    void schemaWithoutConstraintsLoadsFromOldStoredJson() {
        TableFieldSchema old = CoreJackson.jsonMapper().readValue(
                "{\"name\":\"c\",\"type\":\"STRING\",\"mode\":\"NULLABLE\"}", TableFieldSchema.class);
        assertNull(old.getMaxLength());
        assertEquals("a very long value that is fine", write(old, "a very long value that is fine"));
        assertTrue(!CoreJackson.jsonMapper().writeValueAsString(old).contains("maxLength"));
    }

    @Test
    void maxLengthIsOnlyAllowedForStringAndBytes() {
        assertEquals("Field c: maxLength is only allowed for STRING and BYTES, not INTEGER",
                invalidSchemaMessage(constrained("INT64", "5", null, null, null)));
        assertEquals("Field c: maxLength is only allowed for STRING and BYTES, not NUMERIC",
                invalidSchemaMessage(constrained("NUMERIC", "5", null, null, null)));
        assertEquals("Field c: maxLength must be at least 1, got 0",
                invalidSchemaMessage(constrained("STRING", "0", null, null, null)));
        assertEquals("Field c: maxLength must be an integer, got abc",
                invalidSchemaMessage(constrained("STRING", "abc", null, null, null)));
        assertEquals("Field c: maxLength must be an integer, got 1.5",
                invalidSchemaMessage(constrained("STRING", "1.5", null, null, null)));
    }

    @Test
    void precisionScaleAndRoundingModeAreOnlyAllowedForNumericTypes() {
        assertEquals("Field c: precision is only allowed for NUMERIC and BIGNUMERIC, not STRING",
                invalidSchemaMessage(constrained("STRING", null, "5", null, null)));
        assertEquals("Field c: scale is only allowed for NUMERIC and BIGNUMERIC, not FLOAT",
                invalidSchemaMessage(constrained("FLOAT64", null, null, "2", null)));
        assertEquals("Field c: roundingMode is only allowed for NUMERIC and BIGNUMERIC, not STRING",
                invalidSchemaMessage(constrained("STRING", null, null, null, "ROUND_HALF_EVEN")));
    }

    @Test
    void scaleRequiresPrecision() {
        assertEquals("Field c: scale requires precision",
                invalidSchemaMessage(constrained("NUMERIC", null, null, "2", null)));
    }

    @Test
    void numericPrecisionAndScaleBoundsAreChecked() {
        // NUMERIC: 0 <= S <= 9 and max(1, S) <= P <= S + 29
        assertEquals("10", normalizedField(constrained("NUMERIC", null, "10", null, null)).getPrecision());
        assertEquals("29", normalizedField(constrained("NUMERIC", null, "29", "0", null)).getPrecision());
        assertEquals("38", normalizedField(constrained("NUMERIC", null, "38", "9", null)).getPrecision());
        assertEquals("Field c: scale for NUMERIC must be between 0 and 9, got 10",
                invalidSchemaMessage(constrained("NUMERIC", null, "20", "10", null)));
        assertEquals("Field c: scale for NUMERIC must be between 0 and 9, got -1",
                invalidSchemaMessage(constrained("NUMERIC", null, "20", "-1", null)));
        assertEquals("Field c: precision for NUMERIC with scale 0 must be between 1 and 29, got 30",
                invalidSchemaMessage(constrained("NUMERIC", null, "30", "0", null)));
        assertEquals("Field c: precision for NUMERIC with scale 0 must be between 1 and 29, got 0",
                invalidSchemaMessage(constrained("NUMERIC", null, "0", null, null)));
        assertEquals("Field c: precision for NUMERIC with scale 5 must be between 5 and 34, got 4",
                invalidSchemaMessage(constrained("NUMERIC", null, "4", "5", null)));
        assertEquals("Field c: precision for NUMERIC with scale 9 must be between 9 and 38, got 39",
                invalidSchemaMessage(constrained("NUMERIC", null, "39", "9", null)));
    }

    @Test
    void precisionEqualToScaleIsValid() {
        assertEquals("2", normalizedField(constrained("NUMERIC", null, "2", "2", null)).getPrecision());
        assertEquals("9", normalizedField(constrained("NUMERIC", null, "9", "9", null)).getPrecision());
        assertEquals("38", normalizedField(constrained("BIGNUMERIC", null, "38", "38", null)).getPrecision());
        assertEquals("38", normalizedField(constrained("BIGNUMERIC", null, "38", "38", null)).getScale());
    }

    @Test
    void numericWithPrecisionEqualToScaleAcceptsOnlyFractions() {
        TableFieldSchema field = constrained("NUMERIC", null, "2", "2", null);
        assertEquals("0.99", write(field, "0.99"));
        assertEquals("-0.99", write(field, "-0.99"));
        assertTrue(((String) write(field, "1")).startsWith("ERROR: Value out of range for field c"));
        // 0.995 rounds up to 1.00, which is out of range
        assertTrue(((String) write(field, "0.995")).startsWith("ERROR: Value out of range for field c"));
        assertEquals("0.98", write(constrained("NUMERIC", null, "2", "2", "ROUND_HALF_EVEN"), "0.985"));
    }

    @Test
    void bigNumericWithPrecisionEqualToScaleAcceptsOnlyFractions() {
        TableFieldSchema field = constrained("BIGNUMERIC", null, "38", "38", null);
        assertEquals("0." + "9".repeat(38), write(field, "0." + "9".repeat(38)));
        assertTrue(((String) write(field, "1")).startsWith("ERROR: Value out of range for field c"));
    }

    @Test
    void bigNumericPrecisionAndScaleBoundsAreChecked() {
        // BIGNUMERIC: 1 <= P-S <= 38 and 0 <= S <= 38
        assertEquals("76", normalizedField(constrained("BIGNUMERIC", null, "76", "38", null)).getPrecision());
        assertEquals("38", normalizedField(constrained("BIGNUMERIC", null, "38", "0", null)).getPrecision());
        assertEquals("Field c: scale for BIGNUMERIC must be between 0 and 38, got 39",
                invalidSchemaMessage(constrained("BIGNUMERIC", null, "77", "39", null)));
        assertEquals("Field c: precision for BIGNUMERIC with scale 0 must be between 1 and 38, got 39",
                invalidSchemaMessage(constrained("BIGNUMERIC", null, "39", "0", null)));
        assertEquals("Field c: precision for BIGNUMERIC with scale 38 must be between 38 and 76, got 77",
                invalidSchemaMessage(constrained("BIGNUMERIC", null, "77", "38", null)));
    }

    @Test
    void roundingModeMustBeKnown() {
        assertEquals("ROUND_HALF_AWAY_FROM_ZERO",
                normalizedField(constrained("NUMERIC", null, "5", "2", "ROUND_HALF_AWAY_FROM_ZERO")).getRoundingMode());
        assertEquals("Field c: roundingMode must be ROUND_HALF_AWAY_FROM_ZERO or ROUND_HALF_EVEN, got ROUND_UP",
                invalidSchemaMessage(constrained("NUMERIC", null, "5", "2", "ROUND_UP")));
    }

    @Test
    void invalidConstraintsInsideARecordAreRejected() {
        TableFieldSchema record = new TableFieldSchema();
        record.setName("r");
        record.setType("RECORD");
        record.setFields(List.of(constrained("INT64", "3", null, null, null)));
        assertEquals("Field c: maxLength is only allowed for STRING and BYTES, not INTEGER",
                invalidSchemaMessage(record));
    }

    @Test
    void stringMaxLengthCountsCharactersNotBytes() {
        TableFieldSchema field = constrained("STRING", "3", null, null, null);
        assertEquals("abc", write(field, "abc"));
        assertEquals("héé", write(field, "héé"));
        assertEquals("ERROR: Value too long for field c: STRING(3) allows at most 3 characters, got 4",
                write(field, "abcd"));
        assertEquals("", write(field, ""));
    }

    @Test
    void emojiCountsAsOneCharacter() {
        TableFieldSchema field = constrained("STRING", "2", null, null, null);
        // each emoji is two UTF-16 chars and four UTF-8 bytes but one code point
        assertEquals("\uD83D\uDE00\uD83D\uDE00", write(field, "\uD83D\uDE00\uD83D\uDE00"));
        assertEquals("ERROR: Value too long for field c: STRING(2) allows at most 2 characters, got 3",
                write(field, "\uD83D\uDE00\uD83D\uDE00\uD83D\uDE00"));
    }

    @Test
    void bytesMaxLengthCountsDecodedBytes() {
        TableFieldSchema field = constrained("BYTES", "4", null, null, null);
        // "AAAA" is 4 base64 characters but 3 bytes
        assertEquals("AAAA", write(field, "AAAA"));
        assertEquals("AAAAAA==", write(field, "AAAAAA=="));
        assertEquals("ERROR: Value too long for field c: BYTES(4) allows at most 4 bytes, got 5",
                write(field, "AAAAAAA="));
    }

    @Test
    void bytesWithInvalidBase64AreRejectedWhenLengthIsDeclared() {
        TableFieldSchema field = constrained("BYTES", "4", null, null, null);
        String result = (String) write(field, "not base64!");
        assertTrue(result.startsWith("ERROR: Field c is not valid base64"), result);
    }

    @Test
    void bytesWithoutMaxLengthStayUnchecked() {
        assertEquals("not base64!", write(constrained("BYTES", null, null, null, null), "not base64!"));
    }

    @Test
    void numericRoundsHalfAwayFromZeroByDefault() {
        TableFieldSchema field = constrained("NUMERIC", null, "5", "2", null);
        assertEquals("1.13", write(field, "1.125"));
        assertEquals("-1.13", write(field, "-1.125"));
        assertEquals("1.12", write(field, "1.124"));
        assertEquals("2", write(field, 2));
        assertEquals("1.5", write(field, 1.5));
        assertEquals("0.01", write(field, "0.005"));
        assertEquals("-0.01", write(field, "-0.005"));
    }

    @Test
    void numericDoesNotKeepTrailingZerosOrUseExponents() {
        TableFieldSchema field = constrained("NUMERIC", null, "9", "2", null);
        assertEquals("100", write(field, "100"));
        assertEquals("100", write(field, "100.00"));
        assertEquals("-100", write(field, "-100"));
        assertEquals("-1.5", write(field, "-1.500"));
        assertEquals("0", write(field, "0"));
        assertEquals("0", write(field, "0.00"));
        assertEquals("0", write(field, "-0.001"));
        assertEquals("1200", write(constrained("NUMERIC", null, "9", null, null), "1.2E+3"));
    }

    @Test
    void numericRoundsHalfEvenWhenAsked() {
        TableFieldSchema field = constrained("NUMERIC", null, "5", "2", "ROUND_HALF_EVEN");
        assertEquals("1.12", write(field, "1.125"));
        assertEquals("1.14", write(field, "1.135"));
        assertEquals("-1.12", write(field, "-1.125"));
        assertEquals("0", write(field, "0.005"));
        assertEquals("0.02", write(field, "0.015"));
    }

    @Test
    void explicitHalfAwayModeBehavesLikeTheDefault() {
        TableFieldSchema field = constrained("NUMERIC", null, "5", "2", "ROUND_HALF_AWAY_FROM_ZERO");
        assertEquals("1.13", write(field, "1.125"));
    }

    @Test
    void numericWithPrecisionOnlyHasScaleZero() {
        TableFieldSchema field = constrained("NUMERIC", null, "3", null, null);
        assertEquals("124", write(field, "123.5"));
        assertEquals("999", write(field, "999"));
        assertTrue(((String) write(field, "1000")).startsWith("ERROR: Value out of range for field c"));
    }

    @Test
    void numericRejectsTooManyIntegerDigitsAfterRounding() {
        TableFieldSchema field = constrained("NUMERIC", null, "5", "2", null);
        assertEquals("999.99", write(field, "999.99"));
        assertEquals("-999.99", write(field, "-999.99"));
        assertEquals("ERROR: Value out of range for field c: NUMERIC(5, 2) allows at most 3 integer digits, got 1000",
                write(field, "1000"));
        assertTrue(((String) write(field, "-1000.001")).startsWith("ERROR: Value out of range"));
        // 999.995 rounds up to 1000.00, which no longer fits
        assertTrue(((String) write(field, "999.995")).startsWith("ERROR: Value out of range"));
        assertEquals("999.99", write(constrained("NUMERIC", null, "5", "2", "ROUND_HALF_EVEN"), "999.994"));
    }

    @Test
    void numericRejectsUnparseableTextWhenPrecisionIsDeclared() {
        assertEquals("ERROR: Cannot convert value to NUMERIC (bad value): abc",
                write(constrained("NUMERIC", null, "5", "2", null), "abc"));
    }

    @Test
    void roundingModeWithoutPrecisionRoundsToTheTypesOwnScale() {
        TableFieldSchema halfEven = constrained("NUMERIC", null, null, null, "ROUND_HALF_EVEN");
        assertEquals("1", write(halfEven, "1.0000000005"));
        assertEquals("1.000000002", write(halfEven, "1.0000000015"));
        TableFieldSchema halfAway = constrained("NUMERIC", null, null, null, "ROUND_HALF_AWAY_FROM_ZERO");
        assertEquals("1.000000001", write(halfAway, "1.0000000005"));
        assertEquals("1.000000002", write(halfAway, "1.0000000015"));
        assertEquals("-1.000000001", write(halfAway, "-1.0000000005"));
        // an integer part beyond the type's own 29 digits is out of range
        assertTrue(((String) write(halfAway, "1" + "0".repeat(29))).startsWith("ERROR: Value out of range"));
    }

    @Test
    void bigNumericRoundingModeWithoutPrecisionRoundsToScale38() {
        String half = "0." + "0".repeat(38) + "5";
        assertEquals("0", write(constrained("BIGNUMERIC", null, null, null, "ROUND_HALF_EVEN"), half));
        assertEquals("0." + "0".repeat(37) + "1",
                write(constrained("BIGNUMERIC", null, null, null, "ROUND_HALF_AWAY_FROM_ZERO"), half));
    }

    @Test
    void bigNumericRoundingModeWithoutPrecisionUsesTheFullBigNumericRange() {
        TableFieldSchema field = constrained("BIGNUMERIC", null, null, null, "ROUND_HALF_EVEN");
        assertEquals("4" + "0".repeat(38), write(field, "4E+38"));
        assertEquals("-4" + "0".repeat(38), write(field, "-4E+38"));
        String outside = "ERROR: Value out of range for field c: ";
        assertEquals(outside + "6E+38 is outside the BIGNUMERIC range", write(field, "6E+38"));
        assertEquals(outside + "-6E+38 is outside the BIGNUMERIC range", write(field, "-6E+38"));
        // 40 integer digits fail the digit pre-check
        assertTrue(((String) write(field, "1E+39")).startsWith(outside));
    }

    @Test
    void unspecifiedRoundingModeCountsAsAbsent() {
        assertNull(normalizedField(constrained("STRING", null, null, null, "ROUNDING_MODE_UNSPECIFIED"))
                .getRoundingMode());
        TableFieldSchema numeric = normalizedField(constrained("NUMERIC", null, null, null, "ROUNDING_MODE_UNSPECIFIED"));
        assertNull(numeric.getRoundingMode());
        // no rounding and no check, like a field that declares nothing
        assertEquals("1.123456789123", write(constrained("NUMERIC", null, null, null, "ROUNDING_MODE_UNSPECIFIED"),
                "1.123456789123"));
        assertEquals("abc", write(constrained("NUMERIC", null, null, null, "ROUNDING_MODE_UNSPECIFIED"), "abc"));
    }

    @Test
    void craftedExponentsDoNotHangDecimalCoercion() {
        TableFieldSchema field = constrained("NUMERIC", null, "5", "2", null);
        TableFieldSchema roundingOnly = constrained("NUMERIC", null, null, null, "ROUND_HALF_EVEN");
        assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
            assertTrue(((String) write(field, "1E+999999999")).startsWith("ERROR: Value out of range for field c"));
            assertEquals("0", write(field, "1E-999999999"));
            assertTrue(((String) write(roundingOnly, "1E+999999999")).startsWith("ERROR: Value out of range"));
            assertEquals("0", write(roundingOnly, "1E-999999999"));
            assertEquals("0", write(field, "0E+999999999"));
            assertTrue(((String) write(field, "-1E+999999999")).startsWith("ERROR: Value out of range"));
        });
    }

    @Test
    void numericWithoutPrecisionIsStoredAsIs() {
        TableFieldSchema field = constrained("NUMERIC", null, null, null, null);
        assertEquals("1.123456789123", write(field, "1.123456789123"));
        assertEquals("abc", write(field, "abc"));
    }

    @Test
    void bigNumericUsesItsOwnBounds() {
        TableFieldSchema field = constrained("BIGNUMERIC", null, "40", "2", null);
        String thirtyEightNines = "9".repeat(38);
        assertEquals(thirtyEightNines, write(field, thirtyEightNines));
        assertEquals("ERROR: Value out of range for field c: BIGNUMERIC(40, 2) allows at most 38 integer digits, got 1"
                + "0".repeat(38), write(field, "1" + "0".repeat(38)));
        assertEquals("0." + "1".repeat(38),
                write(constrained("BIGNUMERIC", null, "76", "38", null), "0." + "1".repeat(38)));
    }

    @Test
    void constraintsApplyInsideRepeatedFields() {
        TableFieldSchema field = constrained("STRING", "2", null, null, null);
        field.setMode("REPEATED");
        assertEquals(List.of("ab", "c"), write(field, List.of("ab", "c")));
        assertEquals("ERROR: Value too long for field c: STRING(2) allows at most 2 characters, got 3",
                write(field, List.of("ab", "cde")));
    }

    @Test
    void constraintsApplyInsideNestedRecords() {
        TableFieldSchema inner = constrained("NUMERIC", null, "4", "1", null);
        inner.setName("amount");
        TableFieldSchema tags = constrained("STRING", "2", null, null, null);
        tags.setName("tags");
        tags.setMode("REPEATED");
        TableFieldSchema record = new TableFieldSchema();
        record.setName("c");
        record.setType("RECORD");
        record.setFields(List.of(inner, tags));

        Object ok = write(record, Map.of("amount", "1.25", "tags", List.of("ab")));
        assertEquals(Map.of("amount", "1.3", "tags", List.of("ab")), ok);
        Object tooLong = write(record, Map.of("amount", "1", "tags", List.of("abc")));
        assertEquals("ERROR: Value too long for field tags: STRING(2) allows at most 2 characters, got 3", tooLong);
        Object outOfRange = write(record, Map.of("amount", "1000", "tags", List.of("ab")));
        assertTrue(((String) outOfRange).startsWith("ERROR: Value out of range for field amount"));
    }

    @Test
    void coerceValueEnforcesConstraintsForQueryWrites() {
        TableFieldSchema field = normalizedField(constrained("STRING", "2", null, null, null));
        assertEquals("ab", RowCodec.coerceValue(field, "ab"));
        assertThrows(IllegalArgumentException.class, () -> RowCodec.coerceValue(field, "abc"));
    }
}
