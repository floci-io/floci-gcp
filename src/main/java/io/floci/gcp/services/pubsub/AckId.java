package io.floci.gcp.services.pubsub;

import io.floci.gcp.core.common.GcpException;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Creates and checks ack IDs. An ack ID starts with a tag of its subscription, so one of another subscription is
 * recognized without a lookup, also after the emulator restarted.
 */
final class AckId {

    private static final int TAG_BYTES = 9;
    private static final Pattern FORMAT = Pattern.compile("[A-Za-z0-9_-]{12}[0-9a-f]{32}");

    private AckId() {}

    static String create(String subscriptionName) {
        return tag(subscriptionName) + UUID.randomUUID().toString().replace("-", "");
    }

    /** Refuses the first ack ID that is malformed or belongs to another subscription. */
    static void requireOf(String subscriptionName, List<String> ackIds) {
        String tag = tag(subscriptionName);
        for (String ackId : ackIds) {
            requireWellFormed(ackId);
            if (!ackId.startsWith(tag)) {
                throw GcpException.invalidArgument("You have passed a subscription that does not belong to the given"
                        + " ack ID (resource=" + subscriptionName + ").");
            }
        }
    }

    static void requireWellFormed(String ackId) {
        if (!FORMAT.matcher(ackId).matches()) {
            throw GcpException.invalidArgument(
                    "You have passed an invalid ack ID to the service (ack_id=" + ackId + ").");
        }
    }

    private static String tag(String subscriptionName) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256")
                    .digest(subscriptionName.getBytes(StandardCharsets.UTF_8));
            return Base64.getUrlEncoder().encodeToString(Arrays.copyOf(hash, TAG_BYTES));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }
    }
}
