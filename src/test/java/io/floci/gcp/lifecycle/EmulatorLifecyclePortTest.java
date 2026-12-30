package io.floci.gcp.lifecycle;

import io.floci.core.docker.ContainerTeardown;
import io.floci.core.lifecycle.InitializationHook;
import io.floci.core.storage.PersistentPathValidator;
import io.floci.core.storage.StorageFactory;
import io.floci.gcp.config.EmulatorConfig;
import io.floci.gcp.core.tls.TlsConfigSource;
import io.floci.gcp.core.tls.TlsProxyServer;
import io.floci.gcp.lifecycle.inithook.InitializationHooksRunner;
import io.floci.gcp.lifecycle.startup.StartupSeeder;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Regression test for TLS silently skipping the START and READY hooks.
 *
 * <p>{@code onHttpStart} only runs the hooks for the listener whose port it recognises. With TLS
 * enabled the public port belongs to the TLS proxy and Quarkus binds internal loopback ports
 * instead, so matching the public port meant the observer returned early every time: the hooks
 * never ran and {@code /_floci-gcp/init} never reported ready.
 */
class EmulatorLifecyclePortTest {

    @Test
    void failedSeedingAfterStorageLoadPreventsReadiness() throws Exception {
        EmulatorConfig config = mock(EmulatorConfig.class);
        when(config.storage()).thenReturn(mock(EmulatorConfig.StorageConfig.class));
        StorageFactory storage = mock(StorageFactory.class);
        InitializationHooksRunner hooks = mock(InitializationHooksRunner.class);
        InitLifecycleState state = new InitLifecycleState();
        StartupSeeder seeder = mock(StartupSeeder.class);
        doThrow(new IllegalStateException("Invalid startup file")).when(seeder).seed();
        EmulatorLifecycle lifecycle = new EmulatorLifecycle(storage, null, config, hooks, state,
                mock(PersistentPathValidator.class), null, null, seeder);

        assertThrows(IllegalStateException.class, () -> lifecycle.onStart(null));

        InOrder order = inOrder(hooks, storage, seeder);
        order.verify(hooks).run(InitializationHook.BOOT);
        order.verify(storage).loadAll();
        order.verify(seeder).seed();
        assertTrue(state.isBootCompleted());
        assertFalse(state.isStartupSeedingCompleted());
        assertTrue(state.isStartupSeedingFailed());
        assertEquals(InitLifecycleState.StartupSeedingState.FAILED, state.getStartupSeedingState());
        assertFalse(state.isStartCompleted());
        assertFalse(state.isReadyCompleted());
    }

    @Test
    void failedStartupLogsTheReason() {
        EmulatorConfig config = mock(EmulatorConfig.class);
        when(config.storage()).thenReturn(mock(EmulatorConfig.StorageConfig.class));
        IllegalStateException failure = new IllegalStateException("Invalid startup file");
        StartupSeeder seeder = mock(StartupSeeder.class);
        doThrow(failure).when(seeder).seed();
        EmulatorLifecycle lifecycle = new EmulatorLifecycle(mock(StorageFactory.class), null, config,
                mock(InitializationHooksRunner.class), new InitLifecycleState(),
                mock(PersistentPathValidator.class), null, null, seeder);

        List<Throwable> logged = new CopyOnWriteArrayList<>();
        Handler capture = new Handler() {
            @Override
            public void publish(LogRecord record) {
                if (record.getLevel().intValue() >= Level.SEVERE.intValue()) {
                    logged.add(record.getThrown());
                }
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };
        Logger logger = Logger.getLogger(EmulatorLifecycle.class.getName());
        logger.addHandler(capture);
        try {
            assertThrows(IllegalStateException.class, () -> lifecycle.onStart(null));
        } finally {
            logger.removeHandler(capture);
        }

        assertEquals(List.of(failure), logged);
    }

    private static EmulatorLifecycle lifecycleWith(boolean tlsEnabled, int publicPort) {
        EmulatorConfig config = mock(EmulatorConfig.class);
        EmulatorConfig.TlsConfig tls = mock(EmulatorConfig.TlsConfig.class);
        when(config.port()).thenReturn(publicPort);
        when(config.tls()).thenReturn(tls);
        when(tls.enabled()).thenReturn(tlsEnabled);
        return new EmulatorLifecycle(null, null, config, null, null, null, null, null, null);
    }

    @Test
    void withoutTlsTheHooksTriggerOnThePublicPort() {
        assertEquals(4588, lifecycleWith(false, 4588).primaryHttpPort());
    }

    @Test
    void withTlsTheHooksTriggerOnTheInternalHttpPort() {
        assertEquals(TlsConfigSource.HTTP_INTERNAL_PORT, lifecycleWith(true, 4588).primaryHttpPort(),
                "with TLS on, Quarkus binds the internal port and the public port belongs to the proxy");
    }

    @Test
    void withTlsTheHooksDoNotTriggerOnThePublicPort() {
        // The exact regression: the observer must not be waiting for 4588, because with TLS on
        // no Quarkus listener ever reports that port.
        assertNotEquals(4588, lifecycleWith(true, 4588).primaryHttpPort());
    }

    @Test
    void theInternalHttpPortIsNotTheTlsPortSoOnlyOneListenerFiresTheHooks() {
        assertEquals(4580, TlsConfigSource.HTTP_INTERNAL_PORT);
        assertEquals(4581, TlsConfigSource.HTTPS_INTERNAL_PORT);
    }

    /**
     * When the proxy never reports the public port ready, the emulator is unreachable. Startup must
     * abort rather than run the hooks against a dead endpoint and publish readiness anyway.
     */
    @Test
    void unreadyPublicPortAbortsStartupInsteadOfRunningHooks() {
        EmulatorConfig config = mock(EmulatorConfig.class);
        EmulatorConfig.TlsConfig tls = mock(EmulatorConfig.TlsConfig.class);
        when(config.port()).thenReturn(4588);
        when(config.tls()).thenReturn(tls);
        when(tls.enabled()).thenReturn(true);

        TlsProxyServer proxy = mock(TlsProxyServer.class);
        when(proxy.awaitPublicPortReady(anyLong(), any())).thenReturn(false);

        @SuppressWarnings("unchecked")
        Instance<TlsProxyServer> proxyInstance = mock(Instance.class);
        when(proxyInstance.isUnsatisfied()).thenReturn(false);
        when(proxyInstance.get()).thenReturn(proxy);

        AtomicBoolean aborted = new AtomicBoolean(false);
        EmulatorLifecycle lifecycle =
                new EmulatorLifecycle(null, null, config, null, null, null, null, proxyInstance, null) {
                    @Override
                    void abortStartup() {
                        aborted.set(true);
                    }
                };

        assertFalse(lifecycle.awaitPublicPortIfProxied(),
                "an unready public port must stop the startup sequence");
        assertTrue(aborted.get(), "startup must be aborted, not merely logged");
    }

    /** With TLS off nothing is proxied, so startup proceeds without waiting on anything. */
    @Test
    void withoutTlsStartupNeverWaitsOnTheProxy() {
        assertTrue(lifecycleWith(false, 4588).awaitPublicPortIfProxied());
    }

    @Test
    void shutdownPreparesEveryTeardownBeforeDrainingIt() {
        StorageFactory storage = mock(StorageFactory.class);
        ContainerTeardown teardown = mock(ContainerTeardown.class);
        @SuppressWarnings("unchecked")
        Instance<ContainerTeardown> teardowns = mock(Instance.class);
        when(teardowns.iterator()).thenAnswer(inv -> List.of(teardown).iterator());
        EmulatorLifecycle lifecycle =
                new EmulatorLifecycle(storage, null, null, null, null, null, teardowns, null, null);

        lifecycle.onStop(null);

        InOrder order = inOrder(storage, teardown);
        order.verify(storage).flushAll();
        order.verify(teardown).beginShutdown();
        order.verify(teardown).beginTeardown();
        order.verify(teardown).stopManagedContainers();
        order.verify(storage).shutdownAll();
    }
}
