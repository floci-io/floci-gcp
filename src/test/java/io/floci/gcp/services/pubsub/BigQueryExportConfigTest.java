package io.floci.gcp.services.pubsub;

import com.google.pubsub.v1.BigQueryConfig;
import io.floci.gcp.core.common.GcpException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BigQueryExportConfigTest {

    @Test
    void fromProtoKeepsTheSixFieldsAndStoresOnlyWhatIsSet() {
        BigQueryExportConfig config = BigQueryExportConfig.fromProto(BigQueryConfig.newBuilder()
                .setTable("p.d.t")
                .setUseTableSchema(true)
                .setWriteMetadata(true)
                .setDropUnknownFields(true)
                .setServiceAccountEmail("sa@p.iam.gserviceaccount.com")
                .setState(BigQueryConfig.State.SCHEMA_MISMATCH)
                .build());

        assertEquals("p.d.t", config.table());
        assertTrue(config.useTableSchema());
        assertFalse(config.useTopicSchema());
        assertTrue(config.writeMetadata());
        assertTrue(config.dropUnknownFields());
        assertEquals("sa@p.iam.gserviceaccount.com", config.serviceAccountEmail());
        Map<String, Object> expected = new LinkedHashMap<>();
        expected.put("table", "p.d.t");
        expected.put("useTableSchema", true);
        expected.put("writeMetadata", true);
        expected.put("dropUnknownFields", true);
        expected.put("serviceAccountEmail", "sa@p.iam.gserviceaccount.com");
        assertEquals(expected, config.toStored());
    }

    @Test
    void fromRestKeepsKnownKeysOnlyAndDropsAClientSentState() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("table", "p.d.t");
        body.put("useTopicSchema", true);
        body.put("state", "SCHEMA_MISMATCH");
        body.put("unknownKey", "x");
        body.put("writeMetadata", "true");
        body.put("dropUnknownFields", false);

        Map<String, Object> stored = BigQueryExportConfig.fromRest(body).toStored();

        Map<String, Object> expected = new LinkedHashMap<>();
        expected.put("table", "p.d.t");
        expected.put("useTopicSchema", true);
        expected.put("writeMetadata", true);
        assertEquals(expected, stored);
    }

    @Test
    void aStoredConfigReadsBackToItself() {
        Map<String, Object> stored = BigQueryExportConfig.fromProto(BigQueryConfig.newBuilder()
                .setTable("p.d.t").setUseTopicSchema(true).setServiceAccountEmail("sa@x").build()).toStored();

        assertEquals(stored, BigQueryExportConfig.fromRest(stored).toStored());
    }

    @Test
    void aConfigWithNothingSetStoresNothing() {
        assertTrue(BigQueryExportConfig.fromRest(Map.of("state", "ACTIVE")).toStored().isEmpty());
        assertTrue(BigQueryExportConfig.fromProto(BigQueryConfig.getDefaultInstance()).toStored().isEmpty());
    }

    @Test
    void tableRefSplitsAProjectDatasetAndTable() {
        assertEquals(new BigQueryExportConfig.TableRef("p", "d", "t"), ref("p.d.t"));
        assertEquals(new BigQueryExportConfig.TableRef("my-project-1", "my_data", "events-2026"),
                ref("my-project-1.my_data.events-2026"));
    }

    @Test
    void tableRefSplitsOnTheLastTwoDotsSoADomainScopedProjectKeepsItsDot() {
        assertEquals(new BigQueryExportConfig.TableRef("example.com:p", "d", "t"), ref("example.com:p.d.t"));
    }

    @Test
    void tableRefReadsTheColonForm() {
        assertEquals(new BigQueryExportConfig.TableRef("p", "d", "t"), ref("p:d.t"));
        assertEquals(new BigQueryExportConfig.TableRef("example.com:p", "d", "t"), ref("example.com:p:d.t"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "t", "d.t", "p..t", ".d.t", "p.d.", "p.d-x.t", "p.d y.t", "p: .t", " .d.t", "p:d."})
    void aMalformedTableIsInvalidArgument(String table) {
        BigQueryExportConfig config = BigQueryExportConfig.fromRest(Map.of("table", table));

        GcpException e = assertThrows(GcpException.class, config::requireValid);

        assertEquals("INVALID_ARGUMENT", e.getGcpStatus());
    }

    @Test
    void bothSchemaOptionsAreInvalidArgument() {
        BigQueryExportConfig config = BigQueryExportConfig.fromRest(
                Map.of("table", "p.d.t", "useTopicSchema", true, "useTableSchema", true));

        GcpException e = assertThrows(GcpException.class, config::requireValid);

        assertEquals("INVALID_ARGUMENT", e.getGcpStatus());
        assertEquals("bigquery_config.use_topic_schema and bigquery_config.use_table_schema cannot both be true.",
                e.getMessage());
    }

    @Test
    void eachSchemaOptionAloneIsValid() {
        BigQueryExportConfig.fromRest(Map.of("table", "p.d.t", "useTopicSchema", true)).requireValid();
        BigQueryExportConfig.fromRest(Map.of("table", "p.d.t", "useTableSchema", true)).requireValid();
        BigQueryExportConfig.fromRest(Map.of("table", "p.d.t")).requireValid();
    }

    private static BigQueryExportConfig.TableRef ref(String table) {
        return BigQueryExportConfig.fromRest(Map.of("table", table)).tableRef();
    }
}
