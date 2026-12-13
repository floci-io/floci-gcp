package io.floci.gcp.services.pubsub;

import com.google.protobuf.Duration;
import com.google.protobuf.util.Durations;
import io.floci.gcp.core.common.GcpException;

import java.text.ParseException;

/** The range Pub/Sub accepts for the {@code message_retention_duration} of a topic or a subscription. */
final class MessageRetention {

    private static final Duration MINIMUM = Durations.fromMinutes(10);
    private static final Duration MAXIMUM = Durations.fromHours(744);

    private MessageRetention() {}

    /** Checks a stored value such as {@code 600s}. Null means the field is unset. */
    static void requireInRange(String retention) {
        if (retention == null) {
            return;
        }
        Duration parsed;
        try {
            parsed = Durations.parse(retention);
        } catch (ParseException ignored) {
            // Not a duration, so the range does not apply. The value is stored as before.
            return;
        }
        requireInRange(parsed);
    }

    static void requireInRange(Duration retention) {
        if (!Durations.isValid(retention)) {
            throw GcpException.invalidArgument(
                    "You have passed an invalid argument to the service (argument=message_retention).");
        }
        if (Durations.compare(retention, MINIMUM) < 0 || Durations.compare(retention, MAXIMUM) > 0) {
            throw GcpException.invalidArgument("The value for message retention duration is out of bounds."
                    + " You passed " + DurationText.format(retention)
                    + " in the request, but the value must be between 10m and 744h.");
        }
    }
}
