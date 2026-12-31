package io.floci.gcp.services.pubsub;

import com.google.pubsub.v1.PushConfig;
import io.floci.gcp.core.common.GcpException;
import io.floci.gcp.services.pubsub.model.StoredMessage;
import io.floci.gcp.services.pubsub.model.StoredSubscription;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * How a push request carries its message: the {@code pubsub_wrapper} or the {@code no_wrapper} of a push config. The
 * stored form is the REST JSON shape, such as {@code {"noWrapper":{"writeMetadata":true}}}. Null means the config
 * names neither, and the message is wrapped.
 */
final class PushWrapper {

    static final String PUBSUB_WRAPPER_PATH = "push_config.pubsub_wrapper";
    static final String NO_WRAPPER_PATH = "push_config.no_wrapper";
    static final String WRITE_METADATA_PATH = NO_WRAPPER_PATH + ".write_metadata";
    private static final String PUBSUB_WRAPPER = "pubsubWrapper";
    private static final String NO_WRAPPER = "noWrapper";
    private static final String WRITE_METADATA = "writeMetadata";
    private static final String METADATA_HEADER = "x-goog-pubsub-";

    private PushWrapper() {
    }

    static Map<String, Object> fromProto(PushConfig config) {
        return switch (config.getWrapperCase()) {
            case PUBSUB_WRAPPER -> Map.of(PUBSUB_WRAPPER, Map.of());
            case NO_WRAPPER -> noWrapper(config.getNoWrapper().getWriteMetadata());
            case WRAPPER_NOT_SET -> null;
        };
    }

    /** Reads the wrapper of a REST push config at {@code pushConfigPath}, with the error texts of Pub/Sub. */
    static Map<String, Object> fromRest(Map<?, ?> pushConfig, String pushConfigPath) {
        if (pushConfig == null) {
            return null;
        }
        Map<String, Object> wrapper = null;
        for (Map.Entry<?, ?> entry : pushConfig.entrySet()) {
            boolean named = PUBSUB_WRAPPER.equals(entry.getKey()) || NO_WRAPPER.equals(entry.getKey());
            if (!named || entry.getValue() == null) {
                continue;
            }
            String name = (String) entry.getKey();
            if (wrapper != null) {
                throw GcpException.invalidArgument("Invalid value at '" + pushConfigPath
                        + "' (oneof), oneof field 'wrapper' is already set. Cannot set '" + name + "'");
            }
            wrapper = NO_WRAPPER.equals(name)
                    ? noWrapper(writeMetadata(entry.getValue(), pushConfigPath))
                    : pubsubWrapper(entry.getValue(), pushConfigPath);
        }
        return wrapper;
    }

    private static Map<String, Object> pubsubWrapper(Object raw, String pushConfigPath) {
        requireKnownNames(object(raw, pushConfigPath, PUBSUB_WRAPPER, "pubsub_wrapper", "PubsubWrapper"), Set.of(),
                pushConfigPath + ".pubsub_wrapper");
        return Map.of(PUBSUB_WRAPPER, Map.of());
    }

    private static boolean writeMetadata(Object raw, String pushConfigPath) {
        String path = pushConfigPath + ".no_wrapper";
        Map<?, ?> fields = object(raw, pushConfigPath, NO_WRAPPER, "no_wrapper", "NoWrapper");
        requireKnownNames(fields, Set.of(WRITE_METADATA), path);
        Object value = fields.get(WRITE_METADATA);
        BigQueryExportConfig.requireBoolean(value, path, WRITE_METADATA, "write_metadata");
        return value != null && Boolean.parseBoolean(value.toString());
    }

    private static Map<?, ?> object(Object raw, String pushConfigPath, String jsonName, String protoName,
            String type) {
        if (raw instanceof Map<?, ?> fields) {
            return fields;
        }
        if (raw instanceof List<?>) {
            throw GcpException.invalidArgument("Invalid JSON payload received. Unknown name \"" + jsonName + "\" at '"
                    + pushConfigPath + "': Proto field is not repeating, cannot start list.");
        }
        throw GcpException.invalidArgument("Invalid value at '" + pushConfigPath + "." + protoName
                + "' (type.googleapis.com/google.pubsub.v1.PushConfig." + type + "), "
                + (raw instanceof String ? "\"" + raw + "\"" : String.valueOf(raw)));
    }

    private static void requireKnownNames(Map<?, ?> fields, Set<String> known, String path) {
        for (Object name : fields.keySet()) {
            if (!known.contains(String.valueOf(name))) {
                throw GcpException.invalidArgument("Invalid JSON payload received. Unknown name \"" + name
                        + "\" at '" + path + "': Cannot find field.");
            }
        }
    }

    private static Map<String, Object> noWrapper(boolean writeMetadata) {
        return Map.of(NO_WRAPPER, writeMetadata ? Map.of(WRITE_METADATA, true) : Map.of());
    }

    /** The wrapper an update leaves when its mask names parts of the push config. Paths are proto field paths. */
    static Map<String, Object> updated(List<String> protoPaths, Map<String, Object> stored,
            Map<String, Object> requested) {
        Map<String, Object> wrapper = stored;
        if (protoPaths.contains(PUBSUB_WRAPPER_PATH)) {
            wrapper = replaced(PUBSUB_WRAPPER, wrapper, requested);
        }
        if (protoPaths.contains(NO_WRAPPER_PATH)) {
            return replaced(NO_WRAPPER, wrapper, requested);
        }
        return protoPaths.contains(WRITE_METADATA_PATH) ? noWrapper(writesMetadata(requested)) : wrapper;
    }

    // A path sets its wrapper, or clears it when the request has none. It never clears the other wrapper.
    private static Map<String, Object> replaced(String name, Map<String, Object> current,
            Map<String, Object> requested) {
        if (requested != null && requested.containsKey(name)) {
            return requested;
        }
        return current != null && current.containsKey(name) ? null : current;
    }

    /**
     * Refuses an update that leaves a wrapper without a push endpoint. Pub/Sub accepts that pair in a new
     * subscription, and in an update that leaves the pair as it was.
     */
    static void requireEndpoint(Map<String, Object> wrapper, String endpoint, StoredSubscription before) {
        boolean pull = endpoint == null || endpoint.isEmpty();
        boolean unchanged = !before.hasPushEndpoint() && Objects.equals(wrapper, before.getPushWrapper());
        if (wrapper != null && pull && !unchanged) {
            throw GcpException.invalidArgument(
                    "Cannot set push wrapper without an existing push endpoint or setting a push endpoint.");
        }
    }

    static void addTo(PushConfig.Builder config, Map<String, Object> stored) {
        if (isUnwrapped(stored)) {
            config.getNoWrapperBuilder().setWriteMetadata(writesMetadata(stored));
        } else if (stored != null) {
            config.setPubsubWrapper(PushConfig.PubsubWrapper.getDefaultInstance());
        }
    }

    static boolean isUnwrapped(Map<String, Object> stored) {
        return stored != null && stored.containsKey(NO_WRAPPER);
    }

    static boolean writesMetadata(Map<String, Object> stored) {
        return isUnwrapped(stored) && stored.get(NO_WRAPPER) instanceof Map<?, ?> noWrapper
                && Boolean.TRUE.equals(noWrapper.get(WRITE_METADATA));
    }

    /** The headers that carry the metadata of a message without a wrapper, beside those of its attributes. */
    static Map<String, String> metadataHeaders(StoredSubscription subscription, StoredMessage message) {
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put(METADATA_HEADER + "subscription-name", subscription.getName());
        headers.put(METADATA_HEADER + "message-id", message.getMessageId());
        headers.put(METADATA_HEADER + "publish-time", message.getPublishTime());
        if (message.getOrderingKey() != null && !message.getOrderingKey().isEmpty()) {
            headers.put(METADATA_HEADER + "ordering-key", message.getOrderingKey());
        }
        return headers;
    }
}
