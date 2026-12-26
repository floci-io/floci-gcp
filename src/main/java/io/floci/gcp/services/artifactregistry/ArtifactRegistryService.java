package io.floci.gcp.services.artifactregistry;

import com.google.devtools.artifactregistry.v1.ListRepositoriesResponse;
import com.google.devtools.artifactregistry.v1.OperationMetadata;
import com.google.devtools.artifactregistry.v1.Repository;
import com.google.devtools.artifactregistry.v1.Repository.VulnerabilityScanningConfig.EnablementState;
import com.google.iam.v1.Policy;
import com.google.iam.v1.SetIamPolicyRequest;
import com.google.iam.v1.TestIamPermissionsResponse;
import com.google.longrunning.Operation;
import com.google.protobuf.Empty;
import com.google.protobuf.Message;
import com.google.protobuf.Timestamp;
import io.floci.core.storage.StorageBackend;
import io.floci.core.storage.StorageFactory;
import io.floci.gcp.config.EmulatorConfig;
import io.floci.gcp.core.common.GcpException;
import io.floci.gcp.core.common.GcpResourceNames;
import io.floci.gcp.core.common.LocationCatalog;
import io.floci.gcp.core.common.PageToken;
import io.floci.gcp.core.common.ProtoFieldMasks;
import io.floci.gcp.core.common.ProtoJson;
import io.floci.gcp.core.common.ServiceDescriptor;
import io.floci.gcp.core.common.ServiceProtocol;
import io.floci.gcp.core.common.ServiceRegistry;
import io.floci.gcp.services.iam.IamPolicyCodec;
import io.floci.gcp.services.iam.IamService;
import io.floci.gcp.services.operations.LongRunningOperationsService;
import io.quarkus.runtime.StartupEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.type.TypeReference;

import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Artifact Registry API v1 ({@code artifactregistry.googleapis.com}): Docker-format standard repositories. Control
 * plane only: no registry serves images, so every operation is already done when it is returned.
 *
 * <p>Invariant: an IAM policy exists only for an existing repository. Every repository mutation runs under this
 * object's monitor. A policy write checks the repository under IAM's lock for that policy, which a repository
 * delete also holds; delete takes the monitor first, and nothing takes the monitor under a policy lock.
 */
@ApplicationScoped
public class ArtifactRegistryService {

    private static final Logger LOG = Logger.getLogger(ArtifactRegistryService.class);

    /** The characters are gcloud's rule. The limit of 63 is AIP-122's: Artifact Registry documents none. */
    private static final Pattern REPOSITORY_ID = Pattern.compile("[a-z]([a-z0-9-]{0,61}[a-z0-9])?");
    /** The repositories that host gcr.io names, each allowed in one multi-region only. */
    private static final Map<String, String> GCR_REPOSITORY_LOCATIONS = Map.of(
            "gcr.io", "us", "us.gcr.io", "us", "eu.gcr.io", "europe", "asia.gcr.io", "asia");
    private static final Pattern LABEL_KEY = Pattern.compile("[\\p{Ll}\\p{Lo}][\\p{Ll}\\p{Lo}\\p{N}_-]{0,62}");
    private static final Pattern LABEL_VALUE = Pattern.compile("[\\p{Ll}\\p{Lo}\\p{N}_-]{0,63}");
    private static final Pattern NAME_FILTER =
            Pattern.compile("\\s*name\\s*=\\s*\"([^\"]*)\"\\s*", Pattern.CASE_INSENSITIVE);

    private static final int MAX_LABELS = 64;
    private static final int MAX_CLEANUP_POLICIES = 10;
    private static final int MAX_CLEANUP_POLICY_ID_LENGTH = 127;
    private static final int MAX_PAGE_SIZE = 1000;

    private final StorageBackend<String, String> repositories;
    private final LongRunningOperationsService operations;
    private final IamService iamService;
    private final LocationCatalog locations;
    private final ServiceRegistry serviceRegistry;
    private final EmulatorConfig config;

    @Inject
    public ArtifactRegistryService(StorageFactory storageFactory, LongRunningOperationsService operations,
                                   IamService iamService, LocationCatalog locations,
                                   ServiceRegistry serviceRegistry, EmulatorConfig config) {
        this(storageFactory.createGlobal("artifactregistry", "artifactregistry-repositories.json",
                        new TypeReference<Map<String, String>>() {}),
                operations, iamService, locations, serviceRegistry, config);
    }

    ArtifactRegistryService(StorageBackend<String, String> repositories, LongRunningOperationsService operations,
                            IamService iamService, LocationCatalog locations,
                            ServiceRegistry serviceRegistry, EmulatorConfig config) {
        this.repositories = repositories;
        this.operations = operations;
        this.iamService = iamService;
        this.locations = locations;
        this.serviceRegistry = serviceRegistry;
        this.config = config;
    }

    void onStart(@Observes StartupEvent ev) {
        serviceRegistry.register(ServiceDescriptor.builder("artifactregistry")
                .enabled(config.services().artifactregistry().enabled())
                .storageKey("artifactregistry")
                .protocol(ServiceProtocol.REST)
                .resourceClasses(ArtifactRegistryController.class)
                .api("artifactregistry.googleapis.com", "Artifact Registry API")
                .build());
        registerPolicyResolver();
    }

    void registerPolicyResolver() {
        iamService.registerPolicyResourceResolver("projects/*/locations/*/repositories/*", this::requireRepository);
    }

    // ── Repositories ──────────────────────────────────────────────────────────

    public synchronized Operation createRepository(String project, String location, String repositoryId, String body) {
        locations.requireLocation(location, LocationCatalog.Kind.REGION, LocationCatalog.Kind.KMS_MULTI_REGION);
        requireRepositoryId(repositoryId, location);
        Repository.Builder repository = ProtoJson.merge(body, Repository.newBuilder());
        requireSupported(repository);
        String name = "projects/" + project + "/locations/" + location + "/repositories/" + repositoryId;
        if (repositories.get(name).isPresent()) {
            throw GcpException.alreadyExists("Repository already exists: " + name);
        }
        Repository saved = save(repository, name, now());
        // The live API leaves the times and the registry URI out of the operation's response.
        return done(name, "create", saved.toBuilder().clearCreateTime().clearUpdateTime().build());
    }

    public Repository getRepository(String name) {
        return withRegistryUri(requireRepository(name));
    }

    public ListRepositoriesResponse listRepositories(String project, String location, int pageSize, String pageToken,
                                                     String filter, String orderBy) {
        locations.requireLocation(location, LocationCatalog.Kind.REGION, LocationCatalog.Kind.KMS_MULTI_REGION);
        require(orderBy == null || orderBy.isBlank() || orderBy.strip().equals("name"),
                "Invalid order_by, only name is supported: " + orderBy);
        String prefix = "projects/" + project + "/locations/" + location + "/repositories/";
        Predicate<String> matches = nameFilter(filter);
        List<Repository> all = repositories.scan(key -> key.startsWith(prefix) && matches.test(key)).stream()
                .map(ArtifactRegistryService::parse)
                .map(ArtifactRegistryService::withRegistryUri)
                .sorted(Comparator.comparing(Repository::getName))
                .toList();
        PageToken.Page<Repository> page = PageToken.paginate(all,
                pageSize <= 0 ? MAX_PAGE_SIZE : Math.min(pageSize, MAX_PAGE_SIZE), pageToken);
        ListRepositoriesResponse.Builder response =
                ListRepositoriesResponse.newBuilder().addAllRepositories(page.items());
        if (page.nextPageToken() != null) {
            response.setNextPageToken(page.nextPageToken());
        }
        return response.build();
    }

    /** Returns the repository itself, not an operation, and like the live API without its registry URI. */
    public synchronized Repository updateRepository(String name, String body, String updateMask) {
        Repository existing = requireRepository(name);
        Repository.Builder repository = existing.toBuilder();
        ProtoFieldMasks.merge(ProtoJson.merge(body, Repository.newBuilder()).build(), updateMask, repository);
        requireFixed(repository.getFormat() == Repository.Format.FORMAT_UNSPECIFIED
                || repository.getFormat() == existing.getFormat(), "format");
        requireFixed(repository.getMode() == Repository.Mode.MODE_UNSPECIFIED
                || repository.getMode() == existing.getMode(), "mode");
        requireFixed(repository.getKmsKeyName().isEmpty()
                || repository.getKmsKeyName().equals(existing.getKmsKeyName()), "kms_key_name");
        repository.setFormat(existing.getFormat())
                .setMode(existing.getMode())
                .setKmsKeyName(existing.getKmsKeyName());
        LOG.infof("update %s", name);
        return save(repository, name, existing.getCreateTime());
    }

    public synchronized Operation deleteRepository(String name) {
        requireRepository(name);
        iamService.deleteResourceAndPolicy(name, () -> repositories.delete(name));
        return done(name, "delete", Empty.getDefaultInstance());
    }

    // ── IAM policies ──────────────────────────────────────────────────────────

    public Policy getIamPolicy(String name) {
        return IamPolicyCodec.toProtoPolicy(iamService.getPolicy(name));
    }

    public Policy setIamPolicy(String name, SetIamPolicyRequest request) {
        return IamPolicyCodec.toProtoPolicy(iamService.setPolicy(name,
                IamPolicyCodec.toStoredPolicy(request.getPolicy()), request.getUpdateMask().getPathsList()));
    }

    public TestIamPermissionsResponse testIamPermissions(String name, List<String> permissions) {
        return TestIamPermissionsResponse.newBuilder()
                .addAllPermissions(iamService.testPermissions(name, permissions))
                .build();
    }

    // ── Validation ────────────────────────────────────────────────────────────

    private static void requireRepositoryId(String repositoryId, String location) {
        String gcrLocation = repositoryId == null ? null : GCR_REPOSITORY_LOCATIONS.get(repositoryId);
        if (gcrLocation != null) {
            require(gcrLocation.equals(location),
                    "Repository " + repositoryId + " can only be created in the " + gcrLocation + " multi-region");
            return;
        }
        require(repositoryId != null && REPOSITORY_ID.matcher(repositoryId).matches(),
                "Invalid repository_id: " + repositoryId);
    }

    /** Sets the default mode, and refuses the formats and modes that floci-gcp does not serve. */
    private static void requireSupported(Repository.Builder repository) {
        require(repository.getFormat() != Repository.Format.FORMAT_UNSPECIFIED
                && repository.getFormat() != Repository.Format.UNRECOGNIZED, "repository.format is missing or unknown");
        if (repository.getFormat() != Repository.Format.DOCKER) {
            throw GcpException.unimplemented(
                    "Only DOCKER repositories are supported, not " + repository.getFormat());
        }
        if (repository.getMode() == Repository.Mode.MODE_UNSPECIFIED) {
            require(!repository.getDisallowUnspecifiedMode(), "repository.mode is required");
            repository.setMode(Repository.Mode.STANDARD_REPOSITORY);
        }
        if (repository.getMode() != Repository.Mode.STANDARD_REPOSITORY) {
            throw GcpException.unimplemented(
                    "Only STANDARD_REPOSITORY repositories are supported, not " + repository.getMode());
        }
    }

    private static void validate(Repository.Builder repository) {
        require(!repository.hasRemoteRepositoryConfig() && !repository.hasVirtualRepositoryConfig(),
                "A standard repository cannot have a remote_repository_config or a virtual_repository_config");
        require(!repository.hasMavenConfig(), "A DOCKER repository cannot have a maven_config");
        require(repository.getLabelsCount() <= MAX_LABELS, "A repository can have at most " + MAX_LABELS + " labels");
        repository.getLabelsMap().forEach((key, value) ->
                require(LABEL_KEY.matcher(key).matches() && LABEL_VALUE.matcher(value).matches(),
                        "Invalid label: " + key + "=" + value));
        require(repository.getCleanupPoliciesCount() <= MAX_CLEANUP_POLICIES,
                "A repository can have at most " + MAX_CLEANUP_POLICIES + " cleanup policies");
        repository.getCleanupPoliciesMap().keySet().forEach(id ->
                require(id.length() <= MAX_CLEANUP_POLICY_ID_LENGTH,
                        "Cleanup policy IDs must be under 128 characters: " + id));
    }

    private static void requireFixed(boolean unchanged, String field) {
        require(unchanged, "repository." + field + " cannot be changed");
    }

    private static void require(boolean valid, String message) {
        if (!valid) {
            throw GcpException.invalidArgument(message);
        }
    }

    /** The one documented filter, {@code name="..."}, case insensitive and with {@code *} for any characters. */
    private static Predicate<String> nameFilter(String filter) {
        if (filter == null || filter.isBlank()) {
            return name -> true;
        }
        Matcher expression = NAME_FILTER.matcher(filter);
        require(expression.matches(), "Invalid filter, only name=\"...\" is supported: " + filter);
        Pattern pattern = Pattern.compile(
                Pattern.quote(expression.group(1)).replaceAll("\\*+", "\\\\E.*\\\\Q"), Pattern.CASE_INSENSITIVE);
        return name -> pattern.matcher(name).matches();
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    /** Stores a repository with its output-only fields set, whatever the request sent for them. */
    private Repository save(Repository.Builder repository, String name, Timestamp createTime) {
        validate(repository);
        // Nothing is scanned, which the live API reports this way for a project without the scanning API.
        repository.getVulnerabilityScanningConfigBuilder()
                .setLastEnableTime(createTime)
                .setEnablementState(EnablementState.SCANNING_DISABLED)
                .setEnablementStateReason("API containerscanning.googleapis.com is not enabled.");
        Repository saved = repository.setName(name)
                .setCreateTime(createTime)
                .setUpdateTime(now())
                .setSatisfiesPzi(true)
                .clearSatisfiesPzs()
                .clearSizeBytes()
                .clearRegistryUri()
                .build();
        repositories.put(name, ProtoJson.print(saved));
        return saved;
    }

    private Operation done(String name, String verb, Message response) {
        LOG.infof("%s %s", verb, name);
        return operations.done(name.substring(0, name.indexOf("/repositories/")), response,
                OperationMetadata.getDefaultInstance());
    }

    private Repository requireRepository(String name) {
        return repositories.get(name).map(ArtifactRegistryService::parse)
                .orElseThrow(() -> GcpException.notFound("Requested entity was not found."));
    }

    private static Repository withRegistryUri(Repository repository) {
        String name = repository.getName();
        return repository.toBuilder()
                .setRegistryUri(GcpResourceNames.parseLocation(name) + "-docker.pkg.dev/"
                        + GcpResourceNames.parseProject(name) + "/" + GcpResourceNames.lastSegment(name))
                .build();
    }

    private static Repository parse(String json) {
        return ProtoJson.merge(json, Repository.newBuilder()).build();
    }

    private static Timestamp now() {
        Instant now = Instant.now();
        return Timestamp.newBuilder().setSeconds(now.getEpochSecond()).setNanos(now.getNano()).build();
    }
}
