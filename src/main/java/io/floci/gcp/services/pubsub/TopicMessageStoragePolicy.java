package io.floci.gcp.services.pubsub;

import com.google.pubsub.v1.MessageStoragePolicy;
import com.google.pubsub.v1.Topic;
import io.floci.gcp.core.common.GcpException;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

/**
 * Converts a topic message storage policy between its gRPC message and the stored form, which is
 * the REST JSON shape ({@code {"allowedPersistenceRegions":["us-central1"],"enforceInTransit":true}}),
 * so both transports read and write the same value.
 *
 * <p>As in Pub/Sub, the regions are kept sorted and without duplicates. Region names are not checked.
 */
final class TopicMessageStoragePolicy {

    private static final String ALLOWED_PERSISTENCE_REGIONS = "allowedPersistenceRegions";
    private static final String ENFORCE_IN_TRANSIT = "enforceInTransit";
    private static final String MASK = "message_storage_policy";

    private TopicMessageStoragePolicy() {}

    /** Returns the stored form of a REST policy, or null when the request has none. */
    static Map<String, Object> toStored(Map<?, ?> policy) {
        if (policy == null) {
            return null;
        }
        return stored(regions(policy), Boolean.TRUE.equals(policy.get(ENFORCE_IN_TRANSIT)));
    }

    /** Returns the stored form of a gRPC topic's policy, or null when the topic has none. */
    static Map<String, Object> toStored(Topic topic) {
        if (!topic.hasMessageStoragePolicy()) {
            return null;
        }
        MessageStoragePolicy policy = topic.getMessageStoragePolicy();
        return stored(policy.getAllowedPersistenceRegionsList(), policy.getEnforceInTransit());
    }

    /** Returns the gRPC policy for a stored one, or null when none is stored. */
    static MessageStoragePolicy toProto(Map<String, Object> stored) {
        if (stored == null) {
            return null;
        }
        return MessageStoragePolicy.newBuilder()
                .addAllAllowedPersistenceRegions(regions(stored))
                .setEnforceInTransit(Boolean.TRUE.equals(stored.get(ENFORCE_IN_TRANSIT)))
                .build();
    }

    // Pub/Sub replaces the whole policy when the mask names only one of its fields.
    static boolean masked(List<String> protoMaskPaths) {
        return protoMaskPaths.stream().anyMatch(path -> path.equals(MASK) || path.startsWith(MASK + "."));
    }

    /** Refuses a policy that allows no region. Pub/Sub checks this after it has looked for the topic. */
    static void requireRegions(Map<String, Object> stored) {
        if (stored != null && regions(stored).isEmpty()) {
            throw GcpException.invalidArgument(
                    "The requested message storage policy doesn't allow any GCP regions.");
        }
    }

    private static Map<String, Object> stored(List<String> regions, boolean enforceInTransit) {
        Map<String, Object> stored = new LinkedHashMap<>();
        stored.put(ALLOWED_PERSISTENCE_REGIONS, List.copyOf(new TreeSet<>(regions)));
        if (enforceInTransit) {
            stored.put(ENFORCE_IN_TRANSIT, true);
        }
        return stored;
    }

    private static List<String> regions(Map<?, ?> policy) {
        List<String> regions = new ArrayList<>();
        if (policy.get(ALLOWED_PERSISTENCE_REGIONS) instanceof List<?> list) {
            for (Object region : list) {
                if (region != null) {
                    regions.add(region.toString());
                }
            }
        }
        return regions;
    }
}
