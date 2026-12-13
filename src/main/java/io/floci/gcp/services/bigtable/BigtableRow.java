package io.floci.gcp.services.bigtable;

import com.google.bigtable.admin.v2.GcRule;
import com.google.bigtable.v2.Cell;
import com.google.bigtable.v2.Column;
import com.google.bigtable.v2.Family;
import com.google.bigtable.v2.Row;
import com.google.protobuf.ByteString;
import com.google.protobuf.CodedInputStream;
import com.google.protobuf.UnsafeByteOperations;

import java.io.IOException;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Iterator;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * A row, decoded for one mutation and encoded again right after. Stored rows are serialized
 * {@code google.bigtable.v2.Row} protos without the key: families by name, columns by qualifier (unsigned bytes),
 * cells newest first. That is also the order ReadRows sends.
 */
final class BigtableRow {

    private final TreeMap<String, TreeMap<ByteString, TreeMap<Long, ByteString>>> families = new TreeMap<>();

    static BigtableRow decode(byte[] stored) {
        BigtableRow row = new BigtableRow();
        if (stored == null) {
            return row;
        }
        for (Family family : parse(stored).getFamiliesList()) {
            for (Column column : family.getColumnsList()) {
                for (Cell cell : column.getCellsList()) {
                    row.setCell(family.getName(), column.getQualifier(), cell.getTimestampMicros(), cell.getValue());
                }
            }
        }
        return row;
    }

    /**
     * The stored row, parsed without copying: qualifiers and values are slices of {@code stored}, which the store
     * never changes once written.
     */
    static Row parse(byte[] stored) {
        try {
            CodedInputStream input = UnsafeByteOperations.unsafeWrap(stored).newCodedInput();
            input.enableAliasing(true);
            return Row.parseFrom(input);
        } catch (IOException e) {
            throw new IllegalStateException("Stored Bigtable row is not a valid Row", e);
        }
    }

    /** The serialized row, or null when it has no cells left. */
    byte[] encode() {
        if (families.isEmpty()) {
            return null;
        }
        Row.Builder row = Row.newBuilder();
        families.forEach((name, columns) -> {
            Family.Builder family = row.addFamiliesBuilder().setName(name);
            columns.forEach((qualifier, cells) -> {
                Column.Builder column = family.addColumnsBuilder().setQualifier(qualifier);
                cells.forEach((timestamp, value) -> column.addCells(Cell.newBuilder()
                        .setTimestampMicros(timestamp).setValue(value)));
            });
        });
        return row.build().toByteArray();
    }

    void setCell(String family, ByteString qualifier, long timestampMicros, ByteString value) {
        families.computeIfAbsent(family, f -> new TreeMap<>(ByteString.unsignedLexicographicalComparator()))
                .computeIfAbsent(qualifier, q -> new TreeMap<>(Comparator.reverseOrder()))
                .put(timestampMicros, value);
    }

    /** Deletes the column's cells with {@code start <= timestamp < end}; an {@code end} of 0 means no end. */
    void deleteCells(String family, ByteString qualifier, long startMicros, long endMicros) {
        TreeMap<ByteString, TreeMap<Long, ByteString>> columns = families.get(family);
        if (columns == null) {
            return;
        }
        TreeMap<Long, ByteString> cells = columns.get(qualifier);
        if (cells == null) {
            return;
        }
        cells.keySet().removeIf(ts -> ts >= startMicros && (endMicros == 0 || ts < endMicros));
        if (cells.isEmpty()) {
            columns.remove(qualifier);
            if (columns.isEmpty()) {
                families.remove(family);
            }
        }
    }

    /** The value of the column's cell at {@code timestampMicros}, or null. */
    ByteString cell(String family, ByteString qualifier, long timestampMicros) {
        TreeMap<ByteString, TreeMap<Long, ByteString>> columns = families.get(family);
        TreeMap<Long, ByteString> cells = columns == null ? null : columns.get(qualifier);
        return cells == null ? null : cells.get(timestampMicros);
    }

    /** The column's newest cell as timestamp and value, or null. */
    Map.Entry<Long, ByteString> latestCell(String family, ByteString qualifier) {
        TreeMap<ByteString, TreeMap<Long, ByteString>> columns = families.get(family);
        TreeMap<Long, ByteString> cells = columns == null ? null : columns.get(qualifier);
        return cells == null ? null : cells.firstEntry();
    }

    /** Whether the row had a cell in any of the families. */
    boolean deleteFamilies(Set<String> names) {
        return families.keySet().removeAll(names);
    }

    /** Deletes the cells the families' GC rules select; whether it deleted any. */
    boolean collectGarbage(Map<String, GcRule> rules, long nowMicros) {
        boolean deleted = false;
        Iterator<Map.Entry<String, TreeMap<ByteString, TreeMap<Long, ByteString>>>> families =
                this.families.entrySet().iterator();
        while (families.hasNext()) {
            Map.Entry<String, TreeMap<ByteString, TreeMap<Long, ByteString>>> family = families.next();
            GcRule rule = rules.get(family.getKey());
            if (rule == null) {
                continue;
            }
            Iterator<TreeMap<Long, ByteString>> columns = family.getValue().values().iterator();
            while (columns.hasNext()) {
                TreeMap<Long, ByteString> cells = columns.next();
                Long[] timestamps = cells.keySet().toArray(new Long[0]);
                boolean[] garbage = BigtableGc.garbage(rule,
                        Arrays.stream(timestamps).mapToLong(Long::longValue).toArray(), nowMicros);
                for (int i = 0; i < garbage.length; i++) {
                    if (garbage[i]) {
                        cells.remove(timestamps[i]);
                        deleted = true;
                    }
                }
                if (cells.isEmpty()) {
                    columns.remove();
                }
            }
            if (family.getValue().isEmpty()) {
                families.remove();
            }
        }
        return deleted;
    }

    void deleteFamily(String family) {
        families.remove(family);
    }

    void clear() {
        families.clear();
    }
}
