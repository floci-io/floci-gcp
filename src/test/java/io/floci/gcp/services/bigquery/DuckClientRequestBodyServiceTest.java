package io.floci.gcp.services.bigquery;

import com.sun.net.httpserver.HttpServer;
import io.floci.gcp.core.common.GcpException;
import io.floci.gcp.core.common.JacksonConfig;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class DuckClientRequestBodyServiceTest {

    @Test
    void aSelectOnlyRequestLeavesFlociDucksDefaults() {
        Map<String, Object> body = DuckClient.requestBody("SELECT 1", "SET TimeZone = 'UTC';", "http://host:4588",
                null, false, DuckClient.Allowance.SELECT_ONLY);
        assertFalse(body.containsKey("allowed_statement_types"), body.toString());
        assertFalse(body.containsKey("allowed_prefixes"), body.toString());
        assertEquals(Map.of("sql", "SELECT 1", "setup_sql", "SET TimeZone = 'UTC';", "s3_endpoint",
                "http://host:4588", "typed_values", true), body);
    }

    @Test
    void statementTypesAndPrefixesAreSentWhenAllowed() {
        Map<String, Object> dml = DuckClient.requestBody("DELETE FROM t WHERE TRUE", "", "http://host:4588",
                "SELECT * FROM t", false, DuckClient.Allowance.statements("DELETE", "SELECT"));
        assertEquals(List.of("DELETE", "SELECT"), dml.get("allowed_statement_types"));
        assertEquals("SELECT * FROM t", dml.get("followup_sql"));
        assertFalse(dml.containsKey("allowed_prefixes"), dml.toString());

        Map<String, Object> load = DuckClient.requestBody("SELECT * FROM read_csv(['u'])", "", "http://host:4588",
                null, false, DuckClient.Allowance.reading("http://host:4588/_floci/bigquery/projects/p/load-files/"));
        assertEquals(List.of("http://host:4588/_floci/bigquery/projects/p/load-files/"), load.get("allowed_prefixes"));
        assertFalse(load.containsKey("allowed_statement_types"), load.toString());
    }

    @Test
    void aRefusedTokenIsAnInternalErrorNotASqlError() throws Exception {
        for (int status : new int[] {401, 403}) {
            AtomicReference<String> authorization = new AtomicReference<>();
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/query", exchange -> {
                authorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
                byte[] body = "{\"status\":\"error\",\"message\":\"upstream-body-marker\"}"
                        .getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(status, body.length);
                exchange.getResponseBody().write(body);
                exchange.close();
            });
            server.start();
            try {
                BigQueryDuckManager manager = mock(BigQueryDuckManager.class);
                when(manager.ensureReady()).thenReturn("http://127.0.0.1:" + server.getAddress().getPort());
                when(manager.token()).thenReturn(Optional.of("wrong-token-marker"));
                DuckClient client = new DuckClient(manager, JacksonConfig.jsonMapper());

                GcpException error = assertThrows(GcpException.class,
                        () -> client.query("SELECT 1", "", "http://host:4588"));
                assertEquals(500, error.getHttpStatus(), error.getMessage());
                assertTrue(error.getMessage().contains("FLOCI_GCP_SERVICES_BIGQUERY_DUCK_TOKEN"), error.getMessage());
                assertTrue(error.getMessage().contains("HTTP " + status), error.getMessage());
                assertFalse(error.getMessage().contains("wrong-token-marker"), error.getMessage());
                assertFalse(error.getMessage().contains("upstream-body-marker"), error.getMessage());
                assertEquals("Bearer wrong-token-marker", authorization.get());
            } finally {
                server.stop(0);
            }
        }
    }
}
