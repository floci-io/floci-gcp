package io.floci.gcp.services.pubsub;

import com.google.pubsub.v1.BigQueryConfig;
import io.floci.gcp.core.common.GcpException;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * A subscription's {@code bigquery_config} without its output-only {@code state}. It reads the known keys of a
 * request and nothing else, so a {@code state} a client sends is dropped, and {@link #toStored()} gives the
 * camelCase map the subscription store has always held.
 */
public final class BigQueryExportConfig {

    private static final Pattern DATASET_ID = Pattern.compile("[A-Za-z0-9_]+");

    private final String table;
    private final boolean useTopicSchema;
    private final boolean useTableSchema;
    private final boolean writeMetadata;
    private final boolean dropUnknownFields;
    private final String serviceAccountEmail;

    private BigQueryExportConfig(String table, boolean useTopicSchema, boolean useTableSchema,
            boolean writeMetadata, boolean dropUnknownFields, String serviceAccountEmail) {
        this.table = table;
        this.useTopicSchema = useTopicSchema;
        this.useTableSchema = useTableSchema;
        this.writeMetadata = writeMetadata;
        this.dropUnknownFields = dropUnknownFields;
        this.serviceAccountEmail = serviceAccountEmail;
    }

    /** The project, dataset and table a {@code table} string names. */
    public record TableRef(String project, String dataset, String table) {}

    static BigQueryExportConfig fromProto(BigQueryConfig config) {
        return new BigQueryExportConfig(config.getTable(), config.getUseTopicSchema(), config.getUseTableSchema(),
                config.getWriteMetadata(), config.getDropUnknownFields(), config.getServiceAccountEmail());
    }

    /** Reads a REST body or a stored config, which use the same camelCase keys. */
    static BigQueryExportConfig fromRest(Map<?, ?> values) {
        return new BigQueryExportConfig(
                text(values.get("table")),
                flag(values.get("useTopicSchema")),
                flag(values.get("useTableSchema")),
                flag(values.get("writeMetadata")),
                flag(values.get("dropUnknownFields")),
                text(values.get("serviceAccountEmail")));
    }

    /** The config as the subscription store holds it: only what is set, so an empty config is an empty map. */
    Map<String, Object> toStored() {
        Map<String, Object> stored = new LinkedHashMap<>();
        if (!table.isEmpty()) {
            stored.put("table", table);
        }
        if (useTopicSchema) {
            stored.put("useTopicSchema", true);
        }
        if (useTableSchema) {
            stored.put("useTableSchema", true);
        }
        if (writeMetadata) {
            stored.put("writeMetadata", true);
        }
        if (dropUnknownFields) {
            stored.put("dropUnknownFields", true);
        }
        if (!serviceAccountEmail.isEmpty()) {
            stored.put("serviceAccountEmail", serviceAccountEmail);
        }
        return stored;
    }

    String table() { return table; }

    boolean useTopicSchema() { return useTopicSchema; }

    boolean useTableSchema() { return useTableSchema; }

    boolean writeMetadata() { return writeMetadata; }

    boolean dropUnknownFields() { return dropUnknownFields; }

    String serviceAccountEmail() { return serviceAccountEmail; }

    /** INVALID_ARGUMENT when both schema options are on or the table string is malformed. */
    void requireValid() {
        if (useTopicSchema && useTableSchema) {
            throw GcpException.invalidArgument(
                    "bigquery_config.use_topic_schema and bigquery_config.use_table_schema cannot both be true.");
        }
        tableRef();
    }

    /**
     * Splits {@code project.dataset.table} on its last two dots, so a domain-scoped project such as
     * {@code example.com:p} keeps its dot, and also reads {@code project:dataset.table}.
     */
    TableRef tableRef() {
        int tableStart = table.lastIndexOf('.');
        int datasetStart = Math.max(table.lastIndexOf('.', tableStart - 1), table.lastIndexOf(':', tableStart - 1));
        if (tableStart < 0 || datasetStart < 1) {
            throw malformedTable();
        }
        String project = table.substring(0, datasetStart);
        String dataset = table.substring(datasetStart + 1, tableStart);
        String tableId = table.substring(tableStart + 1);
        if (project.isBlank() || tableId.isBlank() || !DATASET_ID.matcher(dataset).matches()) {
            throw malformedTable();
        }
        return new TableRef(project, dataset, tableId);
    }

    private GcpException malformedTable() {
        return GcpException.invalidArgument("bigquery_config.table \"" + table
                + "\" is not valid. Expected the form {projectId}.{datasetId}.{tableId}.");
    }

    private static String text(Object value) {
        return value == null ? "" : value.toString();
    }

    private static boolean flag(Object value) {
        return value instanceof Boolean bool ? bool : value != null && Boolean.parseBoolean(value.toString());
    }
}
