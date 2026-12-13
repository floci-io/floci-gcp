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
    private static final String DEFAULT_SUBSCRIPTION = "projects/startup-project/subscriptions/default-worker";

    @Inject
    StartupSeeder seeder;

    @Inject
    ProjectRegistry projects;

    @Test
    void bootCreatesResourcesAndReseedingOnlyCreatesMissingResources() {
        for (String path : new String[] {"/_floci/health", "/_floci-gcp/health", "/health"}) {
            given().get(path).then().statusCode(200).body("status", equalTo("UP"));
        }
        assertTrue(projects.find("startup-project").isPresent());
        given().get(BUCKET).then().statusCode(200)
                .body("labels.foo", equalTo("bar"))
                .body("location", equalTo("EU"))
                .body("storageClass", equalTo("NEARLINE"));
        given().get("/v1/" + TOPIC).then().statusCode(200)
                .body("name", equalTo(TOPIC))
                .body("labels.env", equalTo("local"));
        assertSubscription();
        assertDefaultSubscription();

        given().contentType("application/json").body(Map.of("labels", Map.of("foo", "changed")))
                .patch(BUCKET).then().statusCode(200);
        seeder.seed();
        given().get(BUCKET).then().statusCode(200).body("labels.foo", equalTo("changed"));
        assertSubscription();
        assertDefaultSubscription();

        given().delete("/v1/" + SUBSCRIPTION).then().statusCode(200);
        seeder.seed();
        assertSubscription();
        assertDefaultSubscription();
    }

    private static void assertSubscription() {
        given().get("/v1/" + SUBSCRIPTION).then().statusCode(200)
                .body("name", equalTo(SUBSCRIPTION))
                .body("topic", equalTo(TOPIC))
                .body("ackDeadlineSeconds", equalTo(30))
                .body("messageRetentionDuration", equalTo("3600s"))
                .body("labels.team", equalTo("data"));
    }

    private static void assertDefaultSubscription() {
        given().get("/v1/" + DEFAULT_SUBSCRIPTION).then().statusCode(200)
                .body("name", equalTo(DEFAULT_SUBSCRIPTION))
                .body("topic", equalTo(TOPIC))
                .body("ackDeadlineSeconds", equalTo(10));
    }
}
