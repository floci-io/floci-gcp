package io.floci.gcp.services.cloudftp;

import com.google.cloud.ftp.v1.OperationMetadata;
import com.google.longrunning.Operation;
import io.floci.gcp.core.common.ProtoJson;
import io.floci.gcp.services.operations.LocationOperationsV1Provider;
import io.floci.gcp.services.operations.LongRunningOperationsService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;
import java.util.Optional;

/** Cloud FTP's operations on the shared v1 route: those whose metadata is Cloud FTP's {@code OperationMetadata}. */
@ApplicationScoped
public class CloudFtpOperationsProvider implements LocationOperationsV1Provider {

    private final LongRunningOperationsService operations;

    @Inject
    public CloudFtpOperationsProvider(LongRunningOperationsService operations) {
        this.operations = operations;
    }

    @Override
    public Class<?> resourceClass() {
        return CloudFtpController.class;
    }

    @Override
    public String api() {
        return "ftp";
    }

    @Override
    public Optional<String> find(String name) {
        return operations.find(name).filter(CloudFtpOperationsProvider::isFtpOperation).map(ProtoJson::print);
    }

    @Override
    public List<Entry> list(String project, String location) {
        return operations.all("projects/" + project + "/locations/" + location,
                        CloudFtpOperationsProvider::isFtpOperation).stream()
                .map(operation -> new Entry(operation.getName(), ProtoJson.print(operation)))
                .toList();
    }

    @Override
    public void delete(String name) {
        operations.delete(name);
    }

    @Override
    public void cancel(String name) {
        // Every Cloud FTP operation is created done, so there is nothing left to cancel.
    }

    private static boolean isFtpOperation(Operation operation) {
        return operation.getMetadata().is(OperationMetadata.class);
    }
}
