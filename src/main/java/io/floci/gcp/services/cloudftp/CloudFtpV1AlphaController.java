package io.floci.gcp.services.cloudftp;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.Path;

/** The same methods and resources under v1alpha, the only version {@code gcloud alpha storage ftp} calls. */
@Path("/v1alpha/projects/{project}/locations/{location}/servers")
@ApplicationScoped
public class CloudFtpV1AlphaController extends CloudFtpController {

    CloudFtpV1AlphaController() {
    }

    @Inject
    public CloudFtpV1AlphaController(CloudFtpService service) {
        super(service);
    }
}
