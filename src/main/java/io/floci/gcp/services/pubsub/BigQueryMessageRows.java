package io.floci.gcp.services.pubsub;

import io.floci.gcp.services.bigquery.model.TableFieldSchema;
import io.floci.gcp.services.bigquery.model.TableSchema;

import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * What a BigQuery subscription needs of its table. Only BigQuery's public model types are used, so that the
 * mapping of messages to rows can live here too.
 */
final class BigQueryMessageRows {

    private static final Pattern COLUMN_NAME = Pattern.compile("[A-Za-z0-9_]+");
    private static final Set<String> DATA_TYPES = Set.of("BYTES", "STRING", "JSON");
    private static final Set<String> ATTRIBUTES_TYPES = Set.of("STRING", "JSON");
    private static final String DATA = "data";
    private static final String SUBSCRIPTION_NAME = "subscription_name";
    private static final String MESSAGE_ID = "message_id";
    private static final String PUBLISH_TIME = "publish_time";
    private static final String ATTRIBUTES = "attributes";
    private static final Set<String> METADATA_COLUMNS =
            Set.of(SUBSCRIPTION_NAME, MESSAGE_ID, PUBLISH_TIME, ATTRIBUTES);

    private BigQueryMessageRows() {}

    /**
     * Why the schema does not fit the config, or empty when it does. {@code use_topic_schema} is the same as no
     * schema, since the schema of the topic is not compared here. Names match without regard to case, as BigQuery
     * does.
     */
    static Optional<String> incompatibility(TableSchema schema, BigQueryExportConfig config) {
        List<TableFieldSchema> columns = schema == null || schema.getFields() == null ? List.of() : schema.getFields();
        if (config.useTableSchema()) {
            for (TableFieldSchema column : columns) {
                Optional<String> badName = badName(column);
                if (badName.isPresent()) {
                    return badName;
                }
            }
        } else {
            Optional<String> data = dataColumnProblem(columns);
            if (data.isPresent()) {
                return data;
            }
        }
        if (config.writeMetadata()) {
            Optional<String> metadata = metadataProblem(columns);
            if (metadata.isPresent()) {
                return metadata;
            }
        }
        if (!config.useTableSchema()) {
            for (TableFieldSchema column : columns) {
                if (isRequired(column) && !DATA.equalsIgnoreCase(column.getName())
                        && !(config.writeMetadata() && isMetadataColumn(column.getName()))) {
                    return Optional.of("Column " + column.getName() + " is REQUIRED, but a message without a schema"
                            + " writes only its data" + (config.writeMetadata() ? " and metadata" : "") + ".");
                }
            }
        }
        return Optional.empty();
    }

    private static Optional<String> badName(TableFieldSchema column) {
        if (column.getName() == null || !COLUMN_NAME.matcher(column.getName()).matches()) {
            return Optional.of("Column name \"" + column.getName() + "\" must use only letters, numbers and"
                    + " underscores to be written from the message fields.");
        }
        if (column.getFields() != null) {
            for (TableFieldSchema child : column.getFields()) {
                Optional<String> nested = badName(child);
                if (nested.isPresent()) {
                    return nested;
                }
            }
        }
        return Optional.empty();
    }

    private static Optional<String> dataColumnProblem(List<TableFieldSchema> columns) {
        TableFieldSchema data = find(columns, DATA);
        if (data == null) {
            return Optional.of("The table has no column named data, which a subscription without a schema writes"
                    + " the message body to.");
        }
        if (isRepeated(data)) {
            return Optional.of("Column data must not be REPEATED.");
        }
        if (!DATA_TYPES.contains(typeOf(data))) {
            return Optional.of("Column data must be of type BYTES, STRING or JSON, but it is " + data.getType() + ".");
        }
        return Optional.empty();
    }

    private static Optional<String> metadataProblem(List<TableFieldSchema> columns) {
        Optional<String> problem = metadataColumnProblem(columns, SUBSCRIPTION_NAME, Set.of("STRING"));
        if (problem.isEmpty()) {
            problem = metadataColumnProblem(columns, MESSAGE_ID, Set.of("STRING"));
        }
        if (problem.isEmpty()) {
            problem = metadataColumnProblem(columns, PUBLISH_TIME, Set.of("TIMESTAMP"));
        }
        if (problem.isEmpty()) {
            problem = metadataColumnProblem(columns, ATTRIBUTES, ATTRIBUTES_TYPES);
        }
        return problem;
    }

    // With write_metadata the table must have every metadata column, each of the right type and not REPEATED.
    private static Optional<String> metadataColumnProblem(List<TableFieldSchema> columns, String name,
            Set<String> types) {
        TableFieldSchema column = find(columns, name);
        if (column == null) {
            return Optional.of("The table has no column " + name + ", which write_metadata needs.");
        }
        if (isRepeated(column)) {
            return Optional.of("Column " + name + " must not be REPEATED.");
        }
        if (!types.contains(typeOf(column))) {
            return Optional.of("Column " + name + " must be of type " + String.join(" or ", types.stream().sorted()
                    .toList()) + " to hold metadata, but it is " + column.getType() + ".");
        }
        return Optional.empty();
    }

    private static TableFieldSchema find(List<TableFieldSchema> columns, String name) {
        return columns.stream().filter(column -> name.equalsIgnoreCase(column.getName())).findFirst().orElse(null);
    }

    private static boolean isMetadataColumn(String name) {
        return name != null && METADATA_COLUMNS.contains(name.toLowerCase(Locale.ROOT));
    }

    private static boolean isRepeated(TableFieldSchema column) {
        return "REPEATED".equalsIgnoreCase(column.getMode());
    }

    private static boolean isRequired(TableFieldSchema column) {
        return "REQUIRED".equalsIgnoreCase(column.getMode());
    }

    private static String typeOf(TableFieldSchema column) {
        return column.getType() == null ? "" : column.getType().toUpperCase(Locale.ROOT);
    }
}
