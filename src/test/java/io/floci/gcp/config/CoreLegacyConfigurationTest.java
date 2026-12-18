package io.floci.gcp.config;

import io.floci.core.config.CoreDockerConfig;
import io.floci.core.config.CoreStorageConfig;
import io.floci.core.config.LegacyKeysInterceptor;
import io.smallrye.config.ConfigMapping;
import io.smallrye.config.PropertiesConfigSource;
import io.smallrye.config.SmallRyeConfig;
import io.smallrye.config.SmallRyeConfigBuilder;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

class CoreLegacyConfigurationTest {
    @ConfigMapping(prefix = "floci-gcp")
    interface Settings {
        CoreDockerConfig docker();
        CoreStorageConfig storage();
    }

    private SmallRyeConfig config(Map<String, String> values) {
        return new SmallRyeConfigBuilder().addDefaultInterceptors()
                .withInterceptors(new LegacyKeysInterceptor())
                .withDefaultValue("floci-gcp.storage.host-persistent-path", "./data")
                .withDefaultValue("floci-gcp.docker.network", "bundled-network")
                .withMapping(Settings.class)
                .withSources(new PropertiesConfigSource(values, "test", 250)).build();
    }

    @Test
    void legacyNetworkOverridesBundledDefault() {
        assertEquals("legacy-network", config(Map.of("floci-gcp.services.docker-network", "legacy-network"))
                .getConfigMapping(Settings.class).docker().network().orElseThrow());
    }

    @Test
    void canonicalNetworkWins() {
        assertEquals("canonical-network", config(Map.of("floci-gcp.services.docker-network", "legacy-network",
                "floci-gcp.docker.network", "canonical-network"))
                .getConfigMapping(Settings.class).docker().network().orElseThrow());
    }

}
