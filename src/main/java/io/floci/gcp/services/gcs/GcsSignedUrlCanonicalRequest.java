package io.floci.gcp.services.gcs;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.SortedMap;
import java.util.regex.Pattern;

/**
 * Rebuilds a V4 canonical request from a request as received, normalized the way Cloud Storage does
 * it (probed live on 2026-12-23): percent escapes are decoded and re-encoded, so {@code a%41b} and
 * {@code aAb} give the same result, while {@code %2F} stays distinct from {@code /}.
 */
final class GcsSignedUrlCanonicalRequest {

    static final String SIGNATURE_PARAMETER = "X-Goog-Signature";
    static final String CONTENT_SHA256_HEADER = "x-goog-content-sha256";
    static final String UNSIGNED_PAYLOAD = "UNSIGNED-PAYLOAD";
    private static final Pattern INNER_WHITESPACE = Pattern.compile("[ \\t]+");
    private static final char[] UPPER_HEX = "0123456789ABCDEF".toCharArray();

    private GcsSignedUrlCanonicalRequest() {
    }

    /**
     * {@code headers} maps each signed header's lower-case name to its canonical value. {@code payloadHash} is
     * the {@code x-goog-content-sha256} the client sent, signed or not, or null.
     */
    static String build(String method, String rawPath, String rawQuery, SortedMap<String, String> headers,
            String payloadHash) {
        StringBuilder request = new StringBuilder()
                .append(method).append('\n')
                .append(path(rawPath)).append('\n')
                .append(query(rawQuery)).append('\n');
        headers.forEach((name, value) -> request.append(name).append(':').append(value).append('\n'));
        return request.append('\n')
                .append(String.join(";", headers.keySet())).append('\n')
                .append(payloadHash == null ? UNSIGNED_PAYLOAD : payloadHash)
                .toString();
    }

    static String stringToSign(String algorithm, String signedDate, String credentialScope, String canonicalRequest) {
        return algorithm + '\n' + signedDate + '\n' + credentialScope + '\n'
                + sha256Hex(canonicalRequest.getBytes(StandardCharsets.UTF_8));
    }

    static String path(String rawPath) {
        return encode(rawPath == null || rawPath.isEmpty() ? "/" : rawPath, false);
    }

    static String query(String rawQuery) {
        List<String[]> parameters = new ArrayList<>();
        if (rawQuery != null) {
            for (String parameter : rawQuery.split("&")) {
                if (parameter.isEmpty()) {
                    continue;
                }
                int equals = parameter.indexOf('=');
                String name = encode(equals < 0 ? parameter : parameter.substring(0, equals), true);
                if (name.equalsIgnoreCase(SIGNATURE_PARAMETER)) {
                    continue;
                }
                String value = equals < 0 ? "" : encode(parameter.substring(equals + 1), true);
                parameters.add(new String[] {name, value});
            }
        }
        parameters.sort(Comparator.<String[], String>comparing(parameter -> parameter[0])
                .thenComparing(parameter -> parameter[1]));
        List<String> joined = new ArrayList<>(parameters.size());
        for (String[] parameter : parameters) {
            joined.add(parameter[0] + "=" + parameter[1]);
        }
        return String.join("&", joined);
    }

    static String headerValue(List<String> values) {
        List<String> normalized = new ArrayList<>(values.size());
        for (String value : values) {
            normalized.add(INNER_WHITESPACE.matcher(value.trim()).replaceAll(" "));
        }
        return String.join(",", normalized);
    }

    static String host(String host, int port, String scheme) {
        String lower = host == null ? "" : host.toLowerCase(Locale.ROOT);
        if (port < 0 || port == defaultPort(scheme)) {
            return lower;
        }
        return lower + ":" + port;
    }

    static String decodeQueryComponent(String raw) {
        byte[] bytes = raw.getBytes(StandardCharsets.UTF_8);
        byte[] decoded = new byte[bytes.length];
        int length = 0;
        for (int i = 0; i < bytes.length; i++) {
            if (isEscape(bytes, i)) {
                decoded[length++] = (byte) escapedByte(bytes, i);
                i += 2;
            } else {
                decoded[length++] = bytes[i] == '+' ? (byte) ' ' : bytes[i];
            }
        }
        return new String(decoded, 0, length, StandardCharsets.UTF_8);
    }

    private static int defaultPort(String scheme) {
        return "https".equalsIgnoreCase(scheme) ? 443 : 80;
    }

    private static String encode(String raw, boolean queryComponent) {
        byte[] bytes = raw.getBytes(StandardCharsets.UTF_8);
        StringBuilder out = new StringBuilder(bytes.length + 16);
        for (int i = 0; i < bytes.length; i++) {
            int value = bytes[i] & 0xFF;
            if (isEscape(bytes, i)) {
                appendEncoded(out, escapedByte(bytes, i));
                i += 2;
            } else if (value == '%') {
                out.append('%');
            } else if (value == '/' && !queryComponent) {
                out.append('/');
            } else if (value == '+' && queryComponent) {
                out.append("%20");
            } else {
                appendEncoded(out, value);
            }
        }
        return out.toString();
    }

    private static boolean isEscape(byte[] bytes, int index) {
        return bytes[index] == '%' && index + 2 < bytes.length
                && HexFormat.isHexDigit(bytes[index + 1]) && HexFormat.isHexDigit(bytes[index + 2]);
    }

    private static int escapedByte(byte[] bytes, int percent) {
        return (HexFormat.fromHexDigit(bytes[percent + 1]) << 4) | HexFormat.fromHexDigit(bytes[percent + 2]);
    }

    private static void appendEncoded(StringBuilder out, int value) {
        if ((value >= 'A' && value <= 'Z') || (value >= 'a' && value <= 'z') || (value >= '0' && value <= '9')
                || value == '-' || value == '.' || value == '_' || value == '~') {
            out.append((char) value);
            return;
        }
        out.append('%').append(UPPER_HEX[value >> 4]).append(UPPER_HEX[value & 0x0F]);
    }

    static String sha256Hex(byte[] value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is unavailable", e);
        }
    }
}
