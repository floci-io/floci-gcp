#!/usr/bin/env bats
# Artifact Registry (gcloud artifacts repositories) integration tests

# describe reports encryption and size on stderr, so JSON output is read with run --separate-stderr.
bats_require_minimum_version 1.5.0

setup_file() {
    load 'test_helper/common-setup'
    export AR_REPOSITORY="images-$(date +%s)"
    export AR_LOCATION="us-west1"
    gcloud artifacts repositories create "$AR_REPOSITORY" --location="$AR_LOCATION" \
        --repository-format=docker --description="gcloud compat" >/dev/null 2>&1
}

teardown_file() {
    load 'test_helper/common-setup'
    gcloud artifacts repositories delete "$AR_REPOSITORY" --location="$AR_LOCATION" --quiet >/dev/null 2>&1 || true
}

setup() {
    load 'test_helper/common-setup'
}

@test "artifacts: created repository is described and listed" {
    run --separate-stderr gcloud artifacts repositories describe "$AR_REPOSITORY" --location="$AR_LOCATION" --format=json
    assert_success
    [ "$(json_get "$output" '.format')" = "DOCKER" ]
    [ "$(json_get "$output" '.mode')" = "STANDARD_REPOSITORY" ]
    [ "$(json_get "$output" '.registryUri')" = "${AR_LOCATION}-docker.pkg.dev/${CLOUDSDK_CORE_PROJECT}/${AR_REPOSITORY}" ]

    run gcloud_cmd artifacts repositories list --location="$AR_LOCATION" --format="value(name)"
    assert_success
    assert_output --partial "$AR_REPOSITORY"
}

@test "artifacts: a list filter keeps only what it names" {
    run gcloud_cmd artifacts repositories list --location="$AR_LOCATION" --format="value(name)" \
        --filter="name:${AR_REPOSITORY}"
    assert_success
    assert_output --partial "$AR_REPOSITORY"

    run gcloud_cmd artifacts repositories list --location="$AR_LOCATION" --format="value(name)" \
        --filter="name:no-such-repository"
    assert_success
    refute_output --partial "$AR_REPOSITORY"
}

@test "artifacts: pushed image is listed with its tag" {
    local registry="${AR_LOCATION}-docker.pkg.dev/${CLOUDSDK_CORE_PROJECT}/${AR_REPOSITORY}"
    local image="${FLOCI_GCP_ENDPOINT}/v2/${registry}/web"
    local type="application/vnd.oci.image.manifest.v1+json"
    local config_digest="sha256:$(printf '{}' | sha256sum | cut -d' ' -f1)"
    local upload
    upload="$(curl -sf -X POST -D - -o /dev/null "$image/blobs/uploads/" | tr -d '\r' | sed -n 's/^[Ll]ocation: //p')"
    curl -sf -X PUT -H 'Content-Type: application/octet-stream' -d '{}' \
        "${FLOCI_GCP_ENDPOINT}${upload}&digest=${config_digest}"
    curl -sf -X PUT -H "Content-Type: $type" -d '{"schemaVersion":2,"mediaType":"'"$type"'","layers":[],
        "config":{"mediaType":"application/vnd.oci.image.config.v1+json","digest":"'"$config_digest"'","size":2}}' \
        "$image/manifests/v1"

    run --separate-stderr gcloud artifacts docker images list "$registry" --include-tags --format=json
    assert_success
    [ "$(json_get "$output" '.[0].package')" = "$registry/web" ]
    [ "$(json_get "$output" '.[0].tags[0]')" = "v1" ]
}

@test "artifacts: update changes only what it names" {
    run gcloud_cmd artifacts repositories update "$AR_REPOSITORY" --location="$AR_LOCATION" --immutable-tags
    assert_success

    run --separate-stderr gcloud artifacts repositories describe "$AR_REPOSITORY" --location="$AR_LOCATION" --format=json
    assert_success
    [ "$(json_get "$output" '.dockerConfig.immutableTags')" = "true" ]
    [ "$(json_get "$output" '.description')" = "gcloud compat" ]
}

@test "artifacts: IAM binding is added to the repository" {
    run gcloud_cmd artifacts repositories add-iam-policy-binding "$AR_REPOSITORY" --location="$AR_LOCATION" \
        --member=user:compat@example.com --role=roles/artifactregistry.reader
    assert_success

    run gcloud_cmd artifacts repositories get-iam-policy "$AR_REPOSITORY" --location="$AR_LOCATION" --format=json
    assert_success
    assert_output --partial "roles/artifactregistry.reader"
    assert_output --partial "user:compat@example.com"
}

@test "artifacts: deleted repository is gone" {
    run gcloud_cmd artifacts repositories delete "$AR_REPOSITORY" --location="$AR_LOCATION" --quiet
    assert_success
    run gcloud_cmd artifacts repositories describe "$AR_REPOSITORY" --location="$AR_LOCATION"
    assert_failure
}
