package io.floci.gcp.services.compute;

import tools.jackson.databind.node.ObjectNode;

import java.util.function.Consumer;

/**
 * A change Compute Engine accepts and then fails: the request answers 200 with an operation, and the finished
 * operation carries the error. Nothing the change did is kept, except a trace the failure leaves on purpose.
 */
final class ComputeOperationFailure extends RuntimeException {
    private final String code;
    private final Consumer<ComputeService.Context> trace;

    ComputeOperationFailure(String code, String message) {
        this(code, message, kept -> { });
    }

    /** A failure that other resources show: {@code trace} runs on the state kept from before the change. */
    ComputeOperationFailure(String code, String message, Consumer<ComputeService.Context> trace) {
        super(message);
        this.code = code;
        this.trace = trace;
    }

    void leaveTrace(ComputeService.Context kept) {
        trace.accept(kept);
    }

    /** The fields the operation gains once it is DONE. */
    ObjectNode fields() {
        ObjectNode fields = ComputeService.object();
        fields.putObject("error").putArray("errors").addObject().put("code", code).put("message", getMessage());
        boolean missing = code.equals("RESOURCE_NOT_FOUND");
        return fields.put("httpErrorStatusCode", missing ? 404 : 400).put("httpErrorMessage", missing ? "NOT FOUND" : "BAD REQUEST");
    }
}
