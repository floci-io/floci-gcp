package io.floci.gcp.services.gcs;

import io.floci.core.json.CoreJackson;
import io.floci.gcp.services.iam.IamService;
import io.floci.gcp.services.iam.model.StoredServiceAccountKey;
import tools.jackson.databind.JsonNode;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.spec.PKCS8EncodedKeySpec;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Map;
import java.util.TreeMap;

/**
 * Builds V4 signed URLs the way the official clients do, for object names that need no encoding beyond
 * what the caller passes in. It shares no code with floci's verifier, so a test cannot pass only because
 * both sides make the same mistake.
 */
final class GcsV4TestSigner {

    private static final DateTimeFormatter V4_DATE = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'")
            .withZone(ZoneOffset.UTC);

    private GcsV4TestSigner() {
    }

    @FunctionalInterface
    interface Signer {
        byte[] sign(byte[] data) throws Exception;
    }

    /** What one URL signs: {@code path} is sent and signed as given, {@code headers} use lower-case names. */
    record Request(String email, String method, String path, String host, Instant signedAt, long expiresSeconds,
            Map<String, String> headers, Map<String, String> extraQuery) {

        Request withMethod(String newMethod) {
            return new Request(email, newMethod, path, host, signedAt, expiresSeconds, headers, extraQuery);
        }

        Request withHost(String newHost) {
            return new Request(email, method, path, newHost, signedAt, expiresSeconds, headers, extraQuery);
        }

        Request withSignedAt(Instant newSignedAt, long newExpiresSeconds) {
            return new Request(email, method, path, host, newSignedAt, newExpiresSeconds, headers, extraQuery);
        }

        Request withHeaders(Map<String, String> newHeaders) {
            return new Request(email, method, path, host, signedAt, expiresSeconds, newHeaders, extraQuery);
        }

        Request withExtraQuery(Map<String, String> newExtraQuery) {
            return new Request(email, method, path, host, signedAt, expiresSeconds, headers, newExtraQuery);
        }

        static Request get(String email, String path, String host) {
            return new Request(email, "GET", path, host, Instant.now(), 600, Map.of(), Map.of());
        }
    }

    static String sign(Signer signer, Request request) throws Exception {
        String date = V4_DATE.format(request.signedAt());
        String scope = date.substring(0, 8) + "/auto/storage/goog4_request";
        TreeMap<String, String> headers = new TreeMap<>(request.headers());
        headers.put("host", request.host());
        String signedHeaders = String.join(";", headers.keySet());

        TreeMap<String, String> query = new TreeMap<>();
        query.put("X-Goog-Algorithm", "GOOG4-RSA-SHA256");
        query.put("X-Goog-Credential", encode(request.email() + "/" + scope));
        query.put("X-Goog-Date", date);
        query.put("X-Goog-Expires", Long.toString(request.expiresSeconds()));
        query.put("X-Goog-SignedHeaders", encode(signedHeaders));
        request.extraQuery().forEach((name, value) -> query.put(encode(name), encode(value)));
        StringBuilder canonicalQuery = new StringBuilder();
        query.forEach((name, value) -> canonicalQuery.append(canonicalQuery.isEmpty() ? "" : "&")
                .append(name).append('=').append(value));

        StringBuilder canonicalRequest = new StringBuilder()
                .append(request.method()).append('\n')
                .append(request.path()).append('\n')
                .append(canonicalQuery).append('\n');
        headers.forEach((name, value) -> canonicalRequest.append(name).append(':').append(value).append('\n'));
        canonicalRequest.append('\n').append(signedHeaders).append('\n')
                .append(headers.getOrDefault("x-goog-content-sha256", "UNSIGNED-PAYLOAD"));

        String stringToSign = query.get("X-Goog-Algorithm") + "\n" + date + "\n" + scope + "\n" + HexFormat.of().formatHex(
                MessageDigest.getInstance("SHA-256").digest(canonicalRequest.toString().getBytes(StandardCharsets.UTF_8)));
        String signature = HexFormat.of().formatHex(signer.sign(stringToSign.getBytes(StandardCharsets.UTF_8)));
        return request.path() + "?" + canonicalQuery + "&X-Goog-Signature=" + signature;
    }

    static Signer userManagedKey(IamService iamService, String project, String email) throws Exception {
        StoredServiceAccountKey key = iamService.createKey(project, email);
        JsonNode file = CoreJackson.jsonMapper().readTree(Base64.getDecoder().decode(key.getPrivateKeyData()));
        String pem = file.get("private_key").asString()
                .replace("-----BEGIN PRIVATE KEY-----", "")
                .replace("-----END PRIVATE KEY-----", "")
                .replaceAll("\\s", "");
        PrivateKey privateKey = KeyFactory.getInstance("RSA")
                .generatePrivate(new PKCS8EncodedKeySpec(Base64.getDecoder().decode(pem)));
        return data -> {
            Signature signature = Signature.getInstance("SHA256withRSA");
            signature.initSign(privateKey);
            signature.update(data);
            return signature.sign();
        };
    }

    static Signer googleManagedKey(IamService iamService, String project, String email) {
        return data -> iamService.sign(project, email, data).signature();
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8)
                .replace("+", "%20").replace("*", "%2A").replace("%7E", "~");
    }
}
