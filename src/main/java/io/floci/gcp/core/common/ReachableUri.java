package io.floci.gcp.core.common;

import java.net.IDN;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;

/**
 * A URI that {@link java.net.http.HttpClient} can send to. {@link URI} leaves the host empty for a name it does not
 * take, such as one with an underscore from Docker Compose, and the client refuses such a URI.
 */
public final class ReachableUri {

    private ReachableUri() {
    }

    /** Resolves a host name to an address; {@link InetAddress#getByName} outside tests. */
    public interface HostResolver {
        InetAddress resolve(String host) throws UnknownHostException;
    }

    /** The URI itself, or else one with the ASCII form of the host, or else one with the address of the host. */
    public static URI of(URI uri, HostResolver resolver) throws UnknownHostException {
        if (uri.getHost() != null || uri.getRawAuthority() == null) {
            return uri;
        }
        String authority = uri.getRawAuthority();
        String name = authority.replaceFirst(":\\d*$", "");
        String port = authority.substring(name.length());
        if (name.isEmpty()) {
            return uri;
        }
        String host = IDN.toASCII(name);
        URI ascii = withAuthority(uri, host + port);
        if (ascii.getHost() != null) {
            return ascii;
        }
        String address = resolver.resolve(host).getHostAddress();
        return withAuthority(uri, (address.contains(":") ? "[" + address + "]" : address) + port);
    }

    private static URI withAuthority(URI uri, String authority) {
        return URI.create(uri.getScheme() + "://" + authority + uri.getRawPath()
                + (uri.getRawQuery() == null ? "" : "?" + uri.getRawQuery()));
    }
}
