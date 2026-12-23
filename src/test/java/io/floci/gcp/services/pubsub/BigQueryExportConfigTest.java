package io.floci.gcp.services.pubsub;

import com.google.pubsub.v1.BigQueryConfig;
import io.floci.gcp.core.common.GcpException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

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
    @ValueSource(strings = {"", "t", "d.t", "p..t", ".d.t", "p.d.", "p.d-x.t", "p.d y.t", "p: .t", " .d.t", "p:d.",
            "p.d.t.extra", "a.b.d.t", "example.com:p.d.t.extra", "example.com:p.x.d.t", "a:b:c.d.t", "p.d.t:x", "p:d.t:x"})
    void aMalformedTableIsInvalidArgument(String table) {
        BigQueryExportConfig config = BigQueryExportConfig.fromRest(Map.of("table", table));

        GcpException e = assertThrows(GcpException.class, config::requireValid);

        assertEquals("INVALID_ARGUMENT", e.getGcpStatus());
    }

    @Test
    void aDotInTheProjectNeedsTheDomainScopedForm() {
        assertEquals("INVALID_ARGUMENT", assertThrows(GcpException.class, () -> ref("p.d.t.extra")).getGcpStatus());
        assertEquals("INVALID_ARGUMENT", assertThrows(GcpException.class, () -> ref("a.b.d.t")).getGcpStatus());
        assertEquals(new BigQueryExportConfig.TableRef("example.com:p", "d", "t"), ref("example.com:p.d.t"));
        assertEquals(new BigQueryExportConfig.TableRef("p", "d", "t"), ref("p:d.t"));
    }

    @Test
    void withTakesOnlyTheNamedFieldsFromTheOtherConfig() {
        BigQueryExportConfig stored = BigQueryExportConfig.fromRest(Map.of("table", "p.d.t", "useTableSchema", true,
                "dropUnknownFields", true, "serviceAccountEmail", "sa@x"));
        BigQueryExportConfig sent = BigQueryExportConfig.fromRest(Map.of("table", "p.d.other", "writeMetadata", true));

        Map<String, Object> merged = stored.with(Set.of("write_metadata"), sent).toStored();

        Map<String, Object> expected = new LinkedHashMap<>();
        expected.put("table", "p.d.t");
        expected.put("useTableSchema", true);
        expected.put("writeMetadata", true);
        expected.put("dropUnknownFields", true);
        expected.put("serviceAccountEmail", "sa@x");
        assertEquals(expected, merged);
        assertEquals("p.d.other", stored.with(Set.of("table"), sent).table());
        assertFalse(stored.with(Set.of("use_table_schema"), BigQueryExportConfig.EMPTY).useTableSchema());
    }

    @Test
    void requireRestTypesAcceptsBooleansBooleanStringsAndStrings() {
        BigQueryExportConfig.requireRestTypes(Map.of("table", "p.d.t", "serviceAccountEmail", "sa@x",
                "useTopicSchema", true, "useTableSchema", "false", "writeMetadata", "true",
                "dropUnknownFields", false, "state", 5), "bigquery_config");
    }

    @Test
    void requireRestTypesRefusesAWronglyTypedFlagOrString() {
        assertEquals("Invalid value at 'bigquery_config.write_metadata' (TYPE_BOOL), \"yes\"",
                refusedTypes(Map.of("writeMetadata", "yes"), "bigquery_config"));
        assertEquals("Invalid value at 'subscription.bigquery_config.use_topic_schema' (TYPE_BOOL), 1",
                refusedTypes(Map.of("useTopicSchema", 1), "subscription.bigquery_config"));
        assertEquals("Invalid value at 'bigquery_config.table' (TYPE_STRING), 12",
                refusedTypes(Map.of("table", 12), "bigquery_config"));
        assertEquals("Invalid value at 'bigquery_config.service_account_email' (TYPE_STRING), true",
                refusedTypes(Map.of("serviceAccountEmail", true), "bigquery_config"));
        assertEquals("Invalid value at 'bigquery_config.table' (table), Starting an object on a scalar field",
                refusedTypes(Map.of("table", Map.of()), "bigquery_config"));
        assertEquals("Invalid JSON payload received. Unknown name \"dropUnknownFields\" at 'bigquery_config': "
                + "Proto field is not repeating, cannot start list.",
                refusedTypes(Map.of("dropUnknownFields", List.of(true)), "bigquery_config"));
    }

    private static String refusedTypes(Map<String, Object> values, String path) {
        GcpException e = assertThrows(GcpException.class, () -> BigQueryExportConfig.requireRestTypes(values, path));
        assertEquals("INVALID_ARGUMENT", e.getGcpStatus());
        return e.getMessage();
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
