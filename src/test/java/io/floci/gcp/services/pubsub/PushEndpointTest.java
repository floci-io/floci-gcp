package io.floci.gcp.services.pubsub;

import io.floci.gcp.core.common.GcpException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class PushEndpointTest {

    // Real Pub/Sub takes these too, except the http ones.
    @ParameterizedTest
    @ValueSource(strings = {"https://example.com/push", "HTTPS://example.com/push", "http://localhost:8080/push",
            "http://my-app:8080/pubsub/push", "https://127.0.0.1/push", "https://[::1]/push", "https://[::1]:443/push",
            "https://exa_mple.com/push", "https://example.com", "https://example.com:/p", "https://example.com:0/p",
            "https://example.com:65535/p", "https://@example.com/p", "https://example.com/a@b:c",
            "https://example.com/push?a=1#frag", "https://example.com/%zz", "https://example.com/<a>\"b\"",
            "https://日本.example.com/プッシュ", "\thttps://example.com/p\n", "https:", "https://", "https:///push",
            "https:/example.com/p", "https:example.com"})
    void httpAndHttpsUrlsAreTaken(String endpoint) {
        assertDoesNotThrow(() -> PushEndpoint.requireValid(endpoint));
    }

    // Real Pub/Sub refuses all of these.
    @ParameterizedTest
    @ValueSource(strings = {"abc", " ", "https", "https//example.com", "example.com/push", "//example.com/push",
            "ftp://example.com/push", "javascript:alert", "https:a b", "https://exa mple.com/p",
            "https://example.com/a b", "https://example.com/a\tb", "https://example.com/a\nb",
            "https://example.com?x=a b", "https://example.com/p#a b", "https://user:pw@example.com/push",
            "https://example.com:65536/p", "https://example.com:99999/p", "https://example.com:100000/p",
            "https://example.com:-1/p", "https://example.com:+80/p", "https://example.com:abc/p",
            "https://example.com:80:81/p", "https://::1/p", "https://[::1/p", "https://<x>/p"})
    void anythingElseIsRefusedWithTheTextOfPubSub(String endpoint) {
        assertEquals("Invalid push endpoint given (endpoint=" + endpoint + "). Refer to"
                        + " https://cloud.google.com/pubsub/subscriber#create for more information.",
                assertThrows(GcpException.class, () -> PushEndpoint.requireValid(endpoint)).getMessage());
    }

    @ParameterizedTest
    @CsvSource(delimiter = ' ', value = {
            "https://example.com/push?a=1&b=%20#frag https://example.com/push?a=1&b=%20",
            "https://[::1]:443/push https://[::1]:443/push",
            "https://example.com https://example.com",
            "https://example.com/%zz%4 https://example.com/%25zz%254",
            "https://example.com/<a>\"b\"?c=[d]^|{}` https://example.com/%3Ca%3E%22b%22?c=%5Bd%5D%5E%7C%7B%7D%60",
            "https://example.com/プ#a#b https://example.com/%E3%83%97"})
    void requestGoesToAnEndpointWithTheIllegalCharactersEncoded(String endpoint, String uri) {
        assertEquals(uri, PushEndpoint.requestUri(" " + endpoint + "\n").toString());
    }

    @Test
    void noEndpointIsTaken() {
        assertDoesNotThrow(() -> PushEndpoint.requireValid(null));
        assertDoesNotThrow(() -> PushEndpoint.requireValid(""));
    }
}
