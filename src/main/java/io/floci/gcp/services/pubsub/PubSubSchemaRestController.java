package io.floci.gcp.services.pubsub;

import com.google.iam.v1.SetIamPolicyRequest;
import com.google.iam.v1.TestIamPermissionsRequest;
import com.google.pubsub.v1.CommitSchemaRequest;
import com.google.pubsub.v1.RollbackSchemaRequest;
import com.google.pubsub.v1.Schema;
import com.google.pubsub.v1.ValidateMessageRequest;
import com.google.pubsub.v1.ValidateSchemaRequest;
import io.floci.gcp.core.common.GcpException;
import io.floci.gcp.core.common.MediaTypes;
import io.floci.gcp.core.common.PageToken;
import io.floci.gcp.core.common.ProjectRegistry;
import io.floci.gcp.core.common.RestFieldNames;
import io.floci.gcp.services.iam.IamPolicyCodec;
import io.floci.gcp.services.iam.IamService;
import io.floci.gcp.services.pubsub.PubSubSchemaService.Revision;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.DefaultValue;
import jakarta.ws.rs.Encoded;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** The schema segment of a path is read as sent: Pub/Sub does not decode it, so {@code %40} names no revision. */
@Path("/v1/projects/{project}")
@ApplicationScoped
@Produces(MediaTypes.APPLICATION_JSON_UTF8)
@Consumes(MediaType.APPLICATION_JSON)
public class PubSubSchemaRestController {

    private static final String SCHEMA_TYPE = "google.pubsub.v1.Schema.Type";
    private static final String SCHEMA_VIEW = "google.pubsub.v1.SchemaView";
    private static final List<String> TYPES = List.of("TYPE_UNSPECIFIED", "PROTOCOL_BUFFER", "AVRO");
    private static final List<String> VIEWS = List.of("SCHEMA_VIEW_UNSPECIFIED", "BASIC", "FULL");
    private static final String BASIC = "BASIC";
    private static final String FULL = "FULL";
    private static final List<String> SCHEMA_SPEC = List.of("name", "schema");

    private final PubSubSchemaService service;
    private final IamService iamService;
    private final ProjectRegistry projects;

    PubSubSchemaRestController() {
        this.service = null;
        this.iamService = null;
        this.projects = null;
    }

    @Inject
    public PubSubSchemaRestController(PubSubSchemaService service, IamService iamService, ProjectRegistry projects) {
        this.service = service;
        this.iamService = iamService;
        this.projects = projects;
    }

    @POST
    @Path("/schemas")
    public Response createSchema(@PathParam("project") String project,
                                 @QueryParam("schemaId") @DefaultValue("") String schemaId,
                                 Map<String, Object> body) {
        RestFieldNames.requireKnown(body, Schema.getDescriptor(), "schema");
        Revision created = service.create("projects/" + project, schemaId, type(body), definition(body));
        return Response.ok(schema(created, true)).build();
    }

    @GET
    @Path("/schemas/{schema}")
    public Response getSchema(@PathParam("project") String project,
                              @PathParam("schema") @Encoded String schema,
                              @QueryParam("view") String view) {
        boolean withDefinition = !BASIC.equals(view(view));
        return Response.ok(schema(service.get(name(project, schema)), withDefinition)).build();
    }

    @GET
    @Path("/schemas")
    public Response listSchemas(@PathParam("project") String project,
                                @QueryParam("view") String view,
                                @QueryParam("pageSize") @DefaultValue("0") int pageSize,
                                @QueryParam("pageToken") String pageToken) {
        return page(service.list("projects/" + project), view, pageSize, pageToken);
    }

    @GET
    @Path("/schemas/{schema}:listRevisions")
    public Response listSchemaRevisions(@PathParam("project") String project,
                                        @PathParam("schema") @Encoded String schema,
                                        @QueryParam("view") String view,
                                        @QueryParam("pageSize") @DefaultValue("0") int pageSize,
                                        @QueryParam("pageToken") String pageToken) {
        return page(service.listRevisions(name(project, schema)), view, pageSize, pageToken);
    }

    @POST
    @Path("/schemas/{schema}:commit")
    public Response commitSchema(@PathParam("project") String project,
                                 @PathParam("schema") @Encoded String schema,
                                 Map<String, Object> body) {
        RestFieldNames.requireKnown(body, CommitSchemaRequest.getDescriptor(), "");
        Map<?, ?> committed = object(body, "schema");
        Revision revision = service.commit(name(project, schema),
                projects.canonicalResourceName(text(committed, "name", "schema.name")),
                type(committed), definition(committed));
        return Response.ok(schema(revision, true)).build();
    }

    @POST
    @Path("/schemas/{schema}:rollback")
    public Response rollbackSchema(@PathParam("project") String project,
                                   @PathParam("schema") @Encoded String schema,
                                   Map<String, Object> body) {
        RestFieldNames.requireKnown(body, RollbackSchemaRequest.getDescriptor(), "");
        body = RestFieldNames.toJsonNames(body, RollbackSchemaRequest.getDescriptor());
        Revision revision = service.rollback(name(project, schema), text(body, "revisionId", "revision_id"));
        return Response.ok(schema(revision, true)).build();
    }

    @DELETE
    @Path("/schemas/{schema}:deleteRevision")
    @Consumes(MediaType.WILDCARD)
    public Response deleteSchemaRevision(@PathParam("project") String project,
                                         @PathParam("schema") @Encoded String schema) {
        return Response.ok(schema(service.deleteRevision(name(project, schema)), false)).build();
    }

    @DELETE
    @Path("/schemas/{schema}")
    @Consumes(MediaType.WILDCARD)
    public Response deleteSchema(@PathParam("project") String project,
                                 @PathParam("schema") @Encoded String schema) {
        service.delete(name(project, schema));
        return Response.ok(Map.of()).build();
    }

    @POST
    @Path("/schemas:validate")
    public Response validateSchema(@PathParam("project") String project, Map<String, Object> body) {
        RestFieldNames.requireKnown(body, ValidateSchemaRequest.getDescriptor(), "");
        Map<?, ?> schema = object(body, "schema");
        service.validateSchema("projects/" + project, type(schema), definition(schema));
        return Response.ok(Map.of()).build();
    }

    @POST
    @Path("/schemas:validateMessage")
    public Response validateMessage(@PathParam("project") String project, Map<String, Object> body) {
        RestFieldNames.requireKnown(body, ValidateMessageRequest.getDescriptor(), "");
        requireOneSchemaSpec(body);
        Map<?, ?> schema = object(body, "schema");
        String type = schema == null ? null
                : Objects.requireNonNullElse(type(schema), PubSubSchemaService.TYPE_UNSPECIFIED);
        String encoding = PubSubRestJson.enumName(value(body, "encoding"), PubSubRestJson.ENCODINGS, "encoding",
                PubSubRestJson.ENCODING);
        service.validateMessage("projects/" + project,
                projects.canonicalResourceName(text(body, "name", "name")), type,
                schema == null ? null : definition(schema),
                encoding == null || encoding.equals(PubSubRestJson.ENCODINGS.getFirst())
                        ? null : AvroMessages.Encoding.valueOf(encoding),
                bytes(value(body, "message")));
        return Response.ok(Map.of()).build();
    }

    @GET
    @Path("/schemas/{schema}:getIamPolicy")
    public Response getSchemaIamPolicy(@PathParam("project") String project,
                                       @PathParam("schema") @Encoded String schema) {
        return Response.ok(iamService.getPolicy(name(project, schema))).build();
    }

    @POST
    @Path("/schemas/{schema}:setIamPolicy")
    @SuppressWarnings("unchecked")
    public Response setSchemaIamPolicy(@PathParam("project") String project,
                                       @PathParam("schema") @Encoded String schema,
                                       Map<String, Object> body) {
        RestFieldNames.requireKnown(body, SetIamPolicyRequest.getDescriptor(), "");
        Map<String, Object> policy = body != null ? (Map<String, Object>) body.get("policy") : null;
        return Response.ok(iamService.setPolicy(name(project, schema), IamPolicyCodec.fromJsonMap(policy))).build();
    }

    @POST
    @Path("/schemas/{schema}:testIamPermissions")
    public Response testSchemaIamPermissions(@PathParam("project") String project,
                                             @PathParam("schema") @Encoded String schema,
                                             Map<String, Object> body) {
        RestFieldNames.requireKnown(body, TestIamPermissionsRequest.getDescriptor(), "");
        List<String> granted = iamService.testPermissions(name(project, schema),
                JsonStringList.read(body == null ? null : body.get("permissions"), "permissions"));
        return Response.ok(Map.of("permissions", granted)).build();
    }

    private static Response page(List<Revision> all, String view, int pageSize, String pageToken) {
        boolean withDefinition = FULL.equals(view(view));
        PageToken.Page<Revision> page = PageToken.paginate(all, pageSize, pageToken);
        return PubSubRestController.listResponse("schemas",
                page.items().stream().map(revision -> schema(revision, withDefinition)).toList(),
                page.nextPageToken());
    }

    private static Map<String, Object> schema(Revision revision, boolean withDefinition) {
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("name", revision.name());
        schema.put("type", revision.type());
        if (withDefinition) {
            schema.put("definition", revision.definition());
        }
        schema.put("revisionId", revision.revisionId());
        schema.put("revisionCreateTime", revision.createTime());
        return schema;
    }

    private static String name(String project, String schema) {
        return "projects/" + project + "/schemas/" + schema;
    }

    private static String view(String view) {
        return PubSubRestJson.enumName(view, VIEWS, "view", SCHEMA_VIEW);
    }

    private static String type(Map<?, ?> schema) {
        return PubSubRestJson.enumName(value(schema, "type"), TYPES, "schema.type", SCHEMA_TYPE);
    }

    /** The name and the inline schema are one proto oneof, so a body may carry only one of them. */
    private static void requireOneSchemaSpec(Map<String, Object> body) {
        if (body == null) {
            return;
        }
        boolean set = false;
        for (String key : body.keySet()) {
            if (!SCHEMA_SPEC.contains(key)) {
                continue;
            }
            if (set) {
                throw GcpException.invalidArgument("Invalid value (oneof), oneof field 'schema_spec' is already "
                        + "set. Cannot set '" + key + "'");
            }
            set = true;
        }
    }

    private static byte[] bytes(Object message) {
        if (message == null) {
            return new byte[0];
        }
        if (!(message instanceof String text)) {
            throw GcpException.invalidArgument("Invalid value at 'message' (TYPE_BYTES), " + message);
        }
        try {
            return Base64.getDecoder().decode(text.replace('-', '+').replace('_', '/'));
        } catch (IllegalArgumentException e) {
            throw GcpException.invalidArgument(
                    "Invalid value at 'message' (TYPE_BYTES), Base64 decoding failed for \"" + text + "\"");
        }
    }

    private static String definition(Map<?, ?> schema) {
        return text(schema, "definition", "schema.definition");
    }

    private static String text(Map<?, ?> body, String key, String path) {
        Object value = value(body, key);
        if (value == null) {
            return "";
        }
        if (value instanceof String text) {
            return text;
        }
        throw GcpException.invalidArgument("Invalid value at '" + path + "' (TYPE_STRING), "
                + PubSubRestJson.literal(value));
    }

    private static Map<?, ?> object(Map<String, Object> body, String key) {
        return value(body, key) instanceof Map<?, ?> map ? map : null;
    }

    private static Object value(Map<?, ?> body, String key) {
        return body == null ? null : body.get(key);
    }
}
