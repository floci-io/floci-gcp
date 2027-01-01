package io.floci.gcp.services.gcs;

import com.google.pubsub.v1.PubsubMessage;
import io.floci.gcp.services.pubsub.PubSubService;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.anyOf;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;

/** Soft delete: retention policy, softDeleted listing, and objects.restore. */
@QuarkusTest
class GcsSoftDeleteRestIntegrationTest {

    private static final String BUCKET = "soft-delete-bucket";

    @Inject
    GcsSoftDeleteReaper reaper;

    @Inject
    GcsService gcs;

    @InjectMock
    PubSubService pubsub;

    private static void ensureBucket() {
        given().contentType("application/json")
                .body(Map.of("name", BUCKET,
                        "softDeletePolicy", Map.of("retentionDurationSeconds", "604800")))
                .when().post("/storage/v1/b?project=test-project");
    }

    private static String writeObject(String name) {
        return given().contentType("text/plain").body("bytes")
                .queryParam("uploadType", "media").queryParam("name", name)
                .when().post("/upload/storage/v1/b/" + BUCKET + "/o")
                .then().statusCode(200)
                .extract().path("generation");
    }

    @Test
    void bucketReportsItsSoftDeletePolicy() {
        ensureBucket();
        given().when().get("/storage/v1/b/" + BUCKET)
                .then().statusCode(200)
                .body("softDeletePolicy.retentionDurationSeconds", equalTo("604800"));
    }

    @Test
    void aDeletedObjectLeavesTheLiveListing() {
        ensureBucket();
        writeObject("gone");
        given().when().delete("/storage/v1/b/" + BUCKET + "/o/gone").then().statusCode(204);
        given().when().get("/storage/v1/b/" + BUCKET + "/o")
                .then().statusCode(200)
                .body("items.name", not(hasItem("gone")));
    }

    @Test
    void aDeletedObjectAppearsInTheSoftDeletedListingWithTimestamps() {
        ensureBucket();
        String generation = writeObject("listed");
        given().when().delete("/storage/v1/b/" + BUCKET + "/o/listed").then().statusCode(204);

        given().queryParam("softDeleted", true)
                .when().get("/storage/v1/b/" + BUCKET + "/o")
                .then().statusCode(200)
                .body("items.name", hasItem("listed"))
                .body("items.find { it.name == 'listed' }.generation", equalTo(generation))
                .body("items.find { it.name == 'listed' }.softDeleteTime", notNullValue())
                .body("items.find { it.name == 'listed' }.hardDeleteTime", notNullValue());
    }

    @Test
    void restoreBringsTheObjectAndItsBytesBack() {
        ensureBucket();
        String generation = writeObject("restore-me");
        given().when().delete("/storage/v1/b/" + BUCKET + "/o/restore-me").then().statusCode(204);

        given().queryParam("generation", generation)
                .when().post("/storage/v1/b/" + BUCKET + "/o/restore-me/restore")
                .then().statusCode(200)
                .body("name", equalTo("restore-me"));

        given().when().get("/storage/v1/b/" + BUCKET + "/o/restore-me/?alt=media")
                .then().statusCode(200);
        given().when().get("/storage/v1/b/" + BUCKET + "/o")
                .then().statusCode(200)
                .body("items.name", hasItem("restore-me"));
    }

    @Test
    void restoreCreatesANewGenerationAndKeepsTheSoftDeletedOne() {
        // "A new generation is assigned and the metageneration is reset to 1", and "The createTime
        // of the new object is set to the time at which the soft-deleted object was restored"
        // (https://cloud.google.com/storage/docs/json_api/v1/objects/restore).
        ensureBucket();
        String generation = writeObject("new-generation.txt");
        String created = given().when().get("/storage/v1/b/" + BUCKET + "/o/new-generation.txt")
                .then().statusCode(200).extract().path("timeCreated");
        given().contentType("application/json").body(Map.of("metadata", Map.of("env", "dev")))
                .when().patch("/storage/v1/b/" + BUCKET + "/o/new-generation.txt")
                .then().statusCode(200)
                .body("metageneration", equalTo("2"));
        given().when().delete("/storage/v1/b/" + BUCKET + "/o/new-generation.txt").then().statusCode(204);

        String restored = given().queryParam("generation", generation)
                .when().post("/storage/v1/b/" + BUCKET + "/o/new-generation.txt/restore")
                .then().statusCode(200)
                .body("generation", not(equalTo(generation)))
                .body("metageneration", equalTo("1"))
                .body("timeCreated", not(equalTo(created)))
                .body("metadata.env", equalTo("dev"))
                .body("softDeleteTime", nullValue())
                .body("hardDeleteTime", nullValue())
                .extract().path("generation");

        given().when().get("/storage/v1/b/" + BUCKET + "/o/new-generation.txt")
                .then().statusCode(200)
                .body("generation", equalTo(restored))
                .body("metageneration", equalTo("1"));
        // "The original, soft-deleted version remains in the background until its retention period
        // officially expires" (https://cloud.google.com/storage/docs/soft-delete).
        given().queryParam("softDeleted", true).queryParam("prefix", "new-generation.txt")
                .when().get("/storage/v1/b/" + BUCKET + "/o")
                .then().statusCode(200)
                .body("items.generation", equalTo(List.of(generation)));
    }

    @Test
    void restorePublishesAnObjectFinalizeForTheNewGeneration() {
        // "Restoring a soft-deleted version of an object triggers an OBJECT_FINALIZE event"
        // (https://cloud.google.com/storage/docs/soft-delete).
        String bucket = "restore-notification-bucket";
        String topic = "projects/test-project/topics/" + bucket;
        given().contentType("application/json").body(Map.of("name", bucket))
                .when().post("/storage/v1/b?project=test-project")
                .then().statusCode(200);
        String generation = given().contentType("text/plain").body("bytes")
                .queryParam("uploadType", "media").queryParam("name", "notified.txt")
                .when().post("/upload/storage/v1/b/" + bucket + "/o")
                .then().statusCode(200).extract().path("generation");
        given().when().delete("/storage/v1/b/" + bucket + "/o/notified.txt").then().statusCode(204);
        gcs.createNotification(bucket, Map.of("topic", topic,
                "event_types", List.of("OBJECT_FINALIZE"), "payload_format", "NONE"));

        String restored = given().queryParam("generation", generation)
                .when().post("/storage/v1/b/" + bucket + "/o/notified.txt/restore")
                .then().statusCode(200).extract().path("generation");

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<PubsubMessage>> published = ArgumentCaptor.forClass(List.class);
        verify(pubsub).publish(eq(topic), published.capture());
        Map<String, String> attributes = published.getValue().get(0).getAttributesMap();
        assertEquals("OBJECT_FINALIZE", attributes.get("eventType"));
        assertEquals(restored, attributes.get("objectGeneration"));
    }

    @Test
    void restoreRequiresAGeneration() {
        ensureBucket();
        writeObject("needs-generation");
        given().when().delete("/storage/v1/b/" + BUCKET + "/o/needs-generation").then().statusCode(204);
        given().when().post("/storage/v1/b/" + BUCKET + "/o/needs-generation/restore")
                .then().statusCode(400);
    }

    @Test
    void restoringAnUnknownGenerationIs404() {
        ensureBucket();
        given().queryParam("generation", "1")
                .when().post("/storage/v1/b/" + BUCKET + "/o/never-existed/restore")
                .then().statusCode(404);
    }

    @Test
    void aBucketCreatedWithoutAPolicyGetsTheSevenDayDefault() {
        String plain = "default-soft-delete-bucket";
        given().contentType("application/json").body(Map.of("name", plain))
                .when().post("/storage/v1/b?project=test-project")
                .then().statusCode(200)
                .body("softDeletePolicy.retentionDurationSeconds", equalTo("604800"))
                .body("softDeletePolicy.effectiveTime", notNullValue());
        String generation = given().contentType("text/plain").body("bytes")
                .queryParam("uploadType", "media").queryParam("name", "kept")
                .when().post("/upload/storage/v1/b/" + plain + "/o")
                .then().statusCode(200).extract().path("generation");
        given().when().delete("/storage/v1/b/" + plain + "/o/kept").then().statusCode(204);

        given().queryParam("generation", generation)
                .when().post("/storage/v1/b/" + plain + "/o/kept/restore")
                .then().statusCode(200)
                .body("name", equalTo("kept"));
    }

    @Test
    void aZeroRetentionHardDeletes() {
        String plain = "no-soft-delete-bucket";
        given().contentType("application/json")
                .body(Map.of("name", plain, "softDeletePolicy", Map.of("retentionDurationSeconds", "0")))
                .when().post("/storage/v1/b?project=test-project")
                .then().statusCode(200)
                .body("softDeletePolicy.retentionDurationSeconds", equalTo("0"))
                .body("softDeletePolicy.effectiveTime", nullValue());
        given().contentType("text/plain").body("bytes")
                .queryParam("uploadType", "media").queryParam("name", "vanishes")
                .when().post("/upload/storage/v1/b/" + plain + "/o");
        given().when().delete("/storage/v1/b/" + plain + "/o/vanishes").then().statusCode(204);

        given().queryParam("softDeleted", true)
                .when().get("/storage/v1/b/" + plain + "/o")
                .then().statusCode(200)
                .body("items", anyOf(nullValue(), empty()));
    }

    @Test
    void aRetentionOutsideThreeToNinetyDaysIsRejected() {
        for (String retention : List.of("1", "259199", "7776001", "seven days")) {
            given().contentType("application/json")
                    .body(Map.of("name", "invalid-soft-delete-bucket",
                            "softDeletePolicy", Map.of("retentionDurationSeconds", retention)))
                    .when().post("/storage/v1/b?project=test-project")
                    .then().statusCode(400)
                    .body("error.errors[0].reason", equalTo("invalid"));
        }
        for (int retention : new int[] {259200, 7776000}) {
            given().contentType("application/json")
                    .body(Map.of("name", "soft-delete-" + retention + "-bucket",
                            "softDeletePolicy", Map.of("retentionDurationSeconds", retention)))
                    .when().post("/storage/v1/b?project=test-project")
                    .then().statusCode(200)
                    .body("softDeletePolicy.retentionDurationSeconds", equalTo(String.valueOf(retention)));
        }
    }

    @Test
    void aBucketCanBePatchedDownToThreeDays() {
        String bucket = "three-day-patch-soft-delete-bucket";
        given().contentType("application/json").body(Map.of("name", bucket))
                .when().post("/storage/v1/b?project=test-project")
                .then().statusCode(200)
                .body("softDeletePolicy.retentionDurationSeconds", equalTo("604800"));

        given().contentType("application/json")
                .body(Map.of("softDeletePolicy", Map.of("retentionDurationSeconds", "259200")))
                .when().patch("/storage/v1/b/" + bucket)
                .then().statusCode(200)
                .body("softDeletePolicy.retentionDurationSeconds", equalTo("259200"));
    }

    @Test
    void aPatchWithAnInvalidRetentionChangesNothing() {
        String bucket = "rejected-patch-soft-delete-bucket";
        given().contentType("application/json").body(Map.of("name", bucket))
                .when().post("/storage/v1/b?project=test-project")
                .then().statusCode(200);

        given().contentType("application/json")
                .body(Map.of("versioning", Map.of("enabled", true),
                        "softDeletePolicy", Map.of("retentionDurationSeconds", "86400")))
                .when().patch("/storage/v1/b/" + bucket)
                .then().statusCode(400)
                .body("error.errors[0].reason", equalTo("invalid"));

        given().when().get("/storage/v1/b/" + bucket)
                .then().statusCode(200)
                .body("versioning", nullValue())
                .body("metageneration", equalTo("1"))
                .body("softDeletePolicy.retentionDurationSeconds", equalTo("604800"));
    }

    @Test
    void effectiveTimeMovesWhenTheRetentionGrows() {
        String bucket = "effective-time-soft-delete-bucket";
        String created = given().contentType("application/json").body(Map.of("name", bucket))
                .when().post("/storage/v1/b?project=test-project")
                .then().statusCode(200).extract().path("softDeletePolicy.effectiveTime");

        String grown = given().contentType("application/json")
                .body(Map.of("softDeletePolicy", Map.of("retentionDurationSeconds", "1209600")))
                .when().patch("/storage/v1/b/" + bucket)
                .then().statusCode(200)
                .body("softDeletePolicy.retentionDurationSeconds", equalTo("1209600"))
                .extract().path("softDeletePolicy.effectiveTime");
        assertNotEquals(created, grown);

        given().contentType("application/json")
                .body(Map.of("softDeletePolicy", Map.of("retentionDurationSeconds", "604800")))
                .when().patch("/storage/v1/b/" + bucket)
                .then().statusCode(200)
                .body("softDeletePolicy.effectiveTime", equalTo(grown));
    }

    @Test
    void theSweepPurgesObjectsPastTheirHardDeleteTime() {
        ensureBucket();
        String generation = writeObject("expires");
        given().when().delete("/storage/v1/b/" + BUCKET + "/o/expires").then().statusCode(204);

        reaper.sweep(Instant.now());
        assertTrue(softDeletedNames().contains("expires"));
        assertTrue(reaper.sweep(Instant.now().plus(Duration.ofDays(8))) > 0);
        assertFalse(softDeletedNames().contains("expires"));
        given().queryParam("generation", generation)
                .when().post("/storage/v1/b/" + BUCKET + "/o/expires/restore")
                .then().statusCode(404);
    }

    private static List<String> softDeletedNames() {
        List<String> names = given().queryParam("softDeleted", true)
                .when().get("/storage/v1/b/" + BUCKET + "/o")
                .then().statusCode(200).extract().path("items.name");
        return names == null ? List.of() : names;
    }

    @Test
    void versionedDeleteByNameMakesTheObjectNoncurrentAndSoftDeletesItOnlyOnceThatVersionIsDeleted() {
        String versioned = "versioned-soft-delete-bucket";
        given().contentType("application/json")
                .body(Map.of("name", versioned,
                        "versioning", Map.of("enabled", true),
                        "softDeletePolicy", Map.of("retentionDurationSeconds", "604800")))
                .when().post("/storage/v1/b?project=test-project")
                .then().statusCode(200);
        String generation = given().contentType("text/plain").body("bytes")
                .queryParam("uploadType", "media").queryParam("name", "kept.txt")
                .when().post("/upload/storage/v1/b/" + versioned + "/o")
                .then().statusCode(200)
                .extract().path("generation");

        given().when().delete("/storage/v1/b/" + versioned + "/o/kept.txt").then().statusCode(204);

        given().queryParam("versions", true)
                .when().get("/storage/v1/b/" + versioned + "/o")
                .then().statusCode(200)
                .body("items.find { it.name == 'kept.txt' }.generation", equalTo(generation))
                .body("items.find { it.name == 'kept.txt' }.timeDeleted", notNullValue());
        given().queryParam("softDeleted", true)
                .when().get("/storage/v1/b/" + versioned + "/o")
                .then().statusCode(200)
                .body("items", anyOf(nullValue(), empty()));

        given().queryParam("generation", generation)
                .when().delete("/storage/v1/b/" + versioned + "/o/kept.txt")
                .then().statusCode(204);

        given().queryParam("softDeleted", true)
                .when().get("/storage/v1/b/" + versioned + "/o")
                .then().statusCode(200)
                .body("items.find { it.name == 'kept.txt' }.generation", equalTo(generation));
        given().queryParam("versions", true)
                .when().get("/storage/v1/b/" + versioned + "/o")
                .then().statusCode(200)
                .body("items", anyOf(nullValue(), empty()));
    }

    @Test
    void generationScopedDeleteIsAlsoRetained() {
        // "When you delete a noncurrent object, it becomes soft-deleted"
        // (https://cloud.google.com/storage/docs/soft-delete). google-cloud-storage for Python
        // sends the loaded generation on every blob.delete(), so a generation-scoped delete that
        // skipped retention would bypass soft delete entirely for that SDK.
        ensureBucket();
        String generation = writeObject("generation-scoped.txt");

        given().queryParam("generation", generation)
                .when().delete("/storage/v1/b/" + BUCKET + "/o/generation-scoped.txt")
                .then().statusCode(204);

        given().queryParam("softDeleted", true)
                .when().get("/storage/v1/b/" + BUCKET + "/o")
                .then().statusCode(200)
                .body("items.name", hasItem("generation-scoped.txt"));

        given().queryParam("generation", generation)
                .when().post("/storage/v1/b/" + BUCKET + "/o/generation-scoped.txt/restore")
                .then().statusCode(200)
                .body("name", equalTo("generation-scoped.txt"));

        given().when().get("/storage/v1/b/" + BUCKET + "/o/generation-scoped.txt")
                .then().statusCode(200);
    }

    @Test
    void anOverwriteRetainsTheReplacedObject() {
        // "The soft delete feature preserves objects and buckets that get deleted or overwritten"
        // (https://cloud.google.com/storage/docs/soft-delete).
        ensureBucket();
        String replaced = given().contentType("text/plain").body("first")
                .queryParam("uploadType", "media").queryParam("name", "overwritten.txt")
                .when().post("/upload/storage/v1/b/" + BUCKET + "/o")
                .then().statusCode(200)
                .extract().path("generation");
        given().contentType("text/plain").body("second")
                .queryParam("uploadType", "media").queryParam("name", "overwritten.txt")
                .when().post("/upload/storage/v1/b/" + BUCKET + "/o")
                .then().statusCode(200);

        given().queryParam("softDeleted", true).queryParam("prefix", "overwritten.txt")
                .when().get("/storage/v1/b/" + BUCKET + "/o")
                .then().statusCode(200)
                .body("items.generation", equalTo(List.of(replaced)))
                .body("items[0].softDeleteTime", notNullValue())
                .body("items[0].hardDeleteTime", notNullValue());

        given().queryParam("generation", replaced)
                .when().post("/storage/v1/b/" + BUCKET + "/o/overwritten.txt/restore")
                .then().statusCode(200);
        given().when().get("/storage/v1/b/" + BUCKET + "/o/overwritten.txt?alt=media")
                .then().statusCode(200)
                .body(equalTo("first"));
    }

    @Test
    void anXmlApiOverwriteRetainsTheReplacedObject() {
        ensureBucket();
        String replaced = writeObject("xml-overwritten.txt");
        given().contentType("text/plain").body("second")
                .when().put("/" + BUCKET + "/xml-overwritten.txt")
                .then().statusCode(200);

        given().queryParam("softDeleted", true).queryParam("prefix", "xml-overwritten.txt")
                .when().get("/storage/v1/b/" + BUCKET + "/o")
                .then().statusCode(200)
                .body("items.generation", equalTo(List.of(replaced)));
    }

    @Test
    void restoringOverALiveObjectRetainsTheDisplacedOne() {
        // Soft delete exists to stop a delete destroying data, so a restore must not destroy the
        // live generation it displaces: it goes through the ordinary delete path instead.
        ensureBucket();
        String first = writeObject("displaced.txt");
        given().when().delete("/storage/v1/b/" + BUCKET + "/o/displaced.txt")
                .then().statusCode(204);
        String second = writeObject("displaced.txt");

        given().queryParam("generation", first)
                .when().post("/storage/v1/b/" + BUCKET + "/o/displaced.txt/restore")
                .then().statusCode(200);

        // The generation that was live at restore time is retained, not gone.
        given().queryParam("softDeleted", true)
                .when().get("/storage/v1/b/" + BUCKET + "/o")
                .then().statusCode(200)
                .body("items.generation", hasItem(second));
    }

    @Test
    void restoreWritesTheObjectToStandardStorage() {
        // Restored objects are written to Standard storage "regardless of the object's original
        // storage tier or any active Autoclass settings" (https://cloud.google.com/storage/docs/soft-delete).
        String bucket = "nearline-soft-delete-bucket";
        given().contentType("application/json")
                .body(Map.of("name", bucket, "storageClass", "NEARLINE"))
                .when().post("/storage/v1/b?project=test-project")
                .then().statusCode(200);
        String generation = given().contentType("text/plain").body("bytes")
                .queryParam("uploadType", "media").queryParam("name", "cold.txt")
                .when().post("/upload/storage/v1/b/" + bucket + "/o")
                .then().statusCode(200)
                .body("storageClass", equalTo("NEARLINE"))
                .extract().path("generation");
        given().when().delete("/storage/v1/b/" + bucket + "/o/cold.txt").then().statusCode(204);

        given().queryParam("generation", generation)
                .when().post("/storage/v1/b/" + bucket + "/o/cold.txt/restore")
                .then().statusCode(200)
                .body("storageClass", equalTo("STANDARD"));
        given().when().get("/storage/v1/b/" + bucket + "/o/cold.txt")
                .then().statusCode(200)
                .body("storageClass", equalTo("STANDARD"));
    }

    @Test
    void restoreWithIfGenerationMatchZeroFailsWhileAnObjectIsLiveAndChangesNothing() {
        // "Setting ifGenerationMatch to 0 makes the operation succeed only if there is no such
        // live object" (https://cloud.google.com/storage/docs/json_api/v1/objects/restore).
        ensureBucket();
        String deleted = writeObject("guarded-zero.txt");
        given().when().delete("/storage/v1/b/" + BUCKET + "/o/guarded-zero.txt").then().statusCode(204);
        String live = writeObject("guarded-zero.txt");

        given().queryParam("generation", deleted).queryParam("ifGenerationMatch", 0)
                .when().post("/storage/v1/b/" + BUCKET + "/o/guarded-zero.txt/restore")
                .then().statusCode(412)
                .body("error.errors[0].reason", equalTo("conditionNotMet"));

        given().when().get("/storage/v1/b/" + BUCKET + "/o/guarded-zero.txt")
                .then().statusCode(200)
                .body("generation", equalTo(live));
        given().queryParam("softDeleted", true).queryParam("prefix", "guarded-zero.txt")
                .when().get("/storage/v1/b/" + BUCKET + "/o")
                .then().statusCode(200)
                .body("items.generation", equalTo(List.of(deleted)));
    }

    @Test
    void restoreWithAMismatchedIfMetagenerationMatchFailsAndChangesNothing() {
        ensureBucket();
        String deleted = writeObject("guarded-metageneration.txt");
        given().when().delete("/storage/v1/b/" + BUCKET + "/o/guarded-metageneration.txt")
                .then().statusCode(204);
        String live = writeObject("guarded-metageneration.txt");

        given().queryParam("generation", deleted).queryParam("ifMetagenerationMatch", 7)
                .when().post("/storage/v1/b/" + BUCKET + "/o/guarded-metageneration.txt/restore")
                .then().statusCode(412)
                .body("error.errors[0].reason", equalTo("conditionNotMet"));

        given().when().get("/storage/v1/b/" + BUCKET + "/o/guarded-metageneration.txt")
                .then().statusCode(200)
                .body("generation", equalTo(live));
    }

    @Test
    void restoreWithAMatchingIfGenerationMatchReplacesTheLiveObject() {
        ensureBucket();
        String deleted = writeObject("guarded-match.txt");
        given().when().delete("/storage/v1/b/" + BUCKET + "/o/guarded-match.txt").then().statusCode(204);
        String live = writeObject("guarded-match.txt");

        String restored = given().queryParam("generation", deleted).queryParam("ifGenerationMatch", live)
                .when().post("/storage/v1/b/" + BUCKET + "/o/guarded-match.txt/restore")
                .then().statusCode(200)
                .extract().path("generation");

        given().when().get("/storage/v1/b/" + BUCKET + "/o/guarded-match.txt")
                .then().statusCode(200)
                .body("generation", equalTo(restored));
    }

    @Test
    void restoringTheLiveGenerationIsObjectNotSoftDeleted() {
        ensureBucket();
        String live = writeObject("still-live.txt");

        given().queryParam("generation", live)
                .when().post("/storage/v1/b/" + BUCKET + "/o/still-live.txt/restore")
                .then().statusCode(412)
                .body("error.errors[0].reason", equalTo("objectNotSoftDeleted"));

        given().when().get("/storage/v1/b/" + BUCKET + "/o/still-live.txt")
                .then().statusCode(200)
                .body("generation", equalTo(live))
                .body("metageneration", equalTo("1"));
    }

    @Test
    void restoringANoncurrentGenerationIsObjectNotSoftDeleted() {
        String versioned = "noncurrent-restore-bucket";
        given().contentType("application/json")
                .body(Map.of("name", versioned,
                        "versioning", Map.of("enabled", true),
                        "softDeletePolicy", Map.of("retentionDurationSeconds", "604800")))
                .when().post("/storage/v1/b?project=test-project")
                .then().statusCode(200);
        String noncurrent = given().contentType("text/plain").body("first")
                .queryParam("uploadType", "media").queryParam("name", "versioned.txt")
                .when().post("/upload/storage/v1/b/" + versioned + "/o")
                .then().statusCode(200).extract().path("generation");
        given().contentType("text/plain").body("second")
                .queryParam("uploadType", "media").queryParam("name", "versioned.txt")
                .when().post("/upload/storage/v1/b/" + versioned + "/o")
                .then().statusCode(200);

        given().queryParam("generation", noncurrent)
                .when().post("/storage/v1/b/" + versioned + "/o/versioned.txt/restore")
                .then().statusCode(412)
                .body("error.errors[0].reason", equalTo("objectNotSoftDeleted"));
    }

    @Test
    void restoringInABucketWithoutASoftDeletePolicyIsSoftDeletePolicyRequired() {
        String plain = "no-policy-restore-bucket";
        given().contentType("application/json")
                .body(Map.of("name", plain, "softDeletePolicy", Map.of("retentionDurationSeconds", "0")))
                .when().post("/storage/v1/b?project=test-project")
                .then().statusCode(200);
        String generation = given().contentType("text/plain").body("bytes")
                .queryParam("uploadType", "media").queryParam("name", "unrecoverable.txt")
                .when().post("/upload/storage/v1/b/" + plain + "/o")
                .then().statusCode(200).extract().path("generation");
        given().when().delete("/storage/v1/b/" + plain + "/o/unrecoverable.txt").then().statusCode(204);

        given().queryParam("generation", generation)
                .when().post("/storage/v1/b/" + plain + "/o/unrecoverable.txt/restore")
                .then().statusCode(400)
                .body("error.errors[0].reason", equalTo("SoftDeletePolicyRequired"));
    }
}
