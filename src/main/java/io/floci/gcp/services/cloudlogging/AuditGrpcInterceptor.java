package io.floci.gcp.services.cloudlogging;

import com.google.iam.v1.GetIamPolicyRequest;
import com.google.iam.v1.SetIamPolicyRequest;
import com.google.protobuf.Message;
import io.floci.gcp.core.common.ClientAddress;
import io.floci.gcp.core.common.ProtoJson;
import io.floci.gcp.services.iam.IamPolicyWriteCapture;
import io.floci.gcp.services.iam.authorization.AuditRequest;
import io.floci.gcp.services.iam.authorization.IamAuthorizationAdapter;
import io.floci.gcp.services.iam.authorization.IamAuthorizationRegistry;
import io.floci.gcp.services.iam.authorization.IamOperation;
import io.grpc.ForwardingServerCall.SimpleForwardingServerCall;
import io.grpc.ForwardingServerCallListener.SimpleForwardingServerCallListener;
import io.grpc.Context;
import io.grpc.Contexts;
import io.grpc.Grpc;
import io.grpc.Metadata;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.Status;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Records the unary gRPC calls that write audit entries. It wraps IAM authorization, so a
 * call that authorization refuses is recorded with its PERMISSION_DENIED status.
 */
@ApplicationScoped
public class AuditGrpcInterceptor implements ServerInterceptor {

    private static final Logger LOG = Logger.getLogger(AuditGrpcInterceptor.class);
    private static final String IAM_POLICY_SERVICE = "google.iam.v1.IAMPolicy";
    private static final Metadata.Key<String> AUTHORIZATION =
            Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER);
    private static final Metadata.Key<String> USER_AGENT =
            Metadata.Key.of("user-agent", Metadata.ASCII_STRING_MARSHALLER);

    private final IamAuthorizationRegistry registry;
    private final AuditLogRecorder recorder;
    private final ObjectMapper mapper;

    @Inject
    public AuditGrpcInterceptor(IamAuthorizationRegistry registry, AuditLogRecorder recorder, ObjectMapper mapper) {
        this.registry = registry;
        this.recorder = recorder;
        this.mapper = mapper;
    }

    @Override
    public <ReqT, RespT> ServerCall.Listener<ReqT> interceptCall(ServerCall<ReqT, RespT> call, Metadata headers,
            ServerCallHandler<ReqT, RespT> next) {
        if (!call.getMethodDescriptor().getType().clientSendsOneMessage()) {
            return next.startCall(call, headers);
        }
        String service = call.getMethodDescriptor().getServiceName();
        String method = call.getMethodDescriptor().getBareMethodName();
        String callerIp = callerIp(call);
        AtomicReference<AuditLogRecorder.Call> audited = new AtomicReference<>();
        ServerCall<ReqT, RespT> recording = new SimpleForwardingServerCall<>(call) {
            @Override
            public void close(Status status, Metadata trailers) {
                AuditLogRecorder.Call pending = audited.getAndSet(null);
                if (pending != null) {
                    recorder.complete(pending, status.getCode().value(), status.getDescription());
                }
                super.close(status, trailers);
            }
        };
        Context context = Context.current().withValue(IamPolicyWriteCapture.GRPC, new IamPolicyWriteCapture());
        return Contexts.interceptCall(context, recording, headers, (contextCall, contextHeaders) -> {
            ServerCall.Listener<ReqT> listener = next.startCall(contextCall, contextHeaders);
            return new SimpleForwardingServerCallListener<>(listener) {
                @Override
                public void onMessage(ReqT message) {
                    if (message instanceof Message proto) {
                        begin(service, method, proto, headers, callerIp).ifPresent(audited::set);
                    }
                    super.onMessage(message);
                }
            };
        });
    }

    private Optional<AuditLogRecorder.Call> begin(String service, String method, Message request, Metadata headers,
            String callerIp) {
        try {
            String policyResource = !IAM_POLICY_SERVICE.equals(service) ? null : switch (request) {
                case SetIamPolicyRequest policy -> policy.getResource();
                case GetIamPolicyRequest policy -> policy.getResource();
                default -> null;
            };
            Optional<IamAuthorizationAdapter> adapter = IAM_POLICY_SERVICE.equals(service)
                    ? (policyResource == null ? Optional.empty() : registry.resource(policyResource))
                    : registry.grpc(service);
            if (adapter.isEmpty()) {
                return Optional.empty();
            }
            IamOperation operation = policyResource != null
                    ? new IamOperation(method, policyResource)
                    : adapter.get().grpcOperation(method, request);
            if (!adapter.get().auditedOperations().contains(operation.name())) {
                return Optional.empty();
            }
            JsonNode body = mapper.readTree(ProtoJson.print(request));
            return recorder.begin(adapter.get(), operation, new AuditRequest(method, body, Map.of(), true),
                    headers.get(AUTHORIZATION), callerIp, headers.get(USER_AGENT));
        } catch (RuntimeException e) {
            LOG.debugf(e, "No audit mapping for gRPC %s/%s", service, method);
            return Optional.empty();
        }
    }

    /** The client address the server recorded from the HTTP request, else the connection's peer. */
    private static String callerIp(ServerCall<?, ?> call) {
        String forwarded = ClientAddress.GRPC.get();
        if (forwarded != null) {
            return forwarded;
        }
        SocketAddress address = call.getAttributes().get(Grpc.TRANSPORT_ATTR_REMOTE_ADDR);
        if (address instanceof InetSocketAddress inet && inet.getAddress() != null) {
            return inet.getAddress().getHostAddress();
        }
        return null;
    }
}
