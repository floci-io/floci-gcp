package io.floci.gcp.services.gcs;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.Response;

/** Compares the body of a verified signed URL's request with its {@code x-goog-content-sha256} header. */
@ApplicationScoped
public class GcsSignedUrlBodyHash {

    private final GcsSignedUrlSigner signer;

    @Inject
    public GcsSignedUrlBodyHash(GcsSignedUrlSigner signer) {
        this.signer = signer;
    }

    static boolean isGiven(String hash) {
        return hash != null && !hash.equals(GcsSignedUrlCanonicalRequest.UNSIGNED_PAYLOAD);
    }

    void check(String hash, byte[] body) {
        if (signer.principal() == null || !isGiven(hash)) {
            return;
        }
        if (!hash.equals(GcsSignedUrlCanonicalRequest.sha256Hex(body))) {
            throw new GcsXmlException(GcsXmlErrorResponse.of(Response.Status.FORBIDDEN.getStatusCode(),
                    "SignatureDoesNotMatch", "Invalid argument.",
                    GcsXmlErrorResponse.SIGNATURE_MISMATCH_DETAILS, null));
        }
    }
}
