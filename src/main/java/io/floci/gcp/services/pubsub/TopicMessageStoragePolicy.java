package io.floci.gcp.services.pubsub;

import com.google.pubsub.v1.MessageStoragePolicy;
import com.google.pubsub.v1.Topic;
import io.floci.gcp.core.common.GcpException;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * Converts a topic message storage policy between its gRPC message, its REST JSON and the stored form,
 * which is the REST JSON shape ({@code {"allowedPersistenceRegions":["us-central1"],"enforceInTransit":true}}),
 * so both transports read and write the same value.
 *
 * <p>As in Pub/Sub, the regions are kept sorted and without duplicates. Region names are not checked.
 */
final class TopicMessageStoragePolicy {

    private static final String ALLOWED_PERSISTENCE_REGIONS = "allowedPersistenceRegions";
    private static final String ENFORCE_IN_TRANSIT = "enforceInTransit";
    private static final String PROTO_REGIONS = "allowed_persistence_regions";
    private static final String PROTO_ENFORCE = "enforce_in_transit";
    private static final String MASK = "message_storage_policy";
    private static final Set<String> MASK_PATHS = Set.of(MASK, MASK + "." + PROTO_REGIONS, MASK + "." + PROTO_ENFORCE);

    private TopicMessageStoragePolicy() {}

    /**
     * Returns the stored form of the policy in a REST topic, or null when the topic has none. It takes what
     * Pub/Sub's REST front end takes, the proto field names included, and refuses the rest with its text.
     * {@code topicPath} is where the topic sits in the request, empty for the request body itself.
     */
    static Map<String, Object> fromRest(Map<?, ?> topic, String topicPath) {
        if (topic == null) {
            return null;
        }
        String key = topic.containsKey("messageStoragePolicy") ? "messageStoragePolicy" : MASK;
        Object policy = topic.get(key);
        if (policy == null) {
            return null;
        }
        String path = topicPath.isEmpty() ? MASK : topicPath + "." + MASK;
        if (policy instanceof List<?>) {
            throw notRepeating(key, topicPath);
        }
        if (!(policy instanceof Map<?, ?> fields)) {
            throw GcpException.invalidArgument("Invalid value at '" + path
                    + "' (type.googleapis.com/google.pubsub.v1.MessageStoragePolicy), " + literal(policy));
        }
        List<String> regions = new ArrayList<>();
        boolean enforceInTransit = false;
        for (Map.Entry<?, ?> field : fields.entrySet()) {
            String name = String.valueOf(field.getKey());
            switch (name) {
                case ALLOWED_PERSISTENCE_REGIONS, PROTO_REGIONS -> addRegions(field.getValue(), path, regions);
                case ENFORCE_IN_TRANSIT, PROTO_ENFORCE ->
                        enforceInTransit = enforceInTransit(name, field.getValue(), path);
                default -> throw GcpException.invalidArgument("Invalid JSON payload received. Unknown name \""
                        + name + "\" at '" + path + "': Cannot find field.");
            }
        }
        return stored(regions, enforceInTransit);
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

    /** Refuses a mask path under the policy that names none of its fields. */
    static void requireKnownPaths(List<String> protoMaskPaths) {
        for (String path : protoMaskPaths) {
            if (path.startsWith(MASK + ".") && !MASK_PATHS.contains(path)) {
                throw GcpException.invalidArgument("Invalid update_mask provided in the UpdateTopicRequest: '" + path
                        + "' is not a known Topic field. Note that field paths must be of the form 'push_config'"
                        + " rather than 'pushConfig'.");
            }
        }
    }

    // Pub/Sub replaces the whole policy when the mask names only one of its fields.
    static boolean masked(List<String> protoMaskPaths) {
        return protoMaskPaths.stream().anyMatch(MASK_PATHS::contains);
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

    private static List<String> regions(Map<String, Object> stored) {
        List<String> regions = new ArrayList<>();
        if (stored.get(ALLOWED_PERSISTENCE_REGIONS) instanceof List<?> list) {
            for (Object region : list) {
                regions.add(String.valueOf(region));
            }
        }
        return regions;
    }

    // One string stands for a list of one, and both spellings of the field add up.
    private static void addRegions(Object value, String policyPath, List<String> regions) {
        String path = policyPath + "." + PROTO_REGIONS;
        if (value instanceof Map<?, ?>) {
            throw objectOnScalar(policyPath, PROTO_REGIONS);
        }
        if (value instanceof List<?> entries) {
            for (Object entry : entries) {
                addRegion(entry, path, regions);
            }
        } else if (value instanceof String region) {
            regions.add(region);
        } else if (value != null) {
            throw GcpException.invalidArgument("Invalid value at '" + path + "' (TYPE_STRING), " + literal(value));
        }
    }

    private static void addRegion(Object entry, String path, List<String> regions) {
        if (entry instanceof Map<?, ?>) {
            throw objectOnScalar(path, PROTO_REGIONS);
        }
        if (entry instanceof List<?> nested) {
            for (Object inner : nested) {
                addRegion(inner, path, regions);
            }
        } else if (entry instanceof String region) {
            regions.add(region);
        } else if (entry != null) {
            // Pub/Sub names index 0 wherever the entry is.
            throw GcpException.invalidArgument("Invalid value at '" + path + "[0]' (TYPE_STRING), " + literal(entry));
        }
    }

    private static boolean enforceInTransit(String name, Object value, String policyPath) {
        if (value == null) {
            return false;
        }
        if (value instanceof Boolean enforce) {
            return enforce;
        }
        if (value instanceof List<?>) {
            throw notRepeating(name, policyPath);
        }
        if (value instanceof Map<?, ?>) {
            throw objectOnScalar(policyPath, PROTO_ENFORCE);
        }
        String text = String.valueOf(value);
        if (Set.of("true", "yes").contains(text) || Integer.valueOf(1).equals(value)) {
            return true;
        }
        if (Set.of("false", "no").contains(text) || Integer.valueOf(0).equals(value)) {
            return false;
        }
        throw GcpException.invalidArgument("Invalid value at '" + policyPath + "." + PROTO_ENFORCE
                + "' (TYPE_BOOL), " + literal(value));
    }

    private static GcpException notRepeating(String name, String parentPath) {
        return GcpException.invalidArgument("Invalid JSON payload received. Unknown name \"" + name + "\""
                + (parentPath.isEmpty() ? "" : " at '" + parentPath + "'")
                + ": Proto field is not repeating, cannot start list.");
    }

    private static GcpException objectOnScalar(String path, String field) {
        return GcpException.invalidArgument("Invalid value at '" + path + "' (" + field
                + "), Starting an object on a scalar field");
    }

    private static String literal(Object value) {
        return value instanceof String ? "\"" + value + "\"" : String.valueOf(value);
    }
}
