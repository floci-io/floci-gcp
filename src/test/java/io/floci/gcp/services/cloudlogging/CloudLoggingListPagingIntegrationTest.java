package io.floci.gcp.services.cloudlogging;

import com.google.api.MonitoredResource;
import com.google.logging.v2.ListLogEntriesRequest;
import com.google.logging.v2.ListLogEntriesResponse;
import com.google.logging.v2.LogEntry;
import com.google.logging.v2.LoggingServiceV2Grpc;
import com.google.logging.v2.WriteLogEntriesRequest;
import com.google.protobuf.Timestamp;
import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.json.JsonPath;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * entries.list page size and the order of entries with equal timestamps, over REST and gRPC, as the entries.list
 * reference describes them.
 */
@QuarkusTest
class CloudLoggingListPagingIntegrationTest {
    private static final String PARENT = "projects/test-project";
    private static final String SAME_INSTANT = "2026-11-21T10:00:00Z";

    @TestHTTPResource
    URI endpoint;

    private String log;
    private ManagedChannel channel;
    private LoggingServiceV2Grpc.LoggingServiceV2BlockingStub client;

    @BeforeEach
    void setUp() {
        log = PARENT + "/logs/paging-" + UUID.randomUUID();
        channel = ManagedChannelBuilder.forAddress(endpoint.getHost(), endpoint.getPort()).usePlaintext().build();
        client = LoggingServiceV2Grpc.newBlockingStub(channel).withDeadlineAfter(10, TimeUnit.SECONDS);
    }

    @AfterEach
    void tearDown() throws InterruptedException {
        channel.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
    }

    @Test
    void restListWithoutPageSizeReturnsFiftyEntriesAndANextPageToken() {
        writeRest(51);

        JsonPath first = listRest(Map.of());
        assertEquals(50, first.getList("entries").size());
        String token = first.getString("nextPageToken");
        assertFalse(token == null || token.isEmpty());

        JsonPath second = listRest(Map.of("pageToken", token));
        assertEquals(1, second.getList("entries").size());
        assertNull(second.getString("nextPageToken"));
    }

    @Test
    void restListWithANegativePageSizeIsRejected() {
        writeRest(1);

        given().urlEncodingEnabled(false).contentType("application/json")
                .body(Map.of("resourceNames", List.of(PARENT), "filter", logFilter(), "pageSize", -1))
                .post("/v2/entries:list").then()
                .statusCode(400)
                .body("error.code", equalTo(400))
                .body("error.status", equalTo("INVALID_ARGUMENT"));
    }

    @Test
    void restEntriesWithEqualTimestampsAreReturnedInInsertIdOrder() {
        List<Map<String, Object>> entries = new ArrayList<>();
        for (String insertId : List.of("c", "a", "b")) {
            entries.add(Map.of("insertId", insertId, "timestamp", SAME_INSTANT, "textPayload", insertId));
        }
        given().urlEncodingEnabled(false).contentType("application/json")
                .body(Map.of("logName", log, "resource", Map.of("type", "global"), "entries", entries))
                .post("/v2/entries:write").then().statusCode(200);

        assertEquals(List.of("a", "b", "c"), listRest(Map.of()).getList("entries.insertId"));
    }

    @Test
    void grpcListWithoutPageSizeReturnsFiftyEntriesAndANextPageToken() {
        List<LogEntry> entries = new ArrayList<>();
        for (int i = 0; i < 51; i++) {
            entries.add(LogEntry.newBuilder().setTextPayload("entry-" + i).build());
        }
        writeGrpc(entries);

        ListLogEntriesResponse first = client.listLogEntries(listGrpc().build());
        assertEquals(50, first.getEntriesCount());
        assertFalse(first.getNextPageToken().isEmpty());

        ListLogEntriesResponse second = client.listLogEntries(
                listGrpc().setPageToken(first.getNextPageToken()).build());
        assertEquals(1, second.getEntriesCount());
        assertTrue(second.getNextPageToken().isEmpty());
    }

    @Test
    void grpcListWithANegativePageSizeIsRejected() {
        writeGrpc(List.of(LogEntry.newBuilder().setTextPayload("x").build()));

        StatusRuntimeException error = assertThrows(StatusRuntimeException.class,
                () -> client.listLogEntries(listGrpc().setPageSize(-1).build()));
        assertEquals(Status.Code.INVALID_ARGUMENT, error.getStatus().getCode());
    }

    @Test
    void grpcEntriesWithEqualTimestampsAreReturnedInInsertIdOrder() {
        Timestamp instant = Timestamp.newBuilder().setSeconds(1_795_254_400L).build();
        List<LogEntry> entries = new ArrayList<>();
        for (String insertId : List.of("c", "a", "b")) {
            entries.add(LogEntry.newBuilder().setInsertId(insertId).setTimestamp(instant)
                    .setTextPayload(insertId).build());
        }
        writeGrpc(entries);

        List<String> insertIds = client.listLogEntries(listGrpc().build()).getEntriesList().stream()
                .map(LogEntry::getInsertId).toList();
        assertEquals(List.of("a", "b", "c"), insertIds);
    }

    private String logFilter() {
        return "logName=\"" + log + "\"";
    }

    private void writeRest(int count) {
        List<Map<String, Object>> entries = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            entries.add(Map.of("textPayload", "entry-" + i));
        }
        given().urlEncodingEnabled(false).contentType("application/json")
                .body(Map.of("logName", log, "resource", Map.of("type", "global"), "entries", entries))
                .post("/v2/entries:write").then().statusCode(200);
    }

    private JsonPath listRest(Map<String, Object> extra) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("resourceNames", List.of(PARENT));
        body.put("filter", logFilter());
        body.putAll(extra);
        return given().urlEncodingEnabled(false).contentType("application/json").body(body)
                .post("/v2/entries:list").then().statusCode(200).extract().jsonPath();
    }

    private void writeGrpc(List<LogEntry> entries) {
        client.writeLogEntries(WriteLogEntriesRequest.newBuilder().setLogName(log)
                .setResource(MonitoredResource.newBuilder().setType("global")).addAllEntries(entries).build());
    }

    private ListLogEntriesRequest.Builder listGrpc() {
        return ListLogEntriesRequest.newBuilder().addResourceNames(PARENT).setFilter(logFilter());
    }
}
