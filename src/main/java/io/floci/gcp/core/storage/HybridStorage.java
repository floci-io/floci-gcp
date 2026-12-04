package io.floci.gcp.core.storage;

import io.floci.gcp.core.common.JacksonConfig;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.SerializationFeature;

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
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.Predicate;
import java.util.stream.Collectors;

/**
 * Hybrid storage: in-memory reads with async flush to disk.
 * Writes go to memory immediately, then flushed to disk periodically.
 *
 * <p>{@link #apply(StorageBatch)} builds a new map and swaps it in, so readers and the flusher see the
 * old map or the new one. Other writes share {@code swapLock} with each other, and a batch takes it
 * exclusively, so no write lands in a map that is being replaced. Reads take no lock.
 */
public class HybridStorage<K, V> implements StorageBackend<K, V> {

    private static final Logger LOG = Logger.getLogger(HybridStorage.class);

    private final ReentrantReadWriteLock swapLock = new ReentrantReadWriteLock();
    private volatile ConcurrentHashMap<K, V> store = new ConcurrentHashMap<>();
    private final Path filePath;
    private final ObjectMapper objectMapper;
    private final TypeReference<Map<K, V>> typeReference;
    private final ScheduledExecutorService scheduler;
    private final AtomicBoolean dirty = new AtomicBoolean(false);

    public HybridStorage(Path filePath, TypeReference<Map<K, V>> typeReference, long flushIntervalMs) {
        this.filePath = filePath;
        this.typeReference = typeReference;
        this.objectMapper = JacksonConfig.isoDateMapperBuilder().enable(SerializationFeature.INDENT_OUTPUT).build();

        this.scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "hybrid-storage-flush");
            t.setDaemon(true);
            return t;
        });
        this.scheduler.scheduleAtFixedRate(this::flushIfDirty, flushIntervalMs, flushIntervalMs, TimeUnit.MILLISECONDS);
    }

    @Override
    public void put(K key, V value) {
        mutate(() -> store.put(key, value));
        dirty.set(true);
    }

    @Override
    public Optional<V> get(K key) {
        return Optional.ofNullable(store.get(key));
    }

    @Override
    public void delete(K key) {
        mutate(() -> store.remove(key));
        dirty.set(true);
    }

    @Override
    public void apply(StorageBatch<K, V> batch) {
        if (batch.isEmpty()) {
            return;
        }
        swapLock.writeLock().lock();
        try {
            ConcurrentHashMap<K, V> candidate = new ConcurrentHashMap<>(store);
            candidate.keySet().removeAll(batch.deletes());
            candidate.putAll(batch.puts());
            store = candidate;
            dirty.set(true);
        } finally {
            swapLock.writeLock().unlock();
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
        persistToDisk();
    }

    @Override
    public void checkpoint() {
        persistToDiskChecked();
    }

    @Override
    public void load() {
        if (!Files.exists(filePath)) {
            LOG.debugv("No persistent file found at {0}, starting with empty store", filePath);
            return;
        }
        try {
            Map<K, V> data = objectMapper.readValue(filePath.toFile(), typeReference);
            mutate(() -> {
                store.clear();
                store.putAll(data);
            });
            LOG.infov("Loaded {0} entries from {1}", store.size(), filePath);
        } catch (JacksonException e) {
            LOG.errorv(e, "Failed to load data from {0}", filePath);
        }
    }

    @Override
    public void clear() {
        mutate(() -> store.clear());
        dirty.set(true);
    }

    public void shutdown() {
        stopScheduler();
        flush();
    }

    /**
     * Stops the background flusher without a final flush.
     *
     * @return whether the flusher has exited, so no flush can still be running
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

    private void flushIfDirty() {
        if (dirty.compareAndSet(true, false)) {
            persistToDisk();
        }
    }

    /** Changes the current map in place while no batch can swap it. */
    private void mutate(Runnable change) {
        swapLock.readLock().lock();
        try {
            change.run();
        } finally {
            swapLock.readLock().unlock();
        }
    }

    private synchronized void persistToDisk() {
        try {
            persistToDiskChecked();
        } catch (StorageException e) {
            LOG.errorv(e, "Failed to persist data to {0}", filePath);
            dirty.set(true);
        }
    }

    private synchronized void persistToDiskChecked() {
        try {
            Files.createDirectories(filePath.getParent());
            Path tempFile = filePath.resolveSibling(filePath.getFileName() + ".tmp");
            objectMapper.writeValue(tempFile.toFile(), store);
            Files.move(tempFile, filePath, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            LOG.debugv("Flushed {0} entries to {1}", store.size(), filePath);
        } catch (JacksonException | IOException e) {
            throw new StorageException("Failed to persist data to " + filePath, e);
        }
    }
}
