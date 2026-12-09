package io.floci.gcp.services.iam;

import io.floci.gcp.services.iam.model.StoredPolicy;
import io.grpc.Context;
import io.quarkus.arc.Arc;
import io.quarkus.arc.ArcContainer;
import io.quarkus.arc.Unremovable;
import jakarta.enterprise.context.RequestScoped;

import java.util.Optional;

/**
 * The policy a SetIamPolicy call replaced and the policy it stored, both read by {@link IamService#setPolicy}
 * inside the policy lock of the write, so no other write to that policy can land between them. The audit
 * recorder arms the capture of a call it records; an unarmed capture copies nothing. A gRPC call carries its
 * capture in the call context ({@link #GRPC}), a REST call in this request-scoped bean.
 */
@RequestScoped
@Unremovable
public class IamPolicyWriteCapture {

    public static final Context.Key<IamPolicyWriteCapture> GRPC = Context.key("iam-policy-write");

    /** A policy write as one call made it. */
    public record Write(StoredPolicy before, StoredPolicy after) {
    }

    private volatile boolean armed;
    private volatile Write write;

    /** The capture of the transport call running on this thread, if any. */
    public static Optional<IamPolicyWriteCapture> current() {
        IamPolicyWriteCapture grpc = GRPC.get();
        if (grpc != null) {
            return Optional.of(grpc);
        }
        ArcContainer container = Arc.container();
        if (container != null && container.requestContext().isActive()) {
            return Optional.of(container.instance(IamPolicyWriteCapture.class).get());
        }
        return Optional.empty();
    }

    public void arm() {
        armed = true;
    }

    /** The call's last policy write, empty when it made none. */
    public Optional<Write> write() {
        return Optional.ofNullable(write);
    }

    /** Called under the policy lock of the write. */
    public void record(StoredPolicy before, StoredPolicy after) {
        if (armed) {
            write = new Write(before.copy(), after.copy());
        }
    }
}
