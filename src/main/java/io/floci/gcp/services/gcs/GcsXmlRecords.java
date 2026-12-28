package io.floci.gcp.services.gcs;

import io.floci.core.xml.XmlParser;
import io.floci.gcp.core.common.GcpException;

import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Reads the request bodies of the GCS XML API that are a list of flat records. */
final class GcsXmlRecords {

    private GcsXmlRecords() {}

    /** Strict repeated records for APIs where accepting a partial XML document is unsafe. */
    public static List<Map<String, String>> parse(String xml, String root, String record) {
        List<Map<String, String>> result = new ArrayList<>();
        XMLStreamReader reader = null;
        try {
            reader = XmlParser.newStreamReader(xml == null ? "" : xml);
            int depth = 0;
            Map<String, String> current = null;
            boolean seenRoot = false;
            while (reader.hasNext()) {
                int event = reader.next();
                if (event == XMLStreamConstants.DTD || event == XMLStreamConstants.ENTITY_REFERENCE) { throw new XMLStreamException("Entities are not permitted"); }
                if (event == XMLStreamConstants.START_ELEMENT) {
                    depth++;
                    String name = reader.getLocalName();
                    if (depth == 1) {
                        if (seenRoot || !name.equals(root)) { throw new XMLStreamException("Unexpected root"); }
                        seenRoot = true;
                    } else if (depth == 2) {
                        if (!name.equals(record)) { throw new XMLStreamException("Unexpected record"); }
                        current = new LinkedHashMap<>();
                    } else if (depth == 3 && current != null) {
                        String value = reader.getElementText().strip();
                        if (current.put(name, value) != null) { throw new XMLStreamException("Duplicate field"); }
                        depth--;
                    } else { throw new XMLStreamException("Unexpected nested element"); }
                } else if (event == XMLStreamConstants.END_ELEMENT) {
                    if (depth == 2) { result.add(current); current = null; }
                    depth--;
                }
            }
            if (!seenRoot || depth != 0) { throw new XMLStreamException("Incomplete document"); }
            return result;
        } catch (XMLStreamException e) {
            throw GcpException.invalidArgument("Malformed XML request").withReason("MalformedXML");
        } finally {
            if (reader != null) {
                try {
                    reader.close();
                } catch (XMLStreamException ignored) {
                    // The in-memory reader owns no external resource; preserve the parse result or error.
                }
            }
        }
    }
}
