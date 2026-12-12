package io.floci.gcp.services.pubsub;

import com.google.protobuf.Duration;
import com.google.protobuf.util.Durations;
import com.google.pubsub.v1.RetryPolicy;

import java.text.ParseException;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Converts a subscription retry policy between its gRPC message and the stored form, which is the
 * REST JSON shape ({@code {"minimumBackoff":"10s","maximumBackoff":"600s"}}), so both transports
 * read and write the same value.
 *
 * <p>A present policy is kept with the defaults the proto documents for unset fields (10 seconds
 * minimum, 600 seconds maximum backoff), so it stays distinct from an absent one, which means
 * immediate redelivery.
 */
final class SubscriptionRetryPolicy {

    private static final String MINIMUM_BACKOFF = "minimumBackoff";
    private static final String MAXIMUM_BACKOFF = "maximumBackoff";
    private static final Duration DEFAULT_MINIMUM_BACKOFF = Durations.fromSeconds(10);
    private static final Duration DEFAULT_MAXIMUM_BACKOFF = Durations.fromSeconds(600);
    // Pub/Sub's push backoff, which applies to every push alongside any retry policy.
    private static final Duration PUSH_BACKOFF_MINIMUM = Durations.fromMillis(100);
    private static final Duration PUSH_BACKOFF_MAXIMUM = Durations.fromSeconds(60);

    private SubscriptionRetryPolicy() {}

    // As in Pub/Sub, the larger of the push backoff and the retry policy's backoff, so a 0s minimum never spins.
    static long pushBackoffNanos(Map<String, Object> stored, int attempt) {
        long pushBackoff = exponentialNanos(saturatedNanos(PUSH_BACKOFF_MINIMUM),
                saturatedNanos(PUSH_BACKOFF_MAXIMUM), attempt);
        RetryPolicy policy = toProto(stored);
        if (policy == null) {
            return pushBackoff;
        }
        long min = saturatedNanos(policy.hasMinimumBackoff() ? policy.getMinimumBackoff() : DEFAULT_MINIMUM_BACKOFF);
        long max = saturatedNanos(policy.hasMaximumBackoff() ? policy.getMaximumBackoff() : DEFAULT_MAXIMUM_BACKOFF);
        return Math.max(pushBackoff, exponentialNanos(min, max, attempt));
    }

    // Nanoseconds, so a sub-millisecond minimum still grows.
    private static long exponentialNanos(long min, long max, int attempt) {
        long delay = min;
        for (int i = 1; i < attempt && delay < max; i++) {
            delay = delay > Long.MAX_VALUE / 2 ? Long.MAX_VALUE : delay * 2;
        }
        return Math.min(delay, max);
    }

    // The proto allows durations of centuries, which overflow a long of nanoseconds.
    private static long saturatedNanos(Duration duration) {
        try {
            return Durations.toNanos(duration);
        } catch (ArithmeticException e) {
            return Long.MAX_VALUE;
        }
    }

    /** Returns the stored form of a gRPC retry policy, or null when the request has none. */
    static Map<String, Object> toStored(boolean present, RetryPolicy policy) {
        if (!present) {
            return null;
        }
        Map<String, Object> stored = new LinkedHashMap<>();
        stored.put(MINIMUM_BACKOFF, Durations.toString(
                policy.hasMinimumBackoff() ? policy.getMinimumBackoff() : DEFAULT_MINIMUM_BACKOFF));
        stored.put(MAXIMUM_BACKOFF, Durations.toString(
                policy.hasMaximumBackoff() ? policy.getMaximumBackoff() : DEFAULT_MAXIMUM_BACKOFF));
        return stored;
    }

    /** Returns the stored form of a REST retry policy, with the defaults for the fields it leaves unset. */
    static Map<String, Object> toStored(Map<?, ?> policy) {
        Map<String, Object> stored = new LinkedHashMap<>();
        stored.put(MINIMUM_BACKOFF, Durations.toString(DEFAULT_MINIMUM_BACKOFF));
        stored.put(MAXIMUM_BACKOFF, Durations.toString(DEFAULT_MAXIMUM_BACKOFF));
        for (Map.Entry<?, ?> entry : policy.entrySet()) {
            if (entry.getKey() != null && entry.getValue() != null) {
                stored.put(jsonName(entry.getKey().toString()), entry.getValue());
            }
        }
        return stored;
    }

    // Pub/Sub REST takes the proto field names too and answers with the JSON names.
    private static String jsonName(String key) {
        return switch (key) {
            case "minimum_backoff" -> MINIMUM_BACKOFF;
            case "maximum_backoff" -> MAXIMUM_BACKOFF;
            default -> key;
        };
    }

    /** Returns the gRPC retry policy for a stored one, or null when none is stored. */
    static RetryPolicy toProto(Map<String, Object> stored) {
        if (stored == null) {
            return null;
        }
        RetryPolicy.Builder builder = RetryPolicy.newBuilder();
        setIfParseable(stored.get(MINIMUM_BACKOFF), builder, true);
        setIfParseable(stored.get(MAXIMUM_BACKOFF), builder, false);
        return builder.build();
    }

    private static void setIfParseable(Object value, RetryPolicy.Builder builder, boolean minimum) {
        if (value == null) {
            return;
        }
        try {
            Duration duration = Durations.parse(value.toString());
            if (minimum) {
                builder.setMinimumBackoff(duration);
            } else {
                builder.setMaximumBackoff(duration);
            }
        } catch (ParseException ignored) {
            // A value the REST surface stored but that is not a protobuf duration has no gRPC form.
        }
    }
}
