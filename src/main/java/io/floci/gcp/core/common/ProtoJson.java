package io.floci.gcp.core.common;

import com.google.api.serviceusage.v1beta1.ServiceIdentity;
import com.google.cloud.audit.AuditLog;
import com.google.cloud.ftp.v1.Server;
import com.google.cloud.ftp.v1.User;
import com.google.cloud.kms.v1.LocationMetadata;
import com.google.cloud.run.v2.Execution;
import com.google.cloud.run.v2.Instance;
import com.google.cloud.run.v2.Job;
import com.google.cloud.run.v2.WorkerPool;
import com.google.devtools.artifactregistry.v1.Repository;
import com.google.iam.v1.logging.AuditData;
import com.google.longrunning.ListOperationsResponse;
import com.google.longrunning.Operation;
import com.google.monitoring.v3.CreateTimeSeriesSummary;
import com.google.protobuf.Empty;
import com.google.protobuf.InvalidProtocolBufferException;
import com.google.protobuf.Message;
import com.google.protobuf.MessageOrBuilder;
import com.google.protobuf.util.JsonFormat;
import io.floci.core.json.CoreJackson;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.util.Map;

/**
 * Shared proto3 JSON parsing/printing for REST APIs backed by Google protobuf
 * contracts. The type registry keeps packed Any responses readable to GAPIC
 * HTTP/JSON clients.
 */
public final class ProtoJson {

    private static final JsonFormat.TypeRegistry TYPE_REGISTRY = JsonFormat.TypeRegistry.newBuilder()
            .add(Operation.getDescriptor())
            .add(ListOperationsResponse.getDescriptor())
            .add(Empty.getDescriptor())
            .add(com.google.cloud.run.v2.Service.getDescriptor())
            .add(com.google.cloud.run.v2.Revision.getDescriptor())
            .add(Job.getDescriptor())
            .add(Execution.getDescriptor())
            .add(WorkerPool.getDescriptor())
            .add(Instance.getDescriptor())
            .add(com.google.cloud.functions.v2.Function.getDescriptor())
            .add(com.google.cloud.functions.v2.OperationMetadata.getDescriptor())
            // Cloud Functions' LocationMetadata shares its simple name with the imported KMS one.
            .add(com.google.cloud.functions.v2.LocationMetadata.getDescriptor())
            .add(LocationMetadata.getDescriptor())
            .add(com.google.cloud.eventarc.v1.Trigger.getDescriptor())
            .add(com.google.cloud.eventarc.v1.OperationMetadata.getDescriptor())
            .add(Server.getDescriptor())
            .add(User.getDescriptor())
            .add(com.google.cloud.ftp.v1.OperationMetadata.getDescriptor())
            .add(Repository.getDescriptor())
            .add(com.google.devtools.artifactregistry.v1.OperationMetadata.getDescriptor())
            .add(com.google.api.serviceusage.v1.Service.getDescriptor())
            .add(com.google.api.serviceusage.v1.EnableServiceResponse.getDescriptor())
            .add(com.google.api.serviceusage.v1.DisableServiceResponse.getDescriptor())
            .add(com.google.api.serviceusage.v1.BatchEnableServicesResponse.getDescriptor())
            .add(com.google.api.serviceusage.v1.OperationMetadata.getDescriptor())
            .add(ServiceIdentity.getDescriptor())
            .add(CreateTimeSeriesSummary.getDescriptor())
            // Cloud Logging stores audit log payloads; IAM and Cloud Storage audit entries carry AuditData.
            .add(AuditLog.getDescriptor())
            .add(AuditData.getDescriptor())
            .build();

    private static final JsonFormat.Printer PRINTER = JsonFormat.printer()
            .usingTypeRegistry(TYPE_REGISTRY)
            .omittingInsignificantWhitespace();

    private static final JsonFormat.Parser PARSER = JsonFormat.parser()
            .usingTypeRegistry(TYPE_REGISTRY)
            .ignoringUnknownFields();

    private static final ObjectMapper MAPPER = CoreJackson.jsonMapper();

    private ProtoJson() {}

    public static String print(MessageOrBuilder message) {
        try {
            return PRINTER.print(message);
        } catch (InvalidProtocolBufferException e) {
            throw GcpException.internal("Failed to serialize protobuf JSON: " + e.getMessage());
        }
    }

    /** The proto3 JSON form as a map, for embedding a message in a response built without protobuf. */
    public static Map<String, Object> printAsMap(MessageOrBuilder message) {
        return readMap(print(message));
    }

    /**
     * {@link #printAsMap} for a message the caller sent, whose nested {@code Any} values may not resolve or parse;
     * the caller of this method reports that as a client error.
     */
    public static Map<String, Object> printReceivedAsMap(MessageOrBuilder message)
            throws InvalidProtocolBufferException {
        return readMap(PRINTER.print(message));
    }

    private static Map<String, Object> readMap(String json) {
        try {
            return MAPPER.readValue(json, new TypeReference<>() {});
        } catch (JacksonException e) {
            throw GcpException.internal("Failed to read protobuf JSON: " + e.getMessage());
        }
    }

    public static <B extends Message.Builder> B merge(String json, B builder) {
        if (json == null || json.isBlank()) {
            return builder;
        }
        try {
            PARSER.merge(json, builder);
            return builder;
        } catch (InvalidProtocolBufferException e) {
            throw GcpException.invalidArgument("Invalid protobuf JSON: " + e.getMessage());
        }
    }
}
