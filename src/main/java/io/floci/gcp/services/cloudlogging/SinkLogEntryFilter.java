package io.floci.gcp.services.cloudlogging;

import com.google.logging.type.HttpRequest;
import com.google.logging.v2.LogEntrySourceLocation;
import com.google.protobuf.Descriptors.Descriptor;
import com.google.protobuf.Descriptors.EnumDescriptor;
import com.google.protobuf.Descriptors.EnumValueDescriptor;
import com.google.protobuf.Descriptors.FieldDescriptor;
import com.google.protobuf.Duration;
import com.google.protobuf.Timestamp;
import com.ibm.icu.text.Normalizer2;
import io.floci.gcp.core.common.GcpException;
import io.floci.gcp.core.common.JacksonConfig;
import io.floci.gcp.services.cloudlogging.model.StoredLogEntry;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The subset of the Logging query language that sinks, exclusions, log-based metrics and ListLogEntries evaluate.
 * Unsupported syntax is rejected rather than ignored: it stops a sink's delivery (exclusions included) and fails
 * ListLogEntries with INVALID_ARGUMENT, so no filter silently matches more than it says.
 */
final class SinkLogEntryFilter {
    /** A trailing offset written without its colon, such as {@code -0400}. */
    private static final Pattern BASIC_OFFSET = Pattern.compile("([+-][0-9]{2})([0-9]{2})$");
    private static final Normalizer2 STRING_NORMALIZER = Normalizer2.getNFKCCasefoldInstance();
    private static final JsonMapper JSON = JacksonConfig.jsonMapperBuilder()
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();
    private static final Pattern DURATION =
            Pattern.compile("([+-]?(?:[0-9]+(?:\\.[0-9]*)?|\\.[0-9]+))(ns|us|ms|s|m|h)");
    private static final List<String> SEVERITIES = List.of(
            "DEFAULT", "DEBUG", "INFO", "NOTICE", "WARNING", "ERROR", "CRITICAL", "ALERT", "EMERGENCY");

    private final List<String> tokens;
    private int position;

    private SinkLogEntryFilter(String filter) {
        tokens = tokenize(filter);
    }

    static Predicate<StoredLogEntry> parse(String filter) {
        if (filter == null || filter.isBlank()) {
            return entry -> true;
        }
        SinkLogEntryFilter parser = new SinkLogEntryFilter(filter);
        Predicate<StoredLogEntry> result = parser.conjunction();
        if (parser.position != parser.tokens.size()) {
            throw unsupported();
        }
        return result;
    }

    // Logging gives OR higher precedence than AND, unlike SQL.
    private Predicate<StoredLogEntry> conjunction() {
        Predicate<StoredLogEntry> result = disjunction();
        while (position < tokens.size() && !peek(")")) {
            take("AND"); // Adjacent expressions are implicitly AND-combined.
            result = result.and(disjunction());
        }
        return result;
    }

    private Predicate<StoredLogEntry> disjunction() {
        Predicate<StoredLogEntry> result = expression();
        while (take("OR")) {
            result = result.or(expression());
        }
        return result;
    }

    private Predicate<StoredLogEntry> expression() {
        if (take("NOT")) {
            return expression().negate();
        }
        if (take("(")) {
            Predicate<StoredLogEntry> result = conjunction();
            if (!take(")")) {
                throw unsupported();
            }
            return result;
        }
        if (position + 1 < tokens.size() && tokens.get(position).equalsIgnoreCase("log_id")
                && tokens.get(position + 1).equals("(")) {
            return logId();
        }
        String field = next();
        String operator = next();
        if (!List.of("=", "!=", ":", ">", ">=", "<", "<=").contains(operator)) {
            throw unsupported();
        }
        String raw = next();
        if (raw.equals("NULL_VALUE") || raw.equals("null")) {
            throw unsupported();
        }
        if (!raw.startsWith("\"") && (!raw.matches("[A-Za-z0-9_./%+@*\\-]+")
                || List.of("AND", "OR", "NOT").contains(raw))) {
            throw unsupported();
        }
        String expected = decode(raw);
        Function<StoredLogEntry, Object> message = messageField(field);
        if (message != null) {
            if (!operator.equals(":") || !raw.equals("*")) {
                throw unsupported();
            }
            return entry -> message.apply(entry) != null;
        }
        Function<StoredLogEntry, Object> accessor = accessor(field);
        if (operator.equals(":") && raw.equals("*")) {
            if (field.equals("severity")) {
                throw unsupported();
            }
            Function<StoredLogEntry, Object> object = objectField(field);
            if (object != null) {
                String[] path = jsonPath(field.substring(field.indexOf('.') + 1));
                return entry -> hasPath(object.apply(entry), path, 0);
            }
            return entry -> accessor.apply(entry) != null;
        }
        if (field.equals("severity")) {
            int target;
            try {
                target = severity(expected);
            } catch (NumberFormatException invalid) {
                throw unsupported();
            }
            return entry -> {
                int actual;
                try {
                    actual = severity(entry.getSeverity());
                } catch (NumberFormatException unreadable) {
                    // A stored severity that is not a level fails the comparison, as a failed conversion does.
                    return false;
                }
                return compare(Integer.compare(actual, target), operator);
            };
        }
        if (field.equals("timestamp") || field.equals("receiveTimestamp")) {
            Instant target = instant(expected);
            if (target == null) {
                throw unsupported();
            }
            return entry -> {
                Instant actual = accessor.apply(entry) instanceof String text ? storedInstant(text) : null;
                return actual != null && compare(actual.compareTo(target), operator);
            };
        }
        if (field.startsWith("protoPayload.")) {
            Predicate<Object> typed = typed(ProtoPayloads.auditLogField(jsonPath(field.substring(13))),
                    operator, expected);
            if (typed != null) {
                return entry -> anyMatches(accessor.apply(entry), typed);
            }
        }
        Descriptor type = messageType(field);
        if (type != null) {
            FieldDescriptor declared = ProtoPayloads.field(type, jsonPath(field.substring(field.indexOf('.') + 1)));
            Predicate<Object> typed = typed(declared, operator, expected);
            Object defaulted = defaultValue(declared);
            return entry -> {
                Object actual = accessor.apply(entry);
                actual = actual == null ? defaulted : actual;
                return typed != null ? typed.test(actual) : matches(actual, operator, expected);
            };
        }
        return entry -> {
            Object actual = accessor.apply(entry);
            if (actual == null && List.of("textPayload", "trace", "spanId").contains(field)) {
                actual = "";
            }
            return matches(actual, operator, expected);
        };
    }

    /**
     * {@code log_id("cloudaudit.googleapis.com/activity")}: the entries whose log ID, URL-decoded, is the argument.
     * "Don't URL-encode the argument of the log_id function", so an encoded argument matches nothing
     * (https://cloud.google.com/logging/docs/view/logging-query-language). A log ID that does not decode, such as one
     * ending in an incomplete escape, matches nothing either.
     */
    private Predicate<StoredLogEntry> logId() {
        position += 2;
        String raw = next();
        if (!raw.startsWith("\"") || !take(")")) {
            throw unsupported();
        }
        String expected = decode(raw);
        return entry -> expected.equals(decodedLogId(entry.getLogName()));
    }

    /**
     * The log ID of a log name, URL-decoded, or null when it has none or does not decode. "[LOG_ID] must be
     * URL-encoded within logName" (https://cloud.google.com/logging/docs/reference/v2/rest/v2/LogEntry), and URL
     * encoding keeps a literal plus sign, which {@link URLDecoder} would read as a space.
     */
    private static String decodedLogId(String name) {
        int marker = name == null ? -1 : name.indexOf("/logs/");
        if (marker < 0) {
            return null;
        }
        try {
            return URLDecoder.decode(name.substring(marker + 6).replace("+", "%2B"), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException malformed) {
            return null;
        }
    }

    static Function<StoredLogEntry, Object> accessor(String field) {
        return switch (field) {
            case "logName" -> StoredLogEntry::getLogName;
            case "severity" -> StoredLogEntry::getSeverity;
            case "textPayload" -> StoredLogEntry::getTextPayload;
            case "timestamp" -> StoredLogEntry::getTimestamp;
            case "receiveTimestamp" -> StoredLogEntry::getReceiveTimestamp;
            case "insertId" -> StoredLogEntry::getInsertId;
            case "trace" -> StoredLogEntry::getTrace;
            case "spanId" -> StoredLogEntry::getSpanId;
            case "resource.type" -> StoredLogEntry::getResourceType;
            default -> {
                if (field.startsWith("labels.")) {
                    String key = mapKey(field.substring(7));
                    yield entry -> entry.getLabels() == null ? null : entry.getLabels().get(key);
                }
                if (field.startsWith("resource.labels.")) {
                    String key = mapKey(field.substring(16));
                    yield entry -> entry.getResourceLabels() == null ? null : entry.getResourceLabels().get(key);
                }
                Function<StoredLogEntry, Object> object = objectField(field);
                if (object != null) {
                    String[] path = jsonPath(field.substring(field.indexOf('.') + 1));
                    Descriptor type = messageType(field);
                    if (type != null && (path.length != 1 || ProtoPayloads.field(type, path) == null)) {
                        throw unsupported();
                    }
                    yield entry -> lookup(object.apply(entry), path, 0);
                }
                throw unsupported();
            }
        };
    }

    /** The JSON-object LogEntry field a path such as {@code protoPayload.methodName} reads, or null. */
    private static Function<StoredLogEntry, Object> objectField(String field) {
        if (field.startsWith("jsonPayload.")) {
            return StoredLogEntry::getJsonPayload;
        }
        if (field.startsWith("protoPayload.")) {
            return StoredLogEntry::getProtoPayload;
        }
        if (field.startsWith("operation.")) {
            return StoredLogEntry::getOperation;
        }
        if (field.startsWith("httpRequest.") || field.startsWith("sourceLocation.")) {
            return messageField(field.substring(0, field.indexOf('.')));
        }
        return null;
    }

    /** The LogEntry message field a bare {@code httpRequest} or {@code sourceLocation} names, or null. */
    private static Function<StoredLogEntry, Object> messageField(String field) {
        return switch (field) {
            case "httpRequest" -> StoredLogEntry::getHttpRequest;
            case "sourceLocation" -> StoredLogEntry::getSourceLocation;
            default -> null;
        };
    }

    /**
     * The message type of a path's LogEntry field when it is {@code httpRequest} or {@code sourceLocation}, whose
     * "next identifier must be a field in the HttpRequest type" (or LogEntrySourceLocation), or null.
     */
    private static Descriptor messageType(String field) {
        if (field.startsWith("httpRequest.")) {
            return HttpRequest.getDescriptor();
        }
        if (field.startsWith("sourceLocation.")) {
            return LogEntrySourceLocation.getDescriptor();
        }
        return null;
    }

    /**
     * The value a LogEntry field the entry leaves unset compares as: such a field "is defaulted. Comparisons are
     * performed as if the field were present and had its default value", "httpRequest.remoteIp" among the examples
     * (https://cloud.google.com/logging/docs/view/logging-query-language). In the stored proto3 JSON form.
     */
    private static Object defaultValue(FieldDescriptor field) {
        return switch (field.getJavaType()) {
            case INT, LONG -> 0;
            case BOOLEAN -> false;
            case MESSAGE -> "0s";
            default -> "";
        };
    }

    private static String mapKey(String key) {
        if (!key.startsWith("\"") && !key.matches("[A-Za-z_][A-Za-z0-9_-]*")) {
            throw unsupported();
        }
        return decode(key);
    }

    private static String[] jsonPath(String field) {
        List<String> path = new ArrayList<>();
        int start = 0;
        boolean quoted = false;
        for (int index = 0; index <= field.length(); index++) {
            if (index < field.length() && field.charAt(index) == '\\' && quoted) {
                index++;
                continue;
            }
            if (index < field.length() && field.charAt(index) == '"') {
                quoted = !quoted;
            }
            if (index == field.length() || (!quoted && field.charAt(index) == '.')) {
                String part = field.substring(start, index);
                if (!part.startsWith("\"") && !part.matches("[A-Za-z_][A-Za-z0-9_]*")) {
                    throw unsupported();
                }
                path.add(decode(part));
                start = index + 1;
            }
        }
        return path.toArray(String[]::new);
    }

    private static boolean hasPath(Object value, String[] path, int index) {
        if (index == path.length) {
            return true;
        }
        if (value instanceof Map<?, ?> map) {
            return map.containsKey(path[index]) && hasPath(map.get(path[index]), path, index + 1);
        }
        if (value instanceof List<?> list) {
            return list.stream().anyMatch(item -> hasPath(item, path, index));
        }
        return false;
    }

    private static Object lookup(Object value, String[] path, int index) {
        if (index == path.length) {
            return value;
        }
        if (value instanceof Map<?, ?> map) {
            return lookup(map.get(path[index]), path, index + 1);
        }
        if (value instanceof List<?> list) {
            return list.stream().map(item -> lookup(item, path, index)).toList();
        }
        return null;
    }

    private static boolean matches(Object value, String operator, String expected) {
        if (value instanceof List<?> list) {
            return list.stream().anyMatch(item -> matches(item, operator, expected));
        }
        if (value == null || value instanceof Map<?, ?>
                || (operator.equals(":") && !(value instanceof String))) {
            return false;
        }
        if (value instanceof Boolean actual) {
            if (!expected.equalsIgnoreCase("true") && !expected.equalsIgnoreCase("false")) {
                return false;
            }
            return compare(Boolean.compare(actual, Boolean.parseBoolean(expected)), operator);
        }
        if (value instanceof Number number) {
            try {
                return compare(new BigDecimal(number.toString()).compareTo(new BigDecimal(expected)), operator);
            } catch (NumberFormatException expectedFailure) {
                // Logging treats failed scalar conversions as nonmatching comparisons.
                return false;
            }
        }
        String actual = STRING_NORMALIZER.normalize(value.toString());
        String target = STRING_NORMALIZER.normalize(expected);
        return operator.equals(":") ? actual.contains(target) : compare(actual.compareTo(target), operator);
    }

    /**
     * The comparison of one stored proto3 JSON value against a protoPayload field whose JSON form does not carry its
     * type: 64-bit integers are strings, enums are names and Timestamps are RFC 3339 strings. Null for the other
     * fields, which compare as JSON values do. As the query language says, the value is "converted to the field's
     * type prior to the comparison" and "If an attempted conversion fails, then the comparison fails"; enums order
     * by "the underlying numeric values", and the substring operator applies only to strings and bytes
     * (https://cloud.google.com/logging/docs/view/logging-query-language).
     */
    private static Predicate<Object> typed(FieldDescriptor field, String operator, String expected) {
        if (field == null) {
            return null;
        }
        if (operator.equals(":") && isTyped(field)) {
            return value -> false;
        }
        switch (field.getJavaType()) {
            case INT, LONG -> {
                BigInteger target = integer(expected, field);
                return value -> {
                    BigInteger actual = value instanceof Number || value instanceof String
                            ? integer(value.toString(), field) : null;
                    return target != null && actual != null && compare(actual.compareTo(target), operator);
                };
            }
            case ENUM -> {
                EnumDescriptor type = field.getEnumType();
                EnumValueDescriptor target = type.getValues().stream()
                        .filter(candidate -> candidate.getName().equalsIgnoreCase(expected)).findFirst().orElse(null);
                return value -> {
                    EnumValueDescriptor actual = switch (value) {
                        case String name -> type.findValueByName(name);
                        case Number number -> type.findValueByNumber(number.intValue());
                        case null, default -> null;
                    };
                    return target != null && actual != null
                            && compare(Integer.compare(actual.getNumber(), target.getNumber()), operator);
                };
            }
            case MESSAGE -> {
                if (!isTyped(field)) {
                    return null;
                }
                if (isDuration(field)) {
                    BigDecimal target = duration(expected);
                    return value -> {
                        BigDecimal actual = value instanceof String text ? duration(text) : null;
                        return target != null && actual != null && compare(actual.compareTo(target), operator);
                    };
                }
                Instant target = instant(expected);
                return value -> {
                    Instant actual = value instanceof String text ? instant(text) : null;
                    return target != null && actual != null && compare(actual.compareTo(target), operator);
                };
            }
            default -> {
                return null;
            }
        }
    }

    private static boolean isTyped(FieldDescriptor field) {
        return switch (field.getJavaType()) {
            case INT, LONG, ENUM -> true;
            case MESSAGE -> isDuration(field)
                    || field.getMessageType().getFullName().equals(Timestamp.getDescriptor().getFullName());
            default -> false;
        };
    }

    private static boolean isDuration(FieldDescriptor field) {
        return field.getJavaType() == FieldDescriptor.JavaType.MESSAGE
                && field.getMessageType().getFullName().equals(Duration.getDescriptor().getFullName());
    }

    /**
     * A Duration operand in seconds: "A string containing a signed decimal number followed by one of the units
     * "ns", "us", "ms", "s", "m", or "h"", compared by "the length of the duration"
     * (https://cloud.google.com/logging/docs/view/logging-query-language). The stored proto3 JSON form, such as
     * {@code 1.500s}, is one of them. Null when the value is not a duration, which fails the comparison.
     */
    private static BigDecimal duration(String value) {
        Matcher matcher = DURATION.matcher(value.trim());
        if (!matcher.matches()) {
            return null;
        }
        BigDecimal seconds = switch (matcher.group(2)) {
            case "ns" -> BigDecimal.ONE.movePointLeft(9);
            case "us" -> BigDecimal.ONE.movePointLeft(6);
            case "ms" -> BigDecimal.ONE.movePointLeft(3);
            case "s" -> BigDecimal.ONE;
            case "m" -> BigDecimal.valueOf(60);
            default -> BigDecimal.valueOf(3600);
        };
        return new BigDecimal(matcher.group(1)).multiply(seconds);
    }

    private static boolean anyMatches(Object value, Predicate<Object> comparison) {
        if (value instanceof List<?> list) {
            return list.stream().anyMatch(item -> anyMatches(item, comparison));
        }
        return comparison.test(value);
    }

    /** The value as the field's integer type, or null when it is not a whole number that fits the field. */
    private static BigInteger integer(String value, FieldDescriptor field) {
        BigInteger number;
        try {
            number = new BigInteger(value);
        } catch (NumberFormatException expectedFailure) {
            return null;
        }
        boolean unsigned = switch (field.getType()) {
            case UINT32, FIXED32, UINT64, FIXED64 -> true;
            default -> false;
        };
        int bits = field.getJavaType() == FieldDescriptor.JavaType.INT ? 32 : 64;
        BigInteger min = unsigned ? BigInteger.ZERO : BigInteger.ONE.shiftLeft(bits - 1).negate();
        BigInteger max = unsigned ? BigInteger.ONE.shiftLeft(bits).subtract(BigInteger.ONE)
                : BigInteger.ONE.shiftLeft(bits - 1).subtract(BigInteger.ONE);
        return number.compareTo(min) < 0 || number.compareTo(max) > 0 ? null : number;
    }

    private static Instant instant(String value) {
        try {
            return timestamp(value);
        } catch (DateTimeException expectedFailure) {
            return null;
        }
    }

    /** A stored RFC 3339 timestamp, or null when it is not one, which fails the comparison. */
    private static Instant storedInstant(String value) {
        try {
            return Instant.parse(value);
        } catch (DateTimeException unreadable) {
            return null;
        }
    }

    /**
     * A filter's timestamp operand: a date, read as UTC midnight, or an RFC 3339 timestamp. The offset may also be
     * written without its colon ({@code +0000}), which is what the Python client sends by default.
     */
    private static Instant timestamp(String value) {
        if (value.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}")) {
            return LocalDate.parse(value).atStartOfDay(ZoneOffset.UTC).toInstant();
        }
        try {
            return Instant.parse(value);
        } catch (DateTimeException notExtended) {
            Matcher offset = BASIC_OFFSET.matcher(value);
            if (!offset.find()) {
                throw notExtended;
            }
            return Instant.parse(value.substring(0, offset.start()) + offset.group(1) + ":" + offset.group(2));
        }
    }

    private static int severity(String value) {
        if (value == null) {
            return 0;
        }
        int rank = SEVERITIES.indexOf(value.toUpperCase(Locale.ROOT));
        return rank >= 0 ? rank * 100 : Integer.parseInt(value);
    }

    private static boolean compare(int comparison, String operator) {
        return switch (operator) {
            case "=" -> comparison == 0;
            case "!=" -> comparison != 0;
            case ">" -> comparison > 0;
            case ">=" -> comparison >= 0;
            case "<" -> comparison < 0;
            case "<=" -> comparison <= 0;
            default -> throw unsupported();
        };
    }

    private boolean peek(String token) {
        return position < tokens.size() && tokens.get(position).equals(token);
    }

    private boolean take(String token) {
        if (!peek(token)) {
            return false;
        }
        position++;
        return true;
    }

    private String next() {
        if (position == tokens.size()) {
            throw unsupported();
        }
        return tokens.get(position++);
    }

    private static String decode(String value) {
        if (!value.startsWith("\"")) {
            return value;
        }
        try {
            return JSON.readValue(value, String.class);
        } catch (JacksonException exception) {
            throw unsupported();
        }
    }

    private static List<String> tokenize(String filter) {
        List<String> result = new ArrayList<>();
        int index = 0;
        while (index < filter.length()) {
            char first = filter.charAt(index);
            if (Character.isWhitespace(first)) {
                index++;
                continue;
            }
            int start = index;
            if ("():=<>!".indexOf(first) >= 0) {
                index++;
                if (index < filter.length() && (filter.charAt(index) == '=' || filter.charAt(index) == '~')) {
                    index++;
                }
            } else {
                boolean quoted = false;
                while (index < filter.length()) {
                    char character = filter.charAt(index);
                    if (character == '\\' && quoted) {
                        index += 2;
                        continue;
                    }
                    if (character == '"') {
                        quoted = !quoted;
                    }
                    if (!quoted && (Character.isWhitespace(character) || "():=<>!".indexOf(character) >= 0)) {
                        break;
                    }
                    index++;
                }
                if (quoted || index > filter.length()) {
                    throw unsupported();
                }
            }
            result.add(filter.substring(start, index));
        }
        return result;
    }

    private static GcpException unsupported() {
        return GcpException.invalidArgument("Unsupported Cloud Logging filter expression");
    }
}
