package io.floci.gcp.services.bigtable;

import com.google.protobuf.ByteString;
import io.floci.core.lifecycle.Resettable;
import io.floci.core.storage.StorageBackend;
import io.floci.core.storage.StorageBatch;
import io.floci.core.storage.StorageFactory;
import io.floci.gcp.services.bigtable.model.StoredTable;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.type.TypeReference;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.function.Function;

/**
 * The {@code bigtable-rows} store plus an ordered index per table.
 *
 * <p>Key: {@code {table name}#{incarnation}/{lowercase hex of the row key}}; lowercase hex keeps unsigned byte
 * order as string order. Value: the serialized row (see {@link BigtableRow}). The index of a table is a
 * {@link ConcurrentSkipListMap} holding the very key and value instances the store holds, so a row costs one
 * {@code byte[]} plus a few map nodes, whatever its cell count.
 *
 * <p>Callers hold the locks {@link BigtableLocks} describes. Every write goes to the store first and to the index
 * after, so a failed store write leaves the previous row visible.
 *
 * <p>Deleting or rewriting many rows (DropRowRange, a dropped family, a deleted table) writes row by row: floci-core
 * applies a batch to a copy of the whole store, which holds every table's rows. Like Bigtable's DropRowRange, such
 * an operation is not atomic; each caller keeps its crash ordering per row. A {@code persistent} store, which
 * rewrites its file on every write, still gets one batch. One store per table would avoid the copy too, but
 * floci-core cannot close a store yet, so every deleted table would keep its store and worker thread.
 */
@ApplicationScoped
public class BigtableRowStore implements Resettable {

    private static final Logger LOG = Logger.getLogger(BigtableRowStore.class);
    private static final HexFormat HEX = HexFormat.of();

    private final StorageBackend<String, byte[]> store;
    private final boolean batched;
    private final ConcurrentHashMap<String, ConcurrentSkipListMap<String, byte[]>> indexes =
            new ConcurrentHashMap<>();

    @Inject
    public BigtableRowStore(StorageFactory storageFactory) {
        this(storageFactory.createGlobal(BigtableService.STORAGE_SERVICE, "bigtable-rows.json",
                new TypeReference<Map<String, byte[]>>() {}),
                "persistent".equals(storageFactory.mode(BigtableService.STORAGE_SERVICE)));
    }

    BigtableRowStore(StorageBackend<String, byte[]> store) {
        this(store, false);
    }

    /** @param batched whether bulk changes go to the store as one batch instead of row by row */
    BigtableRowStore(StorageBackend<String, byte[]> store, boolean batched) {
        this.store = store;
        this.batched = batched;
    }

    static String prefix(StoredTable table) {
        return table.name() + "#" + table.incarnation() + "/";
    }

    static String hex(ByteString bytes) {
        return HEX.formatHex(bytes.toByteArray());
    }

    static String key(StoredTable table, ByteString rowKey) {
        return prefix(table) + hex(rowKey);
    }

    static ByteString rowKey(String key, int prefixLength) {
        return ByteString.copyFrom(HEX.parseHex(key, prefixLength, key.length()));
    }

    /** The table's rows by key, a live view. */
    NavigableMap<String, byte[]> rows(StoredTable table) {
        NavigableMap<String, byte[]> index = indexes.get(prefix(table));
        return index != null ? index : Collections.emptyNavigableMap();
    }

    byte[] get(StoredTable table, String key) {
        return rows(table).get(key);
    }

    /** Writes the row, or deletes it when {@code row} is null. */
    void write(StoredTable table, String key, byte[] row) {
        if (row == null) {
            store.delete(key);
            ConcurrentSkipListMap<String, byte[]> index = indexes.get(prefix(table));
            if (index != null) {
                index.remove(key);
            }
            return;
        }
        store.put(key, row);
        indexes.computeIfAbsent(prefix(table), p -> new ConcurrentSkipListMap<>()).put(key, row);
    }

    /** Deletes the rows whose key starts with {@code rowKeyPrefix}; an empty prefix deletes every row. */
    void deleteRows(StoredTable table, ByteString rowKeyPrefix) {
        ConcurrentSkipListMap<String, byte[]> index = indexes.get(prefix(table));
        if (index == null) {
            return;
        }
        String from = prefix(table) + hex(rowKeyPrefix);
        // 'g' sorts after every hex digit, so this ends right after the last key with the prefix.
        NavigableMap<String, byte[]> range = index.subMap(from, true, from + "g", false);
        if (batched) {
            Set<String> keys = Set.copyOf(range.keySet());
            store.deleteAllAtomically(keys);
            keys.forEach(index::remove);
            return;
        }
        for (String key : range.keySet()) {
            store.delete(key);
            index.remove(key);
        }
    }

    /** Deletes every row of a table that no longer exists. */
    void dropTable(StoredTable table) {
        deleteRows(table, ByteString.EMPTY);
        indexes.remove(prefix(table));
    }

    /**
     * Rewrites every row of the table through {@code rewrite}, which answers the new row, null to delete it, or
     * the same instance to keep it.
     */
    void rewriteRows(StoredTable table, Function<byte[], byte[]> rewrite) {
        ConcurrentSkipListMap<String, byte[]> index = indexes.get(prefix(table));
        if (index == null) {
            return;
        }
        if (!batched) {
            index.forEach((key, row) -> {
                byte[] rewritten = rewrite.apply(row);
                if (rewritten != row) {
                    write(table, key, rewritten);
                }
            });
            return;
        }
        Map<String, byte[]> puts = new HashMap<>();
        List<String> deletes = new ArrayList<>();
        index.forEach((key, row) -> {
            byte[] rewritten = rewrite.apply(row);
            if (rewritten == null) {
                deletes.add(key);
            } else if (rewritten != row) {
                puts.put(key, rewritten);
            }
        });
        StorageBatch<String, byte[]> batch = StorageBatch.of(puts, deletes);
        if (batch.isEmpty()) {
            return;
        }
        store.apply(batch);
        index.putAll(puts);
        deletes.forEach(index::remove);
    }

    /** Writes the store's file now, so every change so far survives a crash (see {@code StorageBackend#checkpoint}). */
    void checkpoint() {
        store.checkpoint();
    }

    /**
     * Rebuilds the indexes from the store and deletes the rows of tables that no longer exist, which a crash
     * between deleting a table and its rows can leave behind.
     *
     * @param livePrefixes the {@link #prefix} of every existing table
     */
    synchronized void rebuild(Set<String> livePrefixes) {
        Map<String, ConcurrentSkipListMap<String, byte[]>> rebuilt = new HashMap<>();
        Set<String> orphans = new HashSet<>();
        for (String key : store.keys()) {
            // The last '#': a project or instance ID may contain one, the table ID and incarnation cannot.
            int slash = key.indexOf('/', key.lastIndexOf('#') + 1);
            String prefix = slash < 0 ? "" : key.substring(0, slash + 1);
            if (!livePrefixes.contains(prefix)) {
                orphans.add(key);
                continue;
            }
            store.get(key).ifPresent(row -> rebuilt.computeIfAbsent(prefix, p -> new ConcurrentSkipListMap<>())
                    .put(key, row));
        }
        if (!orphans.isEmpty()) {
            LOG.infof("Deleting %d Bigtable rows of deleted tables", orphans.size());
            store.deleteAllAtomically(orphans);
        }
        indexes.clear();
        indexes.putAll(rebuilt);
    }

    @Override
    public void clear() {
        indexes.clear();
    }
}
