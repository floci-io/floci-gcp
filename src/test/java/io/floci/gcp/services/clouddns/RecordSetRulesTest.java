package io.floci.gcp.services.clouddns;

import io.floci.gcp.core.common.GcpException;
import io.floci.gcp.services.clouddns.model.RecordSet;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

class RecordSetRulesTest {

    private static final String ZONE = "unit.example.";

    private static RecordSet set(String name, String type, int ttl, String... rrdatas) {
        return new RecordSet(name, type, ttl, List.of(rrdatas), null);
    }

    private static String refusal(RecordSet set) {
        return assertThrows(GcpException.class, () -> RecordSetRules.validate(set, "f", ZONE)).getMessage();
    }

    @ParameterizedTest
    @CsvSource({
            "::, ::",
            "0:0:0:0:0:0:0:0, ::",
            "::1, ::1",
            "1::, 1::",
            "2001:0db8:0000:0000:0000:0000:0000:0001, 2001:db8::1",
            "2001:DB8::A, 2001:db8::a",
            "2001:db8:0:1:1:1:1:1, 2001:db8:0:1:1:1:1:1",
            "2001:0:0:1:0:0:0:1, 2001:0:0:1::1",
            "2001:db8:0:0:1:0:0:1, 2001:db8::1:0:0:1",
            "64:ff9b::192.0.2.33, 64:ff9b::c000:221",
    })
    void aaaaAddressIsStoredInItsShortestForm(String sent, String stored) {
        assertEquals(List.of(stored), RecordSetRules.normalize(set("six.unit.example.", "AAAA", 60, sent)).rrdatas());
    }

    @Test
    void normalizeLowersNamesAndCnameTargetsAndQuotesBareTxtWords() {
        assertEquals("www.unit.example.",
                RecordSetRules.normalize(set("WWW.Unit.Example.", "A", 60, "10.0.0.1")).name());
        assertEquals(List.of("target.example.org."),
                RecordSetRules.normalize(set("c.unit.example.", "CNAME", 60, "Target.Example.ORG.")).rrdatas());
        assertEquals(List.of("\"one\"", "\"two\" \"words\"", "\"kept as is\"", ""),
                RecordSetRules.normalize(set("t.unit.example.", "TXT", 60, "one", " two  words ", "\"kept as is\"",
                        "")).rrdatas());
        assertEquals(List.of("Mail.Example.ORG."),
                RecordSetRules.normalize(set("unit.example.", "NS", 60, "Mail.Example.ORG.")).rrdatas());
    }

    @Test
    void validSetsPass() {
        assertDoesNotThrow(() -> RecordSetRules.validate(set(ZONE, "A", 0, "10.0.0.1", "255.255.255.255"), "f", ZONE));
        assertDoesNotThrow(() -> RecordSetRules.validate(set("*.Unit.Example.", "AAAA", 60, "::1"), "f", ZONE));
        assertDoesNotThrow(() -> RecordSetRules.validate(set("mx.unit.example.", "MX", 60, "10 mail.example."),
                "f", ZONE));
        assertDoesNotThrow(() -> RecordSetRules.validate(new RecordSet("geo.unit.example.", "A", 60, List.of(),
                Map.of("geo", Map.of("items", List.of()))), "f", ZONE));
    }

    @Test
    void nameMustBeADnsNameInsideTheZone() {
        assertEquals("Invalid value for 'f.name': 'www.other.example.'",
                refusal(set("www.other.example.", "A", 60, "10.0.0.1")));
        assertEquals("Invalid value for 'f.name': 'xunit.example.'",
                refusal(set("xunit.example.", "A", 60, "10.0.0.1")));
        assertEquals("Invalid value for 'f.name': 'www.unit.example'",
                refusal(set("www.unit.example", "A", 60, "10.0.0.1")));
    }

    @Test
    void typeTtlAndValueCountAreChecked() {
        assertEquals("Invalid value for 'f.type': 'BOGUS'", refusal(set("www.unit.example.", "BOGUS", 60, "x")));
        assertEquals("Invalid value for 'f.ttl': '-1'", refusal(set("www.unit.example.", "A", -1, "10.0.0.1")));
        assertEquals("Invalid value for 'f.rrdata': '<empty>'", refusal(set("www.unit.example.", "A", 60)));
        assertEquals("Invalid value for 'f.rrdata[1]': 'b.example.'",
                refusal(set("www.unit.example.", "CNAME", 60, "a.example.", "b.example.")));
        assertEquals("Invalid value for 'f.rrdata': '[10.0.0.1]'", refusal(new RecordSet("www.unit.example.", "A",
                60, List.of("10.0.0.1"), Map.of("geo", Map.of()))));
    }

    @Test
    void valuesAreCheckedPerType() {
        assertEquals("Invalid value for 'f.rrdata[1]': '256.1.1.1'",
                refusal(set("www.unit.example.", "A", 60, "10.0.0.1", "256.1.1.1")));
        assertEquals("Invalid value for 'f.rrdata[0]': '::1'", refusal(set("www.unit.example.", "A", 60, "::1")));
        assertEquals("Invalid value for 'f.rrdata[0]': '10.0.0.1'",
                refusal(set("www.unit.example.", "AAAA", 60, "10.0.0.1")));
        assertEquals("Invalid value for 'f.rrdata[0]': '1::2::3'",
                refusal(set("www.unit.example.", "AAAA", 60, "1::2::3")));
        assertEquals("Invalid value for 'f.rrdata[0]': 'target.example'",
                refusal(set("www.unit.example.", "CNAME", 60, "target.example")));
        assertEquals("Invalid value for 'f.rrdata[0]': ' '", refusal(set("www.unit.example.", "TXT", 60, " ")));
    }

    @Test
    void oversizedAaaaValueIsRefusedWithoutBacktracking() {
        String hostile = ":".repeat(200_000) + "x";

        assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
            refusal(set("www.unit.example.", "AAAA", 60, hostile));
            assertEquals(List.of(hostile),
                    RecordSetRules.normalize(set("www.unit.example.", "AAAA", 60, hostile)).rrdatas());
        });
    }
}
