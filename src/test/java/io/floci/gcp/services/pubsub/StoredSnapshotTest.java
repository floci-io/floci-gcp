package io.floci.gcp.services.pubsub;

import io.floci.core.json.CoreJackson;
import io.floci.gcp.services.pubsub.model.StoredSnapshot;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.Arrays;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

class StoredSnapshotTest {

    @Test
    void copyKeepsEveryField() {
        StoredSnapshot snapshot = new StoredSnapshot(
                "projects/p1/snapshots/snap1", "projects/p1/topics/topic1", "2026-01-08T00:00:00Z");
        snapshot.setTopicCreationId("t1");
        snapshot.setLabels(Map.of("env", "a"));
        ObjectMapper mapper = CoreJackson.jsonMapper();
        JsonNode original = mapper.valueToTree(snapshot);

        assertEquals(original, mapper.<JsonNode>valueToTree(snapshot.copy()));
        // A new field has to be set above, or this test would not notice that a copy loses it.
        JsonNode unset = mapper.valueToTree(new StoredSnapshot());
        Arrays.stream(StoredSnapshot.class.getDeclaredFields())
                .filter(field -> !Modifier.isStatic(field.getModifiers()))
                .map(Field::getName)
                .forEach(field -> assertNotEquals(unset.path(field), original.path(field), field));
    }
}
