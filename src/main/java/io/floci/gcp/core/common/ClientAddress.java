package io.floci.gcp.core.common;

import io.grpc.Context;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.net.SocketAddress;

/**
 * The address of the client that made a request: the request's remote address, which is the connection's peer,
 * or the address a proxy trusted by Quarkus's {@code quarkus.http.proxy.*} settings forwards. The gRPC bridge
 * reads its call's remote address from the connection, so the server records the request's in the call context
 * ({@link #GRPC}).
 */
public final class ClientAddress {

    public static final Context.Key<String> GRPC = Context.key("client-address");

    private ClientAddress() {
    }

    /** The request's client address, or null when it has none. */
    public static String of(HttpServerRequest request) {
        SocketAddress address = request == null ? null : request.remoteAddress();
        return address == null ? null : address.hostAddress();
    }
}
