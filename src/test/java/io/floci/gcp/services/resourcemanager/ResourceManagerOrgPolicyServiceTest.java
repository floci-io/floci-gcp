package io.floci.gcp.services.resourcemanager;

import io.floci.core.storage.InMemoryStorage;
import io.floci.gcp.core.common.GcpException;
import io.floci.gcp.core.common.ProjectRecord;
import io.floci.gcp.core.common.ProjectRegistry;
import io.floci.gcp.testing.ThreadStates;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ResourceManagerOrgPolicyServiceTest {

    private static final String SKIP_NETWORK = "constraints/compute.skipDefaultNetworkCreation";
    private static final String SERIAL_PORT = "constraints/compute.disableSerialPortAccess";

    private PausingStorage storage;
    private ResourceManagerOrgPolicyService service;

    @BeforeEach
    void setUp() {
        ProjectRegistry projects = mock(ProjectRegistry.class);
        when(projects.require(anyString())).thenAnswer(invocation -> {
            ProjectRecord record = new ProjectRecord();
            record.setProjectId(invocation.getArgument(0));
            return record;
        });
        storage = new PausingStorage();
        service = new ResourceManagerOrgPolicyService(storage, projects);
    }

    private static Map<String, Object> unset(String constraint) {
        return Map.of("constraint", constraint, "etag", "BwVUSr8Q7Ng=");
    }

    private static Map<String, Object> booleanPolicy(String constraint, boolean enforced) {
        return Map.of("policy", Map.of("constraint", constraint, "booleanPolicy", Map.of("enforced", enforced)));
    }

    @Test
    void setReturnsThePolicyWithAnEtagAndUpdateTime() {
        Map<String, Object> set = service.setOrgPolicy("proj-a", booleanPolicy(SKIP_NETWORK, true));

        assertEquals(SKIP_NETWORK, set.get("constraint"));
        assertEquals(Map.of("enforced", true), set.get("booleanPolicy"));
        assertNotNull(set.get("etag"));
        assertNotNull(set.get("updateTime"));
        assertEquals(set, service.getOrgPolicy("proj-a", Map.of("constraint", SKIP_NETWORK)));
    }

    @Test
    void setReplacesThePolicyOfTheSameConstraintWithANewEtag() {
        Map<String, Object> first = service.setOrgPolicy("proj-a", booleanPolicy(SKIP_NETWORK, true));
        Map<String, Object> second = service.setOrgPolicy("proj-a", booleanPolicy(SKIP_NETWORK, false));

        assertNotEquals(first.get("etag"), second.get("etag"));
        Map<String, Object> read = service.getOrgPolicy("proj-a", Map.of("constraint", SKIP_NETWORK));
        assertEquals(Map.of("enforced", false), read.get("booleanPolicy"));
        assertEquals(1, ((List<?>) service.listOrgPolicies("proj-a").get("policies")).size());
    }

    @Test
    void getOfAConstraintWithoutAPolicyReturnsTheConstraintAndTheUnsetEtag() {
        assertEquals(unset(SKIP_NETWORK),
                service.getOrgPolicy("proj-a", Map.of("constraint", SKIP_NETWORK)));
    }

    @Test
    void listReturnsTheProjectPoliciesOrderedByConstraint() {
        service.setOrgPolicy("proj-a", booleanPolicy(SKIP_NETWORK, true));
        service.setOrgPolicy("proj-a", booleanPolicy(SERIAL_PORT, true));
        service.setOrgPolicy("proj-b", booleanPolicy("constraints/iam.disableServiceAccountKeyCreation", true));

        List<?> listed = (List<?>) service.listOrgPolicies("proj-a").get("policies");

        assertEquals(2, listed.size());
        assertEquals(SERIAL_PORT, ((Map<?, ?>) listed.get(0)).get("constraint"));
        assertEquals(SKIP_NETWORK, ((Map<?, ?>) listed.get(1)).get("constraint"));
    }

    @Test
    void listWithoutPoliciesOmitsThePoliciesField() {
        assertFalse(service.listOrgPolicies("proj-a").containsKey("policies"));
    }

    @Test
    void policiesOfOneProjectAreNotVisibleInAnother() {
        service.setOrgPolicy("proj-a", booleanPolicy(SKIP_NETWORK, true));

        assertEquals(unset(SKIP_NETWORK),
                service.getOrgPolicy("proj-b", Map.of("constraint", SKIP_NETWORK)));
        assertFalse(service.listOrgPolicies("proj-b").containsKey("policies"));
    }

    @Test
    void clearRemovesThePolicyAndToleratesAConstraintWithoutOne() {
        service.setOrgPolicy("proj-a", booleanPolicy(SKIP_NETWORK, true));

        service.clearOrgPolicy("proj-a", Map.of("constraint", SKIP_NETWORK));
        service.clearOrgPolicy("proj-a", Map.of("constraint", SKIP_NETWORK));

        assertEquals(unset(SKIP_NETWORK),
                service.getOrgPolicy("proj-a", Map.of("constraint", SKIP_NETWORK)));
        assertFalse(service.listOrgPolicies("proj-a").containsKey("policies"));
    }

    @Test
    void aPolicyStoredUnderAMalformedNameByAnEarlierVersionCanBeCleared() {
        String malformed = "constraints/x";
        storage.put("projects/proj-a/orgPolicies/" + malformed, Map.of("constraint", malformed,
                "etag", "c3RvcmVk", "booleanPolicy", Map.of("enforced", true)));

        assertEquals(409, assertThrows(GcpException.class, () -> service.clearOrgPolicy("proj-a",
                Map.of("constraint", malformed, "etag", "c3RhbGU="))).getHttpStatus());
        assertEquals(400, assertThrows(GcpException.class, () -> service.clearOrgPolicy("proj-b",
                Map.of("constraint", malformed))).getHttpStatus());
        service.clearOrgPolicy("proj-a", Map.of("constraint", malformed));

        assertFalse(service.listOrgPolicies("proj-a").containsKey("policies"));
        assertEquals(400, assertThrows(GcpException.class, () -> service.clearOrgPolicy("proj-a",
                Map.of("constraint", malformed))).getHttpStatus());
    }

    @Test
    void anEtagThatIsNotTheStoredPolicysAbortsTheWrite() {
        Map<String, Object> first = service.setOrgPolicy("proj-a", booleanPolicy(SKIP_NETWORK, true));
        Map<String, Object> stale = Map.of("constraint", SKIP_NETWORK, "etag", "c3RhbGU=",
                "booleanPolicy", Map.of("enforced", false));

        assertEquals(409, assertThrows(GcpException.class,
                () -> service.setOrgPolicy("proj-a", Map.of("policy", stale))).getHttpStatus());
        assertEquals(409, assertThrows(GcpException.class,
                () -> service.clearOrgPolicy("proj-a", stale)).getHttpStatus());
        assertEquals(409, assertThrows(GcpException.class,
                () -> service.clearOrgPolicy("proj-b", stale)).getHttpStatus());

        assertEquals(first.get("etag"),
                service.getOrgPolicy("proj-a", Map.of("constraint", SKIP_NETWORK)).get("etag"));
    }

    @Test
    void theUnsetEtagAppliesOnlyWhileTheConstraintHasNoPolicy() {
        Object unset = service.getOrgPolicy("proj-a", Map.of("constraint", SKIP_NETWORK)).get("etag");
        service.clearOrgPolicy("proj-a", Map.of("constraint", SKIP_NETWORK, "etag", unset));

        Map<String, Object> created = service.setOrgPolicy("proj-a", booleanPolicy(SKIP_NETWORK, true, unset));

        assertEquals(409, assertThrows(GcpException.class,
                () -> service.setOrgPolicy("proj-a", booleanPolicy(SKIP_NETWORK, false, unset))).getHttpStatus());
        assertEquals(409, assertThrows(GcpException.class, () -> service.clearOrgPolicy("proj-a",
                Map.of("constraint", SKIP_NETWORK, "etag", unset))).getHttpStatus());
        assertEquals(created, service.getOrgPolicy("proj-a", Map.of("constraint", SKIP_NETWORK)));
    }

    @Test
    void ofTwoFirstWritesWithTheUnsetEtagOnlyOneApplies() throws Exception {
        Object unset = unset(SKIP_NETWORK).get("etag");

        race(() -> service.setOrgPolicy("proj-a", booleanPolicy(SKIP_NETWORK, true, unset)),
                () -> service.setOrgPolicy("proj-a", booleanPolicy(SKIP_NETWORK, false, unset)));

        assertEquals(Map.of("enforced", true),
                service.getOrgPolicy("proj-a", Map.of("constraint", SKIP_NETWORK)).get("booleanPolicy"));
    }

    @Test
    void anEtagMatchesByItsBytesInEitherBase64Alphabet() {
        Map<String, Object> stored = Map.of("constraint", SKIP_NETWORK, "etag", "+/+/+/+/+/8=",
                "booleanPolicy", Map.of("enforced", true));
        storage.put("projects/proj-a/orgPolicies/" + SKIP_NETWORK, stored);

        service.clearOrgPolicy("proj-a", Map.of("constraint", SKIP_NETWORK, "etag", "-_-_-_-_-_8"));

        assertEquals(unset(SKIP_NETWORK), service.getOrgPolicy("proj-a", Map.of("constraint", SKIP_NETWORK)));
    }

    @Test
    void anEtagThatIsNotBase64IsRejected() {
        assertEquals(400, assertThrows(GcpException.class,
                () -> service.setOrgPolicy("proj-a", booleanPolicy(SKIP_NETWORK, true, "not base64!"))).getHttpStatus());
        for (Object etag : List.of("not base64!", 7)) {
            assertEquals(400, assertThrows(GcpException.class, () -> service.clearOrgPolicy("proj-a",
                    Map.of("constraint", SKIP_NETWORK, "etag", etag))).getHttpStatus());
        }
    }

    @Test
    void ofTwoSetsWithTheSameEtagOnlyTheFirstWrites() throws Exception {
        Object etag = service.setOrgPolicy("proj-a", booleanPolicy(SKIP_NETWORK, false)).get("etag");

        race(() -> service.setOrgPolicy("proj-a", booleanPolicy(SKIP_NETWORK, true, etag)),
                () -> service.setOrgPolicy("proj-a", booleanPolicy(SKIP_NETWORK, false, etag)));

        assertEquals(Map.of("enforced", true),
                service.getOrgPolicy("proj-a", Map.of("constraint", SKIP_NETWORK)).get("booleanPolicy"));
    }

    @Test
    void aClearRacingASetWithTheSameEtagIsAborted() throws Exception {
        Object etag = service.setOrgPolicy("proj-a", booleanPolicy(SKIP_NETWORK, false)).get("etag");

        race(() -> service.setOrgPolicy("proj-a", booleanPolicy(SKIP_NETWORK, true, etag)),
                () -> service.clearOrgPolicy("proj-a", Map.of("constraint", SKIP_NETWORK, "etag", etag)));

        assertEquals(Map.of("enforced", true),
                service.getOrgPolicy("proj-a", Map.of("constraint", SKIP_NETWORK)).get("booleanPolicy"));
    }

    @Test
    void aSetRacingAClearWithTheSameEtagIsAborted() throws Exception {
        Object etag = service.setOrgPolicy("proj-a", booleanPolicy(SKIP_NETWORK, false)).get("etag");

        race(() -> service.clearOrgPolicy("proj-a", Map.of("constraint", SKIP_NETWORK, "etag", etag)),
                () -> service.setOrgPolicy("proj-a", booleanPolicy(SKIP_NETWORK, true, etag)));

        assertEquals(unset(SKIP_NETWORK),
                service.getOrgPolicy("proj-a", Map.of("constraint", SKIP_NETWORK)));
    }

    /**
     * Holds {@code winner} between its {@code etag} check and its write while {@code loser} starts, then
     * expects the winner to succeed and the loser to be aborted.
     */
    private void race(Runnable winner, Runnable loser) throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            storage.pauseNextWrite();
            Future<?> first = executor.submit(winner);
            assertTrue(storage.paused.await(5, TimeUnit.SECONDS));

            AtomicReference<Thread> competitor = new AtomicReference<>();
            Future<?> second = executor.submit(() -> {
                competitor.set(Thread.currentThread());
                loser.run();
            });
            ThreadStates.awaitBlockedOrDone(competitor, second);
            storage.resume.countDown();

            first.get(5, TimeUnit.SECONDS);
            ExecutionException failure = assertThrows(ExecutionException.class,
                    () -> second.get(5, TimeUnit.SECONDS));
            assertEquals(409, assertInstanceOf(GcpException.class, failure.getCause()).getHttpStatus());
        } finally {
            storage.resume.countDown();
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    @Test
    void aPolicyThatDoesNotMatchTheApiShapeIsRejected() {
        List<Map<String, Object>> bodies = List.of(
                Map.of(),
                Map.of("unknownField", true, "booleanPolicy", Map.of()),
                Map.of("booleanPolicy", Map.of(), "listPolicy", Map.of()),
                Map.of("booleanPolicy", true),
                Map.of("booleanPolicy", Map.of("enforced", "yes")),
                Map.of("listPolicy", Map.of("allowedValues", "projects/a")),
                Map.of("listPolicy", Map.of("allValues", "ALLOW", "deniedValues", List.of("projects/a"))),
                Map.of("restoreDefault", Map.of("enforced", true)),
                Map.of("booleanPolicy", Map.of(), "version", false),
                Map.of("booleanPolicy", true, "boolean_policy", Map.of()));

        for (Map<String, Object> body : bodies) {
            Map<String, Object> policy = new LinkedHashMap<>(body);
            policy.put("constraint", SKIP_NETWORK);
            assertEquals(400, assertThrows(GcpException.class,
                    () -> service.setOrgPolicy("proj-a", Map.of("policy", policy))).getHttpStatus(), body.toString());
        }
        assertEquals(unset(SKIP_NETWORK),
                service.getOrgPolicy("proj-a", Map.of("constraint", SKIP_NETWORK)));
    }

    @Test
    void anUndefinedFieldIsRejectedEvenWhenNull() {
        Map<String, Object> policy = new LinkedHashMap<>(Map.of("constraint", SKIP_NETWORK, "booleanPolicy", Map.of()));
        policy.put("unknownField", null);

        assertEquals(400, assertThrows(GcpException.class,
                () -> service.setOrgPolicy("proj-a", Map.of("policy", policy))).getHttpStatus());
    }

    @Test
    void restoreDefaultAndSnakeCaseFieldsAreAccepted() {
        service.setOrgPolicy("proj-a", Map.of("policy",
                Map.of("constraint", SKIP_NETWORK, "restoreDefault", Map.of())));
        Map<String, Object> stored = service.setOrgPolicy("proj-a", Map.of("policy",
                Map.of("constraint", SERIAL_PORT, "boolean_policy", Map.of("enforced", true))));

        assertEquals(Map.of("enforced", true), stored.get("booleanPolicy"));
        assertFalse(stored.containsKey("boolean_policy"));
    }

    private static Map<String, Object> booleanPolicy(String constraint, boolean enforced, Object etag) {
        return Map.of("policy", Map.of("constraint", constraint, "etag", etag,
                "booleanPolicy", Map.of("enforced", enforced)));
    }

    private static final class PausingStorage extends InMemoryStorage<String, Map<String, Object>> {
        private final AtomicBoolean pauseNext = new AtomicBoolean();
        private final CountDownLatch paused = new CountDownLatch(1);
        private final CountDownLatch resume = new CountDownLatch(1);

        void pauseNextWrite() {
            pauseNext.set(true);
        }

        @Override
        public void put(String key, Map<String, Object> value) {
            pauseIfAsked();
            super.put(key, value);
        }

        @Override
        public void delete(String key) {
            pauseIfAsked();
            super.delete(key);
        }

        private void pauseIfAsked() {
            if (!pauseNext.compareAndSet(true, false)) {
                return;
            }
            paused.countDown();
            try {
                assertTrue(resume.await(5, TimeUnit.SECONDS));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError("Interrupted while paused before a write", e);
            }
        }
    }

    @Test
    void aRequestWithoutAConstraintIsRejected() {
        assertEquals(400, assertThrows(GcpException.class,
                () -> service.setOrgPolicy("proj-a", Map.of("policy", Map.of("booleanPolicy", Map.of())))).getHttpStatus());
        assertEquals(400, assertThrows(GcpException.class,
                () -> service.setOrgPolicy("proj-a", Map.of())).getHttpStatus());
        assertEquals(400, assertThrows(GcpException.class,
                () -> service.getOrgPolicy("proj-a", Map.of())).getHttpStatus());
        assertEquals(400, assertThrows(GcpException.class,
                () -> service.clearOrgPolicy("proj-a", Map.of("constraint", " "))).getHttpStatus());
    }
}
