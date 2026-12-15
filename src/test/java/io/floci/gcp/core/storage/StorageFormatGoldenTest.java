package io.floci.gcp.core.storage;

import io.floci.core.storage.HybridStorage;
import io.floci.core.storage.PersistentStorage;
import io.floci.core.storage.StorageBackend;
import io.floci.core.storage.StorageBatch;
import io.floci.core.storage.WalDialect;
import io.floci.core.storage.WalFormat;
import io.floci.core.storage.WalStorage;
import io.floci.gcp.services.bigquery.model.StoredTableData;
import io.floci.gcp.services.bigquery.model.Table;
import io.floci.gcp.services.bigquery.model.TableFieldSchema;
import io.floci.gcp.services.bigquery.model.TableReference;
import io.floci.gcp.services.bigquery.model.TableSchema;
import io.floci.gcp.services.credentials.CredentialAccessBoundaryRule;
import io.floci.gcp.services.credentials.StoredCredentialToken;
import io.floci.gcp.services.firestore.model.StoredDocument;
import io.floci.gcp.services.firestore.model.StoredValue;
import io.floci.gcp.services.gcs.model.GcsObjectMeta;
import io.floci.gcp.services.gke.operations.OperationType;
import io.floci.gcp.services.gke.operations.StoredOperation;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.core.type.TypeReference;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Pins the on-disk storage formats with files written by floci-gcp 0.14.0's storage code.
 *
 * <p>The fixtures under {@code src/test/resources/storage/} were produced by {@link WalStorage} and
 * {@link PersistentStorage} as of 0.14.0, using the records built by this class. Each record holds the
 * stored models whose shapes matter most: a credential token ({@code Instant}, enum, null field), GCS
 * object metadata ({@code NON_NULL}), raw object bytes, a Firestore document with every value type,
 * BigQuery table data (untyped numbers, nulls, nested values) and a BigQuery table (nulls in the schema,
 * any-getter properties). Keys use the project-scoped layout of {@link ProjectAwareStorageBackend}.
 *
 * <ul>
 *   <li>{@code wal-0.14.0-snapshot.json} and {@code wal-0.14.0.wal}: a {@code wal}-mode store that
 *       put {@link #ALPHA} and {@link #BETA}, checkpointed (the snapshot), then put {@link #ORDERS},
 *       deleted {@link #ALPHA} and put {@link #BETA} again with new values (the log).</li>
 *   <li>{@code persistent-0.14.0.json}: a {@code persistent}-mode store that put {@link #ALPHA},
 *       {@link #BETA} (its second version) and {@link #ORDERS}; {@code hybrid} mode reads and writes
 *       the same file format.</li>
 *   <li>{@code wal-0.14.0-records.wal}: a {@code wal}-mode log with no checkpoint, holding PUTs of
 *       {@link #ALPHA}, {@link #BETA} (its second version) and {@link #ORDERS}, so every stored model
 *       is pinned in the WAL's CBOR encoding as well as in JSON.</li>
 *   <li>{@code wal-0.14.0-gke-operations.wal}: a {@code wal}-mode log of two stored GKE operations. The
 *       first was written through the storage code; the second carries {@code SET_LOCATIONS}, a type
 *       name floci-gcp persisted before its operation types were held to the proto enum, which
 *       {@link OperationType#fromJson} reads back as {@code UPDATE_CLUSTER}.</li>
 * </ul>
 *
 * <p>The JSON files are written with Jackson's pretty printer, which ends lines with the platform
 * separator, so fresh JSON writes are compared with line endings normalised to {@code \n}. WAL bytes
 * are compared exactly.
 *
 * <p>The fixtures must stay byte for byte. If a change makes these tests fail, it changes the storage
 * format that existing users have on disk; never regenerate the fixtures to make it pass.
 */
class StorageFormatGoldenTest {

    static final String ALPHA = "demo-project/tokens/alpha";
    static final String BETA = "demo-project/tokens/beta";
    static final String ORDERS = "other-project/datasets/sales/tables/orders";

    static final TypeReference<Map<String, Fixture>> FIXTURE_MAP = new TypeReference<>() {};

    private static final String WAL = "/storage/wal-0.14.0.wal";
    private static final String WAL_SHA256 =
            "3f6b2c1f179caff0aa242a5554000588ed0990f75e994fc79c39d5802050787d";
    private static final String SNAPSHOT = "/storage/wal-0.14.0-snapshot.json";
    private static final String SNAPSHOT_SHA256 =
            "323633a74c774d46035353797859b1638c250d66cafe674536534e7b1daf218f";
    private static final String PERSISTENT = "/storage/persistent-0.14.0.json";
    private static final String PERSISTENT_SHA256 =
            "c8b4e880eda8a96b7989eb4b47c86cf40bb5ce2f5ef71bc6cabe69fc6e34bc66";

    private static final String WAL_RECORDS = "/storage/wal-0.14.0-records.wal";
    private static final String WAL_RECORDS_SHA256 =
            "2ebb572e31c56c2a97cc85e74327dd7e15f5d3e7340ff4963c84c756c1c33f20";

    static final String OP_CURRENT = "demo-project/operations/operation-current";
    static final String OP_RETIRED = "demo-project/operations/operation-retired";
    static final TypeReference<Map<String, StoredOperation>> OPERATION_MAP = new TypeReference<>() {};
    static final TypeReference<Map<String, Map<String, Object>>> RAW_MAP = new TypeReference<>() {};

    private static final String WAL_GKE = "/storage/wal-0.14.0-gke-operations.wal";
    private static final String WAL_GKE_SHA256 =
            "fad9185a56599412e9504177d18c05c777fdc471a5ca2b0f3b9cf6f1147fa72e";

    @TempDir
    Path tempDir;

    @Test
    void fixturesAreUnchanged() throws Exception {
        assertEquals(WAL_SHA256, sha256(resource(WAL)), WAL);
        assertEquals(SNAPSHOT_SHA256, sha256(resource(SNAPSHOT)), SNAPSHOT);
        assertEquals(PERSISTENT_SHA256, sha256(resource(PERSISTENT)), PERSISTENT);
        assertEquals(WAL_RECORDS_SHA256, sha256(resource(WAL_RECORDS)), WAL_RECORDS);
        assertEquals(WAL_GKE_SHA256, sha256(resource(WAL_GKE)), WAL_GKE);
    }

    @Test
    void gkeOperationsWalReplaysCurrentAndRetiredTypes() throws IOException {
        Files.write(tempDir.resolve("gke.wal"), resource(WAL_GKE));
        WalStorage<String, StoredOperation> storage = new WalStorage<>(tempDir.resolve("gke-snapshot.json"),
                tempDir.resolve("gke.wal"), OPERATION_MAP, 3_600_000, WalDialect.PUT_DELETE);
        try {
            storage.load();
            assertEquals(Set.of(OP_CURRENT, OP_RETIRED), storage.keys());
            assertOperation(currentOperation(), storage.get(OP_CURRENT).orElseThrow());

            StoredOperation retired = storage.get(OP_RETIRED).orElseThrow();
            assertEquals(OperationType.UPDATE_CLUSTER, retired.getOperationType());
            assertEquals("operation-retired", retired.getName());
            assertEquals("RUNNING", retired.getStatus());
            assertEquals("us-central1-a", retired.getZone());
            assertEquals("2026-01-02T03:04:05Z", retired.getStartTime());
            assertNull(retired.getEndTime());
            assertNull(retired.getError());
        } finally {
            storage.shutdown();
        }
    }

    @Test
    void freshGkeOperationRecordMatchesTheFixtureBytes() throws IOException {
        byte[] fixture = resource(WAL_GKE);
        List<WalRecord> fixtureRecords = parseWal(fixture);
        assertEquals(List.of(WalFormat.OP_PUT, WalFormat.OP_PUT),
                fixtureRecords.stream().map(WalRecord::op).toList());
        // A PUT is the op byte, then the key and the value, each after a 4-byte length.
        byte[] firstRecord = Arrays.copyOf(fixture, 1 + 8 + fixtureRecords.get(0).payload().length);

        // A fresh log starts with floci-core's version 1 header; its PUT record keeps the 0.14.0 bytes.
        byte[] fresh = records(writeOperationRecord(tempDir));
        assertEquals(List.of(WalFormat.OP_PUT), parseWal(fresh).stream().map(WalRecord::op).toList());
        assertArrayEquals(firstRecord, fresh, "GKE operation WAL record differs from the 0.14.0 bytes");
    }

    @Test
    void walRecordsFixtureHasOnePutPerRecord() throws IOException {
        List<Byte> ops = parseWal(resource(WAL_RECORDS)).stream().map(WalRecord::op).toList();
        assertEquals(List.of(WalFormat.OP_PUT, WalFormat.OP_PUT, WalFormat.OP_PUT), ops);
    }

    @Test
    void walRecordsFixtureReplaysEveryStoredModel() throws IOException {
        Files.write(tempDir.resolve("fixtures.wal"), resource(WAL_RECORDS));
        WalStorage<String, Fixture> storage = new WalStorage<>(tempDir.resolve("fixtures-snapshot.json"),
                tempDir.resolve("fixtures.wal"), FIXTURE_MAP, 3_600_000, WalDialect.PUT_DELETE);
        try {
            storage.load();
            assertPersistentState(storage);
        } finally {
            storage.shutdown();
        }
    }

    @Test
    void freshWalRecordsMatchTheFixtureBytes() throws IOException {
        // A fresh log starts with floci-core's version 1 header; its records keep the 0.14.0 bytes.
        assertArrayEquals(resource(WAL_RECORDS), records(writeWalRecords(tempDir)),
                "WAL records differ from the 0.14.0 bytes");
    }

    @Test
    void walFixtureHasTheExpectedRecordSequence() throws IOException {
        List<Byte> ops = parseWal(resource(WAL)).stream().map(WalRecord::op).toList();
        assertEquals(List.of(WalFormat.OP_PUT, WalFormat.OP_DELETE, WalFormat.OP_PUT), ops);
    }

    @Test
    void walSnapshotAndLogReplayToTheFinalState() throws IOException {
        Files.write(tempDir.resolve("fixtures-snapshot.json"), resource(SNAPSHOT));
        Files.write(tempDir.resolve("fixtures.wal"), resource(WAL));
        WalStorage<String, Fixture> storage = new WalStorage<>(tempDir.resolve("fixtures-snapshot.json"),
                tempDir.resolve("fixtures.wal"), FIXTURE_MAP, 3_600_000, WalDialect.PUT_DELETE);
        try {
            storage.load();
            assertFinalState(storage);
        } finally {
            storage.shutdown();
        }
    }

    @Test
    void walSnapshotAloneHoldsTheCheckpointedState() throws IOException {
        Files.write(tempDir.resolve("fixtures-snapshot.json"), resource(SNAPSHOT));
        WalStorage<String, Fixture> storage = new WalStorage<>(tempDir.resolve("fixtures-snapshot.json"),
                tempDir.resolve("fixtures.wal"), FIXTURE_MAP, 3_600_000, WalDialect.PUT_DELETE);
        try {
            storage.load();
            assertEquals(Set.of(ALPHA, BETA), storage.keys());
            assertFixture(alpha(), storage.get(ALPHA).orElseThrow());
            assertFixture(betaV1(), storage.get(BETA).orElseThrow());
        } finally {
            storage.shutdown();
        }
    }

    @Test
    void persistentFixtureLoadsTheFinalState() throws IOException {
        Path file = tempDir.resolve("fixtures.json");
        Files.write(file, resource(PERSISTENT));
        PersistentStorage<String, Fixture> storage = new PersistentStorage<>(file, FIXTURE_MAP);
        storage.load();
        assertPersistentState(storage);
    }

    @Test
    void hybridModeLoadsThePersistentFixture() throws IOException {
        Path file = tempDir.resolve("fixtures.json");
        Files.write(file, resource(PERSISTENT));
        HybridStorage<String, Fixture> storage = new HybridStorage<>(file, FIXTURE_MAP, 3_600_000);
        try {
            storage.load();
            assertPersistentState(storage);
        } finally {
            storage.shutdown();
        }
    }

    @Test
    void projectScopedViewsOfTheLoadedStore() throws IOException {
        Path file = tempDir.resolve("fixtures.json");
        Files.write(file, resource(PERSISTENT));
        PersistentStorage<String, Fixture> inner = new PersistentStorage<>(file, FIXTURE_MAP);
        inner.load();
        ProjectAwareStorageBackend<Fixture> scoped = new ProjectAwareStorageBackend<>(inner, null, "demo-project");

        assertEquals(Set.of("tokens/alpha", "tokens/beta"), scoped.keys());
        assertEquals(Set.of("datasets/sales/tables/orders"), scoped.keysForProject("other-project"));
        assertFixture(orders(), scoped.getForProject("other-project", "datasets/sales/tables/orders").orElseThrow());
        assertTrue(scoped.get("datasets/sales/tables/orders").isEmpty());
    }

    @Test
    void freshWalWritesMatchTheFixtureBytes() throws IOException {
        WrittenWal fresh = writeWal(tempDir);
        assertArrayEquals(lf(resource(SNAPSHOT)), lf(fresh.snapshot()), "snapshot differs from the 0.14.0 bytes");
        // A fresh log starts with floci-core's version 1 header; its records keep the 0.14.0 bytes.
        assertArrayEquals(resource(WAL), records(fresh.log()), "WAL differs from the 0.14.0 bytes");
    }

    @Test
    void applyOfPutsWritesTheFixturePutRecords() throws IOException {
        Map<String, Fixture> puts = new LinkedHashMap<>();
        puts.put(ALPHA, alpha());
        puts.put(BETA, betaV2());
        puts.put(ORDERS, orders());
        byte[] log = records(writeWalBatch(tempDir, StorageBatch.puts(puts)));

        // floci-core writes a batch as one batch record, so a reload sees all of it or none of it.
        assertEquals(WalFormat.OP_BATCH, log[0]);
        assertBatchReplays(StorageBatch.puts(puts), Set.of(ALPHA, BETA, ORDERS));
    }

    @Test
    void applyOfPutsAndDeletesWritesTheFixtureRecordsWithDeletesFirst() throws IOException {
        Map<String, Fixture> puts = new LinkedHashMap<>();
        puts.put(ORDERS, orders());
        puts.put(BETA, betaV2());
        byte[] log = records(writeWalBatch(tempDir, StorageBatch.of(puts, List.of(ALPHA))));

        // floci-core writes puts and deletes together as one mixed batch record, deletes applied first.
        assertEquals(WalFormat.OP_MIXED_BATCH, log[0]);
        assertBatchReplays(StorageBatch.of(puts, List.of(ALPHA)), Set.of(BETA, ORDERS));
    }

    @Test
    void freshPersistentWritesMatchTheFixtureBytes() throws IOException {
        assertArrayEquals(lf(resource(PERSISTENT)), lf(writePersistent(tempDir.resolve("fresh.json"))),
                "persistent file differs from the 0.14.0 bytes");
    }

    @Test
    void freshHybridFlushMatchesThePersistentFixtureBytes() throws IOException {
        Path file = tempDir.resolve("hybrid.json");
        HybridStorage<String, Fixture> storage = new HybridStorage<>(file, FIXTURE_MAP, 3_600_000);
        try {
            storage.load();
            storage.put(ALPHA, alpha());
            storage.put(BETA, betaV2());
            storage.put(ORDERS, orders());
            storage.flush();
            assertArrayEquals(lf(resource(PERSISTENT)), lf(Files.readAllBytes(file)),
                    "hybrid file differs from the 0.14.0 bytes");
        } finally {
            storage.shutdown();
        }
    }

    // --- Writers: the same calls that produced the fixtures. ---

    record WrittenWal(byte[] snapshot, byte[] log) {}

    static WrittenWal writeWal(Path dir) throws IOException {
        Path snapshot = dir.resolve("fixtures-snapshot.json");
        Path log = dir.resolve("fixtures.wal");
        WalStorage<String, Fixture> storage = new WalStorage<>(snapshot, log, FIXTURE_MAP, 3_600_000, WalDialect.PUT_DELETE);
        try {
            storage.load();
            storage.put(ALPHA, alpha());
            storage.put(BETA, betaV1());
            storage.checkpoint();
            storage.put(ORDERS, orders());
            storage.delete(ALPHA);
            storage.put(BETA, betaV2());
            // Read before shutdown(), which compacts and truncates the log.
            return new WrittenWal(Files.readAllBytes(snapshot), Files.readAllBytes(log));
        } finally {
            storage.shutdown();
        }
    }

    static byte[] writeWalRecords(Path dir) throws IOException {
        Path log = dir.resolve("records.wal");
        WalStorage<String, Fixture> storage = new WalStorage<>(dir.resolve("records-snapshot.json"), log,
                FIXTURE_MAP, 3_600_000, WalDialect.PUT_DELETE);
        try {
            storage.load();
            storage.put(ALPHA, alpha());
            storage.put(BETA, betaV2());
            storage.put(ORDERS, orders());
            // Read before shutdown(), which compacts and truncates the log.
            return Files.readAllBytes(log);
        } finally {
            storage.shutdown();
        }
    }

    /** The log a fresh {@code wal}-mode store writes for one {@link StorageBackend#apply} call. */
    static byte[] writeWalBatch(Path dir, StorageBatch<String, Fixture> batch) throws IOException {
        Path log = dir.resolve("batch.wal");
        WalStorage<String, Fixture> storage = new WalStorage<>(dir.resolve("batch-snapshot.json"), log,
                FIXTURE_MAP, 3_600_000, WalDialect.PUT_DELETE);
        try {
            storage.load();
            storage.apply(batch);
            // Read before shutdown(), which compacts and truncates the log.
            return Files.readAllBytes(log);
        } finally {
            storage.shutdown();
        }
    }

    /** The PUT of {@link #currentOperation()}, written through the storage code. */
    static byte[] writeOperationRecord(Path dir) throws IOException {
        Path log = dir.resolve("operation.wal");
        WalStorage<String, StoredOperation> storage = new WalStorage<>(dir.resolve("operation-snapshot.json"), log,
                OPERATION_MAP, 3_600_000, WalDialect.PUT_DELETE);
        try {
            storage.load();
            storage.put(OP_CURRENT, currentOperation());
            return Files.readAllBytes(log);
        } finally {
            storage.shutdown();
        }
    }

    /**
     * The PUT of an operation as floci-gcp stored it before its types were held to the proto enum. The
     * current enum cannot write that name, so the record is written from a map with the same properties
     * in the same order as {@link StoredOperation}.
     */
    static byte[] writeRetiredOperationRecord(Path dir) throws IOException {
        Path log = dir.resolve("retired.wal");
        WalStorage<String, Map<String, Object>> storage = new WalStorage<>(dir.resolve("retired-snapshot.json"), log,
                RAW_MAP, 3_600_000, WalDialect.PUT_DELETE);
        try {
            storage.load();
            Map<String, Object> op = new LinkedHashMap<>();
            op.put("name", "operation-retired");
            op.put("operationType", "SET_LOCATIONS");
            op.put("status", "RUNNING");
            op.put("zone", "us-central1-a");
            op.put("location", "us-central1-a");
            op.put("targetLink", "https://container.googleapis.com/v1/projects/demo-project/locations/us-central1-a/clusters/c1");
            op.put("selfLink", "https://container.googleapis.com/v1/projects/demo-project/locations/us-central1-a/operations/operation-retired");
            op.put("startTime", "2026-01-02T03:04:05Z");
            storage.put(OP_RETIRED, op);
            return Files.readAllBytes(log);
        } finally {
            storage.shutdown();
        }
    }

    static byte[] writePersistent(Path file) throws IOException {
        PersistentStorage<String, Fixture> storage = new PersistentStorage<>(file, FIXTURE_MAP);
        storage.load();
        storage.put(ALPHA, alpha());
        storage.put(BETA, betaV2());
        storage.put(ORDERS, orders());
        return Files.readAllBytes(file);
    }

    // --- The stored records. ---

    /** A stored value that carries several services' stored models, so one store covers their formats. */
    public static class Fixture {
        private String name;
        private Instant createdAt;
        private String note;
        private long sizeBytes;
        private byte[] payload;
        private StoredCredentialToken token;
        private GcsObjectMeta objectMeta;
        private StoredDocument document;
        private StoredTableData tableData;
        private Table table;

        public Fixture() {
        }

        public String getName() { return name; }
        public void setName(String name) { this.name = name; }

        public Instant getCreatedAt() { return createdAt; }
        public void setCreatedAt(Instant createdAt) { this.createdAt = createdAt; }

        public String getNote() { return note; }
        public void setNote(String note) { this.note = note; }

        public long getSizeBytes() { return sizeBytes; }
        public void setSizeBytes(long sizeBytes) { this.sizeBytes = sizeBytes; }

        public byte[] getPayload() { return payload; }
        public void setPayload(byte[] payload) { this.payload = payload; }

        public StoredCredentialToken getToken() { return token; }
        public void setToken(StoredCredentialToken token) { this.token = token; }

        public GcsObjectMeta getObjectMeta() { return objectMeta; }
        public void setObjectMeta(GcsObjectMeta objectMeta) { this.objectMeta = objectMeta; }

        public StoredDocument getDocument() { return document; }
        public void setDocument(StoredDocument document) { this.document = document; }

        public StoredTableData getTableData() { return tableData; }
        public void setTableData(StoredTableData tableData) { this.tableData = tableData; }

        public Table getTable() { return table; }
        public void setTable(Table table) { this.table = table; }
    }

    static StoredOperation currentOperation() {
        StoredOperation op = new StoredOperation("operation-current", OperationType.UPGRADE_NODES, "DONE",
                "us-central1-a",
                "https://container.googleapis.com/v1/projects/demo-project/locations/us-central1-a/clusters/c1/nodePools/p1",
                "https://container.googleapis.com/v1/projects/demo-project/locations/us-central1-a/operations/operation-current",
                "2026-11-30T08:15:30.123Z", "2026-11-30T08:16:00Z");
        op.setStatusMessage("node pool upgraded");
        Map<String, Object> error = new LinkedHashMap<>();
        error.put("code", 0);
        error.put("message", "");
        op.setError(error);
        return op;
    }

    static Fixture alpha() {
        Fixture f = new Fixture();
        f.setName("alpha");
        f.setCreatedAt(Instant.parse("2026-11-30T08:15:30.123456789Z"));
        f.setNote(null);
        f.setSizeBytes(5_000_000_000L);
        f.setPayload(new byte[] {0, 1, 2, (byte) 0x7f, (byte) 0x80, (byte) 0xff, 'g', 'c', 'p'});
        f.setToken(new StoredCredentialToken("ya29.alpha-token", StoredCredentialToken.TokenKind.DOWNSCOPED,
                Instant.parse("2026-12-01T00:00:00Z"), null, "sa@demo-project.iam.gserviceaccount.com",
                List.of("principalSet://iam.googleapis.com/projects/1/locations/global/workloadIdentityPools/p/*"),
                List.of(legacyRule("assets", "images/", "inRole:roles/storage.objectViewer"))));
        f.setObjectMeta(objectMeta());
        f.setDocument(document());
        return f;
    }

    /** A CAB rule as 0.14.0 stored it: one object prefix, before conditions kept their alternatives. */
    static CredentialAccessBoundaryRule legacyRule(String bucket, String objectPrefix, String permission) {
        CredentialAccessBoundaryRule rule = new CredentialAccessBoundaryRule();
        rule.setBucket(bucket);
        rule.setObjectPrefix(objectPrefix);
        rule.setAvailablePermissions(List.of(permission));
        return rule;
    }

    static Fixture betaV1() {
        Fixture f = new Fixture();
        f.setName("beta");
        f.setCreatedAt(Instant.parse("2026-01-02T03:04:05Z"));
        f.setNote("first version");
        f.setSizeBytes(1);
        StoredCredentialToken token = new StoredCredentialToken("ya29.beta-token",
                StoredCredentialToken.TokenKind.IMPERSONATED, Instant.parse("2026-01-02T04:04:05.500Z"),
                "ya29.source", "beta@demo-project.iam.gserviceaccount.com", List.of());
        f.setToken(token);
        return f;
    }

    static Fixture betaV2() {
        Fixture f = betaV1();
        f.setNote("second version");
        f.setSizeBytes(2);
        f.getToken().setRevoked(true);
        f.getToken().setExpireTime(null);
        return f;
    }

    static Fixture orders() {
        Fixture f = new Fixture();
        f.setName("orders");
        f.setCreatedAt(Instant.parse("1970-01-01T00:00:00Z"));
        f.setPayload(new byte[0]);
        f.setTableData(tableData());
        f.setTable(table());
        return f;
    }

    private static GcsObjectMeta objectMeta() {
        GcsObjectMeta meta = new GcsObjectMeta();
        meta.setId("assets/images/logo.png/1764490530123456");
        meta.setName("images/logo.png");
        meta.setBucket("assets");
        meta.setGeneration("1764490530123456");
        meta.setContentType("image/png");
        meta.setStorageClass("STANDARD");
        meta.setSize("9");
        meta.setTimeCreated("2026-11-30T08:15:30.123Z");
        meta.setUpdated("2026-11-30T08:15:30.123Z");
        meta.setCrc32c("AAAAAA==");
        meta.setMd5Hash("1B2M2Y8AsgTpgAmY7PhCfg==");
        meta.setEtag("CICAgICAgICAAQ==");
        Map<String, String> metadata = new LinkedHashMap<>();
        metadata.put("owner", "team-a");
        metadata.put("empty", "");
        meta.setMetadata(metadata);
        return meta;
    }

    private static StoredDocument document() {
        Map<String, StoredValue> fields = new LinkedHashMap<>();
        fields.put("title", value("string", v -> v.setStringValue("Hello, été ☃")));
        fields.put("count", value("integer", v -> v.setIntegerValue(9_007_199_254_740_993L)));
        fields.put("ratio", value("double", v -> v.setDoubleValue(0.1)));
        fields.put("large", value("double", v -> v.setDoubleValue(1.5e300)));
        fields.put("done", value("boolean", v -> v.setBooleanValue(false)));
        fields.put("nothing", value("null", v -> { }));
        fields.put("at", value("timestamp", v -> v.setStringValue("2026-11-30T08:15:30.123456Z")));
        fields.put("blob", value("bytes", v -> v.setStringValue("AAEC/w==")));
        StoredValue element = value("integer", v -> v.setIntegerValue(7L));
        fields.put("list", value("array", v -> v.setArrayValue(new ArrayList<>(List.of(element)))));
        Map<String, StoredValue> nested = new LinkedHashMap<>();
        nested.put("inner", value("string", v -> v.setStringValue("x")));
        fields.put("map", value("map", v -> v.setMapValue(nested)));
        return new StoredDocument("projects/demo-project/databases/(default)/documents/users/alice",
                "2026-11-30T08:15:30.123456Z", "2026-11-30T08:15:31Z", fields);
    }

    private static StoredValue value(String type, Consumer<StoredValue> init) {
        StoredValue value = new StoredValue();
        value.setType(type);
        init.accept(value);
        return value;
    }

    private static StoredTableData tableData() {
        StoredTableData data = new StoredTableData();
        data.setRows(new ArrayList<>(List.of(row())));
        Map<String, List<Map<String, Object>>> partitions = new LinkedHashMap<>();
        Map<String, Object> partitionRow = new LinkedHashMap<>();
        partitionRow.put("order_id", 2002);
        partitions.put("20261130", new ArrayList<>(List.of(partitionRow)));
        data.setPartitionRows(partitions);
        Map<String, Long> streamRows = new LinkedHashMap<>();
        streamRows.put("projects/other-project/datasets/sales/tables/orders/streams/_default", 3L);
        data.setStreamRows(streamRows);
        return data;
    }

    /** Every value keeps its Java type through both JSON and CBOR, so the loaded row equals this one. */
    private static Map<String, Object> row() {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("order_id", 1001);
        row.put("big", 9_007_199_254_740_993L);
        row.put("huge", new BigInteger("123456789012345678901234567890"));
        row.put("price", 19.99);
        row.put("tiny", 1.0e-7);
        row.put("whole", 3.0);
        row.put("active", true);
        row.put("missing", null);
        row.put("amount", "123.45");
        row.put("tags", new ArrayList<>(List.of("a", "b")));
        Map<String, Object> nested = new LinkedHashMap<>();
        nested.put("k", "v");
        nested.put("n", 1.5e10);
        row.put("nested", nested);
        return row;
    }

    private static Table table() {
        Table table = new Table();
        table.setId("other-project:sales.orders");
        table.setEtag("etag-1");
        TableReference reference = new TableReference();
        reference.setProjectId("other-project");
        reference.setDatasetId("sales");
        reference.setTableId("orders");
        table.setTableReference(reference);
        TableFieldSchema id = new TableFieldSchema();
        id.setName("order_id");
        id.setType("INTEGER");
        id.setMode("REQUIRED");
        TableFieldSchema item = new TableFieldSchema();
        item.setName("sku");
        item.setType("STRING");
        TableFieldSchema items = new TableFieldSchema();
        items.setName("items");
        items.setType("RECORD");
        items.setMode("REPEATED");
        items.setFields(new ArrayList<>(List.of(item)));
        TableSchema schema = new TableSchema();
        schema.setFields(new ArrayList<>(List.of(id, items)));
        table.setSchema(schema);
        Map<String, String> labels = new LinkedHashMap<>();
        labels.put("env", "dev");
        table.setLabels(labels);
        table.setNumRows("2");
        table.setCreationTime("1764490530123");
        table.setLastModifiedTime("1764490530123");
        table.setLocation("US");
        Map<String, Object> partitioning = new LinkedHashMap<>();
        partitioning.put("type", "DAY");
        partitioning.put("field", null);
        table.setExtra("timePartitioning", partitioning);
        table.setExtra("expirationTime", "1767225600000");
        table.setExtra("requirePartitionFilter", false);
        return table;
    }

    // --- Assertions. ---

    private static void assertFinalState(StorageBackend<String, Fixture> storage) {
        assertEquals(Set.of(BETA, ORDERS), storage.keys());
        assertFixture(betaV2(), storage.get(BETA).orElseThrow());
        assertFixture(orders(), storage.get(ORDERS).orElseThrow());
    }

    private static void assertPersistentState(StorageBackend<String, Fixture> storage) {
        assertEquals(Set.of(ALPHA, BETA, ORDERS), storage.keys());
        assertFixture(alpha(), storage.get(ALPHA).orElseThrow());
        assertFixture(betaV2(), storage.get(BETA).orElseThrow());
        assertFixture(orders(), storage.get(ORDERS).orElseThrow());
    }

    private static void assertOperation(StoredOperation expected, StoredOperation actual) {
        assertEquals(expected.getName(), actual.getName());
        assertEquals(expected.getOperationType(), actual.getOperationType());
        assertEquals(expected.getStatus(), actual.getStatus());
        assertEquals(expected.getZone(), actual.getZone());
        assertEquals(expected.getLocation(), actual.getLocation());
        assertEquals(expected.getTargetLink(), actual.getTargetLink());
        assertEquals(expected.getSelfLink(), actual.getSelfLink());
        assertEquals(expected.getStartTime(), actual.getStartTime());
        assertEquals(expected.getEndTime(), actual.getEndTime());
        assertEquals(expected.getStatusMessage(), actual.getStatusMessage());
        assertEquals(expected.getError(), actual.getError());
    }

    private static void assertFixture(Fixture expected, Fixture actual) {
        assertEquals(expected.getName(), actual.getName());
        assertEquals(expected.getCreatedAt(), actual.getCreatedAt());
        assertEquals(expected.getNote(), actual.getNote());
        assertEquals(expected.getSizeBytes(), actual.getSizeBytes());
        assertArrayEquals(expected.getPayload(), actual.getPayload());
        assertToken(expected.getToken(), actual.getToken());
        assertObjectMeta(expected.getObjectMeta(), actual.getObjectMeta());
        assertDocument(expected.getDocument(), actual.getDocument());
        assertTableData(expected.getTableData(), actual.getTableData());
        assertTable(expected.getTable(), actual.getTable());
    }

    private static void assertToken(StoredCredentialToken expected, StoredCredentialToken actual) {
        if (expected == null) {
            assertNull(actual);
            return;
        }
        assertNotNull(actual);
        assertEquals(expected.getTokenValue(), actual.getTokenValue());
        assertEquals(expected.getTokenKind(), actual.getTokenKind());
        assertEquals(expected.getExpireTime(), actual.getExpireTime());
        assertEquals(expected.getSourceToken(), actual.getSourceToken());
        assertEquals(expected.getPrincipal(), actual.getPrincipal());
        assertEquals(expected.getPrincipalSets(), actual.getPrincipalSets());
        assertEquals(expected.isRevoked(), actual.isRevoked());
        assertEquals(expected.getGcsRules().size(), actual.getGcsRules().size());
        for (int i = 0; i < expected.getGcsRules().size(); i++) {
            CredentialAccessBoundaryRule e = expected.getGcsRules().get(i);
            CredentialAccessBoundaryRule a = actual.getGcsRules().get(i);
            assertEquals(e.getBucket(), a.getBucket());
            assertEquals(e.getObjectPrefix(), a.getObjectPrefix());
            assertEquals(e.getConditions(), a.getConditions());
            assertEquals(e.getAvailablePermissions(), a.getAvailablePermissions());
        }
    }

    private static void assertObjectMeta(GcsObjectMeta expected, GcsObjectMeta actual) {
        if (expected == null) {
            assertNull(actual);
            return;
        }
        assertNotNull(actual);
        assertEquals(expected.getKind(), actual.getKind());
        assertEquals(expected.getId(), actual.getId());
        assertEquals(expected.getName(), actual.getName());
        assertEquals(expected.getBucket(), actual.getBucket());
        assertEquals(expected.getGeneration(), actual.getGeneration());
        assertEquals(expected.getMetageneration(), actual.getMetageneration());
        assertEquals(expected.getContentType(), actual.getContentType());
        assertEquals(expected.getStorageClass(), actual.getStorageClass());
        assertEquals(expected.getSize(), actual.getSize());
        assertEquals(expected.getTimeCreated(), actual.getTimeCreated());
        assertEquals(expected.getUpdated(), actual.getUpdated());
        assertEquals(expected.getCrc32c(), actual.getCrc32c());
        assertEquals(expected.getMd5Hash(), actual.getMd5Hash());
        assertEquals(expected.getComponentCount(), actual.getComponentCount());
        assertEquals(expected.getEtag(), actual.getEtag());
        assertEquals(expected.getContentDisposition(), actual.getContentDisposition());
        assertEquals(expected.getMetadata(), actual.getMetadata());
        assertEquals(expected.getCustomerEncryption(), actual.getCustomerEncryption());
    }

    private static void assertDocument(StoredDocument expected, StoredDocument actual) {
        if (expected == null) {
            assertNull(actual);
            return;
        }
        assertNotNull(actual);
        assertEquals(expected.getName(), actual.getName());
        assertEquals(expected.getCreateTime(), actual.getCreateTime());
        assertEquals(expected.getUpdateTime(), actual.getUpdateTime());
        assertEquals(List.copyOf(expected.getFields().keySet()), List.copyOf(actual.getFields().keySet()));
        expected.getFields().forEach((key, value) -> assertValue(value, actual.getFields().get(key)));
    }

    private static void assertValue(StoredValue expected, StoredValue actual) {
        assertNotNull(actual);
        assertEquals(expected.getType(), actual.getType());
        assertEquals(expected.getBooleanValue(), actual.getBooleanValue());
        assertEquals(expected.getIntegerValue(), actual.getIntegerValue());
        assertEquals(expected.getDoubleValue(), actual.getDoubleValue());
        assertEquals(expected.getStringValue(), actual.getStringValue());
        if (expected.getArrayValue() == null) {
            assertNull(actual.getArrayValue());
        } else {
            assertEquals(expected.getArrayValue().size(), actual.getArrayValue().size());
            for (int i = 0; i < expected.getArrayValue().size(); i++) {
                assertValue(expected.getArrayValue().get(i), actual.getArrayValue().get(i));
            }
        }
        if (expected.getMapValue() == null) {
            assertNull(actual.getMapValue());
        } else {
            assertEquals(expected.getMapValue().keySet(), actual.getMapValue().keySet());
            expected.getMapValue().forEach((key, value) -> assertValue(value, actual.getMapValue().get(key)));
        }
        assertEquals(expected.toProto(), actual.toProto());
    }

    private static void assertTableData(StoredTableData expected, StoredTableData actual) {
        if (expected == null) {
            assertNull(actual);
            return;
        }
        assertNotNull(actual);
        // Map.equals compares values with equals(), so an Integer read back as a Long, or a Double
        // read back as a BigDecimal, fails here.
        assertEquals(expected.getRows(), actual.getRows());
        assertEquals(expected.getPartitionRows(), actual.getPartitionRows());
        assertEquals(expected.getStreamRows(), actual.getStreamRows());
        assertFalse(actual.getRows().isEmpty());
    }

    private static void assertTable(Table expected, Table actual) {
        if (expected == null) {
            assertNull(actual);
            return;
        }
        assertNotNull(actual);
        assertEquals(expected.getKind(), actual.getKind());
        assertEquals(expected.getId(), actual.getId());
        assertEquals(expected.getEtag(), actual.getEtag());
        assertEquals(expected.getType(), actual.getType());
        assertEquals(expected.getTableReference().getProjectId(), actual.getTableReference().getProjectId());
        assertEquals(expected.getTableReference().getDatasetId(), actual.getTableReference().getDatasetId());
        assertEquals(expected.getTableReference().getTableId(), actual.getTableReference().getTableId());
        assertFields(expected.getSchema().getFields(), actual.getSchema().getFields());
        assertEquals(expected.getLabels(), actual.getLabels());
        assertEquals(expected.getNumRows(), actual.getNumRows());
        assertEquals(expected.getCreationTime(), actual.getCreationTime());
        assertEquals(expected.getLastModifiedTime(), actual.getLastModifiedTime());
        assertEquals(expected.getLocation(), actual.getLocation());
        assertEquals(expected.getExtra(), actual.getExtra());
    }

    private static void assertFields(List<TableFieldSchema> expected, List<TableFieldSchema> actual) {
        if (expected == null) {
            assertNull(actual);
            return;
        }
        assertEquals(expected.size(), actual.size());
        for (int i = 0; i < expected.size(); i++) {
            assertEquals(expected.get(i).getName(), actual.get(i).getName());
            assertEquals(expected.get(i).getType(), actual.get(i).getType());
            assertEquals(expected.get(i).getMode(), actual.get(i).getMode());
            assertEquals(expected.get(i).getDescription(), actual.get(i).getDescription());
            assertFields(expected.get(i).getFields(), actual.get(i).getFields());
        }
    }

    /** The records of a version 1 log: the bytes after its header, which must be floci-core's. */
    private static byte[] records(byte[] log) {
        assertArrayEquals(WalFormat.header(), Arrays.copyOf(log, WalFormat.HEADER_LENGTH), "version 1 WAL header");
        return Arrays.copyOfRange(log, WalFormat.HEADER_LENGTH, log.length);
    }

    /** Applies the batch over the snapshot-less store {@code ALPHA} lives in and checks a reload of the log. */
    private void assertBatchReplays(StorageBatch<String, Fixture> batch, Set<String> keys) throws IOException {
        Path dir = tempDir.resolve("replay");
        Path snapshot = dir.resolve("replay-snapshot.json");
        Path log = dir.resolve("replay.wal");
        WalStorage<String, Fixture> writer = new WalStorage<>(snapshot, log, FIXTURE_MAP, 3_600_000,
                WalDialect.PUT_DELETE);
        try {
            writer.load();
            writer.put(ALPHA, alpha());
            writer.apply(batch);
            byte[] written = Files.readAllBytes(log);
            WalStorage<String, Fixture> reader = new WalStorage<>(dir.resolve("copy-snapshot.json"),
                    dir.resolve("copy.wal"), FIXTURE_MAP, 3_600_000, WalDialect.PUT_DELETE);
            Files.write(dir.resolve("copy.wal"), written);
            try {
                reader.load();
                assertEquals(keys, reader.keys());
                for (String key : keys) {
                    assertNotNull(reader.get(key).orElseThrow());
                }
            } finally {
                reader.shutdown();
            }
        } finally {
            writer.shutdown();
        }
    }

    // --- Fixture files. ---

    /** One WAL record; for a PUT, {@code payload} is the key bytes followed by the value bytes. */
    private record WalRecord(byte op, byte[] payload) {}

    private static List<WalRecord> parseWal(byte[] log) throws IOException {
        List<WalRecord> records = new ArrayList<>();
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(log))) {
            while (in.available() > 0) {
                byte op = in.readByte();
                if (op == WalFormat.OP_PUT) {
                    byte[] key = readFrame(in);
                    byte[] value = readFrame(in);
                    byte[] both = new byte[key.length + value.length];
                    System.arraycopy(key, 0, both, 0, key.length);
                    System.arraycopy(value, 0, both, key.length, value.length);
                    records.add(new WalRecord(op, both));
                } else if (op == WalFormat.OP_DELETE) {
                    records.add(new WalRecord(op, readFrame(in)));
                } else {
                    throw new IOException("Unknown WAL op byte " + op);
                }
            }
        }
        return records;
    }

    private static byte[] readFrame(DataInputStream in) throws IOException {
        int length = in.readInt();
        byte[] bytes = in.readNBytes(length);
        if (bytes.length < length) {
            throw new EOFException("Truncated WAL record");
        }
        return bytes;
    }

    private static List<String> sorted(List<String> values) {
        return values.stream().sorted().toList();
    }

    private static byte[] resource(String name) throws IOException {
        try (InputStream in = StorageFormatGoldenTest.class.getResourceAsStream(name)) {
            assertNotNull(in, "missing test resource " + name);
            return in.readAllBytes();
        }
    }

    /** The bytes with CRLF line endings turned into LF, for comparing pretty-printed JSON. */
    private static byte[] lf(byte[] bytes) {
        return new String(bytes, StandardCharsets.UTF_8).replace("\r\n", "\n").getBytes(StandardCharsets.UTF_8);
    }

    private static String sha256(byte[] bytes) throws NoSuchAlgorithmException {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }
}
