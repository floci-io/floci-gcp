package io.floci.gcp.services.artifactregistry;

import com.google.devtools.artifactregistry.v1.DockerImage;
import com.google.devtools.artifactregistry.v1.ImageManifest;
import com.google.devtools.artifactregistry.v1.ListDockerImagesResponse;
import com.google.devtools.artifactregistry.v1.ListRepositoriesResponse;
import com.google.devtools.artifactregistry.v1.OperationMetadata;
import com.google.devtools.artifactregistry.v1.Repository;
import com.google.devtools.artifactregistry.v1.Repository.VulnerabilityScanningConfig.EnablementState;
import com.google.iam.v1.Policy;
import com.google.iam.v1.SetIamPolicyRequest;
import com.google.iam.v1.TestIamPermissionsResponse;
import com.google.longrunning.Operation;
import com.google.protobuf.Descriptors.EnumDescriptor;
import com.google.protobuf.Empty;
import com.google.protobuf.Message;
import com.google.protobuf.Struct;
import com.google.protobuf.Timestamp;
import com.google.protobuf.Value;
import io.floci.core.docker.CurrentContainerNetworkResolver;
import io.floci.core.json.CoreJackson;
import io.floci.core.storage.StorageBackend;
import io.floci.core.storage.StorageFactory;
import io.floci.gcp.config.EmulatorConfig;
import io.floci.gcp.core.common.GcpException;
import io.floci.gcp.core.common.GcpResourceNames;
import io.floci.gcp.core.common.JsonNodes;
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
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.http.HttpResponse;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Artifact Registry API v1 ({@code artifactregistry.googleapis.com}): Docker-format standard repositories and their
 * images, which {@link DockerRegistryRoute} takes pushes of. Every operation is already done when it is returned.
 *
 * <p>Invariant: a repository starts without an IAM policy and without images, and none outlives it. Every
 * repository mutation and every push of a manifest runs under this object's monitor. A policy write checks the
 * repository under IAM's lock for that policy, which create and delete also take, after the monitor; nothing takes
 * the monitor under a policy lock. A push takes and releases the {@link DockerRegistry}'s lock before the monitor.
 */
@ApplicationScoped
public class ArtifactRegistryService {

    private static final Logger LOG = Logger.getLogger(ArtifactRegistryService.class);
    private static final ObjectMapper MAPPER = CoreJackson.jsonMapper();
    private static final String DOCKER_IMAGES = "/dockerImages/";

    /** The characters are gcloud's rule. The limit of 63 is AIP-122's: Artifact Registry documents none. */
    private static final Pattern REPOSITORY_ID = Pattern.compile("[a-z]([a-z0-9-]{0,61}[a-z0-9])?");
    /** The repositories that host gcr.io names, each allowed in one multi-region only. */
    private static final Map<String, String> GCR_REPOSITORY_LOCATIONS = Map.of(
            "gcr.io", "us", "us.gcr.io", "us", "eu.gcr.io", "europe", "asia.gcr.io", "asia");
    private static final Pattern LABEL_KEY = Pattern.compile("[\\p{Ll}\\p{Lo}][\\p{Ll}\\p{Lo}\\p{N}_-]{0,62}");
    private static final Pattern LABEL_VALUE = Pattern.compile("[\\p{Ll}\\p{Lo}\\p{N}_-]{0,63}");
    private static final Pattern NAME_FILTER =
            Pattern.compile("\\s*name\\s*=\\s*\"([^\"]*)\"\\s*", Pattern.CASE_INSENSITIVE);

    /** No enum value has this number, so it reads as {@code UNRECOGNIZED}. */
    private static final int UNKNOWN_ENUM_VALUE = -1;
    private static final int MAX_LABELS = 64;
    private static final int MAX_CLEANUP_POLICIES = 10;
    private static final int MAX_CLEANUP_POLICY_ID_LENGTH = 127;
    private static final int MAX_PAGE_SIZE = 1000;

    /** An image as a container names it, without a port, which no image of this service has. */
    private static final Pattern IMAGE_REFERENCE =
            Pattern.compile("(?<name>[^:@]+)(?::(?<tag>[\\w.-]+))?(?:@(?<digest>sha256:[0-9a-f]{64}))?");

    private final StorageBackend<String, String> repositories;
    private final StorageBackend<String, String> dockerImages;
    private final DockerRegistry registry;
    private final CurrentContainerNetworkResolver ownContainer;
    private final LongRunningOperationsService operations;
    private final IamService iamService;
    private final LocationCatalog locations;
    private final ServiceRegistry serviceRegistry;
    private final EmulatorConfig config;

    @Inject
    public ArtifactRegistryService(StorageFactory storageFactory, DockerRegistry registry,
                                   CurrentContainerNetworkResolver ownContainer,
                                   LongRunningOperationsService operations, IamService iamService,
                                   LocationCatalog locations, ServiceRegistry serviceRegistry, EmulatorConfig config) {
        this(storageFactory.createGlobal("artifactregistry", "artifactregistry-repositories.json",
                        new TypeReference<Map<String, String>>() {}),
                storageFactory.createGlobal("artifactregistry", "artifactregistry-docker-images.json",
                        new TypeReference<Map<String, String>>() {}),
                registry, ownContainer, operations, iamService, locations, serviceRegistry, config);
    }

    ArtifactRegistryService(StorageBackend<String, String> repositories, StorageBackend<String, String> dockerImages,
                            DockerRegistry registry, CurrentContainerNetworkResolver ownContainer,
                            LongRunningOperationsService operations, IamService iamService,
                            LocationCatalog locations, ServiceRegistry serviceRegistry, EmulatorConfig config) {
        this.repositories = repositories;
        this.dockerImages = dockerImages;
        this.registry = registry;
        this.ownContainer = ownContainer;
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
        Repository.Builder repository = parseRequest(body);
        requireSupported(repository);
        String name = "projects/" + project + "/locations/" + location + "/repositories/" + repositoryId;
        if (repositories.get(name).isPresent()) {
            throw GcpException.alreadyExists("Repository already exists: " + name);
        }
        // One may be left from a version that accepted policies for repositories it did not know.
        iamService.deletePolicy(name);
        // Some may be left by a push during a state reset, or by a crash between the writes of the two stores.
        deleteDockerImages(name);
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
        requireNameOrder(orderBy);
        String prefix = "projects/" + project + "/locations/" + location + "/repositories/";
        Predicate<String> matches = nameFilter(filter);
        List<Repository> all = repositories.scan(key -> key.startsWith(prefix) && matches.test(key)).stream()
                .map(ArtifactRegistryService::parse)
                .map(ArtifactRegistryService::withRegistryUri)
                .sorted(Comparator.comparing(Repository::getName))
                .toList();
        PageToken.Page<Repository> page = PageToken.paginate(all, pageSize(pageSize), pageToken);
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
        ProtoFieldMasks.merge(parseRequest(body).build(), updateMask, repository);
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
        // The repository first, and on disk: after a crash, records without it are harmless, and images without a
        // record are not listed and lose their immutable tags.
        iamService.deleteResourceAndPolicy(name, () -> repositories.deleteDurably(name));
        deleteDockerImages(name);
        return done(name, "delete", Empty.getDefaultInstance());
    }

    // ── Docker images ─────────────────────────────────────────────────────────

    public DockerImage getDockerImage(String repository, String image) {
        requireRepository(repository);
        return dockerImages.get(repository + DOCKER_IMAGES + escape(image))
                .map(ArtifactRegistryService::parseDockerImage)
                .orElseThrow(() -> GcpException.notFound("Requested entity was not found."));
    }

    public ListDockerImagesResponse listDockerImages(String repository, int pageSize, String pageToken,
                                                     String orderBy) {
        requireRepository(repository);
        requireNameOrder(orderBy);
        PageToken.Page<DockerImage> page = PageToken.paginate(
                dockerImages(repository + DOCKER_IMAGES), pageSize(pageSize), pageToken);
        ListDockerImagesResponse.Builder response =
                ListDockerImagesResponse.newBuilder().addAllDockerImages(page.items());
        if (page.nextPageToken() != null) {
            response.setNextPageToken(page.nextPageToken());
        }
        return response.build();
    }

    /** Refuses Docker requests when no registry serves them. */
    void requireRegistry() {
        if (!config.services().artifactregistry().enabled()) {
            throw GcpException.unavailable("Service artifactregistry is not enabled.");
        }
        if (config.services().artifactregistry().mock()) {
            throw GcpException.unavailable(
                    "No registry serves Docker images while floci-gcp.services.artifactregistry.mock is true");
        }
    }

    /**
     * An image of a repository here as the Docker daemon can pull it: through floci-gcp's own port, and by the digest
     * that its tag names now, since the daemon keeps an image it has under a tag. Any other image comes back
     * unchanged, also one whose repository does not exist here.
     */
    public String pullAddress(String image) {
        if (!config.services().artifactregistry().enabled() || config.services().artifactregistry().mock()) {
            return image;
        }
        Matcher parts = IMAGE_REFERENCE.matcher(image);
        Optional<DockerImagePath> path =
                parts.matches() ? DockerImagePath.parse(parts.group("name")) : Optional.empty();
        if (path.isEmpty() || repositories.get(path.get().repository()).isEmpty()) {
            return image;
        }
        String tag = parts.group("tag") == null ? "latest" : parts.group("tag");
        String reference = parts.group("digest") == null ? tag : parts.group("digest");
        String digest = registry.manifestDigest(registry.ensureReady(), storedImageName(path.get()), reference)
                .orElseThrow(() -> GcpException.notFound("Image '" + image + "' not found."));
        // The daemon reaches a floci-gcp in a container by the port that is published on the daemon's host.
        int port = ownContainer.resolvePublishedPort(config.port()).orElse(config.port());
        return "localhost:" + port + "/" + path.get().name() + "@" + digest;
    }

    /**
     * The name the registry container keeps an image under. It holds the creation time of the repository, so that
     * the images of a deleted one do not come back with a new one of its name.
     */
    String storedImageName(DockerImagePath image) {
        Repository repository = repositories.get(image.repository()).map(ArtifactRegistryService::parse)
                .orElseThrow(() -> GcpException.notFound("Repository \""
                        + GcpResourceNames.lastSegment(image.repository()) + "\" not found"));
        Timestamp created = repository.getCreateTime();
        return GcpResourceNames.parseLocation(image.repository()) + "/" + image.project().replace(':', '/') + "/"
                + GcpResourceNames.lastSegment(image.repository()) + "/"
                + created.getSeconds() + "-" + created.getNanos() + "/" + image.image();
    }

    /** Stores a pushed manifest in the registry and records the image, and returns the registry's answer. */
    HttpResponse<String> pushManifest(DockerImagePath image, String reference, String mediaType, byte[] manifest) {
        require(mediaType != null, "A manifest needs a Content-Type");
        // Before the monitor, since the first start can take a while.
        String registryUrl = registry.ensureReady();
        synchronized (this) {
            String storedName = storedImageName(image);
            String digest = sha256(manifest);
            String tag = reference.contains(":") ? null : reference;
            if (tag != null && requireRepository(image.repository()).getDockerConfig().getImmutableTags()) {
                // The registry knows, while a crash can leave the records without its last push.
                Optional<String> current = registry.manifestDigest(registryUrl, storedName, tag);
                require(current.isEmpty() || current.get().equals(digest),
                        "cannot update tag " + tag + ". The repository has enabled tag immutability");
            }
            HttpResponse<String> answer =
                    registry.putManifest(registryUrl, storedName, reference, mediaType, manifest);
            if (answer.statusCode() == 201) {
                recordPush(image, digest, tag, mediaType, manifest);
            }
            return answer;
        }
    }

    /** Records a pushed image and moves its tag in one change, so that a list always finds the tag on one image. */
    private void recordPush(DockerImagePath image, String digest, String tag, String mediaType, byte[] manifest) {
        String prefix = image.repository() + DOCKER_IMAGES + escape(image.image()) + "@";
        String name = prefix + digest;
        DockerImage.Builder pushed = dockerImages.get(name).map(ArtifactRegistryService::parseDockerImage)
                .orElseGet(() -> describe(image, name, mediaType, MAPPER.readTree(manifest))).toBuilder();
        Map<String, String> changed = new HashMap<>();
        if (tag != null && !pushed.getTagsList().contains(tag)) {
            pushed.addTags(tag);
            dockerImages(prefix).stream().filter(other -> other.getTagsList().contains(tag))
                    .forEach(other -> changed.put(other.getName(), updated(withoutTag(other, tag))));
        }
        changed.put(name, updated(pushed));
        dockerImages.putAllAtomically(changed);
        // The registry has it on disk already.
        dockerImages.checkpoint();
        LOG.infof("push %s", name);
    }

    private static DockerImage describe(DockerImagePath image, String name, String mediaType, JsonNode manifest) {
        long size = manifest.path("config").path("size").asLong(0);
        for (JsonNode layer : manifest.path("layers")) {
            size += layer.path("size").asLong(0);
        }
        DockerImage.Builder described = DockerImage.newBuilder()
                .setName(name)
                .setUri(image.name() + name.substring(name.lastIndexOf('@')))
                .setImageSizeBytes(size)
                .setUploadTime(now())
                .setMediaType(mediaType)
                .setArtifactType(JsonNodes.text(manifest.path("artifactType"), ""));
        for (JsonNode child : manifest.path("manifests")) {
            JsonNode platform = child.path("platform");
            ImageManifest.Builder imageManifest = ImageManifest.newBuilder()
                    .setDigest(JsonNodes.text(child.path("digest"), ""))
                    .setMediaType(JsonNodes.text(child.path("mediaType"), ""))
                    .setArchitecture(JsonNodes.text(platform.path("architecture"), ""))
                    .setOs(JsonNodes.text(platform.path("os"), ""))
                    .setOsVersion(JsonNodes.text(platform.path("os.version"), ""))
                    .setVariant(JsonNodes.text(platform.path("variant"), ""));
            for (JsonNode feature : platform.path("os.features")) {
                imageManifest.addOsFeatures(JsonNodes.text(feature, ""));
            }
            described.addImageManifests(imageManifest);
        }
        return described.build();
    }

    private static DockerImage.Builder withoutTag(DockerImage image, String tag) {
        return image.toBuilder().clearTags()
                .addAllTags(image.getTagsList().stream().filter(other -> !other.equals(tag)).toList());
    }

    /** Only the records: the registry cannot delete a repository, and storedImageName hides what it keeps. */
    private void deleteDockerImages(String repository) {
        Set<String> names = dockerImages.keys().stream()
                .filter(key -> key.startsWith(repository + DOCKER_IMAGES)).collect(Collectors.toSet());
        if (!names.isEmpty()) {
            dockerImages.deleteAllAtomically(names);
            // Before a new repository of the name is on disk, which would take them for its own after a crash.
            dockerImages.checkpoint();
        }
    }

    private static String updated(DockerImage.Builder image) {
        return ProtoJson.print(image.setUpdateTime(now()));
    }

    /** The images whose names start with the prefix, by name. */
    private List<DockerImage> dockerImages(String prefix) {
        return dockerImages.scan(key -> key.startsWith(prefix)).stream()
                .map(ArtifactRegistryService::parseDockerImage)
                .sorted(Comparator.comparing(DockerImage::getName))
                .toList();
    }

    private static DockerImage parseDockerImage(String json) {
        return ProtoJson.merge(json, DockerImage.newBuilder()).build();
    }

    /** The image is one segment of a resource name, so its own slashes are escaped, as in a package name. */
    private static String escape(String image) {
        return image.replace("/", "%2F");
    }

    private static String sha256(byte[] content) {
        try {
            return "sha256:" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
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

    /** The parser drops an enum name its proto classes do not know, so a format or mode it dropped is marked here. */
    private static Repository.Builder parseRequest(String body) {
        Repository.Builder repository = ProtoJson.merge(body, Repository.newBuilder());
        Map<String, Value> sent = ProtoJson.merge(body, Struct.newBuilder()).getFieldsMap();
        if (isUnknown(sent.get("format"), Repository.Format.getDescriptor())) {
            repository.setFormatValue(UNKNOWN_ENUM_VALUE);
        }
        if (isUnknown(sent.get("mode"), Repository.Mode.getDescriptor())) {
            repository.setModeValue(UNKNOWN_ENUM_VALUE);
        }
        return repository;
    }

    private static boolean isUnknown(Value sent, EnumDescriptor type) {
        return sent != null && sent.hasStringValue() && type.findValueByName(sent.getStringValue()) == null;
    }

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
        require(repository.getFormat() != Repository.Format.FORMAT_UNSPECIFIED, "repository.format is required");
        if (repository.getFormat() != Repository.Format.DOCKER) {
            throw GcpException.unimplemented("Only repositories of the format DOCKER are supported");
        }
        if (repository.getMode() == Repository.Mode.MODE_UNSPECIFIED) {
            require(!repository.getDisallowUnspecifiedMode(), "repository.mode is required");
            repository.setMode(Repository.Mode.STANDARD_REPOSITORY);
        }
        if (repository.getMode() != Repository.Mode.STANDARD_REPOSITORY) {
            throw GcpException.unimplemented("Only repositories of the mode STANDARD_REPOSITORY are supported");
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

    private static void requireNameOrder(String orderBy) {
        require(orderBy == null || orderBy.isBlank() || orderBy.strip().equals("name"),
                "Invalid order_by, only name is supported: " + orderBy);
    }

    private static int pageSize(int requested) {
        return requested <= 0 ? MAX_PAGE_SIZE : Math.min(requested, MAX_PAGE_SIZE);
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
        String[] parts = expression.group(1).toLowerCase(Locale.ROOT).split("\\*+", -1);
        return name -> isJoined(name.toLowerCase(Locale.ROOT), parts);
    }

    /** Whether the name is these parts with anything between them. A regular expression could backtrack for hours. */
    private static boolean isJoined(String name, String[] parts) {
        String first = parts[0];
        String last = parts[parts.length - 1];
        if (parts.length == 1) {
            return name.equals(first);
        }
        if (!name.startsWith(first)) {
            return false;
        }
        int end = first.length();
        for (int i = 1; i < parts.length - 1; i++) {
            int start = name.indexOf(parts[i], end);
            if (start < 0) {
                return false;
            }
            end = start + parts[i].length();
        }
        return name.length() - end >= last.length() && name.endsWith(last);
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
        // Docker names cannot hold the colon of a domain-scoped project ID, so Google writes it as a slash.
        String project = GcpResourceNames.parseProject(name).replace(':', '/');
        return repository.toBuilder()
                .setRegistryUri(GcpResourceNames.parseLocation(name) + "-docker.pkg.dev/" + project + "/"
                        + GcpResourceNames.lastSegment(name))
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
