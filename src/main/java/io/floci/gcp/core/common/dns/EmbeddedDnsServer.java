package io.floci.gcp.core.common.dns;

import io.floci.core.dns.DnsServer;
import io.floci.core.dns.DnsUpstreams;
import io.floci.core.dns.EmulatorNamesResolver;
import io.floci.core.docker.ContainerDetector;
import io.floci.gcp.config.EmulatorConfig;
import io.quarkus.runtime.Startup;
import io.vertx.core.Vertx;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.net.InetAddress;
import java.util.Optional;

/**
 * Runs floci-core's embedded DNS server inside the floci-gcp container. It is injected into every
 * spawned sidecar container (Cloud Run, Cloud Functions, Cloud SQL) as their DNS resolver.
 *
 * Resolves *.localhost.floci.io (and any configured extra-suffixes) to the container's
 * own IP so virtual-hosted GCS URLs and Cloud Run service URLs work from inside sidecar
 * containers without requiring wildcard Docker aliases.
 *
 * All other queries are forwarded to the upstream resolvers read from /etc/resolv.conf
 * (Docker's embedded DNS at 127.0.0.11), falling back to the configured public resolvers
 * (floci-gcp.dns.container-fallback-servers) so public hostnames still resolve when the
 * resolv.conf resolver does not answer.
 *
 * Only starts when running inside Docker. No-op on the host.
 */
@ApplicationScoped
@Startup
public class EmbeddedDnsServer {

    private static final Logger LOG = Logger.getLogger(EmbeddedDnsServer.class);

    private DnsServer server;

    @Inject
    public EmbeddedDnsServer(EmulatorConfig config, ContainerDetector containerDetector, Vertx vertx) {
        if (!containerDetector.isRunningInContainer()) {
            return;
        }
        try {
            server = new DnsServer(vertx,
                    new EmulatorNamesResolver(EmulatorNamesResolver.configuredSuffixes(config)),
                    DnsUpstreams.compose(DnsUpstreams.resolvConfNameservers(),
                            config.dns().containerFallbackServers()));
            server.listenForContainers(InetAddress.getLocalHost().getHostAddress());
        } catch (Exception e) {
            LOG.warnv("Failed to initialize embedded DNS server: {0}", e.getMessage());
        }
    }

    public Optional<String> getServerIp() {
        return server == null ? Optional.empty() : server.containerAddress();
    }
}
