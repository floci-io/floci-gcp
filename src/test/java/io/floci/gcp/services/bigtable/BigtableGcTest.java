package io.floci.gcp.services.bigtable;

import com.google.bigtable.admin.v2.ColumnFamily;
import com.google.bigtable.admin.v2.CreateTableRequest;
import com.google.bigtable.admin.v2.GcRule;
import com.google.bigtable.admin.v2.ModifyColumnFamiliesRequest;
import com.google.bigtable.admin.v2.Table;
import com.google.bigtable.admin.v2.Type;
import com.google.bigtable.v2.Cell;
import com.google.bigtable.v2.FeatureFlags;
import com.google.bigtable.v2.MutateRowRequest;
import com.google.bigtable.v2.Mutation;
import com.google.bigtable.v2.ReadModifyWriteRowRequest;
import com.google.bigtable.v2.ReadModifyWriteRule;
import com.google.bigtable.v2.ReadRowsRequest;
import com.google.bigtable.v2.ReadRowsResponse;
import com.google.bigtable.v2.Row;
import com.google.bigtable.v2.Value;
import com.google.protobuf.ByteString;
import com.google.protobuf.util.Durations;
import io.floci.core.storage.InMemoryStorage;
import io.floci.gcp.services.iam.IamServices;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class BigtableGcTest {

    private static final String INSTANCE = "projects/p1/instances/i1";
    private static final String TABLE = INSTANCE + "/tables/t1";
    private static final long HOUR = 3_600_000_000L;

    private static final GcRule VERSIONS_2 = GcRule.newBuilder().setMaxNumVersions(2).build();
    private static final GcRule AGE_1H = GcRule.newBuilder().setMaxAge(Durations.fromHours(1)).build();

    private final BigtableRowStore rowStore = new BigtableRowStore(new InMemoryStorage<>());
    private final BigtableLocks locks = new BigtableLocks();
    private final BigtableTableService tables = new BigtableTableService(new InMemoryStorage<>(),
            rowStore, locks, IamServices.inMemory());
    private final BigtableGcSchedule schedule = new BigtableGcSchedule();
    private final BigtableDataService data = new BigtableDataService(tables, rowStore, locks, schedule);
    private final BigtableGcSweeper sweeper = new BigtableGcSweeper(tables, rowStore, locks, schedule, null, 0,
            true);

    @Test
    void maxVersionsAndMaxAgeSelectByPositionAndTimestamp() {
        long[] timestamps = {500, 400, 300, 200};

        assertArrayEquals(new boolean[] {false, false, true, true}, BigtableGc.garbage(VERSIONS_2, timestamps, 0));
        assertArrayEquals(new boolean[] {false, false, true, true},
                BigtableGc.garbage(GcRule.newBuilder().setMaxAge(Durations.fromMicros(100)).build(), timestamps, 450));
        assertArrayEquals(new boolean[4], BigtableGc.garbage(GcRule.getDefaultInstance(), timestamps, 0));
    }

    @Test
    void unionSelectsWhatAnyRuleSelectsAndIntersectionWhatAll() {
        long[] timestamps = {500, 400, 300, 200};
        GcRule age = GcRule.newBuilder().setMaxAge(Durations.fromMicros(250)).build();
        GcRule versions = GcRule.newBuilder().setMaxNumVersions(3).build();

        assertArrayEquals(new boolean[] {false, false, true, true}, BigtableGc.garbage(GcRule.newBuilder()
                .setUnion(GcRule.Union.newBuilder().addRules(age).addRules(versions)).build(), timestamps, 600));
        assertArrayEquals(new boolean[] {false, false, false, true}, BigtableGc.garbage(GcRule.newBuilder()
                .setIntersection(GcRule.Intersection.newBuilder().addRules(age).addRules(versions)).build(),
                timestamps, 600));
        assertArrayEquals(new boolean[4], BigtableGc.garbage(GcRule.newBuilder()
                .setIntersection(GcRule.Intersection.getDefaultInstance()).build(), timestamps, 600));
        assertArrayEquals(new boolean[4], BigtableGc.garbage(GcRule.newBuilder()
                .setUnion(GcRule.Union.getDefaultInstance()).build(), timestamps, 600));
    }

    @Test
    void writesApplyTheRulesOfTheirFamilies() {
        createTable(VERSIONS_2);

        for (long ts = 1000; ts <= 4000; ts += 1000) {
            mutate("r1", set("gc", "q", ts), set("keep", "q", ts));
        }

        Row row = readAll().getFirst();
        assertEquals(List.of(4000L, 3000L), timestamps(row, 0));
        assertEquals(List.of(4000L, 3000L, 2000L, 1000L), timestamps(row, 1));
    }

    @Test
    void aWriteOfCellsAlreadyPastMaxAgeLeavesNoRow() {
        createTable(AGE_1H);
        long old = now() - 2 * HOUR;

        mutate("r1", set("gc", "q", old));
        mutate("r2", set("gc", "q", old), set("gc", "q", now()));

        assertEquals(List.of("r2"), readAll().stream().map(r -> r.getKey().toStringUtf8()).toList());
        assertEquals(1, readAll().getFirst().getFamilies(0).getColumns(0).getCellsCount());
    }

    @Test
    void readModifyWriteKeepsOnlyTheVersionsTheRuleAllows() {
        createTable(GcRule.newBuilder().setMaxNumVersions(1).build());

        for (int i = 0; i < 3; i++) {
            data.readModifyWriteRow(ReadModifyWriteRowRequest.newBuilder().setTableName(TABLE)
                    .setRowKey(ByteString.copyFromUtf8("r1")).addRules(ReadModifyWriteRule.newBuilder()
                            .setFamilyName("gc").setColumnQualifier(ByteString.copyFromUtf8("n"))
                            .setIncrementAmount(1))
                    .build());
        }

        Cell cell = readAll().getFirst().getFamilies(0).getColumns(0).getCells(0);
        assertEquals(1, readAll().getFirst().getFamilies(0).getColumns(0).getCellsCount());
        assertEquals(3, cell.getValue().asReadOnlyByteBuffer().getLong());
    }

    @Test
    void aggregateFamiliesFollowTheirRulesOnWritesAndSweeps() {
        Type sum = int64Sum();
        tables.createTable(CreateTableRequest.newBuilder().setParent(INSTANCE).setTableId("t1")
                .setTable(Table.newBuilder().setGranularity(Table.TimestampGranularity.MILLIS)
                        .putColumnFamilies("sum", ColumnFamily.newBuilder().setValueType(sum)
                                .setGcRule(GcRule.newBuilder().setMaxNumVersions(1)).build())
                        .putColumnFamilies("aged", ColumnFamily.newBuilder().setValueType(sum).setGcRule(AGE_1H)
                                .build()))
                .build());
        long now = now();
        assertEquals(0, sweeper.sweep(now));

        mutate("r1", add("sum", 1000, 1), add("sum", 2000, 2), merge("sum", 3000, 3));
        mutate("r1", add("sum", 3000, 4));
        mutate("r2", add("aged", now, 5));
        mutate("r3", merge("aged", now, 6));

        Cell cell = readAll().getFirst().getFamilies(0).getColumns(0).getCells(0);
        assertEquals(1, readAll().getFirst().getFamilies(0).getColumns(0).getCellsCount());
        assertEquals(3000, cell.getTimestampMicros());
        assertEquals(7, cell.getValue().asReadOnlyByteBuffer().getLong());
        assertFalse(schedule.isDue(BigtableRowStore.prefix(tables.requireTable(TABLE)),
                BigtableGc.rules(BigtableTableService.schemaOf(tables.requireTable(TABLE))), now + HOUR - 1000));
        assertEquals(2, sweeper.sweep(now + HOUR + 1000));
        assertEquals(List.of("r1"), readAll().stream().map(r -> r.getKey().toStringUtf8()).toList());
    }

    @Test
    void eachAggregateWriteMakesASweptTableDueWhenItsCellCanExpire() {
        tables.createTable(CreateTableRequest.newBuilder().setParent(INSTANCE).setTableId("t1")
                .setTable(Table.newBuilder().setGranularity(Table.TimestampGranularity.MILLIS)
                        .putColumnFamilies("aged", ColumnFamily.newBuilder().setValueType(int64Sum())
                                .setGcRule(AGE_1H).build()))
                .build());
        String prefix = BigtableRowStore.prefix(tables.requireTable(TABLE));
        Map<String, GcRule> rules = BigtableGc.rules(BigtableTableService.schemaOf(tables.requireTable(TABLE)));
        long now = now();
        assertEquals(0, sweeper.sweep(now));

        mutate("r1", merge("aged", now - HOUR / 2, 1));
        assertFalse(schedule.isDue(prefix, rules, now + HOUR / 2 - 1000));
        assertEquals(1, sweeper.sweep(now + HOUR / 2 + 1000));

        mutate("r2", add("aged", now, 2));
        assertFalse(schedule.isDue(prefix, rules, now + HOUR - 1000));
        assertEquals(1, sweeper.sweep(now + HOUR + 1000));
    }

    @Test
    void sweepCollectsAgedCellsAndDeletesEmptyRows() {
        createTable(AGE_1H);
        long now = now();
        mutate("r1", set("gc", "q", now), set("keep", "q", now));
        mutate("r2", set("gc", "q", now));

        assertEquals(0, sweeper.sweep(now + HOUR / 2));
        assertEquals(2, sweeper.sweep(now + 2 * HOUR));

        List<Row> rows = readAll();
        assertEquals(1, rows.size());
        assertEquals("keep", rows.getFirst().getFamilies(0).getName());
        assertEquals(1, rowStore.rows(tables.requireTable(TABLE)).size());
    }

    @Test
    void sweepAppliesARuleAddedAfterTheWrites() {
        createTable(GcRule.getDefaultInstance());
        for (long ts = 1000; ts <= 3000; ts += 1000) {
            mutate("r1", set("gc", "q", ts));
        }
        assertEquals(0, sweeper.sweep(now()));

        tables.modifyColumnFamilies(ModifyColumnFamiliesRequest.newBuilder().setName(TABLE)
                .addModifications(ModifyColumnFamiliesRequest.Modification.newBuilder().setId("gc")
                        .setUpdate(ColumnFamily.newBuilder().setGcRule(VERSIONS_2)))
                .build());

        assertEquals(1, sweeper.sweep(now()));
        assertEquals(List.of(3000L, 2000L), timestamps(readAll().getFirst(), 0));
    }

    @Test
    void sweepSkipsAVersionsOnlyTableUntilItsRulesChange() {
        createTable(GcRule.newBuilder().setMaxNumVersions(3).build());
        mutate("r1", set("gc", "q", 1000));
        assertEquals(0, sweeper.sweep(now()));
        plant("r1", 1000, 2000, 3000, 4000);

        assertEquals(0, sweeper.sweep(now()));

        tables.modifyColumnFamilies(ModifyColumnFamiliesRequest.newBuilder().setName(TABLE)
                .addModifications(ModifyColumnFamiliesRequest.Modification.newBuilder().setId("gc")
                        .setUpdate(ColumnFamily.newBuilder().setGcRule(VERSIONS_2)))
                .build());
        assertEquals(1, sweeper.sweep(now()));
        assertEquals(List.of(4000L, 3000L), timestamps(readAll().getFirst(), 0));
    }

    @Test
    void sweepSkipsAMaxAgeTableUntilItsOldestCellCanExpire() {
        createTable(AGE_1H);
        long now = now();
        mutate("r1", set("gc", "q", now));
        assertEquals(0, sweeper.sweep(now));
        plant("r2", now - 2 * HOUR);

        assertEquals(0, sweeper.sweep(now + HOUR / 2));
        assertEquals(2, sweeper.sweep(now + HOUR + 1000));
        assertEquals(List.of(), readAll());
    }

    @Test
    void aWriteMakesASweptTableDueWhenItsCellCanExpire() {
        createTable(AGE_1H);
        long now = now();
        assertEquals(0, sweeper.sweep(now));

        mutate("r1", set("gc", "q", now));

        assertFalse(schedule.isDue(BigtableRowStore.prefix(tables.requireTable(TABLE)),
                BigtableGc.rules(BigtableTableService.schemaOf(tables.requireTable(TABLE))), now + HOUR - 1000));
        assertEquals(1, sweeper.sweep(now + HOUR + 1000));
    }

    @Test
    void aWriteDuringASweepKeepsTheTableDue() {
        Map<String, GcRule> rules = Map.of("gc", AGE_1H);
        schedule.startSweep("t#1/");
        schedule.written("t#1/", 5000);
        schedule.finishSweep("t#1/", rules, Long.MAX_VALUE);

        assertFalse(schedule.isDue("t#1/", rules, 4999));
        assertTrue(schedule.isDue("t#1/", rules, 5000));
        assertTrue(schedule.isDue("t#1/", Map.of("gc", VERSIONS_2), 0));
        assertTrue(schedule.isDue("other#1/", rules, 0));
    }

    @Test
    void aRuleChangedDuringASweepAppliesToTheRowsItHasNotReached() {
        createTable(GcRule.newBuilder().setMaxNumVersions(3).build());
        mutate("r1", set("gc", "q", 1000));
        assertEquals(0, sweeper.sweep(now()));
        plant("r1", 1000, 2000, 3000, 4000);
        plant("r2", 1000, 2000, 3000, 4000);
        modifyRule(VERSIONS_2);
        String second = BigtableRowStore.key(tables.requireTable(TABLE), ByteString.copyFromUtf8("r2"));
        sweeper.beforeCollect = key -> {
            if (key.equals(second)) {
                modifyRule(GcRule.newBuilder().setMaxNumVersions(3).build());
            }
        };

        assertEquals(2, sweeper.sweep(now()));

        List<Row> rows = readAll();
        assertEquals(List.of(4000L, 3000L), timestamps(rows.get(0), 0));
        assertEquals(List.of(4000L, 3000L, 2000L), timestamps(rows.get(1), 0));
    }

    @Test
    void aWriteDuringASweepToARowItPassedKeepsTheTableDue() {
        createTable(AGE_1H);
        long now = now();
        plant("r1", now - 2 * HOUR);
        plant("r2", now - 2 * HOUR);
        String second = BigtableRowStore.key(tables.requireTable(TABLE), ByteString.copyFromUtf8("r2"));
        sweeper.beforeCollect = key -> {
            if (key.equals(second)) {
                mutate("r1", set("gc", "q", now));
            }
        };

        assertEquals(2, sweeper.sweep(now));
        sweeper.beforeCollect = key -> { };

        assertEquals(0, sweeper.sweep(now + HOUR / 2));
        assertEquals(1, sweeper.sweep(now + HOUR + 1000));
        assertEquals(List.of(), readAll());
    }

    @Test
    void aReadModifyWriteMakesASweptTableDueWhenItsCellCanExpire() {
        createTable(AGE_1H);
        long now = now();
        assertEquals(0, sweeper.sweep(now));

        data.readModifyWriteRow(ReadModifyWriteRowRequest.newBuilder().setTableName(TABLE)
                .setRowKey(ByteString.copyFromUtf8("r1")).addRules(ReadModifyWriteRule.newBuilder()
                        .setFamilyName("gc").setColumnQualifier(ByteString.copyFromUtf8("n")).setIncrementAmount(1))
                .build());

        assertEquals(1, sweeper.sweep(now + 2 * HOUR));
        assertEquals(List.of(), readAll());
    }

    @Test
    void sweepSkipsAnIntersectionTableWhoseAgedCellsOnlyAWriteCanCollect() {
        // Drop old versions, but keep the newest of each column whatever its age.
        createTable(GcRule.newBuilder().setIntersection(GcRule.Intersection.newBuilder().addRules(AGE_1H)
                .addRules(GcRule.newBuilder().setMaxNumVersions(1))).build());
        long now = now();
        plant("r1", now - 2 * HOUR);
        assertEquals(0, sweeper.sweep(now));

        String prefix = BigtableRowStore.prefix(tables.requireTable(TABLE));
        Map<String, GcRule> rules = BigtableGc.rules(BigtableTableService.schemaOf(tables.requireTable(TABLE)));
        assertFalse(schedule.isDue(prefix, rules, now + 10 * HOUR));

        mutate("r1", set("gc", "q", now));
        assertEquals(List.of(now), readAll().getFirst().getFamilies(0).getColumns(0).getCellsList().stream()
                .map(Cell::getTimestampMicros).toList());
    }

    @Test
    void agesAreEveryDistinctMaxAgeAnywhereInTheRule() {
        GcRule nested = GcRule.newBuilder().setUnion(GcRule.Union.newBuilder().addRules(VERSIONS_2).addRules(AGE_1H)
                .addRules(GcRule.newBuilder().setIntersection(GcRule.Intersection.newBuilder().addRules(AGE_1H)
                        .addRules(GcRule.newBuilder().setMaxAge(Durations.fromMinutes(5)))))).build();

        Map<String, long[]> ages = BigtableGc.ages(Map.of("n", nested, "v", VERSIONS_2));

        assertEquals(Set.of("n"), ages.keySet());
        assertArrayEquals(new long[] {300_000_000L, HOUR}, ages.get("n"));
        assertEquals(Long.MAX_VALUE, BigtableGc.dueAt(Long.MAX_VALUE - 5, HOUR));
    }

    @Test
    void aCellIsNextDueAtTheFirstAgeItHasNotCrossed() {
        long[] ages = {HOUR, 2 * HOUR};

        assertEquals(1000 + HOUR, BigtableGc.dueAfter(1000, ages, 1000));
        assertEquals(1000 + HOUR, BigtableGc.dueAfter(1000, ages, 1000 + HOUR));
        assertEquals(1000 + 2 * HOUR, BigtableGc.dueAfter(1000, ages, 1001 + HOUR));
        assertEquals(Long.MAX_VALUE, BigtableGc.dueAfter(1000, ages, 1001 + 2 * HOUR));
    }

    /** Stores cells in the gc family behind the data service's back, so no write applies the rules. */
    private void plant(String key, long... timestamps) {
        BigtableRow row = new BigtableRow();
        for (long ts : timestamps) {
            row.setCell("gc", ByteString.copyFromUtf8("q"), ts, ByteString.copyFromUtf8("v" + ts));
        }
        rowStore.write(tables.requireTable(TABLE), BigtableRowStore.key(tables.requireTable(TABLE),
                ByteString.copyFromUtf8(key)), row.encode());
    }

    private void createTable(GcRule rule) {
        tables.createTable(CreateTableRequest.newBuilder().setParent(INSTANCE).setTableId("t1")
                .setTable(Table.newBuilder().setGranularity(Table.TimestampGranularity.MILLIS)
                        .putColumnFamilies("gc", ColumnFamily.newBuilder().setGcRule(rule).build())
                        .putColumnFamilies("keep", ColumnFamily.getDefaultInstance()))
                .build());
    }

    private void modifyRule(GcRule rule) {
        tables.modifyColumnFamilies(ModifyColumnFamiliesRequest.newBuilder().setName(TABLE)
                .addModifications(ModifyColumnFamiliesRequest.Modification.newBuilder().setId("gc")
                        .setUpdate(ColumnFamily.newBuilder().setGcRule(rule)))
                .build());
    }

    private void mutate(String key, Mutation... mutations) {
        data.mutateRow(MutateRowRequest.newBuilder().setTableName(TABLE).setRowKey(ByteString.copyFromUtf8(key))
                .addAllMutations(List.of(mutations)).build());
    }

    private static Mutation set(String family, String qualifier, long timestamp) {
        return Mutation.newBuilder().setSetCell(Mutation.SetCell.newBuilder().setFamilyName(family)
                .setColumnQualifier(ByteString.copyFromUtf8(qualifier)).setTimestampMicros(timestamp)
                .setValue(ByteString.copyFromUtf8("v" + timestamp))).build();
    }

    private static Mutation add(String family, long timestamp, long input) {
        return Mutation.newBuilder().setAddToCell(Mutation.AddToCell.newBuilder().setFamilyName(family)
                .setColumnQualifier(Value.newBuilder().setRawValue(ByteString.copyFromUtf8("q")))
                .setTimestamp(Value.newBuilder().setRawTimestampMicros(timestamp))
                .setInput(Value.newBuilder().setIntValue(input))).build();
    }

    private static Mutation merge(String family, long timestamp, long state) {
        return Mutation.newBuilder().setMergeToCell(Mutation.MergeToCell.newBuilder().setFamilyName(family)
                .setColumnQualifier(Value.newBuilder().setRawValue(ByteString.copyFromUtf8("q")))
                .setTimestamp(Value.newBuilder().setRawTimestampMicros(timestamp))
                .setInput(Value.newBuilder().setBytesValue(ByteString.copyFrom(ByteBuffer.allocate(Long.BYTES)
                        .putLong(state).array())))).build();
    }

    private List<Row> readAll() {
        RecordingStreamObserver<ReadRowsResponse> observer = new RecordingStreamObserver<>(Integer.MAX_VALUE);
        data.readRows(ReadRowsRequest.newBuilder().setTableName(TABLE).build(), FeatureFlags.getDefaultInstance(),
                observer).run();
        return ReadRowsAssembler.rows(observer.messages, false);
    }

    private static List<Long> timestamps(Row row, int family) {
        return row.getFamilies(family).getColumns(0).getCellsList().stream().map(Cell::getTimestampMicros).toList();
    }

    private static Type int64Sum() {
        Type int64 = Type.newBuilder().setInt64Type(Type.Int64.newBuilder().setEncoding(Type.Int64.Encoding.newBuilder()
                .setBigEndianBytes(Type.Int64.Encoding.BigEndianBytes.getDefaultInstance()))).build();
        return Type.newBuilder().setAggregateType(Type.Aggregate.newBuilder().setInputType(int64)
                .setSum(Type.Aggregate.Sum.getDefaultInstance())).build();
    }

    private static long now() {
        return ChronoUnit.MICROS.between(Instant.EPOCH, Instant.now().truncatedTo(ChronoUnit.MILLIS));
    }
}
