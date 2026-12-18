package io.floci.gcp.core.storage;

import io.floci.core.config.ConfigStorageSettings;
import io.floci.core.storage.StorageBackend;
import io.floci.core.storage.StorageFactory;
import io.floci.core.storage.StoreScoping;
import io.floci.gcp.config.EmulatorConfig;
import io.floci.gcp.core.common.RequestContext;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Disposes;
import jakarta.enterprise.inject.Instance;
import jakarta.enterprise.inject.Produces;
import jakarta.inject.Singleton;

/**
 * Produces floci-core's {@link StorageFactory}, which is not a bean of its own, from floci-gcp's
 * configuration. {@link StorageFactory#create} returns a {@link ProjectAwareStorageBackend} that
 * prefixes every key with the calling GCP project; {@link StorageFactory#createGlobal} returns the
 * store itself, for resources whose key already names the project or that belong to none (GCS
 * buckets).
 *
 * <p>{@code EmulatorLifecycle} drives the factory's load, flush and shutdown; the disposer
 * releases the data directory when the application stops without a graceful shutdown.
 */
@ApplicationScoped
public class StorageFactoryProducer {

    @Produces
    @Singleton
    public StorageFactory storageFactory(EmulatorConfig config, Instance<RequestContext> requestContext) {
        return newStorageFactory(config, requestContext);
    }

    void releaseDataDirectory(@Disposes StorageFactory storageFactory) {
        storageFactory.releaseDataDirectory();
    }

    /**
     * The factory floci-gcp runs with, for tests that build it outside the container. With a null
     * {@code requestContext} every project-aware store acts in the default project.
     */
    public static StorageFactory newStorageFactory(EmulatorConfig config, Instance<RequestContext> requestContext) {
        String defaultProject = config.defaultProjectId();
        StoreScoping projectScoped = (backend, file) -> projectAware(backend, requestContext, defaultProject);
        return new StorageFactory(new ConfigStorageSettings(config), projectScoped, StoreScoping.unscoped());
    }

    @SuppressWarnings("unchecked")
    private static <V> ProjectAwareStorageBackend<V> projectAware(StorageBackend<String, ?> backend,
            Instance<RequestContext> requestContext, String defaultProject) {
        return new ProjectAwareStorageBackend<>((StorageBackend<String, V>) backend,
                requestContext, defaultProject);
    }
}
