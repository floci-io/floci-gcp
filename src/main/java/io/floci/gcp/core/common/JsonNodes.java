package io.floci.gcp.core.common;

import tools.jackson.databind.JsonNode;

import java.math.BigDecimal;
import java.math.BigInteger;

/**
 * {@link JsonNode} accessors with the Jackson 2 behaviour floci-gcp's request handling was written against.
 *
 * <p>Jackson 3 made the coercing accessors strict: {@code asString()} throws on an object or array and returns
 * {@code ""} for a JSON {@code null}, {@code asInt()} and its siblings throw on text that is not a number, on
 * booleans and on containers, {@code intValue()} and its siblings throw on anything that is not a number, and
 * {@code canConvertToLong()} is false for a fractional number. Jackson 2 coerced all of these, so a request with
 * an unexpected value type got the same response it always got instead of a server error. These methods keep that.
 */
public final class JsonNodes {

    private JsonNodes() {
    }

    /** Jackson 2's {@code asText()}: {@code "null"} for a JSON null, {@code ""} for an object, array or missing node. */
    public static String text(JsonNode node) {
        if (node.isNull()) {
            return "null";
        }
        if (node.isContainer() || node.isMissingNode()) {
            return "";
        }
        return node.asString();
    }

    /** Jackson 2's {@code asText(defaultValue)}: the default for a JSON null or missing node, {@code ""} for a container. */
    public static String text(JsonNode node, String defaultValue) {
        if (node.isNull() || node.isMissingNode()) {
            return defaultValue;
        }
        if (node.isContainer()) {
            return "";
        }
        return node.asString();
    }

    /** Jackson 2's {@code asInt()}. */
    public static int asInt(JsonNode node) {
        return asInt(node, 0);
    }

    /** Jackson 2's {@code asInt(defaultValue)}: numbers truncate, numeric text parses, booleans are 1 or 0. */
    public static int asInt(JsonNode node, int defaultValue) {
        if (node.isNumber()) {
            return node.numberValue().intValue();
        }
        if (node.isString()) {
            return parseAsInt(node.asString(), defaultValue);
        }
        if (node.isBoolean()) {
            return node.booleanValue() ? 1 : 0;
        }
        return defaultValue;
    }

    /** Jackson 2's {@code asLong()}. */
    public static long asLong(JsonNode node) {
        return asLong(node, 0L);
    }

    /** Jackson 2's {@code asLong(defaultValue)}: numbers truncate, numeric text parses, booleans are 1 or 0. */
    public static long asLong(JsonNode node, long defaultValue) {
        if (node.isNumber()) {
            return node.numberValue().longValue();
        }
        if (node.isString()) {
            return parseAsLong(node.asString(), defaultValue);
        }
        if (node.isBoolean()) {
            return node.booleanValue() ? 1L : 0L;
        }
        return defaultValue;
    }

    /** Jackson 2's {@code asDouble()}. */
    public static double asDouble(JsonNode node) {
        return asDouble(node, 0.0);
    }

    /** Jackson 2's {@code asDouble(defaultValue)}: numeric text parses, booleans are 1.0 or 0.0. */
    public static double asDouble(JsonNode node, double defaultValue) {
        if (node.isNumber()) {
            return node.numberValue().doubleValue();
        }
        if (node.isString()) {
            return parseAsDouble(node.asString(), defaultValue);
        }
        if (node.isBoolean()) {
            return node.booleanValue() ? 1.0 : 0.0;
        }
        return defaultValue;
    }

    /** Jackson 2's {@code asBoolean()}. */
    public static boolean asBoolean(JsonNode node) {
        return asBoolean(node, false);
    }

    /**
     * Jackson 2's {@code asBoolean(defaultValue)}: the text {@code "true"} or {@code "false"}, and a non-zero
     * integer; anything else, fractional numbers included, is the default.
     */
    public static boolean asBoolean(JsonNode node, boolean defaultValue) {
        if (node.isBoolean()) {
            return node.booleanValue();
        }
        if (node.isString()) {
            String text = node.asString().trim();
            if ("true".equals(text)) {
                return true;
            }
            if ("false".equals(text)) {
                return false;
            }
            return defaultValue;
        }
        if (node.isInt() || node.isLong()) {
            return node.longValue() != 0L;
        }
        if (node.isBigInteger()) {
            return ((BigInteger) node.numberValue()).signum() != 0;
        }
        return defaultValue;
    }

    /** Jackson 2's {@code intValue()}: the number truncated, or 0 for anything that is not a number. */
    public static int intValue(JsonNode node) {
        return node.isNumber() ? node.numberValue().intValue() : 0;
    }

    /** Jackson 2's {@code longValue()}: the number truncated, or 0 for anything that is not a number. */
    public static long longValue(JsonNode node) {
        return node.isNumber() ? node.numberValue().longValue() : 0L;
    }

    /** Jackson 2's {@code doubleValue()}: the number, or 0.0 for anything that is not a number. */
    public static double doubleValue(JsonNode node) {
        return node.isNumber() ? node.numberValue().doubleValue() : 0.0;
    }

    /** Jackson 2's {@code canConvertToLong()}: any number within the {@code long} range, fractional or not. */
    public static boolean canConvertToLong(JsonNode node) {
        if (!node.isNumber()) {
            return false;
        }
        Number number = node.numberValue();
        if (number instanceof BigInteger big) {
            return big.bitLength() <= 63;
        }
        if (number instanceof BigDecimal decimal) {
            return decimal.compareTo(BigDecimal.valueOf(Long.MIN_VALUE)) >= 0
                    && decimal.compareTo(BigDecimal.valueOf(Long.MAX_VALUE)) <= 0;
        }
        if (number instanceof Double || number instanceof Float) {
            double value = number.doubleValue();
            return value >= Long.MIN_VALUE && value <= Long.MAX_VALUE;
        }
        return true;
    }

    // Jackson 2's NumberInput.parseAsInt / parseAsLong / parseAsDouble.

    static int parseAsInt(String text, int defaultValue) {
        String s = text.trim();
        if (s.isEmpty()) {
            return defaultValue;
        }
        int i = 0;
        char sign = s.charAt(0);
        if (sign == '+') {
            s = s.substring(1);
        } else if (sign == '-') {
            i = 1;
        }
        for (; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c > '9' || c < '0') {
                try {
                    return (int) Double.parseDouble(s);
                } catch (NumberFormatException e) {
                    return defaultValue;
                }
            }
        }
        try {
            return Integer.parseInt(s);
        } catch (NumberFormatException e) {
            return defaultValue;
        }
    }

    static long parseAsLong(String text, long defaultValue) {
        String s = text.trim();
        if (s.isEmpty()) {
            return defaultValue;
        }
        int i = 0;
        char sign = s.charAt(0);
        if (sign == '+') {
            s = s.substring(1);
        } else if (sign == '-') {
            i = 1;
        }
        for (; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c > '9' || c < '0') {
                try {
                    return (long) Double.parseDouble(s);
                } catch (NumberFormatException e) {
                    return defaultValue;
                }
            }
        }
        try {
            return Long.parseLong(s);
        } catch (NumberFormatException e) {
            return defaultValue;
        }
    }

    static double parseAsDouble(String text, double defaultValue) {
        String s = text.trim();
        if (s.isEmpty()) {
            return defaultValue;
        }
        try {
            return Double.parseDouble(s);
        } catch (NumberFormatException e) {
            return defaultValue;
        }
    }
}
