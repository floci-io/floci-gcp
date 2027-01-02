terraform {
  required_providers {
    google = {
      source  = "hashicorp/google"
      version = "~> 7.36"
    }
    tls = {
      source  = "hashicorp/tls"
      version = "~> 4.1"
    }
  }
}

variable "endpoint" {
  type    = string
  default = "http://localhost:4588"
}

variable "project" {
  type    = string
  default = "test-project"
}

variable "region" {
  type    = string
  default = "us-central1"
}

variable "cloud_run_label" {
  type    = string
  default = "compat-test"
}

variable "cloud_run_name" {
  type    = string
  default = "floci-compat-run-tofu"
}

variable "cloud_run_env_value" {
  type    = string
  default = "initial"
}

variable "cloud_run_replace_token" {
  type    = string
  default = "initial"
}

variable "network_updated" {
  type    = bool
  default = false
}

variable "nat_updated" {
  type    = bool
  default = false
}

variable "balancer_updated" {
  type    = bool
  default = false
}

variable "connection_updated" {
  type    = bool
  default = false
}

# Credentials are provided via GOOGLE_OAUTH_ACCESS_TOKEN env var (fake value —
# floci-gcp ignores auth headers unconditionally).
#
# Custom endpoints redirect each service API to the local emulator.
# Services that only expose gRPC (Firestore, Datastore) are not reachable via
# OpenTofu custom endpoints — they need REST transcoding.
provider "google" {
  project = var.project
  region  = var.region

  user_project_override = false

  storage_custom_endpoint        = "${var.endpoint}/storage/v1/"
  iam_custom_endpoint            = "${var.endpoint}/"
  iam_beta_custom_endpoint       = "${var.endpoint}/v1/"
  secret_manager_custom_endpoint = "${var.endpoint}/v1/"
  cloud_run_custom_endpoint      = "${var.endpoint}/v2/"
  cloud_run_v2_custom_endpoint   = "${var.endpoint}/v2/"
  sql_custom_endpoint            = "${var.endpoint}/sql/v1beta4/"
  kms_custom_endpoint            = "${var.endpoint}/v1/"
  pubsub_custom_endpoint         = "${var.endpoint}/v1/"
  big_query_custom_endpoint      = "${var.endpoint}/bigquery/v2/"
  monitoring_custom_endpoint     = "${var.endpoint}/"
  logging_custom_endpoint        = "${var.endpoint}/v2/"
  cloud_tasks_custom_endpoint    = "${var.endpoint}/v2/"
  compute_custom_endpoint        = "${var.endpoint}/compute/v1/"

  # Service Usage, Cloud Resource Manager v1 (google_project and the lookup
  # google_project_service performs on every read) and Cloud Billing, which
  # google_project reads billing info from on every refresh.
  service_usage_custom_endpoint    = "${var.endpoint}/v1/"
  resource_manager_custom_endpoint = "${var.endpoint}/v1/"
  cloud_billing_custom_endpoint    = "${var.endpoint}/v1/"

  # Private services access. The connection also looks its project up in Resource Manager.
  service_networking_custom_endpoint = "${var.endpoint}/v1/"

  # Cloud DNS keeps its real /dns/v1/ base path.
  dns_custom_endpoint = "${var.endpoint}/dns/v1/"

  artifact_registry_custom_endpoint = "${var.endpoint}/v1/"
}
