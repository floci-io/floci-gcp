package io.floci.gcp.services.pubsub;

import io.floci.core.json.CoreJackson;
import io.floci.gcp.services.pubsub.model.StoredSubscription;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.Arrays;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

class StoredSubscriptionTest {

    @Test
    void copyKeepsEveryField() {
        StoredSubscription subscription = new StoredSubscription(
                "projects/p1/subscriptions/sub1", "projects/p1/topics/topic1", 20);
        subscription.setCreationId("c1");
        subscription.setTopicCreationId("t1");
        subscription.setLabels(Map.of("env", "a"));
        subscription.setFilter("attributes:x");
        subscription.setPushEndpoint("https://example.com/push");
        subscription.setPushOidcServiceAccountEmail("push@p1.iam.gserviceaccount.com");
        subscription.setPushOidcAudience("audience");
        subscription.setPushEndpointVersion("v1beta1");
        subscription.setPushWrapper(Map.of("noWrapper", Map.of("writeMetadata", true)));
        subscription.setRetainAckedMessages(true);
        subscription.setMessageRetentionDuration("600s");
        subscription.setBigQueryConfig(Map.of("table", "p1.d1.t1"));
        subscription.setCloudStorageConfig(Map.of("bucket", "events"));
        subscription.setExpirationPolicy(Map.of("ttl", "86400s"));
        subscription.setRetryPolicy(Map.of("minimumBackoff", "10s"));
        subscription.setDeadLetterTopic("projects/p1/topics/dead");
        subscription.setMaxDeliveryAttempts(5);
        subscription.setEnableMessageOrdering(true);
        subscription.setEnableExactlyOnceDelivery(true);
        subscription.setDetached(true);
        ObjectMapper mapper = CoreJackson.jsonMapper();
        JsonNode original = mapper.valueToTree(subscription);

        assertEquals(original, mapper.<JsonNode>valueToTree(subscription.copy()));
        // A new field has to be set above, or this test would not notice that a copy loses it.
        JsonNode unset = mapper.valueToTree(new StoredSubscription());
        Arrays.stream(StoredSubscription.class.getDeclaredFields())
                .filter(field -> !Modifier.isStatic(field.getModifiers()))
                .map(Field::getName)
                .forEach(field -> assertNotEquals(unset.path(field), original.path(field), field));
    }
}
