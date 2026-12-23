#!/usr/bin/env bats
# Cloud FTP (gcloud alpha storage ftp) integration tests

setup_file() {
    load 'test_helper/common-setup'
    export FTP_SERVER="sftp-$(date +%s)"
    export FTP_LOCATION="us-west1"
    gcloud alpha storage ftp servers create "$FTP_SERVER" --location="$FTP_LOCATION" \
        --display-name="gcloud compat" --access-type=EXTERNAL \
        --allowed-cidr-blocks=10.0.0.0/8 >/dev/null 2>&1
}

teardown_file() {
    load 'test_helper/common-setup'
    gcloud alpha storage ftp users delete alice --server="$FTP_SERVER" \
        --location="$FTP_LOCATION" >/dev/null 2>&1 || true
    gcloud alpha storage ftp servers delete "$FTP_SERVER" --location="$FTP_LOCATION" >/dev/null 2>&1 || true
}

setup() {
    load 'test_helper/common-setup'
}

@test "ftp: created server is described and listed" {
    run gcloud_cmd alpha storage ftp servers describe "$FTP_SERVER" --location="$FTP_LOCATION" --format=json
    assert_success
    [ "$(json_get "$output" '.state')" = "ACTIVE" ]
    [ "$(json_get "$output" '.externalConfig.allowedCidrBlocks[0]')" = "10.0.0.0/8" ]

    run gcloud_cmd alpha storage ftp servers list --location="$FTP_LOCATION" --format="value(name)"
    assert_success
    assert_output --partial "$FTP_SERVER"
}

@test "ftp: update changes only what it names" {
    run gcloud_cmd alpha storage ftp servers update "$FTP_SERVER" --location="$FTP_LOCATION" \
        --allowed-cidr-blocks=172.16.0.0/12
    assert_success

    run gcloud_cmd alpha storage ftp servers describe "$FTP_SERVER" --location="$FTP_LOCATION" --format=json
    assert_success
    [ "$(json_get "$output" '.externalConfig.allowedCidrBlocks[0]')" = "172.16.0.0/12" ]
    [ "$(json_get "$output" '.displayName')" = "gcloud compat" ]
}

@test "ftp: stop and start change the state" {
    run gcloud_cmd alpha storage ftp servers stop "$FTP_SERVER" --location="$FTP_LOCATION"
    assert_success
    run gcloud_cmd alpha storage ftp servers describe "$FTP_SERVER" --location="$FTP_LOCATION" --format="value(state)"
    assert_output --partial "STOPPED"

    run gcloud_cmd alpha storage ftp servers start "$FTP_SERVER" --location="$FTP_LOCATION"
    assert_success
    run gcloud_cmd alpha storage ftp servers describe "$FTP_SERVER" --location="$FTP_LOCATION" --format="value(state)"
    assert_output --partial "ACTIVE"
}

@test "ftp: a user keeps its server from being deleted" {
    local credentials="${BATS_TEST_TMPDIR}/credentials.json"
    echo '[{"credentialName":"key","credentialType":"PUBLIC_KEY","sshPublicKeyBody":"ssh-ed25519 AAAA"}]' > "$credentials"
    run gcloud_cmd alpha storage ftp users create alice --server="$FTP_SERVER" --location="$FTP_LOCATION" \
        --customer-service-account=sftp@test-project.iam.gserviceaccount.com \
        --user-credentials-from-file="$credentials" \
        --storage-directory-mapping=bucket=compat,directory=/in,permission=READ_ONLY
    assert_success

    run gcloud_cmd alpha storage ftp users describe alice --server="$FTP_SERVER" --location="$FTP_LOCATION" --format=json
    assert_success
    [ "$(json_get "$output" '.username')" = "alice" ]
    [ "$(json_get "$output" '.storageDirectoryMappings[0].directory')" = "/in" ]

    run gcloud_cmd alpha storage ftp servers delete "$FTP_SERVER" --location="$FTP_LOCATION"
    assert_failure

    run gcloud_cmd alpha storage ftp users delete alice --server="$FTP_SERVER" --location="$FTP_LOCATION"
    assert_success
    run gcloud_cmd alpha storage ftp servers delete "$FTP_SERVER" --location="$FTP_LOCATION"
    assert_success
    run gcloud_cmd alpha storage ftp servers describe "$FTP_SERVER" --location="$FTP_LOCATION"
    assert_failure
}
