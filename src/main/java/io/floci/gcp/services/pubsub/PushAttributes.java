package io.floci.gcp.services.pubsub;

import io.floci.gcp.core.common.GcpException;
import io.floci.gcp.services.pubsub.model.StoredSubscription;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * The {@code attributes} of a push config. Pub/Sub reads the endpoint version from them, keeps it for a push
 * subscription only, and returns attributes from CreateSubscription and UpdateSubscription but never from a get.
 */
final class PushAttributes {

    static final String VERSION = "x-goog-version";
    static final String MASK_PATH = "push_config.attributes";
    private static final String MASK_ROOT = "push_config";
    private static final String DEFAULT_VERSION = "v1";
    private static final Set<String> VERSIONS = Set.of("v1", "v1beta1", "v1beta2");

    private PushAttributes() {
    }

    /**
     * The attributes of a REST push config at {@code pushConfigPath}, null when it has none. What is no map
     * of strings is refused with the text of Pub/Sub's JSON parser. A null value reads as an empty string.
     */
    static Map<String, String> fromJson(Object raw, String pushConfigPath) {
        String path = pushConfigPath + ".attributes";
        return switch (raw) {
            case null -> null;
            case Map<?, ?> map -> entries(map, path);
            case List<?> ignored -> throw GcpException.invalidArgument("Invalid value at '" + pushConfigPath
                    + "' (Map), Cannot bind a list to map for field 'attributes'.");
            default -> throw GcpException.invalidArgument("Invalid value at '" + path
                    + "' (type.googleapis.com/google.pubsub.v1.PushConfig.AttributesEntry), " + jsonText(raw));
        };
    }

    private static Map<String, String> entries(Map<?, ?> map, String path) {
        Map<String, String> attributes = new LinkedHashMap<>();
        int index = 0;
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            String valuePath = path + "[" + index + "].value";
            String key = String.valueOf(entry.getKey());
            attributes.put(key, switch (entry.getValue()) {
                case null -> "";
                case String text -> text;
                case Map<?, ?> object -> throw unknownFields(object, valuePath);
                case List<?> list -> throw repeatedItems(key, list, valuePath);
                case Object scalar -> throw GcpException.invalidArgument(
                        "Invalid value at '" + valuePath + "' (TYPE_STRING), " + jsonText(scalar));
            });
            index++;
        }
        return attributes.isEmpty() ? null : attributes;
    }

    private static GcpException unknownFields(Map<?, ?> object, String valuePath) {
        if (object.isEmpty()) {
            return GcpException.invalidArgument("Request contains an invalid argument.");
        }
        List<String> lines = new ArrayList<>();
        for (Object name : object.keySet()) {
            lines.add("Invalid JSON payload received. Unknown name \"" + name + "\" at '" + valuePath
                    + "': Cannot find field.");
        }
        return GcpException.invalidArgument(String.join("\n", lines));
    }

    private static GcpException repeatedItems(String key, List<?> list, String valuePath) {
        List<String> lines = new ArrayList<>();
        lines.add("Invalid value at '" + valuePath + "' (Map), Cannot have repeated items ('" + key
                + "') within a map.");
        for (int item = 0; item < list.size(); item++) {
            lines.add("Invalid JSON payload received. Unknown name \"\" at '" + valuePath
                    + "': Proto fields must have a name.");
        }
        return GcpException.invalidArgument(String.join("\n", lines));
    }

    // Pub/Sub prints 1.0 as 1 and 1e3 as 1000, and a string in quotes without escaping.
    private static String jsonText(Object scalar) {
        return switch (scalar) {
            case String text -> "\"" + text + "\"";
            case Double number -> BigDecimal.valueOf(number).stripTrailingZeros().toPlainString();
            case Float number -> BigDecimal.valueOf(number).stripTrailingZeros().toPlainString();
            case BigDecimal number -> number.stripTrailingZeros().toPlainString();
            default -> String.valueOf(scalar);
        };
    }

    /** The endpoint version the attributes ask for, in lower case, and v1 when they name none. */
    static String version(Map<String, String> attributes) {
        String requested = attributes == null ? null : attributes.get(VERSION);
        if (requested == null) {
            return DEFAULT_VERSION;
        }
        String version = requested.toLowerCase(Locale.ROOT);
        if (!VERSIONS.contains(version)) {
            throw GcpException.invalidArgument(
                    "Invalid push endpoint version given in push config (version=" + requested + ").");
        }
        return version;
    }

    /** True when the mask of an update, in proto or JSON names, covers the attributes. */
    static boolean masked(List<String> updateMaskPaths) {
        return updateMaskPaths.stream()
                .map(PubSubService::jsonMaskToProtoMask)
                .anyMatch(path -> path.equals(MASK_ROOT) || path.equals(MASK_PATH));
    }

    /** What a CreateSubscription response shows: the version of a push subscription, null for any other. */
    static Map<String, String> ofCreated(StoredSubscription subscription) {
        return subscription.hasPushEndpoint() ? Map.of(VERSION, keptVersion(subscription)) : null;
    }

    /**
     * What an UpdateSubscription response shows: the attributes of a request whose mask covers them, and the
     * version, which a request that leaves the attributes alone does not change.
     */
    static Map<String, String> ofUpdated(boolean masked, Map<String, String> requested,
            StoredSubscription subscription) {
        Map<String, String> attributes = new LinkedHashMap<>();
        if (masked && requested != null) {
            attributes.putAll(requested);
        }
        attributes.put(VERSION, masked ? version(requested) : keptVersion(subscription));
        return attributes;
    }

    private static String keptVersion(StoredSubscription subscription) {
        String version = subscription.hasPushEndpoint() ? subscription.getPushEndpointVersion() : null;
        return version == null ? DEFAULT_VERSION : version;
    }
}
