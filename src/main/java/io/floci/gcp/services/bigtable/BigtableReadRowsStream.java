package io.floci.gcp.services.bigtable;

import com.google.bigtable.v2.Cell;
import com.google.bigtable.v2.Column;
import com.google.bigtable.v2.Family;
import com.google.bigtable.v2.FullReadStatsView;
import com.google.bigtable.v2.ReadIterationStats;
import com.google.bigtable.v2.ReadRowsResponse;
import com.google.bigtable.v2.ReadRowsResponse.CellChunk;
import com.google.bigtable.v2.RequestStats;
import com.google.bigtable.v2.Row;
import com.google.protobuf.ByteString;
import com.google.protobuf.BytesValue;
import com.google.protobuf.StringValue;
import io.floci.gcp.core.common.GcpGrpcController;
import io.grpc.stub.ServerCallStreamObserver;

import java.util.ArrayDeque;
import java.util.Iterator;
import java.util.Map;

/**
 * Streams rows as ReadRows cell chunks while the client is ready, so a slow reader never makes the server buffer
 * the table. Rows come from a live index view: each row is read as one immutable value.
 *
 * <p>Chunks follow the protocol the clients check: a row's first chunk names the key, a new family also names its
 * first qualifier, family and qualifier are left out while they stay the same, values larger than
 * {@link #MAX_CHUNK_VALUE_BYTES} are split with {@code value_size} on every chunk but the last, and the row's last
 * chunk commits it.
 */
final class BigtableReadRowsStream implements Runnable {

    static final int MAX_CHUNK_VALUE_BYTES = 1 << 20;
    private static final int MAX_RESPONSE_BYTES = 1 << 20;

    private final ServerCallStreamObserver<ReadRowsResponse> observer;
    private final Iterator<Map.Entry<String, byte[]>> rows;
    private final int prefixLength;
    private final long rowsLimit;
    private final boolean requestStats;
    private final ArrayDeque<CellChunk> pending = new ArrayDeque<>();

    private long rowsReturned;
    private long cellsReturned;
    private boolean done;

    /**
     * @param rows the rows to send, keyed by row-store key
     * @param prefixLength the length of the row-store key prefix in front of the hex row key
     * @param rowsLimit the most rows to send; 0 for no limit
     */
    BigtableReadRowsStream(ServerCallStreamObserver<ReadRowsResponse> observer,
            Iterator<Map.Entry<String, byte[]>> rows, int prefixLength, long rowsLimit, boolean requestStats) {
        this.observer = observer;
        this.rows = rows;
        this.prefixLength = prefixLength;
        this.rowsLimit = rowsLimit;
        this.requestStats = requestStats;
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

    synchronized void cancel() {
        done = true;
    }

    private void finish() {
        done = true;
        if (requestStats) {
            observer.onNext(ReadRowsResponse.newBuilder().setRequestStats(RequestStats.newBuilder()
                    .setFullReadStatsView(FullReadStatsView.newBuilder().setReadIterationStats(
                            ReadIterationStats.newBuilder()
                                    .setRowsSeenCount(rowsReturned).setRowsReturnedCount(rowsReturned)
                                    .setCellsSeenCount(cellsReturned).setCellsReturnedCount(cellsReturned))))
                    .build());
        }
        observer.onCompleted();
    }

    /**
     * The next response, or null when every row is sent. It holds whole rows up to about {@link #MAX_RESPONSE_BYTES},
     * and a larger row alone: the Python client takes the first chunk of every response as the start of a row.
     */
    private ReadRowsResponse nextResponse() {
        ReadRowsResponse.Builder response = ReadRowsResponse.newBuilder();
        int size = 0;
        while (size < MAX_RESPONSE_BYTES || !pending.isEmpty()) {
            if (pending.isEmpty() && !queueNextRow()) {
                break;
            }
            CellChunk chunk = pending.poll();
            response.addChunks(chunk);
            size += chunk.getSerializedSize();
        }
        return response.getChunksCount() == 0 ? null : response.build();
    }

    private boolean queueNextRow() {
        if ((rowsLimit > 0 && rowsReturned >= rowsLimit) || !rows.hasNext()) {
            return false;
        }
        Map.Entry<String, byte[]> entry = rows.next();
        ByteString rowKey = BigtableRowStore.rowKey(entry.getKey(), prefixLength);
        Row row = BigtableRow.parse(entry.getValue());
        boolean firstCell = true;
        for (Family family : row.getFamiliesList()) {
            boolean newFamily = true;
            for (Column column : family.getColumnsList()) {
                boolean newQualifier = true;
                for (Cell cell : column.getCellsList()) {
                    CellChunk.Builder chunk = CellChunk.newBuilder().setTimestampMicros(cell.getTimestampMicros())
                            .addAllLabels(cell.getLabelsList());
                    if (firstCell) {
                        chunk.setRowKey(rowKey);
                    }
                    if (newFamily) {
                        chunk.setFamilyName(StringValue.of(family.getName()));
                    }
                    if (newQualifier) {
                        chunk.setQualifier(BytesValue.of(column.getQualifier()));
                    }
                    queueCell(chunk, cell.getValue());
                    firstCell = false;
                    newFamily = false;
                    newQualifier = false;
                    cellsReturned++;
                }
            }
        }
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
