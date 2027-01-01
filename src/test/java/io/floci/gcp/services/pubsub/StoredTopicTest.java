package io.floci.gcp.services.pubsub;

import io.floci.core.json.CoreJackson;
import io.floci.gcp.services.pubsub.model.StoredSchemaSettings;
import io.floci.gcp.services.pubsub.model.StoredTopic;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

class StoredTopicTest {

    @Test
    void copyKeepsEveryField() {
        StoredTopic topic = new StoredTopic("projects/p1/topics/topic1");
        topic.setCreationId("c1");
        topic.setLabels(Map.of("env", "a"));
        topic.setMessageRetentionDuration("600s");
        topic.setMessageStoragePolicy(Map.of("allowedPersistenceRegions", List.of("us-central1")));
        StoredSchemaSettings settings = new StoredSchemaSettings();
        settings.setSchema("projects/p1/schemas/schema1");
        topic.setSchemaSettings(settings);
        topic.setKmsKeyName("projects/p1/locations/us-central1/keyRings/r/cryptoKeys/k");
        ObjectMapper mapper = CoreJackson.jsonMapper();
        JsonNode original = mapper.valueToTree(topic);

        assertEquals(original, mapper.<JsonNode>valueToTree(topic.copy()));
        // A new field has to be set above, or this test would not notice that a copy loses it.
        JsonNode unset = mapper.valueToTree(new StoredTopic());
        Arrays.stream(StoredTopic.class.getDeclaredFields())
                .filter(field -> !Modifier.isStatic(field.getModifiers()))
                .map(Field::getName)
                .forEach(field -> assertNotEquals(unset.path(field), original.path(field), field));
    }
}
