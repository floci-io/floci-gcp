package io.floci.gcp.services.cloudlogging;

import io.floci.gcp.services.cloudlogging.model.StoredLogEntry;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

class BigQueryLogRowsServiceTest {

    @Test
    void tableNamesFollowTheExportDocumentationExamples() {
        assertEquals("syslog_20170523", BigQueryLogRows.tableId(entry("syslog", "2017-05-23T10:00:00Z"), false));
        assertEquals("syslog", BigQueryLogRows.tableId(entry("syslog", "2017-05-23T10:00:00Z"), true));
        assertEquals("apache_access_20170101", BigQueryLogRows.tableId(entry("apache-access", "2017-01-01T00:00:00Z"), false));
        assertEquals("compute_googleapis_com_activity_log_20171231",
                BigQueryLogRows.tableId(entry("compute.googleapis.com%2Factivity_log", "2017-12-31T23:59:59Z"), false));
        assertEquals("export_errors_20171231", BigQueryLogRows.errorsTableId(entry("x", "2017-12-31T23:59:59Z"), false));
        assertEquals("export_errors", BigQueryLogRows.errorsTableId(entry("x", "2017-12-31T23:59:59Z"), true));
    }

    @Test
    void rowsKeepLogEntryNamesAndNormalizeUserAndPayloadKeys() {
        StoredLogEntry entry = entry("app", "2026-11-17T10:00:00Z");
        entry.setInsertId("abc");
        entry.setLabels(Map.of("Env", "prod"));
        entry.setResourceLabels(Map.of("project_id", "p"));
        entry.setJsonPayload(Map.of("Status-Code", 200, "_hidden", "x", "foo%%", "y", "nested", Map.of("Inner.Key", true)));

        Map<String, Object> row = BigQueryLogRows.row(entry);

        assertEquals("abc", row.get("insertId"));
        assertEquals("DEFAULT", row.get("severity"));
        assertEquals(Map.of("type", "global", "labels", Map.of("project_id", "p")), row.get("resource"));
        assertEquals(Map.of("env", "prod"), row.get("labels"));
        @SuppressWarnings("unchecked")
        Map<String, Object> payload = (Map<String, Object>) row.get("jsonPayload");
        assertEquals(200, payload.get("status_code"));
        assertEquals("x", payload.get("hidden"));
        assertEquals("y", payload.get("foo__"));
        assertEquals(Map.of("inner_key", true), payload.get("nested"));
        assertFalse(row.containsKey("textPayload"));
    }

    @Test
    void schemaInferenceAndAdditiveMergeReportTypeChanges() {
        StoredLogEntry first = entry("app", "2026-11-17T10:00:00Z");
        first.setJsonPayload(Map.of("count", 3, "tags", List.of("a", "b")));
        List<Map<String, Object>> schema = schema(first).orElseThrow();
        assertTrue(schema.contains(Map.of("name", "timestamp", "type", "TIMESTAMP", "mode", "NULLABLE")));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> payload = (List<Map<String, Object>>) schema.stream()
                .filter(field -> field.get("name").equals("jsonPayload")).findFirst().orElseThrow().get("fields");
        assertTrue(payload.contains(Map.of("name", "count", "type", "FLOAT", "mode", "NULLABLE")));
        assertTrue(payload.contains(Map.of("name", "tags", "type", "STRING", "mode", "REPEATED")));

        StoredLogEntry added = entry("app", "2026-11-17T10:00:00Z");
        added.setJsonPayload(Map.of("count", 4.5, "user", "u"));
        Optional<List<Map<String, Object>>> merged = BigQueryLogRows.merge(schema, schema(added).orElseThrow(),
                new StringBuilder(), "");
        assertTrue(merged.isPresent());
        assertTrue(merged.get().toString().contains("name=user"));

        StoredLogEntry changed = entry("app", "2026-11-17T10:00:00Z");
        changed.setJsonPayload(Map.of("count", "three"));
        StringBuilder conflict = new StringBuilder();
        assertTrue(BigQueryLogRows.merge(schema, schema(changed).orElseThrow(), conflict, "").isEmpty());
        assertTrue(conflict.toString().contains("jsonPayload.count"), conflict.toString());
    }

    @Test
    void arrayColumnsCoverTheKeysOfEveryItem() {
        StoredLogEntry entry = entry("app", "2026-11-17T10:00:00Z");
        entry.setJsonPayload(Map.of("items", List.of(Map.of("a", 1), Map.of("b", "two"))));

        Map<String, Object> items = field(jsonPayloadFields(schema(entry).orElseThrow()), "items");

        assertEquals("RECORD", items.get("type"));
        assertEquals("REPEATED", items.get("mode"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> children = (List<Map<String, Object>>) items.get("fields");
        assertEquals(List.of(Map.of("name", "a", "type", "FLOAT", "mode", "NULLABLE"),
                Map.of("name", "b", "type", "STRING", "mode", "NULLABLE")), children);
    }

    @Test
    void arraysMixingItemTypesOrHoldingArraysHaveNoSchema() {
        StoredLogEntry mixed = entry("app", "2026-11-17T10:00:00Z");
        mixed.setJsonPayload(Map.of("items", List.of(Map.of("a", 1), Map.of("a", "one"))));
        StringBuilder conflict = new StringBuilder();
        assertTrue(BigQueryLogRows.schema(BigQueryLogRows.row(mixed), conflict).isEmpty());
        assertTrue(conflict.toString().contains("jsonPayload.items.a"), conflict.toString());

        StoredLogEntry nested = entry("app", "2026-11-17T10:00:00Z");
        nested.setJsonPayload(Map.of("matrix", List.of(List.of(1, 2))));
        conflict = new StringBuilder();
        assertTrue(BigQueryLogRows.schema(BigQueryLogRows.row(nested), conflict).isEmpty());
        assertTrue(conflict.toString().contains("jsonPayload.matrix"), conflict.toString());
    }

    @Test
    void nullsAndEmptyValuesAreLeftOutOfTheRowSoEveryRowKeyHasAColumn() {
        StoredLogEntry entry = entry("app", "2026-11-17T10:00:00Z");
        Map<String, Object> payload = new HashMap<>();
        payload.put("message", "ok");
        payload.put("optional", null);
        payload.put("empty", Map.of());
        payload.put("none", List.of());
        payload.put("sparse", Arrays.asList(null, "x"));
        entry.setJsonPayload(payload);

        Map<String, Object> row = BigQueryLogRows.row(entry);

        assertEquals(Map.of("message", "ok", "sparse", List.of("x")), row.get("jsonPayload"));
        assertEquals(List.of("message", "sparse"),
                jsonPayloadFields(schema(entry).orElseThrow()).stream().map(field -> (String) field.get("name"))
                        .sorted().toList());

        StoredLogEntry onlyNulls = entry("app", "2026-11-17T10:00:00Z");
        Map<String, Object> nulls = new HashMap<>();
        nulls.put("optional", null);
        onlyNulls.setJsonPayload(nulls);
        assertFalse(BigQueryLogRows.row(onlyNulls).containsKey("jsonPayload"));
    }

    @Test
    void auditPayloadsUseTheShortenedAuditLogNamesAndKeepTheirFieldNames() {
        StoredLogEntry entry = entry("cloudaudit.googleapis.com%2Factivity", "2026-11-17T10:00:00Z");
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("@type", "type.googleapis.com/google.cloud.audit.AuditLog");
        payload.put("methodName", "SetIamPolicy");
        payload.put("authenticationInfo", Map.of("principalEmail", "user@example.com"));
        payload.put("requestMetadata", Map.of("requestAttributes", Map.of("headers", Map.of("X-Forwarded-For", "a"))));
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("@type", "type.googleapis.com/google.iam.v1.SetIamPolicyRequest");
        request.put("resource", "projects/p");
        payload.put("request", request);
        payload.put("response", Map.of("etag", "BwX"));
        payload.put("metadata", Map.of("Reason", "x"));
        payload.put("serviceData", Map.of("@type", "type.googleapis.com/google.iam.v1.logging.AuditData",
                "policyDelta", Map.of("bindingDeltas", List.of(Map.of("action", "ADD")))));
        entry.setProtoPayload(payload);
        entry.setOperation(Map.of("id", "op", "first", true));

        Map<String, Object> row = BigQueryLogRows.row(entry);

        assertEquals("cloudaudit_googleapis_com_activity_20261117", BigQueryLogRows.tableId(entry, false));
        assertFalse(row.containsKey("protoPayload"));
        assertEquals(Map.of("id", "op", "first", true), row.get("operation"));
        @SuppressWarnings("unchecked")
        Map<String, Object> audit = (Map<String, Object>) row.get("protopayload_auditlog");
        assertEquals(List.of("methodName", "authenticationInfo", "requestMetadata", "requestJson", "responseJson",
                "metadataJson", "servicedata_v1_iam"), List.copyOf(audit.keySet()));
        assertEquals(Map.of("principalEmail", "user@example.com"), audit.get("authenticationInfo"));
        assertEquals(Map.of("requestAttributes", Map.of("headers", Map.of("X_Forwarded_For", "a"))),
                audit.get("requestMetadata"));
        assertEquals("{\"@type\":\"type.googleapis.com/google.iam.v1.SetIamPolicyRequest\",\"resource\":\"projects/p\"}",
                audit.get("requestJson"));
        assertEquals("{\"Reason\":\"x\"}", audit.get("metadataJson"));
        assertEquals(Map.of("policyDelta", Map.of("bindingDeltas", List.of(Map.of("action", "ADD")))),
                audit.get("servicedata_v1_iam"));
    }

    @Test
    void serviceDataTypesAreShortenedAsTheAuditLogsTableSays() {
        assertEquals("servicedata_v1_bigquery",
                BigQueryLogRows.serviceDataColumn("type.googleapis.com/google.cloud.bigquery.logging.v1.AuditData"));
        assertEquals("servicedata_v1_iam_admin",
                BigQueryLogRows.serviceDataColumn("type.googleapis.com/google.iam.admin.v1.AuditData"));
        assertEquals("servicedata_v1_appengine",
                BigQueryLogRows.serviceDataColumn("type.googleapis.com/google.appengine.v1.AuditData"));
        assertEquals("servicedata_google_example_v1_auditdata",
                BigQueryLogRows.serviceDataColumn("type.googleapis.com/google.example.v1.AuditData"));
    }

    private static Optional<List<Map<String, Object>>> schema(StoredLogEntry entry) {
        return BigQueryLogRows.schema(BigQueryLogRows.row(entry), new StringBuilder());
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> jsonPayloadFields(List<Map<String, Object>> schema) {
        return (List<Map<String, Object>>) field(schema, "jsonPayload").get("fields");
    }

    private static Map<String, Object> field(List<Map<String, Object>> fields, String name) {
        return fields.stream().filter(field -> field.get("name").equals(name)).findFirst().orElseThrow();
    }

    private static StoredLogEntry entry(String logId, String timestamp) {
        StoredLogEntry entry = new StoredLogEntry();
        entry.setLogName("projects/test-project/logs/" + logId);
        entry.setResourceType("global");
        entry.setTimestamp(timestamp);
        entry.setReceiveTimestamp(timestamp);
        return entry;
    }
}
