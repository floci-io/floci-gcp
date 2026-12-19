package io.floci.gcp.core.storage;

import io.floci.core.config.ConfigStorageSettings;
import io.floci.gcp.config.EmulatorConfig;

import java.time.Duration;
import java.util.Optional;

/**
 * floci-core's storage settings plus floci-gcp's per-service overrides. Only Bigtable can override the storage mode
 * and hybrid flush interval, under {@code floci-gcp.storage.services.bigtable}; every other store uses the global
 * {@code floci-gcp.storage.mode} and {@code floci-gcp.storage.hybrid.flush-interval}.
 */
final class EmulatorStorageSettings extends ConfigStorageSettings {

    /** The service name Bigtable's stores pass to the {@code StorageFactory}, as in the config key. */
    static final String BIGTABLE = "bigtable";

    private final EmulatorConfig config;

    EmulatorStorageSettings(EmulatorConfig config) {
        super(config);
        this.config = config;
    }

    @Override
    public Optional<String> serviceMode(String service) {
        if (!BIGTABLE.equals(service)) {
            return Optional.empty();
        }
        return config.storage().services().bigtable().mode();
    }

    @Override
    public Optional<Duration> serviceFlushInterval(String service) {
        if (!BIGTABLE.equals(service)) {
            return Optional.empty();
        }
        return config.storage().services().bigtable().flushInterval();
    }
}
