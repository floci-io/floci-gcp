package io.floci.gcp.services.pubsub;

import io.floci.core.storage.InMemoryStorage;
import io.floci.gcp.core.common.GcpException;
import io.floci.gcp.services.iam.IamService;
import io.floci.gcp.services.iam.IamServices;
import io.floci.gcp.services.iam.model.StoredPolicy;
import io.floci.gcp.services.pubsub.model.StoredSchema;
import io.floci.gcp.testing.ThreadStates;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PubSubSchemaPolicyServiceTest {

    private static final String PARENT = "projects/p1";
    private static final String SCHEMA = PARENT + "/schemas/states";
    private static final String AVRO = "AVRO";
    private static final String DEFINITION =
            "{\"type\":\"record\",\"name\":\"State\",\"fields\":[{\"name\":\"name\",\"type\":\"string\"}]}";
    private static final String WIDER = "{\"type\":\"record\",\"name\":\"State\",\"fields\":["
            + "{\"name\":\"name\",\"type\":\"string\"},{\"name\":\"capital\",\"type\":\"string\",\"default\":\"\"}]}";
    private static final String MEMBER = "serviceAccount:reader@p1.iam.gserviceaccount.com";

    private PausableStore<StoredSchema> schemaStore;
    private PausableStore<StoredPolicy> policyStore;
    private IamService iam;
    private PubSubSchemaService schemas;

    @BeforeEach
    void setUp() {
        MutableClock clock = new MutableClock(Instant.parse("2026-01-01T00:00:00Z"));
        schemaStore = new PausableStore<>();
        policyStore = new PausableStore<>();
        iam = IamServices.withStores(new InMemoryStorage<>(), new InMemoryStorage<>(), policyStore);
        schemas = new PubSubSchemaService(schemaStore, clock, iam);
        // The topic service registers the policy resources of Pub/Sub, schemas included.
        new PubSubService(new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(), iam, clock,
                Executors.newScheduledThreadPool(1), null, null, Duration.ZERO,
                BigQueryExportWriter.NONE, schemas);
        schemas.create(PARENT, "states", AVRO, DEFINITION);
    }

    @Test
    void aSchemaThatNeverHadAPolicyHasTheEmptyOne() {
        StoredPolicy policy = iam.getPolicy(SCHEMA);

        assertEquals("ACAB", policy.getEtag());
        assertTrue(policy.getBindings().isEmpty());
    }

    @Test
    void aPolicyIsKeptForTheSchema() {
        iam.setPolicy(SCHEMA, viewer());

        assertEquals(viewer().getBindings(), iam.getPolicy(SCHEMA).getBindings());
        schemas.commit(SCHEMA, SCHEMA, AVRO, WIDER);
        assertEquals(viewer().getBindings(), iam.getPolicy(SCHEMA).getBindings());
    }

    @Test
    void aSchemaThatDoesNotExistHasNoPolicy() {
        String missing = PARENT + "/schemas/missing";

        assertRefused("NOT_FOUND", "Resource not found (resource=" + missing + ").", () -> iam.getPolicy(missing));
        assertRefused("NOT_FOUND", "Resource not found (resource=" + missing + ").",
                () -> iam.setPolicy(missing, viewer()));
    }

    @Test
    void aNameWithARevisionIsNoPolicyResource() {
        String pinned = SCHEMA + "@" + schemas.get(SCHEMA).revisionId();
        String refusal = "Invalid resource name given (name=" + pinned + "). Refer to "
                + "https://cloud.google.com/pubsub/docs/pubsub-basics#resource_names for more information.";

        assertRefused("INVALID_ARGUMENT", refusal, () -> iam.getPolicy(pinned));
        assertRefused("INVALID_ARGUMENT", refusal, () -> iam.setPolicy(pinned, viewer()));
        assertRefused("INVALID_ARGUMENT", refusal,
                () -> iam.testPermissions(pinned, List.of("pubsub.schemas.get")));
    }

    @Test
    void theSchemaCollectionAndAnEmptyIdAreNoPolicyResources() {
        String collection = SCHEMA.substring(0, SCHEMA.lastIndexOf('/'));
        for (String name : List.of(collection, collection + "/")) {
            String refusal = "Invalid resource name given (name=" + name + "). Refer to "
                    + "https://cloud.google.com/pubsub/docs/pubsub-basics#resource_names for more information.";

            assertRefused("INVALID_ARGUMENT", refusal, () -> iam.getPolicy(name));
            assertRefused("INVALID_ARGUMENT", refusal, () -> iam.setPolicy(name, viewer()));
        }
    }

    @Test
    void deletingTheSchemaDropsItsPolicyAndASchemaOfTheSameNameStartsWithNone() {
        iam.setPolicy(SCHEMA, viewer());

        schemas.delete(SCHEMA);

        assertRefused("NOT_FOUND", "Resource not found (resource=" + SCHEMA + ").", () -> iam.getPolicy(SCHEMA));
        schemas.create(PARENT, "states", AVRO, DEFINITION);
        assertEquals("ACAB", iam.getPolicy(SCHEMA).getEtag());
        assertTrue(iam.getPolicy(SCHEMA).getBindings().isEmpty());
    }

    @Test
    void deletingARevisionKeepsThePolicy() {
        String first = schemas.get(SCHEMA).revisionId();
        schemas.commit(SCHEMA, SCHEMA, AVRO, WIDER);
        iam.setPolicy(SCHEMA, viewer());

        schemas.deleteRevision(SCHEMA + "@" + first);

        assertEquals(viewer().getBindings(), iam.getPolicy(SCHEMA).getBindings());
    }

    @Test
    void aPolicyWriteWaitsForADeleteInProgressAndThenFindsNoSchema() throws Exception {
        schemaStore.pauseDeletes();
        try (ExecutorService executor = Executors.newFixedThreadPool(2)) {
            Future<?> delete = executor.submit(() -> schemas.delete(SCHEMA));
            AtomicReference<Thread> writer = new AtomicReference<>();
            Future<?> write;
            try {
                assertTrue(schemaStore.entered.await(5, TimeUnit.SECONDS), "the delete never reached the store");
                write = executor.submit(() -> {
                    writer.set(Thread.currentThread());
                    return iam.setPolicy(SCHEMA, viewer());
                });
                ThreadStates.awaitBlockedOrDone(writer, write);
                assertFalse(write.isDone(), "the policy was written while the schema was being deleted");
            } finally {
                schemaStore.release.countDown();
            }
            delete.get(5, TimeUnit.SECONDS);
            ExecutionException failed = assertThrows(ExecutionException.class, () -> write.get(5, TimeUnit.SECONDS));
            assertEquals("NOT_FOUND", assertInstanceOf(GcpException.class, failed.getCause()).getGcpStatus());
        }

        assertTrue(policyStore.scan(key -> true).isEmpty(), "a policy outlived its schema");
    }

    @Test
    void aDeleteWaitsForAPolicyWriteInProgressAndThenDropsThePolicy() throws Exception {
        policyStore.pausePuts();
        try (ExecutorService executor = Executors.newFixedThreadPool(2)) {
            Future<?> write = executor.submit(() -> iam.setPolicy(SCHEMA, viewer()));
            AtomicReference<Thread> deleter = new AtomicReference<>();
            Future<?> delete;
            try {
                assertTrue(policyStore.entered.await(5, TimeUnit.SECONDS), "the write never reached the store");
                delete = executor.submit(() -> {
                    deleter.set(Thread.currentThread());
                    schemas.delete(SCHEMA);
                });
                ThreadStates.awaitBlockedOrDone(deleter, delete);
                assertFalse(delete.isDone(), "the schema was deleted while its policy was being written");
            } finally {
                policyStore.release.countDown();
            }
            write.get(5, TimeUnit.SECONDS);
            delete.get(5, TimeUnit.SECONDS);
        }

        assertTrue(schemaStore.get(SCHEMA).isEmpty());
        assertTrue(policyStore.scan(key -> true).isEmpty(), "a policy outlived its schema");
    }

    private static StoredPolicy viewer() {
        StoredPolicy policy = new StoredPolicy();
        policy.setBindings(List.of(Map.of("role", "roles/pubsub.viewer", "members", List.of(MEMBER))));
        return policy;
    }

    private static void assertRefused(String status, String message, Runnable call) {
        GcpException refused = assertThrows(GcpException.class, call::run);
        assertEquals(status, refused.getGcpStatus());
        assertEquals(message, refused.getMessage());
    }

    /** A store whose next put or delete waits until the test lets it go on. */
    private static final class PausableStore<V> extends InMemoryStorage<String, V> {
        private final CountDownLatch entered = new CountDownLatch(1);
        private final CountDownLatch release = new CountDownLatch(1);
        private volatile boolean pausePuts;
        private volatile boolean pauseDeletes;

        void pausePuts() {
            pausePuts = true;
        }

        void pauseDeletes() {
            pauseDeletes = true;
        }

        @Override
        public void put(String key, V value) {
            if (pausePuts) {
                pausePuts = false;
                pause();
            }
            super.put(key, value);
        }

        @Override
        public void delete(String key) {
            if (pauseDeletes) {
                pauseDeletes = false;
                pause();
            }
            super.delete(key);
        }

        private void pause() {
            entered.countDown();
            try {
                assertTrue(release.await(10, TimeUnit.SECONDS), "the test never released the store");
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(interrupted);
            }
        }
    }
}
