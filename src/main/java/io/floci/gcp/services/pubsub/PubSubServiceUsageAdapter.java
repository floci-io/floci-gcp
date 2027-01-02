package io.floci.gcp.services.pubsub;

import io.floci.gcp.core.common.JsonNodes;
import io.floci.gcp.core.common.RequestTarget;
import io.floci.gcp.core.common.ServiceUsageAdapter;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;

/** Some REST methods act on a resource that their body names, which can be in another project than the path. */
final class PubSubServiceUsageAdapter implements ServiceUsageAdapter {

    private static final Set<String> CREATE_OR_UPDATE = Set.of("PUT", "PATCH");

    @Override
    public Optional<List<String>> restProjects(RestRequest request) {
        if (request.resourceClass() == PubSubSchemaRestController.class) {
            return schemaProjects(request);
        }
        if (request.resourceClass() != PubSubRestController.class || !readsNames(request)) {
            return Optional.empty();
        }
        if (request.pathParameter("topic") != null) {
            JsonNode body = request.jsonBody();
            return projects(request, Stream.concat(schemas(body), schemas(body.path("topic"))));
        }
        if (request.pathParameter("subscription") != null) {
            JsonNode body = request.jsonBody();
            JsonNode updated = body.path("subscription");
            return projects(request, Stream.of(
                    Stream.of(body.path("topic"), updated.path("topic"), body.path("snapshot")),
                    deadLetterTopics(body), deadLetterTopics(updated)).flatMap(names -> names));
        }
        if (request.pathParameter("snapshot") != null) {
            JsonNode body = request.jsonBody();
            return projects(request, Stream.of(body.path("subscription"), body.path("snapshot").path("topic")));
        }
        return Optional.empty();
    }

    // Create, update and seek. The others do not have these fields, and the body of a publish can be large.
    private static boolean readsNames(RestRequest request) {
        return CREATE_OR_UPDATE.contains(request.method()) || request.path().endsWith(":seek");
    }

    private static Optional<List<String>> schemaProjects(RestRequest request) {
        if (request.path().endsWith(":commit")) {
            return projects(request, Stream.of(request.jsonBody().path("schema").path("name")));
        }
        if (request.path().endsWith("/schemas:validateMessage")) {
            return projects(request, Stream.of(request.jsonBody().path("name")));
        }
        return Optional.empty();
    }

    // REST reads a field by its JSON name and by its proto name.
    private static Stream<JsonNode> schemas(JsonNode topic) {
        return Stream.of("schemaSettings", "schema_settings").map(settings -> topic.path(settings).path("schema"));
    }

    private static Stream<JsonNode> deadLetterTopics(JsonNode subscription) {
        return Stream.of("deadLetterPolicy", "dead_letter_policy").map(subscription::path)
                .flatMap(policy -> Stream.of("deadLetterTopic", "dead_letter_topic").map(policy::path));
    }

    private static Optional<List<String>> projects(RestRequest request, Stream<JsonNode> names) {
        Stream<String> named = names.map(name -> RequestTarget.projectOf(JsonNodes.text(name, "")))
                .filter(Objects::nonNull);
        return Optional.of(Stream.concat(Stream.of(request.pathParameter("project")), named).distinct().toList());
    }
}
