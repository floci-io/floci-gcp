package io.floci.gcp.services.gcs;

import io.floci.gcp.services.iam.IamPrincipal;
import jakarta.enterprise.context.RequestScoped;

/** The service account that signed the current request's verified signed URL, or null. */
@RequestScoped
public class GcsSignedUrlSigner {
    private IamPrincipal principal;

    public IamPrincipal principal() {
        return principal;
    }

    public void setPrincipal(IamPrincipal principal) {
        this.principal = principal;
    }
}
