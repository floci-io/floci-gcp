package io.floci.gcp.services.cloudftp;

import io.floci.gcp.core.common.GcpException;
import io.floci.gcp.core.common.MediaTypes;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

/** Polls the operations the v1alpha methods return, under the v1alpha prefix they use. */
@Path("/v1alpha/projects/{project}/locations/{location}/operations")
@ApplicationScoped
@Produces(MediaTypes.APPLICATION_JSON_UTF8)
public class CloudFtpV1AlphaOperationsController {

    private final CloudFtpOperationsProvider operations;

    @Inject
    public CloudFtpV1AlphaOperationsController(CloudFtpOperationsProvider operations) {
        this.operations = operations;
    }

    @GET
    @Path("/{operation}")
    public Response get(@PathParam("project") String project,
                        @PathParam("location") String location,
                        @PathParam("operation") String operation) {
        String name = "projects/" + project + "/locations/" + location + "/operations/" + operation;
        String json = operations.find(name)
                .orElseThrow(() -> GcpException.notFound("Operation not found: " + name));
        return Response.ok(json, MediaType.APPLICATION_JSON).build();
    }
}
