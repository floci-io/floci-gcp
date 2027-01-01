package io.floci.gcp.lifecycle;

import io.floci.core.lifecycle.InitializationHook;
import io.floci.core.lifecycle.InitializationHooksRunner;
import io.floci.core.storage.PersistentPathValidator;
import io.floci.core.storage.StorageFactory;
import io.floci.gcp.config.EmulatorConfig;
import io.floci.gcp.core.common.ServiceRegistry;
import io.floci.gcp.lifecycle.startup.StartupSeeder;
import io.quarkus.vertx.http.HttpServerStart;
import io.vertx.core.http.HttpServerConfig;
import jakarta.enterprise.inject.Instance;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.Test;

import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class HealthStartupGatingTest {

    private static final int PORT = 4588;

    @Test
    void healthReportsUnavailableAcrossAllAliasesWhileSeedingIsPending() {
        InitLifecycleState state = new InitLifecycleState();
        ServiceRegistry services = mockServiceRegistry();

        assertEquals(InitLifecycleState.StartupSeedingState.PENDING, state.getStartupSeedingState());
        assertFalse(state.isStartupSeedingCompleted());
        assertFalse(state.isStartupSeedingFailed());

        assertHealthAcrossAllAliases(services, state, 503, "DOWN");
    }

    @Test
    void healthIsNonblockingWhileSeedingRunsAndReportsUpOnceSeedingCompletes() throws Exception {
        EmulatorConfig config = mockConfig();
        StorageFactory storage = mock(StorageFactory.class);
        ServiceRegistry services = mockServiceRegistry();
        InitializationHooksRunner hooks = mock(InitializationHooksRunner.class);
        InitLifecycleState state = new InitLifecycleState();
        StartupSeeder seeder = mock(StartupSeeder.class);

        CountDownLatch seedingEntered = new CountDownLatch(1);
        CountDownLatch releaseSeeding = new CountDownLatch(1);
        doAnswer(invocation -> {
            seedingEntered.countDown();
            assertTrue(releaseSeeding.await(10, TimeUnit.SECONDS), "seeding latch timed out");
            return null;
        }).when(seeder).seed();

        EmulatorLifecycle lifecycle = new EmulatorLifecycle(
                storage, services, config, hooks, state,
                mock(PersistentPathValidator.class), noBeans(), noBeans(), noBeans(), noBeans(),
                noBeans(), null, seeder);

        try (ExecutorService executor = Executors.newSingleThreadExecutor()) {
            Future<?> startup = executor.submit(() -> lifecycle.onStart(null));
            assertTrue(seedingEntered.await(10, TimeUnit.SECONDS), "seeder did not start");

            assertTrue(state.isBootCompleted());
            assertEquals(InitLifecycleState.StartupSeedingState.PENDING, state.getStartupSeedingState());
            assertHealthAcrossAllAliases(services, state, 503, "DOWN");

            releaseSeeding.countDown();
            startup.get(10, TimeUnit.SECONDS);
        }

        assertTrue(state.isStartupSeedingCompleted());
        assertFalse(state.isStartupSeedingFailed());
        assertHealthAcrossAllAliases(services, state, 200, "UP");
    }

    @Test
    void healthReportsDownAcrossAllAliasesWhenSeedingFailsAndSkipsStartReadyHooks() throws Exception {
        EmulatorConfig config = mockConfig();
        StorageFactory storage = mock(StorageFactory.class);
        ServiceRegistry services = mockServiceRegistry();
        InitializationHooksRunner hooks = mock(InitializationHooksRunner.class);
        when(hooks.hasHooks(InitializationHook.START)).thenReturn(true);
        when(hooks.hasHooks(InitializationHook.READY)).thenReturn(true);
        InitLifecycleState state = new InitLifecycleState();
        StartupSeeder seeder = mock(StartupSeeder.class);
        doThrow(new IllegalStateException("Invalid startup file")).when(seeder).seed();

        EmulatorLifecycle lifecycle = new EmulatorLifecycle(
                storage, services, config, hooks, state,
                mock(PersistentPathValidator.class), noBeans(), noBeans(), noBeans(), noBeans(),
                noBeans(), null, seeder);

        assertThrows(IllegalStateException.class, () -> lifecycle.onStart(null));

        assertEquals(InitLifecycleState.StartupSeedingState.FAILED, state.getStartupSeedingState());
        assertFalse(state.isStartupSeedingCompleted());
        assertTrue(state.isStartupSeedingFailed());
        assertHealthAcrossAllAliases(services, state, 503, "DOWN");

        assertThrows(CompletionException.class, () -> lifecycle.onHttpStart(httpServerStart(PORT)));
        verify(hooks, never()).run(InitializationHook.START);
        verify(hooks, never()).run(InitializationHook.READY);
        assertFalse(state.isStartCompleted());
        assertFalse(state.isReadyCompleted());
    }

    @Test
    void healthReportsDownWhenStorageLoadFailsBeforeSeeding() {
        EmulatorConfig config = mockConfig();
        StorageFactory storage = mock(StorageFactory.class);
        doThrow(new IllegalStateException("Storage failure")).when(storage).loadAll();
        ServiceRegistry services = mockServiceRegistry();
        InitializationHooksRunner hooks = mock(InitializationHooksRunner.class);
        InitLifecycleState state = new InitLifecycleState();
        StartupSeeder seeder = mock(StartupSeeder.class);

        EmulatorLifecycle lifecycle = new EmulatorLifecycle(
                storage, services, config, hooks, state,
                mock(PersistentPathValidator.class), noBeans(), noBeans(), noBeans(), noBeans(),
                noBeans(), null, seeder);

        assertThrows(IllegalStateException.class, () -> lifecycle.onStart(null));

        assertEquals(InitLifecycleState.StartupSeedingState.FAILED, state.getStartupSeedingState());
        assertHealthAcrossAllAliases(services, state, 503, "DOWN");
        verify(seeder, never()).seed();
    }

    @Test
    void healthReportsUpAfterSeedingBeforeStartAndReadyHooksRunToPreventDeadlock() throws Exception {
        EmulatorConfig config = mockConfig();
        StorageFactory storage = mock(StorageFactory.class);
        ServiceRegistry services = mockServiceRegistry();
        InitializationHooksRunner hooks = mock(InitializationHooksRunner.class);
        when(hooks.hasHooks(InitializationHook.START)).thenReturn(true);
        when(hooks.hasHooks(InitializationHook.READY)).thenReturn(true);
        InitLifecycleState state = new InitLifecycleState();
        StartupSeeder seeder = mock(StartupSeeder.class);

        AtomicBoolean startHookSawUp = new AtomicBoolean(false);
        AtomicBoolean readyHookSawUp = new AtomicBoolean(false);

        doAnswer(invocation -> {
            assertFalse(state.isStartCompleted(), "START hook should still be running");
            assertFalse(state.isReadyCompleted(), "READY hook should not have run yet");
            assertHealthAcrossAllAliases(services, state, 200, "UP");
            startHookSawUp.set(true);
            return null;
        }).when(hooks).run(InitializationHook.START);

        doAnswer(invocation -> {
            assertTrue(state.isStartCompleted(), "START hook should have completed");
            assertFalse(state.isReadyCompleted(), "READY hook should still be running");
            assertHealthAcrossAllAliases(services, state, 200, "UP");
            readyHookSawUp.set(true);
            return null;
        }).when(hooks).run(InitializationHook.READY);

        EmulatorLifecycle lifecycle = new EmulatorLifecycle(
                storage, services, config, hooks, state,
                mock(PersistentPathValidator.class), noBeans(), noBeans(), noBeans(), noBeans(),
                noBeans(), null, seeder);

        CountDownLatch seedingEntered = new CountDownLatch(1);
        CountDownLatch releaseSeeding = new CountDownLatch(1);
        doAnswer(invocation -> {
            seedingEntered.countDown();
            assertTrue(releaseSeeding.await(10, TimeUnit.SECONDS), "seeding latch timed out");
            return null;
        }).when(seeder).seed();

        try (ExecutorService executor = Executors.newFixedThreadPool(2)) {
            Future<?> startup = executor.submit(() -> lifecycle.onStart(null));
            Future<?> httpStart = executor.submit(() -> lifecycle.onHttpStart(httpServerStart(PORT)));

            assertTrue(seedingEntered.await(10, TimeUnit.SECONDS), "seeder did not start");
            assertHealthAcrossAllAliases(services, state, 503, "DOWN");
            assertFalse(startHookSawUp.get(), "START hook must not run before seeding completes");
            assertFalse(readyHookSawUp.get(), "READY hook must not run before seeding completes");

            releaseSeeding.countDown();
            startup.get(10, TimeUnit.SECONDS);
            httpStart.get(10, TimeUnit.SECONDS);
        }

        assertTrue(startHookSawUp.get(), "START hook must observe healthy status");
        assertTrue(readyHookSawUp.get(), "READY hook must observe healthy status");
        assertTrue(state.isStartupSeedingCompleted());
        assertTrue(state.isStartCompleted());
        assertTrue(state.isReadyCompleted());
        assertHealthAcrossAllAliases(services, state, 200, "UP");
    }

    @Test
    void healthReportsUpImmediatelyAfterOnStartEvenBeforeOnHttpStartTriggersHooks() {
        EmulatorConfig config = mockConfig();
        StorageFactory storage = mock(StorageFactory.class);
        ServiceRegistry services = mockServiceRegistry();
        InitializationHooksRunner hooks = mock(InitializationHooksRunner.class);
        when(hooks.hasHooks(InitializationHook.START)).thenReturn(true);
        when(hooks.hasHooks(InitializationHook.READY)).thenReturn(true);
        InitLifecycleState state = new InitLifecycleState();
        StartupSeeder seeder = mock(StartupSeeder.class);

        EmulatorLifecycle lifecycle = new EmulatorLifecycle(
                storage, services, config, hooks, state,
                mock(PersistentPathValidator.class), noBeans(), noBeans(), noBeans(), noBeans(),
                noBeans(), null, seeder);

        lifecycle.onStart(null);

        assertTrue(state.isStartupSeedingCompleted());
        assertFalse(state.isStartCompleted());
        assertFalse(state.isReadyCompleted());
        assertHealthAcrossAllAliases(services, state, 200, "UP");
    }

    private static void assertHealthAcrossAllAliases(ServiceRegistry services, InitLifecycleState state,
                                                     int expectedHttpStatus, String expectedBodyStatus) {
        HealthController rootHealth = new HealthController(services, state);
        EmulatorInfoController legacyControlPlane = new EmulatorInfoController(services, state, null, null, null);
        FlociControlPlaneController canonicalControlPlane =
                new FlociControlPlaneController(services, state, null, null, null);

        List<Response> responses = List.of(
                rootHealth.health(),
                canonicalControlPlane.health(),
                legacyControlPlane.health());

        for (Response response : responses) {
            assertEquals(expectedHttpStatus, response.getStatus());
            @SuppressWarnings("unchecked")
            Map<String, Object> body = (Map<String, Object>) response.getEntity();
            assertEquals(expectedBodyStatus, body.get("status"));
            assertEquals("gcp", body.get("cloud"));
            assertEquals(Map.of("gcs", "running", "pubsub", "running"), body.get("services"));
            assertNotNull(body.get("version"));
        }
    }

    private static EmulatorConfig mockConfig() {
        EmulatorConfig config = mock(EmulatorConfig.class);
        EmulatorConfig.StorageConfig storageConfig = mock(EmulatorConfig.StorageConfig.class);
        EmulatorConfig.TlsConfig tlsConfig = mock(EmulatorConfig.TlsConfig.class);
        when(config.port()).thenReturn(PORT);
        when(config.storage()).thenReturn(storageConfig);
        when(config.tls()).thenReturn(tlsConfig);
        when(tlsConfig.enabled()).thenReturn(false);
        return config;
    }

    private static ServiceRegistry mockServiceRegistry() {
        ServiceRegistry services = mock(ServiceRegistry.class);
        when(services.getServices()).thenReturn(Map.of("gcs", "running", "pubsub", "running"));
        return services;
    }

    private static HttpServerStart httpServerStart(int port) {
        HttpServerConfig serverConfig = mock(HttpServerConfig.class);
        when(serverConfig.getTcpPort()).thenReturn(port);
        return new HttpServerStart(serverConfig);
    }

    @SuppressWarnings("unchecked")
    private static <T> Instance<T> noBeans() {
        Instance<T> beans = mock(Instance.class);
        when(beans.iterator()).thenAnswer(ignored -> Collections.emptyIterator());
        return beans;
    }
}
