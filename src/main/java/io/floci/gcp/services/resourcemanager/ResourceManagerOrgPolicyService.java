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
import java.util.Arrays;
import java.util.Base64;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Cloud Resource Manager v1 organization policies on projects: {@code setOrgPolicy},
 * {@code getOrgPolicy}, {@code listOrgPolicies} and {@code clearOrgPolicy}. A policy is checked
 * against the shape of the API's {@code Policy}, stored as sent and read back; constraints are not
 * enforced, and no constraint catalog is checked.
 * One policy exists per project and constraint, keyed {@code projects/{projectId}/orgPolicies/{constraint}}:
 * a project ID never contains a slash, so the constraint is everything after the fixed prefix.
 */
@ApplicationScoped
public class ResourceManagerOrgPolicyService {

    private static final Logger LOG = Logger.getLogger(ResourceManagerOrgPolicyService.class);

    private static final String INVALID_ARGUMENT = "Request contains an invalid argument.";

    // The live service answers this etag for every constraint that has no policy on the project
    // (getOrgPolicy on several projects and constraints, 2026-12-15).
    private static final String UNSET_ETAG = "BwVUSr8Q7Ng=";
    // Measured on the live service (getOrgPolicy, 2026-12-15): constraints/A.B and constraints/custom.myRule
    // are accepted; a missing prefix or part, a second dot or slash, '_' and a trailing space are refused.
    private static final Pattern CONSTRAINT_NAME = Pattern.compile("constraints/[A-Za-z0-9]+\\.[A-Za-z0-9]+");

    private static final Set<String> POLICY_TYPES = Set.of("booleanPolicy", "listPolicy", "restoreDefault");
    private static final Set<String> POLICY_FIELDS = Set.of("version", "constraint", "etag", "updateTime");
    private static final Set<String> LIST_POLICY_FIELDS =
            Set.of("allowedValues", "deniedValues", "allValues", "suggestedValue", "inheritFromParent");
    private static final Set<String> ALL_VALUES = Set.of("ALL_VALUES_UNSPECIFIED", "ALLOW", "DENY");
    private static final Pattern SNAKE_CASE = Pattern.compile("_([a-z])");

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
        Map<String, Object> stored = requirePolicyShape(policy);
        requireCurrentEtag(key(projectId, constraint), policy.get("etag"), "policy.etag");
        stored.put("etag", newEtag());
        stored.put("updateTime", Instant.now().toString());
        policies.put(key(projectId, constraint), stored);
        LOG.infof("set org policy project=%s constraint=%s", projectId, constraint);
        return new LinkedHashMap<>(stored);
    }

    /** The stored policy, or only the constraint and {@link #UNSET_ETAG} when none is set. */
    public Map<String, Object> getOrgPolicy(String project, Map<String, Object> body) {
        String projectId = projectIdOf(project);
        String constraint = constraintOf(body);
        Map<String, Object> stored = policies.get(key(projectId, constraint)).orElse(null);
        if (stored != null) {
            return new LinkedHashMap<>(stored);
        }
        Map<String, Object> unset = new LinkedHashMap<>();
        unset.put("constraint", constraint);
        unset.put("etag", UNSET_ETAG);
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
     * Version 0.17.0 stored policies under malformed names, so a name that is stored can always be cleared.
     */
    public synchronized void clearOrgPolicy(String project, Map<String, Object> body) {
        String projectId = projectIdOf(project);
        boolean stored = body != null && body.get("constraint") instanceof String name
                && policies.get(key(projectId, name)).isPresent();
        String constraint = stored ? (String) body.get("constraint") : constraintOf(body);
        requireCurrentEtag(key(projectId, constraint), body.get("etag"), "etag");
        policies.delete(key(projectId, constraint));
        LOG.infof("clear org policy project=%s constraint=%s", projectId, constraint);
    }

    /** An etag is a bytes field: it matches by its bytes, and {@link #UNSET_ETAG} matches when no policy is set. */
    private void requireCurrentEtag(String key, Object supplied, String field) {
        if (supplied == null || "".equals(supplied)) {
            return;
        }
        byte[] expected = decodeEtag(supplied, field);
        Object current = policies.get(key).map(policy -> policy.get("etag")).orElse(UNSET_ETAG);
        if (!Arrays.equals(expected, decodeEtag(current, field))) {
            throw GcpException.aborted("There were concurrent policy changes. Please retry the whole "
                    + "read-modify-write with exponential backoff.");
        }
    }

    /** Proto JSON reads a bytes field in the standard or the URL-safe base64 alphabet, with or without padding. */
    private static byte[] decodeEtag(Object value, String field) {
        if (!(value instanceof String etag)) {
            throw GcpException.invalidArgument("Invalid value at '" + field + "' (TYPE_BYTES), " + value);
        }
        try {
            return Base64.getDecoder().decode(etag.replace('-', '+').replace('_', '/'));
        } catch (IllegalArgumentException e) {
            throw GcpException.invalidArgument("Invalid value at '" + field
                    + "' (TYPE_BYTES), Base64 decoding failed for \"" + etag + "\"");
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
        String name = constraint instanceof String text ? text : "";
        if (!CONSTRAINT_NAME.matcher(name).matches()) {
            throw GcpException.invalidArgument(name + " constraint must be of the form: "
                            + "constraints/[service].[constraint name], e.g. constraints/serviceuser.services")
                    .withErrorInfo("INVALID_CONSTRAINT_NAME", "orgpolicy.googleapis.com", Map.of());
        }
        return name;
    }

    /**
     * Exactly one policy type, holding only the fields the API defines for it. Returns the policy under its JSON
     * field names with unset fields left out, which is what gets stored.
     */
    private static Map<String, Object> requirePolicyShape(Map<?, ?> policy) {
        Map<String, Object> normalized = new LinkedHashMap<>();
        int types = 0;
        for (Map.Entry<String, Object> field : fieldsOf(policy).entrySet()) {
            String name = field.getKey();
            Object value = field.getValue();
            if (!POLICY_TYPES.contains(name)) {
                requireValid(POLICY_FIELDS.contains(name));
                if (value != null) {
                    requireValid("version".equals(name) ? isInteger(value) : value instanceof String);
                    normalized.put(name, value);
                }
            } else if (value != null) {
                requireValid(value instanceof Map<?, ?>);
                normalized.put(name, requireTypeShape(name, (Map<?, ?>) value));
                types++;
            }
        }
        requireValid(types == 1);
        return normalized;
    }

    private static Map<String, Object> requireTypeShape(String type, Map<?, ?> value) {
        Map<String, Object> fields = fieldsOf(value);
        switch (type) {
            case "booleanPolicy" -> {
                requireValid(fields.keySet().stream().allMatch("enforced"::equals));
                requireValid(fields.values().stream().allMatch(set -> set == null || set instanceof Boolean));
            }
            case "listPolicy" -> requireListPolicyShape(fields);
            default -> requireValid(fields.isEmpty());
        }
        fields.values().removeIf(Objects::isNull);
        return fields;
    }

    /** Proto JSON writes an int32 as a number or a numeric string. */
    private static boolean isInteger(Object value) {
        return value instanceof Integer || value instanceof String text && text.matches("-?[0-9]{1,9}");
    }

    private static void requireListPolicyShape(Map<String, Object> listPolicy) {
        requireValid(LIST_POLICY_FIELDS.containsAll(listPolicy.keySet()));
        listPolicy.values().removeIf(Objects::isNull);
        Object allValues = listPolicy.getOrDefault("allValues", "ALL_VALUES_UNSPECIFIED");
        requireValid(allValues instanceof String mode && ALL_VALUES.contains(mode));
        for (String member : List.of("allowedValues", "deniedValues")) {
            Object values = listPolicy.getOrDefault(member, List.of());
            requireValid(values instanceof List<?> list && list.stream().allMatch(String.class::isInstance));
            requireValid("ALL_VALUES_UNSPECIFIED".equals(allValues) || ((List<?>) values).isEmpty());
        }
        requireValid(listPolicy.getOrDefault("suggestedValue", "") instanceof String);
        requireValid(listPolicy.getOrDefault("inheritFromParent", false) instanceof Boolean);
    }

    /**
     * The message's fields under their JSON names: proto JSON also reads the snake case ones, and a field given
     * under both is refused.
     */
    private static Map<String, Object> fieldsOf(Map<?, ?> message) {
        Map<String, Object> fields = new LinkedHashMap<>();
        message.forEach((name, value) -> {
            String jsonName = SNAKE_CASE.matcher(String.valueOf(name))
                    .replaceAll(match -> match.group(1).toUpperCase(Locale.ROOT));
            requireValid(!fields.containsKey(jsonName));
            fields.put(jsonName, value);
        });
        return fields;
    }

    private static void requireValid(boolean valid) {
        if (!valid) {
            throw GcpException.invalidArgument(INVALID_ARGUMENT);
        }
    }

    private static String key(String projectId, String constraint) {
        return "projects/" + projectId + "/orgPolicies/" + constraint;
    }

    private static String newEtag() {
        return Base64.getEncoder().encodeToString(
                ByteBuffer.allocate(Long.BYTES).putLong(UUID.randomUUID().getLeastSignificantBits()).array());
    }
}
