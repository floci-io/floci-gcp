package io.floci.gcp.services.gcs;

import io.floci.gcp.services.credentials.CredentialTokenService;
import io.floci.gcp.services.iam.IamService;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import io.restassured.config.EncoderConfig;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code verify-signed-urls} on, IAM authorization off. Expected statuses, codes and details were
 * observed on storage.googleapis.com between 2026-12-23 and 2026-12-30 with URLs signed through IAM
 * signBlob or with a user-managed key.
 */
@QuarkusTest
@TestProfile(GcsSignedUrlVerificationIntegrationTest.VerifyProfile.class)
class GcsSignedUrlVerificationIntegrationTest {

    private static final String PROJECT = "test-project";

    @Inject IamService iamService;
    @Inject GcsService gcsService;
    @Inject GcsMultipartService multipartService;
    @Inject CredentialTokenService tokenService;

    private String bucket;
    private String email;
    private GcsV4TestSigner.Signer keyFile;

    @BeforeEach
    void setUp() throws Exception {
        bucket = "signed-" + UUID.randomUUID().toString().substring(0, 8);
        given().contentType("application/json").body(Map.of("name", bucket))
                .when().post("/storage/v1/b?project=" + PROJECT).then().statusCode(200);
        gcsService.putObject(bucket, "a.txt", "text/plain", "A".getBytes(), GcsCustomerEncryption.none(),
                "http://localhost:4588");
        gcsService.putObject(bucket, "b.txt", "text/plain", "B".getBytes(), GcsCustomerEncryption.none(),
                "http://localhost:4588");
        String accountId = "signer-" + UUID.randomUUID().toString().substring(0, 8);
        email = iamService.createServiceAccount(PROJECT, accountId, null, null).getEmail();
        keyFile = GcsV4TestSigner.userManagedKey(iamService, PROJECT, email);
    }

    @Test
    void userManagedKeySignatureServesTheObject() throws Exception {
        send().get(sign(read("a.txt"))).then().statusCode(200).body(equalTo("A"));
    }

    @Test
    void googleManagedKeySignatureServesTheObject() throws Exception {
        String url = GcsV4TestSigner.sign(GcsV4TestSigner.googleManagedKey(iamService, PROJECT, email), read("a.txt"));
        send().get(url).then().statusCode(200).body(equalTo("A"));
    }

    @Test
    void alteredSignatureIsRefusedWithWhatFlociSigned() throws Exception {
        String url = withSignature(sign(read("a.txt")), "00");
        send().get(url).then().statusCode(403)
                .body(containsString("<Code>SignatureDoesNotMatch</Code>"))
                .body(containsString("<Message>Access denied.</Message>"))
                .body(containsString("<StringToSign>GOOG4-RSA-SHA256\n"))
                .body(containsString("<CanonicalRequest>GET\n/" + bucket + "/a.txt\n"));
    }

    @Test
    void algorithmNameIsPartOfTheSignatureButNotChecked() throws Exception {
        send().get(sign(read("a.txt").withExtraQuery(Map.of("X-Goog-Algorithm", "FOO"))))
                .then().statusCode(200).body(equalTo("A"));
        for (String algorithm : List.of("FOO", "GOOG4-HMAC-SHA256")) {
            send().get(sign(read("a.txt")).replace("GOOG4-RSA-SHA256", algorithm)).then().statusCode(403)
                    .body(containsString("<Code>SignatureDoesNotMatch</Code>"))
                    .body(containsString("<StringToSign>" + algorithm + "\n"));
        }
    }

    @Test
    void urlSignedForOneObjectDoesNotOpenAnother() throws Exception {
        String url = sign(read("a.txt")).replace("/a.txt?", "/b.txt?");
        send().get(url).then().statusCode(403).body(containsString("<Code>SignatureDoesNotMatch</Code>"));
    }

    @Test
    void urlSignedForGetCannotDelete() throws Exception {
        send().delete(sign(read("a.txt"))).then().statusCode(403)
                .body(containsString("<Code>SignatureDoesNotMatch</Code>"));
        assertTrue(gcsService.objectExists(bucket, "a.txt"));
    }

    @Test
    void signatureCoversTheMethodTheRequestRunsAs() throws Exception {
        send().header("X-HTTP-Method-Override", "DELETE").post(sign(read("a.txt").withMethod("POST")))
                .then().statusCode(403).body(containsString("<CanonicalRequest>DELETE\n"));
        assertTrue(gcsService.objectExists(bucket, "a.txt"));
        send().header("X-HTTP-Method-Override", "DELETE").post(sign(read("a.txt").withMethod("DELETE")))
                .then().statusCode(204);
        assertFalse(gcsService.objectExists(bucket, "a.txt"));
    }

    @Test
    void urlSignedForDeleteDeletesTheObject() throws Exception {
        send().delete(sign(read("a.txt").withMethod("DELETE"))).then().statusCode(204);
        assertFalse(gcsService.objectExists(bucket, "a.txt"));
    }

    @Test
    void headAcceptsASignatureForGetButGetRefusesOneForHead() throws Exception {
        send().head(sign(read("a.txt"))).then().statusCode(200);
        String forHead = sign(read("a.txt").withMethod("HEAD"));
        send().head(forHead).then().statusCode(200);
        send().get(forHead).then().statusCode(403).body(containsString("<Code>SignatureDoesNotMatch</Code>"));
    }

    @Test
    void optionsRequestIsNotChecked() throws Exception {
        send().options(withSignature(sign(read("a.txt")), "00")).then().statusCode(200);
    }

    @Test
    void jsonApiIgnoresSignedUrlParameters() throws Exception {
        String query = withSignature(sign(read("a.txt")), "00").split("\\?", 2)[1];
        send().get("/storage/v1/b/" + bucket + "/o/a.txt?alt=media&" + query).then().statusCode(200);
    }

    @Test
    void signedHeadersMustBeSentAsSigned() throws Exception {
        String url = sign(read("a.txt").withHeaders(Map.of("x-goog-meta-color", "blue")));
        send().get(url).then().statusCode(400)
                .body(containsString("<Code>MalformedSecurityHeader</Code>"))
                .body(containsString("Header was included in signedheaders, but not in the request."))
                .body(containsString("<ParameterName>x-goog-meta-color</ParameterName>"));
        send().header("x-goog-meta-color", "red").get(url).then().statusCode(403)
                .body(containsString("<Code>SignatureDoesNotMatch</Code>"));
        send().header("x-goog-meta-color", "  blue ").get(url).then().statusCode(200);
    }

    @Test
    void unsignedGoogHeaderIsRefused() throws Exception {
        send().header("x-goog-meta-extra", "1").get(sign(read("a.txt"))).then().statusCode(400)
                .body(containsString("<Code>MalformedSecurityHeader</Code>"))
                .body(containsString("<Message>Invalid argument.</Message>"))
                .body(containsString("Header must be signed."))
                .body(containsString("<ParameterName>x-goog-meta-extra</ParameterName>"));
    }

    @Test
    void uploadMustUseTheSignedContentType() throws Exception {
        GcsV4TestSigner.Request upload = read("up.bin").withMethod("PUT")
                .withHeaders(Map.of("content-type", "image/png"));
        String url = sign(upload);
        send().contentType("application/octet-stream").body(new byte[] {1, 2}).put(url).then().statusCode(403)
                .body(containsString("<Code>SignatureDoesNotMatch</Code>"));
        assertFalse(gcsService.objectExists(bucket, "up.bin"));
        send().contentType("image/png").body(new byte[] {1, 2}).put(url).then().statusCode(200);
        assertTrue(gcsService.objectExists(bucket, "up.bin"));
    }

    @Test
    void expiryIsReportedBeforeAWrongSignatureUnlessTheAccountIsDisabled() throws Exception {
        String expired = sign(read("a.txt").withSignedAt(Instant.now().minusSeconds(120), 60));
        send().get(expired).then().statusCode(400).body(containsString("<Code>ExpiredToken</Code>"));
        send().get(withSignature(expired, "00")).then().statusCode(400)
                .body(containsString("<Code>ExpiredToken</Code>"));
        iamService.setServiceAccountDisabled(PROJECT, email, true);
        send().get(expired).then().statusCode(403).body(containsString("<Code>SignatureDoesNotMatch</Code>"));
    }

    @Test
    void urlIsUsableFromFifteenMinutesBeforeItsDate() throws Exception {
        send().get(sign(read("a.txt").withSignedAt(Instant.now().plusSeconds(600), 3600)))
                .then().statusCode(200);
        send().get(sign(read("a.txt").withSignedAt(Instant.now().plusSeconds(1200), 3600)))
                .then().statusCode(403)
                .body(containsString("<Code>AccessDenied</Code>"))
                .body(containsString("<Message>Access denied.</Message>"))
                .body(containsString("<Details>Request is not yet valid</Details>"));
    }

    @Test
    void disabledAccountSignsNothingUntilEnabledAgain() throws Exception {
        String url = sign(read("a.txt"));
        iamService.setServiceAccountDisabled(PROJECT, email, true);
        send().get(url).then().statusCode(403).body(containsString("<Code>SignatureDoesNotMatch</Code>"));
        iamService.setServiceAccountDisabled(PROJECT, email, false);
        send().get(url).then().statusCode(200);
    }

    @Test
    void deletedKeySignsNothing() throws Exception {
        String url = sign(read("a.txt"));
        iamService.deleteKey(PROJECT, email, iamService.listKeys(PROJECT, email).getFirst().getKeyId());
        send().get(url).then().statusCode(403).body(containsString("<Code>SignatureDoesNotMatch</Code>"));
    }

    @Test
    void unknownAccountIsRefused() throws Exception {
        GcsV4TestSigner.Request request = new GcsV4TestSigner.Request("nobody@" + PROJECT + ".iam.gserviceaccount.com",
                "GET", "/" + bucket + "/a.txt", host(), Instant.now(), 600, Map.of(), Map.of());
        send().get(GcsV4TestSigner.sign(keyFile, request)).then().statusCode(403)
                .body(containsString("<Code>SignatureDoesNotMatch</Code>"));
    }

    @Test
    void anotherAccountsKeyCannotSignForThisOne() throws Exception {
        String other = iamService.createServiceAccount(PROJECT, "signed-url-other", null, null).getEmail();
        GcsV4TestSigner.Signer otherKey = GcsV4TestSigner.userManagedKey(iamService, PROJECT, other);
        send().get(GcsV4TestSigner.sign(otherKey, read("a.txt"))).then().statusCode(403)
                .body(containsString("<Code>SignatureDoesNotMatch</Code>"));
    }

    @Test
    void malformedSignedUrlsAreRefusedBeforeTheSignature() throws Exception {
        String url = sign(read("a.txt"));
        send().get(url + "&X-Goog-Signature=00").then().statusCode(400)
                .body(containsString("<Code>ExcessHeaderValues</Code>"))
                .body(containsString("<Message>Invalid argument.</Message>"))
                .body(containsString("<Details>x-goog-signature</Details>"));
        send().get(url.substring(0, url.indexOf("&X-Goog-Signature="))).then().statusCode(400)
                .body(containsString("<Code>MissingSecurityHeader</Code>"))
                .body(containsString("<Message>Invalid argument.</Message>"))
                .body(containsString("Missing headers: x-goog-signature"));
        String today = url.substring(url.indexOf("X-Goog-Date=") + 12, url.indexOf("X-Goog-Date=") + 20);
        send().get(url.replace("%2F" + today + "%2F", "%2F20200101%2F")).then().statusCode(400)
                .body(containsString("<Code>MalformedSecurityHeader</Code>"))
                .body(containsString("Signature time must equal the credential scope time."));
        send().get(url.replace("X-Goog-Date=", "X-Goog-Date=x")).then().statusCode(400)
                .body(containsString("<Code>MalformedSecurityHeader</Code>"))
                .body(containsString("<ParameterName>Date</ParameterName>"));
        send().get(url.replace(today, "20260230")).then().statusCode(400)
                .body(containsString("<Code>MalformedSecurityHeader</Code>"))
                .body(containsString("Date not in valid ISO 8601 format."));
        send().header("x-goog-meta-a", "1").get(url.replace("X-Goog-SignedHeaders=host", "X-Goog-SignedHeaders=x-goog-meta-a"))
                .then().statusCode(400)
                .body(containsString("Host header not signed."))
                .body(containsString("<ParameterName>host</ParameterName>"));
    }

    @Test
    void flociCredentialServesTheRequestWithoutCheckingItsSignedUrl() throws Exception {
        String bearer = "Bearer " + tokenService.mintImpersonatedToken(email, Instant.now().plusSeconds(600))
                .getTokenValue();
        send().header("Authorization", bearer).get(withSignature(sign(read("a.txt")), "00"))
                .then().statusCode(200).body(equalTo("A"));
    }

    @Test
    void hostSignedWithoutItsPortVerifiesForTheNodeClient() throws Exception {
        send().get(sign(read("a.txt").withHost("localhost"))).then().statusCode(200);
    }

    @Test
    void equivalentEncodingsOfTheObjectNameVerify() throws Exception {
        gcsService.putObject(bucket, "a b+c!.txt", "text/plain", "odd".getBytes(), GcsCustomerEncryption.none(),
                "http://localhost:4588");
        String url = sign(new GcsV4TestSigner.Request(email, "GET", "/" + bucket + "/a%20b%2Bc%21.txt", host(),
                Instant.now(), 600, Map.of(), Map.of()));
        send().get(url).then().statusCode(200).body(equalTo("odd"));
        send().get(url.replace("a%20b%2Bc%21.txt", "a%20b+c!.txt")).then().statusCode(200).body(equalTo("odd"));
    }

    @Test
    void responseOverrideParametersAreCoveredByTheSignature() throws Exception {
        String url = sign(read("a.txt").withExtraQuery(Map.of("response-content-type", "application/json")));
        send().get(url).then().statusCode(200).header("Content-Type", containsString("application/json"));
        send().get(url.replace("response-content-type=application%2Fjson", "response-content-type=text%2Fhtml"))
                .then().statusCode(403).body(containsString("<Code>SignatureDoesNotMatch</Code>"));
    }

    @Test
    void formatErrorsComeInTheOrderCloudStorageReportsThem() throws Exception {
        String url = sign(read("a.txt"));
        String badExpires = url.replace("X-Goog-Expires=600", "X-Goog-Expires=abc");
        send().get(badExpires.replace("%2Fgoog4_request", "")).then().statusCode(400)
                .body(containsString("<ParameterName>Credential</ParameterName>"));
        send().get(badExpires.replace("X-Goog-Date=", "X-Goog-Date=x")).then().statusCode(400)
                .body(containsString("<ParameterName>Expires</ParameterName>"));
        send().get(badExpires + "&X-Goog-Date=x").then().statusCode(400)
                .body(containsString("<Details>x-goog-date</Details>"));
        String withoutDate = url.replaceFirst("&X-Goog-Date=[^&]*", "");
        send().get(withoutDate.substring(0, withoutDate.indexOf("&X-Goog-Signature="))).then().statusCode(400)
                .body(containsString("Missing headers: x-goog-signature"));
        send().get(withoutDate).then().statusCode(400)
                .body(containsString("<Code>MissingSecurityHeader</Code>"))
                .body(containsString("<Details>Date</Details>"));
    }

    @Test
    void credentialScopeMustNameAStorageServiceAndRequestType() throws Exception {
        String url = sign(read("a.txt"));
        send().get(url.replace("%2Fstorage%2Fgoog4_request", "%2Fkms%2Fgoog4_request")).then().statusCode(400)
                .body(containsString("<Code>InvalidRequest</Code>"))
                .body(containsString("<Message>Invalid argument.</Message>"))
                .body(containsString("Expected service in credential scope"));
        send().get(url.replace("%2Fstorage%2Fgoog4_request", "%2Fkms%2Fother")).then().statusCode(400)
                .body(containsString("<Code>InvalidRequest</Code>"))
                .body(containsString("Expected request type in credential scope"));
        send().get(url.replace("%2Fstorage%2Fgoog4_request", "%2Fs3%2Faws4_request")).then().statusCode(403)
                .body(containsString("<Code>SignatureDoesNotMatch</Code>"));
    }

    @Test
    void headerSentUnsignedIsNamedBeforeASignedHeaderNotSent() throws Exception {
        String url = sign(read("a.txt").withHeaders(Map.of("x-goog-meta-color", "red")));
        send().header("x-amz-meta-extra", "1").get(url).then().statusCode(400)
                .body(containsString("Header must be signed."))
                .body(containsString("<ParameterName>x-amz-meta-extra</ParameterName>"));
    }

    @Test
    void requestsWithoutSignedUrlParametersAreUnaffected() {
        send().get("/" + bucket + "/a.txt").then().statusCode(200).body(equalTo("A"));
        send().get("/" + bucket + "/a.txt?X-Goog-Date=20200101T000000Z&X-Goog-Expires=60")
                .then().statusCode(200).body(equalTo("A"));
    }

    @Test
    void hmacSignedUrlsAreCheckedOnlyForExpiry() {
        send().get(hmacUrl(Instant.now())).then().statusCode(200);
        send().get(hmacUrl(Instant.now().minusSeconds(700))).then().statusCode(400)
                .body(containsString("<Code>ExpiredToken</Code>"));
    }

    @Test
    void bucketListingChecksTheSignature() throws Exception {
        String url = sign(GcsV4TestSigner.Request.get(email, "/" + bucket, host()));
        send().get(url).then().statusCode(200).body(containsString("<Key>a.txt</Key>"));
        send().get(withSignature(url, "00")).then().statusCode(403)
                .body(containsString("<Code>SignatureDoesNotMatch</Code>"));
    }

    @Test
    void multipartUploadStartChecksTheSignature() throws Exception {
        String url = sign(read("big.bin").withMethod("POST").withExtraQuery(Map.of("uploads", "")));
        send().post(url).then().statusCode(200).body(containsString("<UploadId>"));
        send().post(withSignature(url, "00")).then().statusCode(403)
                .body(containsString("<Code>SignatureDoesNotMatch</Code>"));
    }

    @Test
    void lowerCaseParameterNamesAreStillVerified() throws Exception {
        send().get(sign(read("a.txt")).replace("X-Goog-", "x-goog-")).then().statusCode(403)
                .body(containsString("<Code>SignatureDoesNotMatch</Code>"));
    }

    @Test
    void signatureThatIsNotHexDoesNotMatch() throws Exception {
        send().get(withSignature(sign(read("a.txt")), "zz")).then().statusCode(403)
                .body(containsString("<Code>SignatureDoesNotMatch</Code>"));
    }

    @Test
    void expiresMustBeBetweenOneSecondAndSevenDays() throws Exception {
        send().get(sign(read("a.txt").withSignedAt(Instant.now(), 604_800))).then().statusCode(200);
        for (long seconds : List.of(0L, 604_801L)) {
            send().get(sign(read("a.txt").withSignedAt(Instant.now(), seconds))).then().statusCode(400)
                    .body(containsString("<Code>MalformedSecurityHeader</Code>"))
                    .body(containsString("<ParameterName>Expires</ParameterName>"));
        }
    }

    @Test
    void incompleteSignedUrlIsRefused() {
        String object = "/" + bucket + "/a.txt?";
        for (String algorithm : List.of("GOOG4-RSA-SHA256", "GOOG4-HMAC-SHA256")) {
            send().get(object + "X-Goog-Algorithm=" + algorithm).then().statusCode(400)
                    .body(containsString("Missing headers: x-goog-credential"));
        }
        send().get(object + "X-Goog-Credential=x").then().statusCode(400)
                .body(containsString("Missing headers: x-goog-algorithm"));
        send().get(object + "X-Goog-Signature=00").then().statusCode(400)
                .body(containsString("Missing headers: x-goog-algorithm"));
    }

    @Test
    void missingExpiresOrSignedHeadersIsRefused() throws Exception {
        String url = sign(read("a.txt"));
        send().get(url.replaceFirst("&X-Goog-Expires=[^&]*", "")).then().statusCode(400)
                .body(containsString("Missing headers: x-goog-expires"));
        send().get(url.replaceFirst("&X-Goog-SignedHeaders=[^&]*", "")).then().statusCode(400)
                .body(containsString("Missing headers: x-goog-signedheaders"));
    }

    @Test
    void unsignedPayloadHashHeaderIsAllowed() throws Exception {
        for (String header : List.of("x-goog-content-sha256", "x-amz-content-sha256")) {
            send().header(header, "UNSIGNED-PAYLOAD").get(sign(read("a.txt")))
                    .then().statusCode(200).body(equalTo("A"));
        }
    }

    @Test
    void bodyMustMatchItsSignedHash() throws Exception {
        String header = "x-goog-content-sha256";
        String helloHash = "2cf24dba5fb0a30e26e83b2ac5b9e29e1b161e5c1fa7425e73043362938b9824";
        String url = sign(read("h.txt").withMethod("PUT").withHeaders(Map.of(header, helloHash)));
        send().header(header, helloHash).body("tampered").put(url).then().statusCode(403)
                .body(containsString("<Code>SignatureDoesNotMatch</Code><Message>Invalid argument.</Message>"));
        send().get(sign(read("h.txt"))).then().statusCode(404);
        send().noContentType().header(header, helloHash).body("hello").put(url).then().statusCode(200);
        send().get(sign(read("h.txt"))).then().statusCode(200).body(equalTo("hello"));
        send().header(header, helloHash).body("hello").put(sign(read("h.txt").withMethod("PUT")))
                .then().statusCode(403).body(containsString("<CanonicalRequest>PUT\n"));
    }

    @Test
    void bodyHashIsCheckedBeforeTheLengthRangeAndAfterTheMultipartUpload() throws Exception {
        String header = "x-goog-content-sha256";
        String wrongHash = "0".repeat(64);
        String range = "x-goog-content-length-range";
        send().header(header, wrongHash).header(range, "100,200").body("hello")
                .put(sign(read("r.txt").withMethod("PUT").withHeaders(Map.of(header, wrongHash, range, "100,200"))))
                .then().statusCode(403).body(containsString("<Code>SignatureDoesNotMatch</Code>"));
        String uploadId = multipartService.initiate(bucket, "p.bin", "text/plain", Map.of()).id;
        GcsV4TestSigner.Request part = read("p.bin").withMethod("PUT").withHeaders(Map.of(header, wrongHash));
        send().header(header, wrongHash).body("hello")
                .put(sign(part.withExtraQuery(Map.of("uploadId", "bogus", "partNumber", "1"))))
                .then().statusCode(404).body(containsString("<Code>NoSuchUpload</Code>"));
        send().header(header, wrongHash).body("hello")
                .put(sign(part.withExtraQuery(Map.of("uploadId", uploadId, "partNumber", "1"))))
                .then().statusCode(403).body(containsString("<Code>SignatureDoesNotMatch</Code>"));
        assertTrue(multipartService.listParts(bucket, "p.bin", uploadId, 0).isEmpty());
    }

    @Test
    void repeatedAlgorithmIsRefusedEvenWhenTheFirstIsHmac() {
        send().get(hmacUrl(Instant.now()) + "&X-Goog-Algorithm=GOOG4-RSA-SHA256").then().statusCode(400)
                .body(containsString("<Code>ExcessHeaderValues</Code>"))
                .body(containsString("<Details>x-goog-algorithm</Details>"));
    }

    private GcsV4TestSigner.Request read(String object) {
        return GcsV4TestSigner.Request.get(email, "/" + bucket + "/" + object, host());
    }

    private String sign(GcsV4TestSigner.Request request) throws Exception {
        return GcsV4TestSigner.sign(keyFile, request);
    }

    private String hmacUrl(Instant signedAt) {
        String date = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC).format(signedAt);
        return "/" + bucket + "/a.txt?X-Goog-Algorithm=GOOG4-HMAC-SHA256&X-Goog-Credential=GOOG1EXAMPLE%2F"
                + date.substring(0, 8) + "%2Fauto%2Fstorage%2Fgoog4_request&X-Goog-Date=" + date
                + "&X-Goog-Expires=600&X-Goog-SignedHeaders=host&X-Goog-Signature=00";
    }

    private static String withSignature(String url, String signature) {
        return url.substring(0, url.indexOf("&X-Goog-Signature=") + "&X-Goog-Signature=".length()) + signature;
    }

    private static String host() {
        return "localhost:" + RestAssured.port;
    }

    /** Sends the URL as built, and a content type without the charset RestAssured would add to it. */
    private static RequestSpecification send() {
        return given().urlEncodingEnabled(false)
                .config(RestAssured.config().encoderConfig(
                        EncoderConfig.encoderConfig().appendDefaultContentCharsetToContentTypeIfUndefined(false)))
                .when();
    }

    public static class VerifyProfile implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of("floci-gcp.services.gcs.verify-signed-urls", "true");
        }
    }
}
