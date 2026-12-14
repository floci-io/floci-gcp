#!/usr/bin/env bats
# Cloud DNS (gcloud dns) integration tests

setup_file() {
    load 'test_helper/common-setup'
    export ZONE="$(unique_name gcloud-zone)"
    export DOMAIN="${ZONE}.example.com."
    gcloud dns managed-zones create "$ZONE" --dns-name="$DOMAIN" \
        --description="gcloud compat zone" --labels=env=compat >/dev/null 2>&1
}

teardown_file() {
    load 'test_helper/common-setup'
    gcloud dns managed-zones delete "$ZONE" >/dev/null 2>&1 || true
}

setup() {
    load 'test_helper/common-setup'
}

@test "dns: managed zone appears in list" {
    run gcloud_cmd dns managed-zones list --format="value(name,dnsName,visibility)"
    assert_success
    assert_output --partial "${ZONE}"
    assert_output --partial "${DOMAIN}"
    assert_output --partial "public"
}

@test "dns: describe reports the name servers and a numeric id" {
    run gcloud_cmd dns managed-zones describe "$ZONE" --format=json
    assert_success
    assert_output --partial '"ns-cloud-a1.googledomains.com."'
    [[ "$(json_get "$output" '.id')" =~ ^[0-9]+$ ]]
    [ "$(json_get "$output" '.labels.env')" = "compat" ]
}

@test "dns: a new zone lists its NS and SOA record sets" {
    run gcloud_cmd dns record-sets list --zone="$ZONE" --format="value(type)"
    assert_success
    assert_line "NS"
    assert_line "SOA"
}

@test "dns: record-sets create, update, describe and delete" {
    run gcloud_cmd dns record-sets create "www.${DOMAIN}" --zone="$ZONE" --type=A --ttl=300 \
        --rrdatas=10.0.0.1
    assert_success

    run gcloud_cmd dns record-sets create "www.${DOMAIN}" --zone="$ZONE" --type=A --ttl=300 \
        --rrdatas=10.0.0.9
    assert_failure
    assert_output --partial "already exists"

    run gcloud_cmd dns record-sets update "www.${DOMAIN}" --zone="$ZONE" --type=A --ttl=60 \
        --rrdatas=10.0.0.2,10.0.0.3
    assert_success

    run gcloud_cmd dns record-sets describe "www.${DOMAIN}" --zone="$ZONE" --type=A \
        --format="value(ttl,rrdatas)"
    assert_success
    assert_output --partial "60"
    assert_output --partial "10.0.0.2"

    run gcloud_cmd dns record-sets delete "www.${DOMAIN}" --zone="$ZONE" --type=A
    assert_success

    run gcloud_cmd dns record-sets describe "www.${DOMAIN}" --zone="$ZONE" --type=A
    assert_failure
}

@test "dns: a transaction adds and removes record sets in one change" {
    local tx="${BATS_TEST_TMPDIR}/transaction.yaml"
    gcloud dns record-sets create "old.${DOMAIN}" --zone="$ZONE" --type=A --ttl=300 \
        --rrdatas=10.0.1.1 >/dev/null 2>&1

    run gcloud_cmd dns record-sets transaction start --zone="$ZONE" --transaction-file="$tx"
    assert_success
    run gcloud_cmd dns record-sets transaction add --zone="$ZONE" --transaction-file="$tx" \
        --name="txt.${DOMAIN}" --type=TXT --ttl=300 "hello world"
    assert_success
    run gcloud_cmd dns record-sets transaction remove --zone="$ZONE" --transaction-file="$tx" \
        --name="old.${DOMAIN}" --type=A --ttl=300 10.0.1.1
    assert_success
    run gcloud_cmd dns record-sets transaction execute --zone="$ZONE" --transaction-file="$tx"
    assert_success

    run gcloud_cmd dns record-sets list --zone="$ZONE" --format="value(name,type)"
    assert_success
    assert_output --partial "txt.${DOMAIN}"
    refute_output --partial "old.${DOMAIN}"

    run gcloud_cmd dns record-sets changes list --zone="$ZONE" --format="value(status)"
    assert_success
    refute_output --partial "pending"
}

@test "dns: a zone with records is not deleted until they are gone" {
    run gcloud_cmd dns managed-zones delete "$ZONE"
    assert_failure
    assert_output --partial "cannot be deleted"

    run gcloud_cmd dns record-sets delete "txt.${DOMAIN}" --zone="$ZONE" --type=TXT
    assert_success
}

@test "dns: managed-zones update changes the description and labels" {
    run gcloud_cmd dns managed-zones update "$ZONE" --description="updated" --update-labels=team=dns
    assert_success

    run gcloud_cmd dns managed-zones describe "$ZONE" --format="value(description,labels.team)"
    assert_success
    assert_output --partial "updated"
    assert_output --partial "dns"
}
