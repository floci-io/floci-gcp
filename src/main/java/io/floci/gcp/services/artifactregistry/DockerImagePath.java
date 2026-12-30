package io.floci.gcp.services.artifactregistry;

import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * An image as Docker addresses it, {@code {location}-docker.pkg.dev/{project}/{repository}/{image}}.
 *
 * @param name the whole address
 * @param repository the resource name of the repository
 * @param image the image inside the repository, which can hold slashes
 */
record DockerImagePath(String name, String project, String repository, String image) {

    /** Possessive, since the matcher recurses for every repetition it can give back and a long name would overflow. */
    private static final String PART = "[a-z0-9]++(?:(?:[._]|__|-++)[a-z0-9]++)*+";
    /** A domain-scoped project ID such as {@code example.com:p1} is written with a slash, {@code example.com/p1}. */
    private static final Pattern NAME = Pattern.compile("(?<location>[a-z0-9-]+)-docker\\.pkg\\.dev/"
            + "(?:(?<domain>[a-z0-9-]++(?:\\.[a-z0-9-]++)++)/)?(?<project>[a-z0-9-]+)/(?<repository>" + PART + ")/"
            + "(?<image>" + PART + "(?:/" + PART + ")*+)");

    static Optional<DockerImagePath> parse(String name) {
        Matcher parts = NAME.matcher(name);
        if (!parts.matches()) {
            return Optional.empty();
        }
        String domain = parts.group("domain");
        String project = (domain == null ? "" : domain + ":") + parts.group("project");
        return Optional.of(new DockerImagePath(name, project, "projects/" + project + "/locations/"
                + parts.group("location") + "/repositories/" + parts.group("repository"), parts.group("image")));
    }
}
