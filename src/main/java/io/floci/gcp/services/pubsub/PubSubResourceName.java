package io.floci.gcp.services.pubsub;

import io.floci.gcp.core.common.GcpException;

import java.util.regex.Pattern;

/** The names that Pub/Sub accepts for topics, subscriptions, snapshots and schemas. */
enum PubSubResourceName {

    TOPIC("topics"),
    SUBSCRIPTION("subscriptions"),
    SNAPSHOT("snapshots"),
    SCHEMA("schemas");

    private static final String ID = "(?!(?i:goog))[A-Za-z][A-Za-z0-9\\-_.~+%]{2,254}";

    private final Pattern pattern;

    PubSubResourceName(String collection) {
        pattern = Pattern.compile("projects/[^/\\s]+/" + collection + "/" + ID);
    }

    boolean matches(String name) {
        return name != null && pattern.matcher(name).matches();
    }

    void requireValid(String name) {
        requireValid(name, "name");
    }

    void requireValid(String name, String field) {
        if (!matches(name)) {
            throw GcpException.invalidArgument("Invalid resource name given (" + field + "="
                    + (name == null ? "" : name) + "). Refer to"
                    + " https://cloud.google.com/pubsub/docs/pubsub-basics#resource_names for more information.");
        }
    }

    static GcpException notFound(String name) {
        return GcpException.notFound("Resource not found (resource=" + idOf(name) + ").");
    }

    static GcpException alreadyExists(String name) {
        return GcpException.alreadyExists("Resource already exists in the project (resource=" + idOf(name) + ").");
    }

    private static String idOf(String name) {
        return name.substring(name.lastIndexOf('/') + 1);
    }
}
