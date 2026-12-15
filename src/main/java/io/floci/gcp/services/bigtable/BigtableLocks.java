package io.floci.gcp.services.bigtable;

import jakarta.enterprise.context.ApplicationScoped;

import java.util.concurrent.locks.ReadWriteLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * Striped Bigtable locks. Table metadata changes and bulk row changes (create, update, delete, column-family
 * changes, DropRowRange) hold the table's write lock. A row mutation holds the table's read lock, then the row's
 * monitor. Reads take neither: each row is one immutable value.
 */
@ApplicationScoped
public class BigtableLocks {

    private static final int TABLE_STRIPES = 64;
    private static final int ROW_STRIPES = 1024;

    private final ReadWriteLock[] tables = new ReadWriteLock[TABLE_STRIPES];
    private final Object[] rows = new Object[ROW_STRIPES];

    public BigtableLocks() {
        for (int i = 0; i < TABLE_STRIPES; i++) {
            tables[i] = new ReentrantReadWriteLock();
        }
        for (int i = 0; i < ROW_STRIPES; i++) {
            rows[i] = new Object();
        }
    }

    ReadWriteLock table(String tableName) {
        return tables[Math.floorMod(tableName.hashCode(), TABLE_STRIPES)];
    }

    /** The monitor of a row, by its row-store key. */
    Object row(String rowStoreKey) {
        return rows[Math.floorMod(rowStoreKey.hashCode(), ROW_STRIPES)];
    }
}
