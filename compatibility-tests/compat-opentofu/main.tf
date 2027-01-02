# NOTE: Keep resource definitions in sync with ../compat-terraform/main.tf

# ── GCS Bucket ────────────────────────────────────────────────────────────────
resource "google_storage_bucket" "compat" {
  name          = "floci-compat-bucket-tofu"
  location      = "US"
  force_destroy = true

  uniform_bucket_level_access = false

  labels = {
    env = "compat-test"
  }
}

resource "google_storage_bucket_object" "readme" {
  bucket       = google_storage_bucket.compat.name
  name         = "README.txt"
  content      = "floci-gcp opentofu compat test"
  content_type = "text/plain"
}

resource "google_storage_bucket_object" "cloud_run_index" {
  bucket       = google_storage_bucket.compat.name
  name         = "index.html"
  content      = "floci-gcp opentofu cloud run gcs volume"
  content_type = "text/html"
}

# ── IAM Service Account ───────────────────────────────────────────────────────
resource "google_service_account" "compat" {
  account_id   = "floci-compat-sa-tofu"
  display_name = "floci compat test service account (opentofu)"
}

# ── Secret Manager ────────────────────────────────────────────────────────────
resource "google_secret_manager_secret" "compat" {
  secret_id = "floci-compat-secret-tofu"
  project   = var.project

  replication {
    auto {}
  }
}

resource "google_secret_manager_secret_version" "compat" {
  secret      = google_secret_manager_secret.compat.id
  secret_data = "floci-gcp-opentofu-compat-test-secret-value"
}

resource "google_secret_manager_secret_iam_member" "accessor" {
  project   = var.project
  secret_id = google_secret_manager_secret.compat.secret_id
  role      = "roles/secretmanager.secretAccessor"
  member    = "serviceAccount:${google_service_account.compat.email}"
}

resource "google_project_iam_member" "publisher" {
  project = var.project
  role    = "roles/pubsub.publisher"
  member  = "serviceAccount:${google_service_account.compat.email}"
}

resource "google_project_organization_policy" "serial_port" {
  project    = var.project
  constraint = "constraints/compute.disableSerialPortAccess"

  boolean_policy {
    enforced = true
  }
}

# ── Cloud Run ────────────────────────────────────────────────────────────────
resource "terraform_data" "cloud_run_replacement" {
  input = var.cloud_run_replace_token
}

resource "google_cloud_run_v2_service" "compat" {
  name                = var.cloud_run_name
  location            = var.region
  deletion_protection = false
  ingress             = "INGRESS_TRAFFIC_ALL"

  labels = {
    env = var.cloud_run_label
  }

  template {
    service_account                  = google_service_account.compat.email
    timeout                          = "30s"
    max_instance_request_concurrency = 8

    scaling {
      min_instance_count = 0
      max_instance_count = 1
    }

    volumes {
      name = "site"

      gcs {
        bucket    = google_storage_bucket.compat.name
        read_only = true
      }
    }

    containers {
      image = "nginx:latest"

      ports {
        container_port = 80
      }

      env {
        name  = "FLOCI_COMPAT"
        value = var.cloud_run_env_value
      }

      volume_mounts {
        name       = "site"
        mount_path = "/usr/share/nginx/html"
      }

      resources {
        limits = {
          cpu    = "1"
          memory = "128Mi"
        }
        cpu_idle          = true
        startup_cpu_boost = true
      }
    }
  }

  lifecycle {
    replace_triggered_by = [
      terraform_data.cloud_run_replacement
    ]
  }

  depends_on = [
    google_storage_bucket_object.cloud_run_index
  ]
}

# ── Artifact Registry ─────────────────────────────────────────────────────────
resource "google_artifact_registry_repository" "compat" {
  repository_id = "floci-compat-images-tofu"
  location      = var.region
  format        = "DOCKER"
  description   = "floci-gcp compat repository"

  labels = {
    env = "compat-test"
  }

  docker_config {
    immutable_tags = true
  }

  cleanup_policies {
    id     = "delete-old"
    action = "DELETE"
    condition {
      tag_state  = "ANY"
      older_than = "30d"
    }
  }
}

resource "google_artifact_registry_repository_iam_member" "reader" {
  repository = google_artifact_registry_repository.compat.name
  location   = google_artifact_registry_repository.compat.location
  role       = "roles/artifactregistry.reader"
  member     = "serviceAccount:${google_service_account.compat.email}"
}

output "artifact_registry_uri" {
  value = google_artifact_registry_repository.compat.registry_uri
}

# ── Cloud SQL for PostgreSQL ─────────────────────────────────────────────────
resource "google_sql_database_instance" "compat" {
  name             = "floci-compat-postgres-tofu"
  project          = var.project
  region           = var.region
  database_version = "POSTGRES_18"

  deletion_protection = false

  settings {
    tier = "db-custom-1-3840"
  }
}

resource "google_sql_database" "compat" {
  name     = "appdb"
  project  = var.project
  instance = google_sql_database_instance.compat.name
}

resource "google_sql_user" "compat" {
  name     = "app"
  project  = var.project
  instance = google_sql_database_instance.compat.name
  password = "floci-compat-password"
}

# ── Cloud KMS ─────────────────────────────────────────────────────────────────
resource "google_kms_key_ring" "compat" {
  name     = "floci-compat-keyring-tofu"
  location = var.region
  project  = var.project
}

resource "google_kms_crypto_key" "compat" {
  name     = "floci-compat-key-tofu"
  key_ring = google_kms_key_ring.compat.id
  purpose  = "ENCRYPT_DECRYPT"

  rotation_period            = "7776000s"
  destroy_scheduled_duration = "604800s"

  labels = {
    env = "compat-test"
  }
}

# ── Pub/Sub ───────────────────────────────────────────────────────────────────
resource "google_pubsub_topic" "compat" {
  name         = "floci-compat-topic-tofu"
  kms_key_name = google_kms_crypto_key.compat.id

  labels = {
    env = "compat-test"
  }
}

resource "google_pubsub_subscription" "compat" {
  name  = "floci-compat-sub-tofu"
  topic = google_pubsub_topic.compat.id

  ack_deadline_seconds = 20
}

# Table-schema mode: the events table has a REQUIRED occurred_at column and no data column.
resource "google_pubsub_subscription" "bigquery" {
  name  = "floci-compat-bq-sub-tofu"
  topic = google_pubsub_topic.compat.id

  bigquery_config {
    table               = "${google_bigquery_table.events.project}.${google_bigquery_table.events.dataset_id}.${google_bigquery_table.events.table_id}"
    use_table_schema    = true
    drop_unknown_fields = true
  }
}

# Two members on one topic exercise the getIamPolicy → merge → setIamPolicy
# read-modify-write flow; both grants must survive.
resource "google_pubsub_topic_iam_member" "publisher" {
  topic  = google_pubsub_topic.compat.name
  role   = "roles/pubsub.publisher"
  member = "serviceAccount:${google_service_account.compat.email}"
}

resource "google_pubsub_topic_iam_member" "viewer" {
  topic  = google_pubsub_topic.compat.name
  role   = "roles/pubsub.viewer"
  member = "user:compat-viewer@example.com"
}

resource "google_pubsub_subscription_iam_member" "subscriber" {
  subscription = google_pubsub_subscription.compat.name
  role         = "roles/pubsub.subscriber"
  member       = "serviceAccount:${google_service_account.compat.email}"
}

resource "google_pubsub_schema" "compat" {
  name = "floci-compat-schema-tofu"
  type = "AVRO"
  definition = jsonencode({
    type = "record"
    name = "State"
    fields = [
      { name = "name", type = "string" },
      { name = "post_abbr", type = "string" },
    ]
  })
}

resource "google_pubsub_schema_iam_member" "viewer" {
  schema = google_pubsub_schema.compat.name
  role   = "roles/pubsub.viewer"
  member = "serviceAccount:${google_service_account.compat.email}"
}

resource "google_pubsub_topic" "compat_schema" {
  name = "floci-compat-schema-topic-tofu"

  schema_settings {
    schema   = google_pubsub_schema.compat.id
    encoding = "JSON"
  }
}

# ── Outputs ───────────────────────────────────────────────────────────────────
output "key_ring_name" {
  value = google_kms_key_ring.compat.name
}

output "pubsub_topic_name" {
  value = google_pubsub_topic.compat.name
}

output "pubsub_subscription_name" {
  value = google_pubsub_subscription.compat.name
}

output "crypto_key_name" {
  value = google_kms_crypto_key.compat.name
}

output "bucket_name" {
  value = google_storage_bucket.compat.name
}

output "object_name" {
  value = google_storage_bucket_object.readme.name
}

output "service_account_email" {
  value = google_service_account.compat.email
}

output "secret_name" {
  value = google_secret_manager_secret.compat.name
}

output "secret_version_name" {
  value = google_secret_manager_secret_version.compat.name
}

output "cloud_run_service_name" {
  value = google_cloud_run_v2_service.compat.name
}

output "cloud_run_uri" {
  value = google_cloud_run_v2_service.compat.uri
}

output "sql_instance_name" {
  value = google_sql_database_instance.compat.name
}

output "sql_database_name" {
  value = google_sql_database.compat.name
}

output "sql_user_name" {
  value = google_sql_user.compat.name
}

# ── Service Usage ─────────────────────────────────────────────────────────────
resource "google_project_service" "run_api" {
  project = var.project
  service = "run.googleapis.com"

  disable_on_destroy = true
}

output "enabled_service" {
  value = google_project_service.run_api.service
}

# ── Resource Manager + Cloud Billing ──────────────────────────────────────────
resource "google_project" "compat" {
  project_id      = "floci-compat-proj-tofu"
  name            = "floci compat project"
  billing_account = "000000-AAAAAA-BBBBBB"
  deletion_policy = "DELETE"
  labels          = { env = "compat" }
}

output "created_project_number" {
  value = google_project.compat.number
}

# BigQuery: dataset defaults and table partitioning/clustering must round-trip, or the
# provider plans a change on every run.
resource "google_bigquery_dataset" "compat" {
  dataset_id                      = "floci_compat"
  friendly_name                   = "floci compat"
  description                     = "Terraform compat dataset"
  location                        = "US"
  default_table_expiration_ms     = 7200000
  default_partition_expiration_ms = 86400000
  default_collation               = "und:ci"
  labels                          = { env = "compat" }
  delete_contents_on_destroy      = true
}

resource "google_bigquery_table" "events" {
  dataset_id               = google_bigquery_dataset.compat.dataset_id
  table_id                 = "events"
  deletion_protection      = false
  description              = "partitioned and clustered"
  labels                   = { team = "data" }
  require_partition_filter = true
  clustering               = ["user_id", "kind"]

  time_partitioning {
    type  = "DAY"
    field = "occurred_at"
  }

  schema = jsonencode([
    { name = "occurred_at", type = "TIMESTAMP", mode = "REQUIRED" },
    { name = "user_id", type = "STRING", mode = "NULLABLE" },
    { name = "kind", type = "STRING", mode = "NULLABLE" },
    { name = "payload", type = "STRING", mode = "NULLABLE", maxLength = "64" },
    { name = "amount", type = "NUMERIC", mode = "NULLABLE", precision = "10", scale = "2" }
  ])
}

# ── Cloud Run Job ─────────────────────────────────────────────────────────────
variable "job_label" {
  type    = string
  default = "compat-test"
}

variable "job_task_count" {
  type    = number
  default = 1
}

resource "google_cloud_run_v2_job" "compat" {
  name                = "floci-compat-job-tofu"
  location            = var.region
  deletion_protection = false

  labels = {
    env = var.job_label
  }

  template {
    task_count = var.job_task_count

    template {
      max_retries = 0
      timeout     = "60s"

      containers {
        image   = "busybox:latest"
        command = ["sh", "-c"]
        args    = ["echo task $CLOUD_RUN_TASK_INDEX of $CLOUD_RUN_TASK_COUNT"]
      }
    }
  }
}

output "cloud_run_job_name" {
  value = google_cloud_run_v2_job.compat.name
}

# ── Cloud Run Worker Pool ─────────────────────────────────────────────────────
variable "worker_pool_label" {
  type    = string
  default = "compat-test"
}

variable "worker_pool_instances" {
  type    = number
  default = 1
}

resource "google_cloud_run_v2_worker_pool" "compat" {
  name                = "floci-compat-wp-tofu"
  location            = var.region
  deletion_protection = false

  labels = {
    env = var.worker_pool_label
  }

  scaling {
    manual_instance_count = var.worker_pool_instances
  }

  template {
    containers {
      image   = "busybox:latest"
      command = ["sh", "-c"]
      args    = ["trap 'exit 0' TERM; while true; do sleep 1; done"]
    }
  }
}

output "cloud_run_worker_pool_name" {
  value = google_cloud_run_v2_worker_pool.compat.name
}

resource "google_monitoring_notification_channel" "email" {
  display_name = "floci-compat-email-tofu"
  type         = "email"
  labels = {
    email_address = "ops@example.com"
  }
  user_labels = {
    team = "compat"
  }
}

resource "google_monitoring_alert_policy" "cpu" {
  display_name          = "floci-compat-cpu-tofu"
  combiner              = "OR"
  notification_channels = [google_monitoring_notification_channel.email.name]

  conditions {
    display_name = "cpu above 90%"
    condition_threshold {
      filter          = "metric.type=\"custom.googleapis.com/floci_compat_cpu\" AND resource.type=\"global\""
      comparison      = "COMPARISON_GT"
      threshold_value = 0.9
      duration        = "60s"
      aggregations {
        alignment_period   = "60s"
        per_series_aligner = "ALIGN_MEAN"
      }
    }
  }

  documentation {
    content = "The compat CPU is high."
  }

  user_labels = {
    team = "compat"
  }
}

resource "google_logging_metric" "errors" {
  name   = "floci_compat/errors_tofu"
  filter = "resource.type=\"global\" AND severity>=ERROR"

  metric_descriptor {
    metric_kind = "DELTA"
    value_type  = "INT64"
    labels {
      key = "method"
    }
  }
  label_extractors = {
    method = "EXTRACT(jsonPayload.method)"
  }
}

resource "google_logging_metric" "latency" {
  name            = "floci_compat_latency_tofu"
  filter          = "resource.type=\"global\""
  value_extractor = "EXTRACT(jsonPayload.latency)"

  metric_descriptor {
    metric_kind = "DELTA"
    value_type  = "DISTRIBUTION"
    unit        = "ms"
  }
  bucket_options {
    linear_buckets {
      num_finite_buckets = 3
      width              = 10
      offset             = 0
    }
  }
}

resource "google_monitoring_uptime_check_config" "health" {
  display_name = "floci-compat-health-tofu"
  timeout      = "10s"
  period       = "300s"

  http_check {
    path         = "/_floci/health"
    port         = 4588
    use_ssl      = false
    validate_ssl = false
  }

  monitored_resource {
    type = "uptime_url"
    labels = {
      project_id = var.project
      host       = "floci-gcp"
    }
  }

  content_matchers {
    content = "status"
    matcher = "CONTAINS_STRING"
  }
}

# Cloud Tasks is reached over its v2 REST API (cloud_tasks_custom_endpoint in provider.tf).
resource "google_cloud_tasks_queue" "compat" {
  name     = "floci-compat-queue-tofu"
  location = var.region

  rate_limits {
    max_dispatches_per_second = 100
    max_concurrent_dispatches = 50
  }

  retry_config {
    max_attempts       = -1
    max_retry_duration = "3024000s"
    max_backoff        = "86400s"
    min_backoff        = "1s"
    max_doublings      = 17
  }

  app_engine_routing_override {
    service = "payment"
    version = "test"
  }

  stackdriver_logging_config {
    sampling_ratio = 0.5
  }
}

# ── Cloud DNS ─────────────────────────────────────────────────────────────────
resource "google_dns_managed_zone" "compat" {
  name        = "floci-compat-zone-tofu"
  dns_name    = "floci-compat-tofu.example.com."
  description = "floci-gcp compat zone"

  labels = {
    env = "compat-test"
  }
}

resource "google_dns_record_set" "www" {
  managed_zone = google_dns_managed_zone.compat.name
  name         = "www.${google_dns_managed_zone.compat.dns_name}"
  type         = "A"
  ttl          = 300
  rrdatas      = ["10.0.0.1", "10.0.0.2"]
}

resource "google_dns_record_set" "txt" {
  managed_zone = google_dns_managed_zone.compat.name
  name         = "txt.${google_dns_managed_zone.compat.dns_name}"
  type         = "TXT"
  ttl          = 60
  rrdatas      = ["\"v=spf1 -all\""]
}

output "dns_zone_name_servers" {
  value = google_dns_managed_zone.compat.name_servers
}

# ── VPC networks ──────────────────────────────────────────────────────────────
resource "google_compute_network" "auto" {
  name = "floci-compat-auto-tofu"
}

resource "google_compute_network" "vpc" {
  name                    = "floci-compat-vpc-tofu"
  auto_create_subnetworks = false
  routing_mode            = var.network_updated ? "GLOBAL" : "REGIONAL"
  mtu                     = var.network_updated ? 1500 : 1460
}

resource "google_compute_subnetwork" "vpc" {
  name                     = "floci-compat-subnet-tofu"
  network                  = google_compute_network.vpc.id
  ip_cidr_range            = var.network_updated ? "10.60.0.0/23" : "10.60.0.0/24"
  private_ip_google_access = var.network_updated

  allow_subnet_cidr_routes_overlap = var.network_updated

  secondary_ip_range {
    range_name    = var.network_updated ? "services" : "pods"
    ip_cidr_range = var.network_updated ? "10.62.0.0/20" : "10.61.0.0/20"
  }

  log_config {
    aggregation_interval = "INTERVAL_10_MIN"
    flow_sampling        = var.network_updated ? 0.7 : 0.5
    metadata             = "INCLUDE_ALL_METADATA"
  }
}

# ── Cloud Router, Cloud NAT and routes ────────────────────────────────────────
resource "google_compute_network" "nat" {
  name                    = "floci-compat-nat-tofu"
  auto_create_subnetworks = false
}

resource "google_compute_subnetwork" "nat" {
  name          = "floci-compat-nat-tofu"
  network       = google_compute_network.nat.id
  ip_cidr_range = "10.70.0.0/24"
}

resource "google_compute_address" "nat" {
  count = 2
  name  = "floci-compat-nat-tofu-${count.index}"
}

resource "google_compute_router" "nat" {
  name    = "floci-compat-router-tofu"
  network = google_compute_network.nat.id

  bgp {
    asn               = 64514
    advertise_mode    = "CUSTOM"
    advertised_groups = ["ALL_SUBNETS"]

    advertised_ip_ranges {
      range = "10.80.0.0/16"
    }
  }
}

resource "google_compute_router_nat" "nat" {
  name                               = "floci-compat-nat-tofu"
  router                             = google_compute_router.nat.name
  nat_ip_allocate_option             = "MANUAL_ONLY"
  nat_ips                            = slice(google_compute_address.nat[*].self_link, 0, var.nat_updated ? 2 : 1)
  source_subnetwork_ip_ranges_to_nat = "LIST_OF_SUBNETWORKS"
  min_ports_per_vm                   = var.nat_updated ? 128 : 64

  subnetwork {
    name                    = google_compute_subnetwork.nat.id
    source_ip_ranges_to_nat = ["ALL_IP_RANGES"]
  }

  log_config {
    enable = true
    filter = var.nat_updated ? "ALL" : "ERRORS_ONLY"
  }
}

resource "google_compute_route" "egress" {
  name             = "floci-compat-route-tofu"
  network          = google_compute_network.nat.id
  dest_range       = "192.0.2.0/24"
  next_hop_gateway = "default-internet-gateway"
  priority         = 900
  tags             = ["egress"]
}

# ── Private services access and network peering ───────────────────────────────
resource "google_compute_global_address" "services" {
  count         = 2
  name          = "floci-compat-services-tofu-${count.index}"
  network       = google_compute_network.nat.id
  purpose       = "VPC_PEERING"
  address_type  = "INTERNAL"
  prefix_length = 20
}

resource "google_service_networking_connection" "services" {
  network                 = google_compute_network.nat.id
  service                 = "servicenetworking.googleapis.com"
  reserved_peering_ranges = slice(google_compute_global_address.services[*].name, 0, var.connection_updated ? 2 : 1)
}

resource "google_compute_network_peering" "nat_to_vpc" {
  name                 = "floci-compat-nat-to-vpc-tofu"
  network              = google_compute_network.nat.self_link
  peer_network         = google_compute_network.vpc.self_link
  export_custom_routes = var.connection_updated
}

resource "google_compute_network_peering" "vpc_to_nat" {
  name         = "floci-compat-vpc-to-nat-tofu"
  network      = google_compute_network.vpc.self_link
  peer_network = google_compute_network.nat.self_link
}

# ── HTTPS load balancer ───────────────────────────────────────────────────────
resource "tls_private_key" "https" {
  count       = 2
  algorithm   = "ECDSA"
  ecdsa_curve = "P256"
}

resource "tls_self_signed_cert" "https" {
  count                 = 2
  private_key_pem       = tls_private_key.https[count.index].private_key_pem
  validity_period_hours = 24
  dns_names             = ["floci.example"]
  allowed_uses          = ["server_auth"]

  subject {
    common_name = "floci.example"
  }
}

resource "google_compute_ssl_certificate" "https" {
  count       = 2
  name        = "floci-compat-cert-tofu-${count.index}"
  certificate = tls_self_signed_cert.https[count.index].cert_pem
  private_key = tls_private_key.https[count.index].private_key_pem
}

resource "google_compute_managed_ssl_certificate" "https" {
  name = "floci-compat-managed-cert-tofu"

  managed {
    domains = ["floci.example.com."]
  }
}

resource "google_compute_ssl_policy" "https" {
  name            = "floci-compat-ssl-policy-tofu"
  profile         = var.balancer_updated ? "RESTRICTED" : "MODERN"
  min_tls_version = "TLS_1_2"
}

resource "google_compute_health_check" "https" {
  name = "floci-compat-health-tofu"

  http_health_check {
    port = 8080
  }
}

resource "google_compute_backend_service" "https" {
  name                  = "floci-compat-backend-tofu"
  protocol              = "HTTP"
  load_balancing_scheme = "EXTERNAL_MANAGED"
  health_checks         = [google_compute_health_check.https.id]
}

resource "google_compute_url_map" "https" {
  count           = 2
  name            = "floci-compat-routes-tofu-${count.index}"
  default_service = google_compute_backend_service.https.id
}

resource "google_compute_url_map" "redirect" {
  name = "floci-compat-redirect-tofu"

  default_url_redirect {
    https_redirect         = true
    redirect_response_code = "MOVED_PERMANENTLY_DEFAULT"
    strip_query            = false
  }
}

resource "google_compute_target_https_proxy" "https" {
  name             = "floci-compat-https-tofu"
  url_map          = google_compute_url_map.https[var.balancer_updated ? 1 : 0].id
  ssl_certificates = [google_compute_ssl_certificate.https[var.balancer_updated ? 1 : 0].id]
  ssl_policy       = google_compute_ssl_policy.https.id
  quic_override    = var.balancer_updated ? "ENABLE" : "NONE"
}

resource "google_compute_target_http_proxy" "redirect" {
  name    = "floci-compat-http-tofu"
  url_map = var.balancer_updated ? google_compute_url_map.https[0].id : google_compute_url_map.redirect.id
}

resource "google_compute_global_address" "https" {
  name = "floci-compat-frontend-tofu"
}

resource "google_compute_global_forwarding_rule" "https" {
  for_each = {
    "443" = google_compute_target_https_proxy.https.id
    "80"  = google_compute_target_http_proxy.redirect.id
  }
  name                  = "floci-compat-rule-tofu-${each.key}"
  target                = each.value
  port_range            = each.key
  ip_address            = google_compute_global_address.https.address
  load_balancing_scheme = "EXTERNAL_MANAGED"
}
