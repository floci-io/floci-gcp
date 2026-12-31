package io.floci.gcp.services.gcs;

import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;

/**
 * Verifies that GCS notification configs accept both documented fully qualified
 * Pub/Sub topic names and the emulator's short topic names.
 */
@QuarkusTest
class GcsNotificationTopicIntegrationTest {

    private static final String FULL_NAME = "//pubsub.googleapis.com/";

    private final String project = "gcs-topic-" + UUID.randomUUID().toString().substring(0, 8);
    private final String topic = "projects/" + project + "/topics/uploads";
    private final String subscription = "projects/" + project + "/subscriptions/uploads";

    @ParameterizedTest
    @ValueSource(strings = {FULL_NAME, ""})
    void anUploadIsPublishedToTheTopicOfTheConfig(String prefix) {
        createTopicAndBucket();
        createConfig(prefix + topic);

        given().contentType("text/plain").body("hello")
                .post("/upload/storage/v1/b/" + project + "/o?uploadType=media&name=a.txt")
                .then().statusCode(200);

        given().urlEncodingEnabled(false).contentType("application/json").body(Map.of("maxMessages", 10))
                .post("/v1/" + subscription + ":pull").then().statusCode(200)
                .body("receivedMessages", hasSize(1))
                .body("receivedMessages[0].message.attributes.objectId", equalTo("a.txt"));
    }

    @Test
    void theConfigKeepsTheFullTopicName() {
        createTopicAndBucket();

        given().get("/storage/v1/b/" + project + "/notificationConfigs/" + createConfig(FULL_NAME + topic))
                .then().statusCode(200).body("topic", equalTo(FULL_NAME + topic));
    }

    private void createTopicAndBucket() {
        given().contentType("application/json").body(Map.of()).put("/v1/" + topic).then().statusCode(200);
        given().contentType("application/json").body(Map.of("topic", topic)).put("/v1/" + subscription)
                .then().statusCode(200);
        given().contentType("application/json").body(Map.of("name", project))
                .post("/storage/v1/b?project=" + project).then().statusCode(200);
    }

    private String createConfig(String topicName) {
        return given().contentType("application/json")
                .body(Map.of("topic", topicName, "payload_format", "JSON_API_V1",
                        "event_types", List.of("OBJECT_FINALIZE")))
                .post("/storage/v1/b/" + project + "/notificationConfigs").then().statusCode(200)
                .extract().path("id");
    }
}
