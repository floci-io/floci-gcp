package io.floci.gcp.services.clouddns;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

@Path("/dns/v1/projects/{project}/managedZones/{managedZone}/operations")
@ApplicationScoped
@Produces(MediaType.APPLICATION_JSON)
public class CloudDnsManagedZoneOperationsController {

    private final CloudDnsService service;

    @Inject
    public CloudDnsManagedZoneOperationsController(CloudDnsService service) {
        this.service = service;
    }

    @GET
    public Response list(@PathParam("project") String project, @PathParam("managedZone") String managedZone,
                         @QueryParam("maxResults") Integer maxResults,
                         @QueryParam("pageToken") String pageToken,
                         @QueryParam("sortBy") String sortBy) {
        return Response.ok(service.listOperations(project, managedZone, maxResults, pageToken, sortBy)).build();
    }

    @GET
    @Path("/{operation}")
    public Response get(@PathParam("project") String project, @PathParam("managedZone") String managedZone,
                        @PathParam("operation") String operation) {
        return Response.ok(service.getOperation(project, managedZone, operation)).build();
    }
}
