package io.floci.gcp.services.compute;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.json.JsonPath;
import io.restassured.response.Response;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Static routes and the routes a network has by itself, checked against answers recorded from Compute Engine. */
@QuarkusTest
class ComputeRouteIntegrationTest extends ComputeTestSupport {
    private static final String GATEWAY = "global/gateways/default-internet-gateway";
    private static final String LINK = "https://www.googleapis.com";

    private String network() throws Exception {
        String root = root();
        done(root, post(root + "/global/networks", Map.of("name", "net", "autoCreateSubnetworks", false)));
        done(root, post(root + "/regions/us-central1/subnetworks", Map.of("name", "a", "network", "global/networks/net",
                "ipCidrRange", "10.10.0.0/24", "secondaryIpRanges", List.of(Map.of("rangeName", "pods", "ipCidrRange", "10.11.0.0/24")))));
        return root;
    }

    private Response route(String root, String name, String range, Object... fields) {
        Map<String, Object> body = new HashMap<>(Map.of("name", name, "network", "global/networks/net", "destRange", range));
        for (int i = 0; i < fields.length; i += 2) {
            body.put((String) fields[i], fields[i + 1]);
        }
        return post(root + "/global/routes", body);
    }

    private JsonPath get(String path) {
        return given().get(path).then().statusCode(200).extract().jsonPath();
    }

    private static void rejected(Response response, int status, String reason, String message) {
        response.then().statusCode(status).body("error.errors[0].reason", equalTo(reason)).body("error.message", equalTo(message));
    }

    private static void invalid(Response response, String field, String value, String problem) {
        rejected(response, 400, "invalid", "Invalid value for field 'resource." + field + "': '" + value + "'. " + problem);
    }

    private static String project(String root) {
        return root.substring(root.indexOf("projects/"));
    }

    @Test
    void networksAndSubnetsBringTheirRoutes() throws Exception {
        String root = network();
        List<Map<String, Object>> routes = get(root + "/global/routes").getList("items");
        assertEquals(3, routes.size());
        Map<String, Object> internet = routes.stream().filter(r -> r.get("destRange").equals("0.0.0.0/0")).findFirst().orElseThrow();
        assertTrue(((String) internet.get("name")).matches("default-route-[0-9a-f]{16}"));
        assertEquals("Default route to the Internet.", internet.get("description"));
        assertEquals(1000, internet.get("priority"));
        assertEquals(LINK + root + "/" + GATEWAY, internet.get("nextHopGateway"));
        for (String range : List.of("10.10.0.0/24", "10.11.0.0/24")) {
            Map<String, Object> local = routes.stream().filter(r -> r.get("destRange").equals(range)).findFirst().orElseThrow();
            assertTrue(((String) local.get("name")).matches("default-route-r-[0-9a-f]{16}"));
            assertEquals("Default local route to the subnetwork " + range + ".", local.get("description"));
            assertEquals(0, local.get("priority"));
            assertEquals("compute#route", local.get("kind"));
            assertEquals(LINK + root + "/global/networks/net", local.get("nextHopNetwork"));
            assertEquals(local, get(root + "/global/routes/" + local.get("name")).getMap(""));
            rejected(given().delete(root + "/global/routes/" + local.get("name")), 400, "badRequest", "The local route cannot be deleted.");
            route(root, (String) local.get("name"), "192.0.2.0/24", "nextHopGateway", GATEWAY).then().statusCode(409);
        }
        done(root, given().delete(root + "/global/routes/" + internet.get("name")));
        given().get(root + "/global/routes/" + internet.get("name")).then().statusCode(404);
        done(root, given().delete(root + "/regions/us-central1/subnetworks/a"));
        assertEquals(List.of(), get(root + "/global/routes").getList("items"));
        done(root, given().delete(root + "/global/networks/net"));
    }

    @Test
    void defaultRouteGoesWithItsNetworkAndOthersKeepIt() throws Exception {
        String root = network();
        done(root, given().delete(root + "/regions/us-central1/subnetworks/a"));
        done(root, route(root, "mine", "192.0.2.0/24", "nextHopGateway", GATEWAY));
        given().delete(root + "/global/networks/net").then().statusCode(400);
        assertEquals(2, get(root + "/global/routes").getList("items").size());
        done(root, given().delete(root + "/global/routes/mine"));
        done(root, given().delete(root + "/global/networks/net"));
        assertEquals(List.of(), get(root + "/global/routes").getList("items"));
    }

    @Test
    void routeDefaultsAndStoredFields() throws Exception {
        String root = network();
        done(root, route(root, "g", "192.0.2.0/24", "nextHopGateway", LINK + root + "/" + GATEWAY));
        JsonPath route = get(root + "/global/routes/g");
        assertEquals(1000, route.getInt("priority"));
        assertEquals("", route.getString("description"));
        assertNull(route.get("tags"));
        assertNull(route.get("warnings"));
        assertEquals(LINK + root + "/global/networks/net", route.getString("network"));
        done(root, route(root, "tagged", "192.0.2.0/24", "nextHopGateway", GATEWAY, "priority", 0, "tags", List.of("web"), "description", "d"));
        assertEquals(0, get(root + "/global/routes/tagged").getInt("priority"));
        assertEquals(List.of("web"), get(root + "/global/routes/tagged").getList("tags"));
        done(root, route(root, "single", "192.0.7.7", "nextHopGateway", GATEWAY));
        assertEquals("192.0.7.7", get(root + "/global/routes/single").getString("destRange"));
        done(root, route(root, "six", "2001:db8::/32", "nextHopGateway", GATEWAY));
        done(root, route(root, "onetag", "192.0.2.0/24", "nextHopGateway", GATEWAY, "tags", "web"));
        assertEquals(List.of("web"), get(root + "/global/routes/onetag").getList("tags"));
        done(root, route(root, "wide", "10.0.0.0/8", "nextHopGateway", GATEWAY));
    }

    @Test
    void routesAreChecked() throws Exception {
        String root = network();
        invalid(route(root, "x", "192.0.6.5/24", "nextHopGateway", GATEWAY), "destRange", "192.0.6.5/24", "Must be a CIDR address range.");
        invalid(route(root, "x", "nope", "nextHopGateway", GATEWAY), "destRange", "nope", "Must be a CIDR address range.");
        invalid(route(root, "x", "2001:db8::1/32", "nextHopGateway", GATEWAY), "destRange", "2001:db8::1/32", "Must be a CIDR address range.");
        invalid(route(root, "x", "", "nextHopGateway", GATEWAY), "destRange", "", " is not a valid IP address range.");
        invalid(route(root, "x", "192.0.2.0/24", "nextHopGateway", GATEWAY, "priority", 65536), "priority", "65536", "Must be less than or equal to 65535");
        invalid(route(root, "x", "192.0.2.0/24", "nextHopGateway", GATEWAY, "tags", List.of("Bad_Tag")), "tags[0]", "Bad_Tag",
                "Must be a match of regex '(?:[a-z](?:[-a-z0-9]{0,61}[a-z0-9])?)'");
        rejected(route(root, "x", "192.0.2.0/24", "nextHopGateway", GATEWAY, "network", "global/networks/none"), 404, "notFound",
                "The resource '" + project(root) + "/global/networks/none' was not found");
        for (String range : List.of("10.10.0.0/25", "10.10.0.0/24", "10.11.0.9")) {
            String subnet = range.startsWith("10.11") ? "10.11.0.0/24" : "10.10.0.0/24";
            failsLater(root, route(root, "x", range, "nextHopGateway", GATEWAY), "insert", 400, "UNSUPPORTED_OPERATION",
                    range + " hides the address space of the network (" + subnet + "). Cannot change the routing of packets destined for the network.");
        }
        given().get(root + "/global/routes/x").then().statusCode(404);
    }

    @Test
    void nextHopsAreChecked() throws Exception {
        String root = network();
        rejected(route(root, "x", "192.0.2.0/24"), 400, "invalidResourceUsage",
                "Invalid resource usage: 'A Route must specify at least one type of next hop.'.");
        rejected(route(root, "x", "192.0.2.0/24", "nextHopGateway", GATEWAY, "nextHopIp", "10.10.0.5"), 400, "invalidResourceUsage",
                "Invalid resource usage: 'A Route must specify at most one type of next hop.'.");
        rejected(route(root, "x", "192.0.2.0/24", "nextHopGateway", "default-internet-gateway"), 404, "notFound",
                "Permission denied on resource or it may not exist.");
        invalid(route(root, "x", "192.0.2.0/24", "nextHopGateway", "global/gateways/other"), "nextHopGateway", "global/gateways/other",
                "Invalid gateway specified for Route: " + project(root) + "/global/gateways/other");
        invalid(route(root, "x", "192.0.2.0/24", "nextHopIp", "nope"), "nextHopIp", "nope", "Must be a valid IP address.");
        invalid(route(root, "x", "192.0.2.0/24", "nextHopIp", "10.99.0.5"), "nextHopIp", "10.99.0.5",
                "10.99.0.5 must lie within the address spaces of (10.10.0.0/24, 10.11.0.0/24).");
        for (String hop : List.of("nextHopVpnTunnel vpnTunnels", "nextHopIlb forwardingRules")) {
            String target = "regions/us-central1/" + hop.split(" ")[1] + "/none";
            failsLater(root, route(root, "x", "192.0.2.0/24", hop.split(" ")[0], target), "insert", 404, "RESOURCE_NOT_FOUND",
                    "The resource '" + project(root) + "/" + target + "' was not found");
        }
        given().get(root + "/global/routes/x").then().statusCode(404);
        route(root, "x", "192.0.2.0/24", "nextHopIlb", "10.10.0.9").then().statusCode(501);
    }

    @Test
    void autoNetworkHasARouteForEachOfItsSubnets() throws Exception {
        String root = root();
        done(root, post(root + "/global/networks", Map.of("name", "auto", "autoCreateSubnetworks", true)));
        int subnets = get(root + "/global/networks/auto").getList("subnetworks").size();
        List<String> ranges = get(root + "/global/routes").getList("items.destRange");
        assertEquals(subnets + 1, ranges.size());
        assertTrue(ranges.containsAll(List.of("0.0.0.0/0", "10.128.0.0/20")), ranges.toString());
        done(root, post(root + "/regions/us-central1/subnetworks/auto/expandIpCidrRange", Map.of("ipCidrRange", "10.128.0.0/18")));
        assertTrue(get(root + "/global/routes").getList("items.destRange").contains("10.128.0.0/18"));
        done(root, given().delete(root + "/global/networks/auto"));
        List<Object> left = get(root + "/global/routes").getList("items");
        assertTrue(left == null || left.isEmpty(), "routes left: " + left);
    }

    @Test
    void nextHopWarningsFollowTheInstances() throws Exception {
        String root = network();
        String instance = "zones/us-central1-a/instances/vm";
        done(root, route(root, "ip", "192.0.2.0/24", "nextHopIp", "10.10.0.5"));
        done(root, route(root, "vm", "192.0.3.0/24", "nextHopInstance", instance));
        assertEquals("NEXT_HOP_ADDRESS_NOT_ASSIGNED", get(root + "/global/routes/ip").getString("warnings[0].code"));
        assertEquals("Next hop instance '" + LINK + root + "/" + instance + "' does not exist.",
                get(root + "/global/routes/vm").getString("warnings[0].message"));
        assertEquals("NEXT_HOP_INSTANCE_NOT_FOUND", get(root + "/global/routes/vm").getString("warnings[0].code"));

        done(root, post(root + "/zones/us-central1-a/instances", Map.of("name", "vm", "machineType", "zones/us-central1-a/machineTypes/e2-small",
                "networkInterfaces", List.of(Map.of("subnetwork", "regions/us-central1/subnetworks/a", "networkIP", "10.10.0.5")),
                "disks", List.of(Map.of("boot", true, "autoDelete", true, "initializeParams", Map.of("diskSizeGb", 20))))));
        assertNull(get(root + "/global/routes/ip").get("warnings"));
        assertNull(get(root + "/global/routes/vm").get("warnings"));
        done(root, given().delete(root + "/" + instance));
        assertEquals("NEXT_HOP_INSTANCE_NOT_FOUND", get(root + "/global/routes/vm").getString("warnings[0].code"));
    }

    @Test
    void subnetsCannotTakeInARoute() throws Exception {
        String root = network();
        String subnets = root + "/regions/us-central1/subnetworks";
        done(root, route(root, "r", "10.90.1.0/24", "nextHopGateway", GATEWAY, "tags", List.of("t")));
        done(root, route(root, "hop", "10.91.1.0/24", "nextHopIp", "10.10.0.9"));
        String hides = "The destination range %s of route %s hides the subnetwork IP range %s.";
        for (String range : List.of("10.90.1.0/24", "10.90.0.0/20")) {
            failsLater(root, subnet(root, "net", "b", range), "insert", 400, "INVALID_USAGE", String.format(hides, "10.90.1.0/24", "r", range));
            failsLater(root, subnet(root, "net", "b", "10.95.0.0/24", range), "insert", 400, "INVALID_USAGE",
                    String.format(hides, "10.90.1.0/24", "r", range));
            given().get(subnets + "/b").then().statusCode(404);
        }
        failsLater(root, subnet(root, "net", "b", "10.91.0.0/16"), "insert", 400, "INVALID_USAGE",
                String.format(hides, "10.91.1.0/24", "hop", "10.91.0.0/16"));

        Map<String, Object> pods = Map.of("rangeName", "pods", "ipCidrRange", "10.11.0.0/24");
        failsLater(root, given().contentType("application/json").body(Map.of("fingerprint", get(subnets + "/a").getString("fingerprint"),
                "secondaryIpRanges", List.of(pods, Map.of("rangeName", "more", "ipCidrRange", "10.90.0.0/20")))).patch(subnets + "/a"),
                "compute.subnetworks.patch", 400, "INVALID_USAGE", String.format(hides, "10.90.1.0/24", "r", "10.90.0.0/20"));
        assertEquals(List.of(pods), get(subnets + "/a").getList("secondaryIpRanges"));

        // A subnet inside a route's destination is allowed, and so is any range of another network.
        done(root, subnet(root, "net", "inside", "10.90.1.0/25"));
        assertEquals("10.90.1.0/25", get(subnets + "/inside").getString("ipCidrRange"));
        done(root, post(root + "/global/networks", Map.of("name", "other", "autoCreateSubnetworks", false)));
        done(root, subnet(root, "other", "free", "10.90.1.0/24"));
        assertEquals("10.90.1.0/24", get(subnets + "/free").getString("ipCidrRange"));
    }

    @Test
    void subnetsCannotGrowOverARoute() throws Exception {
        String root = network();
        String subnet = root + "/regions/us-central1/subnetworks/a";
        done(root, route(root, "r", "10.10.1.0/24", "nextHopGateway", GATEWAY));
        failsLater(root, post(subnet + "/expandIpCidrRange", Map.of("ipCidrRange", "10.10.0.0/20")), "expandIpCidrRange", 400, "INVALID_USAGE",
                "The destination range 10.10.1.0/24 of route r hides the subnetwork IP range 10.10.0.0/20.");
        assertEquals("10.10.0.0/24", get(subnet).getString("ipCidrRange"));
        done(root, given().delete(root + "/global/routes/r"));
        done(root, post(subnet + "/expandIpCidrRange", Map.of("ipCidrRange", "10.10.0.0/20")));
        assertEquals("10.10.0.0/20", get(subnet).getString("ipCidrRange"));
    }

    @Test
    void aSubnetMayOptIntoTakingInRoutes() throws Exception {
        String root = network();
        String open = root + "/regions/us-central1/subnetworks/open";
        done(root, route(root, "r", "10.90.1.0/24", "nextHopGateway", GATEWAY));
        done(root, route(root, "wide", "10.90.16.0/24", "nextHopGateway", GATEWAY));
        done(root, route(root, "more", "10.92.1.0/24", "nextHopGateway", GATEWAY));
        done(root, route(root, "late", "10.93.1.0/24", "nextHopGateway", GATEWAY));
        done(root, post(root + "/regions/us-central1/subnetworks", Map.of("name", "open", "network", "global/networks/net",
                "ipCidrRange", "10.90.0.0/20", "allowSubnetCidrRoutesOverlap", true,
                "secondaryIpRanges", List.of(Map.of("rangeName", "extra", "ipCidrRange", "10.92.0.0/20")))));
        assertTrue(get(open).getBoolean("allowSubnetCidrRoutesOverlap"));
        done(root, post(open + "/expandIpCidrRange", Map.of("ipCidrRange", "10.90.0.0/16")));
        assertEquals("10.90.0.0/16", get(open).getString("ipCidrRange"));
        done(root, given().contentType("application/json").body(Map.of("fingerprint", get(open).getString("fingerprint"),
                "secondaryIpRanges", List.of(Map.of("rangeName", "extra", "ipCidrRange", "10.92.0.0/20"),
                        Map.of("rangeName", "late", "ipCidrRange", "10.93.0.0/20")))).patch(open));

        for (String range : List.of("10.90.2.0/24", "10.90.0.0/16", "10.92.2.0/24")) {
            done(root, route(root, "inside", range, "nextHopGateway", GATEWAY));
            done(root, given().delete(root + "/global/routes/inside"));
        }
        failsLater(root, subnet(root, "net", "closed", "10.93.0.0/16"), "insert", 400, "INVALID_USAGE",
                "Invalid IPCidrRange: 10.93.0.0/16 conflicts with existing subnetwork 'open' in region 'us-central1'.");
    }

    @Test
    void takingInRoutesCanBeTurnedOnAndOff() throws Exception {
        String root = network();
        String subnet = root + "/regions/us-central1/subnetworks/late";
        done(root, post(root + "/regions/us-central1/subnetworks", Map.of("name", "late", "network", "global/networks/net",
                "ipCidrRange", "10.90.0.0/16", "secondaryIpRanges", List.of(Map.of("rangeName", "x", "ipCidrRange", "10.92.0.0/16"),
                        Map.of("rangeName", "y", "ipCidrRange", "10.93.0.0/16")))));
        String closed = get(subnet).getString("fingerprint");
        done(root, overlap(subnet, true));
        assertTrue(get(subnet).getBoolean("allowSubnetCidrRoutesOverlap"));
        String open = get(subnet).getString("fingerprint");
        assertNotEquals(closed, open);
        done(root, overlap(subnet, null));
        assertEquals(open, get(subnet).getString("fingerprint"));
        assertTrue(get(subnet).getBoolean("allowSubnetCidrRoutesOverlap"));

        done(root, route(root, "around", "10.88.0.0/13", "nextHopGateway", GATEWAY));
        for (String range : List.of("10.90.1.0/24", "10.90.0.0/16", "10.93.1.0/24")) {
            done(root, route(root, "inside", range, "nextHopGateway", GATEWAY, "tags", List.of("t")));
            staysOpen(root, subnet, range.startsWith("10.93.") ? "10.93.0.0/16" : "10.90.0.0/16");
            done(root, given().delete(root + "/global/routes/inside"));
        }
        done(root, route(root, "primary", "10.90.1.0/24", "nextHopGateway", GATEWAY));
        done(root, route(root, "second", "10.93.1.0/24", "nextHopGateway", GATEWAY));
        done(root, route(root, "first", "10.92.1.0/24", "nextHopGateway", GATEWAY));
        staysOpen(root, subnet, "10.92.0.0/16");
        assertEquals(open, get(subnet).getString("fingerprint"));
        for (String name : List.of("primary", "second", "first")) {
            done(root, given().delete(root + "/global/routes/" + name));
        }

        done(root, overlap(subnet, false));
        assertFalse(get(subnet).getBoolean("allowSubnetCidrRoutesOverlap"));
        failsLater(root, route(root, "inside", "10.90.1.0/24", "nextHopGateway", GATEWAY), "insert", 400, "UNSUPPORTED_OPERATION",
                "10.90.1.0/24 hides the address space of the network (10.90.0.0/16). Cannot change the routing of packets destined for the network.");
    }

    private void staysOpen(String root, String subnet, String range) throws Exception {
        failsLater(root, overlap(subnet, false), "compute.subnetworks.patch", 400, "INVALID_USAGE",
                "Subnetwork secondary ranges: " + range + " conflict with user created route.");
        assertTrue(get(subnet).getBoolean("allowSubnetCidrRoutesOverlap"));
    }

    private Response overlap(String subnet, Boolean allowed) {
        Map<String, Object> body = new HashMap<>(Map.of("fingerprint", get(subnet).getString("fingerprint")));
        body.put("allowSubnetCidrRoutesOverlap", allowed);
        return given().contentType("application/json").body(body).patch(subnet);
    }

    private Response subnet(String root, String network, String name, String range, String... secondary) {
        Map<String, Object> body = new HashMap<>(Map.of("name", name, "network", "global/networks/" + network, "ipCidrRange", range));
        for (String extra : secondary) {
            body.put("secondaryIpRanges", List.of(Map.of("rangeName", "extra", "ipCidrRange", extra)));
        }
        return post(root + "/regions/us-central1/subnetworks", body);
    }
}
