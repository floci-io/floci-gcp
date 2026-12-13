package io.floci.gcp.lifecycle.startup;

import io.floci.gcp.core.common.ProjectRegistry;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
@TestProfile(StartupSeederTestProfile.class)
class StartupSeederIntegrationTest {

    private static final String BUCKET = "/storage/v1/b/startup-bucket";
    private static final String TOPIC = "projects/startup-project/topics/events";
    private static final String SUBSCRIPTION = "projects/startup-project/subscriptions/worker";

    @Inject
    StartupSeeder seeder;

    @Inject
    ProjectRegistry projects;

    @Test
    void bootCreatesResourcesAndReseedingOnlyCreatesMissingResources() {
        assertTrue(projects.find("startup-project").isPresent());
        given().get(BUCKET).then().statusCode(200)
                .body("labels.foo", equalTo("bar"))
                .body("location", equalTo("EU"))
                .body("storageClass", equalTo("NEARLINE"));
        given().get("/v1/" + TOPIC).then().statusCode(200)
                .body("name", equalTo(TOPIC))
                .body("labels.env", equalTo("local"));
        assertSubscription();

        given().contentType("application/json").body(Map.of("labels", Map.of("foo", "changed")))
                .patch(BUCKET).then().statusCode(200);
        seeder.seed();
        given().get(BUCKET).then().statusCode(200).body("labels.foo", equalTo("changed"));
        assertSubscription();

        given().delete("/v1/" + SUBSCRIPTION).then().statusCode(200);
        seeder.seed();
        assertSubscription();
    }

    private static void assertSubscription() {
        given().get("/v1/" + SUBSCRIPTION).then().statusCode(200)
                .body("name", equalTo(SUBSCRIPTION))
                .body("topic", equalTo(TOPIC))
                .body("ackDeadlineSeconds", equalTo(30))
                .body("messageRetentionDuration", equalTo("3600s"))
                .body("labels.team", equalTo("data"));
    }
}
