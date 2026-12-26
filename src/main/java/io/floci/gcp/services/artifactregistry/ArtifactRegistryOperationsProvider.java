package io.floci.gcp.services.artifactregistry;

import com.google.devtools.artifactregistry.v1.OperationMetadata;
import com.google.longrunning.Operation;
import io.floci.gcp.core.common.ProtoJson;
import io.floci.gcp.services.operations.LocationOperationsV1Provider;
import io.floci.gcp.services.operations.LongRunningOperationsService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.Optional;

/**
 * Artifact Registry's operations on the shared v1 route: those whose metadata is its {@code OperationMetadata}.
 * Its API can get and cancel an operation but not list them, so none are listed.
 */
@ApplicationScoped
public class ArtifactRegistryOperationsProvider implements LocationOperationsV1Provider {

    private final LongRunningOperationsService operations;

    @Inject
    public ArtifactRegistryOperationsProvider(LongRunningOperationsService operations) {
        this.operations = operations;
    }

    @Override
    public Class<?> resourceClass() {
        return ArtifactRegistryController.class;
    }

    @Override
    public String api() {
        return "artifactregistry";
    }

    @Override
    public Optional<String> find(String name) {
        return operations.find(name).filter(ArtifactRegistryOperationsProvider::isOwn).map(ProtoJson::print);
    }

    @Override
    public void delete(String name) {
        operations.delete(name);
    }

    @Override
    public void cancel(String name) {
        // Every Artifact Registry operation is created done, so there is nothing left to cancel.
    }

    private static boolean isOwn(Operation operation) {
        return operation.getMetadata().is(OperationMetadata.class);
    }
}
