package io.floci.gcp.services.pubsub;

import com.google.protobuf.Duration;
import io.floci.gcp.core.common.GcpException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class TopicMessageRetentionTest {

    // Each text is what Pub/Sub printed for that value in a live probe.
    @ParameterizedTest
    @CsvSource({
            "0, 0, 0",
            "1, 0, 1s",
            "-1, 0, -1s",
            "59, 0, 59s",
            "1, 500000000, 1.5s",
            "90, 0, 1m30s",
            "300, 0, 5m",
            "599, 999000000, 9m59.999s",
            "2678401, 0, 744h1s",
            "2678400, 500000000, 744h0.5s",
            "3000000, 0, 833h20m",
            "86400000, 0, 24000h",
            "-3661, 0, -1h1m1s",
            "0, 500000000, 500ms",
            "0, -500000000, -500ms",
            "0, 1500000, 1.5ms",
            "0, 123456789, 123.456789ms",
            "0, 5000, 5us",
            "0, 1500, 1.5us",
            "0, 5, 5ns",
    })
    void formatPrintsADurationLikePubSub(long seconds, int nanos, String expected) {
        assertEquals(expected, TopicMessageRetention.format(duration(seconds, nanos)));
    }

    @Test
    void tenMinutesAnd744HoursAreInRange() {
        assertDoesNotThrow(() -> TopicMessageRetention.requireInRange(duration(600, 0)));
        assertDoesNotThrow(() -> TopicMessageRetention.requireInRange(duration(744 * 3600, 0)));
        assertDoesNotThrow(() -> TopicMessageRetention.requireInRange("600s"));
        assertDoesNotThrow(() -> TopicMessageRetention.requireInRange((String) null));
    }

    @Test
    void valueOutsideTheRangeIsRefusedWithThePassedValue() {
        GcpException below = assertThrows(GcpException.class,
                () -> TopicMessageRetention.requireInRange(duration(599, 999_000_000)));
        assertEquals("The value for message retention duration is out of bounds. You passed 9m59.999s in the"
                + " request, but the value must be between 10m and 744h.", below.getMessage());

        GcpException above = assertThrows(GcpException.class, () -> TopicMessageRetention.requireInRange("2678401s"));
        assertEquals("The value for message retention duration is out of bounds. You passed 744h1s in the"
                + " request, but the value must be between 10m and 744h.", above.getMessage());
    }

    private static Duration duration(long seconds, int nanos) {
        return Duration.newBuilder().setSeconds(seconds).setNanos(nanos).build();
    }
}
