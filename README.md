<p align="center">
  <img src="docs/assets/floci-gcp-black.svg#gh-light-mode-only" alt="floci-gcp" width="500" />
  <img src="docs/assets/floci-gcp-white.svg#gh-dark-mode-only" alt="floci-gcp" width="500" />
</p>

<p align="center">
  <strong>Any Cloud. Locally.</strong><br />
  Light, fluffy, and always free: the GCP local emulator<br />
  No account. No auth token. No feature gates. Just <code>docker compose up</code>.
</p>

<p align="center">
  <a href="https://github.com/floci-io/floci-gcp/releases/latest"><img src="https://img.shields.io/github/v/release/floci-io/floci-gcp?label=latest%20release&color=blue" alt="Latest Release"></a>
  <a href="https://github.com/floci-io/floci-gcp/actions/workflows/release.yml"><img src="https://img.shields.io/github/actions/workflow/status/floci-io/floci-gcp/release.yml?label=build" alt="Build Status"></a>
  <a href="https://hub.docker.com/r/floci/floci-gcp"><img src="https://img.shields.io/docker/pulls/floci/floci-gcp?label=docker%20pulls" alt="Docker Pulls"></a>
  <a href="https://hub.docker.com/r/floci/floci-gcp"><img src="https://img.shields.io/docker/image-size/floci/floci-gcp/latest?label=image%20size" alt="Docker Image Size"></a>
  <a href="https://opensource.org/licenses/MIT"><img src="https://img.shields.io/badge/license-MIT-green" alt="License: MIT"></a>
  <a href="https://github.com/floci-io/floci-gcp/stargazers"><img src="https://img.shields.io/github/stars/floci-io/floci-gcp?style=flat" alt="GitHub Stars"></a>
</p>

<p align="center">
  <a href="#quick-start">Quick Start</a> ·
  <a href="#features">Features</a> ·
  <a href="#supported-services">Services</a> ·
  <a href="#sdk-integration">SDKs</a> ·
  <a href="#testcontainers">Testcontainers</a> ·
  <a href="#compatibility-testing">Compatibility</a> ·
  <a href="https://floci.io/floci-gcp/">Docs</a>
</p>

---

## What is floci-gcp?

floci-gcp is a free, open-source local GCP emulator for development, testing, and CI.

It gives you GCP-shaped services on your machine without requiring a cloud account, auth token, or paid feature gates. Configure supported GCP SDKs, gcloud CLI commands, Terraform resources, or test suites to use `http://localhost:4588` and keep your existing workflows.

floci-gcp is the GCP member of the [Floci](https://github.com/floci-io) emulator family, named after [floccus](https://en.wikipedia.org/wiki/Cirrocumulus_floccus), the cloud formation that looks like popcorn.

| Emulator | Cloud | Port |
|---|---|:---:|
| [floci](https://github.com/floci-io/floci) | AWS | 4566 |
| [floci-az](https://github.com/floci-io/floci-az) | Azure | 4577 |
| **[floci-gcp](https://github.com/floci-io/floci-gcp)** | **GCP** | **4588** |
| [floci-oci](https://github.com/floci-io/floci-oci) | OCI | 4599 |

## Quick Start

```yaml
# docker-compose.yml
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

Export the GCP emulator environment variables:

```bash
export PUBSUB_EMULATOR_HOST=localhost:4588
export FIRESTORE_EMULATOR_HOST=localhost:4588
export DATASTORE_EMULATOR_HOST=localhost:4588
export STORAGE_EMULATOR_HOST=http://localhost:4588
export SECRET_MANAGER_EMULATOR_HOST=localhost:4588
export FIREBASE_AUTH_EMULATOR_HOST=localhost:4588
export GOOGLE_CLOUD_PROJECT=floci-local
```

All emulated GCP APIs are available at `http://localhost:4588`. Docker-backed Kafka, PostgreSQL, and Kubernetes data planes expose their own generated endpoints. Credentials are not cryptographically validated by default. Floci-issued downscoped GCS tokens are constrained by their Credential Access Boundary (CAB); setting `FLOCI_GCP_SERVICES_IAM_AUTHORIZATION_MODE=enforce` also evaluates supported GCS REST bucket and object operations against stored bucket IAM allow policies using the retained source principal. See the [IAM service guide](docs/services/iam.md) for scope and exclusions.

<details>
<summary>Using Docker directly?</summary>

```bash
docker run -d --name floci-gcp \
  -p 4588:4588 \
  -v /var/run/docker.sock:/var/run/docker.sock \
  floci/floci-gcp:latest
```

</details>

## Features

<details open>
<summary><strong>Local GCP without the cloud account</strong></summary>

Run GCP-compatible services locally without a GCP account, service account key, or paid feature gates.

</details>

<details>
<summary><strong>Single port for everything</strong></summary>

All emulated GCP API endpoints (gRPC and REST) share a single port (`4588`) via HTTP/2 ALPN negotiation. Docker-backed data planes expose separate generated endpoints when required by their native protocols.

</details>

<details>
<summary><strong>Real GCP wire protocols</strong></summary>

floci-gcp speaks real GCP wire protocols: protobuf-over-gRPC for Pub/Sub, Firestore, Datastore, Secret Manager, and Cloud Storage v2; binary HTTP/protobuf for Datastore SDK clients; REST XML and JSON for Cloud Storage; and REST JSON for management APIs such as Cloud Run and Cloud Functions. Supported operations work with standard SDK clients after endpoint configuration.

</details>

<details>
<summary><strong>Fast enough for CI</strong></summary>

The native image starts in milliseconds and keeps idle memory low, making it practical for local development and test pipelines.

</details>

<details>
<summary><strong>Configurable persistence</strong></summary>

Choose from in-memory, persistent, hybrid, and write-ahead log storage depending on the durability profile you need.

</details>

## Why floci-gcp?

GCP's official emulators are fragmented: each service ships its own binary, runs on a different port, and requires separate setup. floci-gcp exposes its supported GCP API surfaces through one shared port.

| Capability | floci-gcp | GCP official emulators |
|---|:---:|:---:|
| Shared port for emulated APIs | ✅ | ❌ |
| gRPC + REST on the same port | ✅ | ❌ |
| No GCP account required | ✅ | ✅ |
| Pub/Sub | ✅ | ✅ |
| Firestore | ✅ | ✅ |
| Datastore | ✅ | ✅ |
| Cloud Bigtable | ✅ | ✅ |
| Cloud Storage (GCS) | ✅ | ⚠️ Limited |
| Secret Manager | ✅ | ❌ |
| Cloud Logging | ✅ | ❌ |
| Cloud KMS | ✅ | ❌ |
| IAM | ✅ | ❌ |
| Managed Kafka | ✅ | ❌ |
| GKE (Kubernetes Engine) | ✅ | ❌ |
| Cloud Run | ✅ | ❌ |
| Cloud Functions | ✅ | ❌ |
| Cloud SQL for PostgreSQL and MySQL | ✅ | ❌ |
| Cloud Tasks | ✅ | ❌ |
| Cloud Scheduler | ✅ | ❌ |
| Cloud Monitoring | ✅ | ❌ |
| Service Usage | ✅ | ❌ |
| Identity Platform / Firebase Auth | ✅ | ❌ |
| BigQuery | ✅ | ❌ |
| Eventarc | ✅ | ❌ |
| IAM Service Account Credentials | ✅ | ❌ |
| Security Token Service (STS) | ✅ | ❌ |
| Native binary | ✅ | ❌ |

## Architecture Overview

```mermaid
flowchart LR
    Client["GCP SDK / gcloud / application client"]

    subgraph FlociGCP ["floci-gcp, port 4588"]
        Router["HTTP/2 Router\nALPN negotiation"]

        subgraph GRPC ["gRPC services"]
            A["Pub/Sub\nFirestore\nDatastore\nCloud Storage v2\nSecret Manager\nCloud Logging\nCloud KMS\nCloud Tasks\nCloud Scheduler\nCloud Monitoring\nCloud Bigtable\nIAM policy mixins"]
        end

        subgraph REST ["HTTP API services"]
            B["Cloud Storage\nPub/Sub\nSecret Manager\nCloud Logging\nCloud KMS\nCloud Tasks\nCloud Scheduler\nCloud Monitoring\nIAM and IAM Credentials\nSTS\nDatastore\nManaged Kafka\nCloud Run and Functions\nCloud SQL\nGKE\nBigQuery\nEventarc\nService Usage and Resource Manager\nFirebase Auth"]
        end

        subgraph DockerControl ["Docker-backed control planes"]
            C["Managed Kafka\nCloud SQL\nCloud Run\nGKE"]
        end

        Router --> GRPC
        Router --> REST
        REST --> DockerControl
        GRPC & REST & DockerControl --> Store[("StorageBackend\nmemory · hybrid · persistent · wal")]
    end

    DockerEngine["Docker Engine"]
    Sidecars["Redpanda\nPostgreSQL\nCloud Run containers\nk3s"]
    Client -->|"HTTP/2 :4588\nGCP wire protocols"| Router
    DockerControl -->|"Docker API"| DockerEngine
    DockerEngine --> Sidecars
    Client -->|"Kafka, PostgreSQL,\nand Kubernetes endpoints"| Sidecars
    Router -->|"Cloud Run invocation proxy"| Sidecars
```

## Supported Services

floci-gcp emulates GCP services across storage, messaging, identity, and managed infrastructure.

| Category | Services |
|---|---|
| Object and document storage | Cloud Storage (GCS), Firestore, Datastore |
| Messaging and events | Pub/Sub, Managed Kafka, Eventarc |
| Security and identity | Secret Manager, Cloud KMS, IAM, IAM Service Account Credentials, Security Token Service (STS), Firebase Auth (Identity Platform) |
| Container orchestration | GKE (Kubernetes Engine) |
| Virtual machine control plane | Compute Engine, VPC networking, private services access, global external application load-balancer configuration |
| Serverless control planes | Cloud Run, Cloud Functions |
| Task scheduling | Cloud Tasks, Cloud Scheduler |
| Databases | Cloud SQL for PostgreSQL and MySQL, Cloud Bigtable |
| Analytics | BigQuery |
| Observability | Cloud Logging, Cloud Monitoring |
| DNS | Cloud DNS managed zones, record sets and changes |
| File transfer | Cloud FTP servers and users (control plane only) |
| Artifact management | Artifact Registry Docker repositories, with `docker push` and `docker pull` |
| API management | Service Usage, Cloud Resource Manager v1 projects (create/get/list/update/delete, IAM policy mixins), Cloud Billing project billing info, Cloud Billing budgets |

<details>
<summary>Detailed service notes</summary>

| Service | Protocol | Notable features |
|---|---|---|
| **[Compute Engine](docs/services/compute.md)** | REST JSON | Scoped operations, synthetic catalogs, VPC/subnets/firewalls/addresses, network peering, routes, Cloud Routers and Cloud NAT, VM and disk lifecycle, resource policies (instance and snapshot schedules), images/snapshots, NEGs and global HTTP load-balancer configuration; no guest execution or traffic forwarding |
| **Cloud Storage (GCS)** | gRPC v2 + REST XML + REST JSON | Buckets, objects, streaming and resumable upload, ranged download, compose, rewrite, move, soft delete and restore, ACLs, bucket IAM with opt-in allow-policy enforcement, HMAC keys, conditional requests, versioning, lifecycle, CORS, decompressive transcoding, pre-signed URLs (V4), batch API, Pub/Sub object notifications, customer-supplied encryption keys (CSEK) |
| **Pub/Sub** | gRPC + REST JSON | Topics, subscriptions, publish, pull, streaming pull, push delivery, snapshots, seek, field masks on update, subscription filters (attribute filter language), Avro schemas with revisions, message validation and topic schema settings |
| **Firestore** | gRPC | Documents, collections, structured queries with filters, ordering, and cursors, field transforms, aggregation (COUNT, SUM, AVG), transactions, batch writes, real-time listeners (`listen` stream) |
| **Datastore** | gRPC + HTTP/protobuf | Entity operations, structured and GQL queries, and aggregation (COUNT, SUM, AVG) over both transports; transaction RPCs with limited semantics |
| **Secret Manager** | gRPC + REST JSON | Secrets, versioning, access, `versions/latest` alias, disable/enable/destroy, IAM bindings |
| **Cloud Logging** | gRPC + REST JSON | Structured log ingestion (`WriteLogEntries`), read-back (`ListLogEntries`) with a practical filter subset (logName, severity, resource.type, timestamp, labels), `ListLogs`, `DeleteLog`; text/JSON payloads; sink configuration CRUD for project, organization, folder, and billing-account parents; filtered GCS JSON export with writer IAM checks |
| **Cloud KMS** | gRPC + REST JSON | Key rings, crypto keys, key versions, symmetric encrypt/decrypt (AES-256-GCM), asymmetric sign (EC P-256 and P-384, RSA PKCS1) and decrypt (RSA-OAEP), HMAC `MacSign`/`MacVerify`, `GetPublicKey`, `GenerateRandomBytes`, import jobs and key import, CRC32C integrity fields |
| **IAM** | REST JSON | Service accounts, RSA-2048 key pairs (JSON key file format), policy bindings, `SignBlob` (V4 signed URLs), project and organization custom roles, Workload Identity Pools and OIDC/AWS providers |
| **IAM Service Account Credentials** | REST JSON | `generateAccessToken` (`iamcredentials.googleapis.com` v1) for service-account impersonation with scopes and lifetime, where tokens are opaque emulator stubs; RSA-signed `generateIdToken`, `signBlob` and `signJwt` |
| **Security Token Service (STS)** | REST JSON | OAuth 2.0 token exchange at `/v1/token`, including downscoped tokens with GCS Credential Access Boundaries |
| **Managed Kafka** | REST JSON | Clusters, topics, consumer groups, schema registries; Redpanda-backed or mock mode |
| **GKE (Kubernetes Engine)** | REST JSON | Clusters, node pools, and operations (`container.googleapis.com` v1); real k3s clusters via Docker (`rancher/k3s`), with a k3s node per node pool node when `FLOCI_GCP_SERVICES_GKE_NODE_AGENTS=true`, or mock mode. `remove_default_node_pool` + standalone `google_container_node_pool` (Terraform/OpenTofu) works end to end. Reached by SDKs/gcloud/Terraform through host-based routing (`container.*`) or the `/container/v1` path prefix |
| **[Cloud Run](docs/services/cloud-run.md)** | REST JSON | Services and revisions, Jobs with executions and tasks, Worker Pools with revisions, Instances with `:start`/`:stop`; IAM policies, long-running operations; Docker-backed invocation, job runs, worker replicas and instances on by default (set `FLOCI_GCP_SERVICES_CLOUDRUN_MOCK=true` for control plane only) |
| **Eventarc** | REST JSON | Trigger CRUD (`eventarc.googleapis.com` v1); delivers CloudEvents from Pub/Sub publishes and GCS object events to Cloud Run and HTTP endpoint destinations |
| **[Cloud FTP](docs/services/cloud-ftp.md)** | REST JSON | SFTP servers and users (`ftp.googleapis.com` v1): masked updates, `:start`/`:stop`, long-running operations; backs Terraform `google_storage_ftp_server` and `google_storage_ftp_user`; control plane only, no SFTP endpoint |
| **[Artifact Registry](docs/services/artifact-registry.md)** | REST JSON, Docker Registry API | Docker repositories (`artifactregistry.googleapis.com` v1): masked updates, name filter, IAM policies, long-running operations; backs Terraform `google_artifact_registry_repository`; `docker push` and `docker pull`, immutable tags and image lists |
| **Cloud Functions** | REST JSON | Functions (including masked updates), IAM policies, source upload URL generation, long-running operations; control plane only, no runtime invocation |
| **Cloud SQL for PostgreSQL and MySQL** | REST JSON | Instance, database, and user lifecycle (PostgreSQL 15 to 18, MySQL 8.0 and 8.4); long-running operations; Docker-backed data plane by default, with mock mode for control-plane-only use |
| **Cloud Tasks** | gRPC + REST JSON | Queues (rate limits, retry config, logging config, HTTP target and App Engine routing override, masked updates, pause/resume/purge), tasks (HTTP and App Engine targets, schedule time), `RunTask`; control plane only, tasks are tracked but not dispatched |
| **Cloud Scheduler** | gRPC + REST JSON | Cron jobs with Pub/Sub, HTTP, and App Engine targets; `Pause`/`Resume`/`RunJob`; unix-cron + time zones; background tick fires due jobs (Pub/Sub publishes into the local backend) |
| **Cloud Monitoring** | gRPC + REST JSON | Metric descriptors (create/get/list/delete), monitored resource descriptors, time series write (`CreateTimeSeries` with GCP validation rules) and read (`ListTimeSeries` with alignment/reduction subset and pagination) |
| **Service Usage** | REST JSON | Enable/disable/list a project's services (`serviceusage.googleapis.com` v1) with done LROs; accept-and-succeed state store for Terraform `google_project_service`, Pulumi, and `gcloud services` |
| **Resource Manager** | REST JSON | Cloud Resource Manager v1 projects: create (done LRO), get by ID or number, filtered list, update, delete/undelete, `getAncestry`, project IAM policy mixins, project organization policies (stored, not enforced); projects are registered on first use, or only when created with `FLOCI_GCP_PROJECTS_STRICT=true` |
| **Cloud Billing** | REST JSON | Project billing info get/update and billing-account `testIamPermissions` stub for Terraform `google_project` |
| **Cloud Billing Budgets** | REST JSON | Budget create, get, list, update and delete under a billing account; no spend tracking or threshold notifications |
| **[Service Networking](docs/services/service-networking.md)** | REST JSON | Private services access: connections with reserved ranges and their VPC peering, for Terraform `google_service_networking_connection`; no traffic forwarding |
| **Cloud DNS** | REST JSON | Managed zones (by name or numeric ID), resource record sets, atomic changes and the per-record `rrsets` API; records are stored, not served over DNS |
| **Firebase Auth (Identity Platform)** | REST JSON | Identity Toolkit v1 wire-compatible with the official Auth emulator: email/password, anonymous and custom-token sign-in, unsigned emulator JWTs `firebase-admin` verifies, token refresh + revocation, admin user CRUD/list/import via `FIREBASE_AUTH_EMULATOR_HOST` |
| **[Cloud Bigtable](docs/services/bigtable.md)** | gRPC | Table admin (create/get/list/update/delete, column families with GC rules, `DropRowRange`, consistency tokens) and data API (`MutateRow(s)`, `ReadRows` with all row filters and reverse scans, `CheckAndMutateRow`, `ReadModifyWriteRow`, `SampleRowKeys`), authorized views, table and view IAM policies with opt-in enforcement; GC rules applied on write and by a background sweep; tables and rows can persist across restarts |
| **BigQuery** | REST JSON | Datasets and tables CRUD with schema normalization, schema-validated `tabledata.insertAll`/`tabledata.list`, query jobs (`jobs.query`, `jobs.insert`, `getQueryResults`) running GoogleSQL (joins, aggregation, window functions, CTEs, `UNNEST`, parameters, dry runs) on a DuckDB sidecar |

</details>

## Real Docker Integration

floci-gcp uses real Docker containers when in-process emulation would reduce fidelity: stateful databases, connection-heavy protocols, and image-based runtimes. These services spawn sidecar containers via the host Docker daemon. Each is gated by a per-service `mock` flag: set it to `true` to keep the service metadata-only without Docker.

| Service | Default image | What is real | Mock flag |
|---|---|---|---|
| Managed Kafka | `redpandadata/redpanda:v26.3.1`, `apache/kafka:4.3.1` (Connect) | Kafka-compatible broker via Redpanda; a Kafka Connect worker per Connect cluster | `FLOCI_GCP_SERVICES_KAFKA_MOCK` |
| Cloud SQL for PostgreSQL and MySQL | `postgres:15.18-alpine` (15-18), `mysql:8.0.46` / `mysql:8.4.11` | PostgreSQL or MySQL engine, JDBC-compatible access | `FLOCI_GCP_SERVICES_CLOUDSQL_MOCK` |
| Cloud Run | User-specified container image | Service and instance request serving, job tasks run to completion, worker pool replicas | `FLOCI_GCP_SERVICES_CLOUDRUN_MOCK` |
| GKE (Kubernetes Engine) | `rancher/k3s:v1.37.2-k3s1` | Real k3s Kubernetes clusters reachable via kubectl | `FLOCI_GCP_SERVICES_GKE_MOCK` |
| BigQuery | `floci/floci-duck:1.2.0` | GoogleSQL queries executed on a DuckDB engine | `FLOCI_GCP_SERVICES_BIGQUERY_MOCK` |
| Artifact Registry | `registry:2` | `docker push` and `docker pull` of Docker images | `FLOCI_GCP_SERVICES_ARTIFACTREGISTRY_MOCK` |

Docker-backed services require the Docker socket:

```bash
docker run -d --name floci-gcp \
  -p 4588:4588 \
  -v /var/run/docker.sock:/var/run/docker.sock \
  floci/floci-gcp:latest
```

### Overriding default images

| Variable | Default |
|---|---|
| `FLOCI_GCP_SERVICES_KAFKA_DEFAULT_IMAGE` | `redpandadata/redpanda:v26.3.1` |
| `FLOCI_GCP_SERVICES_KAFKA_CONNECT_IMAGE` | `apache/kafka:4.3.1` |
| `FLOCI_GCP_SERVICES_CLOUDSQL_POSTGRES15_IMAGE` | `postgres:15.18-alpine` |
| `FLOCI_GCP_SERVICES_CLOUDSQL_POSTGRES16_IMAGE` | `postgres:16.14-alpine` |
| `FLOCI_GCP_SERVICES_CLOUDSQL_POSTGRES17_IMAGE` | `postgres:17.10-alpine` |
| `FLOCI_GCP_SERVICES_CLOUDSQL_POSTGRES18_IMAGE` | `postgres:18.4-alpine` |
| `FLOCI_GCP_SERVICES_CLOUDSQL_MYSQL80_IMAGE` | `mysql:8.0.46` |
| `FLOCI_GCP_SERVICES_CLOUDSQL_MYSQL84_IMAGE` | `mysql:8.4.11` |
| `FLOCI_GCP_SERVICES_GKE_DEFAULT_IMAGE` | `rancher/k3s:v1.37.2-k3s1` |
| `FLOCI_GCP_SERVICES_BIGQUERY_DUCK_DEFAULT_IMAGE` | `floci/floci-duck:1.2.0` |
| `FLOCI_GCP_SERVICES_ARTIFACTREGISTRY_DEFAULT_IMAGE` | `registry:2` |

## Persistence and Storage Modes

floci-gcp supports flexible storage modes. Configure globally via `FLOCI_GCP_STORAGE_MODE`.

| Mode | Behavior | Best for | Durability |
|:---:|---|---|:---:|
| **`memory`** | **(Default)** Entirely in-RAM. Lost on container stop. | Speed, CI pipelines | ❌ None |
| **`persistent`** | Every write goes directly to disk synchronously. | Durable local dev | ✅ Good |
| **`hybrid`** | In-memory with async flush every 5 seconds. | Balance of speed and safety | ✅ Good |
| **`wal`** | Write-Ahead Log. Every mutation written to disk immediately. | Maximum durability | 💎 Highest |

Use `memory` for fast CI runs. Use `hybrid` when you want state preserved across container restarts.

## Multi-Project Isolation

GCP resource names follow `projects/{project}/...`. floci-gcp uses the project ID as the multi-tenancy boundary: resources in `project-a` are invisible to `project-b`.

The project ID is resolved in this order:
1. URL path segment `projects/{project}/...`
2. `x-goog-request-params` header (`project=...`)
3. `FLOCI_GCP_DEFAULT_PROJECT_ID` fallback (default: `floci-local`)

```bash
# Two projects, full isolation
export PUBSUB_EMULATOR_HOST=localhost:4588

gcloud pubsub topics create my-topic --project=project-a
gcloud pubsub topics create my-topic --project=project-b

# Each project has its own independent topic
```

## SDK Integration

Point your existing GCP SDK at `http://localhost:4588`.

<details>
<summary><strong>Java (GCP SDK)</strong></summary>

```java
// Pub/Sub
ManagedChannel channel = ManagedChannelBuilder
    .forTarget("localhost:4588")
    .usePlaintext()
    .build();

TransportChannelProvider channelProvider =
    FixedTransportChannelProvider.create(GrpcTransportChannel.create(channel));
CredentialsProvider credentialsProvider = NoCredentialsProvider.create();

TopicAdminClient topicClient = TopicAdminClient.create(
    TopicAdminSettings.newBuilder()
        .setTransportChannelProvider(channelProvider)
        .setCredentialsProvider(credentialsProvider)
        .build());

topicClient.createTopic(TopicName.of("floci-local", "my-topic"));
```

```java
// Cloud Storage
Storage storage = StorageOptions.newBuilder()
    .setHost("http://localhost:4588")
    .setProjectId("floci-local")
    .setCredentials(NoCredentials.getInstance())
    .build()
    .getService();

storage.create(BucketInfo.of("my-bucket"));
storage.create(BlobInfo.newBuilder("my-bucket", "hello.txt").build(),
    "hello from floci-gcp".getBytes());

// Use the Cloud Storage v2 gRPC transport instead.
Storage grpcStorage = StorageOptions.grpc()
    .setHost("http://localhost:4588")
    .setProjectId("floci-local")
    .setCredentials(NoCredentials.getInstance())
    .build()
    .getService();
```

```java
// Firestore
FirestoreOptions options = FirestoreOptions.newBuilder()
    .setHost("localhost:4588")
    .setProjectId("floci-local")
    .setCredentials(NoCredentials.getInstance())
    .build();

Firestore db = options.getService();
db.collection("users").add(Map.of("name", "Alice", "age", 30)).get();
```

</details>

<details>
<summary><strong>Python (google-cloud)</strong></summary>

```python
import os
os.environ["PUBSUB_EMULATOR_HOST"] = "localhost:4588"

from google.cloud import pubsub_v1

publisher = pubsub_v1.PublisherClient()
topic_path = publisher.topic_path("floci-local", "my-topic")
publisher.create_topic(request={"name": topic_path})
future = publisher.publish(topic_path, b"hello from floci-gcp")
future.result()
```

```python
import os
os.environ["STORAGE_EMULATOR_HOST"] = "http://localhost:4588"

from google.cloud import storage

client = storage.Client(project="floci-local")
bucket = client.bucket("my-bucket")
client.create_bucket(bucket)

blob = bucket.blob("hello.txt")
blob.upload_from_string("hello from floci-gcp")
print(blob.download_as_text())
```

```python
import os
os.environ["FIRESTORE_EMULATOR_HOST"] = "localhost:4588"

from google.cloud import firestore

db = firestore.Client(project="floci-local")
db.collection("users").add({"name": "Alice", "age": 30})
docs = db.collection("users").where("name", "==", "Alice").stream()
for doc in docs:
    print(doc.to_dict())
```

</details>

<details>
<summary><strong>Node.js</strong></summary>

```javascript
import { PubSub } from "@google-cloud/pubsub";

process.env.PUBSUB_EMULATOR_HOST = "localhost:4588";

const pubsub = new PubSub({ projectId: "floci-local" });
await pubsub.createTopic("my-topic");
const [subscription] = await pubsub.topic("my-topic").createSubscription("my-sub");
```

```javascript
import { Storage } from "@google-cloud/storage";

const storage = new Storage({
  apiEndpoint: "http://localhost:4588",
  projectId: "floci-local",
});

await storage.createBucket("my-bucket");
await storage.bucket("my-bucket").file("hello.txt").save("hello from floci-gcp");
```

</details>

<details>
<summary><strong>Go</strong></summary>

```go
package main

import (
    "context"
    "fmt"
    "log"

    "cloud.google.com/go/pubsub"
    "google.golang.org/api/option"
    "google.golang.org/grpc"
    "google.golang.org/grpc/credentials/insecure"
)

func main() {
    ctx := context.Background()

    conn, err := grpc.Dial("localhost:4588", grpc.WithTransportCredentials(insecure.NewCredentials()))
    if err != nil {
        log.Fatal(err)
    }

    client, err := pubsub.NewClient(ctx, "floci-local",
        option.WithGRPCConn(conn))
    if err != nil {
        log.Fatal(err)
    }
    defer client.Close()

    topic, err := client.CreateTopic(ctx, "my-topic")
    if err != nil {
        log.Fatal(err)
    }

    fmt.Println("Created topic:", topic.ID())
}
```

</details>

<details>
<summary><strong>Bash (gcloud CLI)</strong></summary>

```bash
export PUBSUB_EMULATOR_HOST=localhost:4588
gcloud config set project floci-local

# Pub/Sub
gcloud pubsub topics create my-topic
gcloud pubsub subscriptions create my-sub --topic=my-topic
gcloud pubsub topics publish my-topic --message="hello from floci-gcp"
gcloud pubsub subscriptions pull my-sub --auto-ack

# Cloud Storage
export STORAGE_EMULATOR_HOST=http://localhost:4588
gcloud storage buckets create gs://my-bucket
echo "hello" | gcloud storage cp - gs://my-bucket/hello.txt
gcloud storage ls gs://my-bucket

# Secret Manager
export SECRET_MANAGER_EMULATOR_HOST=localhost:4588
gcloud secrets create my-secret --replication-policy=automatic
echo -n "my-value" | gcloud secrets versions add my-secret --data-file=-
gcloud secrets versions access latest --secret=my-secret
```

</details>

## Testcontainers

Use `GenericContainer` to start an isolated floci-gcp instance directly from your tests. This avoids shared state, manual daemon setup, and port conflicts.

The emulator also ships helper endpoints for test harnesses under `/_floci`, the prefix every Floci emulator shares: `GET /_floci/health` (readiness), `GET /_floci/info` (build and service info), `POST /_floci/state/reset` (wipe all emulator state between tests without a restart), and `GET /_floci/ca.pem` (the TLS trust anchor). `GET /health` keeps working. The older `/_floci-gcp/*` paths are deprecated: they still answer, log a deprecation warning naming the `/_floci` replacement, and will be removed in a future release. See [Control Plane Endpoints](https://floci.io/floci-gcp/configuration/control-plane/).

<details>
<summary><strong>Java</strong></summary>

```java
@Testcontainers
class PubSubIntegrationTest {

    @Container
    static GenericContainer<?> flociGcp = new GenericContainer<>("floci/floci-gcp:latest")
        .withExposedPorts(4588)
        .waitingFor(Wait.forHttp("/health").forPort(4588));

    static TopicAdminClient topicClient;

    @BeforeAll
    static void setup() throws Exception {
        String host = flociGcp.getHost();
        int port = flociGcp.getMappedPort(4588);

        ManagedChannel channel = ManagedChannelBuilder
            .forAddress(host, port)
            .usePlaintext()
            .build();

        topicClient = TopicAdminClient.create(
            TopicAdminSettings.newBuilder()
                .setTransportChannelProvider(
                    FixedTransportChannelProvider.create(GrpcTransportChannel.create(channel)))
                .setCredentialsProvider(NoCredentialsProvider.create())
                .build());
    }

    @Test
    void shouldCreateTopic() {
        topicClient.createTopic(TopicName.of("floci-local", "test-topic"));
    }
}
```

</details>

<details>
<summary><strong>Python</strong></summary>

```python
import pytest
from testcontainers.core.container import DockerContainer
from google.cloud import pubsub_v1


@pytest.fixture(scope="session")
def floci_gcp():
    with DockerContainer("floci/floci-gcp:latest").with_exposed_ports(4588) as container:
        container.get_exposed_port(4588)  # wait for startup
        yield container


def test_pubsub(floci_gcp):
    port = floci_gcp.get_exposed_port(4588)
    host = floci_gcp.get_container_host_ip()

    import os
    os.environ["PUBSUB_EMULATOR_HOST"] = f"{host}:{port}"

    publisher = pubsub_v1.PublisherClient()
    topic_path = publisher.topic_path("floci-local", "test-topic")
    publisher.create_topic(request={"name": topic_path})
```

</details>

## Compatibility Testing

The [`compatibility-tests`](./compatibility-tests/) directory validates floci-gcp across SDKs and IaC tools.

| Module | Language / Tool | SDK / Client |
|---|---|---|
| `sdk-test-java` | Java | GCP SDK for Java |
| `sdk-test-node` | Node.js | `@google-cloud/*` |
| `sdk-test-python` | Python | `google-cloud-*` |
| `sdk-test-go` | Go | `cloud.google.com/go/*` |
| `sdk-test-php` | PHP | `google/cloud-*` |
| `sdk-test-gcloud` | gcloud CLI | `gcloud` (bats) |
| `compat-terraform` | Terraform | Google provider |
| `compat-opentofu` | OpenTofu | Google provider |

Run the full suite:

```bash
cd compatibility-tests && just test-java
cd compatibility-tests && just test-go
cd compatibility-tests && just test-terraform
```

## Migrating from gcloud emulators

Google's official emulators run as separate service-specific processes. For the services it supports, floci-gcp exposes the emulated APIs from one binary on a shared port (`4588`) and reuses standard `*_EMULATOR_HOST` variables where GCP clients provide them. Docker-backed native data planes use their generated endpoints.

| gcloud emulator | floci-gcp |
|---|---|
| `gcloud beta emulators pubsub start` → `PUBSUB_EMULATOR_HOST=localhost:8085` | `PUBSUB_EMULATOR_HOST=localhost:4588` |
| `gcloud beta emulators firestore start` → `FIRESTORE_EMULATOR_HOST=localhost:8080` | `FIRESTORE_EMULATOR_HOST=localhost:4588` |
| `gcloud beta emulators datastore start` → `DATASTORE_EMULATOR_HOST=localhost:8081` | `DATASTORE_EMULATOR_HOST=localhost:4588` |
| _(no official emulator)_ | `STORAGE_EMULATOR_HOST=http://localhost:4588` |
| _(no official emulator)_ | `SECRET_MANAGER_EMULATOR_HOST=localhost:4588` |
| Firebase Auth emulator → `FIREBASE_AUTH_EMULATOR_HOST=localhost:9099` | `FIREBASE_AUTH_EMULATOR_HOST=localhost:4588` |

The GCP SDKs skip credential checks automatically when these variables are set, so no code changes are needed. One container replaces the fragmented per-service emulator processes.

## Image Tags

Every tag combines a variant and a channel.

| Channel | Tag |
|---|---|
| Release, floating | `latest` |
| Release, pinned | `x.y.z` |
| Nightly, floating | `nightly` |
| Nightly, dated | `nightly-mmddyyyy` |

Use `latest` for stable releases, a pinned version for reproducible builds, and `nightly` to track `main`.

```yaml
# Recommended
image: floci/floci-gcp:latest

# Pinned release
image: floci/floci-gcp:x.y.z

# Track main
image: floci/floci-gcp:nightly
```

### Release train

Stable releases ship on the **15th and the last day of each month**, cut automatically from `main` at 00:30 US Central time by the Release Cut workflow. Between releases, `floci/floci-gcp:nightly` tracks `main`; scheduled nightly builds normally publish the current tip, and dated `nightly-mmddyyyy` tags let you pin a specific build.

Versions are derived from Conventional Commits by [semantic-release](https://github.com/semantic-release/semantic-release); `CHANGELOG.md` is generated, never hand-edited. Releases are cut from `main` only: there are no maintenance branches.

## Configuration

IAM policies are stored without enforcement by default. For local permission tests,
set `FLOCI_GCP_SERVICES_IAM_AUTHORIZATION_MODE=enforce` and use Floci-issued
service-account tokens. This enforces Resource Manager v1 project metadata/policies,
Cloud Run v2 service and revision REST operations and service policies, Secret
Manager REST and gRPC operations, Pub/Sub REST and gRPC operations, Cloud Scheduler job
REST and gRPC operations, Cloud Logging project and organization sink management over
REST and gRPC, Firebase Auth account and session-cookie REST operations,
IAM service-account, key, credential, and custom-role management,
and supported GCS REST bucket and object operations through one shared evaluator.
Bindings to API-created custom roles grant their stored permissions within the role's
project or organization; custom-role bindings in GCS bucket policies grant nothing.
Project and Cloud Run service policies also use the shared IAM gRPC API.
Resource Manager, Cloud Run, Secret Manager,
Pub/Sub, Cloud Scheduler, Cloud Logging sinks, Firebase Auth, and IAM bypass anonymous/external
credentials, including the `Bearer owner` that Firebase Admin SDKs send;
GCS evaluates them as anonymous so `allUsers` bindings work.
In enforce mode, [Cloud Run](docs/services/cloud-run.md) deployments with Docker-backed secret
environment variables require an authenticated deployer with `iam.serviceAccounts.actAs`.
Cloud Run jobs, worker pools, instances,
invocation and operations, GCS ACLs, GCS gRPC, and all other services remain
unenforced. Read the
[coverage and limitations](docs/services/iam.md#opt-in-enforcement) before treating a
green test as evidence of least privilege.

All settings are overridable via environment variables (`FLOCI_GCP_` prefix).

| Variable | Default | Description |
|---|---|---|
| `FLOCI_GCP_PORT` | `4588` | Shared API port for gRPC and HTTP endpoints |
| `FLOCI_GCP_DEFAULT_PROJECT_ID` | `floci-local` | Default GCP project ID |
| `FLOCI_GCP_BASE_URL` | `http://localhost:4588` | Base URL returned in service responses |
| `FLOCI_GCP_HOSTNAME` | *(unset)* | Hostname to use in returned URLs when running inside Docker Compose |
| `FLOCI_GCP_STORAGE_MODE` | `memory` | Storage mode: `memory` · `persistent` · `hybrid` · `wal` |
| `FLOCI_GCP_STORAGE_PERSISTENT_PATH` | `./data` | Directory for persisted state |
| `FLOCI_GCP_DOCKER_NETWORK` | *(unset)* | Docker network that spawned sidecar containers join (set to your compose network) |
| `FLOCI_GCP_DOCKER_RESOURCE_NAMESPACE` | *(empty)* | Name prefix isolating sidecar containers and volumes when multiple instances share one Docker daemon |
| `FLOCI_GCP_DNS_CONTAINER_FALLBACK_ENABLED` | `true` | Append public DNS resolvers in spawned containers; disable in offline or locked-down networks |

Per-service enable flags (`FLOCI_GCP_SERVICES_<SERVICE>_ENABLED`), mock flags (`*_MOCK`), sidecar images, Docker networking, and DNS suffixes are documented in the full reference.

Full reference: [configuration docs](https://floci.io/floci-gcp/configuration/environment-variables/)

### Multi-container Docker Compose

When your application runs in a different container, set `FLOCI_GCP_HOSTNAME` to the floci-gcp service name so returned URLs resolve correctly from other containers.

```yaml
services:
  floci-gcp:
    image: floci/floci-gcp:latest
    ports:
      - "4588:4588"
    volumes:
      - /var/run/docker.sock:/var/run/docker.sock
    environment:
      FLOCI_GCP_HOSTNAME: floci-gcp
      FLOCI_GCP_BASE_URL: http://floci-gcp:4588
      # Attach spawned sidecars (Cloud Run, Cloud SQL, Kafka, GKE) to this network
      FLOCI_GCP_DOCKER_NETWORK: my_project_default
    networks:
      my_project_default:
        aliases:
          - localhost.floci.io
          - container.localhost.floci.io

  my-app:
    environment:
      PUBSUB_EMULATOR_HOST: floci-gcp:4588
      FIRESTORE_EMULATOR_HOST: floci-gcp:4588
      STORAGE_EMULATOR_HOST: http://floci-gcp:4588
    networks:
      - my_project_default
    depends_on:
      - floci-gcp

networks:
  my_project_default:
    name: my_project_default
```

The network aliases let other containers resolve virtual-hosted URLs (`*.localhost.floci.io`) that the emulator's embedded DNS serves for GCS and Cloud Run.

## Community

Join the Floci community on [Slack](https://floci.io/slack) or [GitHub Discussions](https://github.com/orgs/floci-io/discussions). Feature ideas, compatibility questions, design tradeoffs, and rough proposals are welcome.

## Sponsors

Floci is independent open source, funded by the people and companies who use it.
Sponsorship buys gratitude and nothing else: every emulated service is free for
everyone, forever, and no sponsor gets features, priority, or roadmap influence
that the rest of the Flock does not.

### 🥇 Gold

Large logo with top placement in the emulator READMEs and on floci.io, plus a
mention in release notes.

[IceGuard](https://github.com/iceguard) · [Softmax](https://softmax.com/)

### 🥈 Silver

Logo in the emulator READMEs and on floci.io, plus a mention in release notes.

*Your logo here. [Become a sponsor](https://github.com/sponsors/floci-io).*

### 🥉 Community

Name in the emulator READMEs, a sponsor badge on GitHub, and our sincere thanks.

[AutoScout24](https://www.autoscout24.com) · [Nexxion AI](https://nexxion.ai/) · [Rod Jenkins](https://github.com/scriptmonkey) · [RangeWX](https://rangewx.com) · [Kris Monsen](https://github.com/N35N0M)

Every sponsor, including the Friends of the Flock who support Floci outside these
tiers, is listed in [THANKS.md](https://github.com/floci-io/.github/blob/main/THANKS.md).

**[Sponsor Floci](https://github.com/sponsors/floci-io)**

## Star History

<p align="center">
  <a href="https://www.star-history.com/?repos=floci-io%2Ffloci-gcp&type=date&legend=top-left">
    <picture>
      <source media="(prefers-color-scheme: dark)" srcset="https://api.star-history.com/chart?repos=floci-io/floci-gcp&type=date&theme=dark&legend=top-left" />
      <source media="(prefers-color-scheme: light)" srcset="https://api.star-history.com/chart?repos=floci-io/floci-gcp&type=date&legend=top-left" />
      <img width="600" alt="Star History Chart" src="https://api.star-history.com/chart?repos=floci-io/floci-gcp&type=date&legend=top-left" />
    </picture>
  </a>
</p>

---

## Contributors

<a href="https://github.com/floci-io/floci-gcp/graphs/contributors">
  <img src="https://contrib.rocks/image?repo=floci-io/floci-gcp" />
</a>

---

## License

MIT: use it however you want.
