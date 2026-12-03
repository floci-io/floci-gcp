package io.floci.gcp.services.gcs;

import io.floci.gcp.core.common.GcpException;
import io.floci.gcp.core.common.ProjectNumbers;
import io.floci.gcp.core.storage.InMemoryStorage;
import io.floci.gcp.core.storage.StorageBackend;
import io.floci.gcp.services.gcs.model.GcsBucket;
import io.floci.gcp.services.gcs.model.GcsObjectMeta;
import io.floci.gcp.services.gcs.model.GcsObjectPreconditions;
import io.floci.gcp.services.gcs.model.StoredAcl;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GcsObjectAclServiceTest {

    private static final String BASE_URL = "http://localhost:4588";
    private static final Map<String, Object> NO_SOFT_DELETE =
            Map.of("softDeletePolicy", Map.of("retentionDurationSeconds", "0"));

    private final InMemoryStorage<String, GcsBucket> bucketStore = new InMemoryStorage<>();
    private final HookedStorage<GcsObjectMeta> objectMetaStore = new HookedStorage<>();
    private final InMemoryStorage<String, byte[]> objectDataStore = new InMemoryStorage<>();
    private final HookedStorage<StoredAcl> aclStore = new HookedStorage<>();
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
    void aMigrationStoppedBetweenItsTwoWritesKeepsTheLegacyEntryAndFinishesOnTheNextStart() {
        service.createBucket("bucket", "p1", BASE_URL, Map.of());
        put("bucket", "obj.txt");
        String legacyKey = "oacl:bucket\0obj.txt:allUsers";
        aclStore.put(legacyKey, legacyAcl("bucket", "obj.txt", "allUsers"));
        aclStore.beforePut = (key, value) -> {
            aclStore.beforePut = null;
            throw new IllegalStateException("stopped before the replacement was written");
        };

        assertThrows(IllegalStateException.class, this::newService);
        assertTrue(aclStore.keys().contains(legacyKey));

        GcsService restarted = newService();

        assertEquals("READER", restarted.getObjectAcl("bucket", "obj.txt", null, "allUsers").getRole());
        assertFalse(aclStore.keys().contains(legacyKey));
    }

    @Test
    void anAclWriteToAGenerationBeingReplacedLandsBeforeItsReleaseAndLeavesNoOrphan() throws Exception {
        service.createBucket("bucket", "p1", BASE_URL, NO_SOFT_DELETE);
        GcsObjectMeta old = put("bucket", "obj.txt");
        String oldKey = objectAclKey("bucket", "obj.txt", old.getGeneration());
        CountDownLatch writerInside = new CountDownLatch(1);
        CountDownLatch letWriterGo = new CountDownLatch(1);
        aclStore.beforeGet = key -> {
            if (key.equals(oldKey) && Thread.currentThread().getName().equals("acl-writer")) {
                writerInside.countDown();
                await(letWriterGo);
            }
        };
        Thread writer = new Thread(() -> service.upsertObjectAcl(
                "bucket", "obj.txt", old.getGeneration(), "allUsers", "READER"), "acl-writer");
        writer.start();
        assertTrue(writerInside.await(5, TimeUnit.SECONDS));

        Thread replace = new Thread(() -> put("bucket", "obj.txt"), "replacer");
        replace.start();
        awaitBlockedOrDone(replace);
        letWriterGo.countDown();
        writer.join(5_000);
        replace.join(5_000);

        assertTrue(aclStore.get(oldKey).isEmpty());
        assertEquals(404, assertThrows(GcpException.class,
                () -> service.upsertObjectAcl("bucket", "obj.txt", old.getGeneration(), "allUsers", "READER"))
                .getHttpStatus());
    }

    @Test
    void anAclWriteThatWaitsForTheReleaseOfItsGenerationIsNotFoundAndLeavesNoOrphan() throws Exception {
        service.createBucket("bucket", "p1", BASE_URL, NO_SOFT_DELETE);
        GcsObjectMeta old = put("bucket", "obj.txt");
        String oldKey = objectAclKey("bucket", "obj.txt", old.getGeneration());
        CountDownLatch releaseInside = new CountDownLatch(1);
        CountDownLatch letReleaseGo = new CountDownLatch(1);
        aclStore.beforeDelete = key -> {
            if (key.equals(oldKey) && Thread.currentThread().getName().equals("replacer")) {
                releaseInside.countDown();
                await(letReleaseGo);
            }
        };
        Thread replace = new Thread(() -> put("bucket", "obj.txt"), "replacer");
        replace.start();
        assertTrue(releaseInside.await(5, TimeUnit.SECONDS));

        CompletableFuture<Throwable> writeFailure = new CompletableFuture<>();
        Thread writer = new Thread(() -> {
            try {
                service.upsertObjectAcl("bucket", "obj.txt", old.getGeneration(), "allUsers", "READER");
                writeFailure.complete(null);
            } catch (RuntimeException e) {
                writeFailure.complete(e);
            }
        }, "acl-writer");
        writer.start();
        awaitBlockedOrDone(writer);
        letReleaseGo.countDown();
        replace.join(5_000);

        Throwable failure = writeFailure.get(5, TimeUnit.SECONDS);
        assertEquals(404, assertInstanceOf(GcpException.class, failure).getHttpStatus());
        assertTrue(aclStore.get(oldKey).isEmpty());
    }

    @Test
    void aGenerationIsNeverStoredBeforeItsAcl() {
        service.createBucket("bucket", "p1", BASE_URL, Map.of());
        List<String> storedWithoutAcl = new ArrayList<>();
        objectMetaStore.beforePut = (key, meta) -> {
            if (aclStore.get(objectAclKey(meta.getBucket(), meta.getName(), meta.getGeneration())).isEmpty()) {
                storedWithoutAcl.add(meta.getGeneration());
            }
        };

        GcsObjectMeta first = put("bucket", "obj.txt");
        put("bucket", "obj.txt");
        service.deleteObject("bucket", "obj.txt");
        service.restoreObject("bucket", "obj.txt", first.getGeneration(), false, GcsObjectPreconditions.NONE, null);

        assertEquals(List.of(), storedWithoutAcl);
    }

    @Test
    void aclsOfABucketDeletedBeforeTheirCleanupAreDroppedAtStartup() {
        service.createBucket("bucket", "p1", BASE_URL, Map.of());
        StoredAcl record = new StoredAcl();
        record.setEntries(List.of(legacyAcl("gone", "obj", "allUsers")));
        aclStore.put(objectAclKey("gone", "obj", "1"), record);
        aclStore.put("bacl:gone:allUsers", legacyAcl("gone", null, "allUsers"));
        aclStore.put("dacl:gone:allUsers", legacyAcl("gone", null, "allUsers"));

        GcsService restarted = newService();

        assertTrue(aclStore.keys().stream().noneMatch(key -> key.contains("gone")));
        restarted.createBucket("gone", "p1", BASE_URL, Map.of());
        assertEquals(3, restarted.listDefaultAcls("gone").size());
        assertEquals(3, restarted.listDefaultAcls("bucket").size());
    }

    @Test
    void aBucketAclWriteRacingTheBucketsDeletionDoesNotReachABucketCreatedAgainUnderItsName() throws Exception {
        service.createBucket("bucket", "p1", BASE_URL, Map.of());
        CountDownLatch writerInside = new CountDownLatch(1);
        CountDownLatch letWriterGo = new CountDownLatch(1);
        aclStore.beforePut = (key, acl) -> {
            if (key.equals("bacl:bucket:allUsers") && Thread.currentThread().getName().equals("acl-writer")) {
                writerInside.countDown();
                await(letWriterGo);
            }
        };
        Thread writer = new Thread(() -> service.upsertBucketAcl("bucket", "allUsers", "READER"), "acl-writer");
        writer.start();
        assertTrue(writerInside.await(5, TimeUnit.SECONDS));

        Thread delete = new Thread(() -> service.deleteBucket("bucket"), "deleter");
        delete.start();
        awaitBlockedOrDone(delete);
        letWriterGo.countDown();
        writer.join(5_000);
        delete.join(5_000);

        service.createBucket("bucket", "p1", BASE_URL, Map.of());
        assertEquals(List.of(), service.listBucketAcls("bucket"));
    }

    @Test
    void anAclInsertWithoutAnEntityIsRefusedAndChangesNothing() {
        service.createBucket("bucket", "p1", BASE_URL, Map.of());
        GcsObjectMeta meta = put("bucket", "obj.txt");
        List<StoredAcl> defaults = service.listDefaultAcls("bucket");

        assertEquals(400, assertThrows(GcpException.class,
                () -> service.upsertObjectAcl("bucket", "obj.txt", null, null, "READER")).getHttpStatus());
        assertEquals(400, assertThrows(GcpException.class,
                () -> service.upsertBucketAcl("bucket", null, "READER")).getHttpStatus());
        assertEquals(400, assertThrows(GcpException.class,
                () -> service.upsertDefaultAcl("bucket", null, "READER")).getHttpStatus());

        assertEquals(defaults, service.listDefaultAcls("bucket"));
        assertEquals(3, aclsOf(meta.getGeneration()).size());
        assertEquals(List.of(), service.listBucketAcls("bucket"));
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
                .filter(record -> generation.equals(record.getGeneration()))
                .flatMap(record -> record.getEntries().stream())
                .toList();
    }

    private static String objectAclKey(String bucket, String name, String generation) {
        return "oacl:" + bucket + "\0"
                + Base64.getUrlEncoder().withoutPadding().encodeToString(name.getBytes(StandardCharsets.UTF_8))
                + "\0" + generation;
    }

    /** Waits until {@code thread} is blocked on a monitor (or has finished, when nothing blocks it). */
    private static void awaitBlockedOrDone(Thread thread) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (thread.getState() != Thread.State.BLOCKED && thread.getState() != Thread.State.TERMINATED) {
            assertTrue(System.nanoTime() < deadline, thread.getName() + " neither blocked nor finished");
            Thread.onSpinWait();
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await(5, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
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

    /** An in-memory store that can run a hook before a read or a write, to stop a caller part way. */
    private static final class HookedStorage<V> implements StorageBackend<String, V> {
        private final InMemoryStorage<String, V> delegate = new InMemoryStorage<>();
        volatile BiConsumer<String, V> beforePut;
        volatile Consumer<String> beforeGet;
        volatile Consumer<String> beforeDelete;

        @Override
        public void put(String key, V value) {
            BiConsumer<String, V> hook = beforePut;
            if (hook != null) {
                hook.accept(key, value);
            }
            delegate.put(key, value);
        }

        @Override
        public Optional<V> get(String key) {
            Consumer<String> hook = beforeGet;
            if (hook != null) {
                hook.accept(key);
            }
            return delegate.get(key);
        }

        @Override
        public void delete(String key) {
            Consumer<String> hook = beforeDelete;
            if (hook != null) {
                hook.accept(key);
            }
            delegate.delete(key);
        }

        @Override
        public List<V> scan(Predicate<String> keyFilter) { return delegate.scan(keyFilter); }

        @Override
        public Set<String> keys() { return delegate.keys(); }

        @Override
        public void flush() { delegate.flush(); }

        @Override
        public void load() { delegate.load(); }

        @Override
        public void clear() { delegate.clear(); }
    }
}
