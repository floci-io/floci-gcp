package io.floci.gcp.services.cloudlogging;

import com.google.cloud.audit.AuditLog;
import com.google.cloud.audit.AuthenticationInfo;
import com.google.cloud.audit.AuthorizationInfo;
import com.google.cloud.audit.RequestMetadata;
import com.google.logging.v2.LogEntryOperation;
import com.google.protobuf.Any;
import com.google.protobuf.Struct;
import com.google.protobuf.Timestamp;
import com.google.protobuf.Value;
import com.google.rpc.Status;
import com.google.rpc.context.AttributeContext;
import io.floci.gcp.core.common.GcpException;
import io.floci.gcp.services.cloudlogging.model.StoredLogEntry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class SinkLogEntryFilterTest {
    @Test
    void booleanGroupingImplicitConjunctionAndOrPrecedenceMatchLogging() {
        StoredLogEntry entry = entry();
        assertTrue(SinkLogEntryFilter.parse("severity>=ERROR\nresource.type=global").test(entry));
        assertTrue(SinkLogEntryFilter.parse("(severity=ERROR OR severity=WARNING) AND NOT labels.env=dev").test(entry));
        assertFalse(SinkLogEntryFilter.parse("severity=DEBUG AND severity=ERROR OR resource.type=global").test(entry));
        assertTrue(SinkLogEntryFilter.parse("textPayload:\"AND OR NOT\"").test(entry));
        assertFalse(SinkLogEntryFilter.parse("labels.absent!=value").test(entry));
        assertTrue(SinkLogEntryFilter.parse("NOT labels.absent=value").test(entry));
    }

    @Test
    void jsonAndResourceLabelsAreEvaluatedWithoutInternalFields() {
        StoredLogEntry entry = entry();
        assertTrue(SinkLogEntryFilter.parse("jsonPayload.count>=2 AND jsonPayload.nested.\"a.b\"=yes").test(entry));
        assertTrue(SinkLogEntryFilter.parse("jsonPayload.items=second").test(entry));
        assertTrue(SinkLogEntryFilter.parse("jsonPayload.count:* AND resource.labels.\"project_id\"=source").test(entry));
        assertFalse(SinkLogEntryFilter.parse("jsonPayload.count<2").test(entry));
        assertTrue(SinkLogEntryFilter.parse("timestamp>=\"2026-10-20T00:00:00Z\"").test(entry));
        assertTrue(SinkLogEntryFilter.parse("labels.env=PROD").test(entry));
        assertTrue(SinkLogEntryFilter.parse("textPayload:\"quoted \\\"value\\\"\"").test(entry));
    }

    @Test
    void unsupportedExpressionsNeverFallThroughToMatchAll() {
        for (String filter : List.of("httpRequest.status=500", "sample(insertId, 0.5)",
                "textPayload=~\"secret.*\"", "severity=ERROR OR", "labels.env=prod garbage",
                "(severity=ERROR", "textPayload=\"unterminated", "jsonPayload..field=1", "sequence=1", "labels.env=:", "labels.env=\"prod\"garbage")) {
            assertThrows(RuntimeException.class, () -> SinkLogEntryFilter.parse(filter), filter);
        }
    }

    @Test
    void invalidSeverityAndTimestampOperandsAreRejectedAsInvalidArguments() {
        for (String filter : List.of("severity=bogus", "severity>=", "timestamp>=\"yesterday\"",
                "receiveTimestamp<2026-13-01", "log_id(app)", "log_id(\"app\"", "log_id(\"app\", \"b\")")) {
            GcpException error = assertThrows(GcpException.class, () -> SinkLogEntryFilter.parse(filter), filter);
            assertEquals("INVALID_ARGUMENT", error.getGcpStatus(), filter);
        }
    }

    @Test
    void logIdMatchesTheUrlDecodedLogIdOfTheEntry() {
        StoredLogEntry entry = entry();
        entry.setLogName("projects/p/logs/cloudaudit.googleapis.com%2Factivity");
        assertTrue(SinkLogEntryFilter.parse("log_id(\"cloudaudit.googleapis.com/activity\")").test(entry));
        assertTrue(SinkLogEntryFilter.parse("severity=ERROR log_id(\"cloudaudit.googleapis.com/activity\")")
                .test(entry));
        assertFalse(SinkLogEntryFilter.parse("log_id(\"cloudaudit.googleapis.com%2Factivity\")").test(entry));
        assertFalse(SinkLogEntryFilter.parse("log_id(\"cloudaudit.googleapis.com\")").test(entry));
        assertTrue(SinkLogEntryFilter.parse("NOT log_id(\"app\") OR log_id(\"app\")").test(entry));
        entry.setLogName("folders/123/logs/app");
        assertTrue(SinkLogEntryFilter.parse("log_id(\"app\")").test(entry));
    }

    @Test
    void auditLogPayloadAndOperationFieldsAreEvaluated() {
        StoredLogEntry entry = auditEntry();
        entry.setOperation(ProtoPayloads.operationFromProto(LogEntryOperation.newBuilder().setId("operation-1")
                .setProducer("compute.googleapis.com").setFirst(true).build()));
        assertTrue(SinkLogEntryFilter.parse("protoPayload.methodName=\"SetIamPolicy\"").test(entry));
        assertTrue(SinkLogEntryFilter.parse(
                "protoPayload.\"@type\"=\"type.googleapis.com/google.cloud.audit.AuditLog\"").test(entry));
        assertTrue(SinkLogEntryFilter.parse("protoPayload.authenticationInfo.principalEmail:example.com").test(entry));
        assertTrue(SinkLogEntryFilter.parse(
                "protoPayload.authorizationInfo.permission=\"resourcemanager.projects.setIamPolicy\"").test(entry));
        assertTrue(SinkLogEntryFilter.parse("protoPayload.authorizationInfo.granted=true").test(entry));
        assertTrue(SinkLogEntryFilter.parse("protoPayload.status:* AND NOT protoPayload.status.code:*").test(entry));
        assertTrue(SinkLogEntryFilter.parse("protoPayload.request.resource=project-1").test(entry));
        assertTrue(SinkLogEntryFilter.parse(
                "protoPayload.requestMetadata.requestAttributes.headers.\"x-goog-api-client\":gl-java").test(entry));
        assertTrue(SinkLogEntryFilter.parse("operation.first=true AND operation.producer=compute.googleapis.com")
                .test(entry));
        assertFalse(SinkLogEntryFilter.parse("operation.last=true").test(entry));
        assertFalse(SinkLogEntryFilter.parse("protoPayload.methodName=CreateSink").test(entry));
        assertFalse(SinkLogEntryFilter.parse("jsonPayload.methodName:*").test(entry));
    }

    @Test
    void auditLogInt64FieldsCompareAsNumbers() {
        StoredLogEntry entry = auditEntry();
        assertEquals("10", ((Map<?, ?>) entry.getProtoPayload()).get("numResponseItems"));
        assertTrue(SinkLogEntryFilter.parse("protoPayload.numResponseItems>2").test(entry));
        assertTrue(SinkLogEntryFilter.parse("protoPayload.numResponseItems>=9").test(entry));
        assertFalse(SinkLogEntryFilter.parse("protoPayload.numResponseItems<2").test(entry));
        assertTrue(SinkLogEntryFilter.parse("protoPayload.numResponseItems=10").test(entry));
        assertTrue(SinkLogEntryFilter.parse("protoPayload.numResponseItems=\"10\"").test(entry));
        assertFalse(SinkLogEntryFilter.parse("protoPayload.numResponseItems!=10").test(entry));
        assertTrue(SinkLogEntryFilter.parse("protoPayload.requestMetadata.requestAttributes.size>100").test(entry));
        assertTrue(SinkLogEntryFilter.parse("protoPayload.requestMetadata.requestAttributes.size>999").test(entry));
        assertFalse(SinkLogEntryFilter.parse("protoPayload.requestMetadata.requestAttributes.size<200").test(entry));
        // A value that does not convert to the field's integer type fails the comparison.
        for (String value : List.of("10.5", "ten", "99999999999999999999")) {
            String filter = "protoPayload.numResponseItems<" + value;
            assertFalse(SinkLogEntryFilter.parse(filter).test(entry), filter);
            assertTrue(SinkLogEntryFilter.parse("NOT " + filter).test(entry), filter);
        }
    }

    @Test
    void auditLogTimestampFieldsCompareAsInstants() {
        StoredLogEntry entry = auditEntry();
        String time = "protoPayload.requestMetadata.requestAttributes.time";
        assertTrue(SinkLogEntryFilter.parse(time + ">\"2026-01-01T00:00:05Z\"").test(entry));
        assertFalse(SinkLogEntryFilter.parse(time + "<=\"2026-01-01T00:00:05Z\"").test(entry));
        assertTrue(SinkLogEntryFilter.parse(time + "<\"2026-01-01T00:00:06Z\"").test(entry));
        assertTrue(SinkLogEntryFilter.parse(time + "=\"2026-01-01T00:00:05.500000000Z\"").test(entry));
        assertTrue(SinkLogEntryFilter.parse(time + "=\"2025-12-31T16:00:05.5-08:00\"").test(entry));
        assertTrue(SinkLogEntryFilter.parse(time + ">=\"2026-01-01\"").test(entry));
        assertFalse(SinkLogEntryFilter.parse(time + ">\"not a time\"").test(entry));
        assertTrue(SinkLogEntryFilter.parse("NOT " + time + ">\"not a time\"").test(entry));
    }

    @Test
    void auditLogEnumFieldsCompareByNameAndOrderByNumber() {
        StoredLogEntry entry = auditEntry();
        String type = "protoPayload.authorizationInfo.permissionType";
        assertTrue(SinkLogEntryFilter.parse(type + "=ADMIN_WRITE").test(entry));
        assertTrue(SinkLogEntryFilter.parse(type + "=admin_write").test(entry));
        assertFalse(SinkLogEntryFilter.parse(type + "!=ADMIN_WRITE").test(entry));
        // PERMISSION_TYPE_UNSPECIFIED is 0 and ADMIN_WRITE is 2, the reverse of their order as text.
        assertTrue(SinkLogEntryFilter.parse(type + ">PERMISSION_TYPE_UNSPECIFIED").test(entry));
        assertTrue(SinkLogEntryFilter.parse(type + "<DATA_READ").test(entry));
        assertFalse(SinkLogEntryFilter.parse(type + "=ADMIN").test(entry));
        assertFalse(SinkLogEntryFilter.parse(type + "=2").test(entry));
        assertTrue(SinkLogEntryFilter.parse("NOT " + type + "=ADMIN").test(entry));
    }

    @Test
    void presenceDistinguishesExplicitJsonNullFromMissingFields() {
        StoredLogEntry entry = entry();
        Map<String, Object> payload = new HashMap<>();
        payload.put("presentNull", null);
        payload.put("items", List.of(Map.of("nested", "exists")));
        entry.setJsonPayload(payload);
        assertTrue(SinkLogEntryFilter.parse("jsonPayload.presentNull:*").test(entry));
        assertFalse(SinkLogEntryFilter.parse("NOT jsonPayload.presentNull:*").test(entry));
        assertFalse(SinkLogEntryFilter.parse("jsonPayload.missing:*").test(entry));
        assertTrue(SinkLogEntryFilter.parse("jsonPayload.items.nested:*").test(entry));
    }

    @Test
    void defaultedScalarStringsDifferFromMissingMapFields() {
        StoredLogEntry entry = entry();
        assertTrue(SinkLogEntryFilter.parse("trace=\"\" AND spanId=\"\"").test(entry));
        assertFalse(SinkLogEntryFilter.parse("trace!=\"\"").test(entry));
        assertFalse(SinkLogEntryFilter.parse("labels.missing=\"\"").test(entry));
        assertFalse(SinkLogEntryFilter.parse("trace:*").test(entry));
        assertThrows(RuntimeException.class, () -> SinkLogEntryFilter.parse("severity:*"));
    }

    @Test
    void incompatibleValuesAreFalseWithinBooleanExpressionsAndArrays() {
        StoredLogEntry entry = entry();
        for (Object value : List.of(1, true, Map.of("nested", "match"))) {
            entry.setJsonPayload(Map.of("kind", value));
            assertFalse(SinkLogEntryFilter.parse("jsonPayload.kind=match").test(entry));
            assertFalse(SinkLogEntryFilter.parse("jsonPayload.kind!=match").test(entry));
            assertTrue(SinkLogEntryFilter.parse("jsonPayload.kind=match OR severity=ERROR").test(entry));
            assertTrue(SinkLogEntryFilter.parse("NOT jsonPayload.kind=match").test(entry));
        }
        entry.setJsonPayload(Map.of("kind", List.of(Map.of("nested", "match"), 1, true, "match")));
        assertTrue(SinkLogEntryFilter.parse("jsonPayload.kind=match").test(entry));
    }

    @Test
    void stringsUseUnicodeNfkcCaseFoldingForEveryComparison() {
        StoredLogEntry entry = entry();
        entry.setTextPayload("Straße");
        assertTrue(SinkLogEntryFilter.parse("textPayload=STRASSE").test(entry));
        assertTrue(SinkLogEntryFilter.parse("textPayload:STRASSE").test(entry));
        assertTrue(SinkLogEntryFilter.parse("textPayload>=STRASSE AND textPayload<=STRASSE").test(entry));
        assertFalse(SinkLogEntryFilter.parse("textPayload!=STRASSE").test(entry));
        entry.setTextPayload("ＦＯＯ\u00adΣς");
        assertTrue(SinkLogEntryFilter.parse("textPayload=\"fooσσ\"").test(entry));
    }

    @ParameterizedTest
    @ValueSource(strings = {"1", "true"})
    void containmentOnlyMatchesStringsInMixedJsonValues(String expected) {
        StoredLogEntry entry = entry();
        String filter = "jsonPayload.kind:" + expected;
        for (Object value : List.of(1, true, Map.of("nested", expected))) {
            entry.setJsonPayload(Map.of("kind", value));
            assertFalse(SinkLogEntryFilter.parse(filter).test(entry));
            assertTrue(SinkLogEntryFilter.parse(filter + " OR severity=ERROR").test(entry));
            assertTrue(SinkLogEntryFilter.parse("NOT " + filter).test(entry));
        }
        entry.setJsonPayload(Map.of("kind", List.of(1, true, "a" + expected)));
        assertTrue(SinkLogEntryFilter.parse(filter).test(entry));
    }

    /**
     * The query language documents {@code Z} and {@code +hh:mm} offsets, and the Python client's
     * {@code list_entries()} writes its default time filter with {@code %z}, as {@code +0000}. Each names the same
     * instant.
     */
    @ParameterizedTest
    @ValueSource(strings = {"timestamp", "receiveTimestamp"})
    void timestampOffsetsAreReadWithOrWithoutTheirColon(String field) {
        StoredLogEntry entry = entry();
        entry.setTimestamp("2026-10-20T04:00:00Z");
        entry.setReceiveTimestamp("2026-10-20T04:00:00Z");
        for (String operand : List.of("2026-10-20T04:00:00Z", "2026-10-20T04:00:00.000000+0000",
                "2026-10-20T04:00:00+00:00", "2026-10-20T00:00:00-0400", "2026-10-20T00:00:00-04:00",
                "2026-10-20T09:30:00.000+0530", "2026-10-20t04:00:00z")) {
            assertTrue(SinkLogEntryFilter.parse(field + "=\"" + operand + "\"").test(entry), operand);
            assertFalse(SinkLogEntryFilter.parse(field + ">\"" + operand + "\"").test(entry), operand);
        }
        assertTrue(SinkLogEntryFilter.parse(field + ">=\"2026-10-20T03:59:59.999999-0000\"").test(entry));
        assertFalse(SinkLogEntryFilter.parse(field + "<\"2026-10-20T00:00:00-0400\"").test(entry));
        StoredLogEntry leapSecond = entry();
        leapSecond.setTimestamp("2016-12-31T23:59:59Z");
        leapSecond.setReceiveTimestamp("2016-12-31T23:59:59Z");
        for (String operator : List.of("=", "<", ">")) {
            assertEquals(SinkLogEntryFilter.parse(field + operator + "\"2016-12-31T23:59:60+00:00\"").test(leapSecond),
                    SinkLogEntryFilter.parse(field + operator + "\"2016-12-31T23:59:60+0000\"").test(leapSecond),
                    operator);
        }
        for (String invalid : List.of("2026-10-20T04:00:00+000", "2026-10-20T04:00:00+00:0",
                "2026-10-20T04:00:00+2400", "2026-10-20T04:00:00+0000junk", "2026-02-30T12:00:00+0000",
                "2026-13-01T00:00:00+0000", "2026-10-20T04:00+0000", "2026-10-20T04:00Z")) {
            GcpException error = assertThrows(GcpException.class,
                    () -> SinkLogEntryFilter.parse(field + "=\"" + invalid + "\""), invalid);
            assertEquals("INVALID_ARGUMENT", error.getGcpStatus(), invalid);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"timestamp", "receiveTimestamp"})
    void dateOnlyTimestampComparisonsUseUtcMidnight(String field) {
        StoredLogEntry entry = entry();
        for (String timestamp : List.of("2026-10-19T23:59:59.999999999Z", "2026-10-20T00:00:00Z",
                "2026-10-20T00:00:00.000000001Z")) {
            entry.setTimestamp(timestamp);
            entry.setReceiveTimestamp(timestamp);
            for (String operator : List.of("=", "!=", "<", "<=", ">", ">=")) {
                assertEquals(SinkLogEntryFilter.parse(field + operator + "\"2026-10-20T00:00:00Z\"").test(entry),
                        SinkLogEntryFilter.parse(field + operator + "\"2026-10-20\"").test(entry));
            }
            assertEquals(SinkLogEntryFilter.parse(field + "=\"2026-10-19T17:00:00-07:00\"").test(entry),
                    SinkLogEntryFilter.parse(field + "=\"2026-10-20\"").test(entry));
        }
        for (String invalid : List.of("2026-02-30", "2026-13-01", "2026-10-20junk")) {
            assertThrows(RuntimeException.class, () -> SinkLogEntryFilter.parse(field + "=\"" + invalid + "\""));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"=", "!=", "<", "<=", ">", ">=", ":"})
    void operatorTypeMatrixPreservesAtomicComparisonResults(String operator) {
        StoredLogEntry entry = entry();
        for (ComparisonCase comparison : List.of(
                new ComparisonCase("Straße", "STRASSE", true, true),
                new ComparisonCase(1, "1", true, false),
                new ComparisonCase(true, "true", true, false),
                new ComparisonCase(Map.of("nested", "STRASSE"), "STRASSE", false, false),
                new ComparisonCase(null, "STRASSE", false, false),
                new ComparisonCase(List.of(Map.of("nested", "STRASSE"), "Straße"), "STRASSE", true, true))) {
            Map<String, Object> payload = new HashMap<>();
            payload.put("kind", comparison.value());
            entry.setJsonPayload(payload);
            boolean matches = comparison.comparable() && switch (operator) {
                case "=", "<=", ">=" -> true;
                case ":" -> comparison.contains();
                default -> false;
            };
            String filter = "jsonPayload.kind" + operator + comparison.expected();
            assertEquals(matches, SinkLogEntryFilter.parse(filter).test(entry), filter + " against " + comparison.value());
            assertEquals(!matches, SinkLogEntryFilter.parse("NOT " + filter).test(entry));
            assertTrue(SinkLogEntryFilter.parse(filter + " OR severity=ERROR").test(entry));
            assertTrue(SinkLogEntryFilter.parse("jsonPayload.kind:*").test(entry));
        }
    }

    private record ComparisonCase(Object value, String expected, boolean comparable, boolean contains) {}

    private static StoredLogEntry auditEntry() {
        AuditLog audit = AuditLog.newBuilder()
                .setServiceName("cloudresourcemanager.googleapis.com")
                .setMethodName("SetIamPolicy")
                .setNumResponseItems(10)
                .setStatus(Status.getDefaultInstance())
                .setAuthenticationInfo(AuthenticationInfo.newBuilder().setPrincipalEmail("admin@example.com"))
                .addAuthorizationInfo(AuthorizationInfo.newBuilder()
                        .setPermission("resourcemanager.projects.setIamPolicy").setGranted(true)
                        .setPermissionType(AuthorizationInfo.PermissionType.ADMIN_WRITE))
                .setRequestMetadata(RequestMetadata.newBuilder().setCallerIp("203.0.113.7")
                        .setRequestAttributes(AttributeContext.Request.newBuilder()
                                .setTime(Timestamp.newBuilder().setSeconds(Instant.parse("2026-01-01T00:00:05Z")
                                        .getEpochSecond()).setNanos(500_000_000))
                                .setSize(1000)
                                .putHeaders("x-goog-api-client", "gl-java/25")))
                .setRequest(Struct.newBuilder().putFields("resource",
                        Value.newBuilder().setStringValue("project-1").build()))
                .build();
        StoredLogEntry entry = entry();
        entry.setJsonPayload(null);
        entry.setProtoPayload(ProtoPayloads.fromAny(Any.pack(audit)));
        return entry;
    }

    private static StoredLogEntry entry() {
        StoredLogEntry entry = new StoredLogEntry();
        entry.setSeverity("ERROR");
        entry.setResourceType("global");
        entry.setResourceLabels(Map.of("project_id", "source"));
        entry.setLabels(Map.of("env", "prod"));
        entry.setTimestamp("2026-10-20T01:00:00Z");
        entry.setTextPayload("AND OR NOT and quoted \"value\"");
        entry.setJsonPayload(Map.of("count", 2, "nested", Map.of("a.b", "yes"), "items", List.of("first", "second")));
        return entry;
    }
}
