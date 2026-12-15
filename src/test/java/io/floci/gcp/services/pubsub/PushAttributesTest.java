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
                Arguments.of(map("a", new BigInteger("18446744073709551615")),
                        VALUE + "(TYPE_STRING), 18446744073709551615"),
                Arguments.of(map("a", new BigInteger("18446744073709551616")),
                        VALUE + "(TYPE_STRING), 1.8446744073709552e+19"),
                Arguments.of(map("a", new BigInteger("-9223372036854775809")),
                        VALUE + "(TYPE_STRING), -9.2233720368547758e+18"),
                Arguments.of(map("a", new BigInteger("123456789012345678901234567890")),
                        VALUE + "(TYPE_STRING), 1.2345678901234568e+29"),
                Arguments.of(map("a", Long.MIN_VALUE), VALUE + "(TYPE_STRING), -9223372036854775808"),
                Arguments.of(map("a", 1e22), VALUE + "(TYPE_STRING), 1e+22"),
                Arguments.of(map("a", 1e15), VALUE + "(TYPE_STRING), 1e+15"),
                Arguments.of(map("a", 123456789.123), VALUE + "(TYPE_STRING), 123456789.123"),
                Arguments.of(map("a", 0.1), VALUE + "(TYPE_STRING), 0.1"),
                Arguments.of(map("a", 0.30000000000000004), VALUE + "(TYPE_STRING), 0.30000000000000004"),
                Arguments.of(map("a", Double.MAX_VALUE), VALUE + "(TYPE_STRING), 1.7976931348623157e+308"),
                Arguments.of(map("a", -1.5), VALUE + "(TYPE_STRING), -1.5"),
                Arguments.of(map("a", 0.0001), VALUE + "(TYPE_STRING), 0.0001"),
                Arguments.of(map("a", 0.00001), VALUE + "(TYPE_STRING), 1e-05"),
                Arguments.of(map("a", 1e-7), VALUE + "(TYPE_STRING), 1e-07"),
                Arguments.of(map("a", -0.0), VALUE + "(TYPE_STRING), -0"),
                Arguments.of(1e22, ENTRY + "1e+22"),
                // Pub/Sub adds a cut of the body around the number, which is not rebuilt here.
                Arguments.of(map("a", Double.POSITIVE_INFINITY),
                        "Invalid JSON payload received. Number exceeds the range of double."),
                Arguments.of(map("a", Double.NEGATIVE_INFINITY),
                        "Invalid JSON payload received. Number exceeds the range of double."),
                Arguments.of(Double.POSITIVE_INFINITY,
                        "Invalid JSON payload received. Number exceeds the range of double."),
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
