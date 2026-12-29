package io.floci.gcp.services.bigtable;

import com.google.bigtable.v2.BigtableGrpc;
import com.google.bigtable.v2.CheckAndMutateRowRequest;
import com.google.bigtable.v2.CheckAndMutateRowResponse;
import com.google.bigtable.v2.FeatureFlags;
import com.google.bigtable.v2.MutateRowRequest;
import com.google.bigtable.v2.MutateRowResponse;
import com.google.bigtable.v2.MutateRowsRequest;
import com.google.bigtable.v2.MutateRowsResponse;
import com.google.bigtable.v2.PingAndWarmRequest;
import com.google.bigtable.v2.PingAndWarmResponse;
import com.google.bigtable.v2.ReadModifyWriteRowRequest;
import com.google.bigtable.v2.ReadModifyWriteRowResponse;
import com.google.bigtable.v2.ReadRowsRequest;
import com.google.bigtable.v2.ReadRowsResponse;
import com.google.bigtable.v2.SampleRowKeysRequest;
import com.google.bigtable.v2.SampleRowKeysResponse;
import io.floci.gcp.core.common.GcpGrpcController;
import io.grpc.stub.ServerCallStreamObserver;
import io.grpc.stub.StreamObserver;

import java.util.List;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicReference;

/**
 * {@code google.bigtable.v2.Bigtable}. Methods not overridden answer UNIMPLEMENTED. Bind it with
 * {@link BigtableFeatureFlags}, which reads the client's feature flags. Every method runs on worker threads: each
 * takes table and row locks, writes may wait for the disk, and a read may scan a whole table.
 */
public class BigtableController extends BigtableGrpc.BigtableImplBase {

    private final BigtableDataService data;

    BigtableController(BigtableDataService data) {
        this.data = data;
    }

    @Override
    public void mutateRow(MutateRowRequest request, StreamObserver<MutateRowResponse> responseObserver) {
        GcpGrpcController.respondBlocking(responseObserver, () -> data.mutateRow(request));
    }

    @Override
    public void mutateRows(MutateRowsRequest request, StreamObserver<MutateRowsResponse> responseObserver) {
        GcpGrpcController.respondBlocking(new EachResponse<>(responseObserver),
                () -> BigtableDataService.responses(data.mutateRows(request)));
    }

    /**
     * Builds and runs the stream on worker threads, one step at a time: the first run, then one more on every ready
     * signal. The handlers are set here, as gRPC allows only during this call.
     */
    @Override
    public void readRows(ReadRowsRequest request, StreamObserver<ReadRowsResponse> responseObserver) {
        ServerCallStreamObserver<ReadRowsResponse> observer =
                (ServerCallStreamObserver<ReadRowsResponse>) responseObserver;
        FeatureFlags features = BigtableFeatureFlags.current();
        Executor blocking = GcpGrpcController.orderedBlocking();
        AtomicReference<BigtableReadRowsStream> stream = new AtomicReference<>();
        observer.setOnCancelHandler(() -> {
            BigtableReadRowsStream started = stream.get();
            if (started != null) {
                started.cancel();
            }
        });
        observer.setOnReadyHandler(() -> {
            BigtableReadRowsStream started = stream.get();
            if (started != null) {
                blocking.execute(started);
            }
        });
        blocking.execute(() -> {
            BigtableReadRowsStream started;
            try {
                started = data.readRows(request, features, observer);
            } catch (Exception e) {
                GcpGrpcController.grpcError(responseObserver, e);
                return;
            }
            stream.set(started);
            started.run();
        });
    }

    @Override
    public void sampleRowKeys(SampleRowKeysRequest request, StreamObserver<SampleRowKeysResponse> responseObserver) {
        ServerCallStreamObserver<SampleRowKeysResponse> observer =
                (ServerCallStreamObserver<SampleRowKeysResponse>) responseObserver;
        // With a cancel handler set, a cancelled call ignores what is sent instead of throwing.
        observer.setOnCancelHandler(() -> { });
        Executor blocking = GcpGrpcController.orderedBlocking();
        blocking.execute(() -> {
            List<SampleRowKeysResponse> samples;
            try {
                samples = data.sampleRowKeys(request);
            } catch (Exception e) {
                GcpGrpcController.grpcError(observer, e);
                return;
            }
            if (observer.isCancelled()) {
                return;
            }
            samples.forEach(observer::onNext);
            observer.onCompleted();
        });
    }

    @Override
    public void checkAndMutateRow(CheckAndMutateRowRequest request,
            StreamObserver<CheckAndMutateRowResponse> responseObserver) {
        GcpGrpcController.respondBlocking(responseObserver, () -> data.checkAndMutateRow(request));
    }

    @Override
    public void readModifyWriteRow(ReadModifyWriteRowRequest request,
            StreamObserver<ReadModifyWriteRowResponse> responseObserver) {
        GcpGrpcController.respondBlocking(responseObserver, () -> data.readModifyWriteRow(request));
    }

    @Override
    public void pingAndWarm(PingAndWarmRequest request, StreamObserver<PingAndWarmResponse> responseObserver) {
        GcpGrpcController.respondBlocking(responseObserver, () -> data.pingAndWarm(request));
    }

    /** Sends each response of a list as a message of its own. */
    private record EachResponse<T>(StreamObserver<T> observer) implements StreamObserver<List<T>> {

        @Override
        public void onNext(List<T> responses) {
            responses.forEach(observer::onNext);
        }

        @Override
        public void onError(Throwable t) {
            observer.onError(t);
        }

        @Override
        public void onCompleted() {
            observer.onCompleted();
        }
    }
}
