package io.floci.gcp.services.bigtable;

import com.google.bigtable.v2.Cell;
import com.google.bigtable.v2.Column;
import com.google.bigtable.v2.Family;
import com.google.bigtable.v2.ReadRowsResponse;
import com.google.bigtable.v2.ReadRowsResponse.CellChunk;
import com.google.bigtable.v2.Row;
import com.google.protobuf.ByteString;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Reassembles ReadRows chunks into rows, checking the rules the Java client's {@code StateMachine} enforces, so a
 * test fails on any stream a real client would reject.
 */
final class ReadRowsAssembler {

    private ReadRowsAssembler() {
    }

    static List<Row> rows(List<ReadRowsResponse> responses, boolean reversed) {
        List<Row> rows = new ArrayList<>();
        Row.Builder row = null;
        ByteString lastKey = null;
        String family = null;
        ByteString qualifier = null;
        Cell.Builder cell = null;
        long valueSize = 0;
        for (ReadRowsResponse response : responses) {
            for (CellChunk chunk : response.getChunksList()) {
                assertFalse(chunk.getResetRow(), "floci never resets a row");
                if (cell != null) {
                    assertFalse(chunk.hasFamilyName(), "continuation chunk names a family");
                    assertFalse(chunk.hasQualifier(), "continuation chunk names a qualifier");
                    assertEquals(0, chunk.getTimestampMicros(), "continuation chunk has a timestamp");
                    assertEquals(0, chunk.getLabelsCount(), "continuation chunk has labels");
                    assertTrue(chunk.getRowKey().isEmpty(), "continuation chunk names a row key");
                    if (chunk.getValueSize() != 0) {
                        assertEquals(valueSize, chunk.getValueSize(), "value_size changed inside a cell");
                        assertFalse(chunk.getCommitRow(), "commit inside a split cell");
                    }
                    cell.setValue(cell.getValue().concat(chunk.getValue()));
                } else {
                    if (row == null) {
                        assertFalse(chunk.getRowKey().isEmpty(), "new row without a key");
                        assertTrue(chunk.hasFamilyName(), "new row without a family");
                        assertTrue(chunk.hasQualifier(), "new row without a qualifier");
                        if (lastKey != null) {
                            assertAfter(chunk.getRowKey(), lastKey, reversed, "row keys out of order");
                        }
                        row = Row.newBuilder().setKey(chunk.getRowKey());
                    } else if (!chunk.getRowKey().isEmpty()) {
                        assertEquals(row.getKey(), chunk.getRowKey(), "row key changed inside a row");
                    }
                    if (chunk.hasFamilyName()) {
                        assertTrue(chunk.hasQualifier(), "new family without a qualifier");
                        family = chunk.getFamilyName().getValue();
                    }
                    if (chunk.hasQualifier()) {
                        qualifier = chunk.getQualifier().getValue();
                    }
                    cell = Cell.newBuilder().setTimestampMicros(chunk.getTimestampMicros()).setValue(chunk.getValue())
                            .addAllLabels(chunk.getLabelsList());
                    valueSize = chunk.getValueSize();
                    if (valueSize > 0) {
                        assertFalse(chunk.getCommitRow(), "commit with value_size set");
                        assertFalse(chunk.getValue().isEmpty(), "value_size without data");
                    }
                }
                if (chunk.getValueSize() != 0) {
                    continue;
                }
                if (valueSize > 0) {
                    assertEquals(valueSize, cell.getValue().size(), "split cell size mismatch");
                }
                add(row, family, qualifier, cell.build());
                cell = null;
                valueSize = 0;
                if (chunk.getCommitRow()) {
                    rows.add(row.build());
                    lastKey = row.getKey();
                    row = null;
                }
            }
            if (!response.getLastScannedRowKey().isEmpty()) {
                assertEquals(null, row, "last scanned row key inside a row");
                if (lastKey != null) {
                    assertAfter(response.getLastScannedRowKey(), lastKey, reversed,
                            "last scanned row key out of order");
                }
                lastKey = response.getLastScannedRowKey();
            }
        }
        assertEquals(null, row, "stream ended inside a row");
        return rows;
    }

    private static void assertAfter(ByteString key, ByteString previous, boolean reversed, String message) {
        int cmp = ByteString.unsignedLexicographicalComparator().compare(key, previous);
        assertTrue(reversed ? cmp < 0 : cmp > 0, message);
    }

    private static void add(Row.Builder row, String family, ByteString qualifier, Cell cell) {
        if (row.getFamiliesCount() == 0 || !row.getFamilies(row.getFamiliesCount() - 1).getName().equals(family)) {
            row.addFamilies(Family.newBuilder().setName(family));
        }
        Family.Builder lastFamily = row.getFamiliesBuilder(row.getFamiliesCount() - 1);
        if (lastFamily.getColumnsCount() == 0
                || !lastFamily.getColumns(lastFamily.getColumnsCount() - 1).getQualifier().equals(qualifier)) {
            lastFamily.addColumns(Column.newBuilder().setQualifier(qualifier));
        }
        lastFamily.getColumnsBuilder(lastFamily.getColumnsCount() - 1).addCells(cell);
    }
}
