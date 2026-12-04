package io.floci.gcp.services.clouddns;

import io.floci.gcp.services.clouddns.model.RecordSet;

import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * How Cloud DNS rewrites a record set it is sent, and what it requires before storing one. Each
 * rule here was observed on the live v1 API; record types it says nothing about are stored as sent.
 */
final class RecordSetRules {

    /** The record types Cloud DNS documents as supported. */
    static final Set<String> SUPPORTED_TYPES = Set.of(
            "A", "AAAA", "ALIAS", "CAA", "CNAME", "DNSKEY", "DS", "HTTPS", "IPSECKEY", "MX", "NAPTR", "NS",
            "PTR", "SOA", "SPF", "SRV", "SSHFP", "SVCB", "TLSA", "TXT");

    private static final Set<String> SINGLE_VALUED_TYPES = Set.of("CNAME", "SOA", "ALIAS");

    /** Types whose value ends in a host name, which Cloud DNS wants fully qualified. */
    private static final Set<String> TARGET_TYPES = Set.of("CNAME", "MX", "NS", "PTR", "SRV");

    private static final Pattern IPV4 = Pattern.compile(
            "((25[0-5]|2[0-4][0-9]|1[0-9]{2}|[1-9]?[0-9])\\.){3}(25[0-5]|2[0-4][0-9]|1[0-9]{2}|[1-9]?[0-9])");

    /** Only an address literal reaches {@link InetAddress}, so nothing is ever resolved. */
    private static final Pattern IPV6_LITERAL = Pattern.compile("[0-9A-Fa-f:.]*:[0-9A-Fa-f:.]*");

    /** The longest textual IPv6 address, one with an embedded IPv4 tail. */
    private static final int MAX_IPV6_LITERAL_LENGTH = 45;

    private static final Pattern DNS_NAME = Pattern.compile("([A-Za-z0-9_*]([-A-Za-z0-9_]{0,61}[A-Za-z0-9_])?\\.)+");

    private static final int MAX_DNS_NAME_LENGTH = 254;

    private static final Pattern WHITESPACE = Pattern.compile("\\s+");

    private RecordSetRules() {}

    /**
     * The form Cloud DNS stores and returns: the name in lower case, an unquoted TXT value as
     * one quoted string per word, an AAAA address in its shortest form, a CNAME target in lower
     * case. A value that cannot be rewritten is kept as sent.
     */
    static RecordSet normalize(RecordSet set) {
        List<String> rrdatas = new ArrayList<>();
        for (String rrdata : set.rrdatas()) {
            rrdatas.add(switch (set.type()) {
                case "TXT" -> quoted(rrdata);
                case "AAAA" -> isIpv6(rrdata) ? compressed(rrdata) : rrdata;
                case "CNAME" -> rrdata.toLowerCase(Locale.ROOT);
                default -> rrdata;
            });
        }
        return new RecordSet(set.name().toLowerCase(Locale.ROOT), set.type(), set.ttl(), List.copyOf(rrdatas),
                set.routingPolicy());
    }

    static void validate(RecordSet set, String field, String zoneDnsName) {
        if (!isDnsName(set.name()) || !inZone(set.name(), zoneDnsName)) {
            throw CloudDnsErrors.invalid(field + ".name", set.name());
        }
        if (!SUPPORTED_TYPES.contains(set.type())) {
            throw CloudDnsErrors.invalid(field + ".type", set.type());
        }
        if (set.ttl() < 0) {
            throw CloudDnsErrors.invalid(field + ".ttl", set.ttl());
        }
        if (set.routingPolicy() != null) {
            if (!set.rrdatas().isEmpty()) {
                throw CloudDnsErrors.invalid(field + ".rrdata", set.rrdatas());
            }
            return;
        }
        if (set.rrdatas().isEmpty()) {
            throw CloudDnsErrors.invalid(field + ".rrdata", "<empty>");
        }
        if (SINGLE_VALUED_TYPES.contains(set.type()) && set.rrdatas().size() > 1) {
            throw CloudDnsErrors.invalid(field + ".rrdata[1]", set.rrdatas().get(1));
        }
        for (int i = 0; i < set.rrdatas().size(); i++) {
            String rrdata = set.rrdatas().get(i);
            boolean valid = switch (set.type()) {
                case "A" -> IPV4.matcher(rrdata).matches();
                case "AAAA" -> isIpv6(rrdata);
                default -> !rrdata.isBlank() && (!TARGET_TYPES.contains(set.type()) || rrdata.endsWith("."));
            };
            if (!valid) {
                throw CloudDnsErrors.invalid(field + ".rrdata[" + i + "]", rrdata);
            }
        }
    }

    static boolean isDnsName(String name) {
        return name.length() <= MAX_DNS_NAME_LENGTH && DNS_NAME.matcher(name).matches();
    }

    private static boolean inZone(String name, String zoneDnsName) {
        String lower = name.toLowerCase(Locale.ROOT);
        String zone = zoneDnsName.toLowerCase(Locale.ROOT);
        return lower.equals(zone) || lower.endsWith("." + zone);
    }

    private static String quoted(String rrdata) {
        String trimmed = rrdata.strip();
        if (trimmed.isEmpty() || trimmed.startsWith("\"")) {
            return rrdata;
        }
        List<String> words = new ArrayList<>();
        for (String word : WHITESPACE.split(trimmed)) {
            words.add('"' + word + '"');
        }
        return String.join(" ", words);
    }

    private static boolean isIpv6(String rrdata) {
        return rrdata.length() <= MAX_IPV6_LITERAL_LENGTH && IPV6_LITERAL.matcher(rrdata).matches()
                && parse(rrdata) instanceof Inet6Address;
    }

    private static InetAddress parse(String literal) {
        try {
            return InetAddress.getByName(literal);
        } catch (UnknownHostException expected) {
            // Not an address literal, which is the answer the caller asked for.
            return null;
        }
    }

    /** RFC 5952: lower-case groups without leading zeros, the longest run of zero groups as {@code ::}. */
    private static String compressed(String literal) {
        byte[] bytes = parse(literal).getAddress();
        int[] groups = new int[8];
        for (int i = 0; i < 8; i++) {
            groups[i] = (bytes[2 * i] & 0xff) << 8 | bytes[2 * i + 1] & 0xff;
        }
        int bestStart = -1;
        int bestLength = 1;
        for (int start = 0; start < 8; start++) {
            int end = start;
            while (end < 8 && groups[end] == 0) {
                end++;
            }
            if (end - start > bestLength) {
                bestStart = start;
                bestLength = end - start;
            }
            start = Math.max(start, end - 1);
        }
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < 8; i++) {
            if (i == bestStart) {
                text.append("::");
                i += bestLength - 1;
                continue;
            }
            if (!text.isEmpty() && text.charAt(text.length() - 1) != ':') {
                text.append(':');
            }
            text.append(Integer.toHexString(groups[i]));
        }
        return text.toString();
    }
}
