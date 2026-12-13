package io.floci.gcp.services.pubsub;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;

/**
 * What one StreamingPull stream may hold unacknowledged, as its first request asked. Guarded by the lease
 * lock of the stream's subscription.
 */
final class StreamFlowControl {

    private static final int FIRST_SWEEP = 1024;

    private final long maxMessages;
    private final long maxBytes;
    private final Map<String, Long> outstanding = new HashMap<>();
    private long outstandingBytes;
    private int sweepAt = FIRST_SWEEP;

    // "If the value is <= 0, there is no limit to the number of outstanding messages" (pubsub.proto,
    // StreamingPullRequest.max_outstanding_messages, and the same for max_outstanding_bytes).
    StreamFlowControl(long maxMessages, long maxBytes) {
        this.maxMessages = Math.max(maxMessages, 0);
        this.maxBytes = Math.max(maxBytes, 0);
    }

    /**
     * Pub/Sub stops before a message would take the stream over a limit, but always sends a message to a
     * stream that holds none. What the subscription no longer leases (acked, nacked, expired or dropped by
     * a seek) stops counting.
     */
    boolean hasRoomFor(long bytes, Set<String> leasedAckIds) {
        if (outstanding.size() < sweepAt && fits(bytes)) {
            return true;
        }
        outstanding.entrySet().removeIf(sent -> {
            if (leasedAckIds.contains(sent.getKey())) {
                return false;
            }
            outstandingBytes -= sent.getValue();
            return true;
        });
        // A stream that is never full would keep every ended lease. Sweeping again once the count has
        // doubled bounds that at the cost of one pass per doubling.
        sweepAt = Math.max(FIRST_SWEEP, 2 * outstanding.size());
        return fits(bytes);
    }

    int tracked() {
        return outstanding.size();
    }

    void sent(String ackId, long bytes) {
        if (maxMessages == 0 && maxBytes == 0) {
            return;
        }
        outstanding.put(ackId, bytes);
        outstandingBytes += bytes;
    }

    private boolean fits(long bytes) {
        return outstanding.isEmpty()
                || ((maxMessages == 0 || outstanding.size() < maxMessages)
                        && (maxBytes == 0 || outstandingBytes + bytes <= maxBytes));
    }
}
