package io.floci.gcp.services.artifactregistry;

import io.floci.gcp.core.common.GcpException;
import io.floci.gcp.core.common.ServiceRegistry;
import io.floci.gcp.core.common.ServiceUsageGate;
import io.floci.gcp.services.cloudrun.CloudRunUrlService;
import io.vertx.core.Vertx;
import io.vertx.core.WorkerExecutor;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpClient;
import io.vertx.core.http.HttpClientOptions;
import io.vertx.core.http.HttpClientRequest;
import io.vertx.core.http.HttpClientResponse;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.http.HttpServerResponse;
import io.vertx.core.http.PoolOptions;
import io.vertx.core.http.RequestOptions;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.Router;
import io.vertx.ext.web.RoutingContext;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.net.URI;
import java.net.http.HttpResponse;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The Docker Registry HTTP API of Artifact Registry's Docker repositories, for {@code docker push} and
 * {@code docker pull} of {@code localhost:4588/{location}-docker.pkg.dev/{project}/{repository}/{image}}. It needs
 * no login, and passes requests on to the {@link DockerRegistry} container.
 *
 * <p>A Vert.x route rather than a JAX-RS resource, so that layers are streamed and are not held to
 * {@code floci-gcp.max-request-size}, which Quarkus checks before JAX-RS.
 */
@ApplicationScoped
public class DockerRegistryRoute {

    private static final Logger LOG = Logger.getLogger(DockerRegistryRoute.class);

    private static final Pattern REGISTRY_PATH = Pattern.compile("/v2/[a-z0-9-]+-docker\\.pkg\\.dev/.*");
    private static final Pattern IMAGE_REQUEST = Pattern.compile("/v2/(?<name>.+)/"
            + "(?<operation>(?:manifests|blobs)/\\w[\\w.:+=-]*|tags/list|blobs/uploads/[\\w=-]*)");
    private static final String MANIFESTS = "manifests/";
    private static final String UPLOADS = "blobs/uploads/";
    /** The registry's own limit. */
    private static final int MAX_MANIFEST_BYTES = 4 * 1024 * 1024;
    private static final Set<String> NOT_FORWARDED = Set.of("host", "authorization", "expect", "connection",
            "keep-alive", "proxy-authenticate", "proxy-authorization", "te", "trailer", "transfer-encoding", "upgrade");
    /**
     * More connections than the streams of one HTTP/2 client. With fewer, its paused uploads could use up the flow
     * control window that the uploads holding the connections need to finish.
     */
    private static final int MAX_REGISTRY_CONNECTIONS = 1024;
    /**
     * Threads for the lookups, which wait while the container starts or does not answer. Any number of such requests
     * leaves Quarkus's shared threads to the other APIs. The manifest pushes have a thread of their own: the service
     * takes them one at a time, and those that wait would hold these.
     */
    private static final int LOOKUP_THREADS = 20;

    private final ArtifactRegistryService service;
    private final DockerRegistry registry;
    private final CloudRunUrlService cloudRunUrls;
    private final ServiceRegistry serviceRegistry;
    private final ServiceUsageGate serviceUsageGate;
    private final WorkerExecutor lookups;
    private final WorkerExecutor manifestPushes;
    private final HttpClient client;

    @Inject
    public DockerRegistryRoute(ArtifactRegistryService service, DockerRegistry registry,
                               CloudRunUrlService cloudRunUrls, ServiceRegistry serviceRegistry,
                               ServiceUsageGate serviceUsageGate, Vertx vertx) {
        this.service = service;
        this.registry = registry;
        this.cloudRunUrls = cloudRunUrls;
        this.serviceRegistry = serviceRegistry;
        this.serviceUsageGate = serviceUsageGate;
        this.lookups = vertx.createSharedWorkerExecutor("docker-registry", LOOKUP_THREADS);
        this.manifestPushes = vertx.createSharedWorkerExecutor("docker-registry-push", 1);
        this.client = vertx.createHttpClient(new HttpClientOptions().setConnectTimeout(5_000),
                new PoolOptions().setHttp1MaxSize(MAX_REGISTRY_CONNECTIONS));
    }

    /** Vert.x outlives a reload in dev mode, and would keep them. */
    @PreDestroy
    void close() {
        lookups.close();
        manifestPushes.close();
        client.close();
    }

    void register(@Observes Router router) {
        router.route("/v2/*").order(Integer.MIN_VALUE + 1).handler(this::handle);
    }

    private void handle(RoutingContext ctx) {
        HttpServerRequest request = ctx.request();
        // Some clients escape the colon of a digest. Nothing else in these paths is ever escaped.
        String path = request.path().replace("%3A", ":").replace("%3a", ":");
        boolean ping = path.equals("/v2") || path.equals("/v2/");
        // The other /v2 paths are those of Google APIs, and a Cloud Run service answers any path on its own host.
        if (!ping && !REGISTRY_PATH.matcher(path).matches()
                || request.authority() != null && cloudRunUrls.parseHost(request.authority().host()).isPresent()) {
            ctx.next();
            return;
        }
        ctx.response().putHeader("Docker-Distribution-API-Version", "registry/2.0");
        try {
            service.requireRegistry();
        } catch (GcpException e) {
            fail(ctx, e);
            return;
        }
        if (ping) {
            ctx.response().putHeader("Content-Type", "application/json").end("{}");
            return;
        }
        Matcher parts = IMAGE_REQUEST.matcher(path);
        if (!parts.matches()) {
            error(ctx, 404, "UNSUPPORTED", "The operation is not supported: " + path);
            return;
        }
        Optional<DockerImagePath> image = DockerImagePath.parse(parts.group("name"));
        if (image.isEmpty()) {
            error(ctx, 400, "NAME_INVALID", "Invalid image name " + parts.group("name")
                    + ", expected LOCATION-docker.pkg.dev/PROJECT/REPOSITORY/IMAGE");
            return;
        }
        String operation = parts.group("operation");
        if (request.method() == HttpMethod.DELETE && !operation.startsWith(UPLOADS)) {
            // Not left to the registry, which can be another image: the record of the image would stay.
            error(ctx, 405, "UNSUPPORTED", "Images cannot be deleted one by one");
            return;
        }
        if (request.method() == HttpMethod.PUT && operation.startsWith(MANIFESTS)) {
            pushManifest(ctx, image.get(), operation.substring(MANIFESTS.length()));
            return;
        }
        request.pause();
        lookups.executeBlocking(() -> {
            requireApiEnabled(image.get());
            String storedName = service.storedImageName(image.get());
            return new StoredImage(registry.ensureReady(), storedName);
        }, false).onSuccess(stored -> forward(ctx, image.get(), operation, stored))
                .onFailure(failure -> fail(ctx, failure));
    }

    /** Where the registry container keeps an image. */
    private record StoredImage(String registryUrl, String name) {
    }

    private void requireApiEnabled(DockerImagePath image) {
        serviceRegistry.byResourceClass(ArtifactRegistryController.class)
                .filter(api -> serviceUsageGate.isDenied(api, image.project()))
                .ifPresent(api -> {
                    throw GcpException.permissionDenied(serviceUsageGate.status(api, image.project()).getMessage());
                });
    }

    /** A manifest is read whole, since the service records what it says about the image. */
    private void pushManifest(RoutingContext ctx, DockerImagePath image, String reference) {
        HttpServerRequest request = ctx.request();
        askForBody(ctx);
        Buffer manifest = Buffer.buffer();
        request.handler(chunk -> {
            if (manifest.length() <= MAX_MANIFEST_BYTES) {
                manifest.appendBuffer(chunk);
            }
        });
        request.endHandler(end -> {
            if (manifest.length() > MAX_MANIFEST_BYTES) {
                error(ctx, 413, "MANIFEST_INVALID", "The manifest is larger than " + MAX_MANIFEST_BYTES + " bytes");
                return;
            }
            manifestPushes.executeBlocking(() -> {
                requireApiEnabled(image);
                return service.pushManifest(image, reference, request.getHeader("Content-Type"), manifest.getBytes());
            }, false).onSuccess(answer -> answerPush(ctx, image, answer)).onFailure(failure -> fail(ctx, failure));
        });
    }

    private static void answerPush(RoutingContext ctx, DockerImagePath image, HttpResponse<String> answer) {
        HttpServerResponse response = ctx.response().setStatusCode(answer.statusCode());
        answer.headers().firstValue("Content-Type").ifPresent(type -> response.putHeader("Content-Type", type));
        answer.headers().firstValue("Docker-Content-Digest").ifPresent(digest -> response
                .putHeader("Docker-Content-Digest", digest)
                .putHeader("Location", "/v2/" + image.name() + "/manifests/" + digest));
        response.end(answer.body());
    }

    private void forward(RoutingContext ctx, DockerImagePath image, String operation, StoredImage stored) {
        HttpServerRequest request = ctx.request();
        // A POST starts an upload, and could name an image to mount a layer from: by the client's name, which the
        // registry does not know, or by the stored one of a deleted repository. Without its query and the type of
        // a form, it always starts an empty upload, as for a missing source.
        String query = request.query() == null || request.method() == HttpMethod.POST ? "" : "?" + request.query();
        URI registryUrl = URI.create(stored.registryUrl());
        client.request(new RequestOptions()
                        .setMethod(request.method())
                        .setHost(registryUrl.getHost())
                        .setPort(registryUrl.getPort())
                        .setURI("/v2/" + stored.name() + "/" + operation + query))
                .onSuccess(upstream -> forward(ctx, image, operation, stored, upstream))
                .onFailure(failure -> fail(ctx, failure));
    }

    private void forward(RoutingContext ctx, DockerImagePath image, String operation, StoredImage stored,
                         HttpClientRequest upstream) {
        HttpServerRequest request = ctx.request();
        // Without a handler Vert.x logs an error for every client that goes away.
        upstream.exceptionHandler(failure -> LOG.debugf(failure, "Request to the registry container failed"));
        if (ctx.response().closed()) {
            // The client left while the registry was looked up, and Vert.x does not tell a handler set afterwards.
            upstream.reset();
            return;
        }
        boolean hasBody = request.method() == HttpMethod.POST || request.method() == HttpMethod.PUT
                || request.method() == HttpMethod.PATCH;
        ctx.response().closeHandler(closed -> upstream.reset());
        request.headers().forEach((name, value) -> {
            String header = name.toLowerCase(Locale.ROOT);
            if (!NOT_FORWARDED.contains(header) && (hasBody || !header.equals("content-length"))
                    && !(request.method() == HttpMethod.POST && header.equals("content-type"))) {
                upstream.headers().add(name, value);
            }
        });
        upstream.putHeader("Authorization", registry.authorization());
        upstream.response()
                .onSuccess(response -> answer(ctx, image, operation, stored, response))
                .onFailure(failure -> fail(ctx, failure));
        if (hasBody) {
            askForBody(ctx);
            upstream.setChunked(request.getHeader("Content-Length") == null);
            // A client that goes away must not leave the registry with a layer that looks complete.
            request.pipe().endOnFailure(false).to(upstream).onFailure(failure -> upstream.reset());
        } else {
            upstream.end();
            request.resume();
        }
    }

    /** A client that sent {@code Expect: 100-continue} holds its body back until it is asked for. */
    private static void askForBody(RoutingContext ctx) {
        if ("100-continue".equalsIgnoreCase(ctx.request().getHeader("Expect"))) {
            ctx.response().writeContinue();
        }
    }

    /** Passes on the registry's answer, with the name the client used in place of the stored one. */
    private void answer(RoutingContext ctx, DockerImagePath image, String operation, StoredImage stored,
                        HttpClientResponse upstream) {
        HttpServerResponse response = ctx.response().setStatusCode(upstream.statusCode());
        upstream.headers().forEach((name, value) -> {
            String header = name.toLowerCase(Locale.ROOT);
            if (header.equals("location") || header.equals("link")) {
                response.putHeader(name, value.replace("/v2/" + stored.name() + "/", "/v2/" + image.name() + "/"));
            } else if (!NOT_FORWARDED.contains(header)) {
                response.putHeader(name, value);
            }
        });
        if (operation.equals("tags/list") || upstream.statusCode() >= 400) {
            response.headers().remove("Content-Length");
            upstream.body()
                    .onSuccess(body -> response.end(
                            body.toString().replace('"' + stored.name() + '"', '"' + image.name() + '"')))
                    .onFailure(failure -> fail(ctx, failure));
        } else {
            upstream.pipe().endOnFailure(false).to(response).onFailure(failure -> {
                registry.distrustLastAnswer();
                response.reset();
            });
        }
    }

    private void fail(RoutingContext ctx, Throwable failure) {
        if (failure instanceof GcpException known) {
            String code = switch (known.getHttpStatus()) {
                case 400 -> "MANIFEST_INVALID";
                case 403 -> "DENIED";
                case 404 -> "NAME_UNKNOWN";
                default -> "UNAVAILABLE";
            };
            error(ctx, known.getHttpStatus(), code, known.getMessage());
            return;
        }
        registry.distrustLastAnswer();
        if (ctx.response().closed()) {
            LOG.debugf(failure, "Client left during %s %s", ctx.request().method(), ctx.request().path());
            return;
        }
        LOG.warnf(failure, "%s %s failed", ctx.request().method(), ctx.request().path());
        error(ctx, 503, "UNAVAILABLE", "The registry is unavailable: " + failure.getMessage());
    }

    private static void error(RoutingContext ctx, int status, String code, String message) {
        HttpServerResponse response = ctx.response();
        if (response.closed()) {
            return;
        }
        if (response.headWritten()) {
            response.reset();
            return;
        }
        response.setStatusCode(status).putHeader("Content-Type", "application/json");
        if (ctx.request().method() == HttpMethod.HEAD) {
            response.end();
        } else {
            response.end(new JsonObject().put("errors", new JsonArray().add(
                    new JsonObject().put("code", code).put("message", message))).encode());
        }
        if (!ctx.request().isEnded()) {
            // What is left of a paused body would hold up the connection's next request.
            ctx.request().resume();
        }
    }
}
