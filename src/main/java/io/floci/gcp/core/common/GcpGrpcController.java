package io.floci.gcp.core.common;

import com.google.protobuf.Any;
import com.google.rpc.ErrorInfo;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.protobuf.StatusProto;
import io.grpc.stub.StreamObserver;
import io.vertx.core.Context;
import io.vertx.core.Vertx;
import org.jboss.logging.Logger;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.concurrent.Callable;
import java.util.concurrent.Executor;

/**
 * Base class for gRPC service implementations. Provides project-ID extraction
 * from gRPC metadata and uniform exception → {@link StatusRuntimeException} mapping.
 *
 * <p>Subclasses call {@link #error(StreamObserver, Throwable)} in catch blocks
 * instead of constructing StatusRuntimeException manually.
 */
public abstract class GcpGrpcController {

    private static final Logger LOG = Logger.getLogger(GcpGrpcController.class);

    protected <T> void error(StreamObserver<T> observer, Throwable t) {
        observer.onError(toStatusException(t));
    }

    protected StatusRuntimeException toStatusException(Throwable t) {
        return grpcException(t);
    }

    public static <T> void grpcError(StreamObserver<T> observer, Throwable t) {
        observer.onError(grpcException(t));
    }

    public static StatusRuntimeException grpcException(Throwable t) {
        if (t instanceof GcpException ex) {
            if (ex.getErrorInfo() != null || !ex.getDetails().isEmpty()) {
                // com.google.rpc.Status is the wire detail; io.grpc.Status handles ordinary errors here.
                com.google.rpc.Status.Builder status = com.google.rpc.Status.newBuilder()
                        .setCode(ex.getGrpcCode().value()).setMessage(ex.getMessage());
                if (ex.getErrorInfo() != null) {
                    GcpException.ErrorInfoDetail info = ex.getErrorInfo();
                    status.addDetails(Any.pack(ErrorInfo.newBuilder().setReason(info.reason())
                            .setDomain(info.domain()).putAllMetadata(info.metadata()).build()));
                }
                status.addAllDetails(ex.getDetails());
                return StatusProto.toStatusRuntimeException(status.build());
            }
            return ex.getGrpcCode().toStatus()
                    .withDescription(ex.getMessage())
                    .asRuntimeException();
        }
        if (t instanceof StatusRuntimeException sre) {
            return sre;
        }
        LOG.errorv(t, "Unexpected error in gRPC handler");
        return Status.INTERNAL.withDescription("Internal error").asRuntimeException();
    }

    /**
     * Answers {@code observer} with the result of {@code work}, which runs on a worker thread so that blocking work
     * (locks, disk writes, long scans, key generation) never stalls the event loop. The response goes out on the
     * call's own context. The work sees the call's gRPC {@code Context}. Off a Vert.x context, as when a test calls a
     * controller directly, the work runs inline.
     */
    public static <T> void respondBlocking(StreamObserver<T> observer, Callable<T> call) {
        // The gRPC context carries what interceptors attached to the call, such as the caller's credential.
        // io.grpc.Context is qualified: io.vertx.core.Context is imported.
        Callable<T> work = io.grpc.Context.current().wrap(call);
        Context context = Vertx.currentContext();
        if (context == null) {
            T response;
            try {
                response = work.call();
            } catch (Exception e) {
                grpcError(observer, e);
                return;
            }
            observer.onNext(response);
            observer.onCompleted();
            return;
        }
        context.executeBlocking(work, false).onComplete(result -> {
            if (result.succeeded()) {
                observer.onNext(result.result());
                observer.onCompleted();
            } else {
                grpcError(observer, result.cause());
            }
        });
    }

    /**
     * Runs tasks on worker threads of the calling Vert.x context, one at a time and in submission order, for a
     * streaming call whose work continues after the handler returns. Each executor keeps its own queue, so tasks of
     * different calls run concurrently. Tasks see the gRPC {@code Context} of the call that created the executor, and
     * handle their own failures. Off a Vert.x context the tasks run inline.
     */
    public static Executor orderedBlocking() {
        Context context = Vertx.currentContext();
        if (context == null) {
            return Runnable::run;
        }
        return new SerialBlocking(context, io.grpc.Context.current());
    }

    /**
     * Drains its own queue on one worker task at a time. The context's ordered queue would serialize every call
     * served by the same event loop.
     */
    private static final class SerialBlocking implements Executor {
        private final Context context;
        private final io.grpc.Context call;
        private final Deque<Runnable> tasks = new ArrayDeque<>();
        private boolean draining;

        SerialBlocking(Context context, io.grpc.Context call) {
            this.context = context;
            this.call = call;
        }

        @Override
        public void execute(Runnable task) {
            synchronized (this) {
                tasks.add(task);
                if (draining) {
                    return;
                }
                draining = true;
            }
            context.executeBlocking(this::drain, false)
                    .onFailure(t -> LOG.errorv(t, "Unexpected error in blocking gRPC task"));
        }

        private Void drain() {
            while (true) {
                Runnable task;
                synchronized (this) {
                    task = tasks.poll();
                    if (task == null) {
                        draining = false;
                        return null;
                    }
                }
                try {
                    call.run(task);
                } catch (RuntimeException e) {
                    LOG.errorv(e, "Unexpected error in blocking gRPC task");
                }
            }
        }
    }
}
