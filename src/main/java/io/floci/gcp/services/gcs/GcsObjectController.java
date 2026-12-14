package io.floci.gcp.services.gcs;

import io.floci.gcp.config.EmulatorConfig;
import io.floci.gcp.core.common.GcpException;
import io.floci.gcp.core.common.MediaTypes;
import io.floci.gcp.core.common.PageToken;
import io.floci.gcp.core.common.RequestBaseUrl;
import io.floci.gcp.services.credentials.GcsAuthorizationService;
import io.floci.gcp.services.gcs.model.GcsObjectDownload;
import io.floci.gcp.services.gcs.model.GcsObjectMeta;
import io.floci.gcp.services.gcs.model.GcsObjectPreconditions;
import io.floci.gcp.services.gcs.model.GcsRewriteResult;
import io.floci.gcp.services.gcs.model.StoredAcl;
import io.floci.gcp.services.iam.GcsIamAuthorizationService;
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
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

@ApplicationScoped
@Path("/storage/v1/b/{bucket}/o")
@Produces(MediaTypes.APPLICATION_JSON_UTF8)
public class GcsObjectController {

    // Injected per request rather than threaded through every method signature: the
    // request URI is where the authority lives on HTTP/2, which carries no Host header.
    @Context
    UriInfo uriInfo;

    private final GcsService service;
    private final EmulatorConfig config;
    private final ObjectMapper objectMapper;
	private final GcsAuthorizationService authorizationService;
    private final GcsIamAuthorizationService iamAuthorizationService;

    @Inject
	public GcsObjectController(GcsService service, EmulatorConfig config, ObjectMapper objectMapper,
            GcsAuthorizationService authorizationService, GcsIamAuthorizationService iamAuthorizationService) {
        this.service = service;
        this.config = config;
        this.objectMapper = objectMapper;
		this.authorizationService = authorizationService;
        this.iamAuthorizationService = iamAuthorizationService;
    }

    @OPTIONS
    @Path("/{anyPath: .*}")
    public Response options() {
        return Response.ok().build();
    }

    @GET
    public Response listObjects(@PathParam("bucket") String bucket,
            @QueryParam("maxResults") @DefaultValue("0") int maxResults,
            @QueryParam("pageToken") String pageToken,
            @QueryParam("prefix") String prefix,
            @QueryParam("delimiter") String delimiter,
			@QueryParam("startOffset") String startOffset,
			@QueryParam("endOffset") String endOffset,
			@QueryParam("matchGlob") String matchGlob,
			@QueryParam("includeTrailingDelimiter") @DefaultValue("false") boolean includeTrailingDelimiter,
			@QueryParam("softDeleted") @DefaultValue("false") boolean softDeleted,
			@HeaderParam(HttpHeaders.AUTHORIZATION) String authorization,
            @QueryParam("versions") @DefaultValue("false") boolean includeVersions) {
        iamAuthorizationService.requireObjectList(authorization, bucket, prefix);
        if (softDeleted && includeVersions) {
            throw GcpException.invalidArgument("softDeleted and versions cannot both be set");
        }
        List<GcsObjectMeta> all = softDeleted
                ? service.listSoftDeletedObjects(bucket, prefix)
                : includeVersions
                        ? service.listObjectVersions(bucket, prefix)
                        : service.listObjects(bucket);
        if (!includeVersions && !softDeleted && prefix != null && !prefix.isBlank()) {
            all = all.stream().filter(o -> o.getName().startsWith(prefix)).toList();
        }
        // startOffset is inclusive, endOffset exclusive.
        GcsObjectGlob.GlobMatcher globMatcher = GcsObjectGlob.matcher(GcsObjectGlob.compile(matchGlob));
        String basePrefix = prefix != null ? prefix : "";
        if (delimiter != null && !delimiter.isEmpty()) {
            String globPrefix = GcsObjectGlob.fixedDirectoryPrefix(matchGlob);
            if (globPrefix.startsWith(basePrefix)) {
                basePrefix = globPrefix;
            }
        }
        String listingPrefix = basePrefix;
        all = all.stream()
                .sorted(Comparator.comparing(GcsObjectMeta::getName))
                .filter(o -> startOffset == null || o.getName().compareTo(startOffset) >= 0)
                .filter(o -> endOffset == null || o.getName().compareTo(endOffset) < 0)
                .filter(o -> o.getName().startsWith(listingPrefix))
                .toList();
        Set<String> prefixes = new TreeSet<>();
        if (delimiter != null && !delimiter.isEmpty()) {
            List<GcsObjectMeta> rolledUp = new ArrayList<>();
            for (GcsObjectMeta meta : all) {
                String rest = meta.getName().substring(basePrefix.length());
                int idx = rest.indexOf(delimiter);
                if (idx >= 0) {
                    prefixes.add(basePrefix + rest.substring(0, idx + delimiter.length()));
                    // includeTrailingDelimiter: an object whose own name ends in exactly one
                    // delimiter is a "directory placeholder". It still rolls up into
                    // prefixes[], but its metadata is additionally returned in items[].
                    if (includeTrailingDelimiter && idx + delimiter.length() == rest.length()) {
                        rolledUp.add(meta);
                    }
                } else {
                    rolledUp.add(meta);
                }
            }
            all = rolledUp;
        }
        all = all.stream()
                .filter(o -> globMatcher.matches(o.getName()))
                .toList();
        prefixes.removeIf(prefixEntry -> !globMatcher.matches(prefixEntry));
        List<ListedResult> listedResults;
        if (delimiter == null || delimiter.isEmpty()) {
            listedResults = all.stream().map(ListedResult::object).toList();
        } else {
            TreeMap<String, List<GcsObjectMeta>> objectsByName = new TreeMap<>();
            for (GcsObjectMeta meta : all) {
                objectsByName.computeIfAbsent(meta.getName(), ignored -> new ArrayList<>()).add(meta);
            }
            Comparator<GcsObjectMeta> generationOrder = Comparator.comparingLong(meta -> Long.parseLong(meta.getGeneration()));
            objectsByName.values().forEach(objects -> objects.sort(generationOrder));

            Set<String> names = new TreeSet<>(prefixes);
            names.addAll(objectsByName.keySet());
            listedResults = new ArrayList<>();
            for (String name : names) {
                List<GcsObjectMeta> objects = objectsByName.getOrDefault(name, List.of());
                if (prefixes.contains(name) && !objects.isEmpty()) {
                    listedResults.add(ListedResult.prefixAndObject(name, objects.getFirst()));
                    objects.stream().skip(1).map(ListedResult::object).forEach(listedResults::add);
                } else if (prefixes.contains(name)) {
                    listedResults.add(ListedResult.prefix(name));
                } else {
                    objects.stream().map(ListedResult::object).forEach(listedResults::add);
                }
            }
        }
        PageToken.Page<ListedResult> page = PageToken.paginate(listedResults, maxResults, pageToken);
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("kind", "storage#objects");
        List<GcsObjectMeta> pageItems = page.items().stream()
                .map(ListedResult::object)
                .filter(Objects::nonNull)
                .toList();
        if (!pageItems.isEmpty()) {
            response.put("items", pageItems);
        }
        List<String> pagePrefixes = page.items().stream()
                .map(ListedResult::prefix)
                .filter(Objects::nonNull)
                .toList();
        if (!pagePrefixes.isEmpty()) {
            response.put("prefixes", pagePrefixes);
        }
        if (page.nextPageToken() != null) {
            response.put("nextPageToken", page.nextPageToken());
        }
        return Response.ok(response).build();
    }

    private record ListedResult(String prefix, GcsObjectMeta object) {
        private static ListedResult prefix(String prefix) {
            return new ListedResult(prefix, null);
        }

        private static ListedResult object(GcsObjectMeta object) {
            return new ListedResult(null, object);
        }

        private static ListedResult prefixAndObject(String prefix, GcsObjectMeta object) {
            return new ListedResult(prefix, object);
        }
    }

    @GET
    @Path("/{object: .+}/acl")
    public Response listObjectAcls(@PathParam("bucket") String bucket,
			@HeaderParam(HttpHeaders.AUTHORIZATION) String authorization,
            @PathParam("object") String objectPath,
            @QueryParam("generation") String generation) {
        authorizationService.rejectDownscopedToken(authorization);
        List<StoredAcl> items = service.listObjectAcls(bucket, objectPath, generation);
        return Response.ok(Map.of("kind", "storage#objectAccessControls", "items", items)).build();
    }

    @POST
    @Path("/{object: .+}/acl")
    @Consumes(MediaType.APPLICATION_JSON)
    public Response insertObjectAcl(@PathParam("bucket") String bucket,
			@HeaderParam(HttpHeaders.AUTHORIZATION) String authorization,
            @PathParam("object") String objectPath,
            @QueryParam("generation") String generation, Map<String, Object> body) {
        authorizationService.rejectDownscopedToken(authorization);
        String entity = body != null ? (String) body.get("entity") : null;
        String role = body != null ? (String) body.get("role") : "READER";
        StoredAcl acl = service.upsertObjectAcl(bucket, objectPath, generation, entity, role);
        return Response.ok(acl).build();
    }

    @GET
    @Path("/{object: .+}/acl/{entity}")
    public Response getObjectAcl(@PathParam("bucket") String bucket,
			@HeaderParam(HttpHeaders.AUTHORIZATION) String authorization,
            @PathParam("object") String objectPath,
            @PathParam("entity") String entity,
            @QueryParam("generation") String generation) {
        authorizationService.rejectDownscopedToken(authorization);
        return Response.ok(service.getObjectAcl(bucket, objectPath, generation, entity)).build();
    }

    @PUT
    @Path("/{object: .+}/acl/{entity}")
    @Consumes(MediaType.APPLICATION_JSON)
    public Response updateObjectAcl(@PathParam("bucket") String bucket,
			@HeaderParam(HttpHeaders.AUTHORIZATION) String authorization,
            @PathParam("object") String objectPath,
            @PathParam("entity") String entity,
            @QueryParam("generation") String generation, Map<String, Object> body) {
        authorizationService.rejectDownscopedToken(authorization);
        String role = body != null ? (String) body.get("role") : "READER";
        StoredAcl acl = service.upsertObjectAcl(bucket, objectPath, generation, entity, role);
        return Response.ok(acl).build();
    }

    @DELETE
    @Path("/{object: .+}/acl/{entity}")
    public Response deleteObjectAcl(@PathParam("bucket") String bucket,
			@HeaderParam(HttpHeaders.AUTHORIZATION) String authorization,
            @PathParam("object") String objectPath,
            @PathParam("entity") String entity,
            @QueryParam("generation") String generation) {
        authorizationService.rejectDownscopedToken(authorization);
        service.deleteObjectAcl(bucket, objectPath, generation, entity);
        return Response.noContent().build();
    }

    @GET
    @Path("/{object: .+}")
    public Response getObject(@PathParam("bucket") String bucket,
            @PathParam("object") String objectPath,
            @QueryParam("alt") String alt,
            @QueryParam("generation") String generation,
            @QueryParam("ifGenerationMatch") Long ifGenerationMatch,
            @QueryParam("ifGenerationNotMatch") Long ifGenerationNotMatch,
            @QueryParam("ifMetagenerationMatch") Long ifMetagenerationMatch,
            @QueryParam("ifMetagenerationNotMatch") Long ifMetagenerationNotMatch,
            @HeaderParam("x-goog-encryption-key-sha256") String customerEncryptionKeySha256,
			@HeaderParam(HttpHeaders.AUTHORIZATION) String authorization,
            @HeaderParam("Range") String rangeHeader,
            @HeaderParam("Accept-Encoding") String acceptEncoding) {
        iamAuthorizationService.requireObjectRead(authorization, bucket, objectPath);
        GcsCustomerEncryption customerEncryption = GcsCustomerEncryption.fromKeySha256(customerEncryptionKeySha256);
        if ("media".equals(alt)) {
            GcsObjectDownload download = service.getObjectForDownload(bucket, objectPath, generation, customerEncryption);
            if (readPreconditionsFail(download.meta(), ifGenerationMatch, ifGenerationNotMatch,
                    ifMetagenerationMatch, ifMetagenerationNotMatch)) {
                return notModified(download.meta());
            }
            return GcsMediaResponses.mediaResponse(download.data(), download.meta(), rangeHeader, acceptEncoding);
        }
        GcsObjectMeta meta = generation != null
                ? service.getObjectMeta(bucket, objectPath, generation)
                : service.getObjectMeta(bucket, objectPath);
        if (readPreconditionsFail(meta, ifGenerationMatch, ifGenerationNotMatch,
                ifMetagenerationMatch, ifMetagenerationNotMatch)) {
            return notModified(meta);
        }
        return Response.ok(meta).build();
    }

    /**
     * A 304 carries the selected object's validators. RFC 7232 requires a 304 to generate the
     * header fields that a 200 for the same request would have sent, ETag among them, and the
     * media path does send ETag and the x-goog generation headers. A bare 304 would leave a
     * cache-aware client without the validators it needs to revalidate what it already holds.
     */
    private static Response notModified(GcsObjectMeta meta) {
        Response.ResponseBuilder builder = Response.notModified();
        if (meta.getEtag() != null) {
            builder.header("ETag", meta.getEtag());
        }
        if (meta.getGeneration() != null) {
            builder.header("x-goog-generation", meta.getGeneration());
        }
        if (meta.getMetageneration() != null) {
            builder.header("x-goog-metageneration", meta.getMetageneration());
        }
        return builder.build();
    }

    /**
     * Evaluates conditional-read preconditions.
     *
     * <p>The two families fail differently, per the documented precondition table: a
     * {@code *Match} that does not hold is {@code 412 Precondition Failed}, while a
     * {@code *NotMatch} that does not hold is {@code 304 Not Modified}, the request would have
     * succeeded, so the point is to skip transferring a body the caller already has. Returns true
     * when the caller should answer 304; throws for the 412 cases.
     */
    private static boolean readPreconditionsFail(GcsObjectMeta meta, Long ifGenerationMatch,
            Long ifGenerationNotMatch, Long ifMetagenerationMatch, Long ifMetagenerationNotMatch) {
        long generation = parseOrZero(meta.getGeneration());
        long metageneration = parseOrZero(meta.getMetageneration());

        if (ifGenerationMatch != null && generation != ifGenerationMatch) {
            throw GcpException.conditionNotMet(
                    "ifGenerationMatch: " + generation + " != " + ifGenerationMatch);
        }
        if (ifMetagenerationMatch != null && metageneration != ifMetagenerationMatch) {
            throw GcpException.conditionNotMet(
                    "ifMetagenerationMatch: " + metageneration + " != " + ifMetagenerationMatch);
        }
        if (ifGenerationNotMatch != null && generation == ifGenerationNotMatch) {
            return true;
        }
        return ifMetagenerationNotMatch != null && metageneration == ifMetagenerationNotMatch;
    }

    private static long parseOrZero(String value) {
        try {
            return value == null ? 0L : Long.parseLong(value);
        } catch (NumberFormatException e) {
            return 0L;
        }
    }

    @PATCH
    @Path("/{object: .+}")
    @Consumes(MediaType.APPLICATION_JSON)
    public Response patchObject(@PathParam("bucket") String bucket,
            @PathParam("object") String objectPath,
            @QueryParam("predefinedAcl") String predefinedAcl,
            @QueryParam("ifGenerationMatch") Long ifGenerationMatch,
            @QueryParam("ifGenerationNotMatch") Long ifGenerationNotMatch,
            @QueryParam("ifMetagenerationMatch") Long ifMetagenerationMatch,
			@QueryParam("ifMetagenerationNotMatch") Long ifMetagenerationNotMatch,
			@HeaderParam(HttpHeaders.AUTHORIZATION) String authorization,
            Map<String, Object> body) {
        iamAuthorizationService.requireObjectWrite(authorization, bucket, objectPath, "storage.objects.update");
        service.requireNoObjectAclsOnUniformBucket(bucket, body, predefinedAcl);
        GcsObjectPreconditions preconditions = new GcsObjectPreconditions(ifGenerationMatch, ifGenerationNotMatch,
                ifMetagenerationMatch, ifMetagenerationNotMatch);
        return Response.ok(service.patchObject(bucket, objectPath, body, preconditions)).build();
    }

    @PUT
    @Path("/{object: .+}")
    @Consumes(MediaType.APPLICATION_JSON)
    public Response updateObject(@PathParam("bucket") String bucket,
            @PathParam("object") String objectPath,
            @QueryParam("predefinedAcl") String predefinedAcl,
            @QueryParam("ifGenerationMatch") Long ifGenerationMatch,
            @QueryParam("ifGenerationNotMatch") Long ifGenerationNotMatch,
            @QueryParam("ifMetagenerationMatch") Long ifMetagenerationMatch,
			@QueryParam("ifMetagenerationNotMatch") Long ifMetagenerationNotMatch,
			@HeaderParam(HttpHeaders.AUTHORIZATION) String authorization,
            Map<String, Object> body) {
        iamAuthorizationService.requireObjectWrite(authorization, bucket, objectPath, "storage.objects.update");
        service.requireNoObjectAclsOnUniformBucket(bucket, body, predefinedAcl);
        GcsObjectPreconditions preconditions = new GcsObjectPreconditions(ifGenerationMatch, ifGenerationNotMatch,
                ifMetagenerationMatch, ifMetagenerationNotMatch);
        return Response.ok(service.updateObject(bucket, objectPath, body, preconditions)).build();
    }

    @POST
    @Path("/{object: .+}")
    @Consumes(MediaType.APPLICATION_JSON)
    public Response postObjectMethodOverride(@PathParam("bucket") String bucket,
            @PathParam("object") String objectPath,
            @HeaderParam("X-HTTP-Method-Override") String methodOverride,
            @QueryParam("predefinedAcl") String predefinedAcl,
            @QueryParam("ifGenerationMatch") Long ifGenerationMatch,
            @QueryParam("ifGenerationNotMatch") Long ifGenerationNotMatch,
            @QueryParam("ifMetagenerationMatch") Long ifMetagenerationMatch,
            @QueryParam("ifMetagenerationNotMatch") Long ifMetagenerationNotMatch,
			@HeaderParam(HttpHeaders.AUTHORIZATION) String authorization,
            Map<String, Object> body) {
        if ("PATCH".equalsIgnoreCase(methodOverride)) {
            iamAuthorizationService.requireObjectWrite(authorization, bucket, objectPath, "storage.objects.update");
            service.requireNoObjectAclsOnUniformBucket(bucket, body, predefinedAcl);
            GcsObjectPreconditions preconditions = new GcsObjectPreconditions(ifGenerationMatch, ifGenerationNotMatch,
                    ifMetagenerationMatch, ifMetagenerationNotMatch);
            return Response.ok(service.patchObject(bucket, objectPath, body, preconditions)).build();
        }
        throw GcpException.invalidArgument("Unsupported method override: " + methodOverride);
    }

    @DELETE
    @Path("/{object: .+}")
    public Response deleteObject(@PathParam("bucket") String bucket,
            @PathParam("object") String objectPath,
			@HeaderParam(HttpHeaders.AUTHORIZATION) String authorization,
            @QueryParam("generation") String generation,
            @QueryParam("ifGenerationMatch") Long ifGenerationMatch,
            @QueryParam("ifGenerationNotMatch") Long ifGenerationNotMatch,
            @QueryParam("ifMetagenerationMatch") Long ifMetagenerationMatch,
            @QueryParam("ifMetagenerationNotMatch") Long ifMetagenerationNotMatch) {
        iamAuthorizationService.requireObjectDelete(authorization, bucket, objectPath);
        GcsObjectPreconditions preconditions = new GcsObjectPreconditions(ifGenerationMatch, ifGenerationNotMatch,
                ifMetagenerationMatch, ifMetagenerationNotMatch);
        if (generation != null) {
            service.deleteObjectVersion(bucket, objectPath, generation, preconditions);
            return Response.noContent().build();
        }
        if (!service.deleteObject(bucket, objectPath, preconditions)) {
            throw GcpException.notFound("Object not found: " + objectPath);
        }
        return Response.noContent().build();
    }

    /**
     * {@code objects.restore}: brings a soft-deleted generation back to live.
     *
     * <p>Requires an explicit generation, as GCS does, a name alone is ambiguous once several
     * generations of the same object have been soft-deleted.
     */
    @POST
    @Path("/{object: .+}/restore")
    public Response restoreObject(@PathParam("bucket") String bucket,
            @PathParam("object") String objectPath,
            @QueryParam("generation") String generation,
            @QueryParam("copySourceAcl") boolean copySourceAcl,
            @QueryParam("ifGenerationMatch") Long ifGenerationMatch,
            @QueryParam("ifGenerationNotMatch") Long ifGenerationNotMatch,
            @QueryParam("ifMetagenerationMatch") Long ifMetagenerationMatch,
            @QueryParam("ifMetagenerationNotMatch") Long ifMetagenerationNotMatch,
            @HeaderParam(HttpHeaders.AUTHORIZATION) String authorization) {
        GcsObjectPreconditions preconditions = new GcsObjectPreconditions(ifGenerationMatch, ifGenerationNotMatch,
                ifMetagenerationMatch, ifMetagenerationNotMatch);
        boolean copiesSourceAcl = copySourceAcl && service.findBucket(bucket)
                .map(found -> !found.isUniformBucketLevelAccessEnabled())
                .orElse(false);
        return iamAuthorizationService.authorizeObjectRestore(
                authorization, bucket, objectPath, copiesSourceAcl,
                requireOverwritePermission -> Response.ok(service.restoreObject(
                        bucket, objectPath, generation, copiesSourceAcl, preconditions,
                        requireOverwritePermission)).build());
    }

    @POST
    @Consumes(MediaType.APPLICATION_JSON)
    @Path("/{destObject: .+}/compose")
    public Response composeObject(@PathParam("bucket") String bucket,
            @PathParam("destObject") String destObjectPath,
            @QueryParam("ifGenerationMatch") Long ifGenerationMatch,
            @QueryParam("ifMetagenerationMatch") Long ifMetagenerationMatch,
            @Context HttpHeaders headers, Map<String, Object> body) {
        String authorization = headers.getHeaderString(HttpHeaders.AUTHORIZATION);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> sourceObjects = body != null
                ? (List<Map<String, Object>>) body.get("sourceObjects") : List.of();
        @SuppressWarnings("unchecked")
        Map<String, Object> destReq = body != null
                ? (Map<String, Object>) body.get("destination") : Map.of();
        String contentType = destReq != null ? (String) destReq.get("contentType") : null;
        List<String> sourceNames = sourceObjects == null ? List.of()
                : sourceObjects.stream().map(s -> (String) s.get("name")).toList();
        GcsObjectPreconditions preconditions = new GcsObjectPreconditions(ifGenerationMatch, null,
                ifMetagenerationMatch, null);
        return iamAuthorizationService.authorizeObjectCompose(
                authorization, bucket, sourceNames, destObjectPath,
                requireOverwritePermission -> {
                    GcsObjectMeta meta = service.composeObject(
                            bucket, destObjectPath, sourceNames, contentType,
                            preconditions, requestBaseUrl(headers), requireOverwritePermission);
                    return Response.ok(meta).build();
                });
    }

    @POST
    @Path("/{srcObject: .+}/copyTo/b/{dstBucket}/o/{dstObject: .+}")
    public Response copyObject(@PathParam("bucket") String srcBucket,
            @PathParam("srcObject") String srcObjectPath,
            @PathParam("dstBucket") String dstBucket,
            @PathParam("dstObject") String dstObjectPath,
            @QueryParam("sourceGeneration") String sourceGeneration,
            @QueryParam("ifGenerationMatch") Long ifGenerationMatch,
            @QueryParam("ifGenerationNotMatch") Long ifGenerationNotMatch,
            @QueryParam("ifMetagenerationMatch") Long ifMetagenerationMatch,
            @QueryParam("ifMetagenerationNotMatch") Long ifMetagenerationNotMatch,
            @Context HttpHeaders headers) {
        String authorization = headers.getHeaderString(HttpHeaders.AUTHORIZATION);
        GcsObjectPreconditions preconditions = new GcsObjectPreconditions(ifGenerationMatch, ifGenerationNotMatch,
                ifMetagenerationMatch, ifMetagenerationNotMatch);
        return iamAuthorizationService.authorizeObjectCopy(
                authorization, srcBucket, srcObjectPath, dstBucket, dstObjectPath,
                requireOverwritePermission -> {
                    GcsObjectMeta meta = service.copyObject(
                            srcBucket, srcObjectPath, sourceGeneration, dstBucket, dstObjectPath,
                            preconditions, requestBaseUrl(headers), requireOverwritePermission);
                    return Response.ok(meta).build();
                });
    }

    @POST
    @Path("/{srcObject: .+}/moveTo/o/{dstObject: .+}")
    public Response moveObject(@PathParam("bucket") String bucket,
            @PathParam("srcObject") String srcObjectPath,
            @PathParam("dstObject") String dstObjectPath,
            @QueryParam("ifGenerationMatch") Long ifGenerationMatch,
            @QueryParam("ifGenerationNotMatch") Long ifGenerationNotMatch,
            @QueryParam("ifMetagenerationMatch") Long ifMetagenerationMatch,
            @QueryParam("ifMetagenerationNotMatch") Long ifMetagenerationNotMatch,
            @QueryParam("ifSourceGenerationMatch") Long ifSourceGenerationMatch,
            @QueryParam("ifSourceGenerationNotMatch") Long ifSourceGenerationNotMatch,
            @QueryParam("ifSourceMetagenerationMatch") Long ifSourceMetagenerationMatch,
            @QueryParam("ifSourceMetagenerationNotMatch") Long ifSourceMetagenerationNotMatch,
            @Context HttpHeaders headers) {
        String authorization = headers.getHeaderString(HttpHeaders.AUTHORIZATION);
        GcsObjectPreconditions sourcePreconditions = new GcsObjectPreconditions(ifSourceGenerationMatch,
                ifSourceGenerationNotMatch, ifSourceMetagenerationMatch, ifSourceMetagenerationNotMatch);
        GcsObjectPreconditions destinationPreconditions = new GcsObjectPreconditions(ifGenerationMatch,
                ifGenerationNotMatch, ifMetagenerationMatch, ifMetagenerationNotMatch);
        return iamAuthorizationService.authorizeObjectMove(
                authorization, bucket, srcObjectPath, dstObjectPath,
                requireOverwritePermission -> {
                    GcsObjectMeta meta = service.moveObject(
                            bucket, srcObjectPath, dstObjectPath,
                            sourcePreconditions, destinationPreconditions, requestBaseUrl(headers),
                            requireOverwritePermission);
                    return Response.ok(meta).build();
                });
    }

    @POST
    @Path("/{srcObject: .+}/rewriteTo/b/{dstBucket}/o/{dstObject: .+}")
    public Response rewriteObject(@PathParam("bucket") String srcBucket,
            @PathParam("srcObject") String srcObjectPath,
            @PathParam("dstBucket") String dstBucket,
            @PathParam("dstObject") String dstObjectPath,
            @QueryParam("sourceGeneration") String sourceGeneration,
            @QueryParam("ifGenerationMatch") Long ifGenerationMatch,
            @QueryParam("ifGenerationNotMatch") Long ifGenerationNotMatch,
            @QueryParam("ifMetagenerationMatch") Long ifMetagenerationMatch,
            @QueryParam("ifMetagenerationNotMatch") Long ifMetagenerationNotMatch,
            @QueryParam("maxBytesRewrittenPerCall") Long maxBytesRewrittenPerCall,
            @QueryParam("rewriteToken") String rewriteToken,
            @Context HttpHeaders headers,
            String body) {
        String authorization = headers.getHeaderString(HttpHeaders.AUTHORIZATION);
        GcsObjectPreconditions preconditions = new GcsObjectPreconditions(ifGenerationMatch, ifGenerationNotMatch,
                ifMetagenerationMatch, ifMetagenerationNotMatch);
        return iamAuthorizationService.authorizeObjectCopy(
                authorization, srcBucket, srcObjectPath, dstBucket, dstObjectPath,
                requireOverwritePermission -> {
                    GcsRewriteResult result = service.rewriteObject(
                            srcBucket, srcObjectPath, sourceGeneration, dstBucket, dstObjectPath,
                            maxBytesRewrittenPerCall, rewriteToken, destinationStorageClass(body), preconditions,
                            requestBaseUrl(headers), requireOverwritePermission);

                    Map<String, Object> response = new LinkedHashMap<>();
                    response.put("kind", "storage#rewriteResponse");
                    response.put("totalBytesRewritten", String.valueOf(result.totalBytesRewritten()));
                    response.put("objectSize", String.valueOf(result.objectSize()));
                    response.put("done", result.done());
                    if (result.done()) {
                        response.put("resource", result.meta());
                    } else {
                        // The client loops on this token until the response comes back done.
                        response.put("rewriteToken", result.rewriteToken());
                    }
                    return Response.ok(response).build();
                });
    }

    // The rewrite body is the destination object's metadata. Read as a string rather than a
    // bound Map so a client that sends no body and no Content-Type (the raw compat cases, and
    // the SDKs' continuation calls) is not refused with 415. Only storageClass is honoured today;
    // it decides whether the copy spans storage classes and what the destination lands with.
    private String destinationStorageClass(String body) {
        if (body == null || body.isBlank()) {
            return null;
        }
        try {
            Map<?, ?> metadata = objectMapper.readValue(body, Map.class);
            return metadata.get("storageClass") instanceof String storageClass && !storageClass.isBlank()
                    ? storageClass : null;
        } catch (JacksonException e) {
            throw GcpException.invalidArgument("invalid rewrite request body");
        }
    }

    private String requestBaseUrl(HttpHeaders headers) {
        return RequestBaseUrl.resolve(uriInfo, headers, config.baseUrl(), config.port());
    }

}
