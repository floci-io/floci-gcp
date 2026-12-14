package io.floci.gcp.test;

import com.google.cloud.storage.Acl;
import com.google.cloud.storage.Blob;
import com.google.cloud.storage.BlobId;
import com.google.cloud.storage.BlobInfo;
import com.google.cloud.storage.BucketInfo;
import com.google.cloud.storage.Storage;
import com.google.cloud.storage.StorageException;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * With uniform bucket-level access, "Requests to set, read, or modify bucket and object ACLs fail
 * with 400 Bad Request errors" (https://cloud.google.com/storage/docs/uniform-bucket-level-access),
 * so code that still sets ACLs fails against GCS and should fail here too.
 */
class GcsUniformBucketLevelAccessTest {

    private static final String UNIFORM_BUCKET = TestFixtures.uniqueName("ubla-acl-bucket");
    private static final String FINE_GRAINED_BUCKET = TestFixtures.uniqueName("acl-bucket");
    private static final Acl PUBLIC_READ = Acl.of(Acl.User.ofAllUsers(), Acl.Role.READER);

    private static Storage storage;

    @BeforeAll
    static void setUp() {
        storage = TestFixtures.storageClient();
        storage.create(BucketInfo.newBuilder(UNIFORM_BUCKET)
                .setIamConfiguration(BucketInfo.IamConfiguration.newBuilder()
                        .setIsUniformBucketLevelAccessEnabled(true)
                        .build())
                .build());
        storage.create(BucketInfo.of(FINE_GRAINED_BUCKET));
    }

    @AfterAll
    static void tearDown() throws Exception {
        if (storage instanceof AutoCloseable closeable) {
            closeable.close();
        }
    }

    @Test
    void settingAnObjectAclOnAUniformBucketIsABadRequest() {
        Blob blob = upload(UNIFORM_BUCKET, "acl-insert.txt");

        assertThatThrownBy(() -> storage.createAcl(blob.getBlobId(), PUBLIC_READ))
                .isInstanceOfSatisfying(StorageException.class, e -> assertThat(e.getCode()).isEqualTo(400));
        assertThatThrownBy(() -> storage.listAcls(BlobId.of(UNIFORM_BUCKET, "acl-insert.txt")))
                .isInstanceOfSatisfying(StorageException.class, e -> assertThat(e.getCode()).isEqualTo(400));
    }

    @Test
    void updatingAnObjectWithAnAclOnAUniformBucketIsABadRequestAndChangesNothing() {
        Blob blob = upload(UNIFORM_BUCKET, "acl-update.txt");

        assertThatThrownBy(() -> storage.update(blob.toBuilder()
                .setContentType("text/csv")
                .setAcl(List.of(PUBLIC_READ))
                .build()))
                .isInstanceOfSatisfying(StorageException.class, e -> assertThat(e.getCode()).isEqualTo(400));
        Blob unchanged = storage.get(blob.getBlobId());
        assertThat(unchanged.getMetageneration()).isEqualTo(blob.getMetageneration());
        assertThat(unchanged.getContentType()).isEqualTo("text/plain");
    }

    @Test
    void bucketAndDefaultObjectAclsAreRefusedOnAUniformBucket() {
        assertThatThrownBy(() -> storage.createAcl(UNIFORM_BUCKET, PUBLIC_READ))
                .isInstanceOfSatisfying(StorageException.class, e -> assertThat(e.getCode()).isEqualTo(400));
        assertThatThrownBy(() -> storage.createDefaultAcl(UNIFORM_BUCKET, PUBLIC_READ))
                .isInstanceOfSatisfying(StorageException.class, e -> assertThat(e.getCode()).isEqualTo(400));
    }

    @Test
    void objectAclsStillWorkOnABucketWithoutUniformAccess() {
        Blob blob = upload(FINE_GRAINED_BUCKET, "acl-allowed.txt");

        Acl created = storage.createAcl(blob.getBlobId(), PUBLIC_READ);

        assertThat(created.getEntity()).isEqualTo(Acl.User.ofAllUsers());
        assertThat(storage.listAcls(BlobId.of(FINE_GRAINED_BUCKET, "acl-allowed.txt")))
                .extracting(Acl::getEntity)
                .contains(Acl.User.ofAllUsers());
    }

    private static Blob upload(String bucket, String name) {
        return storage.create(BlobInfo.newBuilder(bucket, name).setContentType("text/plain").build(),
                "data".getBytes(StandardCharsets.UTF_8));
    }
}
