package io.floci.gcp.services.compute;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.json.JsonPath;
import io.restassured.response.Response;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.*;

/** Expected answers are the ones Compute Engine v1 gave to the same requests, unless a test says otherwise. */
@QuarkusTest
class ComputeNetworkUpdateIntegrationTest extends ComputeTestSupport {
    private static final String REGION = "/regions/us-central1";

    @Test void customNetworkShowsRoutingDefaultsAndNoUnsetFields() throws Exception {
        String root = root();
        network(root, "net", false);
        JsonPath net = get(root + "/global/networks/net");
        assertEquals(Map.of("routingMode", "REGIONAL", "bgpBestPathSelectionMode", "LEGACY"), net.getMap("routingConfig"));
        assertEquals("AFTER_CLASSIC_FIREWALL", net.getString("networkFirewallPolicyEnforcementOrder"));
        assertNull(net.get("mtu"));
        assertNull(net.get("subnetworks"));
    }

    @Test void networkPatchMergesRoutingAndReportsItsOperationType() throws Exception {
        String root = root(), net = root + "/global/networks/net";
        network(root, "net", false);
        Response routing = patch(net, Map.of("routingConfig", Map.of("routingMode", "GLOBAL")));
        assertEquals("compute.networks.patch", routing.jsonPath().getString("operationType"));
        done(root, routing);
        done(root, patch(net, Map.of("routingConfig", Map.of("bgpBestPathSelectionMode", "STANDARD"))));
        assertEquals(Map.of("routingMode", "GLOBAL", "bgpBestPathSelectionMode", "STANDARD", "effectiveBgpAlwaysCompareMed", false,
                "effectiveBgpInterRegionCost", "DEFAULT"), get(net).getMap("routingConfig"));
        done(root, patch(net, Map.of("routingConfig", Map.of("bgpAlwaysCompareMed", true, "bgpInterRegionCost", "ADD_COST_TO_MED"))));
        assertTrue(get(net).getBoolean("routingConfig.effectiveBgpAlwaysCompareMed"));
        assertEquals("ADD_COST_TO_MED", get(net).getString("routingConfig.effectiveBgpInterRegionCost"));
        rejected(patch(net, Map.of("routingConfig", Map.of("bgpBestPathSelectionMode", "LEGACY"))), 400, "badRequest",
                "Field bgp_always_compare_med is not supported for LEGACY BGP Best Path Selection algorithm.");
        Map<String, Object> cleared = new HashMap<>(Map.of("bgpBestPathSelectionMode", "LEGACY"));
        cleared.put("bgpAlwaysCompareMed", null);
        cleared.put("bgpInterRegionCost", null);
        done(root, patch(net, Map.of("routingConfig", cleared)));
        assertEquals(Map.of("routingMode", "GLOBAL", "bgpBestPathSelectionMode", "LEGACY"), get(net).getMap("routingConfig"));
        rejected(patch(net, Map.of("routingConfig", Map.of("routingMode", "BOGUS"))), 400, "required",
                "Required field 'resource.routingConfig.routingMode' not specified");
        done(root, patch(net, Map.of("networkFirewallPolicyEnforcementOrder", "BEFORE_CLASSIC_FIREWALL")));
        assertEquals("BEFORE_CLASSIC_FIREWALL", get(net).getString("networkFirewallPolicyEnforcementOrder"));
    }

    @Test void networkMtuIsPatchedWithinItsRangeWithoutCheckingTheFingerprint() throws Exception {
        String root = root(), net = root + "/global/networks/net";
        network(root, "net", false);
        Response mtu = patch(net, Map.of("mtu", 1500, "fingerprint", "AAAAAAAAAAA="));
        assertEquals("updateNetwork", mtu.jsonPath().getString("operationType"));
        done(root, mtu);
        assertEquals(1500, get(net).getInt("mtu"));
        for (int bad : new int[]{1200, 9000}) {
            String message = "Invalid value for field 'resource.mtu': '" + bad + "'. MTU is out of range (1300 to 8896).";
            rejected(patch(net, Map.of("mtu", bad)), 400, "invalid", message);
            rejected(post(root + "/global/networks", Map.of("name", "other", "autoCreateSubnetworks", false, "mtu", bad)), 400, "invalid", message);
        }
        assertEquals(1500, get(net).getInt("mtu"));
    }

    @Test void networkPatchRejectsFixedFields() throws Exception {
        String root = root(), net = root + "/global/networks/net";
        network(root, "net", false);
        for (Map.Entry<String, Object> fixed : Map.<String, Object>of("description", "changed", "name", "other", "autoCreateSubnetworks", true).entrySet()) {
            rejected(patch(net, Map.of(fixed.getKey(), fixed.getValue())), 400, "invalid", "Invalid value for field 'resource."
                    + fixed.getKey() + "': '" + fixed.getValue() + "'. Updating this field is not supported.");
        }
        patch(net, Map.of("enableUlaInternalIpv6", true)).then().statusCode(501);
        done(root, patch(net, Map.of()));
        patch(root + "/global/networks/missing", Map.of("mtu", 1500)).then().statusCode(404);
    }

    @Test void networkInsertNeedsASubnetMode() {
        rejected(post(root() + "/global/networks", Map.of("name", "legacy")), 400, "badRequest",
                "Creation of legacy mode networks is deprecated. Please create a subnet mode network instead by removing the "
                        + "IPv4Range field and adding the autoCreateSubnetworks field to your network insert request.");
    }

    @Test void autoNetworkCreatesItsPublishedSubnetsAndDeletesThem() throws Exception {
        String root = root();
        network(root, "auto", true);
        JsonPath subnets = get(root + "/aggregated/subnetworks");
        Map<String, Map<String, List<Map<String, Object>>>> scopes = subnets.getMap("items");
        assertEquals(43, scopes.size());
        assertEquals(43, get(root + "/global/networks/auto").getList("subnetworks").size());
        JsonPath subnet = get(root + REGION + "/subnetworks/auto");
        assertEquals("10.128.0.0/20", subnet.getString("ipCidrRange"));
        assertEquals("10.128.0.1", subnet.getString("gatewayAddress"));
        assertEquals("PRIVATE", subnet.getString("purpose"));
        assertFalse(subnet.getBoolean("privateIpGoogleAccess"));
        assertEquals("10.218.0.0/20", get(root + "/regions/africa-south1/subnetworks/auto").getString("ipCidrRange"));
        rejected(given().delete(root + REGION + "/subnetworks/auto"), 400, "invalidResourceUsage",
                "Invalid resource usage: 'Cannot delete auto subnetwork from an auto subnet mode network.'.");
        done(root, given().delete(root + "/global/networks/auto"));
        given().get(root + REGION + "/subnetworks/auto").then().statusCode(404);
        assertTrue(get(root + "/aggregated/subnetworks").getMap("items").isEmpty());
    }

    @Test void autoNetworkKeepsItsBlockAndSwitchesToCustomMode() throws Exception {
        String root = root(), auto = root + REGION + "/subnetworks/auto";
        network(root, "auto", true);
        rejected(subnet(root, "in", "auto", "10.200.0.0/24"), 400, "invalid", "Invalid value for field 'resource.ipCidrRange': "
                + "'10.200.0.0/24'. Extended subnetworks in auto subnet mode networks cannot overlap with 10.128.0.0/9.");
        done(root, subnet(root, "out", "auto", "192.168.50.0/24"));
        given().delete(root + "/global/networks/auto").then().statusCode(400);
        assertEquals("10.128.0.0/20", get(auto).getString("ipCidrRange"), "a refused network deletion keeps the automatic subnets");
        rejected(expand(auto, "10.128.0.0/15"), 400, "invalid", "Invalid value for field 'ipCidrRange': '10.128.0.0/15'. "
                + "Cannot expand IP CIDR range in an auto subnet mode network beyond /16.");
        done(root, expand(auto, "10.128.0.0/16"));
        String out = root + REGION + "/subnetworks/out", near = root + REGION + "/subnetworks/near";
        String reserved = "Extended subnetworks in auto subnet mode networks cannot overlap with 10.128.0.0/9.";
        String secondary = "Invalid value for field 'resource.secondaryIpRanges[0].ipCidrRange': '10.200.0.0/24'. " + reserved;
        rejected(patchFresh(out, Map.of("secondaryIpRanges", List.of(range("x", "10.200.0.0/24")))), 400, "invalid", secondary);
        rejected(post(root + REGION + "/subnetworks", Map.of("name", "in", "network", "global/networks/auto", "ipCidrRange", "192.168.60.0/24",
                "secondaryIpRanges", List.of(range("x", "10.200.0.0/24")))), 400, "invalid", secondary);
        done(root, subnet(root, "near", "auto", "10.127.0.0/24"));
        done(root, expand(near, "10.126.0.0/15"));
        assertEquals("10.126.0.0/15", get(near).getString("ipCidrRange"));
        rejected(expand(near, "10.0.0.0/8"), 400, "invalid", "Invalid value for field 'ipCidrRange': '10.0.0.0/8'. " + reserved);
        Response switched = post(root + "/global/networks/auto/switchToCustomMode", Map.of());
        assertEquals("switchToCustomMode", switched.jsonPath().getString("operationType"));
        done(root, switched);
        assertFalse(get(root + "/global/networks/auto").getBoolean("autoCreateSubnetworks"));
        assertEquals(45, get(root + "/global/networks/auto").getList("subnetworks").size());
        rejected(post(root + "/global/networks/auto/switchToCustomMode", Map.of()), 400, "invalidResourceUsage",
                "Invalid resource usage: 'The network is already in custom subnet mode.'.");
        done(root, patchFresh(out, Map.of("secondaryIpRanges", List.of(range("x", "10.255.0.0/24")))));
        done(root, given().delete(auto));
        given().delete(root + "/global/networks/auto").then().statusCode(400);
    }

    @Test void instanceUsesTheAutomaticSubnetOfItsRegion() throws Exception {
        String root = root(), zone = root + "/zones/us-central1-a";
        network(root, "auto", true);
        network(root, "custom", false);
        done(root, post(zone + "/instances", instance("vm", "auto")));
        JsonPath vm = get(zone + "/instances/vm");
        assertTrue(vm.getString("networkInterfaces[0].subnetwork").endsWith(REGION + "/subnetworks/auto"));
        assertEquals("10.128.0.2", vm.getString("networkInterfaces[0].networkIP"));
        post(zone + "/instances", instance("other", "custom")).then().statusCode(400);
        given().delete(root + "/global/networks/auto").then().statusCode(400)
                .body("error.message", containsString("zones/us-central1-a/instances/vm"));
        given().get(root + REGION + "/subnetworks/auto").then().statusCode(200);
    }

    @Test void anAddressReservedInAnAutomaticSubnetKeepsTheNetwork() throws Exception {
        String root = root();
        network(root, "auto", true);
        done(root, post(root + REGION + "/addresses", Map.of("name", "internal", "addressType", "INTERNAL", "subnetwork", "regions/us-central1/subnetworks/auto")));
        given().delete(root + "/global/networks/auto").then().statusCode(400)
                .body("error.message", containsString("regions/us-central1/addresses/internal"));
        given().get(root + REGION + "/subnetworks/auto").then().statusCode(200);
        done(root, given().delete(root + REGION + "/addresses/internal"));
        done(root, given().delete(root + "/global/networks/auto"));
    }

    @Test void expandWidensTheRangeAndRejectsAnythingElse() throws Exception {
        String root = root(), a = root + REGION + "/subnetworks/a";
        network(root, "net", false);
        done(root, subnet(root, "a", "net", "10.10.1.0/24"));
        String before = get(a).getString("fingerprint");
        done(root, expand(a, "10.10.0.0/23"));
        assertEquals("10.10.0.0/23", get(a).getString("ipCidrRange"));
        // Google documents the default gateway as the second address of the primary range.
        assertEquals("10.10.0.1", get(a).getString("gatewayAddress"));
        String after = get(a).getString("fingerprint");
        assertNotEquals(before, after);
        done(root, expand(a, "10.10.0.0/23"));
        assertEquals(after, get(a).getString("fingerprint"));
        for (String notLarger : new String[]{"10.10.0.0/24", "10.40.0.0/20"}) {
            rejected(expand(a, notLarger), 400, "invalid", "Invalid value for field 'ipCidrRange': '" + notLarger + "'. New IP CIDR range ("
                    + notLarger + ") should be larger than current IP CIDR range (10.10.0.0/23).");
        }
        for (String malformed : new String[]{"10.10.1.0/20", "nope", "0.0.0.0/0"}) {
            rejected(expand(a, malformed), 400, "invalid", "Invalid value for field 'ipCidrRange': '" + malformed + "'. Invalid IP address range.");
        }
        rejected(post(a + "/expandIpCidrRange", Map.of()), 400, "required", "Required field 'ipCidrRange' not specified");
    }

    @Test void aRangeConflictFailsTheOperationAndKeepsNothing() throws Exception {
        String root = root(), a = root + REGION + "/subnetworks/a", b = root + REGION + "/subnetworks/b";
        network(root, "net", false);
        done(root, subnet(root, "a", "net", "10.10.0.0/24"));
        done(root, post(root + REGION + "/subnetworks", Map.of("name", "b", "network", "global/networks/net", "ipCidrRange", "10.10.2.0/24",
                "secondaryIpRanges", List.of(range("pods", "10.20.0.0/20")))));
        conflict(expand(a, "10.10.0.0/22"), "expandIpCidrRange", "10.10.0.0/22", "b");
        conflict(expand(a, "10.0.0.0/11"), "expandIpCidrRange", "10.0.0.0/11", "b");
        assertEquals("10.10.0.0/24", get(a).getString("ipCidrRange"));
        String requestId = UUID.randomUUID().toString();
        Response insert = conflict(subnet(root, "c?requestId=" + requestId, "net", "10.20.1.0/24"), "insert", "10.20.1.0/24", "b");
        assertTrue(insert.jsonPath().getString("targetLink").endsWith(REGION + "/subnetworks/c"));
        given().get(root + REGION + "/subnetworks/c").then().statusCode(404);
        assertEquals(insert.jsonPath().getString("name"),
                subnet(root, "c?requestId=" + requestId, "net", "10.20.1.0/24").jsonPath().getString("name"));
        conflict(patchFresh(b, Map.of("secondaryIpRanges", List.of(range("pods", "10.20.0.0/20"), range("o", "10.10.0.0/25")))),
                "compute.subnetworks.patch", "10.10.0.0/25", "a");
        conflict(patchFresh(b, Map.of("secondaryIpRanges", List.of(range("pods", "10.20.0.0/20"), range("o", "10.20.1.0/24")))),
                "compute.subnetworks.patch", "10.20.1.0/24", "b");
        assertEquals(1, get(b).getList("secondaryIpRanges").size());
        // The first request after an operation finishes used to change the stored project even when it failed.
        Object fingerprint = get(a).getString("fingerprint");
        subnet(root, "later", "net", "10.30.0.0/24").then().statusCode(200);
        Thread.sleep(300);
        conflict(patch(a, Map.of("fingerprint", fingerprint, "secondaryIpRanges", List.of(range("o", "10.20.1.0/24")))),
                "compute.subnetworks.patch", "10.20.1.0/24", "b");
        assertNull(get(a).get("secondaryIpRanges"));
    }

    @Test void rangesMayRepeatInAnotherNetwork() throws Exception {
        String root = root();
        network(root, "one", false);
        network(root, "two", false);
        done(root, subnet(root, "a", "one", "10.10.0.0/24"));
        done(root, subnet(root, "b", "two", "10.10.0.0/24"));
        assertEquals("10.10.0.0/24", get(root + REGION + "/subnetworks/b").getString("ipCidrRange"));
    }

    @Test void subnetInsertValidatesItsRanges() throws Exception {
        String root = root();
        network(root, "net", false);
        rejected(subnet(root, "a", "net", "10.30.0.0/30"), 400, "invalid",
                "Invalid value for field 'resource.ipCidrRange': '10.30.0.0/30'. Invalid netmask: must be in the range [8, 29]");
        rejected(subnet(root, "a", "net", "10.30.0.5/24"), 400, "invalid",
                "Invalid value for field 'resource.ipCidrRange': '10.30.0.5/24'. Must be a CIDR address range.");
        rejected(post(root + REGION + "/subnetworks", Map.of("name", "a", "network", "global/networks/net", "ipCidrRange", "10.31.0.0/24",
                "secondaryIpRanges", List.of(range("x", "10.31.0.0/25")))), 400, "invalid", "Invalid value for field "
                + "'resource.secondaryIpRanges[0].ipCidrRange': '10.31.0.0/25'. Secondary range overlaps with another range in this subnetwork: 10.31.0.0/24.");
    }

    @Test void privateGoogleAccessIsSetAndClearedByAnEmptyBody() throws Exception {
        String root = root(), a = root + REGION + "/subnetworks/a", action = a + "/setPrivateIpGoogleAccess";
        network(root, "net", false);
        done(root, subnet(root, "a", "net", "10.10.0.0/24"));
        done(root, post(action, Map.of("privateIpGoogleAccess", true)));
        assertTrue(get(a).getBoolean("privateIpGoogleAccess"));
        done(root, post(action, Map.of()));
        assertFalse(get(a).getBoolean("privateIpGoogleAccess"));
        post(a + "/bogus", Map.of()).then().statusCode(501);
    }

    @Test void subnetPatchNeedsTheCurrentFingerprintAndOneMutableField() throws Exception {
        String root = root(), a = root + REGION + "/subnetworks/a";
        network(root, "net", false);
        done(root, subnet(root, "a", "net", "10.10.0.0/24"));
        rejected(patch(a, Map.of("logConfig", Map.of("enable", true))), 400, "required", "Required field 'resource.fingerprint' not specified");
        rejected(patch(a, Map.of("fingerprint", "AAAAAAAAAAA=", "logConfig", Map.of("enable", true))), 412, "conditionNotMet", "Invalid fingerprint.");
        for (Map.Entry<String, Object> fixed : Map.<String, Object>of("description", "x", "ipCidrRange", "10.10.0.0/23", "privateIpGoogleAccess", true).entrySet()) {
            patchFresh(a, Map.of(fixed.getKey(), fixed.getValue())).then().statusCode(400).body("error.message",
                    containsString("The following field(s) specified in the request cannot be modified: [" + fixed.getKey() + "]"));
        }
        patchFresh(a, Map.of("logConfig", Map.of("enable", true), "secondaryIpRanges", List.of(range("z", "10.25.0.0/24")))).then()
                .statusCode(400).body("error.message", containsString("Only one field at a time can be modified in the request."));
        patchFresh(a, Map.of("logConfig", Map.of("enable", true), "allowSubnetCidrRoutesOverlap", true)).then().statusCode(400)
                .body("error.message", containsString("The modified fields were: [allowSubnetCidrRoutesOverlap, logConfig]."));
        patchFresh(a, Map.of("logConfig", Map.of("enable", true), "allowSubnetCidrRoutesOverlap", true,
                "secondaryIpRanges", List.of(range("z", "10.25.0.0/24")))).then().statusCode(400).body("error.message",
                containsString("The modified fields were: [secondaryIpRanges, allowSubnetCidrRoutesOverlap, logConfig]."));
        patchFresh(a, Map.of("stackType", "IPV4_IPV6")).then().statusCode(501);
        // Clients that send the whole resource back change nothing.
        String before = get(a).getString("fingerprint");
        done(root, patch(a, get(a).getMap("")));
        assertEquals(before, get(a).getString("fingerprint"));
    }

    @Test void flowLogSettingsMergeAndDefault() throws Exception {
        String root = root(), a = root + REGION + "/subnetworks/a";
        network(root, "net", false);
        done(root, subnet(root, "a", "net", "10.10.0.0/24"));
        assertNull(get(a).get("logConfig"));
        done(root, patchFresh(a, Map.of("logConfig", Map.of("enable", true))));
        logs(a, true, "INTERVAL_5_SEC", 0.5f);
        done(root, patchFresh(a, Map.of("logConfig", Map.of("flowSampling", 0.7))));
        logs(a, true, "INTERVAL_5_SEC", 0.7f);
        done(root, patchFresh(a, Map.of("logConfig", Map.of("aggregationInterval", "INTERVAL_1_MIN"))));
        logs(a, true, "INTERVAL_1_MIN", 0.7f);
        done(root, patchFresh(a, Map.of("logConfig", Map.of("enable", true, "aggregationInterval", "BOGUS"))));
        logs(a, true, "INTERVAL_5_SEC", 0.7f);
        rejected(patchFresh(a, Map.of("logConfig", Map.of("flowSampling", 1.5))), 400, "invalid",
                "Invalid value for field 'resource.logConfig.flowSampling': '1.5'. Must be less than or equal to 1.0");
        for (String field : List.of("logConfig", "enableFlowLogs")) {
            Map<String, Object> cleared = new HashMap<>();
            cleared.put(field, null);
            String fingerprint = get(a).getString("fingerprint");
            done(root, patchFresh(a, cleared));
            logs(a, true, "INTERVAL_5_SEC", 0.7f);
            assertEquals(fingerprint, get(a).getString("fingerprint"));
        }
        done(root, patchFresh(a, Map.of("logConfig", Map.of("enable", false))));
        logs(a, false, "INTERVAL_5_SEC", 0.7f);
        done(root, patchFresh(a, Map.of("enableFlowLogs", true)));
        logs(a, true, "INTERVAL_5_SEC", 0.7f);
    }

    @Test void secondaryRangesAreAddedOrRemovedButNotBoth() throws Exception {
        String root = root(), a = root + REGION + "/subnetworks/a";
        Map<String, String> pods = range("pods", "10.20.0.0/20"), svc = range("svc", "10.21.0.0/20");
        network(root, "net", false);
        done(root, subnet(root, "a", "net", "10.10.0.0/24"));
        done(root, patchFresh(a, Map.of("secondaryIpRanges", List.of(pods, svc))));
        assertEquals(List.of(pods, svc), get(a).getList("secondaryIpRanges"));
        rejected(patchFresh(a, Map.of("secondaryIpRanges", List.of(svc, range("new", "10.22.0.0/24")))), 400, "invalid",
                "Invalid value for field 'resource.secondaryIpRanges': ''. Cannot add and remove secondary IP ranges in the same request. "
                        + "Added ranges: [10.22.0.0/24]. Removed ranges: [10.20.0.0/20].");
        rejected(patchFresh(a, Map.of("secondaryIpRanges", List.of(range("svc", "10.21.0.0/19")))), 400, "invalid", "Invalid value for field "
                + "'resource.secondaryIpRanges[0].ipCidrRange': '10.21.0.0/19'. Existing secondary range cannot be modified: 10.21.0.0/19.");
        rejected(patchFresh(a, Map.of("secondaryIpRanges", List.of(svc, range("svc", "10.23.0.0/24")))), 400, "invalid",
                "Invalid value for field 'resource.secondaryIpRanges[1].rangeName': 'svc'. Range names must be distinct.");
        done(root, patchFresh(a, Map.of("secondaryIpRanges", List.of(svc))));
        assertEquals(List.of(svc), get(a).getList("secondaryIpRanges"));
        Map<String, Object> none = new HashMap<>();
        none.put("secondaryIpRanges", null);
        done(root, patchFresh(a, none));
        assertNull(get(a).get("secondaryIpRanges"));
    }

    private void network(String root, String name, boolean auto) throws Exception {
        done(root, post(root + "/global/networks", Map.of("name", name, "autoCreateSubnetworks", auto)));
    }

    /** {@code name} may carry a query string for the insert. */
    private Response subnet(String root, String name, String network, String range) {
        String[] parts = name.split("\\?", 2);
        return post(root + REGION + "/subnetworks" + (parts.length > 1 ? "?" + parts[1] : ""),
                Map.of("name", parts[0], "network", "global/networks/" + network, "ipCidrRange", range));
    }

    private Response expand(String subnet, String range) { return post(subnet + "/expandIpCidrRange", Map.of("ipCidrRange", range)); }

    private static Response patch(String path, Object body) { return given().contentType("application/json").body(body).patch(path); }

    private static Response patchFresh(String path, Map<String, Object> body) {
        Map<String, Object> fresh = new HashMap<>(body);
        fresh.put("fingerprint", get(path).getString("fingerprint"));
        return patch(path, fresh);
    }

    private static JsonPath get(String path) { return given().get(path).then().statusCode(200).extract().jsonPath(); }

    private static Map<String, String> range(String name, String cidr) { return Map.of("rangeName", name, "ipCidrRange", cidr); }

    private static Map<String, Object> instance(String name, String network) {
        return Map.of("name", name, "machineType", "zones/us-central1-a/machineTypes/e2-micro",
                "disks", List.of(Map.of("boot", true, "autoDelete", true, "initializeParams", Map.of("diskSizeGb", "10"))),
                "networkInterfaces", List.of(Map.of("network", "global/networks/" + network)));
    }

    private static void logs(String subnet, boolean enabled, String interval, float sampling) {
        JsonPath r = get(subnet);
        assertEquals(enabled, r.getBoolean("enableFlowLogs"));
        assertEquals(Map.of("enable", enabled, "aggregationInterval", interval, "flowSampling", sampling, "metadata", "EXCLUDE_ALL_METADATA"),
                r.getMap("logConfig"));
    }

    private static void rejected(Response response, int status, String reason, String message) {
        response.then().statusCode(status).body("error.message", equalTo(message)).body("error.errors[0].reason", equalTo(reason));
    }

    /** The request is accepted; only the finished operation says it failed. */
    private Response conflict(Response response, String type, String range, String subnet) throws Exception {
        done("", response);
        JsonPath accepted = response.jsonPath();
        assertEquals(type, accepted.getString("operationType"));
        assertNull(accepted.get("error"));
        assertNotEquals(accepted.getString("id"), accepted.getString("targetId"));
        String link = accepted.getString("selfLink");
        JsonPath finished = get(link.substring(link.indexOf("/compute/v1/")));
        assertEquals("INVALID_USAGE", finished.getString("error.errors[0].code"));
        assertEquals("Invalid IPCidrRange: " + range + " conflicts with existing subnetwork '" + subnet + "' in region 'us-central1'.",
                finished.getString("error.errors[0].message"));
        assertEquals(400, finished.getInt("httpErrorStatusCode"));
        assertEquals("BAD REQUEST", finished.getString("httpErrorMessage"));
        return response;
    }
}
