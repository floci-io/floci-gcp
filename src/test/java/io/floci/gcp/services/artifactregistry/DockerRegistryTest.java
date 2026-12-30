package io.floci.gcp.services.artifactregistry;

import com.sun.net.httpserver.HttpServer;
import io.floci.core.docker.ContainerDetector;
import io.floci.gcp.config.EmulatorConfig;
import io.floci.gcp.core.common.GcpException;
import io.floci.gcp.core.common.docker.ContainerBuilder;
import io.floci.gcp.core.common.docker.ContainerLifecycleManager;
import io.floci.gcp.core.common.docker.ContainerLifecycleManager.ContainerInfo;
import io.floci.gcp.core.common.docker.ContainerLifecycleManager.EndpointInfo;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** The life of the registry container, with Docker mocked and a local server answering for the registry. */
class DockerRegistryTest {

    private static final String VOLUME = "floci-gcp-artifact-registry";
    private static final String MEMORY_VOLUME = "floci-gcp-artifact-registry-memory";

    private final ContainerLifecycleManager docker = mock(ContainerLifecycleManager.class);
    private final EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
    private HttpServer server;
    private DockerRegistry registry;

    @BeforeEach
    void setUp() throws IOException {
        ContainerBuilder.Builder builder = mock(ContainerBuilder.Builder.class, RETURNS_SELF);
        ContainerBuilder containers = mock(ContainerBuilder.class);
        when(containers.newContainer(any())).thenReturn(builder);
        when(config.docker().resourceNamespace()).thenReturn(Optional.empty());
        when(config.storage().hostPersistentPath()).thenReturn("./data");
        when(config.storage().mode()).thenReturn("memory");
        // Each start of the container answers on a port of its own, as Docker assigns them.
        when(docker.createAndStart(any())).thenAnswer(call -> {
            server = serve();
            return new ContainerInfo("id", Map.of(5000, new EndpointInfo("localhost", server.getAddress().getPort())));
        });
        registry = new DockerRegistry(containers, docker, mock(ContainerDetector.class), config);
    }

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    void aServingContainerIsKeptWithoutAskingDocker() {
        String url = registry.ensureReady();

        assertEquals(url, registry.ensureReady());
        verify(docker, times(1)).createAndStart(any());
        verify(docker, never()).isContainerRunning(anyString());
    }

    @Test
    void aContainerThatNoLongerAnswersIsReplacedWithItsImages() {
        String url = registry.ensureReady();
        server.stop(0);

        assertNotEquals(url, registry.ensureReady());
        // Only the first start empties the volume.
        verify(docker, times(1)).removeVolume(MEMORY_VOLUME);
        verify(docker, times(2)).createAndStart(any());
    }

    @Test
    void memoryModeRemovesItsOwnVolumeOnly() {
        registry.ensureReady();
        registry.stopManagedContainers();

        verify(docker, times(2)).removeVolume(MEMORY_VOLUME);
        verify(docker, never()).removeVolume(VOLUME);
        assertThrows(GcpException.class, registry::ensureReady);
    }

    @Test
    void otherModesKeepTheirVolume() {
        when(config.storage().mode()).thenReturn("persistent");

        registry.ensureReady();
        registry.stopManagedContainers();

        verify(docker).ensureVolume(VOLUME);
        verify(docker).stopAndRemove("id", null);
        verify(docker, never()).removeVolume(anyString());
    }

    @Test
    void aContainerLeftByAnotherRunIsRemovedFirst() {
        registry.ensureReady();

        InOrder order = inOrder(docker);
        order.verify(docker).removeIfExists("floci-gcp-artifact-registry");
        order.verify(docker).removeVolume(MEMORY_VOLUME);
        order.verify(docker).ensureVolume(MEMORY_VOLUME);
        order.verify(docker).createAndStart(any());
    }

    private static HttpServer serve() throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/v2/", exchange -> {
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        server.start();
        return server;
    }
}
