# Cloud Tasks

floci-gcp emulates Google Cloud Tasks over gRPC using the real
`google.cloud.tasks.v2.CloudTasks` protocol, and over the v2 REST (JSON) API that Terraform, gcloud and the
HttpJson SDK transport use. Both transports share one implementation. It implements the control plane for queues and tasks,
including creating queues, enqueuing tasks, listing, pausing/resuming, and purging, with state tracked in the
configured storage backend.

!!! note "Control plane only"
    floci-gcp **stores and tracks** queues and tasks but does **not dispatch** them. `RunTask`
    increments the task's `dispatchCount` and returns the task; it does not deliver the HTTP or
    App Engine request to its target. Use this to validate enqueue/management flows, not real task
    execution.

## Configuration

| Variable | Default | Description |
|---|---|---|
| `FLOCI_GCP_SERVICES_CLOUDTASKS_ENABLED` | `true` | Enable/disable Cloud Tasks |

## Endpoint

Cloud Tasks has **no `*_EMULATOR_HOST` convention**. Point the client at floci-gcp by overriding the
transport channel to `localhost:4588` over plaintext and disabling credentials (see Quick Start).

For the REST transport, use `http://localhost:4588/` as the endpoint. Terraform and OpenTofu need the v2 base path:

```hcl
provider "google" {
  cloud_tasks_custom_endpoint = "http://localhost:4588/v2/"
}

resource "google_cloud_tasks_queue" "main" {
  name     = "my-queue"
  location = "us-central1"

  rate_limits {
    max_dispatches_per_second = 100
    max_concurrent_dispatches = 50
  }

  retry_config {
    max_attempts       = -1
    max_retry_duration = "3024000s"
    min_backoff        = "1s"
    max_backoff        = "86400s"
    max_doublings      = 17
  }

  stackdriver_logging_config {
    sampling_ratio = 0.5
  }
}
```

In Java, `CloudTasksSettings.newHttpJsonBuilder().setEndpoint("http://localhost:4588")` selects the REST transport.

## Quick Start

=== "Java"

    ```java
    CloudTasksClient client = CloudTasksClient.create(
        CloudTasksSettings.newBuilder()
            .setTransportChannelProvider(
                InstantiatingGrpcChannelProvider.newBuilder()
                    .setEndpoint("localhost:4588")
                    .setChannelConfigurator(b -> b.usePlaintext())
                    .build())
            .setCredentialsProvider(NoCredentialsProvider.create())
            .build());

    LocationName parent = LocationName.of("floci-local", "us-central1");
    Queue queue = client.createQueue(parent, Queue.newBuilder()
        .setName(QueueName.of("floci-local", "us-central1", "my-queue").toString())
        .build());

    Task task = client.createTask(queue.getName(), Task.newBuilder()
        .setHttpRequest(HttpRequest.newBuilder()
            .setUrl("https://example.com/handler")
            .setHttpMethod(HttpMethod.POST)
            .setBody(ByteString.copyFromUtf8("payload"))
            .build())
        .build());

    client.runTask(task.getName());
    ```

=== "Python"

    ```python
    import grpc
    from google.cloud import tasks_v2
    from google.cloud.tasks_v2.services.cloud_tasks.transports.grpc import (
        CloudTasksGrpcTransport,
    )

    transport = CloudTasksGrpcTransport(channel=grpc.insecure_channel("localhost:4588"))
    client = tasks_v2.CloudTasksClient(transport=transport)

    parent = "projects/floci-local/locations/us-central1"
    queue = client.create_queue(request={
        "parent": parent,
        "queue": {"name": f"{parent}/queues/my-queue"},
    })

    task = client.create_task(request={
        "parent": queue.name,
        "task": {
            "http_request": {
                "url": "https://example.com/handler",
                "http_method": tasks_v2.HttpMethod.POST,
                "body": b"payload",
            }
        },
    })

    client.run_task(request={"name": task.name})
    ```

=== "Node.js"

    ```javascript
    import { CloudTasksClient } from "@google-cloud/tasks";
    import * as grpc from "@grpc/grpc-js";

    const client = new CloudTasksClient({
        servicePath: "localhost",
        port: 4588,
        sslCreds: grpc.credentials.createInsecure(),
    });

    const parent = "projects/floci-local/locations/us-central1";
    const [queue] = await client.createQueue({
        parent,
        queue: { name: `${parent}/queues/my-queue` },
    });

    const [task] = await client.createTask({
        parent: queue.name,
        task: {
            httpRequest: {
                url: "https://example.com/handler",
                httpMethod: "POST",
                body: Buffer.from("payload"),
            },
        },
    });

    await client.runTask({ name: task.name });
    ```

## Queues

`CreateQueue` stores a queue under `projects/{project}/locations/{location}/queues/{queue}`. The queue
name in the request must sit under the parent (or be a bare queue id), otherwise the call fails with
`INVALID_ARGUMENT`. Every settable field is stored and returned:

- **Rate limits**: `max_dispatches_per_second` (up to 500), `max_concurrent_dispatches` (up to 5000)
- **Retry config**: `max_attempts` (`-1` means unlimited and is returned as given), `max_retry_duration`,
  `min_backoff`, `max_backoff`, `max_doublings`
- **Logging**: `stackdriver_logging_config.sampling_ratio` (0.0 to 1.0)
- **HTTP target**: `http_target` (stored and returned, not applied to dispatch)
- **App Engine routing override**: `app_engine_routing_override` `service`, `version`, `instance` (the output-only `host` is not populated)
- **State**: `PauseQueue` / `ResumeQueue` toggle the queue state; `PurgeQueue` clears its tasks and sets `purge_time`

Output-only fields (`name`, `state`, `purge_time`, `rate_limits.max_burst_size`) cannot be changed by
create or update. A field left unset on create gets the default shown in the Cloud Tasks queue
configuration guide: 500 dispatches per second, 1000 concurrent dispatches, 100 attempts, `0.100s` minimum
backoff, `3600s` maximum backoff and 16 doublings. `max_retry_duration`, the logging config, the HTTP target and the
routing override have no default and stay absent. Proto3 scalars carry no presence, so `0` in a scalar settable field means "unset".

`UpdateQueue` (REST `PATCH` with the `updateMask` query parameter, or the gRPC `update_mask`) changes only the masked
fields. An empty mask replaces every settable field with the request's values and defaults. A mask path naming an unknown field
fails with `INVALID_ARGUMENT`, and the queue name in a `PATCH` body must match the path.

## Tasks

`CreateTask` accepts both task target shapes:

- **HTTP target** (`http_request`): `url`, `http_method`, `headers`, `body`
- **App Engine target** (`app_engine_http_request`): `relative_uri`, `http_method`, `headers`, `body`

`schedule_time` is stored when provided. Tasks with neither target default to an HTTP-typed task.

## REST Endpoints

All paths are under `/v2/projects/{project}/locations/{location}`.

| Method and path | Operation |
|---|---|
| `GET /queues`, `POST /queues` | `ListQueues` (`pageSize`, `pageToken`; `filter` is ignored), `CreateQueue` (body is a `Queue`) |
| `GET /queues/{queue}`, `PATCH /queues/{queue}`, `DELETE /queues/{queue}` | `GetQueue`, `UpdateQueue`, `DeleteQueue` (returns `{}`) |
| `POST /queues/{queue}:purge`, `:pause`, `:resume` | `PurgeQueue`, `PauseQueue`, `ResumeQueue` |
| `POST /queues/{queue}:getIamPolicy`, `:setIamPolicy`, `:testIamPermissions` | IAM stubs, as over gRPC |
| `GET /queues/{queue}/tasks`, `POST /queues/{queue}/tasks` | `ListTasks`, `CreateTask` (body is a `CreateTaskRequest`) |
| `GET /queues/{queue}/tasks/{task}`, `DELETE /queues/{queue}/tasks/{task}` | `GetTask`, `DeleteTask` (returns `{}`) |
| `POST /queues/{queue}/tasks/{task}:run` | `RunTask` |

Bytes fields such as an HTTP task `body` are base64 in JSON. `BatchCreateTasks`, `BatchDeleteTasks` and the CMEK config
methods in the newest published proto are not implemented.

## Supported Operations

- `ListQueues`, `GetQueue`, `CreateQueue`, `UpdateQueue`, `DeleteQueue`
- `PurgeQueue`, `PauseQueue`, `ResumeQueue`
- `ListTasks`, `GetTask`, `CreateTask`, `DeleteTask`, `RunTask`
- `GetIamPolicy`, `SetIamPolicy`, `TestIamPermissions` (accepted but not persisted or enforced; see below)

## Not Yet Supported

- **Actual task dispatch**: `RunTask` and queue processing do not deliver requests to HTTP or
  App Engine targets; tasks are tracked, not executed.
- **IAM enforcement**: `GetIamPolicy` returns an empty policy, `SetIamPolicy` echoes the request,
  and `TestIamPermissions` echoes the requested permissions; nothing is stored or enforced.
- Automatic retry/backoff scheduling, `BufferTask`, and applying queue-level routing overrides or the HTTP target to dispatch (they are stored and returned only).
