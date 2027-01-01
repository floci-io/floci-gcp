package io.floci.gcp.services.pubsub;

import io.floci.gcp.core.common.GcpException;

import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The endpoint of a push config. Pub/Sub takes https only. floci-gcp takes http too, for a push to a local server.
 */
final class PushEndpoint {

    // Pub/Sub takes white space around the URL, and a URL without a host.
    private static final Pattern URL = Pattern.compile("(?i)\\s*https?:(?://(?<authority>[^/?#\\s]*))?\\S*\\s*");
    private static final Pattern AUTHORITY = Pattern.compile(
            "@?(?:\\[[^\\[\\]]*]|[^:@<>\\[\\]]*)(?::(?<port>\\d{0,5}))?");
    private static final int MAX_PORT = 65535;
    private static final Pattern REQUEST_URL = Pattern.compile("(?is)(https?:(?://[^/?#]*)?)([^#]*).*");
    private static final Pattern NOT_IN_A_URI = Pattern.compile(
            "%(?!\\p{XDigit}{2})|[^%\\p{Alnum}\\-._~:/?@!$&'()*+,;=]+");

    private PushEndpoint() {
    }

    /** Null and empty mean no endpoint and pass. */
    static void requireValid(String endpoint) {
        if (endpoint != null && !endpoint.isEmpty() && !isValid(endpoint)) {
            throw GcpException.invalidArgument("Invalid push endpoint given (endpoint=" + endpoint + "). Refer to"
                    + " https://cloud.google.com/pubsub/subscriber#create for more information.");
        }
    }

    private static boolean isValid(String endpoint) {
        Matcher url = URL.matcher(endpoint);
        if (!url.matches()) {
            return false;
        }
        if (url.group("authority") == null) {
            return true;
        }
        Matcher authority = AUTHORITY.matcher(url.group("authority"));
        if (!authority.matches()) {
            return false;
        }
        String port = authority.group("port");
        return port == null || port.isEmpty() || Integer.parseInt(port) <= MAX_PORT;
    }

    /** The URL that a push goes to. What Pub/Sub accepts but a URI cannot hold is percent-encoded. */
    static URI requestUri(String endpoint) {
        Matcher url = REQUEST_URL.matcher(endpoint.strip());
        if (!url.matches()) {
            return URI.create(endpoint);
        }
        return URI.create(url.group(1) + NOT_IN_A_URI.matcher(url.group(2)).replaceAll(
                illegal -> URLEncoder.encode(illegal.group(), StandardCharsets.UTF_8).replace("+", "%20")));
    }
}
