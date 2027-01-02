package io.floci.gcp.services.cloudrun;

import com.google.cloud.run.v2.Revision;
import com.google.cloud.run.v2.Service;
import com.google.common.hash.Hashing;
import io.floci.gcp.core.common.GcpException;
import io.floci.gcp.core.common.ProjectNumbers;
import io.floci.gcp.core.common.ProtoJson;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.Response;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.floci.gcp.services.cloudrun.CloudRunExecutionRestIntegrationTest.assertHttpEventuallyContains;
import static io.floci.gcp.services.cloudrun.CloudRunExecutionRestIntegrationTest.deleteServiceIfPresent;
import static io.floci.gcp.services.cloudrun.CloudRunExecutionRestIntegrationTest.waitOperation;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

@QuarkusTest
@TestProfile(CloudRunSecretExecutionIntegrationTest.ExecutionProfile.class)
class CloudRunSecretExecutionIntegrationTest {

    private static final String SERVICES = "/v2/projects/run-secrets/locations/us-central1/services";
    private static final String SECRETS = "/v1/projects/run-secrets/secrets";
    private static final String DOMAIN = "@run-secrets.iam.gserviceaccount.com";

    @Inject
    CloudRunRuntimeService runtime;

    @BeforeAll
    static void requireDocker() {
        CloudRunExecutionRestIntegrationTest.requireDocker();
    }

    @AfterEach
    void cleanUpService() {
        for (String id : List.of("worker", "first", "second", "denied")) {
            deleteServiceIfPresent("run-secrets", "us-central1", id);
        }
    }

    @Test
    void rechecksRevokedAccessBeforeStartup() {
        String account = "revoked" + DOMAIN;
        createSecret(SECRETS, "revoked", account);
        Revision revision = ProtoJson.merge("""
                {"serviceAccount":"%s","containers":[{"image":"busybox:1.37.0","env":[{"name":"TOKEN",
                  "valueSource":{"secretKeyRef":{"secret":"revoked","version":"1"}}}]}]}
                """.formatted(account), Revision.newBuilder()).build();
        runtime.checkSecretAccess("run-secrets", revision, revision.getContainers(0).getEnv(0));
        policy(SECRETS + "/revoked", List.of());
        GcpException failure = assertThrows(GcpException.class, () -> runtime.buildSpec("run-secrets", "us-central1",
                Service.getDefaultInstance(), revision, revision.getContainers(0), 8080, "unused"));
        assertEquals(403, failure.getHttpStatus());
    }

    @Test
    void injectsSecretAtServiceStartup() {
        String account = ProjectNumbers.of("run-secrets") + "-compute@developer.gserviceaccount.com";
        String first = createSecret(SECRETS, "token", account);
        String second = UUID.randomUUID().toString();
        Response created = given().contentType("application/json").queryParam("serviceId", "worker")
                .body(worker("", "token", "latest", first)).post(SERVICES);
        String revision = ready(created, first);
        assertWorker("worker");
        addVersion(SECRETS + "/token", second);
        assertWorker("worker");
        String pinned = ready(replaceWorker("token", "1", first), first);
        assertNotEquals(revision, pinned);
        assertWorker("worker");
        String latest = ready(replaceWorker("token", "latest", second), second);
        assertNotEquals(pinned, latest);
        assertWorker("worker");

        for (String action : List.of("disable", "destroy")) {
            given().urlEncodingEnabled(false).contentType("application/json").body("{}")
                    .post(SECRETS + "/token/versions/2:" + action).then().statusCode(200);
            assertFailedReplacement("token", "latest", second);
        }
        assertFailedReplacement("token", "9", second);
        given().delete(SECRETS + "/token").then().statusCode(200);
        assertEquals(403, replaceWorker("token", "1", first).statusCode());
        policy("/v1/projects/empty-vault", List.of(binding("roles/secretmanager.secretAccessor", account)));
        assertFailedReplacement("projects/empty-vault/secrets/absent", "1", first);
        given().get(SERVICES + "/worker").then().body("latestReadyRevision", equalTo(latest));
    }

    private static void assertFailedReplacement(String secret, String version, String fixture) {
        Response operation = replaceWorker(secret, version, fixture);
        assertEquals(200, operation.statusCode());
        Response result = waitOperation(operation.path("name"));
        assertFalse(result.asString().contains(fixture));
        result.then().body("error.code", notNullValue());
        assertWorker("worker");
    }

    private static Response replaceWorker(String secret, String version, String fixture) {
        return given().contentType("application/json").queryParam("updateMask", "template")
                .body(worker("", secret, version, fixture)).patch(SERVICES + "/worker");
    }

    private static void assertWorker(String id) {
        assertHttpEventuallyContains("/run" + SERVICES + "/" + id + "/", Map.of(), "match");
    }

    private static String ready(Response operation, String fixture) {
        assertFalse(operation.asString().contains(fixture));
        assertEquals(200, operation.statusCode());
        Response result = waitOperation(operation.path("name"));
        assertFalse(result.asString().contains(fixture));
        return result.then().body("response.latestReadyRevision", notNullValue())
                .body("error", nullValue()).extract().path("response.latestReadyRevision");
    }

    @Test
    void checksRuntimeIdentityBeforePublishing() {
        String deployer = token("deployer");
        String reader = token("observer");
        policy("/v1/projects/run-secrets", List.of(binding("roles/run.admin", "deployer" + DOMAIN),
                binding("roles/run.viewer", "observer" + DOMAIN),
                binding("roles/secretmanager.admin", "deployer" + DOMAIN)));
        String first = createSecret(SECRETS, "alpha", "first" + DOMAIN);
        String second = createSecret("/v1/projects/run-vault/secrets", "beta", "second" + DOMAIN);
        String cross = "projects/" + ProjectNumbers.of("run-vault") + "/secrets/beta";
        for (String id : List.of("first", "second")) {
            boolean own = id.equals("first");
            String secret = own ? "alpha" : cross;
            String fixture = own ? first : second;
            String service = SERVICES + "/" + id;
            Response created = given().header("Authorization", deployer).contentType("application/json")
                    .queryParam("serviceId", id).body(worker(id + DOMAIN, secret, "1", fixture)).post(SERVICES);
            String revision = ready(created, fixture);
            assertWorker(id);
            Map<String, Object> sibling = worker(id + DOMAIN, own ? cross : "alpha", "1", fixture);
            Response denied = given().header("Authorization", deployer).contentType("application/json")
                    .queryParam("updateMask", "template").body(sibling).patch(service);
            assertEquals(403, denied.statusCode());
            Response read = given().header("Authorization", reader).get(service);
            Response stored = given().header("Authorization", reader).get("/v2/" + revision);
            for (Response response : List.of(read, stored)) {
                assertFalse(response.asString().contains(first));
                assertFalse(response.asString().contains(second));
            }
            String selector = "containers[0].env[1].valueSource.secretKeyRef.secret";
            read.then().statusCode(200).body("latestCreatedRevision", equalTo(revision))
                    .body("template." + selector, equalTo(secret));
            stored.then().statusCode(200).body(selector, equalTo(secret));
            assertWorker(id);
        }
        Response denied = given().header("Authorization", deployer).contentType("application/json")
                .queryParam("serviceId", "denied").body(worker("second" + DOMAIN, "alpha", "1", first))
                .post(SERVICES);
        assertEquals(403, denied.statusCode());
        given().header("Authorization", reader).get(SERVICES + "/denied").then().statusCode(404);
    }

    private static String token(String id) {
        given().contentType("application/json").body(Map.of("accountId", id))
                .post("/v1/projects/run-secrets/serviceAccounts").then().statusCode(200);
        String token = given().urlEncodingEnabled(false).contentType("application/json")
                .body(Map.of("scope", List.of("https://www.googleapis.com/auth/cloud-platform")))
                .post("/v1/projects/-/serviceAccounts/" + id + DOMAIN + ":generateAccessToken")
                .then().statusCode(200).extract().path("accessToken");
        return "Bearer " + token;
    }

    private static String createSecret(String parent, String id, String account) {
        String fixture = UUID.randomUUID().toString();
        given().contentType("application/json").queryParam("secretId", id)
                .body(Map.of("replication", Map.of("automatic", Map.of())))
                .post(parent).then().statusCode(200);
        addVersion(parent + "/" + id, fixture);
        policy(parent + "/" + id, List.of(binding("roles/secretmanager.secretAccessor", account),
                binding("roles/secretmanager.secretAccessor", "deployer" + DOMAIN)));
        return fixture;
    }

    private static Map<String, Object> binding(String role, String email) {
        return Map.of("role", role, "members", List.of("serviceAccount:" + email));
    }

    private static void policy(String resource, List<Map<String, Object>> bindings) {
        given().urlEncodingEnabled(false).contentType("application/json")
                .body(Map.of("policy", Map.of("bindings", bindings)))
                .post(resource + ":setIamPolicy").then().statusCode(200);
    }

    private static void addVersion(String secret, String fixture) {
        String data = Base64.getEncoder().encodeToString(fixture.getBytes(StandardCharsets.UTF_8));
        Response response = given().urlEncodingEnabled(false).contentType("application/json")
                .body(Map.of("payload", Map.of("data", data)))
                .post(secret + ":addVersion");
        assertEquals(200, response.statusCode());
    }

    private static Map<String, Object> worker(String account, String secret, String version, String fixture) {
        String digest = Hashing.sha256().hashString(fixture, StandardCharsets.UTF_8).toString();
        String script = """
                mkdir /site
                if [ "$(printf %%s "$TOKEN" | sha256sum | cut -d' ' -f1)" = "%s" ] &&
                   [ "$PLAIN" = ordinary ] && [ "$K_SERVICE" = "$K_CONFIGURATION" ] &&
                   [ -n "$K_REVISION" ]; then echo match >/site/index.html; fi
                exec httpd -f -p "$PORT" -h /site
                """.formatted(digest);
        return Map.of("template", Map.of("serviceAccount", account, "containers", List.of(Map.of(
                "image", "busybox:1.37.0", "command", List.of("sh", "-c"), "args", List.of(script),
                "env", List.of(Map.of("name", "PLAIN", "value", "ordinary"),
                        Map.of("name", "TOKEN", "valueSource", Map.of("secretKeyRef",
                                Map.of("secret", secret, "version", version))))))));
    }

    public static class ExecutionProfile extends CloudRunExecutionRestIntegrationTest.ExecutionProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            Map<String, String> config = new HashMap<>(super.getConfigOverrides());
            config.put("floci-gcp.services.iam.authorization-mode", "enforce");
            return config;
        }
    }
}
