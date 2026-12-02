package io.floci.gcp.services.gcs;

import io.floci.gcp.core.common.GcpException;
import io.floci.gcp.core.common.ProjectNumbers;
import io.floci.gcp.core.storage.InMemoryStorage;
import io.floci.gcp.services.gcs.model.GcsBucket;
import io.floci.gcp.services.gcs.model.GcsObjectMeta;
import io.floci.gcp.services.gcs.model.GcsObjectPreconditions;
import io.floci.gcp.services.gcs.model.StoredAcl;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GcsObjectAclServiceTest {

    private static final String BASE_URL = "http://localhost:4588";
    private static final Map<String, Object> NO_SOFT_DELETE =
            Map.of("softDeletePolicy", Map.of("retentionDurationSeconds", "0"));

    private final InMemoryStorage<String, GcsBucket> bucketStore = new InMemoryStorage<>();
    private final InMemoryStorage<String, GcsObjectMeta> objectMetaStore = new InMemoryStorage<>();
    private final InMemoryStorage<String, byte[]> objectDataStore = new InMemoryStorage<>();
    private final InMemoryStorage<String, StoredAcl> aclStore = new InMemoryStorage<>();
    private GcsService service;

    @BeforeEach
    void setUp() {
        service = newService();
    }

    @Test
    void aNewBucketsDefaultObjectAclIsProjectPrivate() {
        service.createBucket("bucket", "p1", BASE_URL, Map.of());
        String number = ProjectNumbers.of("p1");

        Map<String, StoredAcl> byEntity = byEntity(service.listDefaultAcls("bucket"));

        assertEquals(List.of("project-editors-" + number, "project-owners-" + number, "project-viewers-" + number),
                byEntity.keySet().stream().sorted().toList());
        assertEquals("OWNER", byEntity.get("project-owners-" + number).getRole());
        assertEquals("OWNER", byEntity.get("project-editors-" + number).getRole());
        assertEquals("READER", byEntity.get("project-viewers-" + number).getRole());
        assertEquals(Map.of("projectNumber", number, "team", "viewers"),
                byEntity.get("project-viewers-" + number).getProjectTeam());
    }

    @Test
    void aNewObjectTakesTheDefaultObjectAclAsItIsWhenTheObjectIsWritten() {
        service.createBucket("bucket", "p1", BASE_URL, Map.of());
        GcsObjectMeta before = put("bucket", "before.txt");
        service.upsertDefaultAcl("bucket", "allUsers", "READER");
        GcsObjectMeta after = put("bucket", "after.txt");

        Map<String, StoredAcl> afterAcl = byEntity(service.listObjectAcls("bucket", "after.txt", null));
        assertEquals("READER", afterAcl.get("allUsers").getRole());
        assertEquals(after.getGeneration(), afterAcl.get("allUsers").getGeneration());
        assertEquals("bucket/after.txt/" + after.getGeneration() + "/allUsers", afterAcl.get("allUsers").getId());
        assertEquals(4, afterAcl.size());
        assertFalse(byEntity(service.listObjectAcls("bucket", "before.txt", before.getGeneration()))
                .containsKey("allUsers"));
    }

    @Test
    void namesThatPrefixEachOtherKeepSeparateAcls() {
        service.createBucket("bucket", "p1", BASE_URL, Map.of());
        put("bucket", "a");
        put("bucket", "a:x");

        service.upsertObjectAcl("bucket", "a:x", null, "allUsers", "READER");

        assertFalse(byEntity(service.listObjectAcls("bucket", "a", null)).containsKey("allUsers"));
        assertThrows(GcpException.class, () -> service.getObjectAcl("bucket", "a", null, "allUsers"));
        assertEquals("READER", service.getObjectAcl("bucket", "a:x", null, "allUsers").getRole());
    }

    @Test
    void overwritingWithoutVersioningOrSoftDeleteDropsTheReplacedGenerationsAcl() {
        service.createBucket("bucket", "p1", BASE_URL, NO_SOFT_DELETE);
        GcsObjectMeta first = put("bucket", "obj.txt");
        service.upsertObjectAcl("bucket", "obj.txt", null, "allUsers", "READER");

        GcsObjectMeta second = put("bucket", "obj.txt");

        assertTrue(aclsOf(first.getGeneration()).isEmpty());
        assertFalse(byEntity(service.listObjectAcls("bucket", "obj.txt", null)).containsKey("allUsers"));
        assertEquals(3, aclsOf(second.getGeneration()).size());
    }

    @Test
    void aNoncurrentGenerationKeepsItsAclUntilItIsPermanentlyDeleted() {
        service.createBucket("bucket", "p1", BASE_URL,
                Map.of("versioning", Map.of("enabled", true),
                        "softDeletePolicy", Map.of("retentionDurationSeconds", "0")));
        GcsObjectMeta first = put("bucket", "obj.txt");
        service.upsertObjectAcl("bucket", "obj.txt", null, "allUsers", "READER");
        put("bucket", "obj.txt");

        assertEquals("READER",
                service.getObjectAcl("bucket", "obj.txt", first.getGeneration(), "allUsers").getRole());
        assertFalse(byEntity(service.listObjectAcls("bucket", "obj.txt", null)).containsKey("allUsers"));

        service.deleteObjectVersion("bucket", "obj.txt", first.getGeneration());

        assertTrue(aclsOf(first.getGeneration()).isEmpty());
        assertEquals(404, assertThrows(GcpException.class,
                () -> service.listObjectAcls("bucket", "obj.txt", first.getGeneration())).getHttpStatus());
    }

    @Test
    void aSoftDeletedGenerationKeepsItsAclForRestoreWithCopySourceAcl() {
        service.createBucket("bucket", "p1", BASE_URL, Map.of());
        GcsObjectMeta original = put("bucket", "obj.txt");
        service.upsertObjectAcl("bucket", "obj.txt", null, "allUsers", "READER");
        service.deleteObject("bucket", "obj.txt");

        GcsObjectMeta copied = service.restoreObject("bucket", "obj.txt", original.getGeneration(), true,
                GcsObjectPreconditions.NONE, null);

        Map<String, StoredAcl> copiedAcl = byEntity(service.listObjectAcls("bucket", "obj.txt", null));
        assertEquals("READER", copiedAcl.get("allUsers").getRole());
        assertEquals(copied.getGeneration(), copiedAcl.get("allUsers").getGeneration());

        service.deleteObject("bucket", "obj.txt");
        service.restoreObject("bucket", "obj.txt", original.getGeneration(), false,
                GcsObjectPreconditions.NONE, null);

        Map<String, StoredAcl> inherited = byEntity(service.listObjectAcls("bucket", "obj.txt", null));
        assertFalse(inherited.containsKey("allUsers"));
        assertEquals(3, inherited.size());
    }

    @Test
    void deletingABucketDropsItsAclsSoARecreatedBucketStartsClean() {
        service.createBucket("bucket", "p1", BASE_URL, NO_SOFT_DELETE);
        put("bucket", "obj.txt");
        service.upsertObjectAcl("bucket", "obj.txt", null, "allUsers", "READER");
        service.upsertBucketAcl("bucket", "allUsers", "READER");
        service.upsertDefaultAcl("bucket", "allUsers", "READER");
        service.deleteObject("bucket", "obj.txt");

        service.deleteBucket("bucket");

        assertTrue(aclStore.keys().isEmpty());
        service.createBucket("bucket", "p1", BASE_URL, Map.of());
        assertTrue(service.listBucketAcls("bucket").isEmpty());
        assertFalse(byEntity(service.listDefaultAcls("bucket")).containsKey("allUsers"));
    }

    @Test
    void aMissingGenerationIsNotFound() {
        service.createBucket("bucket", "p1", BASE_URL, Map.of());
        put("bucket", "obj.txt");

        assertEquals(404, assertThrows(GcpException.class,
                () -> service.upsertObjectAcl("bucket", "obj.txt", "1", "allUsers", "READER")).getHttpStatus());
        assertEquals(404, assertThrows(GcpException.class,
                () -> service.getObjectAcl("bucket", "missing.txt", null, "allUsers")).getHttpStatus());
    }

    @Test
    void legacyObjectAclEntriesMoveOntoTheLiveGenerationAtStartup() {
        service.createBucket("bucket", "p1", BASE_URL, Map.of());
        GcsObjectMeta live = put("bucket", "a:x");
        aclStore.put("oacl:bucket\0a:x:allUsers", legacyAcl("bucket", "a:x", "allUsers"));
        aclStore.put("oacl:bucket\0gone.txt:allUsers", legacyAcl("bucket", "gone.txt", "allUsers"));

        GcsService restarted = newService();

        StoredAcl migrated = restarted.getObjectAcl("bucket", "a:x", null, "allUsers");
        assertEquals(live.getGeneration(), migrated.getGeneration());
        assertFalse(aclStore.keys().contains("oacl:bucket\0a:x:allUsers"));
        assertFalse(aclStore.keys().contains("oacl:bucket\0gone.txt:allUsers"));
        assertNull(aclStore.scan(key -> true).stream()
                .filter(acl -> acl.getObject() != null && acl.getGeneration() == null)
                .findAny().orElse(null));
    }

    @Test
    void aMigrationStoppedAfterWritingTheReplacementFinishesOnTheNextStart() {
        service.createBucket("bucket", "p1", BASE_URL, Map.of());
        put("bucket", "obj.txt");
        service.upsertObjectAcl("bucket", "obj.txt", null, "allUsers", "WRITER");
        aclStore.put("oacl:bucket\0obj.txt:allUsers", legacyAcl("bucket", "obj.txt", "allUsers"));

        GcsService restarted = newService();

        assertEquals("READER", restarted.getObjectAcl("bucket", "obj.txt", null, "allUsers").getRole());
        assertFalse(aclStore.keys().contains("oacl:bucket\0obj.txt:allUsers"));
    }

    private GcsService newService() {
        return new GcsService(bucketStore, objectMetaStore, objectDataStore, aclStore, "test-project");
    }

    private GcsObjectMeta put(String bucket, String name) {
        return service.putObject(bucket, name, "text/plain", "data".getBytes(StandardCharsets.UTF_8),
                GcsCustomerEncryption.none(), BASE_URL);
    }

    private List<StoredAcl> aclsOf(String generation) {
        return aclStore.scan(key -> key.startsWith("oacl:")).stream()
                .filter(acl -> generation.equals(acl.getGeneration()))
                .toList();
    }

    private static Map<String, StoredAcl> byEntity(List<StoredAcl> acls) {
        Map<String, StoredAcl> out = new TreeMap<>();
        acls.forEach(acl -> out.put(acl.getEntity(), acl));
        return out;
    }

    private static StoredAcl legacyAcl(String bucket, String object, String entity) {
        StoredAcl acl = new StoredAcl();
        acl.setKind("storage#objectAccessControl");
        acl.setBucket(bucket);
        acl.setObject(object);
        acl.setEntity(entity);
        acl.setRole("READER");
        return acl;
    }
}
