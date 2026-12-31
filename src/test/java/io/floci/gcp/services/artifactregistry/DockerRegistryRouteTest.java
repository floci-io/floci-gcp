package io.floci.gcp.services.artifactregistry;

import com.google.rpc.Status;
import io.floci.gcp.core.common.GcpException;
import io.floci.gcp.core.common.ServiceDescriptor;
import io.floci.gcp.core.common.ServiceRegistry;
import io.floci.gcp.core.common.ServiceUsageGate;
import io.floci.gcp.services.cloudrun.CloudRunUrlService;
import io.vertx.core.Handler;
import io.vertx.core.Vertx;
import io.vertx.core.VertxOptions;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpClientOptions;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.HttpServer;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.http.HttpVersion;
import io.vertx.ext.web.Router;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.IOException;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The route on a real port, in front of a stand-in for the registry container. {@code HttpClient} is the JDK's;
 * Vert.x's is named in full.
 */
class DockerRegistryRouteTest {

    private static final String IMAGE = "/v2/us-central1-docker.pkg.dev/p1/app/web/";
    private static final String STORED = "/v2/us-central1/p1/app/1-2/web/";

    private final Vertx vertx = Vertx.vertx();
    private final HttpClient http = HttpClient.newHttpClient();
    private final ArtifactRegistryService service = mock(ArtifactRegistryService.class);
    private final DockerRegistry registry = mock(DockerRegistry.class);
    private final CloudRunUrlService cloudRunUrls = mock(CloudRunUrlService.class);
    private final ServiceRegistry serviceRegistry = mock(ServiceRegistry.class);
    private final ServiceUsageGate serviceUsageGate = mock(ServiceUsageGate.class);
    private final List<String> forwarded = new CopyOnWriteArrayList<>();
    private final List<HttpServer> registryServers = new CopyOnWriteArrayList<>();
    private final CountDownLatch registryRequestClosed = new CountDownLatch(1);
    private final CountDownLatch clientArrived = new CountDownLatch(1);
    private final CountDownLatch clientLeft = new CountDownLatch(1);
    private int port;

    @BeforeEach
    void setUp() throws Exception {
        int registryPort = listen(this::answerAsRegistry);
        when(registry.ensureReady()).thenReturn("http://localhost:" + registryPort);
        when(registry.authorization()).thenReturn("Basic registry");
        when(service.storedImageName(any())).thenReturn("us-central1/p1/app/1-2/web");
        Router router = Router.router(vertx);
        router.route().order(Integer.MIN_VALUE).handler(ctx -> {
            ctx.request().connection().closeHandler(closed -> clientLeft.countDown());
            clientArrived.countDown();
            ctx.next();
        });
        new DockerRegistryRoute(service, registry, cloudRunUrls, serviceRegistry, serviceUsageGate, vertx)
                .register(router);
        router.route().handler(ctx -> ctx.response().end("another API"));
        port = listen(router::handle);
    }

    @AfterEach
    void tearDown() throws Exception {
        vertx.close().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
    }

    @Test
    void theRegistryIsFoundWithoutALogin() throws Exception {
        assertEquals(200, send("GET", "/v2/", null).statusCode());
        assertEquals("registry/2.0",
                send("GET", "/v2/", null).headers().firstValue("Docker-Distribution-API-Version").orElseThrow());
    }

    @Test
    void anUploadReachesTheStoredNameAndItsAnswerKeepsTheClientsName() throws Exception {
        HttpResponse<String> answer = send("POST", IMAGE + "blobs/uploads/?mount=sha256:a", "layer");

        assertEquals(202, answer.statusCode());
        assertEquals(IMAGE + "blobs/uploads/id?_state=x", answer.headers().firstValue("Location").orElseThrow());
        // Neither the client's credentials nor a layer to mount, in the query or as a form, are for the container.
        assertEquals(List.of("POST " + STORED + "blobs/uploads/ auth=Basic registry type=null layer"), forwarded);
    }

    @Test
    void aPushedManifestIsAnsweredWithTheClientsName() throws Exception {
        HttpResponse<String> stored = mock();
        when(stored.statusCode()).thenReturn(201);
        when(stored.body()).thenReturn("");
        when(stored.headers()).thenReturn(HttpHeaders.of(
                Map.of("Docker-Content-Digest", List.of("sha256:a"), "Location", List.of(STORED)), (k, v) -> true));
        when(service.pushManifest(any(), eq("v1"), eq("text/plain"), eq("{}".getBytes(StandardCharsets.UTF_8))))
                .thenReturn(stored);

        HttpResponse<String> answer = send("PUT", IMAGE + "manifests/v1", "{}");

        assertEquals(201, answer.statusCode());
        assertEquals("sha256:a", answer.headers().firstValue("Docker-Content-Digest").orElseThrow());
        assertEquals(IMAGE + "manifests/sha256:a", answer.headers().firstValue("Location").orElseThrow());
    }

    /** Docker uses HTTP/2 when floci-gcp serves TLS. */
    @Test
    void refusalsOverHttp2AreWholeAnswers() throws Exception {
        List<Throwable> unhandled = new CopyOnWriteArrayList<>();
        vertx.exceptionHandler(unhandled::add);
        when(service.storedImageName(any())).thenThrow(GcpException.notFound("Repository \"app\" not found"));
        when(service.pushManifest(any(), anyString(), any(), any()))
                .thenThrow(GcpException.invalidArgument("cannot update tag v1."));
        io.vertx.core.http.HttpClient http2 = vertx.createHttpClient(new HttpClientOptions()
                .setProtocolVersion(HttpVersion.HTTP_2).setHttp2ClearTextUpgrade(false));

        assertEquals("404 HTTP_2 0", refusal(http2, HttpMethod.HEAD, Buffer.buffer()));
        assertTrue(refusal(http2, HttpMethod.PUT, Buffer.buffer("{}")).startsWith("400 HTTP_2 "));
        // A later answer on the connection, so that anything the first ones left behind has been reported.
        assertEquals("404 HTTP_2 0", refusal(http2, HttpMethod.HEAD, Buffer.buffer()));
        assertEquals(List.of(), unhandled);
    }

    private String refusal(io.vertx.core.http.HttpClient client, HttpMethod method, Buffer body) throws Exception {
        return client.request(method, port, "localhost", IMAGE + "manifests/v1")
                .compose(request -> request.send(body))
                .compose(answer -> answer.body().map(content ->
                        answer.statusCode() + " " + answer.version() + " " + content.length()))
                .toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
    }

    @Test
    void layersAreStreamedBothWays() throws Exception {
        String layer = "x".repeat(3_000_000);

        assertEquals("3000000", send("PATCH", IMAGE + "blobs/uploads/id?_state=x", layer).body());
        assertEquals(List.of("PATCH " + STORED + "blobs/uploads/id?_state=x"), forwarded);
        // Without a Content-Length, as Docker sends a layer it is still compressing.
        assertEquals("3000000", http.send(HttpRequest.newBuilder(uri(IMAGE + "blobs/uploads/id"))
                .version(HttpClient.Version.HTTP_1_1).timeout(Duration.ofSeconds(10))
                .method("PATCH", HttpRequest.BodyPublishers.fromPublisher(HttpRequest.BodyPublishers.ofString(layer)))
                .build(), HttpResponse.BodyHandlers.ofString()).body());

        assertEquals(layer, send("GET", IMAGE + "blobs/sha256:big", null).body());
        assertEquals(layer, send("GET", IMAGE + "blobs/sha256%3Abig", null).body());
        HttpResponse<String> head = send("HEAD", IMAGE + "blobs/sha256:big", null);
        assertEquals("3000000", head.headers().firstValue("Content-Length").orElseThrow());
    }

    @Test
    void aClientIsAskedForTheBodyItHoldsBack() throws Exception {
        for (String request : List.of("PATCH " + IMAGE + "blobs/uploads/id", "PUT " + IMAGE + "manifests/v1")) {
            try (Socket client = open(request + " HTTP/1.1\r\nHost: localhost\r\nContent-Length: 4\r\n"
                    + "Expect: 100-continue\r\n\r\n")) {
                client.setSoTimeout(10_000);
                byte[] answer = client.getInputStream().readNBytes("HTTP/1.1 100 Continue".length());
                assertEquals("HTTP/1.1 100 Continue", new String(answer, StandardCharsets.US_ASCII));
            }
        }
    }

    @Test
    void aBodyTheRegistryDoesNotGetIsNotAnnounced() throws Exception {
        assertEquals(200, send("GET", IMAGE + "tags/list", "body").statusCode());
    }

    @Test
    @Timeout(20)
    void aLayerTheRegistryBreaksOffIsNotTakenForAWholeOne() {
        IOException broken = assertThrows(IOException.class, () -> send("GET", IMAGE + "blobs/sha256:broken", null));
        assertFalse(broken instanceof HttpTimeoutException, "the client was left waiting");
        verify(registry).distrustLastAnswer();
    }

    @Test
    void aClientThatLeavesFreesTheRegistry() throws Exception {
        try (Socket client = open("GET " + IMAGE + "blobs/sha256:endless HTTP/1.1\r\nHost: localhost\r\n\r\n")) {
            assertTrue(client.getInputStream().read() >= 0);
        }
        assertTrue(registryRequestClosed.await(10, TimeUnit.SECONDS), "the registry is still sending");
    }

    @Test
    void aClientThatLeavesBeforeTheRegistryIsReadyNeverReachesIt() throws Exception {
        CountDownLatch ready = new CountDownLatch(1);
        String registryUrl = registry.ensureReady();
        when(registry.ensureReady()).thenAnswer(call -> {
            assertTrue(ready.await(10, TimeUnit.SECONDS));
            return registryUrl;
        });
        try (Socket client = open("PATCH " + IMAGE + "blobs/uploads/id HTTP/1.1\r\nHost: localhost\r\n"
                + "Content-Length: 100\r\n\r\npart")) {
            assertTrue(clientArrived.await(10, TimeUnit.SECONDS));
        }
        assertTrue(clientLeft.await(10, TimeUnit.SECONDS));
        ready.countDown();

        assertEquals(200, send("GET", IMAGE + "tags/list", null).statusCode());
        assertEquals(List.of(), forwarded);
    }

    @Test
    void requestsWaitingForTheRegistryLeaveWorkersToOtherApis() throws Exception {
        String registryUrl = registry.ensureReady();
        assertOtherApisAnswerWhileRequestsWait("GET", IMAGE + "tags/list", null, 200,
                held -> when(registry.ensureReady()).thenAnswer(call -> {
                    held.run();
                    return registryUrl;
                }));
    }

    @Test
    void manifestsWaitingForTheRegistryLeaveWorkersToOtherApis() throws Exception {
        HttpResponse<String> stored = mock();
        when(stored.statusCode()).thenReturn(201);
        when(stored.body()).thenReturn("");
        when(stored.headers()).thenReturn(HttpHeaders.of(Map.of(), (k, v) -> true));
        assertOtherApisAnswerWhileRequestsWait("PUT", IMAGE + "manifests/v1", "{}", 201,
                held -> when(service.pushManifest(any(), anyString(), any(), any())).thenAnswer(call -> {
                    held.run();
                    return stored;
                }));
    }

    @Test
    void pushesWaitingForTheRegistryLeaveThreadsToPulls() throws Exception {
        CountDownLatch waiting = new CountDownLatch(20);
        CountDownLatch ready = new CountDownLatch(1);
        when(service.pushManifest(any(), anyString(), any(), any())).thenAnswer(call -> {
            waiting.countDown();
            assertTrue(ready.await(30, TimeUnit.SECONDS));
            throw GcpException.invalidArgument("released");
        });
        List<CompletableFuture<HttpResponse<String>>> pushes = new ArrayList<>();
        try {
            for (int i = 0; i < 20; i++) {
                pushes.add(http.sendAsync(request("PUT", IMAGE + "manifests/v1", "{}", Duration.ofSeconds(30)),
                        HttpResponse.BodyHandlers.ofString()));
            }
            // On the threads of the lookups all of them get in. On their own thread they queue, and this gives up.
            waiting.await(2, TimeUnit.SECONDS);

            assertEquals(200, http.send(request("GET", IMAGE + "tags/list", null, Duration.ofSeconds(5)),
                    HttpResponse.BodyHandlers.ofString()).statusCode());
        } finally {
            ready.countDown();
        }
        for (CompletableFuture<HttpResponse<String>> push : pushes) {
            assertEquals(400, push.get(30, TimeUnit.SECONDS).statusCode());
        }
    }

    /** Sends as many requests as Vert.x has workers, and holds each of them where it waits for the registry. */
    private void assertOtherApisAnswerWhileRequestsWait(String method, String path, String body, int status,
                                                        Handler<Runnable> holdAt) throws Exception {
        int workers = VertxOptions.DEFAULT_WORKER_POOL_SIZE;
        CountDownLatch waiting = new CountDownLatch(workers);
        CountDownLatch ready = new CountDownLatch(1);
        holdAt.handle(() -> {
            waiting.countDown();
            try {
                assertTrue(ready.await(30, TimeUnit.SECONDS));
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
        });
        List<CompletableFuture<HttpResponse<String>>> answers = new ArrayList<>();
        try {
            for (int i = 0; i < workers; i++) {
                answers.add(http.sendAsync(request(method, path, body, Duration.ofSeconds(30)),
                        HttpResponse.BodyHandlers.ofString()));
            }
            // On the shared workers all of them get in. On a smaller pool of their own some queue, and this gives up.
            waiting.await(2, TimeUnit.SECONDS);

            assertEquals("another API", assertDoesNotThrow(() -> vertx.executeBlocking(() -> "another API")
                            .toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS),
                    "requests that wait for the registry hold every worker"));
        } finally {
            ready.countDown();
        }
        for (CompletableFuture<HttpResponse<String>> answer : answers) {
            assertEquals(status, answer.get(30, TimeUnit.SECONDS).statusCode());
        }
    }

    @Test
    void theTagListAndErrorsHoldTheClientsName() throws Exception {
        assertEquals("{\"name\":\"us-central1-docker.pkg.dev/p1/app/web\",\"tags\":[\"v1\"]}",
                send("GET", IMAGE + "tags/list", null).body());
        HttpResponse<String> missing = send("GET", IMAGE + "manifests/none", null);
        assertEquals(404, missing.statusCode());
        assertEquals("{\"detail\":{\"name\":\"us-central1-docker.pkg.dev/p1/app/web\"}}", missing.body());
    }

    @Test
    void otherPathsAndCloudRunHostsAreLeftToTheirServices() throws Exception {
        assertEquals("another API", send("GET", "/v2/projects/p1/locations/us-central1/services", null).body());

        when(cloudRunUrls.parseHost("localhost"))
                .thenReturn(Optional.of(mock(CloudRunUrlService.ParsedHost.class)));
        assertEquals("another API", send("GET", "/v2/", null).body());
        assertEquals("another API", send("GET", IMAGE + "tags/list", null).body());
    }

    @Test
    void refusalsAreRegistryErrors() throws Exception {
        assertError(404, "UNSUPPORTED", send("GET", IMAGE + "referrers/sha256:a", null));
        assertError(400, "NAME_INVALID", send("GET", "/v2/us-docker.pkg.dev/p1/app/manifests/v1", null));
        assertError(405, "UNSUPPORTED", send("DELETE", IMAGE + "manifests/sha256:a", null));
        assertError(405, "UNSUPPORTED", send("DELETE", IMAGE + "blobs/sha256:a", null));

        when(service.storedImageName(any())).thenThrow(GcpException.notFound("Repository \"app\" not found"));
        assertError(404, "NAME_UNKNOWN", send("POST", IMAGE + "blobs/uploads/", "x".repeat(1_000_000)));
        HttpResponse<String> head = send("HEAD", IMAGE + "manifests/v1", null);
        assertEquals(404, head.statusCode());
        assertEquals("", head.body());

        when(service.pushManifest(any(), anyString(), any(), any()))
                .thenThrow(GcpException.invalidArgument("cannot update tag v1."));
        assertError(400, "MANIFEST_INVALID", send("PUT", IMAGE + "manifests/v1", "{}"));
        assertError(413, "MANIFEST_INVALID", send("PUT", IMAGE + "manifests/v1", "x".repeat(4 * 1024 * 1024 + 1)));

        when(registry.ensureReady()).thenThrow(new IllegalStateException("no Docker"));
        assertError(404, "NAME_UNKNOWN", send("GET", IMAGE + "tags/list", null));
        doThrow(GcpException.unavailable("mock")).when(service).requireRegistry();
        assertError(503, "UNAVAILABLE", send("GET", "/v2/", null));
        assertTrue(forwarded.isEmpty(), forwarded.toString());
    }

    @Test
    void aRegistryThatCannotStartIsUnavailable() throws Exception {
        when(registry.ensureReady()).thenThrow(new IllegalStateException("no Docker"));
        assertError(503, "UNAVAILABLE", send("GET", IMAGE + "tags/list", null));
    }

    @Test
    void anUploadCanBeCancelled() throws Exception {
        assertEquals(204, send("DELETE", IMAGE + "blobs/uploads/id", null).statusCode());
    }

    @Test
    void aRegistryThatCannotBeReachedIsAskedAgainNextTime() throws Exception {
        int closed = listen(request -> { });
        registryServers.getLast().close().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
        when(registry.ensureReady()).thenReturn("http://localhost:" + closed);

        assertError(503, "UNAVAILABLE", send("GET", IMAGE + "tags/list", null));

        verify(registry).distrustLastAnswer();
    }

    @Test
    void aProjectWithTheApiDisabledIsDenied() throws Exception {
        ServiceDescriptor api = mock(ServiceDescriptor.class);
        when(serviceRegistry.byResourceClass(ArtifactRegistryController.class)).thenReturn(Optional.of(api));
        when(serviceUsageGate.isDenied(api, "p1")).thenReturn(true);
        when(serviceUsageGate.status(api, "p1")).thenReturn(Status.newBuilder().setMessage("disabled").build());

        assertError(403, "DENIED", send("GET", IMAGE + "tags/list", null));
        assertError(403, "DENIED", send("PUT", IMAGE + "manifests/v1", "{}"));
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    private void answerAsRegistry(HttpServerRequest request) {
        if (request.method() == HttpMethod.PATCH) {
            // Recorded when it arrives, whether or not its body does.
            forwarded.add("PATCH " + request.uri());
        }
        if (request.path().endsWith("sha256:endless")) {
            request.response().closeHandler(closed -> registryRequestClosed.countDown());
            request.response().putHeader("Content-Length", "1000000000").write("x".repeat(1_000_000));
            return;
        }
        if (request.path().endsWith("sha256:broken")) {
            request.response().putHeader("Content-Length", "1000").write("part")
                    .onComplete(written -> request.connection().close());
            return;
        }
        request.body().onSuccess(body -> {
            if (request.method() == HttpMethod.DELETE) {
                request.response().setStatusCode(204).end();
            } else if (request.method() == HttpMethod.PATCH) {
                request.response().setStatusCode(202).end(String.valueOf(body.length()));
            } else if (request.path().endsWith("sha256:big")) {
                request.response().putHeader("Content-Length", "3000000");
                if (request.method() == HttpMethod.HEAD) {
                    request.response().end();
                } else {
                    request.response().end("x".repeat(3_000_000));
                }
            } else if (request.method() == HttpMethod.POST) {
                forwarded.add("POST " + request.uri() + " auth=" + request.getHeader("Authorization") + " type="
                        + request.getHeader("Content-Type") + " " + body);
                request.response().setStatusCode(202).putHeader("Location", STORED + "blobs/uploads/id?_state=x").end();
            } else if (request.path().equals(STORED + "tags/list")) {
                request.response().end("{\"name\":\"us-central1/p1/app/1-2/web\",\"tags\":[\"v1\"]}");
            } else {
                request.response().setStatusCode(404).end("{\"detail\":{\"name\":\"us-central1/p1/app/1-2/web\"}}");
            }
        });
    }

    private int listen(Handler<HttpServerRequest> handler) throws Exception {
        HttpServer server = vertx.createHttpServer().requestHandler(handler);
        registryServers.add(server);
        return server.listen(0).toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS).actualPort();
    }

    private URI uri(String path) {
        return URI.create("http://localhost:" + port + path);
    }

    private Socket open(String request) throws IOException {
        Socket client = new Socket("localhost", port);
        client.getOutputStream().write(request.getBytes(StandardCharsets.US_ASCII));
        return client;
    }

    private HttpResponse<String> send(String method, String path, String body) throws Exception {
        return http.send(request(method, path, body, Duration.ofSeconds(10)), HttpResponse.BodyHandlers.ofString());
    }

    private HttpRequest request(String method, String path, String body, Duration timeout) {
        return HttpRequest.newBuilder(uri(path))
                .version(HttpClient.Version.HTTP_1_1)
                .timeout(timeout)
                .header("Authorization", "Bearer token")
                .header("Content-Type", "text/plain")
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofString(body))
                .build();
    }

    private static void assertError(int status, String code, HttpResponse<String> answer) {
        assertEquals(status, answer.statusCode(), answer.body());
        assertTrue(answer.body().startsWith("{\"errors\":[{\"code\":\"" + code + "\","), answer.body());
    }
}
