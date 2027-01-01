package io.floci.gcp.services.pubsub;

import io.floci.gcp.core.common.GcpException;

import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/** Reads values of a REST body the way Pub/Sub's JSON front end does, with its texts for the ones it refuses. */
final class PubSubRestJson {

    static final String ENCODING = "google.pubsub.v1.Encoding";
    static final List<String> ENCODINGS = List.of("ENCODING_UNSPECIFIED", "JSON", "BINARY");

    private static final Pattern DIGITS = Pattern.compile("\\+?[0-9]{1,9}");

    private PubSubRestJson() {}

    /**
     * Reads a proto enum by name in any case, or by number, also as a string. {@code names} lists the enum by
     * number. A number the enum does not have reads as its first value, and is refused as a string. Null stays
     * null.
     */
    static String enumName(Object value, List<String> names, String path, String protoType) {
        if (value == null) {
            return null;
        }
        if (value instanceof String text) {
            String name = text.toUpperCase(Locale.ROOT);
            if (names.contains(name)) {
                return name;
            }
            if (DIGITS.matcher(text).matches() && Integer.parseInt(text) < names.size()) {
                return names.get(Integer.parseInt(text));
            }
        } else if (value instanceof Number given && given.doubleValue() == given.intValue()) {
            int number = given.intValue();
            return number >= 0 && number < names.size() ? names.get(number) : names.getFirst();
        }
        throw GcpException.invalidArgument("Invalid value at '" + path + "' (type.googleapis.com/" + protoType
                + "), " + literal(value));
    }

    /** The refusal of a list where the field takes one value. {@code name} is the key as the request spelled it. */
    static GcpException notRepeating(String name, String parentPath) {
        return GcpException.invalidArgument("Invalid JSON payload received. Unknown name \"" + name + "\""
                + (parentPath.isEmpty() ? "" : " at '" + parentPath + "'")
                + ": Proto field is not repeating, cannot start list.");
    }

    /** The refusal of an object where the proto field {@code field} of the message at {@code path} takes a scalar. */
    static GcpException objectOnScalar(String path, String field) {
        return GcpException.invalidArgument("Invalid value" + (path.isEmpty() ? "" : " at '" + path + "'")
                + " (" + field + "), Starting an object on a scalar field");
    }

    /** A JSON value as an error text quotes it. */
    static String literal(Object value) {
        return value instanceof String ? "\"" + value + "\"" : String.valueOf(value);
    }
}
