# Terraform with floci-gcp

Terraform can use floci-gcp as a local GCP-compatible endpoint. Terraform sends requests through the standard `hashicorp/google` provider, while floci-gcp stores and emulates the resources locally. No real GCP account, billing setup, or cloud resources are used.

## Start floci-gcp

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
      FLOCI_GCP_STORAGE_MODE: hybrid
```

```bash
docker compose up -d
```

The Docker socket mount is only needed for Docker-backed services (Cloud Run execution, Cloud SQL, Managed Kafka, GKE); omit it if you only need in-process services.

## Configure the Google provider

Unlike the AWS provider, `hashicorp/google` does not have a single shared `endpoints` block. Instead, redirect each API using its `*_custom_endpoint` attribute (matching the base path required by that service's provider contract), and supply a dummy OAuth access token.

Create `provider.tf`:

```hcl
terraform {
  required_providers {
    google = {
      source  = "hashicorp/google"
      version = ">= 7.36"
    }
  }
}

provider "google" {
  project               = "floci-local"
  region                = "us-central1"
  user_project_override = false

  # Fake token: floci-gcp ignores auth headers by default.
  # You can also omit this and set GOOGLE_OAUTH_ACCESS_TOKEN instead.
  access_token = "fake-token-floci-gcp"

  storage_custom_endpoint            = "http://localhost:4588/storage/v1/"
  iam_beta_custom_endpoint           = "http://localhost:4588/v1/"
  secret_manager_custom_endpoint     = "http://localhost:4588/v1/"
  cloud_run_custom_endpoint          = "http://localhost:4588/v2/"
  cloud_run_v2_custom_endpoint       = "http://localhost:4588/v2/"
  sql_custom_endpoint                = "http://localhost:4588/sql/v1beta4/"
  kms_custom_endpoint                = "http://localhost:4588/v1/"
  pubsub_custom_endpoint             = "http://localhost:4588/v1/"
  big_query_custom_endpoint          = "http://localhost:4588/bigquery/v2/"
  monitoring_custom_endpoint         = "http://localhost:4588/"
  logging_custom_endpoint            = "http://localhost:4588/v2/"
  cloud_tasks_custom_endpoint        = "http://localhost:4588/v2/"
  compute_custom_endpoint            = "http://localhost:4588/compute/v1/"
  service_usage_custom_endpoint      = "http://localhost:4588/v1/"
  resource_manager_custom_endpoint   = "http://localhost:4588/v1/"
  cloud_billing_custom_endpoint      = "http://localhost:4588/v1/"
  service_networking_custom_endpoint = "http://localhost:4588/v1/"
  dns_custom_endpoint                = "http://localhost:4588/dns/v1/"
  artifact_registry_custom_endpoint  = "http://localhost:4588/v1/"
}
```

The endpoint must be configured for every GCP service used by the Terraform configuration (including supporting APIs such as `resource_manager_custom_endpoint`, `service_usage_custom_endpoint`, and `cloud_billing_custom_endpoint` when using `google_project` or `google_project_service`). See the [services overview](../services/index.md) for the services implemented by floci-gcp.

!!! note "Do not apply one path rule to every endpoint"
    Each `*_custom_endpoint` must keep the base path expected by its provider client contract, including the trailing slash:

    | Service | Attribute | Base path |
    | --- | --- | --- |
    | Cloud Storage | `storage_custom_endpoint` | `http://localhost:4588/storage/v1/` |
    | Compute Engine | `compute_custom_endpoint` | `http://localhost:4588/compute/v1/` |
    | Cloud DNS | `dns_custom_endpoint` | `http://localhost:4588/dns/v1/` |
    | Cloud SQL | `sql_custom_endpoint` | `http://localhost:4588/sql/v1beta4/` |
    | BigQuery | `big_query_custom_endpoint` | `http://localhost:4588/bigquery/v2/` |
    | Cloud Run / Logging / Cloud Tasks | `cloud_run_v2_custom_endpoint`, `logging_custom_endpoint`, `cloud_tasks_custom_endpoint` | `http://localhost:4588/v2/` |
    | IAM (Service Accounts) | `iam_beta_custom_endpoint` | `http://localhost:4588/v1/` |
    | Secret Manager / KMS / Pub/Sub / Resource Manager / Service Usage / Cloud Billing / Service Networking / Artifact Registry | `*_custom_endpoint` | `http://localhost:4588/v1/` |
    | Cloud Monitoring | `monitoring_custom_endpoint` | `http://localhost:4588/` |

    Services that only expose gRPC (such as Firestore and Datastore) are not reachable via Terraform custom endpoints.

!!! warning "Use `iam_beta_custom_endpoint` for `google_service_account`"
    In `hashicorp/google` (`8.x`), `iam_custom_endpoint` is a tombstoned (non-functional) schema attribute (see [`hashicorp/terraform-provider-google#26814`](https://github.com/hashicorp/terraform-provider-google/issues/26814)). Setting only `iam_custom_endpoint` silently does nothing: `google_service_account` instantiates its client via `iambeta.NewClient`, falls back to `https://iam.googleapis.com/`, and fails with `HTTP 401 Invalid Credentials` when using a fake token.

    Set **`iam_beta_custom_endpoint = "http://localhost:4588/v1/"`** (or export `GOOGLE_IAM_BETA_CUSTOM_ENDPOINT="http://localhost:4588/v1/"`). Keep the `/v1/` suffix so it passes the provider's regex validator; the provider strips `/v1/` internally before appending the IAM v1 path.

### Authentication via environment variable

If you prefer not to hardcode `access_token` in `provider.tf`, export a placeholder token before running Terraform:

```bash
export GOOGLE_OAUTH_ACCESS_TOKEN="fake-token-floci-gcp"
```

With the default IAM authorization mode, floci-gcp ignores auth headers and accepts fake tokens. (You may see non-fatal `[INFO] error retrieving userinfo for your provider credentials ... Invalid Credentials` entries under `TF_LOG=DEBUG` when the provider attempts to look up the caller's email against Google on startup; these can be ignored.)

## Create local GCP resources

Create `main.tf`:

```hcl
resource "google_storage_bucket" "app" {
  name          = "floci-terraform-example"
  location      = "US"
  force_destroy = true
}

resource "google_service_account" "app" {
  account_id   = "floci-terraform-sa"
  display_name = "floci-gcp Terraform example service account"
}

resource "google_secret_manager_secret" "config" {
  secret_id = "floci-terraform-secret"

  replication {
    auto {}
  }
}

resource "google_secret_manager_secret_version" "config" {
  secret      = google_secret_manager_secret.config.id
  secret_data = "local"
}

resource "google_artifact_registry_repository" "images" {
  repository_id = "floci-terraform-images"
  location      = "us-central1"
  format        = "DOCKER"
}
```

Initialize and apply the configuration:

```bash
terraform init
terraform validate
terraform plan
terraform apply
```

Verify a resource against floci-gcp:

```bash
curl -sf \
  -H "Authorization: Bearer fake-token-floci-gcp" \
  http://localhost:4588/storage/v1/b/floci-terraform-example
```

Remove the local resources when finished:

```bash
terraform destroy
```

## Terraform state in floci-gcp

Terraform keeps state locally by default using its `local` backend, which is also what the floci-gcp compatibility suite uses.

For a complete automated example covering more services (Compute Engine, VPC, Cloud DNS, Cloud Run, Cloud SQL, IAM bindings, KMS, Logging, Monitoring, Pub/Sub, BigQuery, Artifact Registry, and more) and the full lifecycle, see [`compatibility-tests/compat-terraform`](https://github.com/floci-io/floci-gcp/tree/main/compatibility-tests/compat-terraform).

## Troubleshooting

- **`401 Invalid Credentials` hitting `iam.googleapis.com` when creating `google_service_account`**: Ensure `iam_beta_custom_endpoint = "http://localhost:4588/v1/"` (or `GOOGLE_IAM_BETA_CUSTOM_ENDPOINT`) is set — `iam_custom_endpoint` alone is ignored in `hashicorp/google` (`#26814`).
- **Validation error on a `*_custom_endpoint` attribute**: Most custom endpoints require a trailing version segment and slash (matching `.*/[^/]+/$`, such as `/v1/` or `/compute/v1/`).
- **`[INFO] error retrieving userinfo ... Invalid Credentials` in `TF_LOG=DEBUG`**: Benign startup message caused by the fake `access_token`; it does not prevent applies from succeeding.
- **Custom endpoint still hits `*.googleapis.com`**: Check which `*_custom_endpoint` attribute the failing resource's client reads — some resources also invoke supporting APIs like Resource Manager, Service Usage, or Cloud Billing during refresh/apply.
