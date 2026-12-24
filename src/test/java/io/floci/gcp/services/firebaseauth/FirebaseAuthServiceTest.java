package io.floci.gcp.services.firebaseauth;

import io.floci.core.storage.InMemoryStorage;
import io.floci.gcp.services.firebaseauth.model.StoredUser;
import io.floci.gcp.testing.ThreadStates;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

class FirebaseAuthServiceTest {

    private static final String PROJECT = "p1";
    private static final String ANN = "ann";
    private static final String BOB = "bob";
    private static final String DISABLED = "disabled";
    private static final String NEW = "new";
    private static final String ANN_EMAIL = "ann@example.com";
    private static final String NEW_EMAIL = "new@example.com";
    private static final String PASSWORD = "secret1";
    private static final String PHONE = "+15555550100";
    private static final Map<String, Object> PROVIDER = Map.of("providerId", "google.com", "rawId", "g1");

    private PausableUserStore store;
    private FirebaseAuthService service;
    private String refreshToken;

    @BeforeEach
    void setUp() {
        store = new PausableUserStore();
        service = new FirebaseAuthService(store, null);
        service.signUp(PROJECT, Map.of("localId", ANN, "email", ANN_EMAIL, "password", PASSWORD), true);
        service.signUp(PROJECT, Map.of("localId", BOB), true);
        service.signUp(PROJECT, Map.of("localId", DISABLED, "disabled", true), true);
        refreshToken = (String) service.signInWithPassword(PROJECT,
                Map.of("email", ANN_EMAIL, "password", PASSWORD)).get("refreshToken");
    }

    @ParameterizedTest(name = "{0}, then {1}")
    @MethodSource("racesForAUniqueValue")
    void writeThatWouldTakeAUsedValueWaitsForTheOtherAndIsRefused(Write first, Write second, String refusal)
            throws Exception {
        ExecutionException refused = assertThrows(ExecutionException.class, () -> race(first, second));

        assertInstanceOf(FirebaseAuthException.class, refused.getCause());
        assertEquals(refusal, refused.getCause().getMessage());
    }

    static Stream<Arguments> racesForAUniqueValue() {
        return Stream.of(
                raced(clientSignUp(), clientSignUp(), "EMAIL_EXISTS"),
                raced(clientSignUp(), update(ANN, "email", NEW_EMAIL), "EMAIL_EXISTS"),
                raced(update(ANN, "email", NEW_EMAIL), clientSignUp(), "EMAIL_EXISTS"),
                raced(update(ANN, "email", NEW_EMAIL), update(BOB, "email", NEW_EMAIL), "EMAIL_EXISTS"),
                raced(upload("email", NEW_EMAIL), update(ANN, "email", NEW_EMAIL), "EMAIL_EXISTS"),
                raced(adminSignUp("phoneNumber", PHONE), update(ANN, "phoneNumber", PHONE), "PHONE_NUMBER_EXISTS"),
                raced(update(ANN, "phoneNumber", PHONE), adminSignUp("phoneNumber", PHONE), "PHONE_NUMBER_EXISTS"),
                raced(update(ANN, "phoneNumber", PHONE), update(BOB, "phoneNumber", PHONE), "PHONE_NUMBER_EXISTS"),
                raced(upload("phoneNumber", PHONE), update(ANN, "phoneNumber", PHONE), "PHONE_NUMBER_EXISTS"),
                raced(update(ANN, "linkProviderUserInfo", PROVIDER), update(BOB, "linkProviderUserInfo", PROVIDER),
                        "FEDERATED_USER_ID_ALREADY_LINKED"),
                raced(upload("providerUserInfo", List.of(PROVIDER)), update(ANN, "linkProviderUserInfo", PROVIDER),
                        "FEDERATED_USER_ID_ALREADY_LINKED"),
                raced(adminSignUp("displayName", "A"), adminSignUp("displayName", "B"), "DUPLICATE_LOCAL_ID"),
                raced(customTokenSignIn(NEW), adminSignUp("displayName", "B"), "DUPLICATE_LOCAL_ID"),
                raced(upload("displayName", "A"), adminSignUp("displayName", "B"), "DUPLICATE_LOCAL_ID"));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("uploadsOfAUsedValue")
    void uploadOfAUsedValueWaitsForTheOtherWriteAndIsRefused(Write first, Write upload) throws Exception {
        race(first, upload);

        assertNull(service.getUser(PROJECT, NEW));
    }

    static Stream<Arguments> uploadsOfAUsedValue() {
        return Stream.of(
                Arguments.of(
                        update(ANN, "email", NEW_EMAIL), upload("email", NEW_EMAIL)),
                Arguments.of(
                        update(ANN, "linkProviderUserInfo", PROVIDER), upload("providerUserInfo", List.of(PROVIDER))));
    }

    @ParameterizedTest(name = "{0}, then {1}")
    @MethodSource("writesThenDeletes")
    void deleteWaitsForAWriteAndTheAccountStaysDeleted(Write write, Write delete) throws Exception {
        race(write, delete);

        assertNull(service.getUser(PROJECT, ANN));
    }

    static Stream<Arguments> writesThenDeletes() {
        return writesToAnn().flatMap(write -> deletesOfAnn()
                .map(delete -> Arguments.of(write, delete)));
    }

    @ParameterizedTest(name = "{0}, then {1}")
    @MethodSource("deletesThenWrites")
    void writeWaitsForADeleteAndDoesNotRestoreTheAccount(Write delete, Write write, String refusal) {
        ExecutionException refused = assertThrows(ExecutionException.class, () -> race(delete, write));

        assertInstanceOf(FirebaseAuthException.class, refused.getCause());
        assertEquals(refusal, refused.getCause().getMessage());
        assertNull(service.getUser(PROJECT, ANN));
    }

    static Stream<Arguments> deletesThenWrites() {
        return deletesOfAnn().flatMap(delete -> Stream.of(
                raced(delete, passwordSignIn(), "EMAIL_NOT_FOUND"),
                raced(delete, update(ANN, "displayName", "Ann"), "USER_NOT_FOUND"),
                raced(delete, tokenRefresh(), "INVALID_REFRESH_TOKEN")));
    }

    @Test
    void customTokenSignInWaitsForADeleteAndCreatesANewAccount() throws Exception {
        race(deletesOfAnn().findFirst().orElseThrow(), customTokenSignIn(ANN));

        assertNull(service.getUser(PROJECT, ANN).getEmail());
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("writesToAnn")
    void updateWaitsForAnotherWriteAndBothChangesAreKept(Write write) throws Exception {
        race(write, update(ANN, "photoUrl", "https://example.com/a.png"));

        StoredUser ann = service.getUser(PROJECT, ANN);
        assertEquals("https://example.com/a.png", ann.getPhotoUrl());
        assertEquals("displayName update of ann".equals(write.name()) ? "Ann" : null, ann.getDisplayName());
        assertEquals("custom token sign-in of ann".equals(write.name()) ? true : null, ann.getCustomAuth());
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("writesToAnn")
    void writeWaitsForAnUpdateAndKeepsItsChange(Write write) throws Exception {
        race(update(ANN, "photoUrl", "https://example.com/a.png"), write);

        assertEquals("https://example.com/a.png", service.getUser(PROJECT, ANN).getPhotoUrl());
    }

    @Test
    void batchDeleteWaitsForAnUpdateThatEnablesTheAccountAndKeepsIt() throws Exception {
        race(update(DISABLED, "disableUser", false), new Write("batch delete without force",
                test -> test.service.batchDelete(PROJECT, Map.of("localIds", List.of(DISABLED)))));

        assertNotNull(service.getUser(PROJECT, DISABLED));
    }

    @Test
    void writeToAnotherProjectDoesNotWait() throws Exception {
        store.armPause();
        try (ExecutorService executor = Executors.newFixedThreadPool(2)) {
            Future<?> firstCall = executor.submit(() -> update(ANN, "displayName", "Ann").call().accept(this));
            try {
                assertTrue(store.entered.await(5, TimeUnit.SECONDS));
                executor.submit(() -> service.signUp("p2", Map.of("localId", ANN), true)).get(5, TimeUnit.SECONDS);
            } finally {
                store.release.countDown();
            }
            firstCall.get(5, TimeUnit.SECONDS);
        }
    }

    /** Starts the second write while the first is inside its first store change, and checks that it waits. */
    private void race(Write first, Write second) throws Exception {
        store.armPause();
        try (ExecutorService executor = Executors.newFixedThreadPool(2)) {
            Future<?> firstCall = executor.submit(() -> first.call().accept(this));
            AtomicReference<Thread> secondThread = new AtomicReference<>();
            Future<?> secondCall;
            try {
                assertTrue(store.entered.await(5, TimeUnit.SECONDS), first + " never changed the store");
                secondCall = executor.submit(() -> {
                    secondThread.set(Thread.currentThread());
                    second.call().accept(this);
                });
                ThreadStates.awaitBlockedOrDone(secondThread, secondCall);
                assertFalse(secondCall.isDone(), second + " ran while " + first + " was in progress");
            } finally {
                store.release.countDown();
            }
            firstCall.get(5, TimeUnit.SECONDS);
            secondCall.get(5, TimeUnit.SECONDS);
        }
    }

    private static Arguments raced(Write first, Write second, String refusal) {
        return Arguments.of(first, second, refusal);
    }

    static Stream<Write> writesToAnn() {
        return Stream.of(passwordSignIn(), customTokenSignIn(ANN), tokenRefresh(),
                update(ANN, "displayName", "Ann"));
    }

    private static Stream<Write> deletesOfAnn() {
        return Stream.of(
                new Write("delete", test -> test.service.delete(PROJECT, Map.of("localId", ANN), true)),
                new Write("batch delete", test -> test.service.batchDelete(PROJECT,
                        Map.of("localIds", List.of(ANN), "force", true))),
                new Write("delete of all accounts", test -> test.service.deleteAllAccounts(PROJECT)));
    }

    private static Write clientSignUp() {
        return new Write("client sign-up", test -> test.service.signUp(PROJECT,
                Map.of("email", NEW_EMAIL, "password", PASSWORD), false));
    }

    private static Write adminSignUp(String field, Object value) {
        return new Write("admin sign-up with " + field, test -> test.service.signUp(PROJECT,
                Map.of("localId", NEW, field, value), true));
    }

    private static Write upload(String field, Object value) {
        return new Write("upload with " + field, test -> test.service.batchCreate(PROJECT,
                Map.of("users", List.of(Map.of("localId", NEW, field, value)))));
    }

    private static Write update(String localId, String field, Object value) {
        return new Write(field + " update of " + localId, test -> test.service.update(PROJECT,
                Map.of("localId", localId, field, value), true, false));
    }

    private static Write passwordSignIn() {
        return new Write("password sign-in", test -> test.service.signInWithPassword(PROJECT,
                Map.of("email", ANN_EMAIL, "password", PASSWORD)));
    }

    private static Write customTokenSignIn(String localId) {
        return new Write("custom token sign-in of " + localId, test -> test.service.signInWithCustomToken(PROJECT,
                Map.of("token", "{\"uid\":\"" + localId + "\"}")));
    }

    private static Write tokenRefresh() {
        return new Write("token refresh", test -> test.service.grantToken(PROJECT, "refresh_token",
                test.refreshToken));
    }

    private record Write(String name, Consumer<FirebaseAuthServiceTest> call) {
        @Override
        public String toString() {
            return name;
        }
    }

    /** Holds one put or delete until the test releases it. */
    private static final class PausableUserStore extends InMemoryStorage<String, String> {
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        private final AtomicBoolean armed = new AtomicBoolean();

        void armPause() {
            armed.set(true);
        }

        @Override
        public void put(String key, String value) {
            pause();
            super.put(key, value);
        }

        @Override
        public void delete(String key) {
            pause();
            super.delete(key);
        }

        private void pause() {
            if (!armed.compareAndSet(true, false)) {
                return;
            }
            entered.countDown();
            try {
                assertTrue(release.await(10, TimeUnit.SECONDS), "the paused change was never released");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
        }
    }
}
