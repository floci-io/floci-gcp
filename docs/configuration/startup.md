# Startup resources

Use a startup file to create Cloud Storage buckets, Pub/Sub topics and subscriptions each time floci-gcp starts. Save this example next to your Compose file.

```yaml title="floci-gcp-config.yaml"
gcs:
  - project: floci-gcp
    name: gs://my-test-bucket
    labels: ["foo: bar"]

pubsubTopics:
  - project: floci-gcp
    name: my-topic
    subscriptions:
      - project: floci-gcp
        name: my-subscription
        ackDeadline: 30s
        retentionDeadline: 1h
```

Mount the file read-only at the default path.

```yaml title="docker-compose.yml"
services:
  floci-gcp:
    image: floci/floci-gcp:latest
    ports:
      - "4588:4588"
    environment:
      FLOCI_GCP_STORAGE_MODE: persistent
      FLOCI_GCP_STORAGE_PERSISTENT_PATH: /app/data
    volumes:
      - ./data:/app/data
      - ./floci-gcp-config.yaml:/etc/floci-gcp/startup.yaml:ro
```

For a different path, set `FLOCI_GCP_STARTUP_CONFIG_PATH` or `floci-gcp.startup-config-path`. The path must be visible to the emulator process. A missing file is ignored even when you override the path.

## File format

Both top-level lists are optional. Field names ignore case, hyphens and underscores, so `pubsubTopics`, `pubsub-topics` and `pubsub_topics` are equivalent. Unknown fields and duplicate declarations fail startup.

| Resource | Fields |
|---|---|
| `gcs` | Each bucket requires a globally unique `name`. Use a bare name, `gs://` or `gcs://`. Optional fields include `project`, `labels`, `location` and `storageClass`. |
| `pubsubTopics` | Each topic requires a `name`. Optional fields include `project`, `labels` and a list of `subscriptions`. |
| `subscriptions` | Each subscription requires a `name` unique within its project. It inherits the topic's `project`. An explicit project must match. Optional fields include `labels`, `ackDeadline` and `retentionDeadline`. |

Buckets and topics default to `floci-gcp.default-project-id`. In [strict project mode](../services/resource-manager.md#strict-mode), use the default project or a project already present in persisted state. An unknown project stops startup.

Use bare Pub/Sub IDs or full resource names matching the project. IDs follow the [Pub/Sub rules](../services/pubsub.md#resource-names), so `t1` is too short. All three resource types accept labels as a string map such as `{foo: bar}` or a list such as `["foo: bar"]`.

Deadlines accept positive whole-second durations such as `30s`, `90m`, `1h` and ISO-8601 `PT30S`. The aliases `ackDeadlineSeconds` and `messageRetentionDuration` also work. `ackDeadline` must be between `10s` and `600s` (10 minutes) and defaults to `10s` when omitted. The example sets a 30-second acknowledgement deadline and stores the retention duration as `3600s`.

## What happens on restart

The Compose example stores changes in `./data` on the host. With the default `memory` mode, edits disappear on restart and the emulator recreates the resources from the startup file. Mounting the directory alone does not enable [persistent storage](storage.md).

After BOOT hooks run and persisted data loads, floci-gcp creates missing resources before START and READY hooks run. While seeding is pending or if it fails, [`/_floci/health`](control-plane.md) (along with `/health` and `/_floci-gcp/health`) answers `503` (`DOWN`) without blocking; it switches to `200` (`UP`) once seeding succeeds and before START and READY hooks run. To wait for START and READY hooks as well, check `completed.ready` at [`/_floci/init`](control-plane.md).

Existing resources with matching identities keep their settings: a bucket in the same project, a topic with the same name, or a subscription attached to the same topic. Project IDs and project numbers are canonicalized when comparing identities. Editing a label or deadline in the file has no effect on an existing resource. Removing a declaration leaves the resource alone. Deleting a resource while keeping its declaration recreates it on the next boot.

If an existing bucket belongs to a different project, or an existing subscription is detached, attached to a different topic or left on a deleted topic, startup fails before creating any resources. So does a Pub/Sub ID that breaks the rules, unless a resource is already stored under it. If the file is unreadable, malformed or a creation fails, startup stops. Earlier creations can remain in storage only when a creation itself fails. Fix the error and restart to create any missing resources. For other services or updates to existing resources, use init hooks.
