package io.floci.gcp.services.servicenetworking;

import io.floci.core.storage.StorageBackend;
import io.floci.core.storage.StorageFactory;
import io.floci.gcp.config.EmulatorConfig;
import io.floci.gcp.core.common.GcpException;
import io.floci.gcp.core.common.GcpExceptionMapper;
import io.floci.gcp.core.common.ProjectNumbers;
import io.floci.gcp.core.common.ProjectRecord;
import io.floci.gcp.core.common.ProjectRegistry;
import io.floci.gcp.core.common.ServiceDescriptor;
import io.floci.gcp.core.common.ServiceProtocol;
import io.floci.gcp.core.common.ServiceRegistry;
import io.floci.gcp.services.compute.ComputeServiceConnections;
import io.quarkus.runtime.StartupEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import tools.jackson.core.type.TypeReference;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Private services access: the connection between a consumer's network and Google's. A change answers with an
 * operation, and one Google accepts and then refuses carries its error there.
 */
@ApplicationScoped
public class ServiceNetworkingService {

    static final String API = "servicenetworking.googleapis.com";
    private static final Pattern NETWORK = Pattern.compile("projects/([^/]+)/global/networks/([^/]+)");
    private static final String TYPE = "type.googleapis.com/";

    private final ServiceRegistry serviceRegistry;
    private final EmulatorConfig config;
    private final ProjectRegistry projects;
    private final ComputeServiceConnections connections;
    private final StorageBackend<String, Map<String, Object>> operations;

    @Inject
    public ServiceNetworkingService(ServiceRegistry serviceRegistry, EmulatorConfig config, ProjectRegistry projects,
                                    ComputeServiceConnections connections, StorageFactory storageFactory) {
        this.serviceRegistry = serviceRegistry;
        this.config = config;
        this.projects = projects;
        this.connections = connections;
        this.operations = storageFactory.createGlobal("servicenetworking", "servicenetworking-operations.json",
                new TypeReference<Map<String, Map<String, Object>>>() {});
    }

    void onStart(@Observes StartupEvent ev) {
        serviceRegistry.register(ServiceDescriptor.builder("servicenetworking")
                .enabled(config.services().servicenetworking().enabled())
                .storageKey("servicenetworking")
                .protocol(ServiceProtocol.REST)
                .resourceClasses(ServiceNetworkingController.class, ServiceNetworkingOperationsController.class)
                .api(API, "Service Networking API")
                .build());
    }

    public Map<String, Object> list(String service, String networkName) {
        Network network = network(networkName, "ListConnections");
        requireService(service);
        return connections.ranges(network.project(), network.name())
                .<Map<String, Object>>map(ranges -> {
                    Map<String, Object> connection = connection(network, ranges);
                    connection.put("service", "services/" + API);
                    return Map.of("connections", List.of(connection));
                })
                .orElseGet(Map::of);
    }

    public Map<String, Object> create(String service, Map<String, Object> body) {
        Network network = network(text(body, "network"), "CreateConnection");
        requireService(service);
        List<String> ranges = ranges(body);
        return run("pssn.p24-", network, () -> {
            connections.connect(network.project(), network.name(), ranges);
            return connected(network, ranges);
        });
    }

    public Map<String, Object> patch(String service, Map<String, Object> body, boolean force) {
        Network network = network(text(body, "network"), "UpdateConnection");
        requireService(service);
        List<String> ranges = ranges(body);
        return run("pssn.p24-", network, () -> {
            connections.update(network.project(), network.name(), ranges, force);
            return connected(network, ranges);
        });
    }

    public Map<String, Object> delete(String service, Map<String, Object> body) {
        Network network = network(text(body, "consumerNetwork"), "DeleteConnection");
        requireService(service);
        if (!connections.delete(network.project(), network.name())) {
            throw GcpException.notFound("Producer tenant project not found for service: '" + API + "' consumer network '"
                            + network.resource() + "'.")
                    .withErrorInfo("SN_PRODUCER_TENANT_PROJECT_NOT_FOUND", API, Map.of("service", API, "network", network.resource()));
        }
        return run("dcf.p40-", network, () -> new LinkedHashMap<>(Map.of("@type", TYPE + "google.protobuf.Empty")));
    }

    public Map<String, Object> operation(String id) {
        return operations.get("operations/" + id)
                .orElseThrow(() -> GcpException.notFound("Could not find container for operation " + id.substring(id.indexOf('.') + 1) + ".")
                        .withErrorInfo("OPERATIONS_RESOURCE_NOT_FOUND", API, Map.of("operation", id.substring(id.indexOf('.') + 1))));
    }

    /** Runs a change and stores its finished operation. Like Google, the answer to the change is the bare name. */
    private Map<String, Object> run(String prefix, Network network, Supplier<Map<String, Object>> change) {
        String name = "operations/" + prefix + network.number() + "-" + UUID.randomUUID();
        Map<String, Object> operation = new LinkedHashMap<>();
        operation.put("name", name);
        operation.put("done", true);
        try {
            operation.put("response", change.get());
        } catch (ComputeServiceConnections.Refusal e) {
            Map<String, Object> error = new LinkedHashMap<>();
            error.put("code", e.getGrpcCode().value());
            error.put("message", e.getMessage());
            error.put("details", GcpExceptionMapper.details(e));
            operation.put("error", error);
        }
        operations.put(name, operation);
        return Map.of("name", name);
    }

    private static Map<String, Object> connected(Network network, List<String> ranges) {
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("@type", TYPE + "google.cloud.servicenetworking.v1.Connection");
        response.putAll(connection(network, ranges));
        return response;
    }

    private static Map<String, Object> connection(Network network, List<String> ranges) {
        Map<String, Object> connection = new LinkedHashMap<>();
        connection.put("network", network.resource());
        if (!ranges.isEmpty()) {
            connection.put("reservedPeeringRanges", ranges);
        }
        connection.put("peering", ComputeServiceConnections.PEERING);
        return connection;
    }

    /** A consumer network by project number, as Google names it in every answer, and the project ID it is stored under. */
    private record Network(String project, String number, String name) {
        private String resource() {
            return "projects/" + number + "/global/networks/" + name;
        }
    }

    private Network network(String value, String method) {
        if (value == null || value.isEmpty()) {
            throw GcpException.invalidArgument("Invalid resource field value in the request.")
                    .withErrorInfo("RESOURCE_PROJECT_INVALID", "googleapis.com",
                            Map.of("service", API, "method", "google.cloud.servicenetworking.v1.ServicePeeringManager." + method));
        }
        Matcher matcher = NETWORK.matcher(value);
        if (!matcher.matches()) {
            String project = value.startsWith("projects/") ? value.split("/", 3)[1] : value;
            throw GcpException.permissionDenied("Permission denied on resource project " + project + ".")
                    .withErrorInfo("CONSUMER_INVALID", "googleapis.com",
                            Map.of("service", API, "consumer", "projects/" + project, "containerInfo", project));
        }
        String project = projects.observe(matcher.group(1));
        String number = projects.find(project).map(ProjectRecord::getProjectNumber)
                .orElseGet(() -> ProjectRegistry.isNumber(project) ? project : ProjectNumbers.of(project));
        return new Network(project, number, matcher.group(2));
    }

    private static void requireService(String service) {
        if (!service.equals(API)) {
            throw GcpException.invalidArgument("Peering service \"" + service + "\" not found.")
                    .withErrorInfo("SN_PEERING_SERVICE_NOT_FOUND", API, Map.of("service", service));
        }
    }

    private static String text(Map<String, Object> body, String field) {
        Object value = body == null ? null : body.get(field);
        if (value != null && !(value instanceof String)) {
            throw GcpException.invalidArgument(field + " must be a string");
        }
        return (String) value;
    }

    private static List<String> ranges(Map<String, Object> body) {
        Object value = body.get("reservedPeeringRanges");
        if (value == null) {
            return List.of();
        }
        if (!(value instanceof List<?> list) || !list.stream().allMatch(String.class::isInstance)) {
            throw GcpException.invalidArgument("reservedPeeringRanges must be a list of strings");
        }
        return list.stream().map(String.class::cast).toList();
    }
}
