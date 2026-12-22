package io.floci.gcp.services.cloudlogging;

import com.google.api.MonitoredResource;
import com.google.logging.type.HttpRequest;
import com.google.logging.type.LogSeverity;
import com.google.logging.v2.ListLogEntriesRequest;
import com.google.logging.v2.LogEntry;
import com.google.logging.v2.LogEntrySourceLocation;
import com.google.logging.v2.LogSink;
import com.google.logging.v2.LoggingServiceV2Grpc;
import com.google.logging.v2.WriteLogEntriesRequest;
import com.google.protobuf.Duration;
import com.google.pubsub.v1.ReceivedMessage;
import io.floci.gcp.services.gcs.GcsService;
import io.floci.gcp.services.gcs.model.GcsObjectMeta;
import io.floci.gcp.services.pubsub.PubSubService;
import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import io.grpc.Status.Code;
import io.grpc.StatusRuntimeException;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.json.JsonPath;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code LogEntry.httpRequest} and {@code LogEntry.sourceLocation}, as the LogEntry reference documents them
 * (https://cloud.google.com/logging/docs/reference/v2/rest/v2/LogEntry): kept on write over both transports, read
 * back, filtered with the query language's typed comparisons, routed by sinks and counted by log-based metrics.
 */
@QuarkusTest
class CloudLoggingHttpRequestIntegrationTest {
    private static final String PARENT = "projects/test-project";

    @Inject
    GcsService storage;
    @Inject
    PubSubService pubsub;
    @Inject
    CloudLoggingSinkService sinks;
    @Inject
    ObjectMapper json;
    @TestHTTPResource
    URI endpoint;

    private ManagedChannel channel;
    private LoggingServiceV2Grpc.LoggingServiceV2BlockingStub logging;
    private String log;

    @BeforeEach
    void setUp() {
        channel = ManagedChannelBuilder.forAddress(endpoint.getHost(), endpoint.getPort()).usePlaintext().build();
        logging = LoggingServiceV2Grpc.newBlockingStub(channel);
        log = PARENT + "/logs/requests-" + UUID.randomUUID();
    }

    @AfterEach
    void tearDown() throws InterruptedException {
        channel.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
    }

    @Test
    void grpcHttpRequestAndSourceLocationReadBackOverBothTransports() {
        HttpRequest request = HttpRequest.newBuilder()
                .setRequestMethod("POST")
                .setRequestUrl("https://app.example.com/api/login?next=%2F")
                .setRequestSize(1234)
                .setStatus(502)
                .setResponseSize(98765)
                .setUserAgent("curl/8.5.0")
                .setRemoteIp("203.0.113.7")
                .setServerIp("10.0.0.5")
                .setReferer("https://app.example.com/")
                .setLatency(Duration.newBuilder().setSeconds(1).setNanos(500_000_000))
                .setCacheLookup(true)
                .setCacheHit(true)
                .setCacheValidatedWithOriginServer(true)
                .setCacheFillBytes(4096)
                .setProtocol("HTTP/2")
                .build();
        LogEntrySourceLocation source = LogEntrySourceLocation.newBuilder()
                .setFile("app/handlers/login.py").setLine(42).setFunction("handlers.login.post").build();
        writeGrpc(LogEntry.newBuilder().setSeverity(LogSeverity.ERROR).setTextPayload("bad gateway")
                .setHttpRequest(request).setSourceLocation(source).build());

        LogEntry read = listGrpc("").getFirst();
        assertEquals(request, read.getHttpRequest());
        assertEquals(source, read.getSourceLocation());

        // proto3 JSON: int64 fields are strings, int32 a number, the Duration "1.500s".
        JsonPath rest = listRest("");
        assertEquals("POST", rest.getString("entries[0].httpRequest.requestMethod"));
        assertEquals("https://app.example.com/api/login?next=%2F", rest.getString("entries[0].httpRequest.requestUrl"));
        assertEquals("1234", rest.getString("entries[0].httpRequest.requestSize"));
        assertEquals(502, rest.getInt("entries[0].httpRequest.status"));
        assertEquals("98765", rest.getString("entries[0].httpRequest.responseSize"));
        assertEquals("curl/8.5.0", rest.getString("entries[0].httpRequest.userAgent"));
        assertEquals("203.0.113.7", rest.getString("entries[0].httpRequest.remoteIp"));
        assertEquals("10.0.0.5", rest.getString("entries[0].httpRequest.serverIp"));
        assertEquals("https://app.example.com/", rest.getString("entries[0].httpRequest.referer"));
        assertEquals("1.500s", rest.getString("entries[0].httpRequest.latency"));
        assertEquals(true, rest.getBoolean("entries[0].httpRequest.cacheLookup"));
        assertEquals(true, rest.getBoolean("entries[0].httpRequest.cacheHit"));
        assertEquals(true, rest.getBoolean("entries[0].httpRequest.cacheValidatedWithOriginServer"));
        assertEquals("4096", rest.getString("entries[0].httpRequest.cacheFillBytes"));
        assertEquals("HTTP/2", rest.getString("entries[0].httpRequest.protocol"));
        assertEquals("app/handlers/login.py", rest.getString("entries[0].sourceLocation.file"));
        assertEquals("42", rest.getString("entries[0].sourceLocation.line"));
        assertEquals("handlers.login.post", rest.getString("entries[0].sourceLocation.function"));
    }

    @Test
    void restHttpRequestAndSourceLocationReadBackAsTheSameProtoOverGrpc() {
        writeRest(List.of(Map.of("textPayload", "ok",
                "httpRequest", Map.of("requestMethod", "GET", "requestUrl", "https://app.example.com/health",
                        "requestSize", "512", "status", 200, "latency", "0.250s", "remoteIp", "198.51.100.4",
                        "cacheLookup", false, "protocol", "HTTP/1.1"),
                "sourceLocation", Map.of("file", "main.go", "line", "7", "function", "main.health"))));

        LogEntry read = listGrpc("").getFirst();
        assertEquals(HttpRequest.newBuilder().setRequestMethod("GET").setRequestUrl("https://app.example.com/health")
                .setRequestSize(512).setStatus(200).setLatency(Duration.newBuilder().setNanos(250_000_000))
                .setRemoteIp("198.51.100.4").setProtocol("HTTP/1.1").build(), read.getHttpRequest());
        assertEquals(LogEntrySourceLocation.newBuilder().setFile("main.go").setLine(7).setFunction("main.health")
                .build(), read.getSourceLocation());

        JsonPath rest = listRest("");
        assertEquals("512", rest.getString("entries[0].httpRequest.requestSize"));
        assertEquals("0.250s", rest.getString("entries[0].httpRequest.latency"));
        assertEquals("7", rest.getString("entries[0].sourceLocation.line"));
        assertFalse(listRest("").getMap("entries[0]").containsKey("operation"));
    }

    @Test
    void entriesWithoutHttpRequestOrSourceLocationReturnNeither() {
        writeRest(List.of(Map.of("textPayload", "plain")));

        assertFalse(listGrpc("").getFirst().hasHttpRequest());
        assertFalse(listGrpc("").getFirst().hasSourceLocation());
        Map<String, Object> entry = listRest("").getMap("entries[0]");
        assertFalse(entry.containsKey("httpRequest"));
        assertFalse(entry.containsKey("sourceLocation"));
    }

    @Test
    void restHttpRequestAndSourceLocationThatDoNotParseAreRejected() {
        for (Map<String, Object> entry : List.<Map<String, Object>>of(
                Map.of("httpRequest", Map.of("status", "not a number")),
                Map.of("httpRequest", Map.of("latency", "fast")),
                Map.of("httpRequest", "GET /"),
                Map.of("sourceLocation", Map.of("line", "seven")),
                Map.of("sourceLocation", List.of("main.go")))) {
            given().urlEncodingEnabled(false).contentType("application/json")
                    .body(Map.of("logName", log, "entries", List.of(entry)))
                    .post("/v2/entries:write")
                    .then().statusCode(400).body("error.status", equalTo("INVALID_ARGUMENT"));
        }
        assertTrue(listGrpc("").isEmpty());
    }

    /**
     * A Duration's seconds "Must be from -315,576,000,000 to +315,576,000,000 inclusive", and its nanos "must be of
     * the same sign as the seconds field" (google/protobuf/duration.proto); a latency outside that cannot be written, and the
     * call fails as a write with an invalid entry does: "a permanent error such as INVALID_ARGUMENT"
     * (WriteLogEntriesRequest.partial_success, google/logging/v2/logging.proto). The batch is not written.
     */
    @Test
    void grpcHttpRequestLatencyOutsideTheDurationRangeIsRejected() {
        for (Duration latency : List.of(Duration.newBuilder().setSeconds(315_576_000_001L).build(),
                Duration.newBuilder().setSeconds(1).setNanos(-1).build())) {
            StatusRuntimeException rejected = assertThrows(StatusRuntimeException.class, () ->
                    logging.withDeadlineAfter(10, TimeUnit.SECONDS).writeLogEntries(WriteLogEntriesRequest.newBuilder()
                            .setLogName(log)
                            .setResource(MonitoredResource.newBuilder().setType("global"))
                            .addEntries(LogEntry.newBuilder().setTextPayload("valid"))
                            .addEntries(LogEntry.newBuilder().setTextPayload("out of range")
                                    .setHttpRequest(HttpRequest.newBuilder().setLatency(latency)))
                            .build()));
            assertEquals(Code.INVALID_ARGUMENT, rejected.getStatus().getCode());
        }
        assertTrue(listGrpc("").isEmpty());
    }

    /**
     * The query language converts the operand "to the type of the log entry field": int32 and int64 compare as
     * numbers, the Duration by its length ("1s" > "999ms"), strings after NFKC_CF normalization. A field "defined in
     * the LogEntry type" is defaulted: "Comparisons are performed as if the field were present and had its default
     * value" (https://cloud.google.com/logging/docs/view/logging-query-language).
     */
    @Test
    void listFiltersCompareHttpRequestAndSourceLocationFieldsByTheirTypes() {
        writeRest(List.of(
                entry("failed", Map.of("requestMethod", "POST", "requestUrl", "https://app.example.com/api/login",
                        "status", 502, "requestSize", "2048", "latency", "2s", "cacheHit", true,
                        "remoteIp", "203.0.113.7"),
                        Map.of("file", "app/main.py", "line", "120", "function", "login")),
                entry("served", Map.of("requestMethod", "GET", "status", 200, "requestSize", "300",
                        "latency", "0.100s"), null),
                entry("plain", null, null)));

        assertEquals(List.of("failed"), matching("httpRequest.status>=500"));
        assertEquals(List.of("failed"), matching("httpRequest.requestMethod=\"POST\""));
        assertEquals(List.of("failed"), matching("httpRequest.requestMethod=\"post\""));
        assertEquals(List.of("failed"), matching("httpRequest.requestUrl:\"/api/\""));
        assertEquals(List.of("failed"), matching("httpRequest.remoteIp=\"203.0.113.7\""));
        assertEquals(List.of("failed"), matching("httpRequest.requestSize>1000"));
        assertEquals(List.of("failed"), matching("httpRequest.latency>\"1s\""));
        assertEquals(List.of("failed"), matching("httpRequest.latency>=\"1500ms\""));
        assertEquals(List.of("failed"), matching("httpRequest.cacheHit=true"));
        assertEquals(List.of("failed"), matching("sourceLocation.line=120"));
        assertEquals(List.of("failed"), matching("sourceLocation.file:\"main\""));
        assertEquals(List.of("failed"), matching("sourceLocation.function=\"login\""));
        assertEquals(List.of("failed", "served"), matching("httpRequest.status:*"));
        assertEquals(List.of("failed", "served"), matching("httpRequest:*"));
        assertEquals(List.of("failed"), matching("sourceLocation:*"));

        // Defaulted fields: an entry without httpRequest compares as status 0, latency 0s, method "".
        assertEquals(List.of("plain", "served"), matching("httpRequest.status<300"));
        assertEquals(List.of("plain", "served"), matching("httpRequest.latency<\"500ms\""));
        assertEquals(List.of("plain", "served"), matching("httpRequest.cacheHit=false"));
        assertEquals(List.of("plain", "served"), matching("NOT httpRequest.requestMethod=\"POST\""));
        assertEquals(List.of("plain"), matching("httpRequest.requestMethod=\"\""));
        assertEquals(List.of("plain", "served"), matching("sourceLocation.line=0"));

        // A failed conversion fails the comparison; the substring operator applies to strings only.
        assertEquals(List.of(), matching("httpRequest.status=\"bad gateway\""));
        assertEquals(List.of(), matching("httpRequest.latency>\"fast\""));
        assertEquals(List.of(), matching("httpRequest.status:50"));
    }

    @Test
    void listFiltersRejectFieldsTheHttpRequestAndSourceLocationTypesDoNotDefine() {
        for (String filter : List.of("httpRequest.thud=1", "httpRequest.status.code=1", "sourceLocation.column=3",
                "httpRequest=\"GET\"")) {
            given().urlEncodingEnabled(false).contentType("application/json")
                    .body(Map.of("resourceNames", List.of(PARENT), "filter", "logName=\"" + log + "\" AND " + filter))
                    .post("/v2/entries:list")
                    .then().statusCode(400).body("error.status", equalTo("INVALID_ARGUMENT"));
        }
        StatusRuntimeException grpc = assertThrows(StatusRuntimeException.class,
                () -> listGrpc(" AND httpRequest.thud=1"));
        assertEquals(Code.INVALID_ARGUMENT, grpc.getStatus().getCode());
    }

    @Test
    void sinksRouteOnHttpRequestFieldsAndExportBothFields() throws Exception {
        String bucket = "http-export-" + UUID.randomUUID();
        storage.createBucket(bucket, "test-project", endpoint.toString(), Map.of());
        String gcsSink = "http-gcs-" + UUID.randomUUID();
        sinks.createSink(PARENT, LogSink.newBuilder().setName(gcsSink)
                .setDestination("storage.googleapis.com/" + bucket).setFilter("logName=\"" + log + "\" AND httpRequest.status>=500").build(), true);
        String id = "http-pubsub-" + UUID.randomUUID();
        String topic = PARENT + "/topics/" + id;
        String subscription = PARENT + "/subscriptions/" + id;
        pubsub.createTopic(topic);
        pubsub.createSubscription(subscription, topic, 10);
        sinks.createSink(PARENT, LogSink.newBuilder().setName(id).setDestination("pubsub.googleapis.com/" + topic)
                .setFilter("logName=\"" + log + "\" AND httpRequest.requestMethod=\"POST\"").build(), true);
        try {
            writeGrpc(LogEntry.newBuilder().setInsertId("failed")
                    .setHttpRequest(HttpRequest.newBuilder().setRequestMethod("POST").setStatus(503)
                            .setLatency(Duration.newBuilder().setSeconds(3)))
                    .setSourceLocation(LogEntrySourceLocation.newBuilder().setFile("app.js").setLine(9))
                    .build());
            writeGrpc(LogEntry.newBuilder().setInsertId("served")
                    .setHttpRequest(HttpRequest.newBuilder().setRequestMethod("GET").setStatus(200)).build());

            List<GcsObjectMeta> objects = storage.listObjects(bucket);
            assertEquals(1, objects.size());
            JsonNode exported = json.readTree(storage.getObjectData(bucket, objects.getFirst().getName()));
            assertEquals(1, exported.size());
            assertEquals("failed", exported.get(0).path("insertId").asString());
            assertEquals(503, exported.get(0).path("httpRequest").path("status").asInt());
            assertEquals("3s", exported.get(0).path("httpRequest").path("latency").asString());
            assertEquals("app.js", exported.get(0).path("sourceLocation").path("file").asString());
            assertEquals("9", exported.get(0).path("sourceLocation").path("line").asString());

            List<ReceivedMessage> received = pubsub.pull(subscription, 10);
            assertEquals(1, received.size());
            JsonNode published = json.readTree(received.getFirst().getMessage().getData().toStringUtf8());
            assertEquals("failed", published.path("insertId").asString());
            assertEquals("POST", published.path("httpRequest").path("requestMethod").asString());
            assertEquals("app.js", published.path("sourceLocation").path("file").asString());
        } finally {
            sinks.deleteSink(PARENT + "/sinks/" + gcsSink);
            sinks.deleteSink(PARENT + "/sinks/" + id);
            pubsub.deleteSubscription(subscription);
            pubsub.deleteTopic(topic);
        }
    }

    /**
     * "You can extract labels from the LogEntry built-in fields, such as httpRequest.status"
     * (https://cloud.google.com/logging/docs/logs-based-metrics/labels).
     */
    @Test
    void logBasedMetricsFilterOnAndExtractHttpRequestFields() {
        String id = "http_errors_" + UUID.randomUUID().toString().replace("-", "");
        given().contentType("application/json").body(Map.of(
                        "name", id, "filter", "logName=\"" + log + "\" AND httpRequest.status>=500",
                        "metricDescriptor", Map.of("labels", List.of(
                                Map.of("key", "status", "valueType", "INT64"), Map.of("key", "method"))),
                        "labelExtractors", Map.of("status", "EXTRACT(httpRequest.status)",
                                "method", "EXTRACT(httpRequest.requestMethod)")))
                .post("/v2/" + PARENT + "/metrics").then().statusCode(200);
        Instant start = Instant.now().minusSeconds(120);
        try {
            writeRest(List.of(
                    entry("failed", Map.of("requestMethod", "POST", "status", 502), null),
                    entry("served", Map.of("requestMethod", "GET", "status", 200), null)));

            JsonPath series = given()
                    .queryParam("filter", "metric.type=\"logging.googleapis.com/user/" + id + "\"")
                    .queryParam("interval.startTime", start.toString())
                    .queryParam("interval.endTime", Instant.now().plusSeconds(60).toString())
                    .get("/v3/" + PARENT + "/timeSeries").then().statusCode(200).extract().jsonPath();
            assertEquals(1, series.getList("timeSeries").size(), series.prettify());
            assertEquals("502", series.getString("timeSeries[0].metric.labels.status"), series.prettify());
            assertEquals("POST", series.getString("timeSeries[0].metric.labels.method"), series.prettify());
            assertEquals(1L, Long.parseLong(series.getString("timeSeries[0].points[0].value.int64Value")));
        } finally {
            given().delete("/v2/" + PARENT + "/metrics/" + id).then().statusCode(200);
        }
    }

    private static Map<String, Object> entry(String insertId, Map<String, Object> httpRequest,
            Map<String, Object> sourceLocation) {
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("insertId", insertId);
        entry.put("textPayload", insertId);
        if (httpRequest != null) {
            entry.put("httpRequest", httpRequest);
        }
        if (sourceLocation != null) {
            entry.put("sourceLocation", sourceLocation);
        }
        return entry;
    }

    /** The insertIds of the entries the filter matches; writeRest gives them one timestamp, so in insertId order. */
    private List<String> matching(String filter) {
        List<String> ids = listRest(" AND " + filter).getList("entries.insertId", String.class);
        return ids == null ? List.of() : ids;
    }

    private void writeGrpc(LogEntry entry) {
        logging.withDeadlineAfter(10, TimeUnit.SECONDS).writeLogEntries(WriteLogEntriesRequest.newBuilder()
                .setLogName(log)
                .setResource(MonitoredResource.newBuilder().setType("global"))
                .addEntries(entry).build());
    }

    private void writeRest(List<Map<String, Object>> entries) {
        String timestamp = Instant.now().toString();
        List<Map<String, Object>> timed = entries.stream().map(entry -> {
            Map<String, Object> copy = new LinkedHashMap<>(entry);
            copy.putIfAbsent("timestamp", timestamp);
            return copy;
        }).toList();
        given().urlEncodingEnabled(false).contentType("application/json")
                .body(Map.of("logName", log, "resource", Map.of("type", "global"), "entries", timed))
                .post("/v2/entries:write").then().statusCode(200);
    }

    private List<LogEntry> listGrpc(String filter) {
        return logging.withDeadlineAfter(10, TimeUnit.SECONDS).listLogEntries(ListLogEntriesRequest.newBuilder()
                .addResourceNames(PARENT).setFilter("logName=\"" + log + "\"" + filter).build()).getEntriesList();
    }

    private JsonPath listRest(String filter) {
        return given().urlEncodingEnabled(false).contentType("application/json")
                .body(Map.of("resourceNames", List.of(PARENT), "filter", "logName=\"" + log + "\"" + filter))
                .post("/v2/entries:list")
                .then().statusCode(200).extract().jsonPath();
    }
}
