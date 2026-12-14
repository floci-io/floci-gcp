package io.floci.gcp.services.pubsub;

import com.google.protobuf.Duration;
import com.google.protobuf.util.Durations;
import io.floci.gcp.core.common.GcpException;

import java.math.BigInteger;
import java.util.regex.Pattern;

/** Reads a duration from a REST body the way Pub/Sub's JSON front end does, with its error texts. */
final class RestDuration {

    private static final Pattern SECONDS = Pattern.compile("\\s*\\+?[0-9]+");
    private static final Pattern FRACTION = Pattern.compile("[0-9]*");
    private static final BigInteger MOST_SECONDS = BigInteger.valueOf(Durations.MAX_VALUE.getSeconds());
    private static final int NANO_DIGITS = 9;

    private RestDuration() {}

    /**
     * Returns the duration as protobuf prints it, such as {@code 600s}, or null for a null value.
     * The path is the proto path of the field in the request, such as {@code subscription.message_retention_duration}.
     */
    static String read(Object value, String path, String jsonName) {
        if (value == null) {
            return null;
        }
        if (!(value instanceof String text)) {
            throw refused(path, jsonName, "Invalid data type for duration, value is " + value);
        }
        if (!text.endsWith("s")) {
            throw refused(path, jsonName, "Illegal duration format; duration must end with 's'");
        }
        String number = text.substring(0, text.length() - 1);
        boolean negative = number.startsWith("-");
        if (negative) {
            number = number.substring(1);
        }
        int point = number.lastIndexOf('.');
        String seconds = point < 0 ? number : number.substring(0, point);
        String fraction = point < 0 ? "" : number.substring(point + 1);
        if (!SECONDS.matcher(seconds).matches()) {
            throw refused(path, jsonName, "Invalid duration format, failed to parse seconds");
        }
        if (!FRACTION.matcher(fraction).matches()) {
            throw refused(path, jsonName, "Invalid duration format, failed to parse nano seconds");
        }
        BigInteger wholeSeconds = new BigInteger(seconds.strip().replace("+", ""));
        if (wholeSeconds.compareTo(MOST_SECONDS) > 0 || fraction.length() > NANO_DIGITS) {
            throw refused(path, jsonName, "Duration value exceeds limits");
        }
        int nanos = fraction.isEmpty() ? 0 : Integer.parseInt(fraction + "0".repeat(NANO_DIGITS - fraction.length()));
        long sign = negative ? -1 : 1;
        return Durations.toString(Duration.newBuilder()
                .setSeconds(sign * wholeSeconds.longValueExact()).setNanos((int) sign * nanos).build());
    }

    private static GcpException refused(String path, String jsonName, String reason) {
        return GcpException.invalidArgument("Invalid value at '" + path
                + "' (type.googleapis.com/google.protobuf.Duration), Field '" + jsonName + "', " + reason);
    }
}
