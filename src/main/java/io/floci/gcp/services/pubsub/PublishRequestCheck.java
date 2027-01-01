package io.floci.gcp.services.pubsub;

import com.google.pubsub.v1.PubsubMessage;
import io.floci.gcp.core.common.GcpException;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * The checks Pub/Sub runs on a Publish request before it stores a message. The first message that
 * fails names the error, and the request stores nothing.
 */
final class PublishRequestCheck {

    private static final int MAX_MESSAGES = 1000;
    private static final int MAX_ATTRIBUTES = 100;
    private static final int MAX_ATTRIBUTE_KEY_BYTES = 256;
    private static final int MAX_ATTRIBUTE_VALUE_BYTES = 1024;
    private static final int MAX_ORDERING_KEY_BYTES = 1024;
    private static final String RESERVED_KEY_PREFIX = "goog";
    // The keys under the reserved prefix that Pub/Sub takes from a publisher, in lower case.
    private static final Set<String> CLIENT_KEYS = Set.of(
            "googclient_traceparent",
            "googclient_tracestate",
            "googclient_opentelemetryspancontext",
            "googclient_opencensustagcontextkey",
            "googclient_opencensustracecontextkey",
            PubSubSchemaService.NAME_ATTRIBUTE,
            PubSubSchemaService.ENCODING_ATTRIBUTE,
            PubSubSchemaService.REVISION_ATTRIBUTE);
    private static final String QUOTAS = " Refer to https://cloud.google.com/pubsub/quotas for more information.";

    private PublishRequestCheck() {
    }

    static void check(List<PubsubMessage> messages) {
        if (messages.isEmpty()) {
            throw GcpException.invalidArgument("The value for message_count is too small. You passed 0"
                    + " in the request, but the minimum value is 1.");
        }
        if (messages.size() > MAX_MESSAGES) {
            throw GcpException.invalidArgument("The value for message_count is too large. You passed "
                    + messages.size() + " in the request, but the maximum value is " + MAX_MESSAGES + ".");
        }
        for (PubsubMessage message : messages) {
            check(message);
        }
    }

    private static void check(PubsubMessage message) {
        int orderingKeyBytes = utf8Length(message.getOrderingKey());
        if (orderingKeyBytes > MAX_ORDERING_KEY_BYTES) {
            // Pub/Sub counts bytes and calls them characters.
            throw GcpException.invalidArgument("An ordering key in the request is too long. The length is "
                    + orderingKeyBytes + " characters, but the maximum allowed is " + MAX_ORDERING_KEY_BYTES
                    + "." + QUOTAS);
        }
        if (message.getData().isEmpty() && message.getAttributesCount() == 0) {
            throw GcpException.invalidArgument("One or more messages in the publish request is empty. Each"
                    + " message must contain either non-empty data, or at least one attribute.");
        }
        if (message.getAttributesCount() > MAX_ATTRIBUTES) {
            throw GcpException.invalidArgument("There are too many attributes in the request. The request"
                    + " contains " + message.getAttributesCount() + " attributes, but the maximum allowed is "
                    + MAX_ATTRIBUTES + "." + QUOTAS);
        }
        for (Map.Entry<String, String> attribute : message.getAttributesMap().entrySet()) {
            check(attribute.getKey(), attribute.getValue());
        }
    }

    private static void check(String key, String value) {
        if (key.isEmpty() || isReserved(key)) {
            throw GcpException.invalidArgument("The request contains an attribute key that is not valid (key="
                    + key + "). Attribute keys must be non-empty and must not begin with '" + RESERVED_KEY_PREFIX
                    + "' (case-insensitive).");
        }
        int keyBytes = utf8Length(key);
        if (keyBytes > MAX_ATTRIBUTE_KEY_BYTES) {
            throw GcpException.invalidArgument("The attribute \"" + key + "\" in the request has a key that is"
                    + " too large. The size is " + keyBytes + " bytes, but the maximum allowed is "
                    + MAX_ATTRIBUTE_KEY_BYTES + "." + QUOTAS);
        }
        int valueBytes = utf8Length(value);
        if (valueBytes > MAX_ATTRIBUTE_VALUE_BYTES) {
            throw GcpException.invalidArgument("The attribute \"" + key + "\" in the request has a value that"
                    + " is too large. The size is " + valueBytes + " bytes, but the maximum allowed is "
                    + MAX_ATTRIBUTE_VALUE_BYTES + "." + QUOTAS);
        }
    }

    private static boolean isReserved(String key) {
        String lowerCase = key.toLowerCase(Locale.ROOT);
        return lowerCase.startsWith(RESERVED_KEY_PREFIX) && !CLIENT_KEYS.contains(lowerCase);
    }

    private static int utf8Length(String text) {
        return text.getBytes(StandardCharsets.UTF_8).length;
    }
}
