package io.floci.gcp.services.compute;

import io.floci.gcp.core.common.GcpException;
import io.floci.gcp.core.common.JsonNodes;
import jakarta.enterprise.context.ApplicationScoped;
import org.bouncycastle.asn1.pkcs.PKCSObjectIdentifiers;
import org.bouncycastle.asn1.pkcs.PrivateKeyInfo;
import org.bouncycastle.openssl.PEMKeyPair;
import org.bouncycastle.openssl.PEMParser;
import org.bouncycastle.util.io.pem.PemObject;
import org.bouncycastle.util.io.pem.PemReader;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.StringReader;
import java.net.IDN;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.Signature;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.interfaces.ECPublicKey;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import static io.floci.gcp.services.compute.ComputeFieldErrors.choice;
import static io.floci.gcp.services.compute.ComputeFieldErrors.dropEmpty;
import static io.floci.gcp.services.compute.ComputeFieldErrors.invalid;
import static io.floci.gcp.services.compute.ComputeFieldErrors.strings;

/**
 * Global SSL certificates. A self-managed certificate is parsed and its private key checked, but the key is never
 * stored. A Google-managed certificate stays {@code PROVISIONING}, as it does on Compute Engine until the domain's
 * DNS records point at the load balancer.
 */
@ApplicationScoped
public class ComputeSslCertificateResources implements ComputeResourceHandler {
    private static final DateTimeFormatter EXPIRE_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSSxxx")
            .withZone(ZoneId.of("America/Los_Angeles"));
    private static final String LABEL = "[a-z0-9](?:[-a-z0-9]{0,61}[a-z0-9])?";
    private static final String SUPPORTED = "  The loadbalancer supports RSA-2048 and ECDSA P-256 certificates.";
    private static final int DNS_NAME = 2;

    @Override
    public boolean handles(String collection) {
        return collection.equals("sslCertificates");
    }

    @Override
    public void create(ComputeService.Context c, ObjectNode r) {
        c.scope("global");
        r.remove(List.of("expireTime", "subjectAlternativeNames"));
        dropEmpty(r);
        choice(r, "type", Set.of("MANAGED", "SELF_MANAGED"));
        if (JsonNodes.text(r.path("type")).equals("MANAGED")) {
            r.remove(List.of("certificate", "privateKey", "selfManaged"));
            managed(r);
            return;
        }
        String certificate;
        String key;
        String prefix = "resource.";
        if (r.has("type")) {
            if (!r.has("selfManaged")) {
                throw invalid("resource.selfManaged", "",
                        "Self-managed certificate details must be specified if type = SELF_MANAGED.");
            }
            ObjectNode details = ComputeService.requireObject(r.get("selfManaged"), "selfManaged");
            certificate = JsonNodes.text(details.path("certificate"));
            key = JsonNodes.text(details.path("privateKey"));
            prefix = "resource.selfManaged.";
        } else {
            certificate = JsonNodes.text(r.path("certificate"));
            key = JsonNodes.text(r.path("privateKey"));
        }
        r.remove(List.of("privateKey", "managed"));
        if (certificate.isEmpty()) {
            throw invalid(prefix + "certificate", "", "A certificate must be specified for SSL certificate creation.");
        }
        if (key.isEmpty()) {
            throw invalid(prefix + "privateKey", "", "A private key must be specified for SSL certificate creation.");
        }
        X509Certificate leaf = certificate(certificate);
        requireSupported(leaf.getPublicKey());
        if (!matches(leaf.getPublicKey(), privateKey(key))) {
            throw GcpException.invalidArgument("The SSL certificate and key do not match.")
                    .withReason("sslCertificateKeyAndCertMismatch");
        }
        r.put("type", "SELF_MANAGED").put("certificate", certificate);
        r.putObject("selfManaged").put("certificate", certificate);
        List<String> names = dnsNames(leaf);
        if (!names.isEmpty()) {
            names.forEach(r.putArray("subjectAlternativeNames")::add);
        }
        r.put("expireTime", EXPIRE_TIME.format(Instant.ofEpochMilli(leaf.getNotAfter().getTime())));
    }

    private static void managed(ObjectNode r) {
        if (!r.has("managed")) {
            throw invalid("resource.managed", "", "Managed certificate details must be specified if type = MANAGED.");
        }
        ObjectNode details = ComputeService.requireObject(r.get("managed"), "managed");
        strings(details, "domains");
        if (details.path("domains").isEmpty()) {
            throw invalid("resource.managed.domains", "",
                    "Managed certificate must have at least one domain specified.");
        }
        Set<String> domains = new LinkedHashSet<>();
        for (JsonNode value : details.path("domains")) {
            String field = "resource.managed.domains[" + domains.size() + "]";
            String given = JsonNodes.text(value);
            if (given.startsWith("*")) {
                throw invalid(field, given, "Wildcard domains not supported.");
            }
            String domain = normalized(given);
            if (!domain.matches(LABEL + "(?:\\." + LABEL + ")+") || domain.matches("[0-9.]+")) {
                throw invalid(field, given, "Invalid domain name specified.");
            }
            if (!domains.add(domain)) {
                throw invalid(field, given, "Duplicate domain name specified (unicode-normalized): '" + domain + "'.");
            }
        }
        ObjectNode result = r.putObject("managed");
        ArrayNode list = result.putArray("domains");
        result.put("status", "PROVISIONING");
        ObjectNode status = result.putObject("domainStatus");
        for (String domain : domains) {
            list.add(domain);
            status.put(domain, "PROVISIONING");
        }
    }

    private static String normalized(String domain) {
        try {
            String ascii = IDN.toASCII(domain).toLowerCase();
            return ascii.endsWith(".") ? ascii.substring(0, ascii.length() - 1) : ascii;
        } catch (IllegalArgumentException e) {
            return "";
        }
    }

    /** The first certificate of a PEM chain, which is the one the load balancer serves. */
    private static X509Certificate certificate(String pem) {
        try {
            Collection<X509Certificate> chain = new ArrayList<>();
            CertificateFactory factory = CertificateFactory.getInstance("X.509");
            for (PemObject block : blocks(pem)) {
                chain.add((X509Certificate) factory.generateCertificate(new ByteArrayInputStream(block.getContent())));
            }
            if (!chain.isEmpty()) {
                return chain.iterator().next();
            }
        } catch (CertificateException | IOException | RuntimeException e) {
            // Falls through to the one answer Compute Engine has for text that is not a certificate.
        }
        throw GcpException.invalidArgument("The SSL certificate could not be parsed.")
                .withReason("sslCertificateCouldNotParseCert");
    }

    /** An unencrypted PKCS #8, PKCS #1 (RSA) or SEC 1 (EC) key. */
    private static PrivateKey privateKey(String pem) {
        try (PEMParser parser = new PEMParser(new StringReader(pem))) {
            for (Object block = parser.readObject(); block != null; block = parser.readObject()) {
                if (block instanceof PEMKeyPair pair) {
                    return jdkKey(pair.getPrivateKeyInfo());
                }
                if (block instanceof PrivateKeyInfo key) {
                    return jdkKey(key);
                }
            }
        } catch (GeneralSecurityException | IOException | RuntimeException e) {
            // Falls through to the one answer Compute Engine has for text that is not a key.
        }
        throw GcpException.invalidArgument("The SSL key could not be parsed.")
                .withReason("sslCertificateCouldNotParseKey");
    }

    /** Reads the key as the JDK does, which names its algorithm like the certificate's public key. */
    private static PrivateKey jdkKey(PrivateKeyInfo key) throws GeneralSecurityException, IOException {
        boolean rsa = key.getPrivateKeyAlgorithm().getAlgorithm().equals(PKCSObjectIdentifiers.rsaEncryption);
        return KeyFactory.getInstance(rsa ? "RSA" : "EC").generatePrivate(new PKCS8EncodedKeySpec(key.getEncoded()));
    }

    private static List<PemObject> blocks(String pem) throws IOException {
        List<PemObject> blocks = new ArrayList<>();
        try (PemReader reader = new PemReader(new StringReader(pem))) {
            for (PemObject block = reader.readPemObject(); block != null; block = reader.readPemObject()) {
                blocks.add(block);
            }
        }
        return blocks;
    }

    private static void requireSupported(PublicKey key) {
        switch (key) {
            case RSAPublicKey rsa -> {
                if (!Set.of(2048, 3072, 4096).contains(rsa.getModulus().bitLength())) {
                    throw unsupported("The SSL key size is unsupported." + SUPPORTED,
                            "sslCertificateUnsupportedKeySize");
                }
            }
            case ECPublicKey ec -> {
                if (!Set.of(256, 384).contains(ec.getParams().getOrder().bitLength())) {
                    throw unsupported("The ECDSA curve is not supported.", "sslCertificateUnsupportedCurve");
                }
            }
            default -> throw unsupported("The SSL certificate uses an unsupported algorithm." + SUPPORTED,
                    "sslCertificateUnsupportedAlgorithm");
        }
    }

    private static GcpException unsupported(String message, String reason) {
        return GcpException.invalidArgument(message).withReason(reason);
    }

    private static boolean matches(PublicKey certified, PrivateKey key) {
        if (!certified.getAlgorithm().equals(key.getAlgorithm())) {
            return false;
        }
        try {
            byte[] data = "floci-gcp".getBytes(StandardCharsets.UTF_8);
            boolean ec = key.getAlgorithm().equals("EC");
            Signature signature = Signature.getInstance(ec ? "SHA256withECDSA" : "SHA256withRSA");
            signature.initSign(key);
            signature.update(data);
            byte[] signed = signature.sign();
            signature.initVerify(certified);
            signature.update(data);
            return signature.verify(signed);
        } catch (GeneralSecurityException e) {
            return false;
        }
    }

    private static List<String> dnsNames(X509Certificate certificate) {
        List<String> names = new ArrayList<>();
        try {
            Collection<List<?>> all = certificate.getSubjectAlternativeNames();
            if (all != null) {
                for (List<?> name : all) {
                    if (name.getFirst().equals(DNS_NAME)) {
                        names.add((String) name.get(1));
                    }
                }
            }
        } catch (CertificateException e) {
            return List.of();
        }
        return names;
    }
}
