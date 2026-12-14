package io.floci.gcp.services.gcs;

import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.notNullValue;

@QuarkusTest
class GcsBucketInsertFieldTypesRestIntegrationTest {

    private static final String PROJECT = "insert-types-project";

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '\'', value = {
            "location              | 5                                   | location                        | a string",
            "storageClass          | 5                                   | storageClass                    | a string",
            "defaultEventBasedHold | \"yes\"                             | defaultEventBasedHold           | a boolean",
            "versioning            | \"oops\"                            | versioning                      | an object",
            "lifecycle             | [1]                                 | lifecycle                       | an object",
            "retentionPolicy       | \"oops\"                            | retentionPolicy                 | an object",
            "softDeletePolicy      | \"oops\"                            | softDeletePolicy                | an object",
            "iamConfiguration      | \"oops\"                            | iamConfiguration                | an object",
            "cors                  | \"oops\"                            | cors                            | an array of objects",
            "cors                  | [5]                                 | cors                            | an array of objects",
            "versioning            | {\"enabled\":\"yes\"}               | versioning.enabled              | a boolean",
            "retentionPolicy       | {\"retentionPeriod\":{}}            | retentionPolicy.retentionPeriod | an integer greater than 0 and less than 3155760000",
            "retentionPolicy       | {\"retentionPeriod\":\"0\"} | retentionPolicy.retentionPeriod | an integer greater than 0 and less than 3155760000",
            "retentionPolicy       | {\"retentionPeriod\":-60} | retentionPolicy.retentionPeriod | an integer greater than 0 and less than 3155760000",
            "retentionPolicy       | {\"retentionPeriod\":\"3155760000\"} | retentionPolicy.retentionPeriod | an integer greater than 0 and less than 3155760000",
            "retentionPolicy       | {\"retentionPeriod\":\"9223372036854775807\"} | retentionPolicy.retentionPeriod | an integer greater than 0 and less than 3155760000",
            "cors                  | [{\"origin\":\"http://a.example\"}] | cors[0].origin                  | an array of strings",
            "cors                  | [{\"maxAgeSeconds\":[]}]            | cors[0].maxAgeSeconds           | an integer"})
    void aWrongTypedFieldIsRefusedAndNothingIsStored(String field, String value, String path, String expected) {
        String bucket = "insert-types-" + Integer.toHexString((field + value).hashCode());

        given()
                .contentType("application/json")
                .body("{\"name\":\"" + bucket + "\",\"labels\":{\"k\":\"v\"},\"" + field + "\":" + value + "}")
                .when().post("/storage/v1/b?project=" + PROJECT)
                .then().statusCode(400)
                .body("error.errors[0].reason", equalTo("invalid"))
                .body("error.message", equalTo("Invalid value for field '" + path + "': expected " + expected));

        given().when().get("/storage/v1/b/" + bucket).then().statusCode(404);
        given().when().get("/storage/v1/b?project=" + PROJECT)
                .then().statusCode(200)
                .body("items.name.flatten()", not(hasItem(bucket)));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '\'', value = {
            "\"1\"          | 1",
            "\"3155759999\" | 3155759999",
            "3155759999       | 3155759999"})
    void aRetentionPeriodAtEitherEndOfItsRangeIsStoredAndObjectsCanStillBeWritten(String value, String stored) {
        String bucket = "insert-retention-" + Integer.toHexString(value.hashCode());
        given()
                .contentType("application/json")
                .body("{\"name\":\"" + bucket + "\",\"retentionPolicy\":{\"retentionPeriod\":" + value + "}}")
                .when().post("/storage/v1/b?project=" + PROJECT)
                .then().statusCode(200)
                .body("retentionPolicy.retentionPeriod.toString()", equalTo(stored));

        given()
                .contentType("text/plain")
                .body("hi")
                .when().post("/upload/storage/v1/b/" + bucket + "/o?uploadType=media&name=o.txt")
                .then().statusCode(200)
                .body("retentionExpirationTime", notNullValue());
    }

    @Test
    void wellTypedFieldsAreStored() {
        String bucket = "insert-types-valid";
        given()
                .contentType("application/json")
                .body("{\"name\":\"" + bucket + "\",\"location\":\"eu\",\"storageClass\":\"NEARLINE\","
                        + "\"versioning\":{\"enabled\":true},\"defaultEventBasedHold\":true,"
                        + "\"cors\":[{\"origin\":[\"http://a.example\"],\"method\":[\"GET\"],"
                        + "\"responseHeader\":[\"Content-Type\"],\"maxAgeSeconds\":3600}],"
                        + "\"retentionPolicy\":{\"retentionPeriod\":\"60\"}}")
                .when().post("/storage/v1/b?project=" + PROJECT)
                .then().statusCode(200)
                .body("location", equalTo("EU"))
                .body("storageClass", equalTo("NEARLINE"))
                .body("versioning.enabled", equalTo(true))
                .body("defaultEventBasedHold", equalTo(true))
                .body("cors[0].origin[0]", equalTo("http://a.example"))
                .body("cors[0].maxAgeSeconds", equalTo(3600))
                .body("retentionPolicy.retentionPeriod", equalTo("60"));

        given().header("Origin", "http://a.example")
                .when().get("/" + bucket + "/missing.txt")
                .then().statusCode(404)
                .header("Access-Control-Allow-Origin", equalTo("http://a.example"));
    }
}
