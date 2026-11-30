package io.floci.gcp.services.gcs;

import io.floci.gcp.core.common.GcpException;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Custom metadata rules shared by the JSON upload, patch and update paths. The object resource types
 * {@code metadata} as an object whose values are strings, so a number, boolean, object or array value
 * is refused rather than stored in some converted form.
 */
final class GcsUserMetadata {

    private GcsUserMetadata() {
    }

    /** The {@code metadata} of a JSON object resource with null values dropped, or null when absent. */
    static Map<String, String> fromResource(Map<?, ?> resource) {
        Object value = resource.get("metadata");
        if (value == null) {
            return null;
        }
        if (!(value instanceof Map<?, ?> entries)) {
            throw GcpException.invalidArgument("metadata must be an object with string values");
        }
        Map<String, String> userMetadata = new LinkedHashMap<>();
        entries.forEach((key, entryValue) -> {
            if (entryValue != null) {
                userMetadata.put(String.valueOf(key), requireString(key, entryValue));
            }
        });
        return userMetadata;
    }

    static String requireString(Object key, Object value) {
        if (!(value instanceof String stringValue)) {
            throw GcpException.invalidArgument("metadata value for key " + key + " must be a string");
        }
        return stringValue;
    }
}
