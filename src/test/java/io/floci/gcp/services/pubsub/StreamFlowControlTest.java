package io.floci.gcp.services.pubsub;

import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class StreamFlowControlTest {

    @Test
    void hasNoRoomOnceTheMessageLimitIsReached() {
        StreamFlowControl flowControl = new StreamFlowControl(2, 0);

        flowControl.sent("a", 10);
        assertTrue(flowControl.hasRoomFor(10, Set.of("a")));
        flowControl.sent("b", 10);
        assertFalse(flowControl.hasRoomFor(10, Set.of("a", "b")));
    }

    @Test
    void hasNoRoomForAMessageThatWouldPassTheByteLimit() {
        StreamFlowControl flowControl = new StreamFlowControl(0, 25);
        flowControl.sent("a", 10);

        assertTrue(flowControl.hasRoomFor(15, Set.of("a")));
        assertFalse(flowControl.hasRoomFor(16, Set.of("a")));
    }

    @Test
    void anEmptyStreamHasRoomForAMessageOverTheByteLimit() {
        StreamFlowControl flowControl = new StreamFlowControl(0, 3);

        assertTrue(flowControl.hasRoomFor(1000, Set.of()));
        flowControl.sent("a", 1000);
        assertFalse(flowControl.hasRoomFor(1, Set.of("a")));
    }

    @Test
    void makesRoomForWhatIsNoLongerLeased() {
        StreamFlowControl flowControl = new StreamFlowControl(2, 40);
        flowControl.sent("a", 20);
        flowControl.sent("b", 20);
        assertFalse(flowControl.hasRoomFor(10, Set.of("a", "b")));

        assertTrue(flowControl.hasRoomFor(20, Set.of("b")));
        flowControl.sent("c", 20);
        assertFalse(flowControl.hasRoomFor(1, Set.of("b", "c")));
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

        assertTrue(zero.hasRoomFor(1_000_000, leased));
        assertTrue(negative.hasRoomFor(1_000_000, leased));
    }
}
