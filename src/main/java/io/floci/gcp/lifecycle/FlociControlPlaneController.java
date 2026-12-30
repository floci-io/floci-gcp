package io.floci.gcp.lifecycle;

import io.floci.core.docker.ContainerTeardown;
import io.floci.core.lifecycle.Resettable;
import io.floci.core.storage.StorageFactory;
import io.floci.gcp.config.EmulatorConfig;
import io.floci.gcp.core.common.MediaTypes;
import io.floci.gcp.core.common.ServiceRegistry;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;

/**
 * The Floci control plane under the canonical {@code /_floci} prefix shared by every Floci emulator.
 * The endpoints are {@link EmulatorInfoController}'s; only the prefix differs. The plumbing routes {@code /_floci/bigquery} and {@code /_floci/gke} are served by
 * their own services' controllers, which take precedence over this class's catch-all.
 */
@Path("/_floci")
@Produces(MediaTypes.APPLICATION_JSON_UTF8)
public class FlociControlPlaneController extends EmulatorInfoController {

    @Inject
    public FlociControlPlaneController(ServiceRegistry serviceRegistry,
                                       InitLifecycleState initLifecycleState,
                                       EmulatorConfig config,
                                       StorageFactory storageFactory,
                                       Instance<Resettable> resettables,
                                       Instance<ContainerTeardown> containerTeardowns) {
        super(serviceRegistry, initLifecycleState, config, storageFactory, resettables, containerTeardowns);
    }
}
