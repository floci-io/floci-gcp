package io.floci.gcp.services.tasks;

import com.google.cloud.tasks.v2.CloudTasksGrpc;
import com.google.cloud.tasks.v2.CreateQueueRequest;
import com.google.cloud.tasks.v2.CreateTaskRequest;
import com.google.cloud.tasks.v2.DeleteQueueRequest;
import com.google.cloud.tasks.v2.DeleteTaskRequest;
import com.google.cloud.tasks.v2.GetQueueRequest;
import com.google.cloud.tasks.v2.GetTaskRequest;
import com.google.cloud.tasks.v2.ListQueuesRequest;
import com.google.cloud.tasks.v2.ListQueuesResponse;
import com.google.cloud.tasks.v2.ListTasksRequest;
import com.google.cloud.tasks.v2.ListTasksResponse;
import com.google.cloud.tasks.v2.PauseQueueRequest;
import com.google.cloud.tasks.v2.PurgeQueueRequest;
import com.google.cloud.tasks.v2.Queue;
import com.google.cloud.tasks.v2.ResumeQueueRequest;
import com.google.cloud.tasks.v2.RunTaskRequest;
import com.google.cloud.tasks.v2.Task;
import com.google.cloud.tasks.v2.UpdateQueueRequest;
import com.google.iam.v1.GetIamPolicyRequest;
import com.google.iam.v1.Policy;
import com.google.iam.v1.SetIamPolicyRequest;
import com.google.iam.v1.TestIamPermissionsRequest;
import com.google.iam.v1.TestIamPermissionsResponse;
import com.google.protobuf.Empty;
import io.floci.gcp.core.common.GcpGrpcController;
import io.floci.gcp.core.common.GcpResourceNames;
import io.floci.gcp.core.common.PageToken;
import io.floci.gcp.services.tasks.model.StoredQueue;
import io.floci.gcp.services.tasks.model.StoredTask;
import io.grpc.stub.StreamObserver;
import org.jboss.logging.Logger;

import java.util.List;

public class CloudTasksController extends CloudTasksGrpc.CloudTasksImplBase {

    private static final Logger LOG = Logger.getLogger(CloudTasksController.class);

    private final CloudTasksService service;

    CloudTasksController(CloudTasksService service) {
        this.service = service;
    }

    // ── Queues ─────────────────────────────────────────────────────────────────

    @Override
    public void listQueues(ListQueuesRequest request, StreamObserver<ListQueuesResponse> responseObserver) {
        LOG.debugf("listQueues parent=%s", request.getParent());
        try {
            GcpResourceNames.ProjectLocation parent = GcpResourceNames.parseLocationParent(request.getParent());
            List<StoredQueue> all = service.listQueues(parent.project(), parent.location());
            PageToken.Page<StoredQueue> page = PageToken.paginate(all,
                    request.getPageSize(), request.getPageToken());
            ListQueuesResponse.Builder response = ListQueuesResponse.newBuilder();
            for (StoredQueue q : page.items()) {
                response.addQueues(QueueMapper.toProto(q));
            }
            if (page.nextPageToken() != null) {
                response.setNextPageToken(page.nextPageToken());
            }
            responseObserver.onNext(response.build());
            responseObserver.onCompleted();
        } catch (Exception e) {
            LOG.warnf("listQueues failed: %s", e.getMessage());
            GcpGrpcController.grpcError(responseObserver, e);
        }
    }

    @Override
    public void getQueue(GetQueueRequest request, StreamObserver<Queue> responseObserver) {
        LOG.debugf("getQueue name=%s", request.getName());
        try {
            StoredQueue queue = service.getQueue(request.getName());
            responseObserver.onNext(QueueMapper.toProto(queue));
            responseObserver.onCompleted();
        } catch (Exception e) {
            LOG.warnf("getQueue failed: %s", e.getMessage());
            GcpGrpcController.grpcError(responseObserver, e);
        }
    }

    @Override
    public void createQueue(CreateQueueRequest request, StreamObserver<Queue> responseObserver) {
        LOG.infof("createQueue parent=%s", request.getParent());
        try {
            GcpResourceNames.ProjectLocation parent = GcpResourceNames.parseLocationParent(request.getParent());
            StoredQueue stored = service.createQueue(parent.project(), parent.location(), request.getQueue());
            responseObserver.onNext(QueueMapper.toProto(stored));
            responseObserver.onCompleted();
        } catch (Exception e) {
            LOG.warnf("createQueue failed: %s", e.getMessage());
            GcpGrpcController.grpcError(responseObserver, e);
        }
    }

    @Override
    public void updateQueue(UpdateQueueRequest request, StreamObserver<Queue> responseObserver) {
        LOG.infof("updateQueue name=%s", request.getQueue().getName());
        try {
            StoredQueue stored = service.updateQueue(request.getQueue(), request.getUpdateMask());
            responseObserver.onNext(QueueMapper.toProto(stored));
            responseObserver.onCompleted();
        } catch (Exception e) {
            LOG.warnf("updateQueue failed: %s", e.getMessage());
            GcpGrpcController.grpcError(responseObserver, e);
        }
    }

    @Override
    public void deleteQueue(DeleteQueueRequest request, StreamObserver<Empty> responseObserver) {
        LOG.infof("deleteQueue name=%s", request.getName());
        try {
            service.deleteQueue(request.getName());
            responseObserver.onNext(Empty.getDefaultInstance());
            responseObserver.onCompleted();
        } catch (Exception e) {
            LOG.warnf("deleteQueue failed: %s", e.getMessage());
            GcpGrpcController.grpcError(responseObserver, e);
        }
    }

    @Override
    public void purgeQueue(PurgeQueueRequest request, StreamObserver<Queue> responseObserver) {
        LOG.infof("purgeQueue name=%s", request.getName());
        try {
            StoredQueue queue = service.purgeQueue(request.getName());
            responseObserver.onNext(QueueMapper.toProto(queue));
            responseObserver.onCompleted();
        } catch (Exception e) {
            LOG.warnf("purgeQueue failed: %s", e.getMessage());
            GcpGrpcController.grpcError(responseObserver, e);
        }
    }

    @Override
    public void pauseQueue(PauseQueueRequest request, StreamObserver<Queue> responseObserver) {
        LOG.infof("pauseQueue name=%s", request.getName());
        try {
            StoredQueue queue = service.pauseQueue(request.getName());
            responseObserver.onNext(QueueMapper.toProto(queue));
            responseObserver.onCompleted();
        } catch (Exception e) {
            LOG.warnf("pauseQueue failed: %s", e.getMessage());
            GcpGrpcController.grpcError(responseObserver, e);
        }
    }

    @Override
    public void resumeQueue(ResumeQueueRequest request, StreamObserver<Queue> responseObserver) {
        LOG.infof("resumeQueue name=%s", request.getName());
        try {
            StoredQueue queue = service.resumeQueue(request.getName());
            responseObserver.onNext(QueueMapper.toProto(queue));
            responseObserver.onCompleted();
        } catch (Exception e) {
            LOG.warnf("resumeQueue failed: %s", e.getMessage());
            GcpGrpcController.grpcError(responseObserver, e);
        }
    }

    // ── Tasks ──────────────────────────────────────────────────────────────────

    @Override
    public void listTasks(ListTasksRequest request, StreamObserver<ListTasksResponse> responseObserver) {
        LOG.debugf("listTasks parent=%s", request.getParent());
        try {
            List<StoredTask> all = service.listTasks(request.getParent());
            PageToken.Page<StoredTask> page = PageToken.paginate(all,
                    request.getPageSize(), request.getPageToken());
            ListTasksResponse.Builder response = ListTasksResponse.newBuilder();
            for (StoredTask t : page.items()) {
                response.addTasks(TaskMapper.toProto(t));
            }
            if (page.nextPageToken() != null) {
                response.setNextPageToken(page.nextPageToken());
            }
            responseObserver.onNext(response.build());
            responseObserver.onCompleted();
        } catch (Exception e) {
            LOG.warnf("listTasks failed: %s", e.getMessage());
            GcpGrpcController.grpcError(responseObserver, e);
        }
    }

    @Override
    public void getTask(GetTaskRequest request, StreamObserver<Task> responseObserver) {
        LOG.debugf("getTask name=%s", request.getName());
        try {
            StoredTask task = service.getTask(request.getName());
            responseObserver.onNext(TaskMapper.toProto(task));
            responseObserver.onCompleted();
        } catch (Exception e) {
            LOG.warnf("getTask failed: %s", e.getMessage());
            GcpGrpcController.grpcError(responseObserver, e);
        }
    }

    @Override
    public void createTask(CreateTaskRequest request, StreamObserver<Task> responseObserver) {
        LOG.infof("createTask parent=%s", request.getParent());
        try {
            StoredTask stored = TaskMapper.create(service, request.getParent(), request.getTask());
            responseObserver.onNext(TaskMapper.toProto(stored));
            responseObserver.onCompleted();
        } catch (Exception e) {
            LOG.warnf("createTask failed: %s", e.getMessage());
            GcpGrpcController.grpcError(responseObserver, e);
        }
    }

    @Override
    public void deleteTask(DeleteTaskRequest request, StreamObserver<Empty> responseObserver) {
        LOG.infof("deleteTask name=%s", request.getName());
        try {
            service.deleteTask(request.getName());
            responseObserver.onNext(Empty.getDefaultInstance());
            responseObserver.onCompleted();
        } catch (Exception e) {
            LOG.warnf("deleteTask failed: %s", e.getMessage());
            GcpGrpcController.grpcError(responseObserver, e);
        }
    }

    @Override
    public void runTask(RunTaskRequest request, StreamObserver<Task> responseObserver) {
        LOG.infof("runTask name=%s", request.getName());
        try {
            StoredTask task = service.runTask(request.getName());
            responseObserver.onNext(TaskMapper.toProto(task));
            responseObserver.onCompleted();
        } catch (Exception e) {
            LOG.warnf("runTask failed: %s", e.getMessage());
            GcpGrpcController.grpcError(responseObserver, e);
        }
    }

    // ── IAM stubs ──────────────────────────────────────────────────────────────

    @Override
    public void getIamPolicy(GetIamPolicyRequest request, StreamObserver<Policy> responseObserver) {
        LOG.debugf("getIamPolicy resource=%s", request.getResource());
        responseObserver.onNext(Policy.getDefaultInstance());
        responseObserver.onCompleted();
    }

    @Override
    public void setIamPolicy(SetIamPolicyRequest request, StreamObserver<Policy> responseObserver) {
        LOG.debugf("setIamPolicy resource=%s", request.getResource());
        responseObserver.onNext(request.getPolicy());
        responseObserver.onCompleted();
    }

    @Override
    public void testIamPermissions(TestIamPermissionsRequest request,
            StreamObserver<TestIamPermissionsResponse> responseObserver) {
        LOG.debugf("testIamPermissions resource=%s", request.getResource());
        responseObserver.onNext(TestIamPermissionsResponse.newBuilder()
                .addAllPermissions(request.getPermissionsList())
                .build());
        responseObserver.onCompleted();
    }
}
