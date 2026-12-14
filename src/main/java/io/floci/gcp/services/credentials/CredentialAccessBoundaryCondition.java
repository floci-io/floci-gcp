package io.floci.gcp.services.credentials;

import io.quarkus.runtime.annotations.RegisterForReflection;

/**
 * One {@code ||} alternative of a CAB {@code availabilityCondition}: the attribute it tests and the
 * literal its {@code startsWith} compares against, kept as written.
 */
@RegisterForReflection
public record CredentialAccessBoundaryCondition(Kind kind, String prefix) {

    public enum Kind {
        /** {@code resource.name.startsWith(prefix)}. */
        RESOURCE_NAME,
        /** {@code api.getAttribute('storage.googleapis.com/objectListPrefix', '').startsWith(prefix)}. */
        LIST_PREFIX
    }

    public static CredentialAccessBoundaryCondition resourceName(String prefix) {
        return new CredentialAccessBoundaryCondition(Kind.RESOURCE_NAME, prefix);
    }

    public static CredentialAccessBoundaryCondition objectName(String bucket, String objectPrefix) {
        return resourceName(CredentialAccessBoundaryRule.objectResourceName(bucket, objectPrefix));
    }

    public static CredentialAccessBoundaryCondition listPrefix(String prefix) {
        return new CredentialAccessBoundaryCondition(Kind.LIST_PREFIX, prefix);
    }

    /**
     * {@code listPrefix} is the request's {@code objectListPrefix} attribute: the list prefix, or the
     * attribute's {@code ''} default for an unprefixed list and for every request that is not a list.
     */
    boolean matches(String resourceName, String listPrefix) {
        return switch (kind) {
            case RESOURCE_NAME -> resourceName.startsWith(prefix);
            case LIST_PREFIX -> listPrefix.startsWith(prefix);
        };
    }
}
