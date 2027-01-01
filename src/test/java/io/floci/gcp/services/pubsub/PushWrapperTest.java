package io.floci.gcp.services.pubsub;

import com.google.pubsub.v1.PushConfig;
import io.floci.core.json.CoreJackson;
import io.floci.gcp.core.common.GcpException;
import io.floci.gcp.services.pubsub.model.StoredSubscription;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class PushWrapperTest {

    private static final Map<String, Object> WRAPPED = Map.of("pubsubWrapper", Map.of());
    private static final Map<String, Object> UNWRAPPED = Map.of("noWrapper", Map.of());
    private static final Map<String, Object> WITH_METADATA = Map.of("noWrapper", Map.of("writeMetadata", true));

    private static Map<String, Object> wrapper(String name) {
        return switch (name) {
            case "wrapped" -> WRAPPED;
            case "unwrapped" -> UNWRAPPED;
            case "metadata" -> WITH_METADATA;
            default -> null;
        };
    }

    // Answers of Pub/Sub.
    @ParameterizedTest
    @CsvSource({
            "none,      pubsub_wrapper,                      wrapped,   wrapped",
            "metadata,  pubsub_wrapper,                      wrapped,   wrapped",
            "metadata,  pubsub_wrapper,                      none,      metadata",
            "metadata,  no_wrapper,                          none,      none",
            "unwrapped, no_wrapper,                          metadata,  metadata",
            "metadata,  pubsub_wrapper;no_wrapper,           unwrapped, unwrapped",
            "metadata,  no_wrapper.write_metadata,           none,      unwrapped",
            "metadata,  no_wrapper.write_metadata,           unwrapped, unwrapped",
            "wrapped,   no_wrapper.write_metadata,           none,      unwrapped",
            "wrapped,   no_wrapper.write_metadata,           metadata,  metadata",
            "none,      no_wrapper.write_metadata,           none,      unwrapped",
            "metadata,  push_endpoint,                       none,      metadata"})
    void maskOfAWrapperSetsOrClearsThatWrapper(String stored, String paths, String requested, String expected) {
        List<String> protoPaths = Arrays.stream(paths.split(";")).map(path -> "push_config." + path).toList();

        assertEquals(wrapper(expected), PushWrapper.updated(protoPaths, wrapper(stored), wrapper(requested)));
    }

    @Test
    void updateMayNotLeaveANewWrapperWithoutAPushEndpoint() {
        assertRefused("Cannot set push wrapper without an existing push endpoint or setting a push endpoint.",
                WITH_METADATA, null, null);
        assertRefused("Cannot set push wrapper without an existing push endpoint or setting a push endpoint.",
                WRAPPED, "", subscription(null, WITH_METADATA));
        assertRefused("Cannot set push wrapper without an existing push endpoint or setting a push endpoint.",
                WITH_METADATA, null, subscription("https://example.com/push", WITH_METADATA));

        assertDoesNotThrow(() -> PushWrapper.requireEndpoint(WITH_METADATA, "", subscription(null, WITH_METADATA)));
        assertDoesNotThrow(() -> PushWrapper.requireEndpoint(null, null, subscription(null, WITH_METADATA)));
        assertDoesNotThrow(() -> PushWrapper.requireEndpoint(
                WITH_METADATA, "https://example.com/push", subscription(null, null)));
    }

    private static void assertRefused(String message, Map<String, Object> wrapper, String endpoint,
            StoredSubscription before) {
        StoredSubscription stored = before == null ? subscription(null, null) : before;
        assertEquals(message, assertThrows(GcpException.class,
                () -> PushWrapper.requireEndpoint(wrapper, endpoint, stored)).getMessage());
    }

    private static StoredSubscription subscription(String endpoint, Map<String, Object> wrapper) {
        StoredSubscription subscription = new StoredSubscription();
        subscription.setPushEndpoint(endpoint);
        subscription.setPushWrapper(wrapper);
        return subscription;
    }

    @Test
    void restWrapperIsReadLikeTheOneOfAProto() {
        assertEquals(WITH_METADATA, read("{\"noWrapper\": {\"writeMetadata\": true}}"));
        assertEquals(WITH_METADATA, read("{\"noWrapper\": {\"writeMetadata\": \"true\"}}"));
        assertEquals(UNWRAPPED, read("{\"noWrapper\": {\"writeMetadata\": false}}"));
        assertEquals(UNWRAPPED, read("{\"noWrapper\": {\"writeMetadata\": null}}"));
        assertEquals(WRAPPED, read("{\"noWrapper\": null, \"pubsubWrapper\": {}}"));
        assertNull(read("{\"noWrapper\": null, \"pushEndpoint\": \"https://example.com/push\"}"));
        assertNull(PushWrapper.fromRest(null, "push_config"));

        for (Map<String, Object> stored : List.of(WRAPPED, UNWRAPPED, WITH_METADATA)) {
            PushConfig.Builder config = PushConfig.newBuilder();
            PushWrapper.addTo(config, stored);
            assertEquals(stored, PushWrapper.fromProto(config.build()));
        }
        PushConfig.Builder none = PushConfig.newBuilder();
        PushWrapper.addTo(none, null);
        assertNull(PushWrapper.fromProto(none.build()));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
            "{\"pubsubWrapper\": {}, \"noWrapper\": {}} | Invalid value at 'push_config' (oneof), oneof field 'wrapper'"
                    + " is already set. Cannot set 'noWrapper'",
            "{\"noWrapper\": {}, \"pubsubWrapper\": {}} | Invalid value at 'push_config' (oneof), oneof field 'wrapper'"
                    + " is already set. Cannot set 'pubsubWrapper'",
            "{\"noWrapper\": []} | Invalid JSON payload received. Unknown name \"noWrapper\" at 'push_config': Proto"
                    + " field is not repeating, cannot start list.",
            "{\"noWrapper\": \"x\"} | Invalid value at 'push_config.no_wrapper'"
                    + " (type.googleapis.com/google.pubsub.v1.PushConfig.NoWrapper), \"x\"",
            "{\"noWrapper\": {\"bogus\": 1}} | Invalid JSON payload received. Unknown name \"bogus\" at"
                    + " 'push_config.no_wrapper': Cannot find field.",
            "{\"pubsubWrapper\": {\"x\": 1}} | Invalid JSON payload received. Unknown name \"x\" at"
                    + " 'push_config.pubsub_wrapper': Cannot find field.",
            "{\"noWrapper\": {\"writeMetadata\": \"x\"}} | Invalid value at 'push_config.no_wrapper.write_metadata'"
                    + " (TYPE_BOOL), \"x\""})
    void malformedRestWrapperIsRefusedWithTheTextOfPubSub(String json, String message) {
        assertEquals(message, assertThrows(GcpException.class, () -> read(json)).getMessage());
    }

    private static Map<String, Object> read(String json) {
        return PushWrapper.fromRest(CoreJackson.jsonMapper().readValue(json, Map.class), "push_config");
    }
}
