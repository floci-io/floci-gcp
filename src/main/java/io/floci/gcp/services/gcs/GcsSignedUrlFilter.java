package io.floci.gcp.services.gcs;

import io.floci.gcp.config.EmulatorConfig;
import io.vertx.core.http.HttpServerRequest;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.HttpMethod;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerRequestFilter;
import jakarta.ws.rs.container.ResourceInfo;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.Response;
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

    @Inject
    public GcsSignedUrlFilter(EmulatorConfig config, GcsSignedUrlVerifier verifier) {
        this.config = config;
        this.verifier = verifier;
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
            requireBodyMatchesItsHash(context);
        }
    }

    private static void requireBodyMatchesItsHash(ContainerRequestContext context) throws IOException {
        String hash = context.getHeaderString(GcsSignedUrlCanonicalRequest.CONTENT_SHA256_HEADER);
        if (hash == null || hash.equals(GcsSignedUrlCanonicalRequest.UNSIGNED_PAYLOAD)) {
            return;
        }
        // Not RequestBody.of, which takes a request without a Content-Type as empty.
        byte[] body = context.getEntityStream().readAllBytes();
        context.setEntityStream(new ByteArrayInputStream(body));
        if (!hash.equals(GcsSignedUrlCanonicalRequest.sha256Hex(body))) {
            throw new GcsXmlException(GcsXmlErrorResponse.of(Response.Status.FORBIDDEN.getStatusCode(),
                    "SignatureDoesNotMatch", "Invalid argument.",
                    GcsXmlErrorResponse.SIGNATURE_MISMATCH_DETAILS, null));
        }
    }
}
