package io.floci.gcp.services.pubsub;

import com.google.protobuf.Duration;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.junit.jupiter.api.Assertions.assertEquals;

class DurationTextTest {

    // Each text is what Pub/Sub printed for that value in a live probe.
    @ParameterizedTest
    @CsvSource({
            "0, 0, 0",
            "1, 0, 1s",
            "-1, 0, -1s",
            "59, 0, 59s",
            "1, 500000000, 1.5s",
            "90, 0, 1m30s",
            "300, 0, 5m",
            "599, 999000000, 9m59.999s",
            "601, 0, 10m1s",
            "100, 0, 1m40s",
            "2678401, 0, 744h1s",
            "2678400, 500000000, 744h0.5s",
            "3000000, 0, 833h20m",
            "86400000, 0, 24000h",
            "-3661, 0, -1h1m1s",
            "0, 500000000, 500ms",
            "0, -500000000, -500ms",
            "0, 1500000, 1.5ms",
            "0, 123456789, 123.456789ms",
            "0, 5000, 5us",
            "0, 1500, 1.5us",
            "0, 5, 5ns",
    })
    void formatPrintsADurationLikePubSub(long seconds, int nanos, String expected) {
        assertEquals(expected, DurationText.format(Duration.newBuilder().setSeconds(seconds).setNanos(nanos).build()));
    }
}
