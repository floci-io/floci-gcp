package io.floci.gcp.services.pubsub;

import io.floci.gcp.core.common.GcpException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ResourceLabelsTest {

    private static final String LETTER = " is not a non-uppercased letter (Unicode character class Ll or Lo)";
    private static final String KEY = "does not conform to regular expression"
            + " \"[\\p{Ll}\\p{Lo}][\\p{Ll}\\p{Lo}\\p{N}_-]{0,62}\"; ";
    private static final String VALUE = "does not conform to regular expression"
            + " \"[\\p{Ll}\\p{Lo}\\p{N}_-]{0,63}\"; ";

    @Test
    void labelsInsideTheLimitsAreAccepted() {
        assertDoesNotThrow(() -> ResourceLabels.requireValid(null));
        assertDoesNotThrow(() -> ResourceLabels.requireValid(labels(64)));
        for (Map<String, String> labels : new Map[] {Map.of(), Map.of("a", ""), Map.of("a", "-_1"),
                Map.of("goog-x", "a"), Map.of("k".repeat(63), "v".repeat(63)), Map.of("あ".repeat(42), "a"),
                Map.of("é٣", "Ⅷ²"), Map.of("a", "𝒶".repeat(32))}) {
            assertDoesNotThrow(() -> ResourceLabels.requireValid(labels));
        }
    }

    @ParameterizedTest
    @CsvSource({"Team, T", "1a, 1", "_a, _", "-a, -"})
    void keyThatStartsWithNoLowercaseLetterIsRefused(String key, String first) {
        assertRefused("labels", "key \"" + key + "\" " + KEY + "first character \"" + first + "\"" + LETTER,
                Map.of(key, "a"));
    }

    @ParameterizedTest
    @CsvSource({"a.b, ., 1", "a b, ' ', 1", "abC, C, 2", "チーム, ー, 1", "𝒶., ., 1"})
    void keyWithAnotherCharacterIsRefused(String key, String character, int position) {
        assertRefused("labels", "key \"" + key + "\" " + KEY + "character \"" + character + "\" at position "
                + position + LETTER + ", digit, hyphen, or underscore", Map.of(key, "a"));
    }

    @ParameterizedTest
    @CsvSource({"Bc, B, 0", "b.c, ., 1", "b c, ' ', 1", "😀, 😀, 0", "𝒶., ., 1"})
    void valueWithAnotherCharacterIsRefused(String value, String character, int position) {
        assertRefused("labels.a", "value \"" + value + "\" " + VALUE + "character \"" + character + "\" at position "
                + position + LETTER + ", digit, hyphen, or underscore", Map.of("a", value));
    }

    @Test
    void lengthIsCheckedBeforeTheCharacters() {
        assertRefused("labels", "key is empty", Map.of("", "a"));
        assertRefused("labels", "key \"" + "K".repeat(64) + "\" exceeds maximum character length 63 with a length of"
                + " 64", Map.of("K".repeat(64), "a"));
        assertRefused("labels", "key exceeds maximum byte length 128 with a length of 129",
                Map.of("k".repeat(129), "a"));
        assertRefused("labels", "key exceeds maximum byte length 128 with a length of 129",
                Map.of("あ".repeat(43), "a"));
        assertRefused("labels.a", "value \"" + "V".repeat(64) + "\" exceeds maximum value length 63 with a length of"
                + " 64", Map.of("a", "V".repeat(64)));
        assertRefused("labels.a", "value exceeds maximum byte length 128 with a length of 189",
                Map.of("a", "あ".repeat(63)));
    }

    @Test
    void countComesBeforeTheKeysAndEveryKeyBeforeTheValues() {
        Map<String, String> tooMany = labels(64);
        tooMany.put("A", "v");
        assertRefused("labels", "at most 64 entries allowed but found 65", tooMany);

        Map<String, String> valueFirst = new LinkedHashMap<>();
        valueFirst.put("a", "X");
        valueFirst.put("b.c", "v");
        assertRefused("labels", "key \"b.c\" " + KEY + "character \".\" at position 1" + LETTER
                + ", digit, hyphen, or underscore", valueFirst);
    }

    private static Map<String, String> labels(int count) {
        return IntStream.range(0, count).boxed()
                .collect(Collectors.toMap(i -> "k" + i, i -> "v", (a, b) -> a, LinkedHashMap::new));
    }

    private static void assertRefused(String field, String reason, Map<String, String> labels) {
        GcpException refused = assertThrows(GcpException.class, () -> ResourceLabels.requireValid(labels));
        assertEquals("INVALID_ARGUMENT", refused.getGcpStatus());
        assertEquals("You have passed an invalid argument to the service (argument=Invalid labels: Invalid field \""
                + field + "\"; " + reason + ").", refused.getMessage());
    }
}
