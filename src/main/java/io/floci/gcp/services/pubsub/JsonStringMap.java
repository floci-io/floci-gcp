package io.floci.gcp.services.pubsub;

import com.google.protobuf.Descriptors.Descriptor;
import io.floci.gcp.core.common.GcpException;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.MathContext;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** A {@code map<string, string>} field of a REST body. */
final class JsonStringMap {

    private JsonStringMap() {
    }

    /**
     * The entries of {@code field} in the message at {@code parentPath}, null when it has none. What is no map
     * of strings is refused with the text of Pub/Sub's JSON parser. A null value reads as an empty string.
     */
    static Map<String, String> read(Object raw, String parentPath, String field, Descriptor message) {
        String path = parentPath.isEmpty() ? field : parentPath + "." + field;
        return switch (raw) {
            case null -> null;
            case Map<?, ?> map -> entries(map, path);
            case List<?> ignored -> throw GcpException.invalidArgument("Invalid value"
                    + (parentPath.isEmpty() ? "" : " at '" + parentPath + "'")
                    + " (Map), Cannot bind a list to map for field '" + field + "'.");
            default -> throw GcpException.invalidArgument("Invalid value at '" + path + "' (type.googleapis.com/"
                    + message.findFieldByName(field).getMessageType().getFullName() + "), " + jsonText(raw));
        };
    }

    /** Like {@link #read}, but leaves out the entries with a null value. */
    static Map<String, String> readWithoutNulls(Object raw, String parentPath, String field, Descriptor message) {
        Map<String, String> entries = read(raw, parentPath, field, message);
        if (entries != null && raw instanceof Map<?, ?> map) {
            entries.keySet().removeIf(key -> map.get(key) == null);
        }
        return entries == null || entries.isEmpty() ? null : entries;
    }

    private static Map<String, String> entries(Map<?, ?> map, String path) {
        Map<String, String> entries = new LinkedHashMap<>();
        int index = 0;
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            String valuePath = path + "[" + index + "].value";
            String key = String.valueOf(entry.getKey());
            entries.put(key, switch (entry.getValue()) {
                case null -> "";
                case String text -> text;
                case Map<?, ?> object -> throw unknownFields(object, valuePath);
                case List<?> list -> throw repeatedItems(key, list, valuePath);
                case Object scalar -> throw GcpException.invalidArgument(
                        "Invalid value at '" + valuePath + "' (TYPE_STRING), " + jsonText(scalar));
            });
            index++;
        }
        return entries.isEmpty() ? null : entries;
    }

    private static GcpException unknownFields(Map<?, ?> object, String valuePath) {
        if (object.isEmpty()) {
            return GcpException.invalidArgument("Request contains an invalid argument.");
        }
        List<String> lines = new ArrayList<>();
        for (Object name : object.keySet()) {
            lines.add("Invalid JSON payload received. Unknown name \"" + name + "\" at '" + valuePath
                    + "': Cannot find field.");
        }
        return GcpException.invalidArgument(String.join("\n", lines));
    }

    private static GcpException repeatedItems(String key, List<?> list, String valuePath) {
        List<String> lines = new ArrayList<>();
        lines.add("Invalid value at '" + valuePath + "' (Map), Cannot have repeated items ('" + key
                + "') within a map.");
        for (int item = 0; item < list.size(); item++) {
            lines.add("Invalid JSON payload received. Unknown name \"\" at '" + valuePath
                    + "': Proto fields must have a name.");
        }
        return GcpException.invalidArgument(String.join("\n", lines));
    }

    // Pub/Sub prints a string in quotes without escaping, and a whole number of 64 bits as it is.
    private static String jsonText(Object scalar) {
        return switch (scalar) {
            case String text -> "\"" + text + "\"";
            case BigInteger number -> fitsIn64Bits(number) ? number.toString() : doubleText(number.doubleValue());
            case BigDecimal number -> doubleText(number.doubleValue());
            case Double number -> doubleText(number);
            case Float number -> doubleText(number);
            default -> String.valueOf(scalar);
        };
    }

    private static boolean fitsIn64Bits(BigInteger number) {
        return number.bitLength() < Long.SIZE || (number.signum() > 0 && number.bitLength() == Long.SIZE);
    }

    // Pub/Sub prints a double with 15 significant digits, and with 17 when those do not read back as it.
    private static String doubleText(double number) {
        if (Double.isInfinite(number) || Double.isNaN(number)) {
            throw GcpException.invalidArgument("Invalid JSON payload received. Number exceeds the range of double.");
        }
        String text = generalText(number, 15);
        return Double.parseDouble(text) == number ? text : generalText(number, 17);
    }

    /** The number as C's {@code %g} prints it with this many significant digits. */
    private static String generalText(double number, int digits) {
        if (number == 0) {
            return 1 / number < 0 ? "-0" : "0";
        }
        BigDecimal rounded = new BigDecimal(number).round(new MathContext(digits)).stripTrailingZeros();
        int exponent = rounded.precision() - rounded.scale() - 1;
        if (exponent >= -4 && exponent < digits) {
            return rounded.toPlainString();
        }
        String unscaled = rounded.unscaledValue().abs().toString();
        String mantissa = unscaled.length() == 1 ? unscaled : unscaled.charAt(0) + "." + unscaled.substring(1);
        return (rounded.signum() < 0 ? "-" : "") + mantissa + (exponent < 0 ? "e-" : "e+")
                + (Math.abs(exponent) < 10 ? "0" : "") + Math.abs(exponent);
    }
}
