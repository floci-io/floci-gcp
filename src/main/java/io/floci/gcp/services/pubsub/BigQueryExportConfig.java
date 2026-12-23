package io.floci.gcp.services.pubsub;

import com.google.pubsub.v1.BigQueryConfig;
import io.floci.gcp.core.common.GcpException;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * A subscription's {@code bigquery_config} without its output-only {@code state}. It reads the known keys of a
 * request and nothing else, so a {@code state} a client sends is dropped, and {@link #toStored()} gives the
 * camelCase map the subscription store has always held.
 */
public final class BigQueryExportConfig {

    private static final Pattern DATASET_ID = Pattern.compile("[A-Za-z0-9_]+");
    // A project has no dot unless it is domain-scoped, {domain}:{project}, and then only in the domain.
    private static final Pattern PROJECT_ID = Pattern.compile("[^.:\\s]+|[^.:\\s]+(\\.[^.:\\s]+)*:[^.:\\s]+");

    /** The proto names of the fields a client can write, which an update mask can name below {@code bigquery_config}. */
    static final Set<String> WRITABLE_FIELDS = Set.of("table", "use_topic_schema", "use_table_schema",
            "write_metadata", "drop_unknown_fields", "service_account_email");

    static final BigQueryExportConfig EMPTY = new BigQueryExportConfig("", false, false, false, false, "");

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

    /**
     * Refuses a REST {@code bigquery_config} whose values have the wrong JSON type, the way Pub/Sub's REST front end
     * does. {@code configPath} is where the config sits in the request. Only a request is read this strictly: a
     * stored config is read by {@link #fromRest(Map)}, which takes what it finds.
     */
    static void requireRestTypes(Map<?, ?> values, String configPath) {
        for (Map.Entry<String, String> field : Map.of("table", "table", "serviceAccountEmail", "service_account_email")
                .entrySet()) {
            requireString(values.get(field.getKey()), configPath, field.getKey(), field.getValue());
        }
        for (Map.Entry<String, String> field : Map.of("useTopicSchema", "use_topic_schema",
                "useTableSchema", "use_table_schema", "writeMetadata", "write_metadata",
                "dropUnknownFields", "drop_unknown_fields").entrySet()) {
            requireBoolean(values.get(field.getKey()), configPath, field.getKey(), field.getValue());
        }
    }

    private static void requireString(Object value, String configPath, String jsonName, String protoName) {
        if (value == null || value instanceof String) {
            return;
        }
        throw wrongType(value, configPath, jsonName, protoName, "TYPE_STRING");
    }

    private static void requireBoolean(Object value, String configPath, String jsonName, String protoName) {
        if (value == null || value instanceof Boolean || "true".equals(value) || "false".equals(value)) {
            return;
        }
        throw wrongType(value, configPath, jsonName, protoName, "TYPE_BOOL");
    }

    private static GcpException wrongType(Object value, String configPath, String jsonName, String protoName,
            String type) {
        String path = configPath + "." + protoName;
        if (value instanceof Map<?, ?>) {
            return GcpException.invalidArgument("Invalid value at '" + path + "' (" + protoName
                    + "), Starting an object on a scalar field");
        }
        if (value instanceof List<?>) {
            return GcpException.invalidArgument("Invalid JSON payload received. Unknown name \"" + jsonName
                    + "\" at '" + configPath + "': Proto field is not repeating, cannot start list.");
        }
        String literal = value instanceof String ? "\"" + value + "\"" : String.valueOf(value);
        return GcpException.invalidArgument("Invalid value at '" + path + "' (" + type + "), " + literal);
    }

    /**
     * This config with the named fields ({@link #WRITABLE_FIELDS} names) taken from {@code sent}, and the rest as
     * it is.
     */
    BigQueryExportConfig with(Set<String> fields, BigQueryExportConfig sent) {
        return new BigQueryExportConfig(
                fields.contains("table") ? sent.table : table,
                fields.contains("use_topic_schema") ? sent.useTopicSchema : useTopicSchema,
                fields.contains("use_table_schema") ? sent.useTableSchema : useTableSchema,
                fields.contains("write_metadata") ? sent.writeMetadata : writeMetadata,
                fields.contains("drop_unknown_fields") ? sent.dropUnknownFields : dropUnknownFields,
                fields.contains("service_account_email") ? sent.serviceAccountEmail : serviceAccountEmail);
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
     * {@code example.com:p} keeps its dot, and also reads {@code project:dataset.table}. Any other separator in the
     * project, the dataset or the table is malformed.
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
        if (!PROJECT_ID.matcher(project).matches() || tableId.isBlank() || tableId.indexOf(':') >= 0
                || !DATASET_ID.matcher(dataset).matches()) {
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
