package io.floci.gcp.test;

import com.google.cloud.storage.Acl;
import com.google.cloud.storage.Blob;
import com.google.cloud.storage.BlobId;
import com.google.cloud.storage.BlobInfo;
import com.google.cloud.storage.BucketInfo;
import com.google.cloud.storage.Storage;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Object ACLs belong to one generation and start from the bucket's default object ACL, whose
 * "initial value ... of every bucket is projectPrivate"
 * (https://cloud.google.com/storage/docs/access-control/lists#default). A restored object
 * "inherits the bucket's default object ACL, unless copySourceAcl is true"
 * (https://cloud.google.com/storage/docs/json_api/v1/objects/restore).
 */
class GcsObjectAclTest {

    private static final String BUCKET = TestFixtures.uniqueName("object-acl-bucket");
    private static final String VERSIONED_BUCKET = TestFixtures.uniqueName("object-acl-versions");
    private static final Acl PUBLIC_READ = Acl.of(Acl.User.ofAllUsers(), Acl.Role.READER);

    private static Storage storage;

    @BeforeAll
    static void setUp() {
        storage = TestFixtures.storageClient();
        storage.create(BucketInfo.newBuilder(BUCKET)
                .setSoftDeletePolicy(BucketInfo.SoftDeletePolicy.newBuilder()
                        .setRetentionDuration(Duration.ofDays(7))
                        .build())
                .build());
        storage.create(BucketInfo.newBuilder(VERSIONED_BUCKET).setVersioningEnabled(true).build());
    }

    @AfterAll
    static void tearDown() throws Exception {
        if (storage instanceof AutoCloseable closeable) {
            closeable.close();
        }
    }

    @Test
    void aNewBucketsDefaultObjectAclIsProjectPrivateAndNewObjectsInheritIt() {
        assertThat(projectRoles(storage.listDefaultAcls(BUCKET)))
                .containsExactlyInAnyOrder(Acl.Project.ProjectRole.OWNERS, Acl.Project.ProjectRole.EDITORS,
                        Acl.Project.ProjectRole.VIEWERS);

        Blob blob = upload(BUCKET, "inherits.txt");

        assertThat(projectRoles(storage.listAcls(blob.getBlobId())))
                .containsExactlyInAnyOrder(Acl.Project.ProjectRole.OWNERS, Acl.Project.ProjectRole.EDITORS,
                        Acl.Project.ProjectRole.VIEWERS);
    }

    @Test
    void aclCallsWithAGenerationAddressThatVersionOnly() {
        Blob first = upload(VERSIONED_BUCKET, "versioned.txt");
        upload(VERSIONED_BUCKET, "versioned.txt");
        BlobId firstVersion = BlobId.of(VERSIONED_BUCKET, "versioned.txt", first.getGeneration());

        storage.createAcl(firstVersion, PUBLIC_READ);

        assertThat(storage.listAcls(firstVersion)).extracting(Acl::getEntity).contains(Acl.User.ofAllUsers());
        assertThat(storage.listAcls(BlobId.of(VERSIONED_BUCKET, "versioned.txt")))
                .extracting(Acl::getEntity)
                .doesNotContain(Acl.User.ofAllUsers());
    }

    @Test
    void restoreCopiesTheSoftDeletedAclOnlyWithCopySourceAcl() {
        Blob original = upload(BUCKET, "restored.txt");
        storage.createAcl(original.getBlobId(), PUBLIC_READ);
        BlobId softDeleted = BlobId.of(BUCKET, "restored.txt", original.getGeneration());

        storage.delete(BlobId.of(BUCKET, "restored.txt"));
        Blob inherited = storage.restore(softDeleted);
        assertThat(storage.listAcls(inherited.getBlobId()))
                .extracting(Acl::getEntity)
                .doesNotContain(Acl.User.ofAllUsers());

        storage.delete(BlobId.of(BUCKET, "restored.txt"));
        Blob copied = storage.restore(softDeleted, Storage.BlobRestoreOption.copySourceAcl(true));
        assertThat(storage.listAcls(copied.getBlobId()))
                .extracting(Acl::getEntity)
                .contains(Acl.User.ofAllUsers());
    }

    private static List<Acl.Project.ProjectRole> projectRoles(List<Acl> acls) {
        return acls.stream()
                .map(Acl::getEntity)
                .filter(Acl.Project.class::isInstance)
                .map(entity -> ((Acl.Project) entity).getProjectRole())
                .toList();
    }

    private static Blob upload(String bucket, String name) {
        return storage.create(BlobInfo.newBuilder(bucket, name).setContentType("text/plain").build(),
                "data".getBytes(StandardCharsets.UTF_8));
    }
}
