package io.floci.gcp.services.firebaseauth;

import io.floci.gcp.core.common.JacksonConfig;
import io.floci.gcp.core.common.ProjectNumbers;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import tools.jackson.databind.ObjectMapper;

import java.util.Base64;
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
