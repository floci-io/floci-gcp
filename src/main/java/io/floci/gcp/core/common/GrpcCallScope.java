package io.floci.gcp.core.common;

import io.quarkus.arc.InjectableContext;
import io.quarkus.arc.ManagedContext;

/**
 * The request context of one gRPC call. A call can be closed on a thread that works on another call, or on none, so
 * this enters and ends the context of its own call and leaves the thread with the one it had.
 */
final class GrpcCallScope {

    private final ManagedContext context;
    private final InjectableContext.ContextState state;
    private int running;
    private boolean over;

    private GrpcCallScope(ManagedContext context) {
        this.context = context;
        this.state = context.activate();
    }

    /** Activates a new context on the current thread. */
    static GrpcCallScope begin(ManagedContext context) {
        return new GrpcCallScope(context);
    }

    /** Runs a callback of the call. Does nothing once the scope has ended. */
    void run(Runnable callback) {
        synchronized (this) {
            if (over) {
                return;
            }
            running++;
        }
        InjectableContext.ContextState current = context.getStateIfActive();
        try {
            if (current != state) {
                context.activate(state);
            }
            callback.run();
        } finally {
            if (current == null) {
                context.deactivate();
            } else if (current != state) {
                context.activate(current);
            }
            leave();
        }
    }

    /** Ends the scope, after the callbacks that still run in it. */
    void end() {
        synchronized (this) {
            over = true;
            if (running > 0) {
                return;
            }
        }
        context.destroy(state);
    }

    private void leave() {
        synchronized (this) {
            running--;
            if (!over || running > 0) {
                return;
            }
        }
        context.destroy(state);
    }
}
