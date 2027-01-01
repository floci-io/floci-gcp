package io.floci.gcp.services.gcs;

import io.floci.gcp.core.common.GcpException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class GcsXmlRecordsTest {

    @Test
    void readsEachRecordInOrder() {
        assertEquals(List.of(Map.of("PartNumber", "1", "ETag", "a"), Map.of("PartNumber", "2")),
                GcsXmlRecords.parse("<R><Part><PartNumber> 1 </PartNumber><ETag>a</ETag></Part>"
                        + "<Part><PartNumber>2</PartNumber></Part></R>", "R", "Part"));
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {
            "", "<R>", "<Other/>", "<R><Other/></R>", "<R/>trailing",
            "<R><Part><A>1</A><A>2</A></Part></R>",
            "<R><Part><A><B>1</B></A></Part></R>",
            "<!DOCTYPE R [<!ENTITY x \"1\">]><R><Part><A>&x;</A></Part></R>"})
    void refusesAnyOtherDocument(String xml) {
        assertThrows(GcpException.class, () -> GcsXmlRecords.parse(xml, "R", "Part"));
    }
}
