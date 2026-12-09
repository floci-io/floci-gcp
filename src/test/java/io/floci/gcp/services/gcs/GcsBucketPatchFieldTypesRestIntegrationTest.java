package io.floci.gcp.services.gcs;

import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;

@QuarkusTest
class GcsBucketPatchFieldTypesRestIntegrationTest {

    private static final String PROJECT = "patch-types-project";

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '\'', value = {
            "storageClass          | 5           | a string",
            "storageClass          | {}          | a string",
            "defaultEventBasedHold | \"yes\"     | a boolean",
            "defaultEventBasedHold | 1           | a boolean",
            "versioning            | \"oops\"    | an object",
            "lifecycle             | [1]         | an object",
            "retentionPolicy       | \"oops\"    | an object",
            "softDeletePolicy      | \"oops\"    | an object",
            "iamConfiguration      | \"oops\"    | an object",
            "cors                  | \"oops\"    | an array of objects",
            "cors                  | {}          | an array of objects",
            "cors                  | [5]         | an array of objects"})
    void aWrongTypedFieldIsRefusedAndLeavesTheBucketAsItWas(String field, String value, String expected) {
        String bucket = "patch-types-" + Integer.toHexString((field + value).hashCode());
        createBucket(bucket);
        Map<String, Object> before = getBucket(bucket);

        // Wrong-typed fields sent together with valid ones applied earlier and later in the update.
        String valid = "\"labels\":{\"k\":\"new\"}";
        if (!field.equals("versioning")) {
            valid += ",\"versioning\":{\"enabled\":true}";
        }
        if (!field.equals("storageClass")) {
            valid += ",\"storageClass\":\"NEARLINE\"";
        }
        given()
                .contentType("application/json")
                .body("{" + valid + ",\"" + field + "\":" + value + "}")
                .when().patch("/storage/v1/b/" + bucket)
                .then().statusCode(400)
                .body("error.errors[0].reason", equalTo("invalid"))
                .body("error.message", equalTo("Invalid value for field '" + field + "': expected " + expected));

        assertEquals(before, getBucket(bucket));
        given().when().get("/storage/v1/b?project=" + PROJECT).then().statusCode(200);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '\'', value = {
            "versioning      | {\"enabled\":\"yes\"}                     | versioning.enabled              | a boolean",
            "retentionPolicy | {\"retentionPeriod\":{}}                    | retentionPolicy.retentionPeriod | an integer greater than 0 and less than 3155760000",
            "retentionPolicy | {\"retentionPeriod\":\"soon\"}              | retentionPolicy.retentionPeriod | an integer greater than 0 and less than 3155760000",
            "retentionPolicy | {\"retentionPeriod\":1.5}                   | retentionPolicy.retentionPeriod | an integer greater than 0 and less than 3155760000",
            "retentionPolicy | {\"retentionPeriod\":\"0\"} | retentionPolicy.retentionPeriod | an integer greater than 0 and less than 3155760000",
            "retentionPolicy | {\"retentionPeriod\":-60} | retentionPolicy.retentionPeriod | an integer greater than 0 and less than 3155760000",
            "retentionPolicy | {\"retentionPeriod\":\"3155760000\"} | retentionPolicy.retentionPeriod | an integer greater than 0 and less than 3155760000",
            "retentionPolicy | {\"retentionPeriod\":\"9223372036854775807\"} | retentionPolicy.retentionPeriod | an integer greater than 0 and less than 3155760000",
            "cors            | [{\"origin\":\"http://a.example\"}]         | cors[0].origin                  | an array of strings",
            "cors            | [{},{\"method\":[\"GET\",5]}]                | cors[1].method                  | an array of strings",
            "cors            | [{\"responseHeader\":{}}]                   | cors[0].responseHeader          | an array of strings",
            "cors            | [{\"maxAgeSeconds\":\"an hour\"}]           | cors[0].maxAgeSeconds           | an integer",
            "cors            | [{\"maxAgeSeconds\":4294967296}]            | cors[0].maxAgeSeconds           | an integer"})
    void aWrongTypedNestedFieldIsRefusedAndLeavesTheBucketAsItWas(String field, String value, String path,
            String expected) {
        String bucket = "patch-nested-" + Integer.toHexString((field + value).hashCode());
        createBucket(bucket);
        Map<String, Object> before = getBucket(bucket);

        given()
                .contentType("application/json")
                .body("{\"labels\":{\"k\":\"new\"},\"" + field + "\":" + value + "}")
                .when().patch("/storage/v1/b/" + bucket)
                .then().statusCode(400)
                .body("error.errors[0].reason", equalTo("invalid"))
                .body("error.message", equalTo("Invalid value for field '" + path + "': expected " + expected));

        assertEquals(before, getBucket(bucket));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '\'', value = {
            "\"1\"          | 1",
            "\"3155759999\" | 3155759999",
            "3155759999       | 3155759999"})
    void aRetentionPeriodAtEitherEndOfItsRangeIsApplied(String value, String stored) {
        String bucket = "patch-retention-" + Integer.toHexString(value.hashCode());
        createBucket(bucket);
        given()
                .contentType("application/json")
                .body("{\"retentionPolicy\":{\"retentionPeriod\":" + value + "}}")
                .when().patch("/storage/v1/b/" + bucket)
                .then().statusCode(200)
                .body("retentionPolicy.retentionPeriod.toString()", equalTo(stored));
    }

    @Test
    void aWrongTypedFieldOnAMissingBucketIsStillNotFound() {
        given()
                .contentType("application/json")
                .body("{\"storageClass\":5}")
                .when().patch("/storage/v1/b/patch-types-missing")
                .then().statusCode(404);
    }

    @Test
    void wellTypedFieldsAreAllAppliedAndNullsStillClear() {
        String bucket = "patch-types-valid";
        createBucket(bucket);
        given()
                .contentType("application/json")
                .body("{\"labels\":{\"k\":\"new\"},\"storageClass\":\"NEARLINE\",\"versioning\":{\"enabled\":true},"
                        + "\"defaultEventBasedHold\":true,\"cors\":[{\"maxAgeSeconds\":5}],"
                        + "\"lifecycle\":{\"rule\":[]},\"retentionPolicy\":{\"retentionPeriod\":\"60\"}}")
                .when().patch("/storage/v1/b/" + bucket)
                .then().statusCode(200)
                .body("labels.k", equalTo("new"))
                .body("storageClass", equalTo("NEARLINE"))
                .body("versioning.enabled", equalTo(true))
                .body("defaultEventBasedHold", equalTo(true))
                .body("cors[0].maxAgeSeconds", equalTo(5))
                .body("retentionPolicy.retentionPeriod", equalTo("60"))
                .body("metageneration", equalTo("2"));
        given()
                .contentType("application/json")
                .body("{\"versioning\":null,\"cors\":null,\"lifecycle\":null,\"retentionPolicy\":null,"
                        + "\"defaultEventBasedHold\":null}")
                .when().patch("/storage/v1/b/" + bucket)
                .then().statusCode(200)
                .body("versioning", nullValue())
                .body("cors", nullValue())
                .body("lifecycle", nullValue())
                .body("retentionPolicy", nullValue())
                .body("metageneration", equalTo("3"));
    }

    private static void createBucket(String bucket) {
        given()
                .contentType("application/json")
                .body(Map.of("name", bucket, "labels", Map.of("k", "old")))
                .when().post("/storage/v1/b?project=" + PROJECT)
                .then().statusCode(200);
    }

    private static Map<String, Object> getBucket(String bucket) {
        return given().when().get("/storage/v1/b/" + bucket)
                .then().statusCode(200)
                .extract().jsonPath().getMap("$");
    }
}
