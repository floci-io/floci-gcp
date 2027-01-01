package io.floci.gcp.services.pubsub;

import com.google.protobuf.Duration;
import com.google.protobuf.util.Durations;
import com.google.pubsub.v1.RetryPolicy;
import com.google.pubsub.v1.Subscription;
import io.floci.gcp.core.common.GcpException;

import java.text.ParseException;
import java.util.LinkedHashMap;
import java.util.List;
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

    static final String MASK_PATH = "retry_policy";

    private static final String JSON_NAME = "retryPolicy";
    private static final String MINIMUM_BACKOFF = "minimumBackoff";
    private static final String MAXIMUM_BACKOFF = "maximumBackoff";
    private static final Duration DEFAULT_MINIMUM_BACKOFF = Durations.fromSeconds(10);
    private static final Duration DEFAULT_MAXIMUM_BACKOFF = Durations.fromSeconds(600);
    private static final Duration LONGEST_BACKOFF = Durations.fromMinutes(10);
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
        requireValid(policy);
        return withDefaults(sent(policy));
    }

    /**
     * Returns the stored form of the policy an update leaves, or null when it leaves none. A mask of the whole policy
     * takes the one in the request. A path below it changes that field of the policy the subscription has.
     *
     * @param requested the fields that the request sets, or null when it has no policy
     */
    static Map<String, Object> updated(List<String> protoPaths, Map<String, Object> stored,
            Map<String, Object> requested) {
        if (protoPaths.contains(MASK_PATH)) {
            return requested == null ? null : withDefaults(requested);
        }
        // As stored and not as served, or the lowered minimum of a small maximum would stay when the maximum grows.
        Map<String, Object> left = new LinkedHashMap<>(stored == null ? Map.of() : stored);
        Map<String, Object> sent = requested == null ? Map.of() : requested;
        change(left, MINIMUM_BACKOFF, MASK_PATH + ".minimum_backoff", protoPaths, sent);
        change(left, MAXIMUM_BACKOFF, MASK_PATH + ".maximum_backoff", protoPaths, sent);
        // Pub/Sub does not compare a changed backoff with the one that stays.
        return withDefaults(left);
    }

    // Without FieldMaskUtil, which fails in the native image: RetryPolicy is not registered for reflection there.
    private static void change(Map<String, Object> left, String name, String path, List<String> protoPaths,
            Map<String, Object> sent) {
        if (protoPaths.contains(path)) {
            left.remove(name);
            if (sent.containsKey(name)) {
                left.put(name, sent.get(name));
            }
            return;
        }
        boolean seconds = protoPaths.contains(path + ".seconds");
        boolean nanos = protoPaths.contains(path + ".nanos");
        if (!seconds && !nanos) {
            return;
        }
        Duration source = parsed(sent.get(name));
        // Also removes text that is not a duration, which an earlier release could store.
        Duration current = parsed(left.remove(name));
        if (source == null && current == null) {
            return;
        }
        Duration from = source == null ? Duration.getDefaultInstance() : source;
        Duration.Builder merged = current == null ? Duration.newBuilder() : current.toBuilder();
        if (seconds) {
            merged.setSeconds(from.getSeconds());
        }
        if (nanos) {
            merged.setNanos(from.getNanos());
        }
        left.put(name, Durations.toString(merged.build()));
    }

    /** Returns the fields that a gRPC retry policy sets, in the stored form. */
    static Map<String, Object> sent(RetryPolicy policy) {
        Map<String, Object> sent = new LinkedHashMap<>();
        if (policy.hasMinimumBackoff()) {
            sent.put(MINIMUM_BACKOFF, Durations.toString(policy.getMinimumBackoff()));
        }
        if (policy.hasMaximumBackoff()) {
            sent.put(MAXIMUM_BACKOFF, Durations.toString(policy.getMaximumBackoff()));
        }
        return sent;
    }

    /** Refuses a backoff outside 0 to 10 minutes, and a maximum below the minimum. */
    static void requireValid(RetryPolicy policy) {
        if (policy.hasMinimumBackoff()) {
            requireInRange("minimum_backoff", policy.getMinimumBackoff());
        }
        if (policy.hasMaximumBackoff()) {
            requireInRange("maximum_backoff", policy.getMaximumBackoff());
        }
        if (policy.hasMinimumBackoff() && policy.hasMaximumBackoff()
                && Durations.compare(policy.getMaximumBackoff(), policy.getMinimumBackoff()) < 0) {
            throw GcpException.invalidArgument("The specified maximum_backoff "
                    + DurationText.format(policy.getMaximumBackoff()) + " cannot be smaller than minimum_backoff "
                    + DurationText.format(policy.getMinimumBackoff()) + ".");
        }
    }

    private static void requireInRange(String field, Duration backoff) {
        if (!Durations.isValid(backoff)) {
            throw GcpException.invalidArgument(
                    "You have passed an invalid argument to the service (argument=" + field + ").");
        }
        if (Durations.isNegative(backoff) || Durations.compare(backoff, LONGEST_BACKOFF) > 0) {
            throw GcpException.invalidArgument("The value for " + field + " is out of bounds. You passed "
                    + DurationText.format(backoff) + " in the request, but the value must be between 0 and 10m.");
        }
    }

    // Pub/Sub lowers the default minimum to a maximum that is below it.
    private static Duration defaultMinimumBackoff(RetryPolicy policy) {
        return policy.hasMaximumBackoff() && Durations.compare(policy.getMaximumBackoff(), DEFAULT_MINIMUM_BACKOFF) < 0
                ? policy.getMaximumBackoff() : DEFAULT_MINIMUM_BACKOFF;
    }

    /** Checks a policy in the stored form, and adds the defaults for the fields it leaves unset. Null stays null. */
    static Map<String, Object> toStored(Map<String, Object> sent) {
        requireValid(sent);
        return sent == null ? null : withDefaults(sent);
    }

    static void requireValid(Map<String, Object> sent) {
        if (sent != null) {
            requireValid(parse(sent));
        }
    }

    /**
     * Reads the fields that the policy of a REST subscription sets, in the stored form, the way Pub/Sub's JSON front
     * end does. Null means the body names no policy. A body with both spellings of a name gets the later value. The
     * path is that of the subscription in the request: empty on create, {@code subscription} on update.
     */
    static Map<String, Object> fromRest(Map<?, ?> subscription, String subscriptionPath) {
        if (subscription == null) {
            return null;
        }
        Map<String, Object> sent = null;
        for (Map.Entry<?, ?> entry : subscription.entrySet()) {
            boolean named = JSON_NAME.equals(entry.getKey()) || MASK_PATH.equals(entry.getKey());
            if (named && entry.getValue() != null) {
                sent = sent == null ? new LinkedHashMap<>() : sent;
                sent.putAll(policyFromRest(String.valueOf(entry.getKey()), entry.getValue(), subscriptionPath));
            }
        }
        return sent;
    }

    private static Map<String, Object> policyFromRest(String name, Object raw, String subscriptionPath) {
        String path = RestMessage.path(subscriptionPath, MASK_PATH);
        Map<?, ?> policy = RestMessage.fields(raw, name, subscriptionPath,
                Subscription.getDescriptor().findFieldByName(MASK_PATH));
        Map<String, Object> sent = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : policy.entrySet()) {
            String field = String.valueOf(entry.getKey());
            String protoName = switch (field) {
                case MINIMUM_BACKOFF, "minimum_backoff" -> "minimum_backoff";
                case MAXIMUM_BACKOFF, "maximum_backoff" -> "maximum_backoff";
                default -> throw RestMessage.unknownName(field, path);
            };
            RestMessage.requireNoList(entry.getValue(), field, path);
            String backoff = RestDuration.read(entry.getValue(), path + "." + protoName, field);
            if (backoff != null) {
                sent.put(protoName.equals("minimum_backoff") ? MINIMUM_BACKOFF : MAXIMUM_BACKOFF, backoff);
            }
        }
        return sent;
    }

    private static Map<String, Object> withDefaults(Map<String, Object> sent) {
        Map<String, Object> stored = new LinkedHashMap<>();
        stored.put(MINIMUM_BACKOFF, sent.containsKey(MINIMUM_BACKOFF)
                ? sent.get(MINIMUM_BACKOFF) : Durations.toString(defaultMinimumBackoff(parse(sent))));
        stored.put(MAXIMUM_BACKOFF, sent.getOrDefault(MAXIMUM_BACKOFF, Durations.toString(DEFAULT_MAXIMUM_BACKOFF)));
        return stored;
    }

    /**
     * Returns a stored policy as it is served, which is one that a client can send back. Older builds stored text that
     * is not a duration, and the 10 second default minimum above a smaller maximum. The default replaces both.
     */
    static Map<String, Object> served(Map<String, Object> stored) {
        if (stored == null) {
            return null;
        }
        RetryPolicy policy = parse(stored);
        Map<String, Object> served = new LinkedHashMap<>(stored);
        boolean aboveMaximum = policy.hasMaximumBackoff() && DEFAULT_MINIMUM_BACKOFF.equals(policy.getMinimumBackoff())
                && Durations.compare(policy.getMaximumBackoff(), DEFAULT_MINIMUM_BACKOFF) < 0;
        if (!policy.hasMinimumBackoff() || aboveMaximum) {
            served.remove(MINIMUM_BACKOFF);
        }
        if (!policy.hasMaximumBackoff()) {
            served.remove(MAXIMUM_BACKOFF);
        }
        return withDefaults(served);
    }

    /** Returns the gRPC retry policy for a stored one, or null when none is stored. */
    static RetryPolicy toProto(Map<String, Object> stored) {
        return stored == null ? null : parse(served(stored));
    }

    private static RetryPolicy parse(Map<String, Object> stored) {
        RetryPolicy.Builder builder = RetryPolicy.newBuilder();
        Duration minimum = parsed(stored.get(MINIMUM_BACKOFF));
        Duration maximum = parsed(stored.get(MAXIMUM_BACKOFF));
        if (minimum != null) {
            builder.setMinimumBackoff(minimum);
        }
        if (maximum != null) {
            builder.setMaximumBackoff(maximum);
        }
        return builder.build();
    }

    private static Duration parsed(Object value) {
        if (value == null) {
            return null;
        }
        try {
            return Durations.parse(value.toString());
        } catch (ParseException ignored) {
            // An earlier release stored a REST backoff as sent, so it can be text that is not a duration.
            return null;
        }
    }
}
