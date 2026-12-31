package io.floci.gcp.services.pubsub;

import com.google.protobuf.Descriptors.FieldDescriptor;
import io.floci.gcp.core.common.GcpException;

import java.util.List;
import java.util.Map;

/**
 * Reads a message field from a REST body the way Pub/Sub's JSON front end does, with its error texts. The parent path
 * is the proto path of the message that has the field, and empty for the request itself.
 */
final class RestMessage {

    private RestMessage() {}

    /** Returns the fields of a value that is not null. The name is the one that the body uses. */
    static Map<?, ?> fields(Object value, String name, String parentPath, FieldDescriptor field) {
        requireNoList(value, name, parentPath);
        if (value instanceof Map<?, ?> fields) {
            return fields;
        }
        throw GcpException.invalidArgument("Invalid value at '" + path(parentPath, field.getName())
                + "' (type.googleapis.com/" + field.getMessageType().getFullName() + "), "
                + (value instanceof String ? "\"" + value + "\"" : String.valueOf(value)));
    }

    static void requireNoList(Object value, String name, String parentPath) {
        if (value instanceof List<?>) {
            throw GcpException.invalidArgument("Invalid JSON payload received. Unknown name \"" + name + "\""
                    + (parentPath.isEmpty() ? "" : " at '" + parentPath + "'")
                    + ": Proto field is not repeating, cannot start list.");
        }
    }

    static GcpException unknownName(Object name, String messagePath) {
        return GcpException.invalidArgument("Invalid JSON payload received. Unknown name \"" + name + "\" at '"
                + messagePath + "': Cannot find field.");
    }

    static String path(String parentPath, String protoName) {
        return parentPath.isEmpty() ? protoName : parentPath + "." + protoName;
    }
}
