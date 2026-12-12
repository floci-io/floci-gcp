package io.floci.gcp.services.bigtable;

import com.google.bigtable.admin.v2.ChangeStreamConfig;
import com.google.bigtable.admin.v2.CheckConsistencyRequest;
import com.google.bigtable.admin.v2.ColumnFamily;
import com.google.bigtable.admin.v2.CreateTableRequest;
import com.google.bigtable.admin.v2.DeleteTableRequest;
import com.google.bigtable.admin.v2.GcRule;
import com.google.bigtable.admin.v2.GenerateConsistencyTokenRequest;
import com.google.bigtable.admin.v2.GetTableRequest;
import com.google.bigtable.admin.v2.ListTablesRequest;
import com.google.bigtable.admin.v2.ListTablesResponse;
import com.google.bigtable.admin.v2.ModifyColumnFamiliesRequest;
import com.google.bigtable.admin.v2.ModifyColumnFamiliesRequest.Modification;
import com.google.bigtable.admin.v2.Table;
import com.google.bigtable.admin.v2.TieredStorageConfig;
import com.google.bigtable.admin.v2.TieredStorageRule;
import com.google.bigtable.admin.v2.Type;
import com.google.bigtable.admin.v2.UpdateTableMetadata;
import com.google.bigtable.admin.v2.UpdateTableRequest;
import com.google.longrunning.Operation;
import com.google.protobuf.ByteString;
import com.google.protobuf.Duration;
import com.google.protobuf.FieldMask;
import com.google.protobuf.InvalidProtocolBufferException;
import com.google.protobuf.util.Durations;
import com.google.protobuf.util.FieldMaskUtil;
import io.floci.core.storage.InMemoryStorage;
import io.floci.core.storage.StorageFactory;
import io.floci.gcp.config.EmulatorConfig;
import io.floci.gcp.core.common.GcpException;
import io.floci.gcp.core.storage.StorageFactoryProducer;
import io.grpc.Status;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class BigtableTableServiceTest {

    private static final String INSTANCE = "projects/p1/instances/i1";

    private final BigtableTableService service = new BigtableTableService(new InMemoryStorage<>());

    @Test
    void createTableDefaultsToMillisSortsFamiliesAndTruncatesMaxAge() {
        Table created = create("t1", Table.newBuilder()
                .putColumnFamilies("zeta", ColumnFamily.getDefaultInstance())
                .putColumnFamilies("alpha", family(GcRule.newBuilder()
                        .setMaxAge(Duration.newBuilder().setSeconds(1).setNanos(123_456_789)).build()))
                .build());

        assertEquals(INSTANCE + "/tables/t1", created.getName());
        assertEquals(Table.TimestampGranularity.MILLIS, created.getGranularity());
        assertEquals(List.of("alpha", "zeta"), List.copyOf(created.getColumnFamiliesMap().keySet()));
        assertEquals(123_456_000, created.getColumnFamiliesOrThrow("alpha").getGcRule().getMaxAge().getNanos());
    }

    @Test
    void createTableKeepsMicrosGranularityAndDeletionProtection() {
        Table created = create("t1", Table.newBuilder()
                .setGranularity(Table.TimestampGranularity.MICROS).setDeletionProtection(true).build());

        assertEquals(Table.TimestampGranularity.MICROS, created.getGranularity());
        assertTrue(created.getDeletionProtection());
    }

    @Test
    void createTableTwiceIsAlreadyExists() {
        create("t1", Table.getDefaultInstance());

        assertCode(Status.Code.ALREADY_EXISTS, () -> create("t1", Table.getDefaultInstance()));
    }

    @Test
    void createTableRejectsInvalidIdsAndParents() {
        for (String id : List.of("", "a/b", "-abc", "x".repeat(51))) {
            assertCode(Status.Code.INVALID_ARGUMENT, () -> create(id, Table.getDefaultInstance()));
        }
        assertDoesNotThrow(() -> create("x".repeat(50), Table.getDefaultInstance()));
        assertCode(Status.Code.INVALID_ARGUMENT, () -> service.createTable(CreateTableRequest.newBuilder()
                .setParent("projects/p1").setTableId("t1").setTable(Table.getDefaultInstance()).build()));
        assertCode(Status.Code.INVALID_ARGUMENT, () -> service.createTable(CreateTableRequest.newBuilder()
                .setParent(INSTANCE).setTableId("t1").build()));
    }

    @Test
    void createTableRejectsInvalidFamilies() {
        assertCode(Status.Code.INVALID_ARGUMENT, () -> create("t1", Table.newBuilder()
                .putColumnFamilies("bad:fam", ColumnFamily.getDefaultInstance()).build()));
        assertCode(Status.Code.INVALID_ARGUMENT, () -> create("t1", Table.newBuilder()
                .putColumnFamilies("f".repeat(65), ColumnFamily.getDefaultInstance()).build()));
        assertCode(Status.Code.INVALID_ARGUMENT, () -> create("t1", Table.newBuilder()
                .putColumnFamilies("cf", family(GcRule.newBuilder().setMaxNumVersions(0).build())).build()));
        assertCode(Status.Code.INVALID_ARGUMENT, () -> create("t1", Table.newBuilder()
                .putColumnFamilies("cf", family(GcRule.newBuilder().setUnion(GcRule.Union.newBuilder()
                        .addRules(GcRule.newBuilder().setMaxAge(Duration.newBuilder().setNanos(999_999))))
                        .build())).build()));
        assertCode(Status.Code.UNIMPLEMENTED, () -> create("t1", Table.newBuilder()
                .putColumnFamilies("cf", ColumnFamily.newBuilder().setValueType(Type.newBuilder()
                        .setAggregateType(Type.Aggregate.getDefaultInstance())).build()).build()));
        assertCode(Status.Code.NOT_FOUND, () -> get("t1", Table.View.NAME_ONLY));
    }

    @Test
    void getTableHonorsTheView() {
        create("t1", Table.newBuilder().putColumnFamilies("cf", ColumnFamily.getDefaultInstance()).build());

        Table schema = get("t1", Table.View.VIEW_UNSPECIFIED);
        assertEquals(INSTANCE + "/tables/t1", schema.getName());
        assertTrue(schema.containsColumnFamilies("cf"));
        assertEquals(Table.TimestampGranularity.MILLIS, schema.getGranularity());

        assertEquals(Table.newBuilder().setName(INSTANCE + "/tables/t1").build(), get("t1", Table.View.NAME_ONLY));
        assertEquals(schema, get("t1", Table.View.FULL));
    }

    @Test
    void getTableMissingIsNotFoundAndMalformedIsInvalid() {
        assertCode(Status.Code.NOT_FOUND, () -> get("nope", Table.View.VIEW_UNSPECIFIED));
        assertCode(Status.Code.INVALID_ARGUMENT, () -> service.getTable(GetTableRequest.newBuilder()
                .setName("garbage").build()));
    }

    @Test
    void listTablesIsSortedNameOnlyAndScopedToTheInstance() {
        create("b", Table.newBuilder().putColumnFamilies("cf", ColumnFamily.getDefaultInstance()).build());
        create("a", Table.getDefaultInstance());
        service.createTable(CreateTableRequest.newBuilder().setParent("projects/p1/instances/other")
                .setTableId("c").setTable(Table.getDefaultInstance()).build());

        ListTablesResponse response = service.listTables(ListTablesRequest.newBuilder().setParent(INSTANCE).build());

        assertEquals(List.of(Table.newBuilder().setName(INSTANCE + "/tables/a").build(),
                Table.newBuilder().setName(INSTANCE + "/tables/b").build()), response.getTablesList());
        assertEquals("", response.getNextPageToken());
    }

    @Test
    void listTablesPaginatesWithTheFirstPageSize() {
        for (String id : List.of("t3", "t1", "t5", "t2", "t4")) {
            create(id, Table.getDefaultInstance());
        }

        ListTablesResponse first = list(2, "");
        ListTablesResponse second = list(0, first.getNextPageToken());
        ListTablesResponse third = list(2, second.getNextPageToken());

        assertEquals(List.of("t1", "t2"), ids(first));
        assertEquals(List.of("t3", "t4"), ids(second));
        assertEquals(List.of("t5"), ids(third));
        assertEquals("", third.getNextPageToken());
        assertCode(Status.Code.INVALID_ARGUMENT, () -> list(3, first.getNextPageToken()));
        assertCode(Status.Code.INVALID_ARGUMENT, () -> list(-1, ""));
        assertCode(Status.Code.INVALID_ARGUMENT, () -> list(0, "not a token"));
        assertCode(Status.Code.INVALID_ARGUMENT, () -> service.listTables(ListTablesRequest.newBuilder()
                .setParent(INSTANCE + "-other").setPageToken(first.getNextPageToken()).build()));
    }

    @Test
    void updateTableReturnsACompletedOperation() throws InvalidProtocolBufferException {
        create("t1", Table.getDefaultInstance());

        Operation operation = update(Table.newBuilder().setName(name("t1")).setDeletionProtection(true).build(),
                "deletion_protection");

        assertTrue(operation.getDone());
        assertTrue(operation.getName().startsWith("operations/" + name("t1") + "/operations/"));
        assertEquals(name("t1"), operation.getMetadata().unpack(UpdateTableMetadata.class).getName());
        Table updated = operation.getResponse().unpack(Table.class);
        assertEquals(name("t1"), updated.getName());
        assertTrue(updated.getDeletionProtection());
        assertTrue(get("t1", Table.View.SCHEMA_VIEW).getDeletionProtection());
    }

    @Test
    void updateTableSetsAndClearsChangeStreamConfig() throws InvalidProtocolBufferException {
        create("t1", Table.getDefaultInstance());
        ChangeStreamConfig config = ChangeStreamConfig.newBuilder()
                .setRetentionPeriod(Duration.newBuilder().setSeconds(172_800)).build();

        Table set = update(Table.newBuilder().setName(name("t1")).setChangeStreamConfig(config).build(),
                "change_stream_config.retention_period").getResponse().unpack(Table.class);
        Table cleared = update(Table.newBuilder().setName(name("t1")).build(), "change_stream_config")
                .getResponse().unpack(Table.class);

        assertEquals(config, set.getChangeStreamConfig());
        assertFalse(cleared.hasChangeStreamConfig());
    }

    @Test
    void updateTableAppliesEachPathLikeFieldMaskUtil() throws InvalidProtocolBufferException {
        Duration day = Duration.newBuilder().setSeconds(86_400).build();
        Duration week = Duration.newBuilder().setSeconds(604_800).build();
        List<Table> variants = List.of(Table.getDefaultInstance(),
                Table.newBuilder().setDeletionProtection(true)
                        .setChangeStreamConfig(ChangeStreamConfig.getDefaultInstance())
                        .setAutomatedBackupPolicy(Table.AutomatedBackupPolicy.getDefaultInstance()).build(),
                Table.newBuilder().setChangeStreamConfig(ChangeStreamConfig.newBuilder().setRetentionPeriod(day))
                        .setAutomatedBackupPolicy(Table.AutomatedBackupPolicy.newBuilder().setRetentionPeriod(week)
                                .setFrequency(day).addLocations("projects/p/locations/a").setKeepHotDuration(day)
                                .setDisabled(true))
                        .setTieredStorageConfig(TieredStorageConfig.newBuilder().setInfrequentAccess(
                                TieredStorageRule.newBuilder().setIncludeIfOlderThan(week))).build(),
                Table.newBuilder().setChangeStreamConfig(ChangeStreamConfig.newBuilder().setRetentionPeriod(week))
                        .setAutomatedBackupPolicy(Table.AutomatedBackupPolicy.newBuilder()
                                .setRetentionPeriod(Durations.fromDays(30)).setKeepHotDuration(week)
                                .addLocations("projects/p/locations/b").addLocations("projects/p/locations/c"))
                        .setTieredStorageConfig(TieredStorageConfig.getDefaultInstance())
                        .build());
        FieldMaskUtil.MergeOptions replace = new FieldMaskUtil.MergeOptions().setReplaceMessageFields(true)
                .setReplacePrimitiveFields(true).setReplaceRepeatedFields(true);
        List<String> paths = List.of("deletion_protection", "change_stream_config",
                "change_stream_config.retention_period", "automated_backup_policy",
                "automated_backup_policy.retention_period", "automated_backup_policy.frequency",
                "automated_backup_policy.locations", "automated_backup_policy.keep_hot_duration",
                "automated_backup_policy.disabled", "tiered_storage_config");
        int tableNumber = 0;
        for (Table current : variants) {
            for (Table requested : variants) {
                for (String path : paths) {
                    String tableId = "t" + tableNumber++;
                    create(tableId, Table.getDefaultInstance());
                    Table.Builder expected = current.toBuilder();
                    FieldMaskUtil.merge(FieldMask.newBuilder().addPaths(path).build(), requested, expected, replace);
                    if (rejected(current) != null) {
                        assertCode(rejected(current), () -> update(current.toBuilder().setName(name(tableId))
                                .build(), "deletion_protection", "change_stream_config", "automated_backup_policy",
                                "tiered_storage_config"));
                        continue;
                    }
                    update(current.toBuilder().setName(name(tableId)).build(), "deletion_protection",
                            "change_stream_config", "automated_backup_policy", "tiered_storage_config");
                    if (rejected(expected.build()) != null) {
                        assertCode(rejected(expected.build()), () -> update(requested.toBuilder()
                                .setName(name(tableId)).build(), path), path + " from " + current + " to "
                                + requested);
                        continue;
                    }

                    Table updated = update(requested.toBuilder().setName(name(tableId)).build(), path)
                            .getResponse().unpack(Table.class);

                    assertEquals(expected.setName(name(tableId)).build(),
                            updated.toBuilder().clearGranularity().build(), path + " from " + current + " to "
                                    + requested);
                }
            }
        }
    }

    /** The code Bigtable rejects a table's backup settings with, or null. */
    private static Status.Code rejected(Table table) {
        Table.AutomatedBackupPolicy policy = table.getAutomatedBackupPolicy();
        if (policy.getDisabled()) {
            return Status.Code.UNIMPLEMENTED;
        }
        if (policy.hasKeepHotDuration() && table.hasTieredStorageConfig()) {
            return Status.Code.INVALID_ARGUMENT;
        }
        return null;
    }

    @Test
    void durationsOutsideTheProtosRangesAreRejectedWithBigtablesMessages() {
        Duration twelveHours = Durations.fromHours(12);
        assertEquals("Change stream config has an input retention period 192h, which is out of the desired range"
                + " of [24h, 168h].", invalidMessage(() -> create("t1", Table.newBuilder().setChangeStreamConfig(
                ChangeStreamConfig.newBuilder().setRetentionPeriod(Durations.fromDays(8))).build())));
        assertEquals("Automated backup policy has an input retention period 24h, which is out of the desired range"
                + " of [72h, 2160h].", invalidMessage(() -> create("t1", Table.newBuilder().setAutomatedBackupPolicy(
                Table.AutomatedBackupPolicy.newBuilder().setRetentionPeriod(Durations.fromDays(1))).build())));
        assertEquals("Automated backup policy has an invalid input frequency 12h. The allowed values are [24h]",
                invalidMessage(() -> create("t1", Table.newBuilder().setAutomatedBackupPolicy(
                        Table.AutomatedBackupPolicy.newBuilder().setFrequency(twelveHours)).build())));
        assertEquals("keep_hot_duration must be between 24h and 240h, but was 12h.", invalidMessage(() ->
                create("t1", Table.newBuilder().setAutomatedBackupPolicy(Table.AutomatedBackupPolicy.newBuilder()
                        .setKeepHotDuration(twelveHours)).build())));

        Duration odd = Duration.newBuilder().setSeconds(86_400).setNanos(1_999).build();
        Table created = create("t1", Table.newBuilder().setChangeStreamConfig(ChangeStreamConfig.newBuilder()
                .setRetentionPeriod(odd)).build());
        assertEquals(odd, created.getChangeStreamConfig().getRetentionPeriod());
        assertCode(Status.Code.INVALID_ARGUMENT, () -> update(Table.newBuilder().setName(name("t1"))
                .setChangeStreamConfig(ChangeStreamConfig.newBuilder().setRetentionPeriod(twelveHours)).build(),
                "change_stream_config"));
    }

    @Test
    void automatedBackupPoliciesFollowBigtablesRules() {
        assertCode(Status.Code.UNIMPLEMENTED, () -> create("t1", Table.newBuilder().setAutomatedBackupPolicy(
                Table.AutomatedBackupPolicy.newBuilder().setDisabled(true)).build()));
        assertEquals("Hot automated backups are not supported when tiered storage is enabled.", invalidMessage(() ->
                create("t1", Table.newBuilder().setAutomatedBackupPolicy(Table.AutomatedBackupPolicy.newBuilder()
                        .setKeepHotDuration(Durations.fromDays(2)))
                        .setTieredStorageConfig(TieredStorageConfig.getDefaultInstance()).build())));
        assertEquals("When parsing 'us-east1-b' : Location name expected in the form"
                + " 'projects/<project_id>/locations/<zone_id>'.", invalidMessage(() -> create("t1", Table.newBuilder()
                .setAutomatedBackupPolicy(Table.AutomatedBackupPolicy.newBuilder().addLocations("us-east1-b"))
                .build())));
    }

    @Test
    void tablesWithAChangeStreamCannotBeDeleted() {
        create("t1", Table.newBuilder().setChangeStreamConfig(ChangeStreamConfig.newBuilder()
                .setRetentionPeriod(Durations.fromDays(1))).build());

        GcpException e = assertThrows(GcpException.class, () -> delete("t1"));

        assertEquals(Status.Code.FAILED_PRECONDITION, e.getGrpcCode());
        assertEquals("Unable to delete table " + name("t1") + " because the change stream is enabled. Update the"
                + " table to disable the change stream and try again.", e.getMessage());
        update(Table.newBuilder().setName(name("t1")).build(), "change_stream_config");
        delete("t1");
    }

    @Test
    void anEmptyGcRuleIsEchoedOnCreateButNotStored() {
        Table created = create("t1", Table.newBuilder().putColumnFamilies("cf", ColumnFamily.newBuilder()
                .setGcRule(GcRule.getDefaultInstance()).build()).build());

        assertTrue(created.getColumnFamiliesOrThrow("cf").hasGcRule());
        assertFalse(service.getTable(GetTableRequest.newBuilder().setName(name("t1")).build())
                .getColumnFamiliesOrThrow("cf").hasGcRule());
    }

    @Test
    void updateTableRejectsUnsupportedMasks() {
        create("t1", Table.getDefaultInstance());
        Table table = Table.newBuilder().setName(name("t1")).build();

        assertCode(Status.Code.UNIMPLEMENTED, () -> update(table, "column_families"));
        assertCode(Status.Code.INVALID_ARGUMENT, () -> update(table));
        assertCode(Status.Code.INVALID_ARGUMENT, () -> update(table, "*"));
        assertCode(Status.Code.INVALID_ARGUMENT, () -> update(table, "granularity"));
        assertCode(Status.Code.NOT_FOUND, () -> update(Table.newBuilder().setName(name("nope")).build(),
                "deletion_protection"));
    }

    @Test
    void updateTableAddsAndRemovesButNeverChangesRowKeySchema() {
        create("t1", Table.getDefaultInstance());
        Type.Struct schema = Type.Struct.newBuilder().addFields(Type.Struct.Field.newBuilder().setFieldName("id")
                .setType(Type.newBuilder().setBytesType(Type.Bytes.getDefaultInstance()))).build();
        Type.Struct other = schema.toBuilder().setFields(0, schema.getFields(0).toBuilder().setFieldName("k"))
                .build();

        update(Table.newBuilder().setName(name("t1")).setRowKeySchema(schema).build(), "row_key_schema");

        assertCode(Status.Code.INVALID_ARGUMENT, () -> update(Table.newBuilder().setName(name("t1"))
                .setRowKeySchema(other).build(), "row_key_schema"));
        assertCode(Status.Code.INVALID_ARGUMENT, () -> update(Table.newBuilder().setName(name("t1")).build(),
                "row_key_schema"));
        service.updateTable(UpdateTableRequest.newBuilder().setTable(Table.newBuilder().setName(name("t1")))
                .setUpdateMask(FieldMask.newBuilder().addPaths("row_key_schema")).setIgnoreWarnings(true).build());
        assertFalse(get("t1", Table.View.FULL).hasRowKeySchema());
    }

    @Test
    void deletionProtectionBlocksDeleteAndFamilyDrop() {
        create("t1", Table.newBuilder().setDeletionProtection(true)
                .putColumnFamilies("cf", ColumnFamily.getDefaultInstance()).build());

        assertCode(Status.Code.FAILED_PRECONDITION, () -> delete("t1"));
        assertCode(Status.Code.FAILED_PRECONDITION, () -> modify("t1",
                Modification.newBuilder().setId("cf").setDrop(true).build()));
        assertDoesNotThrow(() -> modify("t1", Modification.newBuilder().setId("cf2")
                .setCreate(ColumnFamily.getDefaultInstance()).build()));
    }

    @Test
    void deleteTableRemovesItAndARecreatedTableGetsANewIncarnation() {
        create("t1", Table.getDefaultInstance());
        String firstToken = token("t1");

        delete("t1");

        assertCode(Status.Code.NOT_FOUND, () -> get("t1", Table.View.NAME_ONLY));
        assertCode(Status.Code.NOT_FOUND, () -> delete("t1"));
        create("t1", Table.getDefaultInstance());
        assertNotEquals(firstToken, token("t1"));
    }

    @Test
    void modifyColumnFamiliesAppliesModificationsInOrder() {
        create("t1", Table.newBuilder().putColumnFamilies("old", ColumnFamily.getDefaultInstance()).build());
        GcRule two = GcRule.newBuilder().setMaxNumVersions(2).build();

        Table modified = modify("t1",
                Modification.newBuilder().setId("new").setCreate(ColumnFamily.getDefaultInstance()).build(),
                Modification.newBuilder().setId("new").setUpdate(family(two)).build(),
                Modification.newBuilder().setId("old").setDrop(true).build());

        assertEquals(List.of("new"), List.copyOf(modified.getColumnFamiliesMap().keySet()));
        assertEquals(two, modified.getColumnFamiliesOrThrow("new").getGcRule());
        assertEquals(modified, get("t1", Table.View.SCHEMA_VIEW));
    }

    @Test
    void modifyColumnFamiliesIsAllOrNothing() {
        create("t1", Table.newBuilder().putColumnFamilies("cf", ColumnFamily.getDefaultInstance()).build());
        Table before = get("t1", Table.View.FULL);

        assertCode(Status.Code.NOT_FOUND, () -> modify("t1",
                Modification.newBuilder().setId("n1").setCreate(ColumnFamily.getDefaultInstance()).build(),
                Modification.newBuilder().setId("zz").setDrop(true).build()));
        assertCode(Status.Code.ALREADY_EXISTS, () -> modify("t1",
                Modification.newBuilder().setId("cf").setCreate(ColumnFamily.getDefaultInstance()).build()));
        assertCode(Status.Code.NOT_FOUND, () -> modify("t1",
                Modification.newBuilder().setId("zz").setUpdate(ColumnFamily.getDefaultInstance()).build()));
        assertCode(Status.Code.INVALID_ARGUMENT, () -> modify("t1"));
        assertCode(Status.Code.INVALID_ARGUMENT, () -> modify("t1", Modification.newBuilder().setId("cf").build()));
        assertCode(Status.Code.INVALID_ARGUMENT, () -> modify("t1", Modification.newBuilder().setId("cf")
                .setUpdate(ColumnFamily.getDefaultInstance())
                .setUpdateMask(FieldMask.newBuilder().addPaths("value_type")).build()));
        assertCode(Status.Code.NOT_FOUND, () -> modify("nope",
                Modification.newBuilder().setId("cf").setDrop(true).build()));
        assertEquals(before, get("t1", Table.View.FULL));
    }

    @Test
    void consistencyTokensAreConsistentForTheirTable() {
        create("t1", Table.getDefaultInstance());
        String token = token("t1");

        assertTrue(service.checkConsistency(check("t1", token)).getConsistent());
        assertCode(Status.Code.INVALID_ARGUMENT, () -> service.checkConsistency(check("t1", "bogus")));
        assertCode(Status.Code.INVALID_ARGUMENT, () -> service.checkConsistency(check("t1", "")));
        assertCode(Status.Code.NOT_FOUND, () -> service.checkConsistency(check("nope", token)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"hybrid", "wal"})
    void tablesSurviveARestart(String mode, @TempDir Path dataDir) {
        StorageFactory before = storageFactory(mode, dataDir);
        Table created = new BigtableTableService(before).createTable(CreateTableRequest.newBuilder()
                .setParent(INSTANCE).setTableId("t1")
                .setTable(Table.newBuilder().putColumnFamilies("cf", family(GcRule.newBuilder()
                        .setMaxNumVersions(3).build())).setDeletionProtection(true))
                .addInitialSplits(CreateTableRequest.Split.newBuilder().setKey(ByteString.copyFromUtf8("m")))
                .build());
        String token = token(new BigtableTableService(before), "t1");
        before.shutdownAll();
        before.releaseDataDirectory();

        StorageFactory after = storageFactory(mode, dataDir);
        BigtableTableService reloaded = new BigtableTableService(after);
        after.loadAll();

        assertEquals(created, reloaded.getTable(GetTableRequest.newBuilder().setName(name("t1"))
                .setView(Table.View.FULL).build()));
        assertEquals(List.of("m"), reloaded.requireTable(name("t1")).initialSplits().stream()
                .map(key -> new String(key, StandardCharsets.UTF_8)).toList());
        assertEquals(token, token(reloaded, "t1"));
        after.shutdownAll();
    }

    private static StorageFactory storageFactory(String mode, Path dataDir) {
        EmulatorConfig config = mock(EmulatorConfig.class);
        EmulatorConfig.StorageConfig storage = mock(EmulatorConfig.StorageConfig.class);
        EmulatorConfig.WalConfig wal = mock(EmulatorConfig.WalConfig.class);
        when(config.storage()).thenReturn(storage);
        when(storage.mode()).thenReturn(mode);
        when(storage.wal()).thenReturn(wal);
        when(wal.compactionIntervalMs()).thenReturn(30_000L);
        when(storage.persistentPath()).thenReturn(dataDir.toString());
        return StorageFactoryProducer.newStorageFactory(config, null);
    }

    private static String token(BigtableTableService tables, String tableId) {
        return tables.generateConsistencyToken(GenerateConsistencyTokenRequest.newBuilder()
                .setName(name(tableId)).build()).getConsistencyToken();
    }

    private static String name(String tableId) {
        return INSTANCE + "/tables/" + tableId;
    }

    private static ColumnFamily family(GcRule rule) {
        return ColumnFamily.newBuilder().setGcRule(rule).build();
    }

    private Table create(String tableId, Table table) {
        return service.createTable(CreateTableRequest.newBuilder().setParent(INSTANCE).setTableId(tableId)
                .setTable(table).build());
    }

    private Table get(String tableId, Table.View view) {
        return service.getTable(GetTableRequest.newBuilder().setName(name(tableId)).setView(view).build());
    }

    private static String invalidMessage(Executable call) {
        GcpException e = assertThrows(GcpException.class, call);
        assertEquals(Status.Code.INVALID_ARGUMENT, e.getGrpcCode());
        return e.getMessage();
    }

    private ListTablesResponse list(int pageSize, String pageToken) {
        return service.listTables(ListTablesRequest.newBuilder().setParent(INSTANCE).setPageSize(pageSize)
                .setPageToken(pageToken).build());
    }

    private static List<String> ids(ListTablesResponse response) {
        return response.getTablesList().stream().map(t -> t.getName().substring(name("").length())).toList();
    }

    private Operation update(Table table, String... paths) {
        return service.updateTable(UpdateTableRequest.newBuilder().setTable(table)
                .setUpdateMask(FieldMask.newBuilder().addAllPaths(List.of(paths))).build());
    }

    private void delete(String tableId) {
        service.deleteTable(DeleteTableRequest.newBuilder().setName(name(tableId)).build());
    }

    private Table modify(String tableId, Modification... modifications) {
        return service.modifyColumnFamilies(ModifyColumnFamiliesRequest.newBuilder().setName(name(tableId))
                .addAllModifications(List.of(modifications)).build());
    }

    private String token(String tableId) {
        return token(service, tableId);
    }

    private static CheckConsistencyRequest check(String tableId, String token) {
        return CheckConsistencyRequest.newBuilder().setName(name(tableId)).setConsistencyToken(token).build();
    }

    private static void assertCode(Status.Code expected, Executable call) {
        assertEquals(expected, assertThrows(GcpException.class, call).getGrpcCode());
    }

    private static void assertCode(Status.Code expected, Executable call, String message) {
        assertEquals(expected, assertThrows(GcpException.class, call, message).getGrpcCode(), message);
    }
}
