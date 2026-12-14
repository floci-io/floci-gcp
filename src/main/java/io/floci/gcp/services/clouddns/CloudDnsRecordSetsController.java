package io.floci.gcp.services.clouddns;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.PATCH;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

import java.util.Map;

@Path("/dns/v1/projects/{project}/managedZones/{managedZone}/rrsets")
@ApplicationScoped
@Produces(MediaType.APPLICATION_JSON)
public class CloudDnsRecordSetsController {

    private final CloudDnsService service;

    @Inject
    public CloudDnsRecordSetsController(CloudDnsService service) {
        this.service = service;
    }

    @GET
    public Response list(@PathParam("project") String project, @PathParam("managedZone") String managedZone,
                         @QueryParam("maxResults") Integer maxResults,
                         @QueryParam("pageToken") String pageToken,
                         @QueryParam("name") String name,
                         @QueryParam("type") String type) {
        return Response.ok(service.listRecordSets(project, managedZone, maxResults, pageToken, name, type)).build();
    }

    @POST
    @Consumes(MediaType.APPLICATION_JSON)
    public Response create(@PathParam("project") String project, @PathParam("managedZone") String managedZone,
                           Map<String, Object> body) {
        return Response.ok(service.createRecordSet(project, managedZone, body)).build();
    }

    @GET
    @Path("/{name}/{type}")
    public Response get(@PathParam("project") String project, @PathParam("managedZone") String managedZone,
                        @PathParam("name") String name, @PathParam("type") String type) {
        return Response.ok(service.getRecordSet(project, managedZone, name, type)).build();
    }

    @PATCH
    @Consumes(MediaType.APPLICATION_JSON)
    @Path("/{name}/{type}")
    public Response patch(@PathParam("project") String project, @PathParam("managedZone") String managedZone,
                          @PathParam("name") String name, @PathParam("type") String type,
                          Map<String, Object> body) {
        return Response.ok(service.patchRecordSet(project, managedZone, name, type, body)).build();
    }

    @DELETE
    @Path("/{name}/{type}")
    public Response delete(@PathParam("project") String project, @PathParam("managedZone") String managedZone,
                           @PathParam("name") String name, @PathParam("type") String type) {
        service.deleteRecordSet(project, managedZone, name, type);
        return Response.ok(Map.of()).build();
    }
}
