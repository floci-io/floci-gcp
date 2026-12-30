package io.floci.gcp.lifecycle;

import io.floci.core.docker.ContainerTeardown;
import io.floci.core.lifecycle.BannerContributor;
import io.floci.core.lifecycle.HttpStartedHook;
import io.floci.core.lifecycle.InitializationHooksRunner;
import io.floci.core.lifecycle.LifecycleSequence;
import io.floci.core.lifecycle.LifecycleStep;
import io.floci.core.lifecycle.ShutdownHook;
import io.floci.core.lifecycle.StartupHook;
import io.floci.core.lifecycle.StartupOrder;
import io.floci.core.storage.PersistentPathValidator;
import io.floci.core.storage.StorageFactory;
import io.floci.gcp.config.EmulatorConfig;
import io.floci.gcp.core.common.ServiceRegistry;
import io.floci.gcp.core.tls.TlsConfigSource;
import io.floci.gcp.core.tls.TlsProxyServer;
import io.floci.gcp.lifecycle.startup.StartupSeeder;
import io.quarkus.runtime.Quarkus;
import io.quarkus.runtime.ShutdownDelayInitiatedEvent;
import io.quarkus.runtime.ShutdownEvent;
import io.quarkus.runtime.StartupEvent;
import io.quarkus.vertx.http.HttpServerStart;
import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.enterprise.event.ObservesAsync;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import jakarta.interceptor.Interceptor;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

@ApplicationScoped
public class EmulatorLifecycle {

    private static final Logger LOG = Logger.getLogger(EmulatorLifecycle.class);

    @ConfigProperty(name = "quarkus.application.version", defaultValue = "")
    Optional<String> appVersion = Optional.empty();

    private final StartupSeeder startupSeeder;
    private final CompletableFuture<Void> resourcesLoaded = new CompletableFuture<>();
    private final ServiceRegistry serviceRegistry;
    private final EmulatorConfig config;
    private final InitLifecycleState initLifecycleState;
    private final Instance<TlsProxyServer> tlsProxy;
    private final LifecycleSequence sequence;

    /** How long startup waits for the TLS proxy's public port before proceeding with a warning. */
    private static final long PUBLIC_PORT_WAIT_SECONDS = 30;

    @Inject
    public EmulatorLifecycle(StorageFactory storageFactory, ServiceRegistry serviceRegistry,
                             EmulatorConfig config, InitializationHooksRunner hooksRunner,
                             InitLifecycleState initLifecycleState,
                             PersistentPathValidator persistentPathValidator,
                             Instance<ContainerTeardown> containerTeardowns,
                             Instance<BannerContributor> bannerContributors,
                             Instance<StartupHook> startupHooks,
                             Instance<HttpStartedHook> httpStartedHooks,
                             Instance<ShutdownHook> shutdownHooks,
                             Instance<TlsProxyServer> tlsProxy, StartupSeeder startupSeeder) {
        this.startupSeeder = startupSeeder;
        this.tlsProxy = tlsProxy;
        this.serviceRegistry = serviceRegistry;
        this.config = config;
        this.initLifecycleState = initLifecycleState;
        this.sequence = new LifecycleSequence(LOG, storageFactory, persistentPathValidator, hooksRunner,
                initLifecycleState, containerTeardowns, bannerContributors, startupHooks, httpStartedHooks,
                shutdownHooks, () -> LOG.info("=== floci-gcp Ready ==="));
    }

    void onStart(@Observes @Priority(Interceptor.Priority.LIBRARY_AFTER) StartupEvent ignored) {
        try {
            LOG.infof("=== floci-gcp %s Starting ===", appVersion.orElse(""));
            LOG.infof("Endpoint:  http://0.0.0.0:%d", config.port());
            LOG.infof("Project:   %s", config.defaultProjectId());
            LOG.infov("Storage:   {0}  Path: {1}", config.storage().mode(), config.storage().persistentPath());
            sequence.start(List.of(
                    new LifecycleStep(StartupOrder.STATE_RECOVERY, "startup seeding", startupSeeder::seed),
                    new LifecycleStep(StartupOrder.READY - 10, "startup seeding completed", () -> {
                        initLifecycleState.markStartupSeedingCompleted();
                        resourcesLoaded.complete(null);
                    })));
        } catch (RuntimeException | Error failure) {
            initLifecycleState.markStartupSeedingFailed();
            resourcesLoaded.completeExceptionally(failure);
            // Quarkus reports the rethrown failure after logging has shut down, so it can get lost.
            LOG.error("Startup failed, shutting down", failure);
            throw failure;
        }
    }

    void onHttpStart(@ObservesAsync HttpServerStart event) {
        if (event.config().getTcpPort() != primaryHttpPort()) {
            return;
        }
        // The HTTP observer runs asynchronously and can arrive before the startup observer finishes.
        resourcesLoaded.join();
        if (!awaitPublicPortIfProxied()) {
            return;
        }
        serviceRegistry.logEnabledServices();
        sequence.httpStarted();
    }

    /**
     * The port Quarkus actually binds for the plaintext listener.
     *
     * <p>With TLS enabled the public {@link EmulatorConfig#port()} belongs to the TLS proxy and
     * Quarkus moves to internal loopback ports, so matching the public port here would never fire
     * and the START/READY hooks would silently never run. Matching the internal HTTP port keeps
     * exactly one listener triggering the hooks, as before.
     */
    int primaryHttpPort() {
        return config.tls().enabled() ? TlsConfigSource.HTTP_INTERNAL_PORT : config.port();
    }

    /**
     * With TLS on, the public port belongs to the TLS proxy and is bound asynchronously, so this
     * observer can fire before it is accepting. Waiting here keeps the guarantee the plaintext
     * path already had: by the time the hooks run and readiness is published, the endpoint clients
     * are told to use is actually reachable.
     */
    boolean awaitPublicPortIfProxied() {
        if (!config.tls().enabled() || tlsProxy == null || tlsProxy.isUnsatisfied()) {
            return true;
        }
        if (tlsProxy.get().awaitPublicPortReady(PUBLIC_PORT_WAIT_SECONDS, TimeUnit.SECONDS)) {
            return true;
        }
        // The bind failed or never completed, so the emulator is unreachable on its public port.
        // Running the hooks now would point them at a dead endpoint and publishing readiness would
        // tell clients to connect to something that cannot answer.
        LOG.errorf("TLS proxy did not report port %d ready within %ds; aborting startup instead of "
                        + "running hooks against an unreachable endpoint",
                config.port(), PUBLIC_PORT_WAIT_SECONDS);
        abortStartup();
        return false;
    }

    /** Visible for testing — overridden so tests can observe the abort without exiting the JVM. */
    void abortStartup() {
        Quarkus.asyncExit();
    }

    void onPreShutdown(@Observes ShutdownDelayInitiatedEvent ignored) {
        LOG.info("=== floci-gcp Shutting Down ===");
        sequence.beginShutdown();
    }

    void onStop(@Observes ShutdownEvent ignored) {
        sequence.stop();
        LOG.info("=== floci-gcp Stopped ===");
    }
}
