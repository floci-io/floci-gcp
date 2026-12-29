package io.floci.gcp.services.servicenetworking;

import io.floci.gcp.core.common.MediaTypes;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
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

import java.util.Map;

/**
 * Service Networking v1 {@code services.connections}. Google ignores the connection name in the path and the
 * {@code updateMask}, and works from the network in the request.
 */
@Path("/v1/services/{service}/connections")
@ApplicationScoped
@Produces(MediaTypes.APPLICATION_JSON_UTF8)
@Consumes(MediaType.APPLICATION_JSON)
public class ServiceNetworkingController {

    private final ServiceNetworkingService service;

    @Inject
    public ServiceNetworkingController(ServiceNetworkingService service) {
        this.service = service;
    }

    @GET
    public Response list(@PathParam("service") String peeringService, @QueryParam("network") String network) {
        return Response.ok(service.list(peeringService, network)).build();
    }

    @POST
    public Response create(@PathParam("service") String peeringService, Map<String, Object> body) {
        return Response.ok(service.create(peeringService, body)).build();
    }

    @PATCH
    @Path("/{connection}")
    public Response patch(@PathParam("service") String peeringService,
                          @QueryParam("force") @DefaultValue("false") boolean force, Map<String, Object> body) {
        return Response.ok(service.patch(peeringService, body, force)).build();
    }

    @POST
    @Path("/{connection}")
    public Response delete(@PathParam("service") String peeringService, Map<String, Object> body) {
        return Response.ok(service.delete(peeringService, body)).build();
    }
}
