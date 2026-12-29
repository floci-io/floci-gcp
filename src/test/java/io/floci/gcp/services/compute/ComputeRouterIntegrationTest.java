package io.floci.gcp.services.compute;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.json.JsonPath;
import io.restassured.response.Response;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Cloud Routers and Cloud NAT, checked against answers recorded from Compute Engine unless a test says otherwise. */
@QuarkusTest
class ComputeRouterIntegrationTest extends ComputeTestSupport {
    private static final String REGION = "/regions/us-central1";
    private static final String ALL = "ALL_SUBNETWORKS_ALL_IP_RANGES";

    private String network() throws Exception {
        String root = root();
        done(root, post(root + "/global/networks", Map.of("name", "net", "autoCreateSubnetworks", false)));
        return root;
    }

    private void subnet(String root, String name, String region, String network, String range) throws Exception {
        done(root, post(root + "/regions/" + region + "/subnetworks", Map.of("name", name, "network", "global/networks/" + network,
                "ipCidrRange", range)));
    }

    private Response router(String root, String name, Map<String, Object> fields) {
        Map<String, Object> body = new HashMap<>(Map.of("name", name, "network", "global/networks/net"));
        body.putAll(fields);
        return post(root + REGION + "/routers", body);
    }

    private JsonPath get(String path) {
        return given().get(path).then().statusCode(200).extract().jsonPath();
    }

    private Response patch(String root, String router, Map<String, Object> body) {
        return given().contentType("application/json").body(body).patch(root + REGION + "/routers/" + router);
    }

    private static Map<String, Object> nat(Object... fields) {
        Map<String, Object> nat = new HashMap<>(Map.of("name", "nat", "natIpAllocateOption", "AUTO_ONLY", "sourceSubnetworkIpRangesToNat", ALL));
        for (int i = 0; i < fields.length; i += 2) {
            nat.put((String) fields[i], fields[i + 1]);
        }
        nat.values().removeIf("-"::equals);
        return nat;
    }

    private static Map<String, Object> listed(String name, Object... subnets) {
        return nat("name", name, "sourceSubnetworkIpRangesToNat", "LIST_OF_SUBNETWORKS", "subnetworks", Arrays.asList(subnets));
    }

    private static Map<String, Object> ranges(String subnet, String... options) {
        return Map.of("name", "regions/us-central1/subnetworks/" + subnet, "sourceIpRangesToNat", List.of(options));
    }

    private static void rejected(Response response, int status, String reason, String message) {
        response.then().statusCode(status).body("error.errors[0].reason", equalTo(reason)).body("error.message", equalTo(message));
    }

    private static void invalid(Response response, String field, String value, String problem) {
        rejected(response, 400, "invalid", "Invalid value for field '" + field + "': '" + value + "'. " + problem);
    }

    private static String project(String root) {
        return root.substring(root.indexOf("projects/"));
    }

    @Test
    void routerDefaultsPatchPutAndDelete() throws Exception {
        String root = network();
        String path = root + REGION + "/routers/r";
        done(root, router(root, "r", Map.of("description", "d")));
        JsonPath plain = get(path);
        assertEquals("compute#router", plain.getString("kind"));
        assertFalse(plain.getBoolean("encryptedInterconnectRouter"));
        assertNull(plain.get("bgp"));
        assertNull(plain.get("nats"));
        assertTrue(plain.getString("network").endsWith("/global/networks/net"));
        assertTrue(plain.getString("region").endsWith(REGION));

        done(root, patch(root, "r", Map.of("bgp", Map.of("asn", 64514))));
        assertEquals(Map.of("asn", 64514, "advertiseMode", "DEFAULT", "keepaliveInterval", 20), get(path).getMap("bgp"));
        done(root, patch(root, "r", Map.of("bgp", Map.of("keepaliveInterval", 40))));
        assertEquals(Map.of("asn", 64514, "advertiseMode", "DEFAULT", "keepaliveInterval", 40), get(path).getMap("bgp"));
        done(root, patch(root, "r", Map.of("nats", List.of(nat()))));

        invalid(patch(root, "r", Map.of("network", "global/networks/other")), "resource.network",
                project(root) + "/global/networks/other", "Router network cannot be changed once created.");
        invalid(patch(root, "r", Map.of("name", "other")), "resource", "{  \"name\": \"other\"}",
                "The resource name in the request needs to match the existing resource name.");
        rejected(given().contentType("application/json").body(Map.of("description", "x")).put(path), 400, "required",
                "Required field 'resource.network' not specified");

        Response update = given().contentType("application/json").body(Map.of("name", "r", "network", "global/networks/net",
                "bgp", Map.of("asn", 64515))).put(path);
        done(root, update);
        assertEquals("update", update.jsonPath().getString("operationType"));
        JsonPath replaced = get(path);
        assertEquals(Map.of("asn", 64515, "advertiseMode", "DEFAULT", "keepaliveInterval", 20), replaced.getMap("bgp"));
        assertEquals("d", replaced.getString("description"));
        assertNull(replaced.get("nats"));

        assertEquals(List.of("r"), get(root + "/aggregated/routers").getList("items.'regions/us-central1'.routers.name"));
        given().delete(root + "/global/networks/net").then().statusCode(400);
        done(root, given().delete(path));
        given().get(path).then().statusCode(404);
        done(root, given().delete(root + "/global/networks/net"));
    }

    @Test
    void bgpSettingsAreChecked() throws Exception {
        String root = network();
        rejected(post(root + REGION + "/routers", Map.of("name", "x")), 400, "required", "Required field 'resource.network' not specified");
        rejected(router(root, "x", Map.of("network", "global/networks/none")), 404, "notFound",
                "The resource '" + project(root) + "/global/networks/none' was not found");
        for (long asn : List.of(100L, 64511L, 65535L, 4199999999L, 4294967295L)) {
            invalid(router(root, "x", Map.of("bgp", Map.of("asn", asn))), "resource.bgp.asn", Long.toString(asn),
                    "Local ASN must be either in the RFC6996 private ASN ranges: [64512..65534], [4200000000..4294967294]; or be the value of [16550].");
        }
        invalid(router(root, "x", Map.of("bgp", Map.of("asn", 64514, "keepaliveInterval", 5))), "resource.bgp.keepaliveInterval", "5",
                "Must be greater than or equal to 20");
        invalid(router(root, "x", Map.of("bgp", Map.of("asn", 64514, "keepaliveInterval", 61))), "resource.bgp.keepaliveInterval", "61",
                "Must be less than or equal to 60");
        invalid(router(root, "x", Map.of("bgp", Map.of("asn", 64514, "advertiseMode", "CUSTOM", "advertisedIpRanges",
                List.of(Map.of("range", "nope"))))), "resource.bgp.advertisedIpRanges[0].range", "nope", "Must be a CIDR address range.");
        String defaultMode = "Router cannot have a custom advertisement configuration in default mode.";
        invalid(router(root, "x", Map.of("bgp", Map.of("asn", 64514, "advertisedGroups", List.of("ALL_SUBNETS")))),
                "resource.bgp.advertiseMode", "DEFAULT", defaultMode);

        done(root, router(root, "c", Map.of("bgp", Map.of("asn", 4200000000L, "advertiseMode", "CUSTOM", "advertisedGroups",
                List.of("ALL_SUBNETS"), "advertisedIpRanges", List.of(Map.of("range", "10.50.0.0/16", "description", "r"), Map.of("range", "10.51.0.1"))))));
        invalid(patch(root, "c", Map.of("bgp", Map.of("advertiseMode", "DEFAULT"))), "resource.bgp.advertiseMode", "DEFAULT", defaultMode);
        JsonPath custom = get(root + REGION + "/routers/c");
        assertEquals(4200000000L, custom.getLong("bgp.asn"));
        assertEquals(List.of("10.50.0.0/16", "10.51.0.1"), custom.getList("bgp.advertisedIpRanges.range"));
        done(root, patch(root, "c", Map.of("bgp", Map.of("advertisedGroups", List.of(), "advertisedIpRanges", List.of()))));
        custom = get(root + REGION + "/routers/c");
        assertEquals("CUSTOM", custom.getString("bgp.advertiseMode"));
        assertNull(custom.get("bgp.advertisedGroups"));
        assertNull(custom.get("bgp.advertisedIpRanges"));
        done(root, router(root, "dedicated", Map.of("bgp", Map.of("asn", 16550))));
    }

    /** Not recorded: the emulator says what it does not serve instead of storing it. */
    @Test
    void unsupportedRouterFeaturesFailExplicitly() throws Exception {
        String root = network();
        for (Map<String, Object> fields : List.<Map<String, Object>>of(
                Map.of("interfaces", List.of(Map.of("name", "i"))), Map.of("bgpPeers", List.of(Map.of("name", "p"))),
                Map.of("md5AuthenticationKeys", List.of(Map.of("name", "k", "key", "v"))),
                Map.of("nats", List.of(nat("type", "PRIVATE", "natIpAllocateOption", "-"))),
                Map.of("nats", List.of(nat("sourceSubnetworkIpRangesToNat64", "ALL_IPV6_SUBNETWORKS"))))) {
            router(root, "x", fields).then().statusCode(501);
        }
        done(root, router(root, "r", Map.of("interfaces", List.of(), "bgpPeers", List.of())));
        post(root + REGION + "/routers/r/preview", Map.of()).then().statusCode(501);
        given().get(root + REGION + "/routers/r/listBgpRoutes").then().statusCode(501);
    }

    @Test
    void natDefaultsAndSettings() throws Exception {
        String root = network();
        String path = root + REGION + "/routers/r";
        done(root, router(root, "r", Map.of("nats", List.of(nat()))));
        Map<String, Object> defaults = new HashMap<>(nat("type", "PUBLIC", "autoNetworkTier", "PREMIUM", "endpointTypes",
                List.of("ENDPOINT_TYPE_VM"), "effectiveTcpTimeWaitTimeoutSec", 30, "enableEndpointIndependentMapping", false));
        assertEquals(defaults, get(path).getMap("nats[0]"));

        Object[] settings = {"minPortsPerVm", 128, "udpIdleTimeoutSec", 40, "icmpIdleTimeoutSec", 41, "tcpEstablishedIdleTimeoutSec", 1300,
                "tcpTransitoryIdleTimeoutSec", 42, "tcpTimeWaitTimeoutSec", 43, "logConfig", Map.of("enable", true, "filter", "ERRORS_ONLY")};
        done(root, patch(root, "r", Map.of("nats", List.of(nat(settings)))));
        Map<String, Object> full = new HashMap<>(defaults);
        full.putAll(nat(settings));
        full.put("effectiveTcpTimeWaitTimeoutSec", 43);
        assertEquals(full, get(path).getMap("nats[0]"));

        done(root, patch(root, "r", Map.of("nats", List.of(nat("logConfig", Map.of("enable", true, "filter", "BOGUS"))))));
        assertEquals("ALL", get(path).getString("nats[0].logConfig.filter"));
        done(root, patch(root, "r", Map.of("nats", List.of(nat("enableDynamicPortAllocation", true, "minPortsPerVm", 32, "maxPortsPerVm", 4096)))));
        assertEquals(4096, get(path).getInt("nats[0].maxPortsPerVm"));
        done(root, patch(root, "r", Map.of("description", "x")));
        assertEquals(1, get(path).getList("nats").size());
        done(root, patch(root, "r", Map.of("nats", List.of())));
        assertNull(get(path).get("nats"));
        done(root, patch(root, "r", Map.of("nats", List.of(nat()))));
        given().contentType("application/json").body("{\"nats\": null}").patch(path).then().statusCode(200);
        assertNull(get(path).get("nats"));
    }

    @Test
    void natSettingsAreChecked() throws Exception {
        String root = network();
        done(root, router(root, "r", Map.of("nats", List.of(nat()))));
        String field = "resource.nats[0].";
        String power = "When Dynamic Port Allocation is enabled, if maxPortsPerVm is set, maxPortsPerVm must be power of two greater than "
                + "minPortsPerVm if minPortsPerVm is set, or a power of two greater than 32 if minPortsPerVm is not set";
        Object[][] cases = {
                {nat("minPortsPerVm", 1), "minPortsPerVm", "1", "Must be greater than or equal to 2"},
                {nat("udpIdleTimeoutSec", 0), "udpIdleTimeoutSec", "0", "Must be greater than or equal to 1"},
                {nat("tcpTimeWaitTimeoutSec", -1), "tcpTimeWaitTimeoutSec", "-1", "Must be greater than or equal to 1"},
                {nat("enableDynamicPortAllocation", true, "minPortsPerVm", 32, "maxPortsPerVm", 100), "maxPortsPerVm", "100", power},
                {nat("enableDynamicPortAllocation", true, "minPortsPerVm", 64, "maxPortsPerVm", 64), "maxPortsPerVm", "64", power},
                {nat("enableDynamicPortAllocation", true, "maxPortsPerVm", 32), "maxPortsPerVm", "32", power},
                {nat("enableDynamicPortAllocation", true, "enableEndpointIndependentMapping", true), "enableDynamicPortAllocation", "true",
                        "Dynamic Port Allocation cannot be enabled when using endpoint independent mapping."},
                {nat("name", "Bad_Name"), "name", "Bad_Name", "Must be a match of regex '(?:[a-z](?:[-a-z0-9]{0,61}[a-z0-9])?)'"},
                {nat("type", "PRIVATE"), "type", "PRIVATE", "Changing type of NAT is forbidden."},
                {listed("nat"), "subnetworks", "", "Must provide some subnetworks if Nat is configured with option LIST_OF_SUBNETWORKS."},
                {nat("subnetworks", List.of(ranges("a", "ALL_IP_RANGES"))), "subnetworks", "",
                        "No subnetworks should be provided if Nat is not configured with option LIST_OF_SUBNETWORKS."},
                {nat("natIps", List.of("regions/us-central1/addresses/a")), "natIps", "",
                        "No Nat IPs should be provided if Nat is configured with option AUTO_ONLY."},
                {nat("natIpAllocateOption", "MANUAL_ONLY"), "natIps", "", "Must provide some Nat IPs if Nat is configured with option MANUAL_ONLY."}};
        for (Object[] test : cases) {
            invalid(patch(root, "r", Map.of("nats", List.of(test[0]))), field + test[1], (String) test[2], (String) test[3]);
        }
        rejected(patch(root, "r", Map.of("nats", List.of(nat("name", "-")))), 400, "required", "Required field 'resource.nats[0].name' not specified");
        rejected(patch(root, "r", Map.of("nats", List.of(nat("natIpAllocateOption", "-")))), 400, "required",
                "Required field 'resource.nats[0].natIpAllocateOption' not specified");
        String noSource = patch(root, "r", Map.of("nats", List.of(nat("sourceSubnetworkIpRangesToNat", "-"))))
                .then().statusCode(400).extract().jsonPath().getString("error.message");
        assertTrue(noSource.endsWith("You must provide at least one of the subnetworksIpRangeToNat or subnetworksIpRangeToNat64"), noSource);
        failsLater(root, patch(root, "r", Map.of("nats", List.of(nat("minPortsPerVm", 70000)))), "patch", 400, "INVALID_USAGE",
                "Min ports per VM cannot be more than 56K: 70000 ports requested.");
        assertEquals(List.of("nat"), get(root + REGION + "/routers/r").getList("nats.name"));
        assertNull(get(root + REGION + "/routers/r").get("nats[0].minPortsPerVm"));
    }

    @Test
    void natSubnetListsMustExistAndNotOverlap() throws Exception {
        String root = network();
        done(root, post(root + "/global/networks", Map.of("name", "other", "autoCreateSubnetworks", false)));
        done(root, post(root + REGION + "/subnetworks", Map.of("name", "a", "network", "global/networks/net", "ipCidrRange", "10.30.0.0/24",
                "secondaryIpRanges", List.of(Map.of("rangeName", "pods", "ipCidrRange", "10.31.0.0/24"),
                        Map.of("rangeName", "services", "ipCidrRange", "10.33.0.0/24")))));
        subnet(root, "b", "us-central1", "net", "10.32.0.0/24");
        subnet(root, "east", "us-east1", "net", "10.34.0.0/24");
        subnet(root, "foreign", "us-central1", "other", "10.40.0.0/24");
        done(root, router(root, "r", Map.of()));
        String path = root + REGION + "/routers/r";
        String first = "resource.nats[0].subnetworks[0]";

        done(root, patch(root, "r", Map.of("nats", List.of(listed("nat", Map.of("name", "regions/us-central1/subnetworks/a"))))));
        assertEquals(List.of("ALL_IP_RANGES"), get(path).getList("nats[0].subnetworks[0].sourceIpRangesToNat"));
        assertTrue(get(path).getString("nats[0].subnetworks[0].name").startsWith("https://www.googleapis.com/compute/v1/projects/"));
        rejected(patch(root, "r", Map.of("nats", List.of(listed("nat", ranges("none", "ALL_IP_RANGES"))))), 404, "notFound",
                "The resource '" + project(root) + REGION + "/subnetworks/none' was not found");
        for (Map.Entry<String, String> test : Map.of("regions/us-east1/subnetworks/east",
                "Can not configure Subnetwork for Nat service that does not belong to the same region.",
                "regions/us-central1/subnetworks/foreign", "Specified subnetwork does not belong to the network of the Router.").entrySet()) {
            String message = patch(root, "r", Map.of("nats", List.of(listed("nat", Map.of("name", test.getKey())))))
                    .then().statusCode(400).extract().jsonPath().getString("error.message");
            assertTrue(message.startsWith("Invalid value for field '" + first + "'") && message.endsWith(test.getValue()), message);
        }
        invalid(patch(root, "r", Map.of("nats", List.of(listed("nat", ranges("a", "LIST_OF_SECONDARY_IP_RANGES"))))),
                first + ".secondaryIpRangeNames", "", "Secondary IP ranges must be provided if the subnetwork is configured with LIST_OF_SECONDARY_IP_RANGES.");
        failsLater(root, patch(root, "r", Map.of("nats", List.of(listed("nat", secondary("none"))))), "patch", 400, "INVALID_USAGE",
                "Secondary range none not found.");

        invalid(patch(root, "r", Map.of("nats", List.of(listed("nat", ranges("a", "PRIMARY_IP_RANGE"), ranges("a", "PRIMARY_IP_RANGE"))))),
                "resource.nats[0].subnetworks[1].sourceIpRangesToNat[0]", "PRIMARY_IP_RANGE",
                "Can not specify PRIMARY_IP_RANGE for the Subnetwork since it is already configured for Nat with the option PRIMARY_IP_RANGE.");
        String overlap = "The subnetwork is already configured with ALL_IP_RANGES for Nat which conflicts with the specified IpRangeToNatOption options in this Nat.";
        invalid(patch(root, "r", Map.of("nats", List.of(listed("nat", ranges("a", "ALL_IP_RANGES")), listed("nat2", ranges("a", "PRIMARY_IP_RANGE"))))),
                "resource.nats[1].subnetworks[0].sourceIpRangesToNat", "", overlap);
        invalid(patch(root, "r", Map.of("nats", List.of(listed("nat", secondary("pods")), listed("nat2", secondary("pods"))))),
                "resource.nats[1].subnetworks[0].secondaryIpRangeNames[0]", "pods", "A secondary IP range can only be configured once for Nat. "
                        + "The secondary IP range of the subnetwork is already configured for Nat and thus can not be specified here.");
        invalid(patch(root, "r", Map.of("nats", List.of(listed("nat", ranges("a", "ALL_IP_RANGES")), listed("nat", ranges("b", "ALL_IP_RANGES"))))),
                "resource.nats[1].name", "nat", "Duplicate Nat name: nat.");
        invalid(patch(root, "r", Map.of("nats", List.of(nat(), nat("name", "nat2")))), "resource.nats[1].sourceSubnetworkIpRangesToNat", ALL,
                "Can not create new Nats since a Nat with option " + ALL + " exists.");
        done(root, patch(root, "r", Map.of("nats", List.of(listed("nat", ranges("a", "PRIMARY_IP_RANGE")), listed("nat2", secondary("pods")),
                listed("nat3", secondary("services"), ranges("b", "ALL_IP_RANGES"))))));

        // The same rules hold between routers of one network and region.
        invalid(router(root, "second", Map.of("nats", List.of(listed("nat", ranges("b", "PRIMARY_IP_RANGE"))))),
                first + ".sourceIpRangesToNat", "", overlap);
        invalid(router(root, "second", Map.of("nats", List.of(nat()))), "resource.nats[0].sourceSubnetworkIpRangesToNat", ALL,
                "Can not create the Nat with option " + ALL + " since it conflicts with  existing Nats.");
        done(root, router(root, "elsewhere", Map.of("network", "global/networks/other", "nats", List.of(nat()))));
        done(root, post(root + "/regions/us-east1/routers", Map.of("name", "east", "network", "global/networks/net", "nats", List.of(nat()))));

        given().delete(root + REGION + "/subnetworks/b").then().statusCode(400);
        done(root, given().delete(path));
        done(root, given().delete(root + REGION + "/subnetworks/b"));
    }

    private static Map<String, Object> secondary(String range) {
        return Map.of("name", "regions/us-central1/subnetworks/a", "sourceIpRangesToNat", List.of("LIST_OF_SECONDARY_IP_RANGES"),
                "secondaryIpRangeNames", List.of(range));
    }

    @Test
    void aSecondaryRangeAGatewayListsStaysOnItsSubnet() throws Exception {
        String root = network();
        String subnet = root + REGION + "/subnetworks/a";
        done(root, withRanges(root, "a", 30, "pods", "services"));
        subnet(root, "twin", "us-central1", "net", "10.77.0.0/24");
        List<Map<String, Object>> both = get(subnet).getList("secondaryIpRanges");
        List<Map<String, Object>> pods = both.subList(0, 1);
        done(root, router(root, "r", Map.of("nats", List.of(listed("nat", ranges("twin", "ALL_IP_RANGES")), listed("nat2", secondary("pods"))))));

        done(root, secondaries(subnet, pods));
        assertEquals(pods, get(subnet).getList("secondaryIpRanges"));
        failsLater(root, secondaries(subnet, List.of()), "compute.subnetworks.patch", 400, "RESOURCE_IN_USE_BY_ANOTHER_RESOURCE",
                "The subnetwork resource '" + project(root) + REGION + "/subnetworks/a' is already being used by '" + project(root) + REGION
                        + "/nats/r-Nat'");
        assertEquals(pods, get(subnet).getList("secondaryIpRanges"));

        done(root, given().delete(root + REGION + "/routers/r"));
        done(root, secondaries(subnet, List.of()));
        assertNull(get(subnet).get("secondaryIpRanges"));
    }

    @Test
    void aRangeWithTheSameNameOnAnotherSubnetCanGo() throws Exception {
        String root = network();
        done(root, withRanges(root, "a", 30, "pods"));
        done(root, router(root, "r", Map.of("nats", List.of(listed("nat", secondary("pods"))))));
        done(root, withRanges(root, "twin", 40, "pods"));
        String twin = root + REGION + "/subnetworks/twin";
        done(root, secondaries(twin, List.of()));
        assertNull(get(twin).get("secondaryIpRanges"));
    }

    private Response withRanges(String root, String name, int block, String... ranges) {
        List<Map<String, Object>> secondary = new ArrayList<>();
        for (String range : ranges) {
            secondary.add(Map.of("rangeName", range, "ipCidrRange", "10." + (block + secondary.size() + 1) + ".0.0/24"));
        }
        return post(root + REGION + "/subnetworks", Map.of("name", name, "network", "global/networks/net",
                "ipCidrRange", "10." + block + ".0.0/24", "secondaryIpRanges", secondary));
    }

    private Response secondaries(String subnet, List<Map<String, Object>> ranges) {
        return given().contentType("application/json")
                .body(Map.of("fingerprint", get(subnet).getString("fingerprint"), "secondaryIpRanges", ranges)).patch(subnet);
    }

    @Test
    void manualNatIpsAreHeldDrainedAndReleased() throws Exception {
        String root = network();
        for (String name : List.of("ip1", "ip2")) {
            done(root, post(root + REGION + "/addresses", Map.of("name", name)));
        }
        done(root, post(root + "/regions/us-east1/addresses", Map.of("name", "far")));
        done(root, router(root, "r", Map.of()));
        String path = root + REGION + "/routers/r";
        String prefix = project(root) + REGION + "/addresses/";
        String field = "resource.nats[0].";

        rejected(manual(root, List.of("none"), List.of()), 404, "notFound", "The resource '" + prefix + "none' was not found");
        invalid(patch(root, "r", Map.of("nats", List.of(nat("natIpAllocateOption", "MANUAL_ONLY", "natIps", List.of("nope"))))),
                field + "natIps[0]", "nope", "The URL is malformed.");
        invalid(patch(root, "r", Map.of("nats", List.of(nat("natIpAllocateOption", "MANUAL_ONLY", "natIps", List.of("regions/us-east1/addresses/far"))))),
                field + "natIps[0]", project(root) + "/regions/us-east1/addresses/far", "Can not use Nat IPs that do not belong to the same region.");
        invalid(manual(root, List.of("ip1", "ip1"), List.of()), field + "natIps[1]", prefix + "ip1", "Specified Nat IP is already used for Nats.");
        invalid(manual(root, List.of("ip1"), List.of("ip2")), field + "drainNatIps", "",
                "Draining IP " + prefix + "ip2 should be used as NAT IP of this NAT previously.");
        assertEquals("RESERVED", get(root + REGION + "/addresses/ip1").getString("status"));

        // A single value counts as a list of one, and an object as no list.
        invalid(patch(root, "r", Map.of("nats", List.of(nat("natIpAllocateOption", "MANUAL_ONLY", "natIps", Map.of("a", "b"))))),
                field + "natIps", "", "Must provide some Nat IPs if Nat is configured with option MANUAL_ONLY.");
        rejected(patch(root, "r", Map.of("nats", List.of(nat("drainNatIps", "regions/us-central1/addresses/none")))), 404, "notFound",
                "The resource '" + prefix + "none' was not found");
        done(root, patch(root, "r", Map.of("nats", List.of(nat("natIpAllocateOption", "MANUAL_ONLY",
                "natIps", "regions/us-central1/addresses/ip1")))));
        assertEquals(1, get(path).getList("nats[0].natIps").size());
        assertEquals("IN_USE", get(root + REGION + "/addresses/ip1").getString("status"));

        done(root, manual(root, List.of("ip1", "ip2"), List.of()));
        assertNull(get(path).get("nats[0].autoNetworkTier"));
        assertEquals(List.of(get(path).getString("selfLink")), get(root + REGION + "/addresses/ip2").getList("users"));
        assertEquals("IN_USE", get(root + REGION + "/addresses/ip2").getString("status"));
        rejected(given().delete(root + REGION + "/addresses/ip1"), 400, "badRequest", "External address used for NAT cannot be deleted.");
        invalid(manual(root, List.of("ip1", "ip2"), List.of("ip2")), field + "drainNatIps", "", "Draining IP " + prefix + "ip2 is already used.");
        done(root, post(root + "/global/networks", Map.of("name", "other", "autoCreateSubnetworks", false)));
        invalid(router(root, "thief", Map.of("network", "global/networks/other", "nats", List.of(nat("natIpAllocateOption", "MANUAL_ONLY",
                "natIps", List.of("regions/us-central1/addresses/ip1"))))), field + "natIps[0]", prefix + "ip1", "Specified Nat IP is already used for Nats.");

        done(root, manual(root, List.of("ip1"), List.of("ip2")));
        assertEquals("IN_USE", get(root + REGION + "/addresses/ip2").getString("status"));
        String ip1 = get(root + REGION + "/addresses/ip1").getString("address");
        JsonPath status = get(path + "/getRouterStatus");
        assertEquals("compute#routerStatusResponse", status.getString("kind"));
        assertEquals(List.of(ip1), status.getList("result.natStatus[0].userAllocatedNatIps"));
        assertEquals(1, status.getList("result.natStatus[0].drainUserAllocatedNatIps").size());
        done(root, manual(root, List.of("ip1"), List.of()));
        assertEquals("RESERVED", get(root + REGION + "/addresses/ip2").getString("status"));

        Map<String, Object> rule = Map.of("ruleNumber", 100, "match", "destination.ip == '192.0.2.1'",
                "action", Map.of("sourceNatActiveIps", List.of("regions/us-central1/addresses/ip2")));
        done(root, patch(root, "r", Map.of("nats", List.of(nat("natIpAllocateOption", "MANUAL_ONLY",
                "natIps", List.of("regions/us-central1/addresses/ip1"), "rules", List.of(rule))))));
        String ip2 = get(root + REGION + "/addresses/ip2").getString("address");
        assertEquals("IN_USE", get(root + REGION + "/addresses/ip2").getString("status"));
        assertEquals(List.of(ip2), get(path + "/getRouterStatus").getList("result.natStatus[0].ruleStatus[0].activeNatIps"));
        assertEquals(List.of(ip1, ip2), get(path + "/getNatIpInfo").getList("result[0].natIpInfoMappings.natIp"));

        done(root, given().delete(path));
        assertEquals("RESERVED", get(root + REGION + "/addresses/ip1").getString("status"));
        done(root, given().delete(root + REGION + "/addresses/ip1"));
    }

    private Response manual(String root, List<String> active, List<String> drained) {
        return patch(root, "r", Map.of("nats", List.of(nat("natIpAllocateOption", "MANUAL_ONLY",
                "natIps", active.stream().map(name -> "regions/us-central1/addresses/" + name).toList(),
                "drainNatIps", drained.stream().map(name -> "regions/us-central1/addresses/" + name).toList()))));
    }

    @Test
    void routerReadsWithoutVms() throws Exception {
        String root = network();
        done(root, router(root, "r", Map.of()));
        String path = root + REGION + "/routers/r";
        assertEquals(1, get(path + "/getRouterStatus").getMap("result").size());
        rejected(given().get(path + "/getNatIpInfo"), 400, "badRequest", "Nat name not found.");
        rejected(given().get(path + "/getNatMappingInfo"), 400, "badRequest", "No Nat mapping information is available in the given router.");
        done(root, patch(root, "r", Map.of("nats", List.of(nat()))));
        assertEquals(Map.of("name", "nat", "minExtraNatIpsNeeded", 0, "numVmEndpointsWithNatMappings", 0),
                get(path + "/getRouterStatus").getMap("result.natStatus[0]"));
        assertEquals(List.of(Map.of("natName", "nat")), get(path + "/getNatIpInfo?natName=nat").getList("result"));
        given().get(path + "/getNatIpInfo?natName=none").then().statusCode(400);
        assertEquals(Map.of("kind", "compute#vmEndpointNatMappingsList", "nextPageToken", ""), get(path + "/getNatMappingInfo").getMap(""));
    }

    /** The first request after an operation finishes used to change the stored project even when it failed. */
    @Test
    void failedChangeRightAfterAnOperationIsDropped() throws Exception {
        String root = network();
        router(root, "r", Map.of("bgp", Map.of("asn", 64514))).then().statusCode(200);
        Thread.sleep(300);
        patch(root, "r", Map.of("bgp", Map.of("asn", 100))).then().statusCode(400);
        assertEquals(64514, get(root + REGION + "/routers/r").getInt("bgp.asn"));
    }
}
