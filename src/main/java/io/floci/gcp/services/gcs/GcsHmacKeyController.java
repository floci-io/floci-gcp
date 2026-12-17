package io.floci.gcp.services.gcs;

import io.floci.gcp.config.EmulatorConfig;
import io.floci.gcp.core.common.MediaTypes;
import io.floci.gcp.core.common.RequestBaseUrl;
import io.floci.gcp.core.common.RequestContext;
import io.floci.gcp.services.gcs.model.GcsHmacKey;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.DefaultValue;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.OPTIONS;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriBuilder;
import jakarta.ws.rs.core.UriInfo;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * REST JSON surface for Cloud Storage HMAC keys, {@code /storage/v1/projects/{project}/hmacKeys}.
 * Shapes follow the storage/v1 discovery document; the lifecycle rules live in
 * {@link GcsHmacKeyService}.
 */
@ApplicationScoped
@Path("/storage/v1/projects/{project}/hmacKeys")
@Produces(MediaTypes.APPLICATION_JSON_UTF8)
public class GcsHmacKeyController {

    private final EmulatorConfig config;
    private final ObjectMapper objectMapper;
    private final GcsHmacKeyService service;
    private final RequestContext requestContext;
    private final UriInfo uriInfo;
    private final HttpHeaders headers;

    @Inject
    public GcsHmacKeyController(GcsHmacKeyService service, RequestContext requestContext,
            EmulatorConfig config, ObjectMapper objectMapper, UriInfo uriInfo, HttpHeaders headers) {
        this.config = config;
        this.objectMapper = objectMapper;
        this.service = service;
        this.requestContext = requestContext;
        this.uriInfo = uriInfo;
        this.headers = headers;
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
    public Response create(@QueryParam("serviceAccountEmail") String serviceAccountEmail) {
        GcsHmacKeyService.CreatedKey created = service.create(project(), serviceAccountEmail);
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("kind", "storage#hmacKey");
        response.put("metadata", metadata(created.metadata(), requestBaseUrl()));
        response.put("secret", created.secret());
        return Response.ok(response).build();
    }

    @GET
    public Response list(@QueryParam("serviceAccountEmail") String serviceAccountEmail,
            @QueryParam("showDeletedKeys") @DefaultValue("false") boolean showDeletedKeys) {
        String baseUrl = requestBaseUrl();
        List<ObjectNode> items = service.list(project(), serviceAccountEmail, showDeletedKeys).stream()
                .map(key -> metadata(key, baseUrl))
                .toList();
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("kind", "storage#hmacKeysMetadata");
        response.put("items", items);
        return Response.ok(response).build();
    }

    @GET
    @Path("/{accessId}")
    public Response get(@PathParam("accessId") String accessId) {
        return Response.ok(metadata(service.get(project(), accessId), requestBaseUrl())).build();
    }

    @PUT
    @Path("/{accessId}")
    @Consumes(MediaType.APPLICATION_JSON)
    public Response update(@PathParam("accessId") String accessId,
            Map<String, Object> body) {
        Object state = body != null ? body.get("state") : null;
        return Response.ok(metadata(service.updateState(project(), accessId, state), requestBaseUrl())).build();
    }

    @DELETE
    @Path("/{accessId}")
    public Response delete(@PathParam("accessId") String accessId) {
        service.delete(project(), accessId);
        return Response.noContent().build();
    }

    private String requestBaseUrl() {
        return RequestBaseUrl.resolve(uriInfo, headers, config.baseUrl(), config.port());
    }

    private ObjectNode metadata(GcsHmacKey key, String baseUrl) {
        ObjectNode response = objectMapper.valueToTree(key);
        response.put("selfLink", UriBuilder.fromUri(baseUrl)
                .path("storage/v1/projects/{project}/hmacKeys/{accessId}")
                .build(key.getProjectId(), key.getAccessId()).toASCIIString());
        return response;
    }

    /**
     * The project the request resolved to: a registered project's number becomes its ID, so keys
     * created by number and by ID are the same keys. The path segment is only routing.
     */
    private String project() {
        return requestContext.getProjectId();
    }
}
