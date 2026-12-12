package io.floci.gcp.services.pubsub;

import com.google.protobuf.Duration;
import io.floci.gcp.core.common.GcpException;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class MessageRetentionTest {

    @Test
    void tenMinutesAnd744HoursAreInRange() {
        assertDoesNotThrow(() -> MessageRetention.requireInRange(duration(600, 0)));
        assertDoesNotThrow(() -> MessageRetention.requireInRange(duration(744 * 3600, 0)));
        assertDoesNotThrow(() -> MessageRetention.requireInRange("600s"));
        assertDoesNotThrow(() -> MessageRetention.requireInRange((String) null));
    }

    @Test
    void valueOutsideTheRangeIsRefusedWithThePassedValue() {
        GcpException below = assertThrows(GcpException.class,
                () -> MessageRetention.requireInRange(duration(599, 999_000_000)));
        assertEquals("The value for message retention duration is out of bounds. You passed 9m59.999s in the"
                + " request, but the value must be between 10m and 744h.", below.getMessage());

        GcpException above = assertThrows(GcpException.class, () -> MessageRetention.requireInRange("2678401s"));
        assertEquals("The value for message retention duration is out of bounds. You passed 744h1s in the"
                + " request, but the value must be between 10m and 744h.", above.getMessage());
    }

    @Test
    void valueThatIsNotAValidDurationIsRefused() {
        GcpException refused = assertThrows(GcpException.class,
                () -> MessageRetention.requireInRange(duration(700, -5)));
        assertEquals("You have passed an invalid argument to the service (argument=message_retention).",
                refused.getMessage());
    }

    private static Duration duration(long seconds, int nanos) {
        return Duration.newBuilder().setSeconds(seconds).setNanos(nanos).build();
    }
}
