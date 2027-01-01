package io.floci.gcp.services.pubsub;

import io.floci.gcp.core.common.GcpException;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

// Every answer is the one of real Pub/Sub.
class FilenameDatetimeFormatTest {

    @ParameterizedTest
    @ValueSource(strings = {"YYYY-MM-DDThh:mm:ssZ", "YYYY-MM-DDhh:mm:ss", "YY-MM-DD/hh_mm_ssZ", "YYYYMMDDhhmmssZ",
            "YYYY/MM/DD/hh/mm/ss/Z", "hh_mm_ssZYYYY-MM-DD", "ZYYYYMMDDhhmmss", "/YYYY-MM-DD//hh_mm_ssZ/",
            "__YYYYMMDDhhmmssZ::"})
    void formatWithEveryPartOnceIsAccepted(String format) {
        assertDoesNotThrow(() -> FilenameDatetimeFormat.requireValid(format));
    }

    @ParameterizedTest
    @CsvSource({
            "bogus,                 Required year matcher not present.",
            "-,                     Required year matcher not present.",
            "yyyy-MM-DD/hh_mm_ssZ,  Required year matcher not present.",
            "YYYY,                  Required MM matcher not present.",
            "YYYYMM,                Required DD matcher not present.",
            "YYYY MMx,              Required DD matcher not present.",
            "YYYY-MM-DD,            Required hh matcher not present.",
            "YYYY-MM-DD/HH_mm_ssZ,  Required hh matcher not present.",
            "YYYY-MM-DD/hh,         Required mm matcher not present.",
            "YYYY-MM-DD/hh/mm,      Required ss matcher not present.",
            "YYYYYYYYMMDDhhmmssZ,   More than one year matcher present.",
            "YYYY-MM-DD/hh_mm_ssZMM, More than one MM matcher present.",
            "YYYY-MM-DD/hh_mm_ssZZ, More than one Z matcher present.",
            "YYYY.MM.DD.hh.mm.ssZ,  Contains disallowed characters (.).",
            "YYYY-MM-DD hh:mm:ssZ,  Contains disallowed characters ( ).",
            "YYYY-MM-DD/hh_mm_ss+Z, Contains disallowed characters (+)."})
    void formatWithoutAPartOrWithMoreIsRefused(String format, String problem) {
        GcpException refused = assertThrows(GcpException.class, () -> FilenameDatetimeFormat.requireValid(format));

        assertEquals("INVALID_ARGUMENT", refused.getGcpStatus());
        assertEquals("Invalid Cloud Storage filename datetime format given (value=" + format + "): " + problem,
                refused.getMessage());
    }

    @ParameterizedTest
    @CsvSource({
            "'', 2027-01-02T03:04:05+00:00",
            "YYYY/MM/DD/hh_mm_ssZ, 2027/01/02/03_04_05Z",
            "YY-DD-MMThh:mm:ss, 27-02-01T03:04:05"})
    void timeIsShownInUtc(String format, String expected) {
        assertEquals(expected, FilenameDatetimeFormat.format(format, Instant.parse("2027-01-02T03:04:05.999Z")));
    }
}
