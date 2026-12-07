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
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Rewrites the {@code projects/{number}} segment of a REST path to the project ID when the number
 * belongs to a known project, before JAX-RS matching, so {@code projects/{number}/...} and
 * {@code projects/{id}/...} reach every handler, store key, Service Usage check and IAM check in one
 * form. It is the REST counterpart of {@link ProjectNumberGrpcInterceptor}. A number no known project
 * has is left as sent, and a project is never registered here.
 *
 * <p>Only the project right after the API prefix is read, as in {@link ProjectContextFilter}, and only
 * behind the prefixes floci serves project routes under: a served bare version ({@link #VERSIONS}), a
 * Floci internal route, one of {@link #PREFIXED_ROOTS} with its own version, or the two GCS JSON API
 * project routes ({@code /storage/v1/projects/{p}/hmacKeys}, {@code .../serviceAccount}). GCS XML
 * object routes ({@code /{bucket}/{object}}) take any path, so {@code /my-bucket/v1/projects/123/file}
 * names an object, not a project; each prefix read here is also claimed by a JSON API resource, which
 * JAX-RS selects over the XML route, so no XML object name is ever rewritten.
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

    /** Roots that carry {@code projects/{project}} after their own version, as their resources declare them. */
    static final List<String> PREFIXED_ROOTS = List.of("/bigquery/v2", "/upload/bigquery/v2", "/compute/v1",
            "/container/v1", "/dns/v1", "/run/v2", "/sql/v1beta4", "/emulator/v1",
            "/identitytoolkit.googleapis.com/v1", "/securetoken.googleapis.com/v1");

    /** Bare versions floci serves project routes under; none is a valid bucket name except v1beta1/v1beta4, both claimed by JSON routes. */
    static final List<String> VERSIONS = List.of("/v1", "/v2", "/v3", "/v1beta1", "/v1beta4");

    private static final Pattern PATH_PROJECT = Pattern.compile("^((?:/_floci(?:-gcp)?/[^/]+|"
            + VERSIONS.stream().map(Pattern::quote).collect(Collectors.joining("|")) + "|"
            + PREFIXED_ROOTS.stream().map(Pattern::quote).collect(Collectors.joining("|"))
            + ")/projects/)([^/:]+)(?=[/:]|$)");
    private static final Pattern STORAGE_PROJECT = Pattern.compile(
            "^(/storage/v1/projects/)([^/:]+)(?=/(?:hmacKeys|serviceAccount)(?:/|$))");
    private static final Pattern SERVICE_USAGE = Pattern.compile("^/v1(?:beta1)?/projects/[^/:]+/services(?:[/:]|$)");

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
     * names no project by number behind a project route prefix, or the number belongs to no known
     * project. The segment is decoded first, so {@code %31%32...} reads as the digits it encodes.
     */
    static String canonicalPath(String rawPath, Function<String, Optional<String>> idOf) {
        if (rawPath == null || SERVICE_USAGE.matcher(rawPath).find()) {
            return null;
        }
        Matcher m = PATH_PROJECT.matcher(rawPath);
        if (!m.find()) {
            m = STORAGE_PROJECT.matcher(rawPath);
            if (!m.find()) {
                return null;
            }
        }
        String project = decode(m.group(2));
        if (!ProjectRegistry.isNumber(project)) {
            return null;
        }
        String prefix = m.group(1);
        String rest = rawPath.substring(m.end(2));
        return idOf.apply(project).map(id -> prefix + id + rest).orElse(null);
    }

    private static String decode(String segment) {
        try {
            return URLDecoder.decode(segment.replace("+", "%2B"), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            return segment;
        }
    }
}
