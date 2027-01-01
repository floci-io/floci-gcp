package io.floci.gcp.services.pubsub;

import io.floci.gcp.core.common.GcpException;

import java.util.Map;
import java.util.regex.Pattern;

/** The Cloud KMS key of a topic. Only its name is kept. floci-gcp encrypts no message and does not look for the key. */
final class TopicKmsKey {

    static final String MASK = "kms_key_name";
    private static final Pattern NAME = Pattern.compile("projects/[^/]+/locations/[A-Za-z0-9-]+"
            + "/keyRings/[A-Za-z0-9_-]{1,63}/cryptoKeys/[A-Za-z0-9_-]{1,63}");

    private TopicKmsKey() {}

    /** {@code topicPath} is where the topic sits in the request, empty for the request body itself. */
    static String fromRest(Map<?, ?> topic, String topicPath) {
        Object name = topic == null ? null : topic.get("kmsKeyName");
        RestMessage.requireNoList(name, "kmsKeyName", topicPath);
        if (name instanceof Map<?, ?>) {
            throw PubSubRestJson.objectOnScalar(topicPath, MASK);
        }
        if (name != null && !(name instanceof String)) {
            throw GcpException.invalidArgument("Invalid value at '" + RestMessage.path(topicPath, MASK)
                    + "' (TYPE_STRING), " + PubSubRestJson.literal(name));
        }
        return (String) name;
    }

    /** Null and empty mean no key and pass. */
    static void requireValid(String name) {
        if (name != null && !name.isEmpty() && !NAME.matcher(name).matches()) {
            throw GcpException.invalidArgument("The provided resource name for a Cloud KMS CryptoKey was invalid. This"
                    + " is expected to be in the form 'projects/[PROJECT_ID]/locations/[LOCATION]/keyRings/[KEY_RING]"
                    + "/cryptoKeys/[KEY]'. Refer to https://cloud.google.com/kms/docs/object-hierarchy#key for more"
                    + " information.");
        }
    }
}
