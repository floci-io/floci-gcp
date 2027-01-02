package io.floci.gcp.services.pubsub;

import io.floci.gcp.core.common.GcpException;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** The {@code filename_datetime_format} of a Cloud Storage subscription, such as {@code YYYY-MM-DD/hh_mm_ssZ}. */
final class FilenameDatetimeFormat {

    private static final Pattern MATCHERS = Pattern.compile("YYYY|YY|MM|DD|hh|mm|ss|Z");
    private static final String YEAR = "year";
    private static final String ZONE = "Z";
    private static final List<String> IN_CHECKED_ORDER = List.of(YEAR, "MM", "DD", "hh", "mm", "ss", ZONE);
    private static final String SEPARATORS = "-_:/T";
    private static final DateTimeFormatter DEFAULT = DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ss'+00:00'");

    private FilenameDatetimeFormat() {}

    /** Refuses a format that lacks a part of the time, has one twice, or has other characters than separators. */
    static void requireValid(String format) {
        Map<String, Integer> found = new HashMap<>();
        StringBuilder rest = new StringBuilder();
        Matcher matcher = MATCHERS.matcher(format);
        while (matcher.find()) {
            found.merge(matcher.group().startsWith("Y") ? YEAR : matcher.group(), 1, Integer::sum);
            matcher.appendReplacement(rest, "");
        }
        matcher.appendTail(rest);
        for (String part : IN_CHECKED_ORDER) {
            int count = found.getOrDefault(part, 0);
            if (count == 0 && !part.equals(ZONE)) {
                throw refused(format, "Required " + part + " matcher not present.");
            }
            if (count > 1) {
                throw refused(format, "More than one " + part + " matcher present.");
            }
        }
        Set<String> disallowed = new LinkedHashSet<>();
        rest.codePoints().filter(character -> SEPARATORS.indexOf(character) < 0)
                .forEach(character -> disallowed.add(Character.toString(character)));
        if (!disallowed.isEmpty()) {
            throw refused(format, "Contains disallowed characters (" + String.join("", disallowed) + ").");
        }
    }

    /** The time as the valid format shows it, in UTC. An empty format gives the one that Pub/Sub uses without one. */
    static String format(String format, Instant time) {
        ZonedDateTime utc = time.atZone(ZoneOffset.UTC);
        if (format.isEmpty()) {
            return DEFAULT.format(utc);
        }
        return MATCHERS.matcher(format).replaceAll(part -> switch (part.group()) {
            case "YYYY" -> String.format("%04d", utc.getYear());
            case "YY" -> twoDigits(utc.getYear() % 100);
            case "MM" -> twoDigits(utc.getMonthValue());
            case "DD" -> twoDigits(utc.getDayOfMonth());
            case "hh" -> twoDigits(utc.getHour());
            case "mm" -> twoDigits(utc.getMinute());
            case "ss" -> twoDigits(utc.getSecond());
            default -> ZONE;
        });
    }

    private static String twoDigits(int value) {
        return String.format("%02d", value);
    }

    private static GcpException refused(String format, String problem) {
        return GcpException.invalidArgument(
                "Invalid Cloud Storage filename datetime format given (value=" + format + "): " + problem);
    }
}
