package io.floci.gcp.services.bigquery;

import io.floci.core.docker.ContainerDetector;
import io.floci.core.docker.DockerHostResolver;
import io.floci.core.json.CoreJackson;
import io.floci.gcp.config.EmulatorConfig;
import io.floci.gcp.core.common.GcpException;
import io.floci.gcp.services.bigquery.model.Table;
import io.floci.gcp.services.bigquery.model.TableFieldSchema;
import io.floci.gcp.services.bigquery.model.TableSchema;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.ObjectMapper;

import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class DuckSqlEngineServiceTest {

    @Test
    void starListFailuresUseBigQueryWording() {
        assertEquals("Column z in SELECT * EXCEPT list does not exist", DuckSqlEngine.queryErrorMessage(
                "Binder Error: Column \"z\" in EXCLUDE list not found in FROM clause"));
        assertEquals("Column z in SELECT * REPLACE list does not exist", DuckSqlEngine.queryErrorMessage(
                "Binder Error: Column \"z\" in REPLACE list not found in FROM clause"));
        assertEquals("Column a cannot occur in both SELECT * EXCEPT and REPLACE", DuckSqlEngine.queryErrorMessage(
                "Parser Error: Column \"a\" cannot occur in both EXCLUDE and REPLACE list"));
        assertEquals("SELECT .* expands to zero columns after applying EXCEPT", DuckSqlEngine.queryErrorMessage(
                "Binder Error: SELECT list is empty after resolving * expressions!"));
        assertEquals("Parser Error: syntax error at or near \"from\"",
                DuckSqlEngine.queryErrorMessage("Parser Error: syntax error at or near \"from\""));
    }

    @Test
    void shimBinderFailuresUseTheGoogleSqlFunctionName() {
        assertEquals("No matching signature for function BYTE_LENGTH Argument types: NUMERIC",
                DuckSqlEngine.queryErrorMessage("Binder Error: No function matches the given name and argument "
                        + "types 'floci_byte_length(DECIMAL(38,9))'. You might need to add explicit type casts.\n"
                        + "Candidate functions:\n  floci_byte_length(VARCHAR) -> BIGINT"));
        assertEquals("No matching signature for function LENGTH Argument types: INT64",
                DuckSqlEngine.queryErrorMessage("Binder Error: No function matches the given name and argument "
                        + "types 'floci_length(INTEGER_LITERAL)'."));
        assertEquals("No matching signature for function NET.IP_TRUNC Argument types: STRING, INT64",
                DuckSqlEngine.queryErrorMessage("Binder Error: No function matches the given name and argument "
                        + "types 'ip_trunc(VARCHAR, BIGINT)'."));
        assertEquals("No matching signature for function FARM_FINGERPRINT Argument types: ARRAY<INT64>",
                DuckSqlEngine.queryErrorMessage("Binder Error: No function matches the given name and argument "
                        + "types 'farm_fingerprint(LIST(BIGINT))'."));
        assertEquals("No matching signature for function HLL_COUNT.INIT Argument types: NUMERIC, INT64",
                DuckSqlEngine.queryErrorMessage("Binder Error: No function matches the given name and argument "
                        + "types 'floci_hll_init(DECIMAL(38,9), INTEGER)'."));
        assertEquals("No matching signature for function LENGTH Argument types: STRUCT<x INT64>",
                DuckSqlEngine.queryErrorMessage("Binder Error: No function matches the given name and argument "
                        + "types 'floci_length(STRUCT(x INTEGER))'."));
        assertEquals("No matching signature for function LENGTH Argument types: STRUCT<x INT64, y STRING>",
                DuckSqlEngine.queryErrorMessage("Binder Error: No function matches the given name and argument "
                        + "types 'floci_length(STRUCT(x INTEGER, y VARCHAR))'."));
        assertEquals("No matching signature for function LENGTH Argument types: ARRAY<STRUCT<x INT64>>",
                DuckSqlEngine.queryErrorMessage("Binder Error: No function matches the given name and argument "
                        + "types 'floci_length(STRUCT(x INTEGER)[])'."));
        assertEquals("No matching signature for function LENGTH Argument types: STRUCT<x STRUCT<y INT64>>",
                DuckSqlEngine.queryErrorMessage("Binder Error: No function matches the given name and argument "
                        + "types 'floci_length(STRUCT(x STRUCT(y INTEGER)))'."));
        assertEquals("No matching signature for function LENGTH Argument types: STRUCT<INT64>",
                DuckSqlEngine.queryErrorMessage("Binder Error: No function matches the given name and argument "
                        + "types 'floci_length(STRUCT(INTEGER))'."));
        assertEquals("No matching signature for function LENGTH Argument types: STRUCT<INT64>",
                DuckSqlEngine.queryErrorMessage("Binder Error: No function matches the given name and argument "
                        + "types 'floci_length(STRUCT(_field_1 INTEGER))'."));
        assertEquals("No matching signature for function LENGTH Argument types: STRUCT<`a b` INT64>",
                DuckSqlEngine.queryErrorMessage("Binder Error: No function matches the given name and argument "
                        + "types 'floci_length(STRUCT(\"a b\" INTEGER))'."));
        // A quoted field name can hold a parenthesis or a comma, which DuckDB prints inside the name.
        assertEquals("No matching signature for function LENGTH Argument types: STRUCT<`a)` INT64, b INT64>",
                DuckSqlEngine.queryErrorMessage("Binder Error: No function matches the given name and argument "
                        + "types 'floci_length(STRUCT(\"a)\" INTEGER, b INTEGER))'."));
        assertEquals("No matching signature for function LENGTH Argument types: STRUCT<`x,y` INT64, b INT64>",
                DuckSqlEngine.queryErrorMessage("Binder Error: No function matches the given name and argument "
                        + "types 'floci_length(STRUCT(\"x,y\" INTEGER, b INTEGER))'."));
        // A spelling the parser cannot finish is reported as the engine wrote it, and returns.
        assertEquals("No matching signature for function LENGTH Argument types: STRUCT(\"a)\" INTEGER",
                DuckSqlEngine.queryErrorMessage("Binder Error: No function matches the given name and argument "
                        + "types 'floci_length(STRUCT(\"a)\" INTEGER)'."));
    }

    @Test
    void binderFailuresOutsideTheShimsKeepDuckDbWording() {
        String message = "Binder Error: No function matches the given name and argument types 'sum(VARCHAR)'";
        assertEquals(message, DuckSqlEngine.queryErrorMessage(message));
    }

    @Test
    void callerSqlRunsAfterExternalAccessIsLocked() {
        String setup = setupForAViewQuery(false);
        int staging = setup.indexOf("read_json(");
        int lock = setup.indexOf(DuckSqlEngine.LOCK_EXTERNAL_ACCESS);
        int createView = setup.indexOf("CREATE VIEW");
        assertTrue(staging >= 0 && lock > staging, "tables are staged before external access is locked: " + setup);
        assertTrue(createView > lock, "views come from caller SQL, so they are created after the lock: " + setup);
    }

    @Test
    void dryRunCallerSqlRunsAfterExternalAccessIsLocked() {
        String setup = setupForAViewQuery(true);
        int staging = setup.indexOf("CREATE TABLE");
        int lock = setup.indexOf(DuckSqlEngine.LOCK_EXTERNAL_ACCESS);
        int createView = setup.indexOf("CREATE VIEW");
        assertTrue(staging >= 0 && lock > staging, "empty tables are created before external access is locked: " + setup);
        assertTrue(createView > lock, "views come from caller SQL, so they are created after the lock: " + setup);
    }

    /** The setup SQL sent to the sidecar for {@code SELECT a FROM ds.v}, where view {@code ds.v} reads table {@code ds.t}. */
    private static String setupForAViewQuery(boolean dryRun) {
        DuckClient client = mock(DuckClient.class);
        when(client.query(anyString(), anyString(), anyString(), isNull()))
                .thenReturn(new DuckClient.DuckResult(List.of(new DuckClient.DuckColumn("a", "BIGINT")),
                        List.of(Map.of("column_name", "a", "column_type", "BIGINT")), null));
        DuckSqlEngine engine = engine(client);

        BigQuerySqlEngine.Tables tables = mock(BigQuerySqlEngine.Tables.class);
        Table table = tableWithColumnA();
        when(tables.table("ds", "t")).thenReturn(table);
        when(tables.rows("ds", "t")).thenReturn(List.of(Map.of("a", 1)));
        Table view = tableWithColumnA();
        view.setViewDefinition(Map.of("query", "SELECT a FROM ds.t"));
        when(tables.table("ds", "v")).thenReturn(view);

        engine.execute(new BigQuerySqlEngine.Request("proj", "SELECT a FROM ds.v", "ds", List.of(), "NAMED", dryRun),
                tables);

        ArgumentCaptor<String> setupCaptor = ArgumentCaptor.forClass(String.class);
        verify(client).query(anyString(), setupCaptor.capture(), anyString(), isNull());
        return setupCaptor.getValue();
    }

    private static Table tableWithColumnA() {
        Table table = new Table();
        TableFieldSchema field = new TableFieldSchema();
        field.setName("a");
        field.setType("INTEGER");
        table.setSchema(new TableSchema(List.of(field)));
        return table;
    }

    private static DuckSqlEngine engine(DuckClient client) {
        EmulatorConfig.BigQueryDuckConfig duck = mock(EmulatorConfig.BigQueryDuckConfig.class);
        when(duck.callbackUrl()).thenReturn(Optional.of("http://localhost"));
        EmulatorConfig.BigQueryServiceConfig bigquery = mock(EmulatorConfig.BigQueryServiceConfig.class);
        when(bigquery.duck()).thenReturn(duck);
        EmulatorConfig.ServicesConfig services = mock(EmulatorConfig.ServicesConfig.class);
        when(services.bigquery()).thenReturn(bigquery);
        EmulatorConfig config = mock(EmulatorConfig.class);
        when(config.services()).thenReturn(services);
        return new DuckSqlEngine(client, new DockerHostResolver(mock(EmulatorConfig.class, RETURNS_DEEP_STUBS), mock(ContainerDetector.class)), config,
                CoreJackson.jsonMapper());
    }

    @Test
    void dryRunUsesEmptySetupWithoutReadJson() {
        DuckClient client = mock(DuckClient.class);
        when(client.query(anyString(), anyString(), anyString(), isNull())).thenReturn(new DuckClient.DuckResult(List.of(), List.of(), null));
        DuckSqlEngine engine = engine(client);

        BigQuerySqlEngine.Request request = new BigQuerySqlEngine.Request("proj", "SELECT * FROM ds.t", "ds", List.of(), "NAMED", true);
        BigQuerySqlEngine.Tables tables = mock(BigQuerySqlEngine.Tables.class);

        Table table = new Table();
        TableFieldSchema field = new TableFieldSchema();
        field.setName("a");
        field.setType("INTEGER");
        table.setSchema(new TableSchema(List.of(field)));
        when(tables.table("ds", "t")).thenReturn(table);
        when(tables.rows("ds", "t")).thenReturn(List.of(Map.of("a", 1)));

        engine.execute(request, tables);

        ArgumentCaptor<String> setupCaptor = ArgumentCaptor.forClass(String.class);
        verify(client).query(anyString(), setupCaptor.capture(), anyString(), isNull());

        String setup = setupCaptor.getValue();
        assertTrue(setup.contains("CREATE TABLE"), "Should create staging table");
        assertFalse(setup.contains("read_json"), "Dry run should not fetch table data using read_json");
    }

    @Test
    void ingestionDmlMarksRowsThatWereOriginallyUnpartitioned() {
        DuckClient client = mock(DuckClient.class);
        DuckClient.DuckResult followup = new DuckClient.DuckResult(List.of(
                new DuckClient.DuckColumn("a", "BIGINT"),
                new DuckClient.DuckColumn(BigQueryService.DML_ORIGINAL_UNPARTITIONED, "BOOLEAN")),
                List.of(Map.of("a", 2, BigQueryService.DML_ORIGINAL_UNPARTITIONED, true)), null);
        when(client.query(anyString(), anyString(), anyString(), anyString(), any(DuckClient.Allowance.class)))
                .thenReturn(new DuckClient.DuckResult(List.of(new DuckClient.DuckColumn("Count", "BIGINT")),
                        List.of(Map.of("Count", 1)), followup));
        DuckSqlEngine engine = engine(client);
        BigQuerySqlEngine.Tables tables = mock(BigQuerySqlEngine.Tables.class);
        Table table = tableWithColumnA();
        table.setExtra("timePartitioning", Map.of("type", "DAY"));
        when(tables.table("ds", "t")).thenReturn(table);
        when(tables.rows("ds", "t")).thenReturn(List.of(Map.of("a", 1)));

        engine.executeDml(new BigQuerySqlEngine.Request("proj", "UPDATE ds.t SET a = 2 WHERE TRUE", "ds",
                List.of(), "NAMED", false), tables);

        ArgumentCaptor<String> setupCaptor = ArgumentCaptor.forClass(String.class);
        verify(client).query(anyString(), setupCaptor.capture(), anyString(), anyString(),
                eq(DuckClient.Allowance.statements("UPDATE", "SELECT")));
        String setup = setupCaptor.getValue();
        assertTrue(setup.contains("ADD COLUMN \"$floci_original_unpartitioned\" BOOLEAN"), setup);
        assertTrue(setup.contains("\"$floci_original_unpartitioned\" = \"_PARTITIONTIME\" IS NULL"), setup);
    }

    @Test
    void dmlAllowsItsOwnStatementTypeAndTheFollowUpSelect() {
        assertEquals(List.of("INSERT", "SELECT"), dmlTypes("INSERT INTO ds.t (a) VALUES (1)"));
        assertEquals(List.of("UPDATE", "SELECT"), dmlTypes("UPDATE ds.t SET a = 2 WHERE TRUE"));
        assertEquals(List.of("DELETE", "SELECT"), dmlTypes("DELETE FROM ds.t WHERE TRUE"));
        assertEquals(List.of("MERGE_INTO", "SELECT"), dmlTypes("MERGE ds.t T USING ds.t S ON T.a = S.a "
                + "WHEN NOT MATCHED THEN INSERT (a) VALUES (S.a)"));
    }

    private static List<String> dmlTypes(String sql) {
        return DuckSqlEngine.dmlAllowance(SqlDialectTranslator.parseStatement(sql, "proj", "ds")).statementTypes();
    }

    @Test
    void aDmlDryRunAllowsOnlyItsExplain() {
        DuckClient client = mock(DuckClient.class);
        when(client.query(anyString(), anyString(), anyString(), isNull(), any(DuckClient.Allowance.class)))
                .thenReturn(new DuckClient.DuckResult(List.of(), List.of(), null));
        BigQuerySqlEngine.Tables tables = mock(BigQuerySqlEngine.Tables.class);
        when(tables.table("ds", "t")).thenReturn(tableWithColumnA());
        when(tables.rows("ds", "t")).thenReturn(List.of());

        engine(client).executeDml(new BigQuerySqlEngine.Request("proj", "DELETE FROM ds.t WHERE TRUE", "ds",
                List.of(), "NAMED", true), tables);

        ArgumentCaptor<String> sqlCaptor = ArgumentCaptor.forClass(String.class);
        verify(client).query(sqlCaptor.capture(), anyString(), anyString(), isNull(),
                eq(DuckClient.Allowance.statements("EXPLAIN")));
        assertTrue(sqlCaptor.getValue().startsWith("EXPLAIN DELETE FROM"), sqlCaptor.getValue());
    }

    @Test
    void aQueryAsksForNoMoreThanOneSelect() {
        DuckClient client = mock(DuckClient.class);
        when(client.query(anyString(), anyString(), anyString(), isNull())).thenReturn(new DuckClient.DuckResult(
                List.of(new DuckClient.DuckColumn("a", "BIGINT")), List.of(Map.of("a", 1)), null));
        engine(client).execute(new BigQuerySqlEngine.Request("proj", "SELECT 1 AS a", null, List.of(), "NAMED",
                false), mock(BigQuerySqlEngine.Tables.class));

        verify(client).query(anyString(), anyString(), anyString(), isNull());
        verify(client, never()).query(anyString(), anyString(), anyString(), any(), any(DuckClient.Allowance.class));
    }

    @Test
    void aLoadJobMayReadOnlyItsProjectsUploadedFiles() {
        DuckClient client = mock(DuckClient.class);
        when(client.query(anyString(), anyString(), anyString(), isNull(), any(DuckClient.Allowance.class)))
                .thenReturn(new DuckClient.DuckResult(List.of(new DuckClient.DuckColumn("a", "BIGINT")),
                        List.of(Map.of("a", 1)), null));
        engine(client).readFiles(new BigQuerySqlEngine.LoadSource("my proj", "PARQUET", List.of("f1", "f2"), null,
                null, null, null, false, false, null, null));

        ArgumentCaptor<String> sqlCaptor = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<DuckClient.Allowance> allowance = ArgumentCaptor.forClass(DuckClient.Allowance.class);
        verify(client).query(sqlCaptor.capture(), anyString(), anyString(), isNull(), allowance.capture());
        String prefix = "http://localhost/_floci/bigquery/projects/my%20proj/load-files/";
        assertEquals(List.of(prefix), allowance.getValue().prefixes());
        assertEquals(List.of(), allowance.getValue().statementTypes());
        assertTrue(sqlCaptor.getValue().contains("'" + prefix + "f1'"), sqlCaptor.getValue());
        assertTrue(sqlCaptor.getValue().contains("'" + prefix + "f2'"), sqlCaptor.getValue());
    }

    @Test
    void aResultArrayWithANullElementFailsTheQuery() {
        assertEquals("Array cannot have a null element; error in writing field a",
                nullElementError("INTEGER[]", Arrays.asList(1, null, 3)));
        assertEquals("Array cannot have a null element; error in writing field a",
                nullElementError("STRUCT(v INTEGER)[]", Arrays.asList(Map.of("v", 1), null)));
        assertEquals("Array cannot have a null element; error in writing field a.arr; error in writing field a",
                nullElementError("STRUCT(id INTEGER, arr INTEGER[])", Map.of("id", 1, "arr", Arrays.asList(1, null))));
        assertEquals("Array cannot have a null element; error in writing field a.nested.arr; error in writing field a.nested;"
                + " error in writing field a", nullElementError("STRUCT(nested STRUCT(arr INTEGER[]))[]",
                List.of(Map.of("nested", Map.of("arr", Arrays.asList(null, 2))))));
    }

    @Test
    void aNullFieldInsideAStructElementIsNotANullElement() {
        Map<String, Object> element = new HashMap<>();
        element.put("v", null);
        BigQuerySqlEngine.Result result = run("STRUCT(v INTEGER)[]", List.of(Map.of("v", 1), element));
        assertEquals(1, result.rows().size());
    }

    private static String nullElementError(String duckType, Object value) {
        GcpException e = assertThrows(GcpException.class, () -> run(duckType, value));
        assertEquals("invalidQuery", e.getReason());
        return e.getMessage();
    }

    private static BigQuerySqlEngine.Result run(String duckType, Object value) {
        DuckClient client = mock(DuckClient.class);
        Map<String, Object> row = new HashMap<>();
        row.put("a", value);
        when(client.query(anyString(), anyString(), anyString(), isNull())).thenReturn(new DuckClient.DuckResult(
                List.of(new DuckClient.DuckColumn("a", duckType)), List.of(row), null));
        BigQuerySqlEngine.Request request = new BigQuerySqlEngine.Request("proj", "SELECT 1 AS a", null, List.of(), "NAMED", false);
        return engine(client).execute(request, mock(BigQuerySqlEngine.Tables.class));
    }
}
