package io.floci.gcp.services.pubsub;

import io.floci.gcp.core.common.GcpException;

import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * A schema name as a request gave it: {@code projects/{project}/schemas/{schema}}, with {@code @{revision}} after it
 * when the request names one revision.
 */
record SchemaName(String given, String schema, String revision) {

    private static final String PROJECTS = "projects";
    private static final String SCHEMAS = "schemas";
    private static final int SEGMENTS = 4;
    private static final char REVISION_MARK = '@';
    private static final String RESERVED_START = "goog";
    private static final Pattern ID = Pattern.compile("[A-Za-z][A-Za-z0-9\\-_.~+%]{2,254}");

    static SchemaName parse(String name) {
        String given = name == null ? "" : name;
        String[] segments = given.split("/", -1);
        if (segments.length != SEGMENTS || !segments[0].equals(PROJECTS) || segments[1].isEmpty()
                || !segments[2].equals(SCHEMAS)) {
            throw invalid(given);
        }
        String id = segments[3];
        String revision = null;
        int mark = id.indexOf(REVISION_MARK);
        if (mark >= 0) {
            revision = id.substring(mark + 1);
            id = id.substring(0, mark);
            if (revision.isEmpty()) {
                throw invalid(given);
            }
        }
        if (!ID.matcher(id).matches() || id.startsWith(RESERVED_START)) {
            throw invalid(given);
        }
        return new SchemaName(given, PROJECTS + "/" + segments[1] + "/" + SCHEMAS + "/" + id, revision);
    }

    /** Parses a name that must not name a revision, such as the name of a schema to create. */
    static SchemaName parseWithoutRevision(String name) {
        SchemaName parsed = parse(name);
        if (parsed.pinned()) {
            throw invalid(parsed.given());
        }
        return parsed;
    }

    /** Refuses a parent that is not {@code projects/{project}}, and returns the project. */
    static String projectOf(String parent, Supplier<GcpException> refusal) {
        String[] segments = parent == null ? new String[0] : parent.split("/", -1);
        if (segments.length != 2 || !segments[0].equals(PROJECTS) || segments[1].isEmpty()) {
            throw refusal.get();
        }
        return segments[1];
    }

    static String projectOf(String parent) {
        return projectOf(parent, () -> invalid(parent == null ? "" : parent));
    }

    static boolean namesRevision(String name) {
        return name != null && name.indexOf(REVISION_MARK) >= 0;
    }

    boolean pinned() {
        return revision != null;
    }

    String at(String revisionId) {
        return schema + REVISION_MARK + revisionId;
    }

    private static GcpException invalid(String name) {
        return GcpException.invalidArgument("Invalid resource name given (name=" + name + "). Refer to "
                + "https://cloud.google.com/pubsub/docs/pubsub-basics#resource_names for more information.");
    }
}
