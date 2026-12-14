package io.floci.gcp.services.pubsub;

import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class StreamFlowControlTest {

    @Test
    void hasNoRoomOnceTheMessageLimitIsReached() {
        StreamFlowControl flowControl = new StreamFlowControl(2, 0);

        flowControl.sent("a", 10);
        assertTrue(flowControl.hasRoom(Set.of("a")));
        flowControl.sent("b", 10);
        assertFalse(flowControl.hasRoom(Set.of("a", "b")));
    }

    @Test
    void hasRoomUntilTheOutstandingBytesPassTheByteLimit() {
        StreamFlowControl flowControl = new StreamFlowControl(0, 25);

        flowControl.sent("a", 10);
        flowControl.sent("b", 10);
        assertTrue(flowControl.hasRoom(Set.of("a", "b")));
        flowControl.sent("c", 10);
        assertFalse(flowControl.hasRoom(Set.of("a", "b", "c")));
    }

    @Test
    void hasNoRoomOnceTheOutstandingBytesEqualTheByteLimit() {
        StreamFlowControl flowControl = new StreamFlowControl(0, 20);

        flowControl.sent("a", 10);
        assertTrue(flowControl.hasRoom(Set.of("a")));
        flowControl.sent("b", 10);
        assertFalse(flowControl.hasRoom(Set.of("a", "b")));
    }

    @Test
    void anEmptyStreamHasRoomForAMessageOverTheByteLimit() {
        StreamFlowControl flowControl = new StreamFlowControl(0, 3);

        assertTrue(flowControl.hasRoom(Set.of()));
        flowControl.sent("a", 1000);
        assertFalse(flowControl.hasRoom(Set.of("a")));
    }

    @Test
    void makesRoomForWhatIsNoLongerLeased() {
        StreamFlowControl flowControl = new StreamFlowControl(2, 40);
        flowControl.sent("a", 20);
        flowControl.sent("b", 20);
        assertFalse(flowControl.hasRoom(Set.of("a", "b")));

        assertTrue(flowControl.hasRoom(Set.of("b")));
        flowControl.sent("c", 20);
        assertFalse(flowControl.hasRoom(Set.of("b", "c")));
    }

    @Test
    void streamThatIsNeverFullForgetsLeasesThatEnded() {
        StreamFlowControl emptyMessages = new StreamFlowControl(0, 1);
        StreamFlowControl farFromItsLimit = new StreamFlowControl(0, 1_000_000_000);

        for (int i = 0; i < 100_000; i++) {
            assertTrue(emptyMessages.hasRoom(Set.of()));
            emptyMessages.sent("ack-" + i, 0);
            assertTrue(farFromItsLimit.hasRoom(Set.of()));
            farFromItsLimit.sent("ack-" + i, 10);
        }

        assertTrue(emptyMessages.tracked() <= 1024, "tracked " + emptyMessages.tracked());
        assertTrue(farFromItsLimit.tracked() <= 1024, "tracked " + farFromItsLimit.tracked());
    }

    @Test
    void sweepKeepsWhatIsStillLeased() {
        StreamFlowControl flowControl = new StreamFlowControl(3000, 0);
        Set<String> leased = new HashSet<>();
        for (int i = 0; i < 3000; i++) {
            assertTrue(flowControl.hasRoom(leased));
            flowControl.sent("ack-" + i, 1);
            leased.add("ack-" + i);
        }
        assertEquals(3000, flowControl.tracked());
        assertFalse(flowControl.hasRoom(leased));

        leased.remove("ack-7");
        assertTrue(flowControl.hasRoom(leased));
        assertEquals(2999, flowControl.tracked());
    }

    @Test
    void hasNoLimitForZeroOrNegativeValues() {
        StreamFlowControl zero = new StreamFlowControl(0, 0);
        StreamFlowControl negative = new StreamFlowControl(-1, -1);
        Set<String> leased = Set.of("ack-0");

        for (int i = 0; i < 5_000; i++) {
            zero.sent("ack-" + i, 1_000_000);
            negative.sent("ack-" + i, 1_000_000);
        }

        assertTrue(zero.hasRoom(leased));
        assertTrue(negative.hasRoom(leased));
    }
}
