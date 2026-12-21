package io.floci.gcp.services.pubsub;

import io.floci.gcp.core.common.GcpException;
import io.floci.gcp.services.pubsub.model.StoredSubscription;

import java.util.List;
import java.util.regex.Pattern;

/**
 * The dead letter policy that a create or an update asks for. The topic is empty when the request has a policy
 * without one. Zero attempts stand for the default.
 */
record SubscriptionDeadLetterPolicy(String topic, int maxDeliveryAttempts) {

    static final String MASK_PATH = "dead_letter_policy";
    static final int DEFAULT_MAX_DELIVERY_ATTEMPTS = 5;
    private static final String TOPIC_PATH = MASK_PATH + ".dead_letter_topic";
    private static final String ATTEMPTS_PATH = MASK_PATH + ".max_delivery_attempts";
    private static final int FEWEST_DELIVERY_ATTEMPTS = 5;
    private static final int MOST_DELIVERY_ATTEMPTS = 100;
    // Pub/Sub also has rules for the topic ID. They are not checked for topics here, so not for this name either.
    private static final Pattern TOPIC_NAME = Pattern.compile("projects/[^/\\s]+/topics/[^/\\s]+");

    /** Null when the request has no policy, which a null topic says. */
    static SubscriptionDeadLetterPolicy ofRequest(String topic, int maxDeliveryAttempts) {
        return topic == null ? null : new SubscriptionDeadLetterPolicy(topic, maxDeliveryAttempts);
    }

    /**
     * Refuses the first path that names the policy, or a field below it, and is no proto field path. A path in
     * JSON spelling is one of these. REST converts its mask before this check.
     */
    static void requireKnownPaths(List<String> paths) {
        for (String path : paths) {
            String protoPath = PubSubService.jsonMaskToProtoMask(path);
            boolean namesPolicy = protoPath.equals(MASK_PATH) || protoPath.startsWith(MASK_PATH + ".");
            if (namesPolicy && !path.equals(MASK_PATH) && !path.equals(TOPIC_PATH) && !path.equals(ATTEMPTS_PATH)) {
                throw PubSubService.unknownSubscriptionField(path);
            }
        }
    }

    /**
     * The policy an update leaves, or null when it leaves none. A mask of the whole policy takes the one in the
     * request. A child path changes that field of the policy the subscription has.
     */
    static SubscriptionDeadLetterPolicy updated(List<String> protoPaths, boolean replaceAll,
            StoredSubscription stored, SubscriptionDeadLetterPolicy requested) {
        if (replaceAll || protoPaths.contains(MASK_PATH)) {
            return requested;
        }
        String topic = stored.getDeadLetterTopic() == null ? "" : stored.getDeadLetterTopic();
        int attempts = stored.getMaxDeliveryAttempts();
        if (protoPaths.contains(TOPIC_PATH)) {
            topic = requested == null ? "" : requested.topic();
        }
        if (protoPaths.contains(ATTEMPTS_PATH)) {
            attempts = requested == null ? 0 : requested.maxDeliveryAttempts();
        }
        return new SubscriptionDeadLetterPolicy(topic, attempts);
    }

    /** Pub/Sub checks the topic name before the attempts. */
    void requireValid() {
        if (!TOPIC_NAME.matcher(topic).matches()) {
            throw GcpException.invalidArgument("Invalid resource name given (dead_letter_topic=" + topic
                    + "). Refer to https://cloud.google.com/pubsub/docs/pubsub-basics#resource_names for more"
                    + " information.");
        }
        if (maxDeliveryAttempts == 0) {
            return;
        }
        if (maxDeliveryAttempts < FEWEST_DELIVERY_ATTEMPTS) {
            throw GcpException.invalidArgument("The value for max_delivery_attempts is too small. You passed "
                    + maxDeliveryAttempts + " in the request, but the minimum value is " + FEWEST_DELIVERY_ATTEMPTS
                    + ".");
        }
        if (maxDeliveryAttempts > MOST_DELIVERY_ATTEMPTS) {
            throw GcpException.invalidArgument("The value for max_delivery_attempts is too large. You passed "
                    + maxDeliveryAttempts + " in the request, but the maximum value is " + MOST_DELIVERY_ATTEMPTS
                    + ".");
        }
    }

    int storedMaxDeliveryAttempts() {
        return maxDeliveryAttempts == 0 ? DEFAULT_MAX_DELIVERY_ATTEMPTS : maxDeliveryAttempts;
    }
}
