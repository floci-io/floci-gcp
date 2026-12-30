# GKE (Kubernetes Engine)

floci-gcp emulates the Google Kubernetes Engine control plane (`container.googleapis.com`,
ClusterManager v1) over REST JSON. Cluster lifecycle is backed by real
[k3s](https://k3s.io/) containers (`rancher/k3s`) started through the host Docker daemon:
one server container per cluster, plus one agent container per node pool node when
[node agents](#node-pools) are on, or a lightweight mock mode.

## Configuration

| Variable | Default | Description |
|---|---|---|
| `FLOCI_GCP_SERVICES_GKE_ENABLED` | `true` | Enable/disable GKE |
| `FLOCI_GCP_SERVICES_GKE_MOCK` | `false` | Mock mode: clusters return `RUNNING` immediately without starting a k3s container |
| `FLOCI_GCP_SERVICES_GKE_DEFAULT_IMAGE` | `rancher/k3s:v1.37.2-k3s1` | Image used for real clusters |
| `FLOCI_GCP_SERVICES_GKE_NODE_AGENTS` | `false` | Run every node of a node pool as its own k3s agent container (see [Node Pools](#node-pools)) |
| `FLOCI_GCP_SERVICES_GKE_API_SERVER_BASE_PORT` | `6550` | Start of the host port range for k3s API servers |
| `FLOCI_GCP_SERVICES_GKE_API_SERVER_MAX_PORT` | `6599` | End of the host port range |
| `FLOCI_GCP_SERVICES_GKE_ENDPOINT_MODE` | `host` | How the cluster endpoint is advertised to `kubectl` (`host` for a reachable `host:port`) |
| `FLOCI_GCP_SERVICES_GKE_KEEP_RUNNING_ON_SHUTDOWN` | `false` | Leave spawned k3s containers running after floci-gcp shuts down. With a storage mode other than `memory` they always keep running |
| `FLOCI_GCP_SERVICES_GKE_DOCKER_NETWORK` | _(none)_ | Overrides `FLOCI_GCP_DOCKER_NETWORK` for GKE/k3s sidecars only |

## Routing: how clients reach GKE

On real GCP, `container.googleapis.com` and other APIs share the canonical
`/v1/projects/.../clusters` path and are told apart only by hostname. floci-gcp serves
everything on one port, where that path also belongs to Managed Kafka, so GKE mounts under a
`/container` prefix and a routing filter maps clients onto it two ways:

- **Host mode (SDKs, Terraform/OpenTofu):** point the client endpoint host at `container.*` (e.g.
  `http://container.localhost:4588`). The first DNS label `container` triggers a rewrite of
  `/v1/...` to `/container/v1/...`. `container.localhost` resolves to loopback out of the box on
  most systems (systemd-resolved's synthetic `*.localhost` wildcard on Linux; no `/etc/hosts` edit
  needed on macOS either).
- **Path mode (gcloud / direct):** call the `/container/v1/...` prefix directly, or set a
  custom endpoint base of `<endpoint>/container/v1/`.

### API versions

GKE is served under both `v1` and `v1beta1`, which declare the same HTTP bindings, so either
mode above works with either version (`/v1beta1/...` on a `container.*` host, or
`/container/v1beta1/...`). The `google-beta` Terraform provider and Pulumi gcp (bridged from it)
always call `v1beta1`; point them at the same host mode endpoint
(`container_custom_endpoint = "http://container.localhost:4588/"`).

- Both versions share the same handlers and the same store: a cluster created on one is visible
  on the other.
- Fields that only `v1beta1` defines (for example `workloadAltsConfig`, `protectConfig`,
  `nodeConfig.hostMaintenancePolicy`) are accepted and ignored, like any field the emulator does
  not model. Set to a non-default value, they are named in a DEBUG log line.
- `selfLink` always uses `/container/v1/`.
- The v1beta1-only `ListLocations` method returns `501 UNIMPLEMENTED`.
- Any other API version (`/v2/...` on a `container.*` host, or `/container/v2/...`) returns a
  JSON `404 NOT_FOUND` naming the path.

!!! warning "Terraform/OpenTofu must use host mode, not path mode"
    The `hashicorp/google` provider's GKE client resolves its base URL through a
    `RemoveBasePathVersion` helper that strips the *last path segment* of any custom endpoint,
    on the assumption it is a stray API version suffix (`.../v1/`). Given a path-prefixed
    endpoint like `<endpoint>/container/`, it incorrectly strips `container` too, so
    `container_custom_endpoint = "<endpoint>/container/"` silently resolves to bare `<endpoint>/`
    and every GKE call 404s or is routed to whatever other service happens to own that raw
    `/v1/projects/.../locations/.../clusters` path (Managed Kafka, in this codebase). Set
    `container_custom_endpoint = "http://container.localhost:4588/"` (host mode) instead. Not yet
    wired into `compatibility-tests/compat-terraform`'s CI suite — that suite's floci-gcp
    container is reached as `floci-gcp:4588` on the shared Docker network, so a `container.*`
    host override needs a network alias (or `/etc/hosts` entry) for `container.floci-gcp` in
    `compatibility.yml`, not just the `*.localhost` wildcard resolution local dev gets for free.
    Verified manually against `./mvnw quarkus:dev` instead; see the PR description for the exact
    commands.

!!! note "SDK transport"
    The Cloud Client libraries default to gRPC, which the REST-only emulator does not serve
    for GKE. Build the client with the HttpJson transport
    (`ClusterManagerSettings.newHttpJsonBuilder()`) and a `container.*` endpoint host.

## Quick Start

=== "REST API"

    ```bash
    # Create a cluster (path mode)
    curl -X POST \
      "http://localhost:4588/container/v1/projects/floci-local/locations/us-central1/clusters" \
      -H "Content-Type: application/json" \
      -d '{"cluster":{"name":"my-cluster"}}'

    # Get / list clusters
    curl "http://localhost:4588/container/v1/projects/floci-local/locations/us-central1/clusters/my-cluster"
    curl "http://localhost:4588/container/v1/projects/floci-local/locations/us-central1/clusters"

    # Delete a cluster
    curl -X DELETE \
      "http://localhost:4588/container/v1/projects/floci-local/locations/us-central1/clusters/my-cluster"
    ```

=== "gcloud"

    ```bash
    export CLOUDSDK_API_ENDPOINT_OVERRIDES_CONTAINER="http://localhost:4588/container/"
    # gcloud preflights an API-enablement check; point serviceusage at the emulator and
    # disable the enable-API prompt (floci-gcp ignores auth).
    export CLOUDSDK_API_ENDPOINT_OVERRIDES_SERVICEUSAGE="http://localhost:4588/"
    export CLOUDSDK_CORE_SHOULD_PROMPT_TO_ENABLE_API=false

    gcloud container clusters create my-cluster --region=us-central1 --async
    gcloud container clusters list --region=us-central1
    ```

## kubectl Access

Real (non-mock) clusters run an actual k3s API server, so the native
`gcloud container clusters get-credentials` + `kubectl` flow works end to end:

```bash
gcloud container clusters get-credentials my-cluster --region=us-central1
kubectl get nodes
```

`kubectl get nodes` lists the k3s server, plus one node per node pool node when
[node agents](#node-pools) are on.

`get-credentials` writes a kubeconfig that authenticates with the GCP access token produced by
the `gke-gcloud-auth-plugin`. k3s forwards any bearer token it does not recognise to floci-gcp's
token-authentication webhook. Because floci-gcp does not validate credentials, the webhook accepts any
non-empty token and maps it to `cluster-admin`. The cluster endpoint is advertised as a reachable
`host:port` (`FLOCI_GCP_SERVICES_GKE_ENDPOINT_MODE=host`, the default) so the kubeconfig server URL
resolves correctly.

This flow requires a real cluster: it does not apply in mock mode, where no API server is started.

### GKE custom resources

Real clusters come with the CustomResourceDefinitions that GKE installs for Ingress and Private
Service Connect, so manifests and Helm charts that use them apply unchanged:

| Kind | API versions | Short name |
|---|---|---|
| `BackendConfig` | `cloud.google.com/v1`, `cloud.google.com/v1beta1` | `bc` |
| `FrontendConfig` | `networking.gke.io/v1beta1` | |
| `ServiceAttachment` | `networking.gke.io/v1`, `networking.gke.io/v1beta1` (deprecated) | |

The schemas are those of the GKE Ingress controller
([kubernetes/ingress-gce](https://github.com/kubernetes/ingress-gce)), so the API server refuses
unknown fields and wrong types as GKE does. No controller acts on these objects: a
`BackendConfig` does not change a load balancer and a `ServiceAttachment` publishes nothing. The
CRDs are installed when a cluster is created, so clusters created by an earlier floci-gcp version
do not have them.

## Workload Identity Federation for GKE

Pods of a real cluster created with a workload identity pool get Google credentials from the
[GKE metadata server](https://docs.cloud.google.com/kubernetes-engine/docs/concepts/workload-identity#metadata_server),
so the Google client libraries, `gcloud` and `curl` work in a pod without a credential file:

```bash
curl -X POST "http://localhost:4588/container/v1/projects/floci-local/locations/us-central1/clusters" \
  -H "Content-Type: application/json" \
  -d '{"cluster":{"name":"my-cluster","workloadIdentityConfig":{"workloadPool":"floci-local.svc.id.goog"}}}'

kubectl run demo --image=curlimages/curl --restart=Never --command -- sleep 600
kubectl exec demo -- curl -s -H 'Metadata-Flavor: Google' \
  http://metadata.google.internal/computeMetadata/v1/instance/service-accounts/default/token
```

`metadata.google.internal` and `169.254.169.254` lead to floci-gcp's
[metadata server](compute.md#metadata-server), which answers for the pod's Kubernetes service account:

| Path | Value |
|---|---|
| `instance/service-accounts/default/token` | A federated token for the Kubernetes service account. With the annotation `iam.gke.io/gcp-service-account`, a token of that IAM service account |
| `instance/service-accounts/default/email` | The annotated IAM service account, or else the pool (`PROJECT_ID.svc.id.goog`). With the annotation `iam.gke.io/return-principal-id-as-email: "true"`, the `principal://` identifier |
| `instance/service-accounts/default/identity?audience=AUD` | An ID token of the annotated IAM service account, which must exist in floci-gcp. Without the annotation, 404. `format=full` and `licenses` add no claims, see below |
| `instance/service-accounts/default/{aliases,scopes}` | `default`, and the `cloud-platform` scope |
| `instance/attributes/{cluster-name,cluster-location,cluster-uid}` | The cluster |
| `instance/{hostname,id,zone}` | The node, in the first zone of the cluster's `locations` |
| `project/{project-id,numeric-project-id}` | The cluster's project |

Other paths get 404, as on GKE. With [IAM enforcement](iam.md#opt-in-enforcement) on:

- The annotated IAM service account is impersonated only when the Kubernetes service account holds
  `iam.serviceAccounts.getAccessToken` on it, usually through `roles/iam.workloadIdentityUser`.
  Otherwise the token request gets 403.
- Allow policies can name the Kubernetes service account by
  `serviceAccount:PROJECT_ID.svc.id.goog[NAMESPACE/KSA]` and by the `principal://` and
  `principalSet://` identifiers GKE documents: `subject/ns/NAMESPACE/sa/KSA`,
  `kubernetes.serviceaccount.uid/UID`, `namespace/NAMESPACE` and `kubernetes.cluster/URL`.

ID tokens have no `google.compute_engine` claims, whatever the `format`. GKE documents that with IAM
service account impersonation they
["always use the standard format"](https://docs.cloud.google.com/kubernetes-engine/security/about-agent-identity#limitations);
only Agent Identity, which floci-gcp does not emulate, has a full format.

Each k3s node hides the addresses of its pods from floci-gcp, so floci-gcp reads the pod that opened
a connection from that node's connection tracking table. A pod therefore cannot ask for the token of
another one. The pod is looked up once per connection and its service account for every request, so a
changed annotation counts from the next request on.

Limits:

- floci-gcp must see the node's own address: it has to run in Docker on the same network as the
  clusters, or directly on a Linux host. Behind Docker Desktop's proxy, requests get 404.
- The pool is read when the cluster is created. Clusters that get one by an update have no metadata
  server, and `workloadMetadataConfig.mode` of the node pools is not read.
- The redirect is set once per node, when the node starts (on the server, when the cluster becomes
  ready). If floci-gcp then gets another address, or the k3s server container is restarted, create the
  cluster again.
- Pods on the host network (`hostNetwork: true`) are not served. On GKE they reach the Compute
  metadata server and get the node's service account.
- The metadata name is added to the cluster's DNS through k3s's `coredns-custom` ConfigMap. A
  manifest that replaces this ConfigMap has to keep the entry.
- A strict egress `NetworkPolicy` has to allow floci-gcp's address and port instead of
  `169.254.169.252:988`.
- `FLOCI_GCP_SERVICES_COMPUTE_METADATA_SERVER_ENABLED=false` or a disabled Compute service turns this
  metadata server off too.

## Mock Mode

Set `FLOCI_GCP_SERVICES_GKE_MOCK=true` to create clusters in memory that report `RUNNING`
immediately without starting a k3s container. Useful for CI and for tools that provision a
cluster but never connect to its API server.

## Node Pools

Node pools are modeled as real, independent resources (not a static field on the cluster):
`CreateCluster` provisions a `default-pool` node pool from the request's top-level
`initialNodeCount`/`nodeConfig` (or from an explicit `nodePools[]` list), and it can be deleted
and replaced with separately-managed pools — the standard
`remove_default_node_pool = true` + standalone `google_container_node_pool` pattern used by
Terraform, OpenTofu, and Pulumi all work end to end.

In real (non-mock) mode a cluster is by default a single k3s container, so it has one node whatever
its node pools ask for. Set `FLOCI_GCP_SERVICES_GKE_NODE_AGENTS=true` to run every node of a node
pool as a k3s **agent container** joined to the cluster's server. A required `podAntiAffinity` on
`kubernetes.io/hostname`, for example, then spreads pods across nodes as on GKE. The server is a
node too, and runs pods.

With node agents on:

- A pool's `initialNodeCount` (default 3) is its number of nodes, whatever the cluster's location:
  unlike GKE, a regional cluster does not multiply it by zones. `SetNodePoolSize` adds or removes
  nodes.
- Nodes are reconciled after every change and every 30 seconds, so one that fails to start or stops
  is replaced. The cluster and pool report `RUNNING`, and their operations `DONE`, without waiting
  for the nodes, which join some seconds later.
- Nodes are named `gke-<cluster>-<pool>-<index>`, cut to 63 characters with a hash suffix. They have
  the [`cloud.google.com/gke-nodepool` label](https://docs.cloud.google.com/kubernetes-engine/docs/how-to/node-pools#deploy)
  that workloads select a pool by, and the pool's `nodeConfig.labels` and `nodeConfig.taints`.
- Agents run the server's image, so a cluster kept across an upgrade of floci-gcp stays on one
  Kubernetes release.
- Each node is a privileged container that runs a kubelet, so size pools to the Docker host. If
  nodes fail with `too many open files`, raise the inotify limits
  [as kind documents](https://kind.sigs.k8s.io/docs/user/known-issues/#pod-errors-due-to-too-many-open-files).

Turning the setting off again removes the agents and their nodes from clusters that are still
running.

Deleting a cluster, or resetting floci-gcp's state, removes its containers. Stopping floci-gcp
removes them with `memory` storage, unless `FLOCI_GCP_SERVICES_GKE_KEEP_RUNNING_ON_SHUTDOWN=true`.
With the other storage modes they keep running, as the clusters are still there after a restart.

`config`, `autoscaling`, `management`, `upgradeSettings` and `placementPolicy` are stored
verbatim from the create/update request and echoed back unchanged on every read — floci-gcp does
not enforce autoscaling/repair/upgrade behavior, so there is nothing to act on semantically.
This keeps every field a real client sends round-tripping consistently for Terraform's
plan/refresh diff, without hand-modeling the full `NodeConfig` proto surface.

!!! warning "`node_count` drifts on every `terraform plan` unless you set `ignore_node_count_changes`"
    Real GKE's Terraform provider computes the live `node_count` value by querying **Compute
    Engine Instance Group Manager** target sizes for the node pool's `instanceGroupUrls` — not
    from any field the NodePool API itself returns. floci-gcp does not emulate Compute Engine, so
    `instanceGroupUrls` is always empty and the provider reads `node_count` back as `0`, which it
    then wants to "correct" on every plan. Set `ignore_node_count_changes = true` on
    `google_container_node_pool` resources to skip that IGM-based read entirely and use
    `initial_node_count` as the source of truth instead (the provider's own documented escape
    hatch for exactly this situation).

## Supported Operations

- `CreateCluster`, `GetCluster`, `ListClusters`, `DeleteCluster`, `UpdateCluster`, `UpdateMaster`
- `SetResourceLabels`, `SetMasterAuth`, `SetNetworkPolicy`, `SetAddonsConfig`,
  `SetLoggingService`, `SetMonitoringService`, `SetLocations`, `SetLegacyAbac`,
  `SetMaintenancePolicy`, `StartIPRotation`, `CompleteIPRotation`
- `CreateNodePool`, `GetNodePool`, `ListNodePools`, `DeleteNodePool`, `UpdateNodePool`
- `SetNodePoolAutoscaling`, `SetNodePoolManagement`, `SetNodePoolSize`,
  `CompleteNodePoolUpgrade`, `RollbackNodePoolUpgrade`
- `GetServerConfig`, `GetJSONWebKeys`, `ListUsableSubnetworks`,
  `CheckAutopilotCompatibility`, `FetchClusterUpgradeInfo`, `FetchNodePoolUpgradeInfo`
- `GetOperation` / `ListOperations`

`ListClusters` and `ListOperations` accept `-` as the location
(`projects/{project}/locations/-`) to list across all zones and regions.

This is the full `container.v1` `ClusterManager` RPC surface except
`CancelOperation` (operations are always synchronous/`DONE`, so there is
nothing in flight to cancel).

The five read-only RPCs above report honest stub data rather than fabricated
analysis, since floci-gcp has no real infrastructure behind them to inspect:

- `GetJSONWebKeys` returns an empty key set — floci-gcp accepts any bearer
  token (no real credential validation), so there is no real signing key to
  expose, and a fabricated one would misleadingly imply verifiable tokens are
  possible.
- `ListUsableSubnetworks` returns the single synthetic "default"
  network/subnetwork every cluster in this emulator already defaults to —
  floci-gcp does not emulate Compute Engine/VPC, so there is no real
  subnetwork inventory.
- `CheckAutopilotCompatibility` always reports no issues — there is no real
  policy engine to evaluate a cluster's configuration against.
- `FetchClusterUpgradeInfo`/`FetchNodePoolUpgradeInfo` report the current
  version as both current and target with nothing pending — floci-gcp has a
  single fixed master/node version, so there is never a real upgrade path.
- `UpdateCluster` with `desiredNodeVersion` upgrades the single node pool named
  by `desiredNodePoolId`, matching the real API, where that field is mandatory
  once a cluster has more than one pool. With exactly one pool the id may be
  omitted; with several it is required, and a request without it is rejected
  as `400 INVALID_ARGUMENT` rather than silently upgrading pools the caller
  did not name.
  `desiredMasterVersion` and `desiredNodeVersion` accept the same aliases as
  `UpdateMaster` below, with the documented difference that `-` on the node side
  picks the cluster's current master version rather than the server default. This
  is what `gcloud container clusters upgrade` sends when no `--cluster-version` is
  given, so both forms of that command leave the cluster on a real version.
- `UpdateMaster` moves only the control plane: `currentMasterVersion` changes and
  `currentNodeVersion` and every node pool's `version` stay as they were, as in real
  GKE, where the master and node pools upgrade independently. `masterVersion` is
  required (`400 INVALID_ARGUMENT` when missing). The aliases the API documents
  resolve against this emulator's single advertised version: `latest`, `-`, and a
  `1.X` / `1.X.Y` prefix of it all pick that version; any other explicit `1.X.Y-gke.N`
  is stored verbatim, as `CreateCluster` and `UpdateCluster` already do. A `1.X` /
  `1.X.Y` alias that matches no valid version has nothing to pick and is rejected with
  `400 INVALID_ARGUMENT` naming the field and the valid version, as is a value outside
  the five documented shapes (a bare `1`, for example). The operation is
  reported as `UPGRADE_MASTER`, the `Operation.Type` real GKE uses.

**Autopilot mode** (`autopilot.enabled`) and **Fleet/Anthos registration**
(`fleet`) are not semantically modeled — floci-gcp does not run a real
Autopilot node-management control loop or register with a real Fleet — but
both round-trip correctly through `extraConfig` like every other config
block the emulator doesn't act on, so tooling that merely checks
`cluster.autopilot.enabled` or `cluster.fleet.project` works correctly.

All mutations return a synchronous, `DONE` Operation (no real long-running operation lifecycle) —
consistent across every RPC above, not just cluster create/delete as before. The one exception is
`CompleteNodePoolUpgrade`, which returns `google.protobuf.Empty` (`{}`) as the real API does.

`StartIPRotation`/`CompleteIPRotation` acknowledge the request (bumping the cluster's
fingerprint/etag) rather than performing a real dual-certificate rotation window — there is no
live client traffic to migrate off an old certificate in this emulator.
`CompleteNodePoolUpgrade`/`RollbackNodePoolUpgrade` validate the node pool exists, then return
`{}` and an Operation respectively; there is no real node-version upgrade in flight to complete or
roll back, since every node runs the server's image. `GetServerConfig` reports
this emulator's single supported master/node version across all three release channels
(`RAPID`/`REGULAR`/`STABLE`) — there is no real multi-version fleet behind it.

## Limitations

- Operations resolve synchronously (no real long-running operation lifecycle, no `CancelOperation`).
- Node IAM is not modeled.
- Real Autopilot node management and Compute Engine-backed node scaling (`node_count` read-back —
  see the warning above) are out of scope; node pools run no Compute Engine VMs (with node
  agents on they run k3s agent containers), so Autopilot mode and Fleet registration round-trip as config but are not
  semantically enforced.
- Cluster-level config blocks the emulator doesn't act on semantically (network policy
  enforcement, binary authorization, private cluster networking, etc.) are stored and echoed back
  verbatim rather than enforced — see the `config`/`autoscaling`/`management` note under Node
  Pools above, which applies at the cluster level too (`extraConfig`).
