# Artifact Registry

floci-gcp serves [Artifact Registry](https://docs.cloud.google.com/artifact-registry/docs/overview) API v1
(`artifactregistry.googleapis.com`) repositories over REST JSON: Docker-format repositories are created, read,
listed, updated and deleted, and each keeps an IAM policy. `docker push` and `docker pull` work with them, and the
images they hold can be listed.

## Configuration

| Variable | Default | Description |
|---|---|---|
| `FLOCI_GCP_SERVICES_ARTIFACTREGISTRY_ENABLED` | `true` | Enable/disable the Artifact Registry API |
| `FLOCI_GCP_SERVICES_ARTIFACTREGISTRY_MOCK` | `false` | When `true`, no registry container is started: repositories work, and images can be neither pushed nor pulled |
| `FLOCI_GCP_SERVICES_ARTIFACTREGISTRY_DEFAULT_IMAGE` | `registry:2` | Image of the registry container |

## Push and pull images

Put floci-gcp's address in front of the image name that Google Cloud uses:

```bash
curl -X POST 'http://localhost:4588/v1/projects/my-project/locations/us-central1/repositories?repositoryId=app' \
  -H 'Content-Type: application/json' -d '{"format":"DOCKER"}'

docker tag web:v1 localhost:4588/us-central1-docker.pkg.dev/my-project/app/web:v1
docker push localhost:4588/us-central1-docker.pkg.dev/my-project/app/web:v1
docker pull localhost:4588/us-central1-docker.pkg.dev/my-project/app/web:v1
```

No login is needed, and `docker login localhost:4588` accepts any. Docker uses plain HTTP for `localhost`; for
another host name, add it to the `insecure-registries` of the Docker daemon.

- The images are in one `registry:2` container, which floci-gcp starts on the first push or pull and serves on its
  own port. This needs access to Docker: when floci-gcp runs in a container, mount `/var/run/docker.sock`.
- Only floci-gcp can use that container, by a password that is new in every run. Other containers on its Docker
  network cannot push past the checks below.
- The repository must exist. As on Google Cloud, a push does not create it.
- With `dockerConfig.immutableTags`, a tag cannot move to another image. Pushing the same image again works.
- In `memory` storage mode, the images are removed when floci-gcp stops. In the other modes they are kept in the
  Docker volume `floci-gcp-artifact-registry`. When `FLOCI_GCP_STORAGE_HOST_PERSISTENT_PATH` is an absolute path,
  they are kept in its `artifactregistry` directory instead, which floci-gcp does not clean up in any mode.
- Deleting a repository makes its images unreachable, also for a new repository of the same name. The disk space is
  freed only with the volume.
- `FLOCI_GCP_MAX_REQUEST_SIZE` does not limit image layers.

## Endpoints

Under `/v1/projects/{project}/locations/{location}`:

| Method | Path | Notes |
|---|---|---|
| `POST` | `/repositories?repositoryId={repository}` | Returns an operation |
| `GET` | `/repositories` | `pageSize` (maximum and default 1000), `pageToken`, `filter`, `orderBy` |
| `GET` | `/repositories/{repository}` | |
| `PATCH` | `/repositories/{repository}` | `updateMask`; without one, only the fields sent change. Returns the repository |
| `DELETE` | `/repositories/{repository}` | Returns an operation |
| `GET` | `/repositories/{repository}/dockerImages` | `pageSize` (maximum and default 1000), `pageToken`, `orderBy` |
| `GET` | `/repositories/{repository}/dockerImages/{image}@{digest}` | A slash in the image name is written `%2F` |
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
gcloud artifacts docker images list us-central1-docker.pkg.dev/my-project/app --include-tags
```

Pass `--location` to `gcloud artifacts repositories list`. Without it, gcloud first lists the locations through
the `v1beta2` API, which floci-gcp does not serve. `gcloud artifacts docker images list` works for a repository, not
for a single image, which gcloud reads through the packages API.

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
- `registryUri` is the address the live API gives, such as `us-central1-docker.pkg.dev/my-project/app`. For Docker,
  put `localhost:4588/` in front of it. For the `gcr.io` names it has the same form, such as
  `us-docker.pkg.dev/my-project/gcr.io`. That is how gcloud builds the address, not a captured answer of the live
  API. The colon of a domain-scoped project ID becomes a slash, as
  [Docker names need](https://docs.cloud.google.com/artifact-registry/docs/docker/names).
- Output-only fields sent in a request are ignored. `vulnerabilityScanningConfig.enablementState` is always
  `SCANNING_DISABLED`, with the reason the live API gives when the Container Scanning API is not enabled.
- As in the live API, the response of a create operation has no `createTime`, `updateTime` or `registryUri`, and
  the answer to an update has no `registryUri`. A get returns them.
- Deleting a repository deletes its IAM policy and its images too.
- Every pushed manifest is an image: a multi-platform image is listed with its index, which names the manifests of
  the platforms in `imageManifests`, and with each of those manifests.

## Scope and deviations

- Only repositories and Docker images are served: not packages, versions, tags, files, rules, attachments, or
  project settings, and not the gRPC API. For a Google client library, choose its REST transport.
- Images cannot be deleted one by one, through Docker or the API.
- GKE and Compute Engine do not pull from these repositories. [Cloud Run](cloud-run.md#images-from-artifact-registry)
  does.
- A Docker image has no `buildTime`, and `imageSizeBytes` is the size of the config and the layers its manifest
  names. A repository has no `sizeBytes`.
- The refusals of a push to a missing repository and of a changed immutable tag have the messages Artifact Registry
  gives. The HTTP statuses, 404 and 400, are those of the Docker Registry API for these errors, not captured ones.
- `filter` takes the one documented form, `name="..."`, where `*` matches any characters and case is ignored.
  `orderBy` takes `name`, the order both lists always have. Anything else answers `INVALID_ARGUMENT`, which makes
  gcloud filter or sort by itself.
- `platformLogsConfig` and `maxSizeBytes` are dropped on create. Google's published protobuf classes, which
  floci-gcp builds on, do not have the fields yet.
- The messages of validation errors are floci-gcp's own, and so is the `INVALID_ARGUMENT` status for changing a
  fixed field, for going over a limit and for the settings of another mode or format: Google does not document
  these errors. The limit of 63 characters for a repository ID is the general one of
  [AIP-122](https://google.aip.dev/122), since Artifact Registry documents none.
- The Cloud KMS key is stored as given and not checked for existence.
- IAM is not evaluated for Artifact Registry calls, pushes and pulls with
  `FLOCI_GCP_SERVICES_IAM_AUTHORIZATION_MODE=enforce`.
