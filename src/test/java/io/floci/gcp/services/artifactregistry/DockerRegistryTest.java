package io.floci.gcp.services.artifactregistry;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.CopyArchiveToContainerCmd;
import com.sun.net.httpserver.HttpServer;
import io.floci.core.docker.ContainerDetector;
import io.floci.gcp.config.EmulatorConfig;
import io.floci.gcp.core.common.GcpException;
import io.floci.gcp.core.common.docker.ContainerBuilder;
import io.floci.gcp.core.common.docker.ContainerLifecycleManager;
import io.floci.gcp.core.common.docker.ContainerLifecycleManager.ContainerInfo;
import io.floci.gcp.core.common.docker.ContainerLifecycleManager.EndpointInfo;
import org.bouncycastle.crypto.generators.OpenBSDBCrypt;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.InOrder;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.doAnswer;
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
    private final ContainerBuilder.Builder builder = mock(ContainerBuilder.Builder.class, RETURNS_SELF);
    private final ContainerDetector detector = mock(ContainerDetector.class);
    private final DockerClient client = mock(DockerClient.class, RETURNS_DEEP_STUBS);
    private final AtomicInteger missedAnswers = new AtomicInteger();
    private final AtomicInteger pings = new AtomicInteger();
    private HttpServer server;
    private DockerRegistry registry;

    @BeforeEach
    void setUp() throws IOException {
        ContainerBuilder containers = mock(ContainerBuilder.class);
        when(containers.newContainer(any())).thenReturn(builder);
        when(config.docker().resourceNamespace()).thenReturn(Optional.empty());
        when(config.storage().hostPersistentPath()).thenReturn("./data");
        when(config.storage().mode()).thenReturn("memory");
        // Each start of the container answers on a port of its own, as Docker assigns them.
        when(docker.create(any())).thenReturn("id");
        when(docker.getDockerClient()).thenReturn(client);
        when(docker.startCreated(eq("id"), any())).thenAnswer(call -> {
            server = serve();
            return new ContainerInfo("id", Map.of(5000, new EndpointInfo("localhost", server.getAddress().getPort())));
        });
        registry = new DockerRegistry(containers, docker, detector, config);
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

        registry.distrustLastAnswer();
        assertEquals(url, registry.ensureReady());
        verify(docker, times(1)).create(any());
        verify(docker, never()).isContainerRunning(anyString());
    }

    @Test
    void aRecentAnswerIsTrusted() {
        registry.ensureReady();
        int asked = pings.get();

        registry.ensureReady();
        assertEquals(asked, pings.get());

        registry.distrustLastAnswer();
        registry.ensureReady();
        assertEquals(asked + 1, pings.get());
    }

    @Test
    void aTagIsLookedUpInTheRegistry() {
        String url = registry.ensureReady();

        assertEquals(Optional.of("sha256:a"), registry.manifestDigest(url, "p1/app/web", "v1"));
        assertEquals(Optional.empty(), registry.manifestDigest(url, "p1/app/web", "new"));
        // Not knowing is not the same as a new tag.
        for (String unknown : List.of("broken", "undigested")) {
            assertEquals("UNAVAILABLE", assertThrows(GcpException.class,
                    () -> registry.manifestDigest(url, "p1/app/web", unknown)).getGcpStatus());
        }
    }

    @Test
    void aRegistryThatIsStoppingGetsNoMoreRequests() {
        registry.ensureReady();
        List<GcpException> refused = new ArrayList<>();
        doAnswer(call -> refused.add(assertThrows(GcpException.class, registry::ensureReady)))
                .when(docker).stopAndRemove("id", null);

        registry.stopManagedContainers();

        assertEquals("UNAVAILABLE", refused.getFirst().getGcpStatus());
    }

    @Test
    void aContainerThatNeverAnswersIsRemoved() {
        missedAnswers.set(Integer.MAX_VALUE);
        when(docker.startCreated(eq("id"), any())).thenAnswer(call -> {
            server = serve();
            // In place of the time a start can take.
            Thread.currentThread().interrupt();
            return new ContainerInfo("id", Map.of(5000, new EndpointInfo("localhost", server.getAddress().getPort())));
        });

        assertThrows(GcpException.class, registry::ensureReady);

        assertTrue(Thread.interrupted(), "the interrupt was lost");
        verify(docker).removeIfExists("id");
    }

    @Test
    void theContainerGetsTheHashOfThePasswordAndNotThePassword() throws IOException {
        List<byte[]> copied = new ArrayList<>();
        when(client.copyArchiveToContainerCmd("id").withRemotePath("/etc").withTarInputStream(any()))
                .thenAnswer(call -> {
                    copied.add(call.getArgument(0, InputStream.class).readAllBytes());
                    return mock(CopyArchiveToContainerCmd.class, RETURNS_SELF);
                });

        registry.ensureReady();

        String file = new String(copied.getFirst(), StandardCharsets.UTF_8);
        String credential = new String(Base64.getDecoder()
                .decode(registry.authorization().substring("Basic ".length())), StandardCharsets.UTF_8);
        String password = credential.substring("floci-gcp:".length());
        Matcher entry = Pattern.compile("floci-gcp:(\\$2y\\$\\S+)\n").matcher(file);
        assertTrue(entry.find(), file);
        assertTrue(OpenBSDBCrypt.checkPassword(entry.group(1), password.toCharArray()));
        assertFalse(file.contains(password));
        verify(builder).withEnv("REGISTRY_AUTH", "htpasswd");
        verify(builder).withEnv("REGISTRY_AUTH_HTPASSWD_PATH", "/etc/floci-gcp-htpasswd");
    }

    @Test
    void aContainerThatDoesNotStartIsRemoved() {
        when(docker.startCreated(eq("id"), any())).thenThrow(new IllegalStateException("port is taken"));

        assertThrows(IllegalStateException.class, registry::ensureReady);

        verify(docker).removeIfExists("id");
    }

    @Test
    void oneMissedAnswerDoesNotReplaceTheContainer() {
        String url = registry.ensureReady();
        registry.distrustLastAnswer();
        missedAnswers.set(1);

        assertEquals(url, registry.ensureReady());
        verify(docker, times(1)).create(any());
    }

    @Test
    void manifestsAreStoredWithTheirType() {
        String url = registry.ensureReady();

        HttpResponse<String> answer = registry.putManifest(url, "p1/app/web", "v1", "application/json", new byte[3]);

        assertEquals(201, answer.statusCode());
        assertEquals("PUT /v2/p1/app/web/manifests/v1 application/json 3", answer.body());
        server.stop(0);
        assertEquals("UNAVAILABLE", assertThrows(GcpException.class,
                () -> registry.putManifest(url, "p1/app/web", "v1", "application/json", new byte[3])).getGcpStatus());
    }

    @Test
    void anInterruptedRequestLeavesTheContainerAlone() {
        String url = registry.ensureReady();
        registry.distrustLastAnswer();

        Thread.currentThread().interrupt();
        assertThrows(GcpException.class, registry::ensureReady);
        assertThrows(GcpException.class,
                () -> registry.putManifest(url, "p1/app/web", "v1", "application/json", new byte[3]));

        assertTrue(Thread.interrupted(), "the interrupt was lost");
        verify(docker, times(1)).create(any());
    }

    @Test
    void anAbsoluteHostPathIsUsedInPlaceOfAVolume(@TempDir Path data) {
        when(config.storage().hostPersistentPath()).thenReturn(data.toString());

        registry.ensureReady();
        registry.stopManagedContainers();

        String images = data.resolve("artifactregistry/registry").toString();
        verify(builder).withBind(images, "/var/lib/registry");
        assertTrue(Files.isDirectory(Path.of(images)));
        verify(docker, never()).ensureVolume(anyString());
        verify(docker, never()).removeVolume(anyString());
    }

    @Test
    void theContainerIsPublishedOnlyWhenFlociRunsOnTheHost() {
        registry.ensureReady();
        verify(builder).withLoopbackDynamicPort(5000);

        when(detector.isRunningInContainer()).thenReturn(true);
        server.stop(0);
        registry.distrustLastAnswer();
        registry.ensureReady();
        verify(builder).withExposedPort(5000);
    }

    @Test
    void aContainerThatNoLongerAnswersIsReplacedWithItsImages() {
        String url = registry.ensureReady();
        server.stop(0);
        // As after a request that did not reach it.
        assertThrows(GcpException.class, () -> registry.manifestDigest(url, "p1/app/web", "v1"));

        assertNotEquals(url, registry.ensureReady());
        // Only the first start empties the volume.
        verify(docker, times(1)).removeVolume(MEMORY_VOLUME);
        verify(docker, times(2)).create(any());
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
        order.verify(docker).create(any());
    }

    private HttpServer serve() throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/v2/", exchange -> {
            if (!registry.authorization().equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
                exchange.sendResponseHeaders(401, -1);
            } else if (exchange.getRequestMethod().equals("PUT")) {
                byte[] answer = ("PUT " + exchange.getRequestURI() + " "
                        + exchange.getRequestHeaders().getFirst("Content-Type") + " "
                        + exchange.getRequestBody().readAllBytes().length).getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(201, answer.length);
                exchange.getResponseBody().write(answer);
            } else if (exchange.getRequestMethod().equals("HEAD")) {
                String tag = exchange.getRequestURI().getPath().replaceFirst(".*/", "");
                if (!tag.equals("undigested")) {
                    exchange.getResponseHeaders().add("Docker-Content-Digest", "sha256:a");
                }
                exchange.sendResponseHeaders(tag.equals("new") ? 404 : tag.equals("broken") ? 500 : 200, -1);
            } else {
                pings.incrementAndGet();
                exchange.sendResponseHeaders(missedAnswers.getAndDecrement() > 0 ? 503 : 200, -1);
            }
            exchange.close();
        });
        server.start();
        return server;
    }
}
