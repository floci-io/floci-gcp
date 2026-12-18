package io.floci.gcp.services.secretmanager;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.endsWith;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.startsWith;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
class SecretManagerRestIntegrationTest {

    @Test
    void iamPolicyUsesGetForReadAndPostForWrites() {
        String project = "secret-iam-rest-it";
        String base = "/v1/projects/" + project + "/secrets/iam-target";

        given().contentType("application/json")
                .body("{\"replication\": {\"automatic\": {}}}")
                .queryParam("secretId", "iam-target")
                .when().post("/v1/projects/" + project + "/secrets")
                .then().statusCode(200);

        String etag = given().urlEncodingEnabled(false)
                .contentType("application/json")
                .body("""
                        {"policy":{"bindings":[{"role":"roles/secretmanager.secretAccessor",
                        "members":["user:reader@example.com"]}]}}
                        """)
                .when().post(base + ":setIamPolicy")
                .then().statusCode(200)
                .body("bindings[0].role", equalTo("roles/secretmanager.secretAccessor"))
                .extract().path("etag");

        given().urlEncodingEnabled(false)
                .when().get(base + ":getIamPolicy")
                .then().statusCode(200)
                .body("etag", equalTo(etag))
                .body("bindings[0].members[0]", equalTo("user:reader@example.com"));

        given().urlEncodingEnabled(false).contentType("application/json")
                .body("{\"permissions\":[\"secretmanager.secrets.get\"]}")
                .when().post(base + ":testIamPermissions")
                .then().statusCode(200)
                .body("permissions[0]", equalTo("secretmanager.secrets.get"));

        given().urlEncodingEnabled(false).contentType("application/json").body("{}")
                .when().post(base + ":getIamPolicy")
                .then().statusCode(405);
        given().urlEncodingEnabled(false).when().get(base + ":setIamPolicy")
                .then().statusCode(405);
        given().urlEncodingEnabled(false).when().get(base + ":testIamPermissions")
                .then().statusCode(405);
    }

    @Test
    void iamPolicyDoesNotSurviveSecretDeletion() {
        String project = "secret-iam-delete-it";
        String base = "/v1/projects/" + project + "/secrets/iam-target";

        given().contentType("application/json")
                .body("{\"replication\": {\"automatic\": {}}}")
                .queryParam("secretId", "iam-target")
                .when().post("/v1/projects/" + project + "/secrets")
                .then().statusCode(200);
        given().urlEncodingEnabled(false).contentType("application/json")
                .body("{\"policy\":{\"bindings\":[{\"role\":\"roles/secretmanager.viewer\",\"members\":[\"user:reader@example.com\"]}]}}")
                .when().post(base + ":setIamPolicy").then().statusCode(200);

        given().when().delete(base).then().statusCode(200);
        given().urlEncodingEnabled(false).when().get(base + ":getIamPolicy")
                .then().statusCode(404).body("error.status", equalTo("NOT_FOUND"));

        given().contentType("application/json")
                .body("{\"replication\": {\"automatic\": {}}}")
                .queryParam("secretId", "iam-target")
                .when().post("/v1/projects/" + project + "/secrets")
                .then().statusCode(200);
        given().urlEncodingEnabled(false).when().get(base + ":getIamPolicy")
                .then().statusCode(200).body("bindings", empty());
    }

    @ParameterizedTest
    @ValueSource(strings = {"+/8=", "+/8", "-_8=", "-_8"})
    void secretPayloadAcceptsBothBase64Alphabets(String data) {
        String base = createPayloadSecret();
        String version = given().urlEncodingEnabled(false).contentType("application/json")
                .body("{\"payload\":{\"data\":\"" + data + "\"}}")
                .when().post(base + ":addVersion")
                .then().statusCode(200)
                .extract().path("name");

        given().urlEncodingEnabled(false)
                .when().get("/v1/" + version + ":access")
                .then().statusCode(200)
                .body("payload.data", equalTo("+/8="));
    }

    @ParameterizedTest
    @ValueSource(strings = {"!", "A", "AA="})
    void invalidBase64DoesNotCreateSecretVersion(String data) {
        String base = createPayloadSecret();
        given().urlEncodingEnabled(false).contentType("application/json")
                .body("{\"payload\":{\"data\":\"" + data + "\"}}")
                .when().post(base + ":addVersion")
                .then().statusCode(400)
                .body("error.code", equalTo(400))
                .body("error.status", equalTo("INVALID_ARGUMENT"));

        given().when().get(base + "/versions")
                .then().statusCode(200)
                .body("versions", empty());
    }

    @ParameterizedTest
    @ValueSource(strings = {"DISABLED", "DESTROYED"})
    void latestAliasResolvesToNewestVersionRegardlessOfState(String state) {
        String base = createPayloadSecret();
        String name = base.substring("/v1/".length());
        for (String data : new String[]{"djE=", "djI="}) {
            given().urlEncodingEnabled(false).contentType("application/json")
                    .body("{\"payload\":{\"data\":\"" + data + "\"}}")
                    .when().post(base + ":addVersion")
                    .then().statusCode(200);
        }
        given().urlEncodingEnabled(false).contentType("application/json").body("{}")
                .when().post(base + "/versions/2:" + ("DISABLED".equals(state) ? "disable" : "destroy"))
                .then().statusCode(200);

        given().urlEncodingEnabled(false)
                .when().get(base + "/versions/latest")
                .then().statusCode(200)
                .body("name", equalTo(name + "/versions/2"))
                .body("state", equalTo(state));

        Response direct = given().urlEncodingEnabled(false).when().get(base + "/versions/2:access");
        given().urlEncodingEnabled(false)
                .when().get(base + "/versions/latest:access")
                .then().statusCode(direct.statusCode())
                .body("error.status", equalTo(direct.path("error.status")))
                .body("error.message", equalTo(direct.path("error.message")));
    }

    @Test
    void regionalPathsAreUnimplementedOnEveryMethod() {
        String base = "/v1/projects/p/locations/us-central1/secrets";
        String message = "Regional secrets (projects/*/locations/*) are not supported by the floci Secret Manager emulator";

        assertUnimplemented(given().urlEncodingEnabled(false).when().get(base + "/s"), message);
        assertUnimplemented(given().urlEncodingEnabled(false).when().get(base), message);
        assertUnimplemented(given().urlEncodingEnabled(false).when().get(base + "/s/versions/latest:access"), message);
        assertUnimplemented(given().urlEncodingEnabled(false).contentType("application/json")
                .body("{\"replication\": {\"automatic\": {}}}").queryParam("secretId", "s")
                .when().post(base), message);
        assertUnimplemented(given().urlEncodingEnabled(false).contentType("application/json")
                .body("{\"payload\":{\"data\":\"dg==\"}}")
                .when().post(base + "/s:addVersion"), message);
        assertUnimplemented(given().urlEncodingEnabled(false).contentType("application/json").body("{}")
                .when().patch(base + "/s"), message);
        assertUnimplemented(given().urlEncodingEnabled(false).when().delete(base + "/s"), message);
    }

    @Test
    void regionalCatchAllDoesNotShadowGlobalOrLocationRoutes() {
        String project = "secret-regional-shadow-it";
        given().contentType("application/json")
                .body("{\"replication\": {\"automatic\": {}}}")
                .queryParam("secretId", "global")
                .when().post("/v1/projects/" + project + "/secrets")
                .then().statusCode(200)
                .body("name", equalTo("projects/" + project + "/secrets/global"));
        given().when().get("/v1/projects/" + project + "/secrets/global")
                .then().statusCode(200);
        given().when().get("/v1/projects/" + project + "/locations")
                .then().statusCode(200);
        given().when().get("/v1/projects/" + project + "/locations/us-central1")
                .then().statusCode(200);
    }

    private static void assertUnimplemented(Response response, String message) {
        response.then().statusCode(501)
                .body("error.code", equalTo(501))
                .body("error.status", equalTo("UNIMPLEMENTED"))
                .body("error.message", equalTo(message));
    }

    @Test
    void latestAliasOnSecretWithoutVersionsIsNotFound() {
        String base = createPayloadSecret();
        String name = base.substring("/v1/".length());
        given().urlEncodingEnabled(false)
                .when().get(base + "/versions/latest:access")
                .then().statusCode(404)
                .body("error.code", equalTo(404))
                .body("error.status", equalTo("NOT_FOUND"))
                .body("error.message", equalTo("Secret [" + name + "] not found or has no versions."));
    }

    @Test
    void accessingDisabledOrDestroyedVersionIsFailedPrecondition() {
        String base = createPayloadSecret();
        for (String data : new String[]{"djE=", "djI="}) {
            given().urlEncodingEnabled(false).contentType("application/json")
                    .body("{\"payload\":{\"data\":\"" + data + "\"}}")
                    .when().post(base + ":addVersion")
                    .then().statusCode(200);
        }
        given().urlEncodingEnabled(false).contentType("application/json").body("{}")
                .when().post(base + "/versions/1:disable")
                .then().statusCode(200);
        given().urlEncodingEnabled(false).contentType("application/json").body("{}")
                .when().post(base + "/versions/2:destroy")
                .then().statusCode(200);

        String name = base.substring("/v1/".length());
        given().urlEncodingEnabled(false)
                .when().get(base + "/versions/1:access")
                .then().statusCode(400)
                .body("error.code", equalTo(400))
                .body("error.status", equalTo("FAILED_PRECONDITION"))
                .body("error.message", equalTo("Secret Version [" + name + "/versions/1] is in DISABLED state."));
        given().urlEncodingEnabled(false)
                .when().get(base + "/versions/2:access")
                .then().statusCode(400)
                .body("error.code", equalTo(400))
                .body("error.status", equalTo("FAILED_PRECONDITION"))
                .body("error.message", equalTo("Secret Version [" + name + "/versions/2] is in DESTROYED state."));
    }

    @Test
    void enablingOrDisablingDestroyedVersionIsFailedPrecondition() {
        String base = createPayloadSecret();
        given().urlEncodingEnabled(false).contentType("application/json")
                .body("{\"payload\":{\"data\":\"djE=\"}}")
                .when().post(base + ":addVersion")
                .then().statusCode(200);
        given().urlEncodingEnabled(false).contentType("application/json").body("{}")
                .when().post(base + "/versions/1:destroy")
                .then().statusCode(200);

        String name = base.substring("/v1/".length());
        for (String action : new String[]{"enable", "disable"}) {
            given().urlEncodingEnabled(false).contentType("application/json").body("{}")
                    .when().post(base + "/versions/1:" + action)
                    .then().statusCode(400)
                    .body("error.code", equalTo(400))
                    .body("error.status", equalTo("FAILED_PRECONDITION"))
                    .body("error.message", equalTo("Secret Version [" + name + "/versions/1] is in DESTROYED state."));
        }
        given().urlEncodingEnabled(false)
                .when().get(base + "/versions/1")
                .then().statusCode(200)
                .body("state", equalTo("DESTROYED"));
    }

    private static String createPayloadSecret() {
        String project = "secret-payload-rest-it";
        String secretId = "base64-" + UUID.randomUUID();
        given().contentType("application/json")
                .body("{\"replication\":{\"automatic\":{}}}")
                .queryParam("secretId", secretId)
                .when().post("/v1/projects/" + project + "/secrets")
                .then().statusCode(200);
        return "/v1/projects/" + project + "/secrets/" + secretId;
    }

    @Test
    void createKeepsLabelsAnnotationsAndAnExpiryFromTtl() {
        String base = "/v1/projects/secret-metadata-rest-it/secrets";
        Instant before = Instant.now();
        given().contentType("application/json")
                .body("""
                        {"replication":{"automatic":{}},"labels":{"team":"a","empty":""},
                         "annotations":{"note":"x","Mixed.Case-key_1":"y"},"ttl":"3600s"}
                        """)
                .queryParam("secretId", "with-metadata")
                .when().post(base)
                .then().statusCode(200)
                .body("labels.team", equalTo("a"))
                .body("labels.empty", equalTo(""))
                .body("annotations.note", equalTo("x"))
                .body("annotations.'Mixed.Case-key_1'", equalTo("y"))
                .body("$", not(hasKey("ttl")));
        Instant after = Instant.now();

        Response read = given().when().get(base + "/with-metadata").then().statusCode(200)
                .body("labels.team", equalTo("a"))
                .body("annotations.note", equalTo("x"))
                .extract().response();
        Instant expireTime = Instant.parse(read.path("expireTime"));
        assertFalse(expireTime.isBefore(before.plusSeconds(3600)), expireTime.toString());
        assertFalse(expireTime.isAfter(after.plusSeconds(3600)), expireTime.toString());

        given().contentType("application/json")
                .body("{\"replication\":{\"automatic\":{}},\"expireTime\":\"2099-01-01T00:00:00Z\"}")
                .queryParam("secretId", "with-expire-time")
                .when().post(base)
                .then().statusCode(200)
                .body("expireTime", equalTo("2099-01-01T00:00:00Z"));
        given().when().get(base).then().statusCode(200)
                .body("secrets.find { it.name.endsWith('/with-metadata') }.labels.team", equalTo("a"))
                .body("secrets.find { it.name.endsWith('/with-expire-time') }.expireTime",
                        equalTo("2099-01-01T00:00:00Z"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"labels\":{\"Team\":\"a\"}}",
            "{\"labels\":{\"team\":\"A\"}}",
            "{\"annotations\":{\"example.com/key\":\"y\"}}",
            "{\"annotations\":{\"bad key!\":\"y\"}}",
            "{\"ttl\":\"3600s\",\"expireTime\":\"2099-01-01T00:00:00Z\"}",
            "{\"expireTime\":\"2020-01-01T00:00:00Z\"}",
            "{\"ttl\":\"0s\"}",
            "{\"ttl\":\"1h\"}",
            "{\"ttl\":\"400000000000s\"}",
            "{\"ttl\":\"300000000000s\"}",
            "{\"expireTime\":\"2099-02-30T00:00:00Z\"}",
            "{\"replication\":\"automatic\"}",
            "{\"labels\":[\"team\"]}"})
    void anInvalidCreateIsRefusedAndStoresNothing(String fields) {
        String base = "/v1/projects/secret-metadata-invalid-it/secrets";
        String body = "{\"replication\":{\"automatic\":{}}," + fields.substring(1);
        given().contentType("application/json").body(body)
                .queryParam("secretId", "refused")
                .when().post(base)
                .then().statusCode(400)
                .body("error.status", equalTo("INVALID_ARGUMENT"));
        given().when().get(base + "/refused").then().statusCode(404);
    }

    @Test
    void protoFieldNamesOfABodyAreRead() {
        String base = "/v1/projects/secret-field-names-rest-it/secrets";
        given().contentType("application/json")
                .body("""
                        {"replication":{"user_managed":{"replicas":[{"location":"us-central1"}]}},
                         "expire_time":"2099-01-01T00:00:00Z","labels":{"expire_time":"kept"}}
                        """)
                .queryParam("secretId", "named")
                .when().post(base)
                .then().statusCode(200)
                .body("replication", hasKey("userManaged"))
                .body("expireTime", equalTo("2099-01-01T00:00:00Z"))
                .body("labels.expire_time", equalTo("kept"));
        given().contentType("application/json").body("{\"expire_time\":\"2099-02-01T00:00:00Z\"}")
                .queryParam("updateMask", "expireTime")
                .when().patch(base + "/named")
                .then().statusCode(200)
                .body("expireTime", equalTo("2099-02-01T00:00:00Z"));
        given().contentType("application/json")
                .body("{\"expire_time\":\"2099-03-01T00:00:00Z\",\"ttl\":\"3600s\"}")
                .queryParam("updateMask", "expireTime")
                .when().patch(base + "/named")
                .then().statusCode(400)
                .body("error.status", equalTo("INVALID_ARGUMENT"));

        given().urlEncodingEnabled(false).contentType("application/json")
                .body("{\"payload\":{\"data\":\"aGVsbG8=\",\"data_crc32c\":\"2591144780\"}}")
                .when().post(base + "/named:addVersion")
                .then().statusCode(200)
                .body("name", endsWith("/versions/1"))
                .body("clientSpecifiedPayloadChecksum", equalTo(true));
        given().urlEncodingEnabled(false).when().get(base + "/named/versions/1:access")
                .then().statusCode(200)
                .body("payload.dataCrc32c", equalTo("2591144780"));
    }

    @Test
    void payloadChecksumIsVerifiedAndReturned() {
        String base = "/v1/projects/secret-checksum-rest-it/secrets";
        given().contentType("application/json").body("{\"replication\":{\"automatic\":{}}}")
                .queryParam("secretId", "checked")
                .when().post(base).then().statusCode(200);

        for (String wrong : List.of("\"1\"", "0", "\"0\"", "-1")) {
            addVersion(base + "/checked", wrong).statusCode(400)
                    .body("error.status", equalTo("INVALID_ARGUMENT"))
                    .body("error.message",
                            equalTo("Provided SecretPayload.data crc32c does not match calculated crc32c."));
        }
        for (String malformed : List.of("\"abc\"", "\"\"", "true", "1.5", "\"2591144780e0\"",
                "\"9223372036854775808\"", "9223372036854775808")) {
            addVersion(base + "/checked", malformed).statusCode(400)
                    .body("error.message",
                            equalTo("Invalid value at 'payload.data_crc32c' (TYPE_INT64), " + malformed));
        }
        addVersion(base + "/checked", "2591144780.0000003").statusCode(400)
                .body("error.message", startsWith("Invalid value at 'payload.data_crc32c' (TYPE_INT64), "));
        addVersion(base + "/missing", "\"1\"").statusCode(404);
        addVersion(base + "/missing", "\"abc\"").statusCode(400);

        int number = 1;
        // A JSON number is read as a double, which rounds the last one.
        for (String right : List.of("\"2591144780\"", "2591144780", "2591144780.0", "2591144780.0000001")) {
            addVersion(base + "/checked", right).statusCode(200)
                    .body("name", endsWith("/versions/" + number++))
                    .body("clientSpecifiedPayloadChecksum", equalTo(true));
        }
        addVersion(base + "/checked", "null").statusCode(200)
                .body("$", not(hasKey("clientSpecifiedPayloadChecksum")));
        given().urlEncodingEnabled(false).when().get(base + "/checked/versions/5:access")
                .then().statusCode(200)
                .body("payload.data", equalTo("aGVsbG8="))
                .body("payload.dataCrc32c", equalTo("2591144780"));
    }

    @Test
    void payloadThatIsMissingOrEmptyOrTooLongIsRefusedBeforeTheSecretIsLookedUp() {
        String base = "/v1/projects/secret-payload-rest-it/secrets";
        given().contentType("application/json").body("{\"replication\":{\"automatic\":{}}}")
                .queryParam("secretId", "sized")
                .when().post(base).then().statusCode(200);
        Base64.Encoder base64 = Base64.getEncoder();
        String tooLong = "{\"payload\":{\"data\":\"" + base64.encodeToString(new byte[65537]) + "\"}}";
        String longest = "{\"payload\":{\"data\":\"" + base64.encodeToString(new byte[65536]) + "\"}}";

        for (String secret : List.of(base + "/sized", base + "/missing")) {
            for (String body : List.of("", "{}", "{\"payload\":null}")) {
                assertPayloadRefused(secret, body, "Field [payload] is required.");
            }
            for (String payload : List.of("{}", "{\"data\":\"\"}", "{\"data\":null}", "{\"dataCrc32c\":\"1\"}")) {
                assertPayloadRefused(secret, "{\"payload\":" + payload + "}", "Secret Payload cannot be empty.");
            }
            assertPayloadRefused(secret, tooLong, "Secret payload data length must be at most [65536] bytes.");
        }
        postVersion(base + "/sized", longest).statusCode(200).body("name", endsWith("/versions/1"));
    }

    private static void assertPayloadRefused(String secret, String body, String message) {
        postVersion(secret, body).statusCode(400)
                .body("error.status", equalTo("INVALID_ARGUMENT"))
                .body("error.message", equalTo(message));
    }

    private static ValidatableResponse addVersion(String secret, String dataCrc32c) {
        return postVersion(secret, "{\"payload\":{\"data\":\"aGVsbG8=\",\"dataCrc32c\":" + dataCrc32c + "}}");
    }

    private static ValidatableResponse postVersion(String secret, String body) {
        return given().urlEncodingEnabled(false).contentType("application/json").body(body)
                .when().post(secret + ":addVersion").then();
    }

    @Test
    void patchAppliesTheFieldsItsMaskNamesAndClearsOneTheBodyLeavesOut() {
        String secret = createSecret("secret-patch-rest-it", "patched", """
                {"replication":{"automatic":{}},"labels":{"team":"a"},"annotations":{"note":"x"},"ttl":"3600s"}
                """);

        given().contentType("application/json").body("{\"labels\":{\"team\":\"b\"}}")
                .when().patch(secret + "?updateMask=labels")
                .then().statusCode(200)
                .body("labels", equalTo(Map.of("team", "b")))
                .body("annotations.note", equalTo("x"))
                .body("expireTime", notNullValue());

        given().contentType("application/json").body("{\"annotations\":{\"other\":\"v\"},\"labels\":{\"x\":\"y\"}}")
                .when().patch(secret + "?updateMask=annotations")
                .then().statusCode(200)
                .body("annotations", equalTo(Map.of("other", "v")))
                .body("labels", equalTo(Map.of("team", "b")));

        given().contentType("application/json").body("{\"expireTime\":\"2099-01-01T00:00:00Z\"}")
                .when().patch(secret + "?updateMask=expireTime")
                .then().statusCode(200)
                .body("expireTime", equalTo("2099-01-01T00:00:00Z"));
        given().contentType("application/json").body("{\"expireTime\":\"2098-01-01T00:00:00Z\"}")
                .when().patch(secret + "?updateMask=expire_time")
                .then().statusCode(200)
                .body("expireTime", equalTo("2098-01-01T00:00:00Z"));
        Instant before = Instant.now();
        String fromTtl = given().contentType("application/json").body("{\"ttl\":\"7200s\"}")
                .when().patch(secret + "?updateMask=ttl")
                .then().statusCode(200)
                .extract().path("expireTime");
        assertFalse(Instant.parse(fromTtl).isBefore(before.plusSeconds(7200)), fromTtl);

        given().contentType("application/json").body("{}")
                .when().patch(secret + "?updateMask=labels,ttl")
                .then().statusCode(200)
                .body("$", not(hasKey("labels")))
                .body("$", not(hasKey("expireTime")))
                .body("annotations", equalTo(Map.of("other", "v")));

        given().contentType("application/json").body("{\"createTime\":\"2020-01-01T00:00:00Z\"}")
                .when().patch(secret + "?updateMask=create_time")
                .then().statusCode(200)
                .body("annotations", equalTo(Map.of("other", "v")));
        given().when().get(secret).then().statusCode(200)
                .body("$", not(hasKey("labels")))
                .body("annotations", equalTo(Map.of("other", "v")));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "?updateMask=bogus", "?updateMask=labels.team", "?updateMask=*",
            "?updateMask=topics", "?updateMask=replication", "?updateMask=labels,bogus", "?updateMask=,labels",
            "?updateMask=labels,,annotations", "?updateMask=labels,"})
    void aPatchWithoutAValidMaskIsRefusedAndChangesNothing(String query) {
        String secret = createSecret("secret-patch-invalid-it", "unchanged-" + Math.abs(query.hashCode()),
                "{\"replication\":{\"automatic\":{}},\"labels\":{\"team\":\"a\"}}");
        given().contentType("application/json")
                .body("{\"labels\":{\"team\":\"b\"},\"replication\":{\"userManaged\":{}}}")
                .when().patch(secret + query)
                .then().statusCode(400)
                .body("error.status", equalTo("INVALID_ARGUMENT"));
        given().when().get(secret).then().statusCode(200)
                .body("labels", equalTo(Map.of("team", "a")));
    }

    @Test
    void aPatchWithAnInvalidLabelChangesNothing() {
        String secret = createSecret("secret-patch-invalid-label-it", "unchanged",
                "{\"replication\":{\"automatic\":{}},\"labels\":{\"team\":\"a\"},\"annotations\":{\"n\":\"x\"}}");
        given().contentType("application/json")
                .body("{\"labels\":{\"Bad\":\"1\"},\"annotations\":{\"n\":\"y\"}}")
                .when().patch(secret + "?updateMask=annotations,labels")
                .then().statusCode(400)
                .body("error.status", equalTo("INVALID_ARGUMENT"));
        given().when().get(secret).then().statusCode(200)
                .body("labels", equalTo(Map.of("team", "a")))
                .body("annotations", equalTo(Map.of("n", "x")));
    }

    @Test
    void aTtlOfCenturiesIsAccepted() {
        String base = "/v1/projects/secret-long-ttl-it/secrets";
        String expireTime = given().contentType("application/json")
                .body("{\"replication\":{\"automatic\":{}},\"ttl\":\"10000000000s\"}")
                .queryParam("secretId", "centuries")
                .when().post(base)
                .then().statusCode(200)
                .extract().path("expireTime");
        assertTrue(expireTime.startsWith("23"), expireTime);
    }

    @Test
    void labelsAndAnnotationKeysOverTheirLimitsAreRefused() {
        String base = "/v1/projects/secret-label-limits-it/secrets";
        Map<String, Object> automatic = Map.of("automatic", Map.of());
        Map<String, Object> wideValue = Map.of("replication", automatic,
                "labels", Map.of("k", "\u6f22".repeat(63)));
        Map<String, Object> wideKey = Map.of("replication", automatic,
                "labels", Map.of("\u6f22".repeat(43), "v"));
        Map<String, String> many = new LinkedHashMap<>();
        for (int i = 0; i < 65; i++) {
            many.put("k" + i, "v");
        }
        Map<String, Object> numerous = Map.of("replication", automatic, "labels", many);
        Map<String, Object> longAnnotationKey = Map.of("replication", automatic,
                "annotations", Map.of("a".repeat(64), "v"));
        for (Map<String, Object> body : List.of(wideValue, wideKey, numerous, longAnnotationKey)) {
            given().contentType("application/json").body(body)
                    .queryParam("secretId", "refused")
                    .when().post(base)
                    .then().statusCode(400)
                    .body("error.status", equalTo("INVALID_ARGUMENT"));
        }
        given().when().get(base + "/refused").then().statusCode(404);

        // One under each limit: a 126-byte label key and a 63-character annotation key.
        given().contentType("application/json")
                .body(Map.of("replication", automatic, "labels", Map.of("\u6f22".repeat(42), "v"),
                        "annotations", Map.of("a".repeat(63), "v")))
                .queryParam("secretId", "at-the-limits")
                .when().post(base)
                .then().statusCode(200);
    }

    @Test
    void aLongInvalidAnnotationKeyIsRefusedQuickly() {
        String body = "{\"replication\":{\"automatic\":{}},\"annotations\":{\"" + "a".repeat(20_000) + "!\":\"v\"}}";
        long started = System.nanoTime();
        given().contentType("application/json").body(body)
                .queryParam("secretId", "refused")
                .when().post("/v1/projects/secret-annotation-key-it/secrets")
                .then().statusCode(400)
                .body("error.status", equalTo("INVALID_ARGUMENT"));
        long millis = (System.nanoTime() - started) / 1_000_000;
        assertTrue(millis < 2_000, millis + " ms");
    }

    @Test
    void anUpdateTakesTheExpirationOnlyFromTheMemberItsMaskNames() {
        String secret = createSecret("secret-patch-expiry-member-it", "expiring",
                "{\"replication\":{\"automatic\":{}},\"expireTime\":\"2099-01-01T00:00:00Z\"}");
        given().contentType("application/json").body("{\"expireTime\":\"2098-01-01T00:00:00Z\"}")
                .when().patch(secret + "?updateMask=ttl")
                .then().statusCode(200)
                .body("$", not(hasKey("expireTime")));
        given().contentType("application/json").body("{\"ttl\":\"3600s\"}")
                .when().patch(secret + "?updateMask=expire_time")
                .then().statusCode(200)
                .body("$", not(hasKey("expireTime")));
    }

    @Test
    void anUpdateMaskingAnOmittedReplicationIsRefused() {
        String secret = createSecret("secret-patch-replication-it", "kept",
                "{\"replication\":{\"automatic\":{}},\"labels\":{\"team\":\"a\"}}");
        given().contentType("application/json").body("{\"labels\":{\"team\":\"b\"}}")
                .when().patch(secret + "?updateMask=replication,labels")
                .then().statusCode(400)
                .body("error.status", equalTo("INVALID_ARGUMENT"));
        given().when().get(secret).then().statusCode(200)
                .body("labels", equalTo(Map.of("team", "a")));
    }

    private static String createSecret(String project, String secretId, String body) {
        given().contentType("application/json").body(body)
                .queryParam("secretId", secretId)
                .when().post("/v1/projects/" + project + "/secrets")
                .then().statusCode(200);
        return "/v1/projects/" + project + "/secrets/" + secretId;
    }
}
