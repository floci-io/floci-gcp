package io.floci.gcp.services.bigtable;

import com.google.bigtable.admin.v2.Table;
import com.google.bigtable.v2.Cell;
import com.google.bigtable.v2.CheckAndMutateRowRequest;
import com.google.bigtable.v2.CheckAndMutateRowResponse;
import com.google.bigtable.v2.Column;
import com.google.bigtable.v2.Family;
import com.google.bigtable.v2.FeatureFlags;
import com.google.bigtable.v2.MutateRowRequest;
import com.google.bigtable.v2.MutateRowResponse;
import com.google.bigtable.v2.MutateRowsRequest;
import com.google.bigtable.v2.MutateRowsResponse;
import com.google.bigtable.v2.Mutation;
import com.google.bigtable.v2.PingAndWarmRequest;
import com.google.bigtable.v2.PingAndWarmResponse;
import com.google.bigtable.v2.ReadModifyWriteRowRequest;
import com.google.bigtable.v2.ReadModifyWriteRowResponse;
import com.google.bigtable.v2.ReadModifyWriteRule;
import com.google.bigtable.v2.ReadRowsRequest;
import com.google.bigtable.v2.ReadRowsResponse;
import com.google.bigtable.v2.Row;
import com.google.bigtable.v2.SampleRowKeysRequest;
import com.google.bigtable.v2.SampleRowKeysResponse;
import com.google.bigtable.v2.Value;
import com.google.protobuf.ByteString;
import com.google.protobuf.CodedOutputStream;
import com.google.rpc.Code;
import com.google.rpc.Status;
import io.floci.gcp.core.common.GcpException;
import io.floci.gcp.services.bigtable.BigtableFilter.FilterCell;
import io.floci.gcp.services.bigtable.model.StoredTable;
import io.grpc.stub.ServerCallStreamObserver;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.nio.ByteBuffer;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.TreeMap;
import java.util.concurrent.locks.Lock;

/**
 * The {@code google.bigtable.v2.Bigtable} data API: row mutations, reads, row-key samples and pings.
 *
 * <p>Invariant: a row mutation holds the table's read lock, so the table and its families cannot change under it,
 * then the row's monitor, so the read-modify-write of the row is atomic. See {@link BigtableLocks}.
 */
@ApplicationScoped
public class BigtableDataService {

    private static final Logger LOG = Logger.getLogger(BigtableDataService.class);

    static final int MAX_MUTATIONS = 100_000;
    static final int MAX_ROW_KEY_BYTES = 4096;
    /** Bigtable's hard limit on a cell value, which {@code data.proto} gives as 100MiB. */
    static final int MAX_CELL_VALUE_BYTES = 100 << 20;
    static final int MAX_READ_ROWS_REQUEST_BYTES = 512 << 10;
    static final int MAX_MUTATE_ROWS_RESPONSE_BYTES = 1 << 20;
    /** Roughly how many bytes of rows SampleRowKeys puts between two samples. */
    static final long SAMPLE_INTERVAL_BYTES = 64L << 20;

    private final BigtableTableService tables;
    private final BigtableRowStore rows;
    private final BigtableLocks locks;
    private final BigtableGcSchedule gcSchedule;

    @Inject
    public BigtableDataService(BigtableTableService tables, BigtableRowStore rows, BigtableLocks locks,
            BigtableGcSchedule gcSchedule) {
        this.tables = tables;
        this.rows = rows;
        this.locks = locks;
        this.gcSchedule = gcSchedule;
    }

    BigtableDataService(BigtableTableService tables, BigtableRowStore rows, BigtableLocks locks) {
        this(tables, rows, locks, new BigtableGcSchedule());
    }

    /** Checks the request in Bigtable's order: mutation count, row key and cell values, then the table. */
    public MutateRowResponse mutateRow(MutateRowRequest request) {
        Target target = target(request.getTableName(), request.getAuthorizedViewName(), "");
        checkMutationCount(request.getMutationsCount());
        checkRowKey(request.getRowKey());
        checkCellValues("", "Mutation list", request.getMutationsList());
        Lock lock = locks.table(target.table()).readLock();
        lock.lock();
        try {
            StoredTable table = tables.requireTable(target.table());
            Table schema = BigtableTableService.schemaOf(table);
            mutate(table, schema, BigtableGc.Policy.of(schema), target.view(table), request.getRowKey(),
                    request.getMutationsList());
        } finally {
            lock.unlock();
        }
        return MutateRowResponse.getDefaultInstance();
    }

    /**
     * Applies each entry atomically on its own and reports its status. A malformed entry (no mutations, a bad row
     * key or timestamp, a cell value over 100 MiB) fails the whole request, as on Bigtable. A family the table lacks
     * fails every entry and applies none, as Bigtable answered for a batch of two; a column outside the view fails
     * only its entry, and so does any other failure. Through a view, a family the table lacks is outside the view
     * too, so the answer does not tell which families exist.
     *
     * <p>The checks run in Bigtable's order: the request's mutation count; each entry's mutation count, row key and
     * cell values; the table; each entry's timestamps; and its families.
     */
    public MutateRowsResponse mutateRows(MutateRowsRequest request) {
        Target target = target(request.getTableName(), request.getAuthorizedViewName(), "");
        long total = request.getEntriesList().stream().mapToLong(MutateRowsRequest.Entry::getMutationsCount).sum();
        if (total == 0) {
            throw BigtableErrors.invalidArgument("No mutations provided");
        }
        if (total > MAX_MUTATIONS) {
            throw tooManyMutations("", total);
        }
        for (int i = 0; i < request.getEntriesCount(); i++) {
            checkEntry(request.getEntries(i), i);
        }
        MutateRowsResponse.Builder response = MutateRowsResponse.newBuilder();
        Lock lock = locks.table(target.table()).readLock();
        lock.lock();
        try {
            StoredTable table = tables.requireTable(target.table());
            Table schema = BigtableTableService.schemaOf(table);
            BigtableGc.Policy gc = BigtableGc.Policy.of(schema);
            BigtableAuthorizedView view = target.view(table);
            for (int i = 0; i < request.getEntriesCount(); i++) {
                checkEntryMutations(schema, request.getEntries(i), i);
            }
            if (view == null && namesUnknownFamily(schema, request)) {
                for (int i = 0; i < request.getEntriesCount(); i++) {
                    String message = "Error while mutating the row '" + request.getEntries(i).getRowKey().toStringUtf8()
                            + "' (" + target.table() + ") : Requested column family not found.";
                    response.addEntries(MutateRowsResponse.Entry.newBuilder().setIndex(i).setStatus(Status.newBuilder()
                            .setCode(Code.NOT_FOUND_VALUE).setMessage(message)));
                }
                return response.build();
            }
            for (int i = 0; i < request.getEntriesCount(); i++) {
                MutateRowsRequest.Entry entry = request.getEntries(i);
                Status.Builder status = Status.newBuilder();
                try {
                    mutate(table, schema, gc, view, entry.getRowKey(), entry.getMutationsList());
                } catch (GcpException e) {
                    status.setCode(e.getGrpcCode().value()).setMessage(e.getMessage());
                } catch (RuntimeException e) {
                    // Earlier entries are applied: failing the whole call would make the client retry them too.
                    LOG.errorf(e, "mutateRows entry %d of %s failed", i, target.table());
                    status.setCode(Code.INTERNAL_VALUE).setMessage("Internal error");
                }
                response.addEntries(MutateRowsResponse.Entry.newBuilder().setIndex(i).setStatus(status));
            }
        } finally {
            lock.unlock();
        }
        return response.build();
    }

    /**
     * The entries of {@code response} in messages of up to about {@link #MAX_MUTATE_ROWS_RESPONSE_BYTES} each, so a
     * large batch of failed entries, each status naming its row key, stays within what a client takes in one message.
     */
    static List<MutateRowsResponse> responses(MutateRowsResponse response) {
        List<MutateRowsResponse> responses = new ArrayList<>();
        MutateRowsResponse.Builder next = MutateRowsResponse.newBuilder();
        int size = 0;
        for (MutateRowsResponse.Entry entry : response.getEntriesList()) {
            int entrySize = CodedOutputStream.computeMessageSize(MutateRowsResponse.ENTRIES_FIELD_NUMBER, entry);
            if (next.getEntriesCount() > 0 && size + entrySize > MAX_MUTATE_ROWS_RESPONSE_BYTES) {
                responses.add(next.build());
                next = MutateRowsResponse.newBuilder();
                size = 0;
            }
            next.addEntries(entry);
            size += entrySize;
        }
        responses.add(next.build());
        return responses;
    }

    /** The stream that sends the rows; the caller runs it and registers it as the ready handler. */
    public BigtableReadRowsStream readRows(ReadRowsRequest request, FeatureFlags features,
            ServerCallStreamObserver<ReadRowsResponse> observer) {
        Target target = target(request.getTableName(), request.getAuthorizedViewName(),
                request.getMaterializedViewName());
        if (request.getRowsLimit() < 0) {
            throw BigtableErrors.invalidArgument("rows_limit must not be negative");
        }
        if (request.getReversed() && !features.getReverseScans()) {
            throw BigtableErrors.unimplemented("Client doesn't support reverse scans yet");
        }
        checkReadRequest(request);
        BigtableFilter filter = request.hasFilter() ? BigtableFilter.compile(request.getFilter()) : null;
        StoredTable table = tables.requireTable(target.table());
        BigtableAuthorizedView view = target.view(table);
        List<BigtableRowSet.Interval> intervals = BigtableRowSet.plan(request.getRows());
        if (view != null) {
            intervals = BigtableRowSet.intersect(intervals, view.intervals());
        }
        Iterator<Map.Entry<String, byte[]>> selected = BigtableRowSet.rows(rows.rows(table),
                BigtableRowStore.prefix(table), intervals, request.getReversed());
        String read = view == null ? "table '" + target.table() + "'" : "Authorized View '" + target.viewName() + "'";
        return new BigtableReadRowsStream(observer, read, selected, BigtableRowStore.prefix(table).length(),
                request.getRowsLimit(),
                request.getRequestStatsView() == ReadRowsRequest.RequestStatsView.REQUEST_STATS_FULL,
                view, filter, features.getLastScannedRowResponses());
    }

    /**
     * The split keys given at creation and a key about every {@link #SAMPLE_INTERVAL_BYTES}, each with the size of
     * the rows before it, then the end of the requested range: its end key, or the empty key for the table's end.
     * Through an authorized view, each of the view's row-prefix ranges is such a range: with splits "apple",
     * "food", "fool", "good" and the prefix "foo", Bigtable answers "food", "fool", "fop". Adjacent ranges, like
     * those of "user1" and "user2", count as one. Like Bigtable, a view ignores {@code row_range}, and a view without
     * row prefixes answers no samples.
     */
    public List<SampleRowKeysResponse> sampleRowKeys(SampleRowKeysRequest request) {
        Target target = target(request.getTableName(), request.getAuthorizedViewName(),
                request.getMaterializedViewName());
        StoredTable table = tables.requireTable(target.table());
        BigtableAuthorizedView view = target.view(table);
        List<BigtableRowSet.Interval> ranges;
        if (view != null) {
            ranges = view.intervals();
        } else {
            ranges = List.of(request.hasRowRange()
                    ? BigtableRowSet.interval(request.getRowRange(), 0) : BigtableRowSet.Interval.ALL);
        }
        List<String> splits = new ArrayList<>();
        for (byte[] split : table.initialSplits()) {
            splits.add(BigtableRowStore.hex(ByteString.copyFrom(split)));
        }
        List<SampleRowKeysResponse> samples = new ArrayList<>();
        long offset = 0;
        for (BigtableRowSet.Interval each : ranges) {
            offset = sample(table, view, each, splits, offset, samples);
        }
        return samples;
    }

    /**
     * Adds the samples of one range to {@code samples}; answers the offset after its rows. Through a view, a row
     * counts only its cells in the view, and a row with none is passed over.
     */
    private long sample(StoredTable table, BigtableAuthorizedView authorizedView, BigtableRowSet.Interval range,
            List<String> tableSplits, long offset, List<SampleRowKeysResponse> samples) {
        String prefix = BigtableRowStore.prefix(table);
        // The table's splits strictly inside the range; hex keys sort like the row keys they encode.
        int from = range.start() == null ? 0 : firstIndex(tableSplits, range.start(), false);
        int to = range.end() == null ? tableSplits.size() : firstIndex(tableSplits, range.end(), true);
        List<String> splits = tableSplits.subList(from, Math.max(from, to));

        int nextSplit = 0;
        long sinceSample = 0;
        String lastSample = null;
        NavigableMap<String, byte[]> view = range.isEmpty()
                ? rows.rows(table).subMap(prefix, true, prefix, false) : range.view(rows.rows(table), prefix);
        for (Map.Entry<String, byte[]> entry : view.entrySet()) {
            String hex = entry.getKey().substring(prefix.length());
            long size = hex.length() / 2;
            if (authorizedView == null) {
                size += entry.getValue().length;
            } else {
                List<FilterCell> cells = authorizedView.visible(
                        BigtableFilter.cells(BigtableRow.parse(entry.getValue())));
                if (cells.isEmpty()) {
                    continue;
                }
                for (FilterCell cell : cells) {
                    size += cell.family().length() + cell.qualifier().size() + cell.value().size();
                }
            }
            while (nextSplit < splits.size() && splits.get(nextSplit).compareTo(hex) <= 0) {
                lastSample = splits.get(nextSplit++);
                samples.add(sample(lastSample, offset));
                sinceSample = 0;
            }
            if (sinceSample >= SAMPLE_INTERVAL_BYTES && !hex.equals(lastSample)) {
                lastSample = hex;
                samples.add(sample(hex, offset));
                sinceSample = 0;
            }
            offset += size;
            sinceSample += size;
        }
        while (nextSplit < splits.size()) {
            samples.add(sample(splits.get(nextSplit++), offset));
        }
        samples.add(sample(range.end() == null ? "" : range.end(), offset));
        return offset;
    }

    /** The index of the first of the sorted {@code keys} after {@code key}, or at or after it when {@code inclusive}. */
    private static int firstIndex(List<String> keys, String key, boolean inclusive) {
        int low = 0;
        int high = keys.size();
        while (low < high) {
            int middle = (low + high) >>> 1;
            int compared = keys.get(middle).compareTo(key);
            if (compared < 0 || (compared == 0 && !inclusive)) {
                low = middle + 1;
            } else {
                high = middle;
            }
        }
        return low;
    }

    /**
     * Applies the true or the false mutations, depending on whether the predicate filter outputs any cell of the
     * row (without a predicate: whether the row has any cell). Predicate and mutations run atomically on the row.
     * The checks run in Bigtable's order: row key, predicate, mutation counts and cell values, then the table, and
     * they cover both branches, whichever the predicate picks.
     */
    public CheckAndMutateRowResponse checkAndMutateRow(CheckAndMutateRowRequest request) {
        Target target = target(request.getTableName(), request.getAuthorizedViewName(), "");
        checkRowKey(request.getRowKey());
        BigtableFilter predicate = request.hasPredicateFilter()
                ? BigtableFilter.compile(request.getPredicateFilter()) : null;
        if (request.getTrueMutationsCount() + request.getFalseMutationsCount() == 0) {
            throw BigtableErrors.invalidArgument("No true_mutations or false_mutations provided");
        }
        // The limit applies to each branch on its own.
        if (request.getTrueMutationsCount() > MAX_MUTATIONS) {
            throw tooManyMutations("true ", request.getTrueMutationsCount());
        }
        if (request.getFalseMutationsCount() > MAX_MUTATIONS) {
            throw tooManyMutations("false ", request.getFalseMutationsCount());
        }
        checkCellValues("", "true mutation list", request.getTrueMutationsList());
        checkCellValues("", "false mutation list", request.getFalseMutationsList());
        Lock lock = locks.table(target.table()).readLock();
        lock.lock();
        try {
            StoredTable table = tables.requireTable(target.table());
            Table schema = BigtableTableService.schemaOf(table);
            BigtableAuthorizedView view = target.view(table);
            // Both branches are checked up front: Bigtable denies a view mutation even when its branch is not taken.
            if (view != null) {
                view.checkRow(request.getRowKey());
                request.getTrueMutationsList().forEach(view::checkMutation);
                request.getFalseMutationsList().forEach(view::checkMutation);
            }
            request.getTrueMutationsList().forEach(mutation -> checkMutation(schema, target.table(),
                    request.getRowKey(), mutation));
            request.getFalseMutationsList().forEach(mutation -> checkMutation(schema, target.table(),
                    request.getRowKey(), mutation));
            String key = BigtableRowStore.key(table, request.getRowKey());
            synchronized (locks.row(key)) {
                byte[] stored = rows.get(table, key);
                List<FilterCell> cells = stored == null ? List.of() : BigtableFilter.cells(BigtableRow.parse(stored));
                if (view != null) {
                    cells = view.visible(cells);
                }
                boolean matched = predicate == null
                        ? !cells.isEmpty() : predicate.matches(request.getRowKey(), cells);
                List<Mutation> mutations = matched ? request.getTrueMutationsList() : request.getFalseMutationsList();
                if (!mutations.isEmpty()) {
                    writeRow(table, schema, BigtableGc.Policy.of(schema), key, stored, mutations,
                            serverTimestamp(schema.getGranularity()));
                }
                return CheckAndMutateRowResponse.newBuilder().setPredicateMatched(matched).build();
            }
        } finally {
            lock.unlock();
        }
    }

    /**
     * Applies the rules in order, each seeing the results of the ones before, and answers with the new cells. A new
     * cell's timestamp is the server time, or the column's latest timestamp when that is later.
     */
    public ReadModifyWriteRowResponse readModifyWriteRow(ReadModifyWriteRowRequest request) {
        Target target = target(request.getTableName(), request.getAuthorizedViewName(), "");
        if (request.getRulesCount() == 0) {
            throw BigtableErrors.invalidArgument("No rules provided");
        }
        if (request.getRulesCount() > MAX_MUTATIONS) {
            throw BigtableErrors.invalidArgument("Too many rules: " + request.getRulesCount() + ", at most "
                    + MAX_MUTATIONS);
        }
        Lock lock = locks.table(target.table()).readLock();
        lock.lock();
        try {
            StoredTable table = tables.requireTable(target.table());
            Table schema = BigtableTableService.schemaOf(table);
            BigtableAuthorizedView view = target.view(table);
            checkRowKey(request.getRowKey());
            if (view != null) {
                view.checkRow(request.getRowKey());
                request.getRulesList().forEach(view::checkRule);
            }
            for (ReadModifyWriteRule rule : request.getRulesList()) {
                requireFamily(schema, rule.getFamilyName());
                if (BigtableAggregate.of(schema.getColumnFamiliesMap().get(rule.getFamilyName())) != null) {
                    throw BigtableErrors.familyTypeMismatch(target.table(), request.getRowKey());
                }
                if (rule.getRuleCase() == ReadModifyWriteRule.RuleCase.RULE_NOT_SET) {
                    throw BigtableErrors.invalidArgument("Rule sets neither append_value nor increment_amount");
                }
            }
            long now = serverTimestamp(schema.getGranularity());
            String key = BigtableRowStore.key(table, request.getRowKey());
            synchronized (locks.row(key)) {
                BigtableRow row = BigtableRow.decode(rows.get(table, key));
                TreeMap<String, TreeMap<ByteString, Cell>> written = new TreeMap<>();
                for (ReadModifyWriteRule rule : request.getRulesList()) {
                    String family = rule.getFamilyName();
                    ByteString qualifier = rule.getColumnQualifier();
                    Map.Entry<Long, ByteString> latest = row.latestCell(family, qualifier);
                    ByteString value = switch (rule.getRuleCase()) {
                        case APPEND_VALUE -> append(family, qualifier, latest, rule.getAppendValue());
                        case INCREMENT_AMOUNT -> increment(family, qualifier, latest, rule.getIncrementAmount());
                        case RULE_NOT_SET -> throw new IllegalStateException("Unchecked rule");
                    };
                    long timestamp = latest == null ? now : Math.max(now, latest.getKey());
                    row.setCell(family, qualifier, timestamp, value);
                    written.computeIfAbsent(family, f -> new TreeMap<>(ByteString.unsignedLexicographicalComparator()))
                            .put(qualifier, Cell.newBuilder().setTimestampMicros(timestamp).setValue(value).build());
                }
                BigtableGc.Policy gc = BigtableGc.Policy.of(schema);
                row.collectGarbage(gc.rules(), now);
                rows.write(table, key, row.encode());
                Map<String, long[]> ages = gc.ages();
                long due = Long.MAX_VALUE;
                for (Map.Entry<String, TreeMap<ByteString, Cell>> family : written.entrySet()) {
                    long[] familyAges = ages.get(family.getKey());
                    if (familyAges != null) {
                        for (Cell cell : family.getValue().values()) {
                            due = Math.min(due, BigtableGc.dueAfter(cell.getTimestampMicros(), familyAges, now));
                        }
                    }
                }
                reportDue(table, due);
                Row.Builder result = Row.newBuilder()
                        .setKey(request.getRowKey());
                written.forEach((family, columns) -> {
                    Family.Builder out = result.addFamiliesBuilder().setName(family);
                    columns.forEach((qualifier, cell) -> out.addColumns(Column.newBuilder().setQualifier(qualifier)
                            .addCells(cell)));
                });
                return ReadModifyWriteRowResponse.newBuilder().setRow(result).build();
            }
        } finally {
            lock.unlock();
        }
    }

    public PingAndWarmResponse pingAndWarm(PingAndWarmRequest request) {
        BigtableTableService.requireInstanceName(request.getName());
        return PingAndWarmResponse.getDefaultInstance();
    }

    /** Applies the mutations of one row; the caller has checked its row key. */
    private void mutate(StoredTable table, Table schema, BigtableGc.Policy gc, BigtableAuthorizedView view,
            ByteString rowKey, List<Mutation> mutations) {
        if (view != null) {
            view.checkRow(rowKey);
            mutations.forEach(view::checkMutation);
        }
        for (Mutation mutation : mutations) {
            checkMutation(schema, table.name(), rowKey, mutation);
        }
        long now = serverTimestamp(schema.getGranularity());
        String key = BigtableRowStore.key(table, rowKey);
        synchronized (locks.row(key)) {
            writeRow(table, schema, gc, key, rows.get(table, key), mutations, now);
        }
    }

    /**
     * Applies checked mutations to the stored row, then the families' GC rules; the caller holds the row's
     * monitor.
     */
    private void writeRow(StoredTable table, Table schema, BigtableGc.Policy gc, String key, byte[] stored,
            List<Mutation> mutations, long now) {
        BigtableRow row = BigtableRow.decode(stored);
        for (Mutation mutation : mutations) {
            apply(row, mutation, schema, now);
        }
        row.collectGarbage(gc.rules(), now);
        byte[] encoded = row.encode();
        if (stored != null || encoded != null) {
            rows.write(table, key, encoded);
        }
        long due = Long.MAX_VALUE;
        for (Mutation mutation : mutations) {
            long[] ages = gc.ages().get(familyOf(mutation));
            long timestamp = switch (mutation.getMutationCase()) {
                case SET_CELL -> cellTimestamp(mutation, schema.getGranularity(), now);
                case ADD_TO_CELL -> mutation.getAddToCell().getTimestamp().getRawTimestampMicros();
                case MERGE_TO_CELL -> mutation.getMergeToCell().getTimestamp().getRawTimestampMicros();
                default -> -1;
            };
            if (ages != null && timestamp >= 0) {
                due = Math.min(due, BigtableGc.dueAfter(timestamp, ages, now));
            }
        }
        reportDue(table, due);
    }

    /** Tells the GC schedule when a cell just written can first be garbage by age. */
    private void reportDue(StoredTable table, long due) {
        if (due != Long.MAX_VALUE) {
            gcSchedule.written(BigtableRowStore.prefix(table), due);
        }
    }

    private static void checkRowKey(ByteString rowKey) {
        String problem = rowKeyProblem(rowKey);
        if (problem != null) {
            throw BigtableErrors.invalidArgument(problem);
        }
    }

    /** Why Bigtable rejects the row key, in its words, or null. */
    private static String rowKeyProblem(ByteString rowKey) {
        if (rowKey.isEmpty()) {
            return "Row keys must be non-empty";
        }
        if (rowKey.size() > MAX_ROW_KEY_BYTES) {
            return "Row keys must be no greater than " + MAX_ROW_KEY_BYTES + " bytes in length";
        }
        return null;
    }

    /** Bigtable caps a ReadRows request at 512 KiB and checks each requested row key. */
    private static void checkReadRequest(ReadRowsRequest request) {
        int size = request.getSerializedSize();
        if (size > MAX_READ_ROWS_REQUEST_BYTES) {
            throw BigtableErrors.invalidArgument("Received ReadRowsRequest message too large (" + size
                    + ", maximum allowed: " + MAX_READ_ROWS_REQUEST_BYTES + "); Filter size "
                    + (request.hasFilter() ? request.getFilter().getSerializedSize() : 0) + "; RowSet size "
                    + request.getRows().getSerializedSize());
        }
        for (int i = 0; i < request.getRows().getRowKeysCount(); i++) {
            String problem = rowKeyProblem(request.getRows().getRowKeys(i));
            if (problem != null) {
                throw BigtableErrors.invalidArgument("Error in field 'row_keys element #" + i + "' : " + problem);
            }
        }
    }

    /**
     * The checks of a MutateRows entry that fail the whole request rather than the entry and come before the table
     * lookup; Bigtable runs them on every entry before any of {@link #checkEntryMutations}.
     */
    private static void checkEntry(MutateRowsRequest.Entry entry, int index) {
        String prefix = "Error in field 'Entry list' : Error in element #" + index + " : ";
        if (entry.getMutationsCount() == 0) {
            throw BigtableErrors.invalidArgument(prefix + "No mutations provided in entry");
        }
        String problem = rowKeyProblem(entry.getRowKey());
        if (problem != null) {
            throw BigtableErrors.invalidArgument(prefix + problem);
        }
        checkCellValues(prefix, "Mutation list", entry.getMutationsList());
    }

    /** The checks of a MutateRows entry's mutations that fail the whole request rather than the entry. */
    private static void checkEntryMutations(Table schema, MutateRowsRequest.Entry entry, int index) {
        for (int i = 0; i < entry.getMutationsCount(); i++) {
            try {
                checkMutationShape(schema, entry.getMutations(i));
            } catch (GcpException e) {
                throw BigtableErrors.invalidArgument("Error in field 'entries' : Error in element #" + index
                        + " : Error in field 'Mutation list' : Error in element #" + i + " : " + e.getMessage());
            }
        }
    }

    /** Appends to the latest value; earlier rules of the request have already appended to it. */
    private static ByteString append(String family, ByteString qualifier, Map.Entry<Long, ByteString> latest,
            ByteString suffix) {
        ByteString current = latest == null ? ByteString.EMPTY : latest.getValue();
        if ((long) current.size() + suffix.size() > MAX_CELL_VALUE_BYTES) {
            throw BigtableErrors.failedPrecondition("Append produced a cell value above the maximum size of 100MiB"
                    + " (family=" + family + ", qualifier=" + qualifier.toStringUtf8() + ")");
        }
        return current.concat(suffix);
    }

    /**
     * The column's latest value plus {@code amount}; a missing or empty value counts as 0, as on Bigtable. Any
     * other value must be a 64-bit big-endian integer.
     */
    private static ByteString increment(String family, ByteString qualifier, Map.Entry<Long, ByteString> latest,
            long amount) {
        long current = 0;
        if (latest != null && !latest.getValue().isEmpty()) {
            ByteString value = latest.getValue();
            if (value.size() != Long.BYTES) {
                throw BigtableErrors.failedPrecondition("Cannot increment value '" + value.toStringUtf8()
                        + "' (family=" + family + ", qualifier=" + qualifier.toStringUtf8()
                        + "). The increment operation can only be performed on 64-bit values");
            }
            current = ByteBuffer.wrap(value.toByteArray()).getLong();
        }
        return ByteString.copyFrom(ByteBuffer.allocate(Long.BYTES).putLong(current + amount).array());
    }

    /**
     * The timestamp a SetCell mutation writes: server time for -1, and a client-generated timestamp truncated to
     * the table's granularity (current Java clients generate microseconds).
     */
    private static long cellTimestamp(Mutation mutation, Table.TimestampGranularity granularity, long now) {
        long timestamp = mutation.getSetCell().getTimestampMicros();
        if (timestamp == -1) {
            return now;
        }
        if (mutation.getTimestampOrigin() == Mutation.TimestampOrigin.CLIENT_AUTO_GENERATED
                && granularity != Table.TimestampGranularity.MICROS) {
            return timestamp - timestamp % 1000;
        }
        return timestamp;
    }

    private static void apply(BigtableRow row, Mutation mutation, Table schema, long now) {
        switch (mutation.getMutationCase()) {
            case SET_CELL -> {
                Mutation.SetCell set = mutation.getSetCell();
                row.setCell(set.getFamilyName(), set.getColumnQualifier(),
                        cellTimestamp(mutation, schema.getGranularity(), now), set.getValue());
            }
            case ADD_TO_CELL -> {
                Mutation.AddToCell add = mutation.getAddToCell();
                aggregate(row, schema, add.getFamilyName(), add.getColumnQualifier(), add.getTimestamp(),
                        add.getInput());
            }
            case MERGE_TO_CELL -> {
                Mutation.MergeToCell merge = mutation.getMergeToCell();
                if (!BigtableAggregate.isNullState(merge.getInput())) {
                    aggregate(row, schema, merge.getFamilyName(), merge.getColumnQualifier(), merge.getTimestamp(),
                            merge.getInput());
                }
            }
            case DELETE_FROM_COLUMN -> {
                Mutation.DeleteFromColumn delete = mutation.getDeleteFromColumn();
                row.deleteCells(delete.getFamilyName(), delete.getColumnQualifier(),
                        delete.getTimeRange().getStartTimestampMicros(), delete.getTimeRange().getEndTimestampMicros());
            }
            case DELETE_FROM_FAMILY -> row.deleteFamily(mutation.getDeleteFromFamily().getFamilyName());
            case DELETE_FROM_ROW -> row.clear();
            case MUTATION_NOT_SET ->
                    throw new IllegalStateException("Unchecked mutation " + mutation.getMutationCase());
        }
    }

    /** Combines a checked AddToCell or MergeToCell input into the cell at its timestamp, or creates that cell. */
    private static void aggregate(BigtableRow row, Table schema, String family, Value qualifier, Value timestamp,
            Value input) {
        BigtableAggregate aggregate = BigtableAggregate.of(schema.getColumnFamiliesMap().get(family));
        long micros = timestamp.getRawTimestampMicros();
        row.setCell(family, qualifier.getRawValue(), micros,
                aggregate.add(row.cell(family, qualifier.getRawValue(), micros), BigtableAggregate.input(input)));
    }

    /**
     * Bigtable's check that no SetCell value passes {@link #MAX_CELL_VALUE_BYTES}, which fails the request;
     * {@code field} names the mutation list in the error, behind {@code prefix}.
     */
    private static void checkCellValues(String prefix, String field, List<Mutation> mutations) {
        for (int i = 0; i < mutations.size(); i++) {
            Mutation mutation = mutations.get(i);
            if (mutation.hasSetCell() && mutation.getSetCell().getValue().size() > MAX_CELL_VALUE_BYTES) {
                throw BigtableErrors.invalidArgument(prefix + "Error in field '" + field + "' : Error in element #"
                        + i + " : Cell values must be no greater than " + MAX_CELL_VALUE_BYTES + " bytes in length");
            }
        }
    }

    /**
     * Checks a mutation before any of the row's mutations is applied, so a bad one changes nothing. As on Bigtable,
     * a malformed mutation fails as such before its family is looked up.
     */
    private static void checkMutation(Table schema, String table, ByteString rowKey, Mutation mutation) {
        checkMutationShape(schema, mutation);
        String family = familyOf(mutation);
        if (family != null) {
            requireFamily(schema, family);
            boolean aggregate = BigtableAggregate.of(schema.getColumnFamiliesMap().get(family)) != null;
            boolean mismatch = switch (mutation.getMutationCase()) {
                case SET_CELL -> aggregate;
                case ADD_TO_CELL -> !aggregate;
                // Bigtable answers so for a state that is not 8 bytes, too.
                case MERGE_TO_CELL -> !aggregate || BigtableAggregate.isMalformedState(
                        mutation.getMergeToCell().getInput());
                default -> false;
            };
            if (mismatch) {
                throw BigtableErrors.familyTypeMismatch(table, rowKey);
            }
        }
    }

    private static boolean namesUnknownFamily(Table schema, MutateRowsRequest request) {
        for (MutateRowsRequest.Entry entry : request.getEntriesList()) {
            for (Mutation mutation : entry.getMutationsList()) {
                String family = familyOf(mutation);
                if (family != null && !schema.containsColumnFamilies(family)) {
                    return true;
                }
            }
        }
        return false;
    }

    /** The family a mutation names, or null for one that names none. */
    private static String familyOf(Mutation mutation) {
        return switch (mutation.getMutationCase()) {
            case SET_CELL -> mutation.getSetCell().getFamilyName();
            case DELETE_FROM_COLUMN -> mutation.getDeleteFromColumn().getFamilyName();
            case DELETE_FROM_FAMILY -> mutation.getDeleteFromFamily().getFamilyName();
            case ADD_TO_CELL -> mutation.getAddToCell().getFamilyName();
            case MERGE_TO_CELL -> mutation.getMergeToCell().getFamilyName();
            case DELETE_FROM_ROW, MUTATION_NOT_SET -> null;
        };
    }

    /** The checks of a mutation that do not depend on the table's families. */
    private static void checkMutationShape(Table schema, Mutation mutation) {
        switch (mutation.getMutationCase()) {
            case SET_CELL -> {
                // A client-generated timestamp is truncated to the granularity instead of rejected.
                long timestamp = mutation.getSetCell().getTimestampMicros();
                checkTimestamp(schema, timestamp < 0 ? timestamp : cellTimestamp(mutation, schema.getGranularity(),
                        timestamp), true);
            }
            case DELETE_FROM_COLUMN -> {
                Mutation.DeleteFromColumn delete = mutation.getDeleteFromColumn();
                long start = delete.getTimeRange().getStartTimestampMicros();
                long end = delete.getTimeRange().getEndTimestampMicros();
                if (start < 0 || end < 0 || (end != 0 && start > end)) {
                    throw BigtableErrors.invalidArgument(
                            "inverted or invalid timestamp range [" + start + ", " + end + "]");
                }
                checkTimestamp(schema, start, false);
                checkTimestamp(schema, end, false);
            }
            case DELETE_FROM_FAMILY, DELETE_FROM_ROW -> {
            }
            case ADD_TO_CELL -> {
                Mutation.AddToCell add = mutation.getAddToCell();
                checkAggregateCell(schema, add.getColumnQualifier(), add.getTimestamp());
                BigtableAggregate.checkInput(add.getInput(), false);
            }
            case MERGE_TO_CELL -> {
                Mutation.MergeToCell merge = mutation.getMergeToCell();
                checkAggregateCell(schema, merge.getColumnQualifier(), merge.getTimestamp());
                BigtableAggregate.checkInput(merge.getInput(), true);
            }
            case MUTATION_NOT_SET -> throw BigtableErrors.invalidArgument("Mutation sets no mutation type");
        }
    }

    /**
     * An aggregate mutation names its column as a raw value and its cell by an explicit timestamp, both without
     * a {@code type}.
     */
    private static void checkAggregateCell(Table schema, Value qualifier, Value timestamp) {
        if (qualifier.getKindCase() != Value.KindCase.RAW_VALUE) {
            throw BigtableErrors.invalidArgument("Error in field 'column_qualifier' : must use `raw_value`");
        }
        if (qualifier.hasType()) {
            throw BigtableErrors.invalidArgument(
                    "Error in field 'column_qualifier' : `raw_value` cannot be used with `type`");
        }
        if (timestamp.getKindCase() != Value.KindCase.RAW_TIMESTAMP_MICROS) {
            throw BigtableErrors.invalidArgument("Error in field 'timestamp' : must use `raw_timestamp_micros`");
        }
        if (timestamp.hasType()) {
            throw BigtableErrors.invalidArgument(
                    "Error in field 'timestamp' : `raw_timestamp_micros` cannot be used with `type`");
        }
        if (timestamp.getRawTimestampMicros() == -1) {
            throw BigtableErrors.invalidArgument(
                    "Error in field 'timestamp' : server-assigned timestamps are not supported");
        }
        try {
            checkTimestamp(schema, timestamp.getRawTimestampMicros(), false);
        } catch (GcpException e) {
            throw BigtableErrors.invalidArgument("Error in field 'timestamp' : " + e.getMessage());
        }
    }

    private static void requireFamily(Table schema, String family) {
        if (!schema.containsColumnFamilies(family)) {
            throw BigtableErrors.unknownFamily(family);
        }
    }

    private static void checkTimestamp(Table schema, long micros, boolean serverTimeAllowed) {
        if (serverTimeAllowed && micros == -1) {
            return;
        }
        if (micros < 0) {
            throw BigtableErrors.invalidArgument("invalid timestamp " + micros);
        }
        if (schema.getGranularity() == Table.TimestampGranularity.MILLIS && micros % 1000 != 0) {
            throw BigtableErrors.invalidArgument("Timestamp granularity mismatch. Expected a multiple of 1000"
                    + " (millisecond granularity), but got " + micros + ".");
        }
    }

    private static long serverTimestamp(Table.TimestampGranularity granularity) {
        Instant now = Instant.now().truncatedTo(granularity == Table.TimestampGranularity.MICROS
                ? ChronoUnit.MICROS : ChronoUnit.MILLIS);
        return ChronoUnit.MICROS.between(Instant.EPOCH, now);
    }

    private static void checkMutationCount(int count) {
        if (count == 0) {
            throw BigtableErrors.invalidArgument("No mutations provided");
        }
        if (count > MAX_MUTATIONS) {
            throw tooManyMutations("", count);
        }
    }

    /** Bigtable's error for more than {@link #MAX_MUTATIONS} mutations; {@code branch} is "true ", "false " or "". */
    private static GcpException tooManyMutations(String branch, long count) {
        return BigtableErrors.invalidArgument("Too many " + branch + "mutations: " + count + " provided; limit "
                + MAX_MUTATIONS);
    }

    /** The table a data request reads or writes, and the authorized view it goes through, if any. */
    private record Target(String table, String viewName) {

        /** The view, or null for a request to the table itself. */
        BigtableAuthorizedView view(StoredTable stored) {
            return viewName == null ? null : BigtableAuthorizedViewService.dataView(stored, viewName);
        }
    }

    private static Target target(String tableName, String authorizedViewName, String materializedViewName) {
        if (!materializedViewName.isEmpty()) {
            throw BigtableErrors.unimplemented("Materialized views are not supported");
        }
        if (!authorizedViewName.isEmpty()) {
            if (!tableName.isEmpty()) {
                throw BigtableErrors.invalidArgument("Only one of table_name and authorized_view_name may be set");
            }
            return new Target(BigtableAuthorizedViewService.tableOf(authorizedViewName), authorizedViewName);
        }
        if (tableName.isEmpty()) {
            throw BigtableErrors.invalidArgument("table_name is required");
        }
        return new Target(BigtableTableService.requireTableName(tableName), null);
    }

    /**
     * The name a data request is authorized on: its authorized view, or else its table. IAM enforcement resolves it
     * as the RPC does, so every caller sees the same errors.
     */
    static String authorizedName(String tableName, String authorizedViewName, String materializedViewName) {
        Target target = target(tableName, authorizedViewName, materializedViewName);
        return target.viewName() == null ? target.table() : target.viewName();
    }

    private static SampleRowKeysResponse sample(String hexRowKey, long offset) {
        return SampleRowKeysResponse.newBuilder()
                .setRowKey(ByteString.copyFrom(HexFormat.of().parseHex(hexRowKey)))
                .setOffsetBytes(offset)
                .build();
    }
}
