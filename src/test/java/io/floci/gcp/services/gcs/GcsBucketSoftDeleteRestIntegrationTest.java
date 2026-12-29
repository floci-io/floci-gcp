package io.floci.gcp.services.gcs;

import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;

/** Bucket soft delete over the JSON API: buckets.delete, list, get and restore. */
@QuarkusTest
class GcsBucketSoftDeleteRestIntegrationTest {

    @Inject
    GcsSoftDeleteReaper reaper;

    private static String create(String project, String name) {
        return given().contentType("application/json").body(Map.of("name", name))
                .when().post("/storage/v1/b?project=" + project)
                .then().statusCode(200)
                .body("generation", notNullValue())
                .body("softDeleteTime", nullValue())
                .extract().path("generation");
    }

    private static void delete(String name) {
        given().when().delete("/storage/v1/b/" + name).then().statusCode(204);
    }

    @Test
    void softDeletedBucketCanBeReadAndRestoredByGeneration() {
        String bucket = "bucket-soft-restore";
        String generation = create("soft-restore-project", bucket);
        String object = given().contentType("text/plain").body("v1")
                .when().post("/upload/storage/v1/b/" + bucket + "/o?uploadType=media&name=k")
                .then().statusCode(200).extract().path("generation");
        given().when().delete("/storage/v1/b/" + bucket + "/o/k").then().statusCode(204);
        delete(bucket);

        given().when().get("/storage/v1/b/" + bucket).then().statusCode(404);
        given().when().get("/storage/v1/b?project=soft-restore-project").then().statusCode(200)
                .body("items", nullValue());
        given().when().get("/storage/v1/b/" + bucket + "?softDeleted=true&generation=" + generation)
                .then().statusCode(200)
                .body("name", equalTo(bucket))
                .body("generation", equalTo(generation))
                .body("softDeleteTime", notNullValue())
                .body("hardDeleteTime", notNullValue());

        given().when().post("/storage/v1/b/" + bucket + "/restore?generation=" + generation + "&projection=noAcl")
                .then().statusCode(200)
                .body("kind", equalTo("storage#bucket"))
                .body("generation", equalTo(generation))
                .body("softDeleteTime", nullValue())
                .body("hardDeleteTime", nullValue());

        given().when().get("/storage/v1/b/" + bucket + "?generation=" + generation).then().statusCode(200);
        given().when().get("/storage/v1/b/" + bucket + "?generation=1").then().statusCode(404);
        given().when().get("/storage/v1/b/" + bucket + "/o").then().statusCode(200).body("items", nullValue());
        given().when().post("/storage/v1/b/" + bucket + "/o/k/restore?generation=" + object)
                .then().statusCode(200);
        given().when().get("/storage/v1/b/" + bucket + "/o/k?alt=media").then().statusCode(200)
                .body(equalTo("v1"));
    }

    @Test
    void softDeletedBucketsAreListedPerProjectByNameThenGeneration() {
        String project = "soft-list-project";
        String later = create(project, "soft-list-b");
        delete("soft-list-b");
        String first = create(project, "soft-list-a");
        delete("soft-list-a");
        String second = create(project, "soft-list-a");
        delete("soft-list-a");
        create("soft-list-other", "soft-list-c");
        delete("soft-list-c");

        given().when().get("/storage/v1/b?softDeleted=true&project=" + project)
                .then().statusCode(200)
                .body("kind", equalTo("storage#buckets"))
                .body("items.generation", contains(first, second, later));
        String token = given().when().get("/storage/v1/b?softDeleted=true&maxResults=2&project=" + project)
                .then().statusCode(200)
                .body("items.generation", contains(first, second))
                .extract().path("nextPageToken");
        given().queryParam("pageToken", token)
                .when().get("/storage/v1/b?softDeleted=true&maxResults=2&project=" + project)
                .then().statusCode(200)
                .body("items.generation", contains(later))
                .body("nextPageToken", nullValue());
    }

    @Test
    void restoreRefusesABadGenerationOrATakenName() {
        String bucket = "bucket-soft-refuse";
        String generation = create("test-project", bucket);
        delete(bucket);

        given().when().post("/storage/v1/b/" + bucket + "/restore").then().statusCode(400)
                .body("error.errors[0].reason", equalTo("required"));
        given().when().post("/storage/v1/b/" + bucket + "/restore?generation=abc").then().statusCode(400);
        given().when().post("/storage/v1/b/" + bucket + "/restore?generation=1").then().statusCode(404);
        given().when().get("/storage/v1/b/" + bucket + "?softDeleted=true").then().statusCode(400);

        create("test-project", bucket);
        given().when().post("/storage/v1/b/" + bucket + "/restore?generation=" + generation).then().statusCode(409)
                .body("error.errors[0].reason", equalTo("conflict"));
    }

    @Test
    void aSoftDeletedBucketCannotBeReachedThroughItsStorageKey() {
        String bucket = "bucket-soft-key";
        String generation = create("test-project", bucket);
        delete(bucket);

        given().urlEncodingEnabled(false).when().get("/storage/v1/b/" + bucket + "%23" + generation)
                .then().statusCode(404);
    }

    @Test
    void theReaperDeletesAnExpiredBucket() {
        String bucket = "bucket-soft-reaped";
        String generation = create("soft-reap-project", bucket);
        delete(bucket);

        reaper.sweep(Instant.now().plus(Duration.ofDays(8)));

        given().when().get("/storage/v1/b?softDeleted=true&project=soft-reap-project")
                .then().statusCode(200).body("items", nullValue());
        given().when().post("/storage/v1/b/" + bucket + "/restore?generation=" + generation).then().statusCode(404);
    }
}
