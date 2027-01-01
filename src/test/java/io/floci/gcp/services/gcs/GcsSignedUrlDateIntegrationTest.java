package io.floci.gcp.services.gcs;

import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Map;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;

/** Cloud Storage refuses a signed URL whose date does not exist, checked live on 2026-12-31. */
@QuarkusTest
class GcsSignedUrlDateIntegrationTest {

    @ParameterizedTest
    @ValueSource(strings = {"20270230T000000Z", "20270231T000000Z", "20271131T000000Z", "20270101T240000Z"})
    void aDateThatDoesNotExistIsRefused(String date) {
        String bucket = "signed-date-" + UUID.randomUUID().toString().substring(0, 8);
        given().contentType("application/json").queryParam("project", "test-project")
                .body(Map.of("name", bucket)).post("/storage/v1/b").then().statusCode(200);
        given().contentType("text/plain").body("A").put("/" + bucket + "/a.txt").then().statusCode(200);

        given().queryParam("X-Goog-Date", date).queryParam("X-Goog-Expires", "600")
                .get("/" + bucket + "/a.txt")
                .then().statusCode(400)
                .body(containsString("<Code>MalformedSecurityHeader</Code>"));
    }
}
