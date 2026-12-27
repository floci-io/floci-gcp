package io.floci.gcp.services.gcs;

import io.floci.gcp.config.EmulatorConfig;
import io.floci.gcp.core.common.GcpException;
import io.floci.gcp.core.common.MediaTypes;
import io.floci.gcp.core.common.PageToken;
import io.floci.gcp.core.common.RequestBaseUrl;
import io.floci.gcp.services.credentials.GcsAuthorizationService;
import io.floci.gcp.services.gcs.model.GcsBucket;
import io.floci.gcp.services.gcs.model.StoredAcl;
import io.floci.gcp.services.iam.GcsIamAuthorizationService;
import io.floci.gcp.services.iam.IamBucketPolicyService;
import io.floci.gcp.services.iam.model.StoredPolicy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.DefaultValue;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.HeaderParam;
import jakarta.ws.rs.OPTIONS;
import jakarta.ws.rs.PATCH;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriInfo;
import tools.jackson.databind.ObjectMapper;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@ApplicationScoped
@Path("/storage/v1/b")
@Produces(MediaTypes.APPLICATION_JSON_UTF8)
public class GcsBucketController {

    // Injected per request rather than threaded through every method signature: the
    // request URI is where the authority lives on HTTP/2, which carries no Host header.
    @Context
    UriInfo uriInfo;

    private final GcsService service;
    private final EmulatorConfig config;
    private final IamBucketPolicyService bucketPolicyService;
    private final ObjectMapper objectMapper;
	private final GcsAuthorizationService authorizationService;
    private final GcsIamAuthorizationService iamAuthorizationService;

    @Inject
    public GcsBucketController(GcsService service, EmulatorConfig config,
            IamBucketPolicyService bucketPolicyService, ObjectMapper objectMapper,
            GcsAuthorizationService authorizationService, GcsIamAuthorizationService iamAuthorizationService) {
        this.service = service;
        this.config = config;
        this.bucketPolicyService = bucketPolicyService;
        this.objectMapper = objectMapper;
		this.authorizationService = authorizationService;
        this.iamAuthorizationService = iamAuthorizationService;
    }

    @OPTIONS
    public Response optionsRoot() {
        return Response.ok().build();
    }

    @OPTIONS
    @Path("/{anyPath: .*}")
    public Response options() {
        return Response.ok().build();
    }

    @POST
    @Consumes(MediaType.WILDCARD)
    public Response createBucket(@QueryParam("project") String project,
            @Context HttpHeaders headers, byte[] body) {
		authorizationService.rejectDownscopedToken(headers.getHeaderString(HttpHeaders.AUTHORIZATION));
        Map<String, Object> parsed = parseJsonBody(body);
        String name = parsed != null ? (String) parsed.get("name") : null;
        if (name == null || name.isBlank()) {
            throw GcpException.invalidArgument("bucket name is required");
        }
        GcsBucket bucket = service.createBucket(name, project, requestBaseUrl(headers), parsed,
                headers.getHeaderString(HttpHeaders.AUTHORIZATION));
        return Response.ok(bucket).build();
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> parseJsonBody(byte[] body) {
        if (body == null || body.length == 0) {
            return Map.of();
        }
        try {
            return objectMapper.readValue(body, Map.class);
        } catch (Exception e) {
            throw GcpException.invalidArgument("invalid JSON body");
        }
    }

    @GET
    public Response listBuckets(@QueryParam("project") String project,
            @QueryParam("maxResults") @DefaultValue("0") int maxResults,
			@HeaderParam(HttpHeaders.AUTHORIZATION) String authorization,
            @QueryParam("pageToken") String pageToken,
            @QueryParam("softDeleted") boolean softDeleted) {
		authorizationService.rejectDownscopedToken(authorization);
        List<GcsBucket> all = softDeleted
                ? service.listSoftDeletedBuckets(project) : service.listBuckets(project);
        PageToken.Page<GcsBucket> page = PageToken.paginate(all, maxResults, pageToken);
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("kind", "storage#buckets");
        if (!page.items().isEmpty()) {
            response.put("items", page.items());
        }
        if (page.nextPageToken() != null) {
            response.put("nextPageToken", page.nextPageToken());
        }
        return Response.ok(response).build();
    }

    @GET
    @Path("/{bucket}")
	public Response getBucket(@PathParam("bucket") String bucket,
			@HeaderParam(HttpHeaders.AUTHORIZATION) String authorization,
            @QueryParam("generation") String generation,
            @QueryParam("softDeleted") boolean softDeleted) {
        if (softDeleted) {
            GcsBucket deleted = service.getSoftDeletedBucket(bucket, generation);
            iamAuthorizationService.requireSoftDeletedBucketPermission(
                    authorization, bucket, deleted.getProjectId(), "storage.buckets.get");
            return Response.ok(deleted).build();
        }
        iamAuthorizationService.requireBucketPermission(authorization, bucket, "storage.buckets.get");
        return Response.ok(generation == null
                ? service.getBucket(bucket) : service.getBucket(bucket, generation)).build();
    }

    @PATCH
    @Path("/{bucket}")
    @Consumes(MediaType.APPLICATION_JSON)
	public Response patchBucket(@PathParam("bucket") String bucket,
			@HeaderParam(HttpHeaders.AUTHORIZATION) String authorization, Map<String, Object> body) {
        iamAuthorizationService.requireBucketPermission(authorization, bucket, "storage.buckets.update");
        return Response.ok(service.updateBucket(bucket, body)).build();
    }

    @POST
    @Path("/{bucket}")
    @Consumes(MediaType.APPLICATION_JSON)
    public Response postBucketMethodOverride(@PathParam("bucket") String bucket,
            @HeaderParam("X-HTTP-Method-Override") String methodOverride,
			@HeaderParam(HttpHeaders.AUTHORIZATION) String authorization,
            Map<String, Object> body) {
        iamAuthorizationService.requireBucketPermission(authorization, bucket, "storage.buckets.update");
        if ("PATCH".equalsIgnoreCase(methodOverride)) {
            return Response.ok(service.updateBucket(bucket, body)).build();
        }
        throw GcpException.invalidArgument("unsupported method override: " + methodOverride);
    }

    @DELETE
    @Path("/{bucket}")
	public Response deleteBucket(@PathParam("bucket") String bucket,
			@HeaderParam(HttpHeaders.AUTHORIZATION) String authorization) {
        iamAuthorizationService.requireBucketPermission(authorization, bucket, "storage.buckets.delete");
        service.deleteBucket(bucket);
        return Response.noContent().build();
    }

    @POST
    @Path("/{bucket}/restore")
    public Response restoreBucket(@PathParam("bucket") String bucket,
            @HeaderParam(HttpHeaders.AUTHORIZATION) String authorization,
            @QueryParam("generation") String generation) {
        GcsBucket deleted = service.getSoftDeletedBucket(bucket, generation);
        iamAuthorizationService.requireSoftDeletedBucketPermission(
                authorization, bucket, deleted.getProjectId(), "storage.buckets.restore");
        return Response.ok(service.restoreBucket(bucket, generation)).build();
    }

    @POST
    @Path("/{bucket}/lockRetentionPolicy")
    public Response lockRetentionPolicy(@PathParam("bucket") String bucket,
			@HeaderParam(HttpHeaders.AUTHORIZATION) String authorization,
            @QueryParam("ifMetagenerationMatch") Long ifMetagenerationMatch) {
        iamAuthorizationService.requireBucketPermission(authorization, bucket, "storage.buckets.update");
        return Response.ok(service.lockRetentionPolicy(bucket, ifMetagenerationMatch)).build();
    }

    @GET
    @Path("/{bucket}/storageLayout")
	public Response getStorageLayout(@PathParam("bucket") String bucket,
			@HeaderParam(HttpHeaders.AUTHORIZATION) String authorization) {
        iamAuthorizationService.requireBucketPermission(authorization, bucket, "storage.objects.list");
        GcsBucket b = service.getBucket(bucket);
        String location = b.getLocation() != null ? b.getLocation() : "US";
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("kind", "storage#storageLayout");
        response.put("bucket", bucket);
        response.put("location", location);
        response.put("locationType", b.getLocationType());
        response.put("hierarchicalNamespace", Map.of("enabled", false));
        return Response.ok(response).build();
    }

    // ── Bucket IAM ────────────────────────────────────────────────────────────

    @GET
    @Path("/{bucket}/iam")
	public Response getBucketIamPolicy(@PathParam("bucket") String bucket,
			@HeaderParam(HttpHeaders.AUTHORIZATION) String authorization) {
        iamAuthorizationService.requireBucketPermission(authorization, bucket, "storage.buckets.getIamPolicy");
        service.getBucket(bucket);
        StoredPolicy policy = bucketPolicyService.getPolicy(bucket);
        return Response.ok(bucketIamResponse(bucket, policy)).build();
    }

    @PUT
    @Path("/{bucket}/iam")
    @Consumes(MediaType.APPLICATION_JSON)
	public Response setBucketIamPolicy(@PathParam("bucket") String bucket,
			@HeaderParam(HttpHeaders.AUTHORIZATION) String authorization, Map<String, Object> body) {
        StoredPolicy policy = parsePolicy(body);
        StoredPolicy storedPolicy = bucketPolicyService.setPolicy(bucket, authorization, policy);
        return Response.ok(bucketIamResponse(bucket, storedPolicy)).build();
    }

    // GCS spells this GET /b/{bucket}/iam/testPermissions?permissions=..., note
    // the slash and the repeated query parameter. The colon form below is the
    // Cloud IAM convention and is kept only so existing callers do not break.
    @GET
    @Path("/{bucket}/iam/testPermissions")
    public Response testBucketIamPermissions(@PathParam("bucket") String bucket,
			@HeaderParam(HttpHeaders.AUTHORIZATION) String authorization,
            @QueryParam("permissions") List<String> permissions) {
        validateTestPermissions(permissions);
        return testPermissionsResponse(bucket, authorization, permissions);
    }

    @POST
    @Path("/{bucket}/iam:testPermissions")
    @Consumes(MediaType.APPLICATION_JSON)
    public Response testBucketIamPermissionsPost(@PathParam("bucket") String bucket,
			@HeaderParam(HttpHeaders.AUTHORIZATION) String authorization,
            Map<String, Object> body) {
        @SuppressWarnings("unchecked")
        List<String> requested = body != null ? (List<String>) body.get("permissions") : List.of();
        return testPermissionsResponse(bucket, authorization, requested);
    }

    private Response testPermissionsResponse(String bucket, String authorization, List<String> requested) {
        authorizationService.rejectDownscopedToken(authorization);
        service.getBucket(bucket);
        List<String> granted = bucketPolicyService.testPermissions(bucket, authorization,
                requested != null ? requested : List.of());
        return Response.ok(Map.of(
                "kind", "storage#testIamPermissionsResponse",
                "permissions", granted)).build();
    }

    private static void validateTestPermissions(List<String> permissions) {
        if (permissions == null || permissions.isEmpty()) {
            throw GcpException.invalidArgument("permissions is required");
        }
        if (permissions.contains("storage.buckets.create")
                || permissions.contains("storage.buckets.list")) {
            throw GcpException.invalidArgument(
                    "storage.buckets.create and storage.buckets.list are project-level permissions");
        }
    }

    // ── Bucket ACLs ───────────────────────────────────────────────────────────

    @GET
    @Path("/{bucket}/acl")
	public Response listBucketAcls(@PathParam("bucket") String bucket,
			@HeaderParam(HttpHeaders.AUTHORIZATION) String authorization) {
		authorizationService.rejectDownscopedToken(authorization);
        List<StoredAcl> items = service.listBucketAcls(bucket);
        return Response.ok(Map.of("kind", "storage#bucketAccessControls", "items", items)).build();
    }

    @POST
    @Path("/{bucket}/acl")
    @Consumes(MediaType.APPLICATION_JSON)
	public Response insertBucketAcl(@PathParam("bucket") String bucket,
			@HeaderParam(HttpHeaders.AUTHORIZATION) String authorization, Map<String, Object> body) {
		authorizationService.rejectDownscopedToken(authorization);
        String entity = body != null ? (String) body.get("entity") : null;
        String role = body != null ? (String) body.get("role") : "READER";
        StoredAcl acl = service.upsertBucketAcl(bucket, entity, role);
        return Response.ok(acl).build();
    }

    @GET
    @Path("/{bucket}/acl/{entity}")
    public Response getBucketAcl(@PathParam("bucket") String bucket,
			@HeaderParam(HttpHeaders.AUTHORIZATION) String authorization,
            @PathParam("entity") String entity) {
		authorizationService.rejectDownscopedToken(authorization);
        return Response.ok(service.getBucketAcl(bucket, decode(entity))).build();
    }

    @PUT
    @Path("/{bucket}/acl/{entity}")
    @Consumes(MediaType.APPLICATION_JSON)
    public Response updateBucketAcl(@PathParam("bucket") String bucket,
			@HeaderParam(HttpHeaders.AUTHORIZATION) String authorization,
            @PathParam("entity") String entity, Map<String, Object> body) {
		authorizationService.rejectDownscopedToken(authorization);
        String role = body != null ? (String) body.get("role") : "READER";
        StoredAcl acl = service.upsertBucketAcl(bucket, decode(entity), role);
        return Response.ok(acl).build();
    }

    @DELETE
    @Path("/{bucket}/acl/{entity}")
    public Response deleteBucketAcl(@PathParam("bucket") String bucket,
			@HeaderParam(HttpHeaders.AUTHORIZATION) String authorization,
            @PathParam("entity") String entity) {
		authorizationService.rejectDownscopedToken(authorization);
        service.deleteBucketAcl(bucket, decode(entity));
        return Response.noContent().build();
    }

    // ── Default Object ACLs ───────────────────────────────────────────────────

    @GET
    @Path("/{bucket}/defaultObjectAcl")
	public Response listDefaultAcls(@PathParam("bucket") String bucket,
			@HeaderParam(HttpHeaders.AUTHORIZATION) String authorization) {
		authorizationService.rejectDownscopedToken(authorization);
        List<StoredAcl> items = service.listDefaultAcls(bucket);
        return Response.ok(Map.of("kind", "storage#objectAccessControls", "items", items)).build();
    }

    @POST
    @Path("/{bucket}/defaultObjectAcl")
    @Consumes(MediaType.APPLICATION_JSON)
	public Response insertDefaultAcl(@PathParam("bucket") String bucket,
			@HeaderParam(HttpHeaders.AUTHORIZATION) String authorization, Map<String, Object> body) {
		authorizationService.rejectDownscopedToken(authorization);
        String entity = body != null ? (String) body.get("entity") : null;
        String role = body != null ? (String) body.get("role") : "READER";
        StoredAcl acl = service.upsertDefaultAcl(bucket, entity, role);
        return Response.ok(acl).build();
    }

    @GET
    @Path("/{bucket}/defaultObjectAcl/{entity}")
    public Response getDefaultAcl(@PathParam("bucket") String bucket,
			@HeaderParam(HttpHeaders.AUTHORIZATION) String authorization,
            @PathParam("entity") String entity) {
		authorizationService.rejectDownscopedToken(authorization);
        return Response.ok(service.getDefaultAcl(bucket, decode(entity))).build();
    }

    @PUT
    @Path("/{bucket}/defaultObjectAcl/{entity}")
    @Consumes(MediaType.APPLICATION_JSON)
    public Response updateDefaultAcl(@PathParam("bucket") String bucket,
			@HeaderParam(HttpHeaders.AUTHORIZATION) String authorization,
            @PathParam("entity") String entity, Map<String, Object> body) {
		authorizationService.rejectDownscopedToken(authorization);
        String role = body != null ? (String) body.get("role") : "READER";
        StoredAcl acl = service.upsertDefaultAcl(bucket, decode(entity), role);
        return Response.ok(acl).build();
    }

    @DELETE
    @Path("/{bucket}/defaultObjectAcl/{entity}")
    public Response deleteDefaultAcl(@PathParam("bucket") String bucket,
			@HeaderParam(HttpHeaders.AUTHORIZATION) String authorization,
            @PathParam("entity") String entity) {
		authorizationService.rejectDownscopedToken(authorization);
        service.deleteDefaultAcl(bucket, decode(entity));
        return Response.noContent().build();
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    private static Map<String, Object> bucketIamResponse(String bucket, StoredPolicy policy) {
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("kind", "storage#policy");
        resp.put("resourceId", "projects/_/buckets/" + bucket);
        resp.put("version", policy.getVersion() > 0 ? policy.getVersion() : 1);
        resp.put("bindings", policy.getBindings() != null ? policy.getBindings() : List.of());
        resp.put("etag", policy.getEtag() != null ? policy.getEtag() : "CAE=");
        return resp;
    }

    @SuppressWarnings({ "unchecked", "rawtypes" })
    private static StoredPolicy parsePolicy(Map<String, Object> body) {
        StoredPolicy policy = new StoredPolicy();
        if (body == null) {
            return policy;
        }
        if (body.containsKey("version")) {
            Object version = body.get("version");
            if (!(version instanceof Number number)) {
                throw GcpException.invalidArgument("Policy version must be a number");
            }
            policy.setVersion(number.intValue());
        }
        if (body.containsKey("bindings")) {
            Object bindings = body.get("bindings");
            if (!(bindings instanceof List<?>)) {
                throw GcpException.invalidArgument("Policy bindings must be a list");
            }
            policy.setBindings((List) bindings);
        }
        if (body.containsKey("etag")) {
            Object etag = body.get("etag");
            if (etag != null && !(etag instanceof String)) {
                throw GcpException.invalidArgument("Policy etag must be a string");
            }
            policy.setEtag((String) etag);
        }
        return policy;
    }

    private static String decode(String s) {
        return URLDecoder.decode(s, StandardCharsets.UTF_8);
    }

    private String requestBaseUrl(HttpHeaders headers) {
        return RequestBaseUrl.resolve(uriInfo, headers, config.baseUrl(), config.port());
    }
}
