package io.floci.gcp.services.bigtable;

import com.google.bigtable.admin.v2.ColumnFamily;
import com.google.bigtable.admin.v2.CreateTableRequest;
import com.google.bigtable.admin.v2.DeleteTableRequest;
import com.google.bigtable.admin.v2.DropRowRangeRequest;
import com.google.bigtable.admin.v2.GetTableRequest;
import com.google.bigtable.admin.v2.ModifyColumnFamiliesRequest;
import com.google.bigtable.admin.v2.ModifyColumnFamiliesRequest.Modification;
import com.google.bigtable.admin.v2.Table;
import com.google.bigtable.admin.v2.Type;
import com.google.bigtable.v2.Cell;
import com.google.bigtable.v2.CheckAndMutateRowRequest;
import com.google.bigtable.v2.CheckAndMutateRowResponse;
import com.google.bigtable.v2.Column;
import com.google.bigtable.v2.Family;
import com.google.bigtable.v2.FeatureFlags;
import com.google.bigtable.v2.MutateRowRequest;
import com.google.bigtable.v2.MutateRowsRequest;
import com.google.bigtable.v2.MutateRowsResponse;
import com.google.bigtable.v2.Mutation;
import com.google.bigtable.v2.PingAndWarmRequest;
import com.google.bigtable.v2.ReadIterationStats;
import com.google.bigtable.v2.ReadModifyWriteRowRequest;
import com.google.bigtable.v2.ReadModifyWriteRule;
import com.google.bigtable.v2.ReadRowsRequest;
import com.google.bigtable.v2.ReadRowsResponse;
import com.google.bigtable.v2.Row;
import com.google.bigtable.v2.RowFilter;
import com.google.bigtable.v2.RowRange;
import com.google.bigtable.v2.RowSet;
import com.google.bigtable.v2.SampleRowKeysRequest;
import com.google.bigtable.v2.SampleRowKeysResponse;
import com.google.bigtable.v2.TimestampRange;
import com.google.bigtable.v2.Value;
import com.google.protobuf.ByteString;
import com.google.rpc.Code;
import io.floci.core.storage.InMemoryStorage;
import io.floci.gcp.core.common.GcpException;
import io.floci.gcp.services.iam.IamServices;
import io.grpc.Status;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.BooleanSupplier;
import java.util.stream.IntStream;
import java.util.stream.LongStream;

import static org.junit.jupiter.api.Assertions.*;

class BigtableDataServiceTest {

    private static final String INSTANCE = "projects/p1/instances/i1";
    private static final String TABLE = INSTANCE + "/tables/t1";
    private static final FeatureFlags REVERSE_SCANS = FeatureFlags.newBuilder().setReverseScans(true).build();
    private static final Mutation DELETE_ROW = Mutation.newBuilder()
            .setDeleteFromRow(Mutation.DeleteFromRow.getDefaultInstance()).build();

    private final InMemoryStorage<String, byte[]> rowBackend = new InMemoryStorage<>();
    private final BigtableRowStore rowStore = new BigtableRowStore(rowBackend);
    private final BigtableLocks locks = new BigtableLocks();
    private final BigtableTableService tables = new BigtableTableService(new InMemoryStorage<>(),
            rowStore, locks, IamServices.inMemory());
    private final BigtableDataService data = new BigtableDataService(tables, rowStore, locks);

    @BeforeEach
    void createTable() {
        createTable(Table.TimestampGranularity.MILLIS, "b", "a");
    }

    @Test
    void readReturnsFamiliesQualifiersAndCellsInWireOrder() {
        mutate("r1", set("b", "q", 1000, "b"), set("a", "z", 1000, "az"), set("a", "ÿ", 1000, "aff"),
                set("a", "z", 3000, "az3"), set("a", "z", 2000, "az2"));

        Row row = readAll().getFirst();

        assertEquals(List.of("a", "b"), row.getFamiliesList().stream().map(Family::getName).toList());
        assertEquals(List.of(bytes("z"), bytes("\u00ff")),
                row.getFamilies(0).getColumnsList().stream().map(Column::getQualifier).toList());
        assertEquals(List.of(3000L, 2000L, 1000L), row.getFamilies(0).getColumns(0).getCellsList().stream()
                .map(Cell::getTimestampMicros).toList());
    }

    @Test
    void sameTimestampOverwritesAndServerTimestampIsTruncatedToMillis() {
        long before = ChronoUnit.MICROS.between(Instant.EPOCH, Instant.now().truncatedTo(ChronoUnit.MILLIS));
        mutate("r1", set("a", "q", 1000, "old"), set("a", "q", 1000, "new"), set("a", "s", -1, "now"));

        Row row = readAll().getFirst();

        assertEquals("new", row.getFamilies(0).getColumns(0).getCells(0).getValue().toStringUtf8());
        long server = row.getFamilies(0).getColumns(1).getCells(0).getTimestampMicros();
        assertEquals(0, server % 1000);
        assertTrue(server >= before);
    }

    @Test
    void microsGranularityAcceptsAnyTimestamp() {
        createTable("micros", Table.TimestampGranularity.MICROS);

        data.mutateRow(MutateRowRequest.newBuilder().setTableName(INSTANCE + "/tables/micros")
                .setRowKey(bytes("r1")).addMutations(set("a", "q", 1001, "v")).build());

        assertCode(Status.Code.INVALID_ARGUMENT, () -> mutate("r1", set("a", "q", 1001, "v")));
    }

    @Test
    void clientGeneratedTimestampsAreTruncatedToTheGranularityAndOthersRejected() {
        createTable("micros", Table.TimestampGranularity.MICROS);
        Mutation clientGenerated = set("a", "q", 1_234_567, "v").toBuilder()
                .setTimestampOrigin(Mutation.TimestampOrigin.CLIENT_AUTO_GENERATED).build();

        mutate("r1", clientGenerated);
        data.mutateRow(MutateRowRequest.newBuilder().setTableName(INSTANCE + "/tables/micros")
                .setRowKey(bytes("r1")).addMutations(clientGenerated).build());

        assertEquals(1_234_000, readAll().getFirst().getFamilies(0).getColumns(0).getCells(0).getTimestampMicros());
        assertEquals(1_234_567, read(request().setTableName(INSTANCE + "/tables/micros").build(),
                FeatureFlags.getDefaultInstance()).getFirst().getFamilies(0).getColumns(0).getCells(0)
                .getTimestampMicros());
        assertCode(Status.Code.INVALID_ARGUMENT, () -> mutate("r1", set("a", "q", 1_234_567, "v").toBuilder()
                .setTimestampOrigin(Mutation.TimestampOrigin.USER_SPECIFIED).build()));
        assertCode(Status.Code.INVALID_ARGUMENT, () -> mutate("r1", set("a", "q", -5, "v").toBuilder()
                .setTimestampOrigin(Mutation.TimestampOrigin.CLIENT_AUTO_GENERATED).build()));
    }

    @Test
    void mutateRowIsAtomic() {
        mutate("r1", set("a", "q", 1000, "v1"));

        assertCode(Status.Code.NOT_FOUND, () -> mutate("r1", set("a", "q", 2000, "v2"), set("zz", "q", 1000, "x")));

        assertEquals(1, readAll().getFirst().getFamilies(0).getColumns(0).getCellsCount());
    }

    @Test
    void mutateRowRejectsInvalidRequests() {
        assertCode(Status.Code.INVALID_ARGUMENT, () -> mutate("", set("a", "q", 1000, "v")));
        assertCode(Status.Code.INVALID_ARGUMENT, () -> mutate("x".repeat(4097), set("a", "q", 1000, "v")));
        assertCode(Status.Code.INVALID_ARGUMENT, () -> mutate("r1"));
        assertCode(Status.Code.INVALID_ARGUMENT, () -> mutate("r1", set("a", "q", 1001, "v")));
        assertCode(Status.Code.INVALID_ARGUMENT, () -> mutate("r1", set("a", "q", -5000, "v")));
        assertCode(Status.Code.INVALID_ARGUMENT, () -> mutate("r1", Mutation.getDefaultInstance()));
        assertCode(Status.Code.INVALID_ARGUMENT, () -> mutate("r1", Mutation.newBuilder()
                .setAddToCell(Mutation.AddToCell.newBuilder().setFamilyName("a")).build()));
        assertCode(Status.Code.INVALID_ARGUMENT, () -> mutate("r1", deleteColumn("a", "q", 5000, 2000)));
        assertCode(Status.Code.NOT_FOUND, () -> mutate("r1", Mutation.newBuilder()
                .setDeleteFromFamily(Mutation.DeleteFromFamily.newBuilder().setFamilyName("zz")).build()));
        assertCode(Status.Code.NOT_FOUND, () -> data.mutateRow(MutateRowRequest.newBuilder()
                .setTableName(INSTANCE + "/tables/nope").setRowKey(bytes("r1"))
                .addMutations(set("a", "q", 1000, "v")).build()));
        assertCode(Status.Code.INVALID_ARGUMENT, () -> data.mutateRow(MutateRowRequest.newBuilder()
                .setRowKey(bytes("r1")).addMutations(set("a", "q", 1000, "v")).build()));
        assertCode(Status.Code.NOT_FOUND, () -> data.mutateRow(MutateRowRequest.newBuilder()
                .setAuthorizedViewName(TABLE + "/authorizedViews/v").setRowKey(bytes("r1"))
                .addMutations(set("a", "q", 1000, "v")).build()));
        assertEquals(List.of(), readAll());
    }

    @Test
    void deletesRemoveCellsAndEmptyRowsDisappear() {
        mutate("r1", set("a", "q", 1000, "1"), set("a", "q", 2000, "2"), set("a", "q", 3000, "3"),
                set("a", "p", 1000, "p"), set("b", "q", 1000, "b"));

        mutate("r1", deleteColumn("a", "q", 2000, 3000));
        assertEquals(List.of(3000L, 1000L), readAll().getFirst().getFamilies(0).getColumns(1).getCellsList()
                .stream().map(Cell::getTimestampMicros).toList());

        mutate("r1", deleteColumn("a", "q", 1000, 0), Mutation.newBuilder()
                .setDeleteFromFamily(Mutation.DeleteFromFamily.newBuilder().setFamilyName("b")).build());
        Row row = readAll().getFirst();
        assertEquals(1, row.getFamiliesCount());
        assertEquals(ByteString.copyFromUtf8("p"), row.getFamilies(0).getColumns(0).getQualifier());

        mutate("r1", Mutation.newBuilder().setDeleteFromRow(Mutation.DeleteFromRow.getDefaultInstance()).build());
        assertEquals(List.of(), readAll());

        mutate("r2", set("a", "q", 1000, "v"),
                Mutation.newBuilder().setDeleteFromRow(Mutation.DeleteFromRow.getDefaultInstance()).build());
        assertEquals(List.of(), readAll());
    }

    @Test
    void mutateRowsFailsEveryEntryWhenOneNamesAnUnknownFamily() {
        MutateRowsResponse response = data.mutateRows(MutateRowsRequest.newBuilder().setTableName(TABLE)
                .addEntries(entry("r1", set("a", "q", 1000, "v")))
                .addEntries(entry("r2", set("zz", "q", 1000, "v")))
                .addEntries(entry("r3", set("a", "q", 1000, "v")))
                .build());

        assertEquals(List.of(5, 5, 5), response.getEntriesList().stream()
                .map(entry -> entry.getStatus().getCode()).toList());
        assertEquals(List.of(0L, 1L, 2L), response.getEntriesList().stream()
                .map(MutateRowsResponse.Entry::getIndex).toList());
        assertEquals("Error while mutating the row 'r1' (" + TABLE + ") : Requested column family not found.",
                response.getEntries(0).getStatus().getMessage());
        assertEquals(List.of(), readAll());

        response = data.mutateRows(MutateRowsRequest.newBuilder().setTableName(TABLE)
                .addEntries(entry("r1", set("a", "q", 1000, "v")))
                .addEntries(entry("r2", set("a", "q", 1000, "v")))
                .build());
        assertEquals(List.of(0, 0), response.getEntriesList().stream()
                .map(entry -> entry.getStatus().getCode()).toList());
        assertEquals(List.of("r1", "r2"), keys(readAll()));
        assertCode(Status.Code.INVALID_ARGUMENT, () -> data.mutateRows(MutateRowsRequest.newBuilder()
                .setTableName(TABLE).build()));
    }

    @Test
    void largeMutateRowsAnswersAreSplitIntoMessagesOfAboutOneMiB() {
        MutateRowsRequest.Builder request = MutateRowsRequest.newBuilder().setTableName(TABLE);
        for (int i = 0; i < 1000; i++) {
            request.addEntries(entry(String.format("%04d", i) + "k".repeat(4092), set("zz", "q", 1000, "v")));
        }

        List<MutateRowsResponse> responses = BigtableDataService.responses(data.mutateRows(request.build()));

        assertTrue(responses.size() > 1);
        for (MutateRowsResponse response : responses) {
            assertTrue(response.getSerializedSize() <= BigtableDataService.MAX_MUTATE_ROWS_RESPONSE_BYTES);
        }
        assertEquals(LongStream.range(0, 1000).boxed().toList(), responses.stream()
                .flatMap(response -> response.getEntriesList().stream()).map(MutateRowsResponse.Entry::getIndex)
                .toList());
        assertEquals(1, BigtableDataService.responses(MutateRowsResponse.getDefaultInstance()).size());
    }

    @Test
    void mutateRowsFailsWholeOnAMalformedEntry() {
        assertEquals("Error in field 'Entry list' : Error in element #1 : No mutations provided in entry",
                message(() -> data.mutateRows(MutateRowsRequest.newBuilder().setTableName(TABLE)
                        .addEntries(entry("r1", set("a", "q", 1000, "v"))).addEntries(entry("r2")).build())));
        assertEquals("Error in field 'Entry list' : Error in element #1 : Row keys must be non-empty",
                message(() -> data.mutateRows(MutateRowsRequest.newBuilder().setTableName(TABLE)
                        .addEntries(entry("r1", set("a", "q", 1000, "v")))
                        .addEntries(entry("", set("a", "q", 1000, "v"))).build())));
        assertEquals("Error in field 'entries' : Error in element #1 : Error in field 'Mutation list' : Error in"
                + " element #0 : Timestamp granularity mismatch. Expected a multiple of 1000 (millisecond"
                + " granularity), but got 1500.",
                message(() -> data.mutateRows(MutateRowsRequest.newBuilder().setTableName(TABLE)
                        .addEntries(entry("r1", set("a", "q", 1000, "v")))
                        .addEntries(entry("r2", deleteColumn("a", "q", 1500, 0))).build())));
        assertEquals(List.of(), readAll());
    }

    @Test
    void readRowsChecksRowKeysAndRequestSize() {
        assertEquals("Error in field 'row_keys element #0' : Row keys must be non-empty", message(() ->
                data.readRows(request().setRows(RowSet.newBuilder().addRowKeys(ByteString.EMPTY)).build(),
                        FeatureFlags.getDefaultInstance(), new RecordingStreamObserver<>(Integer.MAX_VALUE))));
        assertEquals("Error in field 'row_keys element #0' : Row keys must be no greater than 4096 bytes in length",
                message(() -> data.readRows(request().setRows(RowSet.newBuilder()
                        .addRowKeys(ByteString.copyFrom(new byte[4097]))).build(),
                        FeatureFlags.getDefaultInstance(), new RecordingStreamObserver<>(Integer.MAX_VALUE))));
        RowSet.Builder many = RowSet.newBuilder();
        for (int i = 0; i < 200; i++) {
            many.addRowKeys(ByteString.copyFrom(new byte[4000]));
        }
        assertTrue(message(() -> data.readRows(request().setRows(many).build(), FeatureFlags.getDefaultInstance(),
                new RecordingStreamObserver<>(Integer.MAX_VALUE))).startsWith(
                        "Received ReadRowsRequest message too large ("));
    }

    @Test
    void readRowsMergesKeysAndRanges() {
        for (String key : List.of("k1", "k2", "k3", "k4", "ÿ")) {
            mutate(key, set("a", "x", 1000, key));
        }

        assertEquals(List.of("k1", "k2"), keys(read(RowSet.newBuilder().addRowKeys(bytes("k2"))
                .addRowKeys(bytes("k2")).addRowKeys(bytes("missing"))
                .addRowRanges(RowRange.newBuilder().setStartKeyClosed(bytes("k1")).setEndKeyOpen(bytes("k3"))))));
        assertEquals(List.of("k2", "k3"), keys(read(RowSet.newBuilder()
                .addRowRanges(RowRange.newBuilder().setStartKeyOpen(bytes("k1")).setEndKeyClosed(bytes("k3"))))));
        assertEquals(List.of("k1", "k4", "ÿ"), keys(read(RowSet.newBuilder()
                .addRowRanges(RowRange.newBuilder().setStartKeyClosed(bytes("k4")))
                .addRowRanges(RowRange.newBuilder().setEndKeyOpen(bytes("k2"))))));
        assertEquals(List.of("k1", "k2", "k3"), keys(read(RowSet.newBuilder()
                .addRowRanges(RowRange.newBuilder().setStartKeyClosed(bytes("k1")).setEndKeyOpen(bytes("k2")))
                .addRowRanges(RowRange.newBuilder().setStartKeyClosed(bytes("k2")).setEndKeyClosed(bytes("k3")))
        )));
        assertEquals(List.of(), keys(read(RowSet.newBuilder()
                .addRowRanges(RowRange.newBuilder().setStartKeyClosed(bytes("k2")).setEndKeyOpen(bytes("k2"))))));
        assertEquals(5, read(RowSet.newBuilder()).size());
        assertCode(Status.Code.INVALID_ARGUMENT, () -> read(RowSet.newBuilder()
                .addRowRanges(RowRange.newBuilder().setStartKeyClosed(bytes("k3")).setEndKeyOpen(bytes("k1")))));
    }

    @Test
    void readRowsHonorsLimitReversalAndFilters() {
        for (String key : List.of("k1", "k2", "k3")) {
            mutate(key, set("a", "x", 1000, key));
        }

        assertEquals(List.of("k1", "k2"), keys(read(request().setRowsLimit(2).build(), FeatureFlags.getDefaultInstance())));
        assertEquals(List.of("k3", "k2"), keys(read(request().setReversed(true).setRowsLimit(2).build(), REVERSE_SCANS)));
        assertEquals(3, read(request().setFilter(RowFilter.newBuilder().setPassAllFilter(true)).build(),
                FeatureFlags.getDefaultInstance()).size());
        assertCode(Status.Code.INVALID_ARGUMENT, () -> read(request().setRowsLimit(-1).build(),
                FeatureFlags.getDefaultInstance()));
        assertCode(Status.Code.UNIMPLEMENTED, () -> read(request().setReversed(true).build(),
                FeatureFlags.getDefaultInstance()));
        assertCode(Status.Code.INVALID_ARGUMENT, () -> read(request().setFilter(RowFilter.newBuilder()
                .setCellsPerRowLimitFilter(-1)).build(), FeatureFlags.getDefaultInstance()));
        assertCode(Status.Code.NOT_FOUND, () -> read(ReadRowsRequest.newBuilder()
                .setTableName(INSTANCE + "/tables/nope").build(), FeatureFlags.getDefaultInstance()));
    }

    @Test
    void readRowsAppliesFiltersAndSendsLabels() {
        mutate("k1", set("a", "x", 1000, "v1"), set("b", "x", 1000, "b1"));
        mutate("k2", set("b", "x", 1000, "b2"));
        mutate("k3", set("a", "x", 1000, "v3"), set("a", "x", 2000, "v3new"));

        List<Row> rows = read(request().setFilter(RowFilter.newBuilder().setChain(RowFilter.Chain.newBuilder()
                .addFilters(RowFilter.newBuilder().setFamilyNameRegexFilter("a"))
                .addFilters(RowFilter.newBuilder().setCellsPerColumnLimitFilter(1))
                .addFilters(RowFilter.newBuilder().setApplyLabelTransformer("latest")))).build(),
                FeatureFlags.getDefaultInstance());

        assertEquals(List.of("k1", "k3"), keys(rows));
        Cell newest = rows.get(1).getFamilies(0).getColumns(0).getCells(0);
        assertEquals("v3new", newest.getValue().toStringUtf8());
        assertEquals(List.of("latest"), newest.getLabelsList());
        assertEquals(1, rows.get(1).getFamilies(0).getColumns(0).getCellsCount());
    }

    @Test
    void readRowsReportsTheLastScannedRowOnlyToClientsThatAcceptIt() {
        mutate("k1", set("a", "x", 1000, "keep"));
        mutate("k2", set("a", "x", 1000, "drop"));
        mutate("k3", set("a", "x", 1000, "drop"));
        ReadRowsRequest keepOnly = request().setFilter(RowFilter.newBuilder()
                .setValueRegexFilter(bytes("keep"))).build();
        RecordingStreamObserver<ReadRowsResponse> withFlag = new RecordingStreamObserver<>(Integer.MAX_VALUE);
        RecordingStreamObserver<ReadRowsResponse> withoutFlag = new RecordingStreamObserver<>(Integer.MAX_VALUE);

        data.readRows(keepOnly, FeatureFlags.newBuilder().setLastScannedRowResponses(true).build(), withFlag).run();
        data.readRows(keepOnly, FeatureFlags.getDefaultInstance(), withoutFlag).run();

        assertEquals(List.of("k1"), keys(ReadRowsAssembler.rows(withFlag.messages, false)));
        assertEquals(bytes("k3"), withFlag.messages.getLast().getLastScannedRowKey());
        assertEquals(0, withFlag.messages.getLast().getChunksCount());
        assertTrue(withoutFlag.messages.stream().allMatch(response -> response.getLastScannedRowKey().isEmpty()));
    }

    @Test
    void longRunsOfFilteredOutRowsAreReportedPeriodicallyInScanOrder() {
        int rows = 2500;
        for (int i = 0; i < rows; i++) {
            mutate("r%05d".formatted(i), set("a", "x", 1000, i == 1500 ? "keep" : "drop"));
        }
        ReadRowsRequest.Builder keepOnly = request().setFilter(RowFilter.newBuilder()
                .setValueRegexFilter(bytes("keep")));
        FeatureFlags flags = REVERSE_SCANS.toBuilder().setLastScannedRowResponses(true).build();
        RecordingStreamObserver<ReadRowsResponse> forward = new RecordingStreamObserver<>(Integer.MAX_VALUE);
        RecordingStreamObserver<ReadRowsResponse> reversed = new RecordingStreamObserver<>(Integer.MAX_VALUE);

        data.readRows(keepOnly.build(), flags, forward).run();
        data.readRows(keepOnly.setReversed(true).build(), flags, reversed).run();

        assertEquals(List.of("r01500"), keys(ReadRowsAssembler.rows(forward.messages, false)));
        assertEquals(List.of("r00999", "", "r02499"), forward.messages.stream()
                .map(response -> response.getLastScannedRowKey().toStringUtf8()).toList());
        assertEquals(List.of("r01500"), keys(ReadRowsAssembler.rows(reversed.messages, true)));
        assertEquals(bytes("r00000"), reversed.messages.getLast().getLastScannedRowKey());
    }

    @Test
    void rowsFoundBeforeALongRunOfFilteredOutRowsDoNotWaitForItsEnd() {
        mutate("k", set("a", "x", 1000, "keep"));
        for (int i = 0; i < 1500; i++) {
            mutate("r%05d".formatted(i), set("a", "x", 1000, "drop"));
        }
        mutate("z", set("a", "x", 1000, "keep"));
        ReadRowsRequest keepOnly = request().setFilter(RowFilter.newBuilder()
                .setValueRegexFilter(bytes("keep"))).build();
        RecordingStreamObserver<ReadRowsResponse> withFlag = new RecordingStreamObserver<>(Integer.MAX_VALUE);
        RecordingStreamObserver<ReadRowsResponse> withoutFlag = new RecordingStreamObserver<>(Integer.MAX_VALUE);

        data.readRows(keepOnly, FeatureFlags.newBuilder().setLastScannedRowResponses(true).build(), withFlag).run();
        data.readRows(keepOnly, FeatureFlags.getDefaultInstance(), withoutFlag).run();

        assertEquals(List.of(List.of("k"), List.of(), List.of("z")), withFlag.messages.stream()
                .map(response -> keys(ReadRowsAssembler.rows(List.of(response), false))).toList());
        assertEquals("r00999", withFlag.messages.get(1).getLastScannedRowKey().toStringUtf8());
        assertEquals(List.of(List.of("k"), List.of("z")), withoutFlag.messages.stream()
                .map(response -> keys(ReadRowsAssembler.rows(List.of(response), false))).toList());
    }

    @Test
    void aCancelledReadStopsDuringARunOfFilteredOutRows() {
        for (int i = 0; i < 2 * BigtableReadRowsStream.SCANNED_ROWS_PER_REPORT; i++) {
            mutate("drop%05d".formatted(i), set("a", "x", 1000, "drop"));
        }
        mutate("keep", set("a", "x", 1000, "keep"));
        RecordingStreamObserver<ReadRowsResponse> observer = new RecordingStreamObserver<>(Integer.MAX_VALUE);
        observer.cancelAfterChecks(1);

        data.readRows(request().setFilter(RowFilter.newBuilder().setValueRegexFilter(bytes("keep"))).build(),
                FeatureFlags.getDefaultInstance(), observer).run();

        assertTrue(observer.messages.isEmpty());
        assertFalse(observer.completed);
    }

    @Test
    void aCancelledReadStopsWithinAThousandScannedRowsWhateverTheFilterKeeps() {
        for (int i = 0; i < 3 * BigtableReadRowsStream.SCANNED_ROWS_PER_REPORT; i++) {
            mutate("r%05d".formatted(i), set("a", "x", 1000, i % 500 == 0 ? "keep" : "drop"));
        }
        RecordingStreamObserver<ReadRowsResponse> observer = new RecordingStreamObserver<>(Integer.MAX_VALUE);
        observer.cancelAfterChecks(1);

        data.readRows(request().setFilter(RowFilter.newBuilder().setValueRegexFilter(bytes("keep"))).build(),
                FeatureFlags.getDefaultInstance(), observer).run();

        assertTrue(observer.messages.isEmpty());
        assertFalse(observer.completed);
    }

    @Test
    void checkAndMutateRowAppliesTheBranchThePredicateSelects() {
        mutate("r1", set("a", "x", 1000, "v"));
        RowFilter valueIsV = RowFilter.newBuilder().setValueRegexFilter(bytes("v")).build();

        CheckAndMutateRowResponse matched = data.checkAndMutateRow(CheckAndMutateRowRequest.newBuilder()
                .setTableName(TABLE).setRowKey(bytes("r1")).setPredicateFilter(valueIsV)
                .addTrueMutations(set("a", "t", 1000, "true")).addFalseMutations(set("a", "f", 1000, "false"))
                .build());
        CheckAndMutateRowResponse emptyRow = data.checkAndMutateRow(CheckAndMutateRowRequest.newBuilder()
                .setTableName(TABLE).setRowKey(bytes("r2"))
                .addTrueMutations(set("a", "t", 1000, "true")).addFalseMutations(set("a", "f", 1000, "false"))
                .build());

        assertTrue(matched.getPredicateMatched());
        assertFalse(emptyRow.getPredicateMatched());
        List<Row> rows = readAll();
        assertEquals(List.of(bytes("t"), bytes("x")), rows.get(0).getFamilies(0).getColumnsList().stream()
                .map(Column::getQualifier).toList());
        assertEquals(bytes("f"), rows.get(1).getFamilies(0).getColumns(0).getQualifier());
    }

    @Test
    void checkAndMutateRowChecksEveryMutationFirst() {
        mutate("r1", set("a", "x", 1000, "v"));

        assertCode(Status.Code.NOT_FOUND, () -> data.checkAndMutateRow(CheckAndMutateRowRequest.newBuilder()
                .setTableName(TABLE).setRowKey(bytes("r1"))
                .addTrueMutations(set("a", "t", 1000, "t")).addFalseMutations(set("zz", "f", 1000, "f")).build()));
        assertCode(Status.Code.INVALID_ARGUMENT, () -> data.checkAndMutateRow(CheckAndMutateRowRequest.newBuilder()
                .setTableName(TABLE).setRowKey(bytes("r1")).build()));
        assertCode(Status.Code.INVALID_ARGUMENT, () -> data.checkAndMutateRow(CheckAndMutateRowRequest.newBuilder()
                .setTableName(TABLE).setRowKey(bytes("r1")).addTrueMutations(set("a", "t", 1000, "t"))
                .setPredicateFilter(RowFilter.newBuilder().setCellsPerRowLimitFilter(-1)).build()));
        assertEquals(1, readAll().getFirst().getFamilies(0).getColumnsCount());
    }

    @Test
    void checkAndMutateRowLimitsEachBranchToMaxMutationsOnItsOwn() {
        Mutation delete = Mutation.newBuilder().setDeleteFromColumn(Mutation.DeleteFromColumn.newBuilder()
                .setFamilyName("a").setColumnQualifier(bytes("q"))).build();
        List<Mutation> limit = Collections.nCopies(BigtableDataService.MAX_MUTATIONS, delete);

        assertDoesNotThrow(() -> data.checkAndMutateRow(CheckAndMutateRowRequest.newBuilder().setTableName(TABLE)
                .setRowKey(bytes("r1")).addAllTrueMutations(limit).addAllFalseMutations(limit).build()));
        assertCode(Status.Code.INVALID_ARGUMENT, () -> data.checkAndMutateRow(CheckAndMutateRowRequest.newBuilder()
                .setTableName(TABLE).setRowKey(bytes("r1")).addAllTrueMutations(limit).addTrueMutations(delete)
                .build()));
    }

    @Test
    void readModifyWriteRowAppendsAndIncrementsInOrder() {
        mutate("r1", set("a", "s", 5000, "ab"), Mutation.newBuilder().setSetCell(Mutation.SetCell.newBuilder()
                .setFamilyName("a").setColumnQualifier(bytes("n")).setTimestampMicros(1000)
                .setValue(ByteString.copyFrom(ByteBuffer.allocate(8).putLong(40).array()))).build());
        long before = ChronoUnit.MICROS.between(Instant.EPOCH, Instant.now().truncatedTo(ChronoUnit.MILLIS));

        Row result = data.readModifyWriteRow(ReadModifyWriteRowRequest.newBuilder().setTableName(TABLE)
                .setRowKey(bytes("r1"))
                .addRules(ReadModifyWriteRule.newBuilder().setFamilyName("a").setColumnQualifier(bytes("s"))
                        .setAppendValue(bytes("c")))
                .addRules(ReadModifyWriteRule.newBuilder().setFamilyName("a").setColumnQualifier(bytes("n"))
                        .setIncrementAmount(1))
                .addRules(ReadModifyWriteRule.newBuilder().setFamilyName("a").setColumnQualifier(bytes("n"))
                        .setIncrementAmount(1))
                .addRules(ReadModifyWriteRule.newBuilder().setFamilyName("b").setColumnQualifier(bytes("new"))
                        .setIncrementAmount(-3))
                .build()).getRow();

        assertEquals(bytes("r1"), result.getKey());
        assertEquals(List.of("a", "b"), result.getFamiliesList().stream().map(Family::getName).toList());
        assertEquals(List.of(bytes("n"), bytes("s")), result.getFamilies(0).getColumnsList().stream()
                .map(Column::getQualifier).toList());
        assertEquals(42, result.getFamilies(0).getColumns(0).getCells(0).getValue().asReadOnlyByteBuffer().getLong());
        assertEquals("abc", result.getFamilies(0).getColumns(1).getCells(0).getValue().toStringUtf8());
        assertEquals(-3, result.getFamilies(1).getColumns(0).getCells(0).getValue().asReadOnlyByteBuffer().getLong());
        assertTrue(result.getFamilies(0).getColumns(0).getCells(0).getTimestampMicros() >= before);
        assertEquals(42, readAll().getFirst().getFamilies(0).getColumns(0).getCells(0).getValue()
                .asReadOnlyByteBuffer().getLong());
    }

    @Test
    void readModifyWriteRowIncrementsAnEmptyValueFromZero() {
        mutate("r1", set("a", "e", 1000, ""));

        Row result = data.readModifyWriteRow(ReadModifyWriteRowRequest.newBuilder().setTableName(TABLE)
                .setRowKey(bytes("r1")).addRules(ReadModifyWriteRule.newBuilder().setFamilyName("a")
                        .setColumnQualifier(bytes("e")).setIncrementAmount(5)).build()).getRow();

        assertEquals(5, result.getFamilies(0).getColumns(0).getCells(0).getValue().asReadOnlyByteBuffer().getLong());
    }

    @Test
    void concurrentSingleRowReadModifyWritesAndCheckAndMutatesDoNotLoseUpdates() throws Exception {
        int threads = 8;
        int perThread = 200;
        AtomicInteger matched = new AtomicInteger();
        mutate("cas", set("a", "v", 1000, "0"));
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            List<Future<?>> futures = new ArrayList<>();
            for (int t = 0; t < threads; t++) {
                futures.add(pool.submit(() -> {
                    for (int i = 0; i < perThread; i++) {
                        data.readModifyWriteRow(ReadModifyWriteRowRequest.newBuilder().setTableName(TABLE)
                                .setRowKey(bytes("counter")).addRules(ReadModifyWriteRule.newBuilder()
                                        .setFamilyName("a").setColumnQualifier(bytes("n")).setIncrementAmount(1))
                                .build());
                        String seen = read(RowSet.newBuilder().addRowKeys(bytes("cas"))).getFirst()
                                .getFamilies(0).getColumns(0).getCells(0).getValue().toStringUtf8();
                        boolean won = data.checkAndMutateRow(CheckAndMutateRowRequest.newBuilder()
                                .setTableName(TABLE).setRowKey(bytes("cas"))
                                .setPredicateFilter(RowFilter.newBuilder().setValueRegexFilter(bytes(seen)))
                                .addTrueMutations(set("a", "v", 1000, Integer.toString(Integer.parseInt(seen) + 1)))
                                .build()).getPredicateMatched();
                        if (won) {
                            matched.incrementAndGet();
                        }
                    }
                }));
            }
            for (Future<?> future : futures) {
                future.get(60, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }

        List<Row> rows = read(RowSet.newBuilder().addRowKeys(bytes("cas")).addRowKeys(bytes("counter")));
        assertEquals(Integer.toString(matched.get()),
                rows.get(0).getFamilies(0).getColumns(0).getCells(0).getValue().toStringUtf8());
        assertEquals((long) threads * perThread,
                rows.get(1).getFamilies(0).getColumns(0).getCells(0).getValue().asReadOnlyByteBuffer().getLong());
    }

    @Test
    void aggregateFamiliesCombineAddToCellAndMergeToCellAtEachTimestamp() {
        createAggregateTable();

        aggregate("r1", add("sum", 1000, 5), add("sum", 1000, 2), add("sum", 2000, 10),
                add("min", 1000, 5), add("min", 1000, -3), add("max", 1000, 5), add("max", 1000, 9));
        aggregate("r1", merge("sum", 1000, Value.newBuilder().setBytesValue(int64(100)).build()),
                merge("max", 1000, Value.newBuilder().setBytesValue(int64(7)).build()));

        Row row = read(request().setTableName(INSTANCE + "/tables/agg").build(), FeatureFlags.getDefaultInstance())
                .getFirst();
        assertEquals(List.of("max", "min", "sum"), row.getFamiliesList().stream().map(Family::getName).toList());
        assertEquals(List.of(int64(9)), values(row.getFamilies(0)));
        assertEquals(List.of(int64(-3)), values(row.getFamilies(1)));
        assertEquals(List.of(int64(10), int64(107)), values(row.getFamilies(2)));
        assertEquals(List.of(2000L, 1000L), row.getFamilies(2).getColumns(0).getCellsList().stream()
                .map(Cell::getTimestampMicros).toList());
    }

    @Test
    void aggregateFamiliesTakeOnlyAggregateMutations() {
        createAggregateTable();

        String mismatch = "Error while mutating the row 'r1' (" + INSTANCE
                + "/tables/agg) : Column family type mismatch";
        assertEquals(mismatch, message(() -> aggregate("r1", set("sum", "q", 1000, "v"))));
        assertEquals(mismatch, message(() -> aggregate("r1", add("plain", 1000, 1))));
        assertEquals(mismatch, message(() -> aggregate("r1", merge("plain", 1000,
                Value.newBuilder().setBytesValue(int64(1)).build()))));
        assertEquals("Error in field 'timestamp' : Timestamp granularity mismatch. Expected a multiple of 1000"
                + " (millisecond granularity), but got 1001.", message(() -> aggregate("r1", add("sum", 1001, 1))));
        assertEquals("Error in field 'timestamp' : server-assigned timestamps are not supported",
                message(() -> aggregate("r1", add("sum", -1, 1))));
        assertEquals("Error in field 'input' : must use `int_value`", message(() -> aggregate("r1",
                Mutation.newBuilder().setAddToCell(add("sum", 1000, 1).getAddToCell().toBuilder()
                        .setInput(Value.newBuilder().setRawValue(int64(1)))).build())));
        // A malformed mutation fails as such even when the table lacks its family.
        assertEquals("Error in field 'input' : must use `int_value`", message(() -> aggregate("r1",
                Mutation.newBuilder().setAddToCell(add("missing", 1000, 1).getAddToCell().toBuilder()
                        .setInput(Value.newBuilder().setRawValue(int64(1)))).build())));
        assertCode(Status.Code.NOT_FOUND, () -> aggregate("r1", add("missing", 1000, 1)));
        // A state comes as bytes_value only; the input is checked before the family's kind.
        for (Value input : List.of(Value.newBuilder().setRawValue(int64(1)).build(),
                Value.newBuilder().setIntValue(1).build())) {
            assertEquals("Error in field 'input' : must use `bytes_value`",
                    message(() -> aggregate("r1", merge("sum", 1000, input))));
            assertEquals("Error in field 'input' : must use `bytes_value`",
                    message(() -> aggregate("r1", merge("plain", 1000, input))));
        }
        // A state that is not 8 bytes fails like a mutation of the wrong kind.
        assertEquals(mismatch, message(() -> aggregate("r1",
                merge("sum", 1000, Value.newBuilder().setBytesValue(bytes("short")).build()))));
        assertEquals("Error in field 'timestamp' : must use `raw_timestamp_micros`", message(() -> aggregate("r1",
                Mutation.newBuilder().setAddToCell(add("sum", 1000, 1).getAddToCell().toBuilder().clearTimestamp())
                        .build())));
        assertEquals("Error in field 'column_qualifier' : must use `raw_value`", message(() -> aggregate("r1",
                Mutation.newBuilder().setAddToCell(add("sum", 1000, 1).getAddToCell().toBuilder()
                        .setColumnQualifier(Value.newBuilder().setStringValue("q"))).build())));
        assertEquals(mismatch, message(() -> data.readModifyWriteRow(ReadModifyWriteRowRequest
                .newBuilder().setTableName(INSTANCE + "/tables/agg").setRowKey(bytes("r1"))
                .addRules(ReadModifyWriteRule.newBuilder().setFamilyName("sum").setColumnQualifier(bytes("q"))
                        .setIncrementAmount(1)).build())));
        // A failed mutation leaves the row as it was.
        assertCode(Status.Code.INVALID_ARGUMENT, () -> aggregate("r1", add("sum", 1000, 1),
                set("sum", "q", 1000, "v")));
        assertEquals(List.of(), read(request().setTableName(INSTANCE + "/tables/agg").build(),
                FeatureFlags.getDefaultInstance()));
    }

    @Test
    void anEmptyAddCountsAsZeroAndAnEmptyMergeChangesNothing() {
        createAggregateTable();

        aggregate("r1", merge("sum", 1000, Value.getDefaultInstance()),
                merge("sum", 1000, Value.newBuilder().setBytesValue(ByteString.EMPTY).build()));
        assertEquals(List.of(), read(request().setTableName(INSTANCE + "/tables/agg").build(),
                FeatureFlags.getDefaultInstance()));
        aggregate("r1", add("min", 1000, 5), add("max", 1000, -5), add("sum", 1000, 5),
                merge("sum", 1000, Value.getDefaultInstance()));
        aggregate("r1", emptyAdd("min"), emptyAdd("max"), emptyAdd("sum"));
        aggregate("r2", emptyAdd("sum"));

        List<Row> rows = read(request().setTableName(INSTANCE + "/tables/agg").build(),
                FeatureFlags.getDefaultInstance());
        assertEquals(List.of(List.of(int64(0)), List.of(int64(0)), List.of(int64(5))), rows.getFirst()
                .getFamiliesList().stream().map(BigtableDataServiceTest::values).toList());
        assertEquals(List.of(int64(0)), values(rows.get(1).getFamilies(0)));
    }

    @Test
    void aggregateValuesMayDeclareOnlyTheirOwnType() {
        createAggregateTable();
        // The data API's Type, qualified: the admin API's Type is imported.
        com.google.bigtable.v2.Type int64Type = com.google.bigtable.v2.Type.newBuilder()
                .setInt64Type(com.google.bigtable.v2.Type.Int64.getDefaultInstance()).build();
        com.google.bigtable.v2.Type bytesType = com.google.bigtable.v2.Type.newBuilder()
                .setBytesType(com.google.bigtable.v2.Type.Bytes.getDefaultInstance()).build();
        Mutation.AddToCell add = add("sum", 1000, 3).getAddToCell();
        Mutation.MergeToCell merge = merge("sum", 1000, Value.newBuilder().setBytesValue(int64(4)).build())
                .getMergeToCell();

        aggregate("r1", Mutation.newBuilder().setAddToCell(add.toBuilder()
                        .setInput(add.getInput().toBuilder().setType(int64Type))).build(),
                Mutation.newBuilder().setMergeToCell(merge.toBuilder()
                        .setInput(merge.getInput().toBuilder().setType(bytesType))).build());
        assertEquals("Error in field 'input' : only the `Int64` type is supported", message(() -> aggregate("r1",
                Mutation.newBuilder().setAddToCell(add.toBuilder()
                        .setInput(add.getInput().toBuilder().setType(bytesType))).build())));
        assertEquals("Error in field 'input' : only the `Bytes` type is supported", message(() -> aggregate("r1",
                Mutation.newBuilder().setMergeToCell(merge.toBuilder()
                        .setInput(merge.getInput().toBuilder().setType(int64Type))).build())));
        assertEquals("Error in field 'column_qualifier' : `raw_value` cannot be used with `type`",
                message(() -> aggregate("r1", Mutation.newBuilder().setAddToCell(add.toBuilder()
                        .setColumnQualifier(add.getColumnQualifier().toBuilder().setType(bytesType))).build())));
        assertEquals("Error in field 'timestamp' : `raw_timestamp_micros` cannot be used with `type`",
                message(() -> aggregate("r1", Mutation.newBuilder().setAddToCell(add.toBuilder()
                        .setTimestamp(add.getTimestamp().toBuilder().setType(int64Type))).build())));

        assertEquals(List.of(int64(7)), values(read(request().setTableName(INSTANCE + "/tables/agg").build(),
                FeatureFlags.getDefaultInstance()).getFirst().getFamilies(0)));
    }

    @Test
    void mergeToCellTakesAStateAsBytesValueLikeTheGoClientSendsIt() {
        createAggregateTable();
        String table = INSTANCE + "/tables/agg";

        aggregate("r1", add("sum", 1000, 5), merge("sum", 1000, Value.newBuilder().setBytesValue(int64(5)).build()));
        MutateRowsResponse response = data.mutateRows(MutateRowsRequest.newBuilder().setTableName(table)
                .addEntries(entry("p1", set("plain", "q", 1000, "v")))
                .addEntries(entry("r1", merge("sum", 1000, Value.newBuilder().setBytesValue(int64(5)).build())))
                .build());

        assertEquals(List.of(0, 0), response.getEntriesList().stream()
                .map(entry -> entry.getStatus().getCode()).toList());
        List<Row> rows = read(request().setTableName(table).build(), FeatureFlags.getDefaultInstance());
        assertEquals(List.of(bytes("p1"), bytes("r1")), rows.stream().map(Row::getKey).toList());
        assertEquals(List.of(int64(15)), values(rows.get(1).getFamilies(0)));
        assertCode(Status.Code.INVALID_ARGUMENT, () -> aggregate("r1",
                merge("sum", 1000, Value.newBuilder().setBytesValue(bytes("short")).build())));
        assertCode(Status.Code.INVALID_ARGUMENT, () -> aggregate("r1", Mutation.newBuilder().setAddToCell(
                add("sum", 1000, 1).getAddToCell().toBuilder().setInput(Value.newBuilder()
                        .setBytesValue(int64(1)))).build()));
    }

    @Test
    void mutateRowsAppliesEachAggregateEntryOnItsOwn() {
        createAggregateTable();
        String table = INSTANCE + "/tables/agg";

        MutateRowsResponse response = data.mutateRows(MutateRowsRequest.newBuilder().setTableName(table)
                .addEntries(entry("r1", add("sum", 1000, 5)))
                .addEntries(entry("r2", set("sum", "q", 1000, "v")))
                .addEntries(entry("r3", set("plain", "q", 1000, "v")))
                .addEntries(entry("r4", add("plain", 1000, 1)))
                .build());

        assertEquals(List.of(0, 3, 0, 3), response.getEntriesList().stream()
                .map(entry -> entry.getStatus().getCode()).toList());
        assertEquals(List.of(0L, 1L, 2L, 3L), response.getEntriesList().stream()
                .map(MutateRowsResponse.Entry::getIndex).toList());
        assertEquals("Error while mutating the row 'r2' (" + table + ") : Column family type mismatch",
                response.getEntries(1).getStatus().getMessage());
        assertEquals("Error while mutating the row 'r4' (" + table + ") : Column family type mismatch",
                response.getEntries(3).getStatus().getMessage());
        List<Row> rows = read(request().setTableName(table).build(), FeatureFlags.getDefaultInstance());
        assertEquals(List.of(bytes("r1"), bytes("r3")), rows.stream().map(Row::getKey).toList());
        assertEquals(List.of(int64(5)), values(rows.getFirst().getFamilies(0)));
    }

    @Test
    void aggregateMutationsWorkThroughMutateRowsAndCheckAndMutateRow() {
        createAggregateTable();
        String table = INSTANCE + "/tables/agg";

        data.mutateRows(MutateRowsRequest.newBuilder().setTableName(table).addEntries(entry("r1", add("sum", 1000, 5)))
                .addEntries(entry("r1", add("sum", 1000, 2))).build());
        assertTrue(data.checkAndMutateRow(CheckAndMutateRowRequest.newBuilder().setTableName(table)
                .setRowKey(bytes("r1")).addTrueMutations(add("sum", 1000, 3)).build()).getPredicateMatched());

        assertEquals(List.of(int64(10)), values(read(request().setTableName(table).build(),
                FeatureFlags.getDefaultInstance()).getFirst().getFamilies(0)));
    }

    @Test
    void addToCellsWaitingForOneRowCombineBothInputs() throws Exception {
        createAggregateTable();
        String table = INSTANCE + "/tables/agg";
        ReentrantReadWriteLock tableLock = (ReentrantReadWriteLock) locks.table(table);
        Competing first;
        Competing second;
        synchronized (locks.row(BigtableRowStore.key(tables.requireTable(table), bytes("r1")))) {
            first = start(() -> aggregate("r1", add("sum", 1000, 5)));
            second = start(() -> data.checkAndMutateRow(CheckAndMutateRowRequest.newBuilder().setTableName(table)
                    .setRowKey(bytes("r1")).addFalseMutations(add("sum", 1000, 7)).addTrueMutations(add("sum", 1000, 7))
                    .build()));
            await(() -> tableLock.getReadLockCount() == 2 && first.thread().getState() == Thread.State.BLOCKED
                    && second.thread().getState() == Thread.State.BLOCKED, "both blocked on the row monitor");
        }

        first.task().get(10, TimeUnit.SECONDS);
        second.task().get(10, TimeUnit.SECONDS);
        assertEquals(List.of(int64(12)), values(read(request().setTableName(table).build(),
                FeatureFlags.getDefaultInstance()).getFirst().getFamilies(0)));
    }

    @Test
    void readModifyWriteRowKeepsALaterExistingTimestamp() {
        long future = ChronoUnit.MICROS.between(Instant.EPOCH, Instant.now().plusSeconds(3600)
                .truncatedTo(ChronoUnit.MILLIS));
        mutate("r1", set("a", "s", future, "x"));

        Row result = data.readModifyWriteRow(ReadModifyWriteRowRequest.newBuilder().setTableName(TABLE)
                .setRowKey(bytes("r1")).addRules(ReadModifyWriteRule.newBuilder().setFamilyName("a")
                        .setColumnQualifier(bytes("s")).setAppendValue(bytes("y"))).build()).getRow();

        assertEquals(future, result.getFamilies(0).getColumns(0).getCells(0).getTimestampMicros());
        assertEquals(1, readAll().getFirst().getFamilies(0).getColumns(0).getCellsCount());
    }

    @Test
    void readModifyWriteRowIsAtomicAndValidated() {
        mutate("r1", set("a", "s", 1000, "abc"));

        assertCode(Status.Code.FAILED_PRECONDITION, () -> data.readModifyWriteRow(ReadModifyWriteRowRequest
                .newBuilder().setTableName(TABLE).setRowKey(bytes("r1"))
                .addRules(ReadModifyWriteRule.newBuilder().setFamilyName("a").setColumnQualifier(bytes("t"))
                        .setAppendValue(bytes("new")))
                .addRules(ReadModifyWriteRule.newBuilder().setFamilyName("a").setColumnQualifier(bytes("s"))
                        .setIncrementAmount(1))
                .build()));
        assertCode(Status.Code.NOT_FOUND, () -> data.readModifyWriteRow(ReadModifyWriteRowRequest.newBuilder()
                .setTableName(TABLE).setRowKey(bytes("r1")).addRules(ReadModifyWriteRule.newBuilder()
                        .setFamilyName("zz").setAppendValue(bytes("x"))).build()));
        assertCode(Status.Code.INVALID_ARGUMENT, () -> data.readModifyWriteRow(ReadModifyWriteRowRequest
                .newBuilder().setTableName(TABLE).setRowKey(bytes("r1")).build()));
        assertCode(Status.Code.INVALID_ARGUMENT, () -> data.readModifyWriteRow(ReadModifyWriteRowRequest
                .newBuilder().setTableName(TABLE).setRowKey(bytes("r1"))
                .addRules(ReadModifyWriteRule.newBuilder().setFamilyName("a")).build()));
        assertEquals(1, readAll().getFirst().getFamilies(0).getColumnsCount());
    }

    @Test
    void readModifyWriteRowRefusesAppendsThatTogetherGrowACellPast100MiB() {
        mutate("r1", set("a", "s", 1000, "ab"));
        List<Row> before = readAll();
        ReadModifyWriteRule appendToS = ReadModifyWriteRule.newBuilder().setFamilyName("a")
                .setColumnQualifier(bytes("s")).setAppendValue(ByteString.copyFrom(new byte[50 << 20])).build();
        ReadModifyWriteRule appendToT = appendToS.toBuilder().setColumnQualifier(bytes("t")).build();

        GcpException tooLarge = assertThrows(GcpException.class, () -> data.readModifyWriteRow(
                ReadModifyWriteRowRequest.newBuilder().setTableName(TABLE).setRowKey(bytes("r1")).addRules(appendToS)
                        .addRules(appendToS).build()));
        assertEquals(Status.Code.FAILED_PRECONDITION, tooLarge.getGrpcCode());
        assertEquals("Append produced a cell value above the maximum size of 100MiB (family=a, qualifier=s)",
                tooLarge.getMessage());
        assertEquals(before, readAll());
        Row atTheLimit = data.readModifyWriteRow(ReadModifyWriteRowRequest.newBuilder().setTableName(TABLE)
                .setRowKey(bytes("r1")).addRules(appendToT).addRules(appendToT).build()).getRow();
        assertEquals(BigtableDataService.MAX_CELL_VALUE_BYTES,
                atTheLimit.getFamilies(0).getColumns(0).getCells(0).getValue().size());
    }

    @Test
    void writesRefuseACellValueOver100MiBInAnyEntryOrBranch() {
        ByteString overTheLimit = ByteString.copyFrom(new byte[BigtableDataService.MAX_CELL_VALUE_BYTES + 1]);
        String tooLarge = "Cell values must be no greater than 104857600 bytes in length";
        mutate("r1", set("a", "q", 1000, "v"));
        List<Row> before = readAll();

        assertEquals("Error in field 'Mutation list' : Error in element #1 : " + tooLarge,
                message(() -> mutate("r1", set("a", "q", 2000, "v2"), set("a", "big", 1000, overTheLimit))));
        assertEquals("Error in field 'Entry list' : Error in element #1 : Error in field 'Mutation list' : Error in"
                + " element #0 : " + tooLarge, message(() -> data.mutateRows(MutateRowsRequest.newBuilder()
                        .setTableName(TABLE).addEntries(entry("r1", set("a", "q", 2000, "v2")))
                        .addEntries(entry("r2", set("a", "big", 1000, overTheLimit))).build())));
        // r2 has no cell, so the predicate selects the false branch; the true branch is checked all the same.
        assertEquals("Error in field 'true mutation list' : Error in element #0 : " + tooLarge,
                message(() -> data.checkAndMutateRow(CheckAndMutateRowRequest.newBuilder().setTableName(TABLE)
                        .setRowKey(bytes("r2")).addTrueMutations(set("a", "big", 1000, overTheLimit))
                        .addFalseMutations(set("a", "q", 1000, "v")).build())));
        assertEquals("Error in field 'false mutation list' : Error in element #0 : " + tooLarge,
                message(() -> data.checkAndMutateRow(CheckAndMutateRowRequest.newBuilder().setTableName(TABLE)
                        .setRowKey(bytes("r1")).addTrueMutations(set("a", "q", 2000, "v2"))
                        .addFalseMutations(set("a", "big", 1000, overTheLimit)).build())));
        assertEquals(before, readAll());
        mutate("r1", set("a", "big", 1000, overTheLimit.substring(1)));
        assertEquals(BigtableDataService.MAX_CELL_VALUE_BYTES,
                readAll().getFirst().getFamilies(0).getColumns(0).getCells(0).getValue().size());
    }

    @Test
    void everyDataRpcAnswersAMissingTableWithBigtablesMessage() {
        String missing = INSTANCE + "/tables/missing";
        Mutation cell = set("a", "q", 1000, "v");

        assertEquals("Not found: " + missing, notFound(() -> read(ReadRowsRequest.newBuilder().setTableName(missing)
                .build(), FeatureFlags.getDefaultInstance())));
        assertEquals("Not found: " + missing, notFound(() -> samples(SampleRowKeysRequest.newBuilder()
                .setTableName(missing).build())));
        assertEquals("Not found: " + missing, notFound(() -> data.mutateRow(MutateRowRequest.newBuilder()
                .setTableName(missing).setRowKey(bytes("r1")).addMutations(cell).build())));
        assertEquals("Not found: " + missing, notFound(() -> data.mutateRows(MutateRowsRequest.newBuilder()
                .setTableName(missing).addEntries(MutateRowsRequest.Entry.newBuilder().setRowKey(bytes("r1"))
                        .addMutations(cell)).build())));
        assertEquals("Not found: " + missing, notFound(() -> data.checkAndMutateRow(CheckAndMutateRowRequest
                .newBuilder().setTableName(missing).setRowKey(bytes("r1")).addTrueMutations(cell).build())));
        assertEquals("Not found: " + missing, notFound(() -> data.readModifyWriteRow(ReadModifyWriteRowRequest
                .newBuilder().setTableName(missing).setRowKey(bytes("r1")).addRules(ReadModifyWriteRule.newBuilder()
                        .setFamilyName("a").setColumnQualifier(bytes("q")).setAppendValue(bytes("v"))).build())));
    }

    @Test
    void mutateRowChecksCountRowKeyAndCellValuesInBigtablesOrderBeforeTheTable() {
        String missing = INSTANCE + "/tables/missing";
        Mutation overTheLimit = set("a", "q", 1000,
                ByteString.copyFrom(new byte[BigtableDataService.MAX_CELL_VALUE_BYTES + 1]));

        assertEquals("Too many mutations: 100001 provided; limit 100000", message(() -> data.mutateRow(
                MutateRowRequest.newBuilder().setTableName(missing)
                        .addAllMutations(Collections.nCopies(BigtableDataService.MAX_MUTATIONS + 1, DELETE_ROW))
                        .build())));
        assertEquals("Row keys must be non-empty", message(() -> data.mutateRow(MutateRowRequest.newBuilder()
                .setTableName(missing).addMutations(overTheLimit).build())));
        assertEquals("Error in field 'Mutation list' : Error in element #0 : Cell values must be no greater than"
                + " 104857600 bytes in length", message(() -> data.mutateRow(MutateRowRequest.newBuilder()
                        .setTableName(missing).setRowKey(bytes("r1")).addMutations(overTheLimit).build())));
        assertCode(Status.Code.NOT_FOUND, () -> data.mutateRow(MutateRowRequest.newBuilder().setTableName(missing)
                .setRowKey(bytes("r1")).addMutations(set("a", "q", 1500, "v")).build()));
    }

    @Test
    void checkAndMutateRowChecksRowKeyPredicateCountsAndCellValuesInBigtablesOrderBeforeTheTable() {
        CheckAndMutateRowRequest onMissingTable = CheckAndMutateRowRequest.newBuilder()
                .setTableName(INSTANCE + "/tables/missing").build();
        RowFilter badPredicate = RowFilter.newBuilder().setCellsPerRowLimitFilter(-1).build();
        String predicateProblem = assertThrows(GcpException.class, () -> BigtableFilter.compile(badPredicate))
                .getMessage();
        List<Mutation> tooMany = Collections.nCopies(BigtableDataService.MAX_MUTATIONS + 1, DELETE_ROW);
        Mutation overTheLimit = set("a", "q", 1000,
                ByteString.copyFrom(new byte[BigtableDataService.MAX_CELL_VALUE_BYTES + 1]));

        assertEquals("Row keys must be non-empty", message(() -> data.checkAndMutateRow(onMissingTable.toBuilder()
                .setPredicateFilter(badPredicate).addAllTrueMutations(tooMany).build())));
        assertEquals(predicateProblem, message(() -> data.checkAndMutateRow(onMissingTable.toBuilder()
                .setRowKey(bytes("r1")).setPredicateFilter(badPredicate).addAllTrueMutations(tooMany).build())));
        assertEquals("No true_mutations or false_mutations provided", message(() -> data.checkAndMutateRow(
                onMissingTable.toBuilder().setRowKey(bytes("r1")).build())));
        assertEquals("Too many true mutations: 100001 provided; limit 100000", message(() -> data.checkAndMutateRow(
                onMissingTable.toBuilder().setRowKey(bytes("r1")).addAllTrueMutations(tooMany)
                        .addAllFalseMutations(tooMany).build())));
        assertEquals("Too many false mutations: 100001 provided; limit 100000", message(() -> data.checkAndMutateRow(
                onMissingTable.toBuilder().setRowKey(bytes("r1")).addTrueMutations(DELETE_ROW)
                        .addAllFalseMutations(tooMany).build())));
        assertEquals("Error in field 'true mutation list' : Error in element #0 : Cell values must be no greater"
                + " than 104857600 bytes in length", message(() -> data.checkAndMutateRow(onMissingTable.toBuilder()
                        .setRowKey(bytes("r1")).addTrueMutations(overTheLimit).build())));
        assertCode(Status.Code.NOT_FOUND, () -> data.checkAndMutateRow(onMissingTable.toBuilder()
                .setRowKey(bytes("r1")).addTrueMutations(set("a", "q", 1500, "v")).build()));
    }

    @Test
    void mutateRowsChecksEveryEntryBeforeTheTableAndTheirTimestampsAfterIt() {
        String missing = INSTANCE + "/tables/missing";
        Mutation overTheLimit = set("a", "q", 1000,
                ByteString.copyFrom(new byte[BigtableDataService.MAX_CELL_VALUE_BYTES + 1]));

        assertEquals("No mutations provided", message(() -> data.mutateRows(MutateRowsRequest.newBuilder()
                .setTableName(missing).addEntries(entry("r1")).addEntries(entry("r2")).build())));
        assertEquals("Too many mutations: 100002 provided; limit 100000", message(() -> data.mutateRows(
                MutateRowsRequest.newBuilder().setTableName(missing).addEntries(entry("", DELETE_ROW))
                        .addEntries(MutateRowsRequest.Entry.newBuilder().setRowKey(bytes("r2")).addAllMutations(
                                Collections.nCopies(BigtableDataService.MAX_MUTATIONS + 1, DELETE_ROW)))
                        .build())));
        assertEquals("Error in field 'Entry list' : Error in element #0 : Row keys must be non-empty",
                message(() -> data.mutateRows(MutateRowsRequest.newBuilder().setTableName(missing)
                        .addEntries(entry("", set("a", "q", 1000, "v"))).build())));
        // The cell value of the second entry is checked before the timestamp of the first.
        assertEquals("Error in field 'Entry list' : Error in element #1 : Error in field 'Mutation list' : Error in"
                + " element #0 : Cell values must be no greater than 104857600 bytes in length",
                message(() -> data.mutateRows(MutateRowsRequest.newBuilder().setTableName(TABLE)
                        .addEntries(entry("r1", set("a", "q", 1500, "v"))).addEntries(entry("r2", overTheLimit))
                        .build())));
        assertCode(Status.Code.NOT_FOUND, () -> data.mutateRows(MutateRowsRequest.newBuilder().setTableName(missing)
                .addEntries(entry("r1", set("a", "q", 1500, "v"))).build()));
        assertEquals(List.of(), readAll());
    }

    @Test
    void readRowsReportsRequestStats() {
        mutate("k1", set("a", "x", 1000, "v"), set("b", "x", 1000, "v"));
        mutate("k2", set("a", "x", 1000, "v"));
        RecordingStreamObserver<ReadRowsResponse> observer = new RecordingStreamObserver<>(Integer.MAX_VALUE);

        data.readRows(request().setRequestStatsView(ReadRowsRequest.RequestStatsView.REQUEST_STATS_FULL).build(),
                FeatureFlags.getDefaultInstance(), observer).run();

        ReadIterationStats stats = observer.messages.getLast().getRequestStats().getFullReadStatsView()
                .getReadIterationStats();
        assertEquals(2, stats.getRowsReturnedCount());
        assertEquals(3, stats.getCellsReturnedCount());
        assertEquals(2, stats.getRowsSeenCount());
        assertEquals(3, stats.getCellsSeenCount());
        assertTrue(observer.completed);
    }

    @Test
    void readRowsCountsRowsTheFilterDropsAsSeen() {
        mutate("k1", set("a", "x", 1000, "v"));
        mutate("k2", set("b", "x", 1000, "v"));
        RecordingStreamObserver<ReadRowsResponse> observer = new RecordingStreamObserver<>(Integer.MAX_VALUE);

        data.readRows(request().setRequestStatsView(ReadRowsRequest.RequestStatsView.REQUEST_STATS_FULL)
                .setFilter(RowFilter.newBuilder().setFamilyNameRegexFilter("a")).build(),
                FeatureFlags.getDefaultInstance(), observer).run();

        ReadIterationStats stats = observer.messages.getLast().getRequestStats().getFullReadStatsView()
                .getReadIterationStats();
        assertEquals(1, stats.getRowsReturnedCount());
        assertEquals(1, stats.getCellsReturnedCount());
        assertEquals(2, stats.getRowsSeenCount());
        assertEquals(2, stats.getCellsSeenCount());
        assertTrue(observer.completed);
    }

    @Test
    void readRowsResponsesEndOnlyAtRowEnds() {
        for (int i = 0; i < 3000; i++) {
            mutate(String.format("k%04d", i), set("a", "x", 1000, "v".repeat(1000)),
                    set("a", "y", 1000, "v".repeat(1000)), set("a", "z", 1000, "v".repeat(1000)));
        }
        mutate("m1", set("a", "x", 1000, "v"));
        mutate("m2", Mutation.newBuilder().setSetCell(Mutation.SetCell.newBuilder().setFamilyName("a")
                .setColumnQualifier(bytes("q")).setTimestampMicros(1000)
                .setValue(ByteString.copyFrom(new byte[BigtableReadRowsStream.MAX_CHUNK_VALUE_BYTES * 2 + 7])))
                .build());
        RecordingStreamObserver<ReadRowsResponse> observer = new RecordingStreamObserver<>(Integer.MAX_VALUE);

        data.readRows(request().build(), FeatureFlags.getDefaultInstance(), observer).run();

        // The Python client takes the first chunk of every response as the start of a row.
        assertTrue(observer.messages.size() > 2);
        for (ReadRowsResponse response : observer.messages) {
            assertFalse(response.getChunks(0).getRowKey().isEmpty());
            assertTrue(response.getChunks(response.getChunksCount() - 1).getCommitRow());
        }
        assertEquals(3002, ReadRowsAssembler.rows(observer.messages, false).size());
    }

    @Test
    void requestStatsCountStoredCellsAsSeenAndInterleavedCopiesAsReturned() {
        mutate("k1", set("a", "x", 1000, "v"), set("b", "x", 1000, "v"));
        RowFilter pass = RowFilter.newBuilder().setPassAllFilter(true).build();
        RecordingStreamObserver<ReadRowsResponse> observer = new RecordingStreamObserver<>(Integer.MAX_VALUE);

        data.readRows(request().setRequestStatsView(ReadRowsRequest.RequestStatsView.REQUEST_STATS_FULL)
                .setFilter(RowFilter.newBuilder().setInterleave(RowFilter.Interleave.newBuilder()
                        .addFilters(pass).addFilters(pass))).build(), FeatureFlags.getDefaultInstance(), observer)
                .run();

        ReadIterationStats stats = observer.messages.getLast().getRequestStats().getFullReadStatsView()
                .getReadIterationStats();
        assertEquals(4, stats.getCellsReturnedCount());
        assertEquals(2, stats.getCellsSeenCount());
    }

    @Test
    void readRowsSplitsLargeValuesAndWaitsForTheClient() {
        ByteString large = ByteString.copyFrom(new byte[BigtableReadRowsStream.MAX_CHUNK_VALUE_BYTES * 2 + 7]);
        mutate("k1", Mutation.newBuilder().setSetCell(Mutation.SetCell.newBuilder().setFamilyName("a")
                .setColumnQualifier(bytes("q")).setTimestampMicros(1000).setValue(large)).build(),
                set("a", "r", 1000, "small"));
        mutate("k2", set("a", "x", 1000, "v"));
        RecordingStreamObserver<ReadRowsResponse> observer = new RecordingStreamObserver<>(1);
        BigtableReadRowsStream stream = data.readRows(request().build(), FeatureFlags.getDefaultInstance(), observer);
        observer.setOnReadyHandler(stream);

        stream.run();
        assertEquals(1, observer.messages.size());
        assertFalse(observer.completed);
        observer.grant(10);

        assertTrue(observer.completed);
        List<Row> rows = ReadRowsAssembler.rows(observer.messages, false);
        assertEquals(List.of("k1", "k2"), keys(rows));
        assertEquals(large, rows.getFirst().getFamilies(0).getColumns(0).getCells(0).getValue());
        assertEquals("small", rows.getFirst().getFamilies(0).getColumns(1).getCells(0).getValue().toStringUtf8());
    }

    @Test
    void readRowsStopsWhenCancelled() {
        for (int i = 0; i < 3; i++) {
            mutate("k" + i, Mutation.newBuilder().setSetCell(Mutation.SetCell.newBuilder().setFamilyName("a")
                    .setColumnQualifier(bytes("q")).setTimestampMicros(1000)
                    .setValue(ByteString.copyFrom(new byte[BigtableReadRowsStream.MAX_CHUNK_VALUE_BYTES]))).build());
        }
        RecordingStreamObserver<ReadRowsResponse> observer = new RecordingStreamObserver<>(1);
        BigtableReadRowsStream stream = data.readRows(request().build(), FeatureFlags.getDefaultInstance(), observer);
        observer.setOnReadyHandler(stream);
        observer.setOnCancelHandler(stream::cancel);

        stream.run();
        observer.cancel();
        observer.grant(10);

        assertEquals(1, observer.messages.size());
        assertFalse(observer.completed);
    }

    @Test
    void readRowsSendsAResponseOnceItsChunksTake64KiB() {
        writeRows("k100", 4, 100 << 10);
        writeRows("k010", 20, 10 << 10);
        writeRows("k001", 100, 1 << 10);
        writeRows("t", 5000, 1);
        mutate("m", IntStream.range(0, 8).mapToObj(i -> set("a", "q" + i, 1000,
                ByteString.copyFrom(new byte[100 << 10]))).toArray(Mutation[]::new));

        // Live Bigtable grouped rows of these sizes the same way: a response goes out with the row that makes its
        // chunks, counted with their field tags and lengths, take 64 KiB.
        assertEquals(List.of(1, 1, 1, 1), rowsPerResponse("k100"));
        assertEquals(List.of(7, 7, 6), rowsPerResponse("k010"));
        assertEquals(List.of(63, 37), rowsPerResponse("k001"));
        assertEquals(List.of(2341, 2341, 318), rowsPerResponse("t"));
        assertEquals(List.of(1), rowsPerResponse("m"));
    }

    private void writeRows(String prefix, int rows, int size) {
        ByteString value = ByteString.copyFrom(new byte[size]);
        MutateRowsRequest.Builder request = MutateRowsRequest.newBuilder().setTableName(TABLE);
        for (int i = 0; i < rows; i++) {
            request.addEntries(entry(String.format("%s-%04d", prefix, i), set("a", "q", 1000, value)));
        }
        data.mutateRows(request.build());
    }

    /** The rows each response of a read of the keys starting with {@code prefix} completes. */
    private List<Integer> rowsPerResponse(String prefix) {
        RecordingStreamObserver<ReadRowsResponse> observer = new RecordingStreamObserver<>(Integer.MAX_VALUE);
        data.readRows(request().setRows(RowSet.newBuilder().addRowRanges(RowRange.newBuilder()
                        .setStartKeyClosed(bytes(prefix)).setEndKeyOpen(bytes(prefix + "~")))).build(),
                FeatureFlags.getDefaultInstance(), observer).run();
        return observer.messages.stream().map(response -> (int) response.getChunksList().stream()
                .filter(ReadRowsResponse.CellChunk::getCommitRow).count()).toList();
    }

    @Test
    void readRowsFailsOnARowPastThe256MiBReadLimitWithOrWithoutAFilter() {
        ByteString ninetyMiB = ByteString.copyFrom(new byte[90 << 20]);
        // 256.75 MiB of values, which Bigtable's message rounds to 257MiB.
        mutate("big", set("a", "q1", 1000, ninetyMiB), set("a", "q2", 1000, ninetyMiB),
                set("a", "q3", 1000, ninetyMiB.substring(0, (76 << 20) + (768 << 10))));
        mutate("small", set("a", "q", 1000, "v"));
        mutate("a", set("a", "q", 1000, "abc"));
        mutate("b", set("a", "q", 1000, ByteString.copyFrom(new byte[BigtableReadRowsStream.MAX_RESPONSE_BYTES])));
        RowFilter passAll = RowFilter.newBuilder().setPassAllFilter(true).build();
        RowFilter strippedCopies = RowFilter.newBuilder().setChain(RowFilter.Chain.newBuilder()
                .addFilters(RowFilter.newBuilder().setInterleave(RowFilter.Interleave.newBuilder()
                        .addFilters(passAll).addFilters(passAll)))
                .addFilters(RowFilter.newBuilder().setStripValueTransformer(true))).build();
        String tooLarge = "Error while reading table '" + TABLE + "' : Read returned 257MiB from row 'big' which"
                + " exceeds the limit of 256MiB. Make sure you are setting an appropriate request filter to retrieve"
                + " only recent versions and only the columns you want. If columns are accumulating more versions"
                + " than you need to read, you can also create a garbage collection policy:"
                + " https://cloud.google.com/bigtable/docs/configuring-garbage-collection#versions";

        RecordingStreamObserver<ReadRowsResponse> observer = new RecordingStreamObserver<>(Integer.MAX_VALUE);
        data.readRows(request().build(), FeatureFlags.getDefaultInstance(), observer).run();
        Status unfiltered = Status.fromThrowable(observer.error);
        Status filtered = readFailure(request().setFilter(passAll).build());
        List<Row> stripped = read(request().setFilter(strippedCopies).build(), FeatureFlags.getDefaultInstance());

        assertEquals(Status.Code.FAILED_PRECONDITION, unfiltered.getCode());
        assertEquals(tooLarge, unfiltered.getDescription());
        // As on Bigtable, rows that filled a response before the failing row reach the client.
        assertEquals(List.of("a", "b"), keys(ReadRowsAssembler.rows(observer.messages, false)));
        assertEquals(Status.Code.FAILED_PRECONDITION, filtered.getCode());
        assertEquals(tooLarge, filtered.getDescription());
        assertEquals(List.of("a", "b", "big", "small"), keys(stripped));
        assertEquals(6, stripped.get(2).getFamilies(0).getColumnsList().stream()
                .mapToInt(Column::getCellsCount).sum());
    }

    @Test
    void sampleRowKeysReportsSplitsAndEndsWithTheRangeEnd() {
        assertEquals(List.of(sample("", 0)), samples(SampleRowKeysRequest.newBuilder().setTableName(TABLE).build()));

        tables.createTable(CreateTableRequest.newBuilder().setParent(INSTANCE).setTableId("split")
                .setTable(Table.newBuilder().putColumnFamilies("a", ColumnFamily.getDefaultInstance()))
                .addInitialSplits(CreateTableRequest.Split.newBuilder().setKey(bytes("m")))
                .addInitialSplits(CreateTableRequest.Split.newBuilder().setKey(bytes("t"))).build());
        String split = INSTANCE + "/tables/split";
        for (String key : List.of("c", "p", "x")) {
            data.mutateRow(MutateRowRequest.newBuilder().setTableName(split).setRowKey(bytes(key))
                    .addMutations(set("a", "q", 1000, "v")).build());
        }
        long rowSize = sizeOfOneRow(split);

        assertEquals(List.of(sample("m", rowSize), sample("t", 2 * rowSize), sample("", 3 * rowSize)),
                samples(SampleRowKeysRequest.newBuilder().setTableName(split).build()));
        assertEquals(List.of(sample("m", rowSize), sample("q", 2 * rowSize)),
                samples(SampleRowKeysRequest.newBuilder().setTableName(split).setRowRange(RowRange.newBuilder()
                        .setStartKeyClosed(bytes("a")).setEndKeyOpen(bytes("q"))).build()));
        assertCode(Status.Code.NOT_FOUND, () -> samples(SampleRowKeysRequest.newBuilder()
                .setTableName(INSTANCE + "/tables/nope").build()));
    }

    @Test
    void dropRowRangeDeletesByPrefixOrEverything() {
        for (String key : List.of("a1", "a2", "b1", "c1")) {
            mutate(key, set("a", "q", 1000, "v"));
        }

        tables.dropRowRange(DropRowRangeRequest.newBuilder().setName(TABLE).setRowKeyPrefix(bytes("a")).build());
        assertEquals(List.of("b1", "c1"), keys(readAll()));
        tables.dropRowRange(DropRowRangeRequest.newBuilder().setName(TABLE).setDeleteAllDataFromTable(false).build());
        assertEquals(2, readAll().size());
        tables.dropRowRange(DropRowRangeRequest.newBuilder().setName(TABLE).setDeleteAllDataFromTable(true).build());
        assertEquals(List.of(), readAll());

        assertCode(Status.Code.INVALID_ARGUMENT, () -> tables.dropRowRange(DropRowRangeRequest.newBuilder()
                .setName(TABLE).setRowKeyPrefix(ByteString.EMPTY).build()));
        assertCode(Status.Code.INVALID_ARGUMENT, () -> tables.dropRowRange(DropRowRangeRequest.newBuilder()
                .setName(TABLE).build()));
        assertCode(Status.Code.NOT_FOUND, () -> tables.dropRowRange(DropRowRangeRequest.newBuilder()
                .setName(INSTANCE + "/tables/nope").setDeleteAllDataFromTable(true).build()));
    }

    @Test
    void droppingAFamilyDeletesItsCells() {
        mutate("r1", set("a", "q", 1000, "a"), set("b", "q", 1000, "b"));
        mutate("r2", set("b", "q", 1000, "b"));

        tables.modifyColumnFamilies(ModifyColumnFamiliesRequest.newBuilder().setName(TABLE)
                .addModifications(Modification.newBuilder().setId("b").setDrop(true))
                .addModifications(Modification.newBuilder().setId("b").setCreate(ColumnFamily.getDefaultInstance()))
                .build());

        List<Row> rows = readAll();
        assertEquals(List.of("r1"), keys(rows));
        assertEquals(List.of("a"), rows.getFirst().getFamiliesList().stream().map(Family::getName).toList());
    }

    @Test
    void bulkDeletesAndRewritesGiveTheSameRowsInOneBatchAsRowByRow() {
        InMemoryStorage<String, byte[]> backend = new InMemoryStorage<>();
        BigtableRowStore batched = new BigtableRowStore(backend, true);
        BigtableTableService batchedTables = new BigtableTableService(new InMemoryStorage<>(), batched, locks,
                IamServices.inMemory());
        BigtableDataService batchedData = new BigtableDataService(batchedTables, batched, locks);
        batchedTables.createTable(CreateTableRequest.newBuilder().setParent(INSTANCE).setTableId("t1")
                .setTable(Table.newBuilder().putColumnFamilies("a", ColumnFamily.getDefaultInstance())
                        .putColumnFamilies("b", ColumnFamily.getDefaultInstance())).build());
        for (String key : List.of("a1", "a2", "b1", "c1")) {
            batchedData.mutateRow(MutateRowRequest.newBuilder().setTableName(TABLE).setRowKey(bytes(key))
                    .addMutations(set("a", "q", 1000, "v")).addMutations(set("b", "q", 1000, "v")).build());
        }

        batchedTables.dropRowRange(DropRowRangeRequest.newBuilder().setName(TABLE).setRowKeyPrefix(bytes("a"))
                .build());
        batchedTables.modifyColumnFamilies(ModifyColumnFamiliesRequest.newBuilder().setName(TABLE)
                .addModifications(Modification.newBuilder().setId("a").setDrop(true)).build());

        assertEquals(2, backend.keys().size());
        assertEquals(List.of("b"), backend.keys().stream().map(key -> BigtableRow.parse(backend.get(key).orElseThrow()))
                .flatMap(row -> row.getFamiliesList().stream()).map(Family::getName).distinct().toList());
        batchedTables.deleteTable(DeleteTableRequest.newBuilder().setName(TABLE).build());
        assertTrue(backend.keys().isEmpty());
    }

    @Test
    void aRecreatedTableStartsEmpty() {
        mutate("r1", set("a", "q", 1000, "v"));

        tables.deleteTable(DeleteTableRequest.newBuilder().setName(TABLE).build());
        createTable(Table.TimestampGranularity.MILLIS, "a");

        assertEquals(List.of(), readAll());
    }

    @Test
    void aWriteWaitingForATableDeletionFailsAndLeavesNoRows() throws Exception {
        mutate("r0", set("a", "q", 1000, "v"));
        ReentrantReadWriteLock tableLock = (ReentrantReadWriteLock) locks.table(TABLE);
        Competing write;
        tableLock.writeLock().lock();
        try {
            write = start(() -> mutate("r1", set("a", "q", 1000, "v")));
            awaitQueuedOn(tableLock, write);
            tables.deleteTable(DeleteTableRequest.newBuilder().setName(TABLE).build());
        } finally {
            tableLock.writeLock().unlock();
        }

        assertEquals(Status.Code.NOT_FOUND, failure(write).getGrpcCode());
        assertTrue(rowBackend.keys().isEmpty());
    }

    @Test
    void aTableDeletionWaitingForAWriteDeletesItsRow() throws Exception {
        ReentrantReadWriteLock tableLock = (ReentrantReadWriteLock) locks.table(TABLE);
        Competing write;
        Competing delete;
        synchronized (locks.row(BigtableRowStore.key(tables.requireTable(TABLE), bytes("r1")))) {
            write = start(() -> mutate("r1", set("a", "q", 1000, "v")));
            awaitBlockedOnRow(tableLock, write);
            delete = start(() -> tables.deleteTable(DeleteTableRequest.newBuilder().setName(TABLE).build()));
            awaitQueuedOn(tableLock, delete);
        }

        write.task().get(10, TimeUnit.SECONDS);
        delete.task().get(10, TimeUnit.SECONDS);
        assertCode(Status.Code.NOT_FOUND, () -> tables.requireTable(TABLE));
        assertTrue(rowBackend.keys().isEmpty());
    }

    @Test
    void aWriteWaitingForAFamilyDropFailsAndLeavesNoCellsOfIt() throws Exception {
        mutate("r1", set("a", "q", 1000, "v"));
        ReentrantReadWriteLock tableLock = (ReentrantReadWriteLock) locks.table(TABLE);
        Competing write;
        tableLock.writeLock().lock();
        try {
            write = start(() -> mutate("r1", set("b", "q", 1000, "v")));
            awaitQueuedOn(tableLock, write);
            tables.modifyColumnFamilies(ModifyColumnFamiliesRequest.newBuilder().setName(TABLE)
                    .addModifications(Modification.newBuilder().setId("b").setDrop(true)).build());
        } finally {
            tableLock.writeLock().unlock();
        }

        assertEquals(Status.Code.NOT_FOUND, failure(write).getGrpcCode());
        assertEquals(List.of("a"), readAll().getFirst().getFamiliesList().stream().map(Family::getName).toList());
    }

    @Test
    void aFamilyDropWaitingForAWriteDeletesItsCells() throws Exception {
        mutate("r1", set("a", "q", 1000, "v"));
        ReentrantReadWriteLock tableLock = (ReentrantReadWriteLock) locks.table(TABLE);
        Competing write;
        Competing drop;
        synchronized (locks.row(BigtableRowStore.key(tables.requireTable(TABLE), bytes("r1")))) {
            write = start(() -> mutate("r1", set("b", "q", 1000, "v")));
            awaitBlockedOnRow(tableLock, write);
            drop = start(() -> tables.modifyColumnFamilies(ModifyColumnFamiliesRequest.newBuilder().setName(TABLE)
                    .addModifications(Modification.newBuilder().setId("b").setDrop(true)).build()));
            awaitQueuedOn(tableLock, drop);
        }

        write.task().get(10, TimeUnit.SECONDS);
        drop.task().get(10, TimeUnit.SECONDS);
        assertEquals(List.of("a"), readAll().getFirst().getFamiliesList().stream().map(Family::getName).toList());
    }

    @Test
    void aWriteWaitingForADropRowRangeIsAppliedAfterIt() throws Exception {
        mutate("a0", set("a", "q", 1000, "v"));
        ReentrantReadWriteLock tableLock = (ReentrantReadWriteLock) locks.table(TABLE);
        Competing write;
        tableLock.writeLock().lock();
        try {
            write = start(() -> mutate("a1", set("a", "q", 1000, "v")));
            awaitQueuedOn(tableLock, write);
            tables.dropRowRange(DropRowRangeRequest.newBuilder().setName(TABLE).setRowKeyPrefix(bytes("a")).build());
        } finally {
            tableLock.writeLock().unlock();
        }

        write.task().get(10, TimeUnit.SECONDS);
        assertEquals(List.of(bytes("a1")), readAll().stream().map(Row::getKey).toList());
    }

    @Test
    void aDropRowRangeWaitingForAWriteDeletesItsRow() throws Exception {
        ReentrantReadWriteLock tableLock = (ReentrantReadWriteLock) locks.table(TABLE);
        Competing write;
        Competing drop;
        synchronized (locks.row(BigtableRowStore.key(tables.requireTable(TABLE), bytes("a1")))) {
            write = start(() -> mutate("a1", set("a", "q", 1000, "v")));
            awaitBlockedOnRow(tableLock, write);
            drop = start(() -> tables.dropRowRange(DropRowRangeRequest.newBuilder().setName(TABLE)
                    .setRowKeyPrefix(bytes("a")).build()));
            awaitQueuedOn(tableLock, drop);
        }

        write.task().get(10, TimeUnit.SECONDS);
        drop.task().get(10, TimeUnit.SECONDS);
        assertTrue(readAll().isEmpty());
    }

    @Test
    void writesWaitingForOneRowKeepEachOthersCells() throws Exception {
        ReentrantReadWriteLock tableLock = (ReentrantReadWriteLock) locks.table(TABLE);
        Competing first;
        Competing second;
        synchronized (locks.row(BigtableRowStore.key(tables.requireTable(TABLE), bytes("r1")))) {
            first = start(() -> mutate("r1", set("a", "q1", 1000, "v1")));
            second = start(() -> data.mutateRows(MutateRowsRequest.newBuilder().setTableName(TABLE)
                    .addEntries(entry("r1", set("a", "q2", 1000, "v2"))).build()));
            await(() -> tableLock.getReadLockCount() == 2 && first.thread().getState() == Thread.State.BLOCKED
                    && second.thread().getState() == Thread.State.BLOCKED, "both blocked on the row monitor");
        }

        first.task().get(10, TimeUnit.SECONDS);
        second.task().get(10, TimeUnit.SECONDS);
        assertEquals(List.of(bytes("q1"), bytes("q2")), readAll().getFirst().getFamilies(0).getColumnsList().stream()
                .map(Column::getQualifier).toList());
    }

    @Test
    void aMutateRowsEntryTheStoreFailsToWriteFailsAlone() {
        String failingKey = BigtableRowStore.key(tables.requireTable(TABLE), bytes("r2"));
        InMemoryStorage<String, byte[]> failingBackend = new InMemoryStorage<>() {
            @Override
            public void put(String key, byte[] value) {
                if (key.equals(failingKey)) {
                    throw new IllegalStateException("disk full");
                }
                super.put(key, value);
            }
        };
        BigtableDataService failingData = new BigtableDataService(tables, new BigtableRowStore(failingBackend), locks);

        MutateRowsResponse response = failingData.mutateRows(MutateRowsRequest.newBuilder().setTableName(TABLE)
                .addEntries(entry("r1", set("a", "q", 1000, "v"))).addEntries(entry("r2", set("a", "q", 1000, "v")))
                .addEntries(entry("r3", set("a", "q", 1000, "v"))).build());

        assertEquals(List.of(Code.OK_VALUE, Code.INTERNAL_VALUE, Code.OK_VALUE), response.getEntriesList().stream()
                .map(entry -> entry.getStatus().getCode()).toList());
    }

    @Test
    void writesOfMoreThanAHundredThousandMutationsAreInvalid() {
        List<Mutation> deletes = Collections.nCopies(BigtableDataService.MAX_MUTATIONS, Mutation.newBuilder()
                .setDeleteFromRow(Mutation.DeleteFromRow.getDefaultInstance()).build());
        data.mutateRow(MutateRowRequest.newBuilder().setTableName(TABLE).setRowKey(bytes("r1"))
                .addAllMutations(deletes).build());
        assertCode(Status.Code.INVALID_ARGUMENT, () -> data.mutateRow(MutateRowRequest.newBuilder()
                .setTableName(TABLE).setRowKey(bytes("r1")).addAllMutations(deletes).addMutations(deletes.getFirst())
                .build()));
        assertCode(Status.Code.INVALID_ARGUMENT, () -> data.mutateRows(MutateRowsRequest.newBuilder()
                .setTableName(TABLE).addEntries(MutateRowsRequest.Entry.newBuilder().setRowKey(bytes("r1"))
                        .addAllMutations(deletes))
                .addEntries(entry("r2", deletes.getFirst())).build()));
    }

    @ParameterizedTest
    @ValueSource(strings = {"CheckAndMutateRow", "ReadModifyWriteRow"})
    void aConditionalWriteWaitingForATableDeletionFailsAndLeavesNoRows(String method) throws Exception {
        mutate("r1", set("a", "q", 1000, "v"));
        ReentrantReadWriteLock tableLock = (ReentrantReadWriteLock) locks.table(TABLE);
        Competing write;
        tableLock.writeLock().lock();
        try {
            write = start(() -> conditionalWrite(method));
            awaitQueuedOn(tableLock, write);
            tables.deleteTable(DeleteTableRequest.newBuilder().setName(TABLE).build());
        } finally {
            tableLock.writeLock().unlock();
        }

        assertEquals(Status.Code.NOT_FOUND, failure(write).getGrpcCode());
        assertTrue(rowBackend.keys().isEmpty());
    }

    @ParameterizedTest
    @ValueSource(strings = {"CheckAndMutateRow", "ReadModifyWriteRow"})
    void aTableDeletionWaitingForAConditionalWriteDeletesItsRow(String method) throws Exception {
        mutate("r1", set("a", "q", 1000, "v"));
        ReentrantReadWriteLock tableLock = (ReentrantReadWriteLock) locks.table(TABLE);
        Competing write;
        Competing delete;
        synchronized (locks.row(BigtableRowStore.key(tables.requireTable(TABLE), bytes("r1")))) {
            write = start(() -> conditionalWrite(method));
            awaitBlockedOnRow(tableLock, write);
            delete = start(() -> tables.deleteTable(DeleteTableRequest.newBuilder().setName(TABLE).build()));
            awaitQueuedOn(tableLock, delete);
        }

        write.task().get(10, TimeUnit.SECONDS);
        delete.task().get(10, TimeUnit.SECONDS);
        assertCode(Status.Code.NOT_FOUND, () -> tables.requireTable(TABLE));
        assertTrue(rowBackend.keys().isEmpty());
    }

    @ParameterizedTest
    @ValueSource(strings = {"CheckAndMutateRow", "ReadModifyWriteRow"})
    void aConditionalWriteWaitingForAFamilyDropFailsAndLeavesNoCellsOfIt(String method) throws Exception {
        mutate("r1", set("a", "q", 1000, "v"));
        ReentrantReadWriteLock tableLock = (ReentrantReadWriteLock) locks.table(TABLE);
        Competing write;
        tableLock.writeLock().lock();
        try {
            write = start(() -> conditionalWrite(method));
            awaitQueuedOn(tableLock, write);
            tables.modifyColumnFamilies(ModifyColumnFamiliesRequest.newBuilder().setName(TABLE)
                    .addModifications(Modification.newBuilder().setId("b").setDrop(true)).build());
        } finally {
            tableLock.writeLock().unlock();
        }

        assertEquals(Status.Code.NOT_FOUND, failure(write).getGrpcCode());
        assertEquals(List.of("a"), readAll().getFirst().getFamiliesList().stream().map(Family::getName).toList());
    }

    @ParameterizedTest
    @ValueSource(strings = {"CheckAndMutateRow", "ReadModifyWriteRow"})
    void aFamilyDropWaitingForAConditionalWriteDeletesItsCells(String method) throws Exception {
        mutate("r1", set("a", "q", 1000, "v"));
        ReentrantReadWriteLock tableLock = (ReentrantReadWriteLock) locks.table(TABLE);
        Competing write;
        Competing drop;
        synchronized (locks.row(BigtableRowStore.key(tables.requireTable(TABLE), bytes("r1")))) {
            write = start(() -> conditionalWrite(method));
            awaitBlockedOnRow(tableLock, write);
            drop = start(() -> tables.modifyColumnFamilies(ModifyColumnFamiliesRequest.newBuilder().setName(TABLE)
                    .addModifications(Modification.newBuilder().setId("b").setDrop(true)).build()));
            awaitQueuedOn(tableLock, drop);
        }

        write.task().get(10, TimeUnit.SECONDS);
        drop.task().get(10, TimeUnit.SECONDS);
        assertEquals(List.of("a"), readAll().getFirst().getFamiliesList().stream().map(Family::getName).toList());
    }

    @Test
    void pingAndWarmChecksTheInstanceName() {
        assertNotNull(data.pingAndWarm(PingAndWarmRequest.newBuilder().setName(INSTANCE).build()));
        assertCode(Status.Code.INVALID_ARGUMENT, () -> data.pingAndWarm(PingAndWarmRequest.newBuilder()
                .setName("garbage").build()));
    }

    private void createTable(Table.TimestampGranularity granularity, String... families) {
        createTable("t1", granularity, families);
    }

    private void createTable(String tableId, Table.TimestampGranularity granularity, String... families) {
        Table.Builder table = Table.newBuilder().setGranularity(granularity);
        for (String family : families.length == 0 ? new String[] {"a"} : families) {
            table.putColumnFamilies(family, ColumnFamily.getDefaultInstance());
        }
        tables.createTable(CreateTableRequest.newBuilder().setParent(INSTANCE).setTableId(tableId)
                .setTable(table).build());
    }

    private long sizeOfOneRow(String tableName) {
        return 1 + rowStore.rows(tables.requireTable(tableName)).firstEntry().getValue().length;
    }

    /** Writes family {@code b} of row r1, which has a cell, so CheckAndMutateRow takes its true branch. */
    private void conditionalWrite(String method) {
        switch (method) {
            case "CheckAndMutateRow" -> assertTrue(data.checkAndMutateRow(CheckAndMutateRowRequest.newBuilder()
                    .setTableName(TABLE).setRowKey(bytes("r1")).addTrueMutations(set("b", "q", 1000, "v")).build())
                    .getPredicateMatched());
            case "ReadModifyWriteRow" -> data.readModifyWriteRow(ReadModifyWriteRowRequest.newBuilder()
                    .setTableName(TABLE).setRowKey(bytes("r1")).addRules(ReadModifyWriteRule.newBuilder()
                            .setFamilyName("b").setColumnQualifier(bytes("q")).setAppendValue(bytes("v")))
                    .build());
            default -> fail("unknown method " + method);
        }
    }

    private static ByteString bytes(String s) {
        return ByteString.copyFrom(s, StandardCharsets.ISO_8859_1);
    }

    private static Mutation set(String family, String qualifier, long timestamp, String value) {
        return set(family, qualifier, timestamp, bytes(value));
    }

    private static Mutation set(String family, String qualifier, long timestamp, ByteString value) {
        return Mutation.newBuilder().setSetCell(Mutation.SetCell.newBuilder().setFamilyName(family)
                .setColumnQualifier(bytes(qualifier)).setTimestampMicros(timestamp).setValue(value)).build();
    }

    private static Mutation deleteColumn(String family, String qualifier, long start, long end) {
        return Mutation.newBuilder().setDeleteFromColumn(Mutation.DeleteFromColumn.newBuilder()
                .setFamilyName(family).setColumnQualifier(bytes(qualifier))
                .setTimeRange(TimestampRange.newBuilder().setStartTimestampMicros(start).setEndTimestampMicros(end)))
                .build();
    }

    private static MutateRowsRequest.Entry entry(String key, Mutation... mutations) {
        return MutateRowsRequest.Entry.newBuilder().setRowKey(bytes(key)).addAllMutations(List.of(mutations)).build();
    }

    private void createAggregateTable() {
        Type int64 = Type.newBuilder().setInt64Type(Type.Int64.newBuilder().setEncoding(Type.Int64.Encoding
                .newBuilder().setBigEndianBytes(Type.Int64.Encoding.BigEndianBytes.getDefaultInstance()))).build();
        Table.Builder table = Table.newBuilder().putColumnFamilies("plain", ColumnFamily.getDefaultInstance());
        table.putColumnFamilies("sum", ColumnFamily.newBuilder().setValueType(Type.newBuilder().setAggregateType(
                Type.Aggregate.newBuilder().setInputType(int64).setSum(Type.Aggregate.Sum.getDefaultInstance())))
                .build());
        table.putColumnFamilies("min", ColumnFamily.newBuilder().setValueType(Type.newBuilder().setAggregateType(
                Type.Aggregate.newBuilder().setInputType(int64).setMin(Type.Aggregate.Min.getDefaultInstance())))
                .build());
        table.putColumnFamilies("max", ColumnFamily.newBuilder().setValueType(Type.newBuilder().setAggregateType(
                Type.Aggregate.newBuilder().setInputType(int64).setMax(Type.Aggregate.Max.getDefaultInstance())))
                .build());
        tables.createTable(CreateTableRequest.newBuilder().setParent(INSTANCE).setTableId("agg").setTable(table)
                .build());
    }

    private void aggregate(String key, Mutation... mutations) {
        data.mutateRow(MutateRowRequest.newBuilder().setTableName(INSTANCE + "/tables/agg").setRowKey(bytes(key))
                .addAllMutations(List.of(mutations)).build());
    }

    private static Mutation add(String family, long timestamp, long input) {
        return Mutation.newBuilder().setAddToCell(Mutation.AddToCell.newBuilder().setFamilyName(family)
                .setColumnQualifier(Value.newBuilder().setRawValue(bytes("q")))
                .setTimestamp(Value.newBuilder().setRawTimestampMicros(timestamp))
                .setInput(Value.newBuilder().setIntValue(input))).build();
    }

    private static Mutation emptyAdd(String family) {
        return Mutation.newBuilder().setAddToCell(add(family, 1000, 0).getAddToCell().toBuilder().clearInput())
                .build();
    }

    private static Mutation merge(String family, long timestamp, Value input) {
        return Mutation.newBuilder().setMergeToCell(Mutation.MergeToCell.newBuilder().setFamilyName(family)
                .setColumnQualifier(Value.newBuilder().setRawValue(bytes("q")))
                .setTimestamp(Value.newBuilder().setRawTimestampMicros(timestamp)).setInput(input)).build();
    }

    private static ByteString int64(long value) {
        return ByteString.copyFrom(ByteBuffer.allocate(Long.BYTES).putLong(value).array());
    }

    private static List<ByteString> values(Family family) {
        return family.getColumns(0).getCellsList().stream().map(Cell::getValue).toList();
    }

    private void mutate(String key, Mutation... mutations) {
        data.mutateRow(MutateRowRequest.newBuilder().setTableName(TABLE).setRowKey(bytes(key))
                .addAllMutations(List.of(mutations)).build());
    }

    private static ReadRowsRequest.Builder request() {
        return ReadRowsRequest.newBuilder().setTableName(TABLE);
    }

    private List<Row> readAll() {
        return read(request().build(), FeatureFlags.getDefaultInstance());
    }

    private List<Row> read(RowSet.Builder rows) {
        return read(request().setRows(rows).build(), FeatureFlags.getDefaultInstance());
    }

    private List<Row> read(ReadRowsRequest request, FeatureFlags features) {
        RecordingStreamObserver<ReadRowsResponse> observer = new RecordingStreamObserver<>(Integer.MAX_VALUE);
        data.readRows(request, features, observer).run();
        assertNull(observer.error);
        assertTrue(observer.completed);
        return ReadRowsAssembler.rows(observer.messages, request.getReversed());
    }

    /** The status a read fails with. */
    private Status readFailure(ReadRowsRequest request) {
        RecordingStreamObserver<ReadRowsResponse> observer = new RecordingStreamObserver<>(Integer.MAX_VALUE);
        data.readRows(request, FeatureFlags.getDefaultInstance(), observer).run();
        assertFalse(observer.completed);
        assertNotNull(observer.error);
        return Status.fromThrowable(observer.error);
    }

    private List<SampleRowKeysResponse> samples(SampleRowKeysRequest request) {
        return data.sampleRowKeys(request);
    }

    private static SampleRowKeysResponse sample(String key, long offset) {
        return SampleRowKeysResponse.newBuilder().setRowKey(bytes(key)).setOffsetBytes(offset).build();
    }

    private static List<String> keys(List<Row> rows) {
        return rows.stream().map(row -> row.getKey().toString(StandardCharsets.ISO_8859_1))
                .toList();
    }

    /** A competing operation on a thread of its own. */
    private record Competing(FutureTask<Void> task, Thread thread) {
    }

    private static Competing start(Runnable call) {
        FutureTask<Void> task = new FutureTask<>(call, null);
        Thread thread = new Thread(task, "competing");
        thread.start();
        return new Competing(task, thread);
    }

    /** Waits until the operation is queued on {@code lock}: no sleeps, the lock tells. */
    private static void awaitQueuedOn(ReentrantReadWriteLock lock, Competing competing) {
        await(() -> lock.hasQueuedThread(competing.thread()), "queued on the table lock");
    }

    /** Waits until the operation holds the table's read lock and waits for the row monitor the test holds. */
    private static void awaitBlockedOnRow(ReentrantReadWriteLock lock, Competing competing) {
        await(() -> lock.getReadLockCount() == 1 && competing.thread().getState() == Thread.State.BLOCKED,
                "blocked on the row monitor");
    }

    private static void await(BooleanSupplier condition, String what) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                fail("never " + what);
            }
            Thread.onSpinWait();
        }
    }

    private static GcpException failure(Competing competing) {
        ExecutionException e = assertThrows(ExecutionException.class,
                () -> competing.task().get(10, TimeUnit.SECONDS));
        return assertInstanceOf(GcpException.class, e.getCause());
    }

    private static void assertCode(Status.Code expected, Executable call) {
        assertEquals(expected, assertThrows(GcpException.class, call).getGrpcCode());
    }

    private static String message(Executable call) {
        GcpException e = assertThrows(GcpException.class, call);
        assertEquals(Status.Code.INVALID_ARGUMENT, e.getGrpcCode());
        return e.getMessage();
    }

    private static String notFound(Executable call) {
        GcpException e = assertThrows(GcpException.class, call);
        assertEquals(Status.Code.NOT_FOUND, e.getGrpcCode());
        return e.getMessage();
    }
}
