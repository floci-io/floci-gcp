package io.floci.gcp.services.compute;

import tools.jackson.databind.node.ObjectNode;

/**
 * A change Compute Engine accepts and then fails: the request answers 200 with an operation, and the finished
 * operation carries the error. Nothing the change did is kept.
 */
final class ComputeOperationFailure extends RuntimeException {
    private final String code;

    ComputeOperationFailure(String code, String message) {
        super(message);
        this.code = code;
    }

    /** The fields the operation gains once it is DONE. */
    ObjectNode fields() {
        ObjectNode fields = ComputeService.object();
        fields.putObject("error").putArray("errors").addObject().put("code", code).put("message", getMessage());
        return fields.put("httpErrorStatusCode", 400).put("httpErrorMessage", "BAD REQUEST");
    }
}
