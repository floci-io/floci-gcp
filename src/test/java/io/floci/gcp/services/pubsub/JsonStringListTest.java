package io.floci.gcp.services.pubsub;

import io.floci.gcp.core.common.GcpException;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class JsonStringListTest {

    @Test
    void oneStringIsAListOfOneNestedListsAreFlattenedAndNullIsSkipped() {
        assertEquals(List.of(), JsonStringList.read(null, "ack_ids"));
        assertEquals(List.of(), JsonStringList.read(List.of(List.of()), "ack_ids"));
        assertEquals(List.of(""), JsonStringList.read("", "ack_ids"));
        assertEquals(List.of("a", "b", "c"),
                JsonStringList.read(Arrays.asList("a", null, List.of("b", List.of("c"))), "ack_ids"));
    }

    @Test
    void aValueThatIsNoStringIsNamedWithoutAnIndex() {
        assertRefused(Map.of(), "Invalid value (ack_ids), Starting an object on a scalar field");
        assertRefused(Map.of("a", 1), "Invalid value (ack_ids), Starting an object on a scalar field");
        assertRefused(1, "Invalid value at 'ack_ids' (TYPE_STRING), 1");
        assertRefused(true, "Invalid value at 'ack_ids' (TYPE_STRING), true");
    }

    @Test
    void everyItemThatIsNoStringIsReportedAndTheIndexCountsTheRefusedScalars() {
        assertRefused(List.of("a", 1, "b", true), "Invalid value at 'ack_ids[0]' (TYPE_STRING), 1\n"
                + "Invalid value at 'ack_ids[1]' (TYPE_STRING), true");
        assertRefused(List.of(List.of("a"), List.of(1.5)), "Invalid value at 'ack_ids[0]' (TYPE_STRING), 1.5");
        assertRefused(List.of(Map.of("a", 1), 1), "Invalid value at 'ack_ids' (ack_ids), Starting an object on a scalar"
                + " field\nInvalid value at 'ack_ids[0]' (TYPE_STRING), 1");
        assertRefused(List.of(1, Map.of()), "Invalid value at 'ack_ids[0]' (TYPE_STRING), 1\n"
                + "Invalid value at 'ack_ids[0]' (ack_ids), Starting an object on a scalar field");
    }

    private static void assertRefused(Object raw, String message) {
        GcpException refused = assertThrows(GcpException.class, () -> JsonStringList.read(raw, "ack_ids"));
        assertEquals("INVALID_ARGUMENT", refused.getGcpStatus());
        assertEquals(message, refused.getMessage());
    }
}
