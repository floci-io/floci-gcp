package io.floci.gcp.services.pubsub;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.json.JsonPath;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.anEmptyMap;
import static org.hamcrest.Matchers.anyOf;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.startsWith;

@QuarkusTest
class PubSubRestIntegrationTest {

    @Inject
    PubSubService service;

    @Test
    void terraformStylePubSubRestCrudAndPublishPullWork() {
        String project = "pubsub-rest-it";
        String topic = "orders-events";
        String subscription = "orders-events-to-bigquery";
        String topicName = "projects/" + project + "/topics/" + topic;
        String subscriptionName = "projects/" + project + "/subscriptions/" + subscription;

        given()
                .contentType("application/json")
                .body("""
                        {
                          "labels": {"app": "orders", "env": "local"},
                          "messageRetentionDuration": "604800s"
                        }
                        """)
                .when().put("/v1/projects/" + project + "/topics/" + topic)
                .then()
                .statusCode(200)
                .body("name", equalTo(topicName))
                .body("labels.app", equalTo("orders"))
                .body("messageRetentionDuration", equalTo("604800s"));

        given()
                .when().get("/v1/projects/" + project + "/topics")
                .then()
                .statusCode(200)
                .body("topics.name", hasItem(topicName));

        given()
                .contentType("application/json")
                .body("""
                        {
                          "topic": {
                            "labels": {"app": "orders", "env": "patched"},
                            "messageRetentionDuration": "1200s"
                          },
                          "updateMask": "labels,messageRetentionDuration"
                        }
                        """)
                .when().patch("/v1/projects/" + project + "/topics/" + topic)
                .then()
                .statusCode(200)
                .body("labels.env", equalTo("patched"))
                .body("messageRetentionDuration", equalTo("1200s"));

        createTable(project, "orders_analytics", "order_events", ORDER_COLUMNS);
        createTable(project, "orders_analytics", "order_events_v2", ORDER_COLUMNS);
        given()
                .contentType("application/json")
                .body("""
                        {
                          "topic": "%s",
                          "ackDeadlineSeconds": 10,
                          "messageRetentionDuration": "604800s",
                          "labels": {"app": "orders", "sink": "bigquery"},
                          "bigqueryConfig": {
                            "table": "%s.orders_analytics.order_events",
                            "useTableSchema": true,
                            "writeMetadata": false,
                            "dropUnknownFields": true
                          }
                        }
                        """.formatted(topicName, project))
                .when().put("/v1/projects/" + project + "/subscriptions/" + subscription)
                .then()
                .statusCode(200)
                .body("name", equalTo(subscriptionName))
                .body("topic", equalTo(topicName))
                .body("ackDeadlineSeconds", equalTo(10))
                .body("labels.sink", equalTo("bigquery"))
                .body("$", not(hasKey("pushConfig")))
                .body("bigqueryConfig.table", equalTo(project + ".orders_analytics.order_events"))
                .body("bigqueryConfig.state", equalTo("ACTIVE"));

        given()
                .contentType("application/json")
                .queryParam("updateMask", "labels,ackDeadlineSeconds")
                .body("""
                        {"subscription": {
                          "ackDeadlineSeconds": 20,
                          "labels": {"app": "orders", "sink": "worker"}
                        }}
                        """)
                .when().patch("/v1/projects/" + project + "/subscriptions/" + subscription)
                .then()
                .statusCode(200)
                .body("ackDeadlineSeconds", equalTo(20))
                .body("labels.sink", equalTo("worker"))
                .body("bigqueryConfig.table", equalTo(project + ".orders_analytics.order_events"));

        given()
                .contentType("application/json")
                .body("""
                        {
                          "subscription": {
                            "ackDeadlineSeconds": 30,
                            "labels": {"app": "orders", "sink": "canonical"},
                            "retainAckedMessages": true,
                            "bigqueryConfig": {
                              "table": "%s.orders_analytics.order_events_v2",
                              "useTableSchema": true
                            }
                          },
                          "updateMask": "ackDeadlineSeconds,labels,retainAckedMessages,bigqueryConfig"
                        }
                        """.formatted(project))
                .when().patch("/v1/projects/" + project + "/subscriptions/" + subscription)
                .then()
                .statusCode(200)
                .body("ackDeadlineSeconds", equalTo(30))
                .body("labels.sink", equalTo("canonical"))
                .body("retainAckedMessages", equalTo(true))
                .body("bigqueryConfig.table", equalTo(project + ".orders_analytics.order_events_v2"))
                .body("bigqueryConfig.state", equalTo("ACTIVE"));

        String payload = Base64.getEncoder().encodeToString("hello from rest".getBytes());
        given()
                .urlEncodingEnabled(false)
                .contentType("application/json")
                .body("""
                        {
                          "messages": [
                            {"data": "%s", "attributes": {"event_type": "created"}}
                          ]
                        }
                        """.formatted(payload))
                .when().post("/v1/projects/" + project + "/topics/" + topic + ":publish")
                .then()
                .statusCode(200)
                .body("messageIds.size()", equalTo(1));

        String ackId = given()
                .urlEncodingEnabled(false)
                .contentType("application/json")
                .body("{\"maxMessages\": 1}")
                .when().post("/v1/projects/" + project + "/subscriptions/" + subscription + ":pull")
                .then()
                .statusCode(200)
                .body("receivedMessages.size()", equalTo(1))
                .body("receivedMessages[0].message.data", equalTo(payload))
                .body("receivedMessages[0].message.attributes.event_type", equalTo("created"))
                .extract().path("receivedMessages[0].ackId");

        given()
                .urlEncodingEnabled(false)
                .contentType("application/json")
                .body("{\"ackIds\": [\"" + ackId + "\"]}")
                .when().post("/v1/projects/" + project + "/subscriptions/" + subscription + ":acknowledge")
                .then()
                .statusCode(200)
                .body("$", anEmptyMap());

        given()
                .when().get("/v1/projects/" + project + "/subscriptions")
                .then()
                .statusCode(200)
                .body("subscriptions.name", hasItem(subscriptionName));

        given()
                .when().delete("/v1/projects/" + project + "/subscriptions/" + subscription)
                .then()
                .statusCode(200)
                .body("$", anEmptyMap());

        given()
                .when().delete("/v1/projects/" + project + "/topics/" + topic)
                .then()
                .statusCode(200)
                .body("$", anEmptyMap());
    }

    @Test
    void topicMessageStoragePolicyIsReturnedOnCreateGetAndList() {
        String base = "/v1/projects/pubsub-rest-storage-policy";
        String topicName = "projects/pubsub-rest-storage-policy/topics/regional";

        given().contentType("application/json")
                .body("""
                        {"messageStoragePolicy": {"allowedPersistenceRegions": ["us-central1", "us-east1"],
                          "enforceInTransit": true}}
                        """)
                .when().put(base + "/topics/regional")
                .then().statusCode(200)
                .body("messageStoragePolicy.allowedPersistenceRegions", equalTo(List.of("us-central1", "us-east1")))
                .body("messageStoragePolicy.enforceInTransit", equalTo(true));

        given().when().get(base + "/topics/regional")
                .then().statusCode(200)
                .body("messageStoragePolicy.allowedPersistenceRegions", equalTo(List.of("us-central1", "us-east1")))
                .body("messageStoragePolicy.enforceInTransit", equalTo(true));

        given().when().get(base + "/topics")
                .then().statusCode(200)
                .body("topics.find { it.name == '" + topicName + "' }.messageStoragePolicy.allowedPersistenceRegions",
                        equalTo(List.of("us-central1", "us-east1")));

        given().contentType("application/json").body("{}").when().put(base + "/topics/plain")
                .then().statusCode(200)
                .body("$", not(hasKey("messageStoragePolicy")));
    }

    @Test
    void topicKmsKeyNameIsReturnedAndChangedOnlyByItsMask() {
        String base = "/v1/projects/pubsub-rest-topic-kms";
        String key = "projects/pubsub-rest-topic-kms/locations/us-central1/keyRings/ring/cryptoKeys/key";
        given().contentType("application/json").body("{\"kmsKeyName\": \"" + key + "\"}")
                .when().put(base + "/topics/topic").then().statusCode(200).body("kmsKeyName", equalTo(key));
        given().when().get(base + "/topics").then().statusCode(200).body("topics[0].kmsKeyName", equalTo(key));

        given().contentType("application/json")
                .body("{\"topic\": {\"kmsKeyName\": \"key\", \"labels\": {\"a\": \"b\"}}, \"updateMask\": \"labels\"}")
                .when().patch(base + "/topics/topic").then().statusCode(200).body("kmsKeyName", equalTo(key));
        given().contentType("application/json")
                .body("{\"topic\": {\"kmsKeyName\": \"" + key + "2\"}, \"updateMask\": \"kmsKeyName\"}")
                .when().patch(base + "/topics/topic").then().statusCode(200).body("kmsKeyName", equalTo(key + "2"));
        given().contentType("application/json")
                .body("{\"topic\": {\"kmsKeyName\": \"\"}, \"updateMask\": \"kmsKeyName\"}")
                .when().patch(base + "/topics/topic").then().statusCode(200).body("$", not(hasKey("kmsKeyName")));
        given().contentType("application/json").body("{\"kmsKeyName\": \"\"}")
                .when().put(base + "/topics/plain").then().statusCode(200).body("$", not(hasKey("kmsKeyName")));
    }

    // The texts of real Pub/Sub.
    @Test
    void topicKmsKeyNameOfAWrongTypeOrFormIsRefused() {
        String base = "/v1/projects/pubsub-rest-topic-kms-bad";
        given().contentType("application/json").body("{}").when().put(base + "/topics/topic").then().statusCode(200);
        Map.of("5", "Invalid value at '%skms_key_name' (TYPE_STRING), 5",
                "{}", "Invalid value%s (kms_key_name), Starting an object on a scalar field",
                "[]", "Invalid JSON payload received. Unknown name \"kmsKeyName\"%s: Proto field is not repeating,"
                        + " cannot start list.",
                "\"key\"", "The provided resource name for a Cloud KMS CryptoKey was invalid. This is expected to be in"
                        + " the form 'projects/[PROJECT_ID]/locations/[LOCATION]/keyRings/[KEY_RING]/cryptoKeys/[KEY]'."
                        + " Refer to https://cloud.google.com/kms/docs/object-hierarchy#key for more information.")
                .forEach((value, message) -> {
                    boolean field = value.equals("5");
                    given().contentType("application/json").body("{\"kmsKeyName\": " + value + "}")
                            .when().put(base + "/topics/other").then().statusCode(400)
                            .body("error.message", equalTo(message.replace("%s", "")));
                    given().contentType("application/json")
                            .body("{\"topic\": {\"kmsKeyName\": " + value + "}, \"updateMask\": \"kmsKeyName\"}")
                            .when().patch(base + "/topics/topic").then().statusCode(400)
                            .body("error.message", equalTo(message.replace("%s", field ? "topic." : " at 'topic'")));
                });
    }

    @Test
    void topicMessageStoragePolicyIsReplacedAsAWholeEvenByAChildMask() {
        String base = "/v1/projects/pubsub-rest-storage-policy-mask";
        given().contentType("application/json")
                .body("""
                        {"labels": {"env": "local"},
                          "messageStoragePolicy": {"allowedPersistenceRegions": ["us-central1"],
                            "enforceInTransit": true}}
                        """)
                .when().put(base + "/topics/topic").then().statusCode(200);

        given().contentType("application/json")
                .body("""
                        {"topic": {"messageStoragePolicy": {"allowedPersistenceRegions": ["us-east1"]}},
                          "updateMask": "messageStoragePolicy.allowedPersistenceRegions"}
                        """)
                .when().patch(base + "/topics/topic")
                .then().statusCode(200)
                .body("messageStoragePolicy.allowedPersistenceRegions", equalTo(List.of("us-east1")))
                .body("messageStoragePolicy", not(hasKey("enforceInTransit")))
                .body("labels.env", equalTo("local"));

        given().contentType("application/json")
                .queryParam("updateMask", "message_storage_policy.enforce_in_transit")
                .body("""
                        {"topic": {"messageStoragePolicy": {"allowedPersistenceRegions": ["us-west1"],
                          "enforceInTransit": true}}}
                        """)
                .when().patch(base + "/topics/topic")
                .then().statusCode(200)
                .body("messageStoragePolicy.allowedPersistenceRegions", equalTo(List.of("us-west1")))
                .body("messageStoragePolicy.enforceInTransit", equalTo(true));

        given().contentType("application/json")
                .body("{\"topic\": {\"labels\": {\"env\": \"patched\"}}, \"updateMask\": \"labels\"}")
                .when().patch(base + "/topics/topic")
                .then().statusCode(200)
                .body("labels.env", equalTo("patched"))
                .body("messageStoragePolicy.allowedPersistenceRegions", equalTo(List.of("us-west1")));

        given().contentType("application/json")
                .body("{\"topic\": {}, \"updateMask\": \"messageStoragePolicy\"}")
                .when().patch(base + "/topics/topic")
                .then().statusCode(200)
                .body("$", not(hasKey("messageStoragePolicy")))
                .body("labels.env", equalTo("patched"));
    }

    @Test
    void topicMessageStoragePolicyRegionsAreSortedAndCheckedAfterTheTopicIsLookedUp() {
        String base = "/v1/projects/pubsub-rest-storage-policy-order";
        given().contentType("application/json")
                .body("{\"messageStoragePolicy\": {\"allowedPersistenceRegions\": [\"us-east1\", \"us-central1\"]}}")
                .when().put(base + "/topics/topic")
                .then().statusCode(200)
                .body("messageStoragePolicy.allowedPersistenceRegions", equalTo(List.of("us-central1", "us-east1")));
        given().contentType("application/json")
                .body("{\"topic\": {\"messageStoragePolicy\": {\"allowedPersistenceRegions\":"
                        + " [\"us-west1\", \"us-central1\", \"us-west1\"]}}, \"updateMask\": \"messageStoragePolicy\"}")
                .when().patch(base + "/topics/topic")
                .then().statusCode(200)
                .body("messageStoragePolicy.allowedPersistenceRegions", equalTo(List.of("us-central1", "us-west1")));

        given().contentType("application/json").body("{\"messageStoragePolicy\": {}}")
                .when().put(base + "/topics/topic")
                .then().statusCode(409).body("error.status", equalTo("ALREADY_EXISTS"));
    }

    @Test
    void topicMessageStoragePolicyTakesProtoFieldNamesAndOneRegionAsAString() {
        String base = "/v1/projects/pubsub-rest-storage-policy-names";
        given().contentType("application/json")
                .body("""
                        {"message_storage_policy": {"allowed_persistence_regions": ["us-east1"],
                          "enforce_in_transit": true}}
                        """)
                .when().put(base + "/topics/topic")
                .then().statusCode(200)
                .body("messageStoragePolicy.allowedPersistenceRegions", equalTo(List.of("us-east1")))
                .body("messageStoragePolicy.enforceInTransit", equalTo(true));

        given().contentType("application/json")
                .body("""
                        {"topic": {"messageStoragePolicy": {"allowedPersistenceRegions": ["us-central1"],
                          "allowed_persistence_regions": ["us-east1"]}}, "updateMask": "messageStoragePolicy"}
                        """)
                .when().patch(base + "/topics/topic")
                .then().statusCode(200)
                .body("messageStoragePolicy.allowedPersistenceRegions", equalTo(List.of("us-central1", "us-east1")))
                .body("messageStoragePolicy", not(hasKey("enforceInTransit")));

        given().contentType("application/json")
                .body("""
                        {"topic": {"messageStoragePolicy": {"allowedPersistenceRegions": "us-west1",
                          "enforceInTransit": "true"}}, "updateMask": "messageStoragePolicy"}
                        """)
                .when().patch(base + "/topics/topic")
                .then().statusCode(200)
                .body("messageStoragePolicy.allowedPersistenceRegions", equalTo(List.of("us-west1")))
                .body("messageStoragePolicy.enforceInTransit", equalTo(true));
    }

    @Test
    void topicEnforceInTransitTakesTheOtherSpellingsOfABoolean() {
        String base = "/v1/projects/pubsub-rest-storage-policy-enforce";
        given().contentType("application/json")
                .body("{\"messageStoragePolicy\": {\"allowedPersistenceRegions\": [\"us-central1\"]}}")
                .when().put(base + "/topics/topic").then().statusCode(200);

        // Each true spelling follows a false one, so that neither passes by leaving the policy alone.
        List<String> falseSpellings = List.of("\"false\"", "\"no\"", "0", "false");
        List<String> trueSpellings = List.of("\"yes\"", "1", "\"true\"", "true");
        for (int i = 0; i < trueSpellings.size(); i++) {
            given().contentType("application/json")
                    .body("{\"topic\": {\"messageStoragePolicy\": {\"allowedPersistenceRegions\": [\"us-central1\"],"
                            + " \"enforceInTransit\": " + trueSpellings.get(i) + "}},"
                            + " \"updateMask\": \"messageStoragePolicy\"}")
                    .when().patch(base + "/topics/topic")
                    .then().statusCode(200).body("messageStoragePolicy.enforceInTransit", equalTo(true));
            given().contentType("application/json")
                    .body("{\"topic\": {\"messageStoragePolicy\": {\"allowedPersistenceRegions\": [\"us-central1\"],"
                            + " \"enforceInTransit\": " + falseSpellings.get(i) + "}},"
                            + " \"updateMask\": \"messageStoragePolicy\"}")
                    .when().patch(base + "/topics/topic")
                    .then().statusCode(200).body("messageStoragePolicy", not(hasKey("enforceInTransit")));
        }
        given().when().get(base + "/topics/topic")
                .then().statusCode(200)
                .body("messageStoragePolicy.allowedPersistenceRegions", equalTo(List.of("us-central1")))
                .body("messageStoragePolicy", not(hasKey("enforceInTransit")));
    }

    @Test
    void topicMessageStoragePolicyOfTheWrongShapeIsRefusedAndChangesNothing() {
        String base = "/v1/projects/pubsub-rest-storage-policy-shape";
        String policyType = "(type.googleapis.com/google.pubsub.v1.MessageStoragePolicy)";
        given().contentType("application/json")
                .body("{\"messageStoragePolicy\": {\"allowedPersistenceRegions\": [\"us-central1\"]}}")
                .when().put(base + "/topics/topic").then().statusCode(200);

        Map<String, String> refused = new LinkedHashMap<>();
        refused.put("5", "Invalid value at 'topic.message_storage_policy' " + policyType + ", 5");
        refused.put("\"us-east1\"", "Invalid value at 'topic.message_storage_policy' " + policyType + ", \"us-east1\"");
        refused.put("[\"us-east1\"]", "Invalid JSON payload received. Unknown name \"messageStoragePolicy\""
                + " at 'topic': Proto field is not repeating, cannot start list.");
        refused.put("{\"allowedPersistenceRegions\": 5}",
                "Invalid value at 'topic.message_storage_policy.allowed_persistence_regions' (TYPE_STRING), 5");
        refused.put("{\"allowedPersistenceRegions\": [\"us-east1\", 5]}",
                "Invalid value at 'topic.message_storage_policy.allowed_persistence_regions[0]' (TYPE_STRING), 5");
        refused.put("{\"allowedPersistenceRegions\": {\"a\": \"us-east1\"}}", "Invalid value at"
                + " 'topic.message_storage_policy' (allowed_persistence_regions), Starting an object on a scalar field");
        refused.put("{\"allowedPersistenceRegions\": [\"us-east1\"], \"enforceInTransit\": 2}",
                "Invalid value at 'topic.message_storage_policy.enforce_in_transit' (TYPE_BOOL), 2");
        refused.put("{\"allowedPersistenceRegions\": [\"us-east1\"], \"bogus\": 1}", "Invalid JSON payload received."
                + " Unknown name \"bogus\" at 'topic.message_storage_policy': Cannot find field.");
        for (Map.Entry<String, String> shape : refused.entrySet()) {
            given().contentType("application/json")
                    .body("{\"topic\": {\"messageStoragePolicy\": " + shape.getKey() + "},"
                            + " \"updateMask\": \"messageStoragePolicy\"}")
                    .when().patch(base + "/topics/topic")
                    .then().statusCode(400)
                    .body("error.status", equalTo("INVALID_ARGUMENT"))
                    .body("error.message", equalTo(shape.getValue()));
        }
        // The list error prints the name as sent.
        given().contentType("application/json")
                .body("{\"topic\": {\"message_storage_policy\": []}, \"updateMask\": \"messageStoragePolicy\"}")
                .when().patch(base + "/topics/topic")
                .then().statusCode(400)
                .body("error.message", equalTo("Invalid JSON payload received. Unknown name"
                        + " \"message_storage_policy\" at 'topic': Proto field is not repeating, cannot start list."));
        given().when().get(base + "/topics/topic")
                .then().statusCode(200)
                .body("messageStoragePolicy.allowedPersistenceRegions", equalTo(List.of("us-central1")));

        given().contentType("application/json").body("{\"messageStoragePolicy\": \"us-east1\"}")
                .when().put(base + "/topics/new")
                .then().statusCode(400)
                .body("error.message", equalTo("Invalid value at 'message_storage_policy' " + policyType
                        + ", \"us-east1\""));
        given().when().get(base + "/topics/new").then().statusCode(404);
    }

    @Test
    void topicMessageStoragePolicyIsLeftAloneByAnUnknownMaskPath() {
        String base = "/v1/projects/pubsub-rest-storage-policy-masks";
        given().contentType("application/json")
                .body("{\"messageStoragePolicy\": {\"allowedPersistenceRegions\": [\"us-central1\"]}}")
                .when().put(base + "/topics/topic").then().statusCode(200);

        given().contentType("application/json")
                .body("{\"topic\": {\"messageStoragePolicy\": {\"allowedPersistenceRegions\": [\"us-east1\"]}},"
                        + " \"updateMask\": \"messageStoragePolicy.bogus\"}")
                .when().patch(base + "/topics/topic")
                .then().statusCode(400)
                .body("error.message", equalTo("Invalid update_mask provided in the UpdateTopicRequest:"
                        + " 'message_storage_policy.bogus' is not a known Topic field. Note that field paths must be"
                        + " of the form 'push_config' rather than 'pushConfig'."));

        given().when().get(base + "/topics/topic").then().statusCode(200)
                .body("messageStoragePolicy.allowedPersistenceRegions", equalTo(List.of("us-central1")));
    }

    @Test
    void topicMessageStoragePolicyWithoutRegionsIsRejected() {
        String base = "/v1/projects/pubsub-rest-storage-policy-empty";
        String noRegions = "The requested message storage policy doesn't allow any GCP regions.";
        given().contentType("application/json")
                .body("{\"messageStoragePolicy\": {\"allowedPersistenceRegions\": [\"us-central1\"]}}")
                .when().put(base + "/topics/topic").then().statusCode(200);

        for (String policy : List.of("{}", "{\"allowedPersistenceRegions\": [], \"enforceInTransit\": true}")) {
            given().contentType("application/json")
                    .body("{\"topic\": {\"messageStoragePolicy\": " + policy + "}, "
                            + "\"updateMask\": \"messageStoragePolicy\"}")
                    .when().patch(base + "/topics/topic")
                    .then().statusCode(400)
                    .body("error.status", equalTo("INVALID_ARGUMENT"))
                    .body("error.message", equalTo(noRegions));
        }
        given().when().get(base + "/topics/topic")
                .then().statusCode(200)
                .body("messageStoragePolicy.allowedPersistenceRegions", equalTo(List.of("us-central1")));

        given().contentType("application/json").body("{\"messageStoragePolicy\": {}}")
                .when().put(base + "/topics/empty")
                .then().statusCode(400)
                .body("error.message", equalTo(noRegions));
        given().when().get(base + "/topics/empty").then().statusCode(404);
    }

    @Test
    void expirationPolicyDistinguishesAbsentEmptyAndTtl() {
        String base = "/v1/projects/pubsub-rest-expiry";
        given().contentType("application/json").body("{}").when().put(base + "/topics/topic").then().statusCode(200);
        String topic = "projects/pubsub-rest-expiry/topics/topic";

        given().contentType("application/json").body("{\"topic\": \"" + topic + "\"}")
                .when().put(base + "/subscriptions/absent")
                .then().statusCode(200).body("expirationPolicy", equalTo(Map.of("ttl", "2678400s")));
        given().when().get(base + "/subscriptions/absent")
                .then().statusCode(200).body("expirationPolicy", equalTo(Map.of("ttl", "2678400s")));

        given().contentType("application/json")
                .body("{\"topic\": \"" + topic + "\", \"expirationPolicy\": {}}")
                .when().put(base + "/subscriptions/never")
                .then().statusCode(200).body("expirationPolicy", anEmptyMap());
        given().when().get(base + "/subscriptions/never")
                .then().statusCode(200).body("expirationPolicy", anEmptyMap());

        given().contentType("application/json")
                .body("{\"topic\": \"" + topic + "\", \"expirationPolicy\": {\"ttl\": \"86400s\"}}")
                .when().put(base + "/subscriptions/ttl")
                .then().statusCode(200).body("expirationPolicy.ttl", equalTo("86400s"));

        given().contentType("application/json")
                .body("{\"subscription\": {\"expirationPolicy\": {}}, \"updateMask\": \"expirationPolicy\"}")
                .when().patch(base + "/subscriptions/ttl")
                .then().statusCode(200).body("expirationPolicy", anEmptyMap());
        given().when().get(base + "/subscriptions/ttl")
                .then().statusCode(200).body("expirationPolicy", anEmptyMap());

        given().contentType("application/json")
                .queryParam("updateMask", "ackDeadlineSeconds")
                .body("{\"subscription\": {\"ackDeadlineSeconds\": 20}}")
                .when().patch(base + "/subscriptions/never")
                .then().statusCode(200).body("expirationPolicy", anEmptyMap());
    }

    @Test
    void modifyAckDeadlineWithZeroMakesTheMessagePullableAgain() {
        String project = "pubsub-rest-nack-it";
        String base = "/v1/projects/" + project;

        given()
                .contentType("application/json")
                .body("{}")
                .when().put(base + "/topics/events")
                .then()
                .statusCode(200);
        given()
                .contentType("application/json")
                .body("{\"topic\": \"projects/" + project + "/topics/events\", \"ackDeadlineSeconds\": 60}")
                .when().put(base + "/subscriptions/worker")
                .then()
                .statusCode(200)
                .body("pushConfig", anEmptyMap());

        String payload = Base64.getEncoder().encodeToString("retry me".getBytes());
        given()
                .urlEncodingEnabled(false)
                .contentType("application/json")
                .body("{\"messages\": [{\"data\": \"%s\"}]}".formatted(payload))
                .when().post(base + "/topics/events:publish")
                .then()
                .statusCode(200);

        JsonPath first = given()
                .urlEncodingEnabled(false)
                .contentType("application/json")
                .body("{\"maxMessages\": 1}")
                .when().post(base + "/subscriptions/worker:pull")
                .then()
                .statusCode(200)
                .body("receivedMessages.size()", equalTo(1))
                .extract().jsonPath();
        String ackId = first.getString("receivedMessages[0].ackId");
        String messageId = first.getString("receivedMessages[0].message.messageId");

        given()
                .urlEncodingEnabled(false)
                .contentType("application/json")
                .body("{\"ackIds\": [\"" + ackId + "\"], \"ackDeadlineSeconds\": 600}")
                .when().post(base + "/subscriptions/worker:modifyAckDeadline")
                .then()
                .statusCode(200)
                .body("$", anEmptyMap());
        given()
                .urlEncodingEnabled(false)
                .contentType("application/json")
                .body("{\"maxMessages\": 1}")
                .when().post(base + "/subscriptions/worker:pull")
                .then()
                .statusCode(200)
                .body("$", anEmptyMap());

        given()
                .urlEncodingEnabled(false)
                .contentType("application/json")
                .body("{\"ackIds\": [\"" + ackId + "\"], \"ackDeadlineSeconds\": 0}")
                .when().post(base + "/subscriptions/worker:modifyAckDeadline")
                .then()
                .statusCode(200)
                .body("$", anEmptyMap());
        given()
                .urlEncodingEnabled(false)
                .contentType("application/json")
                .body("{\"maxMessages\": 1}")
                .when().post(base + "/subscriptions/worker:pull")
                .then()
                .statusCode(200)
                .body("receivedMessages.size()", equalTo(1))
                .body("receivedMessages[0].message.messageId", equalTo(messageId))
                .body("receivedMessages[0].message.data", equalTo(payload))
                .body("receivedMessages[0].ackId", not(equalTo(ackId)));

        given()
                .urlEncodingEnabled(false)
                .contentType("application/json")
                .body("{\"ackIds\": [\"" + ackId + "\"], \"ackDeadlineSeconds\": 601}")
                .when().post(base + "/subscriptions/worker:modifyAckDeadline")
                .then()
                .statusCode(400)
                .body("error.status", equalTo("INVALID_ARGUMENT"))
                .body("error.message", equalTo("Invalid ack deadline given (ack_deadline=601). "
                        + "The ack deadline must be between 0 and 600 seconds."));
    }

    @Test
    void ackRequestsWithoutAnIdOrWithABadIdAreRefusedOverRest() {
        String base = "/v1/projects/pubsub-rest-ack-ids";
        String worker = "projects/pubsub-rest-ack-ids/subscriptions/worker";
        given().contentType("application/json").body("{}").when().put(base + "/topics/events")
                .then().statusCode(200);
        for (String name : List.of("worker", "other")) {
            given().contentType("application/json")
                    .body("{\"topic\": \"projects/pubsub-rest-ack-ids/topics/events\", \"ackDeadlineSeconds\": 600}")
                    .when().put(base + "/subscriptions/" + name).then().statusCode(200);
        }
        given().urlEncodingEnabled(false).contentType("application/json")
                .body("{\"messages\": [{\"data\": \"b25l\"}]}")
                .when().post(base + "/topics/events:publish").then().statusCode(200);
        String own = pulledAckId(base + "/subscriptions/worker");
        String foreign = pulledAckId(base + "/subscriptions/other");

        for (String method : List.of(":acknowledge", ":modifyAckDeadline")) {
            for (String body : List.of("{}", "{\"ackIds\": []}", "{\"ackIds\": null}", "{\"ackIds\": [null]}")) {
                refusedAck(base + "/subscriptions/worker" + method, body, 400, "INVALID_ARGUMENT",
                        "You have not specified an ack ID in the request.");
                refusedAck(base + "/subscriptions/missing" + method, body, 400, "INVALID_ARGUMENT",
                        "You have not specified an ack ID in the request.");
            }
            for (String subscription : List.of("worker", "missing")) {
                refusedAck(base + "/subscriptions/" + subscription + method, "{\"ackIds\": {}}", 400,
                        "INVALID_ARGUMENT", "Invalid value (ack_ids), Starting an object on a scalar field");
                refusedAck(base + "/subscriptions/" + subscription + method, "{\"ackIds\": [\"x\", 1]}", 400,
                        "INVALID_ARGUMENT", "Invalid value at 'ack_ids[0]' (TYPE_STRING), 1");
            }
            for (String ackIds : List.of("[\"x\"]", "\"x\"", "[\"" + own + "\", \"x\"]")) {
                refusedAck(base + "/subscriptions/worker" + method, "{\"ackIds\": " + ackIds + "}", 400,
                        "INVALID_ARGUMENT", "You have passed an invalid ack ID to the service (ack_id=x).");
            }
            refusedAck(base + "/subscriptions/worker" + method, "{\"ackIds\": [\"" + foreign + "\"]}", 400,
                    "INVALID_ARGUMENT", "You have passed a subscription that does not belong to the given ack ID"
                            + " (resource=" + worker + ").");
            refusedAck(base + "/subscriptions/missing" + method, "{\"ackIds\": [\"x\"]}", 404, "NOT_FOUND",
                    "Resource not found (resource=missing).");
        }

        given().urlEncodingEnabled(false).contentType("application/json").body("{\"ackIds\": \"" + own + "\"}")
                .when().post(base + "/subscriptions/worker:modifyAckDeadline").then().statusCode(200);
        String redelivered = pulledAckId(base + "/subscriptions/worker");
        given().urlEncodingEnabled(false).contentType("application/json")
                .body("{\"ackIds\": \"" + redelivered + "\"}")
                .when().post(base + "/subscriptions/worker:acknowledge").then().statusCode(200);
    }

    private static String pulledAckId(String subscriptionPath) {
        return given().urlEncodingEnabled(false).contentType("application/json").body("{\"maxMessages\": 10}")
                .when().post(subscriptionPath + ":pull")
                .then().statusCode(200).body("receivedMessages.size()", equalTo(1))
                .extract().path("receivedMessages[0].ackId");
    }

    private static void refusedAck(String path, String body, int code, String status, String message) {
        given().urlEncodingEnabled(false).contentType("application/json").body(body)
                .when().post(path)
                .then().statusCode(code)
                .body("error.status", equalTo(status))
                .body("error.message", equalTo(message));
    }

    @Test
    void pullReportsDeliveryAttemptsAndNacksMoveTheMessageToTheDeadLetterTopic() {
        String project = "pubsub-rest-dlq-it";
        String base = "/v1/projects/" + project;
        for (String topic : List.of("events", "dead")) {
            given()
                    .contentType("application/json")
                    .body("{}")
                    .when().put(base + "/topics/" + topic)
                    .then()
                    .statusCode(200);
        }
        given()
                .contentType("application/json")
                .body("{\"topic\": \"projects/" + project + "/topics/dead\"}")
                .when().put(base + "/subscriptions/dead-sub")
                .then()
                .statusCode(200);
        given()
                .contentType("application/json")
                .body("{\"topic\": \"projects/" + project + "/topics/events\", \"ackDeadlineSeconds\": 60, "
                        + "\"deadLetterPolicy\": {\"deadLetterTopic\": \"projects/" + project + "/topics/dead\"}}")
                .when().put(base + "/subscriptions/worker")
                .then()
                .statusCode(200)
                .body("deadLetterPolicy.maxDeliveryAttempts", equalTo(5));

        String payload = Base64.getEncoder().encodeToString("poison".getBytes());
        given()
                .urlEncodingEnabled(false)
                .contentType("application/json")
                .body("{\"messages\": [{\"data\": \"%s\"}]}".formatted(payload))
                .when().post(base + "/topics/events:publish")
                .then()
                .statusCode(200);

        for (int attempt = 1; attempt <= 5; attempt++) {
            String ackId = given()
                    .urlEncodingEnabled(false)
                    .contentType("application/json")
                    .body("{\"maxMessages\": 1}")
                    .when().post(base + "/subscriptions/worker:pull")
                    .then()
                    .statusCode(200)
                    .body("receivedMessages.size()", equalTo(1))
                    .body("receivedMessages[0].deliveryAttempt", equalTo(attempt))
                    .extract().jsonPath().getString("receivedMessages[0].ackId");
            given()
                    .urlEncodingEnabled(false)
                    .contentType("application/json")
                    .body("{\"ackIds\": [\"" + ackId + "\"], \"ackDeadlineSeconds\": 0}")
                    .when().post(base + "/subscriptions/worker:modifyAckDeadline")
                    .then()
                    .statusCode(200);
        }

        given()
                .urlEncodingEnabled(false)
                .contentType("application/json")
                .body("{\"maxMessages\": 1}")
                .when().post(base + "/subscriptions/worker:pull")
                .then()
                .statusCode(200)
                .body("$", anEmptyMap());
        given()
                .urlEncodingEnabled(false)
                .contentType("application/json")
                .body("{\"maxMessages\": 1}")
                .when().post(base + "/subscriptions/dead-sub:pull")
                .then()
                .statusCode(200)
                .body("receivedMessages.size()", equalTo(1))
                .body("receivedMessages[0]", not(hasKey("deliveryAttempt")))
                .body("receivedMessages[0].message.data", equalTo(payload))
                .body("receivedMessages[0].message.attributes.CloudPubSubDeadLetterSourceDeliveryCount", equalTo("5"))
                .body("receivedMessages[0].message.attributes.CloudPubSubDeadLetterSourceSubscription",
                        equalTo("worker"))
                .body("receivedMessages[0].message.attributes.CloudPubSubDeadLetterSourceSubscriptionProject",
                        equalTo(project));
    }

    @Test
    void modifyAckDeadlineParsesTheDeadlineAsInt32LikeGcp() {
        String project = "pubsub-rest-nack-types-it";
        String base = "/v1/projects/" + project;

        given()
                .contentType("application/json")
                .body("{}")
                .when().put(base + "/topics/events")
                .then()
                .statusCode(200);
        given()
                .contentType("application/json")
                .body("{\"topic\": \"projects/" + project + "/topics/events\", \"ackDeadlineSeconds\": 60}")
                .when().put(base + "/subscriptions/worker")
                .then()
                .statusCode(200);
        given()
                .urlEncodingEnabled(false)
                .contentType("application/json")
                .body("{\"messages\": [{\"data\": \"%s\"}]}".formatted(
                        Base64.getEncoder().encodeToString("typed".getBytes())))
                .when().post(base + "/topics/events:publish")
                .then()
                .statusCode(200);
        String ackId = given()
                .urlEncodingEnabled(false)
                .contentType("application/json")
                .body("{\"maxMessages\": 1}")
                .when().post(base + "/subscriptions/worker:pull")
                .then()
                .statusCode(200)
                .body("receivedMessages.size()", equalTo(1))
                .extract().path("receivedMessages[0].ackId");

        for (String literal : List.of("4294967296", "false", "\"abc\"", "10.5")) {
            given()
                    .urlEncodingEnabled(false)
                    .contentType("application/json")
                    .body("{\"ackIds\": [\"" + ackId + "\"], \"ackDeadlineSeconds\": " + literal + "}")
                    .when().post(base + "/subscriptions/worker:modifyAckDeadline")
                    .then()
                    .statusCode(400)
                    .body("error.status", equalTo("INVALID_ARGUMENT"))
                    .body("error.message", equalTo(
                            "Invalid value at 'ack_deadline_seconds' (TYPE_INT32), " + literal));
        }
        for (String literal : List.of("\"10\"", "10.0")) {
            given()
                    .urlEncodingEnabled(false)
                    .contentType("application/json")
                    .body("{\"ackIds\": [\"" + ackId + "\"], \"ackDeadlineSeconds\": " + literal + "}")
                    .when().post(base + "/subscriptions/worker:modifyAckDeadline")
                    .then()
                    .statusCode(200)
                    .body("$", anEmptyMap());
        }
        given()
                .urlEncodingEnabled(false)
                .contentType("application/json")
                .body("{\"maxMessages\": 1}")
                .when().post(base + "/subscriptions/worker:pull")
                .then()
                .statusCode(200)
                .body("$", anEmptyMap());

        given()
                .urlEncodingEnabled(false)
                .contentType("application/json")
                .body("{\"ackIds\": [\"" + ackId + "\"]}")
                .when().post(base + "/subscriptions/worker:modifyAckDeadline")
                .then()
                .statusCode(200)
                .body("$", anEmptyMap());
        given()
                .urlEncodingEnabled(false)
                .contentType("application/json")
                .body("{\"maxMessages\": 1}")
                .when().post(base + "/subscriptions/worker:pull")
                .then()
                .statusCode(200)
                .body("receivedMessages.size()", equalTo(1));
    }

    @Test
    void filteredSubscriptionOnlyReceivesMatchingMessages() {
        String project = "pubsub-rest-filter-it";
        String topic = "events";
        String base = "/v1/projects/" + project;

        given().when().put(base + "/topics/" + topic).then().statusCode(200);

        given()
                .contentType("application/json")
                .body("""
                        {
                          "topic": "projects/%s/topics/%s",
                          "filter": "attributes.event_type = \\"ocr-invoice\\""
                        }
                        """.formatted(project, topic))
                .when().put(base + "/subscriptions/filtered")
                .then()
                .statusCode(200)
                .body("filter", equalTo("attributes.event_type = \"ocr-invoice\""));

        given()
                .contentType("application/json")
                .body("{\"topic\": \"projects/%s/topics/%s\"}".formatted(project, topic))
                .when().put(base + "/subscriptions/unfiltered")
                .then()
                .statusCode(200);

        String payload = Base64.getEncoder().encodeToString("body".getBytes());
        given()
                .urlEncodingEnabled(false)
                .contentType("application/json")
                .body("""
                        {
                          "messages": [
                            {"data": "%s", "attributes": {"event_type": "portal.upload"}},
                            {"data": "%s", "attributes": {"event_type": "ocr-invoice"}}
                          ]
                        }
                        """.formatted(payload, payload))
                .when().post(base + "/topics/" + topic + ":publish")
                .then()
                .statusCode(200)
                .body("messageIds.size()", equalTo(2));

        given()
                .urlEncodingEnabled(false)
                .contentType("application/json")
                .body("{\"maxMessages\": 10}")
                .when().post(base + "/subscriptions/filtered:pull")
                .then()
                .statusCode(200)
                .body("receivedMessages.size()", equalTo(1))
                .body("receivedMessages[0].message.attributes.event_type", equalTo("ocr-invoice"));

        given()
                .urlEncodingEnabled(false)
                .contentType("application/json")
                .body("{\"maxMessages\": 10}")
                .when().post(base + "/subscriptions/unfiltered:pull")
                .then()
                .statusCode(200)
                .body("receivedMessages.size()", equalTo(2));
    }

    @Test
    void patchingTheFilterIsRejectedWithInvalidArgument() {
        String project = "pubsub-rest-filter-immutable-it";
        String base = "/v1/projects/" + project;

        given().when().put(base + "/topics/events").then().statusCode(200);

        given()
                .contentType("application/json")
                .body("""
                        {
                          "topic": "projects/%s/topics/events",
                          "filter": "attributes.event_type = \\"a\\""
                        }
                        """.formatted(project))
                .when().put(base + "/subscriptions/immutable")
                .then()
                .statusCode(200);

        given()
                .contentType("application/json")
                .queryParam("updateMask", "filter")
                .body("{\"subscription\": {\"filter\": \"attributes.event_type = \\\"b\\\"\"}}")
                .when().patch(base + "/subscriptions/immutable")
                .then()
                .statusCode(400)
                .body("error.status", equalTo("INVALID_ARGUMENT"));

        given()
                .contentType("application/json")
                .queryParam("updateMask", "filter")
                .body("{\"subscription\": {\"filter\": \"attributes.event_type = \\\"a\\\"\"}}")
                .when().patch(base + "/subscriptions/immutable")
                .then()
                .statusCode(400)
                .body("error.status", equalTo("INVALID_ARGUMENT"));

        given()
                .when().get(base + "/subscriptions/immutable")
                .then()
                .statusCode(200)
                .body("filter", equalTo("attributes.event_type = \"a\""));

        given()
                .contentType("application/json")
                .queryParam("updateMask", "labels")
                .body("{\"subscription\": {\"labels\": {\"env\": \"local\"}}}")
                .when().patch(base + "/subscriptions/immutable")
                .then()
                .statusCode(200)
                .body("labels.env", equalTo("local"))
                .body("filter", equalTo("attributes.event_type = \"a\""));

        given()
                .contentType("application/json")
                .queryParam("updateMask", "labels")
                .body("""
                        {"subscription": {
                          "labels": {"env": "echoed"},
                          "filter": "attributes.event_type = \\"ignored\\""
                        }}
                        """)
                .when().patch(base + "/subscriptions/immutable")
                .then()
                .statusCode(200)
                .body("labels.env", equalTo("echoed"))
                .body("filter", equalTo("attributes.event_type = \"a\""));
    }

    // The texts of real Pub/Sub.
    @Test
    void updateRefusesAFieldOutsideItsResource() {
        String base = "/v1/projects/pubsub-rest-update-wrapper";
        String labels = "{\"labels\": {\"env\": \"b\"}";
        given().contentType("application/json").body("{\"labels\": {\"env\": \"a\"}}")
                .when().put(base + "/topics/events").then().statusCode(200);
        given().contentType("application/json")
                .body("{\"topic\": \"projects/pubsub-rest-update-wrapper/topics/events\"}")
                .when().put(base + "/subscriptions/worker").then().statusCode(200);
        given().contentType("application/json")
                .body("{\"subscription\": \"projects/pubsub-rest-update-wrapper/subscriptions/worker\"}")
                .when().put(base + "/snapshots/point").then().statusCode(200);

        // The body is read before the resource is looked up.
        for (String path : List.of("/topics/events", "/subscriptions/worker", "/snapshots/point", "/topics/none")) {
            refusedSubscription("PATCH", base + path + "?updateMask=labels", labels + "}", noField("labels"));
        }
        String topic = base + "/topics/events";
        refusedSubscription("PATCH", topic, labels + ", \"updateMask\": \"labels\"}", noField("labels"));
        refusedSubscription("PATCH", topic, labels + ", \"topic\": {}, \"kms_key_name\": null}",
                noField("labels") + "\n" + noField("kms_key_name"));
        refusedSubscription("PATCH", topic + "?updateMask=labels", "{\"topic\": \"x\"}",
                "Invalid value at 'topic' (type.googleapis.com/google.pubsub.v1.Topic), \"x\"");
        refusedSubscription("PATCH", topic + "?updateMask=labels", "{\"topic\": [" + labels + "}]}",
                "Invalid JSON payload received. Unknown name \"topic\": Proto field is not repeating, cannot start"
                        + " list.");
        given().when().get(topic).then().statusCode(200).body("labels", equalTo(Map.of("env", "a")));

        for (String empty : List.of("", "{}", "{\"topic\": null}")) {
            given().contentType("application/json").body("{\"topic\": {\"labels\": {\"env\": \"a\"}}}")
                    .when().patch(topic + "?updateMask=labels").then().statusCode(200).body("labels.env", equalTo("a"));
            given().contentType("application/json").body(empty)
                    .when().patch(topic + "?updateMask=labels").then().statusCode(200).body("$", not(hasKey("labels")));
        }
    }

    // The paths of real Pub/Sub.
    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
            "PUT   | /topics/t                          | {'bogus': null}                                  | ",
            "PUT   | /topics/1                          | {'bogus': 1}                                     | ",
            "PUT   | /topics/t                          | {'messageTransforms': [{}, {'bogus': 1}]}        | message_transforms[1]",
            "PATCH | /topics/t?updateMask=labels        | {'topic': {'bogus': 1}}                          | topic",
            "POST  | /topics/none:publish               | {'messages': [], 'bogus': 1}                     | ",
            "POST  | /topics/t:publish                  | {'messages': [{'data': 'YQ=='}, {'bogus': 1}]}   | messages[1]",
            "PUT   | /subscriptions/s                   | {'bogus': 1}                                     | ",
            "PUT   | /subscriptions/s                   | {'pushConfig': {'bogus': 1}}                     | push_config",
            "PUT   | /subscriptions/s                   | {'deadLetterPolicy': {'bogus': 1}}               | dead_letter_policy",
            "PATCH | /subscriptions/s?updateMask=labels | {'subscription': {'push_config': {'bogus': 1}}}  | subscription.push_config",
            "POST  | /subscriptions/s:pull              | {'maxMessages': 1, 'bogus': 1}                   | ",
            "POST  | /subscriptions/s:acknowledge       | {'ackIds': ['x'], 'bogus': 1}                    | ",
            "POST  | /subscriptions/s:modifyAckDeadline | {'ackIds': ['x'], 'bogus': 1}                    | ",
            "POST  | /subscriptions/s:seek              | {'time': '2020-01-01T00:00:00Z', 'bogus': 1}     | ",
            "POST  | /subscriptions/s:modifyPushConfig  | {'pushConfig': {'bogus': 1}}                     | push_config",
            "PUT   | /snapshots/p                       | {'bogus': 1}                                     | ",
            "PATCH | /snapshots/p?updateMask=labels     | {'snapshot': {'bogus': 1}}                       | snapshot",
            "POST  | /topics/t:setIamPolicy             | {'policy': {'bindings': [{'bogus': 1}]}}         | policy.bindings[0]",
            "POST  | /subscriptions/s:testIamPermissions | {'permissions': [], 'bogus': 1}                 | ",
            "POST  | /schemas?schemaId=c                | {'bogus': 1}                                     | schema",
            "POST  | /schemas/c:commit                  | {'schema': {'bogus': 1}}                         | schema",
            "POST  | /schemas/c:rollback                | {'revisionId': 'x', 'bogus': 1}                  | ",
            "POST  | /schemas:validate                  | {'bogus': 1}                                     | ",
            "POST  | /schemas:validateMessage           | {'schema': {'bogus': 1}}                         | schema",
            "POST  | /schemas/c:setIamPolicy            | {'policy': {'bogus': 1}}                         | policy",
            "POST  | /schemas/c:testIamPermissions      | {'bogus': 1}                                     | "})
    void fieldThatTheRequestDoesNotHaveIsRefused(String method, String path, String body, String at) {
        refusedSubscription(method, "/v1/projects/pubsub-rest-unknown-fields" + path, body.replace('\'', '"'),
                "Invalid JSON payload received. Unknown name \"bogus\"" + (at == null ? "" : " at '" + at + "'")
                        + ": Cannot find field.");
    }

    private static String noField(String name) {
        return "Invalid JSON payload received. Unknown name \"" + name + "\": Cannot find field.";
    }

    @Test
    void publishAcceptsUrlSafeUnpaddedBase64Data() {
        String project = "pubsub-rest-url-safe-it";
        String base = "/v1/projects/" + project;

        given().when().put(base + "/topics/events").then().statusCode(200);
        given()
                .contentType("application/json")
                .body("{\"topic\": \"projects/%s/topics/events\"}".formatted(project))
                .when().put(base + "/subscriptions/all")
                .then()
                .statusCode(200);

        // 0xfb 0xff encodes as "+/8=" in standard base64 and "-_8" in URL-safe unpadded form.
        given()
                .urlEncodingEnabled(false)
                .contentType("application/json")
                .body("{\"messages\": [{\"data\": \"-_8\"}]}")
                .when().post(base + "/topics/events:publish")
                .then()
                .statusCode(200)
                .body("messageIds.size()", equalTo(1));

        given()
                .urlEncodingEnabled(false)
                .contentType("application/json")
                .body("{\"maxMessages\": 10}")
                .when().post(base + "/subscriptions/all:pull")
                .then()
                .statusCode(200)
                .body("receivedMessages.size()", equalTo(1))
                .body("receivedMessages[0].message.data", equalTo("+/8="));
    }

    @Test
    void publishRejectsUndecodableDataWithInvalidArgumentAndPublishesNothing() {
        String project = "pubsub-rest-bad-base64-it";
        String base = "/v1/projects/" + project;

        given().when().put(base + "/topics/events").then().statusCode(200);
        given()
                .contentType("application/json")
                .body("{\"topic\": \"projects/%s/topics/events\"}".formatted(project))
                .when().put(base + "/subscriptions/all")
                .then()
                .statusCode(200);

        // The valid first message must not be published when the second cannot be decoded.
        given()
                .urlEncodingEnabled(false)
                .contentType("application/json")
                .body("{\"messages\": [{\"data\": \"+/8=\"}, {\"data\": \"not*base64\"}]}")
                .when().post(base + "/topics/events:publish")
                .then()
                .statusCode(400)
                .body("error.code", equalTo(400))
                .body("error.status", equalTo("INVALID_ARGUMENT"));

        given()
                .urlEncodingEnabled(false)
                .contentType("application/json")
                .body("{\"maxMessages\": 10}")
                .when().post(base + "/subscriptions/all:pull")
                .then()
                .statusCode(200)
                .body("$", anEmptyMap());
    }

    @Test
    void unparseableFilterIsRejectedWithInvalidArgument() {
        String project = "pubsub-rest-filter-invalid-it";
        String base = "/v1/projects/" + project;

        given().when().put(base + "/topics/events").then().statusCode(200);

        given()
                .contentType("application/json")
                .body("""
                        {
                          "topic": "projects/%s/topics/events",
                          "filter": "this is not a filter ((("
                        }
                        """.formatted(project))
                .when().put(base + "/subscriptions/bad")
                .then()
                .statusCode(400)
                .body("error.code", equalTo(400))
                .body("error.status", equalTo("INVALID_ARGUMENT"));

        given()
                .when().get(base + "/subscriptions/bad")
                .then()
                .statusCode(404);
    }

    @Test
    void filterOverTheByteLimitIsRejectedWithInvalidArgument() {
        String project = "pubsub-rest-filter-length-it";
        String base = "/v1/projects/" + project;

        given().when().put(base + "/topics/events").then().statusCode(200);

        given()
                .contentType("application/json")
                .body("""
                        {
                          "topic": "projects/%s/topics/events",
                          "filter": "attributes.name = \\"%s\\""
                        }
                        """.formatted(project, "x".repeat(300)))
                .when().put(base + "/subscriptions/too-long")
                .then()
                .statusCode(400)
                .body("error.status", equalTo("INVALID_ARGUMENT"));
    }

    // Regression: before IAM routing existed, :getIamPolicy fell into the plain
    // topic GET route and reported an existing topic as "Topic not found".
    @Test
    void getIamPolicyOnExistingTopicReturnsEmptyPolicyNotTopicNotFound() {
        String project = "pubsub-rest-iam-it";
        String base = "/v1/projects/" + project;

        given().when().put(base + "/topics/iam-target").then().statusCode(200);

        given()
                .urlEncodingEnabled(false)
                .when().get(base + "/topics/iam-target:getIamPolicy")
                .then()
                .statusCode(200)
                .body("etag", equalTo("ACAB"))
                .body("bindings", empty());
    }

    @Test
    void topicIamPolicySetReadBackAndClearedOnDelete() {
        String project = "pubsub-rest-iam-crud-it";
        String base = "/v1/projects/" + project;

        given().when().put(base + "/topics/orders").then().statusCode(200);

        String etag = given()
                .urlEncodingEnabled(false)
                .contentType("application/json")
                .body("""
                        {
                          "policy": {
                            "bindings": [
                              {
                                "role": "roles/pubsub.publisher",
                                "members": ["serviceAccount:worker@%s.iam.gserviceaccount.com"]
                              }
                            ]
                          }
                        }
                        """.formatted(project))
                .when().post(base + "/topics/orders:setIamPolicy")
                .then()
                .statusCode(200)
                .body("bindings[0].role", equalTo("roles/pubsub.publisher"))
                .extract().path("etag");

        given()
                .urlEncodingEnabled(false)
                .when().get(base + "/topics/orders:getIamPolicy")
                .then()
                .statusCode(200)
                .body("etag", equalTo(etag))
                .body("bindings[0].members[0]",
                        equalTo("serviceAccount:worker@" + project + ".iam.gserviceaccount.com"));

        given()
                .urlEncodingEnabled(false)
                .contentType("application/json")
                .body("{\"policy\": {\"etag\": \"bm90LXRoZS1ldGFn\"}}")
                .when().post(base + "/topics/orders:setIamPolicy")
                .then()
                .statusCode(409)
                .body("error.status", equalTo("ABORTED"));

        given().when().delete(base + "/topics/orders").then().statusCode(200);
        given().when().put(base + "/topics/orders").then().statusCode(200);

        given()
                .urlEncodingEnabled(false)
                .when().get(base + "/topics/orders:getIamPolicy")
                .then()
                .statusCode(200)
                .body("etag", equalTo("ACAB"))
                .body("bindings", empty());
    }

    @Test
    void iamPolicyOnMissingTopicIsNotFound() {
        String project = "pubsub-rest-iam-missing-it";
        String base = "/v1/projects/" + project;

        given()
                .urlEncodingEnabled(false)
                .when().get(base + "/topics/never-created:getIamPolicy")
                .then()
                .statusCode(404)
                .body("error.status", equalTo("NOT_FOUND"));

        given()
                .urlEncodingEnabled(false)
                .contentType("application/json")
                .body("{\"policy\": {}}")
                .when().post(base + "/topics/never-created:setIamPolicy")
                .then()
                .statusCode(404)
                .body("error.status", equalTo("NOT_FOUND"));
    }

    @Test
    void subscriptionIamPolicyIndependentOfTopic() {
        String project = "pubsub-rest-iam-sub-it";
        String base = "/v1/projects/" + project;

        given().when().put(base + "/topics/shared").then().statusCode(200);
        given()
                .contentType("application/json")
                .body("{\"topic\": \"projects/" + project + "/topics/shared\"}")
                .when().put(base + "/subscriptions/shared")
                .then()
                .statusCode(200);

        given()
                .urlEncodingEnabled(false)
                .contentType("application/json")
                .body("""
                        {
                          "policy": {
                            "bindings": [
                              {"role": "roles/pubsub.subscriber", "members": ["user:sub@example.com"]}
                            ]
                          }
                        }
                        """)
                .when().post(base + "/subscriptions/shared:setIamPolicy")
                .then()
                .statusCode(200);

        given()
                .urlEncodingEnabled(false)
                .when().get(base + "/topics/shared:getIamPolicy")
                .then()
                .statusCode(200)
                .body("bindings", empty());

        given()
                .urlEncodingEnabled(false)
                .when().get(base + "/subscriptions/shared:getIamPolicy")
                .then()
                .statusCode(200)
                .body("bindings[0].role", equalTo("roles/pubsub.subscriber"));
    }

    @Test
    void testIamPermissionsEchoesForAnExistingTopicAndReportsAMissingOne() {
        String project = "pubsub-rest-iam-perm-it";
        String base = "/v1/projects/" + project;

        given().when().put(base + "/topics/perm-target").then().statusCode(200);

        given()
                .urlEncodingEnabled(false)
                .contentType("application/json")
                .body("{\"permissions\": [\"pubsub.topics.publish\", \"pubsub.topics.get\"]}")
                .when().post(base + "/topics/perm-target:testIamPermissions")
                .then()
                .statusCode(200)
                .body("permissions[0]", equalTo("pubsub.topics.publish"))
                .body("permissions[1]", equalTo("pubsub.topics.get"));

        given()
                .urlEncodingEnabled(false)
                .contentType("application/json")
                .body("{\"permissions\": [\"pubsub.topics.publish\"]}")
                .when().post(base + "/topics/never-created:testIamPermissions")
                .then()
                .statusCode(404)
                .body("error.status", equalTo("NOT_FOUND"));
    }

    @Test
    void snapshotsAndSeekWorkOverRest() {
        String project = "pubsub-rest-snapshot-it";
        String base = "/v1/projects/" + project;
        String topicName = "projects/" + project + "/topics/events";
        String snapshotName = "projects/" + project + "/snapshots/before-ack";

        given().when().put(base + "/topics/events").then().statusCode(200);
        given().when().put(base + "/topics/other").then().statusCode(200);
        given().contentType("application/json").body("{\"topic\": \"" + topicName + "\"}")
                .when().put(base + "/subscriptions/reader").then().statusCode(200);
        given().contentType("application/json")
                .body("{\"topic\": \"projects/" + project + "/topics/other\"}")
                .when().put(base + "/subscriptions/other-reader").then().statusCode(200);
        given().urlEncodingEnabled(false).contentType("application/json")
                .body("{\"messages\": [{\"data\": \"aGVsbG8=\"}]}")
                .when().post(base + "/topics/events:publish").then().statusCode(200);

        given().contentType("application/json")
                .body("{\"subscription\": \"projects/" + project + "/subscriptions/reader\","
                        + " \"labels\": {\"stage\": \"test\"}}")
                .when().put(base + "/snapshots/before-ack")
                .then().statusCode(200)
                .body("name", equalTo(snapshotName))
                .body("topic", equalTo(topicName))
                .body("expireTime", notNullValue())
                .body("labels.stage", equalTo("test"));

        String ackId = given().urlEncodingEnabled(false).contentType("application/json")
                .body("{\"maxMessages\": 10}")
                .when().post(base + "/subscriptions/reader:pull")
                .then().statusCode(200).extract().path("receivedMessages[0].ackId");
        given().urlEncodingEnabled(false).contentType("application/json")
                .body("{\"ackIds\": [\"" + ackId + "\"]}")
                .when().post(base + "/subscriptions/reader:acknowledge").then().statusCode(200);

        given().urlEncodingEnabled(false).contentType("application/json")
                .body("{\"snapshot\": \"" + snapshotName + "\"}")
                .when().post(base + "/subscriptions/reader:seek").then().statusCode(200);
        given().urlEncodingEnabled(false).contentType("application/json")
                .body("{\"maxMessages\": 10}")
                .when().post(base + "/subscriptions/reader:pull")
                .then().statusCode(200)
                .body("receivedMessages", hasSize(1))
                .body("receivedMessages[0].message.data", equalTo("aGVsbG8="));

        given().urlEncodingEnabled(false).contentType("application/json")
                .body("{\"time\": \"2000-01-01T00:00:00Z\"}")
                .when().post(base + "/subscriptions/reader:seek").then().statusCode(200);
        given().urlEncodingEnabled(false).contentType("application/json").body("{}")
                .when().post(base + "/subscriptions/reader:seek").then().statusCode(400);
        given().urlEncodingEnabled(false).contentType("application/json")
                .body("{\"snapshot\": \"" + snapshotName + "\"}")
                .when().post(base + "/subscriptions/other-reader:seek").then().statusCode(400);

        given().when().get(base + "/snapshots").then().statusCode(200)
                .body("snapshots.name", hasItem(snapshotName));
        given().when().get(base + "/topics/events/snapshots").then().statusCode(200)
                .body("snapshots", hasItem(snapshotName));
        given().contentType("application/json")
                .body("{\"snapshot\": {\"labels\": {\"stage\": \"patched\"}}, \"updateMask\": \"labels\"}")
                .when().patch(base + "/snapshots/before-ack").then().statusCode(200)
                .body("labels.stage", equalTo("patched"));

        given().when().delete(base + "/snapshots/before-ack").then().statusCode(200);
        given().when().get(base + "/snapshots/before-ack").then().statusCode(404);
    }

    @Test
    void subscriptionMessageRetentionOutsideTheRangeIsRefusedOverRest() {
        String base = "/v1/projects/pubsub-rest-subscription-retention";
        String topic = "projects/pubsub-rest-subscription-retention/topics/events";
        String outOfBounds = "The value for message retention duration is out of bounds. You passed 5m in the"
                + " request, but the value must be between 10m and 744h.";
        given().contentType("application/json").body("{}").when().put(base + "/topics/events")
                .then().statusCode(200);

        given().contentType("application/json")
                .body("{\"topic\": \"" + topic + "\", \"messageRetentionDuration\": \"300s\"}")
                .when().put(base + "/subscriptions/worker")
                .then().statusCode(400)
                .body("error.status", equalTo("INVALID_ARGUMENT"))
                .body("error.message", equalTo(outOfBounds));
        given().when().get(base + "/subscriptions/worker").then().statusCode(404);

        given().contentType("application/json")
                .body("{\"topic\": \"" + topic + "\", \"messageRetentionDuration\": \"600s\"}")
                .when().put(base + "/subscriptions/worker")
                .then().statusCode(200).body("messageRetentionDuration", equalTo("600s"));
        given().contentType("application/json")
                .body("{\"topic\": \"" + topic + "\", \"messageRetentionDuration\": \"300s\"}")
                .when().put(base + "/subscriptions/worker")
                .then().statusCode(400).body("error.message", equalTo(outOfBounds));
        given().contentType("application/json")
                .body("{\"subscription\": {\"messageRetentionDuration\": \"300s\"},"
                        + " \"updateMask\": \"messageRetentionDuration\"}")
                .when().patch(base + "/subscriptions/worker")
                .then().statusCode(400)
                .body("error.status", equalTo("INVALID_ARGUMENT"))
                .body("error.message", equalTo(outOfBounds));
        given().contentType("application/json")
                .body("{\"subscription\": {\"messageRetentionDuration\": \"300s\", \"labels\": {\"env\": \"ci\"}},"
                        + " \"updateMask\": \"labels\"}")
                .when().patch(base + "/subscriptions/worker")
                .then().statusCode(200)
                .body("labels.env", equalTo("ci"))
                .body("messageRetentionDuration", equalTo("600s"));
        given().contentType("application/json")
                .body("{\"subscription\": {\"messageRetentionDuration\": \"300s\"},"
                        + " \"updateMask\": \"messageRetentionDuration\"}")
                .when().patch(base + "/subscriptions/missing")
                .then().statusCode(404);
    }

    @Test
    void subscriptionWithoutAMessageRetentionGetsTheDefaultOverRest() {
        String base = "/v1/projects/pubsub-rest-default-retention";
        String topic = "projects/pubsub-rest-default-retention/topics/events";
        given().contentType("application/json").body("{}").when().put(base + "/topics/events")
                .then().statusCode(200).body("$", not(hasKey("messageRetentionDuration")));

        given().contentType("application/json").body("{\"topic\": \"" + topic + "\"}")
                .when().put(base + "/subscriptions/bare")
                .then().statusCode(200).body("messageRetentionDuration", equalTo("604800s"));
        given().when().get(base + "/subscriptions/bare")
                .then().statusCode(200).body("messageRetentionDuration", equalTo("604800s"));
        given().contentType("application/json")
                .body("{\"topic\": \"" + topic + "\", \"expirationPolicy\": {}}")
                .when().put(base + "/subscriptions/never")
                .then().statusCode(200).body("messageRetentionDuration", equalTo("604800s"));

        given().contentType("application/json")
                .body("{\"topic\": \"" + topic + "\", \"expirationPolicy\": {\"ttl\": \"259200s\"}}")
                .when().put(base + "/subscriptions/three-days")
                .then().statusCode(200).body("messageRetentionDuration", equalTo("259200s"));
        given().contentType("application/json")
                .body("{\"subscription\": {}, \"updateMask\": \"expirationPolicy\"}")
                .when().patch(base + "/subscriptions/three-days")
                .then().statusCode(200)
                .body("expirationPolicy", equalTo(Map.of("ttl", "2678400s")))
                .body("messageRetentionDuration", equalTo("259200s"));

        given().contentType("application/json")
                .body("{\"topic\": \"" + topic + "\", \"expirationPolicy\": {\"ttl\": \"259200s\"},"
                        + " \"messageRetentionDuration\": \"86400s\"}")
                .when().put(base + "/subscriptions/worker")
                .then().statusCode(200).body("messageRetentionDuration", equalTo("86400s"));
        given().contentType("application/json")
                .body("{\"subscription\": {}, \"updateMask\": \"messageRetentionDuration\"}")
                .when().patch(base + "/subscriptions/worker")
                .then().statusCode(200).body("messageRetentionDuration", equalTo("259200s"));
        given().contentType("application/json")
                .body("{\"subscription\": {\"messageRetentionDuration\": null},"
                        + " \"updateMask\": \"messageRetentionDuration,expirationPolicy\"}")
                .when().patch(base + "/subscriptions/worker")
                .then().statusCode(200).body("messageRetentionDuration", equalTo("604800s"));
    }

    /** The columns a table needs next to data when its subscription has write_metadata. */
    private static final String METADATA_COLUMNS = "{\"name\": \"subscription_name\", \"type\": \"STRING\"},"
            + " {\"name\": \"message_id\", \"type\": \"STRING\"},"
            + " {\"name\": \"publish_time\", \"type\": \"TIMESTAMP\"},"
            + " {\"name\": \"attributes\", \"type\": \"JSON\"}";

    private static final String ORDER_COLUMNS = "{\"name\": \"order_id\", \"type\": \"STRING\"}";

    /** A BigQuery subscription needs its table, so a test makes the dataset (if it is not there) and the table. */
    private static void createTable(String project, String dataset, String table, String columns) {
        given().contentType("application/json")
                .body("{\"datasetReference\": {\"datasetId\": \"" + dataset + "\"}}")
                .when().post("/bigquery/v2/projects/" + project + "/datasets")
                .then().statusCode(anyOf(equalTo(200), equalTo(409)));
        given().contentType("application/json")
                .body("{\"tableReference\": {\"tableId\": \"" + table + "\"},"
                        + " \"schema\": {\"fields\": [" + columns + "]}}")
                .when().post("/bigquery/v2/projects/" + project + "/datasets/" + dataset + "/tables")
                .then().statusCode(200);
    }

    private static String bigQuerySubscription(String project, String bigQueryConfig) {
        return "{\"topic\": \"projects/" + project + "/topics/events\", \"bigqueryConfig\": " + bigQueryConfig
                + "}";
    }

    private static void createEventsTopic(String project) {
        given().contentType("application/json").body("{}")
                .when().put("/v1/projects/" + project + "/topics/events").then().statusCode(200);
    }

    @Test
    void bigQuerySubscriptionIsCheckedAgainstItsTableOverRest() {
        String project = "pubsub-rest-bq-checks";
        String base = "/v1/projects/" + project;
        createEventsTopic(project);
        createTable(project, "ds", "plain", "{\"name\": \"data\", \"type\": \"BYTES\"}");
        createTable(project, "ds", "no_data", "{\"name\": \"payload\", \"type\": \"STRING\"}");
        createTable(project, "ds", "numeric_data", "{\"name\": \"data\", \"type\": \"INTEGER\"}");
        String notFound = "The BigQuery table or dataset specified cannot be found.";

        // The table and the dataset have to exist.
        for (String table : List.of(project + ".ds.missing", project + ".nodataset.plain")) {
            given().contentType("application/json")
                    .body(bigQuerySubscription(project, "{\"table\": \"" + table + "\"}"))
                    .when().put(base + "/subscriptions/refused")
                    .then().statusCode(404)
                    .body("error.status", equalTo("NOT_FOUND"))
                    .body("error.message", equalTo(notFound));
        }
        // The schema has to fit.
        for (String table : List.of("no_data", "numeric_data")) {
            given().contentType("application/json")
                    .body(bigQuerySubscription(project, "{\"table\": \"" + project + ".ds." + table + "\"}"))
                    .when().put(base + "/subscriptions/refused")
                    .then().statusCode(400)
                    .body("error.status", equalTo("INVALID_ARGUMENT"));
        }
        // A table that fits only a subscription that writes the table's own columns.
        given().contentType("application/json")
                .body(bigQuerySubscription(project,
                        "{\"table\": \"" + project + ".ds.no_data\", \"useTableSchema\": true}"))
                .when().put(base + "/subscriptions/by-table-schema").then().statusCode(200)
                .body("bigqueryConfig.state", equalTo("ACTIVE"));
        // The config itself, and push next to it, are checked before the table is looked up.
        for (String config : List.of(
                "{\"table\": \"" + project + ".ds.plain\", \"useTopicSchema\": true, \"useTableSchema\": true}",
                "{\"table\": \"ds.plain\"}", "{\"table\": \"" + project + "..plain\"}")) {
            given().contentType("application/json").body(bigQuerySubscription(project, config))
                    .when().put(base + "/subscriptions/refused")
                    .then().statusCode(400).body("error.status", equalTo("INVALID_ARGUMENT"));
        }
        refusedSubscription("PUT", base + "/subscriptions/refused", "{\"topic\": \"projects/" + project
                + "/topics/events\", \"pushConfig\": {\"pushEndpoint\": \"http://127.0.0.1:1/hook\"},"
                + " \"bigqueryConfig\": {\"table\": \"" + project + ".ds.missing\"}}",
                "A subscription cannot have push config set with bigquery config configured.");
        given().when().get(base + "/subscriptions/refused").then().statusCode(404);
        // use_topic_schema is accepted: there are no topic schemas, so it writes the message body.
        given().contentType("application/json")
                .body(bigQuerySubscription(project,
                        "{\"table\": \"" + project + ".ds.plain\", \"useTopicSchema\": true}"))
                .when().put(base + "/subscriptions/by-topic-schema").then().statusCode(200)
                .body("bigqueryConfig.useTopicSchema", equalTo(true))
                .body("bigqueryConfig.state", equalTo("ACTIVE"));
    }

    @Test
    void bigQueryTableNamesWithAnExtraSeparatorAreRefusedBeforeTheLookupOverRest() {
        String project = "pubsub-rest-bq-names";
        String base = "/v1/projects/" + project;
        createEventsTopic(project);
        createTable(project, "ds", "plain", "{\"name\": \"data\", \"type\": \"BYTES\"}");

        for (String table : List.of(project + ".ds.plain.extra", "a.b.ds.plain")) {
            given().contentType("application/json")
                    .body(bigQuerySubscription(project, "{\"table\": \"" + table + "\"}"))
                    .when().put(base + "/subscriptions/refused")
                    .then().statusCode(400)
                    .body("error.status", equalTo("INVALID_ARGUMENT"))
                    .body("error.message", containsString("is not valid. Expected the form"));
        }
        given().contentType("application/json")
                .body(bigQuerySubscription(project, "{\"table\": \"" + project + ":ds.plain\"}"))
                .when().put(base + "/subscriptions/colon-form").then().statusCode(200);
    }

    @Test
    void bigQueryViewsAndOtherNonTablesAreRefusedOverRest() {
        String project = "pubsub-rest-bq-view";
        String base = "/v1/projects/" + project;
        createEventsTopic(project);
        createTable(project, "ds", "plain", "{\"name\": \"data\", \"type\": \"BYTES\"}");
        given().contentType("application/json").body("""
                {"tableReference": {"tableId": "a_view"},
                 "view": {"query": "SELECT 'x' AS data", "useLegacySql": false}}
                """).when().post("/bigquery/v2/projects/" + project + "/datasets/ds/tables")
                .then().statusCode(200).body("type", equalTo("VIEW"));

        refusedSubscription("PUT", base + "/subscriptions/refused",
                bigQuerySubscription(project, "{\"table\": \"" + project + ".ds.a_view\"}"),
                "The BigQuery table " + project + ".ds.a_view is a VIEW, not a table.");
        given().when().get(base + "/subscriptions/refused").then().statusCode(404);
        given().contentType("application/json")
                .body(bigQuerySubscription(project, "{\"table\": \"" + project + ".ds.plain\"}"))
                .when().put(base + "/subscriptions/exporting").then().statusCode(200);
        refusedSubscription("PATCH", base + "/subscriptions/exporting",
                "{\"subscription\": {\"bigqueryConfig\": {\"table\": \"" + project + ".ds.a_view\"}},"
                        + " \"updateMask\": \"bigqueryConfig\"}",
                "The BigQuery table " + project + ".ds.a_view is a VIEW, not a table.");
    }

    @Test
    void bigQueryExternalTableIsRefusedOverRest() {
        String project = "pubsub-rest-bq-external";
        String base = "/v1/projects/" + project;
        createEventsTopic(project);
        createTable(project, "ds", "plain", "{\"name\": \"data\", \"type\": \"BYTES\"}");
        given().contentType("application/json").body("""
                {"tableReference": {"tableId": "an_external"},
                 "schema": {"fields": [{"name": "data", "type": "BYTES"}]},
                 "externalDataConfiguration": {"sourceUris": ["gs://bucket/file.csv"], "sourceFormat": "CSV"}}
                """).when().post("/bigquery/v2/projects/" + project + "/datasets/ds/tables")
                .then().statusCode(200);

        refusedSubscription("PUT", base + "/subscriptions/refused",
                bigQuerySubscription(project, "{\"table\": \"" + project + ".ds.an_external\"}"),
                "The BigQuery table " + project + ".ds.an_external is a EXTERNAL, not a table.");
        given().when().get(base + "/subscriptions/refused").then().statusCode(404);
        given().contentType("application/json")
                .body(bigQuerySubscription(project, "{\"table\": \"" + project + ".ds.plain\"}"))
                .when().put(base + "/subscriptions/exporting").then().statusCode(200);
        refusedSubscription("PATCH", base + "/subscriptions/exporting",
                "{\"subscription\": {\"bigqueryConfig\": {\"table\": \"" + project + ".ds.an_external\"}},"
                        + " \"updateMask\": \"bigqueryConfig\"}",
                "The BigQuery table " + project + ".ds.an_external is a EXTERNAL, not a table.");
    }

    @Test
    void bigQueryConfigOfARequestWithWronglyTypedValuesIsRefusedOverRest() {
        String project = "pubsub-rest-bq-types";
        String base = "/v1/projects/" + project;
        createEventsTopic(project);
        createTable(project, "ds", "plain", "{\"name\": \"data\", \"type\": \"BYTES\"}, " + METADATA_COLUMNS);
        String table = "\"table\": \"" + project + ".ds.plain\"";
        String subscription = base + "/subscriptions/exporting";
        given().contentType("application/json").body(bigQuerySubscription(project, "{" + table + "}"))
                .when().put(subscription).then().statusCode(200);

        // Create reads the config at 'bigquery_config', an update at 'subscription.bigquery_config'.
        refusedSubscription("PUT", base + "/subscriptions/refused",
                bigQuerySubscription(project, "{" + table + ", \"writeMetadata\": \"yes\"}"),
                "Invalid value at 'bigquery_config.write_metadata' (TYPE_BOOL), \"yes\"");
        refusedSubscription("PUT", base + "/subscriptions/refused",
                bigQuerySubscription(project, "{\"table\": 12}"),
                "Invalid value at 'bigquery_config.table' (TYPE_STRING), 12");
        refusedSubscription("PUT", base + "/subscriptions/refused",
                bigQuerySubscription(project, "{" + table + ", \"serviceAccountEmail\": false}"),
                "Invalid value at 'bigquery_config.service_account_email' (TYPE_STRING), false");
        given().when().get(base + "/subscriptions/refused").then().statusCode(404);
        refusedSubscription("PATCH", subscription,
                "{\"subscription\": {\"bigqueryConfig\": {" + table + ", \"dropUnknownFields\": 1}},"
                        + " \"updateMask\": \"bigqueryConfig\"}",
                "Invalid value at 'subscription.bigquery_config.drop_unknown_fields' (TYPE_BOOL), 1");
        refusedSubscription("PATCH", subscription,
                "{\"subscription\": {\"bigqueryConfig\": {\"table\": {\"a\": 1}}},"
                        + " \"updateMask\": \"bigqueryConfig.table\"}",
                "Invalid value at 'subscription.bigquery_config.table' (table), Starting an object on a scalar field");
        // The strings "true" and "false" are booleans, and nothing was changed by the refusals.
        given().contentType("application/json")
                .body("{\"subscription\": {\"bigqueryConfig\": {" + table + ", \"writeMetadata\": \"true\"}},"
                        + " \"updateMask\": \"bigqueryConfig\"}")
                .when().patch(subscription).then().statusCode(200)
                .body("bigqueryConfig.writeMetadata", equalTo(true));
    }

    @Test
    void childMasksOfTheBigQueryConfigMergeOntoTheStoredConfigOverRest() {
        String project = "pubsub-rest-bq-merge";
        String base = "/v1/projects/" + project;
        String subscription = base + "/subscriptions/exporting";
        createEventsTopic(project);
        createTable(project, "ds", "first", "{\"name\": \"data\", \"type\": \"BYTES\"}, " + METADATA_COLUMNS);
        createTable(project, "ds", "second", "{\"name\": \"data\", \"type\": \"BYTES\"}, " + METADATA_COLUMNS);
        given().contentType("application/json")
                .body(bigQuerySubscription(project, "{\"table\": \"" + project + ".ds.first\","
                        + " \"useTableSchema\": true, \"dropUnknownFields\": true}"))
                .when().put(subscription).then().statusCode(200);

        given().contentType("application/json")
                .body("{\"subscription\": {\"bigqueryConfig\": {\"writeMetadata\": true}},"
                        + " \"updateMask\": \"bigqueryConfig.writeMetadata\"}")
                .when().patch(subscription).then().statusCode(200)
                .body("bigqueryConfig.table", equalTo(project + ".ds.first"))
                .body("bigqueryConfig.writeMetadata", equalTo(true))
                .body("bigqueryConfig.useTableSchema", equalTo(true))
                .body("bigqueryConfig.dropUnknownFields", equalTo(true));
        given().contentType("application/json")
                .body("{\"subscription\": {\"bigqueryConfig\": {\"table\": \"" + project + ".ds.second\"}},"
                        + " \"updateMask\": \"bigqueryConfig.table\"}")
                .when().patch(subscription).then().statusCode(200)
                .body("bigqueryConfig.table", equalTo(project + ".ds.second"))
                .body("bigqueryConfig.writeMetadata", equalTo(true))
                .body("bigqueryConfig.useTableSchema", equalTo(true));
        // The output-only state names nothing.
        given().contentType("application/json")
                .body("{\"subscription\": {}, \"updateMask\": \"bigqueryConfig.state\"}")
                .when().patch(subscription).then().statusCode(200)
                .body("bigqueryConfig.table", equalTo(project + ".ds.second"));
        // No table is left on a subscription that never had a config.
        given().contentType("application/json").body("{\"topic\": \"projects/" + project + "/topics/events\"}")
                .when().put(base + "/subscriptions/pulling").then().statusCode(200);
        refusedSubscription("PATCH", base + "/subscriptions/pulling",
                "{\"subscription\": {\"bigqueryConfig\": {\"writeMetadata\": true}},"
                        + " \"updateMask\": \"bigqueryConfig.writeMetadata\"}",
                "bigquery_config.table \"\" is not valid. Expected the form {projectId}.{datasetId}.{tableId}.");
    }

    @Test
    void bigQuerySubscriptionFindsATableInAnotherProjectOverRest() {
        String project = "pubsub-rest-bq-here";
        String tableProject = "pubsub-rest-bq-there";
        createEventsTopic(project);
        createTable(tableProject, "remote_ds", "events", "{\"name\": \"data\", \"type\": \"STRING\"}");

        given().contentType("application/json")
                .body(bigQuerySubscription(project,
                        "{\"table\": \"" + tableProject + ".remote_ds.events\"}"))
                .when().put("/v1/projects/" + project + "/subscriptions/remote").then().statusCode(200)
                .body("bigqueryConfig.table", equalTo(tableProject + ".remote_ds.events"))
                .body("bigqueryConfig.state", equalTo("ACTIVE"));
        // The table is not in the subscription's own project.
        given().contentType("application/json")
                .body(bigQuerySubscription(project, "{\"table\": \"" + project + ".remote_ds.events\"}"))
                .when().put("/v1/projects/" + project + "/subscriptions/local").then().statusCode(404)
                .body("error.status", equalTo("NOT_FOUND"));
    }

    @Test
    void bigQuerySubscriptionReportsItsStateAndIgnoresOneTheClientSendsOverRest() {
        String project = "pubsub-rest-bq-state";
        String base = "/v1/projects/" + project;
        createEventsTopic(project);
        createTable(project, "ds", "events", "{\"name\": \"data\", \"type\": \"BYTES\"}");
        String config = "{\"table\": \"" + project + ".ds.events\", \"state\": \"SCHEMA_MISMATCH\"}";

        given().contentType("application/json").body(bigQuerySubscription(project, config))
                .when().put(base + "/subscriptions/exporting").then().statusCode(200)
                .body("state", equalTo("ACTIVE"))
                .body("bigqueryConfig.state", equalTo("ACTIVE"));
        given().when().get(base + "/subscriptions/exporting").then().statusCode(200)
                .body("state", equalTo("ACTIVE"))
                .body("bigqueryConfig.state", equalTo("ACTIVE"));
        given().when().get(base + "/subscriptions").then().statusCode(200)
                .body("subscriptions[0].state", equalTo("ACTIVE"));
        // A subscription without BigQuery is ACTIVE.
        given().contentType("application/json").body("{\"topic\": \"projects/" + project + "/topics/events\"}")
                .when().put(base + "/subscriptions/pulling").then().statusCode(200)
                .body("state", equalTo("ACTIVE"));
    }

    @Test
    void updateOfABigQuerySubscriptionIsCheckedAndStoredOverRest() {
        String project = "pubsub-rest-bq-update";
        String base = "/v1/projects/" + project;
        String subscription = base + "/subscriptions/exporting";
        createEventsTopic(project);
        createTable(project, "ds", "first", "{\"name\": \"data\", \"type\": \"BYTES\"}");
        createTable(project, "ds", "second", "{\"name\": \"data\", \"type\": \"STRING\"}");
        given().contentType("application/json")
                .body(bigQuerySubscription(project, "{\"table\": \"" + project + ".ds.first\"}"))
                .when().put(subscription).then().statusCode(200);

        given().contentType("application/json")
                .body("{\"subscription\": {\"bigqueryConfig\": {\"table\": \"" + project + ".ds.second\","
                        + " \"writeMetadata\": false, \"state\": \"NOT_FOUND\"}}, \"updateMask\": \"bigqueryConfig\"}")
                .when().patch(subscription).then().statusCode(200)
                .body("bigqueryConfig.table", equalTo(project + ".ds.second"))
                .body("bigqueryConfig.state", equalTo("ACTIVE"));
        given().contentType("application/json")
                .body("{\"subscription\": {\"bigqueryConfig\": {\"table\": \"" + project + ".ds.gone\"}},"
                        + " \"updateMask\": \"bigqueryConfig\"}")
                .when().patch(subscription).then().statusCode(404)
                .body("error.message", equalTo("The BigQuery table or dataset specified cannot be found."));
        given().when().get(subscription).then().statusCode(200)
                .body("bigqueryConfig.table", equalTo(project + ".ds.second"));
        // Push and BigQuery do not go together.
        String together = "A subscription cannot have push config set with bigquery config configured.";
        refusedSubscription("PATCH", subscription,
                "{\"subscription\": {\"pushConfig\": {\"pushEndpoint\": \"http://127.0.0.1:1/hook\"}},"
                        + " \"updateMask\": \"pushConfig\"}", together);
        given().urlEncodingEnabled(false).contentType("application/json")
                .body("{\"pushConfig\": {\"pushEndpoint\": \"http://127.0.0.1:1/hook\"}}")
                .when().post(subscription + ":modifyPushConfig").then().statusCode(400)
                .body("error.status", equalTo("INVALID_ARGUMENT"))
                .body("error.message", equalTo(together));
        given().when().get(subscription).then().statusCode(200).body("$", not(hasKey("pushConfig")));
    }

    @Test
    void bigQuerySubscriptionOnAPushSubscriptionIsRefusedOverRest() {
        String project = "pubsub-rest-bq-on-push";
        String subscription = "/v1/projects/" + project + "/subscriptions/pushing";
        createEventsTopic(project);
        createTable(project, "ds", "events", "{\"name\": \"data\", \"type\": \"BYTES\"}");
        given().contentType("application/json")
                .body("{\"topic\": \"projects/" + project + "/topics/events\","
                        + " \"pushConfig\": {\"pushEndpoint\": \"http://127.0.0.1:1/hook\"}}")
                .when().put(subscription).then().statusCode(200);

        refusedSubscription("PATCH", subscription,
                "{\"subscription\": {\"bigqueryConfig\": {\"table\": \"" + project + ".ds.events\"}},"
                        + " \"updateMask\": \"bigqueryConfig\"}",
                "A subscription cannot have push config set with bigquery config configured.");
        // The same request can take the push endpoint away.
        given().contentType("application/json")
                .body("{\"subscription\": {\"pushConfig\": {}, \"bigqueryConfig\": {\"table\": \"" + project
                        + ".ds.events\"}}, \"updateMask\": \"pushConfig,bigqueryConfig\"}")
                .when().patch(subscription).then().statusCode(200)
                .body("bigqueryConfig.table", equalTo(project + ".ds.events"))
                .body("$", not(hasKey("pushConfig")));
    }

    private static void refusedSubscription(String method, String path, String body, String message) {
        given().urlEncodingEnabled(false).contentType("application/json").body(body)
                .when().request(method, path)
                .then().statusCode(400)
                .body("error.status", equalTo("INVALID_ARGUMENT"))
                .body("error.message", equalTo(message));
    }

    // Clients that write proto JSON leave out a flag that is false.
    @Test
    void maskedFlagThatTheBodyLeavesOutBecomesFalse() {
        String project = "pubsub-rest-masked-flags";
        String base = "/v1/projects/" + project;
        given().contentType("application/json").body("{}").when().put(base + "/topics/events")
                .then().statusCode(200);
        int created = 0;
        for (String left : List.of("{}", "{\"retainAckedMessages\": null, \"enableExactlyOnceDelivery\": null}")) {
            String worker = base + "/subscriptions/worker" + created++;
            given().contentType("application/json").body("{\"topic\": \"projects/" + project + "/topics/events\","
                            + " \"retainAckedMessages\": true, \"enableExactlyOnceDelivery\": true}")
                    .when().put(worker).then().statusCode(200);

            patchedFlags(worker, left, "labels", true, true);
            patchedFlags(worker, left, "retainAckedMessages", false, true);
            patchedFlags(worker, left, "enableExactlyOnceDelivery", false, false);
        }
    }

    @Test
    void pushEndpointIsAllowedByAnUpdateThatLeavesOutItsExactlyOnceFlag() {
        String project = "pubsub-rest-masked-flag-push";
        String base = "/v1/projects/" + project;
        given().contentType("application/json").body("{}").when().put(base + "/topics/events")
                .then().statusCode(200);
        given().contentType("application/json").body("{\"topic\": \"projects/" + project + "/topics/events\","
                        + " \"enableExactlyOnceDelivery\": true}")
                .when().put(base + "/subscriptions/worker").then().statusCode(200);

        String push = "{\"subscription\": {\"pushConfig\": {\"pushEndpoint\": \"http://127.0.0.1:1/hook\"}},"
                + " \"updateMask\": \"pushConfig%s\"}";
        given().contentType("application/json").body(push.formatted(""))
                .when().patch(base + "/subscriptions/worker").then().statusCode(400);
        given().contentType("application/json").body(push.formatted(",enableExactlyOnceDelivery"))
                .when().patch(base + "/subscriptions/worker").then().statusCode(200)
                .body("enableExactlyOnceDelivery", equalTo(false))
                .body("pushConfig.pushEndpoint", equalTo("http://127.0.0.1:1/hook"));
    }

    private static void patchedFlags(String path, String body, String mask, boolean retainAcked, boolean exactlyOnce) {
        given().contentType("application/json")
                .body("{\"subscription\": " + body + ", \"updateMask\": \"" + mask + "\"}")
                .when().patch(path).then().statusCode(200);
        given().when().get(path).then().statusCode(200)
                .body("retainAckedMessages", equalTo(retainAcked))
                .body("enableExactlyOnceDelivery", equalTo(exactlyOnce));
    }

    private static String badAckDeadline(int seconds) {
        return "Invalid ack deadline given (ack_deadline=" + seconds + "). The ack deadline must be between 10 and"
                + " 600 seconds.";
    }

    private static void patchedAckDeadline(String path, String body, int seconds) {
        given().contentType("application/json").body(body)
                .when().patch(path)
                .then().statusCode(200).body("ackDeadlineSeconds", equalTo(seconds));
        given().when().get(path).then().statusCode(200).body("ackDeadlineSeconds", equalTo(seconds));
    }

    @Test
    void defaultAckDeadlineFollowsTheExactlyOnceFlagOfTheRequestOverRest() {
        String base = "/v1/projects/pubsub-rest-ack-deadline-default";
        given().contentType("application/json").body("{}").when().put(base + "/topics/events")
                .then().statusCode(200);
        String worker = base + "/subscriptions/worker";
        given().contentType("application/json").body("{\"topic\": \"projects/pubsub-rest-ack-deadline-default/topics/"
                        + "events\", \"enableExactlyOnceDelivery\": true}")
                .when().put(worker).then().statusCode(200).body("ackDeadlineSeconds", equalTo(60));

        patchedAckDeadline(worker, "{\"subscription\": {}, \"updateMask\": \"ackDeadlineSeconds\"}", 10);
        patchedAckDeadline(worker, "{\"subscription\": {\"enableExactlyOnceDelivery\": false},"
                + " \"updateMask\": \"enableExactlyOnceDelivery\"}", 10);
        given().when().get(worker).then().body("enableExactlyOnceDelivery", equalTo(false));
        patchedAckDeadline(worker, "{\"subscription\": {\"enableExactlyOnceDelivery\": true},"
                + " \"updateMask\": \"enableExactlyOnceDelivery\"}", 10);
        given().when().get(worker).then().body("enableExactlyOnceDelivery", equalTo(true));
        patchedAckDeadline(worker, "{\"subscription\": {\"enableExactlyOnceDelivery\": true},"
                + " \"updateMask\": \"ackDeadlineSeconds\"}", 60);
        patchedAckDeadline(worker, "{\"subscription\": {\"enableExactlyOnceDelivery\": false},"
                + " \"updateMask\": \"ackDeadlineSeconds\"}", 10);
    }

    @Test
    void ackDeadlineOutsideTenToSixHundredSecondsIsRefusedOverRest() {
        String project = "pubsub-rest-ack-deadline-range";
        String base = "/v1/projects/" + project;
        String events = "projects/" + project + "/topics/events";
        String topic = "\"topic\": \"" + events + "\"";
        String masked = ", \"updateMask\": \"ackDeadlineSeconds\"}";
        given().contentType("application/json").body("{}").when().put(base + "/topics/events")
                .then().statusCode(200);

        String refused = base + "/subscriptions/refused";
        for (int seconds : List.of(-1, 1, 9, 601)) {
            refusedSubscription("PUT", refused, "{" + topic + ", \"ackDeadlineSeconds\": " + seconds + "}",
                    badAckDeadline(seconds));
        }
        refusedSubscription("PUT", refused, "{" + topic + ", \"ack_deadline_seconds\": 700}", badAckDeadline(700));
        // Before the filter.
        refusedSubscription("PUT", refused, "{" + topic + ", \"ackDeadlineSeconds\": 700, \"filter\": \"bogus ::\"}",
                badAckDeadline(700));
        // After the dead letter policy and the lookup of the topic.
        refusedSubscription("PUT", refused, "{" + topic + ", \"ackDeadlineSeconds\": 5, "
                + deadLetterPolicy(events, 3) + "}", "The value for max_delivery_attempts is too small. You passed 3"
                + " in the request, but the minimum value is 5.");
        given().contentType("application/json")
                .body("{\"topic\": \"projects/" + project + "/topics/none\", \"ackDeadlineSeconds\": 700}")
                .when().put(refused).then().statusCode(404).body("error.status", equalTo("NOT_FOUND"));
        given().when().get(refused).then().statusCode(404);

        String lowest = base + "/subscriptions/lowest";
        given().contentType("application/json").body("{" + topic + ", \"ackDeadlineSeconds\": 10}")
                .when().put(lowest).then().statusCode(200).body("ackDeadlineSeconds", equalTo(10));
        String unnamed = base + "/subscriptions/unnamed";
        given().contentType("application/json").body("{" + topic + ", \"ackDeadlineSeconds\": 0}")
                .when().put(unnamed).then().statusCode(200).body("ackDeadlineSeconds", equalTo(10));
        String worker = base + "/subscriptions/worker";
        given().contentType("application/json").body("{" + topic + ", \"ackDeadlineSeconds\": 600}")
                .when().put(worker).then().statusCode(200).body("ackDeadlineSeconds", equalTo(600));
        // After the lookup of the name.
        given().contentType("application/json").body("{" + topic + ", \"ackDeadlineSeconds\": 700}")
                .when().put(worker).then().statusCode(409);

        for (int seconds : List.of(-1, 9, 601)) {
            refusedSubscription("PATCH", worker, "{\"subscription\": {\"ackDeadlineSeconds\": " + seconds + "}"
                    + masked, badAckDeadline(seconds));
        }
        // Before the retention and the dead letter policy.
        refusedSubscription("PATCH", worker, "{\"subscription\": {\"ackDeadlineSeconds\": 5,"
                + " \"messageRetentionDuration\": \"1s\"}, \"updateMask\":"
                + " \"ackDeadlineSeconds,messageRetentionDuration\"}", badAckDeadline(5));
        refusedSubscription("PATCH", worker, "{\"subscription\": {\"ackDeadlineSeconds\": 5, "
                + deadLetterPolicy(events, 3) + "}, \"updateMask\": \"ackDeadlineSeconds,deadLetterPolicy\"}",
                badAckDeadline(5));
        // After the lookup of the subscription and the paths of the mask.
        given().contentType("application/json").body("{\"subscription\": {\"ackDeadlineSeconds\": 5}" + masked)
                .when().patch(base + "/subscriptions/none").then().statusCode(404);
        refusedSubscription("PATCH", worker, "{\"subscription\": {\"ackDeadlineSeconds\": 5}, \"updateMask\":"
                + " \"ackDeadlineSeconds,deadLetterPolicy.bogus\"}",
                "Invalid update_mask provided in the UpdateSubscriptionRequest: 'dead_letter_policy.bogus' is not a"
                        + " known Subscription field. Note that field paths must be of the form 'push_config' rather"
                        + " than 'pushConfig'.");
        given().when().get(worker).then().statusCode(200).body("ackDeadlineSeconds", equalTo(600));

        // A deadline outside the mask is not read.
        patchedAckDeadline(worker, "{\"subscription\": {\"ackDeadlineSeconds\": 700, \"labels\": {\"team\": \"a\"}},"
                + " \"updateMask\": \"labels\"}", 600);
        patchedAckDeadline(worker, "{\"subscription\": {\"ackDeadlineSeconds\": 10}" + masked, 10);
        patchedAckDeadline(worker, "{\"subscription\": {\"ack_deadline_seconds\": 45},"
                + " \"updateMask\": \"ack_deadline_seconds\"}", 45);
        // The mask without a deadline stores ten seconds.
        patchedAckDeadline(worker, "{\"subscription\": {}" + masked, 10);
        patchedAckDeadline(worker, "{\"subscription\": {\"ackDeadlineSeconds\": 45}" + masked, 45);
        patchedAckDeadline(worker, "{\"subscription\": {\"ackDeadlineSeconds\": 0}" + masked, 10);
    }

    @Test
    void badResourceNameIsRefusedBeforeTheOtherChecksOverRest() {
        String base = "/v1/projects/pubsub-rest-names";
        String names = "projects/pubsub-rest-names";
        String labels = "\"labels\": {\"team\": \"A\"}";
        String missingTopic = "\"topic\": \"" + names + "/topics/missing\"";

        refusedSubscription("PUT", base + "/topics/ab", "{" + labels + "}", badName(names + "/topics/ab"));
        refusedSubscription("PUT", base + "/subscriptions/ab", "{" + missingTopic + ", " + labels + "}",
                badName(names + "/subscriptions/ab"));
        refusedSubscription("PUT", base + "/subscriptions/ab", "{\"topic\": \"bad\", " + labels + "}", badName("bad"));
        refusedSubscription("PUT", base + "/subscriptions/worker", "{}", badName(""));
        refusedSubscription("PUT", base + "/snapshots/ab", "{\"subscription\": \"" + names
                + "/subscriptions/missing\", " + labels + "}", badName(names + "/snapshots/ab"));
        refusedSubscription("PUT", base + "/snapshots/ab", "{\"subscription\": \"bad\"}", badName("bad"));
        refusedSubscription("PUT", base + "/snapshots/backup", "{}", badName(""));
        for (String kind : List.of("topics", "subscriptions", "snapshots")) {
            String refused = badName(names + "/" + kind + "/goog-events");
            String resource = base + "/" + kind + "/goog-events";
            refusedSubscription("GET", resource, "", refused);
            refusedSubscription("DELETE", resource, "", refused);
            refusedSubscription("GET", resource + ":getIamPolicy", "", refused);
            String field = kind.substring(0, kind.length() - 1);
            refusedSubscription("PATCH", resource, "{\"" + field + "\": {" + labels + "}}", refused);
            given().when().get(base + "/" + kind + "/missing").then().statusCode(404);
        }
        refusedSubscription("POST", base + "/subscriptions/ab:pull", "{}", badName(names + "/subscriptions/ab"));
        refusedSubscription("POST", base + "/subscriptions/ab:acknowledge", "{}",
                badName(names + "/subscriptions/ab"));
    }

    private static String badName(String name) {
        return "Invalid resource name given (name=" + name + "). Refer to"
                + " https://cloud.google.com/pubsub/docs/pubsub-basics#resource_names for more information.";
    }

    @Test
    void badLabelIsRefusedBeforeTheOtherChecksOverRest() {
        String base = "/v1/projects/pubsub-rest-label-checks";
        String badTtl = "\"expirationPolicy\": {\"ttl\": \"60s\"}, \"retryPolicy\": {\"minimumBackoff\": \"700s\"}";
        String labels = "\"labels\": {\"team\": \"A\"}";
        String refused = "You have passed an invalid argument to the service (argument=Invalid labels: Invalid field"
                + " \"labels.team\"; value \"A\" does not conform to regular expression"
                + " \"[\\p{Ll}\\p{Lo}\\p{N}_-]{0,63}\"; character \"A\" at position 0 is not a non-uppercased letter"
                + " (Unicode character class Ll or Lo), digit, hyphen, or underscore).";

        refusedSubscription("PUT", base + "/topics/topic", "{" + labels + ", \"messageRetentionDuration\": \"1s\"}",
                refused);
        refusedSubscription("PATCH", base + "/topics/topic", "{\"topic\": {" + labels + "}}", refused);
        refusedSubscription("PUT", base + "/subscriptions/sub",
                "{\"topic\": \"projects/pubsub-rest-label-checks/topics/topic\", " + labels + ", " + badTtl + "}",
                refused);
        refusedSubscription("PATCH", base + "/subscriptions/sub",
                "{\"subscription\": {" + labels + ", " + badTtl + "}}", refused);
        refusedSubscription("PUT", base + "/snapshots/snap", "{" + labels
                + ", \"subscription\": \"projects/pubsub-rest-label-checks/subscriptions/sub\"}", refused);
        refusedSubscription("PATCH", base + "/snapshots/snap", "{\"snapshot\": {" + labels + "}}", refused);
        given().when().get(base + "/topics/topic").then().statusCode(404);
    }

    @Test
    void labelsThatAreNoMapOfStringsAreRefusedOverRest() {
        String base = "/v1/projects/pubsub-rest-label-types";
        String bool = "\"labels\": {\"a\": null, \"b\": true}";
        String text = "\"labels\": \"x\"";

        for (String resource : List.of("Topic", "Subscription", "Snapshot")) {
            String field = resource.toLowerCase(Locale.ROOT);
            String url = base + "/" + field + "s/r";
            String created = "Snapshot".equals(resource) ? "CreateSnapshotRequest" : resource;
            refusedSubscription("PUT", url, "{" + bool + "}",
                    "Invalid value at 'labels[1].value' (TYPE_STRING), true");
            refusedSubscription("PATCH", url, "{\"" + field + "\": {" + bool + "}}",
                    "Invalid value at '" + field + ".labels[1].value' (TYPE_STRING), true");
            refusedSubscription("PUT", url, "{" + text + "}",
                    "Invalid value at 'labels' (type.googleapis.com/google.pubsub.v1." + created
                            + ".LabelsEntry), \"x\"");
            refusedSubscription("PATCH", url, "{\"" + field + "\": {" + text + "}}",
                    "Invalid value at '" + field + ".labels' (type.googleapis.com/google.pubsub.v1." + resource
                            + ".LabelsEntry), \"x\"");
        }
    }

    @Test
    void nullLabelIsIgnoredExceptForASnapshotOverRest() {
        String base = "/v1/projects/pubsub-rest-null-labels";
        String nulls = IntStream.range(0, 65).mapToObj(i -> "\"K" + i + "\": null").collect(Collectors.joining(", "));
        String ignored = "\"labels\": {\"a\": \"\", " + nulls + "}";
        String topic = "projects/pubsub-rest-null-labels/topics/topic";
        String subscription = "projects/pubsub-rest-null-labels/subscriptions/sub";

        labelsAfter("PUT", base + "/topics/topic", "{" + ignored + "}", Map.of("a", ""));
        labelsAfter("PATCH", base + "/topics/topic", "{\"topic\": {" + ignored + "}, \"updateMask\": \"labels\"}",
                Map.of("a", ""));
        labelsAfter("PUT", base + "/subscriptions/sub", "{" + ignored + ", \"topic\": \"" + topic + "\"}",
                Map.of("a", ""));
        labelsAfter("PATCH", base + "/subscriptions/sub",
                "{\"subscription\": {" + ignored + "}, \"updateMask\": \"labels\"}", Map.of("a", ""));

        String ofSubscription = ", \"subscription\": \"" + subscription + "\"}";
        labelsAfter("PUT", base + "/snapshots/snap", "{\"labels\": {\"a\": null}" + ofSubscription, Map.of("a", ""));
        labelsAfter("PATCH", base + "/snapshots/snap",
                "{\"snapshot\": {\"labels\": {\"b\": null}}, \"updateMask\": \"labels\"}", Map.of("b", ""));
        refusedSubscription("PUT", base + "/snapshots/snap2", "{\"labels\": {" + nulls + "}" + ofSubscription,
                "You have passed an invalid argument to the service (argument=Invalid labels: Invalid field"
                        + " \"labels\"; at most 64 entries allowed but found 65).");
    }

    private static void labelsAfter(String method, String path, String body, Map<String, String> labels) {
        given().contentType("application/json").body(body)
        .when().request(method, path)
        .then().statusCode(200).body("labels", equalTo(labels));
        given().when().get(path).then().statusCode(200).body("labels", equalTo(labels));
    }

    @Test
    void updateMaskThatIsMissingOrNamesNoMutableFieldIsRefusedOverRest() {
        String project = "pubsub-rest-update-masks";
        String base = "/v1/projects/" + project;
        String topic = base + "/topics/events";
        String worker = base + "/subscriptions/worker";
        given().when().put(topic).then().statusCode(200);
        given().contentType("application/json").body("{\"topic\": \"projects/" + project + "/topics/events\"}")
                .when().put(worker).then().statusCode(200);

        String subscription = "{\"subscription\": {\"labels\": {\"team\": \"a\"}, \"ackDeadlineSeconds\": 700,"
                + " \"enableMessageOrdering\": true}";
        String required = "The update_mask in the Update%sRequest must be set, and must contain a non-empty paths list.";
        refusedSubscription("PATCH", worker, subscription + "}", required.formatted("Subscription"));
        refusedSubscription("PATCH", worker, subscription + ", \"updateMask\": \"\"}",
                required.formatted("Subscription"));
        String invalid = "Invalid update_mask provided in the Update%sRequest: ";
        // The path is named by its proto name, and before the deadline is checked.
        refusedSubscription("PATCH", worker, subscription
                        + ", \"updateMask\": \"labels,enableMessageOrdering,ackDeadlineSeconds\"}",
                invalid.formatted("Subscription")
                        + "the 'enable_message_ordering' field in the Subscription is not mutable.");
        refusedSubscription("PATCH", worker + "?updateMask=pushConfig.bogus", subscription + "}",
                invalid.formatted("Subscription") + "'push_config.bogus' is not a known Subscription field. Note that"
                        + " field paths must be of the form 'push_config' rather than 'pushConfig'.");
        given().when().get(worker).then().statusCode(200).body("$", not(hasKey("labels")))
                .body("enableMessageOrdering", equalTo(false)).body("ackDeadlineSeconds", equalTo(10));

        String labels = "{\"topic\": {\"labels\": {\"team\": \"a\"}, \"messageRetentionDuration\": \"1s\"}";
        given().contentType("application/json").body(labels + "}").when().patch(topic).then().statusCode(400)
                .body("error.message", equalTo(required.formatted("Topic")));
        given().contentType("application/json").body(labels + ", \"updateMask\": \"labels,name\"}")
                .when().patch(topic).then().statusCode(400)
                .body("error.message", equalTo(invalid.formatted("Topic")
                        + "the 'name' field in the Topic is not mutable."));
        // The retention range comes before the paths.
        given().contentType("application/json").body(labels + ", \"updateMask\": \"name,messageRetentionDuration\"}")
                .when().patch(topic).then().statusCode(400)
                .body("error.message", startsWith("The value for message retention duration is out of bounds."));
        given().when().get(topic).then().statusCode(200).body("$", not(hasKey("labels")));

        String snapshot = base + "/snapshots/kept";
        String expireTime = given().contentType("application/json")
                .body("{\"subscription\": \"projects/" + project + "/subscriptions/worker\"}")
                .when().put(snapshot).then().statusCode(200).extract().path("expireTime");
        String later = "{\"snapshot\": {\"labels\": {\"team\": \"a\"}, \"expireTime\": \"2099-01-01T00:00:00Z\"}";
        given().contentType("application/json").body(later + "}").when().patch(snapshot).then().statusCode(400)
                .body("error.message", equalTo(required.formatted("Snapshot")));
        given().contentType("application/json").body(later + ", \"updateMask\": \"labels,expireTime\"}")
                .when().patch(snapshot).then().statusCode(400)
                .body("error.message", equalTo(invalid.formatted("Snapshot")
                        + "the 'expire_time' field in the Snapshot is not mutable."));
        given().contentType("application/json")
                .body("{\"snapshot\": {\"labels\": {}, \"expireTime\": \"soon\"}, \"updateMask\": \"labels\"}")
                .when().patch(snapshot).then().statusCode(400);
        given().when().get(snapshot).then().statusCode(200).body("$", not(hasKey("labels")))
                .body("expireTime", equalTo(expireTime));
    }

    @Test
    void subscriptionAndSnapshotOfADeletedTopicNameTheDeletedTopicOverRest() {
        String project = "pubsub-rest-deleted-topic";
        String base = "/v1/projects/" + project;
        String topic = "{\"topic\": \"projects/" + project + "/topics/events\"}";
        String worker = base + "/subscriptions/worker";
        String snapshot = base + "/snapshots/kept";
        given().contentType("application/json").body("{}").when().put(base + "/topics/events")
                .then().statusCode(200);
        given().contentType("application/json").body(topic).when().put(worker).then().statusCode(200);
        given().contentType("application/json")
                .body("{\"subscription\": \"projects/" + project + "/subscriptions/worker\"}")
                .when().put(snapshot).then().statusCode(200);

        given().when().delete(base + "/topics/events").then().statusCode(200);

        given().when().get(worker).then().statusCode(200).body("topic", equalTo("_deleted-topic_"));
        given().when().get(snapshot).then().statusCode(200).body("topic", equalTo("_deleted-topic_"));
        given().urlEncodingEnabled(false).when().post(worker + ":detach").then().statusCode(404)
                .body("error.status", equalTo("NOT_FOUND"));

        // A topic with the same name is another topic.
        given().contentType("application/json").body("{}").when().put(base + "/topics/events")
                .then().statusCode(200);
        given().contentType("application/json").body(topic).when().put(base + "/subscriptions/later")
                .then().statusCode(200).body("topic", equalTo("projects/" + project + "/topics/events"));

        given().when().get(worker).then().statusCode(200).body("topic", equalTo("_deleted-topic_"));
        given().when().get(base + "/subscriptions").then().statusCode(200)
                .body("subscriptions.find { it.name.endsWith('/worker') }.topic", equalTo("_deleted-topic_"))
                .body("subscriptions.find { it.name.endsWith('/later') }.topic",
                        equalTo("projects/" + project + "/topics/events"));
        given().when().get(base + "/snapshots").then().statusCode(200)
                .body("snapshots[0].topic", equalTo("_deleted-topic_"));
        given().when().get(base + "/topics/events/subscriptions").then().statusCode(200)
                .body("subscriptions", equalTo(List.of("projects/" + project + "/subscriptions/later")));
        given().when().get(base + "/topics/events/snapshots").then().statusCode(200)
                .body("$", anEmptyMap());
        given().urlEncodingEnabled(false).contentType("application/json")
                .body("{\"snapshot\": \"projects/" + project + "/snapshots/kept\"}")
                .when().post(base + "/subscriptions/later:seek").then().statusCode(400)
                .body("error.status", equalTo("FAILED_PRECONDITION"));
        given().contentType("application/json")
                .body("{\"subscription\": \"projects/" + project + "/subscriptions/worker\"}")
                .when().put(base + "/snapshots/late").then().statusCode(400)
                .body("error.status", equalTo("FAILED_PRECONDITION"))
                .body("error.message", equalTo("The operation could not be completed because the requested"
                        + " subscription is attached to a deleted topic."));
    }

    @Test
    void subscriptionIsServedAsActiveWithTheRetentionItsTopicHasNowOverRest() {
        String project = "pubsub-rest-subscription-state";
        String base = "/v1/projects/" + project;
        String topic = "\"topic\": \"projects/" + project + "/topics/events\"";
        String retentionMask = "\"updateMask\": \"messageRetentionDuration\"}";
        given().contentType("application/json").body("{\"messageRetentionDuration\": \"600s\"}")
                .when().put(base + "/topics/events").then().statusCode(200);

        String worker = base + "/subscriptions/worker";
        given().contentType("application/json").body("{" + topic + "}")
                .when().put(worker).then().statusCode(200)
                .body("state", equalTo("ACTIVE")).body("topicMessageRetentionDuration", equalTo("600s"));
        given().when().get(worker).then().statusCode(200)
                .body("state", equalTo("ACTIVE")).body("topicMessageRetentionDuration", equalTo("600s"));
        given().when().get(base + "/subscriptions").then().statusCode(200)
                .body("subscriptions[0].state", equalTo("ACTIVE"))
                .body("subscriptions[0].topicMessageRetentionDuration", equalTo("600s"));
        given().contentType("application/json")
                .body("{\"subscription\": {\"labels\": {\"team\": \"a\"}}, \"updateMask\": \"labels\"}")
                .when().patch(worker).then().statusCode(200)
                .body("state", equalTo("ACTIVE")).body("topicMessageRetentionDuration", equalTo("600s"));
        // Both fields are output only.
        given().contentType("application/json")
                .body("{" + topic + ", \"state\": \"RESOURCE_ERROR\", \"topicMessageRetentionDuration\": \"900s\"}")
                .when().put(base + "/subscriptions/other").then().statusCode(200)
                .body("state", equalTo("ACTIVE")).body("topicMessageRetentionDuration", equalTo("600s"));

        given().contentType("application/json")
                .body("{\"topic\": {\"messageRetentionDuration\": \"1200s\"}, " + retentionMask)
                .when().patch(base + "/topics/events").then().statusCode(200);
        given().when().get(worker).then().statusCode(200)
                .body("state", equalTo("ACTIVE")).body("topicMessageRetentionDuration", equalTo("1200s"));

        given().contentType("application/json").body("{\"topic\": {}, " + retentionMask)
                .when().patch(base + "/topics/events").then().statusCode(200);
        given().when().get(worker).then().statusCode(200)
                .body("state", equalTo("ACTIVE")).body("$", not(hasKey("topicMessageRetentionDuration")));

        given().contentType("application/json")
                .body("{\"topic\": {\"messageRetentionDuration\": \"600s\"}, " + retentionMask)
                .when().patch(base + "/topics/events").then().statusCode(200);
        given().when().delete(base + "/topics/events").then().statusCode(200);
        given().when().get(worker).then().statusCode(200)
                .body("state", equalTo("ACTIVE")).body("$", not(hasKey("topicMessageRetentionDuration")));
    }

    @Test
    void subscriptionOfATopicWhoseStoredRetentionIsNotADurationHasNoTopicRetentionOverRest() {
        String project = "pubsub-rest-subscription-state-old";
        String base = "/v1/projects/" + project;
        String topic = "projects/" + project + "/topics/events";
        // Releases before the REST duration check stored the text of the request.
        service.createTopic(topic, null, "soon");

        given().contentType("application/json").body("{\"topic\": \"" + topic + "\"}")
                .when().put(base + "/subscriptions/worker").then().statusCode(200)
                .body("state", equalTo("ACTIVE")).body("$", not(hasKey("topicMessageRetentionDuration")));
        given().when().get(base + "/subscriptions/worker").then().statusCode(200)
                .body("state", equalTo("ACTIVE")).body("$", not(hasKey("topicMessageRetentionDuration")));
        given().when().get(base + "/subscriptions").then().statusCode(200)
                .body("subscriptions[0].state", equalTo("ACTIVE"))
                .body("subscriptions[0]", not(hasKey("topicMessageRetentionDuration")));
    }

    private static String deadLetterPolicy(String topic, int maxDeliveryAttempts) {
        return "\"deadLetterPolicy\": {\"deadLetterTopic\": \"" + topic + "\", \"maxDeliveryAttempts\": "
                + maxDeliveryAttempts + "}";
    }

    private static String badDeadLetterTopic(String name) {
        return "Invalid resource name given (dead_letter_topic=" + name + "). Refer to"
                + " https://cloud.google.com/pubsub/docs/pubsub-basics#resource_names for more information.";
    }

    @Test
    void deadLetterPolicyWithABadTopicOrAttemptsOutOfRangeIsRefusedOverRest() {
        String project = "pubsub-rest-dead-letter";
        String base = "/v1/projects/" + project;
        String topic = "\"topic\": \"projects/" + project + "/topics/events\"";
        String dead = "projects/" + project + "/topics/dead";
        String other = "projects/" + project + "/topics/other";
        String none = "projects/" + project + "/topics/none";
        String tooFew = "The value for max_delivery_attempts is too small. You passed 3 in the request, but the"
                + " minimum value is 5.";
        String tooMany = "The value for max_delivery_attempts is too large. You passed 101 in the request, but the"
                + " maximum value is 100.";
        String push = "\"pushConfig\": {\"pushEndpoint\": \"http://127.0.0.1:1/hook\"}";
        String pushWithoutAccount = "\"pushConfig\": {\"pushEndpoint\": \"http://127.0.0.1:1/hook\","
                + " \"oidcToken\": {\"audience\": \"hook\"}}";
        String once = "\"enableExactlyOnceDelivery\": true";
        String withPush = "A subscription cannot have push config set with exactly once delivery configured.";
        for (String name : List.of("events", "dead", "other")) {
            given().contentType("application/json").body("{}").when().put(base + "/topics/" + name)
                    .then().statusCode(200);
        }

        String refused = base + "/subscriptions/refused";
        refusedSubscription("PUT", refused, "{" + topic + ", " + deadLetterPolicy(dead, 3) + "}", tooFew);
        refusedSubscription("PUT", refused, "{" + topic + ", " + deadLetterPolicy(dead, 101) + "}", tooMany);
        refusedSubscription("PUT", refused, "{" + topic + ", \"dead_letter_policy\": {\"dead_letter_topic\": \""
                + dead + "\", \"max_delivery_attempts\": 3}}", tooFew);
        // A policy without a topic, an empty one too.
        refusedSubscription("PUT", refused, "{" + topic + ", \"deadLetterPolicy\": {}}", badDeadLetterTopic(""));
        refusedSubscription("PUT", refused, "{" + topic + ", \"deadLetterPolicy\": {\"maxDeliveryAttempts\": 7}}",
                badDeadLetterTopic(""));
        // The name before the attempts, and the attempts before the lookup of the dead letter topic.
        refusedSubscription("PUT", refused, "{" + topic + ", " + deadLetterPolicy("bad", 3) + "}",
                badDeadLetterTopic("bad"));
        refusedSubscription("PUT", refused, "{" + topic + ", " + deadLetterPolicy(none, 3) + "}", tooFew);
        // Before the filter and the lookup of the topic.
        refusedSubscription("PUT", refused, "{\"topic\": \"" + none + "\", \"filter\": \"bogus ::\", "
                + deadLetterPolicy(dead, 3) + "}", tooFew);
        // After the check of exactly-once delivery.
        refusedSubscription("PUT", refused, "{" + topic + ", " + deadLetterPolicy(dead, 3) + ", " + push + ", "
                + once + "}", withPush);
        given().contentType("application/json").body("{\"topic\": \"projects/" + project + "/topics/gone\", "
                        + deadLetterPolicy(none, 5) + "}")
                .when().put(refused).then().statusCode(404)
                .body("error.status", equalTo("NOT_FOUND"))
                .body("error.message", equalTo("Resource not found (resource=none)."));
        given().when().get(refused).then().statusCode(404);

        // A null policy is none.
        String plain = base + "/subscriptions/plain";
        given().contentType("application/json").body("{" + topic + ", \"deadLetterPolicy\": null}")
                .when().put(plain).then().statusCode(200).body("$", not(hasKey("deadLetterPolicy")));
        // Before the lookup of the name.
        refusedSubscription("PUT", plain, "{" + topic + ", " + deadLetterPolicy(dead, 3) + "}", tooFew);

        refusedSubscription("PATCH", plain,
                "{\"subscription\": {" + deadLetterPolicy(dead, 3) + "}, \"updateMask\": \"deadLetterPolicy\"}",
                tooFew);
        refusedSubscription("PATCH", plain,
                "{\"subscription\": {" + deadLetterPolicy(dead, 101) + "}, \"updateMask\": \"deadLetterPolicy\"}",
                tooMany);
        refusedSubscription("PATCH", plain,
                "{\"subscription\": {\"deadLetterPolicy\": {}}, \"updateMask\": \"deadLetterPolicy\"}",
                badDeadLetterTopic(""));
        refusedSubscription("PATCH", plain,
                "{\"subscription\": {" + deadLetterPolicy("bad", 3) + "}, \"updateMask\": \"deadLetterPolicy\"}",
                badDeadLetterTopic("bad"));
        // The attempts alone leave a policy without a topic.
        refusedSubscription("PATCH", plain, "{\"subscription\": {\"deadLetterPolicy\": {\"maxDeliveryAttempts\": 7}},"
                + " \"updateMask\": \"deadLetterPolicy.maxDeliveryAttempts\"}", badDeadLetterTopic(""));
        refusedSubscription("PATCH", plain,
                "{\"subscription\": {" + deadLetterPolicy(dead, 7) + "}, \"updateMask\": \"deadLetterPolicy.bogus\"}",
                "Invalid update_mask provided in the UpdateSubscriptionRequest: 'dead_letter_policy.bogus' is not a"
                        + " known Subscription field. Note that field paths must be of the form 'push_config' rather"
                        + " than 'pushConfig'.");
        given().contentType("application/json")
                .body("{\"subscription\": {" + deadLetterPolicy(none, 5) + "}, \"updateMask\": \"deadLetterPolicy\"}")
                .when().patch(plain).then().statusCode(404)
                .body("error.status", equalTo("NOT_FOUND"))
                .body("error.message", equalTo("Resource not found (resource=none)."));
        given().contentType("application/json")
                .body("{\"subscription\": {" + deadLetterPolicy(dead, 3) + "}, \"updateMask\": \"deadLetterPolicy\"}")
                .when().patch(base + "/subscriptions/none").then().statusCode(404)
                .body("error.status", equalTo("NOT_FOUND"));
        // Before the OIDC account.
        refusedSubscription("PATCH", plain, "{\"subscription\": {" + deadLetterPolicy(dead, 3) + ", "
                + pushWithoutAccount + "}, \"updateMask\": \"deadLetterPolicy,pushConfig\"}", tooFew);
        // A policy outside the mask is not read.
        given().contentType("application/json").body("{\"subscription\": {" + deadLetterPolicy("bad", 3)
                        + ", \"labels\": {\"team\": \"a\"}}, \"updateMask\": \"labels\"}")
                .when().patch(plain).then().statusCode(200)
                .body("labels", equalTo(Map.of("team", "a")))
                .body("$", not(hasKey("deadLetterPolicy")));

        // The topic alone gives a policy with the default attempts.
        patchedDeadLetterPolicy(plain, deadLetterPolicy(dead, 50), "deadLetterPolicy.deadLetterTopic", dead, 5);
        refusedSubscription("PATCH", plain, "{\"subscription\": {\"deadLetterPolicy\": {\"maxDeliveryAttempts\": 3}},"
                + " \"updateMask\": \"deadLetterPolicy.maxDeliveryAttempts\"}", tooFew);
        patchedDeadLetterPolicy(plain, deadLetterPolicy(other, 9), "deadLetterPolicy.maxDeliveryAttempts", dead, 9);
        patchedDeadLetterPolicy(plain, "\"dead_letter_policy\": {\"max_delivery_attempts\": 16}",
                "dead_letter_policy.max_delivery_attempts", dead, 16);
        refusedSubscription("PATCH", plain,
                "{\"subscription\": {}, \"updateMask\": \"deadLetterPolicy.deadLetterTopic\"}",
                badDeadLetterTopic(""));
        patchedDeadLetterPolicy(plain, deadLetterPolicy(other, 50), "deadLetterPolicy.deadLetterTopic", other, 16);
        patchedDeadLetterPolicy(plain, deadLetterPolicy(dead, 14),
                "deadLetterPolicy.maxDeliveryAttempts,deadLetterPolicy.deadLetterTopic", dead, 14);
        // A request without a policy has zero attempts, which stand for the default.
        patchedDeadLetterPolicy(plain, "\"labels\": {}", "deadLetterPolicy.maxDeliveryAttempts", dead, 5);
        patchedDeadLetterPolicy(plain, deadLetterPolicy(dead, 100), "deadLetterPolicy", dead, 100);
        patchedDeadLetterPolicy(plain, deadLetterPolicy(dead, 0), "deadLetterPolicy", dead, 5);
        // The whole policy wins over a child path, and a null policy is none.
        given().contentType("application/json").body("{\"subscription\": {\"deadLetterPolicy\": null},"
                        + " \"updateMask\": \"deadLetterPolicy.maxDeliveryAttempts,deadLetterPolicy\"}")
                .when().patch(plain).then().statusCode(200).body("$", not(hasKey("deadLetterPolicy")));
        given().when().get(plain).then().statusCode(200).body("$", not(hasKey("deadLetterPolicy")));

        // After the check of exactly-once delivery.
        String exactlyOnce = base + "/subscriptions/once";
        given().contentType("application/json").body("{" + topic + ", " + once + "}")
                .when().put(exactlyOnce).then().statusCode(200);
        refusedSubscription("PATCH", exactlyOnce, "{\"subscription\": {" + deadLetterPolicy(dead, 3) + ", " + push
                + "}, \"updateMask\": \"deadLetterPolicy,pushConfig\"}", withPush);
    }

    private static void patchedDeadLetterPolicy(String path, String subscriptionFields, String mask, String topic,
            int maxDeliveryAttempts) {
        given().contentType("application/json")
                .body("{\"subscription\": {" + subscriptionFields + "}, \"updateMask\": \"" + mask + "\"}")
                .when().patch(path).then().statusCode(200)
                .body("deadLetterPolicy",
                        equalTo(Map.of("deadLetterTopic", topic, "maxDeliveryAttempts", maxDeliveryAttempts)));
    }

    @Test
    void pushOrBigQueryDeliveryWithExactlyOnceDeliveryIsRefusedOverRest() {
        String project = "pubsub-rest-exactly-once";
        String base = "/v1/projects/" + project;
        String topic = "\"topic\": \"projects/" + project + "/topics/events\"";
        String push = "\"pushConfig\": {\"pushEndpoint\": \"http://127.0.0.1:1/hook\"}";
        String badPush = "\"pushConfig\": {\"pushEndpoint\": \"http://127.0.0.1:1/hook\", \"oidcToken\": {},"
                + " \"attributes\": {\"x-goog-version\": \"v9\"}}";
        String bigQuery = "\"bigqueryConfig\": {\"table\": \"" + project + ".dataset.table\"}";
        String once = "\"enableExactlyOnceDelivery\": true";
        String withPush = "A subscription cannot have push config set with exactly once delivery configured.";
        String withBigQuery = "A subscription cannot have bigquery config set with exactly once delivery configured.";
        String backoff = "The value for minimum_backoff is out of bounds. You passed 11m40s in the request, but the"
                + " value must be between 0 and 10m.";
        String retention = "The value for message retention duration is out of bounds. You passed 1s in the request,"
                + " but the value must be between 10m and 744h.";
        given().contentType("application/json").body("{}").when().put(base + "/topics/events")
                .then().statusCode(200);

        String refused = base + "/subscriptions/refused";
        refusedSubscription("PUT", refused, "{" + topic + ", " + push + ", " + once + "}", withPush);
        refusedSubscription("PUT", refused, "{" + topic + ", " + bigQuery + ", " + once + "}", withBigQuery);
        refusedSubscription("PUT", refused, "{" + topic + ", " + push + ", " + bigQuery + ", " + once + "}",
                withPush);
        // Before the filter, the OIDC account, the endpoint version and the lookup of the topic.
        refusedSubscription("PUT", refused, "{\"topic\": \"projects/" + project + "/topics/none\", " + badPush
                + ", \"filter\": \"bogus ::\", " + once + "}", withPush);
        // After the retention and the retry policy.
        refusedSubscription("PUT", refused, "{" + topic + ", " + push + ", " + once
                + ", \"messageRetentionDuration\": \"1s\"}", retention);
        refusedSubscription("PUT", refused, "{" + topic + ", " + push + ", " + once
                + ", \"retryPolicy\": {\"minimumBackoff\": \"700s\"}}", backoff);
        given().when().get(refused).then().statusCode(404);

        // An empty endpoint makes no push subscription.
        String pulling = base + "/subscriptions/pulling";
        given().contentType("application/json")
                .body("{" + topic + ", \"pushConfig\": {\"pushEndpoint\": \"\"}, " + once + "}")
                .when().put(pulling).then().statusCode(200).body("enableExactlyOnceDelivery", equalTo(true));
        // Before the lookup of the name.
        refusedSubscription("PUT", pulling, "{" + topic + ", " + push + ", " + once + "}", withPush);

        for (String pushConfig : List.of(push, badPush)) {
            given().urlEncodingEnabled(false).contentType("application/json").body("{" + pushConfig + "}")
                    .when().post(pulling + ":modifyPushConfig")
                    .then().statusCode(400)
                    .body("error.status", equalTo("INVALID_ARGUMENT"))
                    .body("error.message", equalTo(withPush));
        }
        given().urlEncodingEnabled(false).contentType("application/json").body("{\"pushConfig\": {}}")
                .when().post(pulling + ":modifyPushConfig").then().statusCode(200);
        given().urlEncodingEnabled(false).contentType("application/json").body("{" + push + "}")
                .when().post(base + "/subscriptions/none:modifyPushConfig").then().statusCode(404)
                .body("error.status", equalTo("NOT_FOUND"));

        refusedSubscription("PATCH", pulling,
                "{\"subscription\": {" + push + "}, \"updateMask\": \"pushConfig\"}", withPush);
        refusedSubscription("PATCH", pulling,
                "{\"subscription\": {" + push + "}, \"updateMask\": \"pushConfig.pushEndpoint\"}", withPush);
        refusedSubscription("PATCH", pulling,
                "{\"subscription\": {" + bigQuery + "}, \"updateMask\": \"bigqueryConfig\"}", withBigQuery);
        refusedSubscription("PATCH", pulling,
                "{\"subscription\": {" + push + ", " + bigQuery + "}, \"updateMask\": \"pushConfig,bigqueryConfig\"}",
                withPush);
        refusedSubscription("PATCH", pulling,
                "{\"subscription\": {" + badPush + "}, \"updateMask\": \"pushConfig\"}", withPush);
        refusedSubscription("PATCH", pulling, "{\"subscription\": {" + push
                + ", \"retryPolicy\": {\"minimumBackoff\": \"700s\"}}, \"updateMask\": \"pushConfig,retryPolicy\"}",
                backoff);
        refusedSubscription("PATCH", pulling, "{\"subscription\": {" + push
                + ", \"messageRetentionDuration\": \"1s\"}, \"updateMask\": \"pushConfig,messageRetentionDuration\"}",
                retention);
        // A push config outside the mask is not read.
        given().contentType("application/json")
                .body("{\"subscription\": {\"labels\": {\"a\": \"b\"}, " + push + "}, \"updateMask\": \"labels\"}")
                .when().patch(pulling).then().statusCode(200)
                .body("pushConfig", not(hasKey("pushEndpoint")))
                .body("enableExactlyOnceDelivery", equalTo(true));

        // One request can turn exactly-once delivery off and set an endpoint, and the other way round.
        given().contentType("application/json")
                .body("{\"subscription\": {\"enableExactlyOnceDelivery\": false, " + push + "},"
                        + " \"updateMask\": \"enableExactlyOnceDelivery,pushConfig\"}")
                .when().patch(pulling).then().statusCode(200)
                .body("pushConfig.pushEndpoint", equalTo("http://127.0.0.1:1/hook"))
                .body("enableExactlyOnceDelivery", equalTo(false));
        refusedSubscription("PATCH", pulling,
                "{\"subscription\": {" + once + "}, \"updateMask\": \"enableExactlyOnceDelivery\"}", withPush);
        refusedSubscription("PATCH", pulling, "{\"subscription\": {" + once + ", " + push + "},"
                + " \"updateMask\": \"enableExactlyOnceDelivery,pushConfig\"}", withPush);
        given().contentType("application/json")
                .body("{\"subscription\": {\"enableExactlyOnceDelivery\": false},"
                        + " \"updateMask\": \"enableExactlyOnceDelivery\"}")
                .when().patch(pulling).then().statusCode(200);
        given().contentType("application/json")
                .body("{\"subscription\": {" + once + ", \"pushConfig\": {}},"
                        + " \"updateMask\": \"enableExactlyOnceDelivery,pushConfig\"}")
                .when().patch(pulling).then().statusCode(200)
                .body("pushConfig", not(hasKey("pushEndpoint")))
                .body("enableExactlyOnceDelivery", equalTo(true));

        String plain = base + "/subscriptions/plain";
        given().contentType("application/json").body("{" + topic + "}").when().put(plain).then().statusCode(200);
        refusedSubscription("PATCH", plain, "{\"subscription\": {" + once + ", " + bigQuery + "},"
                + " \"updateMask\": \"enableExactlyOnceDelivery,bigqueryConfig\"}", withBigQuery);
        // An endpoint outside the mask does not count.
        given().contentType("application/json")
                .body("{\"subscription\": {" + once + ", " + push + "}, \"updateMask\": \"enableExactlyOnceDelivery\"}")
                .when().patch(plain).then().statusCode(200)
                .body("pushConfig", not(hasKey("pushEndpoint")))
                .body("enableExactlyOnceDelivery", equalTo(true));
        // Exactly-once delivery outside the mask does not count either.
        String pushing = base + "/subscriptions/pushing";
        given().contentType("application/json").body("{" + topic + "}").when().put(pushing).then().statusCode(200);
        given().contentType("application/json")
                .body("{\"subscription\": {" + once + ", " + push + "}, \"updateMask\": \"pushConfig\"}")
                .when().patch(pushing).then().statusCode(200)
                .body("pushConfig.pushEndpoint", equalTo("http://127.0.0.1:1/hook"))
                .body("enableExactlyOnceDelivery", equalTo(false));

        createTable(project, "dataset", "table", "{\"name\": \"data\", \"type\": \"BYTES\"}");
        String exporting = base + "/subscriptions/exporting";
        given().contentType("application/json").body("{" + topic + ", " + bigQuery + "}")
                .when().put(exporting).then().statusCode(200);
        refusedSubscription("PATCH", exporting,
                "{\"subscription\": {" + once + "}, \"updateMask\": \"enableExactlyOnceDelivery\"}", withBigQuery);
        // An update over REST clears the BigQuery config that its mask names.
        given().contentType("application/json")
                .body("{\"subscription\": {" + once + "},"
                        + " \"updateMask\": \"enableExactlyOnceDelivery,bigqueryConfig\"}")
                .when().patch(exporting).then().statusCode(200)
                .body("$", not(hasKey("bigqueryConfig")))
                .body("enableExactlyOnceDelivery", equalTo(true));
    }

    @Test
    void expirationTtlUnderADayAndARetentionAboveTheTtlAreRefusedOverRest() {
        String base = "/v1/projects/pubsub-rest-expiration-checks";
        String topic = "\"topic\": \"projects/pubsub-rest-expiration-checks/topics/events\"";
        String tooSmall = "The value for expiration duration is too small. You passed 1h in the request, "
                + "but the minimum value is 24h.";
        given().contentType("application/json").body("{}").when().put(base + "/topics/events")
                .then().statusCode(200);

        refusedSubscription("PUT", base + "/subscriptions/refused",
                "{" + topic + ", \"expirationPolicy\": {\"ttl\": \"3600s\"}}", tooSmall);
        // The TTL comes before the retention range and the retry policy.
        refusedSubscription("PUT", base + "/subscriptions/refused", "{" + topic
                + ", \"expirationPolicy\": {\"ttl\": \"3600s\"}, \"messageRetentionDuration\": \"1s\","
                + " \"retryPolicy\": {\"minimumBackoff\": \"660s\"}}", tooSmall);
        refusedSubscription("PUT", base + "/subscriptions/refused", "{" + topic
                + ", \"expirationPolicy\": {\"ttl\": \"86400s\"}, \"messageRetentionDuration\": \"172800s\","
                + " \"retryPolicy\": {\"minimumBackoff\": \"660s\"}}",
                "The subscription's message retention duration (172800 seconds) cannot be greater than the TTL in the"
                        + " subscription's expiration policy (86400 seconds), since messages cannot be retained past"
                        + " subscription expiration.");
        // The retention range comes before the limit of the TTL.
        refusedSubscription("PUT", base + "/subscriptions/refused", "{" + topic
                + ", \"expirationPolicy\": {\"ttl\": \"86400s\"}, \"messageRetentionDuration\": \"2880000s\"}",
                "The value for message retention duration is out of bounds. You passed 800h in the request, but the"
                        + " value must be between 10m and 744h.");
        given().when().get(base + "/subscriptions/refused").then().statusCode(404);

        given().contentType("application/json")
                .body("{" + topic + ", \"expirationPolicy\": {\"ttl\": \"86400s\"},"
                        + " \"messageRetentionDuration\": \"86400s\"}")
                .when().put(base + "/subscriptions/day")
                .then().statusCode(200)
                .body("expirationPolicy.ttl", equalTo("86400s"))
                .body("messageRetentionDuration", equalTo("86400s"));
        given().contentType("application/json").body("{" + topic + "}")
                .when().put(base + "/subscriptions/week").then().statusCode(200);

        refusedSubscription("PATCH", base + "/subscriptions/week",
                "{\"subscription\": {\"expirationPolicy\": {\"ttl\": \"3600s\"}}, \"updateMask\": \"expirationPolicy\"}",
                tooSmall);
        refusedSubscription("PATCH", base + "/subscriptions/week",
                "{\"subscription\": {\"expirationPolicy\": {\"ttl\": \"345600s\"}},"
                        + " \"updateMask\": \"expirationPolicy.ttl\"}",
                "The subscription's message retention duration (604800 seconds) cannot be greater than the TTL in the"
                        + " subscription's expiration policy (345600 seconds), since messages cannot be retained past"
                        + " subscription expiration.");
        refusedSubscription("PATCH", base + "/subscriptions/day",
                "{\"subscription\": {\"messageRetentionDuration\": \"172800s\"},"
                        + " \"updateMask\": \"messageRetentionDuration\"}",
                "The subscription's message retention duration (172800 seconds) cannot be greater than the TTL in the"
                        + " subscription's expiration policy (86400 seconds), since messages cannot be retained past"
                        + " subscription expiration.");
        // A mask that leaves the policy alone does not read it.
        given().contentType("application/json")
                .body("{\"subscription\": {\"labels\": {\"a\": \"b\"}, \"expirationPolicy\": {\"ttl\": \"3600s\"},"
                        + " \"messageRetentionDuration\": \"172800s\"}, \"updateMask\": \"labels\"}")
                .when().patch(base + "/subscriptions/day")
                .then().statusCode(200)
                .body("labels", equalTo(Map.of("a", "b")))
                .body("expirationPolicy.ttl", equalTo("86400s"))
                .body("messageRetentionDuration", equalTo("86400s"));

        for (String unknown : List.of("bogus", "ttl.bogus")) {
            refusedSubscription("PATCH", base + "/subscriptions/week",
                    "{\"subscription\": {\"expirationPolicy\": {\"ttl\": \"864000s\"}},"
                            + " \"updateMask\": \"expirationPolicy." + unknown + "\"}",
                    "Invalid update_mask provided in the UpdateSubscriptionRequest: 'expiration_policy." + unknown
                            + "' is not a known Subscription field. Note that field paths must be of the form"
                            + " 'push_config' rather than 'pushConfig'.");
        }
        given().contentType("application/json")
                .body("{\"subscription\": {\"labels\": {\"a\": \"b\"}}, \"updateMask\": \"expirationPolicy.ttl\"}")
                .when().patch(base + "/subscriptions/week")
                .then().statusCode(200).body("expirationPolicy", anEmptyMap());
        Map<String, String> partMasks = new LinkedHashMap<>();
        partMasks.put("seconds", "864000s");
        partMasks.put("nanos", "864000.250s");
        partMasks.forEach((part, ttl) -> given().contentType("application/json")
                .body("{\"subscription\": {\"expirationPolicy\": {\"ttl\": \"864000.250s\"}},"
                        + " \"updateMask\": \"expirationPolicy.ttl." + part + "\"}")
                .when().patch(base + "/subscriptions/week")
                .then().statusCode(200).body("expirationPolicy", equalTo(Map.of("ttl", ttl))));
        given().contentType("application/json")
                .body("{\"subscription\": {\"labels\": {\"a\": \"b\"}}, \"updateMask\": \"expirationPolicy\"}")
                .when().patch(base + "/subscriptions/week")
                .then().statusCode(200).body("expirationPolicy", equalTo(Map.of("ttl", "2678400s")));
        given().when().get(base + "/subscriptions/week").then().statusCode(200)
                .body("$", not(hasKey("labels")))
                .body("expirationPolicy", equalTo(Map.of("ttl", "2678400s")))
                .body("messageRetentionDuration", equalTo("604800s"));
    }

    @Test
    void expirationPolicyOfTheWrongShapeIsRefusedOverRest() {
        String base = "/v1/projects/pubsub-rest-expiration-shape";
        String topic = "\"topic\": \"projects/pubsub-rest-expiration-shape/topics/events\"";
        String duration = " (type.googleapis.com/google.protobuf.Duration), Field 'ttl', ";
        given().contentType("application/json").body("{}").when().put(base + "/topics/events")
                .then().statusCode(200);
        given().contentType("application/json").body("{" + topic + "}")
                .when().put(base + "/subscriptions/worker").then().statusCode(200);

        Map<String, String> refusedPolicies = new LinkedHashMap<>();
        refusedPolicies.put("{\"ttl\": \"abc\"}", "Invalid value at 'subscription.expiration_policy.ttl'" + duration
                + "Illegal duration format; duration must end with 's'");
        refusedPolicies.put("{\"ttl\": 86400}", "Invalid value at 'subscription.expiration_policy.ttl'" + duration
                + "Invalid data type for duration, value is 86400");
        refusedPolicies.put("\"86400s\"", "Invalid value at 'subscription.expiration_policy'"
                + " (type.googleapis.com/google.pubsub.v1.ExpirationPolicy), \"86400s\"");
        refusedPolicies.put("[]", "Invalid JSON payload received. Unknown name \"expirationPolicy\" at 'subscription':"
                + " Proto field is not repeating, cannot start list.");
        refusedPolicies.put("{\"ttl\": \"864000s\", \"bogus\": 1}", "Invalid JSON payload received. Unknown name"
                + " \"bogus\" at 'subscription.expiration_policy': Cannot find field.");
        refusedPolicies.put("true", "Invalid value at 'subscription.expiration_policy'"
                + " (type.googleapis.com/google.pubsub.v1.ExpirationPolicy), true");
        refusedPolicies.put("7", "Invalid value at 'subscription.expiration_policy'"
                + " (type.googleapis.com/google.pubsub.v1.ExpirationPolicy), 7");
        refusedPolicies.forEach((policy, message) -> refusedSubscription("PATCH", base + "/subscriptions/worker",
                "{\"subscription\": {\"expirationPolicy\": " + policy + "}, \"updateMask\": \"expirationPolicy\"}",
                message));
        // The list error prints the name as sent.
        refusedSubscription("PATCH", base + "/subscriptions/worker",
                "{\"subscription\": {\"expiration_policy\": []}, \"updateMask\": \"expirationPolicy\"}",
                "Invalid JSON payload received. Unknown name \"expiration_policy\" at 'subscription': Proto field is"
                        + " not repeating, cannot start list.");
        refusedSubscription("PUT", base + "/subscriptions/refused", "{" + topic + ", \"expiration_policy\": []}",
                "Invalid JSON payload received. Unknown name \"expiration_policy\": Proto field is not repeating,"
                        + " cannot start list.");
        // Each spelling is read when a body has both, and the checks see what the two leave.
        refusedSubscription("PATCH", base + "/subscriptions/worker",
                "{\"subscription\": {\"expirationPolicy\": {\"ttl\": \"864000s\"}, \"expiration_policy\": []},"
                        + " \"updateMask\": \"expirationPolicy\"}",
                "Invalid JSON payload received. Unknown name \"expiration_policy\" at 'subscription': Proto field is"
                        + " not repeating, cannot start list.");
        refusedSubscription("PATCH", base + "/subscriptions/worker",
                "{\"subscription\": {\"expirationPolicy\": {\"ttl\": \"1382400s\"},"
                        + " \"expiration_policy\": {\"ttl\": \"3600s\"}}, \"updateMask\": \"expirationPolicy\"}",
                "The value for expiration duration is too small. You passed 1h in the request, but the minimum value"
                        + " is 24h.");
        // The JSON is read whatever the mask names, and before the subscription is looked up.
        refusedSubscription("PATCH", base + "/subscriptions/worker",
                "{\"subscription\": {\"labels\": {\"a\": \"b\"}, \"expirationPolicy\": {\"ttl\": \"abc\"}},"
                        + " \"updateMask\": \"labels\"}",
                "Invalid value at 'subscription.expiration_policy.ttl'" + duration
                        + "Illegal duration format; duration must end with 's'");
        refusedSubscription("PATCH", base + "/subscriptions/missing",
                "{\"subscription\": {\"expirationPolicy\": {\"ttl\": \"abc\"}}, \"updateMask\": \"expirationPolicy\"}",
                "Invalid value at 'subscription.expiration_policy.ttl'" + duration
                        + "Illegal duration format; duration must end with 's'");
        refusedSubscription("PUT", base + "/subscriptions/worker",
                "{" + topic + ", \"expirationPolicy\": {\"ttl\": \"abc\"}}",
                "Invalid value at 'expiration_policy.ttl'" + duration
                        + "Illegal duration format; duration must end with 's'");
        given().when().get(base + "/subscriptions/worker").then().statusCode(200)
                .body("$", not(hasKey("labels")))
                .body("expirationPolicy", equalTo(Map.of("ttl", "2678400s")));

        Map<String, Object> acceptedPolicies = new LinkedHashMap<>();
        acceptedPolicies.put("\"expirationPolicy\": {\"ttl\": \"864000.5s\"}", Map.of("ttl", "864000.500s"));
        acceptedPolicies.put("\"expirationPolicy\": {\"ttl\": \" 864001s\"}", Map.of("ttl", "864001s"));
        acceptedPolicies.put("\"expirationPolicy\": {\"ttl\": null}", Map.of());
        acceptedPolicies.put("\"expiration_policy\": {\"ttl\": \"864000s\"}", Map.of("ttl", "864000s"));
        acceptedPolicies.put("\"expirationPolicy\": null", Map.of("ttl", "2678400s"));
        // In both spellings the later TTL wins, and a later policy without one leaves the earlier TTL.
        acceptedPolicies.put("\"expirationPolicy\": {\"ttl\": \"864000s\"},"
                + " \"expiration_policy\": {\"ttl\": \"950400s\"}", Map.of("ttl", "950400s"));
        acceptedPolicies.put("\"expiration_policy\": {\"ttl\": \"950400s\"},"
                + " \"expirationPolicy\": {\"ttl\": \"864000s\"}", Map.of("ttl", "864000s"));
        acceptedPolicies.put("\"expirationPolicy\": {\"ttl\": \"1036800s\"}, \"expiration_policy\": {}",
                Map.of("ttl", "1036800s"));
        acceptedPolicies.put("\"expirationPolicy\": {\"ttl\": \"1209600s\"},"
                + " \"expiration_policy\": {\"ttl\": null}", Map.of("ttl", "1209600s"));
        acceptedPolicies.put("\"expirationPolicy\": {\"ttl\": \"1296000s\"}, \"expiration_policy\": null",
                Map.of("ttl", "1296000s"));
        acceptedPolicies.put("\"expirationPolicy\": {\"ttl\": \"3600s\"},"
                + " \"expiration_policy\": {\"ttl\": \"1382400s\"}", Map.of("ttl", "1382400s"));
        acceptedPolicies.forEach((policy, served) -> given().contentType("application/json")
                .body("{\"subscription\": {" + policy + "}, \"updateMask\": \"expirationPolicy\"}")
                .when().patch(base + "/subscriptions/worker")
                .then().statusCode(200).body("expirationPolicy", equalTo(served)));
        given().contentType("application/json").body("{" + topic + ", \"expirationPolicy\": {\"ttl\": null}}")
                .when().put(base + "/subscriptions/never")
                .then().statusCode(200)
                .body("expirationPolicy", anEmptyMap())
                .body("messageRetentionDuration", equalTo("604800s"));
    }

    @Test
    void messageRetentionThatIsNotADurationIsRefusedOverRest() {
        String base = "/v1/projects/pubsub-rest-retention-text";
        String topic = "projects/pubsub-rest-retention-text/topics/events";
        String invalidValue = " (type.googleapis.com/google.protobuf.Duration), Field 'messageRetentionDuration', ";
        given().contentType("application/json").body("{\"messageRetentionDuration\": \"600.5s\"}")
                .when().put(base + "/topics/events")
                .then().statusCode(200).body("messageRetentionDuration", equalTo("600.500s"));

        given().contentType("application/json")
                .body("{\"topic\": \"" + topic + "\", \"messageRetentionDuration\": \"400000000000s\"}")
                .when().put(base + "/subscriptions/worker")
                .then().statusCode(400)
                .body("error.status", equalTo("INVALID_ARGUMENT"))
                .body("error.message", equalTo("Invalid value at 'message_retention_duration'" + invalidValue
                        + "Duration value exceeds limits"));
        given().contentType("application/json")
                .body("{\"topic\": \"" + topic + "\", \"messageRetentionDuration\": 600}")
                .when().put(base + "/subscriptions/worker")
                .then().statusCode(400)
                .body("error.message", equalTo("Invalid value at 'message_retention_duration'" + invalidValue
                        + "Invalid data type for duration, value is 600"));
        given().when().get(base + "/subscriptions/worker").then().statusCode(404);

        given().contentType("application/json")
                .body("{\"topic\": \"" + topic + "\", \"messageRetentionDuration\": \"600.5s\"}")
                .when().put(base + "/subscriptions/worker")
                .then().statusCode(200).body("messageRetentionDuration", equalTo("600.500s"));
        given().contentType("application/json")
                .body("{\"subscription\": {\"messageRetentionDuration\": \"abc\"}, \"updateMask\": \"labels\"}")
                .when().patch(base + "/subscriptions/worker")
                .then().statusCode(400)
                .body("error.message", equalTo("Invalid value at 'subscription.message_retention_duration'"
                        + invalidValue + "Illegal duration format; duration must end with 's'"));
        given().contentType("application/json")
                .body("{\"subscription\": {\"messageRetentionDuration\": \"abc\"},"
                        + " \"updateMask\": \"messageRetentionDuration\"}")
                .when().patch(base + "/subscriptions/missing")
                .then().statusCode(400);
        given().contentType("application/json")
                .body("{\"topic\": {\"messageRetentionDuration\": \"400000000000s\"},"
                        + " \"updateMask\": \"messageRetentionDuration\"}")
                .when().patch(base + "/topics/events")
                .then().statusCode(400)
                .body("error.message", equalTo("Invalid value at 'topic.message_retention_duration'" + invalidValue
                        + "Duration value exceeds limits"));
        given().when().get(base + "/subscriptions/worker").then().statusCode(200)
                .body("messageRetentionDuration", equalTo("600.500s"));
    }

    @Test
    void topicMessageRetentionOutsideTheRangeIsRefusedOverRest() {
        String base = "/v1/projects/pubsub-rest-topic-retention";

        given().contentType("application/json")
                .body("{\"messageRetentionDuration\": \"1s\"}")
                .when().put(base + "/topics/events")
                .then().statusCode(400)
                .body("error.status", equalTo("INVALID_ARGUMENT"))
                .body("error.message", equalTo("The value for message retention duration is out of bounds."
                        + " You passed 1s in the request, but the value must be between 10m and 744h."));
        given().when().get(base + "/topics/events").then().statusCode(404);

        given().contentType("application/json")
                .body("{\"messageRetentionDuration\": \"600s\"}")
                .when().put(base + "/topics/events")
                .then().statusCode(200).body("messageRetentionDuration", equalTo("600s"));
        given().contentType("application/json")
                .body("{\"topic\": {\"messageRetentionDuration\": \"2678401s\"},"
                        + " \"updateMask\": \"messageRetentionDuration\"}")
                .when().patch(base + "/topics/events")
                .then().statusCode(400)
                .body("error.status", equalTo("INVALID_ARGUMENT"))
                .body("error.message", equalTo("The value for message retention duration is out of bounds."
                        + " You passed 744h1s in the request, but the value must be between 10m and 744h."));
        given().contentType("application/json")
                .body("{\"topic\": {\"messageRetentionDuration\": \"300s\", \"labels\": {\"env\": \"ci\"}},"
                        + " \"updateMask\": \"labels\"}")
                .when().patch(base + "/topics/events")
                .then().statusCode(200)
                .body("labels.env", equalTo("ci"))
                .body("messageRetentionDuration", equalTo("600s"));
        given().contentType("application/json")
                .body("{\"topic\": {\"messageRetentionDuration\": \"2678400s\"},"
                        + " \"updateMask\": \"messageRetentionDuration\"}")
                .when().patch(base + "/topics/events")
                .then().statusCode(200).body("messageRetentionDuration", equalTo("2678400s"));
    }

    @Test
    void emptyListIsLeftOutOfTheAnswerOverRest() {
        String base = "/v1/projects/pubsub-rest-empty-lists";
        for (String list : List.of("/topics", "/subscriptions", "/snapshots")) {
            given().when().get(base + list).then().statusCode(200).body("$", anEmptyMap());
        }
        given().when().put(base + "/topics/events").then().statusCode(200);
        given().when().get(base + "/topics").then().statusCode(200).body("topics", hasSize(1));
        for (String list : List.of("/subscriptions", "/snapshots", "/topics/events/subscriptions",
                "/topics/events/snapshots")) {
            given().when().get(base + list).then().statusCode(200).body("$", anEmptyMap());
        }
    }

    @Test
    void topicSubscriptionsAreListedAndPagedOverRest() {
        String project = "pubsub-rest-topic-subs";
        String base = "/v1/projects/" + project;
        String first = "projects/" + project + "/subscriptions/first";
        String second = "projects/" + project + "/subscriptions/second";

        given().when().put(base + "/topics/events").then().statusCode(200);
        given().when().put(base + "/topics/other").then().statusCode(200);
        for (String subscription : List.of("first", "second")) {
            given().contentType("application/json")
                    .body("{\"topic\": \"projects/" + project + "/topics/events\"}")
                    .when().put(base + "/subscriptions/" + subscription).then().statusCode(200);
        }
        given().contentType("application/json")
                .body("{\"topic\": \"projects/" + project + "/topics/other\"}")
                .when().put(base + "/subscriptions/elsewhere").then().statusCode(200);

        given().when().get(base + "/topics/events/subscriptions").then().statusCode(200)
                .body("subscriptions", containsInAnyOrder(first, second))
                .body("$", not(hasKey("nextPageToken")));

        JsonPath firstPage = given().queryParam("pageSize", 1)
                .when().get(base + "/topics/events/subscriptions")
                .then().statusCode(200)
                .body("subscriptions", hasSize(1))
                .body("nextPageToken", notNullValue())
                .extract().jsonPath();
        String remaining = firstPage.getString("subscriptions[0]").equals(first) ? second : first;
        given().queryParam("pageSize", 1).queryParam("pageToken", firstPage.getString("nextPageToken"))
                .when().get(base + "/topics/events/subscriptions")
                .then().statusCode(200)
                .body("subscriptions", equalTo(List.of(remaining)))
                .body("$", not(hasKey("nextPageToken")));

        given().when().get(base + "/topics/missing/subscriptions")
                .then().statusCode(404).body("error.status", equalTo("NOT_FOUND"));
    }

    @Test
    void detachOverRestMarksTheSubscriptionDetached() {
        String project = "pubsub-rest-detach";
        String base = "/v1/projects/" + project;

        given().when().put(base + "/topics/events").then().statusCode(200);
        given().contentType("application/json")
                .body("{\"topic\": \"projects/" + project + "/topics/events\"}")
                .when().put(base + "/subscriptions/reader").then().statusCode(200)
                .body("detached", equalTo(false));

        given().urlEncodingEnabled(false)
                .when().post(base + "/subscriptions/reader:detach")
                .then().statusCode(200).body("$", anEmptyMap());

        given().when().get(base + "/subscriptions/reader").then().statusCode(200)
                .body("detached", equalTo(true));
        given().when().get(base + "/topics/events/subscriptions").then().statusCode(200)
                .body("$", anEmptyMap());
        Map<String, String> bodies = Map.of(
                "detach", "{}",
                "pull", "{\"maxMessages\": 1}",
                "acknowledge", "{\"ackIds\": [\"x\"]}",
                "modifyAckDeadline", "{\"ackIds\": [\"x\"], \"ackDeadlineSeconds\": 10}",
                "seek", "{\"time\": \"2026-01-01T00:00:00Z\"}");
        bodies.forEach((method, body) -> given().urlEncodingEnabled(false).contentType("application/json").body(body)
                .when().post(base + "/subscriptions/reader:" + method)
                .then().statusCode(400)
                .body("error.status", equalTo("FAILED_PRECONDITION"))
                .body("error.message", equalTo("This method is not supported on detached subscriptions.")));
        given().urlEncodingEnabled(false)
                .when().post(base + "/subscriptions/missing:detach")
                .then().statusCode(404).body("error.status", equalTo("NOT_FOUND"));
    }

    @Test
    void pushEndpointThatIsNotAUrlIsRefusedOverRest() {
        String topic = "projects/pubsub-rest-push-endpoint/topics/events";
        String sub = "/v1/projects/pubsub-rest-push-endpoint/subscriptions/reader";
        given().when().put("/v1/" + topic).then().statusCode(200);

        for (String endpoint : List.of("abc", " ")) {
            String pushConfig = "\"pushConfig\": {\"pushEndpoint\": \"" + endpoint + "\"}";
            String refused = "Invalid push endpoint given (endpoint=" + endpoint + "). Refer to"
                    + " https://cloud.google.com/pubsub/subscriber#create for more information.";
            given().contentType("application/json").body("{\"topic\": \"" + topic + "\", " + pushConfig + "}")
                    .when().put(sub).then().statusCode(400).body("error.message", equalTo(refused));
            given().when().get(sub).then().statusCode(404);
            given().contentType("application/json").body("{\"topic\": \"" + topic + "\"}")
                    .when().put(sub).then().statusCode(200);
            patchSubscription(sub, "{" + pushConfig + "}", "pushConfig", 400, "error.message", refused);
            patchSubscription(sub, "{" + pushConfig + "}", "pushConfig.pushEndpoint", 400, "error.message", refused);
            given().urlEncodingEnabled(false).contentType("application/json").body("{" + pushConfig + "}")
                    .when().post(sub + ":modifyPushConfig").then().statusCode(400)
                    .body("error.message", equalTo(refused));
            given().when().get(sub).then().statusCode(200).body("pushConfig", anEmptyMap());
            given().when().delete(sub).then().statusCode(200);
        }
    }

    @Test
    void modifyPushConfigOverRestSetsAndClearsThePushEndpoint() {
        String project = "pubsub-rest-modify-push";
        String base = "/v1/projects/" + project;

        given().when().put(base + "/topics/events").then().statusCode(200);
        given().contentType("application/json")
                .body("{\"topic\": \"projects/" + project + "/topics/events\"}")
                .when().put(base + "/subscriptions/reader").then().statusCode(200);

        given().urlEncodingEnabled(false).contentType("application/json")
                .body("{\"pushConfig\": {\"pushEndpoint\": \"http://127.0.0.1:1/hook\"}}")
                .when().post(base + "/subscriptions/reader:modifyPushConfig")
                .then().statusCode(200).body("$", anEmptyMap());
        given().when().get(base + "/subscriptions/reader").then().statusCode(200)
                .body("pushConfig.pushEndpoint", equalTo("http://127.0.0.1:1/hook"));

        given().urlEncodingEnabled(false).contentType("application/json")
                .body("{\"pushConfig\": {}}")
                .when().post(base + "/subscriptions/reader:modifyPushConfig")
                .then().statusCode(200).body("$", anEmptyMap());
        given().when().get(base + "/subscriptions/reader").then().statusCode(200)
                .body("pushConfig", anEmptyMap());

        given().urlEncodingEnabled(false).contentType("application/json")
                .body("{\"pushConfig\": {\"pushEndpoint\": \"http://127.0.0.1:1/hook\","
                        + " \"oidcToken\": {\"audience\": \"https://aud.test\"}}}")
                .when().post(base + "/subscriptions/reader:modifyPushConfig")
                .then().statusCode(400).body("error.status", equalTo("INVALID_ARGUMENT"));
        given().urlEncodingEnabled(false).contentType("application/json")
                .body("{\"pushConfig\": {}}")
                .when().post(base + "/subscriptions/missing:modifyPushConfig")
                .then().statusCode(404).body("error.status", equalTo("NOT_FOUND"));
    }

    @Test
    void presentRetryPolicyIsKeptWithTheDefaultBackoffsForUnsetFields() {
        String project = "pubsub-rest-retry-policy";
        String base = "/v1/projects/" + project;
        String topic = "projects/" + project + "/topics/events";

        given().when().put(base + "/topics/events").then().statusCode(200);
        given().contentType("application/json")
                .body("{\"topic\": \"" + topic + "\", \"retryPolicy\": {}}")
                .when().put(base + "/subscriptions/empty").then().statusCode(200)
                .body("retryPolicy.minimumBackoff", equalTo("10s"))
                .body("retryPolicy.maximumBackoff", equalTo("600s"));
        given().contentType("application/json")
                .body("{\"topic\": \"" + topic + "\", \"retryPolicy\": {\"minimumBackoff\": \"15s\"}}")
                .when().put(base + "/subscriptions/partial").then().statusCode(200)
                .body("retryPolicy.minimumBackoff", equalTo("15s"))
                .body("retryPolicy.maximumBackoff", equalTo("600s"));
        given().contentType("application/json")
                .body("{\"topic\": \"" + topic + "\"}")
                .when().put(base + "/subscriptions/absent").then().statusCode(200)
                .body("$", not(hasKey("retryPolicy")));

        given().contentType("application/json")
                .body("{\"subscription\": {\"retryPolicy\": {\"minimumBackoff\": \"20s\","
                        + " \"maximumBackoff\": \"30s\"}}, \"updateMask\": \"retryPolicy\"}")
                .when().patch(base + "/subscriptions/absent").then().statusCode(200)
                .body("retryPolicy.minimumBackoff", equalTo("20s"))
                .body("retryPolicy.maximumBackoff", equalTo("30s"));
        given().contentType("application/json")
                .body("{\"subscription\": {\"retryPolicy\": {\"minimumBackoff\": \"25s\","
                        + " \"maximumBackoff\": \"100s\"}}, \"updateMask\": \"retryPolicy.maximumBackoff\"}")
                .when().patch(base + "/subscriptions/absent").then().statusCode(200)
                .body("retryPolicy", equalTo(Map.of("minimumBackoff", "20s", "maximumBackoff", "100s")));
        given().contentType("application/json")
                .body("{\"subscription\": {\"retryPolicy\": {\"maximumBackoff\": \"5s\"}},"
                        + " \"updateMask\": \"retryPolicy.minimumBackoff\"}")
                .when().patch(base + "/subscriptions/absent").then().statusCode(200)
                .body("retryPolicy", equalTo(Map.of("minimumBackoff", "10s", "maximumBackoff", "100s")));
        given().contentType("application/json")
                .body("{\"subscription\": {\"retryPolicy\": {\"minimumBackoff\": \"601s\"}},"
                        + " \"updateMask\": \"retryPolicy.maximumBackoff\"}")
                .when().patch(base + "/subscriptions/absent").then().statusCode(400);
        given().contentType("application/json")
                .body("{\"subscription\": {\"retryPolicy\": {}}, \"updateMask\": \"retryPolicy\"}")
                .when().patch(base + "/subscriptions/absent").then().statusCode(200)
                .body("retryPolicy.minimumBackoff", equalTo("10s"))
                .body("retryPolicy.maximumBackoff", equalTo("600s"));
        given().contentType("application/json")
                .body("{\"subscription\": {}, \"updateMask\": \"retryPolicy\"}")
                .when().patch(base + "/subscriptions/absent").then().statusCode(200)
                .body("$", not(hasKey("retryPolicy")));
        given().when().get(base + "/subscriptions/absent").then().statusCode(200)
                .body("$", not(hasKey("retryPolicy")));
    }

    @Test
    void retryPolicyOutOfRangeOrWithAnUnknownNameIsRefusedOverRest() {
        String project = "pubsub-rest-retry-policy-range";
        String base = "/v1/projects/" + project;
        String topic = "projects/" + project + "/topics/events";
        String outOfBounds = "The value for minimum_backoff is out of bounds. You passed 10m1s in the request,"
                + " but the value must be between 0 and 10m.";

        given().when().put(base + "/topics/events").then().statusCode(200);
        given().contentType("application/json")
                .body("{\"topic\": \"" + topic + "\", \"retryPolicy\": {\"minimumBackoff\": \"601s\"}}")
                .when().put(base + "/subscriptions/reader").then().statusCode(400)
                .body("error.status", equalTo("INVALID_ARGUMENT"))
                .body("error.message", equalTo(outOfBounds));
        given().contentType("application/json")
                .body("{\"topic\": \"" + topic + "\", \"retryPolicy\":"
                        + " {\"minimumBackoff\": \"100s\", \"maximumBackoff\": \"50s\"}}")
                .when().put(base + "/subscriptions/reader").then().statusCode(400)
                .body("error.message",
                        equalTo("The specified maximum_backoff 50s cannot be smaller than minimum_backoff 1m40s."));
        given().contentType("application/json")
                .body("{\"topic\": \"" + topic + "\", \"retryPolicy\": {\"minimumBackoff\": \"15s\", \"bogus\": \"1\"}}")
                .when().put(base + "/subscriptions/reader").then().statusCode(400)
                .body("error.status", equalTo("INVALID_ARGUMENT"))
                .body("error.message", equalTo("Invalid JSON payload received. Unknown name \"bogus\""
                        + " at 'retry_policy': Cannot find field."));
        // The JSON is read before anything is checked, the labels too.
        given().contentType("application/json")
                .body("{\"topic\": \"" + topic + "\", \"labels\": {\"BAD\": \"x\"},"
                        + " \"retryPolicy\": {\"minimum_backoff\": \"abc\"}}")
                .when().put(base + "/subscriptions/reader").then().statusCode(400)
                .body("error.message", equalTo("Invalid value at 'retry_policy.minimum_backoff'"
                        + " (type.googleapis.com/google.protobuf.Duration), Field 'minimum_backoff',"
                        + " Illegal duration format; duration must end with 's'"));
        given().when().get(base + "/subscriptions/reader").then().statusCode(404);

        given().contentType("application/json")
                .body("{\"topic\": \"" + topic + "\", \"retryPolicy\": {\"minimumBackoff\": null, \"maximumBackoff\": \"5s\"}}")
                .when().put(base + "/subscriptions/reader").then().statusCode(200)
                .body("retryPolicy.minimumBackoff", equalTo("5s"))
                .body("retryPolicy.maximumBackoff", equalTo("5s"));
        given().contentType("application/json")
                .body("{\"subscription\": {\"retryPolicy\": {\"minimumBackoff\": \"601s\"}},"
                        + " \"updateMask\": \"retryPolicy\"}")
                .when().patch(base + "/subscriptions/reader").then().statusCode(400)
                .body("error.message", equalTo(outOfBounds));
        given().contentType("application/json")
                .body("{\"subscription\": {\"retryPolicy\": {\"minimumBackoff\": \"601s\"}},"
                        + " \"updateMask\": \"retryPolicy\"}")
                .when().patch(base + "/subscriptions/missing").then().statusCode(400)
                .body("error.message", equalTo(outOfBounds));
        // The policy is read even when the mask does not name it.
        patchSubscription(base + "/subscriptions/reader",
                "{\"labels\": {\"BAD\": \"x\"}, \"retryPolicy\": \"abc\"}", "labels",
                400, "error.message", "Invalid value at 'subscription.retry_policy'"
                        + " (type.googleapis.com/google.pubsub.v1.RetryPolicy), \"abc\"");
        patchSubscription(base + "/subscriptions/reader", "{\"retryPolicy\": {\"maximumBackoff\": 5}}", "retryPolicy",
                400, "error.message", "Invalid value at 'subscription.retry_policy.maximum_backoff'"
                        + " (type.googleapis.com/google.protobuf.Duration), Field 'maximumBackoff',"
                        + " Invalid data type for duration, value is 5");
        given().when().get(base + "/subscriptions/reader").then().statusCode(200)
                .body("retryPolicy.minimumBackoff", equalTo("5s"))
                .body("retryPolicy.maximumBackoff", equalTo("5s"));
    }

    @Test
    void retryPolicyStoredByAnOlderBuildCanBeSentBackOverRest() {
        String project = "pubsub-rest-retry-policy-old";
        String base = "/v1/projects/" + project;
        String topic = "projects/" + project + "/topics/events";
        service.createTopic(topic);
        service.createSubscription("projects/" + project + "/subscriptions/reader", topic, 10,
                null, false, null, null, null, null, null,
                Map.of("minimumBackoff", "10s", "maximumBackoff", "5s"), null, 0, false, false);

        given().when().get(base + "/subscriptions/reader").then().statusCode(200)
                .body("retryPolicy.minimumBackoff", equalTo("5s"))
                .body("retryPolicy.maximumBackoff", equalTo("5s"));
        given().contentType("application/json")
                .body("{\"subscription\": {\"labels\": {\"env\": \"ci\"},"
                        + " \"retryPolicy\": {\"minimumBackoff\": \"5s\", \"maximumBackoff\": \"5s\"}},"
                        + " \"updateMask\": \"labels\"}")
                .when().patch(base + "/subscriptions/reader").then().statusCode(200)
                .body("labels.env", equalTo("ci"))
                .body("retryPolicy.minimumBackoff", equalTo("5s"));
    }

    @Test
    void retryPolicyTakesProtoFieldNamesAndAnswersWithJsonNames() {
        String project = "pubsub-rest-retry-policy-names";
        String base = "/v1/projects/" + project;
        String topic = "projects/" + project + "/topics/events";

        given().when().put(base + "/topics/events").then().statusCode(200);
        given().contentType("application/json")
                .body("{\"topic\": \"" + topic + "\", \"retryPolicy\": {\"minimum_backoff\": \"15s\"}}")
                .when().put(base + "/subscriptions/reader").then().statusCode(200)
                .body("retryPolicy.size()", equalTo(2))
                .body("retryPolicy.minimumBackoff", equalTo("15s"))
                .body("retryPolicy.maximumBackoff", equalTo("600s"));
        given().contentType("application/json")
                .body("{\"subscription\": {\"retryPolicy\": {\"minimum_backoff\": \"20s\","
                        + " \"maximumBackoff\": \"100s\"}}, \"updateMask\": \"retryPolicy\"}")
                .when().patch(base + "/subscriptions/reader").then().statusCode(200)
                .body("retryPolicy.size()", equalTo(2))
                .body("retryPolicy.minimumBackoff", equalTo("20s"))
                .body("retryPolicy.maximumBackoff", equalTo("100s"));
        given().contentType("application/json")
                .body("{\"subscription\": {\"retryPolicy\": {\"maximum_backoff\": \"50s\"}},"
                        + " \"updateMask\": \"retryPolicy\"}")
                .when().patch(base + "/subscriptions/reader").then().statusCode(200)
                .body("retryPolicy.size()", equalTo(2))
                .body("retryPolicy.minimumBackoff", equalTo("10s"))
                .body("retryPolicy.maximumBackoff", equalTo("50s"));
    }

    @Test
    void pushConfigOidcTokenRoundTripsAndAPushConfigMaskClearsIt() {
        String project = "pubsub-rest-oidc";
        given().contentType("application/json").body("{}")
                .when().put("/v1/projects/" + project + "/topics/topic").then().statusCode(200);

        given().contentType("application/json")
                .body("""
                        {
                          "topic": "projects/pubsub-rest-oidc/topics/topic",
                          "pushConfig": {
                            "pushEndpoint": "http://127.0.0.1:1/hook",
                            "oidcToken": {"serviceAccountEmail": "sa@p.iam.gserviceaccount.com"}
                          }
                        }
                        """)
                .when().put("/v1/projects/" + project + "/subscriptions/sub")
                .then()
                .statusCode(200)
                .body("pushConfig.oidcToken.serviceAccountEmail", equalTo("sa@p.iam.gserviceaccount.com"))
                .body("pushConfig.oidcToken", not(hasKey("audience")));

        given().contentType("application/json")
                .body("""
                        {
                          "subscription": {
                            "pushConfig": {
                              "pushEndpoint": "http://127.0.0.1:1/hook",
                              "oidcToken": {"serviceAccountEmail": "sa@p.iam.gserviceaccount.com",
                                            "audience": "https://aud.test"}
                            }
                          },
                          "updateMask": "push_config"
                        }
                        """)
                .when().patch("/v1/projects/" + project + "/subscriptions/sub")
                .then()
                .statusCode(200)
                .body("pushConfig.oidcToken.audience", equalTo("https://aud.test"));

        given().contentType("application/json")
                .body("""
                        {
                          "subscription": {"pushConfig": {"pushEndpoint": "http://127.0.0.1:1/hook"}},
                          "updateMask": "push_config"
                        }
                        """)
                .when().patch("/v1/projects/" + project + "/subscriptions/sub")
                .then()
                .statusCode(200)
                .body("pushConfig.pushEndpoint", equalTo("http://127.0.0.1:1/hook"))
                .body("pushConfig", not(hasKey("oidcToken")));

        given().when().get("/v1/projects/" + project + "/subscriptions/sub")
                .then()
                .statusCode(200)
                .body("pushConfig", not(hasKey("oidcToken")));
    }

    private String oidcSub;

    private void createOidcSubscription(String project) {
        oidcSub = "/v1/projects/" + project + "/subscriptions/sub";
        given().contentType("application/json").body("{}")
                .when().put("/v1/projects/" + project + "/topics/topic").then().statusCode(200);
        given().contentType("application/json")
                .body("""
                        {
                          "topic": "projects/%s/topics/topic",
                          "pushConfig": {
                            "pushEndpoint": "http://127.0.0.1:1/hook",
                            "oidcToken": {"serviceAccountEmail": "sa@p.iam.gserviceaccount.com",
                                          "audience": "https://aud.test"}
                          }
                        }
                        """.formatted(project))
                .when().put(oidcSub).then().statusCode(200);
    }

    private void patchOidcSubscription(String pushConfig, String updateMask, int status) {
        given().contentType("application/json")
                .body("{\"subscription\": {\"pushConfig\": " + pushConfig + "}, \"updateMask\": \""
                        + updateMask + "\"}")
                .when().patch(oidcSub).then().statusCode(status);
    }

    private void assertOidcSubscriptionIntact() {
        given().when().get(oidcSub).then().statusCode(200)
                .body("pushConfig.pushEndpoint", equalTo("http://127.0.0.1:1/hook"))
                .body("pushConfig.oidcToken.serviceAccountEmail", equalTo("sa@p.iam.gserviceaccount.com"))
                .body("pushConfig.oidcToken.audience", equalTo("https://aud.test"));
    }

    @Test
    void audienceOnlyMaskKeepsEndpointAndServiceAccount() {
        createOidcSubscription("pubsub-oidc-mask-aud");

        patchOidcSubscription("{\"oidcToken\": {\"audience\": \"https://new.test\"}}",
                "pushConfig.oidcToken.audience", 200);

        given().when().get(oidcSub).then().statusCode(200)
                .body("pushConfig.pushEndpoint", equalTo("http://127.0.0.1:1/hook"))
                .body("pushConfig.oidcToken.serviceAccountEmail", equalTo("sa@p.iam.gserviceaccount.com"))
                .body("pushConfig.oidcToken.audience", equalTo("https://new.test"));
    }

    @Test
    void endpointOnlyMaskKeepsTheOidcToken() {
        createOidcSubscription("pubsub-oidc-mask-ep");

        patchOidcSubscription("{\"pushEndpoint\": \"http://127.0.0.1:1/other\"}",
                "pushConfig.pushEndpoint", 200);

        given().when().get(oidcSub).then().statusCode(200)
                .body("pushConfig.pushEndpoint", equalTo("http://127.0.0.1:1/other"))
                .body("pushConfig.oidcToken.serviceAccountEmail", equalTo("sa@p.iam.gserviceaccount.com"))
                .body("pushConfig.oidcToken.audience", equalTo("https://aud.test"));
    }

    @Test
    void oidcTokenMaskReplacesTheTokenAndKeepsTheEndpoint() {
        createOidcSubscription("pubsub-oidc-mask-tok");

        patchOidcSubscription("{\"oidcToken\": {\"serviceAccountEmail\": \"other@p.iam.gserviceaccount.com\"}}",
                "pushConfig.oidcToken", 200);

        given().when().get(oidcSub).then().statusCode(200)
                .body("pushConfig.pushEndpoint", equalTo("http://127.0.0.1:1/hook"))
                .body("pushConfig.oidcToken.serviceAccountEmail", equalTo("other@p.iam.gserviceaccount.com"))
                .body("pushConfig.oidcToken", not(hasKey("audience")));
    }

    @Test
    void unsupportedPushConfigChildMaskIsRejectedAndChangesNothing() {
        createOidcSubscription("pubsub-oidc-mask-bad");

        given().contentType("application/json")
                .body("""
                        {
                          "subscription": {"ackDeadlineSeconds": 55,
                                           "pushConfig": {"pushEndpoint": "http://127.0.0.1:1/other"}},
                          "updateMask": "ackDeadlineSeconds,pushConfig.bogus"
                        }
                        """)
                .when().patch(oidcSub).then().statusCode(400);

        assertOidcSubscriptionIntact();
        given().when().get(oidcSub).then().statusCode(200).body("ackDeadlineSeconds", equalTo(10));
    }

    private static void patchSubscription(String path, String subscription, String updateMask, int status,
            String attributesPath, Object attributes) {
        given().contentType("application/json")
                .body("{\"subscription\": " + subscription + ", \"updateMask\": \"" + updateMask + "\"}")
                .when().patch(path).then().statusCode(status).body(attributesPath, equalTo(attributes));
    }

    @Test
    void pushAttributesMaskIsAcceptedAndTheUpdateResponseCarriesTheAttributes() {
        String project = "pubsub-push-attributes";
        String sub = "/v1/projects/" + project + "/subscriptions/sub";
        given().contentType("application/json").body("{}")
                .when().put("/v1/projects/" + project + "/topics/topic").then().statusCode(200);
        given().contentType("application/json")
                .body("{\"topic\": \"projects/" + project + "/topics/topic\", "
                        + "\"pushConfig\": {\"attributes\": {\"x-goog-version\": \"v1beta1\"}}}")
                .when().put(sub).then().statusCode(200).body("pushConfig", anEmptyMap());

        given().contentType("application/json")
                .body("""
                        {
                          "subscription": {"labels": {"foo": "bar", "bat": "baz"},
                                           "pushConfig": {"attributes": {"x-goog-version": "v1beta1"}}},
                          "updateMask": "labels,pushConfig.attributes"
                        }
                        """)
                .when().patch(sub).then().statusCode(200)
                .body("labels", equalTo(Map.of("foo", "bar", "bat", "baz")))
                .body("pushConfig", equalTo(Map.of("attributes", Map.of("x-goog-version", "v1beta1"))));
        given().when().get(sub).then().statusCode(200)
                .body("labels", equalTo(Map.of("foo", "bar", "bat", "baz")))
                .body("pushConfig", anEmptyMap());

        patchSubscription(sub, "{\"pushConfig\": {\"attributes\": {\"foo\": \"bar\"}}}", "push_config.attributes",
                200, "pushConfig.attributes", Map.of("foo", "bar", "x-goog-version", "v1"));
        patchSubscription(sub, "{\"pushConfig\": {\"attributes\": {\"x-goog-version\": \"V1BETA2\"}}}",
                "pushConfig", 200, "pushConfig.attributes", Map.of("x-goog-version", "v1beta2"));
        // A mask that leaves the attributes alone reads none from the request.
        patchSubscription(sub, "{\"labels\": {\"a\": \"b\"}, "
                + "\"pushConfig\": {\"attributes\": {\"x-goog-version\": \"v9\"}}}",
                "labels", 200, "pushConfig.attributes", Map.of("x-goog-version", "v1"));

        for (String mask : List.of("pushConfig.attributes", "pushConfig")) {
            patchSubscription(sub, "{\"labels\": {\"c\": \"d\"}, "
                    + "\"pushConfig\": {\"attributes\": {\"x-goog-version\": \"v9\"}}}",
                    "labels," + mask, 400, "error.message",
                    "Invalid push endpoint version given in push config (version=v9).");
        }
        given().urlEncodingEnabled(false).contentType("application/json")
                .body("{\"pushConfig\": {\"attributes\": {\"x-goog-version\": \"v9\"}}}")
                .when().post(sub + ":modifyPushConfig").then().statusCode(400)
                .body("error.status", equalTo("INVALID_ARGUMENT"))
                .body("error.message", equalTo("Invalid push endpoint version given in push config (version=v9)."));
        given().when().get(sub).then().statusCode(200)
                .body("labels", equalTo(Map.of("a", "b")))
                .body("pushConfig", anEmptyMap());
    }

    @Test
    void pushSubscriptionKeepsItsEndpointVersionAndShowsItOnCreateAndUpdateOnly() {
        String project = "pubsub-push-version";
        String sub = "/v1/projects/" + project + "/subscriptions/sub";
        String topic = "\"topic\": \"projects/" + project + "/topics/topic\"";
        given().contentType("application/json").body("{}")
                .when().put("/v1/projects/" + project + "/topics/topic").then().statusCode(200);
        given().contentType("application/json")
                .body("{" + topic + ", \"pushConfig\": {\"pushEndpoint\": \"http://127.0.0.1:1/hook\", "
                        + "\"attributes\": {\"x-goog-version\": \"v9\"}}}")
                .when().put(sub).then().statusCode(400)
                .body("error.message", equalTo("Invalid push endpoint version given in push config (version=v9)."));
        given().when().get(sub).then().statusCode(404);

        given().contentType("application/json")
                .body("{" + topic + ", \"pushConfig\": {\"pushEndpoint\": \"http://127.0.0.1:1/hook\", "
                        + "\"attributes\": {\"x-goog-version\": \"V1BETA2\", \"foo\": \"bar\"}}}")
                .when().put(sub).then().statusCode(200)
                .body("pushConfig", equalTo(Map.of("pushEndpoint", "http://127.0.0.1:1/hook",
                        "attributes", Map.of("x-goog-version", "v1beta2"))));
        given().when().get(sub).then().statusCode(200)
                .body("pushConfig", equalTo(Map.of("pushEndpoint", "http://127.0.0.1:1/hook")));
        given().when().get("/v1/projects/" + project + "/subscriptions").then().statusCode(200)
                .body("subscriptions[0].pushConfig", equalTo(Map.of("pushEndpoint", "http://127.0.0.1:1/hook")));

        patchSubscription(sub, "{\"labels\": {\"a\": \"b\"}}", "labels",
                200, "pushConfig.attributes", Map.of("x-goog-version", "v1beta2"));
        patchSubscription(sub, "{\"pushConfig\": {\"pushEndpoint\": \"http://127.0.0.1:1/other\"}}",
                "pushConfig.pushEndpoint", 200, "pushConfig",
                Map.of("pushEndpoint", "http://127.0.0.1:1/other", "attributes", Map.of("x-goog-version", "v1beta2")));

        given().urlEncodingEnabled(false).contentType("application/json")
                .body("{\"pushConfig\": {\"pushEndpoint\": \"http://127.0.0.1:1/hook\", "
                        + "\"attributes\": {\"x-goog-version\": \"v1beta1\"}}}")
                .when().post(sub + ":modifyPushConfig").then().statusCode(200);
        patchSubscription(sub, "{\"labels\": {\"c\": \"d\"}}", "labels",
                200, "pushConfig.attributes", Map.of("x-goog-version", "v1beta1"));
        // The whole push config is replaced, so the version goes back to the default.
        patchSubscription(sub, "{\"pushConfig\": {\"pushEndpoint\": \"http://127.0.0.1:1/hook\"}}",
                "pushConfig", 200, "pushConfig.attributes", Map.of("x-goog-version", "v1"));
    }

    @Test
    void pushWrapperRoundTripsAndNeedsAPushEndpointInAnUpdateOverRest() {
        String project = "pubsub-push-wrapper";
        String sub = "/v1/projects/" + project + "/subscriptions/sub";
        String topic = "\"topic\": \"projects/" + project + "/topics/topic\"";
        String noEndpoint = "Cannot set push wrapper without an existing push endpoint or setting a push endpoint.";
        Map<String, Object> withMetadata = Map.of("noWrapper", Map.of("writeMetadata", true));
        given().contentType("application/json").body("{}")
                .when().put("/v1/projects/" + project + "/topics/topic").then().statusCode(200);
        given().contentType("application/json")
                .body("{" + topic + ", \"pushConfig\": {\"noWrapper\": {}, \"pubsubWrapper\": {}}}")
                .when().put(sub).then().statusCode(400)
                .body("error.message", equalTo("Invalid value at 'push_config' (oneof), oneof field 'wrapper' is"
                        + " already set. Cannot set 'pubsubWrapper'"));

        // Pub/Sub keeps the wrapper of a new pull subscription, but an update may not set one.
        given().contentType("application/json")
                .body("{" + topic + ", \"push_config\": {\"no_wrapper\": {\"write_metadata\": true}}}")
                .when().put(sub).then().statusCode(200).body("pushConfig", equalTo(withMetadata));
        given().when().get(sub).then().statusCode(200).body("pushConfig", equalTo(withMetadata));
        patchSubscription(sub, "{\"pushConfig\": {\"pubsubWrapper\": {}}}", "pushConfig",
                400, "error.message", noEndpoint);
        // The version is checked before the wrapper, and the wrapper before the token.
        patchSubscription(sub, "{\"pushConfig\": {\"pubsubWrapper\": {}, \"attributes\": {\"x-goog-version\": \"v9\"}}}",
                "pushConfig", 400, "error.message",
                "Invalid push endpoint version given in push config (version=v9).");
        patchSubscription(sub, "{\"pushConfig\": {\"pubsubWrapper\": {}, \"oidcToken\": {\"audience\": \"a\"}}}",
                "pushConfig", 400, "error.message", noEndpoint);
        patchSubscription(sub, "{\"pushConfig\": {\"noWrapper\": {\"writeMetadata\": 1}}}", "pushConfig",
                400, "error.message", "Invalid value at 'subscription.push_config.no_wrapper.write_metadata'"
                        + " (TYPE_BOOL), 1");

        patchSubscription(sub, "{\"pushConfig\": {\"pushEndpoint\": \"http://127.0.0.1:1/hook\"}}",
                "pushConfig.pushEndpoint", 200, "pushConfig", Map.of("pushEndpoint", "http://127.0.0.1:1/hook",
                        "noWrapper", Map.of("writeMetadata", true), "attributes", Map.of("x-goog-version", "v1")));
        patchSubscription(sub, "{}", "pushConfig.noWrapper.writeMetadata", 200, "pushConfig.noWrapper", Map.of());
        given().urlEncodingEnabled(false).contentType("application/json")
                .body("{\"pushConfig\": {\"noWrapper\": {}, \"oidcToken\": {\"audience\": \"a\"}}}")
                .when().post(sub + ":modifyPushConfig").then().statusCode(400)
                .body("error.message", equalTo(noEndpoint));
        given().urlEncodingEnabled(false).contentType("application/json")
                .body("{\"pushConfig\": {\"pushEndpoint\": \"http://127.0.0.1:1/hook\", \"pubsubWrapper\": {}}}")
                .when().post(sub + ":modifyPushConfig").then().statusCode(200);
        given().when().get(sub).then().statusCode(200).body("pushConfig",
                equalTo(Map.of("pushEndpoint", "http://127.0.0.1:1/hook", "pubsubWrapper", Map.of())));
        patchSubscription(sub, "{}", "pushConfig", 200, "pushConfig",
                Map.of("attributes", Map.of("x-goog-version", "v1")));
        given().when().get(sub).then().statusCode(200).body("pushConfig", anEmptyMap());
    }

    @Test
    void pushAttributesThatAreNoMapOfStringsAreRefusedAndChangeNothing() {
        String project = "pubsub-push-malformed";
        String sub = "/v1/projects/" + project + "/subscriptions/sub";
        String topic = "\"topic\": \"projects/" + project + "/topics/topic\"";
        String hook = "\"pushEndpoint\": \"http://127.0.0.1:1/hook\"";
        String entry = " (type.googleapis.com/google.pubsub.v1.PushConfig.AttributesEntry), ";
        given().contentType("application/json").body("{}")
                .when().put("/v1/projects/" + project + "/topics/topic").then().statusCode(200);

        given().contentType("application/json")
                .body("{" + topic + ", \"pushConfig\": {" + hook + ", \"attributes\": {\"a\": 1}}}")
                .when().put(sub).then().statusCode(400)
                .body("error.status", equalTo("INVALID_ARGUMENT"))
                .body("error.message",
                        equalTo("Invalid value at 'push_config.attributes[0].value' (TYPE_STRING), 1"));
        given().when().get(sub).then().statusCode(404);
        given().contentType("application/json")
                .body("{" + topic + ", \"pushConfig\": {" + hook
                        + ", \"attributes\": {\"x-goog-version\": \"v1beta1\"}}}")
                .when().put(sub).then().statusCode(200);

        // Pub/Sub parses the whole body, so the mask does not have to name the attributes.
        for (String mask : List.of("labels,pushConfig.attributes", "labels")) {
            patchSubscription(sub, "{\"labels\": {\"a\": \"b\"}, \"pushConfig\": {\"attributes\": \"x\"}}",
                    mask, 400, "error.message",
                    "Invalid value at 'subscription.push_config.attributes'" + entry + "\"x\"");
            patchSubscription(sub, "{\"labels\": {\"a\": \"b\"}, \"pushConfig\": {\"attributes\": [\"x\"]}}",
                    mask, 400, "error.message", "Invalid value at 'subscription.push_config' (Map), "
                            + "Cannot bind a list to map for field 'attributes'.");
            patchSubscription(sub, "{\"labels\": {\"a\": \"b\"}, "
                    + "\"pushConfig\": {\"attributes\": {\"a\": \"ok\", \"b\": null, \"c\": 1.0}}}",
                    mask, 400, "error.message",
                    "Invalid value at 'subscription.push_config.attributes[2].value' (TYPE_STRING), 1");
        }
        given().urlEncodingEnabled(false).contentType("application/json")
                .body("{\"pushConfig\": {" + hook + ", \"attributes\": {\"a\": true}}}")
                .when().post(sub + ":modifyPushConfig").then().statusCode(400)
                .body("error.status", equalTo("INVALID_ARGUMENT"))
                .body("error.message",
                        equalTo("Invalid value at 'push_config.attributes[0].value' (TYPE_STRING), true"));

        // 1e400 is no double. Pub/Sub adds a cut of the body around the number.
        patchSubscription(sub, "{\"pushConfig\": {\"attributes\": {\"a\": 1e400}}}", "pushConfig.attributes",
                400, "error.message", "Invalid JSON payload received. Number exceeds the range of double.");
        patchSubscription(sub, "{\"pushConfig\": {\"attributes\": {\"a\": 1e22}}}", "pushConfig.attributes",
                400, "error.message",
                "Invalid value at 'subscription.push_config.attributes[0].value' (TYPE_STRING), 1e+22");

        given().when().get(sub).then().statusCode(200).body("$", not(hasKey("labels")));
        patchSubscription(sub, "{\"labels\": {\"c\": \"d\"}}", "labels",
                200, "pushConfig.attributes", Map.of("x-goog-version", "v1beta1"));
        patchSubscription(sub, "{\"pushConfig\": {\"attributes\": {\"a\": null}}}", "pushConfig.attributes",
                200, "pushConfig.attributes", Map.of("a", "", "x-goog-version", "v1"));
        patchSubscription(sub, "{\"pushConfig\": {\"attributes\": {\"x-goog-version\": null}}}",
                "pushConfig.attributes", 400, "error.message",
                "Invalid push endpoint version given in push config (version=).");
    }

    @Test
    void protoFieldNamesAreReadInRequestBodiesAndInTheMaskQuery() {
        String project = "pubsub-proto-names";
        String base = "/v1/projects/" + project;
        String sub = base + "/subscriptions/sub";
        String topic = "projects/" + project + "/topics/topic";
        String dead = "projects/" + project + "/topics/topic-d";
        String hook = "http://127.0.0.1:1/hook";
        for (String name : List.of("topic", "topic-d")) {
            given().contentType("application/json").body("{}")
                    .when().put(base + "/topics/" + name).then().statusCode(200);
        }

        given().contentType("application/json")
                .body("""
                        {
                          "topic": "%s",
                          "ack_deadline_seconds": 33,
                          "retain_acked_messages": true,
                          "message_retention_duration": "1200s",
                          "enable_message_ordering": true,
                          "expiration_policy": {"ttl": "172800s"},
                          "retry_policy": {"minimum_backoff": "11s", "maximum_backoff": "111s"},
                          "dead_letter_policy": {"dead_letter_topic": "%s", "max_delivery_attempts": 7},
                          "labels": {"snake_key": "v"}
                        }
                        """.formatted(topic, dead))
                .when().put(sub).then().statusCode(200)
                .body("ackDeadlineSeconds", equalTo(33))
                .body("retainAckedMessages", equalTo(true))
                .body("messageRetentionDuration", equalTo("1200s"))
                .body("enableMessageOrdering", equalTo(true))
                .body("expirationPolicy", equalTo(Map.of("ttl", "172800s")))
                .body("retryPolicy", equalTo(Map.of("minimumBackoff", "11s", "maximumBackoff", "111s")))
                .body("deadLetterPolicy", equalTo(Map.of("deadLetterTopic", dead, "maxDeliveryAttempts", 7)))
                .body("labels", equalTo(Map.of("snake_key", "v")));

        given().contentType("application/json")
                .body("{\"subscription\": {\"ack_deadline_seconds\": 44}, \"update_mask\": \"ack_deadline_seconds\"}")
                .when().patch(sub).then().statusCode(200).body("ackDeadlineSeconds", equalTo(44));
        given().contentType("application/json").queryParam("update_mask", "ack_deadline_seconds")
                .body("{\"subscription\": {\"ack_deadline_seconds\": 45, \"labels\": {\"not\": \"masked\"}}}")
                .when().patch(sub).then().statusCode(200)
                .body("ackDeadlineSeconds", equalTo(45))
                .body("labels", equalTo(Map.of("snake_key", "v")));
        // Every mask of the request is applied.
        given().contentType("application/json").queryParam("updateMask", "ackDeadlineSeconds")
                .body("{\"subscription\": {\"ackDeadlineSeconds\": 47, \"labels\": {\"m\": \"n\"}}, "
                        + "\"update_mask\": \"labels\"}")
                .when().patch(sub).then().statusCode(200)
                .body("ackDeadlineSeconds", equalTo(47))
                .body("labels", equalTo(Map.of("m", "n")));
        // The later spelling wins.
        patchSubscription(sub, "{\"ackDeadlineSeconds\": 20, \"ack_deadline_seconds\": 30}", "ackDeadlineSeconds",
                200, "ackDeadlineSeconds", 30);
        patchSubscription(sub, "{\"ack_deadline_seconds\": 31, \"ackDeadlineSeconds\": 21}", "ackDeadlineSeconds",
                200, "ackDeadlineSeconds", 21);
        patchSubscription(sub, "{\"retryPolicy\": {\"minimum_backoff\": \"13s\", \"maximum_backoff\": \"113s\"}, "
                + "\"dead_letter_policy\": {\"deadLetterTopic\": \"" + dead + "\", \"max_delivery_attempts\": 9}}",
                "retry_policy,deadLetterPolicy", 200, "deadLetterPolicy.maxDeliveryAttempts", 9);
        given().when().get(sub).then().statusCode(200)
                .body("retryPolicy", equalTo(Map.of("minimumBackoff", "13s", "maximumBackoff", "113s")));

        given().urlEncodingEnabled(false).contentType("application/json")
                .body("{\"messages\": [{\"data\": \"eA==\", \"ordering_key\": \"k\"}, {\"data\": \"eQ==\"}]}")
                .when().post(base + "/topics/topic:publish").then().statusCode(200);
        // Without the count the emulator returns one message.
        List<String> firstAckIds = given().urlEncodingEnabled(false).contentType("application/json")
                .body("{\"max_messages\": 2}")
                .when().post(sub + ":pull").then().statusCode(200)
                .body("receivedMessages", hasSize(2))
                .body("receivedMessages[0].message.orderingKey", equalTo("k"))
                .extract().path("receivedMessages.ackId");
        given().urlEncodingEnabled(false).contentType("application/json")
                .body("{\"ack_ids\": " + quoted(firstAckIds) + ", \"ack_deadline_seconds\": \"soon\"}")
                .when().post(sub + ":modifyAckDeadline").then().statusCode(400)
                .body("error.message", equalTo("Invalid value at 'ack_deadline_seconds' (TYPE_INT32), \"soon\""));
        given().urlEncodingEnabled(false).contentType("application/json")
                .body("{\"ack_ids\": " + quoted(firstAckIds) + ", \"ack_deadline_seconds\": 0}")
                .when().post(sub + ":modifyAckDeadline").then().statusCode(200);
        List<String> ackIds = given().urlEncodingEnabled(false).contentType("application/json")
                .body("{\"maxMessages\": 2}")
                .when().post(sub + ":pull").then().statusCode(200)
                .body("receivedMessages", hasSize(2))
                .extract().path("receivedMessages.ackId");
        String quotedAckIds = quoted(ackIds);
        given().urlEncodingEnabled(false).contentType("application/json")
                .body("{\"ack_ids\": " + quotedAckIds + "}")
                .when().post(sub + ":acknowledge").then().statusCode(200);
        // A message that was not acknowledged would come back after this.
        given().urlEncodingEnabled(false).contentType("application/json")
                .body("{\"ackIds\": " + quotedAckIds + ", \"ackDeadlineSeconds\": 0}")
                .when().post(sub + ":modifyAckDeadline").then().statusCode(200);
        given().urlEncodingEnabled(false).contentType("application/json").body("{\"maxMessages\": 2}")
                .when().post(sub + ":pull").then().statusCode(200).body("$", anEmptyMap());

        given().urlEncodingEnabled(false).contentType("application/json")
                .body("{\"push_config\": {\"push_endpoint\": \"" + hook + "\", "
                        + "\"attributes\": {\"x-goog-version\": \"v1beta1\"}}}")
                .when().post(sub + ":modifyPushConfig").then().statusCode(200);
        given().when().get(sub).then().statusCode(200).body("pushConfig", equalTo(Map.of("pushEndpoint", hook)));
        // A message field in both spellings is merged, and so is a map in it.
        patchSubscription(sub, "{\"push_config\": {\"push_endpoint\": \"" + hook + "\", "
                + "\"attributes\": {\"foo\": \"bar\"}}, \"pushConfig\": {\"attributes\": {\"baz\": \"qux\"}}}",
                "pushConfig", 200, "pushConfig", Map.of("pushEndpoint", hook,
                        "attributes", Map.of("foo", "bar", "baz", "qux", "x-goog-version", "v1")));

        given().contentType("application/json")
                .body("{\"message_retention_duration\": \"900s\"}")
                .when().put(base + "/topics/named").then().statusCode(200)
                .body("messageRetentionDuration", equalTo("900s"));
        given().contentType("application/json")
                .body("{\"topic\": {\"message_retention_duration\": \"1200s\"}, "
                        + "\"update_mask\": \"message_retention_duration\"}")
                .when().patch(base + "/topics/topic").then().statusCode(200)
                .body("messageRetentionDuration", equalTo("1200s"));
        given().contentType("application/json").queryParam("update_mask", "message_retention_duration")
                .body("{\"topic\": {\"message_retention_duration\": \"1500s\", \"labels\": {\"not\": \"masked\"}}}")
                .when().patch(base + "/topics/topic").then().statusCode(200)
                .body("messageRetentionDuration", equalTo("1500s"))
                .body("$", not(hasKey("labels")));
        given().contentType("application/json")
                .body("{\"subscription\": \"projects/" + project + "/subscriptions/sub\", \"labels\": {\"a\": \"b\"}}")
                .when().put(base + "/snapshots/snap").then().statusCode(200);
        given().contentType("application/json")
                .body("{\"snapshot\": {\"labels\": {\"c\": \"d\"}}, \"update_mask\": \"labels\"}")
                .when().patch(base + "/snapshots/snap").then().statusCode(200)
                .body("labels", equalTo(Map.of("c", "d")));
        given().contentType("application/json").queryParam("update_mask", "labels")
                .body("{\"snapshot\": {\"labels\": {\"e\": \"f\"}}}")
                .when().patch(base + "/snapshots/snap").then().statusCode(200)
                .body("labels", equalTo(Map.of("e", "f")));
    }

    @Test
    void audienceOnlyMaskIsRejectedWhenTheSubscriptionHasNoOidcToken() {
        String project = "pubsub-oidc-mask-notoken";
        oidcSub = "/v1/projects/" + project + "/subscriptions/sub";
        given().contentType("application/json").body("{}")
                .when().put("/v1/projects/" + project + "/topics/topic").then().statusCode(200);
        given().contentType("application/json")
                .body("{\"topic\": \"projects/" + project + "/topics/topic\", "
                        + "\"pushConfig\": {\"pushEndpoint\": \"http://127.0.0.1:1/hook\"}}")
                .when().put(oidcSub).then().statusCode(200);

        patchOidcSubscription("{\"oidcToken\": {\"audience\": \"https://new.test\"}}",
                "pushConfig.oidcToken.audience", 400);

        given().when().get(oidcSub).then().statusCode(200)
                .body("pushConfig.pushEndpoint", equalTo("http://127.0.0.1:1/hook"))
                .body("pushConfig", not(hasKey("oidcToken")));
    }

    @Test
    void oidcTokenWithoutServiceAccountEmailIsRejectedOnCreate() {
        given().contentType("application/json").body("{}")
                .when().put("/v1/projects/pubsub-rest-oidc-create/topics/topic").then().statusCode(200);

        for (String token : List.of("{\"audience\": \"https://aud.test\"}", "{\"serviceAccountEmail\": \"  \"}")) {
            given().contentType("application/json")
                    .body("{\"topic\": \"projects/pubsub-rest-oidc-create/topics/topic\", \"pushConfig\": "
                            + "{\"pushEndpoint\": \"http://127.0.0.1:1/hook\", \"oidcToken\": " + token + "}}")
                    .when().put("/v1/projects/pubsub-rest-oidc-create/subscriptions/sub")
                    .then().statusCode(400);
        }
        given().when().get("/v1/projects/pubsub-rest-oidc-create/subscriptions/sub").then().statusCode(404);

        given().contentType("application/json")
                .body("{\"topic\": \"projects/pubsub-rest-oidc-create/topics/topic\", \"pushConfig\": "
                        + "{\"pushEndpoint\": \"http://127.0.0.1:1/hook\","
                        + " \"oidcToken\": {\"serviceAccountEmail\": \"\"}}}")
                .when().put("/v1/projects/pubsub-rest-oidc-create/subscriptions/sub")
                .then().statusCode(200).body("pushConfig", not(hasKey("oidcToken")));
    }

    // What real Pub/Sub answers.
    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
            "\"abc\"                      | Invalid value at 'PATH.oidc_token' (type.googleapis.com/google.pubsub.v1"
                    + ".PushConfig.OidcToken), \"abc\"",
            "[]                         | Invalid JSON payload received. Unknown name \"oidcToken\" at 'PATH': Proto field"
                    + " is not repeating, cannot start list.",
            "{\"bogus\": 1}             | Invalid JSON payload received. Unknown name \"bogus\" at 'PATH.oidc_token':"
                    + " Cannot find field.",
            "{\"serviceAccountEmail\": 5} | Invalid value at 'PATH.oidc_token.service_account_email' (TYPE_STRING), 5",
            "{\"audience\": true}       | Invalid value at 'PATH.oidc_token.audience' (TYPE_STRING), true"})
    void malformedOidcTokenIsRefusedBeforeTheOtherChecksOverRest(String token, String message) {
        String base = "/v1/projects/pubsub-rest-oidc-malformed";
        String topic = "projects/pubsub-rest-oidc-malformed/topics/topic";
        given().when().put("/v1/" + topic);
        given().contentType("application/json").body("{\"topic\": \"" + topic + "\"}")
                .when().put(base + "/subscriptions/pull");
        String pushConfig = "\"pushConfig\": {\"oidcToken\": " + token + "}";
        String rest = "\"labels\": {\"BAD\": \"x\"}, " + pushConfig;

        given().contentType("application/json").body("{\"topic\": \"" + topic + "\", " + rest + "}")
                .when().put(base + "/subscriptions/refused").then().statusCode(400)
                .body("error.message", equalTo(message.replace("PATH", "push_config")));
        patchSubscription(base + "/subscriptions/pull", "{" + rest + "}", "labels",
                400, "error.message", message.replace("PATH", "subscription.push_config"));
        given().urlEncodingEnabled(false).contentType("application/json").body("{" + pushConfig + "}")
                .when().post(base + "/subscriptions/pull:modifyPushConfig").then().statusCode(400)
                .body("error.message", equalTo(message.replace("PATH", "push_config")));
    }

    @Test
    void oidcTokenWithoutServiceAccountEmailIsRejectedOnUpdateAndChangesNothing() {
        createOidcSubscription("pubsub-oidc-mask-noemail");

        patchOidcSubscription("{\"pushEndpoint\": \"http://127.0.0.1:1/other\", "
                + "\"oidcToken\": {\"audience\": \"https://new.test\"}}", "pushConfig", 400);
        patchOidcSubscription("{\"oidcToken\": {\"audience\": \"https://new.test\"}}",
                "pushConfig.oidcToken", 400);
        patchOidcSubscription("{\"oidcToken\": {\"serviceAccountEmail\": \"\"}}",
                "pushConfig.oidcToken.serviceAccountEmail", 400);

        assertOidcSubscriptionIntact();
    }

    @Test
    void malformedIntegerInARequestBodyIsRefusedWithItsProtoPath() {
        String project = "pubsub-bad-integers";
        String base = "/v1/projects/" + project;
        String topic = "projects/" + project + "/topics/topic";
        given().contentType("application/json").body("{}").when().put(base + "/topics/topic").then().statusCode(200);
        given().contentType("application/json").body("{\"topic\": \"" + topic + "\"}")
                .when().put(base + "/subscriptions/sub").then().statusCode(200);

        given().contentType("application/json")
                .body("{\"topic\": \"" + topic + "\", \"ack_deadline_seconds\": \"bad\"}")
                .when().put(base + "/subscriptions/refused").then().statusCode(400)
                .body("error.message", equalTo("Invalid value at 'ack_deadline_seconds' (TYPE_INT32), \"bad\""));
        given().contentType("application/json")
                .body("{\"topic\": \"" + topic + "\", \"deadLetterPolicy\": {\"deadLetterTopic\": \"" + topic
                        + "\", \"maxDeliveryAttempts\": 1.5}}")
                .when().put(base + "/subscriptions/refused").then().statusCode(400)
                .body("error.message", equalTo(
                        "Invalid value at 'dead_letter_policy.max_delivery_attempts' (TYPE_INT32), 1.5"));
        given().when().get(base + "/subscriptions/refused").then().statusCode(404);

        // The body is read whatever the mask names.
        given().contentType("application/json")
                .body("{\"subscription\": {\"ackDeadlineSeconds\": \"\"}, \"updateMask\": \"labels\"}")
                .when().patch(base + "/subscriptions/sub").then().statusCode(400)
                .body("error.message", equalTo(
                        "Invalid value at 'subscription.ack_deadline_seconds' (TYPE_INT32), \"\""));
        given().contentType("application/json")
                .body("{\"subscription\": {\"dead_letter_policy\": {\"dead_letter_topic\": \"" + topic
                        + "\", \"max_delivery_attempts\": true}}, \"update_mask\": \"dead_letter_policy\"}")
                .when().patch(base + "/subscriptions/sub").then().statusCode(400)
                .body("error.message", equalTo("Invalid value at"
                        + " 'subscription.dead_letter_policy.max_delivery_attempts' (TYPE_INT32), true"));
        given().urlEncodingEnabled(false).contentType("application/json").body("{\"max_messages\": \"bad\"}")
                .when().post(base + "/subscriptions/sub:pull").then().statusCode(400)
                .body("error.message", equalTo("Invalid value at 'max_messages' (TYPE_INT32), \"bad\""));

        // A number in a string and a whole number with a fraction part are read.
        given().contentType("application/json")
                .body("{\"subscription\": {\"ackDeadlineSeconds\": \"20\"}, \"updateMask\": \"ackDeadlineSeconds\"}")
                .when().patch(base + "/subscriptions/sub").then().statusCode(200)
                .body("ackDeadlineSeconds", equalTo(20));
        given().contentType("application/json")
                .body("{\"subscription\": {\"ackDeadlineSeconds\": 30.0}, \"updateMask\": \"ackDeadlineSeconds\"}")
                .when().patch(base + "/subscriptions/sub").then().statusCode(200)
                .body("ackDeadlineSeconds", equalTo(30));
    }

    @Test
    void pullRefusesARequestWithoutAPositiveCountAndAnswersAnEmptyObjectWhenNothingIsThere() {
        String base = "/v1/projects/pubsub-rest-pull-checks";
        given().contentType("application/json").body("{}").when().put(base + "/topics/topic").then().statusCode(200);
        given().contentType("application/json")
                .body("{\"topic\": \"projects/pubsub-rest-pull-checks/topics/topic\"}")
                .when().put(base + "/subscriptions/sub").then().statusCode(200);

        // Reported before a missing subscription.
        for (String subscription : List.of("sub", "missing")) {
            for (String body : List.of("{}", "{\"maxMessages\": 0}", "{\"maxMessages\": -1}",
                    "{\"max_messages\": 0}", "{\"returnImmediately\": true}")) {
                given().urlEncodingEnabled(false).contentType("application/json").body(body)
                        .when().post(base + "/subscriptions/" + subscription + ":pull")
                        .then().statusCode(400)
                        .body("error.status", equalTo("INVALID_ARGUMENT"))
                        .body("error.message", equalTo(
                                "You have passed an invalid argument to the service (argument=max_messages)."));
            }
        }
        given().urlEncodingEnabled(false).contentType("application/json").body("{\"maxMessages\": 1}")
                .when().post(base + "/subscriptions/missing:pull").then().statusCode(404);

        for (String count : List.of("1", "1001", "2147483647")) {
            given().urlEncodingEnabled(false).contentType("application/json")
                    .body("{\"maxMessages\": " + count + ", \"returnImmediately\": true}")
                    .when().post(base + "/subscriptions/sub:pull")
                    .then().statusCode(200).body(equalTo("{}"));
        }
    }

    private static String quoted(List<String> values) {
        return "[\"" + String.join("\", \"", values) + "\"]";
    }

    @Test
    void publishRefusesARequestThatPubSubRefusesAndStoresNoneOfItsMessages() {
        String project = "rest-publish-checks";
        String base = "/v1/projects/" + project;
        given().when().put(base + "/topics/events").then().statusCode(200);
        given().contentType("application/json")
                .body("{\"topic\": \"projects/" + project + "/topics/events\"}")
                .when().put(base + "/subscriptions/reader").then().statusCode(200);

        publish(base + "/topics/events", "{\"messages\": [{\"data\": \"eA==\"}, {}]}", 400,
                "One or more messages in the publish request is empty. Each message must contain either"
                        + " non-empty data, or at least one attribute.");
        publish(base + "/topics/events", "{\"messages\": [{\"orderingKey\": \"k\"}]}", 400,
                "One or more messages in the publish request is empty. Each message must contain either"
                        + " non-empty data, or at least one attribute.");
        publish(base + "/topics/events", "{}", 400,
                "The value for message_count is too small. You passed 0 in the request, but the minimum value is 1.");
        publish(base + "/topics/events", "{\"messages\": [{\"data\": \"eA==\", \"attributes\": {\"goog\": \"v\"}}]}",
                400, "The request contains an attribute key that is not valid (key=goog). Attribute keys must be"
                        + " non-empty and must not begin with 'goog' (case-insensitive).");
        publish(base + "/topics/missing", "{\"messages\": [{}]}", 404,
                "Resource not found (resource=missing).");

        given().urlEncodingEnabled(false).contentType("application/json")
                .body("{\"messages\": [{\"attributes\": {\"k\": null, \"googclient_traceparent\": \"t\"}}]}")
                .when().post(base + "/topics/events:publish")
                .then().statusCode(200).body("messageIds", hasSize(1));

        given().urlEncodingEnabled(false).contentType("application/json")
                .body("{\"maxMessages\": 10}")
                .when().post(base + "/subscriptions/reader:pull")
                .then().statusCode(200)
                .body("receivedMessages", hasSize(1))
                .body("receivedMessages[0].message.attributes.k", equalTo(""))
                .body("receivedMessages[0].message.attributes.googclient_traceparent", equalTo("t"));
    }

    private static void publish(String topicPath, String body, int status, String message) {
        given().urlEncodingEnabled(false).contentType("application/json").body(body)
                .when().post(topicPath + ":publish")
                .then().statusCode(status)
                .body("error.code", equalTo(status))
                .body("error.message", equalTo(message));
    }
}
