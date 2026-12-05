package io.floci.gcp.core.storage;

import io.floci.gcp.core.common.JacksonConfig;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.SerializationFeature;
import tools.jackson.databind.cfg.DateTimeFeature;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.Predicate;
import java.util.stream.Collectors;

/**
 * Write-Ahead Log storage: in-memory reads with append-only binary WAL for durability.
 * Periodic compaction writes a full snapshot and truncates the WAL.
 * On startup: load snapshot, then replay WAL entries after snapshot.
 *
 * Binary WAL entry format:
 *   PUT:    [0x01] [4-byte key length] [key bytes] [4-byte value length] [value bytes]
 *   DELETE: [0x02] [4-byte key length] [key bytes]
 *
 * Key and value bytes are serialized via Jackson CBOR (compact binary format).
 * Snapshot files use indented JSON for debuggability.
 *
 * There is no batch record: {@link #apply(StorageBatch)} writes one record per entry.
 */
public class WalStorage<K, V> implements StorageBackend<K, V> {

    private static final Logger LOG = Logger.getLogger(WalStorage.class);

    static final byte OP_PUT = 0x01;
    static final byte OP_DELETE = 0x02;

    private volatile ConcurrentHashMap<K, V> store = new ConcurrentHashMap<>();
    private final Path snapshotPath;
    private final Path walPath;
    private final ObjectMapper snapshotMapper;
    private final ObjectMapper walMapper;
    private final TypeReference<Map<K, V>> typeReference;
    private final ReentrantReadWriteLock compactionLock = new ReentrantReadWriteLock();
    private final ScheduledExecutorService scheduler;
    private volatile DataOutputStream walWriter;

    public WalStorage(Path snapshotPath, Path walPath, TypeReference<Map<K, V>> typeReference,
                      long compactionIntervalMs) {
        this.snapshotPath = snapshotPath;
        this.walPath = walPath;
        this.typeReference = typeReference;

        this.snapshotMapper = JacksonConfig.isoDateMapperBuilder().enable(SerializationFeature.INDENT_OUTPUT).build();

        this.walMapper = JacksonConfig.cborMapperBuilder().disable(DateTimeFeature.WRITE_DATES_AS_TIMESTAMPS).build();

        this.scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "wal-storage-compaction");
            t.setDaemon(true);
            return t;
        });
        this.scheduler.scheduleAtFixedRate(this::compact, compactionIntervalMs, compactionIntervalMs,
                TimeUnit.MILLISECONDS);
    }

    @Override
    public void put(K key, V value) {
        compactionLock.readLock().lock();
        try {
            store.put(key, value);
            appendPut(key, value);
        } finally {
            compactionLock.readLock().unlock();
        }
    }

    @Override
    public Optional<V> get(K key) {
        return Optional.ofNullable(store.get(key));
    }

    @Override
    public void delete(K key) {
        compactionLock.readLock().lock();
        try {
            store.remove(key);
            appendDelete(key);
        } finally {
            compactionLock.readLock().unlock();
        }
    }

    /**
     * Applies the batch under the write lock: the map with the batch applied is swapped in at once, so
     * readers see all of it or none of it, then one DELETE record per deleted key and one PUT record per
     * put are appended, deletes first. The records are the same bytes {@link #delete} and {@link #put}
     * write. The log has no batch record, so a crash while they are written can leave part of the batch
     * on disk, and a reload then sees that part.
     */
    @Override
    public void apply(StorageBatch<K, V> batch) {
        if (batch.isEmpty()) {
            return;
        }
        compactionLock.writeLock().lock();
        try {
            ConcurrentHashMap<K, V> candidate = new ConcurrentHashMap<>(store);
            candidate.keySet().removeAll(batch.deletes());
            candidate.putAll(batch.puts());
            store = candidate;
            batch.deletes().forEach(this::appendDelete);
            batch.puts().forEach(this::appendPut);
        } finally {
            compactionLock.writeLock().unlock();
        }
    }

    @Override
    public List<V> scan(Predicate<K> keyFilter) {
        return store.entrySet().stream()
                .filter(e -> keyFilter.test(e.getKey()))
                .map(Map.Entry::getValue)
                .collect(Collectors.toCollection(ArrayList::new));
    }

    @Override
    public Set<K> keys() {
        return Collections.unmodifiableSet(store.keySet());
    }

    @Override
    public void flush() {
        compact();
    }

    @Override
    public void checkpoint() {
        compactChecked();
    }

    @Override
    public void load() {
        if (Files.exists(snapshotPath)) {
            try {
                Map<K, V> data = snapshotMapper.readValue(snapshotPath.toFile(), typeReference);
                store.clear();
                store.putAll(data);
                LOG.infov("Loaded {0} entries from snapshot {1}", store.size(), snapshotPath);
            } catch (JacksonException e) {
                LOG.errorv(e, "Failed to load snapshot from {0}", snapshotPath);
            }
        }

        if (Files.exists(walPath)) {
            int replayed = replayWal();
            LOG.infov("Replayed {0} WAL entries from {1}", replayed, walPath);
        }

        openWalWriter();
    }

    @Override
    public void clear() {
        compactionLock.writeLock().lock();
        try {
            store.clear();
            closeWalWriter();
            try {
                Files.deleteIfExists(walPath);
                Files.deleteIfExists(snapshotPath);
            } catch (IOException e) {
                LOG.errorv(e, "Failed to delete WAL/snapshot files");
            }
            openWalWriter();
        } finally {
            compactionLock.writeLock().unlock();
        }
    }

    public void shutdown() {
        stopScheduler();
        compact();
        closeWalWriter();
    }

    /**
     * Stops the background compactor without a final compaction.
     *
     * @return whether the compactor has exited, so no compaction can still be running
     */
    boolean stopScheduler() {
        scheduler.shutdown();
        try {
            if (!scheduler.awaitTermination(5, TimeUnit.SECONDS)) {
                scheduler.shutdownNow();
                scheduler.awaitTermination(5, TimeUnit.SECONDS);
            }
        } catch (InterruptedException e) {
            scheduler.shutdownNow();
            Thread.currentThread().interrupt();
        }
        return scheduler.isTerminated();
    }

    boolean isSchedulerTerminated() {
        return scheduler.isTerminated();
    }

    private void compact() {
        try {
            compactChecked();
        } catch (StorageException e) {
            LOG.errorv(e, "Failed to compact WAL storage");
        }
    }

    private void compactChecked() {
        compactionLock.writeLock().lock();
        try {
            Files.createDirectories(snapshotPath.getParent());
            Path tempFile = snapshotPath.resolveSibling(snapshotPath.getFileName() + ".tmp");
            snapshotMapper.writeValue(tempFile.toFile(), store);
            Files.move(tempFile, snapshotPath, StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE);

            closeWalWriter();
            Files.deleteIfExists(walPath);
            openWalWriter();

            LOG.debugv("Compacted {0} entries to snapshot, WAL truncated", store.size());
        } catch (JacksonException | IOException e) {
            throw new StorageException("Failed to compact WAL storage", e);
        } finally {
            compactionLock.writeLock().unlock();
        }
    }

    private void appendPut(K key, V value) {
        DataOutputStream out = walWriter;
        if (out == null) return;
        try {
            byte[] keyBytes = walMapper.writeValueAsBytes(key);
            byte[] valueBytes = walMapper.writeValueAsBytes(value);
            synchronized (out) {
                out.writeByte(OP_PUT);
                out.writeInt(keyBytes.length);
                out.write(keyBytes);
                out.writeInt(valueBytes.length);
                out.write(valueBytes);
                out.flush();
            }
        } catch (JacksonException | IOException e) {
            LOG.errorv(e, "Failed to append PUT WAL entry");
        }
    }

    private void appendDelete(K key) {
        DataOutputStream out = walWriter;
        if (out == null) return;
        try {
            byte[] keyBytes = walMapper.writeValueAsBytes(key);
            synchronized (out) {
                out.writeByte(OP_DELETE);
                out.writeInt(keyBytes.length);
                out.write(keyBytes);
                out.flush();
            }
        } catch (JacksonException | IOException e) {
            LOG.errorv(e, "Failed to append DELETE WAL entry");
        }
    }

    @SuppressWarnings("unchecked")
    private int replayWal() {
        int replayed = 0;
        try (DataInputStream in = new DataInputStream(
                new BufferedInputStream(Files.newInputStream(walPath)))) {
            while (true) {
                int op;
                try {
                    op = in.readByte();
                } catch (EOFException e) {
                    break;
                }

                int keyLen = in.readInt();
                byte[] keyBytes = in.readNBytes(keyLen);
                if (keyBytes.length < keyLen) break; // truncated entry

                if (op == OP_PUT) {
                    int valueLen = in.readInt();
                    byte[] valueBytes = in.readNBytes(valueLen);
                    if (valueBytes.length < valueLen) break; // truncated entry

                    K key = (K) walMapper.readValue(keyBytes, Object.class);
                    V value = walMapper.readValue(valueBytes,
                            walMapper.constructType(typeReference.getType()).getContentType());
                    store.put(key, value);
                    replayed++;
                } else if (op == OP_DELETE) {
                    K key = (K) walMapper.readValue(keyBytes, Object.class);
                    store.remove(key);
                    replayed++;
                } else {
                    LOG.errorv("Unknown WAL op byte: {0}, stopping replay", op);
                    break;
                }
            }
        } catch (JacksonException | IOException e) {
            LOG.errorv(e, "Failed to replay WAL from {0} (replayed {1} entries before error)",
                    walPath, replayed);
        }
        return replayed;
    }

    private void openWalWriter() {
        try {
            Files.createDirectories(walPath.getParent());
            walWriter = new DataOutputStream(
                    new BufferedOutputStream(Files.newOutputStream(walPath,
                            java.nio.file.StandardOpenOption.CREATE,
                            java.nio.file.StandardOpenOption.APPEND)));
        } catch (IOException e) {
            LOG.errorv(e, "Failed to open WAL writer at {0}", walPath);
        }
    }

    private void closeWalWriter() {
        if (walWriter != null) {
            try {
                walWriter.close();
            } catch (IOException e) {
                LOG.errorv(e, "Failed to close WAL writer");
            }
            walWriter = null;
        }
    }
}
