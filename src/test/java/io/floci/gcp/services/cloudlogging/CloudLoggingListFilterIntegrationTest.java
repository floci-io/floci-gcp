package io.floci.gcp.services.cloudlogging;

import com.google.cloud.audit.AuditLog;
import com.google.logging.type.LogSeverity;
import com.google.logging.v2.ListLogEntriesRequest;
import com.google.logging.v2.LogEntry;
import com.google.logging.v2.LogEntryOperation;
import com.google.logging.v2.LoggingServiceV2Grpc;
import com.google.logging.v2.WriteLogEntriesRequest;
import com.google.protobuf.Any;
import com.google.protobuf.InvalidProtocolBufferException;
import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

@QuarkusTest
class CloudLoggingListFilterIntegrationTest {
    private static final String PARENT = "projects/test-project";

    @TestHTTPResource
    URI endpoint;

    private ManagedChannel channel;
    private LoggingServiceV2Grpc.LoggingServiceV2BlockingStub logging;
    private String logId;
    private String auditLogId;

    @BeforeEach
    void setUp() {
        channel = ManagedChannelBuilder.forAddress(endpoint.getHost(), endpoint.getPort()).usePlaintext().build();
        logging = LoggingServiceV2Grpc.newBlockingStub(channel).withDeadlineAfter(10, TimeUnit.SECONDS);
        String id = UUID.randomUUID().toString();
        logId = "app-" + id;
        auditLogId = "cloudaudit.googleapis.com/activity-" + id;
    }

    @AfterEach
    void tearDown() throws InterruptedException {
        channel.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
    }

    @Test
    void auditLogFieldsSelectEntriesOverBothTransports() {
        logging.writeLogEntries(WriteLogEntriesRequest.newBuilder()
                .setLogName(PARENT + "/logs/" + auditLogId.replace("/", "%2F"))
                .addEntries(audit("SetIamPolicy", 10, true))
                .addEntries(audit("GetIamPolicy", 1, false))
                .build());
        writeRest(Map.of("severity", "ERROR", "jsonPayload", Map.of("methodName", "SetIamPolicy")));

        String audits = "log_id(\"" + auditLogId + "\") AND ";
        assertEquals(List.of("SetIamPolicy"),
                methodNames(listGrpc(audits + "protoPayload.methodName=\"SetIamPolicy\"")));
        assertEquals(List.of("SetIamPolicy"), methodNames(listGrpc(audits + "protoPayload.numResponseItems>2")));
        assertEquals(List.of("GetIamPolicy"), methodNames(listGrpc(audits + "NOT operation.first=true")));

        given().urlEncodingEnabled(false).contentType("application/json")
                .body(Map.of("resourceNames", List.of(PARENT),
                        "filter", audits + "(protoPayload.numResponseItems<2 OR operation.producer:compute)"))
                .post("/v2/entries:list")
                .then().statusCode(200)
                .body("entries", hasSize(1))
                .body("entries[0].protoPayload.methodName", equalTo("GetIamPolicy"));
        given().urlEncodingEnabled(false).contentType("application/json")
                .body(Map.of("resourceNames", List.of(PARENT), "filter",
                        "log_id(\"" + logId + "\") AND jsonPayload.methodName=SetIamPolicy AND severity>=ERROR"))
                .post("/v2/entries:list")
                .then().statusCode(200).body("entries", hasSize(1));
    }

    @Test
    void filtersThatCannotBeEvaluatedAreRejectedOverBothTransports() {
        writeRest(Map.of("textPayload", "secret value"));
        String log = "log_id(\"" + logId + "\") AND ";

        StatusRuntimeException error = assertThrows(StatusRuntimeException.class,
                () -> listGrpc(log + "textPayload=~\"secret.*\""));
        assertEquals(Status.Code.INVALID_ARGUMENT, error.getStatus().getCode());

        for (String filter : List.of(log + "sample(insertId, 0.5)", log + "severity=bogus",
                log + "timestamp>=\"yesterday\"")) {
            given().urlEncodingEnabled(false).contentType("application/json")
                    .body(Map.of("resourceNames", List.of(PARENT), "filter", filter))
                    .post("/v2/entries:list")
                    .then().statusCode(400).body("error.status", equalTo("INVALID_ARGUMENT"));
        }
    }

    private static LogEntry audit(String methodName, long items, boolean first) {
        return LogEntry.newBuilder()
                .setSeverity(LogSeverity.NOTICE)
                .setProtoPayload(Any.pack(AuditLog.newBuilder().setServiceName("iam.googleapis.com")
                        .setMethodName(methodName).setNumResponseItems(items).build()))
                .setOperation(LogEntryOperation.newBuilder().setId("op-" + methodName)
                        .setProducer("iam.googleapis.com").setFirst(first))
                .build();
    }

    private void writeRest(Map<String, Object> entry) {
        given().urlEncodingEnabled(false).contentType("application/json")
                .body(Map.of("logName", PARENT + "/logs/" + logId, "entries", List.of(entry)))
                .post("/v2/entries:write")
                .then().statusCode(200);
    }

    private List<LogEntry> listGrpc(String filter) {
        return logging.listLogEntries(ListLogEntriesRequest.newBuilder().addResourceNames(PARENT)
                .setFilter(filter).build()).getEntriesList();
    }

    /** The AuditLog method of each entry, or the payload case of an entry that carries no AuditLog. */
    private static List<String> methodNames(List<LogEntry> entries) {
        return entries.stream().map(entry -> {
            if (!entry.getProtoPayload().is(AuditLog.class)) {
                return entry.getPayloadCase().name();
            }
            try {
                return entry.getProtoPayload().unpack(AuditLog.class).getMethodName();
            } catch (InvalidProtocolBufferException e) {
                throw new AssertionError(e);
            }
        }).toList();
    }
}
