package io.floci.gcp.core.common;

import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.Priorities;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerRequestFilter;
import jakarta.ws.rs.container.PreMatching;
import jakarta.ws.rs.ext.Provider;

import java.net.URI;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Rewrites the {@code projects/{number}} segment of a REST path to the project ID when the number
 * belongs to a known project, before JAX-RS matching, so {@code projects/{number}/...} and
 * {@code projects/{id}/...} reach every handler, store key, Service Usage check and IAM check in one
 * form. It is the REST counterpart of {@link ProjectNumberGrpcInterceptor}. A number no known project
 * has is left as sent, and a project is never registered here.
 *
 * <p>Only the project right after the API prefix is read, as in {@link ProjectContextFilter}. The
 * path must also start with a known API root: GCS XML object routes ({@code /{bucket}/{object}})
 * take any path, so {@code /my-bucket/v1/projects/123/file} names an object, not a project.
 *
 * <p>Service Usage ({@code /v1/projects/{p}/services...}, {@code /v1beta1/...}) is left as sent: it
 * resolves the number itself, and Service Usage names the consumer by project number
 * ({@code projects/123/services/serviceusage.googleapis.com} in {@code google/api/serviceusage/v1/resources.proto}),
 * so a request by number keeps the number in the names it gets back.
 */
@Provider
@PreMatching
@Priority(Priorities.AUTHENTICATION - 50)
@ApplicationScoped
public class ProjectNumberPathFilter implements ContainerRequestFilter {

    private static final Pattern PATH_NUMBER = Pattern.compile(
            "^((?:/_floci(?:-gcp)?/[^/]+|(?:/[^/]+){0,2}/v\\d+[a-z0-9]*)/projects/)(\\d+)(?=[/:]|$)");
    private static final Pattern VERSION = Pattern.compile("v\\d+[a-z0-9]*");
    private static final Pattern SERVICE_USAGE = Pattern.compile("^/v1(?:beta1)?/projects/\\d+/services(?:[/:]|$)");

    /** First path segments of the REST APIs that carry {@code projects/{project}} after a version. */
    static final Set<String> API_ROOTS = Set.of("_floci", "_floci-gcp", "storage", "upload", "download",
            "batch", "bigquery", "compute", "container", "dns", "run", "sql",
            "identitytoolkit.googleapis.com", "securetoken.googleapis.com", "emulator");

    private final ProjectRegistry projects;

    @Inject
    public ProjectNumberPathFilter(ProjectRegistry projects) {
        this.projects = projects;
    }

    @Override
    public void filter(ContainerRequestContext ctx) {
        URI original = ctx.getUriInfo().getRequestUri();
        String rewritten = canonicalPath(original.getRawPath(),
                number -> projects.find(number).map(ProjectRecord::getProjectId));
        if (rewritten == null) {
            return;
        }
        ctx.setRequestUri(URI.create(original.getScheme() + "://" + original.getRawAuthority() + rewritten
                + (original.getRawQuery() != null ? "?" + original.getRawQuery() : "")));
    }

    /**
     * The path with its project number replaced by the ID {@code idOf} gives, or null when the path
     * names no project by number after a known API root, or the number belongs to no known project.
     */
    static String canonicalPath(String rawPath, Function<String, Optional<String>> idOf) {
        if (rawPath == null || !startsWithApiRoot(rawPath) || SERVICE_USAGE.matcher(rawPath).find()) {
            return null;
        }
        Matcher m = PATH_NUMBER.matcher(rawPath);
        if (!m.find()) {
            return null;
        }
        return idOf.apply(m.group(2))
                .map(id -> m.group(1) + id + rawPath.substring(m.end(2)))
                .orElse(null);
    }

    private static boolean startsWithApiRoot(String rawPath) {
        int end = rawPath.indexOf('/', 1);
        String first = end < 0 ? rawPath.substring(1) : rawPath.substring(1, end);
        return VERSION.matcher(first).matches() || API_ROOTS.contains(first);
    }
}
