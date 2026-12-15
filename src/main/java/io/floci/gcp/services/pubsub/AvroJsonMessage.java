package io.floci.gcp.services.pubsub;

import io.floci.gcp.core.common.JacksonConfig;
import org.apache.avro.Schema;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.math.BigInteger;
import java.util.List;

/**
 * Checks a JSON message against an Avro schema the way Pub/Sub does. Every field of a record must be present,
 * defaults are not applied, and keys the schema does not name are ignored.
 */
final class AvroJsonMessage {

    private static final ObjectMapper STRICT_JSON = JacksonConfig.jsonMapperBuilder()
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();
    private static final BigInteger LARGEST_UNSIGNED = BigInteger.ONE.shiftLeft(64).subtract(BigInteger.ONE);
    private static final BigInteger SMALLEST_SIGNED = BigInteger.valueOf(Long.MIN_VALUE);
    private static final int LARGEST_BYTE = 255;
    private static final String NULL_KIND = "null";

    private AvroJsonMessage() {}

    static void validate(Schema schema, byte[] data) {
        JsonNode message;
        try {
            message = STRICT_JSON.readTree(data);
        } catch (JacksonException e) {
            throw AvroMessages.refused(AvroDefinition.INVALID_JSON);
        }
        if (message == null || message.isMissingNode() || hasNumberOutOfRange(message)) {
            throw AvroMessages.refused(AvroDefinition.INVALID_JSON);
        }
        check(schema, message);
    }

    private static void check(Schema schema, JsonNode node) {
        switch (schema.getType()) {
            case NULL -> require(node.isNull(), node, "null");
            case BOOLEAN -> require(node.isBoolean(), node, "boolean");
            case INT -> integer(node, Integer.MIN_VALUE, Integer.MAX_VALUE);
            case LONG -> integer(node, Long.MIN_VALUE, Long.MAX_VALUE);
            case FLOAT, DOUBLE -> require(node.isNumber(), node, "number_float");
            case STRING -> require(node.isString(), node, "string");
            case BYTES -> bytes(node);
            case FIXED -> {
                if (bytes(node) != schema.getFixedSize()) {
                    throw AvroMessages.refused("Fixed bytes were not of the correct size.");
                }
            }
            case ENUM -> {
                require(node.isString(), node, "string");
                if (!schema.hasEnumSymbol(node.asString()) && schema.getEnumDefault() == null) {
                    throw AvroMessages.refused("Invalid enum index without default value: " + schema.getName());
                }
            }
            case ARRAY -> {
                require(node.isArray(), node, "array");
                for (JsonNode item : node) {
                    check(schema.getElementType(), item);
                }
            }
            case MAP -> {
                require(node.isObject(), node, "object");
                for (JsonNode value : node) {
                    check(schema.getValueType(), value);
                }
            }
            case RECORD -> {
                require(node.isObject(), node, "object");
                for (Schema.Field field : schema.getFields()) {
                    JsonNode value = node.get(field.name());
                    if (value == null) {
                        throw AvroMessages.refused("Field was not found in JSON object: " + field.name());
                    }
                    check(field.schema(), value);
                }
            }
            case UNION -> union(schema.getTypes(), node);
        }
    }

    private static void union(List<Schema> branches, JsonNode node) {
        // A bare null stands for the null branch.
        String kind = NULL_KIND;
        JsonNode value = node;
        if (!node.isNull()) {
            require(node.isObject(), node, "object");
            if (node.size() != 1) {
                throw AvroMessages.refused("More than one key in object for union.");
            }
            kind = node.propertyNames().iterator().next();
            value = node.get(kind);
        }
        for (Schema branch : branches) {
            if (kind.equals(branch.getFullName()) || kind.equals(branch.getName())) {
                check(branch, value);
                return;
            }
        }
        throw AvroMessages.refused("Invalid union kind: " + kind);
    }

    private static void integer(JsonNode node, long smallest, long largest) {
        require(node.isIntegralNumber() && !"number_float".equals(kind(node)), node, "number_integer");
        BigInteger value = node.bigIntegerValue();
        if (value.compareTo(BigInteger.valueOf(smallest)) < 0 || value.compareTo(BigInteger.valueOf(largest)) > 0) {
            throw AvroMessages.refused("JSON number would go outside of valid range for schema.");
        }
    }

    /** Returns how many bytes the string stands for, one per code point. */
    private static int bytes(JsonNode node) {
        require(node.isString(), node, "string");
        String text = node.asString();
        if (text.codePoints().anyMatch(point -> point > LARGEST_BYTE)) {
            throw AvroMessages.refused("Bytes field contained a utf-8 codepoint above 255.");
        }
        return text.codePointCount(0, text.length());
    }

    private static void require(boolean matches, JsonNode node, String expected) {
        if (!matches) {
            throw AvroMessages.refused("JSON object with type " + kind(node)
                    + " does not match schema which expected " + expected);
        }
    }

    private static String kind(JsonNode node) {
        if (node.isNull()) {
            return "null";
        }
        if (node.isBoolean()) {
            return "boolean";
        }
        if (node.isString()) {
            return "string";
        }
        if (node.isArray()) {
            return "array";
        }
        if (node.isObject()) {
            return "object";
        }
        if (!node.isIntegralNumber()) {
            return "number_float";
        }
        BigInteger value = node.bigIntegerValue();
        if (value.compareTo(LARGEST_UNSIGNED) > 0 || value.compareTo(SMALLEST_SIGNED) < 0) {
            return "number_float";
        }
        return value.signum() < 0 ? "number_integer" : "number_unsigned";
    }

    /** Pub/Sub refuses the whole message as invalid JSON when a number does not fit a double. */
    private static boolean hasNumberOutOfRange(JsonNode node) {
        if (node.isFloatingPointNumber()) {
            return Double.isInfinite(node.doubleValue());
        }
        for (JsonNode child : node) {
            if (hasNumberOutOfRange(child)) {
                return true;
            }
        }
        return false;
    }
}
