package io.floci.gcp.core.common;

import io.vertx.core.http.CompressionConfig;
import io.vertx.core.http.HttpServerConfig;
import io.vertx.core.net.ServerSSLOptions;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The Google Cloud Java SDK gzips request bodies by default, so every listener Quarkus
 * builds must have decompression enabled. Quarkus customizes the plaintext, TLS and domain
 * socket servers from separate configurations — missing the TLS one made gzipped bodies
 * arrive undecompressed over HTTPS and fail as malformed JSON.
 */
class GzipRequestFilterTest {

    private final GzipRequestFilter filter = new GzipRequestFilter();

    @Test
    void enablesDecompressionOnThePlaintextServer() {
        HttpServerConfig config = new HttpServerConfig();
        filter.customizeHttpServer(config);
        assertTrue(config.getCompressionConfig().isDecompressionEnabled());
    }

    @Test
    void enablesDecompressionOnTheTlsServer() {
        HttpServerConfig config = new HttpServerConfig();
        filter.customizeHttpsServer(config, new ServerSSLOptions());
        assertTrue(config.getCompressionConfig().isDecompressionEnabled(),
                "gzipped request bodies must be decompressed over HTTPS too");
    }

    @Test
    void enablesDecompressionOnTheDomainSocketServer() {
        HttpServerConfig config = new HttpServerConfig();
        filter.customizeDomainSocketServer(config);
        assertTrue(config.getCompressionConfig().isDecompressionEnabled());
    }

    @Test
    void leavesResponseCompressionOff() {
        HttpServerConfig config = new HttpServerConfig();
        filter.customizeHttpServer(config);
        assertFalse(config.getCompressionConfig().isCompressionEnabled());
    }

    @Test
    void keepsAnExistingCompressionSetting() {
        HttpServerConfig config = new HttpServerConfig().setCompressionConfig(
                new CompressionConfig().setCompressionEnabled(true));
        filter.customizeHttpServer(config);
        assertTrue(config.getCompressionConfig().isCompressionEnabled());
        assertTrue(config.getCompressionConfig().isDecompressionEnabled());
    }
}
