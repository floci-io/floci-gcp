package io.floci.gcp.lifecycle;

import io.floci.gcp.core.common.MediaTypes;
import io.floci.gcp.core.common.ServiceRegistry;
import jakarta.inject.Inject;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.Response;

import java.util.LinkedHashMap;
import java.util.Map;

@Path("/health")
@Produces(MediaTypes.APPLICATION_JSON_UTF8)
public class HealthController {

    private final ServiceRegistry serviceRegistry;
    private final InitLifecycleState initLifecycleState;

    @Inject
    public HealthController(ServiceRegistry serviceRegistry, InitLifecycleState initLifecycleState) {
        this.serviceRegistry = serviceRegistry;
        this.initLifecycleState = initLifecycleState;
    }

    @GET
    public Response health() {
        return response(serviceRegistry, initLifecycleState);
    }

    /**
     * The control-plane health response shared by {@code /health}, {@code /_floci/health} and
     * {@code /_floci-gcp/health}. Returns 503 while startup loading and seeding are pending or
     * failed, and 200 once startup seeding succeeds (before START and READY hooks run).
     */
    static Response response(ServiceRegistry serviceRegistry, InitLifecycleState initLifecycleState) {
        InitLifecycleState.StartupSeedingState seedingState = initLifecycleState.getStartupSeedingState();
        Response.Status httpStatus = seedingState == InitLifecycleState.StartupSeedingState.COMPLETED
                ? Response.Status.OK
                : Response.Status.SERVICE_UNAVAILABLE;
        return Response.status(httpStatus).entity(body(serviceRegistry, seedingState)).build();
    }

    static Map<String, Object> body(ServiceRegistry serviceRegistry,
                                    InitLifecycleState.StartupSeedingState seedingState) {
        String status = switch (seedingState) {
            case COMPLETED -> "UP";
            case PENDING -> "STARTING";
            case FAILED -> "DOWN";
        };
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("status", status);
        body.put("cloud", EmulatorInfoController.CLOUD);
        body.put("services", serviceRegistry.getServices());
        body.put("version", resolveVersion());
        return body;
    }

    static String resolveVersion() {
        String env = System.getenv("FLOCI_GCP_VERSION");
        return (env != null && !env.isBlank()) ? env : "dev";
    }
}
