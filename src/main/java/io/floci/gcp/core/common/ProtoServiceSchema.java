package io.floci.gcp.core.common;

import com.google.protobuf.Descriptors;
import io.grpc.MethodDescriptor;
import io.grpc.ServiceDescriptor;
import io.grpc.protobuf.ProtoServiceDescriptorSupplier;

/**
 * The proto schema of a hand-built gRPC service, as generated stubs attach to theirs. Vert.x's gRPC
 * bridge binds only services whose descriptor carries one.
 */
public record ProtoServiceSchema(Descriptors.ServiceDescriptor service) implements ProtoServiceDescriptorSupplier {

    public static ProtoServiceSchema of(Descriptors.FileDescriptor file, String service) {
        return new ProtoServiceSchema(file.findServiceByName(service));
    }

    /** A service descriptor named {@code name} with this schema and {@code methods}. */
    public ServiceDescriptor descriptor(String name, MethodDescriptor<?, ?>... methods) {
        ServiceDescriptor.Builder builder = ServiceDescriptor.newBuilder(name).setSchemaDescriptor(this);
        for (MethodDescriptor<?, ?> method : methods) {
            builder.addMethod(method);
        }
        return builder.build();
    }

    @Override
    public Descriptors.FileDescriptor getFileDescriptor() {
        return service.getFile();
    }

    @Override
    public Descriptors.ServiceDescriptor getServiceDescriptor() {
        return service;
    }
}
