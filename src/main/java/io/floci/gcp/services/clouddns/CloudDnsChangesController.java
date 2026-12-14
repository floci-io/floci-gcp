package io.floci.gcp.services.clouddns;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

import java.util.Map;

@Path("/dns/v1/projects/{project}/managedZones/{managedZone}/changes")
@ApplicationScoped
@Produces(MediaType.APPLICATION_JSON)
public class CloudDnsChangesController {

    private final CloudDnsService service;

    @Inject
    public CloudDnsChangesController(CloudDnsService service) {
        this.service = service;
    }

    @POST
    @Consumes(MediaType.APPLICATION_JSON)
    public Response create(@PathParam("project") String project, @PathParam("managedZone") String managedZone,
                           Map<String, Object> body) {
        return Response.ok(service.createChange(project, managedZone, body)).build();
    }

    @GET
    public Response list(@PathParam("project") String project, @PathParam("managedZone") String managedZone,
                         @QueryParam("maxResults") Integer maxResults,
                         @QueryParam("pageToken") String pageToken,
                         @QueryParam("sortBy") String sortBy,
                         @QueryParam("sortOrder") String sortOrder) {
        return Response.ok(service.listChanges(project, managedZone, maxResults, pageToken, sortBy, sortOrder))
                .build();
    }

    @GET
    @Path("/{changeId}")
    public Response get(@PathParam("project") String project, @PathParam("managedZone") String managedZone,
                        @PathParam("changeId") String changeId) {
        return Response.ok(service.getChange(project, managedZone, changeId)).build();
    }
}
