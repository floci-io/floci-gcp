package io.floci.gcp.core.common;

import io.floci.core.json.CoreJackson;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Every accessor against every kind of node, with the results Jackson 2.21's own {@code JsonNode} accessors
 * returned for the same document.
 */
class JsonNodesTest {

    private static final String DOCUMENT = "{\"text\":\"abc\",\"numText\":\"12\",\"boolText\":\"true\",\"int\":7,"
            + "\"long\":12345678901,\"double\":1.5,\"bigint\":123456789012345678901234567890,\"decimalWhole\":3.0,"
            + "\"bool\":true,\"null\":null,\"object\":{\"a\":1},\"array\":[1,2],\"empty\":\"\"}";

    @Test
    void matchesJackson2() {
        JsonNode root = CoreJackson.jsonMapper().readTree(DOCUMENT);
        List<String> mismatches = new ArrayList<>();
        check(mismatches, root, "text", "text", "abc");
        check(mismatches, root, "text", "textDefault", "abc");
        check(mismatches, root, "text", "asInt", "0");
        check(mismatches, root, "text", "asIntDefault", "-1");
        check(mismatches, root, "text", "asLong", "0");
        check(mismatches, root, "text", "asLongDefault", "-1");
        check(mismatches, root, "text", "asDouble", "0.0");
        check(mismatches, root, "text", "asBoolean", "false");
        check(mismatches, root, "text", "asBooleanDefault", "true");
        check(mismatches, root, "text", "intValue", "0");
        check(mismatches, root, "text", "longValue", "0");
        check(mismatches, root, "text", "doubleValue", "0.0");
        check(mismatches, root, "text", "canConvertToLong", "false");
        check(mismatches, root, "numText", "text", "12");
        check(mismatches, root, "numText", "textDefault", "12");
        check(mismatches, root, "numText", "asInt", "12");
        check(mismatches, root, "numText", "asIntDefault", "12");
        check(mismatches, root, "numText", "asLong", "12");
        check(mismatches, root, "numText", "asLongDefault", "12");
        check(mismatches, root, "numText", "asDouble", "12.0");
        check(mismatches, root, "numText", "asBoolean", "false");
        check(mismatches, root, "numText", "asBooleanDefault", "true");
        check(mismatches, root, "numText", "intValue", "0");
        check(mismatches, root, "numText", "longValue", "0");
        check(mismatches, root, "numText", "doubleValue", "0.0");
        check(mismatches, root, "numText", "canConvertToLong", "false");
        check(mismatches, root, "boolText", "text", "true");
        check(mismatches, root, "boolText", "textDefault", "true");
        check(mismatches, root, "boolText", "asInt", "0");
        check(mismatches, root, "boolText", "asIntDefault", "-1");
        check(mismatches, root, "boolText", "asLong", "0");
        check(mismatches, root, "boolText", "asLongDefault", "-1");
        check(mismatches, root, "boolText", "asDouble", "0.0");
        check(mismatches, root, "boolText", "asBoolean", "true");
        check(mismatches, root, "boolText", "asBooleanDefault", "true");
        check(mismatches, root, "boolText", "intValue", "0");
        check(mismatches, root, "boolText", "longValue", "0");
        check(mismatches, root, "boolText", "doubleValue", "0.0");
        check(mismatches, root, "boolText", "canConvertToLong", "false");
        check(mismatches, root, "int", "text", "7");
        check(mismatches, root, "int", "textDefault", "7");
        check(mismatches, root, "int", "asInt", "7");
        check(mismatches, root, "int", "asIntDefault", "7");
        check(mismatches, root, "int", "asLong", "7");
        check(mismatches, root, "int", "asLongDefault", "7");
        check(mismatches, root, "int", "asDouble", "7.0");
        check(mismatches, root, "int", "asBoolean", "true");
        check(mismatches, root, "int", "asBooleanDefault", "true");
        check(mismatches, root, "int", "intValue", "7");
        check(mismatches, root, "int", "longValue", "7");
        check(mismatches, root, "int", "doubleValue", "7.0");
        check(mismatches, root, "int", "canConvertToLong", "true");
        check(mismatches, root, "long", "text", "12345678901");
        check(mismatches, root, "long", "textDefault", "12345678901");
        check(mismatches, root, "long", "asInt", "-539222987");
        check(mismatches, root, "long", "asIntDefault", "-539222987");
        check(mismatches, root, "long", "asLong", "12345678901");
        check(mismatches, root, "long", "asLongDefault", "12345678901");
        check(mismatches, root, "long", "asDouble", "1.2345678901E10");
        check(mismatches, root, "long", "asBoolean", "true");
        check(mismatches, root, "long", "asBooleanDefault", "true");
        check(mismatches, root, "long", "intValue", "-539222987");
        check(mismatches, root, "long", "longValue", "12345678901");
        check(mismatches, root, "long", "doubleValue", "1.2345678901E10");
        check(mismatches, root, "long", "canConvertToLong", "true");
        check(mismatches, root, "double", "text", "1.5");
        check(mismatches, root, "double", "textDefault", "1.5");
        check(mismatches, root, "double", "asInt", "1");
        check(mismatches, root, "double", "asIntDefault", "1");
        check(mismatches, root, "double", "asLong", "1");
        check(mismatches, root, "double", "asLongDefault", "1");
        check(mismatches, root, "double", "asDouble", "1.5");
        check(mismatches, root, "double", "asBoolean", "false");
        check(mismatches, root, "double", "asBooleanDefault", "true");
        check(mismatches, root, "double", "intValue", "1");
        check(mismatches, root, "double", "longValue", "1");
        check(mismatches, root, "double", "doubleValue", "1.5");
        check(mismatches, root, "double", "canConvertToLong", "true");
        check(mismatches, root, "bigint", "text", "123456789012345678901234567890");
        check(mismatches, root, "bigint", "textDefault", "123456789012345678901234567890");
        check(mismatches, root, "bigint", "asInt", "1312754386");
        check(mismatches, root, "bigint", "asIntDefault", "1312754386");
        check(mismatches, root, "bigint", "asLong", "-4362896299872285998");
        check(mismatches, root, "bigint", "asLongDefault", "-4362896299872285998");
        check(mismatches, root, "bigint", "asDouble", "1.2345678901234568E29");
        check(mismatches, root, "bigint", "asBoolean", "true");
        check(mismatches, root, "bigint", "asBooleanDefault", "true");
        check(mismatches, root, "bigint", "intValue", "1312754386");
        check(mismatches, root, "bigint", "longValue", "-4362896299872285998");
        check(mismatches, root, "bigint", "doubleValue", "1.2345678901234568E29");
        check(mismatches, root, "bigint", "canConvertToLong", "false");
        check(mismatches, root, "decimalWhole", "text", "3.0");
        check(mismatches, root, "decimalWhole", "textDefault", "3.0");
        check(mismatches, root, "decimalWhole", "asInt", "3");
        check(mismatches, root, "decimalWhole", "asIntDefault", "3");
        check(mismatches, root, "decimalWhole", "asLong", "3");
        check(mismatches, root, "decimalWhole", "asLongDefault", "3");
        check(mismatches, root, "decimalWhole", "asDouble", "3.0");
        check(mismatches, root, "decimalWhole", "asBoolean", "false");
        check(mismatches, root, "decimalWhole", "asBooleanDefault", "true");
        check(mismatches, root, "decimalWhole", "intValue", "3");
        check(mismatches, root, "decimalWhole", "longValue", "3");
        check(mismatches, root, "decimalWhole", "doubleValue", "3.0");
        check(mismatches, root, "decimalWhole", "canConvertToLong", "true");
        check(mismatches, root, "bool", "text", "true");
        check(mismatches, root, "bool", "textDefault", "true");
        check(mismatches, root, "bool", "asInt", "1");
        check(mismatches, root, "bool", "asIntDefault", "1");
        check(mismatches, root, "bool", "asLong", "1");
        check(mismatches, root, "bool", "asLongDefault", "1");
        check(mismatches, root, "bool", "asDouble", "1.0");
        check(mismatches, root, "bool", "asBoolean", "true");
        check(mismatches, root, "bool", "asBooleanDefault", "true");
        check(mismatches, root, "bool", "intValue", "0");
        check(mismatches, root, "bool", "longValue", "0");
        check(mismatches, root, "bool", "doubleValue", "0.0");
        check(mismatches, root, "bool", "canConvertToLong", "false");
        check(mismatches, root, "null", "text", "null");
        check(mismatches, root, "null", "textDefault", "dflt");
        check(mismatches, root, "null", "asInt", "0");
        check(mismatches, root, "null", "asIntDefault", "-1");
        check(mismatches, root, "null", "asLong", "0");
        check(mismatches, root, "null", "asLongDefault", "-1");
        check(mismatches, root, "null", "asDouble", "0.0");
        check(mismatches, root, "null", "asBoolean", "false");
        check(mismatches, root, "null", "asBooleanDefault", "true");
        check(mismatches, root, "null", "intValue", "0");
        check(mismatches, root, "null", "longValue", "0");
        check(mismatches, root, "null", "doubleValue", "0.0");
        check(mismatches, root, "null", "canConvertToLong", "false");
        check(mismatches, root, "object", "text", "");
        check(mismatches, root, "object", "textDefault", "");
        check(mismatches, root, "object", "asInt", "0");
        check(mismatches, root, "object", "asIntDefault", "-1");
        check(mismatches, root, "object", "asLong", "0");
        check(mismatches, root, "object", "asLongDefault", "-1");
        check(mismatches, root, "object", "asDouble", "0.0");
        check(mismatches, root, "object", "asBoolean", "false");
        check(mismatches, root, "object", "asBooleanDefault", "true");
        check(mismatches, root, "object", "intValue", "0");
        check(mismatches, root, "object", "longValue", "0");
        check(mismatches, root, "object", "doubleValue", "0.0");
        check(mismatches, root, "object", "canConvertToLong", "false");
        check(mismatches, root, "array", "text", "");
        check(mismatches, root, "array", "textDefault", "");
        check(mismatches, root, "array", "asInt", "0");
        check(mismatches, root, "array", "asIntDefault", "-1");
        check(mismatches, root, "array", "asLong", "0");
        check(mismatches, root, "array", "asLongDefault", "-1");
        check(mismatches, root, "array", "asDouble", "0.0");
        check(mismatches, root, "array", "asBoolean", "false");
        check(mismatches, root, "array", "asBooleanDefault", "true");
        check(mismatches, root, "array", "intValue", "0");
        check(mismatches, root, "array", "longValue", "0");
        check(mismatches, root, "array", "doubleValue", "0.0");
        check(mismatches, root, "array", "canConvertToLong", "false");
        check(mismatches, root, "empty", "text", "");
        check(mismatches, root, "empty", "textDefault", "");
        check(mismatches, root, "empty", "asInt", "0");
        check(mismatches, root, "empty", "asIntDefault", "-1");
        check(mismatches, root, "empty", "asLong", "0");
        check(mismatches, root, "empty", "asLongDefault", "-1");
        check(mismatches, root, "empty", "asDouble", "0.0");
        check(mismatches, root, "empty", "asBoolean", "false");
        check(mismatches, root, "empty", "asBooleanDefault", "true");
        check(mismatches, root, "empty", "intValue", "0");
        check(mismatches, root, "empty", "longValue", "0");
        check(mismatches, root, "empty", "doubleValue", "0.0");
        check(mismatches, root, "empty", "canConvertToLong", "false");
        check(mismatches, root, "missing", "text", "");
        check(mismatches, root, "missing", "textDefault", "dflt");
        check(mismatches, root, "missing", "asInt", "0");
        check(mismatches, root, "missing", "asIntDefault", "-1");
        check(mismatches, root, "missing", "asLong", "0");
        check(mismatches, root, "missing", "asLongDefault", "-1");
        check(mismatches, root, "missing", "asDouble", "0.0");
        check(mismatches, root, "missing", "asBoolean", "false");
        check(mismatches, root, "missing", "asBooleanDefault", "true");
        check(mismatches, root, "missing", "intValue", "0");
        check(mismatches, root, "missing", "longValue", "0");
        check(mismatches, root, "missing", "doubleValue", "0.0");
        check(mismatches, root, "missing", "canConvertToLong", "false");
        assertEquals(List.of(), mismatches);
    }

    private static void check(List<String> mismatches, JsonNode root, String name, String accessor, String expected) {
        JsonNode n = root.path(name);
        Object actual = switch (accessor) {
            case "text" -> JsonNodes.text(n);
            case "textDefault" -> JsonNodes.text(n, "dflt");
            case "asInt" -> JsonNodes.asInt(n);
            case "asIntDefault" -> JsonNodes.asInt(n, -1);
            case "asLong" -> JsonNodes.asLong(n);
            case "asLongDefault" -> JsonNodes.asLong(n, -1L);
            case "asDouble" -> JsonNodes.asDouble(n);
            case "asBoolean" -> JsonNodes.asBoolean(n);
            case "asBooleanDefault" -> JsonNodes.asBoolean(n, true);
            case "intValue" -> JsonNodes.intValue(n);
            case "longValue" -> JsonNodes.longValue(n);
            case "doubleValue" -> JsonNodes.doubleValue(n);
            case "canConvertToLong" -> JsonNodes.canConvertToLong(n);
            default -> throw new IllegalArgumentException(accessor);
        };
        if (!expected.equals(String.valueOf(actual))) {
            mismatches.add(name + " " + accessor + ": expected " + expected + " but was " + actual);
        }
    }
}
