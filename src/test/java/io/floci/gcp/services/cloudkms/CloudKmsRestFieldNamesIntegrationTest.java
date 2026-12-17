package io.floci.gcp.services.cloudkms;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.zip.CRC32C;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** KMS REST reads the fields of a body by their proto names as well as by their JSON names. */
@QuarkusTest
class CloudKmsRestFieldNamesIntegrationTest {

    private static final String LOCATION = "/v1/projects/kms-field-names-rest-it/locations/us-central1";
    private static final String KEYS = LOCATION + "/keyRings/ring/cryptoKeys";
    private static final String DATA = b64("payload");
    private static final String AAD = b64("context");

    @BeforeEach
    void createKeyRing() {
        json().queryParam("keyRingId", "ring").body("{}").when().post(LOCATION + "/keyRings");
    }

    @Test
    void cryptoKeyIsCreatedAndUpdated() {
        createKey("fields", """
                {"purpose": "ENCRYPT_DECRYPT", "rotation_period": "7776000s",
                 "next_rotation_time": "2027-01-01T00:00:00Z", "destroy_scheduled_duration": "604800s",
                 "labels": {"next_rotation_time": "kept"}}""")
                .body("rotationPeriod", equalTo("7776000s"))
                .body("nextRotationTime", equalTo("2027-01-01T00:00:00Z"))
                .body("destroyScheduledDuration", equalTo("604800s"))
                .body("labels.next_rotation_time", equalTo("kept"));
        createKey("template", """
                {"purpose": "ASYMMETRIC_SIGN", "version_template": {"algorithm": "RSA_SIGN_PSS_2048_SHA256"}}""")
                .body("versionTemplate.algorithm", equalTo("RSA_SIGN_PSS_2048_SHA256"));

        json().queryParam("updateMask", "rotationPeriod").body("{\"rotation_period\": \"172800s\"}")
                .when().patch(KEYS + "/fields")
                .then().statusCode(200).body("rotationPeriod", equalTo("172800s"));
        json().body("{\"rotation_period\": \"86400s\"}")
                .when().patch(KEYS + "/fields")
                .then().statusCode(200).body("rotationPeriod", equalTo("86400s"))
                .body("nextRotationTime", equalTo("2027-01-01T00:00:00Z"));
    }

    @Test
    void primaryVersionIsUpdated() {
        createKey("primary", "{\"purpose\": \"ENCRYPT_DECRYPT\"}");
        post("primary/cryptoKeyVersions", "{}").statusCode(200);

        post("primary:updatePrimaryVersion", "{\"crypto_key_version_id\": \"2\"}").statusCode(200)
                .body("primary.name", equalTo((KEYS + "/primary/cryptoKeyVersions/2").substring("/v1/".length())));
    }

    @Test
    void authenticatedDataAndChecksumsOfEncryptAndDecryptAreRead() {
        createKey("encrypt", "{\"purpose\": \"ENCRYPT_DECRYPT\"}");
        String ciphertext = post("encrypt:encrypt", """
                {"plaintext": "%s", "plaintext_crc32c": "%s", "additional_authenticated_data": "%s",
                 "additional_authenticated_data_crc32c": "%s"}""".formatted(DATA, crc32c(DATA), AAD, crc32c(AAD)))
                .statusCode(200)
                .body("verifiedPlaintextCrc32c", equalTo(true))
                .body("verifiedAdditionalAuthenticatedDataCrc32c", equalTo(true))
                .extract().path("ciphertext");

        String decrypt = "{\"ciphertext\": \"" + ciphertext + "\"";
        String withAad = decrypt + ", \"additional_authenticated_data\": \"" + AAD + "\"";
        post("encrypt:decrypt", withAad + "}").statusCode(200).body("plaintext", equalTo(DATA));
        post("encrypt:decrypt", decrypt + "}").statusCode(400);
        post("encrypt:decrypt", withAad + ", \"ciphertext_crc32c\": \"1\"}").statusCode(400);
        post("encrypt:decrypt", withAad + ", \"additional_authenticated_data_crc32c\": \"1\"}").statusCode(400);
    }

    @Test
    void checksumsOfTheOtherCryptoOperationsAreRead() {
        createKey("sign", """
                {"purpose": "ASYMMETRIC_SIGN", "version_template": {"algorithm": "EC_SIGN_P256_SHA256"}}""");
        post("sign/cryptoKeyVersions/1:asymmetricSign",
                "{\"data\": \"" + DATA + "\", \"data_crc32c\": \"" + crc32c(DATA) + "\"}")
                .statusCode(200).body("verifiedDataCrc32c", equalTo(true));
        String digest = b64("0123456789abcdef0123456789abcdef");
        post("sign/cryptoKeyVersions/1:asymmetricSign",
                "{\"digest\": {\"sha256\": \"" + digest + "\"}, \"digest_crc32c\": \"" + crc32c(digest) + "\"}")
                .statusCode(200).body("verifiedDigestCrc32c", equalTo(true));

        createKey("decrypt", """
                {"purpose": "ASYMMETRIC_DECRYPT",
                 "version_template": {"algorithm": "RSA_DECRYPT_OAEP_2048_SHA256"}}""");
        post("decrypt/cryptoKeyVersions/1:asymmetricDecrypt",
                "{\"ciphertext\": \"" + DATA + "\", \"ciphertext_crc32c\": \"1\"}")
                .statusCode(400).body("error.message", equalTo("Checksum verification failed"));

        createKey("mac", "{\"purpose\": \"MAC\", \"version_template\": {\"algorithm\": \"HMAC_SHA256\"}}");
        String signed = "{\"data\": \"" + DATA + "\", \"data_crc32c\": \"" + crc32c(DATA) + "\"";
        String mac = post("mac/cryptoKeyVersions/1:macSign", signed + "}")
                .statusCode(200).body("verifiedDataCrc32c", equalTo(true)).extract().path("mac");
        post("mac/cryptoKeyVersions/1:macVerify",
                signed + ", \"mac\": \"" + mac + "\", \"mac_crc32c\": \"" + crc32c(mac) + "\"}")
                .statusCode(200).body("success", equalTo(true))
                .body("verifiedDataCrc32c", equalTo(true)).body("verifiedMacCrc32c", equalTo(true));
    }

    @Test
    void checksumKeepsItsExactValue() {
        createKey("exact", "{\"purpose\": \"ENCRYPT_DECRYPT\"}");

        post("exact:encrypt", "{\"plaintext\": \"AA==\", \"plaintext_crc32c\": 1.0000000000000001}")
                .statusCode(400).body("error.status", equalTo("INVALID_ARGUMENT"));
    }

    @Test
    void laterSpellingOfAFieldWins() {
        assertEquals(8, randomBytes("{\"length_bytes\": 8, \"protection_level\": \"HSM\"}"));
        assertEquals(16, randomBytes("{\"length_bytes\": 8, \"lengthBytes\": 16, \"protectionLevel\": \"HSM\"}"));
        assertEquals(8, randomBytes("{\"lengthBytes\": 16, \"length_bytes\": 8, \"protectionLevel\": \"HSM\"}"));
    }

    @Test
    void keyWithoutTheOptionalFieldsHasNone() {
        createKey("plain", "{\"purpose\": \"ENCRYPT_DECRYPT\", \"rotation_period\": null}")
                .body("rotationPeriod", nullValue()).body("importOnly", nullValue());
    }

    private static int randomBytes(String body) {
        String data = json().body(body).when().post(LOCATION + ":generateRandomBytes")
                .then().statusCode(200).extract().path("data");
        return Base64.getDecoder().decode(data).length;
    }

    private static ValidatableResponse createKey(String id, String body) {
        return json().queryParam("cryptoKeyId", id).body(body).when().post(KEYS).then().statusCode(200);
    }

    private static ValidatableResponse post(String path, String body) {
        return json().body(body).when().post(KEYS + "/" + path).then();
    }

    /** Custom-method paths carry a ':', which RestAssured would otherwise percent-encode. */
    private static RequestSpecification json() {
        return given().urlEncodingEnabled(false).contentType("application/json");
    }

    private static String b64(String text) {
        return Base64.getEncoder().encodeToString(text.getBytes(StandardCharsets.UTF_8));
    }

    private static String crc32c(String base64) {
        CRC32C crc = new CRC32C();
        crc.update(Base64.getDecoder().decode(base64));
        return String.valueOf(crc.getValue());
    }
}
