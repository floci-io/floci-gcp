package io.floci.gcp.services.bigtable;

import com.google.bigtable.v2.RowRange;
import com.google.bigtable.v2.RowSet;
import com.google.protobuf.ByteString;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.NoSuchElementException;

/**
 * A {@link RowSet} as sorted, disjoint intervals of hex row keys (see {@link BigtableRowStore}), so every row is
 * read once, in key order, whatever overlaps the request has.
 */
final class BigtableRowSet {

    /** Bounds are hex row keys; a null bound is unbounded. */
    record Interval(String start, boolean startInclusive, String end, boolean endInclusive) {

        static final Interval ALL = new Interval(null, true, null, true);

        boolean isEmpty() {
            if (start == null || end == null) {
                return false;
            }
            int cmp = start.compareTo(end);
            return cmp > 0 || (cmp == 0 && !(startInclusive && endInclusive));
        }

        /** The table's rows in this interval; {@code index} holds one table's keys, each {@code prefix} + hex. */
        NavigableMap<String, byte[]> view(NavigableMap<String, byte[]> index, String prefix) {
            NavigableMap<String, byte[]> view = index;
            if (start != null) {
                view = view.tailMap(prefix + start, startInclusive);
            }
            if (end != null) {
                view = view.headMap(prefix + end, endInclusive);
            }
            return view;
        }
    }

    private BigtableRowSet() {
    }

    /** The intervals of {@code rows}; a row set without keys and ranges means the whole table. */
    static List<Interval> plan(RowSet rows) {
        if (rows.getRowKeysCount() == 0 && rows.getRowRangesCount() == 0) {
            return List.of(Interval.ALL);
        }
        List<Interval> intervals = new ArrayList<>();
        for (ByteString key : rows.getRowKeysList()) {
            String hex = BigtableRowStore.hex(key);
            intervals.add(new Interval(hex, true, hex, true));
        }
        for (int i = 0; i < rows.getRowRangesCount(); i++) {
            Interval interval = interval(rows.getRowRanges(i), i);
            if (!interval.isEmpty()) {
                intervals.add(interval);
            }
        }
        return merge(intervals);
    }

    /** The interval of a range; a start after the end is INVALID_ARGUMENT, equal open bounds are empty. */
    static Interval interval(RowRange range, int element) {
        String start = switch (range.getStartKeyCase()) {
            case START_KEY_CLOSED -> BigtableRowStore.hex(range.getStartKeyClosed());
            case START_KEY_OPEN -> BigtableRowStore.hex(range.getStartKeyOpen());
            case STARTKEY_NOT_SET -> null;
        };
        String end = switch (range.getEndKeyCase()) {
            case END_KEY_CLOSED -> BigtableRowStore.hex(range.getEndKeyClosed());
            case END_KEY_OPEN -> BigtableRowStore.hex(range.getEndKeyOpen());
            case ENDKEY_NOT_SET -> null;
        };
        // An empty key bound means unbounded.
        if (start != null && start.isEmpty()) {
            start = null;
        }
        if (end != null && end.isEmpty()) {
            end = null;
        }
        boolean startInclusive = range.getStartKeyCase() != RowRange.StartKeyCase.START_KEY_OPEN;
        boolean endInclusive = range.getEndKeyCase() != RowRange.EndKeyCase.END_KEY_OPEN;
        if (start != null && end != null && start.compareTo(end) > 0) {
            throw BigtableErrors.invalidArgument("Error in element #" + element + ": "
                    + startName(range) + " must be less than " + endName(range));
        }
        return new Interval(start, startInclusive, end, endInclusive);
    }

    /**
     * The rows in the intervals, in key order or reversed. Lazy: each row is read from the index when it is reached,
     * so a read that stops early never walks the rest of the table.
     */
    static Iterator<Map.Entry<String, byte[]>> rows(NavigableMap<String, byte[]> index, String prefix,
            List<Interval> intervals, boolean reversed) {
        Iterator<Interval> ordered = (reversed ? intervals.reversed() : intervals).iterator();
        return new Iterator<>() {
            private Iterator<Map.Entry<String, byte[]>> current = Collections.emptyIterator();

            @Override
            public boolean hasNext() {
                while (!current.hasNext() && ordered.hasNext()) {
                    NavigableMap<String, byte[]> view = ordered.next().view(index, prefix);
                    current = (reversed ? view.descendingMap() : view).entrySet().iterator();
                }
                return current.hasNext();
            }

            @Override
            public Map.Entry<String, byte[]> next() {
                if (!hasNext()) {
                    throw new NoSuchElementException();
                }
                return current.next();
            }
        };
    }

    /**
     * The keys in both lists of intervals, as merged intervals. Both lists are merged first, so one pass over them in
     * order finds every overlap: of two intervals, the one that ends first overlaps nothing after the other.
     */
    static List<Interval> intersect(List<Interval> left, List<Interval> right) {
        List<Interval> lefts = merge(left);
        List<Interval> rights = merge(right);
        List<Interval> both = new ArrayList<>();
        int i = 0;
        int j = 0;
        while (i < lefts.size() && j < rights.size()) {
            Interval a = lefts.get(i);
            Interval b = rights.get(j);
            Interval start = laterStart(a, b);
            Interval end = earlierEnd(a, b);
            Interval overlap = new Interval(start.start(), start.startInclusive(), end.end(), end.endInclusive());
            if (!overlap.isEmpty()) {
                both.add(overlap);
            }
            if (end == a) {
                i++;
            } else {
                j++;
            }
        }
        return merge(both);
    }

    /** Sorts and merges overlapping or adjoining intervals. */
    static List<Interval> merge(List<Interval> intervals) {
        intervals = new ArrayList<>(intervals);
        intervals.sort(Comparator.comparing(Interval::start, Comparator.nullsFirst(Comparator.naturalOrder()))
                .thenComparing(interval -> !interval.startInclusive()));
        List<Interval> merged = new ArrayList<>();
        for (Interval next : intervals) {
            if (merged.isEmpty()) {
                merged.add(next);
                continue;
            }
            Interval last = merged.getLast();
            if (!touches(last, next)) {
                merged.add(next);
                continue;
            }
            merged.set(merged.size() - 1, new Interval(last.start(), last.startInclusive(),
                    laterEnd(last, next).end(), laterEnd(last, next).endInclusive()));
        }
        return merged;
    }

    /** Whether {@code next}, which starts no earlier than {@code last}, overlaps or adjoins it. */
    private static boolean touches(Interval last, Interval next) {
        if (last.end() == null || next.start() == null) {
            return true;
        }
        int cmp = next.start().compareTo(last.end());
        return cmp < 0 || (cmp == 0 && (last.endInclusive() || next.startInclusive()));
    }

    private static Interval laterStart(Interval a, Interval b) {
        if (a.start() == null) {
            return b;
        }
        if (b.start() == null) {
            return a;
        }
        int cmp = a.start().compareTo(b.start());
        if (cmp != 0) {
            return cmp > 0 ? a : b;
        }
        return a.startInclusive() ? b : a;
    }

    private static Interval earlierEnd(Interval a, Interval b) {
        if (a.end() == null) {
            return b;
        }
        if (b.end() == null) {
            return a;
        }
        int cmp = a.end().compareTo(b.end());
        if (cmp != 0) {
            return cmp < 0 ? a : b;
        }
        return a.endInclusive() ? b : a;
    }

    private static Interval laterEnd(Interval a, Interval b) {
        if (a.end() == null) {
            return a;
        }
        if (b.end() == null) {
            return b;
        }
        int cmp = a.end().compareTo(b.end());
        if (cmp != 0) {
            return cmp > 0 ? a : b;
        }
        return a.endInclusive() ? a : b;
    }

    private static String startName(RowRange range) {
        return range.getStartKeyCase() == RowRange.StartKeyCase.START_KEY_OPEN ? "start_key_open" : "start_key_closed";
    }

    private static String endName(RowRange range) {
        return range.getEndKeyCase() == RowRange.EndKeyCase.END_KEY_OPEN ? "end_key_open" : "end_key_closed";
    }
}
