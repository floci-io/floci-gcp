#!/usr/bin/env bats
# IAM Workload Identity Pools (gcloud iam workload-identity-pools) integration tests

setup() {
    load 'test_helper/common-setup'
    POOL="wif-pool-${RANDOM}${RANDOM}"
    OIDC_PROVIDER="wif-oidc-${RANDOM}${RANDOM}"
    AWS_PROVIDER="wif-aws-${RANDOM}${RANDOM}"
    # gcloud may preflight API enablement at serviceusage.googleapis.com. Point it at the
    # emulator and rely on the suite-wide prompt suppression so the command proceeds.
    export CLOUDSDK_API_ENDPOINT_OVERRIDES_SERVICEUSAGE="${FLOCI_GCP_ENDPOINT}/"
}

teardown() {
    if [ -n "${POOL:-}" ]; then
        gcloud_cmd iam workload-identity-pools delete "$POOL" --location=global --quiet \
            >/dev/null 2>&1 || true
    fi
}

@test "wif: create pool and describe it" {
    run gcloud_cmd iam workload-identity-pools create "$POOL" --location=global \
        --display-name="gcloud wif pool" --description="created by bats"
    assert_success

    run gcloud_cmd iam workload-identity-pools describe "$POOL" --location=global \
        --format="value(state,displayName,description)"
    assert_success
    assert_output --partial "ACTIVE"
    assert_output --partial "gcloud wif pool"
    assert_output --partial "created by bats"
}

@test "wif: pool appears in list" {
    gcloud_cmd iam workload-identity-pools create "$POOL" --location=global >/dev/null

    run gcloud_cmd iam workload-identity-pools list --location=global --format="value(name)"
    assert_success
    assert_output --partial "workloadIdentityPools/$POOL"
}

@test "wif: create OIDC provider and describe it" {
    gcloud_cmd iam workload-identity-pools create "$POOL" --location=global >/dev/null

    run gcloud_cmd iam workload-identity-pools providers create-oidc "$OIDC_PROVIDER" \
        --location=global --workload-identity-pool="$POOL" \
        --issuer-uri="https://example.com" --allowed-audiences="floci-gcloud-aud" \
        --attribute-mapping="google.subject=assertion.sub"
    assert_success

    run gcloud_cmd iam workload-identity-pools providers describe "$OIDC_PROVIDER" \
        --location=global --workload-identity-pool="$POOL" \
        --format="value(state,oidc.issuerUri,oidc.allowedAudiences)"
    assert_success
    assert_output --partial "ACTIVE"
    assert_output --partial "https://example.com"
    assert_output --partial "floci-gcloud-aud"
}

@test "wif: create AWS provider and describe it" {
    gcloud_cmd iam workload-identity-pools create "$POOL" --location=global >/dev/null

    run gcloud_cmd iam workload-identity-pools providers create-aws "$AWS_PROVIDER" \
        --location=global --workload-identity-pool="$POOL" --account-id="123456789012"
    assert_success

    run gcloud_cmd iam workload-identity-pools providers describe "$AWS_PROVIDER" \
        --location=global --workload-identity-pool="$POOL" \
        --format="value(state,aws.accountId)"
    assert_success
    assert_output --partial "ACTIVE"
    assert_output --partial "123456789012"
}

@test "wif: provider appears in list" {
    gcloud_cmd iam workload-identity-pools create "$POOL" --location=global >/dev/null
    gcloud_cmd iam workload-identity-pools providers create-oidc "$OIDC_PROVIDER" \
        --location=global --workload-identity-pool="$POOL" \
        --issuer-uri="https://example.com" --allowed-audiences="floci-gcloud-aud" \
        --attribute-mapping="google.subject=assertion.sub" >/dev/null

    run gcloud_cmd iam workload-identity-pools providers list --location=global \
        --workload-identity-pool="$POOL" --format="value(name)"
    assert_success
    assert_output --partial "providers/$OIDC_PROVIDER"
}
