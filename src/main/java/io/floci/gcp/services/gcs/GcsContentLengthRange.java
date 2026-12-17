package io.floci.gcp.services.gcs;

import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.Response;

/**
 * The {@code x-goog-content-length-range} header of an XML API {@code PUT}: a {@code MIN,MAX} pair, inclusive and
 * in bytes, that the size of the request body must fall in. It is also how a V4 signed URL limits an upload.
 * A value that is not a pair of non-negative integers is not enforced.
 */
final class GcsContentLengthRange {

    static final String HEADER = "x-goog-content-length-range";

    private GcsContentLengthRange() {
    }

    static void check(HttpHeaders headers, long contentLength) {
        String value = headers.getHeaderString(HEADER);
        if (value == null) {
            return;
        }
        String[] bounds = value.split(",", -1);
        if (bounds.length != 2) {
            return;
        }
        long min;
        long max;
        try {
            min = Long.parseLong(bounds[0].trim());
            max = Long.parseLong(bounds[1].trim());
        } catch (NumberFormatException e) {
            return;
        }
        if (min < 0 || max < 0) {
            return;
        }
        if (contentLength > max) {
            throw new GcsXmlException(GcsXmlErrorResponse.of(
                    Response.Status.BAD_REQUEST.getStatusCode(), "EntityTooLarge",
                    "Your proposed upload exceeds the maximum allowed object size."));
        }
        if (contentLength < min) {
            throw new GcsXmlException(GcsXmlErrorResponse.of(
                    Response.Status.BAD_REQUEST.getStatusCode(), "EntityTooSmall",
                    "Your proposed upload is smaller than the minimum allowed object size."));
        }
    }
}
