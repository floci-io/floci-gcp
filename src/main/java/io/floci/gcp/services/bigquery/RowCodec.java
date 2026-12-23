package io.floci.gcp.services.bigquery;

import io.floci.core.json.CoreJackson;
import io.floci.gcp.core.common.GcpException;
import io.floci.gcp.services.bigquery.model.ErrorProto;
import io.floci.gcp.services.bigquery.model.TableCell;
import io.floci.gcp.services.bigquery.model.TableFieldSchema;
import io.floci.gcp.services.bigquery.model.TableRow;
import io.floci.gcp.services.bigquery.model.TableSchema;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Schema-aware conversion between {@code insertAll} JSON rows, the normalized stored
 * representation, and BigQuery's {@code {f:[{v:...}]}} wire encoding. Scalar cell values
 * are always strings on the wire; REPEATED cells are arrays of {@code {v:...}} and RECORD
 * cells nest {@code {f:[...]}} (the exact contract of the SDK's {@code FieldValue.fromPb}).
 */
final class RowCodec {

    private static final ObjectMapper JSON_MAPPER = CoreJackson.jsonMapper();

    private RowCodec() {}

    /** Standard SQL → legacy type-name mapping; the SDK round-trips legacy names. */
    static String legacyType(String type) {
        if (type == null) {
            return "STRING";
        }
        return switch (type.toUpperCase()) {
            case "INT64" -> "INTEGER";
            case "FLOAT64" -> "FLOAT";
            case "BOOL" -> "BOOLEAN";
            case "STRUCT" -> "RECORD";
            default -> type.toUpperCase();
        };
    }

    static TableSchema normalizeSchema(TableSchema schema) {
        if (schema == null || schema.getFields() == null) {
            return schema;
        }
        return new TableSchema(normalizeFields(schema.getFields()));
    }

    /**
     * A query result's schema as BigQuery names it: a STRUCT field whose declared name starts with
     * {@code _field_} is output as {@code _field_<position>}. Only the reported schema changes, so the query and
     * an outer query still read the field by its declared name.
     */
    static TableSchema resultSchema(TableSchema schema) {
        if (schema == null || schema.getFields() == null) {
            return schema;
        }
        return new TableSchema(schema.getFields().stream()
                .map(field -> positionalStructNames(field, field.getName()))
                .toList());
    }

    private static TableFieldSchema positionalStructNames(TableFieldSchema field, String name) {
        TableFieldSchema copy = new TableFieldSchema();
        copy.setName(name);
        copy.setType(field.getType());
        copy.setMode(field.getMode());
        copy.setDescription(field.getDescription());
        copy.setMaxLength(field.getMaxLength());
        copy.setPrecision(field.getPrecision());
        copy.setScale(field.getScale());
        copy.setRoundingMode(field.getRoundingMode());
        List<TableFieldSchema> children = field.getFields();
        if (children != null) {
            List<TableFieldSchema> named = new ArrayList<>(children.size());
            for (int position = 0; position < children.size(); position++) {
                named.add(positionalStructNames(children.get(position), positionalName(children, position)));
            }
            copy.setFields(named);
        }
        return copy;
    }

    /** A {@code _field_} name is reported by position, unless a sibling already has that name. */
    private static String positionalName(List<TableFieldSchema> siblings, int position) {
        String declared = siblings.get(position).getName();
        if (!declared.startsWith("_field_")) {
            return declared;
        }
        String positional = "_field_" + (position + 1);
        for (int other = 0; other < siblings.size(); other++) {
            if (other != position && siblings.get(other).getName().equalsIgnoreCase(positional)) {
                return declared;
            }
        }
        return positional;
    }

    private static List<TableFieldSchema> normalizeFields(List<TableFieldSchema> fields) {
        List<TableFieldSchema> normalized = new ArrayList<>(fields.size());
        for (TableFieldSchema field : fields) {
            TableFieldSchema copy = new TableFieldSchema();
            String name = field.getName();
            if (name == null || name.isBlank()) {
                throw GcpException.invalidArgument("Table schema field name cannot be empty").withReason("invalid");
            }
            copy.setName(name);
            copy.setType(legacyType(field.getType()));
            copy.setMode(field.getMode() != null && !field.getMode().isBlank()
                    ? field.getMode().toUpperCase() : "NULLABLE");
            copy.setDescription(field.getDescription());
            if (field.getFields() != null) {
                copy.setFields(normalizeFields(field.getFields()));
            }
            normalizeConstraints(field, copy);
            normalized.add(copy);
        }
        return normalized;
    }

    /**
     * Validates the parameterized-type attributes of a field ({@code maxLength}, {@code precision},
     * {@code scale}, {@code roundingMode}) and stores them on {@code copy} as canonical int64 strings.
     */
    private static void normalizeConstraints(TableFieldSchema field, TableFieldSchema copy) {
        String type = copy.getType();
        String name = field.getName();
        Long maxLength = constraintNumber(field.getMaxLength(), "maxLength", name);
        Long precision = constraintNumber(field.getPrecision(), "precision", name);
        Long scale = constraintNumber(field.getScale(), "scale", name);
        String roundingMode = field.getRoundingMode() == null || field.getRoundingMode().isBlank()
                || "ROUNDING_MODE_UNSPECIFIED".equals(field.getRoundingMode())
                ? null : field.getRoundingMode();
        boolean decimal = "NUMERIC".equals(type) || "BIGNUMERIC".equals(type);
        if (maxLength != null) {
            if (!"STRING".equals(type) && !"BYTES".equals(type)) {
                throw invalidSchema("Field " + name + ": maxLength is only allowed for STRING and BYTES, not " + type);
            }
            if (maxLength < 1) {
                throw invalidSchema("Field " + name + ": maxLength must be at least 1, got " + maxLength);
            }
            copy.setMaxLength(Long.toString(maxLength));
        }
        if (precision != null || scale != null || roundingMode != null) {
            if (!decimal) {
                String attribute = precision != null ? "precision" : scale != null ? "scale" : "roundingMode";
                throw invalidSchema("Field " + name + ": " + attribute
                        + " is only allowed for NUMERIC and BIGNUMERIC, not " + type);
            }
        }
        if (scale != null && precision == null) {
            throw invalidSchema("Field " + name + ": scale requires precision");
        }
        if (precision != null) {
            boolean big = "BIGNUMERIC".equals(type);
            long maxExtraDigits = big ? 38 : 29;
            long maxScale = big ? 38 : 9;
            long effectiveScale = scale == null ? 0 : scale;
            if (scale != null && (scale < 0 || scale > maxScale)) {
                throw invalidSchema("Field " + name + ": scale for " + type + " must be between 0 and " + maxScale
                        + ", got " + scale);
            }
            long minPrecision = Math.max(1, effectiveScale);
            long maxPrecision = effectiveScale + maxExtraDigits;
            if (precision < minPrecision || precision > maxPrecision) {
                throw invalidSchema("Field " + name + ": precision for " + type + " with scale " + effectiveScale
                        + " must be between " + minPrecision + " and " + maxPrecision + ", got " + precision);
            }
            copy.setPrecision(Long.toString(precision));
            if (scale != null) {
                copy.setScale(Long.toString(scale));
            }
        }
        if (roundingMode != null) {
            if (!"ROUND_HALF_AWAY_FROM_ZERO".equals(roundingMode) && !"ROUND_HALF_EVEN".equals(roundingMode)) {
                throw invalidSchema("Field " + name + ": roundingMode must be ROUND_HALF_AWAY_FROM_ZERO or "
                        + "ROUND_HALF_EVEN, got " + roundingMode);
            }
            copy.setRoundingMode(roundingMode);
        }
    }

    private static Long constraintNumber(String value, String attribute, String fieldName) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return new BigDecimal(value.trim()).longValueExact();
        } catch (ArithmeticException | NumberFormatException e) {
            throw invalidSchema("Field " + fieldName + ": " + attribute + " must be an integer, got " + value);
        }
    }

    private static GcpException invalidSchema(String message) {
        return GcpException.invalidArgument(message).withReason("invalid");
    }

    /**
     * Validates and coerces one {@code insertAll} JSON object against the schema.
     * Returns the per-row errors (empty = accepted); the normalized row is written to
     * {@code out} keyed by canonical field names.
     */
    static List<ErrorProto> normalizeRow(TableSchema schema, Map<String, Object> json,
                                         boolean ignoreUnknownValues, Map<String, Object> out) {
        return normalizeRow(schema, json, ignoreUnknownValues, false, out);
    }

    /**
     * {@code nativeJson} selects how JSON columns read their value. In a NEWLINE_DELIMITED_JSON
     * load the value is the JSON value itself, so a string is stored as a JSON string. In
     * {@code insertAll} a string carries JSON text. Both verified against BigQuery.
     */
    static List<ErrorProto> normalizeRow(TableSchema schema, Map<String, Object> json,
                                         boolean ignoreUnknownValues, boolean nativeJson,
                                         Map<String, Object> out) {
        return normalizeRow(schema, json, ignoreUnknownValues, nativeJson ? JsonInput.NATIVE : JsonInput.TEXT, out);
    }

    /**
     * How a JSON field's value arrives: as JSON text ({@code insertAll}) or as the JSON value itself
     * (NEWLINE_DELIMITED_JSON load). Either way every JSON cell, top-level or nested, is stored as
     * JSON text, which is what {@code tabledata.list} returns; {@link #stagingRow} parses nested
     * cells back for the query engine.
     */
    private enum JsonInput { TEXT, NATIVE }

    private static List<ErrorProto> normalizeRow(TableSchema schema, Map<String, Object> json,
                                                 boolean ignoreUnknownValues, JsonInput jsonInput,
                                                 Map<String, Object> out) {
        List<ErrorProto> errors = new ArrayList<>();
        List<TableFieldSchema> fields = schema != null && schema.getFields() != null
                ? schema.getFields() : List.of();

        Map<String, TableFieldSchema> byLowerName = new LinkedHashMap<>();
        fields.forEach(f -> byLowerName.put(f.getName().toLowerCase(), f));

        if (!ignoreUnknownValues) {
            for (String key : json.keySet()) {
                if (!byLowerName.containsKey(key.toLowerCase())) {
                    errors.add(error("invalid", key, "no such field: " + key + "."));
                }
            }
        }

        for (TableFieldSchema field : fields) {
            Object raw = valueFor(json, field.getName());
            if (raw == null) {
                if ("REQUIRED".equals(field.getMode())) {
                    errors.add(error("invalid", field.getName(),
                            "Missing required field: " + field.getName() + "."));
                } else {
                    out.put(field.getName(), null);
                }
                continue;
            }
            try {
                out.put(field.getName(), coerce(field, raw, ignoreUnknownValues, jsonInput));
            } catch (IllegalArgumentException e) {
                errors.add(error("invalid", field.getName(), e.getMessage()));
            }
        }
        return errors;
    }

    private static Object valueFor(Map<String, Object> json, String fieldName) {
        if (json.containsKey(fieldName)) {
            return json.get(fieldName);
        }
        return json.entrySet().stream()
                .filter(e -> e.getKey().equalsIgnoreCase(fieldName))
                .map(Map.Entry::getValue)
                .findFirst().orElse(null);
    }

    /**
     * Coerces one value to a declared field, the way {@code insertAll} does. Query jobs writing into
     * a destination table need the same check, because the declared schema is authoritative there
     * too. Throws {@link IllegalArgumentException} with the caller-facing message.
     */
    static Object coerceValue(TableFieldSchema field, Object raw) {
        return coerce(field, raw, false, JsonInput.TEXT);
    }

    private static Object coerce(TableFieldSchema field, Object raw, boolean ignoreUnknownValues,
                                 JsonInput jsonInput) {
        if ("REPEATED".equals(field.getMode())) {
            if (!(raw instanceof List<?> list)) {
                throw new IllegalArgumentException(
                        "Repeated field " + field.getName() + " requires an array value.");
            }
            List<Object> coerced = new ArrayList<>(list.size());
            for (Object element : list) {
                coerced.add(coerceScalar(field, element, ignoreUnknownValues, jsonInput));
            }
            return coerced;
        }
        return coerceScalar(field, raw, ignoreUnknownValues, jsonInput);
    }

    @SuppressWarnings("unchecked")
    private static Object coerceScalar(TableFieldSchema field, Object raw, boolean ignoreUnknownValues,
                                       JsonInput jsonInput) {
        String type = field.getType();
        switch (type) {
            case "INTEGER" -> {
                if (raw instanceof Long || raw instanceof Integer || raw instanceof Short || raw instanceof Byte) {
                    return ((Number) raw).longValue();
                }
                if (raw instanceof Number n && n.doubleValue() == Math.floor(n.doubleValue())) {
                    try {
                        // Exact, so a value outside INT64 is rejected rather than wrapped or clamped.
                        return new BigDecimal(n.toString()).longValueExact();
                    } catch (ArithmeticException | NumberFormatException ignored) {
                        // falls through to the error below
                    }
                }
                if (raw instanceof String s) {
                    try {
                        return Long.parseLong(s.trim());
                    } catch (NumberFormatException ignored) {
                        // falls through to the error below
                    }
                }
                throw new IllegalArgumentException("Cannot convert value to integer (bad value): " + raw);
            }
            case "FLOAT" -> {
                if (raw instanceof Number n) {
                    return n.doubleValue();
                }
                if (raw instanceof String s) {
                    try {
                        return Double.parseDouble(s.trim());
                    } catch (NumberFormatException ignored) {
                        // falls through to the error below
                    }
                }
                throw new IllegalArgumentException("Cannot convert value to double (bad value): " + raw);
            }
            case "BOOLEAN" -> {
                if (raw instanceof Boolean b) {
                    return b;
                }
                if (raw instanceof String s && ("true".equalsIgnoreCase(s) || "false".equalsIgnoreCase(s))) {
                    return Boolean.parseBoolean(s);
                }
                throw new IllegalArgumentException("Cannot convert value to boolean (bad value): " + raw);
            }
            case "RECORD" -> {
                if (raw instanceof Map<?, ?> map) {
                    Map<String, Object> nested = new LinkedHashMap<>();
                    TableSchema subSchema = new TableSchema(field.getFields() != null
                            ? field.getFields() : List.of());
                    List<ErrorProto> nestedErrors =
                            normalizeRow(subSchema, (Map<String, Object>) map, ignoreUnknownValues,
                                    jsonInput, nested);
                    if (!nestedErrors.isEmpty()) {
                        throw new IllegalArgumentException(nestedErrors.get(0).getMessage());
                    }
                    return nested;
                }
                throw new IllegalArgumentException("Record field " + field.getName() + " requires an object value.");
            }
            case "TIMESTAMP" -> {
                String str = String.valueOf(raw);
                Long micros;
                try {
                    micros = timestampMicros(str);
                    if (micros == null) {
                        throw new IllegalArgumentException("Could not parse '" + raw + "' as a timestamp. Required format is YYYY-MM-DD HH:MM[:SS[.SSSSSS]]");
                    }
                    if (micros < -62135596800000000L || micros > 253402300799999999L) {
                        throw new IllegalArgumentException("Timestamp is out of supported range: " + raw);
                    }
                } catch (Exception e) {
                    if (e instanceof IllegalArgumentException) {
                        throw (IllegalArgumentException) e;
                    }
                    throw new IllegalArgumentException("Could not parse '" + raw + "' as a timestamp. Required format is YYYY-MM-DD HH:MM[:SS[.SSSSSS]]", e);
                }
                return ISO_MICROS.format(Instant.EPOCH.plus(micros, ChronoUnit.MICROS));
            }
            case "JSON" -> {
                if (jsonInput == JsonInput.TEXT) {
                    return storedAsText(type, raw);
                }
                try {
                    return JSON_MAPPER.writeValueAsString(raw);
                } catch (JacksonException e) {
                    throw new IllegalArgumentException("Cannot convert value to JSON (bad value): " + raw, e);
                }
            }
            case "STRING" -> {
                String text = (String) storedAsText(type, raw);
                if (field.getMaxLength() != null) {
                    long limit = Long.parseLong(field.getMaxLength());
                    long length = text.codePointCount(0, text.length());
                    if (length > limit) {
                        throw new IllegalArgumentException("Value too long for field " + field.getName()
                                + ": STRING(" + limit + ") allows at most " + limit + " characters, got " + length);
                    }
                }
                return text;
            }
            case "BYTES" -> {
                String text = (String) storedAsText(type, raw);
                if (field.getMaxLength() != null) {
                    long limit = Long.parseLong(field.getMaxLength());
                    int length;
                    try {
                        length = Base64.getDecoder().decode(text).length;
                    } catch (IllegalArgumentException e) {
                        throw new IllegalArgumentException("Field " + field.getName()
                                + " is not valid base64: " + e.getMessage(), e);
                    }
                    if (length > limit) {
                        throw new IllegalArgumentException("Value too long for field " + field.getName()
                                + ": BYTES(" + limit + ") allows at most " + limit + " bytes, got " + length);
                    }
                }
                return text;
            }
            case "NUMERIC", "BIGNUMERIC" -> {
                String text = (String) storedAsText(type, raw);
                if (field.getPrecision() == null && field.getRoundingMode() == null) {
                    return text;
                }
                return constrainedDecimal(field, text);
            }
            default -> {
                return storedAsText(type, raw);
            }
        }
    }

    /** BIGNUMERIC's range: 2^255 - 1 and -2^255, both with scale 38. */
    private static final BigDecimal BIGNUMERIC_MAX = new BigDecimal(BigInteger.TWO.pow(255).subtract(BigInteger.ONE), 38);
    private static final BigDecimal BIGNUMERIC_MIN = new BigDecimal(BigInteger.TWO.pow(255).negate(), 38);

    /**
     * Rounds to the declared scale and rejects a value with too many integer digits. Without a
     * precision (only a roundingMode) the type's own scale (9 or 38) and integer-digit limit apply.
     */
    private static String constrainedDecimal(TableFieldSchema field, String text) {
        boolean big = "BIGNUMERIC".equals(field.getType());
        long scale;
        long integerDigits;
        if (field.getPrecision() == null) {
            scale = big ? 38 : 9;
            // BIGNUMERIC reaches 39 integer digits (5.78E+38); the exact bounds are checked after rounding.
            integerDigits = big ? 39 : 29;
        } else {
            long precision = Long.parseLong(field.getPrecision());
            scale = field.getScale() == null ? 0 : Long.parseLong(field.getScale());
            integerDigits = precision - scale;
        }
        String declared = field.getPrecision() == null ? field.getType()
                : field.getType() + "(" + field.getPrecision() + ", " + scale + ")";
        BigDecimal value;
        try {
            value = new BigDecimal(text.trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Cannot convert value to " + field.getType()
                    + " (bad value): " + text, e);
        }
        boolean ownRange = big && field.getPrecision() == null;
        IllegalArgumentException outOfRange = new IllegalArgumentException(ownRange
                ? "Value out of range for field " + field.getName() + ": " + text + " is outside the BIGNUMERIC range"
                : "Value out of range for field " + field.getName() + ": " + declared + " allows at most "
                + integerDigits + " integer digits, got " + text);
        try {
            if (value.signum() == 0) {
                return "0";
            }
            // Decided from precision and scale alone, so a crafted exponent never reaches setScale.
            long valueIntegerDigits = (long) value.precision() - value.scale();
            if (valueIntegerDigits > integerDigits) {
                throw outOfRange;
            }
            if (valueIntegerDigits <= -(scale + 1)) {
                return "0";
            }
            RoundingMode mode = "ROUND_HALF_EVEN".equals(field.getRoundingMode())
                    ? RoundingMode.HALF_EVEN : RoundingMode.HALF_UP;
            BigDecimal rounded = value.setScale((int) scale, mode);
            boolean tooLarge = ownRange
                    ? rounded.compareTo(BIGNUMERIC_MAX) > 0 || rounded.compareTo(BIGNUMERIC_MIN) < 0
                    : rounded.abs().compareTo(BigDecimal.TEN.pow((int) integerDigits)) >= 0;
            if (tooLarge) {
                throw outOfRange;
            }
            return rounded.stripTrailingZeros().toPlainString();
        } catch (ArithmeticException e) {
            throw new IllegalArgumentException("Cannot convert value to " + field.getType()
                    + " (bad value): " + text, e);
        }
    }

    private static Object storedAsText(String type, Object raw) {
        // STRING, DATE, TIME, DATETIME, NUMERIC, BYTES... stored textually
        if (raw instanceof String || raw instanceof Number || raw instanceof Boolean) {
            return String.valueOf(raw);
        }
        throw new IllegalArgumentException("Cannot convert value to " + type + " (bad value): " + raw);
    }

    /**
     * A stored row as the query engine stages it. Top-level JSON columns stay text, because they
     * are staged as VARCHAR and cast ({@link DuckTypes#stagedAsText}). JSON inside a RECORD or a
     * REPEATED field is read by {@code read_json} as is, so its stored JSON text is parsed back into
     * the JSON value; otherwise the query would see a JSON string.
     */
    static Map<String, Object> stagingRow(TableSchema schema, Map<String, Object> row) {
        return stagingRow(schema, row, true);
    }

    private static Map<String, Object> stagingRow(TableSchema schema, Map<String, Object> row, boolean topLevel) {
        List<TableFieldSchema> fields = schema != null && schema.getFields() != null
                ? schema.getFields() : List.of();
        Map<String, Object> staged = new LinkedHashMap<>(row);
        for (TableFieldSchema field : fields) {
            Object value = row.get(field.getName());
            if (value == null) {
                continue;
            }
            if ("REPEATED".equals(field.getMode()) && value instanceof List<?> list) {
                List<Object> elements = new ArrayList<>(list.size());
                for (Object element : list) {
                    elements.add(stagingScalar(field, element, false));
                }
                staged.put(field.getName(), elements);
            } else {
                staged.put(field.getName(), stagingScalar(field, value, topLevel));
            }
        }
        return staged;
    }

    @SuppressWarnings("unchecked")
    private static Object stagingScalar(TableFieldSchema field, Object value, boolean topLevel) {
        if ("RECORD".equals(field.getType()) && value instanceof Map<?, ?> map) {
            TableSchema subSchema = new TableSchema(field.getFields() != null ? field.getFields() : List.of());
            return stagingRow(subSchema, (Map<String, Object>) map, false);
        }
        if ("TIMESTAMP".equals(field.getType())) {
            return value == null ? null
                    : encodeTimestamp(String.valueOf(value), TimestampFormat.ISO8601_STRING);
        }
        if (!topLevel && "JSON".equals(field.getType()) && value instanceof String text) {
            try {
                return JSON_MAPPER.readTree(text);
            } catch (JacksonException e) {
                // insertAll does not validate JSON text yet; keep such a value as it was staged before.
                return text;
            }
        }
        return value;
    }

    /**
     * Wire format of TIMESTAMP cells: {@code FLOAT64} (epoch seconds, the default),
     * {@code INT64} (epoch microseconds) or {@code ISO8601_STRING}, per
     * {@code formatOptions.useInt64Timestamp} / {@code formatOptions.timestampOutputFormat}.
     */
    enum TimestampFormat {
        FLOAT64, INT64, ISO8601_STRING;

        static TimestampFormat of(Boolean useInt64Timestamp, String timestampOutputFormat) {
            if (timestampOutputFormat != null) {
                switch (timestampOutputFormat.toUpperCase()) {
                    case "INT64" -> {
                        return INT64;
                    }
                    case "ISO8601_STRING" -> {
                        return ISO8601_STRING;
                    }
                    case "FLOAT64" -> {
                        return FLOAT64;
                    }
                    default -> {
                        // TIMESTAMP_OUTPUT_FORMAT_UNSPECIFIED falls back to useInt64Timestamp
                    }
                }
            }
            return Boolean.TRUE.equals(useInt64Timestamp) ? INT64 : FLOAT64;
        }
    }

    static List<TableRow> encodeRows(TableSchema schema, List<Map<String, Object>> rows) {
        return encodeRows(schema, rows, TimestampFormat.FLOAT64);
    }

    static List<TableRow> encodeRows(TableSchema schema, List<Map<String, Object>> rows, TimestampFormat format) {
        List<TableRow> encoded = new ArrayList<>(rows.size());
        for (Map<String, Object> row : rows) {
            encoded.add(encodeRow(schema, row, format));
        }
        return encoded;
    }

    static TableRow encodeRow(TableSchema schema, Map<String, Object> row, TimestampFormat format) {
        List<TableFieldSchema> fields = schema != null && schema.getFields() != null
                ? schema.getFields() : List.of();
        List<TableCell> cells = new ArrayList<>(fields.size());
        for (TableFieldSchema field : fields) {
            cells.add(new TableCell(encodeValue(field, row.get(field.getName()), format)));
        }
        return new TableRow(cells);
    }


    private static Object encodeValue(TableFieldSchema field, Object value, TimestampFormat format) {
        if (value == null) {
            // BigQuery never returns a NULL ARRAY: query results and tabledata.list carry it as [].
            return "REPEATED".equals(field.getMode()) ? List.of() : null;
        }
        if ("REPEATED".equals(field.getMode()) && value instanceof List<?> list) {
            List<Map<String, Object>> wrapped = new ArrayList<>(list.size());
            for (Object element : list) {
                Map<String, Object> cell = new LinkedHashMap<>();
                cell.put("v", encodeScalar(field, element, format));
                wrapped.add(cell);
            }
            return wrapped;
        }
        return encodeScalar(field, value, format);
    }

    @SuppressWarnings("unchecked")
    private static Object encodeScalar(TableFieldSchema field, Object value, TimestampFormat format) {
        if (value == null) {
            return null;
        }
        if ("RECORD".equals(field.getType()) && value instanceof Map<?, ?> map) {
            TableSchema subSchema = new TableSchema(field.getFields() != null ? field.getFields() : List.of());
            return Map.of("f", encodeRow(subSchema, (Map<String, Object>) map, format).getF());
        }
        if (value instanceof Boolean b) {
            return b ? "true" : "false";
        }
        if ("TIMESTAMP".equals(field.getType())) {
            return encodeTimestamp(String.valueOf(value), format);
        }
        return String.valueOf(value);
    }

    /**
     * Stored TIMESTAMP values are normalized ISO-8601 strings from {@code insertAll},
     * or epoch seconds from the SQL engine; the wire always
     * carries the requested numeric or ISO form, which is what the SDKs parse.
     */
    static String encodeTimestamp(String stored, TimestampFormat format) {
        Long micros;
        try {
            micros = timestampMicros(stored);
        } catch (DateTimeParseException | ArithmeticException e) {
            return stored;
        }
        if (micros == null) {
            return stored;
        }
        return switch (format) {
            case INT64 -> String.valueOf(micros);
            case ISO8601_STRING -> ISO_MICROS.format(Instant.EPOCH.plus(micros, ChronoUnit.MICROS));
            case FLOAT64 -> DuckTypes.microsToSeconds(micros);
        };
    }

    private static final DateTimeFormatter ISO_MICROS =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSSSSS'Z'").withZone(ZoneOffset.UTC);

    private static Long timestampMicros(String stored) {
        String text = stored.trim();
        try {
            return new BigDecimal(text).movePointRight(6).setScale(0, RoundingMode.HALF_UP).longValueExact();
        } catch (NumberFormatException | ArithmeticException ignored) {
            // not epoch seconds; try civil forms below
        }
        String normalized = text.endsWith(" UTC") ? text.substring(0, text.length() - 4) + "Z" : text;
        normalized = normalized.replaceFirst("^(-?\\d{4,})/(\\d{2})/(\\d{2})", "$1-$2-$3");
        normalized = normalized.replaceFirst("^(-?\\d{4,}-\\d{2}-\\d{2}[ T]\\d{2}:\\d{2})(Z|[+-].*)?$", "$1:00$2");
        String seconds = DuckTypes.timestampTextToSeconds(normalized);
        if (seconds.equals(normalized)) {
            return null;
        }
        return new BigDecimal(seconds).movePointRight(6).longValueExact();
    }

    private static ErrorProto error(String reason, String location, String message) {
        ErrorProto error = new ErrorProto();
        error.setReason(reason);
        error.setLocation(location);
        error.setMessage(message);
        return error;
    }
}
