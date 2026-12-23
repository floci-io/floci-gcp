package io.floci.gcp.services.pubsub;

import io.floci.gcp.core.common.GcpException;

import java.nio.charset.StandardCharsets;
import java.util.Map;

/**
 * The checks Pub/Sub runs on the labels of a topic, a subscription or a snapshot. They come before the other
 * checks of a request, and an update mask that leaves the labels out does not turn them off.
 */
final class ResourceLabels {

    private static final int MAX_LABELS = 64;
    private static final int MAX_CHARACTERS = 63;
    private static final int MAX_BYTES = 128;
    private static final String KEY_FORM = "[\\p{Ll}\\p{Lo}][\\p{Ll}\\p{Lo}\\p{N}_-]{0,62}";
    private static final String VALUE_FORM = "[\\p{Ll}\\p{Lo}\\p{N}_-]{0,63}";
    private static final String NOT_A_LETTER =
            " is not a non-uppercased letter (Unicode character class Ll or Lo)";

    private ResourceLabels() {}

    static void requireValid(Map<String, String> labels) {
        if (labels == null) {
            return;
        }
        if (labels.size() > MAX_LABELS) {
            throw refused("labels", "at most " + MAX_LABELS + " entries allowed but found " + labels.size());
        }
        labels.keySet().forEach(ResourceLabels::requireValidKey);
        labels.forEach(ResourceLabels::requireValidValue);
    }

    private static void requireValidKey(String key) {
        if (key.isEmpty()) {
            throw refused("labels", "key is empty");
        }
        requireLength("labels", "key", "character", key);
        int first = key.codePointAt(0);
        if (!isLetter(first)) {
            throw refused("labels", "key \"" + key + "\" does not conform to regular expression \"" + KEY_FORM
                    + "\"; first character \"" + Character.toString(first) + "\"" + NOT_A_LETTER);
        }
        requireCharacters("labels", "key", KEY_FORM, key);
    }

    private static void requireValidValue(String key, String value) {
        String field = "labels." + key;
        requireLength(field, "value", "value", value);
        requireCharacters(field, "value", VALUE_FORM, value);
    }

    private static void requireLength(String field, String part, String unit, String text) {
        int bytes = text.getBytes(StandardCharsets.UTF_8).length;
        if (bytes > MAX_BYTES) {
            throw refused(field, part + " exceeds maximum byte length " + MAX_BYTES + " with a length of " + bytes);
        }
        int characters = text.codePointCount(0, text.length());
        if (characters > MAX_CHARACTERS) {
            throw refused(field, part + " \"" + text + "\" exceeds maximum " + unit + " length " + MAX_CHARACTERS
                    + " with a length of " + characters);
        }
    }

    private static void requireCharacters(String field, String part, String form, String text) {
        int[] characters = text.codePoints().toArray();
        for (int position = 0; position < characters.length; position++) {
            int character = characters[position];
            if (!isLetter(character) && !isNumber(character) && character != '_' && character != '-') {
                throw refused(field, part + " \"" + text + "\" does not conform to regular expression \"" + form
                        + "\"; character \"" + Character.toString(character) + "\" at position " + position
                        + NOT_A_LETTER + ", digit, hyphen, or underscore");
            }
        }
    }

    private static boolean isLetter(int character) {
        int type = Character.getType(character);
        return type == Character.LOWERCASE_LETTER || type == Character.OTHER_LETTER;
    }

    private static boolean isNumber(int character) {
        int type = Character.getType(character);
        return type == Character.DECIMAL_DIGIT_NUMBER || type == Character.LETTER_NUMBER
                || type == Character.OTHER_NUMBER;
    }

    private static GcpException refused(String field, String reason) {
        return GcpException.invalidArgument("You have passed an invalid argument to the service (argument=Invalid"
                + " labels: Invalid field \"" + field + "\"; " + reason + ").");
    }
}
