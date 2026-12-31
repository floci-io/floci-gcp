#!/usr/bin/env bats
# Pub/Sub (gcloud pubsub) integration tests

setup() {
    load 'test_helper/common-setup'
    TOPIC="$(unique_name gcloud-topic)"
    SUB="$(unique_name gcloud-sub)"
    SCHEMA="$(unique_name gcloud-schema)"
    gcloud_cmd pubsub topics create "$TOPIC" >/dev/null
    gcloud_cmd pubsub subscriptions create "$SUB" --topic="$TOPIC" >/dev/null
}

teardown() {
    gcloud_cmd pubsub subscriptions delete "$SUB" --quiet >/dev/null 2>&1 || true
    gcloud_cmd pubsub topics delete "$TOPIC" --quiet >/dev/null 2>&1 || true
    gcloud_cmd pubsub schemas delete "$SCHEMA" --quiet >/dev/null 2>&1 || true
}

@test "pubsub: topic lists its subscriptions" {
    run gcloud_cmd pubsub topics list-subscriptions "$TOPIC"
    assert_success
    assert_output --partial "subscriptions/${SUB}"
}

@test "pubsub: detach-subscription marks the subscription detached" {
    run gcloud_cmd pubsub topics detach-subscription "$SUB"
    assert_success

    run gcloud_cmd pubsub subscriptions describe "$SUB" --format="value(detached)"
    assert_success
    assert_output --partial "True"
}

@test "pubsub: modify-push-config sets the push endpoint" {
    run gcloud_cmd pubsub subscriptions modify-push-config "$SUB" \
        --push-endpoint="http://127.0.0.1:1/hook"
    assert_success

    run gcloud_cmd pubsub subscriptions describe "$SUB" --format="value(pushConfig.pushEndpoint)"
    assert_success
    assert_output --partial "http://127.0.0.1:1/hook"
}

@test "pubsub: modify-push-config without a wrapper keeps the write metadata flag" {
    run gcloud_cmd pubsub subscriptions modify-push-config "$SUB" \
        --push-endpoint="http://127.0.0.1:1/hook" --push-no-wrapper --push-no-wrapper-write-metadata
    assert_success

    run gcloud_cmd pubsub subscriptions describe "$SUB" --format="value(pushConfig.noWrapper.writeMetadata)"
    assert_success
    assert_output --partial "True"
}

@test "pubsub: a retry policy with one delay gets the default for the other" {
    run gcloud_cmd pubsub subscriptions update "$SUB" --min-retry-delay=15s
    assert_success

    run gcloud_cmd pubsub subscriptions describe "$SUB" \
        --format="value(retryPolicy.minimumBackoff,retryPolicy.maximumBackoff)"
    assert_success
    assert_output --partial "15s"
    assert_output --partial "600s"
}

@test "pubsub: schema is created, described, listed and deleted" {
    local definition
    definition='{"type": "record", "name": "State", "fields": [{"name": "name", "type": "string"}]}'

    run gcloud_cmd pubsub schemas create "$SCHEMA" --type=avro --definition="$definition"
    assert_success

    run gcloud_cmd pubsub schemas describe "$SCHEMA" --format="value(name,type,definition)"
    assert_success
    assert_output --partial "schemas/${SCHEMA}"
    assert_output --partial "AVRO"
    assert_output --partial '"name": "State"'

    run gcloud_cmd pubsub schemas list --format="value(name)"
    assert_success
    assert_output --partial "${SCHEMA}"

    run gcloud_cmd pubsub schemas delete "$SCHEMA" --quiet
    assert_success

    run gcloud_cmd pubsub schemas describe "$SCHEMA"
    assert_failure
    assert_output --partial "NOT_FOUND"
}

@test "pubsub: schema revisions are committed, listed, rolled back and deleted" {
    local first second third
    gcloud_cmd pubsub schemas create "$SCHEMA" --type=avro \
        --definition='{"type": "record", "name": "State", "fields": [{"name": "name", "type": "string"}]}' >/dev/null
    first="$(gcloud_cmd pubsub schemas describe "$SCHEMA" --format="value(revisionId)")"

    run gcloud_cmd pubsub schemas commit "$SCHEMA" --type=avro \
        --definition='{"type": "record", "name": "State", "fields": [{"name": "name", "type": "string"}, {"name": "population", "type": "long", "default": 0}]}'
    assert_success
    second="$(gcloud_cmd pubsub schemas describe "$SCHEMA" --format="value(revisionId)")"
    [ "$first" != "$second" ]

    # gcloud reports a refused commit and still exits with 0.
    run gcloud_cmd pubsub schemas commit "$SCHEMA" --type=avro --definition='"string"'
    assert_output --partial "Types do not match."

    run gcloud_cmd pubsub schemas list-revisions "$SCHEMA" --format="value(revisionId)"
    assert_success
    assert_line --index 0 "$second"
    assert_line --index 1 "$first"

    run gcloud_cmd pubsub schemas rollback "$SCHEMA" --revision-id="$first"
    assert_success
    third="$(gcloud_cmd pubsub schemas describe "$SCHEMA" --format="value(revisionId)")"
    [ "$third" != "$second" ]

    run gcloud_cmd pubsub schemas delete-revision "${SCHEMA}@${third}" --quiet
    assert_success

    run gcloud_cmd pubsub schemas describe "$SCHEMA" --format="value(revisionId)"
    assert_success
    assert_output "$second"
}

@test "pubsub: schema and message are validated" {
    local definition
    definition='{"type": "record", "name": "State", "fields": [{"name": "name", "type": "string"}]}'
    gcloud_cmd pubsub schemas create "$SCHEMA" --type=avro --definition="$definition" >/dev/null

    run gcloud_cmd pubsub schemas validate-schema --type=avro --definition="$definition"
    assert_success

    run gcloud_cmd pubsub schemas validate-schema --type=avro --definition='{"type": "record"'
    assert_failure
    assert_output --partial "AVRO schema definition is not valid"

    run gcloud_cmd pubsub schemas validate-message --message-encoding=json \
        --message='{"name": "Alaska"}' --schema-name="$SCHEMA"
    assert_success

    run gcloud_cmd pubsub schemas validate-message --message-encoding=json \
        --message='{}' --type=avro --definition="$definition"
    assert_failure
    assert_output --partial "Field was not found in JSON object: name"
}

@test "pubsub: topic with a schema checks what is published" {
    # The topic and the subscription of the setup are made again, so the teardown deletes them.
    gcloud_cmd pubsub subscriptions delete "$SUB" --quiet >/dev/null
    gcloud_cmd pubsub topics delete "$TOPIC" --quiet >/dev/null
    gcloud_cmd pubsub schemas create "$SCHEMA" --type=avro \
        --definition='{"type": "record", "name": "State", "fields": [{"name": "name", "type": "string"}]}' >/dev/null

    run gcloud_cmd pubsub topics create "$TOPIC" --schema="$SCHEMA" --message-encoding=json
    assert_success

    run gcloud_cmd pubsub topics describe "$TOPIC" --format="value(schemaSettings.schema,schemaSettings.encoding)"
    assert_success
    assert_output --partial "schemas/${SCHEMA}"
    assert_output --partial "JSON"

    gcloud_cmd pubsub subscriptions create "$SUB" --topic="$TOPIC" >/dev/null
    run gcloud_cmd pubsub topics publish "$TOPIC" --message='{"name": "Alaska"}'
    assert_success

    run gcloud_cmd pubsub topics publish "$TOPIC" --message='{"name": 5}'
    assert_failure
    assert_output --partial "Message failed schema validation"

    run gcloud_cmd pubsub subscriptions pull "$SUB" --auto-ack --format="json(message.attributes)"
    assert_success
    assert_output --partial '"googclient_schemaencoding": "JSON"'
    assert_output --partial "schemas/${SCHEMA}"
    assert_output --partial "googclient_schemarevisionid"

    run gcloud_cmd pubsub topics update "$TOPIC" --message-encoding=binary --schema="$SCHEMA"
    assert_success
    run gcloud_cmd pubsub topics describe "$TOPIC" --format="value(schemaSettings.encoding)"
    assert_output --partial "BINARY"

    run gcloud_cmd pubsub topics update "$TOPIC" --clear-schema-settings
    assert_success
    run gcloud_cmd pubsub topics describe "$TOPIC" --format="json(schemaSettings)"
    assert_success
    refute_output --partial "schemas/${SCHEMA}"
}
