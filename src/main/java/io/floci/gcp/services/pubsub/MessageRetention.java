package io.floci.gcp.services.pubsub;

import com.google.protobuf.Duration;
import com.google.protobuf.util.Durations;
import io.floci.gcp.core.common.GcpException;

import java.text.ParseException;
import java.util.Map;

/**
 * The range Pub/Sub accepts for the {@code message_retention_duration} of a topic or a subscription, and
 * the value a subscription gets when its request sets none.
 */
final class MessageRetention {

    private static final Duration MINIMUM = Durations.fromMinutes(10);
    private static final Duration MAXIMUM = Durations.fromHours(744);
    private static final Duration SUBSCRIPTION_DEFAULT = Durations.fromDays(7);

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

    /** A topic stored before the REST API checked durations can hold any text. */
    static boolean isDuration(String retention) {
        try {
            Durations.parse(retention);
            return true;
        } catch (ParseException ignored) {
            // The answer is that it is not one.
            return false;
        }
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

    /**
     * Pub/Sub gives a subscription 7 days, or the TTL of its expiration policy when that is shorter. It
     * stores the result, so a later change of the TTL does not move it. A subscription stored by an earlier
     * release can have a TTL under 24 hours, and one under the shortest retention does not shorten the default.
     */
    static String subscriptionDefault(Map<String, Object> expirationPolicy) {
        Duration ttl = ttl(expirationPolicy);
        boolean shorterTtl = ttl != null && Durations.compare(ttl, MINIMUM) >= 0
                && Durations.compare(ttl, SUBSCRIPTION_DEFAULT) < 0;
        return Durations.toString(shorterTtl ? ttl : SUBSCRIPTION_DEFAULT);
    }

    /** A subscription stored before the default was written has no value, so it gets one when it is read. */
    static String ofSubscription(String stored, Map<String, Object> expirationPolicy) {
        return stored != null ? stored : subscriptionDefault(expirationPolicy);
    }

    private static Duration ttl(Map<String, Object> expirationPolicy) {
        if (expirationPolicy == null || !(expirationPolicy.get("ttl") instanceof String text)) {
            return null;
        }
        try {
            return Durations.parse(text);
        } catch (ParseException ignored) {
            // REST stores the TTL as sent, so it can be text that is not a duration.
            return null;
        }
    }
}
