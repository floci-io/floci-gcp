package io.floci.gcp.services.bigtable;

import com.google.bigtable.v2.Row;
import com.google.protobuf.ByteString;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class BigtableRowTest {

    @Test
    void parseSharesTheStoredBytesInsteadOfCopyingValues() {
        BigtableRow row = new BigtableRow();
        row.setCell("cf", ByteString.copyFromUtf8("q"), 1000, ByteString.copyFromUtf8("value"));
        byte[] stored = row.encode();

        Row parsed = BigtableRow.parse(stored);
        // The store never changes a stored row; changing it here shows the value is a view of it.
        stored[stored.length - 1] = 'X';

        assertEquals("valuX", parsed.getFamilies(0).getColumns(0).getCells(0).getValue().toStringUtf8());
    }
}
