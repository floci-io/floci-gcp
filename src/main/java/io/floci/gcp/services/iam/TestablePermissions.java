package io.floci.gcp.services.iam;

import io.floci.gcp.core.common.GcpException;

import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/** The check of the permissions in a testIamPermissions request. Pub/Sub and Bigtable answer with the same texts. */
public final class TestablePermissions {

    private static final Pattern FORMAT = Pattern.compile("\\w+\\.\\w+\\.\\w+");

    private TestablePermissions() {}

    /** Refuses the first requested permission that is not one of {@code testable}. */
    public static void require(Set<String> testable, List<String> requested) {
        for (String permission : requested) {
            if (!FORMAT.matcher(permission).matches()) {
                throw GcpException.invalidArgument("The permission " + permission + " is invalid.");
            }
            if (!testable.contains(permission)) {
                throw GcpException.invalidArgument("Permission " + permission + " is not valid for this resource.");
            }
        }
    }
}
