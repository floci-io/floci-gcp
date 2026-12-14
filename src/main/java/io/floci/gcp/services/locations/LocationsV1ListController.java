package io.floci.gcp.services.locations;

import io.floci.gcp.core.common.MediaTypes;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.DefaultValue;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriInfo;

@Path("/v1/projects/{project}/locations")
@ApplicationScoped
@Produces(MediaTypes.APPLICATION_JSON_UTF8)
public class LocationsV1ListController {

    private final LocationsRestHandler handler;

    @Inject
    public LocationsV1ListController(LocationsRestHandler handler) {
        this.handler = handler;
    }

    @GET
    public Response listLocations(@PathParam("project") String project,
                                  @QueryParam("pageSize") @DefaultValue("0") int pageSize,
                                  @QueryParam("pageToken") String pageToken,
                                  @Context HttpHeaders headers,
                                  @Context UriInfo uriInfo) {
        return handler.list(project, pageSize, pageToken, headers, uriInfo);
    }
}
