package io.floci.gcp.services.gcs;

import io.floci.core.xml.XmlParser;
import io.floci.gcp.core.common.GcpException;
import io.floci.gcp.services.gcs.model.GcsBucket;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GcsXmlObjectListingTest {

    @Test
    void continuationTokenIsTheLastKeyAsABase64ProtobufStringField() {
        // Issued by GCS on 2026-10-30 for a page that ended on this key.
        String token = "CiFmbG9jaS1wcm9iZS1saXN0LTE3OTMzMzQ2NzEvYi50eHQ=";
        assertEquals(token, GcsXmlObjectListing.token("floci-probe-list-1793334671/b.txt"));
        assertEquals("floci-probe-list-1793334671/b.txt", GcsXmlObjectListing.keyOf(token));
    }

    @Test
    void continuationTokenRoundTripsALongKey() {
        String key = "dir/" + "k".repeat(300);
        assertEquals(key, GcsXmlObjectListing.keyOf(GcsXmlObjectListing.token(key)));
    }

    @Test
    void aTokenTheEmulatorDidNotIssueIsAnInvalidArgument() {
        for (String bad : new String[] {"not-a-token", "", "Cg==", "CgViLnR4", "AQ=="}) {
            GcpException error = assertThrows(GcpException.class, () -> GcsXmlObjectListing.keyOf(bad), bad);
            assertEquals(400, error.getHttpStatus(), bad);
            assertEquals("Invalid page token.", error.getMessage(), bad);
        }
    }

    /** An XML parser reads a carriage return that is written as is back as a line feed. */
    @Test
    void aCarriageReturnInTheEchoedPrefixReadsBackUnchanged() {
        GcsBucket bucket = new GcsBucket();
        bucket.setName("bucket");
        GcsXmlObjectListing.Query query =
                new GcsXmlObjectListing.Query("a\rb", null, null, null, "2", null, null, null);

        String xml = (String) GcsXmlObjectListing.respond(bucket, List.of(), query).getEntity();

        assertTrue(xml.contains("<Prefix>a&#13;b</Prefix>"), xml);
        assertEquals("a\rb", XmlParser.extractFirst(xml, "Prefix", null));
    }
}
