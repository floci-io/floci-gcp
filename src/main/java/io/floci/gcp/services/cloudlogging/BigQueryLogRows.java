package io.floci.gcp.services.cloudlogging;

import io.floci.gcp.core.common.JacksonConfig;
import io.floci.gcp.services.cloudlogging.model.StoredLogEntry;
import tools.jackson.databind.ObjectMapper;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * The BigQuery shape of exported log entries. LogEntry field names are kept as they are; the keys
 * of labels, resource labels and JSON payloads are lowercased, unsupported characters become
 * {@code _}, leading underscores are removed and names are capped at 128 characters. An AuditLog
 * {@code protoPayload} becomes the {@code protopayload_auditlog} column, its fields keeping their
 * names, as the "Audit Logs fields" section of
 * https://docs.cloud.google.com/logging/docs/export/bigquery names them. Schemas are plain maps in
 * the BigQuery REST {@code TableFieldSchema} shape.
 */
final class BigQueryLogRows {
    static final String ERRORS_TABLE = "export_errors";
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("uuuuMMdd").withZone(ZoneOffset.UTC);
    private static final int MAX_NAME = 128;
    private static final String TYPE_PREFIX = "type.googleapis.com/";
    private static final ObjectMapper JSON = JacksonConfig.jsonMapper();

    /** The documented "Original [TYPE]" to "Modified [TYPE]" shortenings for audit log payloads. */
    private static final Map<String, String> AUDIT_TYPES = Map.ofEntries(
            Map.entry("google.cloud.audit.AuditLog", "AuditLog"),
            Map.entry("google.appengine.legacy.AuditData", "legacy.appengine"),
            Map.entry("google.appengine.v1alpha.AuditData", "v1alpha.appengine"),
            Map.entry("google.appengine.v1beta.AuditData", "v1beta.appengine"),
            Map.entry("google.appengine.v1beta4.AuditData", "v1beta4.appengine"),
            Map.entry("google.appengine.v1beta5.AuditData", "v1beta5.appengine"),
            Map.entry("google.appengine.v1.AuditData", "v1.appengine"),
            Map.entry("google.cloud.bigquery.logging.v1.AuditData", "v1.bigquery"),
            Map.entry("google.iam.v1.logging.AuditData", "v1.iam"),
            Map.entry("google.iam.admin.v1.AuditData", "v1.iam.admin"),
            Map.entry("google.type.Money", "money"));

    private BigQueryLogRows() {}

    /** {@code syslog_20170523}, or {@code syslog} for partitioned tables; {@code -}, {@code .} and {@code /} become {@code _}. */
    static String tableId(StoredLogEntry entry, boolean partitioned) {
        String encoded = entry.getLogName().substring(entry.getLogName().indexOf("/logs/") + "/logs/".length());
        String log = URLDecoder.decode(encoded.replace("+", "%2B"), StandardCharsets.UTF_8)
                .replaceAll("[^A-Za-z0-9_]", "_");
        return partitioned ? log : log + "_" + DAY.format(Instant.parse(entry.getTimestamp()));
    }

    static String errorsTableId(StoredLogEntry entry, boolean partitioned) {
        return partitioned ? ERRORS_TABLE : ERRORS_TABLE + "_" + DAY.format(Instant.parse(entry.getTimestamp()));
    }

    static Map<String, Object> row(StoredLogEntry entry) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("logName", entry.getLogName());
        Map<String, Object> resource = new LinkedHashMap<>();
        resource.put("type", entry.getResourceType() == null ? "global" : entry.getResourceType());
        putIfPresent(resource, "labels", entry.getResourceLabels());
        row.put("resource", resource);
        putIfPresent(row, "timestamp", entry.getTimestamp());
        putIfPresent(row, "receiveTimestamp", entry.getReceiveTimestamp());
        row.put("severity", entry.getSeverity() == null ? "DEFAULT" : entry.getSeverity());
        putIfPresent(row, "insertId", entry.getInsertId());
        putIfPresent(row, "trace", entry.getTrace());
        putIfPresent(row, "spanId", entry.getSpanId());
        putIfPresent(row, "labels", entry.getLabels());
        putIfPresent(row, "textPayload", entry.getTextPayload());
        if (entry.getJsonPayload() instanceof Map<?, ?> json) {
            putIfPresent(row, "jsonPayload", json);
        }
        if (entry.getProtoPayload() instanceof Map<?, ?> proto) {
            putKept(row, "protopayload_" + normalizeName(auditType(proto.get("@type"))), auditLog(proto));
        }
        if (entry.getOperation() != null) {
            putKept(row, "operation", value(entry.getOperation(), false));
        }
        return row;
    }

    /** {@code protoPayload.serviceData}'s column: {@code servicedata_v1_iam} for IAM's AuditData. */
    static String serviceDataColumn(Object type) {
        return "servicedata_" + normalizeName(auditType(type));
    }

    private static String auditType(Object type) {
        String name = String.valueOf(type);
        String unprefixed = name.startsWith(TYPE_PREFIX) ? name.substring(TYPE_PREFIX.length()) : name;
        return AUDIT_TYPES.getOrDefault(unprefixed, unprefixed);
    }

    /**
     * The {@code @type} is carried by the column name; {@code request}, {@code response} and {@code metadata}
     * "are treated as JSON data" in {@code requestJson}, {@code responseJson} and {@code metadataJson}; a typed
     * {@code serviceData} gets its shortened type appended, like the payload.
     */
    private static Map<String, Object> auditLog(Map<?, ?> payload) {
        Map<String, Object> audit = new LinkedHashMap<>();
        payload.forEach((key, value) -> {
            String name = String.valueOf(key);
            switch (name) {
                case "@type" -> { }
                case "request", "response", "metadata" -> {
                    if (value != null) {
                        audit.put(name + "Json", JSON.writeValueAsString(value));
                    }
                }
                case "serviceData" -> {
                    if (value instanceof Map<?, ?> data) {
                        Map<Object, Object> fields = new LinkedHashMap<>(data);
                        fields.remove("@type");
                        putKept(audit, serviceDataColumn(data.get("@type")), value(fields, false));
                    }
                }
                default -> putKept(audit, fieldName(name), value(value, false));
            }
        });
        return audit.isEmpty() ? null : audit;
    }

    /**
     * The schema a row implies. Numbers are FLOAT, so integral and fractional values share a column,
     * and an array's element type merges the fields of all its items. Returns empty when the row
     * cannot be described by one schema (array items of different types, or an array of arrays).
     */
    static Optional<List<Map<String, Object>>> schema(Map<String, Object> row, StringBuilder conflict) {
        return fields(row, true, "", conflict);
    }

    /**
     * Adds the fields {@code addition} has and {@code existing} lacks. Returns empty when a field
     * both define has a different type or mode, which real Logging writes to the error table.
     */
    static Optional<List<Map<String, Object>>> merge(List<Map<String, Object>> existing,
            List<Map<String, Object>> addition, StringBuilder conflict, String path) {
        List<Map<String, Object>> merged = new ArrayList<>();
        Map<String, Map<String, Object>> byName = new LinkedHashMap<>();
        existing.forEach(field -> byName.put((String) field.get("name"), field));
        for (Map<String, Object> field : existing) {
            merged.add(new LinkedHashMap<>(field));
        }
        for (Map<String, Object> field : addition) {
            String name = (String) field.get("name");
            Map<String, Object> current = byName.get(name);
            if (current == null) {
                merged.add(field);
                continue;
            }
            if (!current.get("type").equals(field.get("type")) || !mode(current).equals(mode(field))) {
                conflict.append("Field ").append(path).append(name).append(" has type ").append(current.get("type"))
                        .append(" (").append(mode(current)).append(") but the log entry has ")
                        .append(field.get("type")).append(" (").append(mode(field)).append(")");
                return Optional.empty();
            }
            if ("RECORD".equals(field.get("type"))) {
                Optional<List<Map<String, Object>>> nested = merge(fields(current), fields(field), conflict,
                        path + name + ".");
                if (nested.isEmpty()) {
                    return Optional.empty();
                }
                Map<String, Object> replaced = new LinkedHashMap<>(current);
                replaced.put("fields", nested.get());
                merged.set(merged.indexOf(current), replaced);
            }
        }
        return Optional.of(merged);
    }

    static List<Map<String, Object>> errorsSchema() {
        List<Map<String, Object>> fields = new ArrayList<>();
        for (String name : List.of("logEntry", "schemaErrorDetail", "sink", "logName")) {
            fields.add(leaf(name, "STRING", "NULLABLE"));
        }
        fields.add(leaf("timestamp", "TIMESTAMP", "NULLABLE"));
        fields.add(leaf("receiveTimestamp", "TIMESTAMP", "NULLABLE"));
        for (String name : List.of("severity", "insertId", "trace", "resourceType")) {
            fields.add(leaf(name, "STRING", "NULLABLE"));
        }
        return fields;
    }

    static String normalizeName(String name) {
        return fieldName(name.toLowerCase(Locale.ROOT));
    }

    /** The character rules alone, for LogEntry and AuditLog fields, whose names are kept. */
    private static String fieldName(String name) {
        String normalized = name.replaceAll("[^A-Za-z0-9_]", "_").replaceFirst("^_+", "");
        return normalized.length() > MAX_NAME ? normalized.substring(0, MAX_NAME) : normalized;
    }

    /** Nulls, empty objects and empty arrays cannot define a column, so the row leaves them out. */
    private static Map<String, Object> keys(Map<?, ?> value, boolean lowercase) {
        Map<String, Object> normalized = new LinkedHashMap<>();
        value.forEach((key, child) -> {
            String name = lowercase ? normalizeName(String.valueOf(key)) : fieldName(String.valueOf(key));
            Object kept = value(child, lowercase);
            if (!name.isEmpty() && kept != null) {
                normalized.put(name, kept);
            }
        });
        return normalized;
    }

    private static Object value(Object value, boolean lowercase) {
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> normalized = keys(map, lowercase);
            return normalized.isEmpty() ? null : normalized;
        }
        if (value instanceof List<?> list) {
            List<Object> normalized = new ArrayList<>();
            for (Object item : list) {
                Object kept = value(item, lowercase);
                if (kept != null) {
                    normalized.add(kept);
                }
            }
            return normalized.isEmpty() ? null : normalized;
        }
        return value;
    }

    private static Optional<List<Map<String, Object>>> fields(Map<?, ?> values, boolean topLevel, String path,
            StringBuilder conflict) {
        List<Map<String, Object>> fields = new ArrayList<>();
        for (Map.Entry<?, ?> value : values.entrySet()) {
            Optional<Map<String, Object>> field = field(String.valueOf(value.getKey()), value.getValue(), topLevel,
                    path, conflict);
            if (field.isEmpty()) {
                return Optional.empty();
            }
            fields.add(field.get());
        }
        return Optional.of(fields);
    }

    private static Optional<Map<String, Object>> field(String name, Object value, boolean topLevel, String path,
            StringBuilder conflict) {
        if (topLevel && (name.equals("timestamp") || name.equals("receiveTimestamp"))) {
            return Optional.of(leaf(name, "TIMESTAMP", "NULLABLE"));
        }
        if (value instanceof Map<?, ?> map) {
            return fields(map, false, path + name + ".", conflict).map(children -> {
                Map<String, Object> record = leaf(name, "RECORD", "NULLABLE");
                record.put("fields", children);
                return record;
            });
        }
        if (value instanceof List<?> list) {
            return element(name, list, path, conflict).map(element -> {
                element.put("mode", "REPEATED");
                return element;
            });
        }
        return Optional.of(leaf(name, scalarType(value), "NULLABLE"));
    }

    /** One element field covering every item, so a later item's extra keys get their own columns. */
    private static Optional<Map<String, Object>> element(String name, List<?> items, String path,
            StringBuilder conflict) {
        Map<String, Object> element = null;
        for (Object item : items) {
            if (item instanceof List<?>) {
                conflict.append("Field ").append(path).append(name).append(" is an array of arrays");
                return Optional.empty();
            }
            Optional<Map<String, Object>> itemField = field(name, item, false, path, conflict);
            if (itemField.isEmpty()) {
                return Optional.empty();
            }
            if (element == null) {
                element = itemField.get();
                continue;
            }
            Optional<List<Map<String, Object>>> merged = merge(List.of(element), List.of(itemField.get()), conflict,
                    path);
            if (merged.isEmpty()) {
                return Optional.empty();
            }
            element = merged.get().getFirst();
        }
        return Optional.of(element);
    }

    private static String scalarType(Object value) {
        if (value instanceof Boolean) {
            return "BOOLEAN";
        }
        if (value instanceof Number) {
            return "FLOAT";
        }
        return "STRING";
    }

    private static Map<String, Object> leaf(String name, String type, String mode) {
        Map<String, Object> field = new LinkedHashMap<>();
        field.put("name", name);
        field.put("type", type);
        field.put("mode", mode);
        return field;
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> fields(Map<String, Object> field) {
        Object fields = field.get("fields");
        return fields instanceof List<?> list ? (List<Map<String, Object>>) list : List.of();
    }

    private static String mode(Map<String, Object> field) {
        Object mode = field.get("mode");
        return mode == null ? "NULLABLE" : (String) mode;
    }

    private static void putIfPresent(Map<String, Object> row, String name, String value) {
        if (value != null && !value.isEmpty()) {
            row.put(name, value);
        }
    }

    private static void putKept(Map<String, Object> row, String name, Object value) {
        if (!name.isEmpty() && value != null) {
            row.put(name, value);
        }
    }

    private static void putIfPresent(Map<String, Object> row, String name, Map<?, ?> value) {
        if (value != null) {
            Map<String, Object> normalized = keys(value, true);
            if (!normalized.isEmpty()) {
                row.put(name, normalized);
            }
        }
    }
}
