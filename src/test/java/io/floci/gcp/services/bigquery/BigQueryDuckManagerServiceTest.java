package io.floci.gcp.services.bigquery;

import io.floci.core.docker.ContainerDetector;
import io.floci.gcp.config.EmulatorConfig;
import io.floci.gcp.core.common.GcpException;
import io.floci.gcp.core.common.docker.ContainerBuilder;
import io.floci.gcp.core.common.docker.ContainerLifecycleManager;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class BigQueryDuckManagerServiceTest {

    @Test
    void stopManagedContainersPreventsFutureContainerStarts() {
        ContainerBuilder builder = mock(ContainerBuilder.class);
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        ContainerDetector detector = mock(ContainerDetector.class);
        EmulatorConfig config = mock(EmulatorConfig.class);

        BigQueryDuckManager manager = new BigQueryDuckManager(builder, lifecycleManager, detector, config);

        manager.beginShutdown();
        manager.stopManagedContainers();

        assertThrows(GcpException.class, manager::ensureReady);
        verifyNoInteractions(lifecycleManager);
    }

    /** A reset runs the teardown hook too, but the next query still reaches the engine. */
    @Test
    void aStateResetLeavesTheEngineReachable() {
        EmulatorConfig.BigQueryDuckConfig duck = mock(EmulatorConfig.BigQueryDuckConfig.class);
        when(duck.url()).thenReturn(Optional.of("http://localhost:1234/"));
        EmulatorConfig.BigQueryServiceConfig bigquery = mock(EmulatorConfig.BigQueryServiceConfig.class);
        when(bigquery.duck()).thenReturn(duck);
        EmulatorConfig.ServicesConfig services = mock(EmulatorConfig.ServicesConfig.class);
        when(services.bigquery()).thenReturn(bigquery);
        EmulatorConfig config = mock(EmulatorConfig.class);
        when(config.services()).thenReturn(services);
        BigQueryDuckManager manager = new BigQueryDuckManager(mock(ContainerBuilder.class),
                mock(ContainerLifecycleManager.class), mock(ContainerDetector.class), config);

        manager.stopManagedContainers();

        assertEquals("http://localhost:1234", manager.ensureReady());
    }

    @Test
    void anUnsetTokenSendsNoneAndAValidOneIsKept() {
        assertEquals(Optional.empty(), managerWithToken(null).token());
        assertEquals(Optional.of("s3cret-Token_1.~+/="), managerWithToken("s3cret-Token_1.~+/=").token());
    }

    @Test
    void aTokenThatCannotBeAHeaderIsRefusedWithoutQuotingIt() {
        for (String token : List.of("   ", "has space", "line\nbreak", "tab\tbed", "caf\u00e9")) {
            GcpException error = assertThrows(GcpException.class, () -> managerWithToken(token).token());
            assertTrue(error.getMessage().contains("FLOCI_GCP_SERVICES_BIGQUERY_DUCK_TOKEN"), error.getMessage());
            assertFalse(error.getMessage().contains(token), error.getMessage());
        }
    }

    /** A manager whose configured token is {@code token}, or unset when it is null. */
    private static BigQueryDuckManager managerWithToken(String token) {
        EmulatorConfig.BigQueryDuckConfig duck = mock(EmulatorConfig.BigQueryDuckConfig.class);
        when(duck.token()).thenReturn(Optional.ofNullable(token));
        EmulatorConfig.BigQueryServiceConfig bigquery = mock(EmulatorConfig.BigQueryServiceConfig.class);
        when(bigquery.duck()).thenReturn(duck);
        EmulatorConfig.ServicesConfig services = mock(EmulatorConfig.ServicesConfig.class);
        when(services.bigquery()).thenReturn(bigquery);
        EmulatorConfig config = mock(EmulatorConfig.class);
        when(config.services()).thenReturn(services);
        return new BigQueryDuckManager(mock(ContainerBuilder.class), mock(ContainerLifecycleManager.class),
                mock(ContainerDetector.class), config);
    }
}
