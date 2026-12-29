package io.floci.gcp.services.pubsub;

import com.google.protobuf.Empty;
import com.google.protobuf.Timestamp;
import com.google.pubsub.v1.CommitSchemaRequest;
import com.google.pubsub.v1.CreateSchemaRequest;
import com.google.pubsub.v1.DeleteSchemaRequest;
import com.google.pubsub.v1.DeleteSchemaRevisionRequest;
import com.google.pubsub.v1.Encoding;
import com.google.pubsub.v1.GetSchemaRequest;
import com.google.pubsub.v1.ListSchemaRevisionsRequest;
import com.google.pubsub.v1.ListSchemaRevisionsResponse;
import com.google.pubsub.v1.ListSchemasRequest;
import com.google.pubsub.v1.ListSchemasResponse;
import com.google.pubsub.v1.RollbackSchemaRequest;
import com.google.pubsub.v1.Schema;
import com.google.pubsub.v1.SchemaServiceGrpc;
import com.google.pubsub.v1.SchemaView;
import com.google.pubsub.v1.ValidateMessageRequest;
import com.google.pubsub.v1.ValidateMessageResponse;
import com.google.pubsub.v1.ValidateSchemaRequest;
import com.google.pubsub.v1.ValidateSchemaResponse;
import io.floci.gcp.core.common.GcpException;
import io.floci.gcp.core.common.GcpGrpcController;
import io.floci.gcp.core.common.PageToken;
import io.floci.gcp.services.pubsub.PubSubSchemaService.Revision;
import io.grpc.stub.StreamObserver;
import org.jboss.logging.Logger;

import java.time.Instant;
import java.util.function.Supplier;

public class PubSubSchemaController extends SchemaServiceGrpc.SchemaServiceImplBase {

    private static final Logger LOG = Logger.getLogger(PubSubSchemaController.class);

    private final PubSubSchemaService service;

    PubSubSchemaController(PubSubSchemaService service) {
        this.service = service;
    }

    @Override
    public void createSchema(CreateSchemaRequest request, StreamObserver<Schema> responseObserver) {
        respond("createSchema", responseObserver, () -> schema(service.create(request.getParent(),
                request.getSchemaId(), type(request.getSchema()), request.getSchema().getDefinition()), true));
    }

    @Override
    public void getSchema(GetSchemaRequest request, StreamObserver<Schema> responseObserver) {
        respond("getSchema", responseObserver,
                () -> schema(service.get(request.getName()), request.getView() != SchemaView.BASIC));
    }

    @Override
    public void listSchemas(ListSchemasRequest request, StreamObserver<ListSchemasResponse> responseObserver) {
        respond("listSchemas", responseObserver, () -> {
            PageToken.Page<Revision> page = PageToken.paginate(
                    service.list(request.getParent()),
                    request.getPageSize(), request.getPageToken());
            ListSchemasResponse.Builder response = ListSchemasResponse.newBuilder();
            for (Revision revision : page.items()) {
                response.addSchemas(schema(revision, request.getView() == SchemaView.FULL));
            }
            if (page.nextPageToken() != null) {
                response.setNextPageToken(page.nextPageToken());
            }
            return response.build();
        });
    }

    @Override
    public void listSchemaRevisions(ListSchemaRevisionsRequest request,
            StreamObserver<ListSchemaRevisionsResponse> responseObserver) {
        respond("listSchemaRevisions", responseObserver, () -> {
            PageToken.Page<Revision> page = PageToken.paginate(service.listRevisions(request.getName()),
                    request.getPageSize(), request.getPageToken());
            ListSchemaRevisionsResponse.Builder response = ListSchemaRevisionsResponse.newBuilder();
            for (Revision revision : page.items()) {
                response.addSchemas(schema(revision, request.getView() == SchemaView.FULL));
            }
            if (page.nextPageToken() != null) {
                response.setNextPageToken(page.nextPageToken());
            }
            return response.build();
        });
    }

    @Override
    public void commitSchema(CommitSchemaRequest request, StreamObserver<Schema> responseObserver) {
        respond("commitSchema", responseObserver, () -> schema(service.commit(request.getName(),
                request.getSchema().getName(), type(request.getSchema()), request.getSchema().getDefinition()),
                true));
    }

    @Override
    public void rollbackSchema(RollbackSchemaRequest request, StreamObserver<Schema> responseObserver) {
        respond("rollbackSchema", responseObserver,
                () -> schema(service.rollback(request.getName(), request.getRevisionId()), true));
    }

    @Override
    public void deleteSchemaRevision(DeleteSchemaRevisionRequest request, StreamObserver<Schema> responseObserver) {
        respond("deleteSchemaRevision", responseObserver,
                () -> schema(service.deleteRevision(request.getName()), false));
    }

    @Override
    public void deleteSchema(DeleteSchemaRequest request, StreamObserver<Empty> responseObserver) {
        respond("deleteSchema", responseObserver, () -> {
            service.delete(request.getName());
            return Empty.getDefaultInstance();
        });
    }

    @Override
    public void validateSchema(ValidateSchemaRequest request,
            StreamObserver<ValidateSchemaResponse> responseObserver) {
        respond("validateSchema", responseObserver, () -> {
            service.validateSchema(request.getParent(), type(request.getSchema()),
                    request.getSchema().getDefinition());
            return ValidateSchemaResponse.getDefaultInstance();
        });
    }

    @Override
    public void validateMessage(ValidateMessageRequest request,
            StreamObserver<ValidateMessageResponse> responseObserver) {
        respond("validateMessage", responseObserver, () -> {
            service.validateMessage(request.getParent(), request.getName(),
                    request.hasSchema() ? type(request.getSchema()) : null,
                    request.getSchema().getDefinition(), encoding(request.getEncoding()),
                    request.getMessage().toByteArray());
            return ValidateMessageResponse.getDefaultInstance();
        });
    }

    private static <T> void respond(String method, StreamObserver<T> responseObserver, Supplier<T> call) {
        GcpGrpcController.respondBlocking(responseObserver, () -> {
            try {
                return call.get();
            } catch (GcpException e) {
                LOG.warnf("%s failed: %s", method, e.getMessage());
                throw e;
            }
        });
    }

    private static String type(Schema schema) {
        return schema.getType() == Schema.Type.UNRECOGNIZED
                ? PubSubSchemaService.TYPE_UNSPECIFIED : schema.getType().name();
    }

    private static AvroMessages.Encoding encoding(Encoding encoding) {
        return switch (encoding) {
            case JSON -> AvroMessages.Encoding.JSON;
            case BINARY -> AvroMessages.Encoding.BINARY;
            default -> null;
        };
    }

    private static Schema schema(Revision revision, boolean withDefinition) {
        Instant created = Instant.parse(revision.createTime());
        Schema.Builder schema = Schema.newBuilder()
                .setName(revision.name())
                .setType(Schema.Type.valueOf(revision.type()))
                .setRevisionId(revision.revisionId())
                .setRevisionCreateTime(Timestamp.newBuilder()
                        .setSeconds(created.getEpochSecond()).setNanos(created.getNano()));
        if (withDefinition) {
            schema.setDefinition(revision.definition());
        }
        return schema.build();
    }
}
