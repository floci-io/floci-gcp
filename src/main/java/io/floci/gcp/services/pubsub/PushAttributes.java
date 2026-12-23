package io.floci.gcp.services.pubsub;

import com.google.pubsub.v1.PushConfig;
import io.floci.gcp.core.common.GcpException;
import io.floci.gcp.services.pubsub.model.StoredSubscription;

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

    /** The attributes of a REST push config at {@code pushConfigPath}, null when it has none. */
    static Map<String, String> fromJson(Object raw, String pushConfigPath) {
        return JsonStringMap.read(raw, pushConfigPath, "attributes", PushConfig.getDescriptor());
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
