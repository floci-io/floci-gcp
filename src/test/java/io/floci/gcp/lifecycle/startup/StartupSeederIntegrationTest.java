package io.floci.gcp.lifecycle.startup;

import io.floci.gcp.config.EmulatorConfig;
import io.floci.gcp.core.common.ProjectNumbers;
import io.floci.gcp.core.common.ProjectRegistry;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertThrows;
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
    EmulatorConfig config;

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

    @Test
    void reseedingWithProjectNumbersPreservesExistingResourcesWithDifferingMutableSettings(@TempDir Path dir)
            throws IOException {
        String defaultProjectNumber = ProjectNumbers.of(config.defaultProjectId());
        String startupProjectNumber = ProjectNumbers.of("startup-project");
        String existingBucketLabel = given().get(BUCKET).then().statusCode(200)
                .extract().path("labels.foo");
        Path file = Files.writeString(dir.resolve("matching-numbers.yaml"), """
                gcs:
                  - project: "%s"
                    name: gs://startup-bucket
                    labels: {foo: overridden}
                    location: US
                    storageClass: STANDARD
                pubsubTopics:
                  - project: "%s"
                    name: events
                    labels: {env: overridden}
                    subscriptions:
                      - name: worker
                        ackDeadline: 90s
                        retentionDeadline: 2h
                        labels: {team: overridden}
                """.formatted(defaultProjectNumber, startupProjectNumber));

        seeder.seed(file);

        given().get(BUCKET).then().statusCode(200)
                .body("labels.foo", equalTo(existingBucketLabel))
                .body("location", equalTo("EU"))
                .body("storageClass", equalTo("NEARLINE"));
        given().get("/v1/" + TOPIC).then().statusCode(200)
                .body("labels.env", equalTo("local"));
        assertSubscription();
    }

    @ParameterizedTest
    @CsvSource({"t1, worker-of-bad-name, topics/t1", "topic-of-bad-name, s1, subscriptions/s1"})
    void reseedingFailsWithoutMutationsWhenPubSubDoesNotAllowAName(String topic, String subscription, String refused,
                                                                   @TempDir Path dir) throws IOException {
        Path file = Files.writeString(dir.resolve("bad-name.yaml"), """
                gcs:
                  - name: bad-name-bucket
                pubsubTopics:
                  - project: startup-project
                    name: first-topic-of-bad-name
                  - project: startup-project
                    name: %s
                    subscriptions:
                      - name: %s
                """.formatted(topic, subscription));

        IllegalStateException failure = assertThrows(IllegalStateException.class, () -> seeder.seed(file));

        assertTrue(failure.getMessage().contains(file.toString()));
        assertTrue(failure.getMessage().contains("declares projects/startup-project/" + refused));
        given().get("/storage/v1/b/bad-name-bucket").then().statusCode(404);
        given().get("/v1/projects/startup-project/topics/first-topic-of-bad-name").then().statusCode(404);
    }

    @Test
    void reseedingFailsWithoutMutationsWhenBucketBelongsToAnotherProject(@TempDir Path dir) throws IOException {
        Path file = Files.writeString(dir.resolve("bucket-conflict.yaml"), """
                gcs:
                  - project: untouched-bucket-conflict-project
                    name: untouched-conflict-bucket
                  - project: other-bucket-owner-project
                    name: gs://startup-bucket
                pubsubTopics:
                  - project: untouched-bucket-conflict-project
                    name: untouched-conflict-topic
                """);

        IllegalStateException failure = assertThrows(IllegalStateException.class, () -> seeder.seed(file));

        assertTrue(failure.getMessage().contains(file.toString()));
        assertTrue(failure.getMessage().contains("gs://startup-bucket"));
        assertTrue(failure.getMessage().contains("other-bucket-owner-project"));
        assertTrue(failure.getMessage().contains(config.defaultProjectId()));
        assertTrue(projects.find("untouched-bucket-conflict-project").isEmpty());
        assertTrue(projects.find("other-bucket-owner-project").isEmpty());
        given().get("/storage/v1/b/untouched-conflict-bucket").then().statusCode(404);
        given().get("/v1/projects/untouched-bucket-conflict-project/topics/untouched-conflict-topic")
                .then().statusCode(404);
    }

    @Test
    void reseedingFailsWithoutMutationsWhenSubscriptionIsAttachedToDifferentTopic(@TempDir Path dir)
            throws IOException {
        String startupProjectNumber = ProjectNumbers.of("startup-project");
        Path file = Files.writeString(dir.resolve("subscription-conflict.yaml"), """
                gcs:
                  - project: untouched-sub-conflict-project
                    name: untouched-sub-conflict-bucket
                pubsubTopics:
                  - project: "%s"
                    name: other-events
                    subscriptions:
                      - name: worker
                """.formatted(startupProjectNumber));

        IllegalStateException failure = assertThrows(IllegalStateException.class, () -> seeder.seed(file));

        assertTrue(failure.getMessage().contains(file.toString()));
        assertTrue(failure.getMessage().contains(SUBSCRIPTION));
        assertTrue(failure.getMessage().contains("projects/startup-project/topics/other-events"));
        assertTrue(failure.getMessage().contains(TOPIC));
        assertTrue(projects.find("untouched-sub-conflict-project").isEmpty());
        given().get("/storage/v1/b/untouched-sub-conflict-bucket").then().statusCode(404);
        given().get("/v1/projects/startup-project/topics/other-events").then().statusCode(404);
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

    private static void assertDefaultSubscription() {
        given().get("/v1/" + DEFAULT_SUBSCRIPTION).then().statusCode(200)
                .body("name", equalTo(DEFAULT_SUBSCRIPTION))
                .body("topic", equalTo(TOPIC))
                .body("ackDeadlineSeconds", equalTo(10));
    }
}
