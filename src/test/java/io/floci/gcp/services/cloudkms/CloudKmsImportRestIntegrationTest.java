package io.floci.gcp.services.cloudkms;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PublicKey;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.MGF1ParameterSpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;
import java.util.List;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.spec.OAEPParameterSpec;
import javax.crypto.spec.PSource;
import javax.crypto.spec.SecretKeySpec;

import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;
import static org.hamcrest.Matchers.startsWith;

/** Import jobs and ImportCryptoKeyVersion on the KMS REST transport. */
@QuarkusTest
class CloudKmsImportRestIntegrationTest {

    private static final String PARENT = "/v1/projects/kms-import-rest-it/locations/global";
    private static final String KEY_RING = PARENT + "/keyRings/ring";
    private static final String KEY_RING_NAME = KEY_RING.substring("/v1/".length());

    /** Custom-method paths carry a ':', which RestAssured would otherwise percent-encode. */
    private static RequestSpecification json() {
        return given().urlEncodingEnabled(false).contentType("application/json");
    }

    private static void ensureKeyRing() {
        json().queryParam("keyRingId", "ring").body("{}").when().post(PARENT + "/keyRings");
    }

    private static String createImportJob(String id) {
        ensureKeyRing();
        return json().queryParam("importJobId", id)
                .body("{\"importMethod\": \"RSA_OAEP_3072_SHA256_AES_256\", \"protectionLevel\": \"SOFTWARE\"}")
                .when().post(KEY_RING + "/importJobs")
                .then().statusCode(200)
                .extract().path("publicKey.pem");
    }

    private static String createImportOnlyKey(String id) {
        ensureKeyRing();
        json().queryParam("cryptoKeyId", id).queryParam("skipInitialVersionCreation", true)
                .body("{\"purpose\": \"ENCRYPT_DECRYPT\", \"importOnly\": true}")
                .when().post(KEY_RING + "/cryptoKeys")
                .then().statusCode(200)
                .body("importOnly", equalTo(true));
        return KEY_RING + "/cryptoKeys/" + id;
    }

    @Test
    void createGetAndListImportJobs() {
        String pem = createImportJob("listed");
        String name = KEY_RING_NAME + "/importJobs/listed";

        assertThat(pem, startsWith("-----BEGIN PUBLIC KEY-----"));
        given().when().get(KEY_RING + "/importJobs/listed")
                .then().statusCode(200)
                .body("name", equalTo(name))
                .body("state", equalTo("ACTIVE"))
                .body("importMethod", equalTo("RSA_OAEP_3072_SHA256_AES_256"))
                .body("protectionLevel", equalTo("SOFTWARE"))
                .body("expireTime", notNullValue())
                .body("publicKey.pem", equalTo(pem));
        given().when().get(KEY_RING + "/importJobs")
                .then().statusCode(200)
                .body("importJobs.name", hasItem(name));
        json().queryParam("importJobId", "listed")
                .body("{\"importMethod\": \"RSA_OAEP_3072_SHA256_AES_256\", \"protectionLevel\": \"SOFTWARE\"}")
                .when().post(KEY_RING + "/importJobs")
                .then().statusCode(409)
                .body("error.status", equalTo("ALREADY_EXISTS"));
    }

    @Test
    void importedKeyEncryptsAndDecrypts() throws Exception {
        String pem = createImportJob("job-wrapped");
        String key = createImportOnlyKey("imported");

        json().body("{\"algorithm\": \"GOOGLE_SYMMETRIC_ENCRYPTION\","
                        + " \"importJob\": \"" + KEY_RING_NAME + "/importJobs/job-wrapped\","
                        + " \"wrappedKey\": \"" + b64(rsaAesWrap(pem, aes256())) + "\"}")
                .when().post(key + "/cryptoKeyVersions:import")
                .then().statusCode(200)
                .body("state", equalTo("ENABLED"))
                .body("importJob", equalTo(KEY_RING_NAME + "/importJobs/job-wrapped"))
                .body("importTime", notNullValue());

        byte[] plaintext = "imported over rest".getBytes(StandardCharsets.UTF_8);
        String ciphertext = json().body("{\"plaintext\": \"" + b64(plaintext) + "\"}")
                .when().post(key + ":encrypt")
                .then().statusCode(200)
                .extract().path("ciphertext");
        json().body("{\"ciphertext\": \"" + ciphertext + "\"}")
                .when().post(key + ":decrypt")
                .then().statusCode(200)
                .body("plaintext", equalTo(b64(plaintext)));
    }

    @Test
    void importedP384KeyReturnsItsPublicKey() throws Exception {
        String pem = createImportJob("job-p384");
        KeyPairGenerator gen = KeyPairGenerator.getInstance("EC");
        gen.initialize(new ECGenParameterSpec("secp384r1"));
        KeyPair pair = gen.generateKeyPair();
        String key = KEY_RING + "/cryptoKeys/imported-p384";
        json().queryParam("cryptoKeyId", "imported-p384").queryParam("skipInitialVersionCreation", true)
                .body("{\"purpose\": \"ASYMMETRIC_SIGN\", \"importOnly\": true,"
                        + " \"versionTemplate\": {\"algorithm\": \"EC_SIGN_P384_SHA384\"}}")
                .when().post(KEY_RING + "/cryptoKeys")
                .then().statusCode(200);

        json().body("{\"algorithm\": \"EC_SIGN_P384_SHA384\","
                        + " \"importJob\": \"" + KEY_RING_NAME + "/importJobs/job-p384\","
                        + " \"wrappedKey\": \"" + b64(rsaAesWrap(pem, pair.getPrivate().getEncoded())) + "\"}")
                .when().post(key + "/cryptoKeyVersions:import")
                .then().statusCode(200)
                .body("state", equalTo("ENABLED"))
                .body("algorithm", equalTo("EC_SIGN_P384_SHA384"));

        String publicKey = given().when().get(key + "/cryptoKeyVersions/1/publicKey")
                .then().statusCode(200)
                .extract().path("pem");
        assertThat(publicKey.replaceAll("-----[A-Z ]+-----", "").replaceAll("\\s", ""),
                equalTo(b64(pair.getPublic().getEncoded())));
    }

    @Test
    void importAcceptsTheDeprecatedRsaAesWrappedKeyField() throws Exception {
        String pem = createImportJob("job-deprecated");
        String key = createImportOnlyKey("imported-deprecated");

        json().body("{\"algorithm\": \"GOOGLE_SYMMETRIC_ENCRYPTION\","
                        + " \"importJob\": \"" + KEY_RING_NAME + "/importJobs/job-deprecated\","
                        + " \"rsaAesWrappedKey\": \"" + b64(rsaAesWrap(pem, aes256())) + "\"}")
                .when().post(key + "/cryptoKeyVersions:import")
                .then().statusCode(200)
                .body("state", equalTo("ENABLED"));
    }

    @Test
    void importReadsTheProtoFieldNames() throws Exception {
        ensureKeyRing();
        String pem = json().queryParam("importJobId", "job-proto-names")
                .body("{\"import_method\": \"RSA_OAEP_4096_SHA256_AES_256\", \"protection_level\": \"SOFTWARE\"}")
                .when().post(KEY_RING + "/importJobs")
                .then().statusCode(200)
                .body("importMethod", equalTo("RSA_OAEP_4096_SHA256_AES_256"))
                .extract().path("publicKey.pem");
        json().queryParam("cryptoKeyId", "imported-proto-names").queryParam("skipInitialVersionCreation", true)
                .body("{\"purpose\": \"ENCRYPT_DECRYPT\", \"import_only\": true}")
                .when().post(KEY_RING + "/cryptoKeys")
                .then().statusCode(200)
                .body("importOnly", equalTo(true));
        String versions = KEY_RING + "/cryptoKeys/imported-proto-names/cryptoKeyVersions";

        for (String field : List.of("wrapped_key", "rsa_aes_wrapped_key")) {
            json().body("{\"algorithm\": \"GOOGLE_SYMMETRIC_ENCRYPTION\","
                            + " \"import_job\": \"" + KEY_RING_NAME + "/importJobs/job-proto-names\","
                            + " \"" + field + "\": \"" + b64(rsaAesWrap(pem, aes256())) + "\"}")
                    .when().post(versions + ":import")
                    .then().statusCode(200)
                    .body("state", equalTo("ENABLED"));
        }
        json().body("{\"crypto_key_version\": \"" + versions.substring("/v1/".length()) + "/1\"}")
                .when().post(versions + ":import")
                .then().statusCode(501)
                .body("error.status", equalTo("UNIMPLEMENTED"));
    }

    @Test
    void failedImportCannotBeEnabledOrDestroyed() throws Exception {
        createImportJob("job-target");
        String otherPem = createImportJob("job-other");
        String key = createImportOnlyKey("imported-failed");

        String version = json().body("{\"algorithm\": \"GOOGLE_SYMMETRIC_ENCRYPTION\","
                        + " \"importJob\": \"" + KEY_RING_NAME + "/importJobs/job-target\","
                        + " \"wrappedKey\": \"" + b64(rsaAesWrap(otherPem, aes256())) + "\"}")
                .when().post(key + "/cryptoKeyVersions:import")
                .then().statusCode(200)
                .body("state", equalTo("IMPORT_FAILED"))
                .body("importFailureReason", notNullValue())
                .extract().path("name");
        String versionPath = "/v1/" + version;

        json().body("{\"state\": \"ENABLED\"}")
                .when().patch(versionPath)
                .then().statusCode(400)
                .body("error.status", equalTo("FAILED_PRECONDITION"));
        json().body("{}")
                .when().post(versionPath + ":destroy")
                .then().statusCode(400)
                .body("error.status", equalTo("FAILED_PRECONDITION"));
        given().when().get(versionPath)
                .then().statusCode(200)
                .body("state", equalTo("IMPORT_FAILED"));
    }

    @Test
    void importJobAndImportAcceptEnumsAsNumbers() throws Exception {
        ensureKeyRing();
        String pem = json().queryParam("importJobId", "job-numbers")
                .body("{\"importMethod\": 3, \"protectionLevel\": 1}")
                .when().post(KEY_RING + "/importJobs")
                .then().statusCode(200)
                .body("importMethod", equalTo("RSA_OAEP_3072_SHA256_AES_256"))
                .body("protectionLevel", equalTo("SOFTWARE"))
                .extract().path("publicKey.pem");
        String key = createImportOnlyKey("imported-numbers");

        json().body("{\"algorithm\": 1,"
                        + " \"importJob\": \"" + KEY_RING_NAME + "/importJobs/job-numbers\","
                        + " \"wrappedKey\": \"" + b64(rsaAesWrap(pem, aes256())) + "\"}")
                .when().post(key + "/cryptoKeyVersions:import")
                .then().statusCode(200)
                .body("state", equalTo("ENABLED"))
                .body("algorithm", equalTo("GOOGLE_SYMMETRIC_ENCRYPTION"));
    }

    @Test
    void importJobAndImportRejectEnumNumbersTheEnumDoesNotDefine() throws Exception {
        ensureKeyRing();
        json().queryParam("importJobId", "job-unknown-method")
                .body("{\"importMethod\": 99, \"protectionLevel\": 1}")
                .when().post(KEY_RING + "/importJobs")
                .then().statusCode(400)
                .body("error.status", equalTo("INVALID_ARGUMENT"));
        json().queryParam("importJobId", "job-unknown-level")
                .body("{\"importMethod\": 3, \"protectionLevel\": 99}")
                .when().post(KEY_RING + "/importJobs")
                .then().statusCode(400)
                .body("error.status", equalTo("INVALID_ARGUMENT"));

        String pem = createImportJob("job-unknown-algorithm");
        String key = createImportOnlyKey("imported-unknown-algorithm");
        json().body("{\"algorithm\": 9999,"
                        + " \"importJob\": \"" + KEY_RING_NAME + "/importJobs/job-unknown-algorithm\","
                        + " \"wrappedKey\": \"" + b64(rsaAesWrap(pem, aes256())) + "\"}")
                .when().post(key + "/cryptoKeyVersions:import")
                .then().statusCode(400)
                .body("error.status", equalTo("INVALID_ARGUMENT"));
    }

    @Test
    void aDestroyedVersionReportsItsDestroyEventTimeInsteadOfItsDestroyTime() throws Exception {
        String pem = createImportJob("job-destroy-now");
        json().queryParam("cryptoKeyId", "destroy-now").queryParam("skipInitialVersionCreation", true)
                .body("{\"purpose\": \"ENCRYPT_DECRYPT\", \"importOnly\": true,"
                        + " \"destroyScheduledDuration\": \"0s\"}")
                .when().post(KEY_RING + "/cryptoKeys")
                .then().statusCode(200)
                .body("destroyScheduledDuration", equalTo("0s"));
        String key = KEY_RING + "/cryptoKeys/destroy-now";
        json().body("{\"algorithm\": \"GOOGLE_SYMMETRIC_ENCRYPTION\","
                        + " \"importJob\": \"" + KEY_RING_NAME + "/importJobs/job-destroy-now\","
                        + " \"wrappedKey\": \"" + b64(rsaAesWrap(pem, aes256())) + "\"}")
                .when().post(key + "/cryptoKeyVersions:import")
                .then().statusCode(200);
        String version = key + "/cryptoKeyVersions/1";

        String destroyTime = json().body("{}")
                .when().post(version + ":destroy")
                .then().statusCode(200)
                .body("state", equalTo("DESTROY_SCHEDULED"))
                .body("destroyEventTime", nullValue())
                .extract().path("destroyTime");

        json().when().get(version)
                .then().statusCode(200)
                .body("state", equalTo("DESTROYED"))
                .body("destroyEventTime", equalTo(destroyTime))
                .body("destroyTime", nullValue());
    }

    private static String b64(byte[] data) {
        return Base64.getEncoder().encodeToString(data);
    }

    static byte[] aes256() throws Exception {
        KeyGenerator gen = KeyGenerator.getInstance("AES");
        gen.init(256);
        return gen.generateKey().getEncoded();
    }

    /** Client-side wrapping for {@code RSA_OAEP_3072_SHA256_AES_256}, as the GCP import docs describe it. */
    static byte[] rsaAesWrap(String pem, byte[] targetKey) throws Exception {
        PublicKey wrappingKey = KeyFactory.getInstance("RSA").generatePublic(new X509EncodedKeySpec(
                Base64.getDecoder().decode(pem.replaceAll("-----[A-Z ]+-----", "").replaceAll("\\s", ""))));
        byte[] ephemeral = aes256();
        Cipher rsa = Cipher.getInstance("RSA/ECB/OAEPPadding");
        rsa.init(Cipher.ENCRYPT_MODE, wrappingKey,
                new OAEPParameterSpec("SHA-256", "MGF1", MGF1ParameterSpec.SHA256, PSource.PSpecified.DEFAULT));
        byte[] wrappedEphemeral = rsa.doFinal(ephemeral);
        Cipher kwp = Cipher.getInstance("AES/KWP/NoPadding");
        kwp.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(ephemeral, "AES"));
        byte[] wrappedTarget = kwp.doFinal(targetKey);
        byte[] out = new byte[wrappedEphemeral.length + wrappedTarget.length];
        System.arraycopy(wrappedEphemeral, 0, out, 0, wrappedEphemeral.length);
        System.arraycopy(wrappedTarget, 0, out, wrappedEphemeral.length, wrappedTarget.length);
        return out;
    }
}
