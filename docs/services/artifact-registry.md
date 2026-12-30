# Artifact Registry

floci-gcp serves [Artifact Registry](https://docs.cloud.google.com/artifact-registry/docs/overview) API v1
(`artifactregistry.googleapis.com`) repositories over REST JSON: Docker-format repositories are created, read,
listed, updated and deleted, and each keeps an IAM policy. This is the control plane only. No registry
serves the repositories yet, so `docker push` and `docker pull` do not work with them.

## Configuration

| Variable | Default | Description |
|---|---|---|
| `FLOCI_GCP_SERVICES_ARTIFACTREGISTRY_ENABLED` | `true` | Enable/disable the Artifact Registry API |

## Endpoints

Under `/v1/projects/{project}/locations/{location}`:

| Method | Path | Notes |
|---|---|---|
| `POST` | `/repositories?repositoryId={repository}` | Returns an operation |
| `GET` | `/repositories` | `pageSize` (maximum and default 1000), `pageToken`, `filter`, `orderBy` |
| `GET` | `/repositories/{repository}` | |
| `PATCH` | `/repositories/{repository}` | `updateMask`; without one, only the fields sent change. Returns the repository |
| `DELETE` | `/repositories/{repository}` | Returns an operation |
| `GET` | `/repositories/{repository}:getIamPolicy` | |
| `POST` | `/repositories/{repository}:setIamPolicy`, `:testIamPermissions` | |
| `GET` | `/operations/{operation}` | Also `POST /operations/{operation}:cancel` |

`updateMask=*` replaces the whole resource, as [AIP-134](https://google.aip.dev/134) requires.
`repositoryId` and `updateMask` are also read as `repository_id` (which Terraform sends) and `update_mask`.
Operations are already done when they are returned.

## gcloud

```bash
export CLOUDSDK_API_ENDPOINT_OVERRIDES_ARTIFACTREGISTRY=http://localhost:4588/
export CLOUDSDK_AUTH_ACCESS_TOKEN=fake CLOUDSDK_CORE_PROJECT=my-project

gcloud artifacts repositories create app --location=us-central1 --repository-format=docker
gcloud artifacts repositories list --location=us-central1
```

Pass `--location` to `gcloud artifacts repositories list`. Without it, gcloud first lists the locations through
the `v1beta2` API, which floci-gcp does not serve.

## Terraform and OpenTofu

`google_artifact_registry_repository` and its IAM resources work with:

```hcl
provider "google" {
  artifact_registry_custom_endpoint = "http://localhost:4588/v1/"
}
```

## Behavior

- `format` must be `DOCKER`, and `mode` must be `STANDARD_REPOSITORY`, which is also the default. Other formats
  and modes answer `UNIMPLEMENTED`. With `disallowUnspecifiedMode`, a create without a mode is refused.
- The settings of another mode or format, `remoteRepositoryConfig`, `virtualRepositoryConfig` and `mavenConfig`,
  are refused on create and update.
- `format`, `mode` and `kmsKeyName` cannot change after creation.
- A repository ID has at most 63 lowercase letters, digits and hyphens, starts with a letter and ends with a
  letter or digit. `gcr.io` and `us.gcr.io` are allowed in `us`, `eu.gcr.io` in `europe` and `asia.gcr.io` in
  `asia`.
- A repository holds at most 64 labels and 10 cleanup policies. Cleanup policies are stored and never run.
- `registryUri` is the address the live API gives, such as `us-central1-docker.pkg.dev/my-project/app`. Nothing
  in floci-gcp answers there. For the `gcr.io` names it has the same form, such as
  `us-docker.pkg.dev/my-project/gcr.io`. That is how gcloud builds the address, not a captured answer of the live
  API. The colon of a domain-scoped project ID becomes a slash, as
  [Docker names need](https://docs.cloud.google.com/artifact-registry/docs/docker/names).
- Output-only fields sent in a request are ignored. `vulnerabilityScanningConfig.enablementState` is always
  `SCANNING_DISABLED`, with the reason the live API gives when the Container Scanning API is not enabled.
- As in the live API, the response of a create operation has no `createTime`, `updateTime` or `registryUri`, and
  the answer to an update has no `registryUri`. A get returns them.
- Deleting a repository deletes its IAM policy too.

## Scope and deviations

- Only repositories are served: not images, packages, versions, tags, files, rules, attachments, or project
  settings, and not the gRPC API. For a Google client library, choose its REST transport.
- `filter` takes the one documented form, `name="..."`, where `*` matches any characters and case is ignored.
  `orderBy` takes `name`, the order lists always have. Anything else answers `INVALID_ARGUMENT`, which makes
  gcloud filter or sort by itself.
- `platformLogsConfig` and `maxSizeBytes` are dropped on create. Google's published protobuf classes, which
  floci-gcp builds on, do not have the fields yet.
- The messages of validation errors are floci-gcp's own, and so is the `INVALID_ARGUMENT` status for changing a
  fixed field, for going over a limit and for the settings of another mode or format: Google does not document
  these errors. The limit of 63 characters for a repository ID is the general one of
  [AIP-122](https://google.aip.dev/122), since Artifact Registry documents none.
- The Cloud KMS key is stored as given and not checked for existence.
- IAM is not evaluated for Artifact Registry calls with
  `FLOCI_GCP_SERVICES_IAM_AUTHORIZATION_MODE=enforce`.
