# floci-gcp

<p align="center">
  <img src="assets/floci.svg" alt="floci-gcp" width="500" />
</p>

<p align="center"><em>Light, fluffy, and always free: GCP Local Emulator</em></p>

---

floci-gcp is a fast, free, and open-source local GCP emulator built for developers who need reliable GCP services in development and CI without cost, complexity, or account setup.

## Supported Services

| Service | Protocol | Notable features |
|---|---|---|
| **Cloud Storage (GCS)** | gRPC v2 + REST XML + REST JSON | Buckets, objects, streaming and resumable upload, compose, rewrite, move, soft delete and restore, HMAC keys, decompressive transcoding, ACLs, bucket IAM, conditional requests, versioning, pre-signed URLs |
| **Pub/Sub** | gRPC + REST | Topics, subscriptions, publish, pull, streaming pull, push delivery, snapshots, seek, subscription filters, Avro schemas |
| **Firestore** | gRPC | Documents, collections, queries, field transforms, aggregation, transactions, real-time listeners |
| **Datastore** | gRPC + HTTP/protobuf | Entity operations and structured queries over both transports; GQL queries and COUNT aggregation over HTTP/protobuf; transaction RPCs with limited semantics |
| **Secret Manager** | gRPC + REST | Secrets, versions, access, disable/enable/destroy, IAM bindings |
| **Cloud Logging** | gRPC + REST | Structured log ingestion (`WriteLogEntries`), read-back (`ListLogEntries`) with filter subset, `ListLogs`, `DeleteLog`; sink configuration CRUD; filtered GCS JSON export with writer IAM checks |
| **Cloud KMS** | gRPC + REST | Key rings, crypto keys, versions, symmetric encrypt/decrypt, asymmetric sign/decrypt, HMAC MAC sign/verify, `GenerateRandomBytes` |
| **IAM** | REST | Service accounts, RSA-2048 keys, policy bindings, SignBlob (V4 signed URLs) |
| **Security Token Service (STS)** | REST | OAuth 2.0 token exchange for GCS Credential Access Boundaries |
| **Managed Kafka** | REST | Clusters, topics, consumer groups (Redpanda-backed or mock mode) |
| **Cloud Run** | REST | Services and revisions, Jobs with executions and tasks, Worker Pools with revisions, Instances with `:start`/`:stop`; IAM policy operations, LRO polling; Docker-backed invocation, job runs, worker replicas and instances on by default (mock flag for control plane only) |
| **Cloud Functions** | REST | Function create/get/list/update/delete, IAM policies, upload URL generation, LRO polling; control plane only |
| **Cloud SQL (PostgreSQL, MySQL)** | REST | Instance lifecycle, LRO polling; Docker-backed PostgreSQL and MySQL data planes on by default (mock flag for control plane only) |
| **Cloud Tasks** | gRPC + REST | Queues (rate limits, retry, logging config, masked updates, pause/resume/purge), tasks (HTTP/App Engine targets), `RunTask`; control plane only |
| **Cloud Scheduler** | gRPC + REST | Cron jobs (Pub/Sub, HTTP, App Engine targets), `Pause`/`Resume`/`RunJob`, unix-cron + time zones; background dispatcher fires due jobs |
| **Cloud Monitoring** | gRPC + REST | Metric descriptors, monitored resource descriptors, time series write (`CreateTimeSeries`) and read (`ListTimeSeries`) |
| **GKE (Kubernetes Engine)** | REST | Cluster and operation APIs (`container.googleapis.com` v1); real k3s clusters via Docker or mock mode |
| **BigQuery** | REST | Datasets, tables, `insertAll`/`tabledata.list`, GoogleSQL query jobs on a DuckDB engine |
| **Cloud Bigtable** | gRPC | Table admin, row mutations, reads with all row filters, `CheckAndMutateRow`, `ReadModifyWriteRow`, GC rules, authorized views, table and view IAM policies; optional persistence |
| **Service Usage** | REST | Enable/disable/list project services; backs Terraform `google_project_service` |
| **Firebase Auth (Identity Platform)** | REST | Identity Toolkit v1 sign-up/sign-in, emulator JWTs, admin user CRUD |
| **Eventarc** | REST | Trigger CRUD; delivers CloudEvents from Pub/Sub and GCS events to Cloud Run and HTTP endpoints |
| **IAM Credentials** | REST | `generateAccessToken` for service-account impersonation (shape-only stub tokens), `generateIdToken`, `signBlob`, `signJwt` |
| **Resource Manager** | REST | v1 projects: create, get by ID or number, list with filter, update, delete/undelete, ancestry, IAM policy mixins, organization policies (stored, not enforced); optional strict project mode |
| **Cloud Billing** | REST | Project billing info stub for Terraform `google_project` billing links |
| **Cloud Billing Budgets** | REST | Budget create, get, list, update and delete under a billing account |
| **Service Networking** | REST | Private services access connections (`google_service_networking_connection`); no traffic forwarding |
| **Cloud DNS** | REST | Managed zones, resource record sets and atomic changes; zones addressed by name or numeric ID |
| **Cloud FTP** | REST | SFTP server and user CRUD, start/stop, LRO polling; control plane only, no SFTP endpoint |
| **Artifact Registry** | REST, Docker Registry API | Docker repository CRUD, IAM policies, LRO polling; `docker push` and `docker pull` with a `registry:2` container. Mock mode serves the repositories only |

## Why floci-gcp?

**No account required.** No auth tokens, no sign-ups, no telemetry. Pull the image and start building.

**Single API port.** All emulated GCP API endpoints, both gRPC and REST, use port `4588` via ALPN negotiation. Docker-backed data planes expose separate generated endpoints when their native protocols require them.

**No feature gates.** Every feature is available to everyone: no community-edition restrictions.

**No CI restrictions.** Run in your CI pipeline with zero limitations. No credits, no quotas, no paid tiers.

**Truly open source.** MIT licensed. Fork it, extend it, embed it.

## Quick Start

```yaml title="docker-compose.yml"
services:
  floci-gcp:
    image: floci/floci-gcp:latest
    ports:
      - "4588:4588"
    volumes:
      - ./data:/app/data
      # Enables Docker-backed services (Cloud Run, Cloud SQL, Kafka, GKE)
      - /var/run/docker.sock:/var/run/docker.sock
    environment:
      FLOCI_GCP_HOSTNAME: floci-gcp
      FLOCI_GCP_BASE_URL: http://floci-gcp:4588
      # Keep state across restarts in the mounted ./data volume
      FLOCI_GCP_STORAGE_MODE: hybrid
```

```bash
docker compose up -d
```

Point your GCP SDKs at the emulator:

```bash
export PUBSUB_EMULATOR_HOST=localhost:4588
export FIRESTORE_EMULATOR_HOST=localhost:4588
export DATASTORE_EMULATOR_HOST=localhost:4588
export STORAGE_EMULATOR_HOST=http://localhost:4588
export SECRET_MANAGER_EMULATOR_HOST=localhost:4588
export GOOGLE_CLOUD_PROJECT=floci-local
```

All emulated GCP APIs are immediately available at `http://localhost:4588`. Credentials are not cryptographically validated by default. The exception is a Floci-issued downscoped token, whose GCS requests are evaluated against its Credential Access Boundary (CAB).

[Get started →](getting-started/quick-start.md){ .md-button .md-button--primary }
[View services →](services/index.md){ .md-button }
