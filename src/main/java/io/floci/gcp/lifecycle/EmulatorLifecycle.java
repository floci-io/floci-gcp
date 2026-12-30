package io.floci.gcp.lifecycle;

import io.floci.core.docker.ContainerTeardown;
import io.floci.core.lifecycle.InitializationHook;
import io.floci.core.storage.PersistentPathValidator;
import io.floci.core.storage.StorageFactory;
import io.floci.gcp.config.EmulatorConfig;
import io.floci.gcp.core.common.ServiceRegistry;
import io.floci.gcp.core.tls.TlsConfigSource;
import io.floci.gcp.core.tls.TlsProxyServer;
import io.floci.gcp.lifecycle.inithook.InitializationHooksRunner;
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

import java.io.IOException;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

@ApplicationScoped
public class EmulatorLifecycle {

    private static final Logger LOG = Logger.getLogger(EmulatorLifecycle.class);

    @ConfigProperty(name = "quarkus.application.version", defaultValue = "")
    Optional<String> appVersion = Optional.empty();

    private final StorageFactory storageFactory;
    private final StartupSeeder startupSeeder;
    private final CompletableFuture<Void> resourcesLoaded = new CompletableFuture<>();
    private final ServiceRegistry serviceRegistry;
    private final EmulatorConfig config;
    private final InitializationHooksRunner hooksRunner;
    private final InitLifecycleState initLifecycleState;
    private final PersistentPathValidator persistentPathValidator;
    private final Instance<ContainerTeardown> containerTeardowns;
    private final Instance<TlsProxyServer> tlsProxy;

    /** How long startup waits for the TLS proxy's public port before proceeding with a warning. */
    private static final long PUBLIC_PORT_WAIT_SECONDS = 30;

    @Inject
    public EmulatorLifecycle(StorageFactory storageFactory, ServiceRegistry serviceRegistry,
                             EmulatorConfig config, InitializationHooksRunner hooksRunner,
                             InitLifecycleState initLifecycleState,
                             PersistentPathValidator persistentPathValidator,
                             Instance<ContainerTeardown> containerTeardowns,
                             Instance<TlsProxyServer> tlsProxy, StartupSeeder startupSeeder) {
        this.startupSeeder = startupSeeder;
        this.tlsProxy = tlsProxy;
        this.storageFactory = storageFactory;
        this.serviceRegistry = serviceRegistry;
        this.config = config;
        this.hooksRunner = hooksRunner;
        this.initLifecycleState = initLifecycleState;
        this.persistentPathValidator = persistentPathValidator;
        this.containerTeardowns = containerTeardowns;
    }

    void onStart(@Observes @Priority(Interceptor.Priority.LIBRARY_AFTER) StartupEvent ignored) {
        try {
            loadResources();
            initLifecycleState.markStartupSeedingCompleted();
            resourcesLoaded.complete(null);
        } catch (RuntimeException | Error failure) {
            initLifecycleState.markStartupSeedingFailed();
            resourcesLoaded.completeExceptionally(failure);
            // Quarkus reports the rethrown failure after logging has shut down, so it can get lost.
            LOG.error("Startup failed, shutting down", failure);
            throw failure;
        }

        boolean hasStart = hooksRunner.hasHooks(InitializationHook.START);
        boolean hasReady = hooksRunner.hasHooks(InitializationHook.READY);
        if (!hasStart && !hasReady) {
            initLifecycleState.markStartCompleted();
            initLifecycleState.markReadyCompleted();
            LOG.info("=== floci-gcp Ready ===");
        }
    }

    private void loadResources() {
        LOG.infof("=== floci-gcp %s Starting ===", appVersion.orElse(""));
        LOG.infof("Endpoint:  http://0.0.0.0:%d", config.port());
        LOG.infof("Project:   %s", config.defaultProjectId());
        LOG.infov("Storage:   {0}  Path: {1}", config.storage().mode(), config.storage().persistentPath());

        try {
            hooksRunner.run(InitializationHook.BOOT);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Boot hook interrupted", e);
        } catch (IOException e) {
            throw new IllegalStateException("Boot hook failed", e);
        }
        initLifecycleState.markBootCompleted();

        persistentPathValidator.validateAtBoot();

        storageFactory.loadAll();
        startupSeeder.seed();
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
        boolean hasStart = hooksRunner.hasHooks(InitializationHook.START);
        boolean hasReady = hooksRunner.hasHooks(InitializationHook.READY);
        if (!hasStart && !hasReady) {
            return;
        }
        try {
            if (hasStart) {
                hooksRunner.run(InitializationHook.START);
            }
            initLifecycleState.markStartCompleted();
            if (hasReady) {
                hooksRunner.run(InitializationHook.READY);
            }
            initLifecycleState.markReadyCompleted();
            LOG.info("=== floci-gcp Ready ===");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            LOG.error("Startup hook interrupted — shutting down", e);
        } catch (Exception e) {
            LOG.error("Startup hook failed — shutting down", e);
            Quarkus.asyncExit();
        }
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
        initLifecycleState.markShutdownStarted();
        try {
            hooksRunner.run(InitializationHook.STOP);
        } catch (InterruptedException e) {
            LOG.error("Shutdown hook interrupted", e);
        } catch (IOException e) {
            LOG.error("Shutdown hook failed", e);
        } catch (RuntimeException e) {
            LOG.error("Shutdown hook script failed", e);
        }
    }

    void onStop(@Observes ShutdownEvent ignored) {
        // Flush persisted state to disk FIRST, before any slow container teardown below.
        // Stopping Docker sidecars can block long enough to exhaust the SIGTERM grace window
        // and trigger SIGKILL; if the flush ran last it would be skipped and in-memory (hybrid)
        // data would be lost on an otherwise-graceful shutdown. shutdownAll() still runs at the
        // end to stop the flush schedulers and capture any shutdown-time writes.
        // shutdownAll() runs even when this flush fails, so the data directory lock is released
        // before an in-JVM restart (dev-mode reload, test profiles) reopens the same path.
        try {
            storageFactory.flushAll();
            // Centralized teardown for process-bound containers (Cloud Run instances, Cloud
            // Functions workers, in-flight build/job containers). Runs before shutdownAll() so any
            // state written while stopping is captured by the final flush. The begin* hooks run
            // first, every teardown before any drains: a service whose background work could
            // still start a container (the GKE readiness poller) stops it before the drain begins.
            for (ContainerTeardown teardown : containerTeardowns) {
                try {
                    teardown.beginShutdown();
                } catch (Exception e) {
                    LOG.warnv("Container teardown beginShutdown failed for {0}: {1}",
                            teardown.getClass().getSimpleName(), e.getMessage());
                }
            }
            for (ContainerTeardown teardown : containerTeardowns) {
                try {
                    teardown.beginTeardown();
                } catch (Exception e) {
                    LOG.warnv("Container teardown beginTeardown failed for {0}: {1}",
                            teardown.getClass().getSimpleName(), e.getMessage());
                }
            }
            for (ContainerTeardown teardown : containerTeardowns) {
                try {
                    teardown.stopManagedContainers();
                } catch (Exception e) {
                    LOG.warnv("Container teardown failed for {0}: {1}",
                            teardown.getClass().getSimpleName(), e.getMessage());
                }
            }
        } finally {
            storageFactory.shutdownAll();
        }
        LOG.info("=== floci-gcp Stopped ===");
    }
}
