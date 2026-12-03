package io.floci.gcp.services.gcs;

import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.HashMap;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;

@QuarkusTest
class GcsBucketLabelsRestIntegrationTest {

    private static final String BUCKET = "labels-rest-bucket";

    @Test
    void patchMergesLabelsAndNullRemovesOne() {
        given()
                .contentType("application/json")
                .body(Map.of("name", BUCKET, "labels", Map.of("env", "compat", "team", "data")))
                .when().post("/storage/v1/b?project=test-project")
                .then().statusCode(200);

        given()
                .contentType("application/json")
                .body(Map.of("labels", Map.of("team", "ml")))
                .when().patch("/storage/v1/b/" + BUCKET)
                .then().statusCode(200)
                .body("labels.env", equalTo("compat"))
                .body("labels.team", equalTo("ml"));

        Map<String, Object> removeTeam = new HashMap<>();
        removeTeam.put("team", null);
        given()
                .contentType("application/json")
                .body(Map.of("labels", removeTeam))
                .when().patch("/storage/v1/b/" + BUCKET)
                .then().statusCode(200)
                .body("labels.env", equalTo("compat"))
                .body("labels", not(hasKey("team")));

        Map<String, Object> removeEnv = new HashMap<>();
        removeEnv.put("env", null);
        given()
                .contentType("application/json")
                .body(Map.of("labels", removeEnv))
                .when().patch("/storage/v1/b/" + BUCKET)
                .then().statusCode(200)
                .body("labels", nullValue());

        given().when().get("/storage/v1/b/" + BUCKET)
                .then().statusCode(200)
                .body("labels", nullValue());
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"a\":5}", "{\"a\":1.5}", "{\"a\":true}", "{\"a\":[\"x\"]}", "{\"a\":{\"c\":\"d\"}}",
            "{\"env\":\"changed\",\"a\":5}", "\"oops\"", "[1]"})
    void patchRefusesNonStringLabelsAndLeavesTheBucketAsItWas(String labels) {
        String bucket = "labels-patch-refused-" + Integer.toHexString(labels.hashCode());
        given()
                .contentType("application/json")
                .body(Map.of("name", bucket, "labels", Map.of("env", "dev")))
                .when().post("/storage/v1/b?project=test-project")
                .then().statusCode(200);

        given()
                .contentType("application/json")
                .body("{\"storageClass\":\"NEARLINE\",\"labels\":" + labels + "}")
                .when().patch("/storage/v1/b/" + bucket)
                .then().statusCode(400)
                .body("error.errors[0].reason", equalTo("invalid"));

        given().when().get("/storage/v1/b/" + bucket)
                .then().statusCode(200)
                .body("labels", equalTo(Map.of("env", "dev")))
                .body("storageClass", equalTo("STANDARD"))
                .body("metageneration", equalTo("1"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"a\":5}", "{\"a\":1.5}", "{\"a\":true}", "{\"a\":[\"x\"]}", "{\"a\":{\"c\":\"d\"}}",
            "{\"env\":\"dev\",\"a\":5}", "\"oops\"", "[1]"})
    void insertRefusesNonStringLabelsAndStoresNoBucket(String labels) {
        String bucket = "labels-insert-refused-" + Integer.toHexString(labels.hashCode());
        String project = "labels-insert-project";

        given()
                .contentType("application/json")
                .body("{\"name\":\"" + bucket + "\",\"labels\":" + labels + "}")
                .when().post("/storage/v1/b?project=" + project)
                .then().statusCode(400)
                .body("error.errors[0].reason", equalTo("invalid"));

        given().when().get("/storage/v1/b/" + bucket)
                .then().statusCode(404);
        given().when().get("/storage/v1/b?project=" + project)
                .then().statusCode(200);

        // The refused insert leaves the name free.
        given()
                .contentType("application/json")
                .body(Map.of("name", bucket, "labels", Map.of("env", "dev")))
                .when().post("/storage/v1/b?project=" + project)
                .then().statusCode(200)
                .body("labels", equalTo(Map.of("env", "dev")));
        given().when().get("/storage/v1/b?project=" + project)
                .then().statusCode(200)
                .body("items.name", hasItem(bucket));
    }

    @Test
    void insertDropsALabelSetToNull() {
        given()
                .contentType("application/json")
                .body("{\"name\":\"labels-insert-null\",\"labels\":{\"env\":\"dev\",\"gone\":null}}")
                .when().post("/storage/v1/b?project=test-project")
                .then().statusCode(200)
                .body("labels", equalTo(Map.of("env", "dev")));
    }

    @Test
    void patchOfLabelsToNullClearsThem() {
        String bucket = "labels-patch-clear";
        given()
                .contentType("application/json")
                .body(Map.of("name", bucket, "labels", Map.of("env", "dev")))
                .when().post("/storage/v1/b?project=test-project")
                .then().statusCode(200);
        given()
                .contentType("application/json")
                .body("{\"labels\":null}")
                .when().patch("/storage/v1/b/" + bucket)
                .then().statusCode(200)
                .body("labels", nullValue());
    }
}
