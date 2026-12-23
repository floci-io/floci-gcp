package io.floci.gcp.services.bigtable;

import com.google.bigtable.v2.FeatureFlags;
import com.google.protobuf.InvalidProtocolBufferException;
import io.grpc.Context;
import io.grpc.Contexts;
import io.grpc.Metadata;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import org.jboss.logging.Logger;

import java.util.Base64;

/**
 * Reads the {@code bigtable-features} header, a base64url {@link FeatureFlags} that clients send with every data
 * call, into the call's {@link Context}.
 */
final class BigtableFeatureFlags implements ServerInterceptor {

    private static final Logger LOG = Logger.getLogger(BigtableFeatureFlags.class);

    static final Metadata.Key<String> HEADER = Metadata.Key.of("bigtable-features", Metadata.ASCII_STRING_MARSHALLER);
    private static final Context.Key<FeatureFlags> KEY = Context.keyWithDefault("bigtable-features",
            FeatureFlags.getDefaultInstance());

    /** The current call's feature flags; none when the client sent no or an unreadable header. */
    static FeatureFlags current() {
        return KEY.get();
    }

    @Override
    public <Q, R> ServerCall.Listener<Q> interceptCall(ServerCall<Q, R> call, Metadata headers,
            ServerCallHandler<Q, R> next) {
        String header = headers.get(HEADER);
        if (header == null) {
            return next.startCall(call, headers);
        }
        return Contexts.interceptCall(Context.current().withValue(KEY, parse(header)), call, headers, next);
    }

    static FeatureFlags parse(String header) {
        try {
            return FeatureFlags.parseFrom(Base64.getUrlDecoder().decode(header));
        } catch (IllegalArgumentException | InvalidProtocolBufferException e) {
            LOG.debugf("Ignoring unreadable bigtable-features header %s: %s", header, e.getMessage());
            return FeatureFlags.getDefaultInstance();
        }
    }
}
