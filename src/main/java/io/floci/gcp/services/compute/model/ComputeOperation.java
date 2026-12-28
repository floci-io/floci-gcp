package io.floci.gcp.services.compute.model;

import io.quarkus.runtime.annotations.RegisterForReflection;
import tools.jackson.databind.node.ObjectNode;
import java.util.LinkedHashMap;
import java.util.Map;

@RegisterForReflection
public class ComputeOperation {
    public ObjectNode response;
    public long startedAt;
    public long readyAt;
    public boolean deleted;
    /** True while the instance containers this operation starts or stops gate its completion. */
    public boolean awaitRuntime;
    /** The error fields a failed operation shows once it is DONE; null when it succeeds. */
    public ObjectNode failure;
    public Map<String, String> finalStates = new LinkedHashMap<>();
}
