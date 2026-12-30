package io.floci.gcp.services.compute;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.json.JsonPath;
import io.restassured.response.Response;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** VPC Network Peering and reserved peering ranges, checked against answers recorded from Compute Engine. */
@QuarkusTest
class ComputePeeringIntegrationTest extends ComputeTestSupport {
    private static final String LINK = "https://www.googleapis.com/compute/v1/";
    private static final String SPECIFY =
            "The field must be specified for reserving internal IP Addresses. Please set a valid value for the field and retry the operation.";

    private String networks() throws Exception {
        String root = root();
        network(root, "a", "10.10.0.0/24");
        network(root, "b", "10.20.0.0/24");
        return root;
    }

    private void network(String root, String name, String range) throws Exception {
        done(root, post(root + "/global/networks", Map.of("name", name, "autoCreateSubnetworks", false)));
        ok(root, subnet(root, name, name, range));
    }

    private Response subnet(String root, String network, String name, String range) {
        return post(root + "/regions/us-central1/subnetworks",
                Map.of("name", name, "network", "global/networks/" + network, "ipCidrRange", range));
    }

    private Response peer(String root, String network, String name, String other, Object... settings) {
        Map<String, Object> peering = new HashMap<>(Map.of("name", name, "network", "global/networks/" + other, "exchangeSubnetRoutes", true));
        for (int i = 0; i < settings.length; i += 2) {
            peering.put((String) settings[i], settings[i + 1]);
        }
        return post(root + "/global/networks/" + network + "/addPeering", Map.of("networkPeering", peering));
    }

    private void peerBoth(String root) throws Exception {
        ok(root, peer(root, "a", "to-b", "b"));
        ok(root, peer(root, "b", "to-a", "a"));
    }

    private Response update(String root, String network, Map<String, Object> peering) {
        return given().contentType("application/json").body(Map.of("networkPeering", peering))
                .patch(root + "/global/networks/" + network + "/updatePeering");
    }

    private Response remove(String root, String network, String name) {
        return post(root + "/global/networks/" + network + "/removePeering", Map.of("name", name));
    }

    private Response range(String root, String name, Object... fields) {
        Map<String, Object> body = new HashMap<>(Map.of("name", name, "addressType", "INTERNAL", "purpose", "VPC_PEERING",
                "network", "global/networks/a", "prefixLength", 16));
        for (int i = 0; i < fields.length; i += 2) {
            if (fields[i + 1] == null) {
                body.remove((String) fields[i]);
            } else {
                body.put((String) fields[i], fields[i + 1]);
            }
        }
        return post(root + "/global/addresses", body);
    }

    private Response route(String root, String name, String range) {
        return routeIn(root, "a", name, range);
    }

    private JsonPath get(String path) {
        return given().get(path).then().statusCode(200).extract().jsonPath();
    }

    private void ok(String root, Response response) throws Exception {
        done(root, response);
        String link = response.jsonPath().getString("selfLink");
        assertNull(get(link.substring(link.indexOf("/compute/v1/"))).get("error"));
    }

    private Map<String, Object> peering(String root, String network) {
        return get(root + "/global/networks/" + network).getMap("peerings[0]");
    }

    private static void rejected(Response response, String reason, String message) {
        response.then().statusCode(400).body("error.errors[0].reason", equalTo(reason)).body("error.message", equalTo(message));
    }

    private static void invalid(Response response, String field, String value, String problem) {
        rejected(response, "invalid", "Invalid value for field 'resource." + field + "': '" + value + "'. " + problem);
    }

    private static String project(String root) {
        return root.substring(root.indexOf("projects/"));
    }

    @Test
    void peeringIsActiveOnceBothNetworksHaveOne() throws Exception {
        String root = networks();
        assertNull(get(root + "/global/networks/a").get("peerings"));
        Response added = peer(root, "a", "to-b", "b");
        assertEquals("addPeering", added.jsonPath().getString("operationType"));
        ok(root, added);
        Map<String, Object> waiting = peering(root, "a");
        assertEquals("INACTIVE", waiting.get("state"));
        assertTrue(waiting.get("stateDetails").toString().endsWith("]: Waiting for peer network to connect."));
        assertEquals(LINK + project(root) + "/global/networks/b", waiting.get("network"));
        assertEquals(List.of(true, true, false, false, true, false, "IPV4_ONLY", "INDEPENDENT"), List.of(waiting.get("autoCreateRoutes"),
                waiting.get("exchangeSubnetRoutes"), waiting.get("exportCustomRoutes"), waiting.get("importCustomRoutes"),
                waiting.get("exportSubnetRoutesWithPublicIp"), waiting.get("importSubnetRoutesWithPublicIp"), waiting.get("stackType"),
                waiting.get("updateStrategy")));
        assertFalse(waiting.containsKey("connectionStatus"));

        ok(root, post(root + "/global/networks/b/addPeering", Map.of("name", "to-a", "peerNetwork", "global/networks/a", "autoCreateRoutes", true)));
        for (String network : List.of("a", "b")) {
            Map<String, Object> connected = peering(root, network);
            assertEquals("ACTIVE", connected.get("state"));
            assertTrue(connected.get("stateDetails").toString().endsWith("]: Connected."));
            assertTrue(connected.containsKey("connectionStatus"));
        }

        Response removed = remove(root, "b", "to-a");
        assertEquals("removePeering", removed.jsonPath().getString("operationType"));
        ok(root, removed);
        assertNull(get(root + "/global/networks/b").get("peerings"));
        Map<String, Object> left = peering(root, "a");
        assertEquals("INACTIVE", left.get("state"));
        assertTrue(left.get("stateDetails").toString().endsWith("]: Peer network tried to connect and failed."));
        assertFalse(left.containsKey("connectionStatus"));
    }

    @Test
    void routesAreExchangedOnlyWhereBothSidesAgree() throws Exception {
        String root = networks();
        peerBoth(root);
        Response updated = update(root, "a", Map.of("name", "to-b", "exportCustomRoutes", true, "importCustomRoutes", true));
        assertEquals("updatePeering", updated.jsonPath().getString("operationType"));
        ok(root, updated);
        String traffic = "peerings[0].connectionStatus.trafficConfiguration.";
        JsonPath a = get(root + "/global/networks/a");
        assertTrue(a.getBoolean("peerings[0].exportCustomRoutes"));
        assertFalse(a.getBoolean(traffic + "exportCustomRoutesToPeer"));

        ok(root, update(root, "b", Map.of("name", "to-a", "importCustomRoutes", true)));
        a = get(root + "/global/networks/a");
        JsonPath b = get(root + "/global/networks/b");
        assertTrue(a.getBoolean(traffic + "exportCustomRoutesToPeer"));
        assertTrue(b.getBoolean(traffic + "importCustomRoutesFromPeer"));
        assertFalse(a.getBoolean(traffic + "importCustomRoutesFromPeer"));
        assertFalse(b.getBoolean(traffic + "exportCustomRoutesToPeer"));

        // Compute Engine ignores a changed network and an unknown stack type.
        ok(root, update(root, "a", Map.of("name", "to-b", "network", "global/networks/other", "stackType", "NOPE")));
        assertEquals(LINK + project(root) + "/global/networks/b", peering(root, "a").get("network"));
        assertEquals("IPV4_ONLY", peering(root, "a").get("stackType"));
    }

    @Test
    void activePeeringsBringRoutes() throws Exception {
        String root = networks();
        ok(root, peer(root, "a", "to-b", "b"));
        String incoming = root + "/global/networks/a/listPeeringRoutes?direction=INCOMING&region=us-central1&peeringName=to-b";
        rejected(given().get(incoming), "invalid", "Invalid value for field 'peeringName': 'to-b'. The specified peering is not active.");
        rejected(given().get(incoming.replace("to-b", "none")), "invalid",
                "Invalid value for field 'peeringName': 'none'. The specified peering does not exist.");
        for (String field : List.of("peeringName", "direction", "region")) {
            rejected(given().get(incoming.replaceFirst("(?<=[?&])" + field + "=[^&]*", "x=y")), "required", "Required field '" + field + "' not specified");
        }
        ok(root, peer(root, "b", "to-a", "a"));
        assertEquals(List.of("10.20.0.0/24"), get(incoming).getList("items.destRange"));
        assertEquals("SUBNET_PEERING_ROUTE", get(incoming).getString("items[0].type"));
        assertEquals("us-central1", get(incoming).getString("items[0].nextHopRegion"));
        assertEquals(List.of("10.10.0.0/24"), get(incoming.replace("INCOMING", "OUTGOING")).getList("items.destRange"));

        Map<String, Object> route = get(root + "/global/routes").<Map<String, Object>>getList("items").stream()
                .filter(item -> "to-b".equals(item.get("nextHopPeering"))).findFirst().orElseThrow();
        assertTrue(route.get("name").toString().matches("peering-route-[0-9a-f]{16}"));
        assertEquals("10.20.0.0/24", route.get("destRange"));
        assertEquals("Auto generated route via peering [to-b].", route.get("description"));
        assertEquals(0, route.get("priority"));
        rejected(given().delete(root + "/global/routes/" + route.get("name")), "badRequest", "The auto-generated peering route cannot be deleted.");
        given().contentType("application/json").body(Map.of("name", route.get("name"), "network", "global/networks/a", "destRange", "10.99.0.0/24",
                "nextHopGateway", "global/gateways/default-internet-gateway")).post(root + "/global/routes")
                .then().statusCode(409).body("error.errors[0].reason", equalTo("alreadyExists"));
        assertEquals("to-b", get(root + "/global/routes/" + route.get("name")).getString("nextHopPeering"));

        // Subnet routes are global: the region must exist, but does not limit the list.
        ok(root, post(root + "/regions/us-east1/subnetworks", Map.of("name", "east", "network", "global/networks/b", "ipCidrRange", "10.21.0.0/24")));
        for (String region : List.of("us-central1", "us-east1", "europe-west1")) {
            assertEquals(Set.of("10.20.0.0/24", "10.21.0.0/24"),
                    Set.copyOf(get(incoming.replace("us-central1", region)).getList("items.destRange", String.class)));
        }
        rejected(given().get(incoming.replace("us-central1", "nope")), "invalid",
                "Invalid value for field 'region': 'nope'. The specified region is not a valid region.");
    }

    @Test
    void rangesStayOutOfTheAutoModeBlockButMayCoverAPeersSubnet() throws Exception {
        String root = networks();
        ok(root, post(root + "/global/networks", Map.of("name", "auto", "autoCreateSubnetworks", true)));
        for (String taken : List.of("10.255.0.0/16", "10.128.0.0/20", "10.0.0.0/8")) {
            String[] parts = taken.split("/");
            failsLater(root, range(root, "x", "network", "global/networks/auto", "address", parts[0], "prefixLength", Integer.parseInt(parts[1])),
                    "insert", 400, "UNSUPPORTED_OPERATION", "Invalid IP CIDR range: " + taken
                            + " conflicts with the range 10.128.0.0/9 that is allocated for auto subnet mode subnetworks.");
        }
        ok(root, range(root, "outside", "network", "global/networks/auto", "address", "10.50.0.0", "prefixLength", 24));
        ok(root, range(root, "custom", "address", "10.255.0.0"));

        peerBoth(root);
        ok(root, range(root, "over-peer", "address", "10.20.0.0", "prefixLength", 24));
    }

    @Test
    void publicSubnetRangesNeedAnImportAndAnExport() throws Exception {
        String root = networks();
        peerBoth(root);
        ok(root, subnet(root, "b", "public", "50.50.0.0/24"));
        String incoming = root + "/global/networks/a/listPeeringRoutes?direction=INCOMING&region=us-central1&peeringName=to-b";
        String outgoing = root + "/global/networks/b/listPeeringRoutes?direction=OUTGOING&region=us-central1&peeringName=to-a";
        assertEquals(List.of("10.20.0.0/24"), get(incoming).getList("items.destRange"));
        assertEquals(List.of("10.20.0.0/24"), get(outgoing).getList("items.destRange"));
        assertFalse(get(root + "/global/routes").getList("items.findAll { it.nextHopPeering == 'to-b' }.destRange").contains("50.50.0.0/24"));
        ok(root, update(root, "a", Map.of("name", "to-b", "importSubnetRoutesWithPublicIp", true)));
        assertEquals(2, get(incoming).getList("items").size());
        assertEquals(2, get(outgoing).getList("items").size());
        assertTrue(get(root + "/global/routes").getList("items.findAll { it.nextHopPeering == 'to-b' }.destRange").contains("50.50.0.0/24"));
    }

    @Test
    void peersCannotOverlap() throws Exception {
        String root = networks();
        network(root, "twin", "10.10.0.128/25");
        ok(root, peer(root, "a", "to-twin", "twin"));
        failsLater(root, peer(root, "twin", "to-a", "a"), "addPeering", 400, "UNSUPPORTED_OPERATION", "An IP range in the peer network "
                + "(10.10.0.0/24) overlaps with an IP range in the local network (10.10.0.128/25) allocated by resource ("
                + project(root) + "/regions/us-central1/subnetworks/twin).");
        assertNull(get(root + "/global/networks/twin").get("peerings"));
        assertEquals("INACTIVE", peering(root, "a").get("state"));
        assertTrue(peering(root, "a").get("stateDetails").toString().endsWith("]: Peer network tried to connect and failed."));
        ok(root, remove(root, "a", "to-twin"));

        peerBoth(root);
        failsLater(root, subnet(root, "a", "late", "10.20.0.0/20"), "insert", 400, "UNSUPPORTED_OPERATION",
                "New subnetwork IP range (10.20.0.0/20) overlaps with an active peer network (to-b).");
        failsLater(root, route(root, "hides", "10.20.0.0/25"), "insert", 400, "UNSUPPORTED_OPERATION", "10.20.0.0/25 hides the address space "
                + "of the peer network from peering (to-b). Cannot change the routing of packets destined for the peer network.");
        given().get(root + "/global/routes/hides").then().statusCode(404);
    }

    /**
     * Recorded from Compute Engine on 2026-12-29: the peer's route conflicts whether or not the two networks exchange
     * custom routes, and a tagged route or one to the internet gateway conflicts too. The VPC peering page ties the
     * conflict to importing the route and says tagged routes cannot be imported, which is not what the API does.
     */
    @Test
    void aSubnetCannotTakeInAStaticRouteOfAPeer() throws Exception {
        String root = networks();
        peerBoth(root);
        ok(root, routeIn(root, "b", "plain", "10.77.1.0/24"));
        ok(root, routeIn(root, "b", "tagged", "10.78.1.0/24", "tags", List.of("t")));
        String own = root + "/regions/us-central1/subnetworks/a";

        for (boolean exchanged : List.of(false, true)) {
            ok(root, update(root, "b", Map.of("name", "to-a", "exportCustomRoutes", exchanged)));
            ok(root, update(root, "a", Map.of("name", "to-b", "importCustomRoutes", exchanged)));
            for (String range : List.of("10.77.0.0/16", "10.77.1.0/24", "10.78.0.0/16")) {
                overlapsPeer(root, subnet(root, "a", "late", range), "insert", range);
            }
        }
        overlapsPeer(root, secondary(own, "10.77.0.0/16"), "compute.subnetworks.patch", "10.77.0.0/16");
        ok(root, routeIn(root, "b", "near", "10.10.1.0/24"));
        overlapsPeer(root, post(own + "/expandIpCidrRange", Map.of("ipCidrRange", "10.10.0.0/20")), "expandIpCidrRange", "10.10.0.0/20");

        ok(root, subnet(root, "a", "inside", "10.77.1.0/25"));
        ok(root, given().delete(root + "/regions/us-central1/subnetworks/inside"));
        ok(root, routeIn(root, "a", "same", "10.77.1.0/24"));
        overlapsPeer(root, subnet(root, "a", "late", "10.77.0.0/16"), "insert", "10.77.0.0/16");
        ok(root, given().delete(root + "/global/routes/same"));
        ok(root, remove(root, "a", "to-b"));
        ok(root, subnet(root, "a", "late", "10.77.0.0/16"));
    }

    @Test
    void aSubnetThatSharesItsRangeAllowsRoutesOfAPeerInside() throws Exception {
        String root = networks();
        peerBoth(root);
        ok(root, routeIn(root, "b", "before", "10.77.1.0/24"));
        ok(root, post(root + "/regions/us-central1/subnetworks", Map.of("name", "open", "network", "global/networks/a",
                "ipCidrRange", "10.77.0.0/16", "allowSubnetCidrRoutesOverlap", true)));
        ok(root, routeIn(root, "b", "after", "10.77.2.0/24"));
        failsLater(root, subnet(root, "b", "twin", "10.77.3.0/24"), "insert", 400, "UNSUPPORTED_OPERATION",
                "New subnetwork IP range (10.77.3.0/24) overlaps with an active peer network (to-a).");

        ok(root, remove(root, "a", "to-b"));
        ok(root, remove(root, "b", "to-a"));
        peerBoth(root);
        ok(root, remove(root, "a", "to-b"));
        ok(root, remove(root, "b", "to-a"));
        ok(root, peer(root, "b", "to-a", "a"));
        ok(root, peer(root, "a", "to-b", "b"));
    }

    @Test
    void aSubnetKeepsSharingItsRangeWhileItHoldsARouteOfAPeer() throws Exception {
        String root = networks();
        String open = root + "/regions/us-central1/subnetworks/open";
        ok(root, subnet(root, "a", "open", "10.77.0.0/16"));
        ok(root, peer(root, "a", "to-b", "b"));
        ok(root, routeIn(root, "b", "inside", "10.77.1.0/24"));
        ok(root, overlap(open, true));
        ok(root, overlap(open, false));
        ok(root, overlap(open, true));

        ok(root, peer(root, "b", "to-a", "a"));
        failsLater(root, overlap(open, false), "compute.subnetworks.patch", 400, "INVALID_USAGE",
                "Subnetwork secondary ranges: 10.77.0.0/16 conflict with user created route.");
        assertTrue(get(open).getBoolean("allowSubnetCidrRoutesOverlap"));
        ok(root, given().delete(root + "/global/routes/inside"));
        ok(root, routeIn(root, "b", "around", "10.76.0.0/14"));
        ok(root, overlap(open, false));
        assertFalse(get(open).getBoolean("allowSubnetCidrRoutesOverlap"));
    }

    private Response overlap(String subnet, boolean allowed) {
        return given().contentType("application/json").body(Map.of("fingerprint", get(subnet).getString("fingerprint"),
                "allowSubnetCidrRoutesOverlap", allowed)).patch(subnet);
    }

    @Test
    void networksCannotConnectWhileASubnetHoldsARouteOfTheOther() throws Exception {
        String root = networks();
        ok(root, subnet(root, "a", "wide", "10.77.0.0/16"));
        ok(root, routeIn(root, "b", "inside", "10.77.1.0/24"));
        ok(root, peer(root, "a", "to-b", "b"));
        failsLater(root, peer(root, "b", "to-a", "a"), "addPeering", 400, "UNSUPPORTED_OPERATION", "An IP range in the peer network "
                + "(10.77.0.0/16) overlaps with an IP range in the local network (10.77.1.0/24) allocated by resource ("
                + project(root) + "/global/routes/inside).");
        assertNull(get(root + "/global/networks/b").get("peerings"));
        assertEquals("INACTIVE", peering(root, "a").get("state"));
        assertTrue(peering(root, "a").get("stateDetails").toString().endsWith("]: Peer network tried to connect and failed."));
        ok(root, remove(root, "a", "to-b"));

        ok(root, peer(root, "b", "to-a", "a"));
        failsLater(root, peer(root, "a", "to-b", "b"), "addPeering", 400, "UNSUPPORTED_OPERATION", "An IP range in the peer network "
                + "(10.77.1.0/24) overlaps with an IP range in the local network (10.77.0.0/16) allocated by resource ("
                + project(root) + "/regions/us-central1/subnetworks/wide).");
        ok(root, given().delete(root + "/global/routes/inside"));
        ok(root, peer(root, "a", "to-b", "b"));
        assertEquals("ACTIVE", peering(root, "b").get("state"));
    }

    private Response routeIn(String root, String network, String name, String range, Object... fields) {
        Map<String, Object> body = new HashMap<>(Map.of("name", name, "network", "global/networks/" + network, "destRange", range,
                "nextHopGateway", "global/gateways/default-internet-gateway"));
        for (int i = 0; i < fields.length; i += 2) {
            body.put((String) fields[i], fields[i + 1]);
        }
        return post(root + "/global/routes", body);
    }

    private Response secondary(String subnet, String range) {
        return given().contentType("application/json").body(Map.of("fingerprint", get(subnet).getString("fingerprint"),
                "secondaryIpRanges", List.of(Map.of("rangeName", "extra", "ipCidrRange", range)))).patch(subnet);
    }

    private void overlapsPeer(String root, Response response, String type, String range) throws Exception {
        failsLater(root, response, type, 400, "UNSUPPORTED_OPERATION",
                "New subnetwork IP range (" + range + ") overlaps with an active peer network (to-b).");
    }

    @Test
    void aWaitingPeeringDoesNotBlockTheOtherNetworksRanges() throws Exception {
        String root = networks();
        ok(root, peer(root, "a", "to-b", "b"));
        ok(root, route(root, "over", "10.20.0.0/25"));
        ok(root, subnet(root, "a", "same", "10.20.0.128/25"));
        ok(root, routeIn(root, "b", "far", "10.77.1.0/24"));
        ok(root, subnet(root, "a", "around", "10.77.0.0/16"));
    }

    @Test
    void aDeletedNetworkTakesItsPeeringsAlong() throws Exception {
        String root = networks();
        peerBoth(root);
        ok(root, given().delete(root + "/regions/us-central1/subnetworks/a"));
        ok(root, given().delete(root + "/global/networks/a"));
        given().get(root + "/global/networks/a").then().statusCode(404);
        assertEquals("INACTIVE", peering(root, "b").get("state"));
        assertTrue(peering(root, "b").get("stateDetails").toString().endsWith("]: Peer network tried to connect and failed."));
    }

    @Test
    void peersShowAChangedMtu() throws Exception {
        String root = networks();
        peerBoth(root);
        assertNull(peering(root, "b").get("peerMtu"));
        ok(root, given().contentType("application/json").body(Map.of("mtu", 1500)).patch(root + "/global/networks/a"));
        assertEquals(1500, peering(root, "b").get("peerMtu"));
        assertNull(peering(root, "a").get("peerMtu"));
    }

    @Test
    void refusedPeerings() throws Exception {
        String root = networks();
        String add = root + "/global/networks/a/addPeering";
        rejected(post(add, Map.of()), "required", "Required field 'peerNetwork' not specified");
        rejected(post(add, Map.of("networkPeering", Map.of("network", "global/networks/b"))), "required", "Required field 'name' not specified");
        rejected(peer(root, "a", "Bad_Name", "b"), "invalid", "Invalid value for field 'networkPeering.name': 'Bad_Name'. "
                + "Must be a match of regex '(?:[a-z](?:[-a-z0-9]{0,61}[a-z0-9])?)'");
        rejected(peer(root, "a", "self", "a"), "badRequest", "A network cannot create a peering with itself. Select another network to peer with.");
        rejected(peer(root, "a", "to-b", "b", "exchangeSubnetRoutes", false), "badRequest", "Only full mesh configuration across peered networks "
                + "is supported currently (autoCreateRoutes/exchangeSubnetRoutes must be set to true in the API request).");
        ok(root, peer(root, "a", "to-b", "b"));
        ok(root, peer(root, "a", "to-b", "b"));
        assertEquals(1, get(root + "/global/networks/a").getList("peerings").size());
        rejected(peer(root, "a", "again", "b"), "badRequest", "There is already a peering (to-b) with the same network. Select another network.");
        ok(root, peer(root, "a", "nowhere", "missing"));
        rejected(peer(root, "a", "nowhere", "other"), "badRequest", "There is already a peering with the same name. Enter a different name.");
        String none = "There is no peering (none) for the network (GLOBAL:global/PROJECT:";
        for (Response response : List.of(remove(root, "a", "none"), update(root, "a", Map.of("name", "none")))) {
            response.then().statusCode(400).body("error.errors[0].reason", equalTo("badRequest"));
            assertTrue(response.jsonPath().getString("error.message").startsWith(none));
        }
        rejected(given().contentType("application/json").body(Map.of()).patch(root + "/global/networks/a/updatePeering"), "badRequest",
                "A network peering update request is missing network peering information.");
        given().contentType("application/json").body(Map.of("networkPeering", Map.of("name", "to-b")))
                .post(root + "/global/networks/a/updatePeering").then().statusCode(501);
    }

    @Test
    void rangesAreReservedInANetwork() throws Exception {
        String root = networks();
        ok(root, range(root, "chosen", "labels", Map.of("k", "v")));
        JsonPath chosen = get(root + "/global/addresses/chosen");
        assertEquals("INTERNAL", chosen.getString("addressType"));
        assertEquals("VPC_PEERING", chosen.getString("purpose"));
        assertEquals("RESERVED", chosen.getString("status"));
        assertEquals("PREMIUM", chosen.getString("networkTier"));
        assertEquals("", chosen.getString("description"));
        assertEquals(16, chosen.getInt("prefixLength"));
        assertEquals(LINK + project(root) + "/global/networks/a", chosen.getString("network"));
        assertNull(chosen.get("labels"));
        assertNull(chosen.get("ipVersion"));
        // The chosen range is free, so the next one differs and neither holds the network's subnet.
        ok(root, range(root, "next"));
        assertFalse(List.of("10.10.0.0", chosen.getString("address")).contains(get(root + "/global/addresses/next").getString("address")));

        ok(root, range(root, "fixed", "address", "10.60.0.0"));
        assertEquals("10.60.0.0", get(root + "/global/addresses/fixed").getString("address"));
        given().delete(root + "/global/networks/a");
        assertEquals("a", get(root + "/global/networks/a").getString("name"));
        ok(root, given().delete(root + "/global/addresses/fixed"));
        ok(root, range(root, "fixed", "address", "10.60.0.0"));
    }

    @Test
    void reservedRangesKeepTheirSpace() throws Exception {
        String root = networks();
        ok(root, range(root, "held", "address", "10.60.0.0"));
        String conflict = "Invalid IP CIDR range: %s conflicts with IP range %s that was allocated by resource " + project(root) + "/%s.";
        failsLater(root, range(root, "x", "address", "10.60.4.0", "prefixLength", 24), "insert", 400, "UNSUPPORTED_OPERATION",
                String.format(conflict, "10.60.4.0/24", "10.60.0.0/16", "global/addresses/held"));
        failsLater(root, range(root, "x", "address", "10.10.0.0"), "insert", 400, "UNSUPPORTED_OPERATION",
                String.format(conflict, "10.10.0.0/16", "10.10.0.0/24", "regions/us-central1/subnetworks/a"));
        ok(root, route(root, "static", "10.90.1.0/24"));
        failsLater(root, range(root, "x", "address", "10.90.0.0"), "insert", 400, "UNSUPPORTED_OPERATION", "Invalid IP CIDR range: 10.90.0.0/16 "
                + "is hidden by destination range 10.90.1.0/24 of route " + project(root) + "/global/routes/static.");
        failsLater(root, subnet(root, "a", "late", "10.60.1.0/24"), "insert", 400, "INVALID_USAGE",
                "Invalid IPCidrRange: 10.60.1.0/24 conflicts with reserved IP range '10.60.0.0/16'.");
        failsLater(root, route(root, "inside", "10.60.1.0/24"), "insert", 400, "UNSUPPORTED_OPERATION",
                "10.60.1.0/24 hides the reserved IP range (10.60.0.0/16).");
        // Another network is not affected.
        ok(root, subnet(root, "b", "elsewhere", "10.60.1.0/24"));
        failsLater(root, range(root, "x", "prefixLength", 8), "insert", 400, "UNSUPPORTED_OPERATION", "Failed to find a range for the request.");
    }

    @Test
    void refusedRanges() throws Exception {
        String root = networks();
        invalid(range(root, "x", "prefixLength", null), "prefixLength", "0", SPECIFY);
        for (int prefix : new int[]{0, 7, 31}) {
            invalid(range(root, "x", "prefixLength", prefix), "prefixLength", String.valueOf(prefix),
                    "The given prefix_length value is invalid, choose a value from 8 to 30.");
        }
        invalid(range(root, "x", "address", "10.60.0.5"), "address", "10.60.0.5",
                "The field is not a valid IP address or does not match the given prefix length");
        invalid(range(root, "x", "address", "nope"), "address", "nope", "Must be a valid IP address.");
        invalid(range(root, "x", "network", null), "network", "", SPECIFY);
        invalid(range(root, "x", "purpose", null), "purpose", "UNSPECIFIED_PURPOSE", SPECIFY);
        invalid(range(root, "x", "purpose", "GCE_ENDPOINT"), "purpose", "GCE_ENDPOINT", "The given purpose cannot be set on Global Internal "
                + "Addresses. Please check if the address you are trying to reserve should be a regional address or an external address.");
        invalid(range(root, "x", "subnetwork", "regions/us-central1/subnetworks/a"), "subnetwork", "regions/us-central1/subnetworks/a",
                "The field cannot be specified for reserving internal IP Addresses. Please unset the field and retry the operation.");
        range(root, "x", "network", "global/networks/missing").then().statusCode(404)
                .body("error.message", equalTo("The resource '" + project(root) + "/global/networks/missing' was not found"));
        invalid(post(root + "/regions/us-central1/addresses", Map.of("name", "x", "addressType", "INTERNAL", "purpose", "VPC_PEERING",
                "network", "global/networks/a", "prefixLength", 16)), "purpose", "VPC_PEERING",
                "The type/purpose values are invalid for subnetwork address.");
    }
}
