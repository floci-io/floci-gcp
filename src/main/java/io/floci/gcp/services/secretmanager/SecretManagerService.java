package io.floci.gcp.services.secretmanager;

import com.google.iam.v1.Policy;
import io.floci.core.storage.StorageBackend;
import io.floci.core.storage.StorageException;
import io.floci.core.storage.StorageFactory;
import io.floci.gcp.config.EmulatorConfig;
import io.floci.gcp.core.common.GcpException;
import io.floci.gcp.core.common.ServiceDescriptor;
import io.floci.gcp.core.common.ServiceProtocol;
import io.floci.gcp.core.common.ServiceRegistry;
import io.floci.gcp.lifecycle.GrpcServerManager;
import io.floci.gcp.services.iam.IamPolicyCodec;
import io.floci.gcp.services.iam.IamPrincipal;
import io.floci.gcp.services.iam.IamResource;
import io.floci.gcp.services.iam.IamService;
import io.floci.gcp.services.iam.authorization.IamAuthorizationService;
import io.floci.gcp.services.iam.authorization.IamOperation;
import io.floci.gcp.services.iam.authorization.IamPermissionCheck;
import io.floci.gcp.services.iam.model.StoredPolicy;
import io.floci.gcp.services.secretmanager.model.StoredSecret;
import io.floci.gcp.services.secretmanager.model.StoredSecretVersion;
import io.quarkus.runtime.StartupEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.type.TypeReference;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import java.util.zip.CRC32C;

@ApplicationScoped
public class SecretManagerService {

    private static final Logger LOG = Logger.getLogger(SecretManagerService.class);
    private static final Pattern LABEL_KEY = Pattern.compile("[\\p{Ll}\\p{Lo}][\\p{Ll}\\p{Lo}\\p{N}_-]{0,62}");
    private static final Pattern LABEL_VALUE = Pattern.compile("[\\p{Ll}\\p{Lo}\\p{N}_-]{0,63}");
    private static final int MAX_LABELS = 64;
    private static final int MAX_LABEL_BYTES = 128;
    private static final int MAX_PAYLOAD_BYTES = 65_536;
    /**
     * Google's annotation key pattern, {@code [a-z0-9A-Z]+([_.-]*[a-z0-9A-Z]+)*}, written so that a separator run is
     * required between alphanumeric runs. It accepts the same keys without the nested repetition that backtracks.
     */
    private static final Pattern ANNOTATION_KEY = Pattern.compile("[a-z0-9A-Z]+([_.\\-]+[a-z0-9A-Z]+)*");
    private static final String ANNOTATION_KEY_MESSAGE = "[a-z0-9A-Z]+([_\\.\\-]*[a-z0-9A-Z]+)*)";
    private static final Duration MINIMUM_EXPIRATION = Duration.ofMinutes(1);
    /** The latest instant a {@code google.protobuf.Timestamp} can hold. */
    private static final Instant MAXIMUM_EXPIRATION = Instant.parse("9999-12-31T23:59:59.999999999Z");
    /** The update mask paths floci-gcp applies; {@code create_time} is output only, and ignored as Google does. */
    private static final Set<String> UPDATABLE_PATHS = Set.of(
            "labels", "annotations", "ttl", "expire_time", "replication", "create_time");
    /** Secret fields Google updates that floci-gcp does not store, refused rather than silently dropped. */
    private static final Set<String> UNSTORED_PATHS = Set.of("topics", "rotation", "version_aliases",
            "version_destroy_ttl", "customer_managed_encryption", "tags", "etag");
    private static final int SECRET_LOCK_STRIPES = 256;
    private final Object[] secretLocks = createSecretLocks();

    private final StorageBackend<String, StoredSecret> secretStore;
    private final StorageBackend<String, StoredSecretVersion> versionStore;
    private final StorageBackend<String, String> pendingDeletionStore;

    private final ServiceRegistry serviceRegistry;
    private final EmulatorConfig config;
    private final GrpcServerManager grpcServerManager;
    private final IamService iamService;
    private final IamAuthorizationService authorization;
    private final SecretManagerIamAuthorizationAdapter iamAdapter;

    @Inject
    public SecretManagerService(ServiceRegistry serviceRegistry, EmulatorConfig config,
            StorageFactory storageFactory, GrpcServerManager grpcServerManager, IamService iamService,
            IamAuthorizationService authorization, SecretManagerIamAuthorizationAdapter iamAdapter) {
        this.serviceRegistry = serviceRegistry;
        this.config = config;
        this.grpcServerManager = grpcServerManager;
        this.iamService = iamService;
        this.authorization = authorization;
        this.iamAdapter = iamAdapter;
        this.secretStore = storageFactory.createGlobal("secretmanager-secrets", "secretmanager-secrets.json",
                new TypeReference<Map<String, StoredSecret>>() {});
        this.versionStore = storageFactory.createGlobal("secretmanager-versions", "secretmanager-versions.json",
                new TypeReference<Map<String, StoredSecretVersion>>() {});
        this.pendingDeletionStore = storageFactory.createGlobal("secretmanager-deletions", "secretmanager-deletions.json",
                new TypeReference<Map<String, String>>() {});
    }

    SecretManagerService(StorageBackend<String, StoredSecret> secretStore,
            StorageBackend<String, StoredSecretVersion> versionStore,
            StorageBackend<String, String> pendingDeletionStore, IamService iamService) {
        this(secretStore, versionStore, pendingDeletionStore, iamService, null, null);
    }

    SecretManagerService(StorageBackend<String, StoredSecret> secretStore,
            StorageBackend<String, StoredSecretVersion> versionStore,
            StorageBackend<String, String> pendingDeletionStore, IamService iamService,
            IamAuthorizationService authorization, SecretManagerIamAuthorizationAdapter iamAdapter) {
        this.secretStore = secretStore;
        this.versionStore = versionStore;
        this.pendingDeletionStore = pendingDeletionStore;
        this.serviceRegistry = null;
        this.config = null;
        this.grpcServerManager = null;
        this.iamService = iamService;
        this.authorization = authorization;
        this.iamAdapter = iamAdapter;
        registerPolicyResolver();
    }

    void onStart(@Observes StartupEvent ev) {
        resumePendingDeletions();
        serviceRegistry.register(ServiceDescriptor.builder("secretmanager")
                .enabled(config.services().secretmanager().enabled())
                .storageKey("secretmanager")
                .protocol(ServiceProtocol.GRPC)
                .resourceClasses(SecretManagerController.class, SecretManagerHttpController.class,
                        SecretManagerRegionalHttpController.class)
                .api("secretmanager.googleapis.com", "Secret Manager API")
                .build());
        grpcServerManager.bind(new SecretManagerController(this));
        registerPolicyResolver();
    }

    private void registerPolicyResolver() {
        iamService.registerPolicyResourceResolver("projects/*/secrets/*", this::requireSecretExists);
    }

    // ── Secrets ────────────────────────────────────────────────────────────────

    public StoredSecret createSecret(String project, String secretId, String replicationType) {
        return createSecret(project, secretId, new SecretFields(replicationType, null, null, null, null));
    }

    public StoredSecret createSecret(String project, String secretId, SecretFields fields) {
        String name = "projects/" + project + "/secrets/" + secretId;
        LOG.infof("createSecret name=%s", name);
        synchronized (secretLock(name)) {
            return authorized("CreateSecret", "projects/" + project, name, () -> {
                Map<String, String> labels = labels(fields.labels());
                Map<String, String> annotations = annotations(fields.annotations());
                String expireTime = expireTime(fields.expireTime(), fields.ttl());
                try {
                    resumePendingDeletion(name);
                } catch (StorageException e) {
                    throw GcpException.unavailable("Pending secret deletion could not be recovered. Retry the request.");
                }
                if (secretStore.get(name).isPresent()) {
                    throw GcpException.alreadyExists("Secret already exists: " + name);
                }
                StoredSecret secret = new StoredSecret(name, Instant.now().toString(), fields.replicationType());
                secret.setLabels(labels);
                secret.setAnnotations(annotations);
                secret.setExpireTime(expireTime);
                secretStore.put(name, secret);
                return secret;
            });
        }
    }

    public StoredSecret getSecret(String name) {
        LOG.debugf("getSecret name=%s", name);
        synchronized (secretLock(name)) {
            return authorized("GetSecret", name, () -> requireSecretExists(name));
        }
    }

    private StoredSecret requireSecretExists(String name) {
        if (pendingDeletionStore.get(name).isPresent()) {
            throw GcpException.notFound("Secret not found: " + name);
        }
        return secretStore.get(name)
                .orElseThrow(() -> GcpException.notFound("Secret not found: " + name));
    }

    /** The project's secrets, newest first. */
    public List<StoredSecret> listSecrets(String project) {
        LOG.debugf("listSecrets project=%s", project);
        String prefix = "projects/" + project + "/secrets/";
        return authorized("ListSecrets", "projects/" + project,
                () -> secretStore.scan(k -> k.startsWith(prefix) && pendingDeletionStore.get(k).isEmpty()).stream()
                        .sorted(Comparator.comparing(
                                (StoredSecret secret) -> Instant.parse(secret.getCreateTime())).reversed())
                        .toList());
    }

    /**
     * Applies the fields {@code updateMask} names, as Secret Manager does: each named field takes the request's value,
     * and one the request leaves out is cleared. {@code ttl} and {@code expire_time} both set the expiration. A mask
     * that is empty or names anything else is refused, and a refused update changes nothing.
     */
    public StoredSecret updateSecret(String name, List<String> updateMask, SecretFields fields) {
        LOG.debugf("updateSecret name=%s mask=%s", name, updateMask);
        synchronized (secretLock(name)) {
            return authorized("UpdateSecret", name, () -> {
                if (updateMask.isEmpty()) {
                    throw GcpException.invalidArgument("Field [update_mask] is required.");
                }
                for (String path : updateMask) {
                    if (!UPDATABLE_PATHS.contains(path)) {
                        throw UNSTORED_PATHS.contains(path)
                                ? GcpException.invalidArgument("Updating " + path
                                        + " is not supported by the floci Secret Manager emulator.")
                                : GcpException.invalidArgument("Request contains an invalid argument.");
                    }
                }
                StoredSecret secret = requireSecretExists(name);
                Map<String, String> labels = updateMask.contains("labels")
                        ? labels(fields.labels()) : secret.getLabels();
                Map<String, String> annotations = updateMask.contains("annotations")
                        ? annotations(fields.annotations()) : secret.getAnnotations();
                boolean ttl = updateMask.contains("ttl");
                boolean expire = updateMask.contains("expire_time");
                String expireTime = ttl || expire
                        ? expireTime(expire ? fields.expireTime() : null, ttl ? fields.ttl() : null)
                        : secret.getExpireTime();
                if (updateMask.contains("replication")
                        && !Objects.equals(fields.replicationType(), secret.getReplicationType())) {
                    throw GcpException.invalidArgument("Existing secret has "
                            + ("user_managed".equals(secret.getReplicationType()) ? "user-managed" : "automatic")
                            + " replication, but requested secret does not. Updating secret replication is not "
                            + "supported.");
                }
                StoredSecret updated = new StoredSecret(secret.getName(), secret.getCreateTime(),
                        secret.getReplicationType());
                updated.setLabels(labels);
                updated.setAnnotations(annotations);
                updated.setExpireTime(expireTime);
                secretStore.put(name, updated);
                return updated;
            });
        }
    }

    /** The labels to store: null for none, else a copy, once every key and value is valid. */
    private static Map<String, String> labels(Map<String, String> labels) {
        if (labels == null || labels.isEmpty()) {
            return null;
        }
        if (labels.size() > MAX_LABELS) {
            throw GcpException.invalidArgument("No more than " + MAX_LABELS + " labels can be assigned to a secret.");
        }
        for (Map.Entry<String, String> label : labels.entrySet()) {
            if (label.getKey().getBytes(StandardCharsets.UTF_8).length > MAX_LABEL_BYTES
                    || label.getValue().getBytes(StandardCharsets.UTF_8).length > MAX_LABEL_BYTES) {
                throw GcpException.invalidArgument("Invalid field \"labels." + label.getKey()
                        + "\"; label keys and values must have a UTF-8 encoding of at most " + MAX_LABEL_BYTES
                        + " bytes");
            }
            if (!LABEL_KEY.matcher(label.getKey()).matches()) {
                throw GcpException.invalidArgument("Invalid field \"labels\"; key \"" + label.getKey()
                        + "\" does not conform to regular expression \"" + LABEL_KEY.pattern() + "\"");
            }
            if (!LABEL_VALUE.matcher(label.getValue()).matches()) {
                throw GcpException.invalidArgument("Invalid field \"labels." + label.getKey() + "\"; value \""
                        + label.getValue() + "\" does not conform to regular expression \"" + LABEL_VALUE.pattern()
                        + "\"");
            }
        }
        return new LinkedHashMap<>(labels);
    }

    /** The annotations to store: null for none, else a copy, once every key is valid. */
    private static Map<String, String> annotations(Map<String, String> annotations) {
        if (annotations == null || annotations.isEmpty()) {
            return null;
        }
        for (String key : annotations.keySet()) {
            if (key.length() >= 64 || key.getBytes(StandardCharsets.UTF_8).length >= 128
                    || !ANNOTATION_KEY.matcher(key).matches()) {
                throw GcpException.invalidArgument("[" + key + "] must follow pattern " + ANNOTATION_KEY_MESSAGE
                        + ", be less than 64 characters, and must have a UTF encoding of less than 128 bytes");
            }
        }
        return new LinkedHashMap<>(annotations);
    }

    /**
     * The expiration to store, from either member of the {@code expiration} oneof, or null for none: {@code ttl}
     * counts from now. It must be at least a minute away, and within the range of a protobuf timestamp.
     */
    private static String expireTime(Instant requested, Duration ttl) {
        if (requested != null && ttl != null) {
            throw GcpException.invalidArgument(
                    "Invalid value at 'secret' (oneof), oneof field 'expiration' is already set. Cannot set 'expireTime'");
        }
        Instant now = Instant.now();
        Instant expireTime = ttl != null ? now.plus(ttl) : requested;
        if (expireTime == null) {
            return null;
        }
        if (expireTime.isBefore(now.plus(MINIMUM_EXPIRATION))) {
            throw GcpException.invalidArgument("Expiration time must be at least [1m] in the future.");
        }
        if (expireTime.isAfter(MAXIMUM_EXPIRATION)) {
            throw GcpException.invalidArgument("Expiration time must be no later than " + MAXIMUM_EXPIRATION + ".");
        }
        return expireTime.toString();
    }

    public void deleteSecret(String name) {
        LOG.infof("deleteSecret name=%s", name);
        synchronized (secretLock(name)) {
            authorized("DeleteSecret", name, () -> {
                if (pendingDeletionStore.get(name).isPresent()) {
                    try {
                        resumePendingDeletion(name);
                    } catch (StorageException e) {
                        throw GcpException.unavailable("Pending secret deletion could not be recovered. Retry the request.");
                    }
                    return null;
                }
                if (secretStore.get(name).isEmpty()) {
                    throw GcpException.notFound("Secret not found: " + name);
                }
                try {
                    pendingDeletionStore.put(name, name);
                    pendingDeletionStore.checkpoint();
                    completeDeletion(name);
                    clearPendingDeletion(name);
                } catch (StorageException e) {
                    throw GcpException.unavailable("Secret deletion could not be made durable. Retry the request.");
                }
                return null;
            });
        }
    }

    void resumePendingDeletions() {
        pendingDeletionStore.scan(key -> true).forEach(name -> {
            try {
                resumePendingDeletion(name);
            } catch (StorageException e) {
                LOG.warnf(e, "Could not resume deletion for secret %s", name);
            }
        });
    }

    private void resumePendingDeletion(String name) {
        synchronized (secretLock(name)) {
            if (pendingDeletionStore.get(name).isEmpty()) {
                return;
            }
            completeDeletion(name);
            clearPendingDeletion(name);
        }
    }

    private void completeDeletion(String name) {
        iamService.deleteResourceAndPolicyDurably(name, () -> {
            String versionPrefix = name + "/versions/";
            versionStore.scan(k -> k.startsWith(versionPrefix))
                    .forEach(v -> versionStore.delete(v.getName()));
            secretStore.delete(name);
        });
        versionStore.checkpoint();
        secretStore.checkpoint();
    }

    private void clearPendingDeletion(String name) {
        pendingDeletionStore.delete(name);
        try {
            pendingDeletionStore.checkpoint();
        } catch (StorageException e) {
            pendingDeletionStore.put(name, name);
            throw e;
        }
    }

    public Policy getIamPolicy(String resource) {
        synchronized (secretLock(resource)) {
            return authorized("GetIamPolicy", resource, () -> {
                requireSecretExists(resource);
                return IamPolicyCodec.toProtoPolicy(iamService.getPolicy(resource));
            });
        }
    }

    public Policy setIamPolicy(String resource, Policy policy) {
        synchronized (secretLock(resource)) {
            return authorized("SetIamPolicy", resource, () -> {
                requireSecretExists(resource);
                StoredPolicy stored = IamPolicyCodec.toStoredPolicy(policy);
                return IamPolicyCodec.toProtoPolicy(iamService.setPolicy(resource, stored));
            });
        }
    }

    public List<String> testIamPermissions(String resource, List<String> permissions) {
        synchronized (secretLock(resource)) {
            return authorized("TestIamPermissions", resource, () -> iamService.testPermissions(resource, permissions));
        }
    }

    // ── Versions ───────────────────────────────────────────────────────────────

    /**
     * Adds a version. {@code payload} is null when the request has none, and {@code dataCrc32c} is the CRC32C the
     * client sent for the payload, or null.
     */
    public StoredSecretVersion addSecretVersion(String secretName, byte[] payload, Long dataCrc32c) {
        LOG.infof("addSecretVersion secret=%s", secretName);
        requirePayload(payload);
        synchronized (secretLock(secretName)) {
            return authorized("AddSecretVersion", secretName, () -> {
                requireSecretExists(secretName);
                if (dataCrc32c != null && dataCrc32c != crc32c(payload)) {
                    throw GcpException.invalidArgument(
                            "Provided SecretPayload.data crc32c does not match calculated crc32c.");
                }
                int versionNumber = nextVersionNumber(secretName);
                String versionName = secretName + "/versions/" + versionNumber;
                StoredSecretVersion version = new StoredSecretVersion(versionName, versionNumber,
                        Instant.now().toString(), payload, dataCrc32c);
                versionStore.put(versionName, version);
                return version;
            });
        }
    }

    public StoredSecretVersion getSecretVersion(String versionedName) {
        LOG.debugf("getSecretVersion name=%s", versionedName);
        String secretName = secretNameForVersion(versionedName);
        synchronized (secretLock(secretName)) {
            return authorized("GetSecretVersion", versionedName, () -> {
                requireSecretExists(secretName);
                return resolveVersion(versionedName);
            });
        }
    }

    /** The secret's versions, newest first. */
    public List<StoredSecretVersion> listSecretVersions(String secretName) {
        LOG.debugf("listSecretVersions secret=%s", secretName);
        synchronized (secretLock(secretName)) {
            return authorized("ListSecretVersions", secretName, () -> {
                requireSecretExists(secretName);
                String prefix = secretName + "/versions/";
                return versionStore.scan(k -> k.startsWith(prefix)).stream()
                        .sorted(Comparator.comparingInt(StoredSecretVersion::getVersionNumber).reversed())
                        .toList();
            });
        }
    }

    public StoredSecretVersion accessSecretVersion(String versionedName) {
        LOG.debugf("accessSecretVersion name=%s", versionedName);
        String secretName = secretNameForVersion(versionedName);
        synchronized (secretLock(secretName)) {
            return authorized("AccessSecretVersion", versionedName, () -> accessibleVersion(versionedName));
        }
    }

    public void checkVersionAccess(String versionedName, IamPrincipal principal) {
        withVersionAccess(versionedName, principal, () -> null);
    }

    public byte[] accessSecretPayload(String versionedName, IamPrincipal principal) {
        return withVersionAccess(versionedName, principal, () -> accessibleVersion(versionedName).getPayload().clone());
    }

    private <T> T withVersionAccess(String versionedName, IamPrincipal principal, Supplier<T> action) {
        if (!config.services().secretmanager().enabled()) {
            throw GcpException.unavailable("Secret Manager is disabled");
        }
        IamPermissionCheck check = iamAdapter.checks(new IamOperation("AccessSecretVersion", versionedName)).getFirst();
        synchronized (secretLock(secretNameForVersion(versionedName))) {
            return authorization.withPolicyLocks(check.resource(), () -> {
                authorization.authorizeServicePrincipal(principal, check);
                return action.get();
            });
        }
    }

    private StoredSecretVersion accessibleVersion(String versionedName) {
        requireSecretExists(secretNameForVersion(versionedName));
        StoredSecretVersion version = resolveVersion(versionedName);
        if ("DESTROYED".equals(version.getState()) || "DISABLED".equals(version.getState())) {
            throw GcpException.failedPrecondition(
                    "Secret Version [" + version.getName() + "] is in " + version.getState() + " state.");
        }
        return version;
    }

    public StoredSecretVersion disableSecretVersion(String versionedName) {
        LOG.infof("disableSecretVersion name=%s", versionedName);
        return updateSecretVersion("DisableSecretVersion", versionedName, version -> {
            requireNotDestroyed(version);
            version.setState("DISABLED");
        });
    }

    public StoredSecretVersion enableSecretVersion(String versionedName) {
        LOG.infof("enableSecretVersion name=%s", versionedName);
        return updateSecretVersion("EnableSecretVersion", versionedName, version -> {
            requireNotDestroyed(version);
            version.setState("ENABLED");
        });
    }

    private static void requireNotDestroyed(StoredSecretVersion version) {
        if ("DESTROYED".equals(version.getState())) {
            throw GcpException.failedPrecondition(
                    "Secret Version [" + version.getName() + "] is in DESTROYED state.");
        }
    }

    public StoredSecretVersion destroySecretVersion(String versionedName) {
        LOG.infof("destroySecretVersion name=%s", versionedName);
        return updateSecretVersion("DestroySecretVersion", versionedName, version -> {
            version.setState("DESTROYED");
            version.setPayload(null);
            version.setDestroyTime(Instant.now().toString());
        });
    }

    // ── Helpers ────────────────────────────────────────────────────────────────

    private static void requirePayload(byte[] payload) {
        if (payload == null) {
            throw GcpException.invalidArgument("Field [payload] is required.");
        }
        if (payload.length == 0) {
            throw GcpException.invalidArgument("Secret Payload cannot be empty.");
        }
        if (payload.length > MAX_PAYLOAD_BYTES) {
            throw GcpException.invalidArgument(
                    "Secret payload data length must be at most [" + MAX_PAYLOAD_BYTES + "] bytes.");
        }
    }

    static long crc32c(byte[] payload) {
        CRC32C crc = new CRC32C();
        crc.update(payload);
        return crc.getValue();
    }

    private int nextVersionNumber(String secretName) {
        String prefix = secretName + "/versions/";
        return versionStore.scan(k -> k.startsWith(prefix)).size() + 1;
    }

    private StoredSecretVersion resolveVersion(String versionedName) {
        if (versionedName.endsWith("/versions/latest")) {
            String secretName = versionedName.substring(0, versionedName.length() - "/versions/latest".length());
            String prefix = secretName + "/versions/";
            return versionStore.scan(k -> k.startsWith(prefix)).stream()
                    .max(Comparator.comparingInt(StoredSecretVersion::getVersionNumber))
                    .orElseThrow(() -> GcpException.notFound(
                            "Secret [" + secretName + "] not found or has no versions."));
        }
        return versionStore.get(versionedName)
                .orElseThrow(() -> GcpException.notFound("Version not found: " + versionedName));
    }

    private StoredSecretVersion updateSecretVersion(String operationName, String versionedName,
            java.util.function.Consumer<StoredSecretVersion> update) {
        String secretName = secretNameForVersion(versionedName);
        synchronized (secretLock(secretName)) {
            return authorized(operationName, versionedName, () -> {
                requireSecretExists(secretName);
                StoredSecretVersion version = resolveVersion(versionedName);
                update.accept(version);
                versionStore.put(version.getName(), version);
                return version;
            });
        }
    }

    private String secretNameForVersion(String versionedName) {
        int index = versionedName.indexOf("/versions/");
        if (index < 0) {
            throw GcpException.notFound("Version not found: " + versionedName);
        }
        return versionedName.substring(0, index);
    }

    private Object secretLock(String name) {
        return secretLocks[Math.floorMod(name.hashCode(), secretLocks.length)];
    }

    private <T> T authorized(String operationName, String target, Supplier<T> action) {
        return authorized(operationName, target, null, action);
    }

    private <T> T authorized(String operationName, String target, String additionalPolicyResource,
            Supplier<T> action) {
        if (authorization == null) {
            return action.get();
        }
        IamOperation operation = new IamOperation(operationName, target);
        IamResource resource = iamAdapter.checks(operation).stream()
                .map(check -> check.resource())
                .findFirst()
                .orElseGet(() -> iamAdapter.requireResource(target));
        Supplier<T> checked = () -> {
            authorization.authorizeCurrent(iamAdapter, operation);
            return action.get();
        };
        if (additionalPolicyResource != null) {
            IamResource secret = IamResource.projectChild("secretmanager.googleapis.com", "Secret",
                    additionalPolicyResource, additionalPolicyResource);
            return authorization.withPolicyLocks(List.of(resource, secret), checked);
        }
        return authorization.withPolicyLocks(resource, checked);
    }

    private static Object[] createSecretLocks() {
        Object[] locks = new Object[SECRET_LOCK_STRIPES];
        Arrays.setAll(locks, ignored -> new Object());
        return locks;
    }
}
