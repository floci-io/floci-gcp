package io.floci.gcp.config;

import io.floci.core.identity.EmulatorIdentity;
import io.floci.core.storage.WalDialect;

import java.nio.file.Path;

/** floci-gcp as floci-core sees it. Listed in {@code META-INF/services/io.floci.core.identity.EmulatorIdentity}. */
public final class GcpIdentity implements EmulatorIdentity {

    @Override
    public String configPrefix() {
        return "floci-gcp";
    }

    @Override
    public Path defaultInitHookRoot() {
        return Path.of("/etc/floci-gcp/init");
    }

    @Override
    public WalDialect walDialect() {
        return WalDialect.PUT_DELETE;
    }
}
