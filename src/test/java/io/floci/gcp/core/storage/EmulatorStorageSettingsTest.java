package io.floci.gcp.core.storage;

import io.floci.core.config.CoreStorageConfig;
import io.floci.core.storage.StorageFactory;
import io.floci.gcp.config.EmulatorConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class EmulatorStorageSettingsTest {

    @TempDir
    Path tempDir;

    @Test
    void bigtableModeOverridesTheGlobalModeOnlyForBigtable() {
        StorageFactory factory = factory("hybrid", Optional.of("wal"), Optional.empty());

        assertEquals("wal", factory.mode(EmulatorStorageSettings.BIGTABLE));
        assertEquals("hybrid", factory.mode("gcs"));
    }

    @Test
    void bigtableFollowsTheGlobalModeWhenItSetsNone() {
        StorageFactory factory = factory("hybrid", Optional.empty(), Optional.empty());

        assertEquals("hybrid", factory.mode(EmulatorStorageSettings.BIGTABLE));
    }

    @Test
    void bigtableFlushIntervalOverridesTheDefaultOnlyForBigtable() {
        StorageFactory factory = factory("hybrid", Optional.empty(), Optional.of(Duration.ofMillis(250)));

        assertEquals(250, factory.flushIntervalMs(EmulatorStorageSettings.BIGTABLE));
        assertEquals(5000, factory.flushIntervalMs("gcs"));
    }

    @Test
    void bigtableUsesTheDefaultFlushIntervalWhenItSetsNone() {
        StorageFactory factory = factory("hybrid", Optional.empty(), Optional.empty());

        assertEquals(5000, factory.flushIntervalMs(EmulatorStorageSettings.BIGTABLE));
    }

    private StorageFactory factory(String mode, Optional<String> bigtableMode, Optional<Duration> bigtableFlush) {
        EmulatorConfig config = mock(EmulatorConfig.class);
        EmulatorConfig.StorageConfig storage = mock(EmulatorConfig.StorageConfig.class);
        CoreStorageConfig.Hybrid hybrid = mock(CoreStorageConfig.Hybrid.class);
        EmulatorConfig.StorageServicesConfig services = mock(EmulatorConfig.StorageServicesConfig.class);
        EmulatorConfig.ServiceStorageConfig bigtable = mock(EmulatorConfig.ServiceStorageConfig.class);
        when(config.storage()).thenReturn(storage);
        when(storage.mode()).thenReturn(mode);
        when(storage.persistentPath()).thenReturn(tempDir.toString());
        when(storage.hybrid()).thenReturn(hybrid);
        when(hybrid.flushInterval()).thenReturn(Duration.ofSeconds(5));
        when(storage.services()).thenReturn(services);
        when(services.bigtable()).thenReturn(bigtable);
        when(bigtable.mode()).thenReturn(bigtableMode);
        when(bigtable.flushInterval()).thenReturn(bigtableFlush);
        return StorageFactoryProducer.newStorageFactory(config, null);
    }
}
