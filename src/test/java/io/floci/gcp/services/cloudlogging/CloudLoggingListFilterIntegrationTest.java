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
import java.util.Set;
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

    /**
     * Writes accept a timestamp, a severity and a log name that the filter cannot convert. Such a comparison fails,
     * "If an attempted conversion fails, then the comparison fails"
     * (https://cloud.google.com/logging/docs/view/logging-query-language), so the entry is left out and the rest of
     * the list is answered.
     */
    @Test
    void storedValuesThatFailConversionDoNotMatchOverBothTransports() {
        writeRest(Map.of("textPayload", "bad-time", "severity", "INFO", "timestamp", "yesterday"));
        writeRest(Map.of("textPayload", "bad-severity", "severity", "bogus", "timestamp", "2026-06-01T00:00:00Z"));
        writeRest(Map.of("textPayload", "valid", "severity", "WARNING", "timestamp", "2026-06-01T00:00:00Z"));
        write(PARENT + "/logs/" + logId + "-app%2", Map.of("textPayload", "incomplete-escape"));
        write(PARENT + "/logs/" + logId + "-app%zz", Map.of("textPayload", "invalid-escape"));
        String log = "log_id(\"" + logId + "\") AND ";

        assertEquals(List.of("valid"), textPayloads(listGrpc(log + "severity>=WARNING")));
        // Both carry one timestamp and a generated insertId, which orders them: compared without order.
        assertEquals(Set.of("bad-severity", "valid"),
                Set.copyOf(listRest(log + "timestamp>=\"2026-01-01T00:00:00Z\"")));
        assertEquals(List.of(), textPayloads(listGrpc("log_id(\"other-" + logId + "\")")));
        assertEquals(List.of(), listRest("log_id(\"other-" + logId + "\")"));
    }

    /**
     * The Python client's {@code list_entries()} adds {@code timestamp>="...+0000"} to a filter that has no
     * timestamp, an offset without its colon.
     */
    @Test
    void timestampOperandsWithAnOffsetWithoutItsColonAreReadOverBothTransports() {
        writeRest(Map.of("textPayload", "older", "timestamp", "2026-06-01T00:00:00Z"));
        writeRest(Map.of("textPayload", "newer", "timestamp", "2026-06-02T00:00:00Z"));
        String log = "log_id(\"" + logId + "\") AND ";

        String pythonDefault = log + "timestamp>=\"2026-06-01T12:00:00.000000+0000\"";
        assertEquals(List.of("newer"), textPayloads(listGrpc(pythonDefault)));
        assertEquals(List.of("newer"), listRest(pythonDefault));
        assertEquals(List.of("older"), listRest(log + "timestamp<\"2026-06-01T20:00:00-0400\""));
    }

    /**
     * "[LOG_ID] must be URL-encoded within logName"
     * (https://cloud.google.com/logging/docs/reference/v2/rest/v2/LogEntry): URL encoding, unlike form encoding,
     * reads a literal plus sign as a plus sign, as it reads {@code %2B}, and never as a space.
     */
    @Test
    void logIdKeepsLiteralPlusSignsOverBothTransports() {
        write(PARENT + "/logs/" + logId + "-a+b", Map.of("textPayload", "literal"));
        write(PARENT + "/logs/" + logId + "-a%2Bb", Map.of("textPayload", "encoded"));

        assertEquals(List.of("literal", "encoded"), textPayloads(listGrpc("log_id(\"" + logId + "-a+b\")")));
        assertEquals(List.of("literal", "encoded"), listRest("log_id(\"" + logId + "-a+b\")"));
        assertEquals(List.of(), textPayloads(listGrpc("log_id(\"" + logId + "-a b\")")));
    }

    private static List<String> textPayloads(List<LogEntry> entries) {
        return entries.stream().map(LogEntry::getTextPayload).toList();
    }

    /** The text payloads of the entries REST lists for the filter. */
    private static List<String> listRest(String filter) {
        List<String> payloads = given().urlEncodingEnabled(false).contentType("application/json")
                .body(Map.of("resourceNames", List.of(PARENT), "filter", filter))
                .post("/v2/entries:list")
                .then().statusCode(200).extract().jsonPath().getList("entries.textPayload", String.class);
        return payloads == null ? List.of() : payloads;
    }

    private static void write(String logName, Map<String, Object> entry) {
        given().urlEncodingEnabled(false).contentType("application/json")
                .body(Map.of("logName", logName, "entries", List.of(entry)))
                .post("/v2/entries:write")
                .then().statusCode(200);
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
