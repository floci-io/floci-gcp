package io.floci.gcp.services.tasks;

import com.google.cloud.tasks.v2.CreateTaskRequest;
import com.google.cloud.tasks.v2.ListQueuesResponse;
import com.google.cloud.tasks.v2.ListTasksResponse;
import com.google.cloud.tasks.v2.Queue;
import com.google.iam.v1.Policy;
import com.google.iam.v1.SetIamPolicyRequest;
import com.google.iam.v1.TestIamPermissionsRequest;
import com.google.iam.v1.TestIamPermissionsResponse;
import com.google.protobuf.MessageOrBuilder;
import io.floci.gcp.core.common.GcpException;
import io.floci.gcp.core.common.MediaTypes;
import io.floci.gcp.core.common.PageToken;
import io.floci.gcp.core.common.ProtoJson;
import io.floci.gcp.services.tasks.model.StoredQueue;
import io.floci.gcp.services.tasks.model.StoredTask;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.DefaultValue;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.PATCH;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

import java.util.List;

/**
 * REST (JSON) controller for the Cloud Tasks v2 API, mirroring the {@code google.api.http} bindings in
 * cloudtasks.proto so Terraform, gcloud and the HttpJson SDK transport work unchanged. The gRPC path
 * ({@link CloudTasksController}) is the primary transport; both share {@link QueueMapper} and {@link TaskMapper}.
 * The {@code /queues} paths do not collide with the other {@code /v2/projects/{project}/locations/{location}}
 * controllers (Cloud Run, Cloud Functions, operations, locations).
 */
@Path("/v2/projects/{project}/locations/{location}")
@ApplicationScoped
@Produces(MediaTypes.APPLICATION_JSON_UTF8)
@Consumes(MediaType.APPLICATION_JSON)
public class CloudTasksHttpController {

    private final CloudTasksService service;

    @Inject
    public CloudTasksHttpController(CloudTasksService service) {
        this.service = service;
    }

    // ── Queues ─────────────────────────────────────────────────────────────────

    @POST
    @Path("/queues")
    public Response createQueue(@PathParam("project") String project,
            @PathParam("location") String location, String body) {
        Queue queue = ProtoJson.merge(body, Queue.newBuilder()).build();
        return json(QueueMapper.toProto(service.createQueue(project, location, queue)));
    }

    @GET
    @Path("/queues")
    public Response listQueues(@PathParam("project") String project,
            @PathParam("location") String location,
            @QueryParam("pageSize") @DefaultValue("0") int pageSize,
            @QueryParam("pageToken") String pageToken) {
        List<StoredQueue> all = service.listQueues(project, location);
        PageToken.Page<StoredQueue> page = PageToken.paginate(all, pageSize, pageToken);
        ListQueuesResponse.Builder response = ListQueuesResponse.newBuilder();
        for (StoredQueue q : page.items()) {
            response.addQueues(QueueMapper.toProto(q));
        }
        if (page.nextPageToken() != null) {
            response.setNextPageToken(page.nextPageToken());
        }
        return json(response.build());
    }

    @GET
    @Path("/queues/{queue}")
    public Response getQueue(@PathParam("project") String project,
            @PathParam("location") String location, @PathParam("queue") String queue) {
        return json(QueueMapper.toProto(service.getQueue(queueName(project, location, queue))));
    }

    @PATCH
    @Path("/queues/{queue}")
    public Response updateQueue(@PathParam("project") String project,
            @PathParam("location") String location, @PathParam("queue") String queue,
            @QueryParam("updateMask") String updateMask, String body) {
        String name = queueName(project, location, queue);
        Queue requested = ProtoJson.merge(body, Queue.newBuilder()).build();
        if (!requested.getName().isEmpty() && !requested.getName().equals(name)) {
            throw GcpException.invalidArgument("Queue name must match the request path");
        }
        Queue named = requested.toBuilder().setName(name).build();
        return json(QueueMapper.toProto(service.updateQueue(named, QueueMapper.parseMask(updateMask))));
    }

    @DELETE
    @Path("/queues/{queue}")
    public Response deleteQueue(@PathParam("project") String project,
            @PathParam("location") String location, @PathParam("queue") String queue) {
        service.deleteQueue(queueName(project, location, queue));
        return empty();
    }

    @POST
    @Path("/queues/{queue}:purge")
    public Response purgeQueue(@PathParam("project") String project,
            @PathParam("location") String location, @PathParam("queue") String queue) {
        return json(QueueMapper.toProto(service.purgeQueue(queueName(project, location, queue))));
    }

    @POST
    @Path("/queues/{queue}:pause")
    public Response pauseQueue(@PathParam("project") String project,
            @PathParam("location") String location, @PathParam("queue") String queue) {
        return json(QueueMapper.toProto(service.pauseQueue(queueName(project, location, queue))));
    }

    @POST
    @Path("/queues/{queue}:resume")
    public Response resumeQueue(@PathParam("project") String project,
            @PathParam("location") String location, @PathParam("queue") String queue) {
        return json(QueueMapper.toProto(service.resumeQueue(queueName(project, location, queue))));
    }

    // ── IAM stubs: same behavior as the gRPC controller ────────────────────────

    @POST
    @Path("/queues/{queue}:getIamPolicy")
    public Response getIamPolicy() {
        return json(Policy.getDefaultInstance());
    }

    @POST
    @Path("/queues/{queue}:setIamPolicy")
    public Response setIamPolicy(String body) {
        return json(ProtoJson.merge(body, SetIamPolicyRequest.newBuilder()).getPolicy());
    }

    @POST
    @Path("/queues/{queue}:testIamPermissions")
    public Response testIamPermissions(String body) {
        TestIamPermissionsRequest request = ProtoJson.merge(body, TestIamPermissionsRequest.newBuilder()).build();
        return json(TestIamPermissionsResponse.newBuilder().addAllPermissions(request.getPermissionsList()).build());
    }

    // ── Tasks ──────────────────────────────────────────────────────────────────

    @POST
    @Path("/queues/{queue}/tasks")
    public Response createTask(@PathParam("project") String project,
            @PathParam("location") String location, @PathParam("queue") String queue, String body) {
        CreateTaskRequest request = ProtoJson.merge(body, CreateTaskRequest.newBuilder()).build();
        StoredTask task = TaskMapper.create(service, queueName(project, location, queue), request.getTask());
        return json(TaskMapper.toProto(task));
    }

    @GET
    @Path("/queues/{queue}/tasks")
    public Response listTasks(@PathParam("project") String project,
            @PathParam("location") String location, @PathParam("queue") String queue,
            @QueryParam("pageSize") @DefaultValue("0") int pageSize,
            @QueryParam("pageToken") String pageToken) {
        List<StoredTask> all = service.listTasks(queueName(project, location, queue));
        PageToken.Page<StoredTask> page = PageToken.paginate(all, pageSize, pageToken);
        ListTasksResponse.Builder response = ListTasksResponse.newBuilder();
        for (StoredTask t : page.items()) {
            response.addTasks(TaskMapper.toProto(t));
        }
        if (page.nextPageToken() != null) {
            response.setNextPageToken(page.nextPageToken());
        }
        return json(response.build());
    }

    @GET
    @Path("/queues/{queue}/tasks/{task}")
    public Response getTask(@PathParam("project") String project,
            @PathParam("location") String location, @PathParam("queue") String queue,
            @PathParam("task") String task) {
        return json(TaskMapper.toProto(service.getTask(taskName(project, location, queue, task))));
    }

    @DELETE
    @Path("/queues/{queue}/tasks/{task}")
    public Response deleteTask(@PathParam("project") String project,
            @PathParam("location") String location, @PathParam("queue") String queue,
            @PathParam("task") String task) {
        service.deleteTask(taskName(project, location, queue, task));
        return empty();
    }

    @POST
    @Path("/queues/{queue}/tasks/{task}:run")
    public Response runTask(@PathParam("project") String project,
            @PathParam("location") String location, @PathParam("queue") String queue,
            @PathParam("task") String task) {
        return json(TaskMapper.toProto(service.runTask(taskName(project, location, queue, task))));
    }

    private static Response json(MessageOrBuilder message) {
        return Response.ok(ProtoJson.print(message), MediaType.APPLICATION_JSON).build();
    }

    private static Response empty() {
        return Response.ok("{}", MediaType.APPLICATION_JSON).build();
    }

    private static String queueName(String project, String location, String queue) {
        return "projects/" + project + "/locations/" + location + "/queues/" + queue;
    }

    private static String taskName(String project, String location, String queue, String task) {
        return queueName(project, location, queue) + "/tasks/" + task;
    }
}
