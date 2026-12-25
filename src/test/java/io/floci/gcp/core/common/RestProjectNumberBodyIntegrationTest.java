package io.floci.gcp.core.common;

import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.hasSize;

/** A known project's number in a REST request body names the same data as its ID (BL-248). */
@QuarkusTest
class RestProjectNumberBodyIntegrationTest {

    private static void register(String project) {
        given().when().get("/v1/projects/" + project + "/topics").then().statusCode(200);
    }

    @Test
    void logEntriesWrittenByNumberAreListedByIdAndNamedById() {
        String project = "rest-body-logs";
        String number = ProjectNumbers.of(project);
        register(project);

        given().urlEncodingEnabled(false).contentType("application/json")
                .body(Map.of(
                        "logName", "projects/" + number + "/logs/default-log",
                        "entries", List.of(
                                Map.of("textPayload", "by default"),
                                Map.of("textPayload", "by entry", "logName", "projects/" + number + "/logs/entry-log"))))
                .when().post("/v2/entries:write")
                .then().statusCode(200);

        given().urlEncodingEnabled(false).contentType("application/json")
                .body(Map.of("resourceNames", List.of("projects/" + project)))
                .when().post("/v2/entries:list")
                .then().statusCode(200)
                .body("entries", hasSize(2))
                .body("entries.logName", containsInAnyOrder(
                        "projects/" + project + "/logs/default-log",
                        "projects/" + project + "/logs/entry-log"));

        given().urlEncodingEnabled(false).contentType("application/json")
                .body(Map.of("resourceNames", List.of("projects/" + number)))
                .when().post("/v2/entries:list")
                .then().statusCode(200)
                .body("entries", hasSize(2));

        given().when().get("/v2/projects/" + project + "/logs")
                .then().statusCode(200)
                .body("logNames", hasItem("projects/" + project + "/logs/entry-log"));
    }

    @Test
    void logEntriesUnderAnUnknownNumberKeepTheNumber() {
        String unknown = "100000000077";

        given().urlEncodingEnabled(false).contentType("application/json")
                .body(Map.of("logName", "projects/" + unknown + "/logs/l",
                        "entries", List.of(Map.of("textPayload", "x"))))
                .when().post("/v2/entries:write")
                .then().statusCode(200);

        given().urlEncodingEnabled(false).contentType("application/json")
                .body(Map.of("resourceNames", List.of("projects/" + unknown)))
                .when().post("/v2/entries:list")
                .then().statusCode(200)
                .body("entries.logName", hasItem("projects/" + unknown + "/logs/l"));
    }

    @Test
    void aSubscriptionCreatedWithANumberTopicAttachesToTheIdTopic() {
        String project = "rest-body-pubsub";
        String number = ProjectNumbers.of(project);
        register(project);
        given().contentType("application/json").body("{}")
                .when().put("/v1/projects/" + project + "/topics/topic").then().statusCode(200);
        given().contentType("application/json").body("{}")
                .when().put("/v1/projects/" + project + "/topics/dlq").then().statusCode(200);

        given().contentType("application/json")
                .body(Map.of("topic", "projects/" + number + "/topics/topic",
                        "deadLetterPolicy", Map.of("deadLetterTopic", "projects/" + number + "/topics/dlq")))
                .when().put("/v1/projects/" + project + "/subscriptions/sub")
                .then().statusCode(200)
                .body("topic", equalTo("projects/" + project + "/topics/topic"))
                .body("deadLetterPolicy.deadLetterTopic", equalTo("projects/" + project + "/topics/dlq"));

        given().urlEncodingEnabled(false).contentType("application/json")
                .body(Map.of("messages", List.of(Map.of("data", "aGk="))))
                .when().post("/v1/projects/" + project + "/topics/topic:publish")
                .then().statusCode(200);
        given().urlEncodingEnabled(false).contentType("application/json")
                .body(Map.of("maxMessages", 10))
                .when().post("/v1/projects/" + project + "/subscriptions/sub:pull")
                .then().statusCode(200)
                .body("receivedMessages", hasSize(1));
    }

    @Test
    void aSnapshotAndSeekNamedByNumberReachTheIdResources() {
        String project = "rest-body-snapshot";
        String number = ProjectNumbers.of(project);
        register(project);
        given().contentType("application/json").body("{}")
                .when().put("/v1/projects/" + project + "/topics/topic").then().statusCode(200);
        given().contentType("application/json")
                .body(Map.of("topic", "projects/" + project + "/topics/topic"))
                .when().put("/v1/projects/" + project + "/subscriptions/sub").then().statusCode(200);

        given().contentType("application/json")
                .body(Map.of("subscription", "projects/" + number + "/subscriptions/sub"))
                .when().put("/v1/projects/" + project + "/snapshots/snap")
                .then().statusCode(200)
                .body("topic", equalTo("projects/" + project + "/topics/topic"));

        given().urlEncodingEnabled(false).contentType("application/json")
                .body(Map.of("snapshot", "projects/" + number + "/snapshots/snap"))
                .when().post("/v1/projects/" + project + "/subscriptions/sub:seek")
                .then().statusCode(200);
    }

    @Test
    void aLegacySinkWithANumberDestinationInItsOwnProjectIsNamedById() {
        String project = "rest-body-sink";
        String number = ProjectNumbers.of(project);
        register(project);

        given().contentType("application/json")
                .body(Map.of("name", "number-sink",
                        "destination", "pubsub.googleapis.com/projects/" + number + "/topics/topic"))
                .when().post("/v2/projects/" + project + "/sinks")
                .then().statusCode(200)
                .body("destination", equalTo("pubsub.googleapis.com/projects/" + project + "/topics/topic"));
    }
}
