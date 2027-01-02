package io.floci.gcp.services.cloudrun;

import com.google.cloud.run.v2.Revision;
import com.google.cloud.run.v2.Service;
import com.google.common.hash.Hashing;
import com.google.rpc.Code;
import io.floci.gcp.core.common.GcpException;
import io.floci.gcp.core.common.ProjectNumbers;
import io.floci.gcp.core.common.ProtoJson;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.Response;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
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
import static org.hamcrest.Matchers.containsString;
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

    private String deployer;
    private String observer;
    private String defaultDeployer;

    @BeforeEach
    void configureDeploymentPermissions() {
        deployer = token("deployer");
        observer = token("observer");
        defaultDeployer = token("default-user");
        policy("/v1/projects/run-secrets", List.of(binding("roles/run.admin", "deployer" + DOMAIN),
                binding("roles/run.viewer", "observer" + DOMAIN),
                binding("roles/run.admin", "default-user" + DOMAIN),
                binding("roles/iam.serviceAccountUser", "default-user" + DOMAIN),
                binding("roles/secretmanager.admin", "deployer" + DOMAIN)));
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
        grantAttachment("revoked");
        given().header("Authorization", deployer).contentType("application/json")
                .queryParam("validateOnly", true).queryParam("serviceId", "revoked")
                .body(worker(account, "revoked", "1", "unused")).post(SERVICES).then().statusCode(200);
        policy(SECRETS + "/revoked", List.of());
        GcpException failure = assertThrows(GcpException.class, () -> runtime.start("run-secrets", "us-central1",
                Service.getDefaultInstance(), revision));
        assertEquals(403, failure.getHttpStatus());
    }

    @Test
    void injectsSecretAtServiceStartup() {
        String account = ProjectNumbers.of("run-secrets") + "-compute@developer.gserviceaccount.com";
        String first = createSecret(SECRETS, "token", account);
        String second = UUID.randomUUID().toString();
        given().header("Authorization", deployer).contentType("application/json")
                .queryParam("serviceId", "worker").body(worker("", "token", "latest", first))
                .post(SERVICES).then().statusCode(403);
        Response created = given().header("Authorization", defaultDeployer)
                .contentType("application/json").queryParam("serviceId", "worker")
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
            assertFailedReplacement("token", "latest", second, Code.FAILED_PRECONDITION,
                    action.equals("disable") ? "DISABLED" : "DESTROYED");
        }
        assertFailedReplacement("token", "9", second, Code.NOT_FOUND, "token/versions/9");
        given().delete(SECRETS + "/token").then().statusCode(200);
        assertEquals(403, replaceWorker("token", "1", first).statusCode());
        policy("/v1/projects/empty-vault", List.of(binding("roles/secretmanager.secretAccessor", account)));
        assertFailedReplacement("projects/empty-vault/secrets/absent", "1", first, Code.NOT_FOUND, "absent");
        given().get(SERVICES + "/worker").then().body("latestReadyRevision", equalTo(latest));
    }

    private void assertFailedReplacement(String secret, String version, String fixture, Code code, String detail) {
        Response operation = replaceWorker(secret, version, fixture);
        assertEquals(200, operation.statusCode());
        Response result = waitOperation(operation.path("name"));
        assertFalse(result.asString().contains(fixture));
        result.then().body("error.code", equalTo(code.getNumber())).body("error.message", containsString(detail));
        assertWorker("worker");
    }

    private Response replaceWorker(String secret, String version, String fixture) {
        return given().header("Authorization", defaultDeployer).contentType("application/json")
                .queryParam("updateMask", "template")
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
        grantAttachment("first");
        grantAttachment("second");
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
            Response read = given().header("Authorization", observer).get(service);
            Response stored = given().header("Authorization", observer).get("/v2/" + revision);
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
        given().header("Authorization", observer).get(SERVICES + "/denied").then().statusCode(404);
    }

    @Test
    void deploymentNeedsPermissionToAttachTheAccountEvenWhenItCanReadTheSecret() {
        String account = "restricted" + DOMAIN;
        createAccount("restricted");
        String fixture = createSecret(SECRETS, "restricted", account);
        Map<String, Object> template = worker(account, "restricted", "1", fixture);
        for (String caller : List.of(deployer, "Bearer external")) {
            Response denied = given().header("Authorization", caller).contentType("application/json")
                    .queryParam("serviceId", "denied").body(template).post(SERVICES);
            assertEquals(403, denied.statusCode());
        }
        given().contentType("application/json").queryParam("serviceId", "denied").body(template)
                .post(SERVICES).then().statusCode(403);
        given().header("Authorization", observer).get(SERVICES + "/denied").then().statusCode(404);

        String path = "/v1/projects/run-secrets/serviceAccounts/" + account;
        policy(path, List.of(binding("roles/iam.serviceAccountUser", "deployer" + DOMAIN)));
        Response created = given().header("Authorization", deployer).contentType("application/json")
                .queryParam("serviceId", "worker").body(template).post(SERVICES);
        String revision = ready(created, fixture);
        policy(path, List.of());
        given().header("Authorization", deployer).contentType("application/json").queryParam("updateMask", "template")
                .body(template).patch(SERVICES + "/worker").then().statusCode(403);
        given().header("Authorization", observer).get(SERVICES + "/worker").then()
                .statusCode(200).body("latestCreatedRevision", equalTo(revision));
        assertWorker("worker");
    }

    @Test
    void checksAttachmentInTheRuntimeAccountsProject() {
        String account = "foreign@run-foreign.iam.gserviceaccount.com";
        String parent = "/v1/projects/run-foreign/serviceAccounts";
        String fixture = createSecret(SECRETS, "foreign", account);
        Map<String, Object> template = worker(account, "foreign", "1", fixture);
        validateAttachment(template, 403);
        given().contentType("application/json").body(Map.of("accountId", "foreign"))
                .post(parent).then().statusCode(200);
        validateAttachment(template, 403);
        policy(parent + "/" + account, List.of(binding("roles/iam.serviceAccountUser", "default-user" + DOMAIN)));
        validateAttachment(template, 200);
        given().urlEncodingEnabled(false).contentType("application/json").body(Map.of())
                .post(parent + "/" + account + ":disable").then().statusCode(200);
        validateAttachment(template, 403);
    }

    @Test
    void rejectsReservedOrAmbiguousSecretNamesBeforeDeployment() {
        String fixture = createSecret(SECRETS, "names",
                ProjectNumbers.of("run-secrets") + "-compute@developer.gserviceaccount.com");
        Map<String, Object> reference = Map.of("secretKeyRef", Map.of("secret", "names", "version", "1"));
        for (String name : List.of("PORT", "K_SERVICE", "K_REVISION", "K_CONFIGURATION", "X_GOOGLE_TEST",
                "A".repeat(32769))) {
            validateAttachment(templateWithEnv(List.of(Map.of("name", name, "valueSource", reference))), 400);
        }
        validateAttachment(templateWithEnv(List.of(Map.of("name", "A".repeat(32768), "valueSource", reference))), 200);
        Map<String, Object> secret = Map.of("name", "TOKEN", "valueSource", reference);
        Map<String, Object> literal = Map.of("name", "TOKEN", "value", "ordinary");
        Map<String, Object> malformed = Map.of("name", "TOKEN=ordinary", "value", "x");
        validateAttachment(templateWithEnv(List.of(malformed, secret)), 400);
        validateAttachment(templateWithEnv(List.of(secret, malformed)), 400);
        validateAttachment(templateWithEnv(List.of(secret, literal)), 400);
        validateAttachment(templateWithEnv(List.of(literal, secret)), 400);
        validateAttachment(templateWithEnv(List.of(secret, secret)), 400);
        validateAttachment(templateWithEnv(List.of(literal, literal)), 200);
        validateAttachment(worker("", "names", "1", fixture), 200);
    }

    private static Map<String, Object> templateWithEnv(List<Map<String, Object>> env) {
        return Map.of("template", Map.of("containers", List.of(Map.of("image", "busybox:1.37.0", "env", env))));
    }

    private void validateAttachment(Map<String, Object> template, int expectedStatus) {
        given().header("Authorization", defaultDeployer).contentType("application/json")
                .queryParam("serviceId", "foreign").queryParam("validateOnly", true)
                .body(template).post(SERVICES).then().statusCode(expectedStatus);
    }

    private static void grantAttachment(String id) {
        createAccount(id);
        policy("/v1/projects/run-secrets/serviceAccounts/" + id + DOMAIN,
                List.of(binding("roles/iam.serviceAccountUser", "deployer" + DOMAIN)));
    }

    private static void createAccount(String id) {
        Response created = given().contentType("application/json").body(Map.of("accountId", id))
                .post("/v1/projects/run-secrets/serviceAccounts");
        if (created.statusCode() != 409) {
            assertEquals(200, created.statusCode());
        }
    }

    private static String token(String id) {
        createAccount(id);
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
