#!/usr/bin/env bats
# OpenTofu Compatibility Tests for floci-gcp

setup_file() {
    load 'test_helper/common-setup'

    cd "$TOFU_DIR"

    echo "# === OpenTofu GCP Compatibility Test ===" >&3
    echo "# Endpoint : $FLOCI_ENDPOINT"              >&3
    echo "# Project  : $FLOCI_PROJECT"               >&3

    rm -rf .terraform .terraform.lock.hcl terraform.tfstate* 2>/dev/null || true

    echo "# --- tofu init ---" >&3
    run tofu init -input=false -no-color
    if [ "$status" -ne 0 ]; then
        echo "# tofu init failed: $output" >&3
        return 1
    fi

    echo "# --- tofu validate ---" >&3
    run tofu validate -no-color
    if [ "$status" -ne 0 ]; then
        echo "# tofu validate failed: $output" >&3
        return 1
    fi

    echo "# --- tofu plan ---" >&3
    run tofu plan \
        -var="endpoint=${FLOCI_ENDPOINT}" \
        -var="project=${FLOCI_PROJECT}" \
        -input=false -no-color
    if [ "$status" -ne 0 ]; then
        echo "# tofu plan failed: $output" >&3
        return 1
    fi

    echo "# --- tofu apply ---" >&3
    run tofu apply \
        -var="endpoint=${FLOCI_ENDPOINT}" \
        -var="project=${FLOCI_PROJECT}" \
        -input=false -auto-approve -no-color
    if [ "$status" -ne 0 ]; then
        echo "# tofu apply failed: $output" >&3
        return 1
    fi
}

teardown_file() {
    load 'test_helper/common-setup'
    cd "$TOFU_DIR"
    echo "# --- tofu destroy ---" >&3
    tofu destroy \
        -var="endpoint=${FLOCI_ENDPOINT}" \
        -var="project=${FLOCI_PROJECT}" \
        -input=false -auto-approve -no-color || true
    rm -rf .terraform .terraform.lock.hcl terraform.tfstate* 2>/dev/null || true
}

setup() {
    load 'test_helper/common-setup'
    cd "$TOFU_DIR"
}

# ── GCS Spot Checks ───────────────────────────────────────────────────────────

@test "OpenTofu: GCS bucket created" {
    run gcp_curl "${FLOCI_ENDPOINT}/storage/v1/b/floci-compat-bucket-tofu"
    assert_success
    assert_output --partial '"name":"floci-compat-bucket-tofu"'
}

@test "OpenTofu: GCS bucket has label" {
    result=$(gcp_curl "${FLOCI_ENDPOINT}/storage/v1/b/floci-compat-bucket-tofu")
    [[ "$result" == *'"env"'* ]]
}

@test "OpenTofu: GCS object uploaded" {
    run gcp_curl "${FLOCI_ENDPOINT}/storage/v1/b/floci-compat-bucket-tofu/o/README.txt"
    assert_success
    assert_output --partial '"name":"README.txt"'
}

@test "OpenTofu: GCS object content-type is text/plain" {
    result=$(gcp_curl "${FLOCI_ENDPOINT}/storage/v1/b/floci-compat-bucket-tofu/o/README.txt")
    [[ "$result" == *'"contentType":"text/plain"'* ]]
}

@test "OpenTofu: GCS bucket lists object" {
    run gcp_curl "${FLOCI_ENDPOINT}/storage/v1/b/floci-compat-bucket-tofu/o"
    assert_success
    assert_output --partial '"name":"README.txt"'
}

# ── IAM Spot Checks ───────────────────────────────────────────────────────────

@test "OpenTofu: IAM service account created" {
    email=$(tofu output -raw service_account_email 2>/dev/null)
    [ -n "$email" ]
    run gcp_curl "${FLOCI_ENDPOINT}/v1/projects/${FLOCI_PROJECT}/serviceAccounts/${email}"
    assert_success
    assert_output --partial "floci-compat-sa-tofu"
}

@test "OpenTofu: IAM service account email in state" {
    email=$(tofu output -raw service_account_email 2>/dev/null)
    [[ "$email" == *"floci-compat-sa-tofu"* ]]
}

# ── Secret Manager Spot Checks ────────────────────────────────────────────────

@test "OpenTofu: Secret Manager secret created" {
    run gcp_curl "${FLOCI_ENDPOINT}/v1/projects/${FLOCI_PROJECT}/secrets/floci-compat-secret-tofu"
    assert_success
    assert_output --partial '"name"'
    assert_output --partial 'floci-compat-secret-tofu'
}

@test "OpenTofu: Secret Manager secret has automatic replication" {
    result=$(gcp_curl "${FLOCI_ENDPOINT}/v1/projects/${FLOCI_PROJECT}/secrets/floci-compat-secret-tofu")
    [[ "$result" == *'"automatic"'* ]]
}

@test "OpenTofu: Secret Manager secret version created" {
    secret_name=$(tofu output -raw secret_name 2>/dev/null)
    [ -n "$secret_name" ]
    run gcp_curl "${FLOCI_ENDPOINT}/v1/projects/${FLOCI_PROJECT}/secrets/floci-compat-secret-tofu/versions"
    assert_success
    assert_output --partial '"versions"'
}

@test "OpenTofu: Secret Manager version state is ENABLED" {
    result=$(gcp_curl "${FLOCI_ENDPOINT}/v1/projects/${FLOCI_PROJECT}/secrets/floci-compat-secret-tofu/versions/1")
    [[ "$result" == *'"state":"ENABLED"'* ]]
}

@test "OpenTofu: Secret Manager secret listed in project" {
    run gcp_curl "${FLOCI_ENDPOINT}/v1/projects/${FLOCI_PROJECT}/secrets"
    assert_success
    assert_output --partial 'floci-compat-secret-tofu'
}

# ── Cloud Run Spot Checks ────────────────────────────────────────────────────

@test "OpenTofu: Cloud Run service created" {
    run gcp_curl "${FLOCI_ENDPOINT}/v2/projects/${FLOCI_PROJECT}/locations/us-central1/services/floci-compat-run-tofu"
    assert_success
    assert_output --partial 'floci-compat-run-tofu'
    assert_output --partial '"latestReadyRevision"'
}

@test "OpenTofu: Cloud Run service URI is in state" {
    uri=$(tofu output -raw cloud_run_uri 2>/dev/null)
    [[ "$uri" == http* ]]
}

@test "OpenTofu: Cloud Run service URI is invokable when execution is enabled" {
    if [ "${FLOCI_GCP_CLOUDRUN_EXECUTION_ENABLED:-false}" != "true" ]; then
        skip "Cloud Run execution is not enabled"
    fi

    uri=$(tofu output -raw cloud_run_uri 2>/dev/null)
    [ -n "$uri" ]
    run cloud_run_curl "$uri"
    assert_success
    assert_output --partial "floci-gcp opentofu cloud run gcs volume"
}

@test "OpenTofu: Cloud Run service update uses provider patch path" {
    run tofu apply \
        -var="endpoint=${FLOCI_ENDPOINT}" \
        -var="project=${FLOCI_PROJECT}" \
        -var="cloud_run_label=compat-updated" \
        -var="cloud_run_env_value=updated" \
        -input=false -auto-approve -no-color
    assert_success

    result=$(gcp_curl "${FLOCI_ENDPOINT}/v2/projects/${FLOCI_PROJECT}/locations/us-central1/services/floci-compat-run-tofu")
    [[ "$result" == *'"env":"compat-updated"'* ]]
    [[ "$result" == *'floci-compat-run-tofu/revisions/floci-compat-run-tofu-00002'* ]]
}

@test "OpenTofu: Cloud Run same-name service replacement destroy completes" {
    if [ "${FLOCI_GCP_CLOUDRUN_EXECUTION_ENABLED:-false}" != "true" ]; then
        skip "Cloud Run execution is not enabled"
    fi

    run tofu apply \
        -var="endpoint=${FLOCI_ENDPOINT}" \
        -var="project=${FLOCI_PROJECT}" \
        -var="cloud_run_label=compat-same-name-replaced" \
        -var="cloud_run_env_value=same-name-replaced" \
        -var="cloud_run_replace_token=same-name-replaced" \
        -input=false -auto-approve -no-color
    assert_success

    run gcp_curl "${FLOCI_ENDPOINT}/v2/projects/${FLOCI_PROJECT}/locations/us-central1/services/floci-compat-run-tofu"
    assert_success
    assert_output --partial 'compat-same-name-replaced'

    uri=$(tofu output -raw cloud_run_uri 2>/dev/null)
    run cloud_run_curl "$uri"
    assert_success
    assert_output --partial "floci-gcp opentofu cloud run gcs volume"
}

@test "OpenTofu: Cloud Run service replacement destroy completes" {
    if [ "${FLOCI_GCP_CLOUDRUN_EXECUTION_ENABLED:-false}" != "true" ]; then
        skip "Cloud Run execution is not enabled"
    fi

    run tofu apply \
        -var="endpoint=${FLOCI_ENDPOINT}" \
        -var="project=${FLOCI_PROJECT}" \
        -var="cloud_run_name=floci-compat-run-tofu-replaced" \
        -var="cloud_run_label=compat-replaced" \
        -var="cloud_run_env_value=replaced" \
        -input=false -auto-approve -no-color
    assert_success

    run gcp_curl "${FLOCI_ENDPOINT}/v2/projects/${FLOCI_PROJECT}/locations/us-central1/services/floci-compat-run-tofu"
    assert_failure

    run gcp_curl "${FLOCI_ENDPOINT}/v2/projects/${FLOCI_PROJECT}/locations/us-central1/services/floci-compat-run-tofu-replaced"
    assert_success
    assert_output --partial 'floci-compat-run-tofu-replaced'
}

# ── Cloud Run Job Spot Checks ────────────────────────────────────────────────

@test "OpenTofu: Cloud Run job created" {
    run gcp_curl "${FLOCI_ENDPOINT}/v2/projects/${FLOCI_PROJECT}/locations/us-central1/jobs/floci-compat-job-tofu"
    assert_success
    assert_output --partial '"terminalCondition":{"type":"Ready","state":"CONDITION_SUCCEEDED"'
    assert_output --partial '"taskCount":1'
    assert_output --partial '"timeout":"60s"'
}

@test "OpenTofu: Cloud Run job plans no changes after apply" {
    run tofu plan -detailed-exitcode \
        -target=google_cloud_run_v2_job.compat \
        -var="endpoint=${FLOCI_ENDPOINT}" -var="project=${FLOCI_PROJECT}" \
        -input=false -no-color
    assert_success
}

@test "OpenTofu: Cloud Run job update uses provider patch path" {
    run tofu apply \
        -target=google_cloud_run_v2_job.compat \
        -var="endpoint=${FLOCI_ENDPOINT}" \
        -var="project=${FLOCI_PROJECT}" \
        -var="job_label=compat-updated" \
        -var="job_task_count=2" \
        -input=false -auto-approve -no-color
    assert_success

    result=$(gcp_curl "${FLOCI_ENDPOINT}/v2/projects/${FLOCI_PROJECT}/locations/us-central1/jobs/floci-compat-job-tofu")
    [[ "$result" == *'"env":"compat-updated"'* ]]
    [[ "$result" == *'"taskCount":2'* ]]
    [[ "$result" == *'"generation":"2"'* ]]
}

@test "OpenTofu: Cloud Run job destroy removes the job" {
    run tofu destroy \
        -target=google_cloud_run_v2_job.compat \
        -var="endpoint=${FLOCI_ENDPOINT}" \
        -var="project=${FLOCI_PROJECT}" \
        -input=false -auto-approve -no-color
    assert_success

    run gcp_curl "${FLOCI_ENDPOINT}/v2/projects/${FLOCI_PROJECT}/locations/us-central1/jobs/floci-compat-job-tofu"
    assert_failure
}

# ── Cloud Run Worker Pool Spot Checks ────────────────────────────────────────

@test "OpenTofu: Cloud Run worker pool created" {
    run gcp_curl "${FLOCI_ENDPOINT}/v2/projects/${FLOCI_PROJECT}/locations/us-central1/workerPools/floci-compat-wp-tofu"
    assert_success
    assert_output --partial '"latestReadyRevision"'
    assert_output --partial 'floci-compat-wp-tofu/revisions/floci-compat-wp-tofu-00001-'
    assert_output --partial '"manualInstanceCount":1'
}

@test "OpenTofu: Cloud Run worker pool plans no changes after apply" {
    run tofu plan -detailed-exitcode \
        -target=google_cloud_run_v2_worker_pool.compat \
        -var="endpoint=${FLOCI_ENDPOINT}" -var="project=${FLOCI_PROJECT}" \
        -input=false -no-color
    assert_success
}

@test "OpenTofu: Cloud Run worker pool update uses provider patch path" {
    run tofu apply \
        -target=google_cloud_run_v2_worker_pool.compat \
        -var="endpoint=${FLOCI_ENDPOINT}" \
        -var="project=${FLOCI_PROJECT}" \
        -var="worker_pool_label=compat-updated" \
        -var="worker_pool_instances=0" \
        -input=false -auto-approve -no-color
    assert_success

    result=$(gcp_curl "${FLOCI_ENDPOINT}/v2/projects/${FLOCI_PROJECT}/locations/us-central1/workerPools/floci-compat-wp-tofu")
    [[ "$result" == *'"env":"compat-updated"'* ]]
    [[ "$result" == *'"manualInstanceCount":0'* ]]
    [[ "$result" == *'floci-compat-wp-tofu/revisions/floci-compat-wp-tofu-00001-'* ]]
}

@test "OpenTofu: Cloud Run worker pool destroy removes pool and revisions" {
    run tofu destroy \
        -target=google_cloud_run_v2_worker_pool.compat \
        -var="endpoint=${FLOCI_ENDPOINT}" \
        -var="project=${FLOCI_PROJECT}" \
        -input=false -auto-approve -no-color
    assert_success

    run gcp_curl "${FLOCI_ENDPOINT}/v2/projects/${FLOCI_PROJECT}/locations/us-central1/workerPools/floci-compat-wp-tofu"
    assert_failure

    run gcp_curl "${FLOCI_ENDPOINT}/v2/projects/${FLOCI_PROJECT}/locations/us-central1/workerPools/floci-compat-wp-tofu/revisions"
    assert_success
    assert_output '{}'
}

# ── Artifact Registry Spot Checks ────────────────────────────────────────────

@test "OpenTofu: Artifact Registry repository created with its registry URI" {
    run gcp_curl "${FLOCI_ENDPOINT}/v1/projects/${FLOCI_PROJECT}/locations/us-central1/repositories/floci-compat-images-tofu"
    assert_success
    assert_output --partial '"format":"DOCKER"'
    assert_output --partial '"immutableTags":true'
    assert_output --partial '"olderThan":"2592000s"'
    assert_equal "$(tofu output -raw artifact_registry_uri)" \
        "us-central1-docker.pkg.dev/${FLOCI_PROJECT}/floci-compat-images-tofu"
}

@test "OpenTofu: Artifact Registry IAM policy holds reader grant" {
    result=$(gcp_curl "${FLOCI_ENDPOINT}/v1/projects/${FLOCI_PROJECT}/locations/us-central1/repositories/floci-compat-images-tofu:getIamPolicy")
    [[ "$result" == *'roles/artifactregistry.reader'* ]]
    [[ "$result" == *'floci-compat-sa-tofu@'* ]]
}

@test "OpenTofu: Artifact Registry plans no changes after apply" {
    run tofu plan -detailed-exitcode \
        -target=google_artifact_registry_repository.compat \
        -target=google_artifact_registry_repository_iam_member.reader \
        -var="endpoint=${FLOCI_ENDPOINT}" -var="project=${FLOCI_PROJECT}" \
        -input=false -no-color
    assert_success
}

# ── Cloud SQL Spot Checks ────────────────────────────────────────────────────

@test "OpenTofu: Cloud SQL PostgreSQL instance created" {
    instance=$(tofu output -raw sql_instance_name 2>/dev/null)
    [ -n "$instance" ]
    run gcp_curl "${FLOCI_ENDPOINT}/sql/v1beta4/projects/${FLOCI_PROJECT}/instances/${instance}"
    assert_success
    assert_output --partial '"kind":"sql#instance"'
    assert_output --partial '"databaseVersion":"POSTGRES_18"'
    assert_output --partial '"state":"RUNNABLE"'
}

@test "OpenTofu: Cloud SQL database created" {
    instance=$(tofu output -raw sql_instance_name 2>/dev/null)
    database=$(tofu output -raw sql_database_name 2>/dev/null)
    [ -n "$instance" ]
    [ -n "$database" ]
    run gcp_curl "${FLOCI_ENDPOINT}/sql/v1beta4/projects/${FLOCI_PROJECT}/instances/${instance}/databases/${database}"
    assert_success
    assert_output --partial '"kind":"sql#database"'
    assert_output --partial '"name":"appdb"'
}

@test "OpenTofu: Cloud SQL user created" {
    instance=$(tofu output -raw sql_instance_name 2>/dev/null)
    user=$(tofu output -raw sql_user_name 2>/dev/null)
    [ -n "$instance" ]
    [ -n "$user" ]
    run gcp_curl "${FLOCI_ENDPOINT}/sql/v1beta4/projects/${FLOCI_PROJECT}/instances/${instance}/users/${user}"
    assert_success
    assert_output --partial '"kind":"sql#user"'
    assert_output --partial '"name":"app"'
}

# ── Cloud KMS Spot Checks ─────────────────────────────────────────────────────

@test "OpenTofu: KMS key ring created" {
    run gcp_curl "${FLOCI_ENDPOINT}/v1/projects/${FLOCI_PROJECT}/locations/${FLOCI_REGION:-us-central1}/keyRings/floci-compat-keyring-tofu"
    assert_success
    assert_output --partial 'floci-compat-keyring-tofu'
}

@test "OpenTofu: KMS crypto key created" {
    run gcp_curl "${FLOCI_ENDPOINT}/v1/projects/${FLOCI_PROJECT}/locations/${FLOCI_REGION:-us-central1}/keyRings/floci-compat-keyring-tofu/cryptoKeys/floci-compat-key-tofu"
    assert_success
    assert_output --partial 'floci-compat-key-tofu'
    assert_output --partial '"purpose":"ENCRYPT_DECRYPT"'
}

@test "OpenTofu: KMS crypto key keeps its rotation, destroy duration and labels" {
    run gcp_curl "${FLOCI_ENDPOINT}/v1/projects/${FLOCI_PROJECT}/locations/${FLOCI_REGION:-us-central1}/keyRings/floci-compat-keyring-tofu/cryptoKeys/floci-compat-key-tofu"
    assert_success
    assert_output --partial '"rotationPeriod":"7776000s"'
    assert_output --partial '"destroyScheduledDuration":"604800s"'
    assert_output --partial '"env":"compat-test"'
}

@test "OpenTofu: KMS crypto key plans no changes after apply" {
    run tofu plan -detailed-exitcode \
        -target=google_kms_crypto_key.compat \
        -var="endpoint=${FLOCI_ENDPOINT}" -var="project=${FLOCI_PROJECT}" \
        -input=false -no-color
    assert_success
}

@test "OpenTofu: KMS crypto key has a primary version" {
    result=$(gcp_curl "${FLOCI_ENDPOINT}/v1/projects/${FLOCI_PROJECT}/locations/${FLOCI_REGION:-us-central1}/keyRings/floci-compat-keyring-tofu/cryptoKeys/floci-compat-key-tofu/cryptoKeyVersions")
    [[ "$result" == *'"state":"ENABLED"'* ]]
}

# ── Service Usage Spot Checks ─────────────────────────────────────────────────

@test "OpenTofu: Service Usage project service enabled" {
    service=$(tofu output -raw enabled_service 2>/dev/null)
    [ "$service" = "run.googleapis.com" ]
    run gcp_curl "${FLOCI_ENDPOINT}/v1/projects/${FLOCI_PROJECT}/services/run.googleapis.com"
    assert_success
    assert_output --partial '"state":"ENABLED"'
}

@test "OpenTofu: Service Usage enabled services list includes run.googleapis.com" {
    run gcp_curl "${FLOCI_ENDPOINT}/v1/projects/${FLOCI_PROJECT}/services?filter=state:ENABLED"
    assert_success
    assert_output --partial 'run.googleapis.com'
}

# ── Resource Manager + Cloud Billing Spot Checks ─────────────────────────────

@test "OpenTofu: google_project created and ACTIVE" {
    run gcp_curl "${FLOCI_ENDPOINT}/v1/projects/floci-compat-proj-tofu"
    assert_success
    assert_output --partial '"projectId":"floci-compat-proj-tofu"'
    assert_output --partial '"lifecycleState":"ACTIVE"'
    assert_output --partial '"env":"compat"'
}

@test "OpenTofu: google_project number resolves to the project" {
    number=$(tofu output -raw created_project_number 2>/dev/null)
    [ -n "$number" ]
    run gcp_curl "${FLOCI_ENDPOINT}/v1/projects/${number}"
    assert_success
    assert_output --partial '"projectId":"floci-compat-proj-tofu"'
}

@test "OpenTofu: google_project billing account linked" {
    run gcp_curl "${FLOCI_ENDPOINT}/v1/projects/floci-compat-proj-tofu/billingInfo"
    assert_success
    assert_output --partial '"billingAccountName":"billingAccounts/000000-AAAAAA-BBBBBB"'
    assert_output --partial '"billingEnabled":true'
}

@test "OpenTofu: google_project plans no changes after apply" {
    run tofu plan -detailed-exitcode -target=google_project.compat \
        -var="endpoint=${FLOCI_ENDPOINT}" -var="project=${FLOCI_PROJECT}" \
        -input=false -no-color
    assert_success
}

# ── BigQuery Spot Checks ──────────────────────────────────────────────────────

@test "OpenTofu: BigQuery dataset keeps its default expirations" {
    result=$(gcp_curl "${FLOCI_ENDPOINT}/bigquery/v2/projects/${FLOCI_PROJECT}/datasets/floci_compat")
    [[ "$result" == *'"defaultTableExpirationMs":"7200000"'* ]]
    [[ "$result" == *'"defaultPartitionExpirationMs":"86400000"'* ]]
    [[ "$result" == *'"defaultCollation":"und:ci"'* ]]
}

@test "OpenTofu: BigQuery table keeps partitioning and clustering" {
    result=$(gcp_curl "${FLOCI_ENDPOINT}/bigquery/v2/projects/${FLOCI_PROJECT}/datasets/floci_compat/tables/events")
    [[ "$result" == *'"timePartitioning":{'* ]]
    [[ "$result" == *'"type":"DAY"'* ]]
    [[ "$result" == *'"field":"occurred_at"'* ]]
    [[ "$result" == *'"expirationMs":"86400000"'* ]]
    [[ "$result" == *'"clustering":{"fields":["user_id","kind"]}'* ]]
    [[ "$result" == *'"requirePartitionFilter":true'* ]]
}

@test "OpenTofu: BigQuery resources plan no changes after apply" {
    run tofu plan -detailed-exitcode \
        -target=google_bigquery_dataset.compat -target=google_bigquery_table.events \
        -var="endpoint=${FLOCI_ENDPOINT}" -var="project=${FLOCI_PROJECT}" \
        -input=false -no-color
    assert_success
}

# ── Cloud Tasks Spot Checks ───────────────────────────────────────────────────

@test "OpenTofu: Cloud Tasks queue stores every configured field" {
    result=$(gcp_curl "${FLOCI_ENDPOINT}/v2/projects/${FLOCI_PROJECT}/locations/${FLOCI_REGION:-us-central1}/queues/floci-compat-queue-tofu")
    [[ "$result" == *'"maxDispatchesPerSecond":100'* ]]
    [[ "$result" == *'"maxConcurrentDispatches":50'* ]]
    [[ "$result" == *'"maxAttempts":-1'* ]]
    [[ "$result" == *'"maxRetryDuration":"3024000s"'* ]]
    [[ "$result" == *'"minBackoff":"1s"'* ]]
    [[ "$result" == *'"maxBackoff":"86400s"'* ]]
    [[ "$result" == *'"maxDoublings":17'* ]]
    [[ "$result" == *'"service":"payment"'* ]]
    [[ "$result" == *'"samplingRatio":0.5'* ]]
}

@test "OpenTofu: Cloud Tasks queue plans no changes after apply" {
    run tofu plan -detailed-exitcode \
        -target=google_cloud_tasks_queue.compat \
        -var="endpoint=${FLOCI_ENDPOINT}" -var="project=${FLOCI_PROJECT}" \
        -input=false -no-color
    assert_success
}

# ── State Integrity ───────────────────────────────────────────────────────────

# ── Pub/Sub Spot Checks ───────────────────────────────────────────────────────

@test "OpenTofu: Pub/Sub topic created" {
    run gcp_curl "${FLOCI_ENDPOINT}/v1/projects/${FLOCI_PROJECT}/topics/floci-compat-topic-tofu"
    assert_success
    assert_output --partial 'floci-compat-topic-tofu'
}

@test "OpenTofu: Pub/Sub topic with a KMS key plans no changes after apply" {
    run tofu plan -detailed-exitcode \
        -target=google_pubsub_topic.compat \
        -var="endpoint=${FLOCI_ENDPOINT}" -var="project=${FLOCI_PROJECT}" \
        -input=false -no-color
    assert_success
}

@test "OpenTofu: Pub/Sub subscription created" {
    run gcp_curl "${FLOCI_ENDPOINT}/v1/projects/${FLOCI_PROJECT}/subscriptions/floci-compat-sub-tofu"
    assert_success
    assert_output --partial 'floci-compat-sub-tofu'
}

@test "OpenTofu: Pub/Sub schema created" {
    run gcp_curl "${FLOCI_ENDPOINT}/v1/projects/${FLOCI_PROJECT}/schemas/floci-compat-schema-tofu"
    assert_success
    assert_output --partial 'floci-compat-schema-tofu'
    assert_output --partial '"type":"AVRO"'
    assert_output --partial 'post_abbr'
}

@test "OpenTofu: Pub/Sub BigQuery subscription is ACTIVE" {
    run gcp_curl "${FLOCI_ENDPOINT}/v1/projects/${FLOCI_PROJECT}/subscriptions/floci-compat-bq-sub-tofu"
    assert_success
    assert_output --partial '"state":"ACTIVE"'
    assert_output --partial 'floci_compat.events'
}

@test "OpenTofu: Pub/Sub BigQuery subscription plans no changes after apply" {
    run tofu plan -detailed-exitcode \
        -target=google_pubsub_subscription.bigquery \
        -var="endpoint=${FLOCI_ENDPOINT}" -var="project=${FLOCI_PROJECT}" \
        -input=false -no-color
    assert_success
}

@test "OpenTofu: Pub/Sub schema IAM policy holds the viewer grant" {
    result=$(gcp_curl "${FLOCI_ENDPOINT}/v1/projects/${FLOCI_PROJECT}/schemas/floci-compat-schema-tofu:getIamPolicy")
    [[ "$result" == *'roles/pubsub.viewer'* ]]
    [[ "$result" == *'floci-compat-sa'* ]]
}

@test "OpenTofu: Pub/Sub topic keeps its schema settings" {
    run gcp_curl "${FLOCI_ENDPOINT}/v1/projects/${FLOCI_PROJECT}/topics/floci-compat-schema-topic-tofu"
    assert_success
    assert_output --partial 'schemas/floci-compat-schema-tofu"'
    assert_output --partial '"encoding":"JSON"'
}

# Both google_pubsub_topic_iam_member grants must survive the provider's
# read-modify-write; a frozen etag would let the second write clobber the first.
@test "OpenTofu: Pub/Sub topic IAM policy holds both member grants" {
    result=$(gcp_curl "${FLOCI_ENDPOINT}/v1/projects/${FLOCI_PROJECT}/topics/floci-compat-topic-tofu:getIamPolicy")
    [[ "$result" == *'roles/pubsub.publisher'* ]]
    [[ "$result" == *'roles/pubsub.viewer'* ]]
    [[ "$result" == *'floci-compat-sa-tofu@'* ]]
    [[ "$result" == *'user:compat-viewer@example.com'* ]]
}

@test "OpenTofu: Pub/Sub subscription IAM policy holds subscriber grant" {
    result=$(gcp_curl "${FLOCI_ENDPOINT}/v1/projects/${FLOCI_PROJECT}/subscriptions/floci-compat-sub-tofu:getIamPolicy")
    [[ "$result" == *'roles/pubsub.subscriber'* ]]
}

@test "OpenTofu: Pub/Sub topic policy does not leak subscription grant" {
    result=$(gcp_curl "${FLOCI_ENDPOINT}/v1/projects/${FLOCI_PROJECT}/topics/floci-compat-topic-tofu:getIamPolicy")
    [[ "$result" != *'roles/pubsub.subscriber'* ]]
}

@test "OpenTofu: Secret Manager IAM policy holds accessor grant" {
    result=$(gcp_curl "${FLOCI_ENDPOINT}/v1/projects/${FLOCI_PROJECT}/secrets/floci-compat-secret-tofu:getIamPolicy")
    [[ "$result" == *'roles/secretmanager.secretAccessor'* ]]
    [[ "$result" == *'floci-compat-sa-tofu@'* ]]
}

@test "OpenTofu: project IAM policy holds publisher grant" {
    result=$(gcp_curl -X POST -H 'Content-Type: application/json' -d '{}' "${FLOCI_ENDPOINT}/v1/projects/${FLOCI_PROJECT}:getIamPolicy")
    [[ "$result" == *'roles/pubsub.publisher'* ]]
    [[ "$result" == *'floci-compat-sa-tofu@'* ]]
}

@test "OpenTofu: all managed resources tracked in state" {
    count=$(tofu state list 2>/dev/null | wc -l | tr -d ' ')
    [ "$count" -ge 20 ]
}

@test "OpenTofu: Monitoring notification channel created and enabled" {
    run gcp_curl "${FLOCI_ENDPOINT}/v3/projects/${FLOCI_PROJECT}/notificationChannels"
    assert_success
    assert_output --partial '"displayName":"floci-compat-email-tofu"'
    assert_output --partial '"enabled":true'
}

@test "OpenTofu: Monitoring alert policy created with its channel and condition name" {
    run gcp_curl "${FLOCI_ENDPOINT}/v3/projects/${FLOCI_PROJECT}/alertPolicies"
    assert_success
    assert_output --partial '"displayName":"floci-compat-cpu-tofu"'
    assert_output --partial '/conditions/'
    assert_output --partial '"mimeType":"text/markdown"'
}

@test "OpenTofu: Monitoring alerting resources plan no changes after apply" {
    run tofu plan -detailed-exitcode \
        -target=google_monitoring_notification_channel.email -target=google_monitoring_alert_policy.cpu \
        -var="endpoint=${FLOCI_ENDPOINT}" -var="project=${FLOCI_PROJECT}" \
        -input=false -no-color
    assert_success
}

@test "OpenTofu: log-based counter metric created with its default unit" {
    run gcp_curl "${FLOCI_ENDPOINT}/v2/projects/${FLOCI_PROJECT}/metrics/floci_compat%2Ferrors_tofu"
    assert_success
    assert_output --partial '"name":"floci_compat/errors_tofu"'
    assert_output --partial '"unit":"1"'
    assert_output --partial '"type":"logging.googleapis.com/user/floci_compat/errors_tofu"'
}

@test "OpenTofu: log-based distribution metric keeps its bucket options" {
    run gcp_curl "${FLOCI_ENDPOINT}/v2/projects/${FLOCI_PROJECT}/metrics/floci_compat_latency_tofu"
    assert_success
    assert_output --partial '"valueType":"DISTRIBUTION"'
    assert_output --partial '"numFiniteBuckets":3'
}

@test "OpenTofu: log-based metrics plan no changes after apply" {
    run tofu plan -detailed-exitcode \
        -target=google_logging_metric.errors -target=google_logging_metric.latency \
        -var="endpoint=${FLOCI_ENDPOINT}" -var="project=${FLOCI_PROJECT}" \
        -input=false -no-color
    assert_success
}

@test "OpenTofu: Monitoring uptime check created with server defaults" {
    run gcp_curl "${FLOCI_ENDPOINT}/v3/projects/${FLOCI_PROJECT}/uptimeCheckConfigs"
    assert_success
    assert_output --partial '"displayName":"floci-compat-health-tofu"'
    assert_output --partial '"period":"300s"'
    assert_output --partial '"requestMethod":"GET"'
}

@test "OpenTofu: Monitoring uptime check plans no changes after apply" {
    run tofu plan -detailed-exitcode \
        -target=google_monitoring_uptime_check_config.health \
        -var="endpoint=${FLOCI_ENDPOINT}" -var="project=${FLOCI_PROJECT}" \
        -input=false -no-color
    assert_success
}

@test "OpenTofu: Cloud DNS zone created with name servers and default record sets" {
    run gcp_curl "${FLOCI_ENDPOINT}/dns/v1/projects/${FLOCI_PROJECT}/managedZones/floci-compat-zone-tofu"
    assert_success
    assert_output --partial '"dnsName":"floci-compat-tofu.example.com."'
    assert_output --partial '"visibility":"public"'
    assert_output --partial 'ns-cloud-a1.googledomains.com.'
}

@test "OpenTofu: Cloud DNS record sets created" {
    run gcp_curl "${FLOCI_ENDPOINT}/dns/v1/projects/${FLOCI_PROJECT}/managedZones/floci-compat-zone-tofu/rrsets"
    assert_success
    assert_output --partial '"name":"www.floci-compat-tofu.example.com.","type":"A","ttl":300,"rrdatas":["10.0.0.1","10.0.0.2"]'
    assert_output --partial '"name":"txt.floci-compat-tofu.example.com.","type":"TXT","ttl":60'
    assert_output --partial '"type":"SOA"'
}

@test "OpenTofu: Cloud DNS plans no changes after apply" {
    run tofu plan -detailed-exitcode \
        -target=google_dns_managed_zone.compat \
        -target=google_dns_record_set.www -target=google_dns_record_set.txt \
        -var="endpoint=${FLOCI_ENDPOINT}" -var="project=${FLOCI_PROJECT}" \
        -input=false -no-color
    assert_success
}

@test "OpenTofu: project organization policy set and read back without drift" {
    run gcp_curl -X POST -H 'Content-Type: application/json' \
        -d '{"constraint":"constraints/compute.disableSerialPortAccess"}' \
        "${FLOCI_ENDPOINT}/v1/projects/${FLOCI_PROJECT}:getOrgPolicy"
    assert_success
    assert_output --partial '"enforced":true'

    run tofu plan -detailed-exitcode \
        -target=google_project_organization_policy.serial_port \
        -var="endpoint=${FLOCI_ENDPOINT}" -var="project=${FLOCI_PROJECT}" \
        -input=false -no-color
    assert_success
}

@test "OpenTofu: auto mode network creates its regional subnets" {
    result=$(gcp_curl "${FLOCI_ENDPOINT}/compute/v1/projects/${FLOCI_PROJECT}/regions/europe-west1/subnetworks/floci-compat-auto-tofu")
    assert_equal "$(echo "$result" | jq -r '.ipCidrRange')" "10.132.0.0/20"
}

@test "OpenTofu: VPC network and subnet plan no changes after apply" {
    run tofu plan -detailed-exitcode \
        -target=google_compute_network.auto \
        -target=google_compute_network.vpc -target=google_compute_subnetwork.vpc \
        -var="endpoint=${FLOCI_ENDPOINT}" -var="project=${FLOCI_PROJECT}" \
        -input=false -no-color
    assert_success
}

@test "OpenTofu: Cloud Router, Cloud NAT and route plan no changes after apply" {
    run tofu plan -detailed-exitcode \
        -target=google_compute_router_nat.nat -target=google_compute_route.egress \
        -var="endpoint=${FLOCI_ENDPOINT}" -var="project=${FLOCI_PROJECT}" \
        -input=false -no-color
    assert_success
}

@test "OpenTofu: VPC network and subnet update in place" {
    subnet="${FLOCI_ENDPOINT}/compute/v1/projects/${FLOCI_PROJECT}/regions/${FLOCI_REGION:-us-central1}/subnetworks/floci-compat-subnet-tofu"
    before=$(gcp_curl "$subnet" | jq -r '.id')

    run tofu apply \
        -target=google_compute_network.auto \
        -target=google_compute_network.vpc -target=google_compute_subnetwork.vpc \
        -var="endpoint=${FLOCI_ENDPOINT}" -var="project=${FLOCI_PROJECT}" \
        -var="network_updated=true" \
        -input=false -auto-approve -no-color
    assert_success

    result=$(gcp_curl "$subnet")
    assert_equal "$(echo "$result" | jq -r '.id')" "$before"
    assert_equal "$(echo "$result" | jq -r '.ipCidrRange')" "10.60.0.0/23"
    assert_equal "$(echo "$result" | jq -r '.privateIpGoogleAccess')" "true"
    assert_equal "$(echo "$result" | jq -r '.allowSubnetCidrRoutesOverlap')" "true"
    assert_equal "$(echo "$result" | jq -r '.logConfig.flowSampling')" "0.7"
    assert_equal "$(echo "$result" | jq -r '.secondaryIpRanges[].rangeName')" "services"
    result=$(gcp_curl "${FLOCI_ENDPOINT}/compute/v1/projects/${FLOCI_PROJECT}/global/networks/floci-compat-vpc-tofu")
    assert_equal "$(echo "$result" | jq -r '.routingConfig.routingMode')" "GLOBAL"
    assert_equal "$(echo "$result" | jq -r '.mtu')" "1500"

    run tofu plan -detailed-exitcode \
        -target=google_compute_network.auto \
        -target=google_compute_network.vpc -target=google_compute_subnetwork.vpc \
        -var="endpoint=${FLOCI_ENDPOINT}" -var="project=${FLOCI_PROJECT}" \
        -var="network_updated=true" \
        -input=false -no-color
    assert_success
}

@test "OpenTofu: Cloud NAT updates in place" {
    router="${FLOCI_ENDPOINT}/compute/v1/projects/${FLOCI_PROJECT}/regions/${FLOCI_REGION:-us-central1}/routers/floci-compat-router-tofu"
    before=$(gcp_curl "$router" | jq -r '.id')

    run tofu apply \
        -target=google_compute_router_nat.nat -target=google_compute_route.egress \
        -var="endpoint=${FLOCI_ENDPOINT}" -var="project=${FLOCI_PROJECT}" \
        -var="nat_updated=true" \
        -input=false -auto-approve -no-color
    assert_success

    result=$(gcp_curl "$router")
    assert_equal "$(echo "$result" | jq -r '.id')" "$before"
    assert_equal "$(echo "$result" | jq -r '.bgp.asn')" "64514"
    assert_equal "$(echo "$result" | jq -r '.nats | length')" "1"
    assert_equal "$(echo "$result" | jq -r '.nats[0].natIps | length')" "2"
    assert_equal "$(echo "$result" | jq -r '.nats[0].minPortsPerVm')" "128"
    assert_equal "$(echo "$result" | jq -r '.nats[0].logConfig.filter')" "ALL"
    result=$(gcp_curl "${FLOCI_ENDPOINT}/compute/v1/projects/${FLOCI_PROJECT}/regions/${FLOCI_REGION:-us-central1}/addresses/floci-compat-nat-tofu-1")
    assert_equal "$(echo "$result" | jq -r '.status')" "IN_USE"

    run tofu plan -detailed-exitcode \
        -target=google_compute_router_nat.nat -target=google_compute_route.egress \
        -var="endpoint=${FLOCI_ENDPOINT}" -var="project=${FLOCI_PROJECT}" \
        -var="nat_updated=true" \
        -input=false -no-color
    assert_success
}

@test "OpenTofu: private services connection and peerings are active and update in place" {
    network="${FLOCI_ENDPOINT}/compute/v1/projects/${FLOCI_PROJECT}/global/networks/floci-compat-nat-tofu"
    result=$(gcp_curl "$network")
    assert_equal "$(echo "$result" | jq -r '[.peerings[].name] | sort | join(",")')" "floci-compat-nat-to-vpc-tofu,servicenetworking-googleapis-com"
    assert_equal "$(echo "$result" | jq -r '[.peerings[].state] | unique | join(",")')" "ACTIVE"

    run tofu plan -detailed-exitcode \
        -target=google_service_networking_connection.services \
        -target=google_compute_network_peering.nat_to_vpc -target=google_compute_network_peering.vpc_to_nat \
        -var="endpoint=${FLOCI_ENDPOINT}" -var="project=${FLOCI_PROJECT}" \
        -var="network_updated=true" \
        -input=false -no-color
    assert_success

    run tofu apply \
        -target=google_service_networking_connection.services \
        -target=google_compute_network_peering.nat_to_vpc -target=google_compute_network_peering.vpc_to_nat \
        -var="endpoint=${FLOCI_ENDPOINT}" -var="project=${FLOCI_PROJECT}" \
        -var="network_updated=true" \
        -var="connection_updated=true" \
        -input=false -auto-approve -no-color
    assert_success

    result=$(gcp_curl "${FLOCI_ENDPOINT}/v1/services/servicenetworking.googleapis.com/connections?network=projects/${FLOCI_PROJECT}/global/networks/floci-compat-nat-tofu")
    assert_equal "$(echo "$result" | jq -r '.connections[0].reservedPeeringRanges | length')" "2"
    result=$(gcp_curl "$network")
    assert_equal "$(echo "$result" | jq -r '.peerings[] | select(.name == "floci-compat-nat-to-vpc-tofu") | .exportCustomRoutes')" "true"

    run tofu plan -detailed-exitcode \
        -target=google_service_networking_connection.services \
        -target=google_compute_network_peering.nat_to_vpc -target=google_compute_network_peering.vpc_to_nat \
        -var="endpoint=${FLOCI_ENDPOINT}" -var="project=${FLOCI_PROJECT}" \
        -var="network_updated=true" \
        -var="connection_updated=true" \
        -input=false -no-color
    assert_success
}

@test "OpenTofu: HTTPS load balancer is created and updates in place" {
    global="${FLOCI_ENDPOINT}/compute/v1/projects/${FLOCI_PROJECT}/global"
    result=$(gcp_curl "$global/targetHttpsProxies/floci-compat-https-tofu")
    assert_equal "$(echo "$result" | jq -r '.sslCertificates[0] | split("/") | last')" "floci-compat-cert-tofu-0"
    assert_equal "$(gcp_curl "$global/forwardingRules/floci-compat-rule-tofu-443" | jq -r '.portRange')" "443-443"
    assert_equal "$(gcp_curl "$global/urlMaps/floci-compat-redirect-tofu" | jq -r '.defaultUrlRedirect.httpsRedirect')" "true"
    id=$(echo "$result" | jq -r '.id')

    run tofu plan -detailed-exitcode \
        -target=google_compute_global_forwarding_rule.https \
        -target=google_compute_managed_ssl_certificate.https -target=google_compute_ssl_policy.https \
        -target=google_compute_target_https_proxy.https -target=google_compute_target_http_proxy.redirect \
        -var="endpoint=${FLOCI_ENDPOINT}" -var="project=${FLOCI_PROJECT}" \
        -input=false -no-color
    assert_success

    run tofu apply \
        -target=google_compute_global_forwarding_rule.https \
        -target=google_compute_managed_ssl_certificate.https -target=google_compute_ssl_policy.https \
        -target=google_compute_target_https_proxy.https -target=google_compute_target_http_proxy.redirect \
        -var="endpoint=${FLOCI_ENDPOINT}" -var="project=${FLOCI_PROJECT}" \
        -var="balancer_updated=true" \
        -input=false -auto-approve -no-color
    assert_success

    result=$(gcp_curl "$global/targetHttpsProxies/floci-compat-https-tofu")
    assert_equal "$(echo "$result" | jq -r '.id')" "$id"
    assert_equal "$(echo "$result" | jq -r '.sslCertificates[0] | split("/") | last')" "floci-compat-cert-tofu-1"
    assert_equal "$(echo "$result" | jq -r '.urlMap | split("/") | last')" "floci-compat-routes-tofu-1"
    assert_equal "$(echo "$result" | jq -r '.quicOverride')" "ENABLE"
    assert_equal "$(gcp_curl "$global/sslPolicies/floci-compat-ssl-policy-tofu" | jq -r '.enabledFeatures | length')" "6"
    assert_equal "$(gcp_curl "$global/targetHttpProxies/floci-compat-http-tofu" | jq -r '.urlMap | split("/") | last')" "floci-compat-routes-tofu-0"

    run tofu plan -detailed-exitcode \
        -target=google_compute_global_forwarding_rule.https \
        -target=google_compute_managed_ssl_certificate.https -target=google_compute_ssl_policy.https \
        -target=google_compute_target_https_proxy.https -target=google_compute_target_http_proxy.redirect \
        -var="endpoint=${FLOCI_ENDPOINT}" -var="project=${FLOCI_PROJECT}" \
        -var="balancer_updated=true" \
        -input=false -no-color
    assert_success
}
