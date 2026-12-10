package io.floci.gcp.services.iam.authorization;

import com.google.cloud.audit.AuthorizationInfo.PermissionType;
import io.floci.gcp.core.common.JacksonConfig;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * How one call is recorded in Cloud Audit Logs: the audited service and method, the resource the
 * entry names, its monitored resource, and the request as the entry shows it (with its {@code @type}).
 *
 * @param logParent the resource that owns the audit log, such as {@code projects/my-project}
 * @param policyResource the IAM policy a SetIamPolicy call changes, or null; the policy its write
 *        replaced and the policy it stored give the entry's {@code policyDelta} and {@code response}
 * @param resourceAttributes the {@code service}, {@code name} and {@code type} of each
 *        {@code authorizationInfo[].resourceAttributes}, or null to take them from the permission check
 * @param permissionType the type of the permission the method checks: {@code ADMIN_WRITE} methods write
 *        Admin Activity entries, the other types Data Access entries when the policy's auditConfigs enable them
 * @param otherPermissionTypes the permissions of another type the method also checks, by permission; each of
 *        their types enables its Data Access entry too, and names their {@code authorizationInfo[]}
 * @param auditConfigService the service whose auditConfigs enable the method's Data Access entries, which
 *        is {@code serviceName} unless the service's logs are enabled through another one
 */
public record AuditedMethod(String serviceName, String methodName, String resourceName, String logParent,
        String resourceType, Map<String, String> resourceLabels, Map<String, Object> request,
        String policyResource, Map<String, String> resourceAttributes, PermissionType permissionType,
        Map<String, PermissionType> otherPermissionTypes, String auditConfigService) {

    private static final ObjectMapper JSON = JacksonConfig.jsonMapper();

    /** An Admin Activity method. */
    public AuditedMethod(String serviceName, String methodName, String resourceName, String logParent,
            String resourceType, Map<String, String> resourceLabels, Map<String, Object> request,
            String policyResource) {
        this(serviceName, methodName, resourceName, logParent, resourceType, resourceLabels, request, policyResource,
                PermissionType.ADMIN_WRITE);
    }

    /** A method whose {@code authorizationInfo[].resourceAttributes} come from its permission checks. */
    public AuditedMethod(String serviceName, String methodName, String resourceName, String logParent,
            String resourceType, Map<String, String> resourceLabels, Map<String, Object> request,
            String policyResource, PermissionType permissionType) {
        this(serviceName, methodName, resourceName, logParent, resourceType, resourceLabels, request, policyResource,
                null, permissionType);
    }

    /** A method of one permission type, whose Data Access entries its own service's auditConfigs enable. */
    public AuditedMethod(String serviceName, String methodName, String resourceName, String logParent,
            String resourceType, Map<String, String> resourceLabels, Map<String, Object> request,
            String policyResource, Map<String, String> resourceAttributes, PermissionType permissionType) {
        this(serviceName, methodName, resourceName, logParent, resourceType, resourceLabels, request, policyResource,
                resourceAttributes, permissionType, Map.of(), serviceName);
    }

    /** The type of a permission the method checks. */
    public PermissionType permissionType(String permission) {
        return otherPermissionTypes.getOrDefault(permission, permissionType);
    }

    /** The log types that enable the method's Data Access entry: any one of them is enough. */
    public Set<PermissionType> logTypes() {
        Set<PermissionType> types = EnumSet.of(permissionType);
        types.addAll(otherPermissionTypes.values());
        return types;
    }

    /** A request object typed {@code type.googleapis.com/<protoType>}, starting from the given JSON fields. */
    public static Map<String, Object> request(String protoType, JsonNode fields) {
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("@type", "type.googleapis.com/" + protoType);
        if (fields != null && fields.isObject()) {
            request.putAll(JSON.convertValue(fields, new TypeReference<Map<String, Object>>() {}));
        }
        return request;
    }

    /** A JSON value as plain Java objects, or null. */
    public static Object value(JsonNode node) {
        return node == null || node.isMissingNode() || node.isNull() ? null : JSON.convertValue(node, Object.class);
    }
}
