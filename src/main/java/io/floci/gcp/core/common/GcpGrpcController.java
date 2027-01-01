package io.floci.gcp.core.common;

import com.google.protobuf.Any;
import com.google.rpc.ErrorInfo;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.protobuf.StatusProto;
import io.grpc.stub.StreamObserver;
import io.quarkus.arc.Arc;
import io.quarkus.arc.ArcContainer;
import io.quarkus.arc.InjectableContext;
import io.quarkus.arc.ManagedContext;
import io.smallrye.common.vertx.VertxContext;
import io.vertx.core.Context;
import io.vertx.core.Future;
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
        Worker worker = Worker.ofCurrentCall();
        if (worker == null) {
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
        worker.execute(work).onComplete(result -> worker.context().runOnContext(ignored -> {
            if (result.succeeded()) {
                observer.onNext(result.result());
                observer.onCompleted();
            } else {
                grpcError(observer, result.cause());
            }
        }));
    }

    /**
     * Runs tasks on worker threads of the calling Vert.x context, one at a time and in submission order, for a
     * streaming call whose work continues after the handler returns. Each executor keeps its own queue, so tasks of
     * different calls run concurrently. Tasks see the gRPC {@code Context} of the call that created the executor, and
     * handle their own failures. Off a Vert.x context, as when a test calls a controller directly, the submitting
     * thread runs the queue, still one task at a time: a task submitted from a running task runs after it.
     */
    public static Executor orderedBlocking() {
        return new SerialBlocking(Worker.ofCurrentCall(), io.grpc.Context.current());
    }

    /**
     * Runs the blocking work of a call on worker threads, each time on a Vert.x context of its own. Quarkus keeps one
     * gRPC context per Vert.x context, so on the call's own context the interceptors that still return on the event
     * loop would replace the one the work sees. The request context of the call, which holds its project, goes along.
     *
     * @param context the Vert.x context of the call
     * @param request the request context of the call; null when there is none
     */
    private record Worker(Context context, InjectableContext.ContextState request) {

        /** Returns null off a Vert.x context. */
        static Worker ofCurrentCall() {
            Context context = Vertx.currentContext();
            if (context == null) {
                return null;
            }
            ArcContainer container = Arc.container();
            return new Worker(context, container == null ? null : container.requestContext().getStateIfActive());
        }

        <T> Future<T> execute(Callable<T> work) {
            return VertxContext.createNewDuplicatedContext(context).executeBlocking(() -> {
                if (request == null) {
                    return work.call();
                }
                ManagedContext requests = Arc.container().requestContext();
                requests.activate(request);
                try {
                    return work.call();
                } finally {
                    requests.deactivate();
                }
            }, false);
        }
    }

    /**
     * Drains its own queue in one run at a time: a worker task of the Vert.x context, or the submitting thread when
     * there is none. The context's ordered queue would serialize every call served by the same event loop.
     */
    private static final class SerialBlocking implements Executor {
        private final Worker worker;
        private final io.grpc.Context call;
        private final Deque<Runnable> tasks = new ArrayDeque<>();
        private boolean draining;
        private long dispatched;
        private long started;

        /** @param worker runs the queue; null to run it inline */
        SerialBlocking(Worker worker, io.grpc.Context call) {
            this.worker = worker;
            this.call = call;
        }

        @Override
        public void execute(Runnable task) {
            long run;
            synchronized (this) {
                tasks.add(task);
                if (draining) {
                    return;
                }
                draining = true;
                run = ++dispatched;
            }
            dispatch(run);
        }

        private void dispatch(long run) {
            if (worker == null) {
                drain(run);
                return;
            }
            try {
                worker.execute(() -> drain(run)).onFailure(t -> failed(run, t));
            } catch (RuntimeException e) {
                failed(run, e);
            }
        }

        /**
         * Runs queued tasks until none is left. A task that throws an {@link Error} ends the run, which hands the
         * queue to a new run before the error propagates.
         */
        private Void drain(long run) {
            synchronized (this) {
                started = run;
            }
            boolean idle = false;
            try {
                while (true) {
                    Runnable task;
                    synchronized (this) {
                        task = tasks.poll();
                        if (task == null) {
                            draining = false;
                            idle = true;
                            return null;
                        }
                    }
                    try {
                        call.run(task);
                    } catch (RuntimeException e) {
                        LOG.errorv(e, "Unexpected error in blocking gRPC task");
                    }
                }
            } finally {
                if (!idle) {
                    long next;
                    synchronized (this) {
                        next = ++dispatched;
                    }
                    dispatch(next);
                }
            }
        }

        /**
         * A run failed. When it never started, the worker pool refused it, which happens only while Vert.x shuts
         * down: the queued tasks are dropped and the next submission dispatches again.
         */
        private void failed(long run, Throwable t) {
            int dropped = 0;
            synchronized (this) {
                if (started < run) {
                    dropped = tasks.size();
                    tasks.clear();
                    draining = false;
                }
            }
            LOG.errorf(t, "Blocking gRPC task failed; %d queued tasks dropped", dropped);
        }
    }
}
