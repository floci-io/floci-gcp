package io.floci.gcp.services.gcs;

import io.floci.core.storage.HybridStorage;
import io.floci.core.storage.InMemoryStorage;
import io.floci.core.storage.StorageBackend;
import io.floci.gcp.core.common.GcpException;
import io.floci.gcp.services.gcs.model.GcsBucket;
import io.floci.gcp.services.gcs.model.GcsContentRange;
import io.floci.gcp.services.gcs.model.GcsMultipartUpload;
import io.floci.gcp.services.gcs.model.GcsObjectMeta;
import io.floci.gcp.services.gcs.model.GcsObjectPreconditions;
import io.floci.gcp.services.gcs.model.SoftDeletedBucket;
import io.floci.gcp.services.gcs.model.StoredAcl;
import io.floci.gcp.services.iam.IamBucketLifecycleService;
import io.floci.gcp.services.iam.model.StoredPolicy;
import io.floci.gcp.testing.ThreadStates;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.core.type.TypeReference;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GcsBucketSoftDeleteServiceTest {

    private static final String BUCKET = "recoverable-bucket";
    private static final String PROJECT = "test-project";
    private static final String BASE_URL = "http://localhost:4588";

    private final InMemoryStorage<String, GcsBucket> buckets = new InMemoryStorage<>();
    private final BlockingStorage deletedBuckets = new BlockingStorage();
    private final InMemoryStorage<String, GcsObjectMeta> objects = new InMemoryStorage<>();
    private final InMemoryStorage<String, byte[]> data = new InMemoryStorage<>();
    private final InMemoryStorage<String, StoredAcl> acls = new InMemoryStorage<>();
    private final InMemoryStorage<String, GcsMultipartUpload> uploads = new InMemoryStorage<>();
    private GcsService gcs = newService();

    private GcsService newService() {
        return new GcsService(buckets, deletedBuckets, objects, data, acls, uploads, PROJECT, null);
    }

    private GcsBucket create() {
        return gcs.createBucket(BUCKET, PROJECT, BASE_URL, Map.of("labels", Map.of("team", "backup")));
    }

    private String softDeletedObject(String name, String content) {
        String generation = gcs.putObject(BUCKET, name, "text/plain", content.getBytes(), BASE_URL).getGeneration();
        gcs.deleteObject(BUCKET, name);
        return generation;
    }

    private static int status(Executable call) {
        return assertThrows(GcpException.class, call).getHttpStatus();
    }

    @Test
    void restoredBucketKeepsItsGenerationMetadataAclsAndSoftDeletedObjects() {
        GcsBucket created = create();
        String generation = created.getGeneration();
        gcs.upsertBucketAcl(BUCKET, "user:a@example.com", "READER");
        gcs.upsertDefaultAcl(BUCKET, "user:b@example.com", "READER");
        String kept = gcs.putObject(BUCKET, "k", "text/plain", "v1".getBytes(), BASE_URL).getGeneration();
        gcs.upsertObjectAcl(BUCKET, "k", kept, "user:c@example.com", "OWNER");
        gcs.deleteObject(BUCKET, "k");
        String nulName = softDeletedObject("nul\0name", "v2");

        gcs.deleteBucket(BUCKET);

        assertEquals(404, status(() -> gcs.getBucket(BUCKET)));
        assertEquals(404, status(() -> gcs.restoreObject(BUCKET, "k", kept)));
        GcsBucket deleted = gcs.getSoftDeletedBucket(BUCKET, generation);
        assertEquals(Duration.ofDays(7), Duration.between(
                Instant.parse(deleted.getSoftDeleteTime()), Instant.parse(deleted.getHardDeleteTime())));

        GcsBucket restored = gcs.restoreBucket(BUCKET, generation);

        assertEquals(generation, restored.getGeneration());
        assertEquals(Map.of("team", "backup"), restored.getLabels());
        assertEquals(created.getTimeCreated(), restored.getTimeCreated());
        assertNull(restored.getSoftDeleteTime());
        assertNull(restored.getHardDeleteTime());
        assertTrue(gcs.listSoftDeletedBuckets(PROJECT).isEmpty());
        assertTrue(gcs.listObjects(BUCKET).isEmpty());
        assertEquals("READER", gcs.getBucketAcl(BUCKET, "user:a@example.com").getRole());
        assertTrue(gcs.listDefaultAcls(BUCKET).stream().anyMatch(acl -> "user:b@example.com".equals(acl.getEntity())));
        assertEquals(2, gcs.listSoftDeletedObjects(BUCKET, null).size());

        String copy = gcs.restoreObject(BUCKET, "k", kept, true, GcsObjectPreconditions.NONE, null).getGeneration();
        assertArrayEquals("v1".getBytes(), gcs.getObjectData(BUCKET, "k"));
        assertEquals("OWNER", gcs.getObjectAcl(BUCKET, "k", copy, "user:c@example.com").getRole());
        gcs.restoreObject(BUCKET, "nul\0name", nulName);
        assertArrayEquals("v2".getBytes(), gcs.getObjectData(BUCKET, "nul\0name"));
    }

    @Test
    void aNewBucketWithTheNameIsIsolatedFromTheSoftDeletedOne() {
        String first = create().getGeneration();
        gcs.upsertBucketAcl(BUCKET, "user:a@example.com", "READER");
        gcs.upsertDefaultAcl(BUCKET, "user:b@example.com", "READER");
        String object = softDeletedObject("k", "first");
        gcs.deleteBucket(BUCKET);

        String second = create().getGeneration();

        assertNotEquals(first, second);
        assertTrue(gcs.listSoftDeletedObjects(BUCKET, null).isEmpty());
        assertTrue(gcs.listBucketAcls(BUCKET).isEmpty());
        assertEquals(3, gcs.listDefaultAcls(BUCKET).size());
        assertEquals(409, status(() -> gcs.restoreBucket(BUCKET, first)));
        assertEquals(second, gcs.getBucket(BUCKET).getGeneration());

        gcs.deleteBucket(BUCKET);
        assertEquals(List.of(first, second), gcs.listSoftDeletedBuckets(PROJECT).stream()
                .map(GcsBucket::getGeneration).toList());
        gcs.restoreBucket(BUCKET, first);
        assertEquals(object, gcs.listSoftDeletedObjects(BUCKET, null).get(0).getGeneration());
        assertEquals(List.of(second), gcs.listSoftDeletedBuckets(PROJECT).stream()
                .map(GcsBucket::getGeneration).toList());
    }

    @Test
    void bucketOutlivesTheLatestHardDeleteTimeOfItsObjects() {
        gcs.createBucket(BUCKET, PROJECT, BASE_URL,
                Map.of("softDeletePolicy", Map.of("retentionDurationSeconds", "7776000")));
        softDeletedObject("k", "v");
        String objectHardDelete = gcs.listSoftDeletedObjects(BUCKET, null).get(0).getHardDeleteTime();
        gcs.updateBucket(BUCKET, Map.of("softDeletePolicy", Map.of("retentionDurationSeconds", "604800")));
        gcs.deleteBucket(BUCKET);

        assertEquals(Instant.parse(objectHardDelete),
                Instant.parse(gcs.listSoftDeletedBuckets(PROJECT).get(0).getHardDeleteTime()));
    }

    @Test
    void sweepDeletesOnlyTheExpiredGenerationAndEverythingInIt() {
        String first = create().getGeneration();
        softDeletedObject("k", "first");
        gcs.deleteBucket(BUCKET);
        create();
        gcs.putObject(BUCKET, "k", "text/plain", "second".getBytes(), BASE_URL);

        assertEquals(0, gcs.purgeExpiredSoftDeletedBuckets(Instant.now()));
        assertEquals(1, gcs.purgeExpiredSoftDeletedBuckets(Instant.now().plus(Duration.ofDays(8))));

        assertEquals(404, status(() -> gcs.restoreBucket(BUCKET, first)));
        assertArrayEquals("second".getBytes(), gcs.getObjectData(BUCKET, "k"));
        assertEquals(1, objects.keys().size());
        assertEquals(1, data.keys().size());
        assertTrue(acls.keys().stream().noneMatch(key -> key.contains("#")));
    }

    @Test
    void expiredBucketIsGoneBeforeTheSweepRuns() {
        String generation = create().getGeneration();
        gcs.deleteBucket(BUCKET);
        gcs.getSoftDeletedBucket(BUCKET, generation).setHardDeleteTime(Instant.now().minusSeconds(1).toString());

        assertTrue(gcs.listSoftDeletedBuckets(PROJECT).isEmpty());
        assertEquals(404, status(() -> gcs.getSoftDeletedBucket(BUCKET, generation)));
        assertEquals(404, status(() -> gcs.restoreBucket(BUCKET, generation)));
    }

    @Test
    void bucketWithoutSoftDeleteIsDeletedForGood() {
        gcs.createBucket(BUCKET, PROJECT, BASE_URL, Map.of());
        softDeletedObject("k", "v");
        gcs.updateBucket(BUCKET, Map.of("softDeletePolicy", Map.of("retentionDurationSeconds", "0")));

        gcs.deleteBucket(BUCKET);

        assertTrue(gcs.listSoftDeletedBuckets(PROJECT).isEmpty());
        assertTrue(objects.keys().isEmpty());
        assertTrue(data.keys().isEmpty());
        assertTrue(acls.keys().isEmpty());
    }

    @Test
    void softDeletedBucketSurvivesARestart() {
        String generation = create().getGeneration();
        gcs.upsertBucketAcl(BUCKET, "user:a@example.com", "READER");
        String object = softDeletedObject("k", "v");
        gcs.deleteBucket(BUCKET);

        gcs = newService();
        gcs.restoreBucket(BUCKET, generation);

        assertEquals("READER", gcs.getBucketAcl(BUCKET, "user:a@example.com").getRole());
        gcs.restoreObject(BUCKET, "k", object);
        assertArrayEquals("v".getBytes(), gcs.getObjectData(BUCKET, "k"));
    }

    @Test
    void bucketSavedWithoutAGenerationGetsOneWhenItIsDeleted() {
        create().setGeneration(null);

        gcs.deleteBucket(BUCKET);

        String generation = gcs.listSoftDeletedBuckets(PROJECT).get(0).getGeneration();
        assertEquals(generation, gcs.restoreBucket(BUCKET, generation).getGeneration());
    }

    @Test
    void uploadSessionOpenedBeforeTheDeleteDoesNotReachTheRestoredBucket() {
        String generation = create().getGeneration();
        String upload = gcs.startResumableUpload(BUCKET, "k", "text/plain",
                GcsCustomerEncryption.none(), GcsObjectPreconditions.NONE);
        gcs.deleteBucket(BUCKET);
        gcs.restoreBucket(BUCKET, generation);

        assertEquals(404, status(() -> gcs.applyResumableChunk(upload,
                new GcsContentRange(0, 0, 1L, false), new byte[1], BASE_URL)));
        assertFalse(gcs.objectExists(BUCKET, "k"));
    }

    @Test
    void objectSweepLeavesTheObjectsOfASoftDeletedBucketToTheBucketSweep() {
        create();
        String generation = gcs.putObject(BUCKET, "k", "text/plain", "v".getBytes(), BASE_URL).getGeneration();
        gcs.upsertObjectAcl(BUCKET, "k", generation, "user:c@example.com", "OWNER");
        gcs.deleteObject(BUCKET, "k");
        gcs.deleteBucket(BUCKET);
        Instant afterExpiry = Instant.now().plus(Duration.ofDays(8));

        assertEquals(0, gcs.purgeExpiredSoftDeletedObjects(afterExpiry));
        assertEquals(1, objects.keys().size());

        assertEquals(1, gcs.purgeExpiredSoftDeletedBuckets(afterExpiry));
        assertTrue(objects.keys().isEmpty());
        assertTrue(data.keys().isEmpty());
        assertTrue(acls.keys().isEmpty());
    }

    @Test
    void aclsSurviveACrashAfterTheDelete(@TempDir Path directory) {
        HybridStores stores = new HybridStores(directory);
        GcsService service = stores.service();
        String generation = service.createBucket(BUCKET, PROJECT, BASE_URL, Map.of()).getGeneration();
        service.upsertBucketAcl(BUCKET, "user:a@example.com", "READER");
        stores.buckets.flush();
        stores.acls.flush();
        service.deleteBucket(BUCKET);
        stores.buckets.flush();

        GcsService restarted = new HybridStores(directory).service();
        restarted.restoreBucket(BUCKET, generation);

        assertEquals("READER", restarted.getBucketAcl(BUCKET, "user:a@example.com").getRole());
    }

    @Test
    void restoredBucketIsNotListedAsSoftDeletedAfterACrash(@TempDir Path directory) {
        GcsService service = new HybridStores(directory).service();
        String generation = service.createBucket(BUCKET, PROJECT, BASE_URL, Map.of()).getGeneration();
        service.deleteBucket(BUCKET);
        service.restoreBucket(BUCKET, generation);

        GcsService restarted = new HybridStores(directory).service();

        assertEquals(generation, restarted.getBucket(BUCKET).getGeneration());
        assertTrue(restarted.listSoftDeletedBuckets(PROJECT).isEmpty());
    }

    @Test
    void repeatedDeleteOfABucketSavedWithoutAGenerationKeepsOneRecord(@TempDir Path directory) {
        HybridStores stores = new HybridStores(directory);
        GcsService service = stores.service();
        service.createBucket(BUCKET, PROJECT, BASE_URL, Map.of()).setGeneration(null);
        stores.buckets.flush();
        service.deleteBucket(BUCKET);

        // The removal of the live record had not reached the disk, so the bucket is live again.
        GcsService restarted = new HybridStores(directory).service();
        restarted.deleteBucket(BUCKET);

        assertEquals(1, restarted.listSoftDeletedBuckets(PROJECT).size());
    }

    @Test
    void createWaitsForADeleteInProgressAndGetsAnEmptyBucket() throws Exception {
        String first = create().getGeneration();
        softDeletedObject("k", "v");
        raceAgainstBlockedDelete(this::create, creation -> {
            assertNotEquals(first, creation.get(5, TimeUnit.SECONDS).getGeneration());
            assertTrue(gcs.listSoftDeletedObjects(BUCKET, null).isEmpty());
            assertEquals(1, gcs.listSoftDeletedBuckets(PROJECT).size());
        });
    }

    @Test
    void uploadWaitingForADeleteCannotPublishIntoTheDeletedBucket() throws Exception {
        String generation = create().getGeneration();
        raceAgainstBlockedDelete(() -> {
            gcs.putObject(BUCKET, "late", "text/plain", "v".getBytes(), BASE_URL);
            return null;
        }, upload -> {
            ExecutionException failure = assertThrows(ExecutionException.class, () -> upload.get(5, TimeUnit.SECONDS));
            assertEquals(404, assertInstanceOf(GcpException.class, failure.getCause()).getHttpStatus());
            assertTrue(objects.keys().isEmpty());
            gcs.restoreBucket(BUCKET, generation);
            assertTrue(gcs.listObjects(BUCKET).isEmpty());
        });
    }

    @Test
    void retentionLockWaitingForADeleteCannotBringTheBucketBack() throws Exception {
        create();
        raceAgainstBlockedDelete(() -> gcs.lockRetentionPolicy(BUCKET, null), lock -> {
            ExecutionException failure = assertThrows(ExecutionException.class, () -> lock.get(5, TimeUnit.SECONDS));
            assertEquals(404, assertInstanceOf(GcpException.class, failure.getCause()).getHttpStatus());
            assertTrue(buckets.keys().isEmpty());
        });
    }

    @Test
    void sweepWaitingForARestoreLeavesTheRestoredBucketAlone() throws Exception {
        String generation = create().getGeneration();
        String object = softDeletedObject("k", "v");
        gcs.deleteBucket(BUCKET);
        deletedBuckets.blockNext(BlockingStorage.Step.DELETE);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<GcsBucket> restore = executor.submit(() -> gcs.restoreBucket(BUCKET, generation));
            assertTrue(deletedBuckets.reached.await(5, TimeUnit.SECONDS));
            AtomicReference<Thread> sweeper = new AtomicReference<>();
            Future<Integer> sweep = executor.submit(() -> {
                sweeper.set(Thread.currentThread());
                return gcs.purgeExpiredSoftDeletedBuckets(Instant.now().plus(Duration.ofDays(8)));
            });
            ThreadStates.awaitBlocked(sweeper);
            deletedBuckets.release.countDown();
            restore.get(5, TimeUnit.SECONDS);
            assertEquals(0, sweep.get(5, TimeUnit.SECONDS));
            assertEquals(object, gcs.listSoftDeletedObjects(BUCKET, null).get(0).getGeneration());
        } finally {
            deletedBuckets.release.countDown();
            executor.shutdownNow();
        }
    }

    /**
     * Stores that save to {@code directory} only on a flush or checkpoint, as hybrid mode does between
     * its periodic flushes. Opening a second set without flushing the first is a crash and restart.
     */
    private static final class HybridStores {

        private final StorageBackend<String, GcsBucket> buckets;
        private final StorageBackend<String, SoftDeletedBucket> deletedBuckets;
        private final StorageBackend<String, GcsObjectMeta> objects;
        private final StorageBackend<String, byte[]> data;
        private final StorageBackend<String, StoredAcl> acls;
        private final StorageBackend<String, GcsMultipartUpload> uploads;

        HybridStores(Path directory) {
            buckets = open(directory, "buckets", new TypeReference<>() { });
            deletedBuckets = open(directory, "deleted-buckets", new TypeReference<>() { });
            objects = open(directory, "objects", new TypeReference<>() { });
            data = open(directory, "data", new TypeReference<>() { });
            acls = open(directory, "acls", new TypeReference<>() { });
            uploads = open(directory, "uploads", new TypeReference<>() { });
        }

        GcsService service() {
            return new GcsService(buckets, deletedBuckets, objects, data, acls, uploads, PROJECT, null);
        }

        private static <V> StorageBackend<String, V> open(Path directory, String name,
                TypeReference<Map<String, V>> type) {
            HybridStorage<String, V> storage = new HybridStorage<>(
                    directory.resolve(name + ".json"), type, Duration.ofMinutes(10).toMillis());
            storage.load();
            return storage;
        }
    }

    @Test
    void restoreOvertakenByAnotherRestoreAndDeleteBringsBackTheLatestPolicy() {
        PolicyLifecycle lifecycle = new PolicyLifecycle();
        gcs = new GcsService(buckets, deletedBuckets, objects, data, acls, uploads, PROJECT, lifecycle);
        String generation = create().getGeneration();
        lifecycle.live = policy("before");
        gcs.deleteBucket(BUCKET);
        lifecycle.beforeNextRestoreLocks = () -> {
            gcs.restoreBucket(BUCKET, generation);
            assertEquals("before", lifecycle.live.getEtag());
            lifecycle.live = policy("after");
            gcs.deleteBucket(BUCKET);
        };

        gcs.restoreBucket(BUCKET, generation);

        assertEquals("after", lifecycle.live.getEtag());
    }

    private static StoredPolicy policy(String etag) {
        StoredPolicy policy = new StoredPolicy();
        policy.setEtag(etag);
        return policy;
    }

    /** Holds one bucket's IAM policy, and can run other requests before a restore takes its locks. */
    private static final class PolicyLifecycle extends IamBucketLifecycleService {

        private StoredPolicy live;
        private Runnable beforeNextRestoreLocks = () -> { };

        PolicyLifecycle() {
            super(null, null);
        }

        @Override
        public void registerBucketResolver(Consumer<String> requireBucketExists) {
        }

        @Override
        public <T> T createBucket(String bucket, String authorization, Function<Runnable, T> createBucket) {
            return createBucket.apply(() -> live = null);
        }

        @Override
        public <T> T updateBucket(String bucket, Supplier<T> updateBucket) {
            return updateBucket.get();
        }

        @Override
        public boolean deleteBucketIfEmpty(String bucket, Predicate<StoredPolicy> deleteBucket) {
            boolean deleted = deleteBucket.test(live);
            if (deleted) {
                live = null;
            }
            return deleted;
        }

        @Override
        public <T> T restoreBucket(String bucket, Function<Consumer<StoredPolicy>, T> restoreBucket) {
            Runnable competitors = beforeNextRestoreLocks;
            beforeNextRestoreLocks = () -> { };
            competitors.run();
            return restoreBucket.apply(policy -> live = policy);
        }
    }

    private interface Outcome {
        void check(Future<GcsBucket> competitor) throws Exception;
    }

    /** Runs {@code competitor} while a bucket delete holds its locks, halfway through. */
    private void raceAgainstBlockedDelete(Callable<GcsBucket> competitor, Outcome outcome)
            throws Exception {
        deletedBuckets.blockNext(BlockingStorage.Step.PUT);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<?> delete = executor.submit(() -> gcs.deleteBucket(BUCKET));
            assertTrue(deletedBuckets.reached.await(5, TimeUnit.SECONDS));
            AtomicReference<Thread> thread = new AtomicReference<>();
            Future<GcsBucket> pending = executor.submit(() -> {
                thread.set(Thread.currentThread());
                return competitor.call();
            });
            ThreadStates.awaitBlocked(thread);
            deletedBuckets.release.countDown();
            delete.get(5, TimeUnit.SECONDS);
            outcome.check(pending);
        } finally {
            deletedBuckets.release.countDown();
            executor.shutdownNow();
        }
    }

    /** Stops the next write or delete of a soft-deleted record, which runs under the bucket lock. */
    private static final class BlockingStorage extends InMemoryStorage<String, SoftDeletedBucket> {

        private enum Step { PUT, DELETE }

        private final AtomicReference<Step> blocked = new AtomicReference<>();
        private final CountDownLatch reached = new CountDownLatch(1);
        private final CountDownLatch release = new CountDownLatch(1);

        void blockNext(Step step) {
            blocked.set(step);
        }

        @Override
        public void put(String key, SoftDeletedBucket value) {
            pause(Step.PUT);
            super.put(key, value);
        }

        @Override
        public void delete(String key) {
            pause(Step.DELETE);
            super.delete(key);
        }

        private void pause(Step step) {
            if (!blocked.compareAndSet(step, null)) {
                return;
            }
            reached.countDown();
            try {
                assertTrue(release.await(5, TimeUnit.SECONDS));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError("Interrupted while blocked", e);
            }
        }
    }
}
