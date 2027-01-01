package io.floci.gcp.services.gcs;

import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriInfo;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.format.ResolverStyle;
import java.util.List;
import java.util.Map;

final class GcsSignedUrl {

    private static final DateTimeFormatter V4_DATE_FORMATTER = DateTimeFormatter
            .ofPattern("uuuuMMdd'T'HHmmss'Z'")
            .withResolverStyle(ResolverStyle.STRICT)
            .withZone(ZoneOffset.UTC);
    private static final long MAX_EXPIRES_SECONDS = 604_800;
    private GcsSignedUrl() {}

    static void checkNotExpired(UriInfo uriInfo) {
        checkNotExpired(firstQueryParameter(uriInfo, "X-Goog-Date"),
                firstQueryParameter(uriInfo, "X-Goog-Expires"), Instant.now());
    }

    static void checkNotExpired(String signedDate, String signedTtl, Instant now) {
        if (signedDate == null || signedTtl == null) {
            return;
        }
        requireNotExpired(signedAt(signedDate), ttlSeconds(signedTtl), now);
    }

    static Instant signedAt(String signedDate) {
        try {
            return V4_DATE_FORMATTER.parse(signedDate, Instant::from);
        }
        catch (DateTimeParseException e) {
            throw malformedSecurityHeader("Date not in valid ISO 8601 format.", "Date");
        }
    }

    static long ttlSeconds(String signedTtl) {
        long ttlSeconds;
        try {
            ttlSeconds = Long.parseLong(signedTtl);
        }
        catch (NumberFormatException e) {
            throw malformedSecurityHeader("Expires must be between 1 and 604800.", "Expires");
        }
        if (ttlSeconds < 1 || ttlSeconds > MAX_EXPIRES_SECONDS) {
            throw malformedSecurityHeader("Expires must be between 1 and 604800.", "Expires");
        }
        return ttlSeconds;
    }

    static void requireNotExpired(Instant signedAt, long ttlSeconds, Instant now) {
        if (now.isAfter(signedAt.plusSeconds(ttlSeconds))) {
            throw new GcsXmlException(GcsXmlErrorResponse.of(
                    Response.Status.BAD_REQUEST.getStatusCode(),
                    "ExpiredToken", "The provided token has expired."));
        }
    }

    private static String firstQueryParameter(UriInfo uriInfo, String name) {
        for (Map.Entry<String, List<String>> entry : uriInfo.getQueryParameters().entrySet()) {
            if (entry.getKey().equalsIgnoreCase(name) && !entry.getValue().isEmpty()) {
                return entry.getValue().getFirst();
            }
        }
        return null;
    }

    private static GcsXmlException malformedSecurityHeader(String details, String parameterName) {
        return new GcsXmlException(GcsXmlErrorResponse.of(
                Response.Status.BAD_REQUEST.getStatusCode(),
                "MalformedSecurityHeader", "Your request has a malformed header.", details, parameterName));
    }
}
