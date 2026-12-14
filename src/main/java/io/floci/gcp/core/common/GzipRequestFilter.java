package io.floci.gcp.core.common;

import io.quarkus.vertx.http.HttpServerConfigCustomizer;
import io.vertx.core.http.CompressionConfig;
import io.vertx.core.http.HttpServerConfig;
import io.vertx.core.net.ServerSSLOptions;
import jakarta.enterprise.context.ApplicationScoped;

/**
 * Enables Vert.x server-side HTTP decompression so gzip-encoded request bodies
 * (Content-Encoding: gzip) are decompressed before they reach JAX-RS.
 * The Google Cloud Java SDK compresses request bodies by default.
 *
 * <p>Quarkus builds the plaintext and TLS listeners from separate configurations,
 * so both must be customized — otherwise gzipped bodies arrive undecompressed over
 * HTTPS and parse as malformed JSON.
 */
@ApplicationScoped
public class GzipRequestFilter implements HttpServerConfigCustomizer {

    @Override
    public void customizeHttpServer(HttpServerConfig config) {
        enableDecompression(config);
    }

    @Override
    public void customizeHttpsServer(HttpServerConfig config, ServerSSLOptions sslOptions) {
        enableDecompression(config);
    }

    @Override
    public void customizeDomainSocketServer(HttpServerConfig config) {
        enableDecompression(config);
    }

    /** Turns on request decompression only; response compression stays as Quarkus configured it. */
    static void enableDecompression(HttpServerConfig config) {
        CompressionConfig compression = config.getCompressionConfig();
        if (compression == null) {
            compression = new CompressionConfig().setCompressionEnabled(false);
            config.setCompressionConfig(compression);
        }
        compression.setDecompressionEnabled(true);
    }
}
