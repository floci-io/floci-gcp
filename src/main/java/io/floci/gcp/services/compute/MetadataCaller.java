package io.floci.gcp.services.compute;

import io.floci.gcp.core.common.GcpException;
import io.floci.gcp.services.compute.ComputeMetadataTree.Dir;

import java.util.Optional;

/** Who the metadata server answers: a Compute instance or a GKE pod. */
public interface MetadataCaller {

    /** The caller's metadata, or empty when the resource behind it is gone. */
    Optional<Dir> tree();

    /**
     * The access token of one of the caller's service accounts.
     *
     * @throws GcpException when the caller may not have it; the server answers with its status and message
     */
    AccessToken accessToken(String email);

    /**
     * An ID token of one of the caller's service accounts; {@code format} and {@code licenses} are the request's
     * parameters, null when absent.
     *
     * @throws GcpException as {@link #accessToken}
     */
    String identityToken(String email, String audience, String format, String licenses);

    record AccessToken(String value, long expiresInSeconds) {}
}
