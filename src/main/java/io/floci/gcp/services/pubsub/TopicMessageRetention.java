package io.floci.gcp.services.pubsub;

import com.google.protobuf.Duration;
import com.google.protobuf.util.Durations;
import io.floci.gcp.core.common.GcpException;

import java.text.ParseException;

/** The range Pub/Sub accepts for a topic's {@code message_retention_duration}. */
final class TopicMessageRetention {

    private static final Duration MINIMUM = Durations.fromMinutes(10);
    private static final Duration MAXIMUM = Durations.fromHours(744);

    private TopicMessageRetention() {}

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
        if (Durations.compare(retention, MINIMUM) < 0 || Durations.compare(retention, MAXIMUM) > 0) {
            throw GcpException.invalidArgument("The value for message retention duration is out of bounds."
                    + " You passed " + format(retention) + " in the request, but the value must be between 10m and 744h.");
        }
    }

    // Pub/Sub prints the value the way absl::FormatDuration does: 1m30s, 744h0.5s, 1.5ms, 0.
    static String format(Duration duration) {
        long seconds = duration.getSeconds();
        int nanos = duration.getNanos();
        if (seconds == 0 && nanos == 0) {
            return "0";
        }
        StringBuilder text = new StringBuilder();
        if (seconds < 0 || nanos < 0) {
            text.append('-');
            seconds = -seconds;
            nanos = -nanos;
        }
        if (seconds == 0) {
            if (nanos < 1_000) {
                return text.append(nanos).append("ns").toString();
            }
            if (nanos < 1_000_000) {
                return appendDecimal(text, nanos / 1_000, nanos % 1_000, 3).append("us").toString();
            }
            return appendDecimal(text, nanos / 1_000_000, nanos % 1_000_000, 6).append("ms").toString();
        }
        long hours = seconds / 3600;
        long minutes = seconds % 3600 / 60;
        long rest = seconds % 60;
        if (hours != 0) {
            text.append(hours).append('h');
        }
        if (minutes != 0) {
            text.append(minutes).append('m');
        }
        if (rest != 0 || nanos != 0) {
            appendDecimal(text, rest, nanos, 9).append('s');
        }
        return text.toString();
    }

    private static StringBuilder appendDecimal(StringBuilder text, long whole, int fraction, int fractionDigits) {
        text.append(whole);
        if (fraction != 0) {
            String digits = String.valueOf(fraction);
            text.append('.').append("0".repeat(fractionDigits - digits.length())).append(digits);
            while (text.charAt(text.length() - 1) == '0') {
                text.setLength(text.length() - 1);
            }
        }
        return text;
    }
}
