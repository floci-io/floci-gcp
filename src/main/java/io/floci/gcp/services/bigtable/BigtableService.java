package io.floci.gcp.services.bigtable;

import io.floci.gcp.config.EmulatorConfig;
import io.floci.gcp.core.common.ServiceDescriptor;
import io.floci.gcp.core.common.ServiceProtocol;
import io.floci.gcp.core.common.ServiceRegistry;
import io.floci.gcp.core.common.ServiceUsageAdapter;
import io.floci.gcp.lifecycle.GrpcServerManager;
import io.quarkus.runtime.StartupEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;

/**
 * Cloud Bigtable: the data API ({@code google.bigtable.v2.Bigtable}, {@code bigtable.googleapis.com})
 * and table administration ({@code google.bigtable.admin.v2.BigtableTableAdmin},
 * {@code bigtableadmin.googleapis.com}), both over gRPC. Instances are implicit.
 */
@ApplicationScoped
public class BigtableService {

    /** The service name of Bigtable's stores, which {@code floci-gcp.storage.services.bigtable} configures. */
    static final String STORAGE_SERVICE = "bigtable";

    private final ServiceRegistry serviceRegistry;
    private final EmulatorConfig config;
    private final GrpcServerManager grpcServerManager;
    private final BigtableTableService tableService;
    private final BigtableDataService dataService;
    private final BigtableAuthorizedViewService authorizedViewService;

    @Inject
    public BigtableService(ServiceRegistry serviceRegistry, EmulatorConfig config,
            GrpcServerManager grpcServerManager, BigtableTableService tableService,
            BigtableDataService dataService, BigtableAuthorizedViewService authorizedViewService) {
        this.serviceRegistry = serviceRegistry;
        this.config = config;
        this.grpcServerManager = grpcServerManager;
        this.tableService = tableService;
        this.dataService = dataService;
        this.authorizedViewService = authorizedViewService;
    }

    void onStart(@Observes StartupEvent ev) {
        boolean enabled = config.services().bigtable().enabled();
        serviceRegistry.register(ServiceDescriptor.builder("bigtable")
                .enabled(enabled)
                .storageKey(STORAGE_SERVICE)
                .protocol(ServiceProtocol.GRPC)
                .resourceClasses(BigtableController.class, BigtableTableAdminController.class)
                .api("bigtable.googleapis.com", "Cloud Bigtable API")
                .usageAdapter(new BigtableServiceUsageAdapter())
                .build());
        if (enabled) {
            grpcServerManager.bind(new BigtableController(dataService), new BigtableFeatureFlags());
            grpcServerManager.bindForApi(new BigtableTableAdminController(tableService, authorizedViewService),
                    "bigtableadmin.googleapis.com", "Cloud Bigtable Admin API", ServiceUsageAdapter.GENERIC);
        }
    }
}
