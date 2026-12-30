package io.floci.gcp.lifecycle;

import io.floci.gcp.services.artifactregistry.DockerRegistry;
import io.floci.gcp.services.cloudrun.CloudRunJobsService;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.mockito.InjectSpy;
import org.junit.jupiter.api.Test;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

@QuarkusTest
class EmulatorInfoControllerIntegrationTest {

    @InjectSpy
    DockerRegistry dockerRegistry;

    @InjectSpy
    CloudRunJobsService cloudRunJobs;

    /** Their shutdown teardown stops them for good, so a reset must not run it. */
    @Test
    void stateReset_doesNotShutDownOtherServices() {
        given()
                .when().post("/_floci-gcp/state/reset")
                .then()
                .statusCode(200);

        verify(dockerRegistry, never()).stopManagedContainers();
        verify(cloudRunJobs, never()).stopManagedContainers();
    }

    @Test
    void stateReset_returnsOk() {
        given()
                .when().post("/_floci-gcp/state/reset")
                .then()
                .statusCode(200)
                .contentType("application/json")
                .body("status", equalTo("OK"));
    }

    @Test
    void stateReset_clearsServiceState() {
        String project = "reset-it";
        String topicName = "projects/" + project + "/topics/to-be-reset";

        given()
                .contentType("application/json")
                .body("{}")
                .when().put("/v1/projects/" + project + "/topics/to-be-reset")
                .then()
                .statusCode(200)
                .body("name", equalTo(topicName));

        given()
                .when().get("/v1/projects/" + project + "/topics/to-be-reset")
                .then()
                .statusCode(200)
                .body("name", equalTo(topicName));

        given()
                .when().post("/_floci-gcp/state/reset")
                .then()
                .statusCode(200)
                .body("status", equalTo("OK"));

        given()
                .when().get("/v1/projects/" + project + "/topics/to-be-reset")
                .then()
                .statusCode(404);
    }
}
