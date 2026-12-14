package io.floci.gcp.lifecycle;

import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.ws.rs.Priorities;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerRequestFilter;
import jakarta.ws.rs.container.PreMatching;
import jakarta.ws.rs.ext.Provider;
import org.jboss.logging.Logger;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Logs one deprecation warning per {@code /_floci-gcp} path per process, naming its {@code /_floci}
 * replacement, because the prefix will be removed in a future release. The request itself is untouched: the legacy path answers
 * exactly as before.
 *
 * <p>The GKE token-webhook path is exempt. It is persisted in the kubeconfig of clusters created by
 * earlier releases, the k3s API server calls it on every request, and the user cannot change it.
 */
@Provider
@PreMatching
@Priority(Priorities.AUTHENTICATION - 200)
@ApplicationScoped
public class LegacyPrefixDeprecationFilter implements ContainerRequestFilter {

    static final String LEGACY_PREFIX = "/_floci-gcp";
    static final String CANONICAL_PREFIX = "/_floci";
    static final String GKE_TOKEN_WEBHOOK = LEGACY_PREFIX + "/gke/token-webhook";

    /** Bounds the paths remembered, so callers that vary a path segment cannot grow the set without limit. */
    static final int MAX_TRACKED_PATHS = 1024;

    private static final Logger LOG = Logger.getLogger(LegacyPrefixDeprecationFilter.class);

    private final Set<String> warned = ConcurrentHashMap.newKeySet();

    @Override
    public void filter(ContainerRequestContext ctx) {
        String path = ctx.getUriInfo().getRequestUri().getRawPath();
        if (shouldWarn(path)) {
            LOG.warn(message(path));
        }
    }

    /** Whether {@code path} is a deprecated legacy path not warned about yet; records it if so. */
    boolean shouldWarn(String path) {
        if (!isDeprecated(path) || warned.size() >= MAX_TRACKED_PATHS) {
            return false;
        }
        return warned.add(path);
    }

    static boolean isDeprecated(String path) {
        if (path == null || !(path.equals(LEGACY_PREFIX) || path.startsWith(LEGACY_PREFIX + "/"))) {
            return false;
        }
        return !(path.equals(GKE_TOKEN_WEBHOOK) || path.startsWith(GKE_TOKEN_WEBHOOK + "/"));
    }

    static String replacement(String path) {
        return CANONICAL_PREFIX + path.substring(LEGACY_PREFIX.length());
    }

    static String message(String path) {
        return "Deprecated path " + path + " called; use " + replacement(path)
                + " instead. The /_floci-gcp prefix will be removed in a future release.";
    }
}
