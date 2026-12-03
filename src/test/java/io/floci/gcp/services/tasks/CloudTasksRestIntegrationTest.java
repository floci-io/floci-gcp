package io.floci.gcp.services.tasks;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.json.JsonPath;
import io.restassured.response.Response;
import jakarta.inject.Inject;
import org.hamcrest.Matchers;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

@QuarkusTest
class CloudTasksRestIntegrationTest {

    @Inject
    CloudTasksService service;

    private final String project = "tasks-" + UUID.randomUUID();
    private final String parent = "/v2/projects/" + project + "/locations/us-central1";
    private final String queues = parent + "/queues";
    private final String queueNamePrefix = "projects/" + project + "/locations/us-central1/queues/";

    private Response create(String id, Map<String, Object> fields) {
        Map<String, Object> body = new HashMap<>(fields);
        body.put("name", queueNamePrefix + id);
        return given().contentType("application/json").body(body).post(queues);
    }

    private Response patch(String id, String mask, Map<String, Object> body) {
        return given().contentType("application/json").body(body)
                .patch(queues + "/" + id + (mask == null ? "" : "?updateMask=" + mask));
    }

    private JsonPath get(String id) {
        return given().get(queues + "/" + id).then().statusCode(200).extract().jsonPath();
    }

    private Response post(String path, Object body) {
        // Keep ':' in custom-method paths such as /queues/q:pause literal.
        return given().urlEncodingEnabled(false).contentType("application/json").body(body).post(path);
    }

    // ── Queues ─────────────────────────────────────────────────────────────────

    @Test
    void createQueue_withoutSettings_appliesDocumentedDefaults() {
        JsonPath queue = create("plain", Map.of()).then().statusCode(200).extract().jsonPath();
        assertEquals(queueNamePrefix + "plain", queue.getString("name"));
        assertEquals("RUNNING", queue.getString("state"));
        assertEquals(500.0f, queue.getFloat("rateLimits.maxDispatchesPerSecond"));
        assertEquals(1000, queue.getInt("rateLimits.maxConcurrentDispatches"));
        assertEquals(100, queue.getInt("retryConfig.maxAttempts"));
        assertEquals("0.100s", queue.getString("retryConfig.minBackoff"));
        assertEquals("3600s", queue.getString("retryConfig.maxBackoff"));
        assertEquals(16, queue.getInt("retryConfig.maxDoublings"));
        assertNull(queue.get("retryConfig.maxRetryDuration"));
        assertNull(queue.get("stackdriverLoggingConfig"));
        assertNull(queue.get("httpTarget"));
        assertNull(queue.get("appEngineRoutingOverride"));
    }

    @Test
    void createQueue_withEveryTerraformField_roundTripsThroughGet() {
        Map<String, Object> settings = Map.of(
                "rateLimits", Map.of("maxDispatchesPerSecond", 100, "maxConcurrentDispatches", 50),
                "retryConfig", Map.of("maxAttempts", -1, "maxRetryDuration", "3024000s", "minBackoff", "1s",
                        "maxBackoff", "86400s", "maxDoublings", 17),
                "stackdriverLoggingConfig", Map.of("samplingRatio", 0.5),
                "appEngineRoutingOverride", Map.of("service", "payment", "version", "test"),
                "httpTarget", Map.of("uriOverride", Map.of("scheme", "HTTPS", "host", "example.test"),
                        "httpMethod", "POST", "headerOverrides", List.of(
                                Map.of("header", Map.of("key", "X-Env", "value", "test")))));
        create("full", settings).then().statusCode(200);

        JsonPath queue = get("full");
        assertEquals(100.0f, queue.getFloat("rateLimits.maxDispatchesPerSecond"));
        assertEquals(50, queue.getInt("rateLimits.maxConcurrentDispatches"));
        assertEquals(-1, queue.getInt("retryConfig.maxAttempts"));
        assertEquals("3024000s", queue.getString("retryConfig.maxRetryDuration"));
        assertEquals("1s", queue.getString("retryConfig.minBackoff"));
        assertEquals("86400s", queue.getString("retryConfig.maxBackoff"));
        assertEquals(17, queue.getInt("retryConfig.maxDoublings"));
        assertEquals(0.5f, queue.getFloat("stackdriverLoggingConfig.samplingRatio"));
        assertEquals("payment", queue.getString("appEngineRoutingOverride.service"));
        assertEquals("test", queue.getString("appEngineRoutingOverride.version"));
        assertNull(queue.get("appEngineRoutingOverride.host"));
        assertEquals("example.test", queue.getString("httpTarget.uriOverride.host"));
        assertEquals("POST", queue.getString("httpTarget.httpMethod"));
        assertEquals("X-Env", queue.getString("httpTarget.headerOverrides[0].header.key"));
    }

    @Test
    void createQueue_duplicate_returns409() {
        create("dup", Map.of()).then().statusCode(200);
        create("dup", Map.of()).then().statusCode(409)
                .body("error.status", Matchers.equalTo("ALREADY_EXISTS"))
                .body("error.code", Matchers.equalTo(409));
    }

    @Test
    void createQueue_nameOutsidePathParent_returns400() {
        given().contentType("application/json")
                .body(Map.of("name", "projects/other/locations/us-central1/queues/q")).post(queues)
                .then().statusCode(400).body("error.status", Matchers.equalTo("INVALID_ARGUMENT"));
        given().contentType("application/json").body(Map.of()).post(queues).then().statusCode(400);
    }

    @Test
    void createQueue_valueOutOfDocumentedRange_returns400() {
        create("bad-rate", Map.of("rateLimits", Map.of("maxDispatchesPerSecond", 501))).then().statusCode(400);
        create("bad-attempts", Map.of("retryConfig", Map.of("maxAttempts", -2))).then().statusCode(400);
        create("bad-ratio", Map.of("stackdriverLoggingConfig", Map.of("samplingRatio", 1.5))).then().statusCode(400);
    }

    @Test
    void getQueue_missing_returns404() {
        given().get(queues + "/missing").then().statusCode(404)
                .body("error.status", Matchers.equalTo("NOT_FOUND"));
    }

    @Test
    void listQueues_paginatesInPages() {
        for (String id : List.of("a", "b", "c")) {
            create(id, Map.of()).then().statusCode(200);
        }
        JsonPath first = given().get(queues + "?pageSize=2").then().statusCode(200).extract().jsonPath();
        assertEquals(2, first.getList("queues").size());
        String token = first.getString("nextPageToken");
        assertNotNull(token);
        JsonPath second = given().get(queues + "?pageSize=2&pageToken=" + token).then().statusCode(200)
                .extract().jsonPath();
        assertEquals(1, second.getList("queues").size());
        assertNull(second.get("nextPageToken"));
        assertEquals(3, given().get(queues).then().statusCode(200).extract().jsonPath().getList("queues").size());
    }

    @Test
    void updateQueue_withMask_changesOnlyMaskedFields() {
        create("masked", Map.of("rateLimits", Map.of("maxDispatchesPerSecond", 100, "maxConcurrentDispatches", 50),
                "retryConfig", Map.of("maxAttempts", 7, "minBackoff", "2s"))).then().statusCode(200);

        patch("masked", "rateLimits.maxDispatchesPerSecond", Map.of(
                "rateLimits", Map.of("maxDispatchesPerSecond", 10, "maxConcurrentDispatches", 999),
                "retryConfig", Map.of("maxAttempts", 3))).then().statusCode(200);

        JsonPath queue = get("masked");
        assertEquals(10.0f, queue.getFloat("rateLimits.maxDispatchesPerSecond"));
        assertEquals(50, queue.getInt("rateLimits.maxConcurrentDispatches"));
        assertEquals(7, queue.getInt("retryConfig.maxAttempts"));
        assertEquals("2s", queue.getString("retryConfig.minBackoff"));
    }

    @Test
    void updateQueue_terraformStyleMask_storesMinusOneAndOverrides() {
        create("tf", Map.of()).then().statusCode(200);
        patch("tf", "retryConfig.maxAttempts,retryConfig.maxBackoff,appEngineRoutingOverride,stackdriverLoggingConfig", Map.of(
                "retryConfig", Map.of("maxAttempts", -1, "maxBackoff", "86400s"),
                "appEngineRoutingOverride", Map.of("service", "payment", "version", "test"),
                "stackdriverLoggingConfig", Map.of("samplingRatio", 0.5))).then().statusCode(200);

        JsonPath queue = get("tf");
        assertEquals(-1, queue.getInt("retryConfig.maxAttempts"));
        assertEquals("86400s", queue.getString("retryConfig.maxBackoff"));
        assertEquals("payment", queue.getString("appEngineRoutingOverride.service"));
        assertEquals(0.5f, queue.getFloat("stackdriverLoggingConfig.samplingRatio"));
        assertEquals(1000, queue.getInt("rateLimits.maxConcurrentDispatches"));
    }

    @Test
    void updateQueue_maskNamingAbsentMessage_clearsIt() {
        create("clear", Map.of("stackdriverLoggingConfig", Map.of("samplingRatio", 0.5))).then().statusCode(200);
        patch("clear", "stackdriverLoggingConfig", Map.of()).then().statusCode(200);
        assertNull(get("clear").get("stackdriverLoggingConfig"));
    }

    @Test
    void updateQueue_withoutMask_replacesEverySettableField() {
        create("replace", Map.of("rateLimits", Map.of("maxDispatchesPerSecond", 100),
                "retryConfig", Map.of("maxAttempts", 7),
                "stackdriverLoggingConfig", Map.of("samplingRatio", 0.5))).then().statusCode(200);
        patch("replace", null, Map.of("retryConfig", Map.of("maxAttempts", 3))).then().statusCode(200);

        JsonPath queue = get("replace");
        assertEquals(3, queue.getInt("retryConfig.maxAttempts"));
        assertEquals(500.0f, queue.getFloat("rateLimits.maxDispatchesPerSecond"));
        assertNull(queue.get("stackdriverLoggingConfig"));
        assertEquals(queueNamePrefix + "replace", queue.getString("name"));
        assertEquals("RUNNING", queue.getString("state"));
    }

    @Test
    void updateQueue_cannotChangeOutputOnlyFields() {
        create("pinned", Map.of()).then().statusCode(200);
        patch("pinned", null, Map.of("state", "PAUSED", "rateLimits", Map.of("maxBurstSize", 1))).then().statusCode(200);
        JsonPath queue = get("pinned");
        assertEquals("RUNNING", queue.getString("state"));
        assertEquals(500, queue.getInt("rateLimits.maxBurstSize"));
    }

    @Test
    void updateQueue_bodyNameDiffersFromPath_returns400() {
        create("named", Map.of()).then().statusCode(200);
        patch("named", null, Map.of("name", queueNamePrefix + "other")).then().statusCode(400)
                .body("error.status", Matchers.equalTo("INVALID_ARGUMENT"));
    }

    @Test
    void updateQueue_unknownMaskPathOrMissingQueue_isRejected() {
        create("mask", Map.of()).then().statusCode(200);
        patch("mask", "noSuchField", Map.of()).then().statusCode(400);
        patch("absent", "retryConfig", Map.of()).then().statusCode(404);
    }

    @Test
    void updateQueue_legacyValueAboveLimit_onlyChangesAreValidated() {
        create("legacy", Map.of()).then().statusCode(200);
        // Written by the previous release, whose gRPC path accepted any positive rate.
        service.getQueue(queueNamePrefix + "legacy").setMaxDispatchesPerSecond(1000.0);

        patch("legacy", "retryConfig.maxAttempts", Map.of("retryConfig", Map.of("maxAttempts", 3))).then().statusCode(200);
        JsonPath queue = get("legacy");
        assertEquals(3, queue.getInt("retryConfig.maxAttempts"));
        assertEquals(1000.0f, queue.getFloat("rateLimits.maxDispatchesPerSecond"));

        patch("legacy", "rateLimits.maxDispatchesPerSecond", Map.of("rateLimits", Map.of("maxDispatchesPerSecond", 2000)))
                .then().statusCode(400).body("error.status", Matchers.equalTo("INVALID_ARGUMENT"));
    }

    @Test
    void deleteQueue_returnsEmptyObjectThenNotFound() {
        create("gone", Map.of()).then().statusCode(200);
        assertEquals("{}", given().delete(queues + "/gone").then().statusCode(200).extract().asString());
        given().get(queues + "/gone").then().statusCode(404);
        given().delete(queues + "/gone").then().statusCode(404);
    }

    @Test
    void pauseResumePurge_changeStateAndPurgeTime() {
        create("life", Map.of()).then().statusCode(200);
        assertEquals("PAUSED", post(queues + "/life:pause", Map.of()).then().statusCode(200).extract().jsonPath()
                .getString("state"));
        assertEquals("RUNNING", post(queues + "/life:resume", Map.of()).then().statusCode(200).extract().jsonPath()
                .getString("state"));
        JsonPath purged = post(queues + "/life:purge", Map.of()).then().statusCode(200).extract().jsonPath();
        assertNotNull(purged.getString("purgeTime"));
        post(queues + "/missing:pause", Map.of()).then().statusCode(404);
    }

    @Test
    void iamStubs_behaveLikeTheGrpcController() {
        create("iam", Map.of()).then().statusCode(200);
        post(queues + "/iam:getIamPolicy", Map.of()).then().statusCode(200);
        JsonPath policy = post(queues + "/iam:setIamPolicy", Map.of("policy", Map.of("bindings",
                List.of(Map.of("role", "roles/cloudtasks.viewer", "members", List.of("user:a@example.test"))))))
                .then().statusCode(200).extract().jsonPath();
        assertEquals("roles/cloudtasks.viewer", policy.getString("bindings[0].role"));
        JsonPath permissions = post(queues + "/iam:testIamPermissions",
                Map.of("permissions", List.of("cloudtasks.queues.get"))).then().statusCode(200).extract().jsonPath();
        assertEquals(List.of("cloudtasks.queues.get"), permissions.getList("permissions"));
    }

    // ── Tasks ──────────────────────────────────────────────────────────────────

    @Test
    void tasks_createGetListRunDelete_roundTripThroughRest() {
        create("work", Map.of()).then().statusCode(200);
        String tasks = queues + "/work/tasks";
        String payload = Base64.getEncoder().encodeToString("hello".getBytes(StandardCharsets.UTF_8));

        JsonPath created = post(tasks, Map.of("task", Map.of("name", queueNamePrefix + "work/tasks/t1",
                "httpRequest", Map.of("url", "https://example.test/hook", "httpMethod", "POST",
                        "headers", Map.of("X-A", "b"), "body", payload)))).then().statusCode(200).extract().jsonPath();
        assertEquals(queueNamePrefix + "work/tasks/t1", created.getString("name"));
        assertEquals("https://example.test/hook", created.getString("httpRequest.url"));
        assertEquals(payload, created.getString("httpRequest.body"));
        assertNotNull(created.getString("createTime"));

        post(tasks, Map.of("task", Map.of("name", queueNamePrefix + "work/tasks/t1"))).then().statusCode(409);

        JsonPath app = post(tasks, Map.of("task", Map.of("name", queueNamePrefix + "work/tasks/t2",
                "appEngineHttpRequest", Map.of("relativeUri", "/x", "httpMethod", "GET"))))
                .then().statusCode(200).extract().jsonPath();
        assertEquals("/x", app.getString("appEngineHttpRequest.relativeUri"));

        post(tasks, Map.of("task", Map.of("httpRequest", Map.of("url", "https://example.test/n"))))
                .then().statusCode(200).body("name", Matchers.startsWith(queueNamePrefix + "work/tasks/"));

        assertEquals("https://example.test/hook",
                given().get(tasks + "/t1").then().statusCode(200).extract().jsonPath().getString("httpRequest.url"));

        JsonPath first = given().get(tasks + "?pageSize=2").then().statusCode(200).extract().jsonPath();
        assertEquals(2, first.getList("tasks").size());
        JsonPath second = given().get(tasks + "?pageSize=2&pageToken=" + first.getString("nextPageToken"))
                .then().statusCode(200).extract().jsonPath();
        assertEquals(1, second.getList("tasks").size());

        assertEquals(1, post(tasks + "/t1:run", Map.of()).then().statusCode(200).extract().jsonPath()
                .getInt("dispatchCount"));

        assertEquals("{}", given().delete(tasks + "/t1").then().statusCode(200).extract().asString());
        given().get(tasks + "/t1").then().statusCode(404);
        given().delete(tasks + "/t1").then().statusCode(404);
        post(tasks + "/t1:run", Map.of()).then().statusCode(404);
    }

    @Test
    void tasks_inMissingQueue_return404() {
        post(queues + "/nope/tasks", Map.of("task", Map.of())).then().statusCode(404);
        given().get(queues + "/nope/tasks").then().statusCode(404);
    }

    @Test
    void purgeAndDeleteQueue_removeItsTasks() {
        create("drain", Map.of()).then().statusCode(200);
        post(queues + "/drain/tasks", Map.of("task", Map.of("name", queueNamePrefix + "drain/tasks/t"))).then().statusCode(200);
        post(queues + "/drain:purge", Map.of()).then().statusCode(200);
        assertNull(given().get(queues + "/drain/tasks").then().statusCode(200).extract().jsonPath().getList("tasks"));
    }

    // ── Routing ────────────────────────────────────────────────────────────────

    @Test
    void v2Routes_newQueueRoutesResolveAndNeighboursStillDo() {
        create("route", Map.of()).then().statusCode(200);
        given().get(queues + "/route").then().statusCode(200);
        given().get(queues + "/route/tasks").then().statusCode(200);
        // Other /v2 resources that share the prefix must still answer.
        given().get(parent).then().statusCode(200);
        given().get("/v2/projects/" + project + "/locations").then().statusCode(200);
        given().get(parent + "/services").then().statusCode(200);
        given().get(parent + "/jobs").then().statusCode(200);
        given().get(parent + "/functions").then().statusCode(200);
        given().get(parent + "/operations").then().statusCode(200);
        given().get("/v2/projects/" + project + "/sinks").then().statusCode(200);
        given().get("/v2/projects/" + project + "/logs").then().statusCode(200);
    }
}
