package io.floci.gcp.services.pubsub;

import io.floci.gcp.core.common.JsonNodes;
import io.floci.gcp.core.common.RequestTarget;
import io.floci.gcp.core.common.ServiceUsageAdapter;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;

/** Two REST schema methods act on the schema that their body names, which can be in another project than the path. */
final class PubSubServiceUsageAdapter implements ServiceUsageAdapter {

    @Override
    public Optional<List<String>> restProjects(RestRequest request) {
        if (request.resourceClass() != PubSubSchemaRestController.class) {
            return Optional.empty();
        }
        if (request.path().endsWith(":commit")) {
            return projects(request, request.jsonBody().path("schema").path("name"));
        }
        if (request.path().endsWith("/schemas:validateMessage")) {
            return projects(request, request.jsonBody().path("name"));
        }
        return Optional.empty();
    }

    private static Optional<List<String>> projects(RestRequest request, JsonNode schemaName) {
        String project = request.pathParameter("project");
        String schemaProject = RequestTarget.projectOf(JsonNodes.text(schemaName, ""));
        return Optional.of(schemaProject == null ? List.of(project)
                : Stream.of(project, schemaProject).distinct().toList());
    }
}
