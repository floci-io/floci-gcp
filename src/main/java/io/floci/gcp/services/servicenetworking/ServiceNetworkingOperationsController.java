package io.floci.gcp.services.servicenetworking;

import io.floci.gcp.core.common.MediaTypes;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.Response;

/**
 * Polls Service Networking operations. Service Usage has {@code /v1/operations} too, so this claims only the two
 * name prefixes Service Networking gives its operations.
 */
@Path("/v1/operations/{operation: (?:pssn|dcf)\\.[^/]+}")
@ApplicationScoped
@Produces(MediaTypes.APPLICATION_JSON_UTF8)
public class ServiceNetworkingOperationsController {

    private final ServiceNetworkingService service;

    @Inject
    public ServiceNetworkingOperationsController(ServiceNetworkingService service) {
        this.service = service;
    }

    @GET
    public Response get(@PathParam("operation") String operation) {
        return Response.ok(service.operation(operation)).build();
    }
}
