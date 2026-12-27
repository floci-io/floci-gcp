package io.floci.gcp.services.gcs;

import com.google.protobuf.ByteString;
import com.google.protobuf.Duration;
import com.google.protobuf.Empty;
import com.google.protobuf.FieldMask;
import com.google.protobuf.Timestamp;
import com.google.storage.v2.BidiWriteObjectRequest;
import com.google.storage.v2.BidiWriteObjectResponse;
import com.google.storage.v2.Bucket;
import com.google.storage.v2.CancelResumableWriteRequest;
import com.google.storage.v2.CancelResumableWriteResponse;
import com.google.storage.v2.ChecksummedData;
import com.google.storage.v2.ComposeObjectRequest;
import com.google.storage.v2.CreateBucketRequest;
import com.google.storage.v2.DeleteBucketRequest;
import com.google.storage.v2.DeleteObjectRequest;
import com.google.storage.v2.GetBucketRequest;
import com.google.storage.v2.GetObjectRequest;
import com.google.storage.v2.ListBucketsRequest;
import com.google.storage.v2.ListBucketsResponse;
import com.google.storage.v2.ListObjectsRequest;
import com.google.storage.v2.ListObjectsResponse;
import com.google.storage.v2.QueryWriteStatusRequest;
import com.google.storage.v2.QueryWriteStatusResponse;
import com.google.storage.v2.ReadObjectRequest;
import com.google.storage.v2.ReadObjectResponse;
import com.google.storage.v2.RewriteObjectRequest;
import com.google.storage.v2.RewriteResponse;
import com.google.storage.v2.StartResumableWriteRequest;
import com.google.storage.v2.StartResumableWriteResponse;
import com.google.storage.v2.UpdateBucketRequest;
import com.google.storage.v2.UpdateObjectRequest;
import com.google.storage.v2.WriteObjectRequest;
import com.google.storage.v2.WriteObjectResponse;
import com.google.storage.v2.WriteObjectSpec;
import io.floci.core.storage.InMemoryStorage;
import io.floci.gcp.core.common.GcpException;
import io.floci.gcp.core.common.ProjectNumbers;
import io.floci.gcp.services.gcs.model.GcsObjectMeta;
import io.floci.gcp.services.gcs.model.GcsStreamingUpload;
import io.floci.gcp.testing.ThreadStates;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;
import java.util.zip.CRC32C;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GcsGrpcControllerTest {

    private static final String BASE_URL = "http://localhost:4588";

    private GcsService service;
    private GcsGrpcController controller;

    @BeforeEach
    void setUp() {
        service = new GcsService(new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), "test-project");
        controller = new GcsGrpcController(service, BASE_URL);
    }

    @Test
    void bucketCrudUsesCanonicalResourceNames() {
        RecordingObserver<Bucket> created = new RecordingObserver<>();
        controller.createBucket(CreateBucketRequest.newBuilder()
                .setParent("projects/_")
                .setBucketId("grpc-bucket")
                .setBucket(Bucket.newBuilder().setProject("projects/test-project")
                        .setLocation("EU").putLabels("protocol", "grpc"))
                .build(), created);

        assertNull(created.error);
        assertEquals("projects/_/buckets/grpc-bucket", created.single().getName());
        assertEquals("EU", created.single().getLocation());
        assertEquals(Map.of("protocol", "grpc"), created.single().getLabelsMap());
        assertEquals("grpc-bucket", service.getBucket("grpc-bucket").getName());

        RecordingObserver<Bucket> updated = new RecordingObserver<>();
        controller.updateBucket(UpdateBucketRequest.newBuilder()
                .setBucket(created.single().toBuilder().clearLabels().putLabels("updated", "true"))
                .setUpdateMask(FieldMask.newBuilder().addPaths("labels.updated"))
                .build(), updated);
        assertNull(updated.error);
        assertEquals("true", updated.single().getLabelsOrThrow("updated"));
    }

    @Test
    void perKeyLabelMaskPathsSetAndRemoveOnlyThoseLabels() {
        RecordingObserver<Bucket> created = new RecordingObserver<>();
        controller.createBucket(CreateBucketRequest.newBuilder()
                .setParent("projects/_")
                .setBucketId("grpc-label-keys")
                .setBucket(Bucket.newBuilder().setProject("projects/test-project")
                        .putLabels("keep", "1").putLabels("drop", "2").putLabels("change", "3"))
                .build(), created);
        assertNull(created.error);

        // The Go client's SetLabel and DeleteLabel send one labels.<key> path per key, with
        // deleted keys left out of the request's map.
        RecordingObserver<Bucket> updated = new RecordingObserver<>();
        controller.updateBucket(UpdateBucketRequest.newBuilder()
                .setBucket(Bucket.newBuilder()
                        .setName(GcsGrpcMapper.bucketName("grpc-label-keys"))
                        .putLabels("change", "30").putLabels("added", "4"))
                .setUpdateMask(FieldMask.newBuilder()
                        .addPaths("labels.change").addPaths("labels.added").addPaths("labels.drop"))
                .build(), updated);
        assertNull(updated.error);
        assertEquals(Map.of("keep", "1", "change", "30", "added", "4"), updated.single().getLabelsMap());
        assertEquals(Map.of("keep", "1", "change", "30", "added", "4"),
                service.getBucket("grpc-label-keys").getLabels());

        RecordingObserver<Bucket> replaced = new RecordingObserver<>();
        controller.updateBucket(UpdateBucketRequest.newBuilder()
                .setBucket(Bucket.newBuilder()
                        .setName(GcsGrpcMapper.bucketName("grpc-label-keys"))
                        .putLabels("only", "5"))
                .setUpdateMask(FieldMask.newBuilder().addPaths("labels"))
                .build(), replaced);
        assertNull(replaced.error);
        assertEquals(Map.of("only", "5"), replaced.single().getLabelsMap());
    }

    @Test
    void bucketSoftDeletePolicyDefaultsAndUpdatesThroughGrpc() {
        RecordingObserver<Bucket> created = new RecordingObserver<>();
        controller.createBucket(CreateBucketRequest.newBuilder()
                .setParent("projects/_")
                .setBucketId("grpc-soft-delete")
                .setBucket(Bucket.newBuilder().setProject("projects/test-project"))
                .build(), created);
        assertNull(created.error);
        assertEquals(604_800L, created.single().getSoftDeletePolicy().getRetentionDuration().getSeconds());
        assertTrue(created.single().getSoftDeletePolicy().hasEffectiveTime());

        RecordingObserver<Bucket> disabled = new RecordingObserver<>();
        controller.updateBucket(UpdateBucketRequest.newBuilder()
                .setBucket(Bucket.newBuilder()
                        .setName(GcsGrpcMapper.bucketName("grpc-soft-delete"))
                        .setSoftDeletePolicy(Bucket.SoftDeletePolicy.newBuilder()
                                .setRetentionDuration(Duration.newBuilder().setSeconds(0))))
                .setUpdateMask(FieldMask.newBuilder().addPaths("soft_delete_policy.retention_duration"))
                .build(), disabled);
        assertNull(disabled.error);
        assertEquals(0L, disabled.single().getSoftDeletePolicy().getRetentionDuration().getSeconds());
        assertFalse(service.isSoftDeleteEnabled("grpc-soft-delete"));

        RecordingObserver<Bucket> invalid = new RecordingObserver<>();
        controller.updateBucket(UpdateBucketRequest.newBuilder()
                .setBucket(Bucket.newBuilder()
                        .setName(GcsGrpcMapper.bucketName("grpc-soft-delete"))
                        .setSoftDeletePolicy(Bucket.SoftDeletePolicy.newBuilder()
                                .setRetentionDuration(Duration.newBuilder().setSeconds(3600))))
                .setUpdateMask(FieldMask.newBuilder().addPaths("soft_delete_policy"))
                .build(), invalid);
        assertEquals(Status.Code.INVALID_ARGUMENT, Status.fromThrowable(invalid.error).getCode());
    }

    @Test
    void bucketIamConfigurationRoundTripsThroughGrpcCreate() {
        RecordingObserver<Bucket> created = new RecordingObserver<>();
        controller.createBucket(CreateBucketRequest.newBuilder()
                .setParent("projects/_")
                .setBucketId("grpc-iam-config")
                .setBucket(Bucket.newBuilder().setProject("projects/test-project")
                        .setIamConfig(Bucket.IamConfig.newBuilder()
                                .setUniformBucketLevelAccess(Bucket.IamConfig.UniformBucketLevelAccess.newBuilder()
                                        .setEnabled(true)
                                        .setLockTime(Timestamp.newBuilder().setSeconds(4_102_444_800L)))
                                .setPublicAccessPrevention("enforced")))
                .build(), created);

        assertNull(created.error);
        assertTrue(created.single().getIamConfig().getUniformBucketLevelAccess().getEnabled());
        assertTrue(created.single().getIamConfig().getUniformBucketLevelAccess().hasLockTime());
        assertNotEquals(4_102_444_800L, created.single().getIamConfig()
                .getUniformBucketLevelAccess().getLockTime().getSeconds());
        assertEquals("enforced", service.getBucket("grpc-iam-config")
                .getIamConfiguration().get("publicAccessPrevention"));
    }

    @Test
    void invalidPublicAccessPreventionIsRejectedThroughGrpc() {
        RecordingObserver<Bucket> created = new RecordingObserver<>();
        controller.createBucket(CreateBucketRequest.newBuilder()
                .setParent("projects/_")
                .setBucketId("grpc-invalid-pap")
                .setBucket(Bucket.newBuilder().setProject("projects/test-project")
                        .setIamConfig(Bucket.IamConfig.newBuilder()
                                .setPublicAccessPrevention("invalid")))
                .build(), created);

        assertEquals(Status.Code.INVALID_ARGUMENT,
                Status.fromThrowable(created.error).getCode());

        service.createBucket("grpc-invalid-pap-update", "test-project", BASE_URL, Map.of());
        RecordingObserver<Bucket> updated = new RecordingObserver<>();
        controller.updateBucket(UpdateBucketRequest.newBuilder()
                .setBucket(Bucket.newBuilder()
                        .setName(GcsGrpcMapper.bucketName("grpc-invalid-pap-update"))
                        .setIamConfig(Bucket.IamConfig.newBuilder()
                                .setPublicAccessPrevention("invalid")))
                .setUpdateMask(FieldMask.newBuilder()
                        .addPaths("iam_config.public_access_prevention"))
                .build(), updated);

        assertEquals(Status.Code.INVALID_ARGUMENT,
                Status.fromThrowable(updated.error).getCode());
    }

    @Test
    void nestedBucketIamConfigurationUpdatesHonorFieldMask() {
        String bucketName = "grpc-iam-config-update";
        service.createBucket(bucketName, "test-project", BASE_URL, Map.of(
                "iamConfiguration", Map.of(
                        "uniformBucketLevelAccess", Map.of(
                                "enabled", true,
                                "lockedTime", "2027-01-15T08:00:00Z"),
                        "publicAccessPrevention", "enforced")));
        String name = GcsGrpcMapper.bucketName(bucketName);
        long originalLockTime = GcsGrpcMapper.toProto(service.getBucket(bucketName))
                .getIamConfig().getUniformBucketLevelAccess().getLockTime().getSeconds();

        RecordingObserver<Bucket> publicAccessUpdate = new RecordingObserver<>();
        controller.updateBucket(UpdateBucketRequest.newBuilder()
                .setBucket(Bucket.newBuilder()
                        .setName(name)
                        .setIamConfig(Bucket.IamConfig.newBuilder()
                                .setPublicAccessPrevention("inherited")))
                .setUpdateMask(FieldMask.newBuilder()
                        .addPaths("iam_config.public_access_prevention"))
                .build(), publicAccessUpdate);

        assertNull(publicAccessUpdate.error);
        assertTrue(publicAccessUpdate.single().getIamConfig()
                .getUniformBucketLevelAccess().getEnabled());
        assertTrue(publicAccessUpdate.single().getIamConfig()
                .getUniformBucketLevelAccess().hasLockTime());

        RecordingObserver<Bucket> lockTimeUpdate = new RecordingObserver<>();
        controller.updateBucket(UpdateBucketRequest.newBuilder()
                .setBucket(Bucket.newBuilder()
                        .setName(name)
                        .setIamConfig(Bucket.IamConfig.newBuilder()
                                .setUniformBucketLevelAccess(
                                        Bucket.IamConfig.UniformBucketLevelAccess.newBuilder()
                                                .setLockTime(Timestamp.newBuilder()
                                                        .setSeconds(1_900_000_000)))))
                .setUpdateMask(FieldMask.newBuilder()
                        .addPaths("iam_config.uniform_bucket_level_access.lock_time"))
                .build(), lockTimeUpdate);

        assertNull(lockTimeUpdate.error);
        assertTrue(lockTimeUpdate.single().getIamConfig()
                .getUniformBucketLevelAccess().getEnabled());
        assertEquals("inherited", lockTimeUpdate.single().getIamConfig()
                .getPublicAccessPrevention());
        assertEquals(originalLockTime, lockTimeUpdate.single().getIamConfig()
                .getUniformBucketLevelAccess().getLockTime().getSeconds());

        RecordingObserver<Bucket> enabledUpdate = new RecordingObserver<>();
        controller.updateBucket(UpdateBucketRequest.newBuilder()
                .setBucket(Bucket.newBuilder()
                        .setName(name)
                        .setIamConfig(Bucket.IamConfig.newBuilder()
                                .setUniformBucketLevelAccess(
                                        Bucket.IamConfig.UniformBucketLevelAccess.newBuilder()
                                                .setEnabled(false))))
                .setUpdateMask(FieldMask.newBuilder()
                        .addPaths("iam_config.uniform_bucket_level_access.enabled"))
                .build(), enabledUpdate);

        assertNull(enabledUpdate.error);
        assertFalse(enabledUpdate.single().getIamConfig()
                .getUniformBucketLevelAccess().getEnabled());
        assertFalse(enabledUpdate.single().getIamConfig()
                .getUniformBucketLevelAccess().hasLockTime());
        assertEquals("inherited", enabledUpdate.single().getIamConfig()
                .getPublicAccessPrevention());

        RecordingObserver<Bucket> clearLockTime = new RecordingObserver<>();
        controller.updateBucket(UpdateBucketRequest.newBuilder()
                .setBucket(Bucket.newBuilder()
                        .setName(name)
                        .setIamConfig(Bucket.IamConfig.newBuilder()
                                .setUniformBucketLevelAccess(
                                        Bucket.IamConfig.UniformBucketLevelAccess.newBuilder())))
                .setUpdateMask(FieldMask.newBuilder()
                        .addPaths("iam_config.uniform_bucket_level_access.lock_time"))
                .build(), clearLockTime);

        assertNull(clearLockTime.error);
        assertFalse(clearLockTime.single().getIamConfig()
                .getUniformBucketLevelAccess().getEnabled());
        assertFalse(clearLockTime.single().getIamConfig()
                .getUniformBucketLevelAccess().hasLockTime());

        RecordingObserver<Bucket> clearPublicAccess = new RecordingObserver<>();
        controller.updateBucket(UpdateBucketRequest.newBuilder()
                .setBucket(Bucket.newBuilder()
                        .setName(name)
                        .setIamConfig(Bucket.IamConfig.newBuilder()))
                .setUpdateMask(FieldMask.newBuilder()
                        .addPaths("iam_config.public_access_prevention"))
                .build(), clearPublicAccess);

        assertNull(clearPublicAccess.error);
        assertEquals("", clearPublicAccess.single().getIamConfig()
                .getPublicAccessPrevention());
        assertEquals(Map.of(
                "uniformBucketLevelAccess", Map.of("enabled", false),
                "bucketPolicyOnly", Map.of("enabled", false)),
                service.getBucket(bucketName).getIamConfiguration());
    }

    @Test
    void iamConfigurationMessageMaskMergesIntoStoredMessage() {
        assertMessageMaskDisablesUniformAccessWithoutClearingSiblingFields(
                "grpc-iam-parent-mask", "iam_config");
    }

    @Test
    void uniformAccessMessageMaskMergesIntoStoredMessage() {
        assertMessageMaskDisablesUniformAccessWithoutClearingSiblingFields(
                "grpc-ubla-parent-mask", "iam_config.uniform_bucket_level_access");
    }

    @Test
    void wildcardMaskClearsOmittedIamConfiguration() {
        String bucketName = "grpc-iam-wildcard-mask";
        service.createBucket(bucketName, "test-project", BASE_URL, Map.of(
                "iamConfiguration", Map.of(
                        "uniformBucketLevelAccess", Map.of("enabled", true),
                        "publicAccessPrevention", "enforced")));

        RecordingObserver<Bucket> updated = new RecordingObserver<>();
        controller.updateBucket(UpdateBucketRequest.newBuilder()
                .setBucket(Bucket.newBuilder()
                        .setName(GcsGrpcMapper.bucketName(bucketName)))
                .setUpdateMask(FieldMask.newBuilder().addPaths("*"))
                .build(), updated);

        assertNull(updated.error);
        assertFalse(updated.single().hasIamConfig());
        assertEquals(Map.of(), service.getBucket(bucketName).getIamConfiguration());
    }

    private void assertMessageMaskDisablesUniformAccessWithoutClearingSiblingFields(
            String bucketName, String mask) {
        service.createBucket(bucketName, "test-project", BASE_URL, Map.of(
                "iamConfiguration", Map.of(
                        "uniformBucketLevelAccess", Map.of("enabled", true),
                        "publicAccessPrevention", "enforced")));

        RecordingObserver<Bucket> updated = new RecordingObserver<>();
        controller.updateBucket(UpdateBucketRequest.newBuilder()
                .setBucket(Bucket.newBuilder()
                        .setName(GcsGrpcMapper.bucketName(bucketName))
                        .setIamConfig(Bucket.IamConfig.newBuilder()
                                .setUniformBucketLevelAccess(
                                        Bucket.IamConfig.UniformBucketLevelAccess.newBuilder()
                                                .setEnabled(false))))
                .setUpdateMask(FieldMask.newBuilder().addPaths(mask))
                .build(), updated);

        assertNull(updated.error);
        assertFalse(updated.single().getIamConfig()
                .getUniformBucketLevelAccess().getEnabled());
        assertFalse(updated.single().getIamConfig()
                .getUniformBucketLevelAccess().hasLockTime());
        assertEquals("enforced", updated.single().getIamConfig()
                .getPublicAccessPrevention());
    }

    @Test
    void everyBucketResponseCarriesBucketIdAndProjectNumber() {
        RecordingObserver<Bucket> created = new RecordingObserver<>();
        controller.createBucket(CreateBucketRequest.newBuilder()
                .setParent("projects/_")
                .setBucketId("bucket-id-bucket")
                .setBucket(Bucket.newBuilder().setProject("projects/test-project"))
                .build(), created);
        assertNull(created.error);
        String projectName = "projects/" + ProjectNumbers.of("test-project");
        assertEquals("bucket-id-bucket", created.single().getBucketId());
        assertEquals(projectName, created.single().getProject());
        assertEquals("test-project", service.getBucket("bucket-id-bucket").getProjectId());

        RecordingObserver<Bucket> fetched = new RecordingObserver<>();
        controller.getBucket(GetBucketRequest.newBuilder()
                .setName("projects/_/buckets/bucket-id-bucket")
                .build(), fetched);
        assertNull(fetched.error);
        assertEquals("bucket-id-bucket", fetched.single().getBucketId());
        assertEquals(projectName, fetched.single().getProject());

        RecordingObserver<ListBucketsResponse> listed = new RecordingObserver<>();
        controller.listBuckets(ListBucketsRequest.newBuilder()
                .setParent("projects/test-project")
                .build(), listed);
        assertNull(listed.error);
        assertEquals(List.of("bucket-id-bucket"),
                listed.single().getBucketsList().stream().map(Bucket::getBucketId).toList());
        assertEquals(List.of(projectName),
                listed.single().getBucketsList().stream().map(Bucket::getProject).toList());

        RecordingObserver<Bucket> updated = new RecordingObserver<>();
        controller.updateBucket(UpdateBucketRequest.newBuilder()
                .setBucket(created.single().toBuilder().putLabels("updated", "true"))
                .setUpdateMask(FieldMask.newBuilder().addPaths("labels.updated"))
                .build(), updated);
        assertNull(updated.error);
        assertEquals("bucket-id-bucket", updated.single().getBucketId());
        assertEquals(projectName, updated.single().getProject());
    }

    @Test
    void projectNumbersAreDistinctPerProjectAndResolveListings() {
        for (String project : List.of("project-one", "project-two")) {
            RecordingObserver<Bucket> created = new RecordingObserver<>();
            controller.createBucket(CreateBucketRequest.newBuilder().setParent("projects/_")
                    .setBucketId(project + "-bucket")
                    .setBucket(Bucket.newBuilder().setProject("projects/" + project)).build(), created);
            assertNull(created.error);
            assertEquals("projects/" + ProjectNumbers.of(project), created.single().getProject());
            assertEquals(project, service.getBucket(project + "-bucket").getProjectId());
        }
        for (String project : List.of("project-one", "project-two")) {
            for (String parent : List.of("projects/" + project, "projects/" + ProjectNumbers.of(project))) {
                RecordingObserver<ListBucketsResponse> listed = new RecordingObserver<>();
                controller.listBuckets(ListBucketsRequest.newBuilder().setParent(parent).build(), listed);
                assertNull(listed.error);
                assertEquals(List.of(project + "-bucket"), listed.single().getBucketsList().stream()
                        .map(Bucket::getBucketId).toList());
            }
        }
    }

    @Test
    void bucketResponsesCarryLocationTypeAndCustomPlacement() {
        Map<String, String> expected = Map.of(
                "NAM4", "dual-region",
                "US", "multi-region",
                "us-central1", "region");
        for (Map.Entry<String, String> entry : expected.entrySet()) {
            String bucket = "loc-" + entry.getKey().toLowerCase();
            RecordingObserver<Bucket> created = new RecordingObserver<>();
            controller.createBucket(CreateBucketRequest.newBuilder().setParent("projects/_")
                    .setBucketId(bucket)
                    .setBucket(Bucket.newBuilder().setProject("projects/test-project")
                            .setLocation(entry.getKey()))
                    .build(), created);
            assertNull(created.error);
            assertEquals(entry.getValue(), created.single().getLocationType());
        }

        RecordingObserver<Bucket> custom = new RecordingObserver<>();
        controller.createBucket(CreateBucketRequest.newBuilder().setParent("projects/_")
                .setBucketId("loc-custom-dual")
                .setBucket(Bucket.newBuilder().setProject("projects/test-project").setLocation("US")
                        .setCustomPlacementConfig(Bucket.CustomPlacementConfig.newBuilder()
                                .addDataLocations("US-EAST1").addDataLocations("US-WEST1")))
                .build(), custom);
        assertNull(custom.error);
        assertEquals("dual-region", custom.single().getLocationType());

        RecordingObserver<Bucket> fetched = new RecordingObserver<>();
        controller.getBucket(GetBucketRequest.newBuilder()
                .setName("projects/_/buckets/loc-custom-dual").build(), fetched);
        assertNull(fetched.error);
        assertEquals("dual-region", fetched.single().getLocationType());
        assertEquals(List.of("US-EAST1", "US-WEST1"),
                fetched.single().getCustomPlacementConfig().getDataLocationsList());

        RecordingObserver<ListBucketsResponse> listed = new RecordingObserver<>();
        controller.listBuckets(ListBucketsRequest.newBuilder().setParent("projects/test-project")
                .setPrefix("loc-").build(), listed);
        assertNull(listed.error);
        assertEquals(Map.of("loc-custom-dual", "dual-region", "loc-nam4", "dual-region",
                        "loc-us", "multi-region", "loc-us-central1", "region"),
                listed.single().getBucketsList().stream().collect(Collectors.toMap(
                        Bucket::getBucketId, Bucket::getLocationType)));
    }

    @Test
    void listBucketsRequiresParent() {
        createBucket("list-parent-bucket");

        RecordingObserver<ListBucketsResponse> listed = new RecordingObserver<>();
        controller.listBuckets(ListBucketsRequest.newBuilder().build(), listed);

        assertEquals(Status.Code.INVALID_ARGUMENT, Status.fromThrowable(listed.error).getCode());
    }

    @Test
    void classicWriteAndRangeReadShareServiceState() {
        createBucket("classic-bucket");
        byte[] payload = "hello grpc storage".getBytes(StandardCharsets.UTF_8);
        com.google.storage.v2.Object object = object("classic-bucket", "path/object.txt");

        RecordingObserver<WriteObjectResponse> writeResponse = new RecordingObserver<>();
        StreamObserver<WriteObjectRequest> requestObserver = controller.writeObject(writeResponse);
        requestObserver.onNext(WriteObjectRequest.newBuilder()
                .setWriteObjectSpec(WriteObjectSpec.newBuilder()
                        .setResource(object).setObjectSize(payload.length))
                .setWriteOffset(0)
                .setChecksummedData(data(payload))
                .setFinishWrite(true)
                .build());
        requestObserver.onCompleted();

        assertNull(writeResponse.error);
        assertEquals(payload.length, writeResponse.single().getResource().getSize());
        assertArrayEquals(payload, service.getObjectData("classic-bucket", "path/object.txt"));

        RecordingObserver<ReadObjectResponse> readResponse = new RecordingObserver<>();
        controller.readObject(ReadObjectRequest.newBuilder()
                .setBucket("projects/_/buckets/classic-bucket")
                .setObject("path/object.txt")
                .setReadOffset(6)
                .setReadLimit(4)
                .build(), readResponse);

        assertNull(readResponse.error);
        assertEquals(6, readResponse.values.getFirst().getContentRange().getStart());
        assertArrayEquals("grpc".getBytes(StandardCharsets.UTF_8), concatenate(readResponse.values));
    }

    @Test
    void resumableWriteAcceptsRetryOverlapAndRetainsFinalStatus() {
        createBucket("resumable-bucket");
        byte[] first = "hello ".getBytes(StandardCharsets.UTF_8);
        byte[] overlap = "lo world".getBytes(StandardCharsets.UTF_8);

        RecordingObserver<StartResumableWriteResponse> started = new RecordingObserver<>();
        controller.startResumableWrite(StartResumableWriteRequest.newBuilder()
                .setWriteObjectSpec(WriteObjectSpec.newBuilder()
                        .setResource(object("resumable-bucket", "object"))
                        .setObjectSize(11))
                .build(), started);
        String uploadId = started.single().getUploadId();

        RecordingObserver<WriteObjectResponse> firstResponse = new RecordingObserver<>();
        StreamObserver<WriteObjectRequest> firstStream = controller.writeObject(firstResponse);
        firstStream.onNext(WriteObjectRequest.newBuilder().setUploadId(uploadId)
                .setWriteOffset(0).setChecksummedData(data(first)).build());
        firstStream.onCompleted();
        assertEquals(6, firstResponse.single().getPersistedSize());

        RecordingObserver<WriteObjectResponse> finalResponse = new RecordingObserver<>();
        StreamObserver<WriteObjectRequest> finalStream = controller.writeObject(finalResponse);
        finalStream.onNext(WriteObjectRequest.newBuilder().setUploadId(uploadId)
                .setWriteOffset(3).setChecksummedData(data(overlap)).setFinishWrite(true).build());

        assertNull(finalResponse.error);
        assertEquals(11, finalResponse.single().getResource().getSize());
        assertArrayEquals("hello world".getBytes(StandardCharsets.UTF_8),
                service.getObjectData("resumable-bucket", "object"));

        RecordingObserver<QueryWriteStatusResponse> status = new RecordingObserver<>();
        controller.queryWriteStatus(QueryWriteStatusRequest.newBuilder().setUploadId(uploadId).build(), status);
        assertEquals("object", status.single().getResource().getName());
    }

    @Test
    void cancelResumableWriteDropsTheSessionForLaterWritesAndStatusQueries() {
        createBucket("cancel-bucket");
        String uploadId = startResumableWrite("cancel-bucket", "object");
        RecordingObserver<WriteObjectResponse> firstResponse = new RecordingObserver<>();
        StreamObserver<WriteObjectRequest> firstStream = controller.writeObject(firstResponse);
        firstStream.onNext(WriteObjectRequest.newBuilder().setUploadId(uploadId)
                .setWriteOffset(0).setChecksummedData(data("partial".getBytes(StandardCharsets.UTF_8))).build());
        firstStream.onCompleted();
        assertNull(firstResponse.error);

        RecordingObserver<CancelResumableWriteResponse> cancelled = new RecordingObserver<>();
        controller.cancelResumableWrite(
                CancelResumableWriteRequest.newBuilder().setUploadId(uploadId).build(), cancelled);

        assertNull(cancelled.error);
        assertEquals(CancelResumableWriteResponse.getDefaultInstance(), cancelled.single());

        RecordingObserver<QueryWriteStatusResponse> status = new RecordingObserver<>();
        controller.queryWriteStatus(QueryWriteStatusRequest.newBuilder().setUploadId(uploadId).build(), status);
        assertEquals(Status.Code.NOT_FOUND, Status.fromThrowable(status.error).getCode());

        RecordingObserver<WriteObjectResponse> lateResponse = new RecordingObserver<>();
        StreamObserver<WriteObjectRequest> lateStream = controller.writeObject(lateResponse);
        lateStream.onNext(WriteObjectRequest.newBuilder().setUploadId(uploadId)
                .setWriteOffset(7).setChecksummedData(data(" data".getBytes(StandardCharsets.UTF_8)))
                .setFinishWrite(true).build());
        assertEquals(Status.Code.NOT_FOUND, Status.fromThrowable(lateResponse.error).getCode());
        assertThrows(GcpException.class, () -> service.getObjectData("cancel-bucket", "object"));
    }

    @Test
    void closingAWriteStreamAfterItsUploadWasCancelledAnswersNotFound() {
        createBucket("cancel-open-bucket");
        String uploadId = startResumableWrite("cancel-open-bucket", "object");
        RecordingObserver<WriteObjectResponse> response = new RecordingObserver<>();
        StreamObserver<WriteObjectRequest> stream = controller.writeObject(response);
        stream.onNext(WriteObjectRequest.newBuilder().setUploadId(uploadId).setWriteOffset(0)
                .setChecksummedData(data("partial".getBytes(StandardCharsets.UTF_8))).build());
        assertNull(response.error);

        RecordingObserver<CancelResumableWriteResponse> cancelled = new RecordingObserver<>();
        controller.cancelResumableWrite(
                CancelResumableWriteRequest.newBuilder().setUploadId(uploadId).build(), cancelled);
        assertNull(cancelled.error);

        stream.onCompleted();

        assertEquals(Status.Code.NOT_FOUND, Status.fromThrowable(response.error).getCode());
        assertTrue(response.values.isEmpty());
    }

    @Test
    void closingABidiWriteStreamAfterItsUploadWasCancelledAnswersNotFound() {
        createBucket("cancel-open-bidi-bucket");
        String uploadId = startResumableWrite("cancel-open-bidi-bucket", "object");
        RecordingObserver<BidiWriteObjectResponse> response = new RecordingObserver<>();
        StreamObserver<BidiWriteObjectRequest> stream = controller.bidiWriteObject(response);
        stream.onNext(BidiWriteObjectRequest.newBuilder().setUploadId(uploadId).setWriteOffset(0)
                .setChecksummedData(data("partial".getBytes(StandardCharsets.UTF_8))).build());
        assertNull(response.error);

        RecordingObserver<CancelResumableWriteResponse> cancelled = new RecordingObserver<>();
        controller.cancelResumableWrite(
                CancelResumableWriteRequest.newBuilder().setUploadId(uploadId).build(), cancelled);
        assertNull(cancelled.error);

        stream.onCompleted();

        assertEquals(Status.Code.NOT_FOUND, Status.fromThrowable(response.error).getCode());
        assertTrue(response.values.isEmpty());
    }

    @Test
    void closingAWriteStreamWhileACancelLandsAfterItsLookupAnswersNotFound() throws Exception {
        createBucket("cancel-race-bucket");
        String uploadId = startResumableWrite("cancel-race-bucket", "object");
        RecordingObserver<WriteObjectResponse> response = new RecordingObserver<>();
        StreamObserver<WriteObjectRequest> stream = controller.writeObject(response);
        stream.onNext(WriteObjectRequest.newBuilder().setUploadId(uploadId).setWriteOffset(0)
                .setChecksummedData(data("partial".getBytes(StandardCharsets.UTF_8))).build());
        assertNull(response.error);

        closeWhileACancelLands(uploadId, stream::onCompleted);

        assertEquals(Status.Code.NOT_FOUND, Status.fromThrowable(response.error).getCode());
        assertTrue(response.values.isEmpty());
    }

    @Test
    void closingABidiWriteStreamWhileACancelLandsAfterItsLookupAnswersNotFound() throws Exception {
        createBucket("cancel-race-bidi-bucket");
        String uploadId = startResumableWrite("cancel-race-bidi-bucket", "object");
        RecordingObserver<BidiWriteObjectResponse> response = new RecordingObserver<>();
        StreamObserver<BidiWriteObjectRequest> stream = controller.bidiWriteObject(response);
        stream.onNext(BidiWriteObjectRequest.newBuilder().setUploadId(uploadId).setWriteOffset(0)
                .setChecksummedData(data("partial".getBytes(StandardCharsets.UTF_8))).build());
        assertNull(response.error);

        closeWhileACancelLands(uploadId, stream::onCompleted);

        assertEquals(Status.Code.NOT_FOUND, Status.fromThrowable(response.error).getCode());
        assertTrue(response.values.isEmpty());
    }

    @Test
    void cancelResumableWriteOfAnUnknownUploadIsNotFound() {
        RecordingObserver<CancelResumableWriteResponse> cancelled = new RecordingObserver<>();
        controller.cancelResumableWrite(
                CancelResumableWriteRequest.newBuilder().setUploadId("does-not-exist").build(), cancelled);

        assertEquals(Status.Code.NOT_FOUND, Status.fromThrowable(cancelled.error).getCode());
    }

    @Test
    void cancelResumableWriteTwiceIsNotFound() {
        createBucket("cancel-twice-bucket");
        String uploadId = startResumableWrite("cancel-twice-bucket", "object");
        CancelResumableWriteRequest request = CancelResumableWriteRequest.newBuilder().setUploadId(uploadId).build();
        RecordingObserver<CancelResumableWriteResponse> first = new RecordingObserver<>();
        controller.cancelResumableWrite(request, first);
        assertNull(first.error);

        RecordingObserver<CancelResumableWriteResponse> second = new RecordingObserver<>();
        controller.cancelResumableWrite(request, second);

        assertEquals(Status.Code.NOT_FOUND, Status.fromThrowable(second.error).getCode());
    }

    @Test
    void cancelResumableWriteOfAFinishedUploadKeepsTheObject() {
        createBucket("cancel-finished-bucket");
        String uploadId = startResumableWrite("cancel-finished-bucket", "object");
        RecordingObserver<WriteObjectResponse> written = new RecordingObserver<>();
        StreamObserver<WriteObjectRequest> stream = controller.writeObject(written);
        stream.onNext(WriteObjectRequest.newBuilder().setUploadId(uploadId).setWriteOffset(0)
                .setChecksummedData(data("done".getBytes(StandardCharsets.UTF_8))).setFinishWrite(true).build());
        assertNull(written.error);

        RecordingObserver<CancelResumableWriteResponse> cancelled = new RecordingObserver<>();
        controller.cancelResumableWrite(
                CancelResumableWriteRequest.newBuilder().setUploadId(uploadId).build(), cancelled);

        assertNull(cancelled.error);
        assertArrayEquals("done".getBytes(StandardCharsets.UTF_8),
                service.getObjectData("cancel-finished-bucket", "object"));
        RecordingObserver<QueryWriteStatusResponse> status = new RecordingObserver<>();
        controller.queryWriteStatus(QueryWriteStatusRequest.newBuilder().setUploadId(uploadId).build(), status);
        assertEquals(Status.Code.NOT_FOUND, Status.fromThrowable(status.error).getCode());
    }

    @Test
    void bidiWriteSupportsStateLookupAndFinalization() {
        createBucket("bidi-bucket");
        byte[] payload = "bidi payload".getBytes(StandardCharsets.UTF_8);
        RecordingObserver<BidiWriteObjectResponse> responses = new RecordingObserver<>();
        StreamObserver<BidiWriteObjectRequest> stream = controller.bidiWriteObject(responses);

        stream.onNext(BidiWriteObjectRequest.newBuilder()
                .setWriteObjectSpec(WriteObjectSpec.newBuilder()
                        .setResource(object("bidi-bucket", "bidi-object")))
                .setWriteOffset(0)
                .setChecksummedData(data("bidi ".getBytes(StandardCharsets.UTF_8)))
                .setStateLookup(true)
                .build());
        stream.onNext(BidiWriteObjectRequest.newBuilder()
                .setWriteOffset(5)
                .setChecksummedData(data("payload".getBytes(StandardCharsets.UTF_8)))
                .setFinishWrite(true)
                .build());

        assertNull(responses.error);
        assertEquals(5, responses.values.getFirst().getPersistedSize());
        assertEquals("bidi-object", responses.values.getLast().getResource().getName());
        assertArrayEquals(payload, service.getObjectData("bidi-bucket", "bidi-object"));
    }

    @Test
    void listObjectsPaginatesObjectsAndPrefixesTogether() {
        createBucket("list-bucket");
        service.putObject("list-bucket", "a.txt", "text/plain", new byte[] {1}, BASE_URL);
        service.putObject("list-bucket", "dir/a.txt", "text/plain", new byte[] {2}, BASE_URL);
        service.putObject("list-bucket", "z.txt", "text/plain", new byte[] {3}, BASE_URL);

        RecordingObserver<ListObjectsResponse> first = new RecordingObserver<>();
        controller.listObjects(ListObjectsRequest.newBuilder()
                .setParent("projects/_/buckets/list-bucket")
                .setDelimiter("/").setPageSize(2).build(), first);

        assertEquals(List.of("a.txt"), first.single().getObjectsList().stream()
                .map(com.google.storage.v2.Object::getName).toList());
        assertEquals(List.of("dir/"), first.single().getPrefixesList());
        assertTrue(!first.single().getNextPageToken().isBlank());

        RecordingObserver<ListObjectsResponse> second = new RecordingObserver<>();
        controller.listObjects(ListObjectsRequest.newBuilder()
                .setParent("projects/_/buckets/list-bucket")
                .setDelimiter("/").setPageSize(2)
                .setPageToken(first.single().getNextPageToken()).build(), second);
        assertEquals("z.txt", second.single().getObjects(0).getName());
    }

    @Test
    void listObjectsAppliesAWhitespacePrefixLiterally() {
        createBucket("blank-prefix-bucket");
        service.putObject("blank-prefix-bucket", " spaced.txt", "text/plain", new byte[] {1}, BASE_URL);
        service.putObject("blank-prefix-bucket", "other.txt", "text/plain", new byte[] {2}, BASE_URL);

        for (boolean versions : new boolean[] {false, true}) {
            RecordingObserver<ListObjectsResponse> listed = new RecordingObserver<>();
            controller.listObjects(ListObjectsRequest.newBuilder()
                    .setParent("projects/_/buckets/blank-prefix-bucket")
                    .setPrefix(" ").setVersions(versions).build(), listed);

            assertNull(listed.error);
            assertEquals(List.of(" spaced.txt"), listed.single().getObjectsList().stream()
                    .map(com.google.storage.v2.Object::getName).toList(), "versions=" + versions);
        }
    }

    @Test
    void invalidChunkChecksumReturnsDataLoss() {
        createBucket("checksum-bucket");
        RecordingObserver<WriteObjectResponse> response = new RecordingObserver<>();
        StreamObserver<WriteObjectRequest> stream = controller.writeObject(response);
        stream.onNext(WriteObjectRequest.newBuilder()
                .setWriteObjectSpec(WriteObjectSpec.newBuilder()
                        .setResource(object("checksum-bucket", "bad")))
                .setChecksummedData(ChecksummedData.newBuilder()
                        .setContent(ByteString.copyFromUtf8("bad")).setCrc32C(1))
                .setFinishWrite(true).build());

        assertEquals(Status.Code.DATA_LOSS, Status.fromThrowable(response.error).getCode());
        assertEquals(0, service.streamingUploadCount());
    }

    @Test
    void abortedNonResumableWriteReleasesStreamingUpload() {
        createBucket("aborted-write-bucket");
        RecordingObserver<WriteObjectResponse> response = new RecordingObserver<>();
        StreamObserver<WriteObjectRequest> stream = controller.writeObject(response);

        stream.onNext(WriteObjectRequest.newBuilder()
                .setWriteObjectSpec(WriteObjectSpec.newBuilder()
                        .setResource(object("aborted-write-bucket", "object")))
                .setChecksummedData(data("partial".getBytes(StandardCharsets.UTF_8)))
                .build());
        assertEquals(1, service.streamingUploadCount());

        stream.onError(Status.CANCELLED.asRuntimeException());

        assertEquals(0, service.streamingUploadCount());
    }

    @Test
    void failedResumableFinalizationReleasesStreamingUpload() {
        createBucket("failed-resume-bucket");
        RecordingObserver<StartResumableWriteResponse> started = new RecordingObserver<>();
        controller.startResumableWrite(StartResumableWriteRequest.newBuilder()
                .setWriteObjectSpec(WriteObjectSpec.newBuilder()
                        .setResource(object("failed-resume-bucket", "object"))
                        .setObjectSize(1))
                .build(), started);
        String uploadId = started.single().getUploadId();

        RecordingObserver<WriteObjectResponse> response = new RecordingObserver<>();
        controller.writeObject(response).onNext(WriteObjectRequest.newBuilder()
                .setUploadId(uploadId)
                .setChecksummedData(data("too large".getBytes(StandardCharsets.UTF_8)))
                .setFinishWrite(true)
                .build());

        assertEquals(Status.Code.OUT_OF_RANGE, Status.fromThrowable(response.error).getCode());
        assertEquals(0, service.streamingUploadCount());
    }

    @Test
    void composeHonorsExplicitSourceGeneration() {
        service.createBucket("versioned-bucket", "test-project", BASE_URL,
                Map.of("versioning", Map.of("enabled", true)));
        long firstGeneration = Long.parseLong(service.putObject("versioned-bucket", "source", "text/plain",
                "first".getBytes(StandardCharsets.UTF_8), BASE_URL).getGeneration());
        service.putObject("versioned-bucket", "source", "text/plain",
                "second".getBytes(StandardCharsets.UTF_8), BASE_URL);

        RecordingObserver<com.google.storage.v2.Object> response = new RecordingObserver<>();
        controller.composeObject(ComposeObjectRequest.newBuilder()
                .setDestination(object("versioned-bucket", "composed"))
                .addSourceObjects(ComposeObjectRequest.SourceObject.newBuilder()
                        .setName("source").setGeneration(firstGeneration))
                .build(), response);

        assertNull(response.error);
        assertArrayEquals("first".getBytes(StandardCharsets.UTF_8),
                service.getObjectData("versioned-bucket", "composed"));
    }

    @Test
    void rewriteObjectCompletesTheServerSideCopy() {
        createBucket("grpc-rewrite-bucket");
        service.putObject("grpc-rewrite-bucket", "source.txt", "text/plain",
                "copied".getBytes(StandardCharsets.UTF_8), BASE_URL);

        RecordingObserver<RewriteResponse> response = new RecordingObserver<>();
        controller.rewriteObject(RewriteObjectRequest.newBuilder()
                .setSourceBucket("projects/_/buckets/grpc-rewrite-bucket")
                .setSourceObject("source.txt")
                .setDestinationBucket("projects/_/buckets/grpc-rewrite-bucket")
                .setDestinationName("copy.txt")
                .build(), response);

        assertNull(response.error);
        RewriteResponse rewritten = response.single();
        assertTrue(rewritten.getDone());
        assertEquals(6, rewritten.getTotalBytesRewritten());
        assertEquals(6, rewritten.getObjectSize());
        assertEquals("", rewritten.getRewriteToken());
        assertEquals("copy.txt", rewritten.getResource().getName());
        assertEquals("projects/_/buckets/grpc-rewrite-bucket", rewritten.getResource().getBucket());
        assertEquals("text/plain", rewritten.getResource().getContentType());
        assertArrayEquals("copied".getBytes(StandardCharsets.UTF_8),
                service.getObjectData("grpc-rewrite-bucket", "copy.txt"));
    }

    @Test
    void rewriteObjectLoopsOnTheTokenUntilTheCopyCompletes() {
        createBucket("grpc-rewrite-chunked-src");
        createBucket("grpc-rewrite-chunked-dst");
        byte[] payload = new byte[2 * 1024 * 1024];
        service.putObject("grpc-rewrite-chunked-src", "big", "application/octet-stream", payload, BASE_URL);

        RewriteObjectRequest first = RewriteObjectRequest.newBuilder()
                .setSourceBucket("projects/_/buckets/grpc-rewrite-chunked-src")
                .setSourceObject("big")
                .setDestinationBucket("projects/_/buckets/grpc-rewrite-chunked-dst")
                .setDestinationName("big")
                .setDestination(com.google.storage.v2.Object.newBuilder().setStorageClass("NEARLINE"))
                .setMaxBytesRewrittenPerCall(1024 * 1024)
                .build();

        RecordingObserver<RewriteResponse> partial = new RecordingObserver<>();
        controller.rewriteObject(first, partial);

        assertNull(partial.error);
        RewriteResponse inProgress = partial.single();
        assertFalse(inProgress.getDone());
        assertFalse(inProgress.getRewriteToken().isBlank());
        assertFalse(inProgress.hasResource());
        assertEquals(1024 * 1024, inProgress.getTotalBytesRewritten());
        assertEquals(2L * 1024 * 1024, inProgress.getObjectSize());
        assertThrows(io.floci.gcp.core.common.GcpException.class,
                () -> service.getObjectMeta("grpc-rewrite-chunked-dst", "big"));

        // Continuation calls may resend every field along with the token, and the service must
        // keep the first call's max_bytes_rewritten_per_call and destination class.
        RecordingObserver<RewriteResponse> completed = new RecordingObserver<>();
        controller.rewriteObject(first.toBuilder()
                .setRewriteToken(inProgress.getRewriteToken())
                .build(), completed);

        assertNull(completed.error);
        assertTrue(completed.single().getDone());
        assertEquals(2L * 1024 * 1024, completed.single().getTotalBytesRewritten());
        assertEquals("NEARLINE", completed.single().getResource().getStorageClass());
        assertEquals(payload.length,
                service.getObjectData("grpc-rewrite-chunked-dst", "big").length);
    }

    @Test
    void rewriteObjectHonorsSourceGenerationAndDestinationPreconditions() {
        service.createBucket("grpc-rewrite-versioned", "test-project", BASE_URL,
                Map.of("versioning", Map.of("enabled", true)));
        String firstGeneration = service.putObject("grpc-rewrite-versioned", "source", "text/plain",
                "first".getBytes(StandardCharsets.UTF_8), BASE_URL).getGeneration();
        service.putObject("grpc-rewrite-versioned", "source", "text/plain",
                "second".getBytes(StandardCharsets.UTF_8), BASE_URL);

        RecordingObserver<RewriteResponse> pinned = new RecordingObserver<>();
        controller.rewriteObject(RewriteObjectRequest.newBuilder()
                .setSourceBucket("projects/_/buckets/grpc-rewrite-versioned")
                .setSourceObject("source")
                .setSourceGeneration(Long.parseLong(firstGeneration))
                .setDestinationBucket("projects/_/buckets/grpc-rewrite-versioned")
                .setDestinationName("pinned")
                .build(), pinned);

        assertNull(pinned.error);
        assertArrayEquals("first".getBytes(StandardCharsets.UTF_8),
                service.getObjectData("grpc-rewrite-versioned", "pinned"));

        RecordingObserver<RewriteResponse> blocked = new RecordingObserver<>();
        controller.rewriteObject(RewriteObjectRequest.newBuilder()
                .setSourceBucket("projects/_/buckets/grpc-rewrite-versioned")
                .setSourceObject("source")
                .setDestinationBucket("projects/_/buckets/grpc-rewrite-versioned")
                .setDestinationName("blocked")
                .setIfGenerationMatch(999_999)
                .build(), blocked);

        assertEquals(Status.Code.FAILED_PRECONDITION, Status.fromThrowable(blocked.error).getCode());
        assertThrows(io.floci.gcp.core.common.GcpException.class,
                () -> service.getObjectMeta("grpc-rewrite-versioned", "blocked"));
    }

    @Test
    void rewriteObjectRejectsEmptyRequiredObjectNames() {
        createBucket("grpc-rewrite-names");
        service.putObject("grpc-rewrite-names", "source", "text/plain", new byte[] {1}, BASE_URL);

        RecordingObserver<RewriteResponse> missingDestination = new RecordingObserver<>();
        controller.rewriteObject(RewriteObjectRequest.newBuilder()
                .setSourceBucket("projects/_/buckets/grpc-rewrite-names")
                .setSourceObject("source")
                .setDestinationBucket("projects/_/buckets/grpc-rewrite-names")
                .setDestinationName("")
                .build(), missingDestination);

        Status destinationStatus = Status.fromThrowable(missingDestination.error);
        assertEquals(Status.Code.INVALID_ARGUMENT, destinationStatus.getCode());
        assertEquals("The `destination_name` field must be set to an object name.",
                destinationStatus.getDescription());
        assertTrue(service.listObjects("grpc-rewrite-names").stream()
                .noneMatch(meta -> meta.getName().isEmpty()));

        RecordingObserver<RewriteResponse> missingSource = new RecordingObserver<>();
        controller.rewriteObject(RewriteObjectRequest.newBuilder()
                .setSourceBucket("projects/_/buckets/grpc-rewrite-names")
                .setSourceObject("")
                .setDestinationBucket("projects/_/buckets/grpc-rewrite-names")
                .setDestinationName("copy")
                .build(), missingSource);

        Status sourceStatus = Status.fromThrowable(missingSource.error);
        assertEquals(Status.Code.INVALID_ARGUMENT, sourceStatus.getCode());
        assertEquals("You must specify an object name.", sourceStatus.getDescription());
    }

    @Test
    void objectUpdateMetadataKeyMaskMergesAndDeletesKeys() {
        createBucket("metadata-bucket");
        service.putObject("metadata-bucket", "object", "text/plain",
                new byte[] {1}, GcsCustomerEncryption.none(),
                Map.of("updated", "old", "removed", "old", "preserved", "old"), BASE_URL);
        RecordingObserver<com.google.storage.v2.Object> response = new RecordingObserver<>();

        controller.updateObject(UpdateObjectRequest.newBuilder()
                .setObject(object("metadata-bucket", "object").toBuilder()
                        .putMetadata("updated", "new")
                        .putMetadata("added", "new"))
                .setUpdateMask(FieldMask.newBuilder()
                        .addPaths("metadata.updated")
                        .addPaths("metadata.removed")
                        .addPaths("metadata.added"))
                .build(), response);

        assertNull(response.error);
        assertEquals(Map.of("updated", "new", "preserved", "old", "added", "new"),
                response.single().getMetadataMap());
        assertEquals(response.single().getMetadataMap(),
                service.getObjectMeta("metadata-bucket", "object").getMetadata());
    }

    @Test
    void objectUpdateMetadataMaskReplacesTheWholeMap() {
        createBucket("replace-metadata-bucket");
        service.putObject("replace-metadata-bucket", "object", "text/plain",
                new byte[] {1}, GcsCustomerEncryption.none(),
                Map.of("replaced", "old", "removed", "old"), BASE_URL);
        RecordingObserver<com.google.storage.v2.Object> response = new RecordingObserver<>();

        controller.updateObject(UpdateObjectRequest.newBuilder()
                .setObject(object("replace-metadata-bucket", "object").toBuilder()
                        .putMetadata("replacement", "new"))
                .setUpdateMask(FieldMask.newBuilder().addPaths("metadata"))
                .build(), response);

        assertNull(response.error);
        assertEquals(Map.of("replacement", "new"), response.single().getMetadataMap());
    }

    @Test
    void deleteNonEmptyBucketReturnsFailedPrecondition() {
        createBucket("non-empty-delete-bucket");
        service.putObject("non-empty-delete-bucket", "object", "text/plain", new byte[] {1}, BASE_URL);

        RecordingObserver<Empty> response = new RecordingObserver<>();
        controller.deleteBucket(DeleteBucketRequest.newBuilder()
                .setName("projects/_/buckets/non-empty-delete-bucket")
                .build(), response);

        assertEquals(Status.Code.FAILED_PRECONDITION, Status.fromThrowable(response.error).getCode());
        assertNotNull(service.getBucket("non-empty-delete-bucket"));
    }

    @Test
    void deletedBucketIsSoftDeletedOverGrpcToo() {
        createBucket("grpc-soft-deleted-bucket");
        String generation = service.getBucket("grpc-soft-deleted-bucket").getGeneration();

        RecordingObserver<Empty> response = new RecordingObserver<>();
        controller.deleteBucket(DeleteBucketRequest.newBuilder()
                .setName("projects/_/buckets/grpc-soft-deleted-bucket")
                .build(), response);

        assertNull(response.error);
        assertEquals(generation, service.restoreBucket("grpc-soft-deleted-bucket", generation).getGeneration());
    }

    @Test
    void deleteBucketReturnsFailedPreconditionWhenUploadWinsRace() throws Exception {
        CountDownLatch metadataWriteStarted = new CountDownLatch(1);
        CountDownLatch allowMetadataWrite = new CountDownLatch(1);
        service = new GcsService(new InMemoryStorage<>(),
                new BlockingFirstPutStorage<>(metadataWriteStarted, allowMetadataWrite),
                new InMemoryStorage<>(), new InMemoryStorage<>(), "test-project");
        controller = new GcsGrpcController(service, BASE_URL);
        createBucket("concurrent-delete-bucket");

        var executor = Executors.newFixedThreadPool(2);
        try {
            var upload = executor.submit(() -> service.putObject(
                    "concurrent-delete-bucket", "object", "text/plain", new byte[]{1}, BASE_URL));
            assertTrue(metadataWriteStarted.await(5, TimeUnit.SECONDS));

            RecordingObserver<Empty> response = new RecordingObserver<>();
            AtomicReference<Thread> deleter = new AtomicReference<>();
            var deletion = executor.submit(() -> {
                deleter.set(Thread.currentThread());
                controller.deleteBucket(DeleteBucketRequest.newBuilder()
                        .setName("projects/_/buckets/concurrent-delete-bucket")
                        .build(), response);
            });
            ThreadStates.awaitBlockedOrDone(deleter, deletion);
            assertFalse(deletion.isDone());

            allowMetadataWrite.countDown();
            upload.get(5, TimeUnit.SECONDS);
            deletion.get(5, TimeUnit.SECONDS);

            assertEquals(Status.Code.FAILED_PRECONDITION,
                    Status.fromThrowable(response.error).getCode());
            assertNotNull(service.getBucket("concurrent-delete-bucket"));
            assertArrayEquals(new byte[]{1}, service.getObjectData("concurrent-delete-bucket", "object"));
        } finally {
            allowMetadataWrite.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void deleteObjectInAVersionedBucketLeavesItNoncurrentRatherThanSoftDeleted() {
        service.createBucket("grpc-versioned-soft-delete", "test-project", BASE_URL, Map.of(
                "versioning", Map.of("enabled", true),
                "softDeletePolicy", Map.of("retentionDurationSeconds", "604800")));
        String generation = service.putObject("grpc-versioned-soft-delete", "object", "text/plain",
                new byte[] {1}, BASE_URL).getGeneration();

        RecordingObserver<Empty> response = new RecordingObserver<>();
        controller.deleteObject(DeleteObjectRequest.newBuilder()
                .setBucket("projects/_/buckets/grpc-versioned-soft-delete")
                .setObject("object")
                .build(), response);

        assertNull(response.error);
        assertTrue(service.listSoftDeletedObjects("grpc-versioned-soft-delete", null).isEmpty());
        assertEquals(List.of(generation), service.listObjectVersions("grpc-versioned-soft-delete", null)
                .stream().map(GcsObjectMeta::getGeneration).toList());
    }

    @Test
    void deleteBucketWithOnlySoftDeletedObjectsSucceeds() {
        service.createBucket("soft-deleted-delete-bucket", "test-project", BASE_URL,
                Map.of("softDeletePolicy", Map.of("retentionDurationSeconds", "604800")));
        service.putObject("soft-deleted-delete-bucket", "object", "text/plain", new byte[] {1}, BASE_URL);
        service.deleteObject("soft-deleted-delete-bucket", "object");

        RecordingObserver<Empty> response = new RecordingObserver<>();
        controller.deleteBucket(DeleteBucketRequest.newBuilder()
                .setName("projects/_/buckets/soft-deleted-delete-bucket")
                .build(), response);

        assertNull(response.error);
        assertEquals(1, response.values.size());
    }

    /**
     * cacheControl and customTime are part of the system metadata a REST write already
     * accepts. A gRPC-only client reads object metadata through GetObject and ListObjects,
     * so both have to carry them rather than reporting an empty field.
     */
    @Test
    void writeCarriesCacheControlAndCustomTimeThroughGetAndList() {
        createBucket("grpc-system-metadata-bucket");
        byte[] payload = "cached".getBytes(StandardCharsets.UTF_8);
        Timestamp customTime = timestamp("2026-01-15T10:30:00Z");

        RecordingObserver<WriteObjectResponse> written = new RecordingObserver<>();
        StreamObserver<WriteObjectRequest> stream = controller.writeObject(written);
        stream.onNext(WriteObjectRequest.newBuilder()
                .setWriteObjectSpec(WriteObjectSpec.newBuilder()
                        .setResource(object("grpc-system-metadata-bucket", "cached.txt").toBuilder()
                                .setCacheControl("public, max-age=3600")
                                .setCustomTime(customTime))
                        .setObjectSize(payload.length))
                .setWriteOffset(0)
                .setChecksummedData(data(payload))
                .setFinishWrite(true)
                .build());
        stream.onCompleted();

        assertNull(written.error);
        assertEquals("public, max-age=3600", written.single().getResource().getCacheControl());
        assertEquals(customTime, written.single().getResource().getCustomTime());

        RecordingObserver<com.google.storage.v2.Object> fetched = new RecordingObserver<>();
        controller.getObject(GetObjectRequest.newBuilder()
                .setBucket("projects/_/buckets/grpc-system-metadata-bucket")
                .setObject("cached.txt")
                .build(), fetched);
        assertNull(fetched.error);
        assertEquals("public, max-age=3600", fetched.single().getCacheControl());
        assertEquals(customTime, fetched.single().getCustomTime());

        RecordingObserver<ListObjectsResponse> listed = new RecordingObserver<>();
        controller.listObjects(ListObjectsRequest.newBuilder()
                .setParent("projects/_/buckets/grpc-system-metadata-bucket").build(), listed);
        assertNull(listed.error);
        assertEquals("public, max-age=3600", listed.single().getObjects(0).getCacheControl());
    }

    @Test
    void objectUpdateSetsCacheControlAndCustomTime() {
        createBucket("grpc-patch-metadata-bucket");
        service.putObject("grpc-patch-metadata-bucket", "object", "text/plain",
                new byte[] {1}, BASE_URL);
        Timestamp customTime = timestamp("2026-06-20T08:00:00Z");

        RecordingObserver<com.google.storage.v2.Object> response = new RecordingObserver<>();
        controller.updateObject(UpdateObjectRequest.newBuilder()
                .setObject(object("grpc-patch-metadata-bucket", "object").toBuilder()
                        .setCacheControl("no-store")
                        .setCustomTime(customTime))
                .setUpdateMask(FieldMask.newBuilder().addPaths("cache_control").addPaths("custom_time"))
                .build(), response);

        assertNull(response.error);
        assertEquals("no-store", response.single().getCacheControl());
        assertEquals(customTime, response.single().getCustomTime());
        assertEquals("no-store",
                service.getObjectMeta("grpc-patch-metadata-bucket", "object").getCacheControl());
    }

    /**
     * GCS never removes a custom time. Naming custom_time in an explicit mask without a value
     * leaves the existing value in place.
     */
    @Test
    void objectUpdateWithAnUnsetCustomTimeKeepsTheValue() {
        createBucket("grpc-keep-custom-time-bucket");
        service.putObject("grpc-keep-custom-time-bucket", "object", "text/plain",
                new byte[] {1}, BASE_URL);
        Timestamp customTime = timestamp("2026-06-20T08:00:00Z");
        updateObject("grpc-keep-custom-time-bucket",
                object("grpc-keep-custom-time-bucket", "object").toBuilder().setCustomTime(customTime),
                "custom_time");

        RecordingObserver<com.google.storage.v2.Object> masked = updateObject("grpc-keep-custom-time-bucket",
                object("grpc-keep-custom-time-bucket", "object").toBuilder(), "custom_time");
        assertNull(masked.error);
        assertEquals(customTime, masked.single().getCustomTime());
    }

    /** A "*" mask is the JSON API's objects.update: a full replace of the writable fields. */
    @Test
    void objectUpdateWithTheWildcardMaskReplacesLikeJsonUpdate() {
        createBucket("grpc-star-replace-bucket");
        service.putObject("grpc-star-replace-bucket", "object", "text/plain",
                new byte[] {1}, GcsCustomerEncryption.none(), Map.of("env", "dev"), BASE_URL);
        updateObject("grpc-star-replace-bucket",
                object("grpc-star-replace-bucket", "object").toBuilder()
                        .setContentDisposition("attachment")
                        .setContentEncoding("identity")
                        .setContentLanguage("en")
                        .setCacheControl("no-cache")
                        .setTemporaryHold(true)
                        .setEventBasedHold(true),
                "content_disposition", "content_encoding", "content_language", "cache_control",
                "temporary_hold", "event_based_hold");

        RecordingObserver<com.google.storage.v2.Object> star = updateObject("grpc-star-replace-bucket",
                com.google.storage.v2.Object.newBuilder()
                        .setBucket("projects/_/buckets/grpc-star-replace-bucket")
                        .setName("object")
                        .setContentLanguage("fr"),
                "*");

        assertNull(star.error);
        assertEquals("fr", star.single().getContentLanguage());
        GcsObjectMeta stored = service.getObjectMeta("grpc-star-replace-bucket", "object");
        assertNull(stored.getContentType());
        assertNull(stored.getContentDisposition());
        assertNull(stored.getContentEncoding());
        assertNull(stored.getCacheControl());
        assertNull(stored.getMetadata());
        assertEquals(Boolean.TRUE, stored.getTemporaryHold());
        assertEquals(Boolean.TRUE, stored.getEventBasedHold());
    }

    @Test
    void objectUpdateWithTheWildcardMaskMustRestateAnExistingCustomTime() {
        createBucket("grpc-star-custom-time-bucket");
        service.putObject("grpc-star-custom-time-bucket", "object", "text/plain",
                new byte[] {1}, BASE_URL);
        Timestamp customTime = timestamp("2026-06-20T08:00:00Z");
        String metageneration = String.valueOf(updateObject("grpc-star-custom-time-bucket",
                object("grpc-star-custom-time-bucket", "object").toBuilder()
                        .setCustomTime(customTime).setCacheControl("no-cache"),
                "custom_time", "cache_control").single().getMetageneration());

        RecordingObserver<com.google.storage.v2.Object> missing = updateObject("grpc-star-custom-time-bucket",
                object("grpc-star-custom-time-bucket", "object").toBuilder().setCacheControl("max-age=1"), "*");

        assertEquals(Status.Code.INVALID_ARGUMENT, Status.fromThrowable(missing.error).getCode());
        GcsObjectMeta stored = service.getObjectMeta("grpc-star-custom-time-bucket", "object");
        assertEquals(metageneration, stored.getMetageneration());
        assertEquals("no-cache", stored.getCacheControl());
        assertEquals("text/plain", stored.getContentType());

        RecordingObserver<com.google.storage.v2.Object> restated = updateObject("grpc-star-custom-time-bucket",
                object("grpc-star-custom-time-bucket", "object").toBuilder()
                        .setCustomTime(customTime).setCacheControl("max-age=1"), "*");
        assertNull(restated.error);
        assertEquals("max-age=1", restated.single().getCacheControl());
        assertEquals(customTime, restated.single().getCustomTime());
    }

    @Test
    void objectUpdateWithAnExplicitMaskStillPatchesOnlyItsPaths() {
        createBucket("grpc-explicit-mask-bucket");
        service.putObject("grpc-explicit-mask-bucket", "object", "text/plain",
                new byte[] {1}, GcsCustomerEncryption.none(), Map.of("env", "dev"), BASE_URL);
        updateObject("grpc-explicit-mask-bucket",
                object("grpc-explicit-mask-bucket", "object").toBuilder()
                        .setCustomTime(timestamp("2026-06-20T08:00:00Z")).setTemporaryHold(true),
                "custom_time", "temporary_hold");

        RecordingObserver<com.google.storage.v2.Object> response = updateObject("grpc-explicit-mask-bucket",
                com.google.storage.v2.Object.newBuilder()
                        .setBucket("projects/_/buckets/grpc-explicit-mask-bucket")
                        .setName("object")
                        .setCacheControl("no-store"),
                "cache_control");

        assertNull(response.error);
        GcsObjectMeta stored = service.getObjectMeta("grpc-explicit-mask-bucket", "object");
        assertEquals("no-store", stored.getCacheControl());
        assertEquals("text/plain", stored.getContentType());
        assertEquals(Map.of("env", "dev"), stored.getMetadata());
        assertEquals(Boolean.TRUE, stored.getTemporaryHold());
        assertNotNull(stored.getCustomTime());
    }

    @Test
    void objectUpdateRejectsADecreasedCustomTime() {
        createBucket("grpc-decrease-custom-time-bucket");
        service.putObject("grpc-decrease-custom-time-bucket", "object", "text/plain",
                new byte[] {1}, BASE_URL);
        updateObject("grpc-decrease-custom-time-bucket",
                object("grpc-decrease-custom-time-bucket", "object").toBuilder()
                        .setCustomTime(timestamp("2027-01-01T00:00:00Z")),
                "custom_time");

        RecordingObserver<com.google.storage.v2.Object> response = updateObject("grpc-decrease-custom-time-bucket",
                object("grpc-decrease-custom-time-bucket", "object").toBuilder()
                        .setCustomTime(timestamp("2025-01-01T00:00:00Z")),
                "custom_time");

        Status status = Status.fromThrowable(response.error);
        assertEquals(Status.Code.INVALID_ARGUMENT, status.getCode());
        assertEquals("""
                Custom time cannot be decreased. Previously: 2027-01-01T00:00:00+00:00. \
                Attempting to set: 2025-01-01T00:00:00+00:00.""", status.getDescription());
    }

    /**
     * GCS keeps custom_time as int64 nanoseconds. A seconds value it cannot multiply is rejected
     * as "too large" (INVALID_ARGUMENT on write, INTERNAL on update), a Timestamp that breaks the
     * protobuf rules is an internal error, and values inside the range saturate at the limits.
     */
    @Test
    void malformedCustomTimeIsRejectedOrSaturatedLikeGcs() {
        createBucket("grpc-custom-time-range-bucket");
        String tooLarge = "Invalid timestamp - too large to convert to nanoseconds.";
        String internal = "We encountered an internal error. Please try again.";

        Status tooLargeWrite = Status.fromThrowable(writeWithCustomTime("too-large", 9_223_372_037L, 0).error);
        assertEquals(Status.Code.INVALID_ARGUMENT, tooLargeWrite.getCode());
        assertEquals(tooLarge, tooLargeWrite.getDescription());

        Status badNanos = Status.fromThrowable(writeWithCustomTime("bad-nanos", 0, 1_000_000_000).error);
        assertEquals(Status.Code.INTERNAL, badNanos.getCode());
        assertEquals(internal, badNanos.getDescription());

        Status beforeYearOne = Status.fromThrowable(writeWithCustomTime("year-zero", -62_135_596_801L, 0).error);
        assertEquals(Status.Code.INTERNAL, beforeYearOne.getCode());
        assertEquals(internal, beforeYearOne.getDescription());

        RecordingObserver<WriteObjectResponse> saturatedHigh = writeWithCustomTime("high", 9_223_372_036L, 999_999_999);
        assertNull(saturatedHigh.error);
        assertEquals(timestamp("2262-04-11T23:47:16.854775807Z"), saturatedHigh.single().getResource().getCustomTime());

        RecordingObserver<WriteObjectResponse> saturatedLow = writeWithCustomTime("low", -62_135_596_800L, 0);
        assertNull(saturatedLow.error);
        assertEquals(timestamp("1677-09-21T00:12:43.145224192Z"), saturatedLow.single().getResource().getCustomTime());

        RecordingObserver<com.google.storage.v2.Object> tooLargeUpdate = updateObject("grpc-custom-time-range-bucket",
                object("grpc-custom-time-range-bucket", "low").toBuilder()
                        .setCustomTime(Timestamp.newBuilder().setSeconds(9_223_372_037L)),
                "custom_time");
        Status updateStatus = Status.fromThrowable(tooLargeUpdate.error);
        assertEquals(Status.Code.INTERNAL, updateStatus.getCode());
        assertEquals(tooLarge, updateStatus.getDescription());
        assertEquals("1677-09-21T00:12:43.145224192Z",
                service.getObjectMeta("grpc-custom-time-range-bucket", "low").getCustomTime());
    }

    private RecordingObserver<WriteObjectResponse> writeWithCustomTime(String name, long seconds, int nanos) {
        byte[] payload = {1};
        RecordingObserver<WriteObjectResponse> written = new RecordingObserver<>();
        StreamObserver<WriteObjectRequest> stream = controller.writeObject(written);
        stream.onNext(WriteObjectRequest.newBuilder()
                .setWriteObjectSpec(WriteObjectSpec.newBuilder()
                        .setResource(object("grpc-custom-time-range-bucket", name).toBuilder()
                                .setCustomTime(Timestamp.newBuilder().setSeconds(seconds).setNanos(nanos)))
                        .setObjectSize(payload.length))
                .setWriteOffset(0)
                .setChecksummedData(data(payload))
                .setFinishWrite(true)
                .build());
        stream.onCompleted();
        return written;
    }

    /** An empty cache_control under the mask unsets the field, so REST omits it afterwards. */
    @Test
    void objectUpdateWithAnEmptyCacheControlUnsetsIt() {
        createBucket("grpc-clear-cache-control-bucket");
        service.putObject("grpc-clear-cache-control-bucket", "object", "text/plain",
                new byte[] {1}, BASE_URL);
        updateObject("grpc-clear-cache-control-bucket",
                object("grpc-clear-cache-control-bucket", "object").toBuilder().setCacheControl("no-store"),
                "cache_control");

        RecordingObserver<com.google.storage.v2.Object> response = updateObject("grpc-clear-cache-control-bucket",
                object("grpc-clear-cache-control-bucket", "object").toBuilder(), "cache_control");

        assertNull(response.error);
        assertEquals("", response.single().getCacheControl());
        assertNull(service.getObjectMeta("grpc-clear-cache-control-bucket", "object").getCacheControl());
    }

    private RecordingObserver<com.google.storage.v2.Object> updateObject(String bucket,
            com.google.storage.v2.Object.Builder object, String... mask) {
        RecordingObserver<com.google.storage.v2.Object> response = new RecordingObserver<>();
        controller.updateObject(UpdateObjectRequest.newBuilder()
                .setObject(object)
                .setUpdateMask(FieldMask.newBuilder().addAllPaths(List.of(mask)))
                .build(), response);
        return response;
    }

    private void createBucket(String name) {
        service.createBucket(name, "test-project", BASE_URL, Map.of());
    }

    // Holding the session's monitor parks the close after it has looked the session up, at the
    // monitor it takes next. The cancel then runs here, where the monitor is already held, so the
    // close finds a session that was cancelled after its lookup.
    private void closeWhileACancelLands(String uploadId, Runnable close) throws InterruptedException {
        GcsStreamingUpload upload = service.getStreamingUpload(uploadId);
        Thread closer = new Thread(close);
        synchronized (upload) {
            closer.start();
            assertEquals(Thread.State.BLOCKED, ThreadStates.awaitParkedOrDone(closer));
            RecordingObserver<CancelResumableWriteResponse> cancelled = new RecordingObserver<>();
            controller.cancelResumableWrite(
                    CancelResumableWriteRequest.newBuilder().setUploadId(uploadId).build(), cancelled);
            assertNull(cancelled.error);
        }
        closer.join(TimeUnit.SECONDS.toMillis(5));
        assertFalse(closer.isAlive());
    }

    private String startResumableWrite(String bucket, String name) {
        RecordingObserver<StartResumableWriteResponse> started = new RecordingObserver<>();
        controller.startResumableWrite(StartResumableWriteRequest.newBuilder()
                .setWriteObjectSpec(WriteObjectSpec.newBuilder().setResource(object(bucket, name)))
                .build(), started);
        assertNull(started.error);
        return started.single().getUploadId();
    }

    private static com.google.storage.v2.Object object(String bucket, String name) {
        return com.google.storage.v2.Object.newBuilder()
                .setBucket("projects/_/buckets/" + bucket)
                .setName(name)
                .setContentType("text/plain")
                .build();
    }

    private static Timestamp timestamp(String iso) {
        Instant instant = Instant.parse(iso);
        return Timestamp.newBuilder()
                .setSeconds(instant.getEpochSecond()).setNanos(instant.getNano()).build();
    }

    private static ChecksummedData data(byte[] bytes) {
        CRC32C crc = new CRC32C();
        crc.update(bytes, 0, bytes.length);
        return ChecksummedData.newBuilder().setContent(ByteString.copyFrom(bytes))
                .setCrc32C((int) crc.getValue()).build();
    }

    private static byte[] concatenate(List<ReadObjectResponse> responses) {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        responses.forEach(response -> output.writeBytes(response.getChecksummedData().getContent().toByteArray()));
        return output.toByteArray();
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

    private static final class RecordingObserver<T> implements StreamObserver<T> {
        private final List<T> values = new ArrayList<>();
        private Throwable error;

        @Override
        public void onNext(T value) {
            values.add(value);
        }

        @Override
        public void onError(Throwable t) {
            error = t;
        }

        @Override
        public void onCompleted() {}

        T single() {
            assertEquals(1, values.size());
            return values.getFirst();
        }
    }
}
