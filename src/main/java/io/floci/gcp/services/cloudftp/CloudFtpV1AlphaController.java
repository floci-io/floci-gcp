package io.floci.gcp.services.cloudftp;

import com.google.longrunning.Operation;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.core.Response;

/** The same methods and resources under v1alpha, the only version {@code gcloud alpha storage ftp} calls. */
@Path("/v1alpha/projects/{project}/locations/{location}/servers")
@ApplicationScoped
public class CloudFtpV1AlphaController extends CloudFtpController {

    private final CloudFtpService service;

    CloudFtpV1AlphaController() {
        this.service = null;
    }

    @Inject
    public CloudFtpV1AlphaController(CloudFtpService service) {
        super(service);
        this.service = service;
    }

    @Override
    Response operation(Operation operation) {
        return super.operation(service.startedByV1Alpha(operation));
    }
}
