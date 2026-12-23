package io.floci.gcp.services.pubsub;

import com.google.pubsub.v1.CreateSnapshotRequest;
import com.google.pubsub.v1.Topic;
import io.floci.gcp.core.common.GcpException;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class JsonStringMapTest {

    @Test
    void nullValueIsAnEmptyStringOrLeftOut() {
        Map<String, Object> labels = new LinkedHashMap<>();
        labels.put("a", null);
        assertEquals(Map.of("a", ""), JsonStringMap.read(labels, "", "labels", Topic.getDescriptor()));
        assertNull(JsonStringMap.readWithoutNulls(labels, "", "labels", Topic.getDescriptor()));

        labels.put("b", "");
        assertEquals(Map.of("b", ""), JsonStringMap.readWithoutNulls(labels, "", "labels", Topic.getDescriptor()));
        assertNull(JsonStringMap.readWithoutNulls(null, "", "labels", Topic.getDescriptor()));
    }

    @Test
    void nullValueThatIsLeftOutStillCountsInThePositionOfTheNextOne() {
        Map<String, Object> labels = new LinkedHashMap<>();
        labels.put("a", null);
        labels.put("b", true);

        assertRefused("Invalid value at 'topic.labels[1].value' (TYPE_STRING), true", labels, "topic");
    }

    @Test
    void fieldOfTheBodyItselfIsNamedWithoutAParent() {
        assertRefused("Invalid value at 'labels[0].value' (TYPE_STRING), 1", Map.of("a", 1), "");
        assertRefused("Invalid value (Map), Cannot bind a list to map for field 'labels'.", List.of("x"), "");
        assertRefused("Invalid value at 'labels' (type.googleapis.com/google.pubsub.v1.Topic.LabelsEntry), \"x\"",
                "x", "");

        GcpException refused = assertThrows(GcpException.class,
                () -> JsonStringMap.read(3, "", "labels", CreateSnapshotRequest.getDescriptor()));
        assertEquals("Invalid value at 'labels'"
                + " (type.googleapis.com/google.pubsub.v1.CreateSnapshotRequest.LabelsEntry), 3", refused.getMessage());
    }

    private static void assertRefused(String message, Object raw, String parentPath) {
        GcpException refused = assertThrows(GcpException.class,
                () -> JsonStringMap.readWithoutNulls(raw, parentPath, "labels", Topic.getDescriptor()));
        assertEquals("INVALID_ARGUMENT", refused.getGcpStatus());
        assertEquals(message, refused.getMessage());
    }
}
