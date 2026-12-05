package io.floci.gcp.core.storage;

import io.floci.core.storage.HybridStorage;
import io.floci.core.storage.InMemoryStorage;
import io.floci.core.storage.PersistentStorage;
import io.floci.core.storage.StorageBackend;
import io.floci.core.storage.StorageBatch;
import io.floci.core.storage.WalDialect;
import io.floci.core.storage.WalStorage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import tools.jackson.core.type.TypeReference;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Predicate;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** The {@link StorageBackend#apply(StorageBatch)} contract, run against every backend and the project decorator. */
class StorageBackendApplyContractTest {

    private static final TypeReference<Map<String, String>> STRING_MAP = new TypeReference<>() {};

    @TempDir
    Path tempDir;

    /** A backend under test; the project kinds wrap a persistent kind, so they reload too. */
    enum Kind {
        IN_MEMORY(false),
        HYBRID(true),
        PERSISTENT(true),
        WAL(true),
        PROJECT_AWARE_OVER_PERSISTENT(true),
        PROJECT_VIEW_OVER_WAL(true);

        final boolean persistent;

        Kind(boolean persistent) {
            this.persistent = persistent;
        }
    }

    /** The backend to call and the raw store under it, which owns the background thread. */
    private record Opened(StorageBackend<String, String> backend, StorageBackend<String, String> raw)
            implements AutoCloseable {
        @Override
        public void close() {
            if (raw instanceof HybridStorage<?, ?> hybrid) {
                hybrid.shutdown();
            } else if (raw instanceof WalStorage<?, ?> wal) {
                wal.shutdown();
            }
        }
    }

    private Opened open(Kind kind) {
        Path dir = tempDir.resolve(kind.name());
        StorageBackend<String, String> raw = switch (kind) {
            case IN_MEMORY -> new InMemoryStorage<>();
            case HYBRID -> new HybridStorage<>(dir.resolve("store.json"), STRING_MAP, 3_600_000);
            case PERSISTENT, PROJECT_AWARE_OVER_PERSISTENT -> new PersistentStorage<>(dir.resolve("store.json"), STRING_MAP);
            case WAL, PROJECT_VIEW_OVER_WAL ->
                    new WalStorage<>(dir.resolve("store.json"), dir.resolve("store.wal"), STRING_MAP, 3_600_000, WalDialect.PUT_DELETE);
        };
        raw.load();
        StorageBackend<String, String> backend = switch (kind) {
            case PROJECT_AWARE_OVER_PERSISTENT -> new ProjectAwareStorageBackend<>(raw, null, "demo-project");
            case PROJECT_VIEW_OVER_WAL -> new ProjectAwareStorageBackend<>(raw, null, "default-project")
                    .forProject("demo-project");
            default -> raw;
        };
        return new Opened(backend, raw);
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void putsAndDeletesTakeEffectTogether(Kind kind) {
        try (Opened opened = open(kind)) {
            StorageBackend<String, String> storage = opened.backend();
            storage.put("a", "1");
            storage.put("b", "2");

            storage.apply(StorageBatch.of(Map.of("a", "10", "c", "3"), List.of("b")));

            assertEquals(Set.of("a", "c"), storage.keys());
            assertEquals(Optional.of("10"), storage.get("a"));
            assertEquals(Optional.empty(), storage.get("b"));
            assertEquals(Optional.of("3"), storage.get("c"));
            assertEquals(List.of("10", "3"), sortedScan(storage, k -> true));
        }
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void readerSeesNoneOfABatchAppliedWhileItReads(Kind kind) throws Exception {
        try (Opened opened = open(kind); var executor = Executors.newFixedThreadPool(2)) {
            StorageBackend<String, String> storage = opened.backend();
            storage.put("a", "1");
            storage.put("b", "2");

            CountDownLatch reading = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            AtomicBoolean first = new AtomicBoolean();
            Future<List<String>> scan = executor.submit(() -> sortedScan(storage, k -> {
                if (first.compareAndSet(false, true)) {
                    reading.countDown();
                    await(release);
                }
                return true;
            }));
            assertTrue(reading.await(5, TimeUnit.SECONDS));

            // The batch completes while the scan is part way through the store.
            executor.submit(() -> storage.apply(StorageBatch.of(Map.of("c", "3"), List.of("b"))))
                    .get(5, TimeUnit.SECONDS);
            release.countDown();

            assertEquals(List.of("1", "2"), scan.get(5, TimeUnit.SECONDS));
            assertEquals(List.of("1", "3"), sortedScan(storage, k -> true));
        }
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void deletesRunBeforePuts(Kind kind) {
        try (Opened opened = open(kind)) {
            StorageBackend<String, String> storage = opened.backend();
            storage.put("existing", "old");

            storage.apply(StorageBatch.of(Map.of("existing", "new", "fresh", "v"), List.of("existing", "fresh")));

            assertEquals(Optional.of("new"), storage.get("existing"));
            assertEquals(Optional.of("v"), storage.get("fresh"));
        }
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void emptyBatchChangesNothing(Kind kind) throws IOException {
        try (Opened opened = open(kind)) {
            StorageBackend<String, String> storage = opened.backend();
            storage.put("a", "1");
            storage.checkpoint();
            Map<String, String> filesBefore = files(tempDir.resolve(kind.name()));

            storage.apply(StorageBatch.of(Map.of(), List.of()));

            assertEquals(Set.of("a"), storage.keys());
            assertEquals(filesBefore, files(tempDir.resolve(kind.name())));
        }
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void reloadSeesTheAppliedBatch(Kind kind) {
        assumeTrue(kind.persistent);
        try (Opened opened = open(kind)) {
            StorageBackend<String, String> storage = opened.backend();
            storage.put("a", "1");
            storage.put("b", "2");
            storage.apply(StorageBatch.of(Map.of("a", "10", "c", "3"), List.of("b")));
            if (kind == Kind.HYBRID) {
                // Hybrid writes in the background; checkpoint is its durable boundary.
                storage.checkpoint();
            }

            // Opened while the first store is still open: the WAL kinds replay the log, not a snapshot.
            try (Opened reloaded = open(kind)) {
                StorageBackend<String, String> restarted = reloaded.backend();
                assertEquals(Set.of("a", "c"), restarted.keys());
                assertEquals(Optional.of("10"), restarted.get("a"));
                assertEquals(Optional.of("3"), restarted.get("c"));
            }
        }
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void isEmptyFollowsTheKeys(Kind kind) {
        try (Opened opened = open(kind)) {
            StorageBackend<String, String> storage = opened.backend();
            assertTrue(storage.isEmpty());
            storage.apply(StorageBatch.puts(Map.of("a", "1")));
            assertFalse(storage.isEmpty());
            storage.apply(StorageBatch.deletes(List.of("a")));
            assertTrue(storage.isEmpty());
        }
    }

    @Test
    void projectDecoratorPrefixesBothHalvesAndDelegatesOneBatch() {
        RecordingStorage delegate = new RecordingStorage();
        ProjectAwareStorageBackend<String> backend = new ProjectAwareStorageBackend<>(delegate, null, "proj-a");

        backend.apply(StorageBatch.of(Map.of("topics/t1", "v"), List.of("topics/t0")));
        backend.forProject("proj-b").apply(StorageBatch.of(Map.of("topics/t2", "w"), List.of("topics/t3")));

        assertEquals(List.of(
                new StorageBatch<>(Map.of("proj-a/topics/t1", "v"), Set.of("proj-a/topics/t0")),
                new StorageBatch<>(Map.of("proj-b/topics/t2", "w"), Set.of("proj-b/topics/t3"))),
                delegate.applied);
    }

    @Test
    void projectDecoratorKeepsTheCallersOrderInBothHalves() {
        RecordingStorage delegate = new RecordingStorage();
        ProjectAwareStorageBackend<String> backend = new ProjectAwareStorageBackend<>(delegate, null, "proj-a");
        Map<String, String> puts = new LinkedHashMap<>();
        for (String key : List.of("k5", "k1", "k9", "k3", "k7")) {
            puts.put(key, "v");
        }

        backend.apply(StorageBatch.of(puts, List.of("d4", "d2", "d8", "d6")));
        backend.forProject("proj-b").apply(StorageBatch.of(puts, List.of("d4", "d2")));

        assertEquals(List.of("proj-a/k5", "proj-a/k1", "proj-a/k9", "proj-a/k3", "proj-a/k7"),
                List.copyOf(delegate.applied.get(0).puts().keySet()));
        assertEquals(List.of("proj-a/d4", "proj-a/d2", "proj-a/d8", "proj-a/d6"),
                List.copyOf(delegate.applied.get(0).deletes()));
        assertEquals(List.of("proj-b/k5", "proj-b/k1", "proj-b/k9", "proj-b/k3", "proj-b/k7"),
                List.copyOf(delegate.applied.get(1).puts().keySet()));
        assertEquals(List.of("proj-b/d4", "proj-b/d2"), List.copyOf(delegate.applied.get(1).deletes()));
    }

    @Test
    void projectDecoratorLeavesOtherProjectsAlone() {
        InMemoryStorage<String, String> delegate = new InMemoryStorage<>();
        ProjectAwareStorageBackend<String> backend = new ProjectAwareStorageBackend<>(delegate, null, "proj-a");
        delegate.put("proj-b/same", "other");

        backend.apply(StorageBatch.of(Map.of("new", "v"), List.of("same")));

        assertEquals(Optional.of("other"), delegate.get("proj-b/same"));
        assertEquals(Set.of("proj-a/new", "proj-b/same"), delegate.keys());
        assertEquals(Set.of("new"), backend.keys());
        assertTrue(backend.forProject("proj-c").isEmpty());
    }

    @Test
    void defaultApplyIsUnsupported() {
        StorageBackend<String, String> withoutBatches = new NoBatchStorage();
        assertThrows(UnsupportedOperationException.class,
                () -> withoutBatches.apply(StorageBatch.puts(Map.of("a", "1"))));
    }

    private static List<String> sortedScan(StorageBackend<String, String> storage, Predicate<String> filter) {
        return storage.scan(filter).stream().sorted().toList();
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(5, TimeUnit.SECONDS)) {
                throw new AssertionError("timed out waiting for the batch");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
    }

    /** Every file under the directory, by relative path, as hex. */
    private static Map<String, String> files(Path dir) throws IOException {
        Map<String, String> files = new TreeMap<>();
        if (!Files.exists(dir)) {
            return files;
        }
        try (Stream<Path> paths = Files.walk(dir)) {
            for (Path path : paths.filter(Files::isRegularFile).toList()) {
                files.put(dir.relativize(path).toString(), HexFormat.of().formatHex(Files.readAllBytes(path)));
            }
        }
        return files;
    }

    /** Records the batches it is given and stores nothing. */
    private static class RecordingStorage extends NoBatchStorage {
        final List<StorageBatch<String, String>> applied = new ArrayList<>();

        @Override public void apply(StorageBatch<String, String> batch) { applied.add(batch); }
    }

    /** Stores nothing and keeps the default {@link StorageBackend#apply}. */
    private static class NoBatchStorage implements StorageBackend<String, String> {
        @Override public void put(String key, String value) {}
        @Override public Optional<String> get(String key) { return Optional.empty(); }
        @Override public void delete(String key) {}
        @Override public List<String> scan(Predicate<String> keyFilter) { return new ArrayList<>(); }
        @Override public Set<String> keys() { return Set.of(); }
        @Override public void flush() {}
        @Override public void load() {}
        @Override public void clear() {}
    }
}
