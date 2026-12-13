package io.floci.gcp.services.pubsub;

import io.floci.gcp.core.common.GcpException;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class RestDurationTest {

    private static final String PATH = "subscription.message_retention_duration";
    private static final String JSON_NAME = "messageRetentionDuration";

    @Test
    void durationTextIsReturnedAsProtobufPrintsIt() {
        Map<String, String> printed = Map.of(
                "600s", "600s",
                "600.5s", "600.500s",
                "600.000000001s", "600.000000001s",
                "600.s", "600s",
                "0600s", "600s",
                " 600s", "600s",
                "+600s", "600s",
                "-600s", "-600s",
                "-0.5s", "-0.500s",
                "315576000000s", "315576000000s");

        printed.forEach((text, expected) -> assertEquals(expected, RestDuration.read(text, PATH, JSON_NAME), text));
        assertNull(RestDuration.read(null, PATH, JSON_NAME));
    }

    @Test
    void valueThatIsNotAStringIsRefused() {
        assertRefused("Invalid data type for duration, value is 600", 600);
        assertRefused("Invalid data type for duration, value is 600.5", 600.5);
        assertRefused("Invalid data type for duration, value is true", true);
    }

    @Test
    void textWithoutTheSecondsSuffixIsRefused() {
        for (String text : List.of("", "abc", "600", "600s ")) {
            assertRefused("Illegal duration format; duration must end with 's'", text);
        }
    }

    @Test
    void textWhoseSecondsOrFractionIsNotANumberIsRefused() {
        for (String text : List.of("abcs", ".5s", "s", "1.5.5s", "1e3s")) {
            assertRefused("Invalid duration format, failed to parse seconds", text);
        }
        assertRefused("Invalid duration format, failed to parse nano seconds", "1.xs");
    }

    @Test
    void durationProtobufCannotHoldIsRefused() {
        for (String text : List.of("400000000000s", "315576000001s", "-400000000000s", "600.1234567891s",
                "99999999999999999999999s")) {
            assertRefused("Duration value exceeds limits", text);
        }
    }

    private static void assertRefused(String reason, Object value) {
        GcpException refused = assertThrows(GcpException.class, () -> RestDuration.read(value, PATH, JSON_NAME),
                String.valueOf(value));
        assertEquals("Invalid value at 'subscription.message_retention_duration'"
                + " (type.googleapis.com/google.protobuf.Duration), Field 'messageRetentionDuration', " + reason,
                refused.getMessage());
    }
}
