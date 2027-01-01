package io.floci.gcp.core.common;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ReachableUriTest {

    private static final Map<String, String> ADDRESSES = Map.of("my_app", "10.0.0.7", "app.my_default", "10.0.0.8",
            "xn--my_bcher-95a", "10.0.0.9", "six_app", "fd00::7");

    private static InetAddress resolve(String host) throws UnknownHostException {
        if (!ADDRESSES.containsKey(host)) {
            throw new UnknownHostException(host);
        }
        return InetAddress.getByName(ADDRESSES.get(host));
    }

    @ParameterizedTest
    @ValueSource(strings = {"http://my-app:8080/p", "https://example.com", "http://127.0.0.1/p", "http://[::1]:80/p",
            "https:///p", "https:/p", "http://:8080/p"})
    void aUriWithAHostThatJavaReadsOrWithoutAHostStays(String uri) throws UnknownHostException {
        URI given = URI.create(uri);

        assertSame(given, ReachableUri.of(given, ReachableUriTest::resolve));
    }

    @ParameterizedTest
    @CsvSource({
            "http://my_app:8080/p%2Fq?a=%26&b, http://10.0.0.7:8080/p%2Fq?a=%26&b",
            "https://my_app, https://10.0.0.7",
            "http://app.my_default:/p, http://10.0.0.8:/p",
            "http://my_bücher/p, http://10.0.0.9/p",
            "http://six_app:8080/p, http://[fd00:0:0:0:0:0:0:7]:8080/p"})
    void aHostThatJavaReadsNoHostFromBecomesItsAddress(String uri, String reachable) throws UnknownHostException {
        assertEquals(reachable, ReachableUri.of(URI.create(uri), ReachableUriTest::resolve).toString());
    }

    @Test
    void aHostThatIsNotAsciiGetsItsAsciiForm() throws UnknownHostException {
        assertEquals("https://xn--wgv71a.example.com:8443/p?q",
                ReachableUri.of(URI.create("https://日本.example.com:8443/p?q"), ReachableUriTest::resolve).toString());
    }

    @Test
    void aHostWithoutAnAddressIsUnknown() {
        assertThrows(UnknownHostException.class,
                () -> ReachableUri.of(URI.create("http://other_app/p"), ReachableUriTest::resolve));
    }
}
