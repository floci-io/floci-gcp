package io.floci.gcp.services.bigtable;

import com.google.bigtable.admin.v2.AuthorizedView;
import com.google.bigtable.admin.v2.ChangeStreamConfig;
import com.google.bigtable.admin.v2.CheckConsistencyRequest;
import com.google.bigtable.admin.v2.ColumnFamily;
import com.google.bigtable.admin.v2.CreateAuthorizedViewRequest;
import com.google.bigtable.admin.v2.CreateTableRequest;
import com.google.bigtable.admin.v2.DeleteAuthorizedViewRequest;
import com.google.bigtable.admin.v2.DeleteTableRequest;
import com.google.bigtable.admin.v2.DropRowRangeRequest;
import com.google.bigtable.admin.v2.GcRule;
import com.google.bigtable.admin.v2.GenerateConsistencyTokenRequest;
import com.google.bigtable.admin.v2.GetAuthorizedViewRequest;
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
import com.google.bigtable.v2.Cell;
import com.google.bigtable.v2.Family;
import com.google.bigtable.v2.FeatureFlags;
import com.google.bigtable.v2.MutateRowRequest;
import com.google.bigtable.v2.MutateRowsRequest;
import com.google.bigtable.v2.Mutation;
import com.google.bigtable.v2.ReadRowsRequest;
import com.google.bigtable.v2.ReadRowsResponse;
import com.google.bigtable.v2.Row;
import com.google.iam.v1.Binding;
import com.google.iam.v1.GetIamPolicyRequest;
import com.google.iam.v1.Policy;
import com.google.iam.v1.SetIamPolicyRequest;
import com.google.iam.v1.TestIamPermissionsRequest;
import com.google.longrunning.Operation;
import com.google.protobuf.ByteString;
import com.google.protobuf.Duration;
import com.google.protobuf.FieldMask;
import com.google.protobuf.InvalidProtocolBufferException;
import com.google.protobuf.util.Durations;
import com.google.protobuf.util.FieldMaskUtil;
import io.floci.core.config.CoreStorageConfig;
import io.floci.core.storage.InMemoryStorage;
import io.floci.core.storage.StorageBackend;
import io.floci.core.storage.StorageFactory;
import io.floci.core.storage.StorageSettings;
import io.floci.gcp.config.EmulatorConfig;
import io.floci.gcp.core.common.GcpException;
import io.floci.gcp.core.storage.StorageFactoryProducer;
import io.floci.gcp.services.bigtable.model.StoredTable;
import io.floci.gcp.services.iam.IamService;
import io.floci.gcp.services.iam.IamServices;
import io.floci.gcp.services.iam.model.StoredPolicy;
import io.grpc.Status;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.Consumer;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class BigtableTableServiceTest {

    private static final String INSTANCE = "projects/p1/instances/i1";

    private final BigtableTableService service = new BigtableTableService(new InMemoryStorage<>(),
            new BigtableRowStore(new InMemoryStorage<>()), new BigtableLocks(), IamServices.inMemory());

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
        assertCode(Status.Code.INVALID_ARGUMENT, () -> create("t1", Table.newBuilder()
                .putColumnFamilies("cf", ColumnFamily.newBuilder().setValueType(Type.newBuilder()
                        .setAggregateType(Type.Aggregate.getDefaultInstance())).build()).build()));
        assertCode(Status.Code.NOT_FOUND, () -> get("t1", Table.View.NAME_ONLY));
    }

    @Test
    void aggregateFamiliesTakeInt64SumMinOrMaxAndReportTheirStateType() {
        Type int64 = Type.newBuilder().setInt64Type(Type.Int64.newBuilder().setEncoding(Type.Int64.Encoding
                .newBuilder().setBigEndianBytes(Type.Int64.Encoding.BigEndianBytes.getDefaultInstance()))).build();
        Type sum = Type.newBuilder().setAggregateType(Type.Aggregate.newBuilder().setInputType(int64)
                .setSum(Type.Aggregate.Sum.getDefaultInstance())).build();
        Type max = Type.newBuilder().setAggregateType(Type.Aggregate.newBuilder().setInputType(int64)
                .setMax(Type.Aggregate.Max.getDefaultInstance())).build();

        Table created = create("t1", Table.newBuilder().putColumnFamilies("sum", ColumnFamily.newBuilder()
                        .setValueType(sum).setGcRule(GcRule.getDefaultInstance()).build())
                .putColumnFamilies("max", ColumnFamily.newBuilder().setValueType(max).build()).build());

        Table schema = get("t1", Table.View.SCHEMA_VIEW);
        assertEquals(schema.getColumnFamiliesOrThrow("sum").getValueType(),
                created.getColumnFamiliesOrThrow("sum").getValueType());
        assertTrue(created.getColumnFamiliesOrThrow("sum").hasGcRule());
        assertEquals(int64, schema.getColumnFamiliesOrThrow("sum").getValueType().getAggregateType().getStateType());
        assertEquals(Type.Aggregate.AggregatorCase.MAX,
                schema.getColumnFamiliesOrThrow("max").getValueType().getAggregateType().getAggregatorCase());
        Type hll = Type.newBuilder().setAggregateType(Type.Aggregate.newBuilder().setInputType(int64)
                .setHllppUniqueCount(Type.Aggregate.HyperLogLogPlusPlusUniqueCount.getDefaultInstance())).build();
        assertCode(Status.Code.UNIMPLEMENTED, () -> create("t2", Table.newBuilder().putColumnFamilies("cf",
                ColumnFamily.newBuilder().setValueType(hll).build()).build()));
        Type bytesHll = Type.newBuilder().setAggregateType(hll.getAggregateType().toBuilder().setInputType(Type
                .newBuilder().setBytesType(Type.Bytes.getDefaultInstance()))).build();
        assertEquals("Error in field 'value_type' : `Aggregate.HLL` only supports `input_type=Int64`",
                invalidMessage(() -> create("t2", Table.newBuilder().putColumnFamilies("cf",
                        ColumnFamily.newBuilder().setValueType(bytesHll).build()).build())));
        for (Type.Int64 unencoded : List.of(Type.Int64.getDefaultInstance(),
                Type.Int64.newBuilder().setEncoding(Type.Int64.Encoding.getDefaultInstance()).build())) {
            Type noEncoding = Type.newBuilder().setAggregateType(sum.getAggregateType().toBuilder()
                    .setInputType(Type.newBuilder().setInt64Type(unencoded))).build();
            assertEquals("Error in field 'value_type' : Error in field 'input_type' : Error in field 'encoding' : "
                    + "INT64 aggregate type must use big endian bytes encoding", invalidMessage(() -> create("t2",
                    Table.newBuilder().putColumnFamilies("cf", ColumnFamily.newBuilder().setValueType(noEncoding)
                            .build()).build())));
        }
        assertCode(Status.Code.UNIMPLEMENTED, () -> create("t2", Table.newBuilder().putColumnFamilies("cf",
                ColumnFamily.newBuilder().setValueType(int64).build()).build()));
        assertEquals("Error in field 'value_type' : `Aggregate.Sum` only supports `input_type=Int64`",
                invalidMessage(() -> create("t2", Table.newBuilder().putColumnFamilies("cf", ColumnFamily
                        .newBuilder().setValueType(Type.newBuilder().setAggregateType(Type.Aggregate.newBuilder()
                                .setInputType(Type.newBuilder().setStringType(Type.String.getDefaultInstance()))
                                .setSum(Type.Aggregate.Sum.getDefaultInstance()))).build()).build())));
        assertEquals("Immutable fields 'value_type.aggregate_type,sql_type' cannot be updated.",
                assertThrows(GcpException.class, () -> modify("t1", Modification.newBuilder().setId("sum")
                        .setUpdate(ColumnFamily.newBuilder().setValueType(max))
                        .setUpdateMask(FieldMask.newBuilder().addPaths("value_type")).build())).getMessage());
        // floci has no typed non-aggregate families: not supported rather than invalid.
        Type string = Type.newBuilder().setStringType(Type.String.newBuilder().setEncoding(Type.String.Encoding
                .newBuilder().setUtf8Bytes(Type.String.Encoding.Utf8Bytes.getDefaultInstance()))).build();
        assertCode(Status.Code.UNIMPLEMENTED, () -> create("t2", Table.newBuilder().putColumnFamilies("cf",
                ColumnFamily.newBuilder().setValueType(string).build()).build()));
        assertCode(Status.Code.INVALID_ARGUMENT, () -> create("t2", Table.newBuilder().putColumnFamilies("cf",
                ColumnFamily.newBuilder().setValueType(Type.getDefaultInstance()).build()).build()));
        modify("t1", Modification.newBuilder().setId("plain").setCreate(ColumnFamily.getDefaultInstance()).build());
        // A family without a value_type cannot gain one either.
        assertEquals("Immutable fields 'value_type.aggregate_type,sql_type' cannot be updated.",
                invalidMessage(() -> modify("t1", Modification.newBuilder().setId("plain")
                        .setUpdate(ColumnFamily.newBuilder().setValueType(sum))
                        .setUpdateMask(FieldMask.newBuilder().addPaths("value_type")).build())));
        assertCode(Status.Code.NOT_FOUND, () -> get("t2", Table.View.NAME_ONLY));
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

    /** As live Bigtable answers them, apart from the cluster_states floci does not have. */
    @Test
    void tableViewsMatchLiveBigtable() {
        Table protectedWithStream = Table.newBuilder()
                .putColumnFamilies("cf", ColumnFamily.newBuilder().setGcRule(GcRule.newBuilder()
                        .setMaxNumVersions(2)).build())
                .setDeletionProtection(true)
                .setChangeStreamConfig(ChangeStreamConfig.newBuilder().setRetentionPeriod(Durations.fromDays(1)))
                .build();
        create("t1", protectedWithStream);
        Table schema = get("t1", Table.View.SCHEMA_VIEW);
        Table nameOnly = Table.newBuilder().setName(name("t1")).build();
        Table nameAndProtection = nameOnly.toBuilder().setDeletionProtection(true).build();
        Table withStream = nameAndProtection.toBuilder()
                .setChangeStreamConfig(protectedWithStream.getChangeStreamConfig()).build();

        assertEquals(nameAndProtection, get("t1", Table.View.REPLICATION_VIEW));
        assertEquals(nameAndProtection, get("t1", Table.View.ENCRYPTION_VIEW));

        assertEquals(List.of(nameAndProtection), list(Table.View.VIEW_UNSPECIFIED));
        assertEquals(List.of(nameOnly), list(Table.View.NAME_ONLY));
        assertEquals(List.of(schema), list(Table.View.SCHEMA_VIEW));
        assertEquals(List.of(withStream), list(Table.View.REPLICATION_VIEW));
        assertEquals(List.of(withStream), list(Table.View.ENCRYPTION_VIEW));
        GcpException full = assertThrows(GcpException.class, () -> list(Table.View.FULL));
        assertEquals(Status.Code.UNIMPLEMENTED, full.getGrpcCode());
        assertEquals("Operation is not implemented, or supported, or enabled.", full.getMessage());
    }

    @Test
    void aMissingTableIsNotFoundWithBigtablesMessages() {
        String missing = name("nope");

        assertEquals("Not found: " + missing, notFound(() -> get("nope", Table.View.VIEW_UNSPECIFIED)));
        assertEquals("Not found: " + missing, notFound(() -> update(Table.newBuilder().setName(missing).build(),
                "deletion_protection")));
        assertEquals("Not found: " + missing, notFound(() -> modify("nope",
                Modification.newBuilder().setId("cf").setCreate(ColumnFamily.getDefaultInstance()).build())));
        assertEquals("Not found: " + missing, notFound(() -> service.dropRowRange(DropRowRangeRequest.newBuilder()
                .setName(missing).setDeleteAllDataFromTable(true).build())));
        assertEquals("Not found: " + missing, notFound(() -> service.generateConsistencyToken(
                GenerateConsistencyTokenRequest.newBuilder().setName(missing).build())));
        assertEquals("Not found: " + missing, notFound(() -> service.checkConsistency(check("nope", "token"))));
        assertEquals("Failed to read: " + missing, notFound(() -> delete("nope")));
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
                        .setAutomatedBackupPolicy(Table.AutomatedBackupPolicy.newBuilder()
                                .setRetentionPeriod(Durations.fromDays(3))).build(),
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
        if (!table.hasAutomatedBackupPolicy()) {
            return null;
        }
        Table.AutomatedBackupPolicy policy = table.getAutomatedBackupPolicy();
        if (policy.getDisabled()) {
            return Status.Code.UNIMPLEMENTED;
        }
        if (policy.hasKeepHotDuration() && table.hasTieredStorageConfig()) {
            return Status.Code.INVALID_ARGUMENT;
        }
        if (!policy.hasRetentionPeriod() || (policy.hasKeepHotDuration()
                && Durations.compare(policy.getKeepHotDuration(), policy.getRetentionPeriod()) > 0)) {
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

        // table.proto says the change stream retention "will be truncated to microsecond granularity", but live
        // Bigtable keeps the nanoseconds: an UpdateTable to 1 day + 1 ns read back as {seconds: 86400 nanos: 1}.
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
                .setUpdateMask(FieldMask.newBuilder().addPaths("unknown")).build()));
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

    @Test
    void viewsAreCheckedBeforeAnyTableIsRead() {
        assertCode(Status.Code.INVALID_ARGUMENT, () -> service.listTables(ListTablesRequest.newBuilder()
                .setParent(INSTANCE).setViewValue(99).build()));
        assertCode(Status.Code.INVALID_ARGUMENT, () -> service.getTable(GetTableRequest.newBuilder()
                .setName(name("nope")).setViewValue(99).build()));
        create("t1", Table.getDefaultInstance());
        assertCode(Status.Code.INVALID_ARGUMENT, () -> service.listTables(ListTablesRequest.newBuilder()
                .setParent(INSTANCE).setViewValue(99).build()));
    }

    @Test
    void namesWithControlCharactersOrLineSeparatorsAreInvalid() {
        for (String parent : List.of("projects/p\n1/instances/i1", "projects/p1/instances/i\r1",
                "projects/p1/instances/i\u20281", "projects/p1/instances/i\u00851")) {
            assertCode(Status.Code.INVALID_ARGUMENT, () -> service.createTable(CreateTableRequest.newBuilder()
                    .setParent(parent).setTableId("t1").setTable(Table.getDefaultInstance()).build()), parent);
            assertCode(Status.Code.INVALID_ARGUMENT, () -> service.deleteTable(DeleteTableRequest.newBuilder()
                    .setName(parent + "/tables/t1").build()), parent);
        }
    }

    @Test
    void invalidProtobufDurationsAreInvalidArguments() {
        Duration invalid = Duration.newBuilder().setSeconds(259_200).setNanos(-1).build();

        assertEquals("Change stream config has an input retention period {seconds: 259200, nanos: -1}, which is out"
                + " of the desired range of [24h, 168h].", invalidMessage(() -> create("t1", Table.newBuilder()
                .setChangeStreamConfig(ChangeStreamConfig.newBuilder().setRetentionPeriod(invalid)).build())));
        create("t1", Table.getDefaultInstance());
        assertCode(Status.Code.INVALID_ARGUMENT, () -> update(Table.newBuilder().setName(name("t1"))
                .setAutomatedBackupPolicy(Table.AutomatedBackupPolicy.newBuilder().setRetentionPeriod(invalid))
                .build(), "automated_backup_policy"));
    }

    @Test
    void automatedBackupPoliciesNeedARetentionThatCoversTheHotDuration() {
        Table.AutomatedBackupPolicy threeDays = Table.AutomatedBackupPolicy.newBuilder()
                .setRetentionPeriod(Durations.fromDays(3)).build();

        assertEquals("Automated backup policy requires a retention period.", invalidMessage(() -> create("t1",
                Table.newBuilder().setAutomatedBackupPolicy(Table.AutomatedBackupPolicy.newBuilder()
                        .setFrequency(Durations.fromHours(24))).build())));
        assertEquals("keep_hot_duration 168h exceeds the retention period 72h.", invalidMessage(() -> create("t1",
                Table.newBuilder().setAutomatedBackupPolicy(threeDays.toBuilder()
                        .setKeepHotDuration(Durations.fromDays(7))).build())));
        create("t1", Table.newBuilder().setAutomatedBackupPolicy(threeDays.toBuilder()
                .setKeepHotDuration(Durations.fromDays(3))).build());

        Table before = get("t1", Table.View.FULL);
        assertCode(Status.Code.INVALID_ARGUMENT, () -> update(Table.newBuilder().setName(name("t1")).build(),
                "automated_backup_policy.retention_period"));
        assertCode(Status.Code.INVALID_ARGUMENT, () -> update(Table.newBuilder().setName(name("t1"))
                .setAutomatedBackupPolicy(Table.AutomatedBackupPolicy.getDefaultInstance()).build(),
                "automated_backup_policy"));
        assertEquals(before, get("t1", Table.View.FULL));

        Table longer = Table.newBuilder().setName(name("t1")).setAutomatedBackupPolicy(threeDays.toBuilder()
                .setRetentionPeriod(Durations.fromDays(10)).setKeepHotDuration(Durations.fromDays(8))).build();
        update(longer, "automated_backup_policy.retention_period", "automated_backup_policy.keep_hot_duration");
        assertEquals("keep_hot_duration 192h exceeds the retention period 72h.", invalidMessage(() -> update(
                Table.newBuilder().setName(name("t1")).setAutomatedBackupPolicy(threeDays).build(),
                "automated_backup_policy.retention_period")));
        assertEquals(longer.getAutomatedBackupPolicy(), get("t1", Table.View.FULL).getAutomatedBackupPolicy());
    }

    @Test
    void automatedBackupLocationsAreZones() {
        assertEquals("Automated backup location 'projects/p/locations/us-east1' names a region; backup locations"
                + " are zones.", invalidMessage(() -> create("t1", Table.newBuilder().setAutomatedBackupPolicy(
                Table.AutomatedBackupPolicy.newBuilder().setRetentionPeriod(Durations.fromDays(3))
                        .addLocations("projects/p/locations/us-east1")).build())));

        Table created = create("t1", Table.newBuilder().setAutomatedBackupPolicy(Table.AutomatedBackupPolicy
                .newBuilder().setRetentionPeriod(Durations.fromDays(3)).addLocations("projects/p/locations/us-east1-b"))
                .build());

        assertEquals(List.of("projects/p/locations/us-east1-b"), created.getAutomatedBackupPolicy().getLocationsList());
    }

    @Test
    void rowKeySchemasFollowTheInvariantsOfTableProto() {
        Type bytes = Type.newBuilder().setBytesType(Type.Bytes.getDefaultInstance()).build();
        List<Type.Struct> invalid = List.of(
                Type.Struct.newBuilder().addFields(Type.Struct.Field.newBuilder().setType(bytes)).build(),
                Type.Struct.newBuilder().addFields(Type.Struct.Field.newBuilder().setFieldName("_key").setType(bytes))
                        .build(),
                Type.Struct.newBuilder().addFields(Type.Struct.Field.newBuilder().setFieldName("_timestamp")
                        .setType(bytes)).build(),
                Type.Struct.newBuilder().addFields(Type.Struct.Field.newBuilder().setFieldName("cf").setType(bytes))
                        .build(),
                Type.Struct.newBuilder().addFields(Type.Struct.Field.newBuilder().setFieldName("id")
                        .setType(Type.newBuilder().setBoolType(Type.Bool.getDefaultInstance()))).build(),
                Type.Struct.newBuilder().addFields(Type.Struct.Field.newBuilder().setFieldName("id")
                        .setType(Type.newBuilder().setArrayType(Type.Array.newBuilder().setElementType(bytes))))
                        .build());
        create("existing", Table.newBuilder().putColumnFamilies("cf", ColumnFamily.getDefaultInstance()).build());

        for (Type.Struct schema : invalid) {
            assertCode(Status.Code.INVALID_ARGUMENT, () -> create("t1", Table.newBuilder()
                    .putColumnFamilies("cf", ColumnFamily.getDefaultInstance()).setRowKeySchema(schema).build()),
                    schema.toString());
            assertCode(Status.Code.INVALID_ARGUMENT, () -> update(Table.newBuilder().setName(name("existing"))
                    .setRowKeySchema(schema).build(), "row_key_schema"), schema.toString());
        }

        assertCode(Status.Code.NOT_FOUND, () -> get("t1", Table.View.NAME_ONLY));
        assertFalse(get("existing", Table.View.FULL).hasRowKeySchema());
        Type.Struct valid = Type.Struct.newBuilder()
                .addFields(Type.Struct.Field.newBuilder().setFieldName("id").setType(bytes))
                .addFields(Type.Struct.Field.newBuilder().setFieldName("n").setType(Type.newBuilder()
                        .setInt64Type(Type.Int64.getDefaultInstance())))
                .build();
        assertEquals(valid, create("t1", Table.newBuilder().setRowKeySchema(valid).build()).getRowKeySchema());
    }

    @Test
    void aFamilyCannotTakeTheNameOfARowKeySchemaFieldInEitherOrder() {
        Type.Struct schema = Type.Struct.newBuilder().addFields(Type.Struct.Field.newBuilder().setFieldName("id")
                .setType(Type.newBuilder().setBytesType(Type.Bytes.getDefaultInstance()))).build();
        create("t1", Table.newBuilder().putColumnFamilies("cf", ColumnFamily.getDefaultInstance())
                .setRowKeySchema(schema).build());

        assertCode(Status.Code.INVALID_ARGUMENT, () -> modify("t1",
                Modification.newBuilder().setId("other").setCreate(ColumnFamily.getDefaultInstance()).build(),
                Modification.newBuilder().setId("id").setCreate(ColumnFamily.getDefaultInstance()).build()));

        assertEquals(Set.of("cf"), get("t1", Table.View.FULL).getColumnFamiliesMap().keySet());
        assertDoesNotThrow(() -> modify("t1",
                Modification.newBuilder().setId("other").setCreate(ColumnFamily.getDefaultInstance()).build()));
    }

    @Test
    void updateTableAndModifyColumnFamiliesKeepEachOthersChanges() throws Exception {
        for (boolean updateFirst : new boolean[] {true, false}) {
            String tableId = updateFirst ? "update-first" : "modify-first";
            createHooked(tableId);
            Runnable protect = () -> hookedService.updateTable(UpdateTableRequest.newBuilder()
                    .setTable(Table.newBuilder().setName(name(tableId)).setDeletionProtection(true))
                    .setUpdateMask(FieldMask.newBuilder().addPaths("deletion_protection")).build());
            Runnable addFamily = () -> hookedService.modifyColumnFamilies(ModifyColumnFamiliesRequest.newBuilder()
                    .setName(name(tableId)).addModifications(Modification.newBuilder().setId("cf2")
                            .setCreate(ColumnFamily.getDefaultInstance())).build());

            List<GcpException> errors = updateFirst ? interleave(tableId, protect, addFamily)
                    : interleave(tableId, addFamily, protect);

            assertEquals(Arrays.asList(null, null), errors, tableId);
            Table stored = hookedService.getTable(GetTableRequest.newBuilder().setName(name(tableId)).build());
            assertTrue(stored.getDeletionProtection(), tableId);
            assertEquals(Set.of("cf", "cf2"), stored.getColumnFamiliesMap().keySet(), tableId);
        }
    }

    @Test
    void deleteTableAndUpdateTableSeeEachOthersResult() throws Exception {
        createHooked("delete-first");
        List<GcpException> deleteFirst = interleave("delete-first", () -> deleteHooked("delete-first"),
                () -> protectHooked("delete-first"));

        assertNull(deleteFirst.get(0));
        assertEquals(Status.Code.NOT_FOUND, deleteFirst.get(1).getGrpcCode());
        assertTrue(hookedStore.get(name("delete-first")).isEmpty());

        createHooked("update-first");
        List<GcpException> updateFirst = interleave("update-first", () -> protectHooked("update-first"),
                () -> deleteHooked("update-first"));

        assertNull(updateFirst.get(0));
        assertEquals(Status.Code.FAILED_PRECONDITION, updateFirst.get(1).getGrpcCode());
        assertTrue(hookedService.getTable(GetTableRequest.newBuilder().setName(name("update-first")).build())
                .getDeletionProtection());
    }

    @ParameterizedTest
    @ValueSource(strings = {"hybrid", "wal"})
    void tablesAndRowsSurviveARestart(String mode, @TempDir Path dataDir) {
        StorageFactory before = storageFactory(mode, dataDir);
        BigtableTableService tables = tableService(before);
        Table created = tables.createTable(CreateTableRequest.newBuilder()
                .setParent(INSTANCE).setTableId("t1")
                .setTable(Table.newBuilder().putColumnFamilies("cf", family(GcRule.newBuilder()
                        .setMaxNumVersions(3).build())).setDeletionProtection(true))
                .addInitialSplits(CreateTableRequest.Split.newBuilder().setKey(ByteString.copyFromUtf8("m")))
                .build());
        String token = token(tables, "t1");
        Operation view = new BigtableAuthorizedViewService(tables, new BigtableLocks(), IamServices.inMemory())
                .createAuthorizedView(CreateAuthorizedViewRequest.newBuilder().setParent(name("t1"))
                        .setAuthorizedViewId("v1").setAuthorizedView(AuthorizedView.newBuilder()
                                .setSubsetView(AuthorizedView.SubsetView.newBuilder()
                                        .addRowPrefixes(ByteString.copyFromUtf8("r")))).build());
        BigtableDataService data = new BigtableDataService(tables, new BigtableRowStore(before), new BigtableLocks());
        data.mutateRows(MutateRowsRequest.newBuilder().setTableName(name("t1"))
                .addEntries(row("r1", "v1")).addEntries(row("r2", "v2")).build());
        data.mutateRow(MutateRowRequest.newBuilder().setTableName(name("t1")).setRowKey(ByteString.copyFromUtf8("r2"))
                .addMutations(Mutation.newBuilder().setDeleteFromRow(Mutation.DeleteFromRow.getDefaultInstance()))
                .build());
        for (long ts = 2000; ts <= 4000; ts += 1000) {
            data.mutateRow(MutateRowRequest.newBuilder().setTableName(name("t1"))
                    .setRowKey(ByteString.copyFromUtf8("r1")).addMutations(setCell(ts, "v" + ts)).build());
        }
        before.shutdownAll();
        before.releaseDataDirectory();

        StorageFactory after = storageFactory(mode, dataDir);
        BigtableRowStore rows = new BigtableRowStore(after);
        BigtableTableService reloaded = new BigtableTableService(after,
                rows, new BigtableLocks(), IamServices.inMemory());
        after.loadAll();

        assertEquals(created, reloaded.getTable(GetTableRequest.newBuilder().setName(name("t1"))
                .setView(Table.View.FULL).build()));
        assertEquals(List.of("m"), reloaded.requireTable(name("t1")).initialSplits().stream()
                .map(key -> new String(key, StandardCharsets.UTF_8)).toList());
        assertEquals(token, token(reloaded, "t1"));
        assertEquals(unpack(view), new BigtableAuthorizedViewService(reloaded, new BigtableLocks(),
                IamServices.inMemory()).getAuthorizedView(GetAuthorizedViewRequest.newBuilder()
                .setName(name("t1") + "/authorizedViews/v1").build()));
        assertEquals(List.of("r1"), readKeys(new BigtableDataService(reloaded, rows, new BigtableLocks()), "t1"));
        // The table's max_num_versions(3) rule ran on the writes; the collected cell stays gone.
        assertEquals(List.of(4000L, 3000L, 2000L), cellTimestamps(new BigtableDataService(reloaded, rows,
                new BigtableLocks()), "t1"));
        after.shutdownAll();
    }

    @Test
    void inHybridModeANewTableReachesItsFileBeforeItsRows(@TempDir Path dataDir) throws Exception {
        StorageFactory factory = storageFactory("hybrid", dataDir,
                Optional.of(StorageSettings.DEFAULT_FLUSH_INTERVAL.multipliedBy(720)));
        BigtableTableService tables = tableService(factory);

        create("t1", Table.newBuilder().putColumnFamilies("cf", ColumnFamily.getDefaultInstance()).build(), tables);

        // Rows of the new table may reach the rows file at once; the table must already be in the tables file.
        Map<String, StoredTable> storedTables = new ObjectMapper().readValue(
                dataDir.resolve("bigtable-tables.json").toFile(), new TypeReference<Map<String, StoredTable>>() {});
        assertEquals(tables.requireTable(name("t1")).incarnation(), storedTables.get(name("t1")).incarnation());
        factory.shutdownAll();
    }

    @Test
    void deleteTableLeavesNoPolicyWhereverASetIamPolicyFallsInIt() throws Exception {
        // SetIamPolicy holds the policy lock while it finds the table; DeleteTable waits for that lock.
        createHooked("set-first");
        assertEquals(Arrays.asList(null, null), interleave(() -> setPolicyHooked("set-first"),
                () -> deleteHooked("set-first"), thread -> thread.getState() == Thread.State.BLOCKED));
        assertTrue(hookedPolicies.keys().isEmpty());

        // DeleteTable holds the table lock once it has read the table; SetIamPolicy takes no table lock and finishes,
        // and the deletion then removes its policy.
        createHooked("delete-first");
        assertEquals(Arrays.asList(null, null), interleave(() -> deleteHooked("delete-first"),
                () -> setPolicyHooked("delete-first"), null));
        assertTrue(hookedPolicies.keys().isEmpty());
    }

    @Test
    void setIamPolicyOnATableBeingCreatedFindsNoTable() throws Exception {
        // CreateTable holds the table lock once it has found no table; SetIamPolicy finds none either.
        List<GcpException> createFirst = interleave(() -> createHooked("create-first"),
                () -> setPolicyHooked("create-first"), null);
        assertNull(createFirst.get(0));
        assertEquals(Status.Code.NOT_FOUND, createFirst.get(1).getGrpcCode());

        // SetIamPolicy holds the policy lock once it has found no table; CreateTable waits for that lock.
        List<GcpException> setFirst = interleave(() -> setPolicyHooked("set-first"),
                () -> createHooked("set-first"), thread -> thread.getState() == Thread.State.BLOCKED);
        assertEquals(Status.Code.NOT_FOUND, setFirst.get(0).getGrpcCode());
        assertNull(setFirst.get(1));

        assertTrue(hookedPolicies.keys().isEmpty());
        assertEquals(0, hookedService.getIamPolicy(GetIamPolicyRequest.newBuilder().setResource(name("set-first"))
                .build()).getBindingsCount());
    }

    @Test
    void inHybridModeDroppedCellsAndADeletedTableReachTheirFilesBeforeTheOtherStoreChanges(@TempDir Path dataDir)
            throws Exception {
        StorageFactory factory = storageFactory("hybrid", dataDir,
                Optional.of(StorageSettings.DEFAULT_FLUSH_INTERVAL.multipliedBy(720)));
        BigtableRowStore rows = new BigtableRowStore(factory);
        BigtableTableService tables = new BigtableTableService(factory, rows, new BigtableLocks(),
                IamServices.inMemory());
        create("t1", Table.newBuilder().putColumnFamilies("cf", ColumnFamily.getDefaultInstance()).build(), tables);
        tables.modifyColumnFamilies(ModifyColumnFamiliesRequest.newBuilder().setName(name("t1"))
                .addModifications(Modification.newBuilder().setId("gone").setCreate(ColumnFamily.getDefaultInstance()))
                .build());
        // Cells of the new family may reach the rows file at once; the family must already be in the tables file.
        Map<String, StoredTable> storedTables = new ObjectMapper().readValue(
                dataDir.resolve("bigtable-tables.json").toFile(), new TypeReference<Map<String, StoredTable>>() {});
        assertEquals(Set.of("cf", "gone"),
                Table.parseFrom(storedTables.get(name("t1")).table()).getColumnFamiliesMap().keySet());
        new BigtableDataService(tables, rows, new BigtableLocks()).mutateRow(MutateRowRequest.newBuilder()
                .setTableName(name("t1")).setRowKey(ByteString.copyFromUtf8("r1"))
                .addMutations(setCell(1000, "kept"))
                .addMutations(Mutation.newBuilder().setSetCell(Mutation.SetCell.newBuilder().setFamilyName("gone")
                        .setTimestampMicros(1000).setValue(ByteString.copyFromUtf8("dropped"))))
                .build());

        tables.modifyColumnFamilies(ModifyColumnFamiliesRequest.newBuilder().setName(name("t1"))
                .addModifications(Modification.newBuilder().setId("gone").setDrop(true)).build());

        // The schema write may still be pending; the rows file must already be without the dropped cells.
        Map<String, byte[]> storedRows = new ObjectMapper().readValue(dataDir.resolve("bigtable-rows.json").toFile(),
                new TypeReference<Map<String, byte[]>>() {});
        assertEquals(1, storedRows.size());
        assertEquals(List.of("cf"), Row.parseFrom(storedRows.values().iterator().next()).getFamiliesList().stream()
                .map(Family::getName).toList());

        tables.deleteTable(DeleteTableRequest.newBuilder().setName(name("t1")).build());

        assertFalse(Files.readString(dataDir.resolve("bigtable-tables.json")).contains(name("t1")));
        factory.shutdownAll();
    }

    @Test
    void inHybridModeADeletedViewLeavesItsFileBeforeItsPolicyIsRemoved(@TempDir Path dataDir) throws Exception {
        StorageFactory factory = storageFactory("hybrid", dataDir,
                Optional.of(StorageSettings.DEFAULT_FLUSH_INTERVAL.multipliedBy(720)));
        BigtableLocks locks = new BigtableLocks();
        IamService iam = IamServices.inMemory();
        BigtableTableService tables = new BigtableTableService(factory, new BigtableRowStore(factory), locks, iam);
        BigtableAuthorizedViewService views = new BigtableAuthorizedViewService(tables, locks, iam);
        create("t1", Table.newBuilder().putColumnFamilies("cf", ColumnFamily.getDefaultInstance()).build(), tables);
        views.createAuthorizedView(CreateAuthorizedViewRequest.newBuilder().setParent(name("t1"))
                .setAuthorizedViewId("v1").setAuthorizedView(AuthorizedView.newBuilder().setSubsetView(
                        AuthorizedView.SubsetView.newBuilder().addRowPrefixes(ByteString.copyFromUtf8("r"))))
                .build());
        // A new family writes the tables file, which then holds the view.
        tables.modifyColumnFamilies(ModifyColumnFamiliesRequest.newBuilder().setName(name("t1"))
                .addModifications(Modification.newBuilder().setId("cf2").setCreate(ColumnFamily.getDefaultInstance()))
                .build());
        assertEquals(Set.of("v1"), storedViews(dataDir, name("t1")));

        views.deleteAuthorizedView(DeleteAuthorizedViewRequest.newBuilder()
                .setName(name("t1") + "/authorizedViews/v1").build());

        assertEquals(Set.of(), storedViews(dataDir, name("t1")));
        factory.shutdownAll();
    }

    private static Set<String> storedViews(Path dataDir, String table) {
        Map<String, StoredTable> storedTables = new ObjectMapper().readValue(
                dataDir.resolve("bigtable-tables.json").toFile(), new TypeReference<Map<String, StoredTable>>() {});
        return storedTables.get(table).authorizedViews().keySet();
    }

    @Test
    void createTableDropsAPolicyLeftByAnEarlierTableOfTheName() {
        IamService iam = IamServices.inMemory();
        StoredPolicy leftOver = new StoredPolicy();
        leftOver.setBindings(List.of(Map.of("role", "roles/bigtable.reader",
                "members", List.of("user:someone@example.com"))));
        iam.setPolicy(name("t1"), leftOver);
        BigtableTableService tables = new BigtableTableService(new InMemoryStorage<>(),
                new BigtableRowStore(new InMemoryStorage<>()), new BigtableLocks(), iam);

        create("t1", Table.newBuilder().putColumnFamilies("cf", ColumnFamily.getDefaultInstance()).build(), tables);

        assertTrue(iam.getPolicy(name("t1")).getBindings().isEmpty());
    }

    @Test
    void viewPoliciesNeedAnExistingViewBeforeAnyViewAdminRpc() {
        // No BigtableAuthorizedViewService exists here, as after a start before the first view admin RPC.
        create("t", Table.getDefaultInstance());
        Policy policy = Policy.newBuilder().addBindings(Binding.newBuilder().setRole("roles/bigtable.reader")
                .addMembers("user:reader@example.com")).build();
        String missingView = name("t") + "/authorizedViews/missing";
        String viewOfMissingTable = name("nope") + "/authorizedViews/v";

        for (String view : List.of(missingView, viewOfMissingTable)) {
            assertCode(Status.Code.NOT_FOUND, () -> service.getIamPolicy(GetIamPolicyRequest.newBuilder()
                    .setResource(view).build()), view);
            assertCode(Status.Code.NOT_FOUND, () -> service.setIamPolicy(SetIamPolicyRequest.newBuilder()
                    .setResource(view).setPolicy(policy).build()), view);
        }
    }

    @Test
    void tablePoliciesWorkWhereAProjectOrInstanceIdNamesAnotherResourceType() {
        String table = "projects/backups/instances/schemaBundles/tables/authorizedViews";
        service.createTable(CreateTableRequest.newBuilder().setParent("projects/backups/instances/schemaBundles")
                .setTableId("authorizedViews").setTable(Table.getDefaultInstance()).build());
        service.setIamPolicy(SetIamPolicyRequest.newBuilder().setResource(table)
                .setPolicy(Policy.newBuilder().addBindings(Binding.newBuilder().setRole("roles/bigtable.reader")
                        .addMembers("user:reader@example.com")))
                .build());

        assertEquals("roles/bigtable.reader", service.getIamPolicy(GetIamPolicyRequest.newBuilder()
                .setResource(table).build()).getBindings(0).getRole());
        assertEquals(List.of("bigtable.tables.get"), service.testIamPermissions(TestIamPermissionsRequest.newBuilder()
                .setResource(table).addPermissions("bigtable.tables.get").build()).getPermissionsList());
        for (String resource : List.of(table + "/schemaBundles/s",
                "projects/backups/instances/schemaBundles/clusters/c/backups/b")) {
            assertCode(Status.Code.UNIMPLEMENTED, () -> service.getIamPolicy(GetIamPolicyRequest.newBuilder()
                    .setResource(resource).build()));
        }
        assertFalse(BigtableTableService.isViewResource("projects/authorizedViews/instances/i/tables/t"));
        assertTrue(BigtableTableService.isViewResource(table + "/authorizedViews/v"));
    }

    @Test
    void rebuildDeletesRowsOfDeletedOrRecreatedTables() {
        InMemoryStorage<String, byte[]> rowBackend = new InMemoryStorage<>();
        BigtableRowStore rows = new BigtableRowStore(rowBackend);
        BigtableTableService tables = new BigtableTableService(new InMemoryStorage<>(),
                rows, new BigtableLocks(), IamServices.inMemory());
        BigtableDataService data = new BigtableDataService(tables, rows, new BigtableLocks());
        create("t1", Table.newBuilder().putColumnFamilies("cf", ColumnFamily.getDefaultInstance()).build(), tables);
        data.mutateRows(MutateRowsRequest.newBuilder().setTableName(name("t1")).addEntries(row("r1", "v")).build());
        rowBackend.put(name("t1") + "#an-older-incarnation/7231", new byte[] {1});
        rowBackend.put(name("gone") + "#x/7231", new byte[] {1});

        tables.rebuildRowIndexes();

        assertEquals(1, rowBackend.keys().size());
        assertEquals(List.of("r1"), readKeys(data, "t1"));
    }

    @Test
    void rebuildKeepsRowsOfATableWhoseProjectIdContainsAHash() {
        InMemoryStorage<String, byte[]> rowBackend = new InMemoryStorage<>();
        BigtableRowStore rows = new BigtableRowStore(rowBackend);
        BigtableTableService tables = new BigtableTableService(new InMemoryStorage<>(),
                rows, new BigtableLocks(), IamServices.inMemory());
        BigtableDataService data = new BigtableDataService(tables, rows, new BigtableLocks());
        String instance = "projects/a#b/instances/i#j";
        tables.createTable(CreateTableRequest.newBuilder().setParent(instance).setTableId("t1")
                .setTable(Table.newBuilder().putColumnFamilies("cf", ColumnFamily.getDefaultInstance())).build());
        data.mutateRows(MutateRowsRequest.newBuilder().setTableName(instance + "/tables/t1")
                .addEntries(row("r1", "v")).build());

        tables.rebuildRowIndexes();

        assertEquals(1, rowBackend.keys().size());
        assertEquals(1, rows.rows(tables.requireTable(instance + "/tables/t1")).size());
    }

    private static AuthorizedView unpack(Operation operation) {
        try {
            return operation.getResponse().unpack(AuthorizedView.class);
        } catch (InvalidProtocolBufferException e) {
            throw new AssertionError(e);
        }
    }

    private static BigtableTableService tableService(StorageFactory factory) {
        return new BigtableTableService(factory,
                new BigtableRowStore(factory), new BigtableLocks(), IamServices.inMemory());
    }

    private static MutateRowsRequest.Entry row(String key, String value) {
        return MutateRowsRequest.Entry.newBuilder().setRowKey(ByteString.copyFromUtf8(key))
                .addMutations(setCell(1000, value)).build();
    }

    private static Mutation setCell(long timestamp, String value) {
        return Mutation.newBuilder().setSetCell(Mutation.SetCell.newBuilder().setFamilyName("cf")
                .setColumnQualifier(ByteString.copyFromUtf8("q")).setTimestampMicros(timestamp)
                .setValue(ByteString.copyFromUtf8(value))).build();
    }

    private static List<String> readKeys(BigtableDataService data, String tableId) {
        RecordingStreamObserver<ReadRowsResponse> observer = new RecordingStreamObserver<>(Integer.MAX_VALUE);
        data.readRows(ReadRowsRequest.newBuilder().setTableName(name(tableId)).build(),
                FeatureFlags.getDefaultInstance(), observer).run();
        return ReadRowsAssembler.rows(observer.messages, false).stream().map(r -> r.getKey().toStringUtf8()).toList();
    }

    private static List<Long> cellTimestamps(BigtableDataService data, String tableId) {
        RecordingStreamObserver<ReadRowsResponse> observer = new RecordingStreamObserver<>(Integer.MAX_VALUE);
        data.readRows(ReadRowsRequest.newBuilder().setTableName(name(tableId)).build(),
                FeatureFlags.getDefaultInstance(), observer).run();
        return ReadRowsAssembler.rows(observer.messages, false).getFirst().getFamilies(0).getColumns(0)
                .getCellsList().stream().map(Cell::getTimestampMicros).toList();
    }

    private static StorageFactory storageFactory(String mode, Path dataDir) {
        return storageFactory(mode, dataDir, Optional.empty());
    }

    // java.time.Duration is qualified because this file imports com.google.protobuf.Duration.
    private static StorageFactory storageFactory(String mode, Path dataDir,
            Optional<java.time.Duration> flushInterval) {
        EmulatorConfig config = mock(EmulatorConfig.class);
        EmulatorConfig.StorageConfig storage = mock(EmulatorConfig.StorageConfig.class);
        EmulatorConfig.StorageServicesConfig services = mock(EmulatorConfig.StorageServicesConfig.class);
        EmulatorConfig.ServiceStorageConfig bigtable = mock(EmulatorConfig.ServiceStorageConfig.class);
        CoreStorageConfig.Wal wal = mock(CoreStorageConfig.Wal.class);
        CoreStorageConfig.Hybrid hybrid = mock(CoreStorageConfig.Hybrid.class);
        when(config.storage()).thenReturn(storage);
        when(storage.mode()).thenReturn("memory");
        when(storage.wal()).thenReturn(wal);
        when(wal.compactionIntervalMs()).thenReturn(30_000L);
        when(storage.hybrid()).thenReturn(hybrid);
        when(hybrid.flushInterval()).thenReturn(StorageSettings.DEFAULT_FLUSH_INTERVAL);
        when(storage.persistentPath()).thenReturn(dataDir.toString());
        when(storage.services()).thenReturn(services);
        when(services.bigtable()).thenReturn(bigtable);
        when(bigtable.mode()).thenReturn(Optional.of(mode));
        when(bigtable.flushInterval()).thenReturn(flushInterval);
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
        return create(tableId, table, service);
    }

    private static Table create(String tableId, Table table, BigtableTableService service) {
        return service.createTable(CreateTableRequest.newBuilder().setParent(INSTANCE).setTableId(tableId)
                .setTable(table).build());
    }

    private Table get(String tableId, Table.View view) {
        return service.getTable(GetTableRequest.newBuilder().setName(name(tableId)).setView(view).build());
    }

    private List<Table> list(Table.View view) {
        return service.listTables(ListTablesRequest.newBuilder().setParent(INSTANCE).setView(view).build())
                .getTablesList();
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

    private static String notFound(Executable call) {
        GcpException e = assertThrows(GcpException.class, call);
        assertEquals(Status.Code.NOT_FOUND, e.getGrpcCode());
        return e.getMessage();
    }

    private static void assertCode(Status.Code expected, Executable call, String message) {
        assertEquals(expected, assertThrows(GcpException.class, call, message).getGrpcCode(), message);
    }

    private final HookedStorage hookedStore = new HookedStorage();
    private final BigtableLocks hookedLocks = new BigtableLocks();
    private final InMemoryStorage<String, StoredPolicy> hookedPolicies = new InMemoryStorage<>();
    private final BigtableTableService hookedService = new BigtableTableService(hookedStore,
            new BigtableRowStore(new InMemoryStorage<>()), hookedLocks,
            IamServices.withStores(new InMemoryStorage<>(), new InMemoryStorage<>(), hookedPolicies));

    private void createHooked(String tableId) {
        hookedService.createTable(CreateTableRequest.newBuilder().setParent(INSTANCE).setTableId(tableId)
                .setTable(Table.newBuilder().putColumnFamilies("cf", ColumnFamily.getDefaultInstance())).build());
    }

    private void protectHooked(String tableId) {
        hookedService.updateTable(UpdateTableRequest.newBuilder()
                .setTable(Table.newBuilder().setName(name(tableId)).setDeletionProtection(true))
                .setUpdateMask(FieldMask.newBuilder().addPaths("deletion_protection")).build());
    }

    private void deleteHooked(String tableId) {
        hookedService.deleteTable(DeleteTableRequest.newBuilder().setName(name(tableId)).build());
    }

    private void setPolicyHooked(String tableId) {
        hookedService.setIamPolicy(SetIamPolicyRequest.newBuilder().setResource(name(tableId))
                .setPolicy(Policy.newBuilder().addBindings(Binding.newBuilder().setRole("roles/bigtable.reader")
                        .addMembers("user:reader@example.com")))
                .build());
    }

    /**
     * Runs {@code first} on one thread and holds it right after it has read the stored table. Runs {@code second}
     * on another thread, requires that thread to queue for the table's lock while {@code first} is held, then lets
     * both finish. Returns the error each call ended with, or null.
     */
    private List<GcpException> interleave(String tableId, Runnable first, Runnable second) throws Exception {
        ReentrantReadWriteLock tableLock = (ReentrantReadWriteLock) hookedLocks.table(name(tableId));
        return interleave(first, second, tableLock::hasQueuedThread);
    }

    /**
     * Runs {@code first} on one thread and holds it right after it has first read a stored table. Runs
     * {@code second} on another thread and requires it, while {@code first} is held, to wait as
     * {@code secondWaits} tells, or to finish when that is null. Then lets both finish and returns the error each
     * call ended with, or null.
     */
    private List<GcpException> interleave(Runnable first, Runnable second, Predicate<Thread> secondWaits)
            throws Exception {
        CountDownLatch firstReadTheTable = new CountDownLatch(1);
        CountDownLatch releaseFirst = new CountDownLatch(1);
        AtomicBoolean held = new AtomicBoolean();
        hookedStore.afterGet = key -> {
            if (held.compareAndSet(false, true)) {
                firstReadTheTable.countDown();
                try {
                    assertTrue(releaseFirst.await(10, TimeUnit.SECONDS));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(e);
                }
            }
        };
        try {
            FutureTask<GcpException> firstCall = new FutureTask<>(capturing(first));
            new Thread(firstCall, "first-call").start();
            assertTrue(firstReadTheTable.await(10, TimeUnit.SECONDS));

            FutureTask<GcpException> secondCall = new FutureTask<>(capturing(second));
            Thread secondThread = new Thread(secondCall, "second-call");
            secondThread.start();
            GcpException secondError = null;
            try {
                if (secondWaits == null) {
                    secondError = secondCall.get(10, TimeUnit.SECONDS);
                } else {
                    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                    while (!secondWaits.test(secondThread) && !secondCall.isDone() && System.nanoTime() < deadline) {
                        Thread.onSpinWait();
                    }
                    assertTrue(secondWaits.test(secondThread), "the second call must wait for the first");
                }
            } finally {
                releaseFirst.countDown();
            }
            GcpException firstError = firstCall.get(10, TimeUnit.SECONDS);
            return Arrays.asList(firstError, secondWaits == null ? secondError : secondCall.get(10, TimeUnit.SECONDS));
        } finally {
            hookedStore.afterGet = null;
        }
    }

    private static Callable<GcpException> capturing(Runnable call) {
        return () -> {
            try {
                call.run();
                return null;
            } catch (GcpException e) {
                return e;
            }
        };
    }

    /** Table storage that can run a hook after each read. */
    private static final class HookedStorage implements StorageBackend<String, StoredTable> {
        private final InMemoryStorage<String, StoredTable> delegate = new InMemoryStorage<>();
        volatile Consumer<String> afterGet;

        @Override
        public void put(String key, StoredTable value) {
            delegate.put(key, value);
        }

        @Override
        public Optional<StoredTable> get(String key) {
            Optional<StoredTable> value = delegate.get(key);
            Consumer<String> hook = afterGet;
            if (hook != null) {
                hook.accept(key);
            }
            return value;
        }

        @Override
        public void delete(String key) {
            delegate.delete(key);
        }

        @Override
        public List<StoredTable> scan(Predicate<String> keyFilter) {
            return delegate.scan(keyFilter);
        }

        @Override
        public Set<String> keys() {
            return delegate.keys();
        }

        @Override
        public void flush() {
            delegate.flush();
        }

        @Override
        public void load() {
            delegate.load();
        }

        @Override
        public void clear() {
            delegate.clear();
        }
    }
}
