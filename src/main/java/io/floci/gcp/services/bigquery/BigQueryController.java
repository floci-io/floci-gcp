package io.floci.gcp.services.bigquery;

import io.floci.gcp.core.common.GcpException;
import io.floci.gcp.core.common.MediaTypes;
import io.floci.gcp.core.common.PageToken;
import io.floci.gcp.services.bigquery.model.Dataset;
import io.floci.gcp.services.bigquery.model.ErrorProto;
import io.floci.gcp.services.bigquery.model.Job;
import io.floci.gcp.services.bigquery.model.JobReference;
import io.floci.gcp.services.bigquery.model.JobStatus;
import io.floci.gcp.services.bigquery.model.QueryResponse;
import io.floci.gcp.services.bigquery.model.StoredJob;
import io.floci.gcp.services.bigquery.model.Table;
import io.floci.gcp.services.bigquery.model.TableReference;
import io.floci.gcp.services.bigquery.model.TableRow;
import io.floci.gcp.services.bigquery.model.UpdateMode;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.DefaultValue;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.HeaderParam;
import jakarta.ws.rs.PATCH;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * BigQuery REST (Discovery) control plane, served under {@code /bigquery/v2/projects}.
 * Mirrors the GCS REST controller pattern: thin methods delegating to {@link BigQueryService}.
 */
@ApplicationScoped
@Path("/bigquery/v2/projects")
@Produces(MediaTypes.APPLICATION_JSON_UTF8)
public class BigQueryController {

    private final BigQueryService service;

    @Inject
    public BigQueryController(BigQueryService service) {
        this.service = service;
    }

    // ── Datasets ─────────────────────────────────────────────────────────────────

    @POST
    @Path("/{projectId}/datasets")
    @Consumes(MediaType.APPLICATION_JSON)
    public Response insertDataset(@PathParam("projectId") String projectId, Dataset body) {
        return Response.ok(service.createDataset(projectId, body != null ? body : new Dataset())).build();
    }

    @GET
    @Path("/{projectId}/datasets")
    public Response listDatasets(@PathParam("projectId") String projectId,
            @QueryParam("maxResults") @DefaultValue("0") int maxResults,
            @QueryParam("pageToken") String pageToken) {
        List<Dataset> all = service.listDatasets(projectId);
        PageToken.Page<Dataset> page = PageToken.paginate(all, maxResults, pageToken);
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("kind", "bigquery#datasetList");
        if (!page.items().isEmpty()) {
            resp.put("datasets", page.items());
        }
        if (page.nextPageToken() != null) {
            resp.put("nextPageToken", page.nextPageToken());
        }
        return Response.ok(resp).build();
    }

    @GET
    @Path("/{projectId}/datasets/{datasetId}")
    public Response getDataset(@PathParam("projectId") String projectId,
            @PathParam("datasetId") String datasetId) {
        return Response.ok(service.getDataset(projectId, datasetId)).build();
    }

    @PATCH
    @Path("/{projectId}/datasets/{datasetId}")
    @Consumes(MediaType.APPLICATION_JSON)
    public Response patchDataset(@PathParam("projectId") String projectId,
            @PathParam("datasetId") String datasetId,
            @QueryParam("updateMode") String updateMode, Dataset body) {
        return Response.ok(service.patchDataset(projectId, datasetId,
                body != null ? body : new Dataset(), UpdateMode.from(updateMode))).build();
    }

    @PUT
    @Path("/{projectId}/datasets/{datasetId}")
    @Consumes(MediaType.APPLICATION_JSON)
    public Response updateDataset(@PathParam("projectId") String projectId,
            @PathParam("datasetId") String datasetId,
            @QueryParam("updateMode") String updateMode, Dataset body) {
        return Response.ok(service.updateDataset(projectId, datasetId,
                body != null ? body : new Dataset(), UpdateMode.from(updateMode))).build();
    }

    @POST
    @Path("/{projectId}/datasets/{datasetId}")
    @Consumes(MediaType.APPLICATION_JSON)
    public Response postDatasetMethodOverride(@PathParam("projectId") String projectId,
            @PathParam("datasetId") String datasetId,
            @HeaderParam("X-HTTP-Method-Override") String methodOverride,
            @QueryParam("updateMode") String updateMode, Dataset body) {
        if ("PATCH".equalsIgnoreCase(methodOverride)) {
            return Response.ok(service.patchDataset(projectId, datasetId,
                    body != null ? body : new Dataset(), UpdateMode.from(updateMode))).build();
        }
        throw GcpException.invalidArgument("unsupported method override: " + methodOverride);
    }

    @DELETE
    @Path("/{projectId}/datasets/{datasetId}")
    public Response deleteDataset(@PathParam("projectId") String projectId,
            @PathParam("datasetId") String datasetId,
            @QueryParam("deleteContents") @DefaultValue("false") boolean deleteContents) {
        service.deleteDataset(projectId, datasetId, deleteContents);
        return Response.noContent().build();
    }

    // ── Tables ───────────────────────────────────────────────────────────────────

    @POST
    @Path("/{projectId}/datasets/{datasetId}/tables")
    @Consumes(MediaType.APPLICATION_JSON)
    public Response insertTable(@PathParam("projectId") String projectId,
            @PathParam("datasetId") String datasetId, Table body) {
        return Response.ok(service.createTable(projectId, datasetId, body != null ? body : new Table())).build();
    }

    @GET
    @Path("/{projectId}/datasets/{datasetId}/tables")
    public Response listTables(@PathParam("projectId") String projectId,
            @PathParam("datasetId") String datasetId,
            @QueryParam("maxResults") @DefaultValue("0") int maxResults,
            @QueryParam("pageToken") String pageToken) {
        List<Table> all = service.listTables(projectId, datasetId);
        PageToken.Page<Table> page = PageToken.paginate(all, maxResults, pageToken);
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("kind", "bigquery#tableList");
        if (!page.items().isEmpty()) {
            resp.put("tables", page.items());
        }
        resp.put("totalItems", all.size());
        if (page.nextPageToken() != null) {
            resp.put("nextPageToken", page.nextPageToken());
        }
        return Response.ok(resp).build();
    }

    @GET
    @Path("/{projectId}/datasets/{datasetId}/tables/{tableId}")
    public Response getTable(@PathParam("projectId") String projectId,
            @PathParam("datasetId") String datasetId, @PathParam("tableId") String tableId) {
        Table table = service.getTable(projectId, datasetId, tableId);
        return Response.ok(BigQueryService.ANON_DATASET.equals(datasetId) ? asQueryResult(table) : table).build();
    }

    /** A query's anonymous destination table, naming its fields as the query's results do. */
    private static Table asQueryResult(Table stored) {
        Table table = new Table();
        table.setTableReference(stored.getTableReference());
        table.setId(stored.getId());
        table.setType(stored.getType());
        table.setSchema(RowCodec.resultSchema(stored.getSchema()));
        table.setCreationTime(stored.getCreationTime());
        table.setLastModifiedTime(stored.getLastModifiedTime());
        table.setNumRows(stored.getNumRows());
        return table;
    }

    @PATCH
    @Path("/{projectId}/datasets/{datasetId}/tables/{tableId}")
    @Consumes(MediaType.APPLICATION_JSON)
    public Response patchTable(@PathParam("projectId") String projectId,
            @PathParam("datasetId") String datasetId, @PathParam("tableId") String tableId, Table body) {
        return Response.ok(service.patchTable(projectId, datasetId, tableId, body != null ? body : new Table())).build();
    }

    @PUT
    @Path("/{projectId}/datasets/{datasetId}/tables/{tableId}")
    @Consumes(MediaType.APPLICATION_JSON)
    public Response updateTable(@PathParam("projectId") String projectId,
            @PathParam("datasetId") String datasetId, @PathParam("tableId") String tableId, Table body) {
        return Response.ok(service.updateTable(projectId, datasetId, tableId, body != null ? body : new Table())).build();
    }

    @POST
    @Path("/{projectId}/datasets/{datasetId}/tables/{tableId}")
    @Consumes(MediaType.APPLICATION_JSON)
    public Response postTableMethodOverride(@PathParam("projectId") String projectId,
            @PathParam("datasetId") String datasetId, @PathParam("tableId") String tableId,
            @HeaderParam("X-HTTP-Method-Override") String methodOverride, Table body) {
        if ("PATCH".equalsIgnoreCase(methodOverride)) {
            return Response.ok(service.patchTable(projectId, datasetId, tableId, body != null ? body : new Table())).build();
        }
        throw GcpException.invalidArgument("unsupported method override: " + methodOverride);
    }

    @DELETE
    @Path("/{projectId}/datasets/{datasetId}/tables/{tableId}")
    public Response deleteTable(@PathParam("projectId") String projectId,
            @PathParam("datasetId") String datasetId, @PathParam("tableId") String tableId) {
        service.deleteTable(projectId, datasetId, tableId);
        return Response.noContent().build();
    }

    // ── Table data ───────────────────────────────────────────────────────────────

    @POST
    @Path("/{projectId}/datasets/{datasetId}/tables/{tableId}/insertAll")
    @Consumes(MediaType.APPLICATION_JSON)
    public Response insertAll(@PathParam("projectId") String projectId,
            @PathParam("datasetId") String datasetId, @PathParam("tableId") String tableId,
            Map<String, Object> body) {
        boolean skipInvalidRows = boolValue(body, "skipInvalidRows");
        boolean ignoreUnknownValues = boolValue(body, "ignoreUnknownValues");
        List<Map<String, Object>> insertErrors = service.insertAll(projectId, datasetId, tableId,
                extractInsertRows(body), skipInvalidRows, ignoreUnknownValues);
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("kind", "bigquery#tableDataInsertAllResponse");
        if (!insertErrors.isEmpty()) {
            resp.put("insertErrors", insertErrors);
        }
        return Response.ok(resp).build();
    }

    @GET
    @Path("/{projectId}/datasets/{datasetId}/tables/{tableId}/data")
    public Response listTableData(@PathParam("projectId") String projectId,
            @PathParam("datasetId") String datasetId, @PathParam("tableId") String tableId,
            @QueryParam("maxResults") Long maxResults,
            @QueryParam("pageToken") String pageToken,
            @QueryParam("startIndex") Long startIndex,
            @QueryParam("formatOptions.useInt64Timestamp") Boolean useInt64Timestamp,
            @QueryParam("formatOptions.timestampOutputFormat") String timestampOutputFormat) {
        BigQueryService.TableData data = service.listTableData(projectId, datasetId, tableId,
                RowCodec.TimestampFormat.of(useInt64Timestamp, timestampOutputFormat));
        PageToken.Page<TableRow> page = pageRows(data.rows(), maxResults, pageToken, startIndex);
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("kind", "bigquery#tableDataList");
        resp.put("totalRows", String.valueOf(data.rows().size()));
        if (!page.items().isEmpty()) {
            resp.put("rows", page.items());
        }
        if (page.nextPageToken() != null) {
            resp.put("pageToken", page.nextPageToken());
        }
        return Response.ok(resp).build();
    }

    // ── Queries / Jobs ─────────────────────────────────────────────────────────────

    @POST
    @Path("/{projectId}/queries")
    @Consumes(MediaType.APPLICATION_JSON)
    public Response query(@PathParam("projectId") String projectId, Map<String, Object> body) {
        Map<String, Object> request = body != null ? body : Map.of();
        String location = (String) request.get("location");
        BigQueryService.QueryOptions options = queryOptions(request, Boolean.TRUE.equals(request.get("dryRun")));
        StoredJob job = service.query(projectId, location, null, options);

        Map<String, Object> formatOptions = asMap(request.get("formatOptions"));
        RowCodec.TimestampFormat format = formatOptions != null
                ? RowCodec.TimestampFormat.of(formatOptions.get("useInt64Timestamp") instanceof Boolean b ? b : null,
                        (String) formatOptions.get("timestampOutputFormat"))
                : RowCodec.TimestampFormat.FLOAT64;
        Long maxResults = request.get("maxResults") instanceof Number n ? n.longValue() : null;
        QueryResponse resp = job.isDryRun() ? buildDryRunResponse(job)
                : buildQueryResponse(job, maxResults, null, null, format);
        resp.setKind("bigquery#queryResponse");
        return Response.ok(resp).build();
    }

    @GET
    @Path("/{projectId}/queries/{jobId}")
    public Response getQueryResults(@PathParam("projectId") String projectId,
            @PathParam("jobId") String jobId,
            @QueryParam("location") String location,
            @QueryParam("maxResults") Long maxResults,
            @QueryParam("pageToken") String pageToken,
            @QueryParam("startIndex") Long startIndex,
            @QueryParam("formatOptions.useInt64Timestamp") Boolean useInt64Timestamp,
            @QueryParam("formatOptions.timestampOutputFormat") String timestampOutputFormat) {
        StoredJob job = service.getJob(projectId, jobId, location);
        QueryResponse resp = buildQueryResponse(job, maxResults, pageToken, startIndex,
                RowCodec.TimestampFormat.of(useInt64Timestamp, timestampOutputFormat));
        resp.setKind("bigquery#getQueryResultsResponse");
        return Response.ok(resp).build();
    }

    @POST
    @Path("/{projectId}/jobs")
    @Consumes(MediaType.APPLICATION_JSON)
    public Response insertJob(@PathParam("projectId") String projectId, Job body) {
        Map<String, Object> configuration = body != null ? body.getConfiguration() : null;
        String location = body != null && body.getJobReference() != null ? body.getJobReference().getLocation() : null;
        String jobId = body != null && body.getJobReference() != null ? body.getJobReference().getJobId() : null;
        Map<String, Object> loadConfig = configuration != null ? asMap(configuration.get("load")) : null;
        if (loadConfig != null) {
            return Response.ok(buildJob(service.load(projectId, location, jobId, loadConfig, null))).build();
        }
        Map<String, Object> copyConfig = configuration != null ? asMap(configuration.get("copy")) : null;
        if (copyConfig != null) {
            return Response.ok(buildJob(service.copy(projectId, location, jobId, copyConfig))).build();
        }
        Map<String, Object> queryConfig = configuration != null ? asMap(configuration.get("query")) : null;
        if (queryConfig == null || queryConfig.get("query") == null) {
            throw GcpException.invalidArgument(
                    "Only QUERY, LOAD, and COPY jobs are supported by the floci BigQuery emulator");
        }
        boolean dryRun = Boolean.TRUE.equals(configuration.get("dryRun"));
        BigQueryService.QueryOptions options = queryOptions(queryConfig, dryRun);

        return Response.ok(buildJob(service.insertQuery(projectId, location, jobId, options))).build();
    }

    @GET
    @Path("/{projectId}/jobs/{jobId}")
    public Response getJob(@PathParam("projectId") String projectId, @PathParam("jobId") String jobId,
            @QueryParam("location") String location) {
        return Response.ok(buildJob(service.getJob(projectId, jobId, location))).build();
    }

    @GET
    @Path("/{projectId}/jobs")
    public Response listJobs(@PathParam("projectId") String projectId,
            @QueryParam("maxResults") @DefaultValue("0") int maxResults,
            @QueryParam("pageToken") String pageToken) {
        List<StoredJob> all = service.listJobs(projectId);
        PageToken.Page<StoredJob> page = PageToken.paginate(all, maxResults, pageToken);
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("kind", "bigquery#jobList");
        if (!page.items().isEmpty()) {
            resp.put("jobs", page.items().stream().map(BigQueryController::buildJob).toList());
        }
        if (page.nextPageToken() != null) {
            resp.put("nextPageToken", page.nextPageToken());
        }
        return Response.ok(resp).build();
    }

    @POST
    @Path("/{projectId}/jobs/{jobId}/cancel")
    public Response cancelJob(@PathParam("projectId") String projectId, @PathParam("jobId") String jobId,
            @QueryParam("location") String location) {
        // Jobs complete synchronously, so cancel just echoes the (already DONE) job.
        StoredJob job = service.getJob(projectId, jobId, location);
        return Response.ok(Map.of(
                "kind", "bigquery#jobCancelResponse",
                "job", buildJob(job))).build();
    }

    @DELETE
    @Path("/{projectId}/jobs/{jobId}/delete")
    public Response deleteJob(@PathParam("projectId") String projectId, @PathParam("jobId") String jobId,
            @QueryParam("location") String location) {
        service.deleteJob(projectId, jobId, location);
        return Response.noContent().build();
    }

    // ── Helpers ──────────────────────────────────────────────────────────────────

    private static BigQueryService.QueryOptions queryOptions(Map<String, Object> config, boolean dryRun) {
        Map<String, Object> defaultDataset = asMap(config.get("defaultDataset"));
        String defaultDatasetId = defaultDataset != null ? string(defaultDataset.get("datasetId"),
                "defaultDataset.datasetId") : null;
        String defaultProjectId = defaultDataset != null ? string(defaultDataset.get("projectId"),
                "defaultDataset.projectId") : null;
        Boolean useLegacySql = config.get("useLegacySql") instanceof Boolean b ? b : null;
        Map<String, Object> destination = asMap(config.get("destinationTable"));
        TableReference destinationTable = destination != null
                ? new TableReference(string(destination.get("projectId"), "destinationTable.projectId"),
                        string(destination.get("datasetId"), "destinationTable.datasetId"),
                        string(destination.get("tableId"), "destinationTable.tableId"))
                : null;
        return new BigQueryService.QueryOptions(string(config.get("query"), "query"), defaultDatasetId,
                queryParameters(config.get("queryParameters")),
                string(config.get("parameterMode"), "parameterMode"), dryRun, useLegacySql, destinationTable,
                disposition(config.get("writeDisposition"), "writeDisposition", WRITE_DISPOSITIONS),
                disposition(config.get("createDisposition"), "createDisposition", CREATE_DISPOSITIONS),
                schemaUpdateOptions(config.get("schemaUpdateOptions")),
                copyMap(config.get("timePartitioning"), "timePartitioning"),
                copyMap(config.get("rangePartitioning"), "rangePartitioning"),
                defaultProjectId, scriptIncompatibleOptions(config));
    }

    private static Set<String> scriptIncompatibleOptions(Map<String, Object> config) {
        Set<String> options = new LinkedHashSet<>();
        for (String name : List.of("clustering", "destinationEncryptionConfiguration",
                "userDefinedFunctionResources")) {
            if (config.containsKey(name)) {
                options.add(name);
            }
        }
        return options;
    }

    private static Map<String, Object> copyMap(Object raw, String field) {
        if (raw == null) {
            return null;
        }
        if (!(raw instanceof Map<?, ?> map)) {
            throw QueryEngine.invalidQuery(field + " must be an object");
        }
        Map<String, Object> copy = new LinkedHashMap<>();
        map.forEach((key, value) -> copy.put(String.valueOf(key), value));
        return copy;
    }

    /**
     * Checks the element type rather than casting the list: erasure makes the cast succeed and the
     * failure surface later as a ClassCastException, which has no exception mapper and so reaches
     * the client as a 500 with no GCP error body at all.
     */
    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> queryParameters(Object raw) {
        if (raw == null) {
            return List.of();
        }
        if (!(raw instanceof List<?> list)) {
            throw QueryEngine.invalidQuery("queryParameters must be an array");
        }
        for (Object entry : list) {
            if (!(entry instanceof Map<?, ?>)) {
                throw QueryEngine.invalidQuery("Each entry of queryParameters must be an object");
            }
        }
        return (List<Map<String, Object>>) list;
    }

    private static List<String> schemaUpdateOptions(Object raw) {
        if (raw == null) {
            return List.of();
        }
        if (!(raw instanceof List<?> list)) {
            throw QueryEngine.invalidQuery("schemaUpdateOptions must be an array");
        }
        List<String> options = new ArrayList<>(list.size());
        for (Object entry : list) {
            options.add(string(entry, "schemaUpdateOptions entry"));
        }
        return options;
    }

    private static final Set<String> WRITE_DISPOSITIONS =
            Set.of("WRITE_TRUNCATE", "WRITE_TRUNCATE_DATA", "WRITE_APPEND", "WRITE_EMPTY");
    private static final Set<String> CREATE_DISPOSITIONS = Set.of("CREATE_IF_NEEDED", "CREATE_NEVER");

    /** An unknown disposition is a bad request, not a silent fallback to the default. */
    private static String disposition(Object raw, String field, Set<String> allowed) {
        String value = string(raw, field);
        if (value != null && !allowed.contains(value)) {
            throw GcpException.invalidArgument("Invalid value for " + field + ": " + value).withReason("invalid");
        }
        return value;
    }

    private static String string(Object raw, String field) {
        if (raw == null || raw instanceof String) {
            return (String) raw;
        }
        throw QueryEngine.invalidQuery(field + " must be a string");
    }

    private static QueryResponse buildDryRunResponse(StoredJob job) {
        QueryResponse resp = new QueryResponse();
        resp.setJobReference(new JobReference(job.getProjectId(), null, job.getLocation()));
        resp.setJobComplete(true);
        resp.setCacheHit(false);
        resp.setSchema(RowCodec.resultSchema(job.getSchema()));
        resp.setTotalBytesProcessed(job.getTotalBytesProcessed());
        return resp;
    }

    private QueryResponse buildQueryResponse(StoredJob job, Long maxResults, String pageToken,
            Long startIndex, RowCodec.TimestampFormat format) {
        QueryResponse resp = new QueryResponse();
        resp.setJobReference(new JobReference(job.getProjectId(), job.getJobId(), job.getLocation()));
        resp.setJobComplete(true);
        if (job.failed()) {
            // Failed jobs surface as a completed 200 response with embedded errors; the
            // Java SDK's Job.getQueryResults() then reads the failure from job status.
            resp.setErrors(List.of(new ErrorProto(job.getErrorReason(), null, job.getErrorMessage())));
            return resp;
        }
        resp.setCacheHit(false);
        resp.setTotalBytesProcessed(job.getTotalBytesProcessed() != null ? job.getTotalBytesProcessed() : "0");
        if (job.getDestinationTableId() == null) {
            // DML/DDL: no schema, so the SDK falls back to the job and an empty result.
            resp.setNumDmlAffectedRows(job.getNumDmlAffectedRows());
            resp.setDmlStats(job.getDmlStats());
            resp.setTotalRows("0");
            return resp;
        }

        BigQueryService.TableData data = service.queryResults(job.getProjectId(), job, format);
        resp.setSchema(RowCodec.resultSchema(data.schema()));
        resp.setTotalRows(String.valueOf(data.rows().size()));
        PageToken.Page<TableRow> page = pageRows(data.rows(), maxResults, pageToken, startIndex);
        if (!page.items().isEmpty()) {
            resp.setRows(page.items());
        }
        resp.setPageToken(page.nextPageToken());
        return resp;
    }

    static Job buildJob(StoredJob sj) {
        Job job = new Job();
        // A dry run reserves no job id, and real BigQuery creates no job for one, so there is
        // nothing to name here. Concatenating a null id would emit the literal string "null".
        if (sj.getJobId() != null) {
            job.setId(sj.getProjectId() + ":" + sj.getLocation() + "." + sj.getJobId());
        }
        job.setJobReference(new JobReference(sj.getProjectId(), sj.getJobId(), sj.getLocation()));
        if ("LOAD".equals(sj.getJobType())) {
            return buildLoadJob(sj, job);
        }
        if ("COPY".equals(sj.getJobType())) {
            return buildCopyJob(sj, job);
        }

        Map<String, Object> queryConfig = new LinkedHashMap<>();
        queryConfig.put("query", sj.getQuery());
        queryConfig.put("useLegacySql", false);
        if (sj.getDestinationTableId() != null) {
            queryConfig.put("destinationTable", Map.of(
                    "projectId", sj.getProjectId(),
                    "datasetId", sj.getDestinationDatasetId(),
                    "tableId", sj.getDestinationTableId()));
        } else if (sj.getDdlTargetTable() != null) {
            // BigQuery also reports the table a DDL statement acted on as the job's destination;
            // dbt-bigquery reads it after CREATE TABLE ... AS SELECT to count the new table's rows.
            queryConfig.put("destinationTable", sj.getDdlTargetTable());
        }
        Map<String, Object> configuration = new LinkedHashMap<>();
        configuration.put("jobType", "QUERY");
        configuration.put("query", queryConfig);
        if (sj.isDryRun()) {
            configuration.put("dryRun", true);
        }
        job.setConfiguration(configuration);

        JobStatus status = new JobStatus();
        status.setState(sj.getState());
        if (sj.failed()) {
            ErrorProto error = new ErrorProto(sj.getErrorReason(), "query", sj.getErrorMessage());
            status.setErrorResult(error);
            status.setErrors(List.of(error));
        }
        job.setStatus(status);

        if (sj.getCreationTime() != null) {
            Map<String, Object> statistics = new LinkedHashMap<>();
            statistics.put("creationTime", sj.getCreationTime());
            statistics.put("startTime", sj.getCreationTime());
            statistics.put("endTime", sj.getCreationTime());
            Map<String, Object> queryStatistics = new LinkedHashMap<>();
            String bytes = sj.getTotalBytesProcessed() != null ? sj.getTotalBytesProcessed() : "0";
            queryStatistics.put("totalBytesProcessed", bytes);
            statistics.put("totalBytesProcessed", bytes);
            queryStatistics.put("statementType", sj.getStatementType() != null ? sj.getStatementType() : "SELECT");
            if (sj.isDryRun() && sj.getSchema() != null) {
                queryStatistics.put("schema", RowCodec.resultSchema(sj.getSchema()));
            }
            if (sj.getNumDmlAffectedRows() != null) {
                queryStatistics.put("numDmlAffectedRows", sj.getNumDmlAffectedRows());
            }
            if (sj.getDmlStats() != null) {
                queryStatistics.put("dmlStats", sj.getDmlStats());
            }
            if (sj.getDdlOperationPerformed() != null) {
                queryStatistics.put("ddlOperationPerformed", sj.getDdlOperationPerformed());
            }
            if (sj.getDdlTargetTable() != null) {
                queryStatistics.put("ddlTargetTable", sj.getDdlTargetTable());
            }
            if (sj.getDdlTargetDataset() != null) {
                queryStatistics.put("ddlTargetDataset", sj.getDdlTargetDataset());
            }
            statistics.put("query", queryStatistics);
            job.setStatistics(statistics);
        }
        return job;
    }

    private static Job buildLoadJob(StoredJob sj, Job job) {
        Map<String, Object> configuration = new LinkedHashMap<>();
        configuration.put("jobType", "LOAD");
        configuration.put("load", sj.getLoadConfiguration());
        job.setConfiguration(configuration);
        job.setStatus(status(sj, null));
        Map<String, Object> statistics = new LinkedHashMap<>();
        statistics.put("creationTime", sj.getCreationTime());
        statistics.put("startTime", sj.getCreationTime());
        statistics.put("endTime", sj.getCreationTime());
        if (sj.getLoadStatistics() != null) {
            statistics.put("load", sj.getLoadStatistics());
        }
        job.setStatistics(statistics);
        return job;
    }

    private static Job buildCopyJob(StoredJob sj, Job job) {
        Map<String, Object> configuration = new LinkedHashMap<>();
        configuration.put("jobType", "COPY");
        configuration.put("copy", sj.getCopyConfiguration());
        job.setConfiguration(configuration);
        job.setStatus(status(sj, null));
        Map<String, Object> statistics = new LinkedHashMap<>();
        statistics.put("creationTime", sj.getCreationTime());
        statistics.put("startTime", sj.getCreationTime());
        statistics.put("endTime", sj.getCreationTime());
        if (sj.getCopyStatistics() != null) {
            statistics.put("copy", sj.getCopyStatistics());
        }
        job.setStatistics(statistics);
        return job;
    }

    private static JobStatus status(StoredJob sj, String location) {
        JobStatus status = new JobStatus();
        status.setState(sj.getState());
        if (sj.failed()) {
            ErrorProto error = new ErrorProto(sj.getErrorReason(), location, sj.getErrorMessage());
            status.setErrorResult(error);
            status.setErrors(List.of(error));
        }
        return status;
    }

    /**
     * Row paging for tabledata.list / query results: {@code maxResults} is nullable —
     * {@code 0} means zero rows (the SDK's {@code Job.waitFor} sends 0), absent means all.
     * A non-empty {@code pageToken} wins over {@code startIndex}: the SDK's auto-paging
     * sends the token together with a default {@code startIndex=0}.
     */
    private static PageToken.Page<TableRow> pageRows(List<TableRow> all, Long maxResults,
            String pageToken, Long startIndex) {
        if (maxResults != null && maxResults == 0) {
            return new PageToken.Page<>(List.of(), null);
        }
        PageToken.Cursor cursor = PageToken.decodeCursor(pageToken);
        int offset = pageToken != null && !pageToken.isBlank()
                ? cursor.offset()
                : startIndex != null ? (int) Math.min(startIndex, Integer.MAX_VALUE) : 0;
        if (offset < 0 || offset >= all.size()) {
            return new PageToken.Page<>(List.of(), null);
        }
        int size = maxResults != null && maxResults > 0
                ? (int) Math.min(maxResults, Integer.MAX_VALUE)
                : cursor.pageSize() != null && cursor.pageSize() > 0 ? cursor.pageSize() : all.size();
        int end = Math.min(offset + size, all.size());
        List<TableRow> items = List.copyOf(all.subList(offset, end));
        String next = end < all.size() ? PageToken.encode(end, size) : null;
        return new PageToken.Page<>(items, next);
    }

    @SuppressWarnings("unchecked")
    private static List<BigQueryService.InsertRow> extractInsertRows(Map<String, Object> body) {
        List<BigQueryService.InsertRow> result = new ArrayList<>();
        if (body == null) {
            return result;
        }
        Object rows = body.get("rows");
        if (!(rows instanceof List<?> list)) {
            return result;
        }
        for (int i = 0; i < list.size(); i++) {
            Object json = list.get(i) instanceof Map<?, ?> rowMap
                    ? ((Map<String, Object>) rowMap).get("json") : null;
            if (!(json instanceof Map)) {
                throw GcpException.invalidArgument(
                        "Insert entry at index " + i + " is missing the required json row payload")
                        .withReason("invalid");
            }
            result.add(new BigQueryService.InsertRow(i, (Map<String, Object>) json));
        }
        return result;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object o) {
        return o instanceof Map ? (Map<String, Object>) o : null;
    }

    private static boolean boolValue(Map<String, Object> body, String key) {
        return body != null && Boolean.TRUE.equals(body.get(key));
    }
}
