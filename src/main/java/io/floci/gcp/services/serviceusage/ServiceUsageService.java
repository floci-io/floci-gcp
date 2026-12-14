package io.floci.gcp.services.serviceusage;

import com.google.api.serviceusage.v1.BatchEnableServicesRequest;
import com.google.api.serviceusage.v1.BatchEnableServicesResponse;
import com.google.api.serviceusage.v1.BatchGetServicesResponse;
import com.google.api.serviceusage.v1.DisableServiceResponse;
import com.google.api.serviceusage.v1.EnableServiceResponse;
import com.google.api.serviceusage.v1.ListServicesResponse;
import com.google.api.serviceusage.v1.OperationMetadata;
import com.google.api.serviceusage.v1.Service;
import com.google.api.serviceusage.v1.ServiceConfig;
import com.google.api.serviceusage.v1.State;
import com.google.api.serviceusage.v1beta1.ServiceIdentity;
import com.google.longrunning.Operation;
import com.google.protobuf.Empty;
import io.floci.core.storage.StorageBackend;
import io.floci.core.storage.StorageFactory;
import io.floci.gcp.config.EmulatorConfig;
import io.floci.gcp.core.common.GcpException;
import io.floci.gcp.core.common.PageToken;
import io.floci.gcp.core.common.ProjectNumbers;
import io.floci.gcp.core.common.ProjectRecord;
import io.floci.gcp.core.common.ProjectRegistry;
import io.floci.gcp.core.common.ProtoJson;
import io.floci.gcp.core.common.ServiceDescriptor;
import io.floci.gcp.core.common.ServiceProtocol;
import io.floci.gcp.core.common.ServiceRegistry;
import io.floci.gcp.core.common.ServiceStateProvider;
import io.floci.gcp.services.operations.LongRunningOperationsService;
import io.quarkus.runtime.StartupEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.type.TypeReference;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

@ApplicationScoped
public class ServiceUsageService implements ServiceStateProvider {

    private static final Logger LOG = Logger.getLogger(ServiceUsageService.class);

    private static final int DEFAULT_PAGE_SIZE = 50;
    private static final int MAX_PAGE_SIZE = 200;
    private static final int MAX_BATCH_ENABLE = 20;
    private static final int MAX_BATCH_GET = 30;

    private static final String GOOGLEAPIS_SUFFIX = ".googleapis.com";
    private static final BigInteger UNIQUE_ID_BASE = new BigInteger("100000000000000000000");
    private static final BigInteger UNIQUE_ID_RANGE = new BigInteger("900000000000000000000");

    /**
     * Service agents whose domain is not {@code gcp-sa-<service>.iam.gserviceaccount.com}, from
     * https://cloud.google.com/iam/docs/service-agents.
     */
    private static final Map<String, String> SERVICE_AGENT_DOMAINS = Map.of(
            "compute.googleapis.com", "compute-system.iam.gserviceaccount.com",
            "container.googleapis.com", "container-engine-robot.iam.gserviceaccount.com",
            "storage.googleapis.com", "gs-project-accounts.iam.gserviceaccount.com",
            "run.googleapis.com", "serverless-robot-prod.iam.gserviceaccount.com",
            "cloudfunctions.googleapis.com", "gcf-admin-robot.iam.gserviceaccount.com",
            "sqladmin.googleapis.com", "gcp-sa-cloud-sql.iam.gserviceaccount.com");

    private final StorageBackend<String, String> stateStore;
    private final LongRunningOperationsService operations;
    private final ServiceRegistry serviceRegistry;
    private final ProjectRegistry projectRegistry;
    private final EmulatorConfig config;
    private final Set<String> defaultEnabled;

    @Inject
    public ServiceUsageService(StorageFactory storageFactory,
                               LongRunningOperationsService operations,
                               ServiceRegistry serviceRegistry,
                               ProjectRegistry projectRegistry,
                               EmulatorConfig config) {
        this.stateStore = storageFactory.createGlobal("serviceusage", "serviceusage.json",
                new TypeReference<Map<String, String>>() {});
        this.operations = operations;
        this.serviceRegistry = serviceRegistry;
        this.projectRegistry = projectRegistry;
        this.config = config;
        EmulatorConfig.ServiceUsageServiceConfig serviceUsage = config.services().serviceusage();
        this.defaultEnabled = serviceUsage.enforcementEnabled() ? Set.copyOf(serviceUsage.defaultEnabled()) : Set.of();
    }

    ServiceUsageService(StorageBackend<String, String> stateStore,
                        LongRunningOperationsService operations,
                        EmulatorConfig config) {
        this(stateStore, operations, config, Set.of(), null);
    }

    ServiceUsageService(StorageBackend<String, String> stateStore,
                        LongRunningOperationsService operations,
                        EmulatorConfig config,
                        Set<String> defaultEnabled,
                        ProjectRegistry projectRegistry) {
        this.stateStore = stateStore;
        this.operations = operations;
        this.serviceRegistry = null;
        this.projectRegistry = projectRegistry;
        this.config = config;
        this.defaultEnabled = Set.copyOf(defaultEnabled);
    }

    void onStart(@Observes StartupEvent ev) {
        serviceRegistry.register(ServiceDescriptor.builder("serviceusage")
                .enabled(config.services().serviceusage().enabled())
                .storageKey("serviceusage")
                .protocol(ServiceProtocol.REST)
                .resourceClasses(ServiceUsageController.class, ServiceUsageOperationsController.class,
                        ServiceUsageBetaController.class, ServiceUsageBetaOperationsController.class)
                .api("serviceusage.googleapis.com", "Service Usage API")
                .build());
    }

    @Override
    public boolean isServiceEnabled(String project, String apiName) {
        return readState(project, apiName) == State.ENABLED;
    }

    public Operation enable(String project, String serviceId) {
        Service service = enableState(project, serviceId);
        return done(EnableServiceResponse.newBuilder().setService(service).build(), service.getName());
    }

    public Operation disable(String project, String serviceId) {
        Service service = disableState(project, serviceId);
        return done(DisableServiceResponse.newBuilder().setService(service).build(), service.getName());
    }

    // The v1beta1 messages share simple names with the v1 ones imported above, so they are qualified.
    /** v1beta1 {@code services.enable}: the same state change, with an {@code Empty} response. */
    public Operation enableBeta(String project, String serviceId) {
        Service service = enableState(project, serviceId);
        return doneBeta(service.getName());
    }

    /** v1beta1 {@code services.disable}: the same state change, with an {@code Empty} response. */
    public Operation disableBeta(String project, String serviceId) {
        Service service = disableState(project, serviceId);
        return doneBeta(service.getName());
    }

    private Service enableState(String project, String serviceId) {
        requireProject(project);
        requireServiceId(serviceId);
        Service service = writeState(project, serviceId, State.ENABLED);
        LOG.infof("enable service name=%s", service.getName());
        return service;
    }

    private Service disableState(String project, String serviceId) {
        requireProject(project);
        requireServiceId(serviceId);
        String name = serviceName(project, serviceId);
        if (readState(project, serviceId) != State.ENABLED) {
            throw GcpException.failedPrecondition(
                    "Service " + serviceId + " is not enabled for consumer projects/" + project + ".");
        }
        Service service = writeState(project, serviceId, State.DISABLED);
        LOG.infof("disable service name=%s", name);
        return service;
    }

    public Service get(String project, String serviceId) {
        requireProject(project);
        requireServiceId(serviceId);
        return buildService(project, serviceId, readState(project, serviceId));
    }

    public com.google.api.serviceusage.v1beta1.Service getBeta(String project, String serviceId) {
        return toBeta(get(project, serviceId));
    }

    public com.google.api.serviceusage.v1beta1.ListServicesResponse listBeta(String project, int pageSize,
                                                                             String pageToken, String filter) {
        ListServicesResponse page = list(project, pageSize, pageToken, filter);
        return com.google.api.serviceusage.v1beta1.ListServicesResponse.newBuilder()
                .addAllServices(page.getServicesList().stream().map(ServiceUsageService::toBeta).toList())
                .setNextPageToken(page.getNextPageToken())
                .build();
    }

    public ListServicesResponse list(String project, int pageSize, String pageToken, String filter) {
        requireProject(project);
        State wanted = parseFilter(filter);
        if (pageSize > MAX_PAGE_SIZE) {
            throw GcpException.invalidArgument("Requested page size cannot exceed " + MAX_PAGE_SIZE + ".");
        }
        int effectivePageSize = pageSize <= 0 ? DEFAULT_PAGE_SIZE : pageSize;
        List<String> prefixes = stateKeys(project, "");
        List<Service> services = Stream.concat(
                        stateStore.keys().stream().flatMap(k -> prefixes.stream()
                                .filter(k::startsWith).map(prefix -> k.substring(prefix.length()))),
                        defaultEnabled.stream())
                .distinct()
                .map(serviceId -> buildService(project, serviceId, readState(project, serviceId)))
                .filter(s -> wanted == null || s.getState() == wanted)
                .sorted(Comparator.comparing(Service::getName))
                .toList();
        PageToken.Page<Service> page = PageToken.paginate(services, effectivePageSize, pageToken);
        ListServicesResponse.Builder response = ListServicesResponse.newBuilder()
                .addAllServices(page.items());
        if (page.nextPageToken() != null) {
            response.setNextPageToken(page.nextPageToken());
        }
        return response.build();
    }

    public Operation batchEnable(String project, String body) {
        BatchEnableServicesRequest request = ProtoJson.merge(body, BatchEnableServicesRequest.newBuilder()).build();
        List<Service> services = batchEnableState(project, request.getServiceIdsList());
        BatchEnableServicesResponse response = BatchEnableServicesResponse.newBuilder()
                .addAllServices(services)
                .build();
        return done(response, services.stream().map(Service::getName).toArray(String[]::new));
    }

    /** v1beta1 {@code services.batchEnable}: the same state change, with an {@code Empty} response. */
    public Operation batchEnableBeta(String project, String body) {
        com.google.api.serviceusage.v1beta1.BatchEnableServicesRequest request = ProtoJson.merge(body,
                com.google.api.serviceusage.v1beta1.BatchEnableServicesRequest.newBuilder()).build();
        List<Service> services = batchEnableState(project, request.getServiceIdsList());
        return doneBeta(services.stream().map(Service::getName).toArray(String[]::new));
    }

    private List<Service> batchEnableState(String project, List<String> serviceIds) {
        requireProject(project);
        if (serviceIds.isEmpty()) {
            throw GcpException.invalidArgument("service_ids must not be empty.");
        }
        if (serviceIds.size() > MAX_BATCH_ENABLE) {
            throw GcpException.invalidArgument(
                    "A single request can enable a maximum of " + MAX_BATCH_ENABLE + " services at a time.");
        }
        serviceIds.forEach(ServiceUsageService::requireServiceId);
        List<Service> services = new ArrayList<>();
        for (String serviceId : serviceIds) {
            services.add(writeState(project, serviceId, State.ENABLED));
        }
        LOG.infof("batch enable services parent=projects/%s count=%d", project, services.size());
        return services;
    }

    public BatchGetServicesResponse batchGet(String project, List<String> names) {
        requireProject(project);
        if (names == null || names.isEmpty()) {
            throw GcpException.invalidArgument("names must not be empty.");
        }
        if (names.size() > MAX_BATCH_GET) {
            throw GcpException.invalidArgument(
                    "A single request can get a maximum of " + MAX_BATCH_GET + " services at a time.");
        }
        String prefix = "projects/" + project + "/services/";
        BatchGetServicesResponse.Builder response = BatchGetServicesResponse.newBuilder();
        for (String name : names) {
            if (!name.startsWith(prefix)) {
                throw GcpException.invalidArgument(
                        "Service name " + name + " does not match parent projects/" + project + ".");
            }
            String serviceId = name.substring(prefix.length());
            response.addServices(buildService(project, serviceId, readState(project, serviceId)));
        }
        return response.build();
    }

    /**
     * The service agent of {@code serviceId} in the project, as v1beta1
     * {@code services.generateServiceIdentity} returns it: an already-completed operation whose
     * response is the agent's email and a unique ID that stays the same on every call.
     */
    public Operation generateServiceIdentity(String project, String serviceId) {
        String projectNumber = requireProjectNumber(project);
        requireServiceId(serviceId);
        String email = "service-" + projectNumber + "@" + serviceAgentDomain(serviceId);
        ServiceIdentity identity = ServiceIdentity.newBuilder()
                .setEmail(email)
                .setUniqueId(uniqueId(email))
                .build();
        LOG.infof("generate service identity service=%s email=%s", serviceName(project, serviceId), email);
        return operations.done("", identity, Empty.getDefaultInstance());
    }

    /**
     * Fails the way GCP does for a project the caller cannot see: an unknown project number, or
     * any unknown project in strict mode. Without a registry (unit tests) every project exists.
     */
    private void requireProject(String project) {
        if (projectRegistry != null) {
            registeredProject(project);
        }
    }

    /** {@link #requireProject}, returning the project's number. */
    private String requireProjectNumber(String project) {
        if (projectRegistry != null) {
            return registeredProject(project).getProjectNumber();
        }
        return ProjectRegistry.isNumber(project) ? project : ProjectNumbers.of(project);
    }

    /**
     * Service Usage names the project in its denial, which the Terraform provider's project probe
     * compares verbatim: {@code Error 403: Project '00000000000' not found or permission denied., forbidden}.
     */
    private ProjectRecord registeredProject(String project) {
        try {
            return projectRegistry.require(project);
        } catch (GcpException e) {
            if (e.getHttpStatus() != 403) {
                throw e;
            }
            throw GcpException.permissionDenied("Project '" + project + "' not found or permission denied.");
        }
    }

    private static String serviceAgentDomain(String serviceId) {
        String known = SERVICE_AGENT_DOMAINS.get(serviceId);
        if (known != null) {
            return known;
        }
        String shortName = serviceId.endsWith(GOOGLEAPIS_SUFFIX)
                ? serviceId.substring(0, serviceId.length() - GOOGLEAPIS_SUFFIX.length())
                : serviceId;
        return "gcp-sa-" + shortName + ".iam.gserviceaccount.com";
    }

    /** A 21-digit ID derived from the email, so the same agent always has the same ID. */
    private static String uniqueId(String email) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(email.getBytes(StandardCharsets.UTF_8));
            return UNIQUE_ID_BASE.add(new BigInteger(1, digest).mod(UNIQUE_ID_RANGE)).toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 not available", e);
        }
    }

    private Operation doneBeta(String... resourceNames) {
        com.google.api.serviceusage.v1beta1.OperationMetadata metadata =
                com.google.api.serviceusage.v1beta1.OperationMetadata.newBuilder()
                        .addAllResourceNames(List.of(resourceNames))
                        .build();
        return operations.done("", Empty.getDefaultInstance(), metadata);
    }

    private static com.google.api.serviceusage.v1beta1.Service toBeta(Service service) {
        return com.google.api.serviceusage.v1beta1.Service.newBuilder()
                .setName(service.getName())
                .setParent(service.getParent())
                .setConfig(com.google.api.serviceusage.v1beta1.ServiceConfig.newBuilder()
                        .setName(service.getConfig().getName()))
                .setStateValue(service.getStateValue())
                .build();
    }

    private Operation done(com.google.protobuf.Message response, String... resourceNames) {
        OperationMetadata metadata = OperationMetadata.newBuilder()
                .addAllResourceNames(List.of(resourceNames))
                .build();
        return operations.done("", response, metadata);
    }

    private Service writeState(String project, String serviceId, State state) {
        stateStore.put(stateKeys(project, serviceId).getFirst(), state.name());
        return buildService(project, serviceId, state);
    }

    private State readState(String project, String serviceId) {
        return stateKeys(project, serviceId).stream()
                .flatMap(key -> stateStore.get(key).stream())
                .findFirst()
                .map(State::valueOf)
                .orElseGet(() -> defaultEnabled.contains(serviceId) ? State.ENABLED : State.DISABLED);
    }

    /**
     * Where a project's state lives, newest first. State is written under the project ID, so a
     * registered project's number reads and writes the same record; the number key is still read
     * because releases before the project registry stored state under the project as given.
     */
    private List<String> stateKeys(String project, String serviceId) {
        if (projectRegistry == null) {
            return List.of(serviceName(project, serviceId));
        }
        String projectId = ProjectRegistry.isNumber(project)
                ? projectRegistry.find(project).map(ProjectRecord::getProjectId).orElse(project)
                : project;
        if (ProjectRegistry.isNumber(projectId)) {
            return List.of(serviceName(projectId, serviceId));
        }
        return List.of(serviceName(projectId, serviceId), serviceName(ProjectNumbers.of(projectId), serviceId));
    }

    private Service buildService(String project, String serviceId, State state) {
        return Service.newBuilder()
                .setName(serviceName(project, serviceId))
                .setParent("projects/" + project)
                .setConfig(ServiceConfig.newBuilder().setName(serviceId))
                .setState(state)
                .build();
    }

    private static State parseFilter(String filter) {
        if (filter == null || filter.isBlank()) {
            return null;
        }
        return switch (filter) {
            case "state:ENABLED" -> State.ENABLED;
            case "state:DISABLED" -> State.DISABLED;
            default -> throw GcpException.invalidArgument(
                    "Invalid filter " + filter + ". The allowed filter strings are state:ENABLED and state:DISABLED.");
        };
    }

    private static void requireServiceId(String serviceId) {
        if (serviceId == null || serviceId.isBlank()) {
            throw GcpException.invalidArgument("Service name is required.");
        }
    }

    private static String serviceName(String project, String serviceId) {
        return "projects/" + project + "/services/" + serviceId;
    }
}
