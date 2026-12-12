#!/usr/bin/env bats
# Pub/Sub (gcloud pubsub) integration tests

setup() {
    load 'test_helper/common-setup'
    TOPIC="$(unique_name gcloud-topic)"
    SUB="$(unique_name gcloud-sub)"
    gcloud_cmd pubsub topics create "$TOPIC" >/dev/null
    gcloud_cmd pubsub subscriptions create "$SUB" --topic="$TOPIC" >/dev/null
}

teardown() {
    gcloud_cmd pubsub subscriptions delete "$SUB" --quiet >/dev/null 2>&1 || true
    gcloud_cmd pubsub topics delete "$TOPIC" --quiet >/dev/null 2>&1 || true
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

@test "pubsub: a retry policy with one delay gets the default for the other" {
    run gcloud_cmd pubsub subscriptions update "$SUB" --min-retry-delay=15s
    assert_success

    run gcloud_cmd pubsub subscriptions describe "$SUB" \
        --format="value(retryPolicy.minimumBackoff,retryPolicy.maximumBackoff)"
    assert_success
    assert_output --partial "15s"
    assert_output --partial "600s"
}
