package io.floci.gcp.core.storage;

import io.floci.core.storage.StorageSettings;
import io.floci.core.storage.WalDialect;
import io.floci.gcp.config.EmulatorConfig;

/**
 * floci-core's {@link StorageSettings}, read from floci-gcp's {@code floci-gcp.storage.*}
 * configuration. floci-gcp has no per-service storage mode or flush interval, so every hybrid
 * store flushes on core's default interval (5 seconds, as before).
 */
final class EmulatorStorageSettings implements StorageSettings {

    static final String CONFIG_PREFIX = "floci-gcp";

    private final EmulatorConfig config;

    EmulatorStorageSettings(EmulatorConfig config) {
        this.config = config;
    }

    @Override
    public String persistentPath() {
        return config.storage().persistentPath();
    }

    @Override
    public String mode() {
        return config.storage().mode();
    }

    @Override
    public long walCompactionIntervalMs() {
        return config.storage().wal().compactionIntervalMs();
    }

    @Override
    public WalDialect walDialect() {
        return WalDialect.PUT_DELETE;
    }

    @Override
    public String configPrefix() {
        return CONFIG_PREFIX;
    }
}
