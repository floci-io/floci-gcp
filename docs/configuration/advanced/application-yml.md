# application.yml Reference

!!! note "Source builds only"
    This page is for users who build floci-gcp from source or mount a custom `application.yml` into the container. **If you run the published Docker image, you don't need this file**: all settings are configured through `FLOCI_GCP_*` environment variables. See the [Environment Variables Reference](../environment-variables.md) for the complete list.

All settings can be provided as YAML (in `src/main/resources/application.yml`) or overridden via environment variables using the `FLOCI_GCP_` prefix with dots and dashes replaced by underscores.

## URL Configuration

floci-gcp generates absolute URLs for certain response fields (GCS object URLs, pre-signed URLs). Two settings control the hostname embedded in those URLs:

| Setting | Env variable | Default | Description |
|---|---|---|---|
| `floci-gcp.base-url` | `FLOCI_GCP_BASE_URL` | `http://localhost:4588` | Full base URL used to build response URLs |
| `floci-gcp.hostname` | `FLOCI_GCP_HOSTNAME` | _(none)_ | Override only the hostname in `base-url`. Useful in Docker Compose where `localhost` is unreachable from other containers |

When `floci-gcp.hostname` is set it replaces just the host portion of `base-url`, leaving the scheme and port unchanged. Setting `FLOCI_GCP_HOSTNAME: floci-gcp` is equivalent to changing `base-url` from `http://localhost:4588` to `http://floci-gcp:4588`.

**Example: Docker Compose multi-container setup:**

```yaml
environment:
  FLOCI_GCP_HOSTNAME: floci-gcp   # matches the compose service name
  FLOCI_GCP_BASE_URL: http://floci-gcp:4588
```

See [Docker Compose: Multi-container networking](../docker-compose.md#multi-container-networking) for a full example.

## Full Reference

The block below mirrors `src/main/resources/application.yml`. See [Startup resources](../startup.md) for the file format used by `floci-gcp.startup-config-path`.

```yaml
floci-gcp:
  port: 4588
  max-request-size: 512
  max-grpc-message-size: 10485760     # Largest gRPC request message, in bytes
  base-url: "http://localhost:4588"  # Used to build GCS object URLs and pre-signed URLs
  # hostname: ""                     # When set, overrides the host in base-url for multi-container Docker
  default-project-id: floci-local
  startup-config-path: /etc/floci-gcp/startup.yaml
  projects:
    strict: false                     # true: only the default project and created projects exist

  locations:
    strict: false                     # Reject unknown locations on regional create/list calls

  tls:                                # See "TLS / HTTPS" for details
    enabled: false                    # Serve HTTP and HTTPS on the same port
    self-signed: true                 # Auto-generate a cert when no cert-path/key-path is given
    https-port: 443                   # Extra port bound for HTTPS (0 disables)
    # cert-path: ""                   # PEM certificate file
    # key-path: ""                    # PEM private key file

  storage:
    mode: memory                      # memory | persistent | hybrid | wal
    persistent-path: ./data
    host-persistent-path: ./data
    prune-volumes-on-delete: false
    wal:
      compaction-interval-ms: 30000
    services:
      bigtable:
        # mode: wal                   # unset follows storage.mode
        # flush-interval: PT5S        # hybrid only

  services:
    gcs:
      enabled: true
      upload-session-idle-timeout-seconds: 604800   # real GCS resumable session window
      upload-session-sweep-interval-seconds: 3600   # 0 disables the sweeper
      verify-signed-urls: false                     # check V4 signed URL signatures
    pubsub:
      enabled: true
      stream-delivery-delay: 10ms                   # StreamingPull gets a message this long after Publish
    firestore:
      enabled: true
    datastore:
      enabled: true
    bigtable:
      enabled: true
      gc-sweep-interval-seconds: 60                 # 0 disables the GC sweep
    iam:
      enabled: true
    iamcredentials:
      enabled: true
    sts:
      enabled: true
    secretmanager:
      enabled: true
    logging:
      enabled: true
    kms:
      enabled: true
    kafka:
      enabled: true
      mock: false
      default-image: "redpandadata/redpanda:v26.3.1"
    cloudsql:
      enabled: true
      mock: false
      postgres15-image: "postgres:15.18-alpine"
      postgres16-image: "postgres:16.14-alpine"
      postgres17-image: "postgres:17.10-alpine"
      postgres18-image: "postgres:18.4-alpine"
      startup-timeout-seconds: 90
    cloudtasks:
      enabled: true
    cloudrun:
      enabled: true
      mock: false                     # false runs Docker-backed service execution
      execution:
        default-port: 8080
        startup-timeout: 240s
        request-timeout: 300s
        operation-timeout: 300s
        cleanup-timeout: 15s
        url-host-suffix:              # Optional; defaults to hostname, then localhost.floci.io
        max-worker-instances: 1       # Cap on running containers per worker pool
    cloudfunctions:
      enabled: true
    monitoring:
      enabled: true
      alerting-enabled: true          # evaluate alert policies and send notifications
      evaluation-interval-seconds: 30
      uptime-checks-enabled: true     # run uptime checks and write uptime_check series
      uptime-tick-interval-seconds: 10
    scheduler:
      enabled: true
      invocation-enabled: true        # background dispatcher fires due jobs
      tick-interval-seconds: 10
    eventarc:
      enabled: true
    bigquery:
      enabled: true
      mock: false                     # true runs a built-in SQL subset, no container
      upload-session-idle-timeout-seconds: 604800   # resumable load-job uploads, seven-day window
      upload-session-sweep-interval-seconds: 3600   # 0 disables the sweeper
      duck:
        default-image: "floci/floci-duck:1.2.0"
        url:                          # point at an already running floci-duck
        callback-url:                 # only when that sidecar cannot reach the docker host
        token:                        # bearer token for floci-duck's SQL endpoints (FLOCI_DUCK_TOKEN); sent over plain HTTP
    gke:
      enabled: true
      mock: false                     # false starts real rancher/k3s clusters
      default-image: "rancher/k3s:v1.37.2-k3s1"
      api-server-base-port: 6550
      api-server-max-port: 6599
      keep-running-on-shutdown: false
      endpoint-mode: host             # host | network (network for emulator-in-Docker setups)
      docker-network:                 # overrides services.docker-network for k3s sidecars
    serviceusage:
      enabled: true
      enforcement-enabled: false      # true rejects calls to APIs not ENABLED for the project (403 SERVICE_DISABLED)
      # default-enabled: [...]        # APIs ENABLED in every project until disabled; defaults to GCP's new-project set
    resourcemanager:
      enabled: true
    cloudbilling:
      enabled: true
    billingbudgets:
      enabled: true
    servicenetworking:
      enabled: true
    clouddns:
      enabled: true
    cloudftp:
      enabled: true
    artifactregistry:
      enabled: true
      mock: false
      default-image: "registry:2"
    firebaseauth:
      enabled: true
    # docker-network:                 # shared Docker network for all spawned sidecars (FLOCI_GCP_DOCKER_NETWORK)

  dns:
    extra-suffixes:
    # Public resolvers appended after floci-gcp's embedded DNS in every spawned container.
    # Lets Cloud Run/GKE/sidecar containers resolve public hostnames even if the embedded
    # forwarder cannot answer. Disable in offline/locked-down networks where these
    # resolvers are blocked.
    container-fallback-enabled: true              # FLOCI_GCP_DNS_CONTAINER_FALLBACK_ENABLED
    container-fallback-servers:                   # FLOCI_GCP_DNS_CONTAINER_FALLBACK_SERVERS=1.1.1.1,1.0.0.1
      - 8.8.8.8
      - 8.8.4.4

  docker:
    log-max-size: "10m"
    log-max-file: "3"
    docker-host: "unix:///var/run/docker.sock"
    api-timeout: 30s
    # docker-config-path:                         # directory containing Docker's config.json for registry auth
    resource-namespace: ""          # FLOCI_GCP_DOCKER_RESOURCE_NAMESPACE; scopes sidecar container/volume names
    # image-registry-base: mirror.example.com     # FLOCI_GCP_DOCKER_IMAGE_REGISTRY_BASE; prefixes every launched image
    # registry-credentials:                       # explicit credentials for private registries
    #   - server: myregistry.example.com
    #     username: user
    #     password: secret

  init-hooks:
    shell-executable: /bin/sh
    shutdown-grace-period-seconds: 2
    timeout-seconds: 30
```

## Disabling Services

Set `enabled: false` for any service you don't need:

```yaml
floci-gcp:
  services:
    datastore:
      enabled: false
    iam:
      enabled: false
      authorization-mode: disabled # disabled | enforce
      # bootstrap-admin-member: serviceAccount:admin@example.iam.gserviceaccount.com
```

Via environment variable:

```bash
FLOCI_GCP_SERVICES_DATASTORE_ENABLED=false
FLOCI_GCP_SERVICES_IAM_ENABLED=false
FLOCI_GCP_SERVICES_IAM_AUTHORIZATION_MODE=disabled
# Optional: grant the named member roles/storage.admin on newly created buckets.
# FLOCI_GCP_SERVICES_IAM_BOOTSTRAP_ADMIN_MEMBER=serviceAccount:admin@example.iam.gserviceaccount.com
```

## Logging

floci-gcp uses standard [Quarkus logging](https://quarkus.io/guides/logging). The default effective level is `INFO`. Services log operation-level events at `DEBUG` and full request/response payloads at `TRACE`.

**Enable TRACE for a service via environment variables:**

```bash
# Pub/Sub: log publish/pull bodies
QUARKUS_LOG_CATEGORY__IO_FLOCI_GCP_SERVICES_PUBSUB__LEVEL=TRACE

# Firestore: log read/write operations
QUARKUS_LOG_CATEGORY__IO_FLOCI_GCP_SERVICES_FIRESTORE__LEVEL=TRACE
```

**Or in `application.yml`:**

```yaml
quarkus:
  log:
    category:
      "io.floci.gcp.services.pubsub":
        level: TRACE
      "io.floci.gcp.services.firestore":
        level: TRACE
```
