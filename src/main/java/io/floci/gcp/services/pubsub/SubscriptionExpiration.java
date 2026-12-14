package io.floci.gcp.services.pubsub;

import com.google.protobuf.Duration;
import com.google.protobuf.util.Durations;
import io.floci.gcp.core.common.GcpException;

import java.text.ParseException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The expiration policy of a subscription: the policy Pub/Sub gives one that names none, the shortest TTL it
 * accepts, and the limit the TTL puts on the message retention. The stored form is the REST JSON shape
 * ({@code {"ttl":"2678400s"}}). An empty policy means the subscription never expires.
 */
final class SubscriptionExpiration {

    private static final String TTL = "ttl";
    private static final String JSON_NAME = "expirationPolicy";
    private static final String PROTO_NAME = "expiration_policy";
    private static final String TTL_PATH = PROTO_NAME + "." + TTL;
    private static final Duration MINIMUM_TTL = Durations.fromHours(24);
    private static final String DEFAULT_TTL = Durations.toString(Durations.fromDays(31));

    private SubscriptionExpiration() {}

    /** How an update mask names the policy. */
    enum Mask {
        NONE, TTL, WHOLE;

        /** Reads proto field paths. A child of the policy other than the TTL is refused. */
        static Mask of(List<String> paths) {
            Mask mask = NONE;
            for (String path : paths) {
                if (path.equals(PROTO_NAME)) {
                    mask = WHOLE;
                } else if (path.equals(TTL_PATH) || path.startsWith(TTL_PATH + ".")) {
                    mask = mask == WHOLE ? WHOLE : TTL;
                } else if (path.startsWith(PROTO_NAME + ".")) {
                    throw GcpException.invalidArgument("Invalid update_mask provided in the"
                            + " UpdateSubscriptionRequest: '" + path + "' is not a known Subscription field. Note"
                            + " that field paths must be of the form 'push_config' rather than 'pushConfig'.");
                }
            }
            return mask;
        }
    }

    /**
     * The policy an update leaves, in the stored form. Without a policy in the request, a mask of the whole
     * policy gives the default and a mask of the TTL alone gives a policy that never expires.
     */
    static Map<String, Object> updated(Mask mask, Map<String, Object> requested, Map<String, Object> stored) {
        return switch (mask) {
            case NONE -> stored;
            case WHOLE -> requested == null ? null : new LinkedHashMap<>(requested);
            case TTL -> requested == null ? new LinkedHashMap<>() : new LinkedHashMap<>(requested);
        };
    }

    /** A subscription stored without a policy has the default of 31 days. */
    static Map<String, Object> served(Map<String, Object> stored) {
        if (stored != null) {
            return stored;
        }
        Map<String, Object> policy = new LinkedHashMap<>();
        policy.put(TTL, DEFAULT_TTL);
        return policy;
    }

    /**
     * The checks of a new subscription in the order of Pub/Sub: the TTL, the range of the retention, then the
     * retention against the TTL. Null means the request sets none.
     */
    static void requireValid(Map<String, Object> policy, String retention) {
        requireTtl(policy);
        MessageRetention.requireInRange(retention);
        requireRetentionWithinTtl(retention, policy);
    }

    static void requireTtl(Duration ttl) {
        if (!Durations.isValid(ttl)) {
            throw GcpException.invalidArgument(
                    "You have passed an invalid argument to the service (argument=expiration_duration).");
        }
        if (Durations.compare(ttl, MINIMUM_TTL) < 0) {
            throw GcpException.invalidArgument("The value for expiration duration is too small. You passed "
                    + DurationText.format(ttl) + " in the request, but the minimum value is 24h.");
        }
    }

    /** Checks the TTL of a policy in the stored form. No policy, and a policy without a TTL, pass. */
    static void requireTtl(Map<String, Object> policy) {
        Duration ttl = parsed(policy == null ? null : policy.get(TTL));
        if (ttl != null) {
            requireTtl(ttl);
        }
    }

    /**
     * Refuses a retention above the TTL of the policy. No retention, and a policy without a TTL, pass. So does
     * no policy: its default TTL is the longest retention there is.
     */
    static void requireRetentionWithinTtl(String retention, Map<String, Object> policy) {
        Duration kept = parsed(retention);
        Duration ttl = parsed(policy == null ? null : policy.get(TTL));
        if (kept != null && ttl != null && Durations.compare(kept, ttl) > 0) {
            throw GcpException.invalidArgument("The subscription's message retention duration ("
                    + kept.getSeconds() + " seconds) cannot be greater than the TTL in the subscription's"
                    + " expiration policy (" + ttl.getSeconds() + " seconds), since messages cannot be retained"
                    + " past subscription expiration.");
        }
    }

    /**
     * Reads the policy of a REST subscription the way Pub/Sub's JSON front end does, with its error texts. Null
     * means the body names none. A body that names the policy in both spellings gets the TTL of the later one
     * that has a TTL. The path is that of the subscription in the request: empty on create, {@code subscription}
     * on update.
     */
    static Map<String, Object> fromRest(Map<?, ?> subscription, String subscriptionPath) {
        if (subscription == null) {
            return null;
        }
        Map<String, Object> stored = null;
        for (Map.Entry<?, ?> entry : subscription.entrySet()) {
            boolean named = JSON_NAME.equals(entry.getKey()) || PROTO_NAME.equals(entry.getKey());
            if (named && entry.getValue() != null) {
                stored = stored == null ? new LinkedHashMap<>() : stored;
                stored.putAll(policyFromRest(String.valueOf(entry.getKey()), entry.getValue(), subscriptionPath));
            }
        }
        return stored;
    }

    private static Map<String, Object> policyFromRest(String name, Object raw, String subscriptionPath) {
        String path = subscriptionPath.isEmpty() ? PROTO_NAME : subscriptionPath + "." + PROTO_NAME;
        if (raw instanceof List<?>) {
            throw GcpException.invalidArgument("Invalid JSON payload received. Unknown name \"" + name + "\""
                    + (subscriptionPath.isEmpty() ? "" : " at '" + subscriptionPath + "'")
                    + ": Proto field is not repeating, cannot start list.");
        }
        if (!(raw instanceof Map<?, ?> policy)) {
            throw GcpException.invalidArgument("Invalid value at '" + path
                    + "' (type.googleapis.com/google.pubsub.v1.ExpirationPolicy), "
                    + (raw instanceof String ? "\"" + raw + "\"" : String.valueOf(raw)));
        }
        Map<String, Object> stored = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : policy.entrySet()) {
            if (!TTL.equals(entry.getKey())) {
                throw GcpException.invalidArgument("Invalid JSON payload received. Unknown name \""
                        + entry.getKey() + "\" at '" + path + "': Cannot find field.");
            }
            String ttl = RestDuration.read(entry.getValue(), path + "." + TTL, TTL);
            if (ttl != null) {
                stored.put(TTL, ttl);
            }
        }
        return stored;
    }

    private static Duration parsed(Object duration) {
        if (!(duration instanceof String text)) {
            return null;
        }
        try {
            return Durations.parse(text);
        } catch (ParseException ignored) {
            // An earlier release stored a REST duration as sent, so it can be text that is not a duration.
            return null;
        }
    }
}
