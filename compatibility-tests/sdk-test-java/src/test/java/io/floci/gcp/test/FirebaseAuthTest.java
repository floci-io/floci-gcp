package io.floci.gcp.test;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.firebase.FirebaseApp;
import com.google.firebase.FirebaseOptions;
import com.google.firebase.auth.AuthErrorCode;
import com.google.firebase.auth.ExportedUserRecord;
import com.google.firebase.auth.FirebaseAuth;
import com.google.firebase.auth.FirebaseAuthException;
import com.google.firebase.auth.FirebaseToken;
import com.google.firebase.auth.GetUsersResult;
import com.google.firebase.auth.ImportUserRecord;
import com.google.firebase.auth.ProviderIdentifier;
import com.google.firebase.auth.SessionCookieOptions;
import com.google.firebase.auth.UserImportOptions;
import com.google.firebase.auth.UserImportResult;
import com.google.firebase.auth.UserInfo;
import com.google.firebase.auth.UserProvider;
import com.google.firebase.auth.UserRecord;
import com.google.firebase.auth.hash.Scrypt;
import com.google.firebase.internal.EmulatorCredentials;
import com.google.firebase.internal.FirebaseProcessEnvironment;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;

/**
 * firebase-admin SDK against floci-gcp via FIREBASE_AUTH_EMULATOR_HOST. Client-mode
 * calls (API-key sign-in) resolve to the emulator's default project, mirroring the
 * official Auth emulator's single-project behavior — so the Firebase app is
 * initialized with that project ID.
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class FirebaseAuthTest {

    private static final String PROJECT_ID =
            System.getenv().getOrDefault("FLOCI_GCP_DEFAULT_PROJECT", "floci-local");
    private static final String UID = "fb-compat-" + TestFixtures.uniqueName("u").replace("-", "");
    private static final String EMAIL = UID.toLowerCase() + "@example.com";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static FirebaseApp app;
    private static FirebaseAuth auth;
    private static String signedInIdToken;

    @BeforeAll
    static void setUp() {
        String host = TestFixtures.endpoint().replaceFirst("^https?://", "");
        FirebaseProcessEnvironment.setenv("FIREBASE_AUTH_EMULATOR_HOST", host);
        app = FirebaseApp.initializeApp(FirebaseOptions.builder()
                .setProjectId(PROJECT_ID)
                .setCredentials(new EmulatorCredentials())
                .build(), "floci-firebase-auth-test");
        auth = FirebaseAuth.getInstance(app);
    }

    @AfterAll
    static void tearDown() throws Exception {
        if (auth != null) {
            try {
                auth.deleteUser(UID);
            } catch (FirebaseAuthException ignored) {
                // already deleted by the test
            }
        }
        if (app != null) {
            app.delete();
        }
    }

    @Test
    @Order(1)
    void createUserAndGetByEmail() throws Exception {
        UserRecord created = auth.createUser(new UserRecord.CreateRequest()
                .setUid(UID)
                .setEmail(EMAIL)
                .setPassword("secret123")
                .setDisplayName("Compat User")
                .setEmailVerified(true));

        assertThat(created.getUid()).isEqualTo(UID);
        assertThat(created.getEmail()).isEqualTo(EMAIL);

        UserRecord fetched = auth.getUserByEmail(EMAIL);
        assertThat(fetched.getUid()).isEqualTo(UID);
        assertThat(fetched.getDisplayName()).isEqualTo("Compat User");
        assertThat(fetched.isEmailVerified()).isTrue();
    }

    @Test
    @Order(2)
    void setCustomClaimsRoundtrip() throws Exception {
        auth.setCustomUserClaims(UID, Map.of("role", "tester"));

        UserRecord fetched = auth.getUser(UID);
        assertThat(fetched.getCustomClaims()).containsEntry("role", "tester");
    }

    @Test
    @Order(3)
    void customTokenSignInAndVerifyIdToken() throws Exception {
        String customToken = auth.createCustomToken(UID, Map.of("premium", true));

        HttpResponse<String> response = HttpClient.newHttpClient().send(
                HttpRequest.newBuilder()
                        .uri(URI.create(TestFixtures.endpoint()
                                + "/identitytoolkit.googleapis.com/v1/accounts:signInWithCustomToken?key=fake-api-key"))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(
                                MAPPER.writeValueAsString(Map.of("token", customToken, "returnSecureToken", true))))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).isEqualTo(200);
        JsonNode body = MAPPER.readTree(response.body());
        assertThat(body.get("isNewUser").asBoolean()).isFalse();
        signedInIdToken = body.get("idToken").asText();

        FirebaseToken decoded = auth.verifyIdToken(signedInIdToken);
        assertThat(decoded.getUid()).isEqualTo(UID);
        assertThat(decoded.getClaims().get("premium")).isEqualTo(true);
        assertThat(decoded.getClaims().get("role")).isEqualTo("tester");
    }

    @Test
    @Order(4)
    void createAndVerifySessionCookie() throws Exception {
        String cookie = auth.createSessionCookie(signedInIdToken,
                SessionCookieOptions.builder().setExpiresIn(TimeUnit.HOURS.toMillis(1)).build());

        FirebaseToken decoded = auth.verifySessionCookie(cookie, true);
        assertThat(decoded.getUid()).isEqualTo(UID);
        assertThat(decoded.getClaims().get("premium")).isEqualTo(true);
        assertThat(decoded.getClaims().get("role")).isEqualTo("tester");
        assertThat(decoded.getClaims().get("iss"))
                .isEqualTo("https://session.firebase.google.com/" + PROJECT_ID);
    }

    @Test
    @Order(5)
    void listUsersContainsCreatedUser() throws Exception {
        List<String> uids = new ArrayList<>();
        auth.listUsers(null).iterateAll().forEach(user -> uids.add(user.getUid()));

        assertThat(uids).contains(UID);
    }

    @Test
    @Order(6)
    void revokeRefreshTokensInvalidatesIdToken() throws Exception {
        Thread.sleep(1100);
        auth.revokeRefreshTokens(UID);

        assertThatThrownBy(() -> auth.verifyIdToken(signedInIdToken, true))
                .isInstanceOf(FirebaseAuthException.class);
    }

    @Test
    @Order(7)
    void deleteUserRemovesAccount() throws Exception {
        auth.deleteUser(UID);

        assertThatThrownBy(() -> auth.getUser(UID))
                .isInstanceOf(FirebaseAuthException.class);
    }

    @Test
    void providerDataFollowsEmailAndPhoneNumber() throws Exception {
        String uid = UID + "-providers";
        String oldEmail = uid.toLowerCase() + "-old@example.com";
        String newEmail = uid.toLowerCase() + "-new@example.com";
        String phoneNumber = "+1555" + (1_000_000 + new Random().nextInt(9_000_000));
        auth.createUser(new UserRecord.CreateRequest()
                .setUid(uid)
                .setEmail(oldEmail)
                .setPassword("secret123")
                .setPhoneNumber(phoneNumber));
        try {
            assertThat(auth.getUser(uid).getProviderData())
                    .extracting(UserInfo::getProviderId, UserInfo::getUid)
                    .containsExactlyInAnyOrder(tuple("password", oldEmail), tuple("phone", phoneNumber));

            auth.updateUser(new UserRecord.UpdateRequest(uid).setEmail(newEmail).setDisplayName("New Name"));
            assertThat(auth.getUser(uid).getProviderData())
                    .extracting(UserInfo::getProviderId, UserInfo::getUid, UserInfo::getDisplayName)
                    .containsExactlyInAnyOrder(
                            tuple("password", newEmail, "New Name"), tuple("phone", phoneNumber, null));

            auth.updateUser(new UserRecord.UpdateRequest(uid).setPhoneNumber(null));
            assertThat(auth.getUser(uid).getProviderData())
                    .extracting(UserInfo::getProviderId)
                    .containsExactly("password");
        } finally {
            auth.deleteUser(uid);
        }
    }

    @Test
    @Order(8)
    void importUsersKeepsPasswordHashAndSalt() throws Exception {
        String uid = UID + "-import";
        byte[] passwordHash = new byte[64];
        Arrays.fill(passwordHash, (byte) 0xfb);
        byte[] passwordSalt = "import-salt".getBytes(StandardCharsets.UTF_8);
        ImportUserRecord user = ImportUserRecord.builder()
                .setUid(uid)
                .setEmail(uid.toLowerCase() + "@example.com")
                .setPasswordHash(passwordHash)
                .setPasswordSalt(passwordSalt)
                .putCustomClaim("role", "imported")
                .addUserProvider(UserProvider.builder()
                        .setProviderId("google.com")
                        .setUid(uid + "-google")
                        .build())
                .build();
        UserImportOptions scrypt = UserImportOptions.withHash(Scrypt.builder()
                .setKey("signer-key".getBytes(StandardCharsets.UTF_8))
                .setSaltSeparator(new byte[] {7})
                .setRounds(8)
                .setMemoryCost(14)
                .build());
        try {
            UserImportResult imported = auth.importUsers(List.of(user), scrypt);
            assertThat(imported.getSuccessCount()).isEqualTo(1);
            assertThat(imported.getErrors()).isEmpty();

            ExportedUserRecord exported = null;
            for (ExportedUserRecord candidate : auth.listUsers(null).iterateAll()) {
                if (uid.equals(candidate.getUid())) {
                    exported = candidate;
                }
            }
            assertThat(exported).isNotNull();
            assertThat(Base64.getUrlDecoder().decode(exported.getPasswordHash())).isEqualTo(passwordHash);
            assertThat(Base64.getUrlDecoder().decode(exported.getPasswordSalt())).isEqualTo(passwordSalt);
            assertThat(exported.getCustomClaims()).containsEntry("role", "imported");
            assertThat(exported.getProviderData()).extracting(UserInfo::getProviderId)
                    .containsExactly("google.com", "password");

            UserImportResult repeated = auth.importUsers(List.of(user), scrypt);
            assertThat(repeated.getFailureCount()).isEqualTo(1);
            assertThat(repeated.getErrors().get(0).getIndex()).isZero();
        } finally {
            auth.deleteUser(uid);
        }
    }

    @Test
    @Order(9)
    void getUsersByProviderUid() throws Exception {
        String uid = UID + "-provider";
        String googleUid = uid + "-google";
        ImportUserRecord user = ImportUserRecord.builder()
                .setUid(uid)
                .addUserProvider(UserProvider.builder()
                        .setProviderId("google.com")
                        .setUid(googleUid)
                        .build())
                .build();
        assertThat(auth.importUsers(List.of(user)).getErrors()).isEmpty();
        try {
            assertThat(auth.getUserByProviderUid("google.com", googleUid).getUid()).isEqualTo(uid);

            ProviderIdentifier unknown = new ProviderIdentifier("google.com", googleUid + "-unknown");
            GetUsersResult result = auth.getUsers(List.of(new ProviderIdentifier("google.com", googleUid), unknown));
            assertThat(result.getUsers()).extracting(UserRecord::getUid).containsExactly(uid);
            assertThat(result.getNotFound()).containsExactly(unknown);

            assertThatThrownBy(() -> auth.getUserByProviderUid("google.com", googleUid + "-unknown"))
                    .isInstanceOfSatisfying(FirebaseAuthException.class, e ->
                            assertThat(e.getAuthErrorCode()).isEqualTo(AuthErrorCode.USER_NOT_FOUND));
        } finally {
            auth.deleteUser(uid);
        }
    }

    @Test
    @Order(10)
    void linkAndUnlinkFederatedProvider() throws Exception {
        String uid = UID + "-link";
        String otherUid = uid + "-other";
        String googleUid = uid + "-google";
        UserProvider google = UserProvider.builder().setProviderId("google.com").setUid(googleUid).build();
        auth.createUser(new UserRecord.CreateRequest().setUid(uid));
        auth.createUser(new UserRecord.CreateRequest().setUid(otherUid));
        try {
            UserRecord linked = auth.updateUser(new UserRecord.UpdateRequest(uid).setProviderToLink(google));
            assertThat(linked.getProviderData())
                    .extracting(UserInfo::getProviderId, UserInfo::getUid)
                    .containsExactly(tuple("google.com", googleUid));
            assertThat(auth.getUserByProviderUid("google.com", googleUid).getUid()).isEqualTo(uid);

            assertThatThrownBy(() -> auth.updateUser(
                    new UserRecord.UpdateRequest(otherUid).setProviderToLink(google)))
                    .isInstanceOf(FirebaseAuthException.class)
                    .hasMessageContaining("FEDERATED_USER_ID_ALREADY_LINKED");

            UserRecord unlinked = auth.updateUser(
                    new UserRecord.UpdateRequest(uid).setProvidersToUnlink(List.of("google.com")));
            assertThat(unlinked.getProviderData()).isEmpty();
        } finally {
            auth.deleteUsers(List.of(uid, otherUid));
        }
    }
}
