package io.floci.gcp.services.bigtable;

import com.google.bigtable.v2.RowRange;
import com.google.bigtable.v2.RowSet;
import com.google.protobuf.ByteString;
import io.floci.gcp.services.bigtable.BigtableRowSet.Interval;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentSkipListMap;

import static org.junit.jupiter.api.Assertions.*;

class BigtableRowSetTest {

    private static final String PREFIX = "t/";

    @Test
    void rowsReadsTheIndexOnlyAsFarAsTheCallerGets() {
        ConcurrentSkipListMap<String, byte[]> index = index("a", "b");
        Iterator<Map.Entry<String, byte[]>> rows = BigtableRowSet.rows(index, PREFIX, List.of(Interval.ALL), false);

        assertEquals(PREFIX + hex("a"), rows.next().getKey());
        // A row written after the read started, ahead of it: a buffered read would have missed it.
        index.put(PREFIX + hex("c"), new byte[0]);

        assertEquals(List.of("b", "c"), keys(rows));
    }

    @Test
    void rowsWalksTheIntervalsInOrderOrReversed() {
        ConcurrentSkipListMap<String, byte[]> index = index("a", "b", "c", "d", "e");
        List<Interval> intervals = BigtableRowSet.plan(RowSet.newBuilder()
                .addRowKeys(ByteString.copyFromUtf8("a"))
                .addRowRanges(RowRange.newBuilder().setStartKeyOpen(ByteString.copyFromUtf8("b"))
                        .setEndKeyClosed(ByteString.copyFromUtf8("d")))
                .build());

        assertEquals(List.of("a", "c", "d"), keys(BigtableRowSet.rows(index, PREFIX, intervals, false)));
        assertEquals(List.of("d", "c", "a"), keys(BigtableRowSet.rows(index, PREFIX, intervals, true)));
    }

    @Test
    void emptyKeyBoundsAreUnbounded() {
        ConcurrentSkipListMap<String, byte[]> index = index("a", "b");
        List<Interval> intervals = BigtableRowSet.plan(RowSet.newBuilder()
                .addRowRanges(RowRange.newBuilder().setStartKeyOpen(ByteString.EMPTY)
                        .setEndKeyClosed(ByteString.EMPTY))
                .build());

        assertEquals(List.of("a", "b"), keys(BigtableRowSet.rows(index, PREFIX, intervals, false)));
    }

    @Test
    void intersectKeepsAPointKeyOnAnOpenOrClosedBoundary() {
        Interval closed = new Interval(hex("b"), true, hex("d"), false);
        Interval point = new Interval(hex("b"), true, hex("b"), true);
        Interval end = new Interval(hex("d"), true, hex("d"), true);

        assertEquals(List.of(point), BigtableRowSet.intersect(List.of(closed), List.of(point)));
        assertEquals(List.of(), BigtableRowSet.intersect(List.of(closed), List.of(end)));
    }

    private static ConcurrentSkipListMap<String, byte[]> index(String... keys) {
        ConcurrentSkipListMap<String, byte[]> index = new ConcurrentSkipListMap<>();
        for (String key : keys) {
            index.put(PREFIX + hex(key), new byte[0]);
        }
        return index;
    }

    private static List<String> keys(Iterator<Map.Entry<String, byte[]>> rows) {
        List<String> keys = new ArrayList<>();
        rows.forEachRemaining(row -> keys.add(
                BigtableRowStore.rowKey(row.getKey(), PREFIX.length()).toStringUtf8()));
        return keys;
    }

    private static String hex(String key) {
        return BigtableRowStore.hex(ByteString.copyFromUtf8(key));
    }
}
