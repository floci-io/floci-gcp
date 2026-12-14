package io.floci.gcp.services.tasks;

import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;

@QuarkusTest
@TestProfile(CloudTasksDisabledRestIntegrationTest.DisabledTasksProfile.class)
class CloudTasksDisabledRestIntegrationTest {

    @Test
    void disabledCloudTasksRestServiceReturnsUnavailableWrapper() {
        given()
                .when().get("/v2/projects/tasks-disabled/locations/us-central1/queues")
                .then()
                .statusCode(503)
                .body("error.status", equalTo("UNAVAILABLE"))
                .body("error.message", equalTo("Service cloudtasks is not enabled."));
    }

    public static class DisabledTasksProfile implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of("floci-gcp.services.cloudtasks.enabled", "false");
        }
    }
}
