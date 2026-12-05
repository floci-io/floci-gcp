package io.floci.gcp.core.storage;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.Predicate;

/**
 * Thread-safe in-memory storage backed by ConcurrentHashMap.
 * No persistence — data is lost on shutdown unless explicitly flushed.
 *
 * <p>{@link #apply(StorageBatch)} builds a new map and swaps it in, so readers see the old map or the
 * new one. Other writes share {@code swapLock} with each other, and a batch takes it exclusively,
 * so no write lands in a map that is being replaced. Reads take no lock.
 */
public class InMemoryStorage<K, V> implements StorageBackend<K, V> {

    private final ReentrantReadWriteLock swapLock = new ReentrantReadWriteLock();
    private volatile ConcurrentHashMap<K, V> store = new ConcurrentHashMap<>();

    @Override
    public void put(K key, V value) {
        swapLock.readLock().lock();
        try {
            store.put(key, value);
        } finally {
            swapLock.readLock().unlock();
        }
    }

    @Override
    public Optional<V> get(K key) {
        return Optional.ofNullable(store.get(key));
    }

    @Override
    public void delete(K key) {
        swapLock.readLock().lock();
        try {
            store.remove(key);
        } finally {
            swapLock.readLock().unlock();
        }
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
        } finally {
            swapLock.writeLock().unlock();
        }
    }

    @Override
    public List<V> scan(Predicate<K> keyFilter) {
        List<V> result = new ArrayList<>();
        store.forEach((k, v) -> {
            if (keyFilter.test(k)) {
                result.add(v);
            }
        });
        return result;
    }

    @Override
    public Set<K> keys() {
        return Collections.unmodifiableSet(store.keySet());
    }

    @Override
    public void flush() {
        // No-op for in-memory storage
    }

    @Override
    public void load() {
        // No-op for in-memory storage
    }

    @Override
    public void clear() {
        swapLock.readLock().lock();
        try {
            store.clear();
        } finally {
            swapLock.readLock().unlock();
        }
    }
}
