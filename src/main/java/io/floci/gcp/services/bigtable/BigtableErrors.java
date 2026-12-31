package io.floci.gcp.services.bigtable;

import com.google.protobuf.ByteString;
import io.floci.gcp.core.common.GcpException;

/**
 * Every Bigtable error in one place. Codes follow the protos and AIP-193; messages follow Google's Bigtable
 * emulator where its code matches. Errors that live Bigtable sessions settled (2026-12-13, 2026-12-22) use their code
 * and message.
 */
final class BigtableErrors {

    private BigtableErrors() {
    }

    /** Bigtable's answer for a missing table on the data RPCs and on most admin RPCs. */
    static GcpException tableNotFound(String name) {
        return GcpException.notFound("Not found: " + name);
    }

    /**
     * Bigtable's answer for a missing table on DeleteTable, and on the view admin and policy RPCs for a missing view
     * or a view of a missing table; CreateAuthorizedView and ListAuthorizedViews name their missing table. Bigtable
     * names the project by its number, in braces; floci-gcp has no project numbers and names the resource as the
     * request did.
     */
    static GcpException failedToRead(String name) {
        return GcpException.notFound("Failed to read: " + name);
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

    /** Bigtable's answer for a mutation or rule of the wrong kind for its family, aggregate or not. */
    static GcpException familyTypeMismatch(String table, ByteString rowKey) {
        return invalidArgument("Error while mutating the row '" + rowKey.toStringUtf8() + "' (" + table
                + ") : Column family type mismatch");
    }

    /** A mutation's family is not in the table. NOT_FOUND per AIP-193; the emulator answers UNKNOWN. */
    static GcpException unknownFamily(String family) {
        return GcpException.notFound("unknown family \"" + family + "\"");
    }

    /** Bigtable's answer for a missing view on the data RPCs. */
    static GcpException authorizedViewNotFound(String name) {
        return GcpException.notFound("AuthorizedView " + name + " is not found.");
    }

    /** Bigtable's SetIamPolicy answer for a view of a missing table, where GetIamPolicy answers "Failed to read". */
    static GcpException viewTableNotFound() {
        return GcpException.notFound("Table not found");
    }

    static GcpException authorizedViewAlreadyExists(String name) {
        return GcpException.alreadyExists("authorized view \"" + name + "\" already exists");
    }

    static GcpException authorizedViewProtected(String name) {
        return GcpException.failedPrecondition("authorized view \"" + name + "\" is protected from deletion");
    }

    /** "The parent Table ... cannot be deleted if an AuthorizedView has this bit set" (table.proto). */
    static GcpException tableHasProtectedView(String name, String view) {
        return GcpException.failedPrecondition("table \"" + name + "\" cannot be deleted: authorized view \""
                + view + "\" is protected from deletion");
    }

    static GcpException etagMismatch(String name) {
        return GcpException.aborted("etag does not match the current etag of authorized view \"" + name + "\"");
    }

    static GcpException permissionDenied(String message) {
        return GcpException.permissionDenied(message);
    }

    static GcpException invalidArgument(String message) {
        return GcpException.invalidArgument(message);
    }

    static GcpException failedPrecondition(String message) {
        return GcpException.failedPrecondition(message);
    }

    /**
     * Bigtable's error for a row whose cells, as the read returns them, pass the 256 MiB row read limit. {@code read}
     * names what is read, such as {@code table 'projects/p/instances/i/tables/t'}; like Bigtable, the message rounds
     * the size to the nearest MiB.
     */
    static GcpException rowTooLarge(String read, ByteString rowKey, long bytes) {
        return GcpException.failedPrecondition("Error while reading " + read + " : Read returned "
                + Math.round(bytes / (double) (1 << 20)) + "MiB from row '" + rowKey.toStringUtf8()
                + "' which exceeds the limit of 256MiB."
                + " Make sure you are setting an appropriate request filter to retrieve only recent versions and only"
                + " the columns you want. If columns are accumulating more versions than you need to read, you can"
                + " also create a garbage collection policy:"
                + " https://cloud.google.com/bigtable/docs/configuring-garbage-collection#versions");
    }

    static GcpException unimplemented(String message) {
        return GcpException.unimplemented(message);
    }
}
