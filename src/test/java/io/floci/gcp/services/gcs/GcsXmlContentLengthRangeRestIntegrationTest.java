package io.floci.gcp.services.gcs;

import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;

@QuarkusTest
class GcsXmlContentLengthRangeRestIntegrationTest {

    private static final String HEADER = "x-goog-content-length-range";

    private String bucket;

    @BeforeEach
    void createBucket() {
        bucket = "xml-length-range-" + System.nanoTime();
        given().contentType("application/json").queryParam("project", "test-project")
                .body(Map.of("name", bucket)).post("/storage/v1/b").then().statusCode(200);
    }

    @Test
    void anUploadAboveTheMaximumIsRefusedAndNotStored() {
        given().header(HEADER, "0,5").contentType("text/plain").body("1234567890123")
                .put("/" + bucket + "/over.txt")
                .then().statusCode(400).contentType(containsString("application/xml"))
                .body("Error.Code", equalTo("EntityTooLarge"));

        given().get("/" + bucket + "/over.txt").then().statusCode(404);
    }

    @Test
    void anUploadBelowTheMinimumIsRefusedAndNotStored() {
        given().header(HEADER, "10,20").contentType("text/plain").body("abc")
                .put("/" + bucket + "/under.txt")
                .then().statusCode(400).contentType(containsString("application/xml"))
                .body("Error.Code", equalTo("EntityTooSmall"));

        given().get("/" + bucket + "/under.txt").then().statusCode(404);
    }

    @Test
    void anEmptyUploadBelowTheMinimumIsRefused() {
        given().header(HEADER, "1,5").put("/" + bucket + "/empty.txt")
                .then().statusCode(400).body("Error.Code", equalTo("EntityTooSmall"));
    }

    @Test
    void bothBoundsAreInclusive() {
        given().header(HEADER, "3,3").contentType("text/plain").body("abc")
                .put("/" + bucket + "/exact.txt").then().statusCode(200);
        given().get("/" + bucket + "/exact.txt").then().statusCode(200).body(equalTo("abc"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"0,5", " 0 , 5 "})
    void anUploadInsideTheRangeIsStored(String range) {
        given().header(HEADER, range).contentType("text/plain").body("abc")
                .put("/" + bucket + "/inside.txt").then().statusCode(200);
        given().get("/" + bucket + "/inside.txt").then().statusCode(200).body(equalTo("abc"));
    }

    @Test
    void spacesAroundTheBoundsDoNotStopAnOutOfRangeUploadFromBeingRefused() {
        given().header(HEADER, " 0 , 5 ").contentType("text/plain").body("1234567890123")
                .put("/" + bucket + "/spaced-over.txt")
                .then().statusCode(400).body("Error.Code", equalTo("EntityTooLarge"));
        given().header(HEADER, " 10 , 20 ").contentType("text/plain").body("abc")
                .put("/" + bucket + "/spaced-under.txt")
                .then().statusCode(400).body("Error.Code", equalTo("EntityTooSmall"));

        given().get("/" + bucket + "/spaced-over.txt").then().statusCode(404);
        given().get("/" + bucket + "/spaced-under.txt").then().statusCode(404);
    }

    @ParameterizedTest
    @ValueSource(strings = {"5", "a,b", "1,2,3", "-1,5", ","})
    void aValueThatIsNotAPairOfSizesIsNotEnforced(String range) {
        given().header(HEADER, range).contentType("text/plain").body("1234567890123")
                .put("/" + bucket + "/loose.txt").then().statusCode(200);
    }
}
