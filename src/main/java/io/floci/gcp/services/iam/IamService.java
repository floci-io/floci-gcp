package io.floci.gcp.services.iam;

import io.floci.core.json.CoreJackson;
import io.floci.core.storage.InMemoryStorage;
import io.floci.core.storage.StorageBackend;
import io.floci.core.storage.StorageFactory;
import io.floci.gcp.config.EmulatorConfig;
import io.floci.gcp.core.common.GcpException;
import io.floci.gcp.core.common.ProjectRecord;
import io.floci.gcp.core.common.ProjectRegistry;
import io.floci.gcp.core.common.ProtoJsonBytes;
import io.floci.gcp.core.common.ServiceDescriptor;
import io.floci.gcp.core.common.ServiceProtocol;
import io.floci.gcp.core.common.ServiceRegistry;
import io.floci.gcp.lifecycle.GrpcServerManager;
import io.floci.gcp.services.credentials.CredentialAuthenticationException;
import io.floci.gcp.services.credentials.CredentialTokenService;
import io.floci.gcp.services.iam.authorization.IamAuthorizationService;
import io.floci.gcp.services.iam.model.StoredPolicy;
import io.floci.gcp.services.iam.model.StoredServiceAccount;
import io.floci.gcp.services.iam.model.StoredServiceAccountKey;
import io.floci.gcp.services.iam.model.StoredSigningKey;
import io.floci.gcp.services.secretmanager.SecretManagerIamAuthorizationAdapter;
import io.floci.gcp.services.secretmanager.SecretManagerService;
import io.quarkus.runtime.StartupEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.NoSuchAlgorithmException;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.Signature;
import java.security.interfaces.RSAPrivateCrtKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.RSAPublicKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

@ApplicationScoped
public class IamService {

    private static final Logger LOG = Logger.getLogger(IamService.class);
    private static final String WILDCARD_PROJECT = "-";
    private static final String SA_EMAIL_DOMAIN = ".iam.gserviceaccount.com";
    // "You can configure Data Access audit logs for Google Cloud projects, billing accounts, folders, and
    // organizations." https://docs.cloud.google.com/logging/docs/audit/configure-data-access
    private static final Pattern AUDIT_CONFIG_RESOURCE =
            Pattern.compile("(projects|folders|organizations|billingAccounts)/[^/]+");
    private static final Pattern BUCKET_POLICY = Pattern.compile("buckets/[^/]+");
    private static final Pattern WORKLOAD_IDENTITY_POOL_POLICY =
            Pattern.compile("projects/[0-9]+/locations/global/workloadIdentityPools/[^/]+");

    private static final String PLATFORM_SIGNING_KEY = "signing-key:platform";

    private final StorageBackend<String, StoredServiceAccount> saStore;
    private final StorageBackend<String, StoredServiceAccountKey> keyStore;
    private final StorageBackend<String, StoredPolicy> policyStore;
    private final StorageBackend<String, StoredSigningKey> signingKeyStore;
    private final Object signingKeyLock = new Object();
    private final ServiceRegistry serviceRegistry;
    private final EmulatorConfig config;
    private final GrpcServerManager grpcServerManager;
    private final Instance<IamAuthorizationService> authorization;
    private final Instance<SecretManagerService> secretManager;
    private final SecretManagerIamAuthorizationAdapter secretManagerIamAdapter;
    private final ProjectRegistry projects;
    private final CredentialTokenService tokens;
    private final Map<String, Consumer<String>> policyResolvers = new ConcurrentHashMap<>();
    private final Map<String, Set<String>> testablePermissions = new ConcurrentHashMap<>();

    @Inject
    public IamService(ServiceRegistry serviceRegistry, EmulatorConfig config, StorageFactory storageFactory,
            GrpcServerManager grpcServerManager, Instance<IamAuthorizationService> authorization,
            Instance<SecretManagerService> secretManager,
            SecretManagerIamAuthorizationAdapter secretManagerIamAdapter, ProjectRegistry projects,
            CredentialTokenService tokens) {
        this.serviceRegistry = serviceRegistry;
        this.config = config;
        this.grpcServerManager = grpcServerManager;
        this.authorization = authorization;
        this.secretManager = secretManager;
        this.secretManagerIamAdapter = secretManagerIamAdapter;
        this.projects = projects;
        this.tokens = tokens;
        this.saStore = storageFactory.createGlobal("iam-service-accounts", "iam-service-accounts.json",
                new TypeReference<Map<String, StoredServiceAccount>>() {});
        this.keyStore = storageFactory.createGlobal("iam-sa-keys", "iam-sa-keys.json",
                new TypeReference<Map<String, StoredServiceAccountKey>>() {});
        this.policyStore = storageFactory.createGlobal("iam-policies", "iam-policies.json",
                new TypeReference<Map<String, StoredPolicy>>() {});
        this.signingKeyStore = storageFactory.createGlobal("iam-signing-keys", "iam-signing-keys.json",
                new TypeReference<Map<String, StoredSigningKey>>() {});
        registerServiceAccountPolicyResolver();
    }

    IamService(StorageBackend<String, StoredServiceAccount> saStore,
            StorageBackend<String, StoredServiceAccountKey> keyStore,
            StorageBackend<String, StoredPolicy> policyStore) {
        this(saStore, keyStore, policyStore, new InMemoryStorage<>());
    }

    IamService(StorageBackend<String, StoredServiceAccount> saStore,
            StorageBackend<String, StoredServiceAccountKey> keyStore,
            StorageBackend<String, StoredPolicy> policyStore,
            StorageBackend<String, StoredSigningKey> signingKeyStore) {
        this(saStore, keyStore, policyStore, signingKeyStore, null);
    }

    IamService(StorageBackend<String, StoredServiceAccount> saStore,
            StorageBackend<String, StoredServiceAccountKey> keyStore,
            StorageBackend<String, StoredPolicy> policyStore,
            StorageBackend<String, StoredSigningKey> signingKeyStore, ProjectRegistry projects) {
        this.saStore = saStore;
        this.keyStore = keyStore;
        this.policyStore = policyStore;
        this.signingKeyStore = signingKeyStore;
        this.serviceRegistry = null;
        this.config = null;
        this.grpcServerManager = null;
        this.authorization = null;
        this.secretManager = null;
        this.secretManagerIamAdapter = null;
        this.projects = projects;
        this.tokens = null;
        registerServiceAccountPolicyResolver();
    }

    private void registerServiceAccountPolicyResolver() {
        registerPolicyResourceResolver("projects/*/serviceAccounts/*", resource -> {
            String[] parts = resource.split("/", 4);
            getServiceAccount(parts[1], parts[3]);
        });
    }

    void onStart(@Observes StartupEvent ev) {
        serviceRegistry.register(ServiceDescriptor.builder("iam")
                .enabled(config.services().iam().enabled())
                .storageKey("iam")
                .protocol(ServiceProtocol.REST)
                .resourceClasses(IamController.class, IamRolesController.class, IamOrganizationRolesController.class,
                        IamWorkloadIdentityPoolController.class)
                .api("iam.googleapis.com", "Identity and Access Management (IAM) API")
                .usageAdapter(new IamServiceUsageAdapter(this))
                .build());
        // Serves the google.iam.v1.IAMPolicy mixin for all services; not gated on
        // the iam REST toggle so Pub/Sub IAM keeps working when iam is disabled.
        grpcServerManager.bind(new IamPolicyGrpcController(this, secretManager, secretManagerIamAdapter));
    }

    // ── Service Accounts ───────────────────────────────────────────────────────

    public StoredServiceAccount createServiceAccount(String project, String accountId,
            String displayName, String description) {
        String email = accountId + "@" + project + ".iam.gserviceaccount.com";
        String key = saKey(project, email);
        return withPolicyLocks(accountPolicyResources(project, email), () -> {
            if (saStore.get(key).isPresent()) {
                throw GcpException.alreadyExists("Service account already exists: " + email);
            }
            String uniqueId = newUniqueId();
            String etag = UUID.randomUUID().toString().replace("-", "").substring(0, 8);
            StoredServiceAccount sa = new StoredServiceAccount(
                    "projects/" + project + "/serviceAccounts/" + email,
                    project, uniqueId, email,
                    displayName,
                    description,
                    Instant.now().toString(),
                    etag);
            for (String resource : accountPolicyResources(project, email)) {
                policyStore.delete(policyKey(resource));
            }
            policyStore.checkpoint();
            deleteAccountKeys(project, email);
            keyStore.checkpoint();
            signingKeyStore.delete(signingKeyStorageKey(project, email));
            signingKeyStore.checkpoint();
            saStore.put(key, sa);
            LOG.debugf("createServiceAccount project=%s email=%s", project, email);
            return sa;
        });
    }

    public StoredServiceAccount getServiceAccount(String project, String emailOrId) {
        ServiceAccountRef ref = resolve(project, emailOrId);
        return saStore.get(saKey(ref.project(), ref.email()))
                .orElseThrow(() -> GcpException.notFound("Service account not found: " + ref.email()));
    }

    /**
     * Canonical {@code projects/{project}/serviceAccounts/{email}} resource name. The account ID,
     * unique ID and {@code -} project forms all map to it, so a policy is keyed the same way
     * whichever address the caller used.
     */
    public String serviceAccountResource(String project, String emailOrId) {
        ServiceAccountRef ref = resolve(project, emailOrId);
        String canonical = "projects/" + ref.project() + "/serviceAccounts/" + ref.email();
        List<String> resources = accountPolicyResources(ref.project(), ref.email());
        return withPolicyLocks(resources, () -> {
            getServiceAccount(ref.project(), ref.email());
            for (String legacy : resources) {
                adoptLegacyPolicy(canonical, legacy);
            }
            return canonical;
        });
    }

    /** Resolves a service-account address without reading or migrating its IAM policy. */
    public String canonicalServiceAccountName(String project, String emailOrId) {
        ServiceAccountRef ref = resolve(project, emailOrId);
        return "projects/" + ref.project() + "/serviceAccounts/" + ref.email();
    }

    // Policies used to be keyed by the address in the request path, usually the account ID.
    // A policy stored under such a key moves to the canonical email key on first access.
    private void adoptLegacyPolicy(String canonical, String legacy) {
        if (legacy.equals(canonical)) {
            return;
        }
        withPolicyLocks(List.of(canonical, legacy), () -> {
            if (policyStore.get(policyKey(canonical)).isEmpty()) {
                policyStore.get(policyKey(legacy)).ifPresent(policy -> {
                    policyStore.put(policyKey(canonical), policy);
                    policyStore.delete(policyKey(legacy));
                });
            }
            return null;
        });
    }

    public StoredServiceAccount updateServiceAccount(String project, String emailOrId,
            String displayName, String description) {
        return updateServiceAccount(project, emailOrId, displayName, description, null);
    }

    /**
     * Updates a service account. With an {@code updateMask} (field names {@code displayName} and
     * {@code description}), each named field takes the given value, so a null clears it, as in real
     * IAM. Without one, only the non-null fields are set.
     */
    public StoredServiceAccount updateServiceAccount(String project, String emailOrId,
            String displayName, String description, Set<String> updateMask) {
        LOG.debugf("updateServiceAccount project=%s id=%s mask=%s", project, emailOrId, updateMask);
        ServiceAccountRef ref = resolve(project, emailOrId);
        String key = saKey(ref.project(), ref.email());
        return withPolicyLocks(accountPolicyResources(ref.project(), ref.email()), () -> {
            StoredServiceAccount sa = saStore.get(key)
                    .orElseThrow(() -> GcpException.notFound("Service account not found: " + ref.email()));
            if (updateMask == null ? displayName != null : updateMask.contains("displayName")) {
                sa.setDisplayName(displayName);
            }
            if (updateMask == null ? description != null : updateMask.contains("description")) {
                sa.setDescription(description);
            }
            saStore.put(key, sa);
            return sa;
        });
    }

    /**
     * IAM v1 {@code serviceAccounts.disable} and {@code enable}. Either is a no-op when the account
     * is already in that state, as the IAM reference documents for both methods.
     */
    public void setServiceAccountDisabled(String project, String emailOrId, boolean disabled) {
        ServiceAccountRef ref = resolve(project, emailOrId);
        String key = saKey(ref.project(), ref.email());
        withPolicyLocks(accountPolicyResources(ref.project(), ref.email()), () -> {
            // A unique ID resolved before the lock may name an account deleted since, whose email a
            // replacement now holds; the request must not reach the replacement.
            StoredServiceAccount sa = saStore.get(key)
                    .filter(found -> namesAccount(emailOrId, found))
                    .orElseThrow(() -> GcpException.notFound("Service account not found: " + ref.email()));
            if (sa.isDisabled() != disabled) {
                sa.setDisabled(disabled);
                saStore.put(key, sa);
            }
            LOG.debugf("setServiceAccountDisabled project=%s email=%s disabled=%s", ref.project(), ref.email(),
                    disabled);
            return null;
        });
    }

    /** The stored account with this email, without the not-found and permission errors of a request. */
    public Optional<StoredServiceAccount> findServiceAccount(String email) {
        String owner = projectFromEmail(email);
        if (owner != null) {
            return saStore.get(saKey(owner, email));
        }
        return saStore.scan(k -> k.startsWith("sa:")).stream()
                .filter(sa -> email.equals(sa.getEmail()))
                .findFirst();
    }

    public List<StoredServiceAccount> listServiceAccounts(String project) {
        String prefix = "sa:" + project + ":";
        return saStore.scan(k -> k.startsWith(prefix));
    }

    public void deleteServiceAccount(String project, String emailOrId) {
        ServiceAccountRef ref = resolve(project, emailOrId);
        String key = saKey(ref.project(), ref.email());
        List<String> resources = accountPolicyResources(ref.project(), ref.email());
        withPolicyLocks(resources, () -> {
            synchronized (signingKeyLock) {
                saStore.get(key).orElseThrow(() -> GcpException.notFound("Service account not found: " + ref.email()));
                saStore.delete(key);
                signingKeyStore.delete(signingKeyStorageKey(ref.project(), ref.email()));
            }
            deleteAccountKeys(ref.project(), ref.email());
            for (String resource : resources) {
                policyStore.delete(policyKey(resource));
            }
            policyStore.checkpoint();
            // Deleting the account revokes its short-lived credentials
            // (https://docs.cloud.google.com/iam/docs/keys-disable-enable); only enforce mode evaluates them.
            if (tokens != null && config.services().iam().authorizationMode() == EmulatorConfig.IamAuthorizationMode.ENFORCE) {
                tokens.revokeServiceAccountTokens(ref.email());
            }
            LOG.debugf("deleteServiceAccount project=%s email=%s", ref.project(), ref.email());
            return null;
        });
    }

    // ── IAM Policies ───────────────────────────────────────────────────────────

    // GCP returns this fixed etag for a policy that has never been set.
    static final String EMPTY_POLICY_ETAG = "ACAB";

    /**
     * Registers an existence check for policy resources matching {@code pattern},
     * a slash-segmented template where {@code *} matches exactly one segment.
     * The resolver throws {@link GcpException} not-found for missing resources.
     * Resources matching no pattern skip the check, preserving permissive
     * behavior for services that have not opted in.
     */
    public void registerPolicyResourceResolver(String pattern, Consumer<String> requireExists) {
        policyResolvers.put(pattern, requireExists);
    }

    /**
     * Names the permissions that testIamPermissions takes for resources of a pattern. It then refuses any other
     * one, and reports a missing resource instead of returning an empty set.
     */
    public void registerTestablePermissions(String pattern, Set<String> permissions) {
        testablePermissions.put(pattern, permissions);
    }

    public StoredPolicy getPolicy(String resource) {
        resource = canonicalProjectName(resource);
        String key = policyKey(resource);
        synchronized (policyLock(key)) {
            requireResourceExists(resource);
            Optional<StoredPolicy> stored = storedPolicy(resource);
            return stored.isPresent() ? stored.get().copy() : unsetPolicy(resource);
        }
    }

    public StoredPolicy setPolicy(String resource, StoredPolicy policy) {
        return setPolicy(resource, policy, null);
    }

    /**
     * Sets the policy fields named by {@code updateMask} ({@code version}, {@code bindings}, {@code etag},
     * {@code auditConfigs}, in proto or JSON spelling); a null or empty mask is the API's default,
     * {@code bindings, etag}, so an omitted {@code auditConfigs} is kept. Only resource containers
     * (projects, folders, organizations, billing accounts) keep {@code auditConfigs}, the resources
     * Data Access audit logs are configured on.
     */
    public StoredPolicy setPolicy(String resource, StoredPolicy policy, Collection<String> updateMask) {
        Set<String> mask = policyMask(updateMask);
        resource = canonicalProjectName(resource);
        String key = policyKey(resource);
        // Serializes existence check + etag read-compare-write per resource, both
        // against concurrent setPolicy (two writers passing the etag check on the
        // same currentEtag would silently clobber one another) and against
        // deletePolicy (a write slipping in after resource deletion would
        // resurrect the policy when the same name is recreated).
        synchronized (policyLock(key)) {
            requireResourceExists(resource);
            Optional<StoredPolicy> current = storedPolicy(resource);
            String currentEtag = current.map(StoredPolicy::getEtag).orElse(EMPTY_POLICY_ETAG);
            String requestEtag = policy.getEtag();
            if (requestEtag != null && !requestEtag.isEmpty() && !requestEtag.equals(currentEtag)) {
                throw GcpException.aborted(
                        "There were concurrent policy changes. Please retry the whole read-modify-write with exponential backoff. "
                                + "The request's ETag '" + requestEtag + "' did not match the current policy's ETag '" + currentEtag + "'.");
            }
            if (!mask.contains("bindings")) {
                StoredPolicy kept = current.orElseGet(StoredPolicy::new);
                policy.setBindings(kept.copy().getBindings());
                policy.setVersion(kept.getVersion());
            }
            if (!mask.contains("auditConfigs") || !AUDIT_CONFIG_RESOURCE.matcher(resource).matches()) {
                policy.setAuditConfigs(current.map(StoredPolicy::copy).map(StoredPolicy::getAuditConfigs).orElse(null));
            }
            if (authorization != null) {
                authorization.get().validatePolicyWrite(resource, current.orElse(null), policy);
            }
            policy.setEtag(newEtag());
            policyStore.put(key, policy.copy());
            numberKeyedPolicy(resource).ifPresent(policyStore::delete);
            // Read under the same lock as the write, so an audit entry describes this write and no other.
            StoredPolicy before = current.orElseGet(IamService::emptyPolicy);
            IamPolicyWriteCapture.current().ifPresent(capture -> capture.record(before, policy));
            return policy;
        }
    }

    public <T> T withPolicyLock(String resource, Supplier<T> action) {
        return withPolicyLocks(List.of(resource), action);
    }

    /** Acquires the policy-lock stripes in canonical order before running {@code action}. */
    public <T> T withPolicyLocks(List<String> resources, Supplier<T> action) {
        List<Object> locks = resources.stream()
                .map(IamService::policyKey)
                .map(IamService::policyLockIndex)
                .distinct()
                .sorted()
                .map(index -> POLICY_LOCKS[index])
                .toList();
        if (AFTER_POLICY_LOCKS.get() != null) {
            return withPolicyLocks(locks, 0, action);
        }
        List<Runnable> waiting = new ArrayList<>();
        AFTER_POLICY_LOCKS.set(waiting);
        try {
            return withPolicyLocks(locks, 0, action);
        } finally {
            AFTER_POLICY_LOCKS.remove();
            waiting.forEach(Runnable::run);
        }
    }

    /**
     * Runs {@code action} now, or as soon as the calling thread has left its outermost {@link #withPolicyLocks}. For
     * work that takes policy locks of its own: inside others it would break their canonical order, and two threads
     * could block each other forever.
     */
    public void afterPolicyLocks(Runnable action) {
        List<Runnable> waiting = AFTER_POLICY_LOCKS.get();
        if (waiting == null) {
            action.run();
        } else {
            waiting.add(action);
        }
    }

    private static <T> T withPolicyLocks(List<Object> locks, int index, Supplier<T> action) {
        if (index == locks.size()) {
            return action.get();
        }
        synchronized (locks.get(index)) {
            return withPolicyLocks(locks, index + 1, action);
        }
    }

    /**
     * Creates a resource and establishes its initial policy as one lifecycle
     * transition. Any policy left by an older holder of the same resource name
     * is removed before the new resource becomes observable to policy readers.
     * The resource callback controls its mutation lock and invokes the supplied
     * policy transition before publishing the completed resource. If the policy
     * durability boundary fails, the previous policy state is restored through
     * a checked durability boundary before the failure escapes.
     */
    public <T> T createResourceAndPolicy(String resource, StoredPolicy initialPolicy,
            Function<Runnable, T> createResource) {
        String key = policyKey(resource);
        synchronized (policyLock(key)) {
            Optional<StoredPolicy> previousPolicy = policyStore.get(key);
            return createResource.apply(() -> establishInitialPolicy(
                    resource, key, initialPolicy, previousPolicy));
        }
    }

    /**
     * Restores a deleted resource and the policy it had, etag included, as one lifecycle transition.
     * The resource callback passes the policy to the supplied transition, null for none, so it can be
     * read under the lock that guards the deleted resource. The policy was accepted when it was set,
     * so it is stored back without being validated again.
     */
    public <T> T restoreResourceAndPolicy(String resource, Function<Consumer<StoredPolicy>, T> restoreResource) {
        String key = policyKey(resource);
        synchronized (policyLock(key)) {
            Optional<StoredPolicy> previousPolicy = policyStore.get(key);
            return restoreResource.apply(policy -> {
                try {
                    if (policy == null) {
                        policyStore.delete(key);
                    } else {
                        policyStore.put(key, policy.copy());
                    }
                    policyStore.checkpoint();
                } catch (RuntimeException | Error failure) {
                    rollbackPolicyCreation(key, previousPolicy, failure);
                    throw failure;
                }
            });
        }
    }

    private void establishInitialPolicy(String resource, String key, StoredPolicy initialPolicy,
            Optional<StoredPolicy> previousPolicy) {
        try {
            policyStore.delete(key);
            if (initialPolicy != null) {
                setPolicy(resource, initialPolicy);
            }
            policyStore.checkpoint();
        } catch (RuntimeException | Error failure) {
            rollbackPolicyCreation(key, previousPolicy, failure);
            throw failure;
        }
    }

    private void rollbackPolicyCreation(String key, Optional<StoredPolicy> previousPolicy,
            Throwable failure) {
        try {
            if (previousPolicy.isPresent()) {
                policyStore.put(key, previousPolicy.get());
            } else {
                policyStore.delete(key);
            }
            policyStore.checkpoint();
        } catch (RuntimeException | Error rollbackFailure) {
            failure.addSuppressed(rollbackFailure);
        }
    }

    public void deletePolicy(String resource) {
        String key = policyKey(resource);
        synchronized (policyLock(key)) {
            policyStore.delete(key);
        }
    }

    /**
     * Runs {@code deleteResource} and removes the resource's policy under the
     * same lock that guards policy reads and writes. Owning services call this
     * from their delete paths so no policy operation can interleave between
     * resource removal and policy cleanup — a write landing in that gap (e.g.
     * on a just-recreated name) would otherwise be silently erased by the
     * trailing cleanup, and a read could see the previous name-holder's
     * bindings.
     */
    public void deleteResourceAndPolicy(String resource, Runnable deleteResource) {
        String key = policyKey(resource);
        synchronized (policyLock(key)) {
            deleteResource.run();
            policyStore.delete(key);
            policyStore.flush();
        }
    }

    /**
     * Deletes the policy only when the owning service actually deletes the resource.
     * {@code deleteResource} receives the stored policy, or null, so a service that can restore the
     * resource keeps it.
     */
    public boolean deleteResourceAndPolicyIf(String resource, Predicate<StoredPolicy> deleteResource) {
        String key = policyKey(resource);
        synchronized (policyLock(key)) {
            if (!deleteResource.test(policyStore.get(key).orElse(null))) {
                return false;
            }
            policyStore.delete(key);
            policyStore.flush();
            return true;
        }
    }

    public void deleteResourceAndPolicyDurably(String resource, Runnable deleteResource) {
        String key = policyKey(resource);
        synchronized (policyLock(key)) {
            deleteResource.run();
            policyStore.delete(key);
            policyStore.checkpoint();
        }
    }

    /**
     * Evaluates supported resources in enforce mode. A missing resource returns an empty set, unless its testable
     * permissions are registered.
     */
    public List<String> testPermissions(String resource, List<String> permissions) {
        Optional<Set<String>> testable = testablePermissionsOf(resource);
        try {
            if (resource.matches("projects/[^/:]+/serviceAccounts/[^/:]+")) {
                String[] parts = resource.split("/", 4);
                resource = canonicalServiceAccountName(parts[1], parts[3]);
            }
            resource = canonicalProjectName(resource);
            requireResourceExists(resource);
        } catch (GcpException e) {
            if (e.getHttpStatus() == 404 && testable.isEmpty()) {
                return List.of();
            }
            throw e;
        }
        testable.ifPresent(allowed -> TestablePermissions.require(allowed, permissions));
        return authorization == null ? permissions : authorization.get().testPermissions(resource, permissions);
    }

    /**
     * Like {@link #testPermissions}, for a service whose TestIamPermissions does not check that the resource
     * exists: a missing resource has no policy of its own, and its parents' bindings apply.
     */
    public List<String> testPermissionsWithoutExistence(String resource, List<String> permissions) {
        String canonical = canonicalProjectName(resource);
        return authorization == null ? permissions : authorization.get().testPermissions(canonical, permissions);
    }

    /** Reads an allow policy without authorizing the policy read itself or requiring resource existence. */
    public StoredPolicy policyForEvaluation(String resource) {
        if (resource.matches("projects/[^/:]+/serviceAccounts/[^/:]+@[^/:]+")) {
            String[] parts = resource.split("/", 4);
            List<String> resources = accountPolicyResources(parts[1], parts[3]);
            return withPolicyLocks(resources, () -> resources.stream()
                    .map(name -> policyStore.get(policyKey(name)))
                    .flatMap(Optional::stream)
                    .findFirst().orElseGet(IamService::emptyPolicy));
        }
        String key = policyKey(resource);
        synchronized (policyLock(key)) {
            return storedPolicy(resource).orElseGet(IamService::emptyPolicy);
        }
    }

    private List<String> accountPolicyResources(String project, String email) {
        String prefix = "projects/" + project + "/serviceAccounts/";
        String wildcard = "projects/-/serviceAccounts/";
        List<String> resources = new ArrayList<>();
        resources.add(prefix + email);
        resources.add(prefix + email.substring(0, email.indexOf('@')));
        Optional<StoredServiceAccount> account = saStore.get(saKey(project, email));
        account.ifPresent(sa -> resources.add(prefix + sa.getUniqueId()));
        resources.add(wildcard + email);
        account.ifPresent(sa -> resources.add(wildcard + sa.getUniqueId()));
        return resources;
    }

    private Optional<Set<String>> testablePermissionsOf(String resource) {
        return testablePermissions.entrySet().stream()
                .filter(entry -> matchesPattern(entry.getKey(), resource))
                .map(Map.Entry::getValue)
                .findFirst();
    }

    private void requireResourceExists(String resource) {
        for (Map.Entry<String, Consumer<String>> entry : policyResolvers.entrySet()) {
            if (matchesPattern(entry.getKey(), resource)) {
                entry.getValue().accept(resource);
                return;
            }
        }
    }

    private static boolean matchesPattern(String pattern, String resource) {
        String[] p = pattern.split("/");
        String[] r = resource.split("/");
        if (p.length != r.length) {
            return false;
        }
        for (int i = 0; i < p.length; i++) {
            if (!p[i].equals("*") && !p[i].equals(r[i])) {
                return false;
            }
        }
        return true;
    }

    private static final int POLICY_LOCK_COUNT = 64;
    private static final Object[] POLICY_LOCKS = createPolicyLocks();
    // What the thread runs when it leaves its outermost withPolicyLocks, null outside of one.
    private static final ThreadLocal<List<Runnable>> AFTER_POLICY_LOCKS = new ThreadLocal<>();

    private static Object[] createPolicyLocks() {
        Object[] locks = new Object[POLICY_LOCK_COUNT];
        for (int i = 0; i < locks.length; i++) {
            locks[i] = new Object();
        }
        return locks;
    }

    private static Object policyLock(String key) {
        return POLICY_LOCKS[policyLockIndex(key)];
    }

    private static int policyLockIndex(String key) {
        return Math.floorMod(key.hashCode(), POLICY_LOCKS.length);
    }

    /**
     * The canonical names of a setIamPolicy {@code updateMask}. Paths outside the Policy message are refused:
     * "When writing data, field masks should return an INVALID_ARGUMENT error if an entry points to a value
     * that can not exist" (https://google.aip.dev/161).
     */
    private static Set<String> policyMask(Collection<String> updateMask) {
        if (updateMask == null || updateMask.isEmpty()) {
            return Set.of("bindings", "etag");
        }
        Set<String> mask = new HashSet<>();
        for (String path : updateMask) {
            String trimmed = path.trim();
            String canonical = switch (trimmed) {
                case "version", "bindings", "etag" -> trimmed;
                case "auditConfigs", "audit_configs" -> "auditConfigs";
                default -> throw GcpException.invalidArgument("Invalid updateMask path for a Policy: " + trimmed);
            };
            mask.add(canonical);
        }
        return mask;
    }

    // GCP returns only the etag for a policy that was never set, so its version reads as 0.
    // Projects, folders, organizations, billing accounts and buckets always have a policy.
    private static StoredPolicy unsetPolicy(String resource) {
        StoredPolicy policy = emptyPolicy();
        if (!AUDIT_CONFIG_RESOURCE.matcher(resource).matches() && !BUCKET_POLICY.matcher(resource).matches()) {
            policy.setVersion(0);
        }
        return policy;
    }

    private static StoredPolicy emptyPolicy() {
        StoredPolicy policy = new StoredPolicy();
        policy.setEtag(EMPTY_POLICY_ETAG);
        return policy;
    }

    private static String newEtag() {
        byte[] bytes = new byte[8];
        ThreadLocalRandom.current().nextBytes(bytes);
        return Base64.getEncoder().encodeToString(bytes);
    }

    // ── Service Account Keys ───────────────────────────────────────────────────

    /**
     * Keys are published under the account lock that creation and deletion hold, and only while the
     * account that was checked first still exists, so a key never outlives its account or attaches
     * to a recreated account with the same email.
     */
    public StoredServiceAccountKey createKey(String requestProject, String emailOrId) {
        ServiceAccountRef ref = resolve(requestProject, emailOrId);
        String project = ref.project();
        String email = ref.email();
        String ownerUniqueId = getServiceAccount(project, email).getUniqueId();
        String keyId = UUID.randomUUID().toString().replace("-", "");
        String name = "projects/" + project + "/serviceAccounts/" + email + "/keys/" + keyId;
        Instant now = Instant.now();
        Instant expiry = now.plus(3650, ChronoUnit.DAYS);

        KeyPair keyPair;
        try {
            KeyPairGenerator gen = KeyPairGenerator.getInstance("RSA");
            gen.initialize(2048);
            keyPair = gen.generateKeyPair();
        } catch (NoSuchAlgorithmException e) {
            throw GcpException.internal("Key generation failed: " + e.getMessage());
        }

        // getEncoded() is PKCS#8, so the PEM label is "PRIVATE KEY", as in Google's own key files.
        String privateKeyPem = "-----BEGIN PRIVATE KEY-----\n"
                + Base64.getMimeEncoder(64, new byte[]{'\n'})
                        .encodeToString(keyPair.getPrivate().getEncoded())
                + "\n-----END PRIVATE KEY-----\n";
        String publicKeyPem = "-----BEGIN PUBLIC KEY-----\n"
                + Base64.getMimeEncoder(64, new byte[]{'\n'})
                        .encodeToString(keyPair.getPublic().getEncoded())
                + "\n-----END PUBLIC KEY-----\n";

        Map<String, String> jsonKey = new LinkedHashMap<>();
        jsonKey.put("type", "service_account");
        jsonKey.put("project_id", project);
        jsonKey.put("private_key_id", keyId);
        jsonKey.put("private_key", privateKeyPem);
        jsonKey.put("client_email", email);
        jsonKey.put("client_id", "");
        jsonKey.put("auth_uri", "https://accounts.google.com/o/oauth2/auth");
        jsonKey.put("token_uri", "https://oauth2.googleapis.com/token");

        String jsonKeyStr;
        try {
            jsonKeyStr = CoreJackson.jsonMapper().writeValueAsString(jsonKey);
        } catch (Exception e) {
            throw GcpException.internal("JSON serialization failed: " + e.getMessage());
        }

        StoredServiceAccountKey key = new StoredServiceAccountKey();
        key.setName(name);
        key.setKeyId(keyId);
        key.setPrivateKeyData(Base64.getEncoder().encodeToString(jsonKeyStr.getBytes(StandardCharsets.UTF_8)));
        key.setPublicKeyData(Base64.getEncoder().encodeToString(publicKeyPem.getBytes(StandardCharsets.UTF_8)));
        key.setValidAfterTime(now.toString());
        key.setValidBeforeTime(expiry.toString());
        return withPolicyLocks(accountPolicyResources(project, email), () -> {
            saStore.get(saKey(project, email))
                    .filter(sa -> ownerUniqueId.equals(sa.getUniqueId()))
                    .orElseThrow(() -> GcpException.notFound("Service account not found: " + email));
            keyStore.put(keyStorageKey(project, email, keyId), key);
            LOG.debugf("createKey project=%s email=%s keyId=%s", project, email, keyId);
            return key;
        });
    }

    public StoredServiceAccountKey getKey(String project, String emailOrId, String keyId) {
        ServiceAccountRef ref = resolve(project, emailOrId);
        return keyStore.get(keyStorageKey(ref.project(), ref.email(), keyId))
                .orElseThrow(() -> missingKey(project, emailOrId, keyId));
    }

    public List<StoredServiceAccountKey> listKeys(String project, String emailOrId) {
        ServiceAccountRef ref = resolve(project, emailOrId);
        String prefix = keyStoragePrefix(ref.project(), ref.email());
        return keyStore.scan(k -> k.startsWith(prefix));
    }

    /**
     * The public parts of the keys that sign for the account with this email at {@code now}, by key ID:
     * its valid user-managed keys and, once it has signed, its Google-managed key. Empty when no such
     * account exists. A deleted key verifies nothing. The account and its keys are read under the lock
     * that deleting and creating the account take, so the keys are those of the account whose unique ID
     * is returned with them.
     */
    public Optional<AccountKeys> publicKeys(String email, Instant now) {
        String project = email == null ? null : projectFromEmail(email);
        if (project == null) {
            return Optional.empty();
        }
        return withPolicyLocks(accountPolicyResources(project, email), () -> {
            Optional<StoredServiceAccount> account = saStore.get(saKey(project, email));
            if (account.isEmpty()) {
                return Optional.empty();
            }
            Map<String, PublicKey> keys = new LinkedHashMap<>();
            for (StoredServiceAccountKey key : keyStore.scan(k -> k.startsWith(keyStoragePrefix(project, email)))) {
                boolean valid = (key.getValidAfterTime() == null
                        || !now.isBefore(Instant.parse(key.getValidAfterTime())))
                        && (key.getValidBeforeTime() == null || now.isBefore(Instant.parse(key.getValidBeforeTime())));
                if (valid && key.getPublicKeyData() != null) {
                    keys.put(key.getKeyId(), publicKey(key.getPublicKeyData()));
                }
            }
            signingKeyStore.get(signingKeyStorageKey(project, email))
                    .ifPresent(key -> keys.put(key.getKeyId(), signingPublicKey(key)));
            return Optional.of(new AccountKeys(account.get().getUniqueId(), keys));
        });
    }

    /** The keys that sign for an account, and the unique ID of the account they belong to. */
    public record AccountKeys(String uniqueId, Map<String, PublicKey> keys) {}

    private static PublicKey signingPublicKey(StoredSigningKey key) {
        try {
            KeyFactory factory = KeyFactory.getInstance("RSA");
            PrivateKey privateKey = factory.generatePrivate(
                    new PKCS8EncodedKeySpec(Base64.getDecoder().decode(key.getPrivateKey())));
            if (!(privateKey instanceof RSAPrivateCrtKey crt)) {
                throw GcpException.internal("Stored signing key has no public exponent: " + key.getKeyId());
            }
            return factory.generatePublic(new RSAPublicKeySpec(crt.getModulus(), crt.getPublicExponent()));
        } catch (GeneralSecurityException e) {
            throw GcpException.internal("Stored signing key is unreadable: " + e.getMessage());
        }
    }

    private static PublicKey publicKey(String publicKeyData) {
        String pem = new String(Base64.getDecoder().decode(publicKeyData), StandardCharsets.UTF_8);
        String body = pem.replace("-----BEGIN PUBLIC KEY-----", "")
                .replace("-----END PUBLIC KEY-----", "")
                .replaceAll("\\s", "");
        try {
            return KeyFactory.getInstance("RSA").generatePublic(new X509EncodedKeySpec(Base64.getDecoder().decode(body)));
        } catch (GeneralSecurityException e) {
            throw GcpException.internal("Stored service account public key is unreadable: " + e.getMessage());
        }
    }

    // Also drops keys left in storage by an older account with the same email.
    private void deleteAccountKeys(String project, String email) {
        String prefix = keyStoragePrefix(project, email);
        List<String> stale = keyStore.keys().stream().filter(k -> k.startsWith(prefix)).toList();
        stale.forEach(keyStore::delete);
    }

    public void deleteKey(String project, String emailOrId, String keyId) {
        ServiceAccountRef ref = resolve(project, emailOrId);
        String storageKey = keyStorageKey(ref.project(), ref.email(), keyId);
        keyStore.get(storageKey).orElseThrow(() -> missingKey(project, emailOrId, keyId));
        keyStore.delete(storageKey);
        LOG.debugf("deleteKey project=%s email=%s keyId=%s", ref.project(), ref.email(), keyId);
    }

    /** As documented for {@code projects/-/serviceAccounts/{account}/keys/{KEY_ID}} in iam-v1. */
    private static GcpException missingKey(String project, String emailOrId, String keyId) {
        if (WILDCARD_PROJECT.equals(project)) {
            return GcpException.permissionDenied("Permission denied on resource (or it may not exist): "
                    + "projects/-/serviceAccounts/" + emailOrId + "/keys/" + keyId);
        }
        return GcpException.notFound("Key not found: " + keyId);
    }

    /** IAM v1 {@code serviceAccounts.signBlob}: the response names the signature {@code signature}. */
    public Map<String, String> signBlob(String project, String emailOrId, String bytesToSignBase64) {
        SignedBytes signed = sign(project, emailOrId, ProtoJsonBytes.decode(bytesToSignBase64, "bytesToSign"));
        return Map.of("keyId", signed.keyId(), "signature", Base64.getEncoder().encodeToString(signed.signature()));
    }

    public record SignedBytes(String keyId, byte[] signature) {}

    /**
     * Signs {@code data} with RSASSA-PKCS1-v1_5 SHA-256 using the service account's Google-managed
     * key, which is created on first use and kept until the account is deleted.
     */
    public SignedBytes sign(String project, String emailOrId, byte[] data) {
        return sign(project, emailOrId, keyId -> data);
    }

    /**
     * Like {@link #sign(String, String, byte[])}, for input that names the signing key (a JWT header's
     * {@code kid}): {@code input} gets the id of the key that then signs what it returns.
     */
    public SignedBytes sign(String project, String emailOrId, Function<String, byte[]> input) {
        return signAs(project, emailOrId, (account, keyId) -> input.apply(keyId));
    }

    /**
     * Like {@link #sign(String, String, Function)}, for input that also names the account (a JWT's
     * claims). The account and the key are read together under the lock deletion takes, so input
     * never describes a different account from the one whose key signs it, and a unique id cannot
     * reach an account that replaced the one it named.
     */
    public SignedBytes signAs(String project, String emailOrId,
                              BiFunction<StoredServiceAccount, String, byte[]> input) {
        ServiceAccountRef ref = resolve(project, emailOrId);
        StoredServiceAccount account;
        StoredSigningKey key;
        synchronized (signingKeyLock) {
            account = saStore.get(saKey(ref.project(), ref.email()))
                    .filter(found -> namesAccount(emailOrId, found))
                    .orElseThrow(() -> GcpException.notFound("Service account not found: " + emailOrId));
            // Every signing route (IAM v1 signBlob, IAM Credentials signBlob, signJwt and generateIdToken)
            // comes through here, so a disabled account signs nothing on any of them.
            if (account.isDisabled() && config != null
                    && config.services().iam().authorizationMode() == EmulatorConfig.IamAuthorizationMode.ENFORCE) {
                throw CredentialAuthenticationException.accountStateInvalid();
            }
            key = signingKey(ref);
        }
        return sign(key, input.apply(account, key.getKeyId()));
    }

    /**
     * Signs with the emulator's own key rather than a service account's, for tokens the emulator
     * issues on behalf of an account that need not exist here. {@code input} gets the key id.
     */
    public SignedBytes signWithPlatformKey(Function<String, byte[]> input) {
        StoredSigningKey key;
        synchronized (signingKeyLock) {
            key = signingKeyStore.get(PLATFORM_SIGNING_KEY).orElseGet(() -> {
                StoredSigningKey created = newSigningKey();
                signingKeyStore.put(PLATFORM_SIGNING_KEY, created);
                return created;
            });
        }
        return sign(key, input.apply(key.getKeyId()));
    }

    private static SignedBytes sign(StoredSigningKey key, byte[] data) {
        try {
            PrivateKey privateKey = KeyFactory.getInstance("RSA")
                    .generatePrivate(new PKCS8EncodedKeySpec(Base64.getDecoder().decode(key.getPrivateKey())));
            Signature signer = Signature.getInstance("SHA256withRSA");
            signer.initSign(privateKey);
            signer.update(data);
            return new SignedBytes(key.getKeyId(), signer.sign());
        } catch (GeneralSecurityException e) {
            throw GcpException.internal("Signing failed: " + e.getMessage());
        }
    }

    /** The id of the key {@link #sign} uses, creating the key if the account has not signed yet. */
    public String signingKeyId(String project, String emailOrId) {
        return signingKey(resolve(project, emailOrId)).getKeyId();
    }

    /** The account's signing key, created if missing; the account is checked under the lock deletion takes. */
    private StoredSigningKey signingKey(ServiceAccountRef ref) {
        String storageKey = signingKeyStorageKey(ref.project(), ref.email());
        synchronized (signingKeyLock) {
            saStore.get(saKey(ref.project(), ref.email()))
                    .orElseThrow(() -> GcpException.notFound("Service account not found: " + ref.email()));
            Optional<StoredSigningKey> existing = signingKeyStore.get(storageKey);
            if (existing.isPresent()) {
                return existing.get();
            }
            StoredSigningKey created = newSigningKey();
            signingKeyStore.put(storageKey, created);
            LOG.debugf("created signing key project=%s email=%s keyId=%s", ref.project(), ref.email(), created.getKeyId());
            return created;
        }
    }

    private static StoredSigningKey newSigningKey() {
        KeyPairGenerator generator;
        try {
            generator = KeyPairGenerator.getInstance("RSA");
        } catch (NoSuchAlgorithmException e) {
            throw GcpException.internal("Key generation failed: " + e.getMessage());
        }
        generator.initialize(2048);
        KeyPair keyPair = generator.generateKeyPair();
        byte[] keyIdBytes = new byte[20];
        ThreadLocalRandom.current().nextBytes(keyIdBytes);
        return new StoredSigningKey(HexFormat.of().formatHex(keyIdBytes),
                Base64.getEncoder().encodeToString(keyPair.getPrivate().getEncoded()));
    }

    private static String signingKeyStorageKey(String project, String email) {
        return "signing-key:" + project + ":" + email;
    }

    // ── Helpers ────────────────────────────────────────────────────────────────

    private record ServiceAccountRef(String project, String email) {}

    /**
     * Resolves the owning project and email of a service account. With the {@code -} project
     * wildcard a missing account is reported as PERMISSION_DENIED, as documented for
     * {@code projects/-/serviceAccounts/{EMAIL_ADDRESS|UNIQUE_ID}} in iam-v1.
     */
    private ServiceAccountRef resolve(String project, String emailOrId) {
        if (!WILDCARD_PROJECT.equals(project)) {
            if (isUniqueId(emailOrId)) {
                String prefix = "sa:" + project + ":";
                Optional<ServiceAccountRef> byUniqueId = saStore.scan(k -> k.startsWith(prefix)).stream()
                        .filter(sa -> emailOrId.equals(sa.getUniqueId()))
                        .findFirst()
                        .map(sa -> new ServiceAccountRef(project, sa.getEmail()));
                if (byUniqueId.isPresent()) {
                    return byUniqueId.get();
                }
            }
            return new ServiceAccountRef(project, resolveEmail(project, emailOrId));
        }
        String owner = projectFromEmail(emailOrId);
        if (owner != null && saStore.get(saKey(owner, emailOrId)).isPresent()) {
            return new ServiceAccountRef(owner, emailOrId);
        }
        return saStore.scan(k -> k.startsWith("sa:")).stream()
                .filter(sa -> emailOrId.equals(sa.getEmail()) || emailOrId.equals(sa.getUniqueId()))
                .findFirst()
                .map(sa -> new ServiceAccountRef(sa.getProjectId(), sa.getEmail()))
                .orElseThrow(() -> GcpException.permissionDenied(
                        "Permission denied on resource (or it may not exist): projects/-/serviceAccounts/"
                                + emailOrId));
    }

    /** The project that owns an account addressed with the {@code -} project wildcard. */
    Optional<String> owningProject(String emailOrId) {
        try {
            return Optional.of(resolve(WILDCARD_PROJECT, emailOrId).project());
        } catch (GcpException expected) {
            // An account that does not exist has no owner.
            return Optional.empty();
        }
    }

    /**
     * Whether {@code emailOrId} still names {@code account}: a unique id must match it, unless the
     * address resolved through the account-ID fallback for an all-digit account ID.
     */
    private static boolean namesAccount(String emailOrId, StoredServiceAccount account) {
        return !isUniqueId(emailOrId) || emailOrId.equals(account.getUniqueId())
                || account.getEmail().startsWith(emailOrId + "@");
    }

    // GCP account IDs must start with a letter, so an all-digit identifier is tried as a unique ID
    // first; accounts created here before that rule fall back to the account ID form.
    private static boolean isUniqueId(String emailOrId) {
        return !emailOrId.isEmpty() && emailOrId.chars().allMatch(Character::isDigit);
    }

    // GCP unique IDs are 21-digit numbers. Random rather than sequential, so IDs stay unique
    // across restarts with persistent storage.
    private String newUniqueId() {
        Set<String> taken = saStore.scan(k -> k.startsWith("sa:")).stream()
                .map(StoredServiceAccount::getUniqueId)
                .collect(Collectors.toSet());
        String id;
        do {
            StringBuilder digits = new StringBuilder("1");
            for (int i = 0; i < 20; i++) {
                digits.append(ThreadLocalRandom.current().nextInt(10));
            }
            id = digits.toString();
        } while (taken.contains(id));
        return id;
    }

    private static String projectFromEmail(String email) {
        int at = email.indexOf('@');
        if (at < 0 || !email.endsWith(SA_EMAIL_DOMAIN)) {
            return null;
        }
        return email.substring(at + 1, email.length() - SA_EMAIL_DOMAIN.length());
    }

    private static String resolveEmail(String project, String emailOrId) {
        return emailOrId.contains("@") ? emailOrId : emailOrId + "@" + project + ".iam.gserviceaccount.com";
    }

    private static String saKey(String project, String email) {
        return "sa:" + project + ":" + email;
    }

    /**
     * The stored policy of {@code resource}. A project policy set through {@code projects/{number}} before
     * numbers resolved to IDs is still stored under the number; it is read from there until the next write
     * moves it to the ID. Nothing writes number keys any more, so reading one needs no lock of its own.
     */
    private Optional<StoredPolicy> storedPolicy(String resource) {
        Optional<StoredPolicy> policy = policyStore.get(policyKey(resource));
        return policy.isPresent() ? policy : numberKeyedPolicy(resource).flatMap(policyStore::get);
    }

    private Optional<String> numberKeyedPolicy(String resource) {
        if (projects == null || !resource.startsWith("projects/") || resource.indexOf('/', "projects/".length()) >= 0) {
            return Optional.empty();
        }
        String projectId = resource.substring("projects/".length());
        return projects.find(projectId)
                .map(ProjectRecord::getProjectNumber)
                .filter(number -> number != null && !number.equals(projectId))
                .map(number -> policyKey("projects/" + number));
    }

    /** A project policy is stored under the project ID, whether the request names the ID or the number. */
    private String canonicalProjectName(String resource) {
        if (projects == null) {
            return resource;
        }
        String canonical = projects.canonicalProjectName(resource);
        // GCP returns pool names with the project number, but the REST and shared gRPC policy
        // methods must share one key. Store the pool policy under the project-ID spelling.
        if (canonical != null && WORKLOAD_IDENTITY_POOL_POLICY.matcher(canonical).matches()) {
            return projects.canonicalResourceName(canonical);
        }
        return canonical;
    }

    private static String policyKey(String resource) {
        return "policy:" + resource;
    }

    private static String keyStorageKey(String project, String email, String keyId) {
        return keyStoragePrefix(project, email) + keyId;
    }

    private static String keyStoragePrefix(String project, String email) {
        return "key:" + project + ":" + email + ":";
    }
}
