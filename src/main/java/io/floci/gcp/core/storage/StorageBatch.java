package io.floci.gcp.core.storage;

import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Puts and deletes applied together by {@link StorageBackend#apply(StorageBatch)}. Deletes run first,
 * so a key in both ends up put.
 *
 * <p>Both halves are copied on construction, keep the caller's iteration order and hold no nulls.
 *
 * @param puts the entries to store
 * @param deletes the keys to remove
 * @param <K> the key type
 * @param <V> the value type
 */
public record StorageBatch<K, V>(Map<K, V> puts, Set<K> deletes) {

    public StorageBatch {
        Objects.requireNonNull(puts, "puts");
        Objects.requireNonNull(deletes, "deletes");
        puts = copyOf(puts);
        deletes = copyOf(deletes);
    }

    public static <K, V> StorageBatch<K, V> of(Map<K, V> puts, Collection<K> deletes) {
        return new StorageBatch<>(puts, copyOf(deletes));
    }

    public static <K, V> StorageBatch<K, V> puts(Map<K, V> puts) {
        return new StorageBatch<>(puts, Set.of());
    }

    public static <K, V> StorageBatch<K, V> deletes(Collection<K> deletes) {
        return of(Map.of(), deletes);
    }

    // Keeps the caller's iteration order, unlike Map.copyOf and Set.copyOf, whose order changes from one JVM run
    // to the next: a WAL writes a batch's records in this order, so its bytes stay the same for the same batch.
    private static <K, V> Map<K, V> copyOf(Map<K, V> source) {
        Map<K, V> copy = new LinkedHashMap<>();
        source.forEach((key, value) -> copy.put(Objects.requireNonNull(key, "put key"),
                Objects.requireNonNull(value, "put value")));
        return Collections.unmodifiableMap(copy);
    }

    private static <K> Set<K> copyOf(Collection<K> source) {
        Objects.requireNonNull(source, "deletes");
        Set<K> copy = new LinkedHashSet<>();
        source.forEach(key -> copy.add(Objects.requireNonNull(key, "delete key")));
        return Collections.unmodifiableSet(copy);
    }

    /** Whether the batch has neither puts nor deletes. */
    public boolean isEmpty() {
        return puts.isEmpty() && deletes.isEmpty();
    }
}
