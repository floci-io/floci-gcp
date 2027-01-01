package io.floci.gcp.services.gcs;

import io.floci.gcp.services.iam.IamPrincipalResolver;
import io.floci.gcp.services.iam.IamService;
import io.floci.gcp.services.iam.authorization.IamIdentityKind;
import io.vertx.core.MultiMap;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.net.HostAndPort;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.Response;
import org.jboss.logging.Logger;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.PublicKey;
import java.security.Signature;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * Checks V4 signed URLs on the XML API. Like GCS (probed live on 2026-12-23 and 2026-12-31), a valid
 * credential in {@code Authorization} takes the place of the signed URL, and expiry is reported before
 * a wrong signature unless the account is unknown or disabled.
 */
@ApplicationScoped
public class GcsSignedUrlVerifier {

    private static final Logger LOG = Logger.getLogger(GcsSignedUrlVerifier.class);
    private static final String HMAC_ALGORITHM = "GOOG4-HMAC-SHA256";
    private static final String ALGORITHM = "X-Goog-Algorithm";
    private static final String CREDENTIAL = "X-Goog-Credential";
    private static final String DATE = "X-Goog-Date";
    private static final String EXPIRES = "X-Goog-Expires";
    private static final String SIGNED_HEADERS = "X-Goog-SignedHeaders";
    private static final List<String> PARAMETERS = List.of(
            ALGORITHM, CREDENTIAL, DATE, EXPIRES, SIGNED_HEADERS, GcsSignedUrlCanonicalRequest.SIGNATURE_PARAMETER);
    // Signatures "are usable from 15 minutes prior to the active datetime"
    // (https://cloud.google.com/storage/docs/authentication/signatures); live GCS refused 20 minutes.
    private static final Duration EARLY_USE = Duration.ofMinutes(15);
    private static final String INVALID_ARGUMENT = "Invalid argument.";
    private static final String MALFORMED_HEADER = "Your request has a malformed header. ";
    private static final String AMZ_CONTENT_SHA256_HEADER = "x-amz-content-sha256";

    private final IamService iamService;
    private final IamPrincipalResolver principalResolver;

    @Inject
    public GcsSignedUrlVerifier(IamService iamService, IamPrincipalResolver principalResolver) {
        this.iamService = iamService;
        this.principalResolver = principalResolver;
    }

    /**
     * Returns the email of the service account that signed the URL. Empty means there was no signature
     * to verify: not a signed URL, one signed with an HMAC key, or a request served by its credential.
     * A URL that fails a check throws {@link GcsXmlException}.
     */
    Optional<String> verify(SignedRequest request, Instant now) {
        Parameters parameters = Parameters.of(request.rawQuery());
        if (!parameters.isSignedUrl() || servedByCredential(request.headers().get(HttpHeaders.AUTHORIZATION))) {
            return Optional.empty();
        }
        parameters.refuseRepeated(ALGORITHM);
        if (HMAC_ALGORITHM.equals(parameters.first(ALGORITHM)) && !parameters.required(CREDENTIAL).contains("@")) {
            // An HMAC access ID is not an email. floci stores no HMAC secrets, so only expiry is checked.
            GcsSignedUrl.checkNotExpired(parameters.first(DATE), parameters.first(EXPIRES), now);
            return Optional.empty();
        }
        SignedUrl url = SignedUrl.parse(parameters, request);

        List<Candidate> candidates = candidates(request, url);
        String email = url.credential().email();
        boolean active = isActive(email);
        if (active) {
            requireUsableAt(url, now);
        }
        if (!active || !verifies(email, url.signature(), candidates, now)) {
            LOG.debugf("V4 signed URL signature for %s did not verify", email);
            Candidate primary = candidates.getFirst();
            throw new GcsXmlException(GcsXmlErrorResponse.signatureDoesNotMatch(
                    primary.stringToSign(), primary.canonicalRequest()));
        }
        return Optional.of(email);
    }

    private static void requireUsableAt(SignedUrl url, Instant now) {
        if (now.isBefore(url.signedAt().minus(EARLY_USE))) {
            throw new GcsXmlException(GcsXmlErrorResponse.of(Response.Status.FORBIDDEN.getStatusCode(),
                    "AccessDenied", "Access denied.", "Request is not yet valid", null));
        }
        GcsSignedUrl.requireNotExpired(url.signedAt(), url.ttlSeconds(), now);
    }

    private boolean servedByCredential(String authorization) {
        IamIdentityKind kind = principalResolver.resolve(authorization).kind();
        return kind != IamIdentityKind.ANONYMOUS && kind != IamIdentityKind.EXTERNAL;
    }

    /** Every request the client may have signed, starting with the one it sent. */
    private static List<Candidate> candidates(SignedRequest request, SignedUrl url) {
        List<Candidate> candidates = new ArrayList<>();
        for (String method : possibleMethods(request)) {
            for (String host : possibleHosts(request)) {
                candidates.add(Candidate.of(method, host, request, url));
            }
        }
        return candidates;
    }

    /** Live GCS also serves a HEAD request whose URL was signed for GET; the reverse fails. */
    private static List<String> possibleMethods(SignedRequest request) {
        return request.method().equals("HEAD") ? List.of("HEAD", "GET") : List.of(request.method());
    }

    /**
     * The Node.js client signs the host without its port, as the shared conformance case for
     * {@code http://localhost:8080} expects. Live GCS keeps any non-default port: this fallback is floci's own.
     */
    private static List<String> possibleHosts(SignedRequest request) {
        String host = GcsSignedUrlCanonicalRequest.host(request.host(), request.port(), request.scheme());
        String hostWithoutPort = GcsSignedUrlCanonicalRequest.host(request.host(), -1, request.scheme());
        return host.equals(hostWithoutPort) ? List.of(host) : List.of(host, hostWithoutPort);
    }

    /** A disabled account verifies nothing, whatever the IAM mode: live GCS refuses its URLs until it is re-enabled. */
    private boolean isActive(String email) {
        return iamService.findServiceAccount(email).filter(account -> !account.isDisabled()).isPresent();
    }

    /** The URL does not say which key signed it, so every valid key of the account is tried. */
    private boolean verifies(String email, String signatureHex, List<Candidate> candidates, Instant now) {
        Optional<IamService.AccountKeys> keys = iamService.publicKeys(email, now);
        byte[] signature = hexBytes(signatureHex);
        if (keys.isEmpty() || signature == null) {
            return false;
        }
        for (Candidate candidate : candidates) {
            byte[] signed = candidate.stringToSign().getBytes(StandardCharsets.UTF_8);
            for (PublicKey key : keys.get().keys().values()) {
                if (verifies(key, signed, signature)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean verifies(PublicKey key, byte[] signed, byte[] signature) {
        try {
            Signature verifier = Signature.getInstance("SHA256withRSA");
            verifier.initVerify(key);
            verifier.update(signed);
            return verifier.verify(signature);
        } catch (GeneralSecurityException expected) {
            // A signature of the wrong length for this key, for one, is simply not a match.
            return false;
        }
    }

    private static byte[] hexBytes(String hex) {
        try {
            return HexFormat.of().parseHex(hex);
        } catch (IllegalArgumentException expected) {
            // Not hex at all, so it cannot match; live GCS answers SignatureDoesNotMatch here too.
            return null;
        }
    }

    private static GcsXmlException malformed(String details, String parameterName) {
        return new GcsXmlException(GcsXmlErrorResponse.of(Response.Status.BAD_REQUEST.getStatusCode(),
                "MalformedSecurityHeader", INVALID_ARGUMENT, details, parameterName));
    }

    private static GcsXmlException missing(String details) {
        return new GcsXmlException(GcsXmlErrorResponse.of(Response.Status.BAD_REQUEST.getStatusCode(),
                "MissingSecurityHeader", INVALID_ARGUMENT, details, null));
    }

    record SignedRequest(String method, String scheme, String host, int port, String rawPath, String rawQuery,
            MultiMap headers) {

        /** The signature covers the method that runs, after X-HTTP-Method-Override. */
        static SignedRequest of(String method, HttpServerRequest request) {
            // A request without a Host has no authority; -1 means no port.
            HostAndPort authority = request.authority() == null ? HostAndPort.create("", -1) : request.authority();
            return new SignedRequest(method, request.scheme(), authority.host(), authority.port(),
                    request.path(), request.query(), request.headers());
        }
    }

    private record Parameters(Map<String, List<String>> values) {

        static Parameters of(String rawQuery) {
            Map<String, List<String>> found = new LinkedHashMap<>();
            if (rawQuery == null) {
                return new Parameters(found);
            }
            for (String parameter : rawQuery.split("&")) {
                String[] pair = parameter.split("=", 2);
                String name = GcsSignedUrlCanonicalRequest.decodeQueryComponent(pair[0]);
                String value = pair.length < 2 ? "" : GcsSignedUrlCanonicalRequest.decodeQueryComponent(pair[1]);
                for (String known : PARAMETERS) {
                    if (known.equalsIgnoreCase(name)) {
                        found.computeIfAbsent(known, ignored -> new ArrayList<>()).add(value);
                    }
                }
            }
            return new Parameters(found);
        }

        /** Live GCS reads a request as a signed URL only when it names an algorithm, a credential or a signature. */
        boolean isSignedUrl() {
            return values.containsKey(ALGORITHM) || values.containsKey(CREDENTIAL)
                    || values.containsKey(GcsSignedUrlCanonicalRequest.SIGNATURE_PARAMETER);
        }

        String first(String name) {
            List<String> sent = values.get(name);
            return sent == null || sent.isEmpty() ? null : sent.getFirst();
        }

        String required(String name) {
            refuseRepeated(name);
            String value = first(name);
            if (value == null) {
                throw missing("Your request was missing a required header. Missing headers: "
                        + name.toLowerCase(Locale.ROOT));
            }
            return value;
        }

        void refuseRepeated(String name) {
            List<String> sent = values.get(name);
            if (sent != null && sent.size() > 1) {
                throw new GcsXmlException(GcsXmlErrorResponse.of(Response.Status.BAD_REQUEST.getStatusCode(),
                        "ExcessHeaderValues", INVALID_ARGUMENT, name.toLowerCase(Locale.ROOT), null));
            }
        }
    }

    /** What the parameters of a signed URL say, checked in the order live GCS reports them. */
    private record SignedUrl(String algorithm, Credential credential, String signedDate, Instant signedAt,
            long ttlSeconds, TreeSet<String> signedHeaders, String signature) {

        static SignedUrl parse(Parameters parameters, SignedRequest request) {
            String algorithm = parameters.required(ALGORITHM);
            Credential credential = Credential.parse(parameters.required(CREDENTIAL));
            parameters.refuseRepeated(DATE);
            long ttlSeconds = GcsSignedUrl.ttlSeconds(parameters.required(EXPIRES));
            String signedHeaderList = parameters.required(SIGNED_HEADERS);
            String signature = parameters.required(GcsSignedUrlCanonicalRequest.SIGNATURE_PARAMETER);
            credential.requireStorageScope();
            // Live GCS reports a missing X-Goog-Date only here, after the other parameters, and as "Date".
            String signedDate = parameters.first(DATE);
            if (signedDate == null) {
                throw missing("Date");
            }
            Instant signedAt = GcsSignedUrl.signedAt(signedDate);
            if (!credential.date().equals(signedDate.substring(0, 8))) {
                throw malformed("Signature time must equal the credential scope time.",
                        GcsSignedUrlCanonicalRequest.SIGNATURE_PARAMETER.toLowerCase(Locale.ROOT));
            }
            TreeSet<String> signedHeaders = signedHeaderNames(signedHeaderList, request);
            return new SignedUrl(algorithm, credential, signedDate, signedAt, ttlSeconds, signedHeaders, signature);
        }

        /**
         * Live GCS checks the host first, then the headers sent unsigned, then the signed ones not sent.
         * Names are not trimmed, so {@code " host"} or an empty name counts as not sent.
         */
        private static TreeSet<String> signedHeaderNames(String signedHeaders, SignedRequest request) {
            TreeSet<String> names = new TreeSet<>();
            for (String name : signedHeaders.split(";", -1)) {
                names.add(name.toLowerCase(Locale.ROOT));
            }
            if (!names.contains("host")) {
                throw malformed(MALFORMED_HEADER + "Host header not signed.", "host");
            }
            TreeSet<String> sent = new TreeSet<>();
            for (String name : request.headers().names()) {
                sent.add(name.toLowerCase(Locale.ROOT));
            }
            for (String name : sent) {
                if (mustBeSigned(name) && !names.contains(name)) {
                    throw malformed(MALFORMED_HEADER + "Header must be signed.", name);
                }
            }
            for (String name : names) {
                if (!name.equals("host") && !sent.contains(name)) {
                    throw malformed(
                            MALFORMED_HEADER + "Header was included in signedheaders, but not in the request.", name);
                }
            }
            return names;
        }

        private static boolean mustBeSigned(String header) {
            return (header.startsWith("x-goog-") || header.startsWith("x-amz-"))
                    && !header.equals(GcsSignedUrlCanonicalRequest.CONTENT_SHA256_HEADER)
                    && !header.equals(AMZ_CONTENT_SHA256_HEADER);
        }
    }

    /** {@code {email}/{date}/{location}/{service}/{request type}}; live GCS takes any location. */
    private record Credential(String email, String date, String service, String requestType, String scope) {

        static Credential parse(String value) {
            String[] parts = value.split("/", -1);
            if (parts.length != 5) {
                throw malformed(MALFORMED_HEADER + "Credential scope string has invalid format.", "Credential");
            }
            return new Credential(parts[0], parts[1], parts[3], parts[4], value.substring(parts[0].length() + 1));
        }

        /** Live GCS reports the request type first when both are wrong, and also takes the S3 names. */
        void requireStorageScope() {
            if (!requestType.equals("goog4_request") && !requestType.equals("aws4_request")) {
                throw invalidRequest("Expected request type in credential scope to be \"goog4_request\" or "
                        + "\"aws4_request\". Received \"" + requestType + "\".");
            }
            if (!service.equals("storage") && !service.equals("s3")) {
                throw invalidRequest("Expected service in credential scope to be \"storage\" or \"s3\". "
                        + "Received \"" + service + "\".");
            }
        }

        private static GcsXmlException invalidRequest(String details) {
            return new GcsXmlException(GcsXmlErrorResponse.of(Response.Status.BAD_REQUEST.getStatusCode(),
                    "InvalidRequest", INVALID_ARGUMENT, details, null));
        }
    }

    private record Candidate(String canonicalRequest, String stringToSign) {

        static Candidate of(String method, String host, SignedRequest request, SignedUrl url) {
            SortedMap<String, String> headers = new TreeMap<>();
            for (String name : url.signedHeaders()) {
                headers.put(name, name.equals("host") ? host
                        : GcsSignedUrlCanonicalRequest.headerValue(request.headers().getAll(name)));
            }
            String canonicalRequest = GcsSignedUrlCanonicalRequest.build(
                    method, request.rawPath(), request.rawQuery(), headers,
                    request.headers().get(GcsSignedUrlCanonicalRequest.CONTENT_SHA256_HEADER));
            return new Candidate(canonicalRequest, GcsSignedUrlCanonicalRequest.stringToSign(
                    url.algorithm(), url.signedDate(), url.credential().scope(), canonicalRequest));
        }
    }
}
