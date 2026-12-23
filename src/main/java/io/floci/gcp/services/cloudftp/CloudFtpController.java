package io.floci.gcp.services.cloudftp;

import com.google.cloud.ftp.v1.ServerView;
import com.google.cloud.ftp.v1.UserView;
import com.google.longrunning.Operation;
import com.google.protobuf.MessageOrBuilder;
import com.google.protobuf.ProtocolMessageEnum;
import io.floci.gcp.core.common.MediaTypes;
import io.floci.gcp.core.common.ProtoJson;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.DefaultValue;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.PATCH;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

/** The Cloud FTP v1 REST routes. IDs and masks are read by their JSON name or, as Terraform sends user_id, their proto name. */
@Path("/v1/projects/{project}/locations/{location}/servers")
@ApplicationScoped
@Produces(MediaTypes.APPLICATION_JSON_UTF8)
@Consumes(MediaType.APPLICATION_JSON)
public class CloudFtpController {

    private final CloudFtpService service;

    CloudFtpController() {
        this.service = null;
    }

    @Inject
    public CloudFtpController(CloudFtpService service) {
        this.service = service;
    }

    @POST
    public Response createServer(@PathParam("project") String project,
                                 @PathParam("location") String location,
                                 @QueryParam("serverId") String serverId,
                                 @QueryParam("server_id") String protoServerId,
                                 String body) {
        return operation(service.createServer(project, location, either(serverId, protoServerId), body));
    }

    @GET
    public Response listServers(@PathParam("project") String project,
                                @PathParam("location") String location,
                                @QueryParam("pageSize") @DefaultValue("0") int pageSize,
                                @QueryParam("pageToken") String pageToken,
                                @QueryParam("view") String view) {
        return json(service.listServers(project, location, pageSize, pageToken,
                names(view, ServerView.SERVER_VIEW_FULL)));
    }

    // The enum documents an unset view as BASIC. A get that sends none is inferred to answer in full, not
    // captured live: Google's Terraform provider sends none and its acceptance test checks external_config.
    @GET
    @Path("/{server}")
    public Response getServer(@PathParam("project") String project,
                              @PathParam("location") String location,
                              @PathParam("server") String server,
                              @QueryParam("view") String view) {
        return json(service.getServer(serverName(project, location, server),
                view == null || names(view, ServerView.SERVER_VIEW_FULL)));
    }

    @PATCH
    @Path("/{server}")
    public Response updateServer(@PathParam("project") String project,
                                 @PathParam("location") String location,
                                 @PathParam("server") String server,
                                 @QueryParam("updateMask") String updateMask,
                                 @QueryParam("update_mask") String protoUpdateMask,
                                 String body) {
        return operation(service.updateServer(serverName(project, location, server), body,
                either(updateMask, protoUpdateMask)));
    }

    @DELETE
    @Path("/{server}")
    public Response deleteServer(@PathParam("project") String project,
                                 @PathParam("location") String location,
                                 @PathParam("server") String server) {
        return operation(service.deleteServer(serverName(project, location, server)));
    }

    @POST
    @Path("/{server}:start")
    @Consumes(MediaType.WILDCARD)
    public Response startServer(@PathParam("project") String project,
                                @PathParam("location") String location,
                                @PathParam("server") String server) {
        return operation(service.startServer(serverName(project, location, server)));
    }

    @POST
    @Path("/{server}:stop")
    @Consumes(MediaType.WILDCARD)
    public Response stopServer(@PathParam("project") String project,
                               @PathParam("location") String location,
                               @PathParam("server") String server) {
        return operation(service.stopServer(serverName(project, location, server)));
    }

    @POST
    @Path("/{server}/users")
    public Response createUser(@PathParam("project") String project,
                               @PathParam("location") String location,
                               @PathParam("server") String server,
                               @QueryParam("userId") String userId,
                               @QueryParam("user_id") String protoUserId,
                               String body) {
        return operation(service.createUser(serverName(project, location, server),
                either(userId, protoUserId), body));
    }

    @GET
    @Path("/{server}/users")
    public Response listUsers(@PathParam("project") String project,
                              @PathParam("location") String location,
                              @PathParam("server") String server,
                              @QueryParam("pageSize") @DefaultValue("0") int pageSize,
                              @QueryParam("pageToken") String pageToken,
                              @QueryParam("view") String view) {
        return json(service.listUsers(serverName(project, location, server), pageSize, pageToken,
                names(view, UserView.USER_VIEW_FULL)));
    }

    // Full without a view, as getServer.
    @GET
    @Path("/{server}/users/{user}")
    public Response getUser(@PathParam("project") String project,
                            @PathParam("location") String location,
                            @PathParam("server") String server,
                            @PathParam("user") String user,
                            @QueryParam("view") String view) {
        return json(service.getUser(userName(project, location, server, user),
                view == null || names(view, UserView.USER_VIEW_FULL)));
    }

    @PATCH
    @Path("/{server}/users/{user}")
    public Response updateUser(@PathParam("project") String project,
                               @PathParam("location") String location,
                               @PathParam("server") String server,
                               @PathParam("user") String user,
                               @QueryParam("updateMask") String updateMask,
                               @QueryParam("update_mask") String protoUpdateMask,
                               String body) {
        return operation(service.updateUser(userName(project, location, server, user), body,
                either(updateMask, protoUpdateMask)));
    }

    @DELETE
    @Path("/{server}/users/{user}")
    public Response deleteUser(@PathParam("project") String project,
                               @PathParam("location") String location,
                               @PathParam("server") String server,
                               @PathParam("user") String user) {
        return operation(service.deleteUser(userName(project, location, server, user)));
    }

    Response operation(Operation operation) {
        return json(operation);
    }

    private static String either(String jsonName, String protoName) {
        return jsonName != null ? jsonName : protoName;
    }

    /** Whether a query parameter names an enum value, by name or by number as Google's REST clients send it. */
    private static boolean names(String parameter, ProtocolMessageEnum value) {
        return value.getValueDescriptor().getName().equals(parameter)
                || Integer.toString(value.getNumber()).equals(parameter);
    }

    private static Response json(MessageOrBuilder message) {
        return Response.ok(ProtoJson.print(message), MediaType.APPLICATION_JSON).build();
    }

    private static String serverName(String project, String location, String server) {
        return "projects/" + project + "/locations/" + location + "/servers/" + server;
    }

    private static String userName(String project, String location, String server, String user) {
        return serverName(project, location, server) + "/users/" + user;
    }
}
