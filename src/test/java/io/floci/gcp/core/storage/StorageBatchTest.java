package io.floci.gcp.core.storage;

import io.floci.core.storage.StorageBatch;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class StorageBatchTest {

    @Test
    void ofCopiesBothHalves() {
        Map<String, String> puts = new HashMap<>(Map.of("a", "1"));
        List<String> deletes = new ArrayList<>(List.of("b", "b"));

        StorageBatch<String, String> batch = StorageBatch.of(puts, deletes);
        puts.put("c", "3");
        deletes.add("d");

        assertEquals(Map.of("a", "1"), batch.puts());
        assertEquals(Set.of("b"), batch.deletes());
        assertThrows(UnsupportedOperationException.class, () -> batch.puts().put("e", "5"));
        assertThrows(UnsupportedOperationException.class, () -> batch.deletes().add("e"));
    }

    @Test
    void keepsTheCallersIterationOrder() {
        Map<String, String> puts = new LinkedHashMap<>();
        for (String key : List.of("k5", "k1", "k9", "k3", "k7")) {
            puts.put(key, "v");
        }
        List<String> deletes = List.of("d4", "d2", "d8", "d6");

        StorageBatch<String, String> batch = StorageBatch.of(puts, deletes);

        assertEquals(List.of("k5", "k1", "k9", "k3", "k7"), List.copyOf(batch.puts().keySet()));
        assertEquals(deletes, List.copyOf(batch.deletes()));
    }

    @Test
    void putsAndDeletesFactoriesFillOneHalf() {
        StorageBatch<String, String> puts = StorageBatch.puts(Map.of("a", "1"));
        assertEquals(Map.of("a", "1"), puts.puts());
        assertTrue(puts.deletes().isEmpty());

        StorageBatch<String, String> deletes = StorageBatch.deletes(List.of("a"));
        assertTrue(deletes.puts().isEmpty());
        assertEquals(Set.of("a"), deletes.deletes());
    }

    @Test
    void isEmptyOnlyWithNeitherPutsNorDeletes() {
        assertTrue(StorageBatch.of(Map.of(), List.of()).isEmpty());
        assertFalse(StorageBatch.puts(Map.of("a", "1")).isEmpty());
        assertFalse(StorageBatch.deletes(List.of("a")).isEmpty());
    }

    @Test
    void rejectsNulls() {
        assertThrows(NullPointerException.class, () -> new StorageBatch<String, String>(null, Set.of()));
        assertThrows(NullPointerException.class, () -> new StorageBatch<String, String>(Map.of(), null));
        assertThrows(NullPointerException.class, () -> StorageBatch.of(Map.of(), null));
        Map<String, String> nullValue = new HashMap<>();
        nullValue.put("a", null);
        assertThrows(NullPointerException.class, () -> StorageBatch.puts(nullValue));
        List<String> nullKey = new ArrayList<>();
        nullKey.add(null);
        assertThrows(NullPointerException.class, () -> StorageBatch.deletes(nullKey));
    }
}
