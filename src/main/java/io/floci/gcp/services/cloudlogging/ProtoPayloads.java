package io.floci.gcp.services.cloudlogging;

import com.google.cloud.audit.AuditLog;
import com.google.protobuf.Any;
import com.google.protobuf.Descriptors.Descriptor;
import com.google.protobuf.Descriptors.FieldDescriptor;
import com.google.protobuf.InvalidProtocolBufferException;
import com.google.protobuf.Message;
import io.floci.gcp.core.common.GcpException;
import io.floci.gcp.core.common.JacksonConfig;
import io.floci.gcp.core.common.ProtoJson;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

import java.util.Map;

/**
 * Converts {@code LogEntry.proto_payload} and the LogEntry message fields ({@code operation}, {@code http_request},
 * {@code source_location}) between their protobuf form and the proto3 JSON objects stored on
 * {@link io.floci.gcp.services.cloudlogging.model.StoredLogEntry}, so gRPC and REST ingestion store the same value
 * and every reader (list, filters, exports) sees one shape.
 *
 * <p>The LogEntry reference lists the supported payload types, "user-defined types are not supported":
 * {@code google.cloud.audit.AuditLog} and {@code google.appengine.logging.v1.RequestLog}. Only AuditLog is
 * stored; RequestLog has no Java class in the emulator's dependencies.
 */
final class ProtoPayloads {

    static final String AUDIT_LOG_TYPE = "type.googleapis.com/" + AuditLog.getDescriptor().getFullName();

    private static final ObjectMapper JSON = JacksonConfig.jsonMapper();

    private ProtoPayloads() {}

    /** The stored form of a gRPC payload, or null when its type is not stored. */
    static Map<String, Object> fromAny(Any payload) {
        if (!AUDIT_LOG_TYPE.equals(payload.getTypeUrl())) {
            return null;
        }
        try {
            AuditLog.parseFrom(payload.getValue());
            return ProtoJson.printReceivedAsMap(payload);
        } catch (InvalidProtocolBufferException e) {
            throw GcpException.invalidArgument("Invalid protoPayload: " + e.getMessage());
        }
    }

    /** The stored form of a REST payload, or null when its {@code @type} is not stored. */
    static Map<String, Object> fromJson(Object payload) {
        if (!(payload instanceof Map<?, ?> map) || !AUDIT_LOG_TYPE.equals(map.get("@type"))) {
            return null;
        }
        return ProtoJson.printAsMap(ProtoJson.merge(write(map), Any.newBuilder()).build());
    }

    static Any toAny(Object stored) {
        return ProtoJson.merge(write(stored), Any.newBuilder()).build();
    }

    /**
     * The AuditLog field a filter path such as {@code requestMetadata.requestAttributes.time} names, so filters can
     * compare the stored proto3 JSON value by its protobuf type; a map key in the path names the map's value field.
     * Null when the path names no field or leaves the descriptor, as inside a {@code Struct} or an {@code Any},
     * whose contents carry no declared types.
     */
    static FieldDescriptor auditLogField(String[] path) {
        return field(AuditLog.getDescriptor(), path);
    }

    /**
     * The field of {@code root} a filter path names, as {@link #auditLogField} does for AuditLog; for the LogEntry
     * fields {@code httpRequest} ({@code google.logging.type.HttpRequest}) and {@code sourceLocation}
     * ({@code google.logging.v2.LogEntrySourceLocation}).
     */
    static FieldDescriptor field(Descriptor root, String[] path) {
        Descriptor message = root;
        FieldDescriptor field = null;
        for (int index = 0; index < path.length; index++) {
            if (message == null || message.getFile().getPackage().equals("google.protobuf")) {
                return null;
            }
            field = jsonField(message, path[index]);
            if (field == null) {
                return null;
            }
            if (field.isMapField()) {
                if (++index == path.length) {
                    return null;
                }
                field = field.getMessageType().findFieldByName("value");
            }
            message = field.getJavaType() == FieldDescriptor.JavaType.MESSAGE ? field.getMessageType() : null;
        }
        return field;
    }

    private static FieldDescriptor jsonField(Descriptor message, String name) {
        for (FieldDescriptor field : message.getFields()) {
            if (field.getJsonName().equals(name)) {
                return field;
            }
        }
        return null;
    }

    /**
     * The stored form of a gRPC LogEntry message field ({@code operation}, {@code httpRequest},
     * {@code sourceLocation}). A value proto3 JSON cannot represent, such as an {@code httpRequest.latency} outside
     * the Duration range, fails the write with INVALID_ARGUMENT, as the REST write of the same value does.
     */
    static Map<String, Object> fromMessage(String field, Message message) {
        try {
            return ProtoJson.printReceivedAsMap(message);
        } catch (InvalidProtocolBufferException | IllegalArgumentException e) {
            throw GcpException.invalidArgument("Invalid " + field + ": " + e.getMessage());
        }
    }

    /**
     * The stored form of a REST LogEntry message field, or null when the entry has none; a value that does not parse
     * as the field's message fails the write with INVALID_ARGUMENT.
     */
    static Map<String, Object> fromJson(String field, Object value, Message.Builder builder) {
        if (value == null) {
            return null;
        }
        if (!(value instanceof Map<?, ?>)) {
            throw GcpException.invalidArgument("Invalid protobuf JSON: " + field + " must be an object");
        }
        return ProtoJson.printAsMap(parse(value, builder));
    }

    static <T extends Message> T toMessage(Map<String, Object> stored, Message.Builder builder) {
        return parse(stored, builder);
    }

    @SuppressWarnings("unchecked")
    private static <T extends Message> T parse(Object json, Message.Builder builder) {
        return (T) ProtoJson.merge(write(json), builder).build();
    }

    private static String write(Object json) {
        try {
            return JSON.writeValueAsString(json);
        } catch (JacksonException e) {
            throw GcpException.invalidArgument("Invalid protobuf JSON: " + e.getOriginalMessage());
        }
    }
}
