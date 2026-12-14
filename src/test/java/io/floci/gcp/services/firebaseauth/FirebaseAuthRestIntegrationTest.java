package io.floci.gcp.services.firebaseauth;

import io.floci.gcp.core.common.JacksonConfig;
import io.floci.gcp.core.common.ProjectNumbers;
import io.floci.gcp.services.credentials.CredentialTokenService;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import tools.jackson.databind.ObjectMapper;

import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;
import static org.hamcrest.Matchers.startsWith;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class FirebaseAuthRestIntegrationTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String CLIENT = "/identitytoolkit.googleapis.com/v1/accounts";
    private static final String PROJECT = "/identitytoolkit.googleapis.com/v1/projects/test-project";
    private static final String ADMIN = String.format("%s/accounts", PROJECT);

    @Test
    void signUpSignInAndRefreshRoundtrip() throws Exception {
        String email = "roundtrip@example.com";

        Map<String, Object> signUp = given()
                .urlEncodingEnabled(false)
                .contentType("application/json")
                .queryParam("key", "fake-api-key")
                .body(Map.of("email", email, "password", "secret123"))
                .when().post(CLIENT + ":signUp")
                .then()
                .statusCode(200)
                .body("kind", equalTo("identitytoolkit#SignupNewUserResponse"))
                .body("email", equalTo(email))
                .body("expiresIn", equalTo("3600"))
                .body("idToken", notNullValue())
                .body("refreshToken", notNullValue())
                .extract().as(Map.class);

        String localId = (String) signUp.get("localId");
        assertEquals(28, localId.length());

        String idToken = (String) signUp.get("idToken");
        Map<String, Object> header = decodeSegment(idToken, 0);
        Map<String, Object> payload = decodeSegment(idToken, 1);
        assertEquals("none", header.get("alg"));
        assertTrue(idToken.endsWith("."));
        assertEquals("https://securetoken.google.com/test-project", payload.get("iss"));
        assertEquals("test-project", payload.get("aud"));
        assertEquals(localId, payload.get("user_id"));
        assertEquals(email, payload.get("email"));
        assertEquals("password", ((Map<?, ?>) payload.get("firebase")).get("sign_in_provider"));

        given()
                .urlEncodingEnabled(false)
                .contentType("application/json")
                .queryParam("key", "fake-api-key")
                .body(Map.of("email", email, "password", "secret123"))
                .when().post(CLIENT + ":signInWithPassword")
                .then()
                .statusCode(200)
                .body("kind", equalTo("identitytoolkit#VerifyPasswordResponse"))
                .body("registered", equalTo(true))
                .body("localId", equalTo(localId));

        given()
                .urlEncodingEnabled(false)
                .contentType("application/x-www-form-urlencoded")
                .queryParam("key", "fake-api-key")
                .formParam("grant_type", "refresh_token")
                .formParam("refresh_token", (String) signUp.get("refreshToken"))
                .when().post("/securetoken.googleapis.com/v1/token")
                .then()
                .statusCode(200)
                .body("token_type", equalTo("Bearer"))
                .body("expires_in", equalTo("3600"))
                .body("user_id", equalTo(localId))
                .body("project_id", equalTo(ProjectNumbers.of("test-project")))
                .body("id_token", notNullValue())
                .body("refresh_token", notNullValue());
    }

    @Test
    void signInErrorsMatchEmulatorStrings() {
        given()
                .urlEncodingEnabled(false)
                .contentType("application/json")
                .queryParam("key", "fake-api-key")
                .body(Map.of("email", "nobody@example.com", "password", "whatever"))
                .when().post(CLIENT + ":signInWithPassword")
                .then()
                .statusCode(400)
                .body("error.code", equalTo(400))
                .body("error.message", equalTo("EMAIL_NOT_FOUND"))
                .body("error.errors[0].reason", equalTo("invalid"))
                .body("error.errors[0].domain", equalTo("global"))
                .body("error.status", nullValue());

        given()
                .urlEncodingEnabled(false)
                .contentType("application/json")
                .queryParam("key", "fake-api-key")
                .body(Map.of("email", "weak@example.com", "password", "abc"))
                .when().post(CLIENT + ":signUp")
                .then()
                .statusCode(400)
                .body("error.message", equalTo("WEAK_PASSWORD : Password should be at least 6 characters"));

        given()
                .urlEncodingEnabled(false)
                .contentType("application/json")
                .body(Map.of("email", "nokey@example.com", "password", "secret123"))
                .when().post(CLIENT + ":signUp")
                .then()
                .statusCode(403)
                .body("error.message", equalTo("The request is missing a valid API key."))
                .body("error.status", equalTo("PERMISSION_DENIED"));
    }

    @Test
    void adminCreateLookupUpdateDisableAndDelete() {
        String email = "admin-user@example.com";
        given()
                .urlEncodingEnabled(false)
                .contentType("application/json")
                .header("Authorization", "Bearer owner")
                .body(Map.of("localId", "admin-fixed-id", "email", email,
                        "password", "secret123", "emailVerified", true))
                .when().post(ADMIN)
                .then()
                .statusCode(200)
                .body("localId", equalTo("admin-fixed-id"))
                .body("idToken", nullValue());

        given()
                .urlEncodingEnabled(false)
                .contentType("application/json")
                .header("Authorization", "Bearer owner")
                .body(Map.of("email", new String[]{email}))
                .when().post(ADMIN + ":lookup")
                .then()
                .statusCode(200)
                .body("kind", equalTo("identitytoolkit#GetAccountInfoResponse"))
                .body("users", hasSize(1))
                .body("users[0].localId", equalTo("admin-fixed-id"))
                .body("users[0].emailVerified", equalTo(true))
                .body("users[0].passwordHash", startsWith("fakeHash:salt="));

        given()
                .urlEncodingEnabled(false)
                .contentType("application/json")
                .header("Authorization", "Bearer owner")
                .body(Map.of("localId", "admin-fixed-id",
                        "customAttributes", "{\"role\":\"admin\"}",
                        "disableUser", true))
                .when().post(ADMIN + ":update")
                .then()
                .statusCode(200)
                .body("kind", equalTo("identitytoolkit#SetAccountInfoResponse"));

        given()
                .urlEncodingEnabled(false)
                .contentType("application/json")
                .queryParam("key", "fake-api-key")
                .body(Map.of("email", email, "password", "secret123"))
                .when().post("/identitytoolkit.googleapis.com/v1/accounts:signInWithPassword")
                .then()
                .statusCode(400)
                .body("error.message", equalTo("USER_DISABLED"));

        given()
                .urlEncodingEnabled(false)
                .contentType("application/json")
                .header("Authorization", "Bearer owner")
                .body(Map.of("localId", "admin-fixed-id"))
                .when().post(ADMIN + ":delete")
                .then()
                .statusCode(200)
                .body("kind", equalTo("identitytoolkit#DeleteAccountResponse"));

        given()
                .urlEncodingEnabled(false)
                .contentType("application/json")
                .header("Authorization", "Bearer owner")
                .body(Map.of("localId", new String[]{"admin-fixed-id"}))
                .when().post(ADMIN + ":lookup")
                .then()
                .statusCode(200)
                .body("$", not(org.hamcrest.Matchers.hasKey("users")));
    }

    @Test
    void customTokenJsonFormCreatesUserWithClaims() throws Exception {
        String token = "{\"uid\":\"custom-uid-1\",\"claims\":{\"role\":\"tester\"}}";
        String idToken = given()
                .urlEncodingEnabled(false)
                .contentType("application/json")
                .queryParam("key", "fake-api-key")
                .body(Map.of("token", token))
                .when().post(CLIENT + ":signInWithCustomToken")
                .then()
                .statusCode(200)
                .body("kind", equalTo("identitytoolkit#VerifyCustomTokenResponse"))
                .body("isNewUser", equalTo(true))
                .extract().path("idToken");

        Map<String, Object> payload = decodeSegment(idToken, 1);
        assertEquals("tester", payload.get("role"));
        assertEquals("custom", ((Map<?, ?>) payload.get("firebase")).get("sign_in_provider"));

        given()
                .urlEncodingEnabled(false)
                .contentType("application/json")
                .queryParam("key", "fake-api-key")
                .body(Map.of("token", "{\"uid\":\"custom-uid-1\",\"claims\":{\"firebase\":\"nope\"}}"))
                .when().post(CLIENT + ":signInWithCustomToken")
                .then()
                .statusCode(400)
                .body("error.message", equalTo("FORBIDDEN_CLAIM : firebase"));
    }

    @Test
    void batchGetPaginatesByLocalIdAndEmulatorClearWorks() {
        String project = "fb-batch";
        String base = "/identitytoolkit.googleapis.com/v1/projects/" + project + "/accounts";
        for (int i = 1; i <= 3; i++) {
            given()
                .urlEncodingEnabled(false)
                    .contentType("application/json")
                    .header("Authorization", "Bearer owner")
                    .body(Map.of("localId", "user-" + i, "email", "u" + i + "@example.com",
                            "password", "secret123"))
                    .when().post(base)
                    .then().statusCode(200);
        }

        String nextPageToken = given()
                .urlEncodingEnabled(false)
                .header("Authorization", "Bearer owner")
                .queryParam("maxResults", 2)
                .when().get(base + ":batchGet")
                .then()
                .statusCode(200)
                .body("kind", equalTo("identitytoolkit#DownloadAccountResponse"))
                .body("users", hasSize(2))
                .body("users[0].localId", equalTo("user-1"))
                .extract().path("nextPageToken");
        assertEquals("user-2", nextPageToken);

        given()
                .urlEncodingEnabled(false)
                .header("Authorization", "Bearer owner")
                .queryParam("maxResults", 2)
                .queryParam("nextPageToken", nextPageToken)
                .when().get(base + ":batchGet")
                .then()
                .statusCode(200)
                .body("users", hasSize(1))
                .body("users[0].localId", equalTo("user-3"))
                .body("$", not(org.hamcrest.Matchers.hasKey("nextPageToken")));

        given()
                .urlEncodingEnabled(false)
                .when().delete("/emulator/v1/projects/" + project + "/accounts")
                .then()
                .statusCode(200);

        given()
                .urlEncodingEnabled(false)
                .header("Authorization", "Bearer owner")
                .when().get(base + ":batchGet")
                .then()
                .statusCode(200)
                .body("$", not(org.hamcrest.Matchers.hasKey("users")));
    }

    @Test
    void batchCreateKeepsUploadedHashAndSalt() {
        String base = accountsOf("fb-import-hash");
        String passwordHash = "T8cY66FE7V0ejwZqdYH6OgQO8ZiMwqQ2XW-wgUUDf3LNfNPz1Uu6vlwak8GzSd295SmtuQV54qDdidSKYLx7Cg==";
        String salt = "nteWfb8brZ0NIA==";

        batchCreate(base, Map.of(
                "hashAlgorithm", "SCRYPT",
                "signerKey", "c2lnbmVyLWtleQ==",
                "saltSeparator", "Bw==",
                "rounds", 8,
                "memoryCost", 14,
                "users", List.of(Map.of(
                        "localId", "scrypt-user",
                        "email", "Scrypt@Example.com",
                        "emailVerified", true,
                        "displayName", "Scrypt User",
                        "passwordHash", passwordHash,
                        "salt", salt,
                        "customAttributes", "{\"role\":\"admin\"}",
                        "createdAt", 1500000000000L,
                        "lastLoginAt", "1600000000000"))))
                .statusCode(200)
                .body("kind", equalTo("identitytoolkit#UploadAccountResponse"))
                .body("error", hasSize(0));

        given()
                .urlEncodingEnabled(false)
                .header("Authorization", "Bearer owner")
                .when().get(base + ":batchGet")
                .then()
                .statusCode(200)
                .body("users", hasSize(1))
                .body("users[0].localId", equalTo("scrypt-user"))
                .body("users[0].email", equalTo("scrypt@example.com"))
                .body("users[0].emailVerified", equalTo(true))
                .body("users[0].disabled", equalTo(false))
                .body("users[0].displayName", equalTo("Scrypt User"))
                .body("users[0].passwordHash", equalTo(passwordHash))
                .body("users[0].salt", equalTo(salt))
                .body("users[0].passwordUpdatedAt", notNullValue())
                .body("users[0].validSince", notNullValue())
                .body("users[0].customAttributes", equalTo("{\"role\":\"admin\"}"))
                .body("users[0].createdAt", equalTo("1500000000000"))
                .body("users[0].lastLoginAt", equalTo("1600000000000"))
                .body("users[0].providerUserInfo", hasSize(1))
                .body("users[0].providerUserInfo[0].providerId", equalTo("password"))
                .body("users[0].providerUserInfo[0].rawId", equalTo("scrypt@example.com"));
    }

    @Test
    void batchCreateAccountsSignInWithFakeHashAndRawPassword() {
        batchCreate(ADMIN, Map.of("users", List.of(
                Map.of("localId", "import-fake-hash", "email", "import-fake-hash@example.com",
                        "salt", "beach", "passwordHash", "fakeHash:salt=beach:password=hawaii"),
                Map.of("localId", "import-raw", "email", "import-raw@example.com",
                        "rawPassword", "notasecret"),
                Map.of("localId", "import-real-hash", "email", "import-real-hash@example.com",
                        "salt", "c2FsdA==", "passwordHash", "aGFzaA=="))))
                .statusCode(200)
                .body("error", hasSize(0));

        signInWithPassword("import-fake-hash@example.com", "hawaii")
                .statusCode(200)
                .body("localId", equalTo("import-fake-hash"));
        signInWithPassword("import-raw@example.com", "notasecret")
                .statusCode(200)
                .body("localId", equalTo("import-raw"));
        signInWithPassword("import-real-hash@example.com", "whatever")
                .statusCode(400)
                .body("error.message", equalTo("INVALID_PASSWORD"));
    }

    @Test
    void batchCreateImportsFederatedAndPhoneProviders() {
        String base = accountsOf("fb-import-providers");
        batchCreate(base, Map.of("users", List.of(Map.of(
                "localId", "federated",
                "email", "federated@example.com",
                "phoneNumber", "+15555550100",
                "providerUserInfo", List.of(
                        Map.of("providerId", "google.com", "rawId", "0123456",
                                "displayName", "Foo", "email", "foo@example.com"),
                        Map.of("providerId", "password", "rawId", "ignored@example.com"))))))
                .statusCode(200)
                .body("error", hasSize(0));

        lookup(base, "federated")
                .body("users[0].providerUserInfo", hasSize(2))
                .body("users[0].providerUserInfo[0].providerId", equalTo("google.com"))
                .body("users[0].providerUserInfo[0].rawId", equalTo("0123456"))
                .body("users[0].providerUserInfo[0].displayName", equalTo("Foo"))
                .body("users[0].providerUserInfo[1].providerId", equalTo("phone"))
                .body("users[0].providerUserInfo[1].rawId", equalTo("+15555550100"))
                .body("users[0].providerUserInfo[1].phoneNumber", equalTo("+15555550100"));

        batchCreate(base, Map.of("users", List.of(Map.of(
                "localId", "other",
                "providerUserInfo", List.of(Map.of("providerId", "google.com", "rawId", "0123456"))))))
                .statusCode(200)
                .body("error", hasSize(1))
                .body("error[0].index", equalTo(0))
                .body("error[0].message", equalTo("raw id exists in other account in database"));
    }

    @Test
    void lookupFindsAccountsByFederatedUserId() {
        String base = accountsOf("fb-lookup-federated");
        batchCreate(base, Map.of("users", List.of(
                Map.of("localId", "google-user", "providerUserInfo",
                        List.of(Map.of("providerId", "google.com", "rawId", "raw-1"))),
                Map.of("localId", "facebook-user", "providerUserInfo",
                        List.of(Map.of("providerId", "facebook.com", "rawId", "raw-1"))))))
                .statusCode(200)
                .body("error", hasSize(0));

        lookup(base, Map.of("federatedUserId", List.of(Map.of("providerId", "google.com", "rawId", "raw-1"))))
                .statusCode(200)
                .body("users.localId", equalTo(List.of("google-user")));
        lookup(base, Map.of(
                "localId", List.of("google-user"),
                "federatedUserId", List.of(
                        Map.of("providerId", "google.com", "rawId", "raw-1"),
                        Map.of("providerId", "facebook.com", "rawId", "raw-1"))))
                .statusCode(200)
                .body("users.localId", equalTo(List.of("google-user", "facebook-user")));
        lookup(base, Map.of("federatedUserId", List.of(
                Map.of("providerId", "google.com", "rawId", "unknown"),
                Map.of("providerId", "google.com"),
                Map.of("rawId", "raw-1"))))
                .statusCode(200)
                .body("$", equalTo(Map.of("kind", "identitytoolkit#GetAccountInfoResponse")));
    }

    @Test
    void lookupRejectsMalformedFederatedUserId() {
        String base = accountsOf("fb-lookup-federated-bad");
        lookup(base, Map.of("federatedUserId", List.of("raw-1")))
                .statusCode(400)
                .body("error.status", equalTo("INVALID_ARGUMENT"));
        lookup(base, Map.of("federatedUserId", Collections.singletonList(null)))
                .statusCode(400)
                .body("error.status", equalTo("INVALID_ARGUMENT"));
    }

    @Test
    void updatingAnImportedPhoneNumberReplacesThePhoneProvider() throws Exception {
        batchCreate(ADMIN, Map.of("users", List.of(Map.of("localId", "import-phone",
                "email", "import-phone@example.com", "rawPassword", "notasecret",
                "phoneNumber", "+15555550110"))))
                .statusCode(200)
                .body("error", hasSize(0));

        updatePhoneNumber(ADMIN, "import-phone", "+15555550111").statusCode(200);

        lookup(ADMIN, "import-phone")
                .body("users[0].phoneNumber", equalTo("+15555550111"))
                .body("users[0].providerUserInfo.providerId", equalTo(List.of("password", "phone")))
                .body("users[0].providerUserInfo[1].rawId", equalTo("+15555550111"))
                .body("users[0].providerUserInfo[1].phoneNumber", equalTo("+15555550111"));
        String idToken = signInWithPassword("import-phone@example.com", "notasecret")
                .statusCode(200)
                .extract().path("idToken");
        Map<?, ?> firebase = (Map<?, ?>) decodeSegment(idToken, 1).get("firebase");
        assertEquals(List.of("+15555550111"), ((Map<?, ?>) firebase.get("identities")).get("phone"));
    }

    @Test
    void importedAccountsMaySharePhoneNumberAndResendTheirOwn() {
        String base = accountsOf("fb-import-shared-phone");
        batchCreate(base, Map.of("users", List.of(
                Map.of("localId", "a", "phoneNumber", "+15555550120"),
                Map.of("localId", "b", "phoneNumber", "+15555550120"),
                Map.of("localId", "c", "phoneNumber", "+15555550121"))))
                .statusCode(200)
                .body("error", hasSize(0));

        updatePhoneNumber(base, "b", "+15555550120").statusCode(200);
        updatePhoneNumber(base, "c", "+15555550120")
                .statusCode(400)
                .body("error.message", equalTo("PHONE_NUMBER_EXISTS"));
    }

    @Test
    void adminCreateAddsPasswordAndPhoneProviders() throws Exception {
        create(ADMIN, Map.of("localId", "create-phone", "email", "create-phone@example.com",
                "password", "secret123", "displayName", "Phone User", "phoneNumber", "+15555550130"));

        lookup(ADMIN, "create-phone")
                .body("users[0].providerUserInfo", equalTo(List.of(
                        Map.of("providerId", "password", "rawId", "create-phone@example.com",
                                "federatedId", "create-phone@example.com", "email", "create-phone@example.com",
                                "displayName", "Phone User"),
                        Map.of("providerId", "phone", "rawId", "+15555550130",
                                "phoneNumber", "+15555550130"))));
        String idToken = signInWithPassword("create-phone@example.com", "secret123")
                .statusCode(200)
                .extract().path("idToken");
        Map<?, ?> firebase = (Map<?, ?>) decodeSegment(idToken, 1).get("firebase");
        assertEquals(List.of("+15555550130"), ((Map<?, ?>) firebase.get("identities")).get("phone"));
    }

    @Test
    void updateKeepsThePasswordProviderInStepWithTheAccount() {
        String base = accountsOf("fb-update-providers");
        create(base, Map.of("localId", "a", "email", "old@example.com", "password", "secret123"));

        update(base, Map.of("localId", "a", "email", "new@example.com",
                "displayName", "New Name", "photoUrl", "https://example.com/new.png"))
                .statusCode(200)
                .body("providerUserInfo", equalTo(List.of(Map.of(
                        "providerId", "password", "rawId", "new@example.com",
                        "federatedId", "new@example.com", "email", "new@example.com",
                        "displayName", "New Name", "photoUrl", "https://example.com/new.png"))));
        update(base, Map.of("localId", "a", "deleteAttribute", List.of("DISPLAY_NAME", "PHOTO_URL")))
                .statusCode(200)
                .body("providerUserInfo", equalTo(List.of(Map.of(
                        "providerId", "password", "rawId", "new@example.com",
                        "federatedId", "new@example.com", "email", "new@example.com"))));

        update(base, Map.of("localId", "a", "deleteAttribute", List.of("EMAIL")))
                .statusCode(200)
                .body("providerUserInfo", nullValue());
        update(base, Map.of("localId", "a", "email", "again@example.com"))
                .statusCode(200)
                .body("providerUserInfo.rawId", equalTo(List.of("again@example.com")));
        update(base, Map.of("localId", "a", "deleteAttribute", List.of("PASSWORD")))
                .statusCode(200)
                .body("providerUserInfo", nullValue());
        lookup(base, "a")
                .body("users[0].email", equalTo("again@example.com"))
                .body("users[0]", not(org.hamcrest.Matchers.hasKey("providerUserInfo")));
    }

    @Test
    void updateKeepsFederatedProvidersUntilTheyAreDeleted() {
        String base = accountsOf("fb-update-federated");
        Map<String, Object> google = Map.of("providerId", "google.com", "rawId", "raw-1",
                "email", "google@example.com", "displayName", "Google Name");
        batchCreate(base, Map.of("users", List.of(Map.of("localId", "a", "email", "old@example.com",
                "rawPassword", "secret123", "providerUserInfo", List.of(google)))))
                .statusCode(200)
                .body("error", hasSize(0));

        update(base, Map.of("localId", "a", "email", "new@example.com", "displayName", "New Name"))
                .statusCode(200)
                .body("providerUserInfo.rawId", equalTo(List.of("raw-1", "new@example.com")))
                .body("providerUserInfo[0]", equalTo(google));
        update(base, Map.of("localId", "a", "deleteAttribute", List.of("PASSWORD")))
                .statusCode(200)
                .body("providerUserInfo", equalTo(List.of(google)));
        update(base, Map.of("localId", "a", "deleteProvider", List.of("google.com"))).statusCode(200);
        lookup(base, "a")
                .body("users[0]", not(org.hamcrest.Matchers.hasKey("providerUserInfo")));
    }

    @Test
    void updateLinksFederatedProviders() {
        String base = accountsOf("fb-link");
        create(base, Map.of("localId", "a", "email", "a@example.com", "password", "secret123"));
        Map<String, Object> password = Map.of("providerId", "password", "rawId", "a@example.com",
                "federatedId", "a@example.com", "email", "a@example.com");
        Map<String, Object> google = Map.of("providerId", "google.com", "rawId", "raw-google",
                "federatedId", "raw-google", "email", "google@example.com", "displayName", "Google Name");
        Map<String, Object> oidc = Map.of("providerId", "oidc.test", "rawId", "raw-oidc", "federatedId", "raw-oidc");

        update(base, Map.of("localId", "a", "linkProviderUserInfo", Map.of(
                "providerId", "google.com", "rawId", "raw-google", "federatedId", "ignored",
                "email", "google@example.com", "displayName", "Google Name")))
                .statusCode(200)
                .body("email", equalTo("a@example.com"))
                .body("providerUserInfo", equalTo(List.of(google, password)));
        update(base, Map.of("localId", "a", "linkProviderUserInfo",
                Map.of("providerId", "oidc.test", "rawId", "raw-oidc")))
                .statusCode(200)
                .body("providerUserInfo", equalTo(List.of(google, oidc, password)));
        lookup(base, Map.of("federatedUserId", List.of(Map.of("providerId", "google.com", "rawId", "raw-google"))))
                .statusCode(200)
                .body("users.localId", equalTo(List.of("a")))
                .body("users[0].providerUserInfo", equalTo(List.of(google, oidc, password)));

        update(base, Map.of("localId", "a", "linkProviderUserInfo",
                Map.of("providerId", "google.com", "rawId", "raw-google")))
                .statusCode(200);
        update(base, Map.of("localId", "a", "linkProviderUserInfo",
                Map.of("providerId", "google.com", "rawId", "raw-google-2")))
                .statusCode(200)
                .body("providerUserInfo", equalTo(List.of(
                        Map.of("providerId", "google.com", "rawId", "raw-google-2", "federatedId", "raw-google-2"),
                        oidc, password)));
        update(base, Map.of("localId", "a", "deleteProvider", List.of("google.com")))
                .statusCode(200)
                .body("providerUserInfo", equalTo(List.of(oidc, password)));
    }

    @Test
    void accountsKeepOneEntryPerProvider() {
        String base = accountsOf("fb-one-entry");
        batchCreate(base, Map.of("users", List.of(Map.of("localId", "a", "providerUserInfo", List.of(
                Map.of("providerId", "google.com", "rawId", "raw-1"),
                Map.of("providerId", "facebook.com", "rawId", "raw-1"),
                Map.of("providerId", "google.com", "rawId", "raw-2"))))))
                .statusCode(200)
                .body("error", hasSize(0));
        lookup(base, "a")
                .body("users[0].providerUserInfo", equalTo(List.of(
                        Map.of("providerId", "google.com", "rawId", "raw-2"),
                        Map.of("providerId", "facebook.com", "rawId", "raw-1"))));

        update(base, Map.of("localId", "a", "linkProviderUserInfo",
                Map.of("providerId", "google.com", "rawId", "raw-3")))
                .statusCode(200)
                .body("providerUserInfo.rawId", equalTo(List.of("raw-3", "raw-1")));
        lookup(base, Map.of("federatedUserId", List.of(
                Map.of("providerId", "google.com", "rawId", "raw-1"),
                Map.of("providerId", "google.com", "rawId", "raw-2"))))
                .statusCode(200)
                .body("users", nullValue());
    }

    @Test
    void updateRejectsInvalidProviderLinks() {
        String base = accountsOf("fb-link-errors");
        create(base, Map.of("localId", "owner"));
        create(base, Map.of("localId", "other"));
        Map<String, Object> google = Map.of("providerId", "google.com", "rawId", "raw-1");
        update(base, Map.of("localId", "owner", "linkProviderUserInfo", google)).statusCode(200);

        String missing = "MISSING_IDENTIFIER : providerId & rawId are both required for provider linking";
        Map<Object, String> errors = Map.of(
                google, "FEDERATED_USER_ID_ALREADY_LINKED",
                Map.of("rawId", "raw-2"), missing,
                Map.of("providerId", "google.com"), missing,
                Map.of("providerId", "password", "rawId", "x"), "INVALID_PROVIDER_ID",
                Map.of("providerId", "phone", "rawId", "+15555550140"), "INVALID_PROVIDER_ID",
                Map.of(), missing,
                "", "Invalid JSON payload received.",
                List.of(), "Invalid JSON payload received.");
        errors.forEach((link, message) -> update(base,
                Map.of("localId", "other", "displayName", "Changed", "linkProviderUserInfo", link))
                .statusCode(400)
                .body("error.message", equalTo(message)));

        lookup(base, "other")
                .body("users[0].displayName", nullValue())
                .body("users[0].providerUserInfo", nullValue());
    }

    @Test
    void clientUpdateCannotLinkProviders() {
        Map<String, Object> signUp = signUpClient("client-link@example.com");

        given()
                .urlEncodingEnabled(false)
                .contentType("application/json")
                .queryParam("key", "fake-api-key")
                .body(Map.of("idToken", signUp.get("idToken"),
                        "linkProviderUserInfo", Map.of("providerId", "google.com", "rawId", "raw-client")))
                .when().post(CLIENT + ":update")
                .then()
                .statusCode(400)
                .body("error.message", equalTo(
                        "UNEXPECTED_PARAMETER : link_provider_user_info is not allowed with ID token."));

        lookup(ADMIN, (String) signUp.get("localId"))
                .body("users[0].providerUserInfo.providerId", equalTo(List.of("password")));
    }

    @Test
    void batchCreateReportsInvalidEntriesAndImportsTheRest() {
        String base = accountsOf("fb-import-errors");
        String tooLarge = "{\"a\":\"" + "x".repeat(1000) + "\"}";
        batchCreate(base, Map.of("users", List.of(
                Map.of("email", "foo@example.com"),
                Map.of("localId", "valid", "email", "valid@example.com"),
                Map.of("localId", "bad-email", "email", "not#an$email"),
                Map.of("localId", "bad-phone", "phoneNumber", "not#a$phone%number"),
                Map.of("localId", "bad-claims", "customAttributes", "not#a$json%object"),
                Map.of("localId", "reserved-claim", "customAttributes", "{\"sub\":\"123\"}"),
                Map.of("localId", "large-claims", "customAttributes", tooLarge),
                Map.of("localId", "no-raw-id", "providerUserInfo", List.of(Map.of("providerId", "google.com"))),
                Map.of("localId", "federated-id", "providerUserInfo", List.of(Map.of("federatedId", "foo-bar"))),
                Map.of("localId", "tenant", "tenantId", "some-tenant"),
                Map.of("localId", "duplicate-email", "email", "VALID@example.com"),
                Map.of("localId", "mfa", "email", "mfa@example.com", "emailVerified", true,
                        "mfaInfo", List.of(Map.of("phoneInfo", "+15555550100"))),
                Map.of("localId", "empty-mfa", "mfaInfo", List.of()))))
                .statusCode(200)
                .body("error.index", equalTo(List.of(0, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11)))
                .body("error.message", equalTo(List.of(
                        "localId is missing",
                        "email is invalid",
                        "phone number format is invalid",
                        "Invalid custom claims provided.",
                        "Custom claims provided include a reserved claim.",
                        "Custom claims provided are too large.",
                        "federatedId or (providerId & rawId) is required",
                        "((Parsing federatedId is not implemented in Auth Emulator; "
                                + "please specify providerId AND rawId as a workaround.))",
                        "Tenant id in userInfo does not match the tenant id in request.",
                        "((Auth Emulator does not support importing duplicate email: VALID@example.com))",
                        "Second factor not supported.")));

        given()
                .urlEncodingEnabled(false)
                .header("Authorization", "Bearer owner")
                .when().get(base + ":batchGet")
                .then()
                .statusCode(200)
                .body("users.localId", equalTo(List.of("empty-mfa", "valid")));
    }

    @Test
    void batchCreateOverwritesExistingAccountsOnlyWhenAllowed() {
        String base = accountsOf("fb-import-overwrite");
        batchCreate(base, Map.of("users", List.of(Map.of("localId", "same", "email", "old@example.com",
                "displayName", "Old", "rawPassword", "notasecret"))))
                .statusCode(200)
                .body("error", hasSize(0));

        Map<String, Object> replacement = Map.of("localId", "same", "displayName", "New",
                "phoneNumber", "+15555550101");
        batchCreate(base, Map.of("users", List.of(replacement)))
                .statusCode(200)
                .body("error[0].index", equalTo(0))
                .body("error[0].message",
                        equalTo("localId belongs to an existing account - can not overwrite."));
        lookup(base, "same").body("users[0].displayName", equalTo("Old"));

        batchCreate(base, Map.of("allowOverwrite", true, "users", List.of(replacement)))
                .statusCode(200)
                .body("error", hasSize(0));
        lookup(base, "same")
                .body("users[0].displayName", equalTo("New"))
                .body("users[0].email", nullValue())
                .body("users[0].passwordHash", nullValue())
                .body("users[0].salt", nullValue())
                .body("users[0].providerUserInfo.providerId", equalTo(List.of("phone")));
    }

    @Test
    void batchCreateSanityCheckRejectsDuplicates() {
        String base = accountsOf("fb-import-sanity");
        batchCreate(base, Map.of("sanityCheck", true, "users", List.of(
                Map.of("localId", "a", "email", "dup@example.com"),
                Map.of("localId", "b", "email", "dup@example.com"))))
                .statusCode(400)
                .body("error.message", equalTo("DUPLICATE_EMAIL : dup@example.com"));

        List<Map<String, String>> sameProvider = List.of(Map.of("providerId", "google.com", "rawId", "dup"));
        batchCreate(base, Map.of("sanityCheck", true, "users", List.of(
                Map.of("localId", "a", "providerUserInfo", sameProvider),
                Map.of("localId", "b", "providerUserInfo", sameProvider))))
                .statusCode(400)
                .body("error.message", equalTo("DUPLICATE_RAW_ID : Provider id(google.com), Raw id(dup)"));

        batchCreate(base, Map.of("users", List.of(Map.of("localId", "a"), Map.of("localId", "a"))))
                .statusCode(400)
                .body("error.message", equalTo("DUPLICATE_LOCAL_ID : a"));

        batchCreate(base, Map.of("users", List.of(Map.of("localId", "a", "email", "dup@example.com"))))
                .statusCode(200)
                .body("error", hasSize(0));
        batchCreate(base, Map.of("sanityCheck", true, "users", List.of(
                Map.of("localId", "b", "email", "dup@example.com"))))
                .statusCode(200)
                .body("error[0].message", equalTo("email exists in other account in database"));
    }

    @Test
    void batchCreateRejectsBadRequests() {
        String base = accountsOf("fb-import-bad");
        batchCreate(base, Map.of())
                .statusCode(400)
                .body("error.message", equalTo("MISSING_USER_ACCOUNT"));
        batchCreate(base, Map.of("users", List.of()))
                .statusCode(400)
                .body("error.message", equalTo("MISSING_USER_ACCOUNT"));
        batchCreate(base, Map.of("users", "not-a-list"))
                .statusCode(400)
                .body("error.status", equalTo("INVALID_ARGUMENT"));
        batchCreate(base, Collections.singletonMap("users", Collections.singletonList(null)))
                .statusCode(400)
                .body("error.status", equalTo("INVALID_ARGUMENT"));

        given()
                .urlEncodingEnabled(false)
                .contentType("application/json")
                .queryParam("key", "fake-api-key")
                .body(Map.of("users", List.of(Map.of("localId", "a"))))
                .when().post(base + ":batchCreate")
                .then()
                .statusCode(401)
                .body("error.status", equalTo("UNAUTHENTICATED"));
    }

    private static String accountsOf(String project) {
        return "/identitytoolkit.googleapis.com/v1/projects/" + project + "/accounts";
    }

    private static ValidatableResponse batchCreate(String accounts, Map<String, Object> body) {
        return given()
                .urlEncodingEnabled(false)
                .contentType("application/json")
                .header("Authorization", "Bearer owner")
                .body(body)
                .when().post(accounts + ":batchCreate")
                .then();
    }

    private static ValidatableResponse lookup(String accounts, String localId) {
        return lookup(accounts, Map.of("localId", List.of(localId))).statusCode(200);
    }

    private static ValidatableResponse lookup(String accounts, Map<String, Object> body) {
        return given()
                .urlEncodingEnabled(false)
                .contentType("application/json")
                .header("Authorization", "Bearer owner")
                .body(body)
                .when().post(accounts + ":lookup")
                .then();
    }

    private static ValidatableResponse updatePhoneNumber(String accounts, String localId, String phoneNumber) {
        return update(accounts, Map.of("localId", localId, "phoneNumber", phoneNumber));
    }

    private static ValidatableResponse update(String accounts, Map<String, Object> body) {
        return given()
                .urlEncodingEnabled(false)
                .contentType("application/json")
                .header("Authorization", "Bearer owner")
                .body(body)
                .when().post(accounts + ":update")
                .then();
    }

    private static void create(String accounts, Map<String, Object> body) {
        given()
                .urlEncodingEnabled(false)
                .contentType("application/json")
                .header("Authorization", "Bearer owner")
                .body(body)
                .when().post(accounts)
                .then()
                .statusCode(200);
    }

    private static ValidatableResponse signInWithPassword(String email, String password) {
        return given()
                .urlEncodingEnabled(false)
                .contentType("application/json")
                .queryParam("key", "fake-api-key")
                .body(Map.of("email", email, "password", password))
                .when().post(CLIENT + ":signInWithPassword")
                .then();
    }

    @Test
    void clientValidSinceTriggersRevocationButCannotSetLiteralValue() {
        String idToken = given()
                .urlEncodingEnabled(false)
                .contentType("application/json")
                .queryParam("key", "fake-api-key")
                .body(Map.of("email", "validsince@example.com", "password", "secret123"))
                .when().post(CLIENT + ":signUp")
                .then().statusCode(200)
                .extract().path("idToken");

        given()
                .urlEncodingEnabled(false)
                .contentType("application/json")
                .queryParam("key", "fake-api-key")
                .body(Map.of("idToken", idToken, "validSince", "9999999999"))
                .when().post(CLIENT + ":update")
                .then().statusCode(200);

        String storedValidSince = given()
                .urlEncodingEnabled(false)
                .contentType("application/json")
                .header("Authorization", "Bearer owner")
                .body(Map.of("email", new String[]{"validsince@example.com"}))
                .when().post(ADMIN + ":lookup")
                .then().statusCode(200)
                .extract().path("users[0].validSince");
        org.junit.jupiter.api.Assertions.assertNotEquals("9999999999", storedValidSince);

        // privileged callers may copy a literal validSince
        String localId = given()
                .urlEncodingEnabled(false)
                .contentType("application/json")
                .header("Authorization", "Bearer owner")
                .body(Map.of("email", new String[]{"validsince@example.com"}))
                .when().post(ADMIN + ":lookup")
                .then().statusCode(200)
                .extract().path("users[0].localId");
        given()
                .urlEncodingEnabled(false)
                .contentType("application/json")
                .header("Authorization", "Bearer owner")
                .body(Map.of("localId", localId, "validSince", "1234567890"))
                .when().post(ADMIN + ":update")
                .then().statusCode(200);
        given()
                .urlEncodingEnabled(false)
                .contentType("application/json")
                .header("Authorization", "Bearer owner")
                .body(Map.of("localId", new String[]{localId}))
                .when().post(ADMIN + ":lookup")
                .then().statusCode(200)
                .body("users[0].validSince", equalTo("1234567890"));
    }

    @Test
    void nonBearerAuthorizationIsRejectedOnAdminAndClientEndpoints() {
        given()
                .urlEncodingEnabled(false)
                .contentType("application/json")
                .header("Authorization", "Basic abc")
                .body(Map.of("localId", "whoever"))
                .when().post(ADMIN + ":lookup")
                .then()
                .statusCode(401)
                .body("error.status", equalTo("UNAUTHENTICATED"));

        given()
                .urlEncodingEnabled(false)
                .contentType("application/json")
                .body(Map.of("localId", "whoever"))
                .when().post(ADMIN + ":lookup")
                .then()
                .statusCode(401);

        given()
                .urlEncodingEnabled(false)
                .contentType("application/json")
                .header("Authorization", "Basic abc")
                .body(Map.of("email", "x@example.com", "password", "secret123"))
                .when().post(CLIENT + ":signUp")
                .then()
                .statusCode(403)
                .body("error.message", equalTo("The request is missing a valid API key."));

        given()
                .urlEncodingEnabled(false)
                .contentType("application/json")
                .header("Authorization", "Bearer not-owner")
                .queryParam("key", "fake-api-key")
                .body(Map.of("email", "x@example.com", "password", "secret123"))
                .when().post(CLIENT + ":signUp")
                .then()
                .statusCode(401)
                .body("error.status", equalTo("UNAUTHENTICATED"));
    }

    @Test
    void adminEndpointAcceptsImpersonatedAccessToken() {
        String token = given()
                .urlEncodingEnabled(false)
                .contentType("application/json")
                .body(Map.of("scope", List.of("https://www.googleapis.com/auth/cloud-platform")))
                .when().post("/v1/projects/-/serviceAccounts/admin@test-project.iam.gserviceaccount.com:generateAccessToken")
                .then().statusCode(200)
                .extract().path("accessToken");

        batchGetWithToken(token).statusCode(200);
    }

    @Test
    void hashesAreNotRedactedWhenIamIsNotEnforced() {
        String accounts = accountsOf("iam-not-enforced");
        batchCreate(accounts, Map.of("hashAlgorithm", "SCRYPT", "users", List.of(
                Map.of("localId", "imported", "passwordHash", "aGFzaA==", "salt", "c2FsdA==")))).statusCode(200);

        given()
                .urlEncodingEnabled(false)
                .header("Authorization", "Bearer " + CredentialTokenService.IMPERSONATED_TOKEN_PREFIX + "any")
                .when().get(accounts + ":batchGet")
                .then().statusCode(200)
                .body("users[0].passwordHash", equalTo("aGFzaA=="))
                .body("users[0].salt", equalTo("c2FsdA=="));
    }

    @Test
    void adminEndpointAcceptsServiceAccountKeyAccessToken() {
        String token = given()
                .contentType("application/x-www-form-urlencoded")
                .formParam("grant_type", "urn:ietf:params:oauth:grant-type:jwt-bearer")
                .formParam("assertion", "header.payload.signature")
                .when().post("/token")
                .then().statusCode(200)
                .extract().path("access_token");

        batchGetWithToken(token).statusCode(200);
    }

    private static ValidatableResponse batchGetWithToken(String token) {
        return given()
                .urlEncodingEnabled(false)
                .header("Authorization", "Bearer " + token)
                .when().get(ADMIN + ":batchGet")
                .then();
    }

    @Test
    void anonymousSignUpSetsAnonymousProvider() throws Exception {
        String idToken = given()
                .urlEncodingEnabled(false)
                .contentType("application/json")
                .queryParam("key", "fake-api-key")
                .body(Map.of())
                .when().post(CLIENT + ":signUp")
                .then()
                .statusCode(200)
                .body("idToken", notNullValue())
                .extract().path("idToken");

        Map<String, Object> payload = decodeSegment(idToken, 1);
        assertEquals("anonymous", payload.get("provider_id"));
        assertEquals("anonymous", ((Map<?, ?>) payload.get("firebase")).get("sign_in_provider"));
    }

    @Test
    void createSessionCookieMintsCookieWithSessionIssuer() throws Exception {
        Map<String, Object> signUp = signUpClient("cookie@example.com");
        String idToken = (String) signUp.get("idToken");

        String cookie = given()
                .urlEncodingEnabled(false)
                .contentType("application/json")
                .header("Authorization", "Bearer owner")
                .body(Map.of("idToken", idToken, "validDuration", 3600))
                .when().post(PROJECT + ":createSessionCookie")
                .then()
                .statusCode(200)
                .body("sessionCookie", notNullValue())
                .extract().path("sessionCookie");

        Map<String, Object> header = decodeSegment(cookie, 0);
        Map<String, Object> payload = decodeSegment(cookie, 1);
        assertEquals("none", header.get("alg"));
        assertTrue(cookie.endsWith("."));
        assertEquals("https://session.firebase.google.com/test-project", payload.get("iss"));
        assertEquals("test-project", payload.get("aud"));
        assertEquals(signUp.get("localId"), payload.get("sub"));
        assertEquals(signUp.get("localId"), payload.get("user_id"));
        assertEquals("cookie@example.com", payload.get("email"));
        assertEquals("password", ((Map<?, ?>) payload.get("firebase")).get("sign_in_provider"));
        assertEquals(3600L, num(payload.get("exp")) - num(payload.get("iat")));

        Map<String, Object> idPayload = decodeSegment(idToken, 1);
        assertEquals(idPayload.get("auth_time"), payload.get("auth_time"));
    }

    @Test
    void createSessionCookieDefaultsToFourteenDaysForNonNumericDuration() throws Exception {
        String idToken = (String) signUpClient("cookie-default@example.com").get("idToken");

        for (Object duration : new Object[]{"3600s", 0, "not-a-number"}) {
            String cookie = given()
                    .urlEncodingEnabled(false)
                    .contentType("application/json")
                    .header("Authorization", "Bearer owner")
                    .body(Map.of("idToken", idToken, "validDuration", duration))
                    .when().post(PROJECT + ":createSessionCookie")
                    .then().statusCode(200)
                    .extract().path("sessionCookie");
            Map<String, Object> payload = decodeSegment(cookie, 1);
            assertEquals(14L * 24 * 60 * 60, num(payload.get("exp")) - num(payload.get("iat")));
        }

        String cookie = given()
                .urlEncodingEnabled(false)
                .contentType("application/json")
                .header("Authorization", "Bearer owner")
                .body(Map.of("idToken", idToken))
                .when().post(PROJECT + ":createSessionCookie")
                .then().statusCode(200)
                .extract().path("sessionCookie");
        Map<String, Object> payload = decodeSegment(cookie, 1);
        assertEquals(14L * 24 * 60 * 60, num(payload.get("exp")) - num(payload.get("iat")));
    }

    @Test
    void createSessionCookieCoercesDurationLikeJavaScriptNumber() throws Exception {
        String idToken = (String) signUpClient("cookie-coercion@example.com").get("idToken");

        // Number(v) is non-zero but outside [300, 1209600], so the range check rejects it
        // rather than the coercion silently falling back to the 14-day maximum.
        for (Object duration : new Object[]{0.5, true, "0x10", "0b1010", "1e-3"}) {
            given()
                    .urlEncodingEnabled(false)
                    .contentType("application/json")
                    .header("Authorization", "Bearer owner")
                    .body(Map.of("idToken", idToken, "validDuration", duration))
                    .when().post(PROJECT + ":createSessionCookie")
                    .then()
                    .statusCode(400)
                    .body("error.message", equalTo("INVALID_DURATION"));
        }

        // Number(v) is NaN or 0, so `|| MAX` applies. Double.parseDouble would accept the
        // d/f type suffixes and JavaScript does not; JavaScript rejects a signed 0x literal.
        // "\u200b" is Cf, not whitespace, so Number() leaves it in place and yields NaN.
        for (Object duration : new Object[]{"3600d", "3600f", "-0x10", false, "", "\u200b3600"}) {
            String cookie = given()
                    .urlEncodingEnabled(false)
                    .contentType("application/json")
                    .header("Authorization", "Bearer owner")
                    .body(Map.of("idToken", idToken, "validDuration", duration))
                    .when().post(PROJECT + ":createSessionCookie")
                    .then().statusCode(200)
                    .extract().path("sessionCookie");
            Map<String, Object> payload = decodeSegment(cookie, 1);
            assertEquals(14L * 24 * 60 * 60, num(payload.get("exp")) - num(payload.get("iat")));
        }

        // Number(v) lands in range and is used as-is, including the radix prefixes and
        // exponent notation JavaScript accepts.
        for (Map.Entry<Object, Long> expected : List.of(
                Map.entry((Object) "0x1000", 4096L),
                Map.entry((Object) "3.6e3", 3600L),
                Map.entry((Object) " 3600 ", 3600L),
                // ECMAScript StrWhiteSpace goes beyond String.trim()'s <= U+0020, and beyond
                // String.strip(): Character.isWhitespace excludes the non-breaking spaces.
                Map.entry((Object) "\u00a03600\u00a0", 3600L),
                Map.entry((Object) "\u30003600", 3600L),
                Map.entry((Object) "\u20283600\ufeff", 3600L))) {
            String cookie = given()
                    .urlEncodingEnabled(false)
                    .contentType("application/json")
                    .header("Authorization", "Bearer owner")
                    .body(Map.of("idToken", idToken, "validDuration", expected.getKey()))
                    .when().post(PROJECT + ":createSessionCookie")
                    .then().statusCode(200)
                    .extract().path("sessionCookie");
            Map<String, Object> payload = decodeSegment(cookie, 1);
            assertEquals(expected.getValue().longValue(),
                    num(payload.get("exp")) - num(payload.get("iat")));
        }
    }

    @Test
    void createSessionCookieRejectsBadRequests() {
        String idToken = (String) signUpClient("cookie-errors@example.com").get("idToken");

        given()
                .urlEncodingEnabled(false)
                .contentType("application/json")
                .header("Authorization", "Bearer owner")
                .body(Map.of("validDuration", 3600))
                .when().post(PROJECT + ":createSessionCookie")
                .then()
                .statusCode(400)
                .body("error.message", equalTo("MISSING_ID_TOKEN"));

        for (Object duration : new Object[]{299, -1, 14 * 24 * 60 * 60 + 1}) {
            given()
                    .urlEncodingEnabled(false)
                    .contentType("application/json")
                    .header("Authorization", "Bearer owner")
                    .body(Map.of("idToken", idToken, "validDuration", duration))
                    .when().post(PROJECT + ":createSessionCookie")
                    .then()
                    .statusCode(400)
                    .body("error.message", equalTo("INVALID_DURATION"));
        }

        given()
                .urlEncodingEnabled(false)
                .contentType("application/json")
                .header("Authorization", "Bearer owner")
                .body(Map.of("idToken", "garbage", "validDuration", 1))
                .when().post(PROJECT + ":createSessionCookie")
                .then()
                .statusCode(400)
                .body("error.message", equalTo("INVALID_DURATION"));

        given()
                .urlEncodingEnabled(false)
                .contentType("application/json")
                .header("Authorization", "Bearer owner")
                .body(Map.of("idToken", "garbage", "validDuration", 3600))
                .when().post(PROJECT + ":createSessionCookie")
                .then()
                .statusCode(400)
                .body("error.message", equalTo("INVALID_ID_TOKEN"));
    }

    @Test
    void createSessionCookieRequiresPrivilegedCaller() {
        String idToken = (String) signUpClient("cookie-auth@example.com").get("idToken");

        given()
                .urlEncodingEnabled(false)
                .contentType("application/json")
                .body(Map.of("idToken", idToken, "validDuration", 3600))
                .when().post(PROJECT + ":createSessionCookie")
                .then()
                .statusCode(401)
                .body("error.status", equalTo("UNAUTHENTICATED"));
    }

    @Test
    void createSessionCookieRespectsRevocation() {
        Map<String, Object> signUp = signUpClient("cookie-revoked@example.com");
        String idToken = (String) signUp.get("idToken");

        given()
                .urlEncodingEnabled(false)
                .contentType("application/json")
                .header("Authorization", "Bearer owner")
                .body(Map.of("localId", signUp.get("localId"), "validSince", "9999999999"))
                .when().post(ADMIN + ":update")
                .then().statusCode(200);

        given()
                .urlEncodingEnabled(false)
                .contentType("application/json")
                .header("Authorization", "Bearer owner")
                .body(Map.of("idToken", idToken, "validDuration", 3600))
                .when().post(PROJECT + ":createSessionCookie")
                .then()
                .statusCode(400)
                .body("error.message", equalTo("TOKEN_EXPIRED"));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> signUpClient(String email) {
        return given()
                .urlEncodingEnabled(false)
                .contentType("application/json")
                .queryParam("key", "fake-api-key")
                .body(Map.of("email", email, "password", "secret123"))
                .when().post(CLIENT + ":signUp")
                .then().statusCode(200)
                .extract().as(Map.class);
    }

    private static long num(Object value) {
        return ((Number) value).longValue();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> decodeSegment(String jwt, int index) throws Exception {
        String[] parts = jwt.split("\\.", -1);
        return MAPPER.readValue(Base64.getUrlDecoder().decode(parts[index]), Map.class);
    }
}
