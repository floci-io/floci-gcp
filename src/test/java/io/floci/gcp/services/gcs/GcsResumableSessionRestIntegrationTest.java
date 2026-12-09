package io.floci.gcp.services.gcs;

import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

@QuarkusTest
class GcsResumableSessionRestIntegrationTest {

    private static final String BUCKET = "resumable-session-bucket";
    private static final String OTHER_BUCKET = "resumable-session-other-bucket";

    private static void ensureBucket() {
        given()
                .contentType("application/json")
                .body(Map.of("name", BUCKET))
                .when().post("/storage/v1/b?project=test-project");
    }

    private static String startUpload(String objectName) {
        var location = given()
                .contentType("application/json")
                .body(Map.of("name", objectName))
                .when().post("/upload/storage/v1/b/" + BUCKET + "/o?uploadType=resumable")
                .then().statusCode(200)
                .extract().header("Location");
        return location.substring(location.indexOf("upload_id=") + "upload_id=".length());
    }

    private static String sessionPath(String uploadId) {
        return "/upload/storage/v1/b/" + BUCKET + "/o?uploadType=resumable&upload_id=" + uploadId;
    }

    @Test
    void postChunksContinueTheSameSession() {
        ensureBucket();
        var uploadId = startUpload("post-chunked-obj");

        given()
                .contentType("application/octet-stream")
                .header("Content-Range", "bytes 0-3/6")
                .body("test".getBytes(StandardCharsets.UTF_8))
                .when().post(sessionPath(uploadId))
                .then().statusCode(308)
                .header("Range", equalTo("bytes=0-3"));

        given()
                .contentType("application/octet-stream")
                .header("Content-Range", "bytes 4-5/6")
                .body("ok".getBytes(StandardCharsets.UTF_8))
                .when().post(sessionPath(uploadId))
                .then().statusCode(200)
                .body("name", equalTo("post-chunked-obj"))
                .body("size", equalTo("6"));

        given()
                .when().get("/storage/v1/b/" + BUCKET + "/o/post-chunked-obj?alt=media")
                .then().statusCode(200)
                .body(equalTo("testok"));
    }

    @Test
    void sessionReplacesObjectCreatedAfterInitiationWhenAuthorizationIsDisabled() {
        ensureBucket();
        String objectName = "late-replacement-disabled";
        String uploadId = startUpload(objectName);

        given()
                .contentType("text/plain")
                .body("competing")
                .when().post("/upload/storage/v1/b/" + BUCKET + "/o?uploadType=media&name=" + objectName)
                .then().statusCode(200);

        given()
                .contentType("text/plain")
                .body("replacement")
                .when().put(sessionPath(uploadId))
                .then().statusCode(200);

        given()
                .when().get("/storage/v1/b/" + BUCKET + "/o/" + objectName + "?alt=media")
                .then().statusCode(200)
                .body(equalTo("replacement"));
    }

    @Test
    void postStatusQueryReportsReceivedBytes() {
        ensureBucket();
        var uploadId = startUpload("post-status-obj");

        given()
                .header("Content-Range", "bytes */6")
                .when().post(sessionPath(uploadId))
                .then().statusCode(308)
                .header("Range", equalTo(null));

        given()
                .contentType("application/octet-stream")
                .header("Content-Range", "bytes 0-3/6")
                .body("test".getBytes(StandardCharsets.UTF_8))
                .when().post(sessionPath(uploadId))
                .then().statusCode(308);

        given()
                .header("Content-Range", "bytes */6")
                .when().post(sessionPath(uploadId))
                .then().statusCode(308)
                .header("Range", equalTo("bytes=0-3"));
    }

    @Test
    void resentChunkIsAcknowledgedWithoutAppending() {
        ensureBucket();
        var uploadId = startUpload("resent-chunk-obj");

        given()
                .contentType("application/octet-stream")
                .header("Content-Range", "bytes 0-3/6")
                .body("test".getBytes(StandardCharsets.UTF_8))
                .when().post(sessionPath(uploadId))
                .then().statusCode(308)
                .header("Range", equalTo("bytes=0-3"));

        given()
                .contentType("application/octet-stream")
                .header("Content-Range", "bytes 0-3/6")
                .body("test".getBytes(StandardCharsets.UTF_8))
                .when().post(sessionPath(uploadId))
                .then().statusCode(308)
                .header("Range", equalTo("bytes=0-3"));

        given()
                .contentType("application/octet-stream")
                .header("Content-Range", "bytes 4-5/6")
                .body("ok".getBytes(StandardCharsets.UTF_8))
                .when().post(sessionPath(uploadId))
                .then().statusCode(200)
                .body("size", equalTo("6"));

        given()
                .when().get("/storage/v1/b/" + BUCKET + "/o/resent-chunk-obj?alt=media")
                .then().statusCode(200)
                .body(equalTo("testok"));
    }

    // Real GCS serves the offset gap as text/plain, and the Java SDK keys on that content type
    // plus the words in the body to fail fast instead of retrying (JsonResumableSessionPutTask).
    @Test
    void chunkPastTheReceivedBytesIsPlainText() {
        ensureBucket();
        var uploadId = startUpload("gap-chunk-obj");

        var body = given()
                .contentType("application/octet-stream")
                .header("Content-Range", "bytes 4-5/6")
                .body("ok".getBytes(StandardCharsets.UTF_8))
                .when().post(sessionPath(uploadId))
                .then().statusCode(503)
                .header("Content-Type", equalTo("text/plain; charset=utf-8"))
                .header("Content-Length", equalTo("138"))
                .extract().body().asString();

        // Byte for byte what live GCS returned on 2026-08-27, double space included.
        assertEquals("Invalid request.  According to the Content-Range header, the upload offset is "
                + "4 byte(s), which exceeds already uploaded size of 0 byte(s).", body);
        // The SDK reads "earlier" as the rewind case, which is a different scenario it does retry.
        assertFalse(body.toLowerCase(Locale.US).contains("earlier"));
    }

    @Test
    void completedSessionReplaysTheObjectMetadata() {
        ensureBucket();
        var uploadId = startUpload("completed-session-obj");

        var generation = given()
                .contentType("application/octet-stream")
                .header("Content-Range", "bytes 0-5/6")
                .body("testok".getBytes(StandardCharsets.UTF_8))
                .when().post(sessionPath(uploadId))
                .then().statusCode(200)
                .extract().path("generation").toString();

        given()
                .header("Content-Range", "bytes */6")
                .when().post(sessionPath(uploadId))
                .then().statusCode(200)
                .body("generation", equalTo(generation));

        given()
                .contentType("application/octet-stream")
                .header("Content-Range", "bytes 0-5/6")
                .body("testok".getBytes(StandardCharsets.UTF_8))
                .when().put(sessionPath(uploadId))
                .then().statusCode(200)
                .body("generation", equalTo(generation));
    }

    @Test
    void resumeIncompleteIsOverriddenForClientsThatOptOutOf308() {
        ensureBucket();
        var uploadId = startUpload("no-308-obj");

        given()
                .contentType("application/octet-stream")
                .header("X-GUploader-No-308", "yes")
                .header("Content-Range", "bytes 0-3/6")
                .body("test".getBytes(StandardCharsets.UTF_8))
                .when().post(sessionPath(uploadId))
                .then().statusCode(200)
                .header("X-HTTP-Status-Code-Override", equalTo("308"))
                .header("Range", equalTo("bytes=0-3"));

        given()
                .header("X-GUploader-No-308", "yes")
                .header("Content-Range", "bytes */6")
                .when().post(sessionPath(uploadId))
                .then().statusCode(200)
                .header("X-HTTP-Status-Code-Override", equalTo("308"))
                .header("Range", equalTo("bytes=0-3"));

        given()
                .contentType("application/octet-stream")
                .header("X-GUploader-No-308", "yes")
                .header("Content-Range", "bytes 4-5/6")
                .body("ok".getBytes(StandardCharsets.UTF_8))
                .when().post(sessionPath(uploadId))
                .then().statusCode(200)
                .header("X-HTTP-Status-Code-Override", equalTo(null))
                .body("size", equalTo("6"));
    }

    @Test
    void optingOutOf308LeavesOtherStatusesAlone() {
        ensureBucket();
        var uploadId = startUpload("no-308-gap-obj");

        given()
                .contentType("application/octet-stream")
                .header("X-GUploader-No-308", "yes")
                .header("Content-Range", "bytes 4-5/6")
                .body("ok".getBytes(StandardCharsets.UTF_8))
                .when().post(sessionPath(uploadId))
                .then().statusCode(503)
                .header("Content-Type", equalTo("text/plain; charset=utf-8"));
    }

    @Test
    void statusQueriesOverlappingFinalizationNeverSeeAMissingSession() throws Exception {
        ensureBucket();
        var uploadId = startUpload("concurrent-finalize-obj");
        var payload = new byte[4 * 1024 * 1024];
        Set<Integer> observed = ConcurrentHashMap.newKeySet();
        var finalized = new AtomicBoolean(false);

        var poller = new Thread(() -> {
            while (!finalized.get()) {
                observed.add(given()
                        .header("Content-Range", "bytes */" + payload.length)
                        .when().post(sessionPath(uploadId))
                        .getStatusCode());
            }
        });
        poller.start();

        given()
                .contentType("application/octet-stream")
                .header("Content-Range", "bytes 0-" + (payload.length - 1) + "/" + payload.length)
                .body(payload)
                .when().post(sessionPath(uploadId))
                .then().statusCode(200);

        finalized.set(true);
        poller.join();

        assertFalse(observed.contains(404), "a status query saw the session disappear: " + observed);
    }

    @Test
    void concurrentFinalChunksStoreTheObjectOnce() throws Exception {
        ensureBucket();
        var uploadId = startUpload("concurrent-final-obj");
        var payload = new byte[2 * 1024 * 1024];
        Set<String> generations = ConcurrentHashMap.newKeySet();

        Runnable finalChunk = () -> generations.add(given()
                .contentType("application/octet-stream")
                .header("Content-Range", "bytes 0-" + (payload.length - 1) + "/" + payload.length)
                .body(payload)
                .when().post(sessionPath(uploadId))
                .then().statusCode(200)
                .extract().path("generation").toString());

        var first = new Thread(finalChunk);
        var second = new Thread(finalChunk);
        first.start();
        second.start();
        first.join();
        second.join();

        assertEquals(1, generations.size(), "the session was persisted more than once: " + generations);

        given()
                .when().get("/storage/v1/b/" + BUCKET + "/o/concurrent-final-obj")
                .then().statusCode(200)
                .body("generation", equalTo(generations.iterator().next()))
                .body("size", equalTo(String.valueOf(payload.length)));
    }

    @Test
    void resumableInitRejectsANonJsonBody() {
        ensureBucket();
        given()
                .contentType("application/octet-stream")
                .header("Content-Range", "bytes 0-3/6")
                .body("test".getBytes(StandardCharsets.UTF_8))
                .when().post("/upload/storage/v1/b/" + BUCKET + "/o?uploadType=resumable&name=stray-chunk-obj")
                .then().statusCode(400)
                .body("error.message", equalTo("Unsupported content with type: application/octet-stream"));
    }

    @Test
    void deleteCancelsTheSessionWith499() {
        ensureBucket();
        String uploadId = startUpload("cancelled-session-obj");

        given()
                .contentType("application/octet-stream")
                .header("Content-Range", "bytes 0-3/6")
                .body("test".getBytes(StandardCharsets.UTF_8))
                .when().put(sessionPath(uploadId))
                .then().statusCode(308);

        given()
                .header("Content-Length", "0")
                .when().delete(sessionPath(uploadId))
                .then().statusCode(499);

        given()
                .header("Content-Range", "bytes */6")
                .when().put(sessionPath(uploadId))
                .then().statusCode(404);

        given()
                .contentType("application/octet-stream")
                .header("Content-Range", "bytes 4-5/6")
                .body("ok".getBytes(StandardCharsets.UTF_8))
                .when().put(sessionPath(uploadId))
                .then().statusCode(404);

        given()
                .when().get("/storage/v1/b/" + BUCKET + "/o/cancelled-session-obj")
                .then().statusCode(404);
    }

    @Test
    void chunkAndCancelOnAnotherBucketsPathAreNotFoundAndLeaveTheSessionAlone() {
        ensureBucket();
        given()
                .contentType("application/json")
                .body(Map.of("name", OTHER_BUCKET))
                .when().post("/storage/v1/b?project=test-project");
        String uploadId = startUpload("other-path-obj");
        String otherPath = "/upload/storage/v1/b/" + OTHER_BUCKET + "/o?uploadType=resumable&upload_id=" + uploadId;

        given()
                .contentType("application/octet-stream")
                .header("Content-Range", "bytes 0-3/6")
                .body("test".getBytes(StandardCharsets.UTF_8))
                .when().put(otherPath)
                .then().statusCode(404);

        given()
                .contentType("application/octet-stream")
                .header("Content-Range", "bytes 0-3/6")
                .body("test".getBytes(StandardCharsets.UTF_8))
                .when().post(otherPath)
                .then().statusCode(404);

        given()
                .header("Content-Length", "0")
                .when().delete(otherPath)
                .then().statusCode(404);

        given()
                .contentType("application/octet-stream")
                .header("Content-Range", "bytes oops")
                .body("test".getBytes(StandardCharsets.UTF_8))
                .when().put(otherPath)
                .then().statusCode(400);
        given()
                .contentType("application/octet-stream")
                .header("Content-Range", "bytes oops")
                .body("test".getBytes(StandardCharsets.UTF_8))
                .when().put("/upload/storage/v1/b/" + OTHER_BUCKET + "/o?uploadType=resumable&upload_id=no-such-upload")
                .then().statusCode(400);

        given()
                .header("Content-Range", "bytes */6")
                .when().put(sessionPath(uploadId))
                .then().statusCode(308)
                .header("Range", equalTo(null));

        given()
                .contentType("application/octet-stream")
                .header("Content-Range", "bytes 0-5/6")
                .body("testok".getBytes(StandardCharsets.UTF_8))
                .when().put(sessionPath(uploadId))
                .then().statusCode(200)
                .body("bucket", equalTo(BUCKET));

        given()
                .header("Content-Range", "bytes */6")
                .when().put(otherPath)
                .then().statusCode(404);

        given()
                .when().get("/storage/v1/b/" + OTHER_BUCKET + "/o/other-path-obj")
                .then().statusCode(404);
        given()
                .when().get("/storage/v1/b/" + BUCKET + "/o/other-path-obj?alt=media")
                .then().statusCode(200)
                .body(equalTo("testok"));
    }

    @Test
    void deleteOnAnUnknownSessionIsNotFound() {
        ensureBucket();
        given()
                .header("Content-Length", "0")
                .when().delete(sessionPath("does-not-exist"))
                .then().statusCode(404);
    }

    @Test
    void unknownUploadIdIsNotFound() {
        ensureBucket();
        given()
                .contentType("application/octet-stream")
                .header("Content-Range", "bytes 0-3/6")
                .body("test".getBytes(StandardCharsets.UTF_8))
                .when().post(sessionPath("does-not-exist"))
                .then().statusCode(404);
    }
}
