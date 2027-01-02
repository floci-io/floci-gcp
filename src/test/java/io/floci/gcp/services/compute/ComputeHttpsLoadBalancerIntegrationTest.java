package io.floci.gcp.services.compute;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.json.JsonPath;
import io.restassured.response.Response;
import org.bouncycastle.asn1.sec.SECObjectIdentifiers;
import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.asn1.x509.GeneralName;
import org.bouncycastle.asn1.x509.GeneralNames;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.openssl.jcajce.JcaPEMWriter;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;
import org.bouncycastle.util.io.pem.PemObject;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.StringWriter;
import java.math.BigInteger;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.ECPrivateKey;
import java.security.spec.ECGenParameterSpec;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The messages and defaults here are those Compute Engine answered with in a live project, unless a test says otherwise. */
@QuarkusTest
class ComputeHttpsLoadBalancerIntegrationTest extends ComputeTestSupport {
    private static final Instant EXPIRES = Instant.parse("2040-02-01T16:12:59Z");
    private static final String RSA_SUITE = "TLS_ECDHE_RSA_WITH_AES_128_GCM_SHA256";
    private static final String ECDSA_SUITE = "TLS_ECDHE_ECDSA_WITH_AES_256_GCM_SHA384";
    private static Pem first;
    private static Pem second;

    private record Pem(String certificate, String key, String pkcs8) {}

    @BeforeAll
    static void certificates() throws Exception {
        first = pem(rsa(2048), "floci.example", "www.floci.example");
        second = pem(rsa(2048), "floci.example");
    }

    private static KeyPair rsa(int bits) throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(bits);
        return generator.generateKeyPair();
    }

    private static KeyPair ec(String curve) throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
        generator.initialize(new ECGenParameterSpec(curve));
        return generator.generateKeyPair();
    }

    /** {@code key} is PKCS #1 or SEC 1, as the PEM writer writes it. */
    private static Pem pem(KeyPair pair, String... names) throws Exception {
        X500Name name = new X500Name("CN=floci.example");
        JcaX509v3CertificateBuilder builder = new JcaX509v3CertificateBuilder(name, BigInteger.ONE, new Date(),
                Date.from(EXPIRES), name, pair.getPublic());
        if (names.length > 0) {
            List<GeneralName> all = new ArrayList<>();
            for (String dns : names) {
                all.add(new GeneralName(GeneralName.dNSName, dns));
            }
            all.add(new GeneralName(GeneralName.iPAddress, "192.0.2.1"));
            builder.addExtension(Extension.subjectAlternativeName, false, new GeneralNames(all.toArray(GeneralName[]::new)));
        }
        String algorithm = switch (pair.getPrivate().getAlgorithm()) {
            case "RSA" -> "SHA256withRSA";
            case "EC" -> "SHA256withECDSA";
            default -> "Ed25519";
        };
        String certificate = write(new JcaX509CertificateConverter()
                .getCertificate(builder.build(new JcaContentSignerBuilder(algorithm).build(pair.getPrivate()))));
        String pkcs8 = "-----BEGIN PRIVATE KEY-----\n" + Base64.getMimeEncoder(64, new byte[]{'\n'})
                .encodeToString(pair.getPrivate().getEncoded()) + "\n-----END PRIVATE KEY-----\n";
        return new Pem(certificate, algorithm.equals("Ed25519") ? pkcs8 : write(pair.getPrivate()), pkcs8);
    }

    /** A SEC 1 key that names its curve, as OpenSSL and Terraform's tls provider write it. */
    private static String sec1(KeyPair p256) throws Exception {
        BigInteger secret = ((ECPrivateKey) p256.getPrivate()).getS();
        return write(new PemObject("EC PRIVATE KEY",
                new org.bouncycastle.asn1.sec.ECPrivateKey(256, secret, SECObjectIdentifiers.secp256r1).getEncoded()));
    }

    private static String write(Object value) throws Exception {
        StringWriter text = new StringWriter();
        try (JcaPEMWriter writer = new JcaPEMWriter(text)) {
            writer.writeObject(value);
        }
        return text.toString();
    }

    private static Map<String, Object> map(Object... fields) {
        Map<String, Object> map = new HashMap<>();
        for (int i = 0; i < fields.length; i += 2) {
            map.put((String) fields[i], fields[i + 1]);
        }
        return map;
    }

    private Response insert(String root, String collection, String name, Object... fields) {
        Map<String, Object> body = map(fields);
        body.put("name", name);
        return post(root + "/global/" + collection, body);
    }

    private static JsonPath get(String path) {
        return given().get(path).then().statusCode(200).extract().jsonPath();
    }

    private static Response send(String verb, String path, Object... fields) {
        Map<String, Object> body = map(fields);
        body.put("fingerprint", get(path).getString("fingerprint"));
        return given().contentType("application/json").body(body).request(verb, path);
    }

    private void succeeds(String root, Response response, String type) throws Exception {
        done(root, response);
        assertEquals(type, response.jsonPath().getString("operationType"));
    }

    private static void rejected(Response response, int status, String reason, String message) {
        response.then().statusCode(status).body("error.errors[0].reason", equalTo(reason)).body("error.message", equalTo(message));
    }

    private static void invalid(Response response, String field, String value, String problem) {
        rejected(response, 400, "invalid", "Invalid value for field '" + field + "': '" + value + "'. " + problem);
    }

    private static String link(String root, String path) {
        return "https://www.googleapis.com" + root + "/global/" + path;
    }

    private static String relative(String root, String path) {
        return root.substring(root.indexOf("projects/")) + "/global/" + path;
    }

    private String balancer() throws Exception {
        String root = root();
        done(root, insert(root, "healthChecks", "health", "type", "HTTP"));
        done(root, insert(root, "backendServices", "backend", "loadBalancingScheme", "EXTERNAL_MANAGED",
                "healthChecks", List.of("global/healthChecks/health")));
        done(root, insert(root, "urlMaps", "routes", "defaultService", "global/backendServices/backend"));
        done(root, insert(root, "urlMaps", "other", "defaultService", "global/backendServices/backend"));
        done(root, insert(root, "sslCertificates", "one", "certificate", first.certificate, "privateKey", first.key));
        done(root, insert(root, "sslCertificates", "two", "certificate", second.certificate, "privateKey", second.key));
        done(root, insert(root, "sslPolicies", "policy", "profile", "MODERN", "minTlsVersion", "TLS_1_2"));
        return root;
    }

    private Response proxy(String root, String name, Object... fields) {
        Map<String, Object> body = map("name", name, "urlMap", "global/urlMaps/routes",
                "sslCertificates", List.of("global/sslCertificates/one"));
        body.putAll(map(fields));
        body.values().removeIf("-"::equals);
        return post(root + "/global/targetHttpsProxies", body);
    }

    @Test
    void selfManagedCertificateIsParsedAndItsKeyNeverReturned() throws Exception {
        String root = root();
        succeeds(root, insert(root, "sslCertificates", "one", "certificate", first.certificate, "privateKey", first.key,
                "description", "first"), "insert");
        Response response = given().get(root + "/global/sslCertificates/one");
        JsonPath certificate = response.then().statusCode(200).extract().jsonPath();
        assertFalse(response.asString().contains("PRIVATE KEY"));
        assertEquals("compute#sslCertificate", certificate.getString("kind"));
        assertEquals("SELF_MANAGED", certificate.getString("type"));
        assertEquals(first.certificate, certificate.getString("certificate"));
        assertEquals(Map.of("certificate", first.certificate), certificate.getMap("selfManaged"));
        assertEquals(List.of("floci.example", "www.floci.example"), certificate.getList("subjectAlternativeNames"));
        assertEquals("2040-02-01T08:12:59.000-08:00", certificate.getString("expireTime"));

        done(root, insert(root, "sslCertificates", "typed", "type", "SELF_MANAGED",
                "selfManaged", Map.of("certificate", second.certificate, "privateKey", second.pkcs8)));
        response = given().get(root + "/global/sslCertificates/typed");
        assertFalse(response.asString().contains("PRIVATE KEY"));
        assertEquals(second.certificate, response.jsonPath().getString("certificate"));

        KeyPair p256 = ec("secp256r1");
        Pem bare = pem(p256);
        done(root, insert(root, "sslCertificates", "bare", "certificate", bare.certificate + first.certificate, "privateKey", sec1(p256)));
        assertNull(get(root + "/global/sslCertificates/bare").get("subjectAlternativeNames"));
        assertEquals(bare.certificate + first.certificate, get(root + "/global/sslCertificates/bare").getString("certificate"));
        Pem p384 = pem(ec("secp384r1"));
        done(root, insert(root, "sslCertificates", "p384", "certificate", p384.certificate, "privateKey", p384.pkcs8));

        JsonPath list = get(root + "/global/sslCertificates");
        assertEquals("compute#sslCertificateList", list.getString("kind"));
        assertEquals(List.of("bare", "one", "p384", "typed"), list.getList("items.name"));
        JsonPath aggregated = get(root + "/aggregated/sslCertificates");
        assertEquals("compute#sslCertificateAggregatedList", aggregated.getString("kind"));
        assertEquals(4, aggregated.getList("items.global.sslCertificates").size());
        done(root, given().delete(root + "/global/sslCertificates/one"));
        given().get(root + "/global/sslCertificates/one").then().statusCode(404);
    }

    @Test
    void selfManagedCertificateIsChecked() throws Exception {
        String root = root();
        String none = " must be specified for SSL certificate creation.";
        invalid(insert(root, "sslCertificates", "x"), "resource.certificate", "", "A certificate" + none);
        invalid(insert(root, "sslCertificates", "x", "privateKey", first.key), "resource.certificate", "", "A certificate" + none);
        invalid(insert(root, "sslCertificates", "x", "certificate", first.certificate), "resource.privateKey", "", "A private key" + none);
        invalid(insert(root, "sslCertificates", "x", "type", "SELF_MANAGED", "certificate", first.certificate, "privateKey", first.key),
                "resource.selfManaged", "", "Self-managed certificate details must be specified if type = SELF_MANAGED.");
        invalid(insert(root, "sslCertificates", "x", "type", "SELF_MANAGED", "selfManaged", Map.of("certificate", first.certificate)),
                "resource.selfManaged.privateKey", "", "A private key" + none);
        rejected(insert(root, "sslCertificates", "x", "certificate", "nope", "privateKey", "nope"), 400,
                "sslCertificateCouldNotParseCert", "The SSL certificate could not be parsed.");
        rejected(insert(root, "sslCertificates", "x", "certificate", first.certificate, "privateKey", "nope"), 400,
                "sslCertificateCouldNotParseKey", "The SSL key could not be parsed.");
        rejected(insert(root, "sslCertificates", "x", "certificate", first.certificate, "privateKey", second.key), 400,
                "sslCertificateKeyAndCertMismatch", "The SSL certificate and key do not match.");
        String supported = "  The loadbalancer supports RSA-2048 and ECDSA P-256 certificates.";
        Pem weak = pem(rsa(1024));
        rejected(insert(root, "sslCertificates", "x", "certificate", weak.certificate, "privateKey", weak.key), 400,
                "sslCertificateUnsupportedKeySize", "The SSL key size is unsupported." + supported);
        Pem p521 = pem(ec("secp521r1"));
        rejected(insert(root, "sslCertificates", "x", "certificate", p521.certificate, "privateKey", p521.key), 400,
                "sslCertificateUnsupportedCurve", "The ECDSA curve is not supported.");
        Pem edwards = pem(KeyPairGenerator.getInstance("Ed25519").generateKeyPair());
        rejected(insert(root, "sslCertificates", "x", "certificate", edwards.certificate, "privateKey", edwards.key), 400,
                "sslCertificateUnsupportedAlgorithm", "The SSL certificate uses an unsupported algorithm." + supported);
        given().get(root + "/global/sslCertificates/x").then().statusCode(404);
    }

    @Test
    void managedCertificateStaysProvisioning() throws Exception {
        String root = root();
        done(root, insert(root, "sslCertificates", "managed", "type", "MANAGED", "certificate", first.certificate, "privateKey", first.key,
                "managed", Map.of("domains", List.of("App.Example.com.", "www.example.com"))));
        JsonPath certificate = get(root + "/global/sslCertificates/managed");
        assertEquals("MANAGED", certificate.getString("type"));
        assertEquals(List.of("app.example.com", "www.example.com"), certificate.getList("managed.domains"));
        assertEquals("PROVISIONING", certificate.getString("managed.status"));
        assertEquals(Map.of("app.example.com", "PROVISIONING", "www.example.com", "PROVISIONING"), certificate.getMap("managed.domainStatus"));
        for (String absent : List.of("certificate", "selfManaged", "privateKey", "expireTime")) {
            assertNull(certificate.get(absent), absent);
        }
        invalid(managed(root), "resource.managed", "", "Managed certificate details must be specified if type = MANAGED.");
        invalid(managed(root, "managed", Map.of("domains", List.of())), "resource.managed.domains", "",
                "Managed certificate must have at least one domain specified.");
        invalid(managed(root, "managed", Map.of("domains", List.of("a.example.com", "*.example.com"))), "resource.managed.domains[1]",
                "*.example.com", "Wildcard domains not supported.");
        invalid(managed(root, "managed", Map.of("domains", List.of("a.example.com", "a.example.com"))), "resource.managed.domains[1]",
                "a.example.com", "Duplicate domain name specified (unicode-normalized): 'a.example.com'.");
        for (String domain : List.of("not a domain", "localhost", "192.0.2.1", "a_b.example.com")) {
            invalid(managed(root, "managed", Map.of("domains", List.of(domain))), "resource.managed.domains[0]", domain,
                    "Invalid domain name specified.");
        }
    }

    private Response managed(String root, Object... fields) {
        Map<String, Object> body = map(fields);
        body.put("name", "x");
        body.put("type", "MANAGED");
        return post(root + "/global/sslCertificates", body);
    }

    @Test
    void sslPolicyProfiles() throws Exception {
        String root = root();
        assertEquals(15, get(root + "/global/sslPolicies/listAvailableFeatures").getList("features").size());
        Map<String, Integer> suites = Map.of("COMPATIBLE", 15, "MODERN", 10, "RESTRICTED", 6, "FIPS_202205", 4);
        for (Map.Entry<String, Integer> profile : suites.entrySet()) {
            String name = profile.getKey().toLowerCase().replace('_', '-');
            done(root, insert(root, "sslPolicies", name, "profile", profile.getKey(), "minTlsVersion", "TLS_1_2"));
            JsonPath policy = get(root + "/global/sslPolicies/" + name);
            assertEquals("compute#sslPolicy", policy.getString("kind"));
            assertEquals(profile.getValue(), policy.getList("enabledFeatures").size(), name);
            assertNull(policy.get("customFeatures"));
        }
        done(root, insert(root, "sslPolicies", "tls13", "profile", "RESTRICTED", "minTlsVersion", "TLS_1_3"));
        assertNull(get(root + "/global/sslPolicies/tls13").get("enabledFeatures"));
        done(root, insert(root, "sslPolicies", "custom", "profile", "CUSTOM", "minTlsVersion", "TLS_1_2",
                "customFeatures", List.of(RSA_SUITE, ECDSA_SUITE)));
        JsonPath custom = get(root + "/global/sslPolicies/custom");
        assertEquals(List.of(ECDSA_SUITE, RSA_SUITE), custom.getList("customFeatures"));
        assertEquals(List.of(ECDSA_SUITE, RSA_SUITE), custom.getList("enabledFeatures"));

        JsonPath list = get(root + "/global/sslPolicies");
        assertEquals("compute#sslPoliciesList", list.getString("kind"));
        assertEquals(6, list.getList("items").size());
        assertTrue(list.getList("items.enabledFeatures").stream().allMatch(value -> value == null));
        assertEquals("compute#sslPoliciesAggregatedList", get(root + "/aggregated/sslPolicies").getString("kind"));
    }

    @Test
    void sslPolicyIsChecked() throws Exception {
        String root = root();
        String incompatible = "The minimum TLS version is incompatible with the profile.";
        for (Map<String, Object> body : List.of(map("minTlsVersion", "TLS_1_2"), map("minTlsVersion", "TLS_1_2", "profile", "BOGUS"))) {
            body.put("name", "x");
            invalid(post(root + "/global/sslPolicies", body), "resource.profile", "PROFILE_UNSPECIFIED",
                    "The given SslPolicy profile is unsupported.");
        }
        invalid(insert(root, "sslPolicies", "x", "profile", "MODERN"), "resource.minTlsVersion", "TLS_VERSION_UNSPECIFIED",
                "SslPolicy minimum TLS version needs to be specified.");
        for (String profile : List.of("MODERN", "CUSTOM", "FIPS_202205")) {
            invalid(insert(root, "sslPolicies", "x", "profile", profile, "minTlsVersion", "TLS_1_3", "customFeatures", List.of(RSA_SUITE)),
                    "resource.minTlsVersion", "TLS_1_3", incompatible);
        }
        invalid(insert(root, "sslPolicies", "x", "profile", "FIPS_202205", "minTlsVersion", "TLS_1_0"), "resource.minTlsVersion",
                "TLS_1_0", incompatible);
        String features = "resource.customFeatures";
        invalid(insert(root, "sslPolicies", "x", "profile", "MODERN", "minTlsVersion", "TLS_1_2", "customFeatures", List.of(RSA_SUITE)),
                features, "", "Custom features cannot be specified when the SslPolicy profile is not 'CUSTOM'");
        invalid(insert(root, "sslPolicies", "x", "profile", "CUSTOM", "minTlsVersion", "TLS_1_2"), features, "",
                "At least one custom feature must be specified when the SslPolicy profile is 'CUSTOM'");
        invalid(insert(root, "sslPolicies", "x", "profile", "CUSTOM", "minTlsVersion", "TLS_1_2",
                "customFeatures", List.of(RSA_SUITE, RSA_SUITE)), features, "", "Duplicate custom features specified: " + RSA_SUITE);
        failsLater(root, insert(root, "sslPolicies", "x", "profile", "CUSTOM", "minTlsVersion", "TLS_1_2",
                "customFeatures", List.of(RSA_SUITE, "NOPE")), "insert", 400, "UNSUPPORTED_OPERATION",
                "The following invalid custom features were specified: [NOPE]");
        given().get(root + "/global/sslPolicies/x").then().statusCode(404);
    }

    @Test
    void sslPolicyPatch() throws Exception {
        String root = root(), patch = "compute.sslPolicies.patch";
        done(root, insert(root, "sslPolicies", "policy", "profile", "MODERN", "minTlsVersion", "TLS_1_2"));
        String policy = root + "/global/sslPolicies/policy";
        rejected(given().contentType("application/json").body(Map.of("profile", "RESTRICTED")).patch(policy), 400, "required",
                "Required field 'resource.fingerprint' not specified");
        rejected(given().contentType("application/json").body(Map.of("profile", "RESTRICTED", "fingerprint", "AAAAAAAAAAA=")).patch(policy),
                412, "conditionNotMet", "Invalid fingerprint.");
        String fingerprint = get(policy).getString("fingerprint");
        succeeds(root, send("PATCH", policy), patch);
        assertEquals(fingerprint, get(policy).getString("fingerprint"));
        succeeds(root, send("PATCH", policy, "profile", "RESTRICTED", "minTlsVersion", "TLS_1_3"), patch);
        assertNotEquals(fingerprint, get(policy).getString("fingerprint"));
        assertNull(get(policy).get("enabledFeatures"));
        invalid(send("PATCH", policy, "profile", "MODERN"), "resource.minTlsVersion", "TLS_VERSION_UNSPECIFIED",
                "The minimum TLS version is incompatible with the profile.");
        assertEquals("RESTRICTED", get(policy).getString("profile"));
        invalid(send("PATCH", policy, "profile", "BOGUS"), "resource.profile", "PROFILE_UNSPECIFIED",
                "The given SslPolicy profile is unsupported.");
        succeeds(root, send("PATCH", policy, "profile", "CUSTOM", "minTlsVersion", "TLS_1_2", "customFeatures", List.of(RSA_SUITE)), patch);
        assertEquals(List.of(RSA_SUITE), get(policy).getList("enabledFeatures"));
        invalid(send("PATCH", policy, "profile", "MODERN"), "resource.customFeatures", "",
                "Custom features cannot be specified when the SslPolicy profile is not 'CUSTOM'");
        succeeds(root, send("PATCH", policy, "profile", "MODERN", "customFeatures", List.of()), patch);
        assertEquals(10, get(policy).getList("enabledFeatures").size());
        send("PATCH", policy, "name", "other").then().statusCode(400);
    }

    @Test
    void httpsProxyDefaultsAndChecks() throws Exception {
        String root = balancer();
        succeeds(root, proxy(root, "proxy"), "insert");
        JsonPath proxy = get(root + "/global/targetHttpsProxies/proxy");
        assertEquals("compute#targetHttpsProxy", proxy.getString("kind"));
        assertEquals(link(root, "urlMaps/routes"), proxy.getString("urlMap"));
        assertEquals(List.of(link(root, "sslCertificates/one")), proxy.getList("sslCertificates"));
        assertEquals("DISABLED", proxy.getString("tlsEarlyData"));
        assertNotNull(proxy.getString("fingerprint"));
        assertNull(proxy.get("quicOverride"));
        done(root, proxy(root, "full", "sslPolicy", "global/sslPolicies/policy", "quicOverride", "ENABLE", "httpKeepAliveTimeoutSec", 620,
                "tlsEarlyData", "STRICT"));
        JsonPath full = get(root + "/global/targetHttpsProxies/full");
        assertEquals(link(root, "sslPolicies/policy"), full.getString("sslPolicy"));
        assertEquals("ENABLE", full.getString("quicOverride"));
        assertEquals(620, full.getInt("httpKeepAliveTimeoutSec"));
        assertEquals("STRICT", full.getString("tlsEarlyData"));
        done(root, proxy(root, "bogus", "quicOverride", "BOGUS", "tlsEarlyData", "BOGUS"));
        assertNull(get(root + "/global/targetHttpsProxies/bogus").get("quicOverride"));
        assertEquals("DISABLED", get(root + "/global/targetHttpsProxies/bogus").getString("tlsEarlyData"));

        String none = "Certificate Map or at least 1 SSL certificate must be specified for TargetHttpsProxy creation.";
        rejected(proxy(root, "x", "sslCertificates", "-"), 412, "conditionNotMet", none);
        rejected(proxy(root, "x", "sslCertificates", List.of()), 412, "conditionNotMet", none);
        rejected(proxy(root, "x", "sslCertificates", List.of("global/sslCertificates/missing")), 404, "notFound",
                "The resource '" + relative(root, "sslCertificates/missing") + "' was not found");
        invalid(proxy(root, "x", "sslCertificates", List.of("one")), "resource.sslCertificates[0]", "one", "Must be a valid SslCertificate "
                + "URL or a valid Certificate Manager certificate URL within the same scope and project.");
        invalid(proxy(root, "x", "sslCertificates", List.of("global/sslCertificates/one", "global/sslCertificates/one")),
                "resource.sslCertificates", "", "No duplicate SSL certificates can be specified for TargetHttpsProxy creation.");
        invalid(proxy(root, "x", "urlMap", "-"), "resource.urlMap", "", "A UrlMap must be specified for TargetHttpsProxy creation.");
        rejected(proxy(root, "x", "urlMap", "global/urlMaps/missing"), 404, "notFound",
                "The resource '" + relative(root, "urlMaps/missing") + "' was not found");
        rejected(proxy(root, "x", "sslPolicy", "global/sslPolicies/missing"), 404, "notFound",
                "The resource '" + relative(root, "sslPolicies/missing") + "' was not found");
        invalid(proxy(root, "x", "httpKeepAliveTimeoutSec", 4), "resource.httpKeepAliveTimeoutSec", "4", "Must be greater than or equal to 5");
        invalid(proxy(root, "x", "httpKeepAliveTimeoutSec", 1201), "resource.httpKeepAliveTimeoutSec", "1201",
                "Must be less than or equal to 1200");
        invalid(proxy(root, "x", "sslPolicy", "global/sslCertificates/one"), "resource.sslPolicy", "global/sslCertificates/one",
                "Unexpected resource collection 'sslCertificates'.");
        invalid(proxy(root, "x", "proxyBind", true), "resource.proxyBind", "true",
                "ProxyBind is only available when the load balancing scheme is INTERNAL_SELF_MANAGED.");
        proxy(root, "x", "serverTlsPolicy", "//networksecurity.googleapis.com/p").then().statusCode(501);
        String map = "//certificatemanager.googleapis.com/projects/1/locations/global/certificateMaps/map";
        failsLater(root, proxy(root, "x", "sslCertificates", "-", "certificateMap", map), "insert", 400, "EXTERNAL_RESOURCE_NOT_FOUND",
                "The resource '" + map + "' of type 'CertificateMap' was not found.");
        given().get(root + "/global/targetHttpsProxies/x").then().statusCode(404);
        JsonPath list = get(root + "/global/targetHttpsProxies");
        assertEquals("compute#targetHttpsProxyList", list.getString("kind"));
        assertEquals(List.of("bogus", "full", "proxy"), list.getList("items.name"));
        assertEquals(3, get(root + "/aggregated/targetHttpsProxies").getList("items.global.targetHttpsProxies").size());
    }

    @Test
    void httpsProxyActionsAndPatch() throws Exception {
        String root = balancer();
        done(root, proxy(root, "proxy"));
        String unscoped = root + "/targetHttpsProxies/proxy/", proxy = root + "/global/targetHttpsProxies/proxy";
        String fingerprint = get(proxy).getString("fingerprint");
        succeeds(root, post(unscoped + "setSslCertificates", Map.of("sslCertificates", List.of("global/sslCertificates/two"))),
                "compute.targetHttpsProxies.patch");
        assertEquals(List.of(link(root, "sslCertificates/two")), get(proxy).getList("sslCertificates"));
        assertNotEquals(fingerprint, get(proxy).getString("fingerprint"));
        rejected(post(unscoped + "setSslCertificates", Map.of()), 412, "conditionNotMet", "Certificate Map or at least 1 SSL "
                + "certificate must be specified for setting SSL certificates in TargetHttpsProxy.");
        succeeds(root, post(unscoped + "setUrlMap", Map.of("urlMap", "global/urlMaps/other")), "SetUrlMap");
        assertEquals(link(root, "urlMaps/other"), get(proxy).getString("urlMap"));
        invalid(post(unscoped + "setUrlMap", Map.of()), "resource.urlMap", "",
                "A Url Map must be specified for setting UrlMap in TargetHttpsProxy.");
        invalid(post(unscoped + "setUrlMap", Map.of("urlMap", "global/sslPolicies/policy")), "urlMap.urlMap", "global/sslPolicies/policy",
                "Unexpected resource collection 'sslPolicies'.");
        post(proxy + "/setUrlMap", Map.of("urlMap", "global/urlMaps/routes")).then().statusCode(404);
        post(proxy + "/setSslCertificates", Map.of("sslCertificates", List.of("global/sslCertificates/one"))).then().statusCode(404);
        succeeds(root, post(proxy + "/setSslPolicy", Map.of("sslPolicy", "global/sslPolicies/policy")),
                "compute.targetHttpsProxies.setSslPolicy");
        assertEquals(link(root, "sslPolicies/policy"), get(proxy).getString("sslPolicy"));
        done(root, post(proxy + "/setSslPolicy", Map.of()));
        assertNull(get(proxy).get("sslPolicy"));
        succeeds(root, post(proxy + "/setQuicOverride", Map.of("quicOverride", "DISABLE")), "compute.targetHttpsProxies.setQuicOverride");
        assertEquals("DISABLE", get(proxy).getString("quicOverride"));
        rejected(post(proxy + "/setQuicOverride", Map.of("quicOverride", "BOGUS")), 400, "required",
                "Required field 'quicOverride' not specified");

        given().contentType("application/json").body(Map.of("description", "x")).patch(proxy).then().statusCode(400);
        rejected(given().contentType("application/json").body(Map.of("fingerprint", "AAAAAAAAAAA=")).patch(proxy), 412, "conditionNotMet",
                "Fingerprint in the update or patch request is invalid. The resource may have been updated.");
        succeeds(root, send("PATCH", proxy, "sslCertificates", List.of("global/sslCertificates/one"), "urlMap", "global/urlMaps/routes",
                "quicOverride", "ENABLE", "httpKeepAliveTimeoutSec", 700), "compute.targetHttpsProxies.patch");
        assertEquals(List.of(link(root, "sslCertificates/one")), get(proxy).getList("sslCertificates"));
        assertEquals(link(root, "urlMaps/routes"), get(proxy).getString("urlMap"));
        assertEquals("ENABLE", get(proxy).getString("quicOverride"));
        assertEquals(700, get(proxy).getInt("httpKeepAliveTimeoutSec"));
        fingerprint = get(proxy).getString("fingerprint");
        done(root, send("PATCH", proxy, "quicOverride", "ENABLE"));
        assertEquals(fingerprint, get(proxy).getString("fingerprint"));
    }

    @Test
    void httpProxyUrlMapChangesAtTheUnscopedPath() throws Exception {
        String root = balancer(), proxy = root + "/global/targetHttpProxies/http";
        done(root, insert(root, "targetHttpProxies", "http", "urlMap", "global/urlMaps/routes"));
        String fingerprint = get(proxy).getString("fingerprint");
        assertNotNull(fingerprint);
        String unscoped = root + "/targetHttpProxies/http/setUrlMap";
        succeeds(root, post(unscoped, Map.of("urlMap", "global/urlMaps/other")), "SetUrlMap");
        assertEquals(link(root, "urlMaps/other"), get(proxy).getString("urlMap"));
        assertNotEquals(fingerprint, get(proxy).getString("fingerprint"));
        post(proxy + "/setUrlMap", Map.of("urlMap", "global/urlMaps/routes")).then().statusCode(404);
        invalid(post(unscoped, Map.of()), "resource", "", "A Url Map must be specified for setting urlmap in target http proxy.");
        invalid(insert(root, "targetHttpProxies", "x"), "resource.urlMap", "", "A Url Map must be specified for target http proxy creation.");
        rejected(given().contentType("application/json").body(Map.of("urlMap", "global/urlMaps/routes")).patch(proxy), 400, "required",
                "Required field 'resource.fingerprint' not specified");
        succeeds(root, send("PATCH", proxy, "urlMap", "global/urlMaps/routes"), "compute.targetHttpProxies.patch");
        assertEquals(link(root, "urlMaps/routes"), get(proxy).getString("urlMap"));
    }

    @Test
    void forwardingRuleTakesOnePortAndKeepsItsProxyKind() throws Exception {
        String root = balancer();
        done(root, proxy(root, "proxy"));
        done(root, proxy(root, "second"));
        done(root, insert(root, "targetHttpProxies", "http", "urlMap", "global/urlMaps/routes"));
        String rule = root + "/global/forwardingRules/rule";
        done(root, rule(root, "rule", "443"));
        assertEquals("443-443", get(rule).getString("portRange"));
        assertEquals(link(root, "targetHttpsProxies/proxy"), get(rule).getString("target"));
        done(root, rule(root, "other-port", "8443"));
        String unfit = "Invalid target type TARGET_HTTPS_PROXY for forwarding rule with IPProtocol TCP";
        String target = relative(root, "targetHttpsProxies/proxy");
        invalid(rule(root, "x", "443-444"), "resource.target", target, unfit + " and PortRange 443-444");
        invalid(rule(root, "x", null), "resource.target", target, unfit + " with no port specified");
        invalid(post(rule + "/setTarget", Map.of("target", "global/targetHttpProxies/http")), "resource",
                "{  \"target\": \"global/targetHttpProxies/http\"}", "New target should be of same type as old target.");
        done(root, insert(root, "forwardingRules", "http", "target", "global/targetHttpProxies/http", "portRange", "80",
                "loadBalancingScheme", "EXTERNAL_MANAGED"));
        assertEquals("TCP", get(root + "/global/forwardingRules/http").getString("IPProtocol"));
        inUse(root, "targetHttpProxies/http", "target_http_proxy", "forwardingRules/http");
        invalid(insert(root, "forwardingRules", "x", "target", "global/targetHttpProxies/http", "portRange", "80-81",
                "loadBalancingScheme", "EXTERNAL_MANAGED"), "resource.target", relative(root, "targetHttpProxies/http"),
                "Invalid target type TARGET_HTTP_PROXY for forwarding rule with IPProtocol TCP and PortRange 80-81");
        succeeds(root, post(rule + "/setTarget", Map.of("target", "global/targetHttpsProxies/second")), "SetTarget");
        assertEquals(link(root, "targetHttpsProxies/second"), get(rule).getString("target"));
        rejected(post(rule + "/setTarget", Map.of("target", "global/targetHttpsProxies/missing")), 404, "notFound",
                "The resource '" + relative(root, "targetHttpsProxies/missing") + "' was not found");
    }

    private Response rule(String root, String name, String ports) {
        Map<String, Object> body = map("name", name, "target", "global/targetHttpsProxies/proxy", "IPProtocol", "TCP",
                "loadBalancingScheme", "EXTERNAL_MANAGED");
        if (ports != null) {
            body.put("portRange", ports);
        }
        return post(root + "/global/forwardingRules", body);
    }

    @Test
    void usedResourcesCannotBeDeleted() throws Exception {
        String root = balancer();
        done(root, proxy(root, "proxy", "sslPolicy", "global/sslPolicies/policy"));
        done(root, rule(root, "rule", "443"));
        Map<String, String> kinds = Map.of("sslCertificates/one", "ssl_certificate", "sslPolicies/policy", "ssl_policy", "urlMaps/routes", "url_map");
        for (Map.Entry<String, String> used : kinds.entrySet()) {
            inUse(root, used.getKey(), used.getValue(), "targetHttpsProxies/proxy");
        }
        inUse(root, "targetHttpsProxies/proxy", "target_https_proxy", "forwardingRules/rule");
        for (String path : List.of("forwardingRules/rule", "targetHttpsProxies/proxy", "sslCertificates/one", "sslPolicies/policy", "urlMaps/routes")) {
            done(root, given().delete(root + "/global/" + path));
        }
    }

    private static void inUse(String root, String path, String kind, String user) {
        rejected(given().delete(root + "/global/" + path), 400, "resourceInUseByAnotherResource", "The " + kind + " resource '"
                + relative(root, path) + "' is already being used by '" + relative(root, user) + "'");
    }

    @Test
    void urlMapRedirects() throws Exception {
        String root = balancer(), service = "global/backendServices/backend";
        Map<String, Object> redirect = Map.of("httpsRedirect", true);
        succeeds(root, insert(root, "urlMaps", "redirect", "defaultUrlRedirect", Map.of("httpsRedirect", true, "stripQuery", false,
                "redirectResponseCode", "MOVED_PERMANENTLY_DEFAULT")), "insert");
        assertEquals("MOVED_PERMANENTLY_DEFAULT", get(root + "/global/urlMaps/redirect").getString("defaultUrlRedirect.redirectResponseCode"));
        assertNull(get(root + "/global/urlMaps/redirect").get("defaultService"));
        done(root, insert(root, "targetHttpProxies", "http", "urlMap", "global/urlMaps/redirect"));
        done(root, insert(root, "urlMaps", "nested", "defaultService", service, "pathMatchers", List.of(Map.of("name", "m",
                "defaultUrlRedirect", redirect, "pathRules", List.of(Map.of("paths", List.of("/a"), "urlRedirect", redirect))))));
        done(root, insert(root, "urlMaps", "bogus", "defaultUrlRedirect", Map.of("httpsRedirect", true, "redirectResponseCode", "BOGUS")));
        assertEquals(redirect, get(root + "/global/urlMaps/bogus").getMap("defaultUrlRedirect"));

        String field = "resource.defaultUrlRedirect", shown = "{  \"httpsRedirect\": true}";
        invalid(insert(root, "urlMaps", "x"), "resource.defaultService", "", "No default backend service specified.");
        invalid(insert(root, "urlMaps", "x", "defaultUrlRedirect", Map.of()), field, "", "No fields set for UrlRedirect");
        invalid(insert(root, "urlMaps", "x", "defaultUrlRedirect", redirect, "defaultService", service), field, shown, "A default redirect can "
                + "only be specified for a url map if it neither specifies a default service nor a default route action");
        insert(root, "urlMaps", "x", "defaultUrlRedirect", Map.of("pathRedirect", "/a", "prefixRedirect", "/b")).then().statusCode(400);
        String matcher = "resource.pathMatchers[0].";
        invalid(matcher(root, Map.of("name", "m")), matcher + "defaultService", "", "No default backend service specified for path matcher");
        invalid(matcher(root, Map.of("name", "m", "defaultService", service, "defaultUrlRedirect", redirect)), matcher + "defaultUrlRedirect",
                shown, "A default redirect can only be specified for a path matcher if it neither specifies a default service nor a default "
                + "route action");
        invalid(rules(root, Map.of("paths", List.of("/a"), "service", service, "urlRedirect", redirect)), matcher + "pathRules[0].urlRedirect",
                shown, "A redirect can only be specified for a path rule if it neither specifies a backend service nor a route action");
        invalid(rules(root, Map.of("paths", List.of("/a"))), matcher + "pathRules[0].service", "",
                "No default backend service specified for path rule in path matcher");
    }

    private Response matcher(String root, Map<String, Object> matcher) {
        return insert(root, "urlMaps", "x", "defaultService", "global/backendServices/backend", "pathMatchers", List.of(matcher));
    }

    private Response rules(String root, Map<String, Object> rule) {
        return matcher(root, Map.of("name", "m", "defaultService", "global/backendServices/backend", "pathRules", List.of(rule)));
    }

    @Test
    void urlMapPutReplacesAndPatchMerges() throws Exception {
        String root = balancer(), routes = root + "/global/urlMaps/routes", service = "global/backendServices/backend";
        succeeds(root, send("PUT", routes, "name", "routes", "description", "d", "defaultUrlRedirect", Map.of("httpsRedirect", true)), "update");
        assertNull(get(routes).get("defaultService"));
        send("PATCH", routes, "defaultService", service).then().statusCode(400);
        succeeds(root, send("PATCH", routes, "defaultService", service, "defaultUrlRedirect", null), "patch");
        assertNull(get(routes).get("defaultUrlRedirect"));
        done(root, send("PATCH", routes, "pathMatchers", List.of(Map.of("name", "m", "defaultUrlRedirect", Map.of("httpsRedirect", true)))));
        assertEquals(link(root, "backendServices/backend"), get(routes).getString("defaultService"));
        done(root, send("PUT", routes, "name", "routes", "defaultService", service));
        assertNull(get(routes).get("pathMatchers"));
        assertEquals("d", get(routes).getString("description"));
    }
}
