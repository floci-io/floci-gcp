package io.floci.gcp.services.cloudlogging;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.json.JsonPath;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * REST entries.write with more than one member of the LogEntry payload oneof. Bodies are raw JSON because the order
 * of the members matters.
 */
@QuarkusTest
class CloudLoggingPayloadOneofIntegrationTest {
    private static final String PARENT = "projects/test-project";
    private static final Map<String, String> MEMBERS = Map.of(
            "text", "\"textPayload\":\"t\"",
            "emptyText", "\"textPayload\":\"\"",
            "nullText", "\"textPayload\":null",
            "json", "\"jsonPayload\":{\"a\":1}",
            "emptyJson", "\"jsonPayload\":{}",
            "nullJson", "\"jsonPayload\":null",
            "audit", "\"protoPayload\":{\"@type\":\"type.googleapis.com/google.cloud.audit.AuditLog\","
                    + "\"methodName\":\"M\"}",
            "requestLog", "\"protoPayload\":{\"@type\":\"type.googleapis.com/google.appengine.logging.v1.RequestLog\"}",
            "nullProto", "\"protoPayload\":null");

    private String log;

    @BeforeEach
    void setUp() {
        log = PARENT + "/logs/oneof-" + UUID.randomUUID();
    }

    @ParameterizedTest
    @CsvSource({
            "text json, jsonPayload",
            "json text, textPayload",
            "json audit, protoPayload",
            "audit json, jsonPayload",
            "text audit, protoPayload",
            "audit text, textPayload",
            "text json audit, jsonPayload",
            "audit json text, jsonPayload",
            "emptyText json, jsonPayload",
            "text emptyJson, jsonPayload",
            "text requestLog, protoPayload",
            "nullText json audit, protoPayload"})
    void aSecondPayloadMemberIsRejected(String members, String rejected) {
        assertRejected(write(false, entry(members)), 0, rejected);
        assertTrue(list().getList("entries").isEmpty());
    }

    @ParameterizedTest
    @CsvSource({
            "nullText json, jsonPayload",
            "json nullText, jsonPayload",
            "text nullJson nullProto, textPayload",
            "nullText nullJson audit, protoPayload"})
    void aNullMemberIsUnset(String members, String kept) {
        write(false, entry(members)).statusCode(200);

        Map<String, Object> read = list().getMap("entries[0]");
        assertEquals(List.of(kept), read.keySet().stream().filter(name -> name.endsWith("Payload")).toList());
    }

    @Test
    void theErrorNamesTheEntryAndNoEntryIsWritten() {
        assertRejected(write(false, entry("text"), entry("text json")), 1, "jsonPayload");
        assertTrue(list().getList("entries").isEmpty());
    }

    @Test
    void aDryRunIsRejectedToo() {
        assertRejected(write(true, entry("text json")), 0, "jsonPayload");
    }

    private static String entry(String members) {
        return Arrays.stream(members.split(" ")).map(MEMBERS::get).collect(Collectors.joining(",", "{", "}"));
    }

    private ValidatableResponse write(boolean dryRun, String... entries) {
        return given().urlEncodingEnabled(false).contentType("application/json")
                .body("{\"logName\":\"" + log + "\",\"resource\":{\"type\":\"global\"},\"dryRun\":" + dryRun
                        + ",\"entries\":[" + String.join(",", entries) + "]}")
                .post("/v2/entries:write").then();
    }

    private static void assertRejected(ValidatableResponse response, int index, String member) {
        response.statusCode(400)
                .body("error.code", equalTo(400))
                .body("error.status", equalTo("INVALID_ARGUMENT"))
                .body("error.message", equalTo("Invalid value at 'entries[" + index
                        + "]' (oneof), oneof field 'payload' is already set. Cannot set '" + member + "'"));
    }

    private JsonPath list() {
        return given().urlEncodingEnabled(false).contentType("application/json")
                .body(Map.of("resourceNames", List.of(PARENT), "filter", "logName=\"" + log + "\""))
                .post("/v2/entries:list").then().statusCode(200).extract().jsonPath();
    }
}
