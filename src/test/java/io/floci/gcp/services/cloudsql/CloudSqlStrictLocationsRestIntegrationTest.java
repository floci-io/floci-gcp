package io.floci.gcp.services.cloudsql;

import io.floci.gcp.testing.StrictLocationsProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;

@QuarkusTest
@TestProfile(StrictLocationsProfile.class)
class CloudSqlStrictLocationsRestIntegrationTest {

    @Test
    void insertWithAZoneOutsideTheInstanceRegionReturnsInvalidArgumentEnvelope() {
        String base = "/v1/projects/sql-it-strict";

        given()
                .contentType("application/json")
                .body("""
                        {
                          "name": "pg-strict",
                          "databaseVersion": "POSTGRES_16",
                          "region": "us-central1",
                          "settings": {"locationPreference": {"zone": "mars-central1-a"}}
                        }
                        """)
                .when().post(base + "/instances")
                .then()
                .statusCode(400)
                .contentType(containsString("application/json"))
                .body("error.code", equalTo(400))
                .body("error.status", equalTo("INVALID_ARGUMENT"))
                .body("error.message", containsString("settings.locationPreference.zone mars-central1-a"));

        given()
                .when().get(base + "/instances/pg-strict")
                .then()
                .statusCode(404)
                .body("error.status", equalTo("NOT_FOUND"));
    }

    @Test
    void insertWithAZoneInsideTheInstanceRegionSucceeds() {
        String base = "/v1/projects/sql-it-strict";

        given()
                .contentType("application/json")
                .body("""
                        {
                          "name": "pg-strict-ok",
                          "databaseVersion": "POSTGRES_16",
                          "region": "us-central1",
                          "settings": {"locationPreference": {"zone": "us-central1-b"}}
                        }
                        """)
                .when().post(base + "/instances")
                .then()
                .statusCode(200);

        given()
                .when().get(base + "/instances/pg-strict-ok")
                .then()
                .statusCode(200)
                .body("gceZone", equalTo("us-central1-b"));
    }
}
