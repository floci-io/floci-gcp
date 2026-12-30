package io.floci.gcp.services.compute;

import io.floci.gcp.config.EmulatorConfig;
import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.Priorities;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerRequestFilter;
import jakarta.ws.rs.container.PreMatching;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.ext.Provider;

import java.util.Locale;
import java.util.Set;

/**
 * Answers the root of the metadata server's own hosts, where the path would otherwise be Cloud Storage's. The Google
 * client libraries request it to find out whether they run on Google Cloud, and look for the {@code Metadata-Flavor}
 * response header; the Go library sends no {@code Metadata-Flavor} header of its own.
 */
@Provider
@PreMatching
@Priority(Priorities.AUTHENTICATION - 150)
@ApplicationScoped
public class MetadataHostFilter implements ContainerRequestFilter {

    private static final Set<String> HOSTS = Set.of("metadata.google.internal", "metadata.google.internal.",
            "169.254.169.254");
    private static final String METADATA_PATH = "/computeMetadata/v1";

    private final EmulatorConfig config;

    @Inject
    public MetadataHostFilter(EmulatorConfig config) {
        this.config = config;
    }

    @Override
    public void filter(ContainerRequestContext ctx) {
        if (!config.services().compute().enabled() || !config.services().compute().metadataServer().enabled()
                || !HOSTS.contains(host(ctx))) {
            return;
        }
        String path = ctx.getUriInfo().getRequestUri().getRawPath();
        if (path == null || path.isEmpty() || path.equals("/")) {
            ctx.abortWith(ComputeMetadataController.plain(200, "computeMetadata/\n"));
        } else if (!path.equals(METADATA_PATH) && !path.startsWith(METADATA_PATH + "/")) {
            ctx.abortWith(ComputeMetadataController.plain(404, "Not Found"));
        }
    }

    private static String host(ContainerRequestContext ctx) {
        String host = ctx.getHeaderString(HttpHeaders.HOST);
        if (host == null) {
            host = ctx.getUriInfo().getRequestUri().getRawAuthority();
        }
        if (host == null) {
            return "";
        }
        int colon = host.indexOf(':');
        return (colon >= 0 ? host.substring(0, colon) : host).toLowerCase(Locale.ROOT);
    }
}
