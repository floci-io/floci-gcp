package io.floci.gcp.services.bigquery;

import io.floci.gcp.core.common.JsonNodes;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import io.floci.gcp.core.common.GcpException;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.net.InetAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.UnknownHostException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Client for the floci-duck {@code /query} endpoint. Every call runs in a fresh in-memory
 * DuckDB connection: {@code setupSql} (a batch) runs first, then the single {@code sql}
 * statement whose rows are returned as ordered column-to-value maps. Requests ask for
 * lossless {@code typed_values}; floci-duck releases that report result {@code columns}
 * honor it, older ones ignore it and return no columns.
 */
@ApplicationScoped
public class DuckClient {

    /** A SQL error reported by DuckDB, as opposed to the sidecar being unreachable. */
    public static final class DuckSqlException extends RuntimeException {
        public DuckSqlException(String message) {
            super(message);
        }
    }

    /** A result column as floci-duck reports it: name plus DuckDB SQL type. */
    public record DuckColumn(String name, String type) {}

    /**
     * {@code columns} is null when the floci-duck image predates column reporting;
     * {@code followup} is the result of the follow-up statement, when one was sent and the
     * image supports it.
     */
    public record DuckResult(List<DuckColumn> columns, List<Map<String, Object>> rows, DuckResult followup,
                             ArrowIpc arrow) {

        public DuckResult(List<DuckColumn> columns, List<Map<String, Object>> rows, DuckResult followup) {
            this(columns, rows, followup, null);
        }
    }

    /** A result as Arrow IPC messages: the encapsulated schema message and record batch messages. */
    public record ArrowIpc(byte[] schema, List<ArrowBatch> batches) {}

    public record ArrowBatch(byte[] data, long rowCount) {}

    private final BigQueryDuckManager duckManager;
    private final ObjectMapper mapper;
    private final HttpClient httpClient;

    @Inject
    public DuckClient(BigQueryDuckManager duckManager, ObjectMapper mapper) {
        this.duckManager = duckManager;
        this.mapper = mapper;
        this.httpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    }

    public DuckResult query(String sql, String setupSql, String flociEndpoint) {
        return query(sql, setupSql, flociEndpoint, null);
    }

    /** Runs {@code sql}, then {@code followupSql} (when not null) in the same DuckDB session. */
    public DuckResult query(String sql, String setupSql, String flociEndpoint, String followupSql) {
        return query(sql, setupSql, flociEndpoint, followupSql, false);
    }

    /** With {@code arrowIpc}, the result comes back as Arrow IPC messages instead of JSON rows. */
    public DuckResult query(String sql, String setupSql, String flociEndpoint, String followupSql,
                            boolean arrowIpc) {
        String baseUrl = duckManager.ensureReady();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("sql", sql);
        body.put("setup_sql", setupSql);
        // Required by floci-duck for its httpfs S3 settings; BigQuery stages data over plain HTTP.
        body.put("s3_endpoint", flociEndpoint);
        body.put("typed_values", true);
        if (followupSql != null) {
            body.put("followup_sql", followupSql);
        }
        if (arrowIpc) {
            body.put("arrow_ipc", true);
        }

        String response;
        try {
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(requestUri(baseUrl, "/query", InetAddress::getByName))
                    .header("Content-Type", "application/json")
                    .timeout(Duration.ofMinutes(5))
                    .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body)))
                    .build();
            response = httpClient.send(request, HttpResponse.BodyHandlers.ofString()).body();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw GcpException.internal("Interrupted while calling the BigQuery SQL engine");
        } catch (GcpException e) {
            throw e;
        } catch (Exception e) {
            throw GcpException.internal("The BigQuery SQL engine (floci-duck) is unreachable: " + e.getMessage());
        }
        return parse(response);
    }

    /** Resolves a host name to an address; {@link InetAddress#getByName} outside tests. */
    interface HostResolver {
        InetAddress resolve(String host) throws UnknownHostException;
    }

    /**
     * The URI for {@code path} on floci-duck. {@link URI} leaves the host empty for a name with an
     * underscore, such as Docker Compose's {@code <service>.<project>_default}, and {@link HttpClient}
     * refuses such a URI, so that name is resolved here and the request goes to its address.
     */
    static URI requestUri(String baseUrl, String path, HostResolver resolver) {
        URI uri = URI.create(baseUrl + path);
        if (uri.getHost() != null || uri.getRawAuthority() == null) {
            return uri;
        }
        String authority = uri.getRawAuthority();
        int colon = authority.lastIndexOf(':');
        String host = colon < 0 ? authority : authority.substring(0, colon);
        try {
            int port = colon < 0 ? -1 : Integer.parseInt(authority.substring(colon + 1));
            InetAddress address = resolver.resolve(host);
            return new URI(uri.getScheme(), null, address.getHostAddress(), port, uri.getPath(), uri.getQuery(), null);
        } catch (UnknownHostException | URISyntaxException | NumberFormatException e) {
            throw GcpException.internal("The BigQuery SQL engine (floci-duck) is unreachable: cannot resolve "
                    + authority + ": " + e.getMessage());
        }
    }

    @SuppressWarnings("unchecked")
    private DuckResult parse(String response) {
        JsonNode root;
        try {
            root = mapper.readTree(response);
        } catch (Exception e) {
            throw GcpException.internal("Unreadable response from the BigQuery SQL engine: " + e.getMessage());
        }
        if (!"success".equals(JsonNodes.text(root.path("status")))) {
            throw new DuckSqlException(JsonNodes.text(root.path("message"), "Query failed"));
        }
        return result(root);
    }

    @SuppressWarnings("unchecked")
    private DuckResult result(JsonNode root) {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (JsonNode row : root.path("rows")) {
            rows.add(mapper.convertValue(row, LinkedHashMap.class));
        }
        List<DuckColumn> columns = null;
        if (root.path("columns").isArray()) {
            columns = new ArrayList<>();
            for (JsonNode column : root.path("columns")) {
                columns.add(new DuckColumn(JsonNodes.text(column.path("name")), JsonNodes.text(column.path("type"))));
            }
        }
        DuckResult followup = root.path("followup").isObject() ? result(root.path("followup")) : null;
        ArrowIpc arrow = null;
        if (root.path("arrow").isObject()) {
            Base64.Decoder base64 = Base64.getDecoder();
            List<ArrowBatch> batches = new ArrayList<>();
            for (JsonNode batch : root.path("arrow").path("batches")) {
                batches.add(new ArrowBatch(base64.decode(JsonNodes.text(batch.path("data"))),
                        JsonNodes.asLong(batch.path("row_count"))));
            }
            arrow = new ArrowIpc(base64.decode(JsonNodes.text(root.path("arrow").path("schema"))), batches);
        }
        return new DuckResult(columns, rows, followup, arrow);
    }
}
