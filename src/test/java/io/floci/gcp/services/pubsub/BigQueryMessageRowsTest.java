package io.floci.gcp.services.pubsub;

import io.floci.gcp.services.bigquery.model.TableFieldSchema;
import io.floci.gcp.services.bigquery.model.TableSchema;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BigQueryMessageRowsTest {

    private static final BigQueryExportConfig NO_SCHEMA = config(Map.of("table", "p.d.t"));
    private static final BigQueryExportConfig TOPIC_SCHEMA = config(Map.of("table", "p.d.t", "useTopicSchema", true));
    private static final BigQueryExportConfig METADATA = config(Map.of("table", "p.d.t", "writeMetadata", true));
    private static final BigQueryExportConfig TABLE_SCHEMA = config(Map.of("table", "p.d.t", "useTableSchema", true));

    @Test
    void aDataColumnOfEachAllowedTypeFitsWithoutASchema() {
        for (String type : List.of("BYTES", "STRING", "JSON", "bytes")) {
            assertCompatible(NO_SCHEMA, schema(column("data", type)));
        }
    }

    @Test
    void useTopicSchemaIsCheckedLikeNoSchema() {
        assertCompatible(TOPIC_SCHEMA, schema(column("data", "STRING")));
        assertEquals(Optional.of("The table has no column named data, which a subscription without a schema writes"
                + " the message body to."), BigQueryMessageRows.incompatibility(schema(), TOPIC_SCHEMA));
    }

    @Test
    void aMissingDataColumnIsAMismatchWithoutASchema() {
        assertIncompatible(NO_SCHEMA, schema(column("payload", "STRING")), "no column named data");
        assertIncompatible(NO_SCHEMA, null, "no column named data");
        assertIncompatible(NO_SCHEMA, new TableSchema(), "no column named data");
    }

    @Test
    void aDataColumnOfAnotherTypeOrRepeatedIsAMismatch() {
        assertIncompatible(NO_SCHEMA, schema(column("data", "INTEGER")),
                "Column data must be of type BYTES, STRING or JSON, but it is INTEGER.");
        assertIncompatible(NO_SCHEMA, schema(column("data", "STRING", "REPEATED")), "Column data must not be REPEATED.");
    }

    @Test
    void namesMatchWithoutRegardToCase() {
        assertCompatible(NO_SCHEMA, schema(column("DATA", "STRING")));
        assertCompatible(METADATA, schema(column("Data", "BYTES"), column("Subscription_Name", "STRING"),
                column("Message_Id", "STRING"), column("PUBLISH_TIME", "TIMESTAMP"), column("Attributes", "JSON")));
    }

    @Test
    void anotherRequiredColumnIsAMismatchWithoutASchema() {
        assertIncompatible(NO_SCHEMA, schema(column("data", "STRING"), column("extra", "STRING", "REQUIRED")),
                "Column extra is REQUIRED");
        assertCompatible(NO_SCHEMA, schema(column("data", "STRING", "REQUIRED"), column("extra", "STRING")));
    }

    @Test
    void metadataColumnsAreNotExtraRequiredColumnsWhenMetadataIsWritten() {
        TableSchema schema = schema(column("data", "BYTES"), column("subscription_name", "STRING", "REQUIRED"),
                column("message_id", "STRING", "REQUIRED"), column("publish_time", "TIMESTAMP", "REQUIRED"),
                column("attributes", "JSON", "REQUIRED"));

        assertCompatible(METADATA, schema);
        assertIncompatible(NO_SCHEMA, schema, "Column subscription_name is REQUIRED");
    }

    @Test
    void metadataColumnsNeedTheirTypesAndMustNotBeRepeated() {
        assertIncompatible(METADATA, metadataSchema(column("subscription_name", "INTEGER")),
                "Column subscription_name must be of type STRING to hold metadata, but it is INTEGER.");
        assertIncompatible(METADATA, metadataSchema(column("message_id", "BYTES")),
                "Column message_id must be of type STRING");
        assertIncompatible(METADATA, metadataSchema(column("publish_time", "STRING")),
                "Column publish_time must be of type TIMESTAMP");
        assertIncompatible(METADATA, metadataSchema(column("attributes", "BYTES")),
                "Column attributes must be of type JSON or STRING");
        assertIncompatible(METADATA, metadataSchema(column("message_id", "STRING", "REPEATED")),
                "Column message_id must not be REPEATED.");
        assertCompatible(METADATA, metadataSchema(column("attributes", "STRING")));
    }

    @Test
    void aTableWithAllFourMetadataColumnsFits() {
        assertCompatible(METADATA, metadataSchema());
    }

    @ParameterizedTest
    @ValueSource(strings = {"subscription_name", "message_id", "publish_time", "attributes"})
    void aMetadataColumnTheTableLacksIsAnIncompatibility(String missing) {
        List<TableFieldSchema> columns = new ArrayList<>(List.of(column("data", "BYTES")));
        for (TableFieldSchema column : metadataColumns()) {
            if (!column.getName().equals(missing)) {
                columns.add(column);
            }
        }

        assertEquals(Optional.of("The table has no column " + missing + ", which write_metadata needs."),
                BigQueryMessageRows.incompatibility(new TableSchema(columns), METADATA));
    }

    @Test
    void theFirstMissingMetadataColumnInOrderIsReported() {
        assertIncompatible(METADATA, schema(column("data", "BYTES")), "no column subscription_name");
        assertIncompatible(METADATA, schema(column("data", "BYTES"), column("subscription_name", "STRING")),
                "no column message_id");
    }

    @Test
    void metadataColumnsAreIgnoredWhenMetadataIsNotWritten() {
        assertCompatible(NO_SCHEMA, schema(column("data", "BYTES"), column("message_id", "INTEGER")));
    }

    @Test
    void withTheTableSchemaColumnNamesMayUseOnlyLettersNumbersAndUnderscores() {
        assertCompatible(TABLE_SCHEMA, schema(column("order_id", "INTEGER"), column("Name2", "STRING", "REQUIRED")));
        assertIncompatible(TABLE_SCHEMA, schema(column("order-id", "INTEGER")), "Column name \"order-id\"");
        TableFieldSchema nested = column("address", "RECORD");
        nested.setFields(List.of(column("zip code", "STRING")));
        assertIncompatible(TABLE_SCHEMA, schema(nested), "Column name \"zip code\"");
    }

    @Test
    void withTheTableSchemaThereIsNoDataColumnRule() {
        assertCompatible(TABLE_SCHEMA, schema(column("order_id", "INTEGER")));
        assertCompatible(TABLE_SCHEMA, schema());
    }

    @Test
    void withTheTableSchemaAndMetadataTheMetadataColumnsAreStillChecked() {
        BigQueryExportConfig config = config(Map.of("table", "p.d.t", "useTableSchema", true, "writeMetadata", true));

        assertCompatible(config, metadataSchema(column("order_id", "INTEGER")));
        assertIncompatible(config, metadataSchema(column("order_id", "INTEGER"), column("message_id", "INTEGER")),
                "Column message_id must be of type STRING");
        assertIncompatible(config, schema(column("order_id", "INTEGER")), "no column subscription_name");
    }

    private static void assertCompatible(BigQueryExportConfig config, TableSchema schema) {
        Optional<String> problem = BigQueryMessageRows.incompatibility(schema, config);
        assertTrue(problem.isEmpty(), () -> "unexpected mismatch: " + problem.orElse(""));
    }

    private static void assertIncompatible(BigQueryExportConfig config, TableSchema schema, String expectedPart) {
        Optional<String> problem = BigQueryMessageRows.incompatibility(schema, config);
        assertTrue(problem.isPresent() && problem.get().contains(expectedPart),
                () -> "expected a mismatch containing <" + expectedPart + "> but was " + problem);
    }

    private static BigQueryExportConfig config(Map<String, Object> values) {
        return BigQueryExportConfig.fromRest(values);
    }

    private static List<TableFieldSchema> metadataColumns() {
        return List.of(column("subscription_name", "STRING"), column("message_id", "STRING"),
                column("publish_time", "TIMESTAMP"), column("attributes", "JSON"));
    }

    // A data column and the four metadata columns, where a given column replaces the one of its name.
    private static TableSchema metadataSchema(TableFieldSchema... overrides) {
        List<TableFieldSchema> columns = new ArrayList<>(List.of(column("data", "BYTES")));
        columns.addAll(metadataColumns());
        for (TableFieldSchema override : overrides) {
            columns.removeIf(existing -> existing.getName().equals(override.getName()));
            columns.add(override);
        }
        return new TableSchema(columns);
    }

    private static TableSchema schema(TableFieldSchema... columns) {
        return new TableSchema(new ArrayList<>(List.of(columns)));
    }

    private static TableFieldSchema column(String name, String type) {
        return column(name, type, null);
    }

    private static TableFieldSchema column(String name, String type, String mode) {
        TableFieldSchema column = new TableFieldSchema();
        column.setName(name);
        column.setType(type);
        column.setMode(mode);
        return column;
    }
}
