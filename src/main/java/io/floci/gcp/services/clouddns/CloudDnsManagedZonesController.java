package io.floci.gcp.services.clouddns;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.PATCH;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

import java.util.Map;

@Path("/dns/v1/projects/{project}/managedZones")
@ApplicationScoped
@Produces(MediaType.APPLICATION_JSON)
public class CloudDnsManagedZonesController {

    private final CloudDnsService service;

    @Inject
    public CloudDnsManagedZonesController(CloudDnsService service) {
        this.service = service;
    }

    @POST
    @Consumes(MediaType.APPLICATION_JSON)
    public Response create(@PathParam("project") String project, Map<String, Object> body) {
        return Response.ok(service.createZone(project, body)).build();
    }

    @GET
    public Response list(@PathParam("project") String project,
                         @QueryParam("maxResults") Integer maxResults,
                         @QueryParam("pageToken") String pageToken,
                         @QueryParam("dnsName") String dnsName) {
        return Response.ok(service.listZones(project, maxResults, pageToken, dnsName)).build();
    }

    @GET
    @Path("/{managedZone}")
    public Response get(@PathParam("project") String project, @PathParam("managedZone") String managedZone) {
        return Response.ok(service.getZone(project, managedZone)).build();
    }

    @DELETE
    @Path("/{managedZone}")
    public Response delete(@PathParam("project") String project, @PathParam("managedZone") String managedZone) {
        service.deleteZone(project, managedZone);
        return Response.ok(Map.of()).build();
    }

    @PATCH
    @Consumes(MediaType.APPLICATION_JSON)
    @Path("/{managedZone}")
    public Response patch(@PathParam("project") String project, @PathParam("managedZone") String managedZone,
                          Map<String, Object> body) {
        return Response.ok(service.updateZone(project, managedZone, body, false)).build();
    }

    @PUT
    @Consumes(MediaType.APPLICATION_JSON)
    @Path("/{managedZone}")
    public Response update(@PathParam("project") String project, @PathParam("managedZone") String managedZone,
                           Map<String, Object> body) {
        return Response.ok(service.updateZone(project, managedZone, body, true)).build();
    }
}
