package io.floci.gcp.services.firebaseauth;

import io.floci.core.storage.StorageFactory;
import io.floci.gcp.services.credentials.CredentialAccessBoundaryRule;
import io.floci.gcp.services.credentials.CredentialTokenService;
import io.floci.gcp.services.credentials.StoredCredentialToken;
import io.floci.gcp.services.iam.IamService;
import io.floci.gcp.services.iam.model.StoredPolicy;
import io.floci.gcp.testing.IamEnforceProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ValidatableResponse;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.core.type.TypeReference;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.not;

@QuarkusTest
@TestProfile(IamEnforceProfile.class)
class FirebaseAuthIamEnforceIntegrationTest {

    private static final String HASH = "7k88Vg5B3_OrvJOiiusnasv0dLc=";
    private static final String SALT = "42xEE-ixf3L2lw==";
    private static final String REDACTED = "UkVEQUNURUQ=";
    private static final String OWNER = "Bearer owner";

    @Inject
    CredentialTokenService tokens;
    @Inject
    IamService iam;
    @Inject
    StorageFactory storageFactory;

    private String project;
    private String email;
    private String caller;

    @BeforeEach
    void setUp() {
        project = "fb-iam-" + UUID.randomUUID().toString().substring(0, 8);
        email = "caller@" + project + ".iam.gserviceaccount.com";
        caller = "Bearer " + tokens.mintImpersonatedToken(email, Instant.now().plusSeconds(300)).getTokenValue();
        post(OWNER, "accounts:batchCreate", Map.of("hashAlgorithm", "SCRYPT", "users", List.of(
                Map.of("localId", "with-password", "email", "a@example.com", "passwordHash", HASH, "salt", SALT),
                Map.of("localId", "without-password", "email", "b@example.com"))))
                .statusCode(200);
    }

    @Test
    void batchGetReturnsHashesWithGetHashConfig() {
        grant("roles/firebaseauth.admin", null);

        batchGet(caller).statusCode(200)
                .body("users[0].passwordHash", equalTo(HASH))
                .body("users[0].salt", equalTo(SALT));
    }

    @Test
    void batchGetRedactsHashesWithoutGetHashConfig() {
        grant("roles/firebaseauth.viewer", null);

        batchGet(caller).statusCode(200)
                .body("users", hasSize(2))
                .body("users[0].localId", equalTo("with-password"))
                .body("users[0].email", equalTo("a@example.com"))
                .body("users[0].passwordHash", equalTo(REDACTED))
                .body("users[0]", not(hasKey("salt")))
                .body("users[1].localId", equalTo("without-password"))
                .body("users[1]", not(hasKey("passwordHash")));

        batchGet(OWNER).statusCode(200)
                .body("users[0].passwordHash", equalTo(HASH))
                .body("users[0].salt", equalTo(SALT));
    }

    @Test
    void lookupAndUpdateRedactHashesEvenWithGetHashConfig() {
        grant("roles/firebaseauth.admin", null);

        post(caller, "accounts:lookup", Map.of("localId", List.of("with-password"))).statusCode(200)
                .body("users[0].passwordHash", equalTo(REDACTED))
                .body("users[0]", not(hasKey("salt")));
        post(caller, "accounts:update", Map.of("localId", "with-password", "displayName", "A")).statusCode(200)
                .body("passwordHash", equalTo(REDACTED));

        batchGet(caller).statusCode(200)
                .body("users[0].displayName", equalTo("A"))
                .body("users[0].passwordHash", equalTo(HASH));
    }

    @Test
    void callerWithoutGrantIsDeniedAndChangesNothing() {
        denied(batchGet(caller));
        denied(post(caller, "accounts:lookup", Map.of("localId", List.of("with-password"))));

        grant("roles/firebaseauth.viewer", null);
        denied(post(caller, "accounts", Map.of("localId", "new")));
        denied(post(caller, "accounts:batchCreate", Map.of("users", List.of(Map.of("localId", "new")))));
        denied(post(caller, "accounts:update", Map.of("localId", "with-password", "displayName", "A")));
        denied(post(caller, "accounts:delete", Map.of("localId", "with-password")));
        denied(post(caller, "accounts:batchDelete", Map.of("localIds", List.of("with-password"), "force", true)));
        given().urlEncodingEnabled(false).contentType("application/json").header("Authorization", caller)
                .body(Map.of("idToken", "x")).when().post(path(project) + ":createSessionCookie")
                .then().statusCode(403);

        batchGet(OWNER).statusCode(200)
                .body("users", hasSize(2))
                .body("users[0].localId", equalTo("with-password"))
                .body("users[0]", not(hasKey("displayName")));
    }

    @Test
    void grantDoesNotReachOtherProjects() {
        grant("roles/firebaseauth.admin", null);

        denied(given().urlEncodingEnabled(false).header("Authorization", caller)
                .when().get(path("other-" + project) + "/accounts:batchGet").then());
    }

    @Test
    void projectWithSlashIsRejected() {
        grant("roles/firebaseauth.admin", null);

        for (String malformed : List.of(project + "%2Fother", "%2F" + project)) {
            given().urlEncodingEnabled(false).header("Authorization", caller)
                    .when().get(path(malformed) + "/accounts:batchGet")
                    .then().statusCode(400).body("error.status", equalTo("INVALID_ARGUMENT"));
        }
    }

    @Test
    void conditionThatDoesNotMatchGrantsNothing() {
        grant("roles/firebaseauth.admin", "resource.name == 'projects/other'");
        denied(batchGet(caller));

        grant("roles/firebaseauth.admin", "resource.name == 'projects/" + project + "'");
        batchGet(caller).statusCode(200).body("users[0].passwordHash", equalTo(HASH));
    }

    @Test
    void customRoleDecidesWhetherHashesAreReadable() {
        String role = "projects/" + project + "/roles/userReader";
        given().contentType("application/json")
                .body(Map.of("roleId", "userReader", "role", Map.of("title", "User reader",
                        "includedPermissions", List.of("firebaseauth.users.get"))))
                .when().post("/v1/projects/" + project + "/roles").then().statusCode(200);
        grant(role, null);
        batchGet(caller).statusCode(200).body("users[0].passwordHash", equalTo(REDACTED));

        given().contentType("application/json")
                .body(Map.of("includedPermissions",
                        List.of("firebaseauth.users.get", "firebaseauth.configs.getHashConfig")))
                .when().patch("/v1/" + role + "?updateMask=includedPermissions").then().statusCode(200);
        batchGet(caller).statusCode(200).body("users[0].passwordHash", equalTo(HASH));
    }

    @Test
    void unknownExpiredAndRevokedTokensAreUnauthenticated() {
        grant("roles/firebaseauth.admin", null);
        String expired = CredentialTokenService.IMPERSONATED_TOKEN_PREFIX + UUID.randomUUID();
        storageFactory.createGlobal("credential-tokens", "credential-tokens.json",
                new TypeReference<Map<String, StoredCredentialToken>>() {}).put(expired, new StoredCredentialToken(
                        expired, StoredCredentialToken.TokenKind.IMPERSONATED, Instant.now().minusSeconds(1), null,
                        email, List.of()));

        unauthenticated(batchGet("Bearer " + CredentialTokenService.IMPERSONATED_TOKEN_PREFIX + "unknown"));
        unauthenticated(batchGet("Bearer " + expired));

        batchGet(caller).statusCode(200);
        tokens.revokeServiceAccountTokens(email);
        unauthenticated(batchGet(caller));
    }

    @Test
    void tokenIsRefusedWhileItsServiceAccountIsDisabled() {
        iam.createServiceAccount(project, "caller", "", "");
        grant("roles/firebaseauth.admin", null);
        String account = "/v1/projects/" + project + "/serviceAccounts/" + email;

        given().urlEncodingEnabled(false).contentType("application/json").body(Map.of())
                .when().post(account + ":disable").then().statusCode(200);
        unauthenticated(batchGet(caller));

        given().urlEncodingEnabled(false).contentType("application/json").body(Map.of())
                .when().post(account + ":enable").then().statusCode(200);
        batchGet(caller).statusCode(200);
    }

    @Test
    void downscopedTokenIsDenied() {
        grant("roles/firebaseauth.admin", null);
        String downscoped = tokens.mintDownscopedToken(caller.substring("Bearer ".length()), List.of(
                new CredentialAccessBoundaryRule("bucket", "", List.of("inRole:roles/storage.objectViewer"))))
                .token().getTokenValue();

        denied(batchGet("Bearer " + downscoped));
    }

    private void grant(String role, String condition) {
        StoredPolicy policy = new StoredPolicy();
        policy.setVersion(condition == null ? 1 : 3);
        List<String> members = List.of("serviceAccount:" + email);
        policy.setBindings(List.of(condition == null
                ? Map.of("role", role, "members", members)
                : Map.of("role", role, "members", members,
                        "condition", Map.of("title", "scope", "expression", condition))));
        iam.setPolicy("projects/" + project, policy);
    }

    private ValidatableResponse batchGet(String authorization) {
        return given().urlEncodingEnabled(false).header("Authorization", authorization)
                .when().get(path(project) + "/accounts:batchGet").then();
    }

    private ValidatableResponse post(String authorization, String method, Map<String, Object> body) {
        return given().urlEncodingEnabled(false).contentType("application/json")
                .header("Authorization", authorization).body(body)
                .when().post(path(project) + "/" + method).then();
    }

    private static void unauthenticated(ValidatableResponse response) {
        response.statusCode(401).body("error.status", equalTo("UNAUTHENTICATED"));
    }

    private static void denied(ValidatableResponse response) {
        response.statusCode(403).body("error.status", equalTo("PERMISSION_DENIED"));
    }

    private static String path(String project) {
        return "/identitytoolkit.googleapis.com/v1/projects/" + project;
    }
}
