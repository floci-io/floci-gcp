package io.floci.gcp.services.gcs;

import com.google.storage.v2.Bucket;
import io.floci.core.json.CoreJackson;
import io.floci.core.storage.HybridStorage;
import io.floci.core.storage.InMemoryStorage;
import io.floci.core.storage.PersistentStorage;
import io.floci.core.storage.StorageBackend;
import io.floci.core.storage.StorageException;
import io.floci.core.storage.WalDialect;
import io.floci.core.storage.WalStorage;
import io.floci.gcp.core.common.GcpException;
import io.floci.gcp.core.common.ProjectNumbers;
import io.floci.gcp.services.eventarc.EventarcService;
import io.floci.gcp.services.gcs.model.GcsBucket;
import io.floci.gcp.services.gcs.model.GcsContentRange;
import io.floci.gcp.services.gcs.model.GcsObjectMeta;
import io.floci.gcp.services.gcs.model.GcsObjectPreconditions;
import io.floci.gcp.services.gcs.model.GcsStreamingUpload;
import io.floci.gcp.services.gcs.model.ResumableChunkOutcome;
import io.floci.gcp.services.gcs.model.StoredAcl;
import io.floci.gcp.services.iam.IamBucketLifecycleService;
import io.floci.gcp.services.iam.IamBucketPolicyBootstrapService;
import io.floci.gcp.services.iam.IamService;
import io.floci.gcp.testing.ThreadStates;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

class GcsServiceTest {

    private static final String BASE_URL = "http://localhost:4588";
    private GcsService service;

    @TempDir
    Path tempDir;

    @BeforeEach
    void setUp() {
        service = new GcsService(
                new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                "test-project");
    }

    @Test
    void createBucketStoredAndRetrievable() {
        service.createBucket("my-bucket", "p1", BASE_URL, Map.of());

        GcsBucket bucket = service.getBucket("my-bucket");
        assertNotNull(bucket);
        assertEquals("my-bucket", bucket.getName());
    }

    @Test
    void failedPolicyCheckpointDurablyRollsBackBucketAndAllowsRetry() {
        Path bucketPath = tempDir.resolve("rollback-buckets.json");
        TypeReference<Map<String, GcsBucket>> bucketType = new TypeReference<>() {};
        WriteThroughHybridBucketStorage bucketStore = new WriteThroughHybridBucketStorage(
                bucketPath, bucketType, TimeUnit.HOURS.toMillis(1));
        HybridStorage<String, GcsBucket> restoredStore = new HybridStorage<>(
                bucketPath, bucketType, TimeUnit.HOURS.toMillis(1));
        try {
            IamService iamService = checkpointFailingIamService();
            IamBucketLifecycleService lifecycleService = new IamBucketLifecycleService(
                    iamService, mock(IamBucketPolicyBootstrapService.class));
            GcsService durableService = new GcsService(
                    bucketStore,
                    new InMemoryStorage<>(),
                    new InMemoryStorage<>(),
                    new InMemoryStorage<>(),
                    "test-project",
                    lifecycleService);

            assertThrows(StorageException.class, () -> durableService.createBucket(
                    "checkpoint-failure-bucket", "test-project", BASE_URL, Map.of()));

            restoredStore.load();
            assertTrue(restoredStore.get("checkpoint-failure-bucket").isEmpty());
            assertEquals(404, assertThrows(GcpException.class,
                    () -> durableService.getBucket("checkpoint-failure-bucket")).getHttpStatus());

            durableService.createBucket(
                    "checkpoint-failure-bucket", "test-project", BASE_URL, Map.of());
            assertEquals("checkpoint-failure-bucket",
                    durableService.getBucket("checkpoint-failure-bucket").getName());
        } finally {
            restoredStore.shutdown();
            bucketStore.shutdown();
        }
    }

    @Test
    void failedPolicyCheckpointBlocksUploadUntilBucketRollbackCompletes() throws Exception {
        CountDownLatch checkpointStarted = new CountDownLatch(1);
        CountDownLatch allowCheckpointFailure = new CountDownLatch(1);
        IamService iamService = mock(IamService.class);
        when(iamService.createResourceAndPolicy(
                eq("buckets/checkpoint-race-bucket"), isNull(), any()))
                .thenAnswer(invocation -> {
                    Function<Runnable, GcsBucket> createBucket = invocation.getArgument(2);
                    return createBucket.apply(() -> {
                        checkpointStarted.countDown();
                        await(allowCheckpointFailure);
                        throw new StorageException(
                                "checkpoint failed", new IllegalStateException("test failure"));
                    });
                });
        IamBucketLifecycleService lifecycleService = new IamBucketLifecycleService(
                iamService, mock(IamBucketPolicyBootstrapService.class));
        InMemoryStorage<String, GcsObjectMeta> metadataStore = new InMemoryStorage<>();
        InMemoryStorage<String, byte[]> dataStore = new InMemoryStorage<>();
        GcsService coordinatedService = new GcsService(
                new InMemoryStorage<>(),
                metadataStore,
                dataStore,
                new InMemoryStorage<>(),
                "test-project",
                lifecycleService);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<GcsBucket> creation = executor.submit(() -> coordinatedService.createBucket(
                    "checkpoint-race-bucket", "test-project", BASE_URL, Map.of()));
            assertTrue(checkpointStarted.await(5, TimeUnit.SECONDS));

            AtomicReference<Thread> uploader = new AtomicReference<>();
            Future<GcsObjectMeta> upload = executor.submit(() -> {
                uploader.set(Thread.currentThread());
                return coordinatedService.putObject(
                        "checkpoint-race-bucket",
                        "object.txt",
                        "text/plain",
                        new byte[]{1},
                        GcsCustomerEncryption.none(),
                        BASE_URL);
            });
            ThreadStates.awaitBlockedOrDone(uploader, upload);
            assertFalse(upload.isDone());

            allowCheckpointFailure.countDown();
            ExecutionException creationFailure = assertThrows(
                    ExecutionException.class, () -> creation.get(5, TimeUnit.SECONDS));
            assertInstanceOf(StorageException.class, creationFailure.getCause());
            ExecutionException uploadFailure = assertThrows(
                    ExecutionException.class, () -> upload.get(5, TimeUnit.SECONDS));
            GcpException missingBucket = assertInstanceOf(GcpException.class, uploadFailure.getCause());
            assertEquals(404, missingBucket.getHttpStatus());
            assertTrue(metadataStore.keys().isEmpty());
            assertTrue(dataStore.keys().isEmpty());
        } finally {
            allowCheckpointFailure.countDown();
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    @Test
    void uniformBucketLevelAccessRoundTripsOnCreateAndPatch() {
        service.createBucket("my-bucket", "p1", BASE_URL, Map.of(
                "iamConfiguration", Map.of(
                        "uniformBucketLevelAccess", Map.of(
                                "enabled", true,
                                "lockedTime", "2100-01-01T00:00:00Z"),
                        "publicAccessPrevention", "enforced")));

        Map<String, Object> created = service.getBucket("my-bucket").getIamConfiguration();
        assertEquals("enforced", created.get("publicAccessPrevention"));
        assertEquals(created.get("uniformBucketLevelAccess"), created.get("bucketPolicyOnly"));
        assertNotEquals("2100-01-01T00:00:00Z",
                ((Map<?, ?>) created.get("uniformBucketLevelAccess")).get("lockedTime"));

        service.updateBucket("my-bucket", Map.of(
                "iamConfiguration", Map.of("uniformBucketLevelAccess", Map.of("enabled", false))));

        assertEquals(Map.of(
                        "uniformBucketLevelAccess", Map.of("enabled", false),
                        "bucketPolicyOnly", Map.of("enabled", false),
                        "publicAccessPrevention", "enforced"),
                service.getBucket("my-bucket").getIamConfiguration());
    }

    @Test
    void invalidPublicAccessPreventionDoesNotMutateBucket() {
        service.createBucket("my-bucket", "p1", BASE_URL, Map.of(
                "iamConfiguration", Map.of("publicAccessPrevention", "enforced")));

        GcpException exception = assertThrows(GcpException.class, () -> service.updateBucket(
                "my-bucket",
                Map.of("iamConfiguration", Map.of("publicAccessPrevention", "invalid"))));

        assertEquals(400, exception.getHttpStatus());
        assertEquals("enforced", service.getBucket("my-bucket")
                .getIamConfiguration().get("publicAccessPrevention"));
    }

    @Test
    void uniformBucketLevelAccessCannotBeDisabledAfterLockedTime() {
        service.createBucket("locked-bucket", "p1", BASE_URL, Map.of());
        service.getBucket("locked-bucket").setIamConfiguration(Map.of(
                "uniformBucketLevelAccess", Map.of(
                        "enabled", true,
                        "lockedTime", "2020-01-01T00:00:00Z")));

        GcpException exception = assertThrows(GcpException.class, () -> service.updateBucket(
                "locked-bucket",
                Map.of("iamConfiguration", Map.of(
                        "uniformBucketLevelAccess", Map.of("enabled", false)))));

        assertEquals(400, exception.getHttpStatus());
        assertTrue(Boolean.TRUE.equals(((Map<?, ?>) service.getBucket("locked-bucket")
                .getIamConfiguration().get("uniformBucketLevelAccess")).get("enabled")));
    }

    @Test
    void timestampsUseAtMostMicrosecondPrecision() {
        service.createBucket("ts-bucket", "p1", BASE_URL, Map.of());
        GcsObjectMeta meta = service.putObject("ts-bucket", "obj.txt", "text/plain",
                "x".getBytes(StandardCharsets.UTF_8), GcsCustomerEncryption.none(), BASE_URL);

        for (String ts : List.of(meta.getTimeCreated(), meta.getUpdated(),
                service.getBucket("ts-bucket").getTimeCreated())) {
            // Sub-microsecond digits make gcloud warn and truncate.
            assertEquals(0, Instant.parse(ts).getNano() % 1000,
                    "timestamp has finer-than-microsecond precision: " + ts);
        }
    }

    @Test
    void createBucketDuplicateThrowsAlreadyExists() {
        service.createBucket("my-bucket", "p1", BASE_URL, Map.of());

        GcpException ex = assertThrows(GcpException.class,
                () -> service.createBucket("my-bucket", "p1", BASE_URL, Map.of()));
        assertEquals("ALREADY_EXISTS", ex.getGcpStatus());
    }

    @Test
    void getBucketMissingThrowsNotFound() {
        GcpException ex = assertThrows(GcpException.class,
                () -> service.getBucket("missing-bucket"));
        assertEquals("NOT_FOUND", ex.getGcpStatus());
    }

    @Test
    void listBucketsFiltersByProject() {
        // "b1"/"b2" are shorter than the 3-character minimum GCS enforces.
        service.createBucket("bucket-one", "p1", BASE_URL, Map.of());
        service.createBucket("bucket-two", "p1", BASE_URL, Map.of());

        List<GcsBucket> buckets = service.listBuckets("p1");
        assertEquals(2, buckets.size());
    }

    @Test
    void listBucketsRequiresProject() {
        service.createBucket("bucket-one", "p1", BASE_URL, Map.of());

        GcpException ex = assertThrows(GcpException.class, () -> service.listBuckets(null));
        assertEquals("INVALID_ARGUMENT", ex.getGcpStatus());
        assertEquals("required", ex.getReason());
        assertThrows(GcpException.class, () -> service.listBuckets(""));
    }

    @Test
    void putObjectStoredAndRetrievable() {
        service.createBucket("bucket", "p1", BASE_URL, Map.of());
        byte[] data = "hello".getBytes(StandardCharsets.UTF_8);

        GcsObjectMeta meta = service.putObject("bucket", "obj.txt", "text/plain", data,
                GcsCustomerEncryption.none(), BASE_URL);

        assertNotNull(meta);
        assertEquals("obj.txt", meta.getName());
        assertEquals("text/plain", meta.getContentType());
        assertEquals(String.valueOf(data.length), meta.getSize());

        byte[] retrieved = service.getObjectData("bucket", "obj.txt", GcsCustomerEncryption.none());
        assertArrayEquals(data, retrieved);
    }

    @Test
    void overwritePermissionIsCheckedInsideTheDestinationMutation() {
        service.createBucket("bucket", "p1", BASE_URL, Map.of());
        service.putObject("bucket", "object", "text/plain", "original".getBytes(StandardCharsets.UTF_8),
                GcsCustomerEncryption.none(), BASE_URL);
        AtomicBoolean overwriteCheckInvoked = new AtomicBoolean();

        GcpException exception = assertThrows(GcpException.class, () -> service.putObject(
                "bucket", "object", "text/plain", "replacement".getBytes(StandardCharsets.UTF_8),
                GcsCustomerEncryption.none(), null, null, GcsObjectPreconditions.NONE, BASE_URL, () -> {
                    overwriteCheckInvoked.set(true);
                    throw GcpException.permissionDenied("overwrite denied");
                }));

        assertEquals(403, exception.getHttpStatus());
        assertTrue(overwriteCheckInvoked.get());
        assertArrayEquals("original".getBytes(StandardCharsets.UTF_8),
                service.getObjectData("bucket", "object", GcsCustomerEncryption.none()));
    }

    @Test
    void overwritePermissionIsNotRequiredForANewDestination() {
        service.createBucket("bucket", "p1", BASE_URL, Map.of());
        AtomicBoolean overwriteCheckInvoked = new AtomicBoolean();

        service.putObject("bucket", "object", "text/plain", "created".getBytes(StandardCharsets.UTF_8),
                GcsCustomerEncryption.none(), null, null, GcsObjectPreconditions.NONE, BASE_URL,
                () -> overwriteCheckInvoked.set(true));

        assertFalse(overwriteCheckInvoked.get());
        assertArrayEquals("created".getBytes(StandardCharsets.UTF_8),
                service.getObjectData("bucket", "object", GcsCustomerEncryption.none()));
    }

    @Test
    void resumableSessionCanReplaceAnObjectCreatedAfterInitiationWhenAuthorized() {
        service.createBucket("bucket", "p1", BASE_URL, Map.of());
        String uploadId = service.startResumableUpload(
                "bucket", "object", "text/plain", GcsCustomerEncryption.none(), null, null,
                GcsObjectPreconditions.NONE, true);
        service.putObject("bucket", "object", "text/plain", "competing".getBytes(StandardCharsets.UTF_8),
                GcsCustomerEncryption.none(), BASE_URL);

        service.applyResumableChunk(
                uploadId, null, "replacement".getBytes(StandardCharsets.UTF_8), BASE_URL);

        assertArrayEquals("replacement".getBytes(StandardCharsets.UTF_8),
                service.getObjectData("bucket", "object", GcsCustomerEncryption.none()));
    }

    @Test
    void resumableSessionCannotStartOverExistingObjectWhenNotAuthorized() {
        service.createBucket("bucket", "p1", BASE_URL, Map.of());
        service.putObject("bucket", "object", "text/plain", "original".getBytes(StandardCharsets.UTF_8),
                GcsCustomerEncryption.none(), BASE_URL);

        GcpException exception = assertThrows(GcpException.class, () -> service.startResumableUpload(
                "bucket", "object", "text/plain", GcsCustomerEncryption.none(), null, null,
                GcsObjectPreconditions.NONE, false));

        assertEquals(403, exception.getHttpStatus());
        assertArrayEquals("original".getBytes(StandardCharsets.UTF_8),
                service.getObjectData("bucket", "object", GcsCustomerEncryption.none()));
    }

    @Test
    void resumableSessionCannotReplaceAnObjectCreatedAfterInitiationWithoutDeletePermission() {
        service.createBucket("bucket", "p1", BASE_URL, Map.of());
        String uploadId = service.startResumableUpload(
                "bucket", "object", "text/plain", GcsCustomerEncryption.none(), null, null,
                GcsObjectPreconditions.NONE, false);
        service.putObject("bucket", "object", "text/plain", "competing".getBytes(StandardCharsets.UTF_8),
                GcsCustomerEncryption.none(), BASE_URL);

        GcpException exception = assertThrows(GcpException.class, () -> service.applyResumableChunk(
                uploadId, null, "replacement".getBytes(StandardCharsets.UTF_8), BASE_URL));

        assertEquals(403, exception.getHttpStatus());
        assertArrayEquals("competing".getBytes(StandardCharsets.UTF_8),
                service.getObjectData("bucket", "object", GcsCustomerEncryption.none()));
    }

    @Test
    void resumableSessionCannotWriteToRecreatedBucket() {
        service.createBucket("bucket", "p1", BASE_URL, Map.of());
        service.putObject("bucket", "object", "text/plain", "old".getBytes(StandardCharsets.UTF_8),
                GcsCustomerEncryption.none(), BASE_URL);
        String uploadId = service.startResumableUpload(
                "bucket", "object", "text/plain", GcsCustomerEncryption.none(), null, null,
                GcsObjectPreconditions.NONE, true);
        assertTrue(service.deleteObject("bucket", "object"));
        service.deleteBucket("bucket");

        service.createBucket("bucket", "p1", BASE_URL, Map.of());
        service.putObject("bucket", "object", "text/plain", "new".getBytes(StandardCharsets.UTF_8),
                GcsCustomerEncryption.none(), BASE_URL);

        GcpException exception = assertThrows(GcpException.class, () -> service.applyResumableChunk(
                uploadId, null, "stale".getBytes(StandardCharsets.UTF_8), BASE_URL));

        assertEquals(404, exception.getHttpStatus());
        assertNull(service.findResumableUpload(uploadId));
        assertArrayEquals("new".getBytes(StandardCharsets.UTF_8),
                service.getObjectData("bucket", "object", GcsCustomerEncryption.none()));
    }

    @Test
    void cancelledResumableSessionAcceptsNoMoreChunks() {
        service.createBucket("bucket", "p1", BASE_URL, Map.of());
        String uploadId = service.startResumableUpload(
                "bucket", "object", "text/plain", GcsCustomerEncryption.none(), GcsObjectPreconditions.NONE);
        service.applyResumableChunk(uploadId, new GcsContentRange(0, 3, 6L, false),
                "test".getBytes(StandardCharsets.UTF_8), BASE_URL);

        service.cancelResumableUpload(uploadId);

        assertNull(service.findResumableUpload(uploadId));
        GcpException exception = assertThrows(GcpException.class, () -> service.applyResumableChunk(
                uploadId, new GcsContentRange(4, 5, 6L, false), "ok".getBytes(StandardCharsets.UTF_8), BASE_URL));
        assertEquals(404, exception.getHttpStatus());
        assertThrows(GcpException.class,
                () -> service.getObjectData("bucket", "object", GcsCustomerEncryption.none()));
    }

    @Test
    void cancellingACompletedResumableSessionIsNotFoundAndKeepsTheObject() {
        service.createBucket("bucket", "p1", BASE_URL, Map.of());
        String uploadId = service.startResumableUpload(
                "bucket", "object", "text/plain", GcsCustomerEncryption.none(), GcsObjectPreconditions.NONE);
        service.applyResumableChunk(uploadId, null, "done".getBytes(StandardCharsets.UTF_8), BASE_URL);

        GcpException exception = assertThrows(GcpException.class,
                () -> service.cancelResumableUpload(uploadId));

        assertEquals(404, exception.getHttpStatus());
        assertNotNull(service.completedResumableUpload(uploadId));
        assertArrayEquals("done".getBytes(StandardCharsets.UTF_8),
                service.getObjectData("bucket", "object", GcsCustomerEncryption.none()));
    }

    @Test
    void cancellingAnEvictedResumableSessionIsNotFound() {
        service.createBucket("bucket", "p1", BASE_URL, Map.of());
        String uploadId = service.startResumableUpload(
                "bucket", "object", "text/plain", GcsCustomerEncryption.none(), GcsObjectPreconditions.NONE);
        assertEquals(1, service.evictExpiredUploadSessions(Long.MAX_VALUE, 1));

        GcpException exception = assertThrows(GcpException.class,
                () -> service.cancelResumableUpload(uploadId));

        assertEquals(404, exception.getHttpStatus());
    }

    @Test
    void cancellingAResumableSessionOfARecreatedBucketIsNotFound() {
        service.createBucket("bucket", "p1", BASE_URL, Map.of());
        String uploadId = service.startResumableUpload(
                "bucket", "object", "text/plain", GcsCustomerEncryption.none(), GcsObjectPreconditions.NONE);
        service.deleteBucket("bucket");
        service.createBucket("bucket", "p1", BASE_URL, Map.of());

        GcpException exception = assertThrows(GcpException.class,
                () -> service.cancelResumableUpload(uploadId));

        assertEquals(404, exception.getHttpStatus());
        assertNull(service.findResumableUpload(uploadId));
    }

    @Test
    void cancellingAnUnknownResumableSessionIsNotFound() {
        GcpException exception = assertThrows(GcpException.class,
                () -> service.cancelResumableUpload("does-not-exist"));

        assertEquals(404, exception.getHttpStatus());
    }

    @Test
    void cancelWaitsForAFinalChunkHoldingTheSessionAndThenIsNotFound() throws Exception {
        CountDownLatch publishStarted = new CountDownLatch(1);
        CountDownLatch allowPublish = new CountDownLatch(1);
        ArmableBlockingPutStorage<String, GcsObjectMeta> metadataStore =
                new ArmableBlockingPutStorage<>(publishStarted, allowPublish);
        service = new GcsService(new InMemoryStorage<>(), metadataStore,
                new InMemoryStorage<>(), new InMemoryStorage<>(), "test-project");
        service.createBucket("bucket", "p1", BASE_URL, Map.of());
        String uploadId = service.startResumableUpload(
                "bucket", "object", "text/plain", GcsCustomerEncryption.none(), GcsObjectPreconditions.NONE);
        metadataStore.blockNextPut();

        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<ResumableChunkOutcome> finalChunk = executor.submit(() -> service.applyResumableChunk(
                    uploadId, null, "done".getBytes(StandardCharsets.UTF_8), BASE_URL));
            assertTrue(publishStarted.await(5, TimeUnit.SECONDS));

            AtomicReference<Thread> canceller = new AtomicReference<>();
            Future<?> cancel = executor.submit(() -> {
                canceller.set(Thread.currentThread());
                service.cancelResumableUpload(uploadId);
            });
            ThreadStates.awaitBlockedOrDone(canceller, cancel);
            assertFalse(cancel.isDone());

            allowPublish.countDown();
            assertNotNull(finalChunk.get(5, TimeUnit.SECONDS).completed());
            ExecutionException failure = assertThrows(ExecutionException.class,
                    () -> cancel.get(5, TimeUnit.SECONDS));
            assertEquals(404, assertInstanceOf(GcpException.class, failure.getCause()).getHttpStatus());
            assertArrayEquals("done".getBytes(StandardCharsets.UTF_8),
                    service.getObjectData("bucket", "object", GcsCustomerEncryption.none()));
        } finally {
            allowPublish.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void finalChunkWaitsForACancelHoldingTheSessionAndThenIsNotFound() throws Exception {
        ArmableBlockingBucketStorage bucketStore = new ArmableBlockingBucketStorage();
        service = new GcsService(bucketStore, new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), "test-project");
        service.createBucket("bucket", "p1", BASE_URL, Map.of());
        String uploadId = service.startResumableUpload(
                "bucket", "object", "text/plain", GcsCustomerEncryption.none(), GcsObjectPreconditions.NONE);
        bucketStore.blockNextGet();

        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<?> cancel = executor.submit(() -> service.cancelResumableUpload(uploadId));
            assertTrue(bucketStore.awaitBlocked());

            AtomicReference<Thread> uploader = new AtomicReference<>();
            Future<ResumableChunkOutcome> finalChunk = executor.submit(() -> {
                uploader.set(Thread.currentThread());
                return service.applyResumableChunk(
                        uploadId, null, "late".getBytes(StandardCharsets.UTF_8), BASE_URL);
            });
            ThreadStates.awaitBlockedOrDone(uploader, finalChunk);
            assertFalse(finalChunk.isDone());

            bucketStore.release();
            cancel.get(5, TimeUnit.SECONDS);
            ExecutionException failure = assertThrows(ExecutionException.class,
                    () -> finalChunk.get(5, TimeUnit.SECONDS));
            assertEquals(404, assertInstanceOf(GcpException.class, failure.getCause()).getHttpStatus());
            assertThrows(GcpException.class,
                    () -> service.getObjectData("bucket", "object", GcsCustomerEncryption.none()));
        } finally {
            bucketStore.release();
            executor.shutdownNow();
        }
    }

    @Test
    void idleSweepWaitsForACancelHoldingTheSessionAndEvictsNothing() throws Exception {
        ArmableBlockingBucketStorage bucketStore = new ArmableBlockingBucketStorage();
        service = new GcsService(bucketStore, new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), "test-project");
        service.createBucket("bucket", "p1", BASE_URL, Map.of());
        String uploadId = service.startResumableUpload(
                "bucket", "object", "text/plain", GcsCustomerEncryption.none(), GcsObjectPreconditions.NONE);
        bucketStore.blockNextGet();

        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<?> cancel = executor.submit(() -> service.cancelResumableUpload(uploadId));
            assertTrue(bucketStore.awaitBlocked());

            AtomicReference<Thread> sweeper = new AtomicReference<>();
            Future<Integer> sweep = executor.submit(() -> {
                sweeper.set(Thread.currentThread());
                return service.evictExpiredUploadSessions(Long.MAX_VALUE, 1);
            });
            ThreadStates.awaitBlockedOrDone(sweeper, sweep);
            assertFalse(sweep.isDone());

            bucketStore.release();
            cancel.get(5, TimeUnit.SECONDS);
            assertEquals(0, sweep.get(5, TimeUnit.SECONDS));
            assertNull(service.findResumableUpload(uploadId));
        } finally {
            bucketStore.release();
            executor.shutdownNow();
        }
    }

    @Test
    void cancelWaitsForABucketDeletionInProgressAndThenIsNotFound() throws Exception {
        ArmableBlockingBucketStorage bucketStore = new ArmableBlockingBucketStorage();
        service = new GcsService(bucketStore, new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), "test-project");
        service.createBucket("bucket", "p1", BASE_URL, Map.of());
        String uploadId = service.startResumableUpload(
                "bucket", "object", "text/plain", GcsCustomerEncryption.none(), GcsObjectPreconditions.NONE);
        bucketStore.blockNextDelete();

        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<?> deletion = executor.submit(() -> service.deleteBucket("bucket"));
            assertTrue(bucketStore.awaitBlocked());

            AtomicReference<Thread> canceller = new AtomicReference<>();
            Future<?> cancel = executor.submit(() -> {
                canceller.set(Thread.currentThread());
                service.cancelResumableUpload(uploadId);
            });
            ThreadStates.awaitBlockedOrDone(canceller, cancel);
            assertFalse(cancel.isDone());

            bucketStore.release();
            deletion.get(5, TimeUnit.SECONDS);
            ExecutionException failure = assertThrows(ExecutionException.class,
                    () -> cancel.get(5, TimeUnit.SECONDS));
            assertEquals(404, assertInstanceOf(GcpException.class, failure.getCause()).getHttpStatus());
            assertNull(service.findResumableUpload(uploadId));
        } finally {
            bucketStore.release();
            executor.shutdownNow();
        }
    }

    @Test
    void bucketDeletionWaitsForACancelHoldingTheBucket() throws Exception {
        ArmableBlockingBucketStorage bucketStore = new ArmableBlockingBucketStorage();
        service = new GcsService(bucketStore, new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), "test-project");
        service.createBucket("bucket", "p1", BASE_URL, Map.of());
        String uploadId = service.startResumableUpload(
                "bucket", "object", "text/plain", GcsCustomerEncryption.none(), GcsObjectPreconditions.NONE);
        bucketStore.blockNextGet();

        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<?> cancel = executor.submit(() -> service.cancelResumableUpload(uploadId));
            assertTrue(bucketStore.awaitBlocked());

            AtomicReference<Thread> deleter = new AtomicReference<>();
            Future<?> deletion = executor.submit(() -> {
                deleter.set(Thread.currentThread());
                service.deleteBucket("bucket");
            });
            ThreadStates.awaitBlockedOrDone(deleter, deletion);
            assertFalse(deletion.isDone());

            bucketStore.release();
            cancel.get(5, TimeUnit.SECONDS);
            deletion.get(5, TimeUnit.SECONDS);
            assertNull(service.findResumableUpload(uploadId));
            assertTrue(bucketStore.get("bucket").isEmpty());
        } finally {
            bucketStore.release();
            executor.shutdownNow();
        }
    }

    @Test
    void getObjectForDownloadReturnsMatchingMetaAndData() {
        service.createBucket("bucket", "p1", BASE_URL, Map.of());
        var data = "payload".getBytes(StandardCharsets.UTF_8);
        var stored = service.putObject("bucket", "obj.txt", "text/plain", data,
                GcsCustomerEncryption.none(), BASE_URL);

        var download = service.getObjectForDownload("bucket", "obj.txt", null, GcsCustomerEncryption.none());

        assertEquals(stored.getGeneration(), download.meta().getGeneration());
        assertArrayEquals(data, download.data());
    }

    @Test
    void getObjectForDownloadWithExplicitGeneration() {
        service.createBucket("bucket", "p1", BASE_URL, Map.of());
        var data = "payload".getBytes(StandardCharsets.UTF_8);
        var stored = service.putObject("bucket", "obj.txt", "text/plain", data,
                GcsCustomerEncryption.none(), BASE_URL);

        var download = service.getObjectForDownload("bucket", "obj.txt", stored.getGeneration(),
                GcsCustomerEncryption.none());

        assertEquals(stored.getGeneration(), download.meta().getGeneration());
        assertArrayEquals(data, download.data());

        var ex = assertThrows(GcpException.class,
                () -> service.getObjectForDownload("bucket", "obj.txt", "999999", GcsCustomerEncryption.none()));
        assertEquals("NOT_FOUND", ex.getGcpStatus());
    }

    @Test
    void copyObjectCopiesDataContentTypeAndMetadata() {
        service.createBucket("bucket", "p1", BASE_URL, Map.of());
        var data = "payload".getBytes(StandardCharsets.UTF_8);
        var stored = service.putObject("bucket", "src.txt", "text/plain", data,
                GcsCustomerEncryption.none(), Map.of("origname", "src.txt"), BASE_URL);
        assertNotNull(stored.getMetadata());

        var copied = service.copyObject("bucket", "src.txt", "bucket", "dst.txt", BASE_URL);

        assertEquals("text/plain", copied.getContentType());
        assertEquals(Map.of("origname", "src.txt"), copied.getMetadata());
        assertArrayEquals(data, service.getObjectData("bucket", "dst.txt", GcsCustomerEncryption.none()));
    }

    @Test
    void moveObjectMovesDataContentTypeAndMetadata() {
        service.createBucket("bucket", "p1", BASE_URL, Map.of());
        byte[] data = "payload".getBytes(StandardCharsets.UTF_8);
        GcsObjectMeta source = service.putObject("bucket", "source/name", "text/plain", data,
                GcsCustomerEncryption.none(), Map.of("original", "source/name"), BASE_URL);
        GcsObjectPreconditions sourcePreconditions = new GcsObjectPreconditions(
                Long.parseLong(source.getGeneration()), null, null, null);
        GcsObjectPreconditions destinationPreconditions = new GcsObjectPreconditions(0L, null, null, null);

        GcsObjectMeta moved = service.moveObject("bucket", "source/name", "destination/name",
                sourcePreconditions, destinationPreconditions, BASE_URL);

        assertEquals("destination/name", moved.getName());
        assertEquals("text/plain", moved.getContentType());
        assertEquals(Map.of("original", "source/name"), moved.getMetadata());
        assertNotEquals(source.getGeneration(), moved.getGeneration());
        assertArrayEquals(data, service.getObjectData("bucket", "destination/name"));
        GcpException exception = assertThrows(GcpException.class,
                () -> service.getObjectMeta("bucket", "source/name"));
        assertEquals(404, exception.getHttpStatus());
    }

    @Test
    void moveObjectPreconditionFailureDoesNotChangeEitherObject() {
        service.createBucket("bucket", "p1", BASE_URL, Map.of());
        service.putObject("bucket", "source", "text/plain", "source".getBytes(StandardCharsets.UTF_8),
                GcsCustomerEncryption.none(), BASE_URL);
        service.putObject("bucket", "destination", "text/plain", "destination".getBytes(StandardCharsets.UTF_8),
                GcsCustomerEncryption.none(), BASE_URL);
        GcsObjectPreconditions destinationDoesNotExist = new GcsObjectPreconditions(0L, null, null, null);

        GcpException exception = assertThrows(GcpException.class,
                () -> service.moveObject("bucket", "source", "destination", GcsObjectPreconditions.NONE,
                        destinationDoesNotExist, BASE_URL));

        assertEquals(412, exception.getHttpStatus());
        assertArrayEquals("source".getBytes(StandardCharsets.UTF_8), service.getObjectData("bucket", "source"));
        assertArrayEquals("destination".getBytes(StandardCharsets.UTF_8),
                service.getObjectData("bucket", "destination"));
    }

    @Test
    void moveObjectRejectsIdenticalNames() {
        service.createBucket("bucket", "p1", BASE_URL, Map.of());
        service.putObject("bucket", "object", "text/plain", new byte[0], GcsCustomerEncryption.none(), BASE_URL);

        GcpException exception = assertThrows(GcpException.class,
                () -> service.moveObject("bucket", "object", "object", GcsObjectPreconditions.NONE,
                        GcsObjectPreconditions.NONE, BASE_URL));

        assertEquals(400, exception.getHttpStatus());
        assertEquals("Source and destination object names must be different.", exception.getMessage());
    }

    @Test
    void composeObjectConcatenatesSourcesAndInheritsFirstContentType() {
        service.createBucket("bucket", "p1", BASE_URL, Map.of());
        service.putObject("bucket", "part1.txt", "text/plain", "foo".getBytes(StandardCharsets.UTF_8),
                GcsCustomerEncryption.none(), BASE_URL);
        service.putObject("bucket", "part2.txt", "text/csv", "bar".getBytes(StandardCharsets.UTF_8),
                GcsCustomerEncryption.none(), BASE_URL);

        var composed = service.composeObject("bucket", "all.txt", List.of("part1.txt", "part2.txt"),
                null, BASE_URL);

        assertEquals("text/plain", composed.getContentType());
        assertArrayEquals("foobar".getBytes(StandardCharsets.UTF_8),
                service.getObjectData("bucket", "all.txt", GcsCustomerEncryption.none()));
    }

    @Test
    void composeObjectOmitsMd5AndAccumulatesComponentCount() {
        service.createBucket("bucket", "p1", BASE_URL, Map.of());
        service.putObject("bucket", "part1.txt", "text/plain", "foo".getBytes(StandardCharsets.UTF_8),
                GcsCustomerEncryption.none(), BASE_URL);
        service.putObject("bucket", "part2.txt", "text/plain", "bar".getBytes(StandardCharsets.UTF_8),
                GcsCustomerEncryption.none(), BASE_URL);

        var composed = service.composeObject("bucket", "all.txt", List.of("part1.txt", "part2.txt"),
                null, BASE_URL);

        assertNull(composed.getMd5Hash());
        assertNotNull(composed.getCrc32c());
        assertEquals(2, composed.getComponentCount());
        assertNull(service.getObjectMeta("bucket", "part1.txt").getComponentCount());

        // Composing an already composite source adds its component count.
        var recomposed = service.composeObject("bucket", "all2.txt", List.of("all.txt", "part1.txt"),
                null, BASE_URL);
        assertEquals(3, recomposed.getComponentCount());
        assertNull(service.getObjectMeta("bucket", "all.txt").getMd5Hash());
    }

    @Test
    void objectDataSurvivesPersistentStoreReload() {
        GcsService first = persistentService(tempDir);
        first.createBucket("bucket", "p1", BASE_URL, Map.of());
        byte[] data = "mounted volume smoke".getBytes(StandardCharsets.UTF_8);

        first.putObject("bucket", "mounted/smoke.txt", "text/plain", data,
                GcsCustomerEncryption.none(), BASE_URL);

        GcsService restarted = persistentService(tempDir);

        assertEquals("mounted/smoke.txt",
                restarted.getObjectMeta("bucket", "mounted/smoke.txt").getName());
        assertArrayEquals(data, restarted.getObjectData("bucket", "mounted/smoke.txt"));
    }

    @Test
    void legacyNulObjectKeysAreMigratedAcrossPersistentReloads() {
        Path root = tempDir.resolve("legacy-nul-keys");
        StorageBackend<String, GcsBucket> buckets = persistent(
                root.resolve("gcs-buckets.json"), new TypeReference<Map<String, GcsBucket>>() {});
        StorageBackend<String, GcsObjectMeta> metadata = persistent(
                root.resolve("gcs-objects.json"), new TypeReference<Map<String, GcsObjectMeta>>() {});
        StorageBackend<String, byte[]> data = persistent(
                root.resolve("gcs-object-data.json"), new TypeReference<Map<String, byte[]>>() {});
        GcsService seedingService = new GcsService(
                buckets, metadata, data, new InMemoryStorage<>(), "test-project");
        seedingService.createBucket("bucket", "p1", BASE_URL, Map.of());
        seedingService.createBucket("soft-only", "p1", BASE_URL, Map.of());

        String objectName = "legacy\0object";
        String legacyLiveKey = "bucket\0" + objectName;
        putLegacyObject(metadata, data, legacyLiveKey,
                storedObject("bucket", objectName, "3", true), new byte[]{3});
        putLegacyObject(metadata, data, legacyLiveKey + "\0" + "2",
                storedObject("bucket", objectName, "2", false), new byte[]{2});
        GcsObjectMeta softDeleted = storedObject("bucket", objectName, "1", false);
        softDeleted.setSoftDeleteTime(Instant.now().minusSeconds(60).toString());
        softDeleted.setHardDeleteTime(Instant.now().plusSeconds(86_400).toString());
        putLegacyObject(metadata, data, legacyLiveKey + "\0softDeleted\0" + "1",
                softDeleted, new byte[]{1});

        String softOnlyName = "legacy\0soft-only";
        GcsObjectMeta softOnly = storedObject("soft-only", softOnlyName, "4", false);
        softOnly.setSoftDeleteTime(Instant.now().minusSeconds(60).toString());
        softOnly.setHardDeleteTime(Instant.now().plusSeconds(86_400).toString());
        putLegacyObject(metadata, data,
                "soft-only\0" + softOnlyName + "\0softDeleted\0" + "4",
                softOnly, new byte[]{4});

        GcsService restarted = persistentService(root);

        assertArrayEquals(new byte[]{3}, restarted.getObjectData("bucket", objectName));
        assertArrayEquals(new byte[]{2}, restarted.getObjectData(
                "bucket", objectName, "2", GcsCustomerEncryption.none()));
        assertEquals(Set.of("2", "3"), restarted.listObjectVersions("bucket", null).stream()
                .map(GcsObjectMeta::getGeneration)
                .collect(java.util.stream.Collectors.toSet()));
        assertEquals(List.of("1"), restarted.listSoftDeletedObjects("bucket", null).stream()
                .map(GcsObjectMeta::getGeneration)
                .toList());
        GcsObjectMeta restoredLegacy = restarted.restoreObject("bucket", objectName, "1");
        assertTrue(Long.parseLong(restoredLegacy.getGeneration()) > 3);
        assertArrayEquals(new byte[]{1}, restarted.getObjectData("bucket", objectName));

        assertEquals(List.of("4"), restarted.listSoftDeletedObjects("soft-only", null).stream()
                .map(GcsObjectMeta::getGeneration)
                .toList());
        restarted.deleteBucket("soft-only");

        GcsService afterPurge = persistentService(root);
        assertTrue(afterPurge.listSoftDeletedObjects("soft-only", null).isEmpty());
        GcpException missing = assertThrows(GcpException.class,
                () -> afterPurge.getBucket("soft-only"));
        assertEquals("NOT_FOUND", missing.getGcpStatus());
    }

    @Test
    void aSoftDeletedObjectPastItsHardDeleteTimeIsHiddenBeforeTheSweep() {
        StorageBackend<String, GcsObjectMeta> metadata = new InMemoryStorage<>();
        GcsService expiring = new GcsService(new InMemoryStorage<>(), metadata, new InMemoryStorage<>(),
                new InMemoryStorage<>(), "test-project");
        expiring.createBucket("expiring", "p1", BASE_URL, Map.of());
        String generation = expiring.putObject("expiring", "expired.txt", "text/plain",
                new byte[]{1}, BASE_URL).getGeneration();
        expiring.deleteObject("expiring", "expired.txt");
        assertEquals(1, expiring.listSoftDeletedObjects("expiring", null).size());

        for (String key : List.copyOf(metadata.keys())) {
            GcsObjectMeta meta = metadata.get(key).orElseThrow();
            if (meta.getHardDeleteTime() != null) {
                meta.setHardDeleteTime(Instant.now().minusSeconds(1).toString());
                metadata.put(key, meta);
            }
        }

        assertTrue(expiring.listSoftDeletedObjects("expiring", null).isEmpty());
        GcpException restore = assertThrows(GcpException.class,
                () -> expiring.restoreObject("expiring", "expired.txt", generation));
        assertEquals("NOT_FOUND", restore.getGcpStatus());
    }

    @Test
    void restoreObject_keepsArchivedMediaLinkHostAndNamesNewGeneration() {
        String metadataSelfLink = "https://metadata.example.test/storage/v1/b/links/o/dir%2Fa%20b.txt";
        StorageBackend<String, GcsObjectMeta> metadata = new InMemoryStorage<>();
        GcsService links = softDeletedObjectWithLinks(metadata, metadataSelfLink, true);
        String generation = links.listSoftDeletedObjects("links", null).get(0).getGeneration();

        GcsObjectMeta restored = links.restoreObject("links", "dir/a b.txt", generation);

        assertEquals(BASE_URL + "/storage/v1/b/links/o/dir%2Fa%20b.txt?alt=media&generation="
                + restored.getGeneration(), restored.getMediaLink());
        assertEquals(metadataSelfLink, restored.getSelfLink());
    }

    @Test
    void restoreObject_fallsBackToSelfLinkWithoutArchivedMediaLink() {
        String selfLink = BASE_URL + "/storage/v1/b/links/o/dir%2Fa%20b.txt";
        StorageBackend<String, GcsObjectMeta> metadata = new InMemoryStorage<>();
        GcsService links = softDeletedObjectWithLinks(metadata, selfLink, false);
        String generation = links.listSoftDeletedObjects("links", null).get(0).getGeneration();

        GcsObjectMeta restored = links.restoreObject("links", "dir/a b.txt", generation);

        assertEquals(selfLink + "?alt=media&generation=" + restored.getGeneration(), restored.getMediaLink());
    }

    private static GcsService softDeletedObjectWithLinks(StorageBackend<String, GcsObjectMeta> metadata,
            String selfLink, boolean keepMediaLink) {
        GcsService links = new GcsService(new InMemoryStorage<>(), metadata, new InMemoryStorage<>(),
                new InMemoryStorage<>(), "test-project");
        links.createBucket("links", "p1", BASE_URL, Map.of());
        links.putObject("links", "dir/a b.txt", "text/plain", new byte[]{1}, BASE_URL);
        links.deleteObject("links", "dir/a b.txt");
        for (String key : List.copyOf(metadata.keys())) {
            GcsObjectMeta meta = metadata.get(key).orElseThrow();
            if (meta.getSoftDeleteTime() != null) {
                meta.setSelfLink(selfLink);
                if (!keepMediaLink) {
                    meta.setMediaLink(null);
                }
                metadata.put(key, meta);
            }
        }
        return links;
    }

    @Test
    void anInvalidSoftDeleteRetentionLeavesTheBucketUnchanged() {
        GcsBucket created = service.createBucket("rejected-patch", "p1", BASE_URL, Map.of());
        String metageneration = created.getMetageneration();

        GcpException rejected = assertThrows(GcpException.class, () -> service.updateBucket("rejected-patch",
                Map.of("versioning", Map.of("enabled", true),
                        "labels", Map.of("env", "test"),
                        "softDeletePolicy", Map.of("retentionDurationSeconds", "86400"))));

        assertEquals("INVALID_ARGUMENT", rejected.getGcpStatus());
        GcsBucket stored = service.getBucket("rejected-patch");
        assertNull(stored.getVersioning());
        assertNull(stored.getLabels());
        assertEquals(metageneration, stored.getMetageneration());
        assertEquals("604800", stored.getSoftDeletePolicy().get("retentionDurationSeconds"));
    }

    @Test
    void patchMergesLabelsIntoTheExistingLabels() {
        service.createBucket("labels-merge", "p1", BASE_URL,
                Map.of("labels", Map.of("env", "test", "team", "data")));

        service.updateBucket("labels-merge", Map.of("labels", Map.of("team", "ml", "tier", "gold")));

        assertEquals(Map.of("env", "test", "team", "ml", "tier", "gold"),
                service.getBucket("labels-merge").getLabels());
    }

    @Test
    void patchRemovesALabelSetToNull() {
        service.createBucket("labels-null", "p1", BASE_URL,
                Map.of("labels", Map.of("env", "test", "team", "data")));
        Map<String, Object> removeTeam = new LinkedHashMap<>();
        removeTeam.put("team", null);

        service.updateBucket("labels-null", Map.of("labels", removeTeam));

        assertEquals(Map.of("env", "test"), service.getBucket("labels-null").getLabels());
    }

    @Test
    void patchRemovingTheLastLabelLeavesNoLabels() {
        service.createBucket("labels-last", "p1", BASE_URL, Map.of("labels", Map.of("env", "test")));
        Map<String, Object> removeEnv = new LinkedHashMap<>();
        removeEnv.put("env", null);

        service.updateBucket("labels-last", Map.of("labels", removeEnv));

        assertNull(service.getBucket("labels-last").getLabels());
    }

    @Test
    void resolvedFieldsUpdateReplacesLabels() {
        service.createBucket("labels-resolved", "p1", BASE_URL,
                Map.of("labels", Map.of("env", "test", "team", "data")));

        service.updateBucketWithResolvedFields("labels-resolved", Map.of("labels", Map.of("team", "ml")));

        assertEquals(Map.of("team", "ml"), service.getBucket("labels-resolved").getLabels());
    }

    @Test
    void perKeyLabelChangesApplyToTheLabelsStoredWhenTheUpdateRuns() {
        service.createBucket("labels-per-key", "p1", BASE_URL,
                Map.of("labels", Map.of("env", "dev", "team", "data")));
        GcsBucket snapshot = service.getBucket("labels-per-key");
        Map<String, Object> setEnv = GcsGrpcMapper.bucketUpdateFields(snapshot,
                Bucket.newBuilder().putLabels("env", "prod").build(), List.of("labels.env"));
        Map<String, Object> addOwner = GcsGrpcMapper.bucketUpdateFields(snapshot,
                Bucket.newBuilder().putLabels("owner", "ops").build(), List.of("labels.owner"));
        Map<String, Object> removeTeam = new LinkedHashMap<>();
        removeTeam.put("team", null);

        service.updateBucket("labels-per-key", Map.of("labels", removeTeam));
        service.updateBucketWithResolvedFields("labels-per-key", setEnv);
        service.updateBucketWithResolvedFields("labels-per-key", addOwner);

        assertEquals(Map.of("env", "prod", "owner", "ops"), service.getBucket("labels-per-key").getLabels());
    }

    @Test
    void listingByProjectNumberKeepsProjectsWithCollidingHashesApart() {
        assertEquals("project-an".hashCode(), "project-c0".hashCode());
        service.createBucket("an-bucket", "project-an", BASE_URL, Map.of());
        service.createBucket("c0-bucket", "project-c0", BASE_URL, Map.of());

        assertNotEquals(ProjectNumbers.of("project-an"), ProjectNumbers.of("project-c0"));
        assertEquals(List.of("an-bucket"), service.listBuckets(ProjectNumbers.of("project-an")).stream()
                .map(GcsBucket::getName).toList());
        assertEquals(List.of("c0-bucket"), service.listBuckets(ProjectNumbers.of("project-c0")).stream()
                .map(GcsBucket::getName).toList());
    }

    @ParameterizedTest
    @EnumSource(LegacyMigrationStorageMode.class)
    void bucketProjectSurvivesReloadAndStaysOutOfTheJsonApi(LegacyMigrationStorageMode mode) throws Exception {
        Path root = tempDir.resolve("bucket-project-" + mode);
        TypeReference<Map<String, GcsBucket>> bucketType = new TypeReference<>() {};
        StorageBackend<String, GcsBucket> buckets = openMigrationStorage(mode, root, "buckets", bucketType);
        buckets.load();
        new GcsService(buckets, new InMemoryStorage<>(), new InMemoryStorage<>(), "test-project")
                .createBucket("project-x-bucket", "project-x", BASE_URL, Map.of());
        closeMigrationStorage(buckets);

        StorageBackend<String, GcsBucket> reloaded = openMigrationStorage(mode, root, "buckets", bucketType);
        reloaded.load();
        try {
            GcsService restarted = new GcsService(
                    reloaded, new InMemoryStorage<>(), new InMemoryStorage<>(), "test-project");
            assertEquals(List.of("project-x-bucket"), restarted.listBuckets("project-x").stream()
                    .map(GcsBucket::getName).toList());
            assertEquals(List.of("project-x-bucket"), restarted.listBuckets(ProjectNumbers.of("project-x"))
                    .stream().map(GcsBucket::getName).toList());
            assertTrue(restarted.listBuckets("test-project").isEmpty());

            GcsBucket bucket = restarted.getBucket("project-x-bucket");
            assertEquals("project-x", bucket.getProjectId());
            JsonMapper.Builder apiMapperBuilder = CoreJackson.jsonMapperBuilder();
            new GcsJacksonCustomizer().customize(apiMapperBuilder);
            ObjectMapper apiMapper = apiMapperBuilder.build();
            JsonNode rendered = apiMapper.valueToTree(bucket);
            assertFalse(rendered.has("projectId"));
            assertEquals(ProjectNumbers.of("project-x"), rendered.path("projectNumber").asString());
        } finally {
            closeMigrationStorage(reloaded);
        }
    }

    @Test
    void legacyBucketWithoutProjectIdFallsBackToTheDefaultProject() throws Exception {
        Path file = tempDir.resolve("legacy-buckets.json");
        Files.writeString(file, """
                {"legacy-bucket": {"kind": "storage#bucket", "id": "legacy-bucket", "name": "legacy-bucket",
                  "projectNumber": "1", "location": "US", "storageClass": "STANDARD"}}
                """);
        PersistentStorage<String, GcsBucket> buckets = new PersistentStorage<>(file, new TypeReference<>() {});
        buckets.load();

        GcsService restarted = new GcsService(
                buckets, new InMemoryStorage<>(), new InMemoryStorage<>(), "test-project");

        GcsBucket bucket = restarted.getBucket("legacy-bucket");
        assertEquals("test-project", bucket.getProjectId());
        assertEquals(ProjectNumbers.of("test-project"), bucket.getProjectNumber());
        assertEquals(List.of("legacy-bucket"), restarted.listBuckets("test-project").stream()
                .map(GcsBucket::getName).toList());
        assertEquals(List.of("legacy-bucket"), restarted.listBuckets(ProjectNumbers.of("test-project"))
                .stream().map(GcsBucket::getName).toList());
    }

    @ParameterizedTest
    @EnumSource(LegacyMigrationStorageMode.class)
    void legacyNulObjectKeyMigrationIsCheckpointed(LegacyMigrationStorageMode mode) {
        Path root = tempDir.resolve("legacy-nul-checkpoint-" + mode);
        TypeReference<Map<String, GcsObjectMeta>> metadataType = new TypeReference<>() {};
        TypeReference<Map<String, byte[]>> dataType = new TypeReference<>() {};
        StorageBackend<String, GcsObjectMeta> metadata = openMigrationStorage(
                mode, root, "metadata", metadataType);
        StorageBackend<String, byte[]> data = openMigrationStorage(
                mode, root, "data", dataType);
        metadata.load();
        data.load();
        StorageBackend<String, GcsBucket> buckets = new InMemoryStorage<>();
        GcsService seedingService = new GcsService(
                buckets, metadata, data, new InMemoryStorage<>(), "test-project");
        seedingService.createBucket("bucket", "p1", BASE_URL, Map.of());
        String objectName = "legacy\0object";
        putLegacyObject(metadata, data, "bucket\0" + objectName,
                storedObject("bucket", objectName, "1", true), new byte[]{1});

        new GcsService(buckets, metadata, data, new InMemoryStorage<>(), "test-project");
        closeMigrationStorage(metadata);
        closeMigrationStorage(data);

        StorageBackend<String, GcsObjectMeta> reloadedMetadata = openMigrationStorage(
                mode, root, "metadata", metadataType);
        StorageBackend<String, byte[]> reloadedData = openMigrationStorage(
                mode, root, "data", dataType);
        reloadedMetadata.load();
        reloadedData.load();
        try {
            GcsService restarted = new GcsService(
                    buckets, reloadedMetadata, reloadedData, new InMemoryStorage<>(), "test-project");
            assertArrayEquals(new byte[]{1}, restarted.getObjectData("bucket", objectName));
        } finally {
            closeMigrationStorage(reloadedMetadata);
            closeMigrationStorage(reloadedData);
        }
    }

    @Test
    void legacyNulObjectKeyMigrationCompletesAfterPartialMigration() {
        StorageBackend<String, GcsObjectMeta> metadata = new InMemoryStorage<>();
        StorageBackend<String, byte[]> data = new InMemoryStorage<>();
        String objectName = "legacy\0object";
        String legacyKey = "bucket\0" + objectName;
        String migratedKey = "bucket\0\0bGVnYWN5AG9iamVjdA";
        GcsObjectMeta meta = storedObject("bucket", objectName, "1", true);
        putLegacyObject(metadata, data, legacyKey, meta, new byte[]{1});
        metadata.put(migratedKey, meta);
        data.put(migratedKey, new byte[]{1});

        GcsService restarted = new GcsService(
                new InMemoryStorage<>(), metadata, data, new InMemoryStorage<>(), "test-project");

        assertArrayEquals(new byte[]{1}, restarted.getObjectData("bucket", objectName));
        assertTrue(metadata.get(legacyKey).isEmpty());
        assertTrue(data.get(legacyKey).isEmpty());
    }

    @Test
    void legacyNulObjectKeyMigrationResolvesLegacyKeyCollisionInOneRestart() {
        StorageBackend<String, GcsObjectMeta> metadata = new OrderedStorage<>();
        StorageBackend<String, byte[]> data = new OrderedStorage<>();
        String firstName = "legacy\0object";
        String firstLegacyKey = "bucket\0" + firstName;
        String firstTargetKey = encodedObjectKey("bucket", firstName);
        String collidingName = "\0" + Base64.getUrlEncoder().withoutPadding()
                .encodeToString(firstName.getBytes(StandardCharsets.UTF_8));
        String collidingLegacyKey = "bucket\0" + collidingName;
        assertEquals(firstTargetKey, collidingLegacyKey);
        putLegacyObject(metadata, data, firstLegacyKey,
                storedObject("bucket", firstName, "1", true), new byte[]{1});
        putLegacyObject(metadata, data, collidingLegacyKey,
                storedObject("bucket", collidingName, "2", true), new byte[]{2});

        GcsService restarted = new GcsService(
                new InMemoryStorage<>(), metadata, data, new InMemoryStorage<>(), "test-project");

        assertArrayEquals(new byte[]{1}, restarted.getObjectData("bucket", firstName));
        assertArrayEquals(new byte[]{2}, restarted.getObjectData("bucket", collidingName));
        assertTrue(metadata.get(firstLegacyKey).isEmpty());
        assertEquals(firstName, metadata.get(firstTargetKey).orElseThrow().getName());
    }

    @Test
    void legacyNulObjectKeyMigrationDoesNotAcceptMismatchedOrphanTargetData() {
        StorageBackend<String, GcsObjectMeta> metadata = new InMemoryStorage<>();
        StorageBackend<String, byte[]> data = new InMemoryStorage<>();
        String objectName = "legacy\0object";
        String legacyKey = "bucket\0" + objectName;
        String migratedKey = encodedObjectKey("bucket", objectName);
        GcsObjectMeta legacyMeta = storedObject("bucket", objectName, "1", true);
        putLegacyObject(metadata, data, legacyKey, legacyMeta, new byte[]{1});
        data.put(migratedKey, new byte[]{2});

        new GcsService(
                new InMemoryStorage<>(), metadata, data, new InMemoryStorage<>(), "test-project");

        assertSame(legacyMeta, metadata.get(legacyKey).orElseThrow());
        assertArrayEquals(new byte[]{1}, data.get(legacyKey).orElseThrow());
        assertTrue(metadata.get(migratedKey).isEmpty());
        assertArrayEquals(new byte[]{2}, data.get(migratedKey).orElseThrow());
    }

    @Test
    void legacyNulObjectKeyMigrationDoesNotOverwriteConflictingTarget() {
        StorageBackend<String, GcsObjectMeta> metadata = new InMemoryStorage<>();
        StorageBackend<String, byte[]> data = new InMemoryStorage<>();
        String objectName = "legacy\0object";
        String legacyKey = "bucket\0" + objectName;
        String migratedKey = "bucket\0\0bGVnYWN5AG9iamVjdA";
        GcsObjectMeta legacyMeta = storedObject("bucket", objectName, "1", true);
        putLegacyObject(metadata, data, legacyKey, legacyMeta, new byte[]{1});
        metadata.put(migratedKey, storedObject("bucket", objectName, "2", true));
        data.put(migratedKey, new byte[]{2});

        new GcsService(
                new InMemoryStorage<>(), metadata, data, new InMemoryStorage<>(), "test-project");

        assertSame(legacyMeta, metadata.get(legacyKey).orElseThrow());
        assertArrayEquals(new byte[]{1}, data.get(legacyKey).orElseThrow());
        assertEquals("2", metadata.get(migratedKey).orElseThrow().getGeneration());
        assertArrayEquals(new byte[]{2}, data.get(migratedKey).orElseThrow());
    }

    private static GcsObjectMeta storedObject(
            String bucket, String name, String generation, boolean latest) {
        GcsObjectMeta meta = new GcsObjectMeta();
        meta.setBucket(bucket);
        meta.setName(name);
        meta.setGeneration(generation);
        meta.setIsLatest(latest);
        return meta;
    }

    private static void putLegacyObject(
            StorageBackend<String, GcsObjectMeta> metadata,
            StorageBackend<String, byte[]> data,
            String key, GcsObjectMeta meta, byte[] bytes) {
        data.put(key, bytes);
        metadata.put(key, meta);
    }

    private static String encodedObjectKey(String bucket, String objectName) {
        return bucket + "\0\0" + Base64.getUrlEncoder().withoutPadding()
                .encodeToString(objectName.getBytes(StandardCharsets.UTF_8));
    }

    private static <V> StorageBackend<String, V> openMigrationStorage(
            LegacyMigrationStorageMode mode, Path root, String name,
            TypeReference<Map<String, V>> type) {
        return switch (mode) {
            case PERSISTENT -> new PersistentStorage<>(root.resolve(name + ".json"), type);
            case HYBRID -> new HybridStorage<>(root.resolve(name + ".json"), type, 60_000);
            case WAL -> new WalStorage<>(
                    root.resolve(name + ".json"), root.resolve(name + ".wal"), type, 60_000, WalDialect.PUT_DELETE);
        };
    }

    private static void closeMigrationStorage(StorageBackend<?, ?> storage) {
        if (storage instanceof HybridStorage<?, ?> hybrid) {
            hybrid.shutdown();
        } else if (storage instanceof WalStorage<?, ?> wal) {
            wal.shutdown();
        }
    }

    private enum LegacyMigrationStorageMode {
        PERSISTENT,
        HYBRID,
        WAL
    }

    private enum SoftDeleteOperation {
        BY_NAME,
        BY_GENERATION
    }

    private static final class OrderedStorage<V> implements StorageBackend<String, V> {
        private final Map<String, V> values = new LinkedHashMap<>();

        @Override
        public void put(String key, V value) {
            values.put(key, value);
        }

        @Override
        public Optional<V> get(String key) {
            return Optional.ofNullable(values.get(key));
        }

        @Override
        public void delete(String key) {
            values.remove(key);
        }

        @Override
        public List<V> scan(Predicate<String> keyFilter) {
            return values.entrySet().stream()
                    .filter(entry -> keyFilter.test(entry.getKey()))
                    .map(Map.Entry::getValue)
                    .collect(Collectors.toCollection(java.util.ArrayList::new));
        }

        @Override
        public Set<String> keys() {
            return new LinkedHashSet<>(values.keySet());
        }

        @Override
        public void flush() {
        }

        @Override
        public void load() {
        }

        @Override
        public void clear() {
            values.clear();
        }
    }

    @Test
    void stalePersistedObjectMetadataWithoutDataIsIgnoredAndCleaned() {
        StorageBackend<String, GcsBucket> bucketStore = new InMemoryStorage<>();
        StorageBackend<String, GcsObjectMeta> objectMetaStore = new InMemoryStorage<>();
        GcsService staleService = new GcsService(bucketStore, objectMetaStore,
                new InMemoryStorage<>(), new InMemoryStorage<>(), "test-project");
        staleService.createBucket("bucket", "p1", BASE_URL, Map.of());
        GcsObjectMeta staleMeta = new GcsObjectMeta();
        staleMeta.setBucket("bucket");
        staleMeta.setName("mounted/smoke.txt");
        staleMeta.setGeneration("1");
        objectMetaStore.put("bucket\0mounted/smoke.txt", staleMeta);

        assertTrue(staleService.listObjects("bucket").isEmpty());

        GcpException ex = assertThrows(GcpException.class,
                () -> staleService.getObjectMeta("bucket", "mounted/smoke.txt"));
        assertEquals("NOT_FOUND", ex.getGcpStatus());
        assertTrue(objectMetaStore.get("bucket\0mounted/smoke.txt").isEmpty());
    }

    @Test
    void getObjectMetaMissingThrowsNotFound() {
        service.createBucket("bucket", "p1", BASE_URL, Map.of());

        GcpException ex = assertThrows(GcpException.class,
                () -> service.getObjectMeta("bucket", "missing.txt"));
        assertEquals("NOT_FOUND", ex.getGcpStatus());
    }

    @Test
    void deleteObjectRemovesFromStorage() {
        service.createBucket("bucket", "p1", BASE_URL, Map.of());
        service.putObject("bucket", "obj.txt", "text/plain", new byte[]{1},
                GcsCustomerEncryption.none(), BASE_URL);

        assertTrue(service.deleteObject("bucket", "obj.txt"));

        GcpException ex = assertThrows(GcpException.class,
                () -> service.getObjectMeta("bucket", "obj.txt"));
        assertEquals("NOT_FOUND", ex.getGcpStatus());
    }

    @Test
    void versionedOverwriteArchivesTimestampBytesAndMetadataOnce() {
        service.createBucket("bucket", "p1", BASE_URL,
                Map.of("versioning", Map.of("enabled", true)));
        byte[] firstData = "first payload".getBytes(StandardCharsets.UTF_8);
        GcsObjectMeta first = service.putObject("bucket", "obj.txt", "text/plain", firstData,
                GcsCustomerEncryption.none(), Map.of("client", "first"), BASE_URL);
        assertNull(first.getTimeDeleted());
        Instant beforeOverwrite = Instant.now().truncatedTo(ChronoUnit.MICROS);

        byte[] secondData = "second payload".getBytes(StandardCharsets.UTF_8);
        GcsObjectMeta second = service.putObject("bucket", "obj.txt", "text/csv", secondData,
                GcsCustomerEncryption.none(), Map.of("client", "second"), BASE_URL);
        Instant afterOverwrite = Instant.now();

        GcsObjectMeta archivedFirst = service.getObjectMeta("bucket", "obj.txt", first.getGeneration());
        assertNotNull(archivedFirst.getTimeDeleted());
        Instant firstTimeDeleted = Instant.parse(archivedFirst.getTimeDeleted());
        assertFalse(firstTimeDeleted.isBefore(beforeOverwrite));
        assertFalse(firstTimeDeleted.isAfter(afterOverwrite));
        assertFalse(Boolean.TRUE.equals(archivedFirst.getIsLatest()));
        assertEquals(first.getGeneration(), archivedFirst.getGeneration());
        assertEquals(first.getTimeCreated(), archivedFirst.getTimeCreated());
        assertEquals(first.getUpdated(), archivedFirst.getUpdated());
        assertEquals(first.getContentType(), archivedFirst.getContentType());
        assertEquals(first.getMetadata(), archivedFirst.getMetadata());
        assertEquals(first.getMd5Hash(), archivedFirst.getMd5Hash());
        assertEquals(first.getCrc32c(), archivedFirst.getCrc32c());
        assertArrayEquals(firstData, service.getObjectData(
                "bucket", "obj.txt", first.getGeneration(), GcsCustomerEncryption.none()));
        assertNull(first.getTimeDeleted());
        assertNull(second.getTimeDeleted());
        assertTrue(Boolean.TRUE.equals(second.getIsLatest()));
        assertEquals(second.getGeneration(), service.getObjectMeta("bucket", "obj.txt").getGeneration());
        assertArrayEquals(secondData, service.getObjectData("bucket", "obj.txt"));

        String originalArchiveTime = archivedFirst.getTimeDeleted();
        Instant beforeNextOverwrite = Instant.now().truncatedTo(ChronoUnit.MICROS);
        GcsObjectMeta third = service.putObject("bucket", "obj.txt", "application/json", new byte[]{3},
                GcsCustomerEncryption.none(), BASE_URL);
        Instant afterNextOverwrite = Instant.now();

        GcsObjectMeta archivedSecond = service.getObjectMeta("bucket", "obj.txt", second.getGeneration());
        assertNotNull(archivedSecond.getTimeDeleted());
        Instant secondTimeDeleted = Instant.parse(archivedSecond.getTimeDeleted());
        assertFalse(secondTimeDeleted.isBefore(beforeNextOverwrite));
        assertFalse(secondTimeDeleted.isAfter(afterNextOverwrite));
        assertEquals(second.getTimeCreated(), archivedSecond.getTimeCreated());
        assertEquals(second.getMetadata(), archivedSecond.getMetadata());
        assertArrayEquals(secondData, service.getObjectData(
                "bucket", "obj.txt", second.getGeneration(), GcsCustomerEncryption.none()));
        assertEquals(originalArchiveTime,
                service.getObjectMeta("bucket", "obj.txt", first.getGeneration()).getTimeDeleted());
        assertArrayEquals(firstData, service.getObjectData(
                "bucket", "obj.txt", first.getGeneration(), GcsCustomerEncryption.none()));
        assertNull(third.getTimeDeleted());
        assertEquals(third.getGeneration(), service.getObjectMeta("bucket", "obj.txt").getGeneration());
        assertEquals(3, service.listObjectVersions("bucket", null).size());
    }

    @Test
    void nonversionedOverwriteKeepsOnlyTheLiveGenerationWithoutTimeDeleted() {
        service.createBucket("bucket", "p1", BASE_URL, Map.of());
        GcsObjectMeta first = service.putObject("bucket", "obj.txt", "text/plain", new byte[]{1},
                GcsCustomerEncryption.none(), BASE_URL);

        GcsObjectMeta replacement = service.putObject("bucket", "obj.txt", "text/plain", new byte[]{2},
                GcsCustomerEncryption.none(), BASE_URL);

        assertNull(replacement.getTimeDeleted());
        assertTrue(Boolean.TRUE.equals(replacement.getIsLatest()));
        assertEquals(replacement.getGeneration(), service.getObjectMeta("bucket", "obj.txt").getGeneration());
        assertArrayEquals(new byte[]{2}, service.getObjectData("bucket", "obj.txt"));
        assertEquals(1, service.listObjectVersions("bucket", null).size());
        GcpException missing = assertThrows(GcpException.class,
                () -> service.getObjectMeta("bucket", "obj.txt", first.getGeneration()));
        assertEquals("NOT_FOUND", missing.getGcpStatus());
    }

    @Test
    void versionedDeleteLeavesOnlyTheNoncurrentGeneration() {
        service.createBucket("bucket", "p1", BASE_URL,
                Map.of("versioning", Map.of("enabled", true)));
        GcsObjectMeta live = service.putObject("bucket", "obj.txt", "text/plain", new byte[]{1},
                GcsCustomerEncryption.none(), BASE_URL);

        assertTrue(service.deleteObject("bucket", "obj.txt"));

        List<GcsObjectMeta> versions = service.listObjectVersions("bucket", null);
        assertEquals(1, versions.size());
        GcsObjectMeta only = versions.get(0);
        assertEquals(live.getGeneration(), only.getGeneration());
        assertFalse(Boolean.TRUE.equals(only.getIsLatest()));
        assertNotNull(only.getTimeDeleted());
        assertArrayEquals(new byte[]{1}, service.getObjectData(
                "bucket", "obj.txt", live.getGeneration(), GcsCustomerEncryption.none()));
        GcpException ex = assertThrows(GcpException.class,
                () -> service.getObjectData("bucket", "obj.txt"));
        assertEquals("NOT_FOUND", ex.getGcpStatus());
    }

    @Test
    void versionedDeleteByNameWithSoftDeleteLeavesTheObjectNoncurrent() {
        service.createBucket("bucket", "p1", BASE_URL, Map.of(
                "versioning", Map.of("enabled", true),
                "softDeletePolicy", Map.of("retentionDurationSeconds", "604800")));
        GcsObjectMeta live = service.putObject("bucket", "obj.txt", "text/plain", new byte[]{1},
                GcsCustomerEncryption.none(), BASE_URL);

        assertTrue(service.deleteObject("bucket", "obj.txt"));

        assertTrue(service.listSoftDeletedObjects("bucket", null).isEmpty());
        List<GcsObjectMeta> versions = service.listObjectVersions("bucket", null);
        assertEquals(List.of(live.getGeneration()),
                versions.stream().map(GcsObjectMeta::getGeneration).toList());
        assertNotNull(versions.get(0).getTimeDeleted());
    }

    @Test
    void deletingTheNoncurrentVersionSoftDeletesIt() {
        service.createBucket("bucket", "p1", BASE_URL, Map.of(
                "versioning", Map.of("enabled", true),
                "softDeletePolicy", Map.of("retentionDurationSeconds", "604800")));
        GcsObjectMeta live = service.putObject("bucket", "obj.txt", "text/plain", new byte[]{1},
                GcsCustomerEncryption.none(), BASE_URL);
        service.deleteObject("bucket", "obj.txt");

        service.deleteObjectVersion("bucket", "obj.txt", live.getGeneration());

        assertTrue(service.listObjectVersions("bucket", null).isEmpty());
        assertEquals(List.of(live.getGeneration()), service.listSoftDeletedObjects("bucket", null).stream()
                .map(GcsObjectMeta::getGeneration).toList());
        service.restoreObject("bucket", "obj.txt", live.getGeneration());
        assertArrayEquals(new byte[]{1}, service.getObjectData("bucket", "obj.txt"));
    }

    @Test
    void restoreInAVersionedBucketLeavesTheDisplacedLiveObjectNoncurrent() {
        service.createBucket("bucket", "p1", BASE_URL, Map.of(
                "versioning", Map.of("enabled", true),
                "softDeletePolicy", Map.of("retentionDurationSeconds", "604800")));
        GcsObjectMeta first = service.putObject("bucket", "obj.txt", "text/plain", new byte[]{1},
                GcsCustomerEncryption.none(), BASE_URL);
        service.deleteObject("bucket", "obj.txt");
        service.deleteObjectVersion("bucket", "obj.txt", first.getGeneration());
        GcsObjectMeta second = service.putObject("bucket", "obj.txt", "text/plain", new byte[]{2},
                GcsCustomerEncryption.none(), BASE_URL);

        service.restoreObject("bucket", "obj.txt", first.getGeneration());

        assertArrayEquals(new byte[]{1}, service.getObjectData("bucket", "obj.txt"));
        assertTrue(service.listObjectVersions("bucket", null).stream()
                .anyMatch(m -> second.getGeneration().equals(m.getGeneration())));
        assertEquals(List.of(first.getGeneration()), service.listSoftDeletedObjects("bucket", null).stream()
                .map(GcsObjectMeta::getGeneration).toList());
    }

    @Test
    void restoreCreatesANewGenerationAndKeepsTheSoftDeletedOne() throws Exception {
        service.createBucket("bucket", "p1", BASE_URL,
                Map.of("softDeletePolicy", Map.of("retentionDurationSeconds", "604800")));
        GcsObjectMeta original = service.putObject("bucket", "obj.txt", "text/plain", new byte[]{1},
                GcsCustomerEncryption.none(), BASE_URL);
        service.patchObject("bucket", "obj.txt", Map.of("metadata", Map.of("env", "dev")));
        assertEquals("2", service.getObjectMeta("bucket", "obj.txt").getMetageneration());
        service.deleteObject("bucket", "obj.txt");
        Thread.sleep(5);

        GcsObjectMeta restored = service.restoreObject("bucket", "obj.txt", original.getGeneration());

        assertNotEquals(original.getGeneration(), restored.getGeneration());
        assertTrue(Long.parseLong(restored.getGeneration()) > Long.parseLong(original.getGeneration()));
        assertEquals("1", restored.getMetageneration());
        assertTrue(Instant.parse(restored.getTimeCreated()).isAfter(Instant.parse(original.getTimeCreated())));
        assertEquals(restored.getTimeCreated(), restored.getUpdated());
        assertEquals("bucket/obj.txt/" + restored.getGeneration(), restored.getId());
        assertEquals(BASE_URL + "/storage/v1/b/bucket/o/obj.txt?alt=media&generation=" + restored.getGeneration(),
                restored.getMediaLink());
        assertNull(restored.getSoftDeleteTime());
        assertNull(restored.getHardDeleteTime());
        assertNull(restored.getTimeDeleted());
        assertEquals(Map.of("env", "dev"), restored.getMetadata());

        GcsObjectMeta live = service.getObjectMeta("bucket", "obj.txt");
        assertEquals(restored.getGeneration(), live.getGeneration());
        assertEquals("1", live.getMetageneration());
        assertArrayEquals(new byte[]{1}, service.getObjectData("bucket", "obj.txt"));

        List<GcsObjectMeta> softDeleted = service.listSoftDeletedObjects("bucket", null);
        assertEquals(List.of(original.getGeneration()),
                softDeleted.stream().map(GcsObjectMeta::getGeneration).toList());
        assertNotNull(softDeleted.get(0).getSoftDeleteTime());
    }

    @Test
    @SuppressWarnings("unchecked")
    void restoreSendsTheEventarcFinalizedEventWithTheNewGeneration() throws Exception {
        service.createBucket("bucket", "p1", BASE_URL,
                Map.of("softDeletePolicy", Map.of("retentionDurationSeconds", "604800")));
        GcsObjectMeta original = service.putObject("bucket", "obj.txt", "text/plain", new byte[]{1},
                GcsCustomerEncryption.none(), BASE_URL);
        service.deleteObject("bucket", "obj.txt");
        Thread.sleep(5);
        EventarcService eventarc = mock(EventarcService.class);
        service.eventarcServiceInstance = mock(Instance.class);
        when(service.eventarcServiceInstance.isResolvable()).thenReturn(true);
        when(service.eventarcServiceInstance.get()).thenReturn(eventarc);

        GcsObjectMeta restored = service.restoreObject("bucket", "obj.txt", original.getGeneration());

        ArgumentCaptor<GcsObjectMeta> event = ArgumentCaptor.forClass(GcsObjectMeta.class);
        verify(eventarc).onGcsEvent(eq("bucket"), eq("obj.txt"), event.capture(),
                eq("google.cloud.storage.object.v1.finalized"));
        verifyNoMoreInteractions(eventarc);
        assertEquals(restored.getGeneration(), event.getValue().getGeneration());
        assertNotEquals(original.getGeneration(), event.getValue().getGeneration());
        assertEquals("1", event.getValue().getMetageneration());
        assertTrue(Instant.parse(event.getValue().getTimeCreated())
                .isAfter(Instant.parse(original.getTimeCreated())));
        assertNull(event.getValue().getSoftDeleteTime());
        assertNull(event.getValue().getHardDeleteTime());
    }

    @Test
    @SuppressWarnings("unchecked")
    void restoreOverALiveObjectSendsTheEventarcFinalizedAndDeletedEvents() {
        service.createBucket("bucket", "p1", BASE_URL,
                Map.of("softDeletePolicy", Map.of("retentionDurationSeconds", "604800")));
        GcsObjectMeta original = service.putObject("bucket", "obj.txt", "text/plain", new byte[]{1},
                GcsCustomerEncryption.none(), BASE_URL);
        service.deleteObject("bucket", "obj.txt");
        GcsObjectMeta live = service.putObject("bucket", "obj.txt", "text/plain", new byte[]{2},
                GcsCustomerEncryption.none(), BASE_URL);
        EventarcService eventarc = mock(EventarcService.class);
        service.eventarcServiceInstance = mock(Instance.class);
        when(service.eventarcServiceInstance.isResolvable()).thenReturn(true);
        when(service.eventarcServiceInstance.get()).thenReturn(eventarc);

        GcsObjectMeta restored = service.restoreObject("bucket", "obj.txt", original.getGeneration());

        ArgumentCaptor<GcsObjectMeta> finalized = ArgumentCaptor.forClass(GcsObjectMeta.class);
        ArgumentCaptor<GcsObjectMeta> deleted = ArgumentCaptor.forClass(GcsObjectMeta.class);
        InOrder order = inOrder(eventarc);
        order.verify(eventarc).onGcsEvent(eq("bucket"), eq("obj.txt"), finalized.capture(),
                eq("google.cloud.storage.object.v1.finalized"));
        order.verify(eventarc).onGcsEvent(eq("bucket"), eq("obj.txt"), deleted.capture(),
                eq("google.cloud.storage.object.v1.deleted"));
        verifyNoMoreInteractions(eventarc);
        assertEquals(restored.getGeneration(), finalized.getValue().getGeneration());
        assertEquals("1", finalized.getValue().getMetageneration());
        assertEquals(live.getGeneration(), deleted.getValue().getGeneration());
    }

    @Test
    void restoringTheSameSoftDeletedGenerationTwiceMintsTwoGenerations() {
        service.createBucket("bucket", "p1", BASE_URL,
                Map.of("softDeletePolicy", Map.of("retentionDurationSeconds", "604800")));
        GcsObjectMeta original = service.putObject("bucket", "obj.txt", "text/plain", new byte[]{1},
                GcsCustomerEncryption.none(), BASE_URL);
        service.deleteObject("bucket", "obj.txt");

        GcsObjectMeta first = service.restoreObject("bucket", "obj.txt", original.getGeneration());
        GcsObjectMeta second = service.restoreObject("bucket", "obj.txt", original.getGeneration());

        assertNotEquals(first.getGeneration(), second.getGeneration());
        assertEquals(second.getGeneration(), service.getObjectMeta("bucket", "obj.txt").getGeneration());
        assertEquals(Set.of(original.getGeneration(), first.getGeneration()),
                service.listSoftDeletedObjects("bucket", null).stream()
                        .map(GcsObjectMeta::getGeneration).collect(Collectors.toSet()));
    }

    @Test
    void restoreInAVersionedBucketMakesTheRestoredGenerationTheOnlyVersionAndKeepsTheSoftDeletedOne() {
        service.createBucket("bucket", "p1", BASE_URL, Map.of(
                "versioning", Map.of("enabled", true),
                "softDeletePolicy", Map.of("retentionDurationSeconds", "604800")));
        GcsObjectMeta first = service.putObject("bucket", "obj.txt", "text/plain", new byte[]{1},
                GcsCustomerEncryption.none(), BASE_URL);
        service.deleteObject("bucket", "obj.txt");
        service.deleteObjectVersion("bucket", "obj.txt", first.getGeneration());

        GcsObjectMeta restored = service.restoreObject("bucket", "obj.txt", first.getGeneration());

        assertEquals(List.of(restored.getGeneration()), service.listObjectVersions("bucket", null).stream()
                .map(GcsObjectMeta::getGeneration).toList());
        assertArrayEquals(new byte[]{1}, service.getObjectData(
                "bucket", "obj.txt", restored.getGeneration(), GcsCustomerEncryption.none()));
        assertEquals(List.of(first.getGeneration()), service.listSoftDeletedObjects("bucket", null).stream()
                .map(GcsObjectMeta::getGeneration).toList());
    }

    @Test
    void restoreRecomputesTheRetentionExpiryFromTheNewCreateTime() {
        service.createBucket("bucket", "p1", BASE_URL,
                Map.of("softDeletePolicy", Map.of("retentionDurationSeconds", "604800")));
        GcsObjectMeta original = service.putObject("bucket", "obj.txt", "text/plain", new byte[]{1},
                GcsCustomerEncryption.none(), BASE_URL);
        service.deleteObject("bucket", "obj.txt");
        service.updateBucket("bucket", Map.of("retentionPolicy", Map.of("retentionPeriod", "3600")));

        GcsObjectMeta restored = service.restoreObject("bucket", "obj.txt", original.getGeneration());

        assertEquals(Instant.parse(restored.getTimeCreated()).plusSeconds(3600)
                        .truncatedTo(java.time.temporal.ChronoUnit.MICROS).toString(),
                restored.getRetentionExpirationTime());
        assertEquals(restored.getRetentionExpirationTime(),
                service.getObjectMeta("bucket", "obj.txt").getRetentionExpirationTime());
    }

    @Test
    void restoreLeavesNoRetentionExpiryWithoutABucketRetentionPolicy() {
        service.createBucket("bucket", "p1", BASE_URL,
                Map.of("softDeletePolicy", Map.of("retentionDurationSeconds", "604800")));
        GcsObjectMeta original = service.putObject("bucket", "obj.txt", "text/plain", new byte[]{1},
                GcsCustomerEncryption.none(), BASE_URL);
        service.deleteObject("bucket", "obj.txt");

        GcsObjectMeta restored = service.restoreObject("bucket", "obj.txt", original.getGeneration());

        assertNull(restored.getRetentionExpirationTime());
    }

    private enum OverwriteOperation {
        UPLOAD,
        XML_MULTIPART,
        COMPOSE,
        COPY,
        MOVE_DESTINATION
    }

    @ParameterizedTest
    @EnumSource(OverwriteOperation.class)
    void overwriteSoftDeletesTheReplacedLiveObject(OverwriteOperation operation) {
        service.createBucket("bucket", "p1", BASE_URL,
                Map.of("softDeletePolicy", Map.of("retentionDurationSeconds", "604800")));
        GcsObjectMeta replaced = service.putObject("bucket", "obj.txt", "text/plain", new byte[]{1},
                GcsCustomerEncryption.none(), BASE_URL);
        service.putObject("bucket", "src.txt", "text/plain", new byte[]{2},
                GcsCustomerEncryption.none(), BASE_URL);

        switch (operation) {
            case UPLOAD -> service.putObject("bucket", "obj.txt", "text/plain", new byte[]{2},
                    GcsCustomerEncryption.none(), BASE_URL);
            case XML_MULTIPART -> service.putXmlMultipartObject("bucket", "obj.txt", "text/plain",
                    new byte[]{2}, "28c8edde3d61a0411511d3b1866f0636-1", Map.of(), BASE_URL, null);
            case COMPOSE -> service.composeObject("bucket", "obj.txt", List.of("src.txt"),
                    "text/plain", BASE_URL);
            case COPY -> service.copyObject("bucket", "src.txt", "bucket", "obj.txt",
                    GcsObjectPreconditions.NONE, BASE_URL);
            case MOVE_DESTINATION -> service.moveObject("bucket", "src.txt", "obj.txt",
                    GcsObjectPreconditions.NONE, GcsObjectPreconditions.NONE, BASE_URL);
        }

        assertArrayEquals(new byte[]{2}, service.getObjectData("bucket", "obj.txt"));
        List<GcsObjectMeta> softDeleted = service.listSoftDeletedObjects("bucket", null).stream()
                .filter(m -> "obj.txt".equals(m.getName()))
                .toList();
        assertEquals(List.of(replaced.getGeneration()),
                softDeleted.stream().map(GcsObjectMeta::getGeneration).toList());
        assertNotNull(softDeleted.get(0).getSoftDeleteTime());
        assertNotNull(softDeleted.get(0).getHardDeleteTime());

        service.restoreObject("bucket", "obj.txt", replaced.getGeneration());
        assertArrayEquals(new byte[]{1}, service.getObjectData("bucket", "obj.txt"));
    }

    @Test
    void patchMergesCustomMetadataAndUpdateReplacesIt() {
        service.createBucket("bucket", "p1", BASE_URL, Map.of());
        service.putObject("bucket", "obj.txt", "text/plain", new byte[]{1},
                GcsCustomerEncryption.none(), BASE_URL);
        service.patchObject("bucket", "obj.txt", Map.of("metadata", Map.of("env", "dev", "team", "data")));
        Map<String, Object> changes = new LinkedHashMap<>();
        changes.put("team", null);
        changes.put("owner", "ops");

        service.patchObject("bucket", "obj.txt", Map.of("metadata", changes));
        assertEquals(Map.of("env", "dev", "owner", "ops"), service.getObjectMeta("bucket", "obj.txt").getMetadata());

        service.updateObject("bucket", "obj.txt", Map.of("metadata", Map.of("tier", "hot")),
                GcsObjectPreconditions.NONE);
        assertEquals(Map.of("tier", "hot"), service.getObjectMeta("bucket", "obj.txt").getMetadata());
    }

    @Test
    void updateReplacesTheWritableFieldsAndRequiresAnExistingCustomTime() {
        service.createBucket("bucket", "p1", BASE_URL, Map.of());
        service.putObject("bucket", "obj.txt", "text/plain", new byte[]{1},
                GcsCustomerEncryption.none(), BASE_URL);
        service.patchObject("bucket", "obj.txt", Map.of(
                "contentEncoding", "gzip",
                "contentDisposition", "attachment",
                "contentLanguage", "en",
                "cacheControl", "no-cache",
                "metadata", Map.of("env", "dev"),
                "temporaryHold", true));

        GcsObjectMeta updated = service.updateObject("bucket", "obj.txt", Map.of("contentLanguage", "fr"),
                GcsObjectPreconditions.NONE);
        assertEquals("fr", updated.getContentLanguage());
        assertNull(updated.getContentType());
        assertNull(updated.getContentEncoding());
        assertNull(updated.getContentDisposition());
        assertNull(updated.getCacheControl());
        assertNull(updated.getMetadata());
        assertEquals(Boolean.TRUE, updated.getTemporaryHold());

        service.patchObject("bucket", "obj.txt", Map.of("customTime", "2026-01-01T00:00:00Z"));
        String metageneration = service.getObjectMeta("bucket", "obj.txt").getMetageneration();
        GcpException missing = assertThrows(GcpException.class, () -> service.updateObject("bucket", "obj.txt",
                Map.of("contentType", "text/csv"), GcsObjectPreconditions.NONE));
        assertEquals(400, missing.getHttpStatus());
        assertEquals(metageneration, service.getObjectMeta("bucket", "obj.txt").getMetageneration());
        assertEquals("2026-01-02T00:00:00Z", service.updateObject("bucket", "obj.txt",
                Map.of("customTime", "2026-01-02T00:00:00Z"), GcsObjectPreconditions.NONE).getCustomTime());
    }

    @Test
    void overwriteAndRestoreKeepTheReplacedObjectsMetadata() {
        service.createBucket("bucket", "p1", BASE_URL,
                Map.of("softDeletePolicy", Map.of("retentionDurationSeconds", "604800")));
        service.putObject("bucket", "src.txt", "text/plain", new byte[]{1},
                GcsCustomerEncryption.none(), BASE_URL);
        GcsObjectMeta composed = service.composeObject("bucket", "obj.txt", List.of("src.txt"),
                "text/plain", BASE_URL);
        service.patchObject("bucket", "obj.txt", Map.of(
                "contentEncoding", "gzip",
                "contentDisposition", "attachment; filename=obj.txt",
                "contentLanguage", "en",
                "cacheControl", "no-cache",
                "customTime", "2026-01-01T00:00:00Z"));
        GcsObjectMeta replaced = service.getObjectMeta("bucket", "obj.txt");

        service.putObject("bucket", "obj.txt", "text/plain", new byte[]{2},
                GcsCustomerEncryption.none(), BASE_URL);
        GcsObjectMeta restored = service.restoreObject("bucket", "obj.txt", composed.getGeneration());

        assertEquals("gzip", restored.getContentEncoding());
        assertEquals("attachment; filename=obj.txt", restored.getContentDisposition());
        assertEquals("en", restored.getContentLanguage());
        assertEquals("no-cache", restored.getCacheControl());
        assertEquals(replaced.getCustomTime(), restored.getCustomTime());
        assertEquals(Integer.valueOf(1), restored.getComponentCount());
        assertNull(restored.getSoftDeleteTime());
        assertNull(restored.getHardDeleteTime());
    }

    @Test
    void moveObjectDeletesTheSourceWithoutSoftDelete() {
        service.createBucket("bucket", "p1", BASE_URL,
                Map.of("softDeletePolicy", Map.of("retentionDurationSeconds", "604800")));
        service.putObject("bucket", "src.txt", "text/plain", new byte[]{1},
                GcsCustomerEncryption.none(), BASE_URL);

        service.moveObject("bucket", "src.txt", "dst.txt",
                GcsObjectPreconditions.NONE, GcsObjectPreconditions.NONE, BASE_URL);

        assertTrue(service.listSoftDeletedObjects("bucket", null).isEmpty());
        assertArrayEquals(new byte[]{1}, service.getObjectData("bucket", "dst.txt"));
    }

    @Test
    void moveObjectInAVersionedBucketKeepsTheSourceNoncurrent() {
        service.createBucket("bucket", "p1", BASE_URL, Map.of(
                "versioning", Map.of("enabled", true),
                "softDeletePolicy", Map.of("retentionDurationSeconds", "604800")));
        GcsObjectMeta source = service.putObject("bucket", "src.txt", "text/plain", new byte[]{1},
                GcsCustomerEncryption.none(), BASE_URL);

        service.moveObject("bucket", "src.txt", "dst.txt",
                GcsObjectPreconditions.NONE, GcsObjectPreconditions.NONE, BASE_URL);

        assertTrue(service.listSoftDeletedObjects("bucket", null).isEmpty());
        assertEquals(List.of(source.getGeneration()), service.listObjectVersions("bucket", "src.txt").stream()
                .map(GcsObjectMeta::getGeneration).toList());
    }

    @Test
    void overwriteWithAZeroRetentionKeepsNoCopyOfTheReplacedObject() {
        service.createBucket("bucket", "p1", BASE_URL,
                Map.of("softDeletePolicy", Map.of("retentionDurationSeconds", "0")));
        service.putObject("bucket", "obj.txt", "text/plain", new byte[]{1},
                GcsCustomerEncryption.none(), BASE_URL);

        service.putObject("bucket", "obj.txt", "text/plain", new byte[]{2},
                GcsCustomerEncryption.none(), BASE_URL);

        assertTrue(service.listSoftDeletedObjects("bucket", null).isEmpty());
    }

    @Test
    void versionedOverwriteWithSoftDeleteLeavesTheReplacedObjectNoncurrent() {
        service.createBucket("bucket", "p1", BASE_URL, Map.of(
                "versioning", Map.of("enabled", true),
                "softDeletePolicy", Map.of("retentionDurationSeconds", "604800")));
        GcsObjectMeta replaced = service.putObject("bucket", "obj.txt", "text/plain", new byte[]{1},
                GcsCustomerEncryption.none(), BASE_URL);

        service.putObject("bucket", "obj.txt", "text/plain", new byte[]{2},
                GcsCustomerEncryption.none(), BASE_URL);

        assertTrue(service.listSoftDeletedObjects("bucket", null).isEmpty());
        assertTrue(service.listObjectVersions("bucket", null).stream()
                .anyMatch(m -> replaced.getGeneration().equals(m.getGeneration()) && m.getTimeDeleted() != null));
    }

    @Test
    void rejectedOverwriteOfAHeldObjectSoftDeletesNothing() {
        service.createBucket("bucket", "p1", BASE_URL,
                Map.of("softDeletePolicy", Map.of("retentionDurationSeconds", "604800")));
        service.putObject("bucket", "obj.txt", "text/plain", new byte[]{1},
                GcsCustomerEncryption.none(), BASE_URL);
        service.patchObject("bucket", "obj.txt", Map.of("temporaryHold", true));

        GcpException ex = assertThrows(GcpException.class, () -> service.putObject("bucket", "obj.txt",
                "text/plain", new byte[]{2}, GcsCustomerEncryption.none(), BASE_URL));

        assertEquals(403, ex.getHttpStatus());
        assertArrayEquals(new byte[]{1}, service.getObjectData("bucket", "obj.txt"));
        assertTrue(service.listSoftDeletedObjects("bucket", null).isEmpty());
    }

    @Test
    void deleteBucketWaitsForAnOverwriteToSoftDeleteTheReplacedObject() throws Exception {
        CountDownLatch softDeleteWriteStarted = new CountDownLatch(1);
        CountDownLatch allowSoftDeleteWrite = new CountDownLatch(1);
        var metadataStore = new ArmableBlockingPutStorage<String, GcsObjectMeta>(
                softDeleteWriteStarted, allowSoftDeleteWrite);
        service = new GcsService(new InMemoryStorage<>(), metadataStore,
                new InMemoryStorage<>(), new InMemoryStorage<>(), "test-project");
        service.createBucket("bucket", "p1", BASE_URL,
                Map.of("softDeletePolicy", Map.of("retentionDurationSeconds", "604800")));
        GcsObjectMeta replaced = service.putObject("bucket", "obj.txt", "text/plain", new byte[]{1},
                GcsCustomerEncryption.none(), BASE_URL);
        metadataStore.blockNextPut();

        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            var overwrite = executor.submit(() -> service.putObject("bucket", "obj.txt", "text/plain",
                    new byte[]{2}, GcsCustomerEncryption.none(), BASE_URL));
            assertTrue(softDeleteWriteStarted.await(5, TimeUnit.SECONDS));

            AtomicReference<Thread> deleter = new AtomicReference<>();
            var deletion = executor.submit(() -> {
                deleter.set(Thread.currentThread());
                service.deleteBucket("bucket");
            });
            ThreadStates.awaitBlockedOrDone(deleter, deletion);
            assertFalse(deletion.isDone());

            allowSoftDeleteWrite.countDown();
            overwrite.get(5, TimeUnit.SECONDS);
            ExecutionException ex = assertThrows(ExecutionException.class,
                    () -> deletion.get(5, TimeUnit.SECONDS));
            GcpException deletionException = assertInstanceOf(GcpException.class, ex.getCause());
            assertEquals("conflict", deletionException.getReason());
            assertArrayEquals(new byte[]{2}, service.getObjectData("bucket", "obj.txt"));
            assertEquals(List.of(replaced.getGeneration()), service.listSoftDeletedObjects("bucket", null)
                    .stream().map(GcsObjectMeta::getGeneration).toList());
        } finally {
            allowSoftDeleteWrite.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void listObjectsReturnsAll() {
        service.createBucket("bucket", "p1", BASE_URL, Map.of());
        service.putObject("bucket", "a/1.txt", "text/plain", new byte[]{1},
                GcsCustomerEncryption.none(), BASE_URL);
        service.putObject("bucket", "b/2.txt", "text/plain", new byte[]{2},
                GcsCustomerEncryption.none(), BASE_URL);

        List<GcsObjectMeta> objects = service.listObjects("bucket");
        assertEquals(2, objects.size());
    }

    @Test
    void deleteBucketRemovesBucket() {
        service.createBucket("bucket", "p1", BASE_URL, Map.of());
        service.deleteBucket("bucket");

        GcpException ex = assertThrows(GcpException.class,
                () -> service.getBucket("bucket"));
        assertEquals("NOT_FOUND", ex.getGcpStatus());
    }

    @Test
    void deleteNonEmptyBucketThrowsConflict() {
        service.createBucket("bucket", "p1", BASE_URL, Map.of());
        service.putObject("bucket", "obj.txt", "text/plain", new byte[]{1},
                GcsCustomerEncryption.none(), BASE_URL);

        GcpException ex = assertThrows(GcpException.class,
                () -> service.deleteBucket("bucket"));

        assertEquals(409, ex.getHttpStatus());
        assertEquals("conflict", ex.getReason());
        assertNotNull(service.getBucket("bucket"));
        assertArrayEquals(new byte[]{1},
                service.getObjectData("bucket", "obj.txt", GcsCustomerEncryption.none()));
    }

    @Test
    void softDeleteMarkerInLiveObjectNameDoesNotBypassNonEmptyCheck() {
        String objectName = "live\0softDeleted\0object.txt";
        service.createBucket("bucket", "p1", BASE_URL, Map.of());
        service.putObject("bucket", objectName, "text/plain", new byte[]{1},
                GcsCustomerEncryption.none(), BASE_URL);

        GcpException ex = assertThrows(GcpException.class,
                () -> service.deleteBucket("bucket"));

        assertEquals("conflict", ex.getReason());
        assertArrayEquals(new byte[]{1},
                service.getObjectData("bucket", objectName, GcsCustomerEncryption.none()));
        assertTrue(service.listSoftDeletedObjects("bucket", null).isEmpty());
    }

    @Test
    void softDeleteKeyDoesNotAliasLiveObjectName() {
        service.createBucket("bucket", "p1", BASE_URL,
                Map.of("softDeletePolicy", Map.of("retentionDurationSeconds", "604800")));
        GcsObjectMeta deleted = service.putObject("bucket", "object", "text/plain", new byte[]{1},
                GcsCustomerEncryption.none(), BASE_URL);
        String liveObjectName = "object\0softDeleted\0" + deleted.getGeneration();
        service.putObject("bucket", liveObjectName, "text/plain", new byte[]{2},
                GcsCustomerEncryption.none(), BASE_URL);

        service.deleteObject("bucket", "object");

        assertArrayEquals(new byte[]{2},
                service.getObjectData("bucket", liveObjectName, GcsCustomerEncryption.none()));
        assertEquals(List.of(liveObjectName), service.listObjects("bucket").stream()
                .map(GcsObjectMeta::getName)
                .toList());
        assertEquals(List.of(liveObjectName), service.listObjectVersions("bucket", null).stream()
                .map(GcsObjectMeta::getName)
                .toList());
        assertEquals(List.of("object"), service.listSoftDeletedObjects("bucket", null).stream()
                .map(GcsObjectMeta::getName)
                .toList());
        GcpException ex = assertThrows(GcpException.class, () -> service.deleteBucket("bucket"));
        assertEquals("conflict", ex.getReason());
    }

    @Test
    void deleteBucketWithOnlySoftDeletedObjectsHidesThemFromANewBucket() {
        service.createBucket("bucket", "p1", BASE_URL,
                Map.of("softDeletePolicy", Map.of("retentionDurationSeconds", "604800")));
        service.putObject("bucket", "obj.txt", "text/plain", new byte[]{1},
                GcsCustomerEncryption.none(), BASE_URL);
        service.deleteObject("bucket", "obj.txt");

        assertEquals(1, service.listSoftDeletedObjects("bucket", null).size());

        service.deleteBucket("bucket");
        service.createBucket("bucket", "p1", BASE_URL, Map.of());

        assertTrue(service.listSoftDeletedObjects("bucket", null).isEmpty());
    }

    @ParameterizedTest
    @EnumSource(SoftDeleteOperation.class)
    void deleteBucketWaitsForSoftDeletePublication(SoftDeleteOperation operation) throws Exception {
        CountDownLatch softDeleteWriteStarted = new CountDownLatch(1);
        CountDownLatch allowSoftDeleteWrite = new CountDownLatch(1);
        var metadataStore = new ArmableBlockingPutStorage<String, GcsObjectMeta>(
                softDeleteWriteStarted, allowSoftDeleteWrite);
        var dataStore = new InMemoryStorage<String, byte[]>();
        service = new GcsService(new InMemoryStorage<>(), metadataStore,
                dataStore, new InMemoryStorage<>(), "test-project");
        service.createBucket("bucket", "p1", BASE_URL,
                Map.of("softDeletePolicy", Map.of("retentionDurationSeconds", "604800")));
        GcsObjectMeta object = service.putObject("bucket", "obj.txt", "text/plain", new byte[]{1},
                GcsCustomerEncryption.none(), BASE_URL);
        metadataStore.blockNextPut();

        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            var objectDeletion = executor.submit(() -> {
                if (operation == SoftDeleteOperation.BY_NAME) {
                    service.deleteObject("bucket", "obj.txt");
                } else {
                    service.deleteObjectVersion("bucket", "obj.txt", object.getGeneration());
                }
            });
            assertTrue(softDeleteWriteStarted.await(5, TimeUnit.SECONDS));

            AtomicReference<Thread> deleter = new AtomicReference<>();
            var bucketDeletion = executor.submit(() -> {
                deleter.set(Thread.currentThread());
                service.deleteBucket("bucket");
            });
            ThreadStates.awaitBlockedOrDone(deleter, bucketDeletion);
            assertFalse(bucketDeletion.isDone());

            allowSoftDeleteWrite.countDown();
            objectDeletion.get(5, TimeUnit.SECONDS);
            bucketDeletion.get(5, TimeUnit.SECONDS);

            assertTrue(metadataStore.keys().stream().allMatch(key -> key.startsWith("bucket#")));
            assertTrue(dataStore.keys().stream().allMatch(key -> key.startsWith("bucket#")));
            service.createBucket("bucket", "p1", BASE_URL, Map.of());
            assertTrue(service.listObjects("bucket").isEmpty());
            assertTrue(service.listSoftDeletedObjects("bucket", null).isEmpty());
        } finally {
            allowSoftDeleteWrite.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void deleteBucketWaitsForAnUploadToPublishMetadata() throws Exception {
        CountDownLatch metadataWriteStarted = new CountDownLatch(1);
        CountDownLatch allowMetadataWrite = new CountDownLatch(1);
        service = new GcsService(new InMemoryStorage<>(),
                new BlockingFirstPutStorage<>(metadataWriteStarted, allowMetadataWrite),
                new InMemoryStorage<>(), new InMemoryStorage<>(), "test-project");
        service.createBucket("bucket", "p1", BASE_URL, Map.of());

        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            var upload = executor.submit(() -> service.putObject("bucket", "obj.txt", "text/plain",
                    new byte[]{1}, GcsCustomerEncryption.none(), BASE_URL));
            assertTrue(metadataWriteStarted.await(5, TimeUnit.SECONDS));

            AtomicReference<Thread> deleter = new AtomicReference<>();
            var deletion = executor.submit(() -> {
                deleter.set(Thread.currentThread());
                service.deleteBucket("bucket");
            });
            ThreadStates.awaitBlockedOrDone(deleter, deletion);
            assertFalse(deletion.isDone());

            allowMetadataWrite.countDown();
            upload.get(5, TimeUnit.SECONDS);
            ExecutionException ex = assertThrows(ExecutionException.class,
                    () -> deletion.get(5, TimeUnit.SECONDS));
            GcpException deletionException = assertInstanceOf(GcpException.class, ex.getCause());
            assertEquals("conflict", deletionException.getReason());
            assertNotNull(service.getBucket("bucket"));
            assertArrayEquals(new byte[]{1},
                    service.getObjectData("bucket", "obj.txt", GcsCustomerEncryption.none()));
        } finally {
            allowMetadataWrite.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void deleteBucketWaitsForACopyToPublishMetadata() throws Exception {
        CountDownLatch metadataWriteStarted = new CountDownLatch(1);
        CountDownLatch allowMetadataWrite = new CountDownLatch(1);
        var metadataStore = new ArmableBlockingPutStorage<String, GcsObjectMeta>(
                metadataWriteStarted, allowMetadataWrite);
        service = new GcsService(new InMemoryStorage<>(), metadataStore,
                new InMemoryStorage<>(), new InMemoryStorage<>(), "test-project");
        service.createBucket("source-bucket", "p1", BASE_URL, Map.of());
        service.createBucket("destination-bucket", "p1", BASE_URL, Map.of());
        service.putObject("source-bucket", "source.txt", "text/plain", new byte[]{1},
                GcsCustomerEncryption.none(), BASE_URL);
        metadataStore.blockNextPut();

        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            var copy = executor.submit(() -> service.copyObject(
                    "source-bucket", "source.txt", "destination-bucket", "copy.txt", BASE_URL));
            assertTrue(metadataWriteStarted.await(5, TimeUnit.SECONDS));

            AtomicReference<Thread> deleter = new AtomicReference<>();
            var deletion = executor.submit(() -> {
                deleter.set(Thread.currentThread());
                service.deleteBucket("destination-bucket");
            });
            ThreadStates.awaitBlockedOrDone(deleter, deletion);
            assertFalse(deletion.isDone());

            allowMetadataWrite.countDown();
            copy.get(5, TimeUnit.SECONDS);
            ExecutionException ex = assertThrows(ExecutionException.class,
                    () -> deletion.get(5, TimeUnit.SECONDS));
            GcpException deletionException = assertInstanceOf(GcpException.class, ex.getCause());
            assertEquals("conflict", deletionException.getReason());
            assertArrayEquals(new byte[]{1}, service.getObjectData(
                    "destination-bucket", "copy.txt", GcsCustomerEncryption.none()));
        } finally {
            allowMetadataWrite.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void deleteBucketWaitsForComposeToPublishFinalMetadata() throws Exception {
        CountDownLatch metadataWriteStarted = new CountDownLatch(1);
        CountDownLatch allowMetadataWrite = new CountDownLatch(1);
        var metadataStore = new BlockingCompositeMetadataStorage(metadataWriteStarted, allowMetadataWrite);
        var dataStore = new InMemoryStorage<String, byte[]>();
        service = new GcsService(new InMemoryStorage<>(), metadataStore,
                dataStore, new InMemoryStorage<>(), "test-project");
        service.createBucket("bucket", "p1", BASE_URL, Map.of());
        service.putObject("bucket", "part1.txt", "text/plain", new byte[]{1},
                GcsCustomerEncryption.none(), BASE_URL);
        service.putObject("bucket", "part2.txt", "text/plain", new byte[]{2},
                GcsCustomerEncryption.none(), BASE_URL);

        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            var composition = executor.submit(() -> service.composeObject(
                    "bucket", "composed.txt", List.of("part1.txt", "part2.txt"), null, BASE_URL));
            assertTrue(metadataWriteStarted.await(5, TimeUnit.SECONDS));
            assertFalse(composition.isDone());

            var deletionThread = new AtomicReference<Thread>();
            var deletion = executor.submit(() -> {
                deletionThread.set(Thread.currentThread());
                service.deleteObject("bucket", "part1.txt");
                service.deleteObject("bucket", "part2.txt");
                service.deleteObject("bucket", "composed.txt");
                service.deleteBucket("bucket");
            });
            ThreadStates.awaitBlockedOrDone(deletionThread, deletion);
            assertFalse(deletion.isDone(), "operation completed before reaching the contended lock");
            assertFalse(composition.isDone(), "lock holder completed before contention was observed");

            allowMetadataWrite.countDown();
            composition.get(5, TimeUnit.SECONDS);
            deletion.get(5, TimeUnit.SECONDS);

            assertTrue(metadataStore.keys().stream().allMatch(key -> key.startsWith("bucket#")));
            assertTrue(dataStore.keys().stream().allMatch(key -> key.startsWith("bucket#")));
            GcpException ex = assertThrows(GcpException.class, () -> service.getBucket("bucket"));
            assertEquals("NOT_FOUND", ex.getGcpStatus());
        } finally {
            allowMetadataWrite.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void deleteBucketWaitsForAMoveToPublishMetadata() throws Exception {
        CountDownLatch metadataWriteStarted = new CountDownLatch(1);
        CountDownLatch allowMetadataWrite = new CountDownLatch(1);
        var metadataStore = new ArmableBlockingPutStorage<String, GcsObjectMeta>(
                metadataWriteStarted, allowMetadataWrite);
        service = new GcsService(new InMemoryStorage<>(), metadataStore,
                new InMemoryStorage<>(), new InMemoryStorage<>(), "test-project");
        service.createBucket("bucket", "p1", BASE_URL, Map.of());
        service.putObject("bucket", "source.txt", "text/plain", new byte[]{1},
                GcsCustomerEncryption.none(), BASE_URL);
        metadataStore.blockNextPut();

        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            var move = executor.submit(() -> service.moveObject(
                    "bucket", "source.txt", "moved.txt",
                    GcsObjectPreconditions.NONE, GcsObjectPreconditions.NONE, BASE_URL));
            assertTrue(metadataWriteStarted.await(5, TimeUnit.SECONDS));

            AtomicReference<Thread> deleter = new AtomicReference<>();
            var deletion = executor.submit(() -> {
                deleter.set(Thread.currentThread());
                service.deleteBucket("bucket");
            });
            ThreadStates.awaitBlockedOrDone(deleter, deletion);
            assertFalse(deletion.isDone());

            allowMetadataWrite.countDown();
            move.get(5, TimeUnit.SECONDS);
            ExecutionException ex = assertThrows(ExecutionException.class,
                    () -> deletion.get(5, TimeUnit.SECONDS));
            GcpException deletionException = assertInstanceOf(GcpException.class, ex.getCause());
            assertEquals("conflict", deletionException.getReason());
            assertArrayEquals(new byte[]{1}, service.getObjectData(
                    "bucket", "moved.txt", GcsCustomerEncryption.none()));
        } finally {
            allowMetadataWrite.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void deleteBucketWaitsForARestoreToPublishMetadata() throws Exception {
        CountDownLatch metadataWriteStarted = new CountDownLatch(1);
        CountDownLatch allowMetadataWrite = new CountDownLatch(1);
        var metadataStore = new ArmableBlockingPutStorage<String, GcsObjectMeta>(
                metadataWriteStarted, allowMetadataWrite);
        service = new GcsService(new InMemoryStorage<>(), metadataStore,
                new InMemoryStorage<>(), new InMemoryStorage<>(), "test-project");
        service.createBucket("bucket", "p1", BASE_URL,
                Map.of("softDeletePolicy", Map.of("retentionDurationSeconds", "604800")));
        GcsObjectMeta object = service.putObject("bucket", "object.txt", "text/plain", new byte[]{1},
                GcsCustomerEncryption.none(), BASE_URL);
        service.deleteObject("bucket", "object.txt");
        metadataStore.blockNextPut();

        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            var restore = executor.submit(() -> service.restoreObject(
                    "bucket", "object.txt", object.getGeneration()));
            assertTrue(metadataWriteStarted.await(5, TimeUnit.SECONDS));

            AtomicReference<Thread> deleter = new AtomicReference<>();
            var deletion = executor.submit(() -> {
                deleter.set(Thread.currentThread());
                service.deleteBucket("bucket");
            });
            ThreadStates.awaitBlockedOrDone(deleter, deletion);
            assertFalse(deletion.isDone());

            allowMetadataWrite.countDown();
            restore.get(5, TimeUnit.SECONDS);
            ExecutionException ex = assertThrows(ExecutionException.class,
                    () -> deletion.get(5, TimeUnit.SECONDS));
            GcpException deletionException = assertInstanceOf(GcpException.class, ex.getCause());
            assertEquals("conflict", deletionException.getReason());
            assertArrayEquals(new byte[]{1}, service.getObjectData(
                    "bucket", "object.txt", GcsCustomerEncryption.none()));
        } finally {
            allowMetadataWrite.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void deleteBucketWaitsForResumableUploadFinalization() throws Exception {
        CountDownLatch metadataWriteStarted = new CountDownLatch(1);
        CountDownLatch allowMetadataWrite = new CountDownLatch(1);
        var metadataStore = new ArmableBlockingPutStorage<String, GcsObjectMeta>(
                metadataWriteStarted, allowMetadataWrite);
        service = new GcsService(new InMemoryStorage<>(), metadataStore,
                new InMemoryStorage<>(), new InMemoryStorage<>(), "test-project");
        service.createBucket("bucket", "p1", BASE_URL, Map.of());
        String uploadId = service.startResumableUpload("bucket", "resumable.txt", "text/plain",
                GcsCustomerEncryption.none(), Map.of());
        metadataStore.blockNextPut();

        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            var finalization = executor.submit(() -> service.applyResumableChunk(
                    uploadId, null, new byte[]{1}, BASE_URL));
            assertTrue(metadataWriteStarted.await(5, TimeUnit.SECONDS));

            AtomicReference<Thread> deleter = new AtomicReference<>();
            var deletion = executor.submit(() -> {
                deleter.set(Thread.currentThread());
                service.deleteBucket("bucket");
            });
            ThreadStates.awaitBlockedOrDone(deleter, deletion);
            assertFalse(deletion.isDone());

            allowMetadataWrite.countDown();
            finalization.get(5, TimeUnit.SECONDS);
            ExecutionException ex = assertThrows(ExecutionException.class,
                    () -> deletion.get(5, TimeUnit.SECONDS));
            GcpException deletionException = assertInstanceOf(GcpException.class, ex.getCause());
            assertEquals("conflict", deletionException.getReason());
            assertArrayEquals(new byte[]{1}, service.getObjectData(
                    "bucket", "resumable.txt", GcsCustomerEncryption.none()));
        } finally {
            allowMetadataWrite.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void deleteBucketWaitsForStreamingUploadFinalization() throws Exception {
        CountDownLatch metadataWriteStarted = new CountDownLatch(1);
        CountDownLatch allowMetadataWrite = new CountDownLatch(1);
        var metadataStore = new ArmableBlockingPutStorage<String, GcsObjectMeta>(
                metadataWriteStarted, allowMetadataWrite);
        service = new GcsService(new InMemoryStorage<>(), metadataStore,
                new InMemoryStorage<>(), new InMemoryStorage<>(), "test-project");
        service.createBucket("bucket", "p1", BASE_URL, Map.of());
        GcsObjectMeta input = new GcsObjectMeta();
        input.setBucket("bucket");
        input.setName("streaming.txt");
        input.setContentType("text/plain");
        String uploadId = service.startStreamingUpload(
                input, GcsObjectPreconditions.NONE, null, null, null);
        service.getStreamingUpload(uploadId).append(0, new byte[]{1});
        metadataStore.blockNextPut();

        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            var finalization = executor.submit(() -> service.finalizeStreamingUpload(uploadId, BASE_URL));
            assertTrue(metadataWriteStarted.await(5, TimeUnit.SECONDS));

            AtomicReference<Thread> deleter = new AtomicReference<>();
            var deletion = executor.submit(() -> {
                deleter.set(Thread.currentThread());
                service.deleteBucket("bucket");
            });
            ThreadStates.awaitBlockedOrDone(deleter, deletion);
            assertFalse(deletion.isDone());

            allowMetadataWrite.countDown();
            finalization.get(5, TimeUnit.SECONDS);
            ExecutionException ex = assertThrows(ExecutionException.class,
                    () -> deletion.get(5, TimeUnit.SECONDS));
            GcpException deletionException = assertInstanceOf(GcpException.class, ex.getCause());
            assertEquals("conflict", deletionException.getReason());
            assertArrayEquals(new byte[]{1}, service.getObjectData(
                    "bucket", "streaming.txt", GcsCustomerEncryption.none()));
        } finally {
            allowMetadataWrite.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void concurrentOverwriteNeverMixesGenerations() throws Exception {
        service.createBucket("race-bucket", "p1", BASE_URL, Map.of());
        var payloads = Map.of(
                "a", "aaaaaaaa".getBytes(StandardCharsets.UTF_8),
                "b", "bb".getBytes(StandardCharsets.UTF_8));
        service.putObject("race-bucket", "obj.txt", "text/plain", payloads.get("a"),
                GcsCustomerEncryption.none(), Map.of("tag", "a"), BASE_URL);

        var stop = new AtomicBoolean(false);
        var writer = new Thread(() -> {
            var flip = false;
            while (!stop.get()) {
                var tag = flip ? "a" : "b";
                service.putObject("race-bucket", "obj.txt", "text/plain", payloads.get(tag),
                        GcsCustomerEncryption.none(), Map.of("tag", tag), BASE_URL);
                flip = !flip;
            }
        });
        writer.start();
        try {
            for (var i = 0; i < 2_000; i++) {
                var download = service.getObjectForDownload(
                        "race-bucket", "obj.txt", null, GcsCustomerEncryption.none());
                var expected = payloads.get(download.meta().getMetadata().get("tag"));
                assertArrayEquals(expected, download.data(),
                        "bytes belong to a different generation than the metadata");
            }
        } finally {
            stop.set(true);
            writer.join();
        }
    }

    private static IamService checkpointFailingIamService() {
        AtomicBoolean failFirstCheckpoint = new AtomicBoolean(true);
        IamService iamService = mock(IamService.class);
        when(iamService.createResourceAndPolicy(
                eq("buckets/checkpoint-failure-bucket"), isNull(), any()))
                .thenAnswer(invocation -> {
                    Function<Runnable, GcsBucket> createBucket = invocation.getArgument(2);
                    return createBucket.apply(() -> {
                        if (failFirstCheckpoint.compareAndSet(true, false)) {
                            throw new StorageException(
                                    "checkpoint failed", new IllegalStateException("test failure"));
                        }
                    });
                });
        return iamService;
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(5, TimeUnit.SECONDS)) {
                throw new AssertionError("timed out waiting for test latch");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError("interrupted while waiting for test latch", e);
        }
    }

    private static final class WriteThroughHybridBucketStorage extends HybridStorage<String, GcsBucket> {
        private WriteThroughHybridBucketStorage(Path filePath,
                TypeReference<Map<String, GcsBucket>> typeReference, long flushIntervalMs) {
            super(filePath, typeReference, flushIntervalMs);
        }

        @Override
        public void put(String key, GcsBucket value) {
            super.put(key, value);
            super.checkpoint();
        }
    }

    private static final class BlockingFirstPutStorage<K, V> extends InMemoryStorage<K, V> {
        private final CountDownLatch putStarted;
        private final CountDownLatch allowPut;
        private final AtomicBoolean blockFirstPut = new AtomicBoolean(true);

        private BlockingFirstPutStorage(CountDownLatch putStarted, CountDownLatch allowPut) {
            this.putStarted = putStarted;
            this.allowPut = allowPut;
        }

        @Override
        public void put(K key, V value) {
            if (blockFirstPut.compareAndSet(true, false)) {
                putStarted.countDown();
                try {
                    if (!allowPut.await(5, TimeUnit.SECONDS)) {
                        throw new AssertionError("timed out waiting to publish object metadata");
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError("interrupted while publishing object metadata", e);
                }
            }
            super.put(key, value);
        }
    }

    private static final class ArmableBlockingPutStorage<K, V> extends InMemoryStorage<K, V> {
        private final CountDownLatch putStarted;
        private final CountDownLatch allowPut;
        private final AtomicBoolean blockNextPut = new AtomicBoolean();

        private ArmableBlockingPutStorage(CountDownLatch putStarted, CountDownLatch allowPut) {
            this.putStarted = putStarted;
            this.allowPut = allowPut;
        }

        private void blockNextPut() {
            blockNextPut.set(true);
        }

        @Override
        public void put(K key, V value) {
            if (blockNextPut.compareAndSet(true, false)) {
                putStarted.countDown();
                try {
                    if (!allowPut.await(5, TimeUnit.SECONDS)) {
                        throw new AssertionError("timed out waiting to publish object metadata");
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError("interrupted while publishing object metadata", e);
                }
            }
            super.put(key, value);
        }
    }

    private static GcsObjectMeta streamedObject(String bucket, String name) {
        GcsObjectMeta object = new GcsObjectMeta();
        object.setBucket(bucket);
        object.setName(name);
        object.setContentType("text/plain");
        return object;
    }

    // Parks the next armed read or delete of a bucket, so the caller is held inside the
    // locks it took around that store call while a competing operation is started.
    private static final class ArmableBlockingBucketStorage extends InMemoryStorage<String, GcsBucket> {
        private final CountDownLatch blocked = new CountDownLatch(1);
        private final CountDownLatch allow = new CountDownLatch(1);
        private final AtomicBoolean blockNextGet = new AtomicBoolean();
        private final AtomicBoolean blockNextDelete = new AtomicBoolean();

        private void blockNextGet() {
            blockNextGet.set(true);
        }

        private void blockNextDelete() {
            blockNextDelete.set(true);
        }

        private boolean awaitBlocked() throws InterruptedException {
            return blocked.await(5, TimeUnit.SECONDS);
        }

        private void release() {
            allow.countDown();
        }

        @Override
        public Optional<GcsBucket> get(String key) {
            if (blockNextGet.compareAndSet(true, false)) {
                park();
            }
            return super.get(key);
        }

        @Override
        public void delete(String key) {
            if (blockNextDelete.compareAndSet(true, false)) {
                park();
            }
            super.delete(key);
        }

        private void park() {
            blocked.countDown();
            await(allow);
        }
    }

    private static final class BlockingCompositeMetadataStorage extends InMemoryStorage<String, GcsObjectMeta> {
        private final CountDownLatch putStarted;
        private final CountDownLatch allowPut;

        private BlockingCompositeMetadataStorage(CountDownLatch putStarted, CountDownLatch allowPut) {
            this.putStarted = putStarted;
            this.allowPut = allowPut;
        }

        @Override
        public void put(String key, GcsObjectMeta value) {
            if (value.getComponentCount() != null) {
                putStarted.countDown();
                try {
                    if (!allowPut.await(5, TimeUnit.SECONDS)) {
                        throw new AssertionError("timed out waiting to publish composite object metadata");
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError("interrupted while publishing composite object metadata", e);
                }
            }
            super.put(key, value);
        }
    }

    private static GcsService persistentService(Path root) {
        return new GcsService(
                persistent(root.resolve("gcs-buckets.json"), new TypeReference<Map<String, GcsBucket>>() {}),
                persistent(root.resolve("gcs-objects.json"), new TypeReference<Map<String, GcsObjectMeta>>() {}),
                persistent(root.resolve("gcs-object-data.json"), new TypeReference<Map<String, byte[]>>() {}),
                persistent(root.resolve("gcs-acls.json"), new TypeReference<Map<String, StoredAcl>>() {}),
                "test-project");
    }

    private static <V> StorageBackend<String, V> persistent(Path path,
            TypeReference<Map<String, V>> typeReference) {
        PersistentStorage<String, V> storage = new PersistentStorage<>(path, typeReference);
        storage.load();
        return storage;
    }

    @Test
    void abandonedUploadSessionsAreEvictedOnceIdlePastTheTimeout() {
        service.createBucket("reap-bucket", "p1", BASE_URL, Map.of());

        String resumableId = service.startResumableUpload("reap-bucket", "abandoned.txt", "text/plain",
                GcsCustomerEncryption.none(), Map.of());
        GcsObjectMeta streamed = new GcsObjectMeta();
        streamed.setBucket("reap-bucket");
        streamed.setName("abandoned-stream.txt");
        String streamingId = service.startStreamingUpload(streamed, GcsObjectPreconditions.NONE,
                null, null, null);

        assertNotNull(service.findResumableUpload(resumableId));
        assertEquals(1, service.streamingUploadCount());

        long oneHour = 3_600_000L;
        // A "now" an hour past the session's last write, rather than sleeping.
        int evicted = service.evictExpiredUploadSessions(System.currentTimeMillis() + oneHour, oneHour / 2);

        assertEquals(2, evicted, "both the REST and the gRPC session should be swept together");
        assertNull(service.findResumableUpload(resumableId));
        assertEquals(0, service.streamingUploadCount());
        assertThrows(GcpException.class, () -> service.getStreamingUpload(streamingId));
    }

    @Test
    void aWriterHoldingAnEvictedStreamingSessionCannotAcknowledgeLostBytes() {
        service.createBucket("race-bucket", "p1", BASE_URL, Map.of());
        GcsObjectMeta meta = new GcsObjectMeta();
        meta.setBucket("race-bucket");
        meta.setName("racy.txt");
        String uploadId = service.startStreamingUpload(meta, GcsObjectPreconditions.NONE, null, null, null);

        // GcsGrpcController looks the session up and only then synchronizes on it, so a sweep can
        // remove the map entry in between. Hold the reference the way the controller would.
        GcsStreamingUpload stale = service.getStreamingUpload(uploadId);

        assertEquals(1, service.evictExpiredUploadSessions(
                System.currentTimeMillis() + 3_600_000L, 1_000L));

        // Writing through the stale reference must fail. Silently accepting the bytes would hand
        // the client a persisted size for data the next chunk could never find a session for.
        assertThrows(GcpException.class,
                () -> stale.append(0, "lost".getBytes(StandardCharsets.UTF_8)));
        assertThrows(GcpException.class, () -> service.finalizeStreamingUpload(uploadId, BASE_URL));
    }

    @Test
    void cancelledStreamingUploadAcceptsNoMoreWrites() {
        service.createBucket("bucket", "p1", BASE_URL, Map.of());
        String uploadId = service.startStreamingUpload(
                streamedObject("bucket", "object"), GcsObjectPreconditions.NONE, null, null, null);
        GcsStreamingUpload stale = service.getStreamingUpload(uploadId);
        stale.append(0, "test".getBytes(StandardCharsets.UTF_8));

        service.cancelStreamingUpload(uploadId);

        assertEquals(0, service.streamingUploadCount());
        assertEquals(404, assertThrows(GcpException.class,
                () -> service.getStreamingUpload(uploadId)).getHttpStatus());
        assertEquals(404, assertThrows(GcpException.class, stale::requireOpen).getHttpStatus());
        assertEquals(404, assertThrows(GcpException.class,
                () -> stale.append(4, "ok".getBytes(StandardCharsets.UTF_8))).getHttpStatus());
        assertEquals(404, assertThrows(GcpException.class,
                () -> service.finalizeStreamingUpload(uploadId, BASE_URL)).getHttpStatus());
        assertThrows(GcpException.class,
                () -> service.getObjectData("bucket", "object", GcsCustomerEncryption.none()));
    }

    @Test
    void finalizationHoldingASessionLookedUpBeforeACancelIsNotFoundAndPublishesNothing() throws Exception {
        service.createBucket("bucket", "p1", BASE_URL, Map.of());
        String uploadId = service.startStreamingUpload(
                streamedObject("bucket", "object"), GcsObjectPreconditions.NONE, null, null, null);
        GcsStreamingUpload upload = service.getStreamingUpload(uploadId);
        upload.append(0, "late".getBytes(StandardCharsets.UTF_8));

        CompletableFuture<GcsObjectMeta> finalization = new CompletableFuture<>();
        Thread finalizer = new Thread(() -> {
            try {
                finalization.complete(service.finalizeStreamingUpload(uploadId, BASE_URL));
            } catch (Throwable t) {
                finalization.completeExceptionally(t);
            }
        });
        // Holding the session's monitor parks the finalization after its lookup, at the monitor it
        // takes next. The cancel then runs here, where the monitor is already held, and wins.
        synchronized (upload) {
            finalizer.start();
            assertEquals(Thread.State.BLOCKED, ThreadStates.awaitParkedOrDone(finalizer));
            service.cancelStreamingUpload(uploadId);
        }

        ExecutionException failure = assertThrows(ExecutionException.class,
                () -> finalization.get(5, TimeUnit.SECONDS));
        assertEquals(404, assertInstanceOf(GcpException.class, failure.getCause()).getHttpStatus());
        assertThrows(GcpException.class,
                () -> service.getObjectData("bucket", "object", GcsCustomerEncryption.none()));
    }

    @Test
    void cancellingAnUnknownStreamingUploadIsNotFound() {
        GcpException exception = assertThrows(GcpException.class,
                () -> service.cancelStreamingUpload("does-not-exist"));

        assertEquals(404, exception.getHttpStatus());
    }

    @Test
    void cancellingAStreamingUploadTwiceIsNotFound() {
        service.createBucket("bucket", "p1", BASE_URL, Map.of());
        String uploadId = service.startStreamingUpload(
                streamedObject("bucket", "object"), GcsObjectPreconditions.NONE, null, null, null);
        service.cancelStreamingUpload(uploadId);

        GcpException exception = assertThrows(GcpException.class,
                () -> service.cancelStreamingUpload(uploadId));

        assertEquals(404, exception.getHttpStatus());
    }

    @Test
    void cancellingAnEvictedStreamingUploadIsNotFound() {
        service.createBucket("bucket", "p1", BASE_URL, Map.of());
        String uploadId = service.startStreamingUpload(
                streamedObject("bucket", "object"), GcsObjectPreconditions.NONE, null, null, null);
        assertEquals(1, service.evictExpiredUploadSessions(Long.MAX_VALUE, 1));

        GcpException exception = assertThrows(GcpException.class,
                () -> service.cancelStreamingUpload(uploadId));

        assertEquals(404, exception.getHttpStatus());
    }

    @Test
    void cancellingAFinalizedStreamingUploadDropsTheSessionAndKeepsTheObject() {
        service.createBucket("bucket", "p1", BASE_URL, Map.of());
        String uploadId = service.startStreamingUpload(
                streamedObject("bucket", "object"), GcsObjectPreconditions.NONE, null, null, null);
        service.getStreamingUpload(uploadId).append(0, "done".getBytes(StandardCharsets.UTF_8));
        service.finalizeStreamingUpload(uploadId, BASE_URL);

        service.cancelStreamingUpload(uploadId);

        assertEquals(0, service.streamingUploadCount());
        assertArrayEquals("done".getBytes(StandardCharsets.UTF_8),
                service.getObjectData("bucket", "object", GcsCustomerEncryption.none()));
    }

    @Test
    void streamingCancelWaitsForAFinalizationHoldingTheSessionAndKeepsTheObject() throws Exception {
        CountDownLatch publishStarted = new CountDownLatch(1);
        CountDownLatch allowPublish = new CountDownLatch(1);
        ArmableBlockingPutStorage<String, GcsObjectMeta> metadataStore =
                new ArmableBlockingPutStorage<>(publishStarted, allowPublish);
        service = new GcsService(new InMemoryStorage<>(), metadataStore,
                new InMemoryStorage<>(), new InMemoryStorage<>(), "test-project");
        service.createBucket("bucket", "p1", BASE_URL, Map.of());
        String uploadId = service.startStreamingUpload(
                streamedObject("bucket", "object"), GcsObjectPreconditions.NONE, null, null, null);
        service.getStreamingUpload(uploadId).append(0, "done".getBytes(StandardCharsets.UTF_8));
        metadataStore.blockNextPut();

        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<GcsObjectMeta> finalization = executor.submit(
                    () -> service.finalizeStreamingUpload(uploadId, BASE_URL));
            assertTrue(publishStarted.await(5, TimeUnit.SECONDS));

            AtomicReference<Thread> canceller = new AtomicReference<>();
            Future<?> cancel = executor.submit(() -> {
                canceller.set(Thread.currentThread());
                service.cancelStreamingUpload(uploadId);
            });
            ThreadStates.awaitBlockedOrDone(canceller, cancel);
            assertFalse(cancel.isDone());

            allowPublish.countDown();
            assertEquals("object", finalization.get(5, TimeUnit.SECONDS).getName());
            cancel.get(5, TimeUnit.SECONDS);
            assertEquals(0, service.streamingUploadCount());
            assertArrayEquals("done".getBytes(StandardCharsets.UTF_8),
                    service.getObjectData("bucket", "object", GcsCustomerEncryption.none()));
        } finally {
            allowPublish.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void activeUploadSessionsSurviveTheSweep() {
        service.createBucket("keep-bucket", "p1", BASE_URL, Map.of());

        String resumableId = service.startResumableUpload("keep-bucket", "active.txt", "text/plain",
                GcsCustomerEncryption.none(), Map.of());
        GcsObjectMeta streamed = new GcsObjectMeta();
        streamed.setBucket("keep-bucket");
        streamed.setName("active-stream.txt");
        service.startStreamingUpload(streamed, GcsObjectPreconditions.NONE, null, null, null);

        // Swept immediately: nothing has been idle for an hour yet.
        assertEquals(0, service.evictExpiredUploadSessions(System.currentTimeMillis(), 3_600_000L));
        assertNotNull(service.findResumableUpload(resumableId));
        assertEquals(1, service.streamingUploadCount());
    }

    @Test
    void advancingAResumableChunkRefreshesTheIdleDeadline() {
        service.createBucket("touch-bucket", "p1", BASE_URL, Map.of());
        String uploadId = service.startResumableUpload("touch-bucket", "chunked.txt", "text/plain",
                GcsCustomerEncryption.none(), Map.of());

        long startedAt = service.findResumableUpload(uploadId).lastTouchedMillis();
        service.applyResumableChunk(uploadId, new GcsContentRange(0, 3, 8L, false),
                "abcd".getBytes(StandardCharsets.UTF_8), BASE_URL);

        assertTrue(service.findResumableUpload(uploadId).lastTouchedMillis() >= startedAt,
                "a chunk that advances the session must refresh its last-touched stamp");
        // Still present a moment later, because the chunk reset the idle clock.
        assertEquals(0, service.evictExpiredUploadSessions(System.currentTimeMillis(), 3_600_000L));
        assertNotNull(service.findResumableUpload(uploadId));
    }

    @Test
    void aNonPositiveIdleTimeoutDisablesEviction() {
        service.createBucket("disabled-bucket", "p1", BASE_URL, Map.of());
        String uploadId = service.startResumableUpload("disabled-bucket", "kept.txt", "text/plain",
                GcsCustomerEncryption.none(), Map.of());

        assertEquals(0, service.evictExpiredUploadSessions(System.currentTimeMillis() + 999_999_999L, 0));
        assertNotNull(service.findResumableUpload(uploadId));
    }

}
