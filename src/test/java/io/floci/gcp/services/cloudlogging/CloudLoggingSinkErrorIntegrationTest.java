package io.floci.gcp.services.cloudlogging;

import com.google.api.MonitoredResource;
import com.google.logging.v2.LogEntry;
import com.google.logging.v2.LoggingServiceV2Grpc;
import com.google.logging.v2.WriteLogEntriesRequest;
import io.floci.gcp.core.common.ProjectNumbers;
import io.floci.gcp.services.pubsub.PubSubService;
import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.json.JsonPath;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
class CloudLoggingSinkErrorIntegrationTest {

    @Inject
    PubSubService pubsub;
    @TestHTTPResource
    URI endpoint;

    @Test
    void aSinkToAMissingTopicWritesASinkErrorEntry() {
        String project = "sink-error-" + UUID.randomUUID().toString().substring(0, 8);
        String parent = "projects/" + project;
        String destination = "pubsub.googleapis.com/projects/" + project + "/topics/missing";
        String log = parent + "/logs/app";
        given().urlEncodingEnabled(false).contentType("application/json")
                .body(Map.of("name", "to-missing", "destination", destination, "filter", "logName=\"" + log + "\""))
                .when().post("/v2/" + parent + "/sinks?uniqueWriterIdentity=true").then().statusCode(200);
        given().urlEncodingEnabled(false).contentType("application/json")
                .body(Map.of("logName", log, "entries", List.of(Map.of("textPayload", "x"))))
                .when().post("/v2/entries:write").then().statusCode(200);

        JsonPath listed = given().urlEncodingEnabled(false).contentType("application/json")
                .body(Map.of("resourceNames", List.of(parent),
                        "filter", "logName=\"" + parent + "/logs/logging.googleapis.com%2Fsink_error\""))
                .when().post("/v2/entries:list").then().statusCode(200).extract().jsonPath();
        assertEquals(1, listed.getList("entries").size());
        JsonPath entry = listed.setRootPath("entries[0]");
        assertEquals("ERROR", entry.getString("severity"));
        assertEquals("logging_sink", entry.getString("resource.type"));
        assertEquals(Map.of("destination", destination, "name", "to-missing", "project_id", project),
                entry.getMap("resource.labels"));
        assertEquals(Map.of("activity_type_name", "LoggingSinkConfigErrorV2", "destination", destination,
                "error_code", "topic_not_found", "error_detail", "", "sink_id", "to-missing"), entry.getMap("labels"));
        assertEquals("Cloud Logging sink configuration error in " + project + ", sink to-missing: topic_not_found ()",
                entry.getString("textPayload"));
    }

    @Test
    void aGrpcWriteRecordsOnlyTheSinkWhoseTopicIsMissing() {
        String project = "sink-error-" + UUID.randomUUID().toString().substring(0, 8);
        String parent = "projects/" + project;
        String log = parent + "/logs/app";
        String existing = parent + "/topics/present";
        pubsub.createTopic(existing);
        createSink(parent, "delivered", "pubsub.googleapis.com/" + existing, log);
        createSink(parent, "broken", "pubsub.googleapis.com/" + parent + "/topics/absent", log);
        ManagedChannel channel = ManagedChannelBuilder.forAddress(endpoint.getHost(), endpoint.getPort())
                .usePlaintext().build();
        try {
            LoggingServiceV2Grpc.newBlockingStub(channel).withDeadlineAfter(10, TimeUnit.SECONDS)
                    .writeLogEntries(WriteLogEntriesRequest.newBuilder().setLogName(log)
                            .setResource(MonitoredResource.newBuilder().setType("global"))
                            .addEntries(LogEntry.newBuilder().setTextPayload("x"))
                            .build());
        } finally {
            channel.shutdownNow();
        }

        JsonPath listed = given().urlEncodingEnabled(false).contentType("application/json")
                .body(Map.of("resourceNames", List.of(parent),
                        "filter", "logName=\"" + parent + "/logs/logging.googleapis.com%2Fsink_error\""))
                .when().post("/v2/entries:list").then().statusCode(200).extract().jsonPath();
        assertEquals(List.of("broken"), listed.getList("entries.labels.sink_id"));
        assertEquals(1, given().urlEncodingEnabled(false).contentType("application/json")
                .body(Map.of("resourceNames", List.of(parent), "filter", "logName=\"" + log + "\""))
                .when().post("/v2/entries:list").then().statusCode(200).extract().jsonPath()
                .getList("entries").size());
    }

    @Test
    void aSinkCreatedUnderTheProjectNumberWritesItsEntryUnderTheProjectId() {
        String id = "sink-error-" + UUID.randomUUID().toString().substring(0, 8);
        String number = "projects/" + ProjectNumbers.of("test-project");
        String log = "projects/test-project/logs/" + id;
        String destination = "pubsub.googleapis.com/projects/test-project/topics/" + id;
        createSink(number, id, destination, log);
        try {
            given().urlEncodingEnabled(false).contentType("application/json")
                    .body(Map.of("logName", log, "entries", List.of(Map.of("textPayload", "x"))))
                    .when().post("/v2/entries:write").then().statusCode(200);

            JsonPath listed = given().urlEncodingEnabled(false).contentType("application/json")
                    .body(Map.of("resourceNames", List.of("projects/test-project"),
                            "filter", "logName=\"projects/test-project/logs/logging.googleapis.com%2Fsink_error\""
                                    + " AND labels.sink_id=\"" + id + "\""))
                    .when().post("/v2/entries:list").then().statusCode(200).extract().jsonPath();
            assertEquals(1, listed.getList("entries").size());
            JsonPath entry = listed.setRootPath("entries[0]");
            assertEquals("test-project", entry.getString("resource.labels.project_id"));
            assertEquals("Cloud Logging sink configuration error in test-project, sink " + id + ": topic_not_found ()",
                    entry.getString("textPayload"));
        } finally {
            given().urlEncodingEnabled(false).when().delete("/v2/" + number + "/sinks/" + id)
                    .then().statusCode(200);
        }
    }

    @Test
    void aSinkErrorEntryIsNotRoutedAgain() {
        String project = "sink-error-" + UUID.randomUUID().toString().substring(0, 8);
        String parent = "projects/" + project;
        String errorLog = parent + "/logs/logging.googleapis.com%2Fsink_error";
        String topic = parent + "/topics/errors";
        String subscription = parent + "/subscriptions/errors";
        pubsub.createTopic(topic);
        pubsub.createSubscription(subscription, topic, 10);
        given().urlEncodingEnabled(false).contentType("application/json")
                .body(Map.of("name", "catch-all", "destination", "pubsub.googleapis.com/" + parent + "/topics/absent",
                        "filter", "NOT logName:\"cloudaudit.googleapis.com\""))
                .when().post("/v2/" + parent + "/sinks?uniqueWriterIdentity=true").then().statusCode(200);
        createSink(parent, "errors", "pubsub.googleapis.com/" + topic, errorLog);

        given().urlEncodingEnabled(false).contentType("application/json")
                .body(Map.of("logName", parent + "/logs/app", "entries", List.of(Map.of("textPayload", "x"))))
                .when().post("/v2/entries:write").then().statusCode(200);

        assertEquals(1, given().urlEncodingEnabled(false).contentType("application/json")
                .body(Map.of("resourceNames", List.of(parent), "filter", "logName=\"" + errorLog + "\""))
                .when().post("/v2/entries:list").then().statusCode(200).extract().jsonPath()
                .getList("entries").size());
        assertTrue(pubsub.pull(subscription, 10).isEmpty());
    }

    private static void createSink(String parent, String name, String destination, String log) {
        given().urlEncodingEnabled(false).contentType("application/json")
                .body(Map.of("name", name, "destination", destination, "filter", "logName=\"" + log + "\""))
                .when().post("/v2/" + parent + "/sinks?uniqueWriterIdentity=true").then().statusCode(200);
    }
}
