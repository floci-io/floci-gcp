package io.floci.gcp.services.pubsub;

import io.floci.gcp.core.common.GcpException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.math.BigInteger;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class PushAttributesTest {

    private static final String CONFIG = "subscription.push_config";
    private static final String VALUE = "Invalid value at 'subscription.push_config.attributes[0].value' ";
    private static final String ENTRY = "Invalid value at 'subscription.push_config.attributes' "
            + "(type.googleapis.com/google.pubsub.v1.PushConfig.AttributesEntry), ";

    @Test
    void attributesOfARestPushConfigAreReadAsAMapOfStrings() {
        assertNull(PushAttributes.fromJson(null, CONFIG));
        assertNull(PushAttributes.fromJson(Map.of(), CONFIG));
        assertEquals(Map.of("x-goog-version", "v1beta1", "", "empty key"),
                PushAttributes.fromJson(map("x-goog-version", "v1beta1", "", "empty key"), CONFIG));
    }

    @Test
    void aNullValueReadsAsAnEmptyString() {
        assertEquals(Map.of("a", "", "b", "kept"), PushAttributes.fromJson(map("a", null, "b", "kept"), CONFIG));
    }

    // Every text is what real Pub/Sub answered for the same value of subscription.pushConfig.attributes.
    static Stream<Arguments> refused() {
        return Stream.of(
                Arguments.of("x", ENTRY + "\"x\""),
                Arguments.of("q\"uote", ENTRY + "\"q\"uote\""),
                Arguments.of(5, ENTRY + "5"),
                Arguments.of(1.0, ENTRY + "1"),
                Arguments.of(false, ENTRY + "false"),
                Arguments.of(List.of("a"), "Invalid value at 'subscription.push_config' (Map), "
                        + "Cannot bind a list to map for field 'attributes'."),
                Arguments.of(List.of(), "Invalid value at 'subscription.push_config' (Map), "
                        + "Cannot bind a list to map for field 'attributes'."),
                Arguments.of(map("a", 1), VALUE + "(TYPE_STRING), 1"),
                Arguments.of(map("a", -7), VALUE + "(TYPE_STRING), -7"),
                Arguments.of(map("a", true), VALUE + "(TYPE_STRING), true"),
                Arguments.of(map("a", 1.0), VALUE + "(TYPE_STRING), 1"),
                Arguments.of(map("a", 1e3), VALUE + "(TYPE_STRING), 1000"),
                Arguments.of(map("a", 0.5), VALUE + "(TYPE_STRING), 0.5"),
                Arguments.of(map("a", new BigInteger("12345678901234567890")),
                        VALUE + "(TYPE_STRING), 12345678901234567890"),
                Arguments.of(map("a", "ok", "b", null, "c", 3),
                        "Invalid value at 'subscription.push_config.attributes[2].value' (TYPE_STRING), 3"),
                Arguments.of(map("a", map("b", 1, "c", 2)),
                        "Invalid JSON payload received. Unknown name \"b\" at "
                                + "'subscription.push_config.attributes[0].value': Cannot find field.\n"
                                + "Invalid JSON payload received. Unknown name \"c\" at "
                                + "'subscription.push_config.attributes[0].value': Cannot find field."),
                Arguments.of(map("a", Map.of()), "Request contains an invalid argument."),
                Arguments.of(map("a", List.of()),
                        VALUE + "(Map), Cannot have repeated items ('a') within a map."),
                Arguments.of(map("a", List.of(1, 2)),
                        VALUE + "(Map), Cannot have repeated items ('a') within a map.\n"
                                + "Invalid JSON payload received. Unknown name \"\" at "
                                + "'subscription.push_config.attributes[0].value': Proto fields must have a name.\n"
                                + "Invalid JSON payload received. Unknown name \"\" at "
                                + "'subscription.push_config.attributes[0].value': Proto fields must have a name."));
    }

    @ParameterizedTest
    @MethodSource("refused")
    void whatIsNoMapOfStringsIsRefusedWithTheTextOfPubSub(Object raw, String message) {
        GcpException refusal = assertThrows(GcpException.class, () -> PushAttributes.fromJson(raw, CONFIG));

        assertEquals("INVALID_ARGUMENT", refusal.getGcpStatus());
        assertEquals(message, refusal.getMessage());
    }

    private static Map<String, Object> map(Object... pairs) {
        Map<String, Object> map = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) {
            map.put((String) pairs[i], pairs[i + 1]);
        }
        return map;
    }
}
