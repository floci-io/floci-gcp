package io.floci.gcp.services.bigquery;

import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.emptyOrNullString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class BigQueryRestIntegrationTest {

    private static final String PROJECT = "bq-rest-it";
    private static final String BASE = "/bigquery/v2/projects/" + PROJECT;

    private static String queryJobId;

    @Test
    @Order(0)
    void datasetAccessEntriesRoundTripOverTheWire() {
        // The hashicorp/google provider writes access[] on create and reads it
        // back on every refresh. If the emulator drops it, `terraform plan`
        // reports a permanent diff on a resource nobody changed.
        given()
                .contentType("application/json")
                .body("""
                        {"datasetReference": {"datasetId": "ds_access"},
                         "access": [
                           {"role": "READER", "userByEmail": "analyst@example.com"},
                           {"role": "READER", "groupByEmail": "team@example.com"},
                           {"role": "WRITER", "specialGroup": "projectWriters"},
                           {"role": "READER", "iamMember": "serviceAccount:svc@example.iam.gserviceaccount.com"},
                           {"role": "READER", "domain": "example.com"}]}
                        """)
                .when().post(BASE + "/datasets")
                .then()
                .statusCode(200)
                .body("access", hasSize(5))
                .body("access[0].userByEmail", equalTo("analyst@example.com"));

        // A GET is the call the provider actually makes on refresh.
        given()
                .when().get(BASE + "/datasets/ds_access")
                .then()
                .statusCode(200)
                .body("access", hasSize(5))
                .body("access[1].groupByEmail", equalTo("team@example.com"))
                .body("access[2].specialGroup", equalTo("projectWriters"))
                .body("access[3].iamMember",
                        equalTo("serviceAccount:svc@example.iam.gserviceaccount.com"))
                .body("access[4].domain", equalTo("example.com"));

        // PATCH omitting access[] must not clear it. The provider PATCHes
        // when only an unrelated attribute such as friendlyName changes.
        given()
                .contentType("application/json")
                .body("""
                        {"friendlyName": "Access DS"}
                        """)
                .when().patch(BASE + "/datasets/ds_access")
                .then()
                .statusCode(200)
                .body("friendlyName", equalTo("Access DS"))
                .body("access", hasSize(5));

        // PATCH carrying access[] replaces it wholesale.
        given()
                .contentType("application/json")
                .body("""
                        {"access": [{"role": "OWNER", "userByEmail": "owner@example.com"}]}
                        """)
                .when().patch(BASE + "/datasets/ds_access")
                .then()
                .statusCode(200)
                .body("access", hasSize(1))
                .body("access[0].role", equalTo("OWNER"));

        // PUT is a full replacement, so an omitted access[] is a cleared one.
        given()
                .contentType("application/json")
                .body("""
                        {"friendlyName": "Replaced"}
                        """)
                .when().put(BASE + "/datasets/ds_access")
                .then()
                .statusCode(200)
                .body("access", nullValue());
    }

    @Test
    @Order(0)
    void updateModeOverTheWireProtectsTheAclOnAMetadataOnlyWrite() {
        given()
                .contentType("application/json")
                .body("""
                        {"datasetReference": {"datasetId": "ds_mode"},
                         "description": "original",
                         "access": [{"role": "READER", "userByEmail": "analyst@example.com"}]}
                        """)
                .when().post(BASE + "/datasets")
                .then().statusCode(200).body("access", hasSize(1));

        // A PUT is a full replacement, so without updateMode this body would
        // clear the ACL. That is the case the parameter exists for.
        given()
                .contentType("application/json")
                .body("""
                        {"friendlyName": "metadata only"}
                        """)
                .when().put(BASE + "/datasets/ds_mode?updateMode=UPDATE_METADATA")
                .then()
                .statusCode(200)
                .body("friendlyName", equalTo("metadata only"))
                .body("description", nullValue())
                .body("access", hasSize(1));

        // UPDATE_ACL is the mirror: the ACL is replaced, metadata is untouched.
        given()
                .contentType("application/json")
                .body("""
                        {"access": [{"role": "OWNER", "userByEmail": "owner@example.com"}]}
                        """)
                .when().put(BASE + "/datasets/ds_mode?updateMode=UPDATE_ACL")
                .then()
                .statusCode(200)
                .body("friendlyName", equalTo("metadata only"))
                .body("access[0].role", equalTo("OWNER"));

        // An unknown value is rejected rather than guessed at.
        given()
                .contentType("application/json")
                .body("{}")
                .when().put(BASE + "/datasets/ds_mode?updateMode=UPDATE_SOMETHING")
                .then().statusCode(400);
    }

    @Test
    @Order(0)
    void nestedAccessVariantsRoundTripOverTheWire() {
        given()
                .contentType("application/json")
                .body("""
                        {"datasetReference": {"datasetId": "ds_nested"},
                         "access": [
                           {"view": {"projectId": "p", "datasetId": "d", "tableId": "auth_view"}},
                           {"routine": {"projectId": "p", "datasetId": "d", "routineId": "auth_routine"}},
                           {"dataset": {"dataset": {"projectId": "p", "datasetId": "linked"},
                                        "targetTypes": ["VIEWS"]}}]}
                        """)
                .when().post(BASE + "/datasets")
                .then().statusCode(200);

        given()
                .when().get(BASE + "/datasets/ds_nested")
                .then()
                .statusCode(200)
                .body("access", hasSize(3))
                .body("access[0].view.tableId", equalTo("auth_view"))
                .body("access[1].routine.routineId", equalTo("auth_routine"))
                .body("access[2].dataset.dataset.datasetId", equalTo("linked"))
                .body("access[2].dataset.targetTypes[0]", equalTo("VIEWS"));
    }

    @Test
    @Order(0)
    void accessConditionRoundTripsOverTheWire() {
        // A conditional binding is what google_bigquery_dataset emits for an
        // access block with a condition {}. The provider sends all four Expr
        // fields and reads them back, so dropping any of them is a permanent
        // diff on an ACL that otherwise looks right.
        given()
                .contentType("application/json")
                .body("""
                        {"datasetReference": {"datasetId": "ds_condition"},
                         "access": [
                           {"role": "READER",
                            "userByEmail": "analyst@example.com",
                            "condition": {
                              "expression": "request.time < timestamp('2030-01-01T00:00:00Z')",
                              "title": "expires_2030",
                              "description": "temporary access for the analyst",
                              "location": "dataset.tf:12"}},
                           {"role": "OWNER", "userByEmail": "owner@example.com"}]}
                        """)
                .when().post(BASE + "/datasets")
                .then()
                .statusCode(200)
                .body("access", hasSize(2));

        given()
                .when().get(BASE + "/datasets/ds_condition")
                .then()
                .statusCode(200)
                .body("access[0].condition.expression",
                        equalTo("request.time < timestamp('2030-01-01T00:00:00Z')"))
                .body("access[0].condition.title", equalTo("expires_2030"))
                .body("access[0].condition.description",
                        equalTo("temporary access for the analyst"))
                .body("access[0].condition.location", equalTo("dataset.tf:12"))
                // an unconditional entry stays unconditional rather than
                // growing an empty condition object
                .body("access[1].condition", nullValue());

        // The provider also sends condition on update, not only on create.
        given()
                .contentType("application/json")
                .body("""
                        {"access": [
                           {"role": "WRITER",
                            "userByEmail": "analyst@example.com",
                            "condition": {"expression": "request.time < timestamp('2031-01-01T00:00:00Z')",
                                          "title": "expires_2031"}}]}
                        """)
                .when().patch(BASE + "/datasets/ds_condition")
                .then()
                .statusCode(200)
                .body("access", hasSize(1))
                .body("access[0].condition.title", equalTo("expires_2031"))
                .body("access[0].condition.description", nullValue());
    }

    @Test
    @Order(1)
    void createDatasetAndTableWireShapes() {
        given()
                .contentType("application/json")
                .body("""
                        {"datasetReference": {"datasetId": "ds1"}, "friendlyName": "DS One"}
                        """)
                .when().post(BASE + "/datasets")
                .then()
                .statusCode(200)
                .body("kind", equalTo("bigquery#dataset"))
                .body("id", equalTo(PROJECT + ":ds1"))
                .body("datasetReference.projectId", equalTo(PROJECT));

        // Duplicate → 409 with legacy reason "duplicate"
        given()
                .contentType("application/json")
                .body("""
                        {"datasetReference": {"datasetId": "ds1"}}
                        """)
                .when().post(BASE + "/datasets")
                .then()
                .statusCode(409)
                .body("error.errors[0].reason", equalTo("duplicate"));

        given()
                .contentType("application/json")
                .body("""
                        {"tableReference": {"tableId": "t1"},
                         "schema": {"fields": [
                            {"name": "name", "type": "STRING"},
                            {"name": "age", "type": "INT64"},
                            {"name": "tags", "type": "STRING", "mode": "REPEATED"}]}}
                        """)
                .when().post(BASE + "/datasets/ds1/tables")
                .then()
                .statusCode(200)
                .body("kind", equalTo("bigquery#table"))
                .body("id", equalTo(PROJECT + ":ds1.t1"))
                .body("type", equalTo("TABLE"))
                .body("schema.fields[1].type", equalTo("INTEGER"))
                .body("schema.fields[0].mode", equalTo("NULLABLE"));
    }

    @Test
    @Order(2)
    void insertAllValidRowsAndPerRowErrors() {
        given()
                .contentType("application/json")
                .body("""
                        {"rows": [
                            {"json": {"name": "ana", "age": 30, "tags": ["a", "b"]}},
                            {"json": {"name": "bo", "age": 25, "tags": []}}]}
                        """)
                .when().post(BASE + "/datasets/ds1/tables/t1/insertAll")
                .then()
                .statusCode(200)
                .body("kind", equalTo("bigquery#tableDataInsertAllResponse"))
                .body("insertErrors", nullValue());

        // Unknown field without ignoreUnknownValues → HTTP 200 + per-row error
        given()
                .contentType("application/json")
                .body("""
                        {"rows": [{"json": {"name": "x", "bogus": 1}}]}
                        """)
                .when().post(BASE + "/datasets/ds1/tables/t1/insertAll")
                .then()
                .statusCode(200)
                .body("insertErrors", hasSize(1))
                .body("insertErrors[0].index", equalTo(0))
                .body("insertErrors[0].errors[0].reason", equalTo("invalid"));
    }

    @Test
    @Order(3)
    void tableDataListEncodesRowsAndPages() {
        given()
                .queryParam("maxResults", 1)
                .when().get(BASE + "/datasets/ds1/tables/t1/data")
                .then()
                .statusCode(200)
                .body("kind", equalTo("bigquery#tableDataList"))
                .body("totalRows", equalTo("2"))
                .body("rows", hasSize(1))
                .body("rows[0].f[0].v", equalTo("ana"))
                .body("rows[0].f[1].v", equalTo("30"))
                .body("rows[0].f[2].v[0].v", equalTo("a"))
                .body("pageToken", notNullValue());

        // maxResults=0 must return zero rows (Job.waitFor contract)
        given()
                .queryParam("maxResults", 0)
                .when().get(BASE + "/datasets/ds1/tables/t1/data")
                .then()
                .statusCode(200)
                .body("totalRows", equalTo("2"))
                .body("rows", nullValue());
    }

    @Test
    @Order(3)
    void tableDataPageTokenRetainsRequestedPageSize() {
        given()
                .contentType("application/json")
                .body("""
                        {"tableReference": {"tableId": "t_paging"},
                         "schema": {"fields": [{"name": "name", "type": "STRING"}]}}
                        """)
                .when().post(BASE + "/datasets/ds1/tables")
                .then().statusCode(200);
        given()
                .contentType("application/json")
                .body("""
                        {"rows": [
                            {"json": {"name": "first"}},
                            {"json": {"name": "second"}},
                            {"json": {"name": "third"}}]}
                        """)
                .when().post(BASE + "/datasets/ds1/tables/t_paging/insertAll")
                .then().statusCode(200);

        String firstToken = given()
                .queryParam("maxResults", 1)
                .when().get(BASE + "/datasets/ds1/tables/t_paging/data")
                .then()
                .statusCode(200)
                .body("rows", hasSize(1))
                .body("rows[0].f[0].v", equalTo("first"))
                .extract().path("pageToken");

        String secondToken = given()
                .queryParam("pageToken", firstToken)
                .when().get(BASE + "/datasets/ds1/tables/t_paging/data")
                .then()
                .statusCode(200)
                .body("rows", hasSize(1))
                .body("rows[0].f[0].v", equalTo("second"))
                .extract().path("pageToken");

        given()
                .queryParam("pageToken", secondToken)
                .when().get(BASE + "/datasets/ds1/tables/t_paging/data")
                .then()
                .statusCode(200)
                .body("rows", hasSize(1))
                .body("rows[0].f[0].v", equalTo("third"))
                .body("pageToken", nullValue());
    }

    @Test
    @Order(4)
    void queryFastPathReturnsCompleteResponse() {
        queryJobId = given()
                .contentType("application/json")
                .body("""
                        {"query": "SELECT name FROM ds1.t1 WHERE age = 30", "useLegacySql": false}
                        """)
                .when().post(BASE + "/queries")
                .then()
                .statusCode(200)
                .body("kind", equalTo("bigquery#queryResponse"))
                .body("jobComplete", equalTo(true))
                .body("schema.fields", hasSize(1))
                .body("totalRows", equalTo("1"))
                .body("rows[0].f[0].v", equalTo("ana"))
                .body("jobReference.projectId", equalTo(PROJECT))
                .extract().path("jobReference.jobId");
    }

    @Test
    @Order(5)
    void getQueryResultsAndJobCarryDestinationTable() {
        given()
                .when().get(BASE + "/queries/" + queryJobId)
                .then()
                .statusCode(200)
                .body("kind", equalTo("bigquery#getQueryResultsResponse"))
                .body("jobComplete", equalTo(true))
                .body("totalRows", equalTo("1"));

        given()
                .when().get(BASE + "/jobs/" + queryJobId)
                .then()
                .statusCode(200)
                .body("kind", equalTo("bigquery#job"))
                .body("status.state", equalTo("DONE"))
                .body("configuration.query.destinationTable.datasetId", equalTo("_floci_anon"))
                .body("statistics.creationTime", notNullValue());
    }

    @Test
    @Order(6)
    void copyJobRoundTripsConfigurationAndCopiesRows() {
        given()
                .contentType("application/json")
                .body("""
                        {"jobReference": {"jobId": "copy-rest", "location": "US"},
                         "configuration": {"copy": {
                           "sourceTable": {"projectId": "bq-rest-it", "datasetId": "ds1", "tableId": "t1"},
                           "destinationTable": {"projectId": "bq-rest-it", "datasetId": "ds1", "tableId": "t1_copy"},
                           "createDisposition": "CREATE_IF_NEEDED",
                           "writeDisposition": "WRITE_EMPTY"}}}
                        """)
                .when().post(BASE + "/jobs")
                .then()
                .statusCode(200)
                .body("status.state", equalTo("DONE"))
                .body("status.errorResult", nullValue())
                .body("configuration.jobType", equalTo("COPY"))
                .body("configuration.copy.sourceTable.tableId", equalTo("t1"))
                .body("configuration.copy.destinationTable.tableId", equalTo("t1_copy"))
                .body("statistics.copy.copiedRows", equalTo("2"));

        given().when().get(BASE + "/jobs/copy-rest").then().statusCode(200)
                .body("jobReference.location", equalTo("US"))
                .body("configuration.copy.writeDisposition", equalTo("WRITE_EMPTY"))
                .body("statistics.copy.copiedRows", equalTo("2"));
        given().when().get(BASE + "/jobs").then().statusCode(200)
                .body("jobs.find { it.jobReference.jobId == 'copy-rest' }.statistics.copy.copiedRows", equalTo("2"));
        given().when().get(BASE + "/datasets/ds1/tables/t1_copy/data").then().statusCode(200)
                .body("totalRows", equalTo("2"));
    }

    @Test
    @Order(6)
    void malformedCopyRequestsReturnHttpErrorsWithoutCreatingJobs() {
        Map<String, Object> source = Map.of("datasetId", "ds1", "tableId", "t1");
        Map<String, Object> destination = Map.of("datasetId", "ds1", "tableId", "validated_copy");
        List<Map<String, Object>> configs = List.of(
                Map.of("sourceTable", Map.of("datasetId", "ds1", "tableId", 5),
                        "destinationTable", destination),
                Map.of("sourceTables", List.of(Map.of("datasetId", "ds1", "tableId", 5)),
                        "destinationTable", destination),
                Map.of("sourceTable", source, "destinationTable", destination,
                        "destinationExpirationTime", "nope"),
                Map.of("sourceTable", source, "destinationTable", source,
                        "destinationExpirationTime", "nope", "writeDisposition", "WRITE_TRUNCATE"));
        for (Map<String, Object> config : configs) {
            given().contentType("application/json")
                    .body(Map.of("jobReference", Map.of("jobId", "validated-copy-id"),
                            "configuration", Map.of("copy", config)))
                    .when().post(BASE + "/jobs").then().statusCode(400)
                    .body("error.errors[0].reason", equalTo("invalid"))
                    .body("error.message", containsString(config.containsKey("destinationExpirationTime")
                            ? "RFC 3339" : "tableId must be a string"));
            given().when().get(BASE + "/jobs/validated-copy-id").then().statusCode(404);
        }
        given().contentType("application/json")
                .body(Map.of("jobReference", Map.of("jobId", "validated-copy-id"),
                        "configuration", Map.of("copy", Map.of("sourceTable", source,
                                "destinationTable", destination))))
                .when().post(BASE + "/jobs").then().statusCode(200)
                .body("status.errorResult", nullValue())
                .body("statistics.copy.copiedRows", equalTo("2"));
        given().when().get(BASE + "/datasets/ds1/tables/t1/data").then().statusCode(200)
                .body("totalRows", equalTo("2"));
    }

    @Test
    @Order(6)
    void sqlCopyOptionsRoundTripThroughTheRestApi() {
        given().contentType("application/json")
                .body(Map.of("configuration", Map.of("query", Map.of("query",
                        "CREATE TABLE ds1.sql_copy_options COPY ds1.t1 OPTIONS(description='copied table',"
                                + " friendly_name='copy', labels=[('team', 'analytics')],"
                                + " expiration_timestamp=TIMESTAMP '2099-01-01 00:00:00 UTC')",
                        "useLegacySql", false))))
                .when().post(BASE + "/jobs").then().statusCode(200)
                .body("status.errorResult", nullValue())
                .body("statistics.query.statementType", equalTo("CREATE_TABLE_COPY"));
        given().when().get(BASE + "/datasets/ds1/tables/sql_copy_options").then().statusCode(200)
                .body("description", equalTo("copied table"))
                .body("friendlyName", equalTo("copy"))
                .body("labels.team", equalTo("analytics"))
                .body("expirationTime", equalTo("4070908800000"));
        given().when().get(BASE + "/datasets/ds1/tables/sql_copy_options/data").then().statusCode(200)
                .body("totalRows", equalTo("2"));
    }

    @Test
    @Order(6)
    void invalidSqlPathsDiffer() {
        // jobs.query → HTTP 400 invalidQuery
        given()
                .contentType("application/json")
                .body("""
                        {"query": "SELECT name FROM ds1.t1 GROUP BY name"}
                        """)
                .when().post(BASE + "/queries")
                .then()
                .statusCode(400)
                .body("error.errors[0].reason", equalTo("invalidQuery"));

        // jobs.insert → HTTP 200 DONE job with errorResult
        given()
                .contentType("application/json")
                .body("""
                        {"configuration": {"query": {"query": "SELECT name FROM ds1.t1 ORDER BY name"}}}
                        """)
                .when().post(BASE + "/jobs")
                .then()
                .statusCode(200)
                .body("status.state", equalTo("DONE"))
                .body("status.errorResult.reason", equalTo("invalidQuery"));

        // getQueryResults on the failed job → HTTP 200, jobComplete with embedded errors
        String failedJobId = given()
                .contentType("application/json")
                .body("""
                        {"configuration": {"query": {"query": "SELECT name FROM ds1.t1 ORDER BY name"}}}
                        """)
                .when().post(BASE + "/jobs")
                .then()
                .statusCode(200)
                .extract().path("jobReference.jobId");
        given()
                .when().get(BASE + "/queries/" + failedJobId)
                .then()
                .statusCode(200)
                .body("jobComplete", equalTo(true))
                .body("errors[0].reason", equalTo("invalidQuery"));
    }

    @Test
    @Order(7)
    void jobLifecycleCancelAndDelete() {
        String jobId = given()
                .contentType("application/json")
                .body("""
                        {"configuration": {"query": {"query": "SELECT COUNT(*) FROM ds1.t1"}}}
                        """)
                .when().post(BASE + "/jobs")
                .then()
                .statusCode(200)
                .body("status.state", equalTo("DONE"))
                .extract().path("jobReference.jobId");

        given()
                .when().post(BASE + "/jobs/" + jobId + "/cancel")
                .then()
                .statusCode(200)
                .body("kind", equalTo("bigquery#jobCancelResponse"))
                .body("job.jobReference.jobId", equalTo(jobId));

        given()
                .when().delete(BASE + "/jobs/" + jobId + "/delete")
                .then()
                .statusCode(204);

        given()
                .when().get(BASE + "/jobs/" + jobId)
                .then()
                .statusCode(404)
                .body("error.errors[0].reason", equalTo("notFound"));
    }

    @Test
    @Order(8)
    void nullCellsKeepTheirValueKey() {
        given().contentType("application/json")
                .body("{\"tableReference\": {\"tableId\": \"t_null\"}, \"schema\": {\"fields\": ["
                        + "{\"name\": \"name\", \"type\": \"STRING\"}, {\"name\": \"age\", \"type\": \"INT64\"}]}}")
                .when().post(BASE + "/datasets/ds1/tables").then().statusCode(200);
        given().contentType("application/json")
                .body("{\"rows\": [{\"json\": {\"name\": \"nul\"}}]}")
                .when().post(BASE + "/datasets/ds1/tables/t_null/insertAll").then().statusCode(200);

        // A NULL cell is {"v": null}; the Python client reads cell["v"] unconditionally.
        given()
                .when().get(BASE + "/datasets/ds1/tables/t_null/data")
                .then()
                .statusCode(200)
                .body("rows[0].f[1]", hasKey("v"))
                .body("rows[0].f[1].v", nullValue());
    }

    @Test
    @Order(9)
    void internalNdjsonRouteAnswersGetAndHead() {
        // /_floci/bigquery is where the DuckDB engine reads from; /_floci-gcp/bigquery is the deprecated alias.
        for (String prefix : List.of("/_floci/bigquery", "/_floci-gcp/bigquery")) {
            String path = prefix + "/projects/" + PROJECT + "/datasets/ds1/tables/t1/rows.ndjson";
            String body = given().when().get(path).then().statusCode(200).extract().asString();
            assertTrue(body.contains("\"name\":\"ana\""), body);

            // DuckDB's httpfs probes with HEAD before reading. Deriving HEAD from the streaming GET
            // left that probe hanging until httpfs timed out, so the route answers HEAD itself.
            given().when().head(path).then().statusCode(200).body(emptyOrNullString());
        }
    }

    @Test
    @Order(10)
    void deleteSemantics() {
        given()
                .when().delete(BASE + "/datasets/ds1")
                .then()
                .statusCode(400)
                .body("error.errors[0].reason", equalTo("resourceInUse"));

        given()
                .queryParam("deleteContents", true)
                .when().delete(BASE + "/datasets/ds1")
                .then()
                .statusCode(204);

        given()
                .when().get(BASE + "/datasets/ds1")
                .then()
                .statusCode(404)
                .body("error.errors[0].reason", equalTo("notFound"));
    }

    @Test
    @Order(9)
    void tableMetadataRoundTripsOverRest() {
        given().contentType("application/json")
                .body("""
                        {"datasetReference": {"datasetId": "meta"}, "defaultTableExpirationMs": 7200000,
                         "defaultCollation": "und:ci"}
                        """)
                .when().post(BASE + "/datasets")
                .then().statusCode(200)
                .body("defaultTableExpirationMs", equalTo("7200000"))
                .body("maxTimeTravelHours", equalTo("168"))
                .body("type", equalTo("DEFAULT"));

        given().contentType("application/json")
                .body("""
                        {"tableReference": {"tableId": "events"},
                         "schema": {"fields": [{"name": "day", "type": "DATE"}]},
                         "timePartitioning": {"type": "DAY", "field": "day", "expirationMs": null},
                         "clustering": {"fields": ["day"]}, "numRows": "999"}
                        """)
                .when().post(BASE + "/datasets/meta/tables")
                .then().statusCode(200)
                .body("timePartitioning.type", equalTo("DAY"))
                .body("timePartitioning.expirationMs", nullValue())
                .body("clustering.fields[0]", equalTo("day"))
                .body("expirationTime", notNullValue())
                .body("location", equalTo("US"))
                .body("numRows", equalTo("0"));

        // PATCH with an explicit null clears the field.
        given().contentType("application/json")
                .body("""
                        {"clustering": null}
                        """)
                .when().patch(BASE + "/datasets/meta/tables/events")
                .then().statusCode(200)
                .body("clustering", nullValue())
                .body("timePartitioning.field", equalTo("day"));

        given().contentType("application/json")
                .body("""
                        {"timePartitioning": {"field": "day"}}
                        """)
                .when().patch(BASE + "/datasets/meta/tables/events")
                .then().statusCode(400)
                .body("error.errors[0].reason", equalTo("invalid"));
    }

    @Test
    @Order(11)
    void malformedQueryRequestFieldsReturnAGcpErrorNotA500() {
        // Erasure makes the queryParameters cast succeed, so a bad element used to surface as a
        // ClassCastException. Nothing maps that, so the client got a 500 with no error body.
        given().contentType("application/json")
                .body("""
                        {"query": "SELECT @p", "useLegacySql": false, "queryParameters": ["oops"]}
                        """)
                .when().post(BASE + "/queries")
                .then().statusCode(400)
                .body("error.errors[0].reason", equalTo("invalidQuery"));

        given().contentType("application/json")
                .body("""
                        {"query": "SELECT 1", "useLegacySql": false, "queryParameters": {"name": "p"}}
                        """)
                .when().post(BASE + "/queries")
                .then().statusCode(400)
                .body("error.errors[0].reason", equalTo("invalidQuery"));

        given().contentType("application/json")
                .body("""
                        {"query": 5, "useLegacySql": false}
                        """)
                .when().post(BASE + "/queries")
                .then().statusCode(400)
                .body("error.errors[0].reason", equalTo("invalidQuery"));

        given().contentType("application/json")
                .body("""
                        {"query": "SELECT 1", "useLegacySql": false, "parameterMode": 7}
                        """)
                .when().post(BASE + "/queries")
                .then().statusCode(400)
                .body("error.errors[0].reason", equalTo("invalidQuery"));
    }

    private static final String LOAD_JOB = """
            {"configuration": {"load": {"sourceFormat": "NEWLINE_DELIMITED_JSON",
              "destinationTable": {"datasetId": "loads", "tableId": "%s"},
              "schema": {"fields": [{"name": "name", "type": "STRING"}, {"name": "n", "type": "INT64"}]}}}}
            """;

    @Test
    @Order(12)
    void multipartUploadRunsALoadJob() {
        given().contentType("application/json").body("{\"datasetReference\": {\"datasetId\": \"loads\"}}")
                .when().post(BASE + "/datasets").then().statusCode(200);

        String boundary = "floci_boundary";
        String body = "--" + boundary + "\r\nContent-Type: application/json; charset=UTF-8\r\n\r\n"
                + LOAD_JOB.formatted("multi") + "\r\n--" + boundary
                + "\r\nContent-Type: application/octet-stream\r\n\r\n"
                + "{\"name\": \"a\", \"n\": 1}\n{\"name\": \"b\", \"n\": 2}\r\n--" + boundary + "--\r\n";
        given().contentType("multipart/related; boundary=" + boundary).body(body.getBytes())
                .when().post("/upload/bigquery/v2/projects/" + PROJECT + "/jobs?uploadType=multipart")
                .then().statusCode(200)
                .body("configuration.jobType", equalTo("LOAD"))
                .body("status.state", equalTo("DONE"))
                .body("status.errorResult", nullValue())
                .body("statistics.load.outputRows", equalTo("2"));
        given().when().get(BASE + "/datasets/loads/tables/multi/data").then().statusCode(200)
                .body("totalRows", equalTo("2"));
    }

    @Test
    @Order(13)
    void multipartUploadWithoutUploadTypeRunsALoadJob() {
        // The request of the PHP client: no uploadType, and a Content-Disposition on each part.
        String boundary = "0123456789abcdef";
        String body = "--" + boundary + "\r\nContent-Type: application/json; charset=UTF-8\r\n"
                + "Content-Disposition: form-data; name=\"metadata\"\r\n\r\n"
                + LOAD_JOB.formatted("no_upload_type") + "\r\n--" + boundary
                + "\r\nContent-Type: application/octet-stream\r\n"
                + "Content-Disposition: form-data; name=\"data\"\r\n\r\n"
                + "{\"name\": \"a\", \"n\": 1}\n{\"name\": \"b\", \"n\": 2}\r\n--" + boundary + "--\r\n";
        given().contentType("multipart/related; boundary=" + boundary).body(body.getBytes())
                .when().post("/upload/bigquery/v2/projects/" + PROJECT + "/jobs")
                .then().statusCode(200)
                .body("status.state", equalTo("DONE"))
                .body("status.errorResult", nullValue())
                .body("statistics.load.outputRows", equalTo("2"));
    }

    @Test
    @Order(13)
    void uploadWithoutUploadTypeStillRejectsBadRequests() {
        given().contentType("application/json").body(LOAD_JOB.formatted("no_upload_type"))
                .when().post("/upload/bigquery/v2/projects/" + PROJECT + "/jobs")
                .then().statusCode(400)
                .body("error.message", containsString("Unsupported uploadType"));
        given().header("Content-Type", "multipart/relatedness; boundary=b").body("--b--".getBytes())
                .when().post("/upload/bigquery/v2/projects/" + PROJECT + "/jobs")
                .then().statusCode(400)
                .body("error.message", containsString("Unsupported uploadType"));
        given().header("Content-Type", "multipart/related; boundary=b")
                .when().post("/upload/bigquery/v2/projects/" + PROJECT + "/jobs")
                .then().statusCode(400)
                .body("error.message", containsString("needs the job resource and the data"));
    }

    @Test
    @Order(13)
    void schemaLessResumableJsonUploadUsesThePartitionedBaseTableSchema() {
        String dataset = "load_partition_schema";
        String table = "precreated";
        String partition = "20261006";
        given().contentType("application/json")
                .body("{\"datasetReference\": {\"datasetId\": \"" + dataset + "\"}}")
                .when().post(BASE + "/datasets").then().statusCode(200);
        given().contentType("application/json").body("""
                {"tableReference": {"tableId": "precreated"}, "schema": {"fields": [
                  {"name": "name", "type": "STRING", "mode": "REQUIRED"},
                  {"name": "count", "type": "INT64"}
                ]}, "timePartitioning": {"type": "DAY"}}
                """).when().post(BASE + "/datasets/" + dataset + "/tables").then().statusCode(200);

        String job = """
                {"configuration": {"load": {"sourceFormat": "NEWLINE_DELIMITED_JSON",
                  "destinationTable": {"datasetId": "%s", "tableId": "%s$%s"}}}}
                """.formatted(dataset, table, partition);
        String location = given().contentType("application/json").body(job)
                .when().post("/upload/bigquery/v2/projects/" + PROJECT + "/jobs?uploadType=resumable")
                .then().statusCode(200).extract().header("Location");
        String path = location.substring(location.indexOf("/upload/"));
        byte[] data = "{\"name\": \"ana\", \"count\": \"2\"}\n".getBytes();

        given().header("Content-Range", "bytes 0-" + (data.length - 1) + "/" + data.length)
                .contentType("application/octet-stream").body(data).when().put(path)
                .then().statusCode(200)
                .body("status.errorResult", nullValue())
                .body("statistics.load.outputRows", equalTo("1"));
        given().when().get(BASE + "/datasets/" + dataset + "/tables/" + table + "$" + partition + "/data")
                .then().statusCode(200)
                .body("totalRows", equalTo("1"))
                .body("rows[0].f.v", equalTo(List.of("ana", "2")));
        given().when().get(BASE + "/datasets/" + dataset + "/tables/" + table + "$20261007/data")
                .then().statusCode(200)
                .body("totalRows", equalTo("0"));
    }

    @Test
    @Order(13)
    void resumableUploadAnswers308UntilTheLastChunk() {
        String location = given().contentType("application/json").body(LOAD_JOB.formatted("resumable"))
                .when().post("/upload/bigquery/v2/projects/" + PROJECT + "/jobs?uploadType=resumable")
                .then().statusCode(200)
                .extract().header("Location");
        assertTrue(location.contains("upload_id="), location);
        String path = location.substring(location.indexOf("/upload/"));

        byte[] first = "{\"name\": \"a\", \"n\": 1}\n".getBytes();
        byte[] last = "{\"name\": \"b\", \"n\": 2}\n".getBytes();
        given().header("Content-Range", "bytes 0-" + (first.length - 1) + "/*").body(first)
                .contentType("application/octet-stream")
                .when().put(path)
                .then().statusCode(308)
                .header("Range", equalTo("bytes=0-" + (first.length - 1)));
        int total = first.length + last.length;
        given().header("Content-Range", "bytes " + first.length + "-" + (total - 1) + "/" + total).body(last)
                .contentType("application/octet-stream")
                .when().put(path)
                .then().statusCode(200)
                .body("statistics.load.outputRows", equalTo("2"))
                .body("configuration.load.destinationTable.tableId", equalTo("resumable"));
    }

    @Test
    @Order(14)
    void loadJobThroughJobsInsertReportsErrorsInStatus() {
        given().contentType("application/json").body("""
                {"configuration": {"load": {"sourceUris": ["gs://no-such-bucket/*.csv"],
                  "destinationTable": {"datasetId": "loads", "tableId": "gcs"}, "autodetect": true}}}
                """)
                .when().post(BASE + "/jobs")
                .then().statusCode(200)
                .body("configuration.jobType", equalTo("LOAD"))
                .body("status.errorResult.reason", notNullValue());
    }

    @Inject
    BigQueryUploadController uploads;

    @Inject
    BigQueryLoadFiles loadFiles;

    private static String openResumable(String table) {
        String location = given().contentType("application/json").body(LOAD_JOB.formatted(table))
                .when().post("/upload/bigquery/v2/projects/" + PROJECT + "/jobs?uploadType=resumable")
                .then().statusCode(200)
                .extract().header("Location");
        return location.substring(location.indexOf("/upload/"));
    }

    @Test
    @Order(15)
    void resumableChunksWithABadContentRangeAreRejectedWithoutTouchingTheSession() {
        String path = openResumable("ranges");
        byte[] first = "{\"name\": \"a\", \"n\": 1}\n".getBytes();
        byte[] last = "{\"name\": \"b\", \"n\": 2}\n".getBytes();
        int total = first.length + last.length;
        given().header("Content-Range", "bytes 0-" + (first.length - 1) + "/*").body(first)
                .contentType("application/octet-stream").when().put(path)
                .then().statusCode(308).header("Range", equalTo("bytes=0-" + (first.length - 1)));

        String tail = "bytes " + first.length + "-";
        for (String range : new String[] {
                "bytes x-y/*",                                    // not numeric: a 400, not a 500
                tail + (total - 2) + "/" + total,                 // one byte short of the body
                tail + (total - 1) + "/" + (total - 1)}) {        // ends past its own total
            given().header("Content-Range", range).body(last)
                    .contentType("application/octet-stream").when().put(path)
                    .then().statusCode(400)
                    .body("error.status", equalTo("INVALID_ARGUMENT"));
        }

        // A status query declares the total; a chunk naming another total is a conflict.
        given().header("Content-Range", "bytes */" + total).contentType("application/octet-stream").when().put(path)
                .then().statusCode(308);
        given().header("Content-Range", tail + (total - 1) + "/" + (total + 1)).body(last)
                .contentType("application/octet-stream").when().put(path)
                .then().statusCode(400)
                .body("error.message", containsString("does not match the declared total"));

        // None of the rejected chunks touched the session: the real last chunk completes it.
        given().header("Content-Range", tail + (total - 1) + "/" + total).body(last)
                .contentType("application/octet-stream").when().put(path)
                .then().statusCode(200)
                .body("statistics.load.outputRows", equalTo("2"));
    }

    @Test
    @Order(16)
    void aGapInResumableChunksReportsWhatIsHeld() {
        String path = openResumable("gap");
        byte[] first = "{\"name\": \"a\", \"n\": 1}\n".getBytes();
        given().header("Content-Range", "bytes 0-" + (first.length - 1) + "/*").body(first)
                .contentType("application/octet-stream").when().put(path).then().statusCode(308);
        byte[] later = "{\"name\": \"c\", \"n\": 3}\n".getBytes();
        int start = first.length + 10;
        given().header("Content-Range", "bytes " + start + "-" + (start + later.length - 1) + "/*").body(later)
                .contentType("application/octet-stream").when().put(path)
                .then().statusCode(308).header("Range", equalTo("bytes=0-" + (first.length - 1)));
        // Status query: what does the server hold?
        given().header("Content-Range", "bytes */*").contentType("application/octet-stream").when().put(path)
                .then().statusCode(308).header("Range", equalTo("bytes=0-" + (first.length - 1)));
    }

    @Test
    @Order(17)
    void multipartMediaContainingTheBoundaryTextIsNotTruncated() {
        String boundary = "floci_boundary";
        // The media carries "--floci_boundary" in the middle of a line: RFC 2046 only treats it as
        // a delimiter at the start of a line.
        String body = "--" + boundary + "\r\nContent-Type: application/json; charset=UTF-8\r\n\r\n"
                + LOAD_JOB.formatted("boundary_in_media") + "\r\n--" + boundary
                + "\r\nContent-Type: application/octet-stream\r\n\r\n"
                + "{\"name\": \"x--" + boundary + "y\", \"n\": 1}\n{\"name\": \"b\", \"n\": 2}\r\n--" + boundary + "--\r\n";
        given().contentType("multipart/related; boundary=" + boundary).body(body.getBytes())
                .when().post("/upload/bigquery/v2/projects/" + PROJECT + "/jobs?uploadType=multipart")
                .then().statusCode(200)
                .body("status.errorResult", nullValue())
                .body("statistics.load.outputRows", equalTo("2"));
        given().when().get(BASE + "/datasets/loads/tables/boundary_in_media/data").then().statusCode(200)
                .body("rows[0].f[0].v", equalTo("x--" + boundary + "y"));
    }

    @Test
    @Order(18)
    void idleResumableSessionsAreEvictedAndActiveOnesKept() {
        String idle = openResumable("idle");
        long now = System.currentTimeMillis();
        assertEquals(0, uploads.evictExpiredSessions(now, 60_000));
        assertTrue(uploads.evictExpiredSessions(now + 120_000, 60_000) >= 1);
        given().header("Content-Range", "bytes */*").contentType("application/octet-stream").when().put(idle)
                .then().statusCode(404);
    }

    @Test
    @Order(19)
    void aCancelledUploadNeverRunsItsLoadJob() {
        byte[] data = "{\"name\": \"a\", \"n\": 1}\n".getBytes();
        String range = "bytes 0-" + (data.length - 1) + "/" + data.length;

        // Cancel first: the final chunk finds no session, so no job runs and no table appears.
        String cancelled = openResumable("cancelled");
        given().when().delete(cancelled).then().statusCode(204);
        given().header("Content-Range", range).body(data).contentType("application/octet-stream")
                .when().put(cancelled).then().statusCode(404);
        given().when().get(BASE + "/datasets/loads/tables/cancelled").then().statusCode(404);

        // Complete first: the job ran, so a late cancel reports the session gone rather than a 204.
        String completed = openResumable("completed");
        given().header("Content-Range", range).body(data).contentType("application/octet-stream")
                .when().put(completed).then().statusCode(200)
                .body("statistics.load.outputRows", equalTo("1"));
        given().when().delete(completed).then().statusCode(404);
    }

    @Test
    @Order(20)
    void loadFileRouteIgnoresRangesItCannotServe() {
        String id = loadFiles.register("0123456789".getBytes());
        String url = "/_floci/bigquery/projects/" + PROJECT + "/load-files/" + id;
        try {
            given().header("Range", "bytes=2-4")
                    .when().get("/_floci-gcp/bigquery/projects/" + PROJECT + "/load-files/" + id)
                    .then().statusCode(206).body(equalTo("234"));
            given().header("Range", "bytes=2-4").when().get(url).then().statusCode(206)
                    .header("Content-Range", "bytes 2-4/10").body(equalTo("234"));
            given().header("Range", "bytes=-3").when().get(url).then().statusCode(206).body(equalTo("789"));
            given().header("Range", "bytes=abc-").when().get(url).then().statusCode(200).body(equalTo("0123456789"));
            given().header("Range", "bytes=0-1,4-5").when().get(url).then().statusCode(200)
                    .body(equalTo("0123456789"));
            given().header("Range", "bytes=99999999999999999999-").when().get(url).then().statusCode(200);
        } finally {
            loadFiles.release(List.of(id));
        }
    }

    @Test
    @Order(21)
    void jobLocationIsInferredFromTheDatasetAndChecked() {
        given().contentType("application/json")
                .body("""
                        {"datasetReference": {"datasetId": "eu_ds"}, "location": "EU"}
                        """)
                .when().post(BASE + "/datasets")
                .then().statusCode(200).body("location", equalTo("EU"));
        given().contentType("application/json")
                .body("""
                        {"tableReference": {"tableId": "t"}, "schema": {"fields": [{"name": "n", "type": "STRING"}]}}
                        """)
                .when().post(BASE + "/datasets/eu_ds/tables")
                .then().statusCode(200);

        String jobId = given().contentType("application/json")
                .body("""
                        {"query": "SELECT * FROM eu_ds.t", "useLegacySql": false}
                        """)
                .when().post(BASE + "/queries")
                .then().statusCode(200)
                .body("jobReference.location", equalTo("EU"))
                .extract().path("jobReference.jobId");

        given().queryParam("location", "eu").when().get(BASE + "/jobs/" + jobId)
                .then().statusCode(200).body("jobReference.location", equalTo("EU"));
        given().queryParam("location", "EU").when().get(BASE + "/queries/" + jobId)
                .then().statusCode(200).body("jobComplete", equalTo(true));
        given().queryParam("location", "EU").when().post(BASE + "/jobs/" + jobId + "/cancel")
                .then().statusCode(200);

        for (String path : new String[] {"/jobs/" + jobId, "/queries/" + jobId}) {
            given().queryParam("location", "US").when().get(BASE + path)
                    .then().statusCode(404)
                    .body("error.message", equalTo("Not found: Job " + PROJECT + ":US." + jobId))
                    .body("error.errors[0].reason", equalTo("notFound"));
        }
        given().queryParam("location", "US").when().post(BASE + "/jobs/" + jobId + "/cancel")
                .then().statusCode(404);
        given().queryParam("location", "US").when().delete(BASE + "/jobs/" + jobId + "/delete")
                .then().statusCode(404);
        given().queryParam("location", "EU").when().delete(BASE + "/jobs/" + jobId + "/delete")
                .then().statusCode(204);

        given().contentType("application/json")
                .body("""
                        {"query": "SELECT * FROM eu_ds.t", "useLegacySql": false, "location": "US"}
                        """)
                .when().post(BASE + "/queries")
                .then().statusCode(404)
                .body("error.message", equalTo(
                        "Not found: Dataset " + PROJECT + ":eu_ds was not found in location US"))
                .body("error.errors[0].reason", equalTo("notFound"));

        given().contentType("application/json")
                .body("""
                        {"query": "SELECT * FROM eu_ds.t", "useLegacySql": false, "location": "europe-west1"}
                        """)
                .when().post(BASE + "/queries")
                .then().statusCode(404);

        given().contentType("application/json")
                .body("""
                        {"jobReference": {"location": "US"},
                         "configuration": {"query": {"query": "SELECT * FROM eu_ds.t", "useLegacySql": false}}}
                        """)
                .when().post(BASE + "/jobs")
                .then().statusCode(200)
                .body("jobReference.location", equalTo("US"))
                .body("status.state", equalTo("DONE"))
                .body("status.errorResult.reason", equalTo("notFound"))
                .body("status.errorResult.message", equalTo(
                        "Not found: Dataset " + PROJECT + ":eu_ds was not found in location US"));
    }

    @Test
    @Order(22)
    void aFailedInsertedJobKeepsTheLocationItResolvedTo() {
        String jobId = given().contentType("application/json")
                .body("""
                        {"configuration": {"query": {"query": "SELECT * FROM eu_ds.missing", "useLegacySql": false}}}
                        """)
                .when().post(BASE + "/jobs")
                .then().statusCode(200)
                .body("jobReference.location", equalTo("EU"))
                .body("status.state", equalTo("DONE"))
                .body("status.errorResult.reason", equalTo("notFound"))
                .extract().path("jobReference.jobId");

        given().queryParam("location", "EU").when().get(BASE + "/jobs/" + jobId)
                .then().statusCode(200).body("status.errorResult.reason", equalTo("notFound"));
        given().queryParam("location", "US").when().get(BASE + "/jobs/" + jobId)
                .then().statusCode(404);
    }

    @Test
    @Order(23)
    void unqualifiedTablesResolveAgainstTheDefaultDatasetProject() {
        String data = "/bigquery/v2/projects/bq-dd-data";
        String job = "/bigquery/v2/projects/bq-dd-job";
        given().contentType("application/json")
                .body("""
                        {"datasetReference": {"datasetId": "ds"}}
                        """)
                .when().post(data + "/datasets")
                .then().statusCode(200);
        given().contentType("application/json")
                .body("""
                        {"tableReference": {"tableId": "t"}, "schema": {"fields": [{"name": "id", "type": "INT64"}]}}
                        """)
                .when().post(data + "/datasets/ds/tables")
                .then().statusCode(200);
        given().contentType("application/json")
                .body("""
                        {"rows": [{"json": {"id": 1}}, {"json": {"id": 2}}]}
                        """)
                .when().post(data + "/datasets/ds/tables/t/insertAll")
                .then().statusCode(200).body("insertErrors", nullValue());

        given().contentType("application/json")
                .body("""
                        {"query": "SELECT COUNT(*) FROM t", "useLegacySql": false,
                         "defaultDataset": {"projectId": "bq-dd-data", "datasetId": "ds"}}
                        """)
                .when().post(job + "/queries")
                .then().statusCode(200)
                .body("rows[0].f[0].v", equalTo("2"))
                .body("jobReference.projectId", equalTo("bq-dd-job"));

        String jobId = given().contentType("application/json")
                .body("""
                        {"configuration": {"query": {"query": "SELECT COUNT(*) FROM `bq-dd-data.ds.t`",
                          "useLegacySql": false,
                          "defaultDataset": {"projectId": "bq-dd-data", "datasetId": "ds"}}}}
                        """)
                .when().post(job + "/jobs")
                .then().statusCode(200)
                .body("status.state", equalTo("DONE"))
                .body("status.errorResult", nullValue())
                .extract().path("jobReference.jobId");
        given().when().get(job + "/queries/" + jobId)
                .then().statusCode(200).body("rows[0].f[0].v", equalTo("2"));

        // "This setting does not alter behavior of unqualified dataset names": ds.t is still in the job's project.
        given().contentType("application/json")
                .body("""
                        {"query": "SELECT COUNT(*) FROM ds.t", "useLegacySql": false,
                         "defaultDataset": {"projectId": "bq-dd-data", "datasetId": "ds"}}
                        """)
                .when().post(job + "/queries")
                .then().statusCode(400)
                .body("error.message", containsString("bq-dd-job.ds.t"));
    }

    @Test
    @Order(24)
    void writeStatementsAndLoadJobsAreCheckedAgainstTheJobLocation() {
        String mismatch = "Not found: Dataset " + PROJECT + ":eu_writes was not found in location US";
        given().contentType("application/json")
                .body("{\"datasetReference\": {\"datasetId\": \"eu_writes\"}, \"location\": \"EU\"}")
                .when().post(BASE + "/datasets").then().statusCode(200);
        given().contentType("application/json")
                .body("""
                        {"query": "CREATE TABLE eu_writes.t (name STRING)", "useLegacySql": false, "location": "US"}
                        """)
                .when().post(BASE + "/queries")
                .then().statusCode(404)
                .body("error.errors[0].reason", equalTo("notFound"))
                .body("error.message", equalTo(mismatch));
        given().contentType("application/json")
                .body("""
                        {"query": "CREATE TABLE eu_writes.t (name STRING)", "useLegacySql": false}
                        """)
                .when().post(BASE + "/queries")
                .then().statusCode(200)
                .body("jobReference.location", equalTo("EU"));

        given().contentType("application/json")
                .body("""
                        {"jobReference": {"location": "US"},
                         "configuration": {"query": {"query": "DROP TABLE eu_writes.t", "useLegacySql": false}}}
                        """)
                .when().post(BASE + "/jobs")
                .then().statusCode(200)
                .body("jobReference.location", equalTo("US"))
                .body("status.state", equalTo("DONE"))
                .body("status.errorResult.reason", equalTo("notFound"))
                .body("status.errorResult.message", equalTo(mismatch));
        given().when().get(BASE + "/datasets/eu_writes/tables/t").then().statusCode(200);

        given().contentType("application/json")
                .body("""
                        {"jobReference": {"location": "US"},
                         "configuration": {"load": {"sourceFormat": "CSV", "sourceUris": ["gs://no-bucket/no-file.csv"],
                           "destinationTable": {"datasetId": "eu_writes", "tableId": "t"}}}}
                        """)
                .when().post(BASE + "/jobs")
                .then().statusCode(200)
                .body("jobReference.location", equalTo("US"))
                .body("status.errorResult.reason", equalTo("notFound"))
                .body("status.errorResult.message", equalTo(mismatch));

        String job = """
                {"configuration": {"load": {"sourceFormat": "NEWLINE_DELIMITED_JSON",
                  "destinationTable": {"datasetId": "eu_writes", "tableId": "t"}}}}
                """;
        String upload = given().contentType("application/json").body(job)
                .when().post("/upload/bigquery/v2/projects/" + PROJECT + "/jobs?uploadType=resumable")
                .then().statusCode(200).extract().header("Location");
        byte[] data = "{\"name\": \"ana\"}\n".getBytes();
        given().header("Content-Range", "bytes 0-" + (data.length - 1) + "/" + data.length)
                .contentType("application/octet-stream").body(data)
                .when().put(upload.substring(upload.indexOf("/upload/")))
                .then().statusCode(200)
                .body("status.errorResult", nullValue())
                .body("jobReference.location", equalTo("EU"));
    }

    @Test
    @Order(25)
    void createSchemaReadsItsOptions() {
        given().contentType("application/json")
                .body(Map.of("useLegacySql", false, "query", "CREATE SCHEMA opt_eu OPTIONS(location='EU',"
                        + " default_table_expiration_days=3.75, description='events', labels=[('team', 'data')])"))
                .when().post(BASE + "/queries")
                .then().statusCode(200)
                .body("jobReference.location", equalTo("EU"));
        given().when().get(BASE + "/datasets/opt_eu")
                .then().statusCode(200)
                .body("location", equalTo("EU"))
                .body("defaultTableExpirationMs", equalTo("324000000"))
                .body("description", equalTo("events"))
                .body("labels.team", equalTo("data"));

        given().contentType("application/json")
                .body("""
                        {"query": "CREATE SCHEMA opt_match OPTIONS(location='eu')", "useLegacySql": false,
                         "location": "EU"}
                        """)
                .when().post(BASE + "/queries")
                .then().statusCode(200);
        given().when().get(BASE + "/datasets/opt_match").then().statusCode(200).body("location", equalTo("eu"));

        given().contentType("application/json")
                .body("""
                        {"query": "CREATE SCHEMA opt_differ OPTIONS(location='EU')", "useLegacySql": false,
                         "location": "US"}
                        """)
                .when().post(BASE + "/queries")
                .then().statusCode(400)
                .body("error.errors[0].reason", equalTo("invalidQuery"));
        given().contentType("application/json")
                .body("""
                        {"jobReference": {"location": "US"},
                         "configuration": {"query": {"query": "CREATE SCHEMA opt_differ OPTIONS(location='EU')",
                           "useLegacySql": false}}}
                        """)
                .when().post(BASE + "/jobs")
                .then().statusCode(200)
                .body("status.state", equalTo("DONE"))
                .body("status.errorResult.reason", equalTo("invalidQuery"));
        given().when().get(BASE + "/datasets/opt_differ").then().statusCode(404);

        given().contentType("application/json")
                .body("""
                        {"query": "CREATE SCHEMA opt_none", "useLegacySql": false}
                        """)
                .when().post(BASE + "/queries")
                .then().statusCode(200)
                .body("jobReference.location", equalTo("US"));
        given().when().get(BASE + "/datasets/opt_none")
                .then().statusCode(200)
                .body("location", equalTo("US"))
                .body("$", not(hasKey("defaultTableExpirationMs")));
    }

    private static final String CONSTRAINED_TABLE = """
            {"tableReference": {"tableId": "%s"}, "schema": {"fields": [
              {"name": "label", "type": "STRING", "maxLength": "10"},
              {"name": "amount", "type": "NUMERIC", "precision": "5", "scale": "2"},
              {"name": "blob", "type": "BYTES", "maxLength": 4}]}}
            """;

    @Test
    @Order(26)
    void columnConstraintsRoundTripOverTheWire() {
        given().contentType("application/json").body("{\"datasetReference\": {\"datasetId\": \"constraints\"}}")
                .when().post(BASE + "/datasets").then().statusCode(200);
        given().contentType("application/json").body(CONSTRAINED_TABLE.formatted("rt"))
                .when().post(BASE + "/datasets/constraints/tables")
                .then().statusCode(200)
                .body("schema.fields[0].maxLength", equalTo("10"))
                .body("schema.fields[1].precision", equalTo("5"))
                .body("schema.fields[1].scale", equalTo("2"))
                .body("schema.fields[2].maxLength", equalTo("4"));
        given().when().get(BASE + "/datasets/constraints/tables/rt")
                .then().statusCode(200)
                .body("schema.fields[0].maxLength", equalTo("10"))
                .body("schema.fields[1].precision", equalTo("5"));
        // The provider PATCHes the schema back unchanged on every update.
        given().contentType("application/json")
                .body("{\"schema\": {\"fields\": [{\"name\": \"label\", \"type\": \"STRING\", \"maxLength\": \"12\"}]}}")
                .when().patch(BASE + "/datasets/constraints/tables/rt")
                .then().statusCode(200)
                .body("schema.fields[0].maxLength", equalTo("12"));
    }

    @Test
    @Order(27)
    void invalidColumnConstraintsAreRejected() {
        given().contentType("application/json")
                .body("""
                        {"tableReference": {"tableId": "bad"}, "schema": {"fields": [
                          {"name": "n", "type": "INT64", "maxLength": "5"}]}}
                        """)
                .when().post(BASE + "/datasets/constraints/tables")
                .then().statusCode(400)
                .body("error.errors[0].reason", equalTo("invalid"))
                .body("error.message", containsString("maxLength is only allowed for STRING and BYTES"));
    }

    @Test
    @Order(28)
    void insertAllRejectsValuesThatBreakAColumnConstraint() {
        given().contentType("application/json").body(CONSTRAINED_TABLE.formatted("ins"))
                .when().post(BASE + "/datasets/constraints/tables").then().statusCode(200);

        given().contentType("application/json")
                .body("""
                        {"rows": [{"json": {"label": "this is too long", "amount": "1"}}]}
                        """)
                .when().post(BASE + "/datasets/constraints/tables/ins/insertAll")
                .then().statusCode(200)
                .body("insertErrors", hasSize(1))
                .body("insertErrors[0].index", equalTo(0))
                .body("insertErrors[0].errors[0].reason", equalTo("invalid"))
                .body("insertErrors[0].errors[0].location", equalTo("label"));

        given().contentType("application/json")
                .body("""
                        {"skipInvalidRows": true, "rows": [
                          {"json": {"label": "fine", "amount": "1.125", "blob": "AAAA"}},
                          {"json": {"label": "this is too long"}},
                          {"json": {"label": "big", "amount": "1000"}},
                          {"json": {"label": "bytes", "blob": "AAAAAAA="}}]}
                        """)
                .when().post(BASE + "/datasets/constraints/tables/ins/insertAll")
                .then().statusCode(200)
                .body("insertErrors", hasSize(3))
                .body("insertErrors.index", equalTo(List.of(1, 2, 3)))
                .body("insertErrors[1].errors[0].location", equalTo("amount"))
                .body("insertErrors[2].errors[0].location", equalTo("blob"));

        given().when().get(BASE + "/datasets/constraints/tables/ins/data")
                .then().statusCode(200)
                .body("totalRows", equalTo("1"))
                .body("rows[0].f.v", equalTo(Arrays.asList("fine", "1.13", "AAAA")));
    }

    @Test
    @Order(29)
    void jsonLinesLoadCountsConstraintViolationsAsBadRecords() {
        given().contentType("application/json").body(CONSTRAINED_TABLE.formatted("loaded"))
                .when().post(BASE + "/datasets/constraints/tables").then().statusCode(200);
        String job = """
                {"configuration": {"load": {"sourceFormat": "NEWLINE_DELIMITED_JSON", "maxBadRecords": %d,
                  "destinationTable": {"datasetId": "constraints", "tableId": "loaded"}}}}
                """;
        byte[] data = "{\"label\": \"ok\"}\n{\"label\": \"this is too long\"}\n".getBytes();

        String strict = given().contentType("application/json").body(job.formatted(0))
                .when().post("/upload/bigquery/v2/projects/" + PROJECT + "/jobs?uploadType=resumable")
                .then().statusCode(200).extract().header("Location");
        given().header("Content-Range", "bytes 0-" + (data.length - 1) + "/" + data.length)
                .contentType("application/octet-stream").body(data)
                .when().put(strict.substring(strict.indexOf("/upload/")))
                .then().statusCode(200)
                .body("status.errorResult.reason", equalTo("invalid"))
                .body("status.errorResult.message", containsString("errors: 1"));

        String lenient = given().contentType("application/json").body(job.formatted(1))
                .when().post("/upload/bigquery/v2/projects/" + PROJECT + "/jobs?uploadType=resumable")
                .then().statusCode(200).extract().header("Location");
        given().header("Content-Range", "bytes 0-" + (data.length - 1) + "/" + data.length)
                .contentType("application/octet-stream").body(data)
                .when().put(lenient.substring(lenient.indexOf("/upload/")))
                .then().statusCode(200)
                .body("status.errorResult", nullValue())
                .body("statistics.load.badRecords", equalTo("1"))
                .body("statistics.load.outputRows", equalTo("1"));
    }
}
