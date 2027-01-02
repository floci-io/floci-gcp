package io.floci.gcp.services.iam.authorization;

import io.floci.gcp.config.EmulatorConfig;
import io.floci.gcp.core.common.GcpException;
import io.floci.gcp.services.iam.IamBinding;
import io.floci.gcp.services.iam.IamConditionEvaluator;
import io.floci.gcp.services.iam.IamPolicy;
import io.floci.gcp.services.iam.IamPolicyEvaluator;
import io.floci.gcp.services.iam.IamPolicyNormalizer;
import io.floci.gcp.services.iam.IamPrincipal;
import io.floci.gcp.services.iam.IamPrincipalResolver;
import io.floci.gcp.services.iam.IamResource;
import io.floci.gcp.services.iam.IamResourceHierarchy;
import io.floci.gcp.services.iam.IamRoleCatalog;
import io.floci.gcp.services.iam.IamService;
import io.floci.gcp.services.iam.model.StoredPolicy;
import io.quarkus.arc.Arc;
import io.quarkus.runtime.StartupEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;

/** Single decision point shared by every supported transport and testIamPermissions. */
@ApplicationScoped
public class IamAuthorizationService {
    private static final Logger LOG = Logger.getLogger(IamAuthorizationService.class);

    private final EmulatorConfig config;
    private final IamPrincipalResolver principals;
    private final IamPolicyEvaluator evaluator;
    private final IamResourceHierarchy hierarchy;
    private final IamRoleCatalog roles;
    private final IamConditionEvaluator conditions;
    private final IamService policies;
    private final IamAuthorizationRegistry registry;
    private final IamRequestIdentity identity;

    @Inject
    public IamAuthorizationService(EmulatorConfig config, IamPrincipalResolver principals,
            IamPolicyEvaluator evaluator, IamResourceHierarchy hierarchy, IamRoleCatalog roles,
            IamConditionEvaluator conditions, IamService policies, IamAuthorizationRegistry registry,
            IamRequestIdentity identity) {
        this.config = config;
        this.principals = principals;
        this.evaluator = evaluator;
        this.hierarchy = hierarchy;
        this.roles = roles;
        this.conditions = conditions;
        this.policies = policies;
        this.registry = registry;
        this.identity = identity;
    }

    public boolean enabled() {
        return config.services().iam().authorizationMode() == EmulatorConfig.IamAuthorizationMode.ENFORCE;
    }

    void onStart(@Observes StartupEvent event) {
        LOG.logf(enabled() ? Logger.Level.WARN : Logger.Level.INFO,
                "IAM authorization mode=%s; supported services=%s. "
                        + "Identity handling is service-specific; GCS bucket policies evaluate anonymous callers. "
                        + "Enforce mode covers IAM service-account/key and Workload Identity Pool/provider REST "
                        + "operations, IAM Credentials "
                        + "generateAccessToken/generateIdToken/signBlob/signJwt and service-account policies over REST/shared IAM gRPC, Cloud Run v2 service/revision REST and shared IAM gRPC, "
                        + "Cloud Scheduler job REST/gRPC, Cloud Logging project/organization sink REST/gRPC and ListLogEntries, "
                        + "Pub/Sub REST/gRPC, Secret Manager REST/gRPC, Resource Manager REST/project IAM gRPC, Cloud Billing project billingInfo get REST, "
                        + "Firebase Auth account REST, Cloud Bigtable table/authorized view admin and data gRPC, "
                        + "IAM project/organization custom-role REST management, and supported GCS REST "
                        + "bucket/object operations. Custom-role bindings grant their stored permissions except in GCS "
                        + "bucket policies. Cloud Run "
                        + "jobs/instances/worker pools/invocation, Cloud Billing billingInfo update, GCS ACLs and GCS gRPC are NOT enforced. "
                        + "GCS Credential Access Boundary checks remain active.",
                config.services().iam().authorizationMode(), registry.adapters().stream()
                        .map(IamAuthorizationAdapter::serviceName).sorted().toList());
    }

    public boolean applies(String authorization) {
        if (!enabled()) {
            return false;
        }
        IamPrincipalResolver.Resolution resolution = principals.resolve(authorization);
        return resolution.downscoped() || resolution.principal().isAuthenticated();
    }

    public boolean applies(String authorization, IamAuthorizationAdapter adapter) {
        if (!enabled()) {
            return false;
        }
        IamPrincipalResolver.Resolution resolution = principals.resolve(authorization);
        return resolution.downscoped() || adapter.requiresPolicyEvaluation(resolution.kind());
    }

    public void authorize(String authorization, IamAuthorizationAdapter adapter, IamOperation operation) {
        authorize(authorization, adapter, adapter.checks(operation));
    }

    public void authorizeCurrent(IamAuthorizationAdapter adapter, IamOperation operation) {
        authorize(currentAuthorization(), adapter, operation);
    }

    public void authorize(String authorization, IamAuthorizationAdapter adapter, IamPermissionCheck check) {
        authorize(authorization, adapter, List.of(check));
    }

    /** Attaching an identity delegates its permissions. The usual external caller bypass cannot authorize it. */
    public void requireActAs(IamResource account) {
        if (!enabled()) {
            return;
        }
        IamPrincipalResolver.Resolution caller = principals.resolve(currentAuthorization());
        if (caller.downscoped() || !caller.principal().isAuthenticated()
                || !allowed(caller.principal(), "iam.serviceAccounts.actAs", account)) {
            throw GcpException.permissionDenied("Permission iam.serviceAccounts.actAs denied on " + account.name());
        }
    }

    /** For trusted in-process service agents, never identities supplied by an HTTP or gRPC caller. */
    public void authorizeServicePrincipal(IamPrincipal principal, IamPermissionCheck check) {
        if (!principal.isAuthenticated() || !principal.member().startsWith("serviceAccount:")) {
            throw GcpException.permissionDenied("An internal service account principal is required");
        }
        if (enabled() && !allowed(principal, check.permission(), check.resource())) {
            throw GcpException.permissionDenied("Permission " + check.permission()
                    + " denied on " + check.resource().name());
        }
    }

    /** Holds each target and ancestor policy lock while a service authorizes and mutates state. */
    public <T> T withPolicyLocks(List<IamResource> resources, Supplier<T> action) {
        List<String> policyResources = resources.stream()
                .flatMap(resource -> hierarchy.policyResourcesFor(resource).stream())
                .distinct()
                .toList();
        return policies.withPolicyLocks(policyResources, action);
    }

    private void authorize(String authorization, IamAuthorizationAdapter adapter,
            List<IamPermissionCheck> checks) {
        if (!enabled()) {
            return;
        }
        IamPrincipalResolver.Resolution resolution = principals.resolve(authorization);
        boolean evaluate = adapter.requiresPolicyEvaluation(resolution.kind());
        if (resolution.downscoped() && !evaluate) {
            throw GcpException.permissionDenied("Downscoped tokens are only supported by the GCS Credential Access Boundary");
        }
        if (!evaluate) {
            return;
        }
        for (IamPermissionCheck check : checks) {
            if (!allowed(resolution.principal(), check.permission(), check.resource())) {
                throw adapter.permissionDenied(check);
            }
        }
    }

    /**
     * Validates a policy write against the service's binding constraints and, for each role-member
     * grant not already in {@code previous}, against the custom roles that can be bound there.
     * Grants kept from {@code previous} stay valid, as GCP keeps bindings to roles deleted later.
     */
    public void validatePolicyWrite(String resource, StoredPolicy previous, StoredPolicy policy) {
        if (!enabled()) {
            return;
        }
        Optional<IamAuthorizationAdapter> adapter = registry.resource(resource);
        if (adapter.isEmpty()) {
            return;
        }
        IamPolicy normalized = IamPolicyNormalizer.normalize(policy);
        adapter.get().validatePolicy(resource, normalized);
        Set<String> existing = grants(previous);
        for (IamBinding binding : normalized.bindings()) {
            if (!binding.members().stream().allMatch(member -> existing.contains(grant(binding.role(), member)))) {
                roles.requireBindable(binding.role(), resource);
            }
        }
    }

    private static Set<String> grants(StoredPolicy policy) {
        Set<String> grants = new HashSet<>();
        if (policy == null || policy.getBindings() == null) {
            return grants;
        }
        for (Map<String, Object> binding : policy.getBindings()) {
            if (binding.get("role") instanceof String role && binding.get("members") instanceof List<?> members) {
                members.forEach(member -> grants.add(grant(role, String.valueOf(member))));
            }
        }
        return grants;
    }

    private static String grant(String role, String member) {
        return role + "\n" + member;
    }

    /** Holds the target and ancestor policy locks while a service authorizes and mutates state. */
    public <T> T withPolicyLocks(IamResource resource, Supplier<T> action) {
        return policies.withPolicyLocks(hierarchy.policyResourcesFor(resource), action);
    }

    public List<String> testPermissions(String resource, List<String> requested) {
        String authorization = currentAuthorization();
        if (!enabled()) {
            return requested;
        }
        Optional<IamAuthorizationAdapter> adapter = registry.resource(resource);
        if (adapter.isEmpty()) {
            return requested;
        }
        IamResource target = adapter.get().requireResource(resource);
        return testPermissions(authorization, adapter.get(), target, requested);
    }

    /** The permissions of {@code requested} the current request's caller holds on {@code target}. */
    public List<String> testCurrentPermissions(IamAuthorizationAdapter adapter, IamResource target,
            List<String> requested) {
        return testPermissions(currentAuthorization(), adapter, target, requested);
    }

    public List<String> testPermissions(String authorization, IamAuthorizationAdapter adapter,
            IamResource target, List<String> requested) {
        if (!enabled()) {
            return requested;
        }
        IamPrincipalResolver.Resolution resolution = principals.resolve(authorization);
        boolean evaluate = adapter.requiresPolicyEvaluation(resolution.kind());
        if (resolution.downscoped() && !evaluate) {
            return List.of();
        }
        if (!evaluate) {
            return requested;
        }
        Map<String, IamPolicy> policyMap = loadPolicies(resolution.principal(), target);
        return requested.stream().filter(permission -> evaluator.isAllowed(
                resolution.principal(), permission, target, policyMap)).toList();
    }

    private String currentAuthorization() {
        if (Boolean.TRUE.equals(IamGrpcAuthorizationInterceptor.GRPC_REQUEST.get())) {
            return IamGrpcAuthorizationInterceptor.AUTHORIZATION.get();
        }
        return Arc.container().requestContext().isActive() ? identity.authorization() : null;
    }

    private boolean allowed(IamPrincipal principal, String permission, IamResource resource) {
        return evaluator.isAllowed(principal, permission, resource, loadPolicies(principal, resource));
    }

    private Map<String, IamPolicy> loadPolicies(IamPrincipal principal, IamResource resource) {
        Map<String, IamPolicy> result = new LinkedHashMap<>();
        for (String key : hierarchy.policyResourcesFor(resource)) {
            IamPolicy policy = IamPolicyNormalizer.normalize(policies.policyForEvaluation(key));
            registry.resource(key).ifPresent(adapter -> adapter.validatePolicy(key, policy));
            for (IamBinding binding : policy.bindings()) {
                if (!IamPolicyEvaluator.matchesPrincipal(principal, binding)) {
                    continue;
                }
                if (!roles.contains(binding.role(), key)) {
                    continue;
                }
                if (binding.condition() != null) {
                    conditions.validate(binding.condition());
                }
            }
            result.put(key, policy);
        }
        return result;
    }
}
