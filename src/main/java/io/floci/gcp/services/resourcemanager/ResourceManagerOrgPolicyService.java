package io.floci.gcp.services.resourcemanager;

import io.floci.core.storage.StorageBackend;
import io.floci.core.storage.StorageFactory;
import io.floci.gcp.core.common.GcpException;
import io.floci.gcp.core.common.ProjectRegistry;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.type.TypeReference;

import java.nio.ByteBuffer;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Cloud Resource Manager v1 organization policies on projects: {@code setOrgPolicy},
 * {@code getOrgPolicy}, {@code listOrgPolicies} and {@code clearOrgPolicy}. A policy is stored
 * as sent and read back; constraints are not enforced, and no constraint catalog is checked.
 * One policy exists per project and constraint, keyed {@code projects/{projectId}/orgPolicies/{constraint}}:
 * a project ID never contains a slash, so the constraint is everything after the fixed prefix.
 */
@ApplicationScoped
public class ResourceManagerOrgPolicyService {

    private static final Logger LOG = Logger.getLogger(ResourceManagerOrgPolicyService.class);

    private static final String INVALID_ARGUMENT = "Request contains an invalid argument.";

    private final StorageBackend<String, Map<String, Object>> policies;
    private final ProjectRegistry projects;

    @Inject
    public ResourceManagerOrgPolicyService(StorageFactory storageFactory, ProjectRegistry projects) {
        this(storageFactory.createGlobal("resourcemanager", "resourcemanager-org-policies.json",
                new TypeReference<Map<String, Map<String, Object>>>() {}), projects);
    }

    ResourceManagerOrgPolicyService(StorageBackend<String, Map<String, Object>> policies, ProjectRegistry projects) {
        this.policies = policies;
        this.projects = projects;
    }

    /**
     * Writes the request's policy for its constraint, replacing any earlier one, and assigns a new
     * {@code etag}. A supplied {@code etag} must match the stored policy's; without one the write is
     * unconditional. Synchronized with {@link #clearOrgPolicy} so the comparison and the write are atomic.
     */
    @SuppressWarnings("unchecked")
    public synchronized Map<String, Object> setOrgPolicy(String project, Map<String, Object> body) {
        String projectId = projectIdOf(project);
        if (body == null || !(body.get("policy") instanceof Map<?, ?> policy)) {
            throw GcpException.invalidArgument(INVALID_ARGUMENT);
        }
        String constraint = constraintOf((Map<String, Object>) policy);
        Map<String, Object> stored = new LinkedHashMap<>((Map<String, Object>) policy);
        requireCurrentEtag(key(projectId, constraint), policy.get("etag"));
        stored.put("etag", newEtag());
        stored.put("updateTime", Instant.now().toString());
        policies.put(key(projectId, constraint), stored);
        LOG.infof("set org policy project=%s constraint=%s", projectId, constraint);
        return new LinkedHashMap<>(stored);
    }

    /** The stored policy, or a policy naming only the constraint when none is set. */
    public Map<String, Object> getOrgPolicy(String project, Map<String, Object> body) {
        String projectId = projectIdOf(project);
        String constraint = constraintOf(body);
        Map<String, Object> stored = policies.get(key(projectId, constraint)).orElse(null);
        if (stored != null) {
            return new LinkedHashMap<>(stored);
        }
        Map<String, Object> unset = new LinkedHashMap<>();
        unset.put("constraint", constraint);
        return unset;
    }

    /**
     * Every policy set on the project, ordered by constraint. {@code pageSize} and {@code pageToken} are ignored,
     * as the API documents.
     */
    public Map<String, Object> listOrgPolicies(String project) {
        String prefix = key(projectIdOf(project), "");
        List<Map<String, Object>> found = new ArrayList<>(policies.scan(key -> key.startsWith(prefix)));
        found.sort(Comparator.comparing(policy -> String.valueOf(policy.get("constraint"))));
        Map<String, Object> response = new LinkedHashMap<>();
        if (!found.isEmpty()) {
            response.put("policies", found);
        }
        return response;
    }

    /**
     * Removes the policy for the constraint. A supplied {@code etag} must match the stored policy's; without
     * one the policy is cleared whatever its version, and clearing a constraint with no policy succeeds.
     */
    public synchronized void clearOrgPolicy(String project, Map<String, Object> body) {
        String projectId = projectIdOf(project);
        String constraint = constraintOf(body);
        requireCurrentEtag(key(projectId, constraint), body.get("etag"));
        policies.delete(key(projectId, constraint));
        LOG.infof("clear org policy project=%s constraint=%s", projectId, constraint);
    }

    private void requireCurrentEtag(String key, Object supplied) {
        if (supplied == null || "".equals(supplied)) {
            return;
        }
        Object current = policies.get(key).map(policy -> policy.get("etag")).orElse(null);
        if (!supplied.equals(current)) {
            throw GcpException.aborted("There were concurrent policy changes. Please retry the whole "
                    + "read-modify-write with exponential backoff.");
        }
    }

    private String projectIdOf(String project) {
        if (project == null || project.isBlank()) {
            throw GcpException.invalidArgument("Project ID is required.");
        }
        return projects.require(project).getProjectId();
    }

    private static String constraintOf(Map<String, Object> source) {
        Object constraint = source != null ? source.get("constraint") : null;
        if (!(constraint instanceof String name) || name.isBlank()) {
            throw GcpException.invalidArgument(INVALID_ARGUMENT);
        }
        return name;
    }

    private static String key(String projectId, String constraint) {
        return "projects/" + projectId + "/orgPolicies/" + constraint;
    }

    private static String newEtag() {
        return Base64.getEncoder().encodeToString(
                ByteBuffer.allocate(Long.BYTES).putLong(UUID.randomUUID().getLeastSignificantBits()).array());
    }
}
