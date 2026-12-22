# Cloud FTP

floci-gcp serves the [Cloud FTP](https://docs.cloud.google.com/cloud-ftp/overview) API v1
(`ftp.googleapis.com`) over REST JSON: SFTP servers and their users are created, read, listed,
updated and deleted, and servers are started and stopped. This is the control plane only. No SFTP
endpoint is opened, so no client can connect to a server or transfer a file through it.

## Configuration

| Variable | Default | Description |
|---|---|---|
| `FLOCI_GCP_SERVICES_CLOUDFTP_ENABLED` | `true` | Enable/disable the Cloud FTP API |

## Endpoints

Under `/v1/projects/{project}/locations/{location}`:

| Method | Path | Notes |
|---|---|---|
| `POST` | `/servers?serverId={server}` | |
| `GET` | `/servers` | `pageSize`, `pageToken`, `view`; location `-` lists every location |
| `GET` | `/servers/{server}` | `view` |
| `PATCH` | `/servers/{server}` | `updateMask`; without one, only the fields sent change |
| `DELETE` | `/servers/{server}` | `FAILED_PRECONDITION` while the server has users |
| `POST` | `/servers/{server}:start`, `/servers/{server}:stop` | |
| `POST` | `/servers/{server}/users?userId={user}` | |
| `GET` | `/servers/{server}/users` | `pageSize` (default 50, maximum 1000), `pageToken`, `view` |
| `GET` | `/servers/{server}/users/{user}` | `view` |
| `PATCH` | `/servers/{server}/users/{user}` | `updateMask`; without one, only the fields sent change |
| `DELETE` | `/servers/{server}/users/{user}` | `force` is accepted and changes nothing |
| `GET`, `DELETE` | `/operations/{operation}` | Also `POST /operations/{operation}:cancel` |
| `GET` | `/operations` | Lists Cloud FTP's operations when the host is `ftp.googleapis.com` |

`updateMask=*` replaces the whole resource, as [AIP-134](https://google.aip.dev/134) requires.
`serverId`, `userId` and `updateMask` are also read as `server_id`, `user_id` (which Terraform sends)
and `update_mask`. Every mutation returns a `google.longrunning.Operation` that is already done.

The same server and user methods are served under `/v1alpha`, the version gcloud calls. Of the operations
methods, `/v1alpha` has only `GET /operations/{operation}`. Operations started there report `apiVersion`
`v1alpha`, but their `@type` values name the v1 messages.

## gcloud

```bash
export CLOUDSDK_API_ENDPOINT_OVERRIDES_FTP=http://localhost:4588/
export CLOUDSDK_AUTH_ACCESS_TOKEN=fake CLOUDSDK_CORE_PROJECT=my-project

gcloud alpha storage ftp servers create sftp-ext --location=us-west1 \
    --access-type=EXTERNAL --allowed-cidr-blocks=10.0.0.0/8
gcloud alpha storage ftp servers list --location=us-west1
```

## Terraform and OpenTofu

`google_storage_ftp_server` and `google_storage_ftp_user` need version 8.2.0 or later of the
`hashicorp/google` provider:

```hcl
provider "google" {
  storage_ftp_custom_endpoint = "http://localhost:4588/v1/"
}
```

## Behavior

- A project holds at most 1024 servers over all its locations.
- `accessType` must match the access configuration and cannot change after creation. `EXTERNAL`
  needs 1 to 500 IPv4 `allowedCidrBlocks`. `INTERNAL` needs 1 to 500 `consumerAcceptList` entries,
  each with a `connectionLimit` from 1 to 250, and takes up to 64 `consumerRejectList` entries.
- A user needs a `customerServiceAccount`, 1 to 10 `userCredentials` and 1 to 10
  `storageDirectoryMappings`.
- Output-only fields sent in a request are ignored. `externalConfig.ipAddress` comes from the
  documentation range `203.0.113.0/24`, and the service attachment, service agent and host key
  fingerprint are placeholders too. They stay the same for the life of a server.
- `view=SERVER_VIEW_BASIC` leaves out the access configuration and host key credential, and
  `view=USER_VIEW_BASIC` leaves out the credentials and directory mappings. The unspecified view (`0`)
  is basic too, and the Java client sends it when no view is set: ask for the full view to read those
  fields. A list without `view` is basic. A get without `view` is full: the reference says basic, but
  Google's Terraform provider sends no `view` and depends on the full answer. That is inferred from the
  provider, not captured from the live API.

## Scope and deviations

- The messages of validation errors are floci-gcp's own, and so are the `FAILED_PRECONDITION` status
  for deleting a server that has users and the `RESOURCE_EXHAUSTED` status for a server over the
  limit: Google documents only that those requests fail.
- `loggingConfig` on a server is dropped. Google's published protobuf classes, which floci-gcp
  builds on, do not have the field yet.
- `filter`, `orderBy` and `requestId` are ignored.
- Starting an active server or stopping a stopped one succeeds.
- The bucket, service account and consumer projects are stored as given and not checked for
  existence. SSH public keys are not parsed.
- IAM is not evaluated for Cloud FTP calls with
  `FLOCI_GCP_SERVICES_IAM_AUTHORIZATION_MODE=enforce`.
