package io.floci.gcp.services.clouddns;

import io.floci.gcp.core.common.GcpException;

/** The error messages and legacy {@code errors[].reason} values Cloud DNS v1 answers with. */
final class CloudDnsErrors {

    private CloudDnsErrors() {}

    static GcpException notFound(String field, String resource) {
        return GcpException.notFound("The '" + field + "' resource named '" + resource + "' does not exist.");
    }

    static GcpException alreadyExists(String field, String resource) {
        return GcpException.alreadyExists("The resource '" + field + "' named '" + resource + "' already exists");
    }

    static GcpException invalid(String field, Object value) {
        return GcpException.invalidArgument("Invalid value for '" + field + "': '" + value + "'");
    }

    static GcpException required(String field) {
        return GcpException.invalidArgument("The '" + field + "' parameter is required but was missing.")
                .withReason("required");
    }

    static GcpException preconditionNotMet(String field) {
        return GcpException.conditionNotMet("Precondition not met for '" + field + "'");
    }

    static GcpException zoneNotEmpty(String zone) {
        return GcpException.failedPrecondition("The resource named '" + zone
                        + "' cannot be deleted because it contains one or more 'resource records'.")
                .withReason("containerNotEmpty");
    }

    static GcpException cnameConflict(String field, String name) {
        return GcpException.invalidArgument("The resource record set '" + field
                        + "' is invalid because the DNS name '" + name
                        + "' has a resource record set of the type 'CNAME'. A DNS name may have either one"
                        + " CNAME resource record set or resource record sets of other types, but not both.")
                .withReason("cnameResourceRecordSetConflict");
    }
}
