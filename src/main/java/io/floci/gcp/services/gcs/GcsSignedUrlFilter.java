package io.floci.gcp.services.gcs;

import io.floci.gcp.config.EmulatorConfig;
import io.floci.gcp.services.iam.IamPrincipal;
import io.vertx.core.http.HttpServerRequest;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.HttpMethod;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerRequestFilter;
import jakarta.ws.rs.container.ResourceInfo;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.ext.Provider;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.time.Instant;
import java.util.Optional;

@Provider
@ApplicationScoped
public class GcsSignedUrlFilter implements ContainerRequestFilter {

    @Context
    ResourceInfo resourceInfo;

    @Context
    HttpServerRequest request;

    private final EmulatorConfig config;
    private final GcsSignedUrlVerifier verifier;
    private final GcsSignedUrlSigner signer;
    private final GcsSignedUrlBodyHash bodyHash;

    @Inject
    public GcsSignedUrlFilter(EmulatorConfig config, GcsSignedUrlVerifier verifier, GcsSignedUrlSigner signer,
            GcsSignedUrlBodyHash bodyHash) {
        this.config = config;
        this.verifier = verifier;
        this.signer = signer;
        this.bodyHash = bodyHash;
    }

    @Override
    public void filter(ContainerRequestContext context) throws IOException {
        if (resourceInfo.getResourceClass() != GcsXmlDownloadController.class
                || HttpMethod.OPTIONS.equals(context.getMethod())) {
            return;
        }
        if (!config.services().gcs().verifySignedUrls()) {
            GcsSignedUrl.checkNotExpired(context.getUriInfo());
            return;
        }
        Optional<String> email = verifier.verify(
                GcsSignedUrlVerifier.SignedRequest.of(context.getMethod(), request), Instant.now());
        if (email.isPresent()) {
            signer.setPrincipal(IamPrincipal.serviceAccount(email.get()));
            String hash = context.getHeaderString(GcsSignedUrlCanonicalRequest.CONTENT_SHA256_HEADER);
            // Live GCS checks an upload's permission before its body, so those routes compare the body themselves.
            if (!HttpMethod.PUT.equals(context.getMethod()) && GcsSignedUrlBodyHash.isGiven(hash)) {
                // Not RequestBody.of, which takes a request without a Content-Type as empty.
                byte[] body = context.getEntityStream().readAllBytes();
                context.setEntityStream(new ByteArrayInputStream(body));
                bodyHash.check(hash, body);
            }
        }
    }
}
