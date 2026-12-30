package io.floci.gcp.services.bigtable;

import com.google.bigtable.v2.FullReadStatsView;
import com.google.bigtable.v2.ReadIterationStats;
import com.google.bigtable.v2.ReadRowsResponse;
import com.google.bigtable.v2.ReadRowsResponse.CellChunk;
import com.google.bigtable.v2.RequestStats;
import com.google.protobuf.ByteString;
import com.google.protobuf.CodedOutputStream;
import com.google.protobuf.BytesValue;
import com.google.protobuf.StringValue;
import io.floci.gcp.core.common.GcpGrpcController;
import io.floci.gcp.services.bigtable.BigtableFilter.FilterCell;
import io.grpc.stub.ServerCallStreamObserver;

import java.util.ArrayDeque;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

/**
 * Streams rows as ReadRows cell chunks while the client is ready, so a slow reader never makes the server buffer
 * the table. Rows come from a live index view: each row is read as one immutable value.
 *
 * <p>Chunks follow the protocol the clients check: a row's first chunk names the key, a new family also names its
 * first qualifier, family and qualifier are left out while they stay the same, values larger than
 * {@link #MAX_CHUNK_VALUE_BYTES} are split with {@code value_size} on every chunk but the last, and the row's last
 * chunk commits it.
 *
 * <p>A row the filter leaves without cells is not sent. When the client accepts {@code last_scanned_row_key}, a
 * response that carries only that key tells it how far the scan got past such rows: after a run of them that ends
 * the stream, and every {@link #SCANNED_ROWS_PER_REPORT} of them.
 *
 * <p>A row whose cells, as the read returns them, pass Bigtable's 256 MiB row read limit fails the read, with or
 * without a filter.
 */
final class BigtableReadRowsStream implements Runnable {

    static final int MAX_CHUNK_VALUE_BYTES = 1 << 20;
    /**
     * Bigtable sends a response once its chunks take 64 KiB, each counted as serialized in the response. A read that
     * fails on a row past the read limit loses the rows of the response being filled, so this decides which earlier
     * rows still reach the client.
     */
    static final int MAX_RESPONSE_BYTES = 1 << 16;
    static final int SCANNED_ROWS_PER_REPORT = 1000;

    private final ServerCallStreamObserver<ReadRowsResponse> observer;
    private final String read;
    private final Iterator<Map.Entry<String, byte[]>> rows;
    private final int prefixLength;
    private final long rowsLimit;
    private final boolean requestStats;
    private final BigtableAuthorizedView view;
    private final BigtableFilter filter;
    private final boolean reportLastScanned;
    private final ArrayDeque<CellChunk> pending = new ArrayDeque<>();

    private long rowsSeen;
    private long rowsReturned;
    private long cellsSeen;
    private long cellsReturned;
    private ByteString lastScanned;
    private int scannedSinceReport;
    private int rowsWithoutChunks;
    private long rowsRead;
    private volatile boolean done;

    /**
     * @param read what the read limit's error says is read, such as {@code table 'projects/p/instances/i/tables/t'}
     * @param rows the rows to send, keyed by row-store key
     * @param prefixLength the length of the row-store key prefix in front of the hex row key
     * @param rowsLimit the most rows to send; 0 for no limit
     * @param view the authorized view the read goes through, whose cells alone the filter sees; null for none
     * @param filter the row filter; null passes every cell
     * @param reportLastScanned whether the client accepts {@code last_scanned_row_key} responses
     */
    BigtableReadRowsStream(ServerCallStreamObserver<ReadRowsResponse> observer, String read,
            Iterator<Map.Entry<String, byte[]>> rows, int prefixLength, long rowsLimit, boolean requestStats,
            BigtableAuthorizedView view, BigtableFilter filter, boolean reportLastScanned) {
        this.observer = observer;
        this.read = read;
        this.rows = rows;
        this.prefixLength = prefixLength;
        this.rowsLimit = rowsLimit;
        this.requestStats = requestStats;
        this.view = view;
        this.filter = filter;
        this.reportLastScanned = reportLastScanned;
    }

    /** Sends while the client is ready; runs again on every ready signal. */
    @Override
    public synchronized void run() {
        if (done) {
            return;
        }
        try {
            while (observer.isReady()) {
                if (observer.isCancelled()) {
                    done = true;
                    return;
                }
                ReadRowsResponse response = nextResponse();
                if (done) {
                    return;
                }
                if (response == null) {
                    finish();
                    return;
                }
                observer.onNext(response);
            }
        } catch (RuntimeException e) {
            done = true;
            GcpGrpcController.grpcError(observer, e);
        }
    }

    /** Stops the stream; called on the event loop, so it never waits for a running scan. */
    void cancel() {
        done = true;
    }

    private void finish() {
        done = true;
        if (requestStats) {
            observer.onNext(ReadRowsResponse.newBuilder().setRequestStats(RequestStats.newBuilder()
                    .setFullReadStatsView(FullReadStatsView.newBuilder().setReadIterationStats(
                            ReadIterationStats.newBuilder()
                                    .setRowsSeenCount(rowsSeen).setRowsReturnedCount(rowsReturned)
                                    .setCellsSeenCount(cellsSeen).setCellsReturnedCount(cellsReturned))))
                    .build());
        }
        observer.onCompleted();
    }

    /**
     * The next response, or null when every row is sent or the call was cancelled while rows were scanned.
     * It holds whole rows up to about {@link #MAX_RESPONSE_BYTES}, a larger row alone, or only a last scanned row key.
     * Rows found before a run of {@link #SCANNED_ROWS_PER_REPORT} rows the view or the filter drops go out without
     * waiting for its end.
     * A row never spans two responses: the Python client takes the first chunk of every response as the start of a row.
     */
    private ReadRowsResponse nextResponse() {
        ReadRowsResponse.Builder response = ReadRowsResponse.newBuilder();
        int size = 0;
        while (size < MAX_RESPONSE_BYTES || !pending.isEmpty()) {
            if (pending.isEmpty() && rowsWithoutChunks >= SCANNED_ROWS_PER_REPORT) {
                if (response.getChunksCount() > 0) {
                    break;
                }
                if (reportLastScanned && lastScanned != null && scannedSinceReport >= SCANNED_ROWS_PER_REPORT) {
                    return lastScannedResponse();
                }
            }
            if (pending.isEmpty()) {
                if (!queueNextRow()) {
                    break;
                }
                if (rowsRead % SCANNED_ROWS_PER_REPORT == 0 && (done || observer.isCancelled())) {
                    // A long scan must not outlive a cancelled call, however few rows the view and the filter keep.
                    done = true;
                    return null;
                }
                continue;
            }
            CellChunk chunk = pending.poll();
            response.addChunks(chunk);
            size += CodedOutputStream.computeMessageSize(ReadRowsResponse.CHUNKS_FIELD_NUMBER, chunk);
        }
        if (response.getChunksCount() > 0) {
            return response.build();
        }
        return reportLastScanned && lastScanned != null ? lastScannedResponse() : null;
    }

    private ReadRowsResponse lastScannedResponse() {
        ReadRowsResponse response = ReadRowsResponse.newBuilder().setLastScannedRowKey(lastScanned).build();
        lastScanned = null;
        scannedSinceReport = 0;
        return response;
    }

    /** Reads the next row and queues its chunks, if the filter leaves any; false when no row is left. */
    private boolean queueNextRow() {
        if ((rowsLimit > 0 && rowsReturned >= rowsLimit) || !rows.hasNext()) {
            return false;
        }
        Map.Entry<String, byte[]> entry = rows.next();
        rowsRead++;
        ByteString rowKey = BigtableRowStore.rowKey(entry.getKey(), prefixLength);
        List<FilterCell> cells = BigtableFilter.cells(BigtableRow.parse(entry.getValue()));
        if (view != null) {
            cells = view.visible(cells);
            if (cells.isEmpty()) {
                // Through the view the row does not exist: it is neither counted nor reported as scanned.
                rowsWithoutChunks++;
                return true;
            }
        }
        rowsSeen++;
        // Cells seen are the stored cells; an Interleave that outputs a cell twice counts it twice as returned only,
        // so Bigtable can report more cells returned than seen.
        cellsSeen += cells.size();
        if (filter != null) {
            cells = filter.apply(rowKey, cells);
        }
        if (cells.isEmpty()) {
            lastScanned = rowKey;
            scannedSinceReport++;
            rowsWithoutChunks++;
            return true;
        }
        long bytes = BigtableFilter.outputBytes(cells);
        if (bytes > BigtableFilter.MAX_ROW_OUTPUT_BYTES) {
            throw BigtableErrors.rowTooLarge(read, rowKey, bytes);
        }
        lastScanned = null;
        scannedSinceReport = 0;
        rowsWithoutChunks = 0;
        FilterCell previous = null;
        for (FilterCell cell : cells) {
            CellChunk.Builder chunk = CellChunk.newBuilder().setTimestampMicros(cell.timestamp())
                    .addAllLabels(cell.labels());
            boolean newFamily = previous == null || !previous.family().equals(cell.family());
            if (previous == null) {
                chunk.setRowKey(rowKey);
            }
            if (newFamily) {
                chunk.setFamilyName(StringValue.of(cell.family()));
            }
            if (newFamily || !previous.qualifier().equals(cell.qualifier())) {
                chunk.setQualifier(BytesValue.of(cell.qualifier()));
            }
            queueCell(chunk, cell.value());
            previous = cell;
        }
        cellsReturned += cells.size();
        CellChunk last = pending.removeLast();
        pending.addLast(last.toBuilder().setCommitRow(true).build());
        rowsReturned++;
        return true;
    }

    private void queueCell(CellChunk.Builder first, ByteString value) {
        if (value.size() <= MAX_CHUNK_VALUE_BYTES) {
            pending.addLast(first.setValue(value).build());
            return;
        }
        pending.addLast(first.setValue(value.substring(0, MAX_CHUNK_VALUE_BYTES)).setValueSize(value.size()).build());
        for (int offset = MAX_CHUNK_VALUE_BYTES; offset < value.size(); offset += MAX_CHUNK_VALUE_BYTES) {
            int end = Math.min(offset + MAX_CHUNK_VALUE_BYTES, value.size());
            CellChunk.Builder next = CellChunk.newBuilder().setValue(value.substring(offset, end));
            if (end < value.size()) {
                next.setValueSize(value.size());
            }
            pending.addLast(next.build());
        }
    }
}
