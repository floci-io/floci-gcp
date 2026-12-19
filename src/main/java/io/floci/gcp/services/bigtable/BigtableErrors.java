package io.floci.gcp.services.bigtable;

import io.floci.gcp.core.common.GcpException;

/**
 * Every Bigtable error in one place. Codes follow the protos and AIP-193; messages follow Google's Bigtable
 * emulator where its code matches. Errors a live Bigtable session settled (2026-12-13) use its code and message.
 */
final class BigtableErrors {

    private BigtableErrors() {
    }

    static GcpException tableNotFound(String name) {
        return GcpException.notFound("table \"" + name + "\" not found");
    }

    static GcpException tableAlreadyExists(String name) {
        return GcpException.alreadyExists("table \"" + name + "\" already exists");
    }

    static GcpException tableProtected(String name) {
        return GcpException.failedPrecondition("table \"" + name + "\" is protected from deletion");
    }

    static GcpException familyProtected(String name, String family) {
        return GcpException.failedPrecondition(
                "cannot drop family \"" + family + "\": table \"" + name + "\" is protected from deletion");
    }

    static GcpException familyNotFound(String family) {
        return GcpException.notFound("no such family \"" + family + "\"");
    }

    static GcpException familyAlreadyExists(String family) {
        return GcpException.alreadyExists("family \"" + family + "\" already exists");
    }

    /** A mutation's family is not in the table. NOT_FOUND per AIP-193; the emulator answers UNKNOWN. */
    static GcpException unknownFamily(String family) {
        return GcpException.notFound("unknown family \"" + family + "\"");
    }

    static GcpException invalidArgument(String message) {
        return GcpException.invalidArgument(message);
    }

    static GcpException failedPrecondition(String message) {
        return GcpException.failedPrecondition(message);
    }

    static GcpException unimplemented(String message) {
        return GcpException.unimplemented(message);
    }
}
