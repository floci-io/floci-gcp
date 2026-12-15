package io.floci.gcp.lifecycle;

import io.floci.gcp.config.EmulatorConfig;
import io.floci.gcp.core.common.ClientAddress;
import io.floci.gcp.core.common.ProjectContextGrpcInterceptor;
import io.floci.gcp.core.common.ProjectNumberGrpcInterceptor;
import io.floci.gcp.core.common.ProjectRegistry;
import io.floci.gcp.core.common.ProtoResourceFields;
import io.floci.gcp.core.common.ServiceDescriptor;
import io.floci.gcp.core.common.ServiceRegistry;
import io.floci.gcp.core.common.ServiceUsageAdapter;
import io.floci.gcp.core.common.ServiceUsageGate;
import io.floci.gcp.core.common.ServiceUsageGrpcInterceptor;
import io.floci.gcp.services.cloudlogging.AuditGrpcInterceptor;
import io.floci.gcp.services.iam.authorization.IamGrpcAuthorizationInterceptor;
import io.grpc.BindableService;
import io.grpc.Context;
import io.grpc.ServerInterceptor;
import io.grpc.ServerInterceptors;
import io.grpc.ServerServiceDefinition;
import io.grpc.Status;
import io.quarkus.runtime.Startup;
import io.vertx.core.Vertx;
import io.vertx.ext.web.Router;
import io.vertx.grpc.common.ServiceMethod;
import io.vertx.grpc.server.GrpcServerOptions;
import io.vertx.grpcio.server.GrpcIoServer;
import io.vertx.grpcio.server.GrpcIoServiceBridge;
import jakarta.annotation.PostConstruct;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

@Startup
@ApplicationScoped
public class GrpcServerManager {

    private static final Logger LOG = Logger.getLogger(GrpcServerManager.class);

    private final Vertx vertx;
    private final Router router;
    private final Instance<BindableService> services;
    private final IamGrpcAuthorizationInterceptor authorization;
    private final AuditGrpcInterceptor audit;
    private final ServiceRegistry serviceRegistry;
    private final ServiceUsageGate serviceUsageGate;
    private final ProjectRegistry projectRegistry;
    private final String defaultProjectId;
    private final int maxMessageSize;

    private GrpcIoServer grpcServer;
    private final Map<String, GrpcIoServiceBridge> bound = new HashMap<>();

    @Inject
    GrpcServerManager(Vertx vertx, Router router, Instance<BindableService> services,
            IamGrpcAuthorizationInterceptor authorization, AuditGrpcInterceptor audit, ServiceRegistry serviceRegistry,
            ServiceUsageGate serviceUsageGate, ProjectRegistry projectRegistry, EmulatorConfig config) {
        this.vertx = vertx;
        this.router = router;
        this.services = services;
        this.authorization = authorization;
        this.audit = audit;
        this.serviceRegistry = serviceRegistry;
        this.serviceUsageGate = serviceUsageGate;
        this.projectRegistry = projectRegistry;
        this.defaultProjectId = config.defaultProjectId();
        this.maxMessageSize = config.maxGrpcMessageSize();
    }

    @PostConstruct
    void init() {
        grpcServer = GrpcIoServer.server(vertx,
                new GrpcServerOptions().setMaxMessageSize(maxMessageSize));
        services.stream().forEach(this::bind);
        router.route().order(Integer.MIN_VALUE).handler(ctx -> {
            String method = ctx.request().method().name();
            String uri = ctx.request().uri();
            String contentType = ctx.request().getHeader("Content-Type");
            String path = ctx.request().path();
            if ("/health".equals(path) || "/_floci/health".equals(path) || "/_floci-gcp/health".equals(path)) {
                LOG.debugf("Incoming request: %s %s, content-type=%s", method, uri, contentType);
            } else {
                LOG.infof("Incoming request: %s %s, content-type=%s", method, uri, contentType);
            }
            String ct = ctx.request().getHeader("Content-Type");
            if (ct != null && ct.startsWith("application/grpc")) {
                long start = System.currentTimeMillis();
                String remoteAddr = ctx.request().remoteAddress() != null ? ctx.request().remoteAddress().host() : "-";
                // The Vert.x gRPC bridge forwards stream resets, but not a closed TCP connection.
                Context.CancellableContext callContext = Context.current()
                        .withValue(ClientAddress.GRPC, ClientAddress.of(ctx.request())).withCancellation();
                ctx.request().response().closeHandler(v ->
                        callContext.cancel(Status.CANCELLED.withDescription("HTTP connection closed").asException()));
                ctx.request().response().endHandler(v -> {
                    callContext.cancel(null);
                    LOG.infof("%s gRPC %s %dms", remoteAddr, path, System.currentTimeMillis() - start);
                });
                callContext.run(() -> grpcServer.handle(ctx.request()));
            } else {
                ctx.next();
            }
        });
    }

    public void bind(BindableService service, ServerInterceptor... interceptors) {
        bindGated(service, serviceRegistry.byResourceClass(service.getClass()), interceptors);
    }

    /**
     * Binds a service whose googleapis name differs from its registered descriptor's, such as the
     * BigQuery Storage API next to BigQuery. Taking the API here also keeps the gate independent of
     * the order in which startup observers register descriptors.
     */
    public void bindForApi(BindableService service, String apiName, String apiTitle,
            ServiceUsageAdapter usageAdapter) {
        bindGated(service, Optional.of(ServiceDescriptor.builder(apiName).api(apiName, apiTitle)
                .usageAdapter(usageAdapter).build()));
    }

    private void bindGated(BindableService service, Optional<ServiceDescriptor> api, ServerInterceptor... interceptors) {
        // Innermost, so the handler and the service's own interceptors see the project of the call.
        ServerServiceDefinition scoped = ServerInterceptors.intercept(service,
                new ProjectContextGrpcInterceptor(defaultProjectId, projectRegistry,
                        api.map(ServiceDescriptor::requestDomains).orElse(Set.of())));
        ProtoResourceFields.register(scoped);
        // Audit wraps IAM, so a call IAM refuses is recorded with its status.
        ServerServiceDefinition authorized = ServerInterceptors.intercept(
                ServerInterceptors.intercept(scoped, interceptors), authorization, audit);
        // The interceptor applied last runs first, so a disabled API answers SERVICE_DISABLED before IAM runs.
        ServerServiceDefinition gated = api
                .filter(serviceUsageGate::gates)
                .map(descriptor -> ServerInterceptors.intercept(authorized,
                        new ServiceUsageGrpcInterceptor(serviceUsageGate, descriptor, defaultProjectId)))
                .orElse(authorized);
        // Outermost, so the gate and IAM check the project ID the handler acts on, never a number.
        ServerServiceDefinition canonical = ServerInterceptors.intercept(gated,
                new ProjectNumberGrpcInterceptor(projectRegistry));
        register(canonical.getServiceDescriptor().getName(), GrpcIoServiceBridge.bridge(() -> canonical));
    }

    /**
     * Vert.x refuses a second service of the same name, so binding a service again replaces the
     * handlers of the one bound before, which is what binding did on Vert.x 4.
     */
    private synchronized void register(String serviceName, GrpcIoServiceBridge bridge) {
        GrpcIoServiceBridge previous = bound.put(serviceName, bridge);
        if (previous == null) {
            bridge.bind(grpcServer);
            return;
        }
        previous.methods().forEach(this::removeHandler);
        bridge.methods().forEach(method -> replaceHandler(bridge, method));
    }

    private <Req, Resp> void removeHandler(ServiceMethod<Req, Resp> method) {
        grpcServer.callHandler(method, null);
    }

    private <Req, Resp> void replaceHandler(GrpcIoServiceBridge bridge, ServiceMethod<Req, Resp> method) {
        grpcServer.callHandler(method, bridge.handler(method));
    }
}
