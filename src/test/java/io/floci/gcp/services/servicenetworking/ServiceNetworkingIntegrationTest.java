package io.floci.gcp.services.servicenetworking;

import io.floci.gcp.core.common.ProjectNumbers;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.json.JsonPath;
import io.restassured.response.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.startsWith;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Private services connections, checked against answers recorded from the Service Networking API. */
@QuarkusTest
class ServiceNetworkingIntegrationTest {
    private static final String API = "/v1/services/servicenetworking.googleapis.com/connections";
    private static final String PEERING = "servicenetworking-googleapis-com";

    private static final String TOO_SMALL = "Service 'servicenetworking.googleapis.com' requires at least one allocated range to have minimal "
            + "size; please make sure at least one allocated range will have prefix length at most '24'.";

    private String project;
    private String compute;
    private String network;

    @BeforeEach
    void network() throws Exception {
        project = "sn-" + UUID.randomUUID().toString().substring(0, 20);
        compute = "/compute/v1/projects/" + project + "/global/";
        network = "projects/" + ProjectNumbers.of(project) + "/global/networks/net";
        settled(post(compute + "networks", Map.of("name", "net", "autoCreateSubnetworks", false)));
        range("first", 16);
        range("second", 20);
        range("small", 28);
    }

    private void range(String name, int prefix) throws Exception {
        settled(post(compute + "addresses", Map.of("name", name, "addressType", "INTERNAL", "purpose", "VPC_PEERING",
                "network", "global/networks/net", "prefixLength", prefix)));
    }

    private static Response post(String path, Object body) {
        return given().contentType("application/json").body(body).post(path);
    }

    private static void settled(Response response) throws Exception {
        String link = response.then().statusCode(200).extract().jsonPath().getString("selfLink");
        for (int i = 0; i < 100; i++) {
            JsonPath operation = given().get(link.substring(link.indexOf("/compute/v1/"))).jsonPath();
            if ("DONE".equals(operation.getString("status"))) {
                assertNull(operation.get("error"));
                return;
            }
            Thread.sleep(10);
        }
        throw new AssertionError("Compute operation did not finish");
    }

    private static Map<String, Object> body(String network, String... ranges) {
        return new HashMap<>(Map.of("network", network, "reservedPeeringRanges", List.of(ranges)));
    }

    private static JsonPath operation(Response response) {
        String name = response.then().statusCode(200).extract().jsonPath().getString("name");
        assertNull(response.jsonPath().get("done"));
        JsonPath finished = given().get("/v1/" + name).then().statusCode(200).body("name", equalTo(name)).extract().jsonPath();
        assertTrue(finished.getBoolean("done"));
        return finished;
    }

    private void connected(Response response, String... ranges) {
        JsonPath finished = operation(response);
        assertNull(finished.get("error"));
        assertEquals("type.googleapis.com/google.cloud.servicenetworking.v1.Connection", finished.getString("response.'@type'"));
        assertEquals(network, finished.getString("response.network"));
        assertEquals(List.of(ranges), finished.getList("response.reservedPeeringRanges"));
        assertEquals(PEERING, finished.getString("response.peering"));
    }

    private static void refused(Response response, String reason, String message) {
        JsonPath finished = operation(response);
        assertNull(finished.get("response"));
        assertEquals(9, finished.getInt("error.code"));
        assertEquals(reason, finished.getString("error.details[0].reason"));
        assertEquals(message, finished.getString("error.message"));
    }

    private Response patch(String query, String... ranges) {
        return given().contentType("application/json").body(body(network, ranges)).patch(API + "/-" + query);
    }

    private List<String> listed() {
        return given().queryParam("network", network).get(API).then().statusCode(200).extract().jsonPath()
                .getList("connections.reservedPeeringRanges.flatten()");
    }

    private Map<String, Object> peering() {
        return given().get(compute + "networks/net").then().statusCode(200).extract().jsonPath().getMap("peerings[0]");
    }

    @Test
    void connectionPeersTheNetworkUntilItIsDeleted() throws Exception {
        given().queryParam("network", network).get(API).then().statusCode(200).body("size()", equalTo(0));
        Response created = post(API, body(network, "first"));
        created.then().body("name", startsWith("operations/pssn.p24-" + ProjectNumbers.of(project) + "-"));
        connected(created, "first");
        given().queryParam("network", "projects/" + project + "/global/networks/net").get(API).then().statusCode(200)
                .body("connections.size()", equalTo(1)).body("connections[0].network", equalTo(network))
                .body("connections[0].service", equalTo("services/servicenetworking.googleapis.com"))
                .body("connections[0].peering", equalTo(PEERING)).body("connections[0].reservedPeeringRanges", equalTo(List.of("first")));

        Map<String, Object> peering = peering();
        assertEquals(PEERING, peering.get("name"));
        assertEquals("ACTIVE", peering.get("state"));
        assertEquals(false, peering.get("exportSubnetRoutesWithPublicIp"));
        assertTrue(peering.get("network").toString().endsWith("-tp/global/networks/servicenetworking"));
        settled(given().contentType("application/json").body(Map.of("networkPeering", Map.of("name", PEERING, "exportCustomRoutes", true)))
                .patch(compute + "networks/net/updatePeering"));
        assertTrue(given().get(compute + "networks/net").jsonPath()
                .getBoolean("peerings[0].connectionStatus.trafficConfiguration.exportCustomRoutesToPeer"));

        // Google works from the network in the body and ignores the name in the path.
        Response deleted = post(API + "/any-name", Map.of("consumerNetwork", network));
        deleted.then().body("name", startsWith("operations/dcf.p40-"));
        assertEquals("type.googleapis.com/google.protobuf.Empty", operation(deleted).getString("response.'@type'"));
        given().queryParam("network", network).get(API).then().statusCode(200).body("size()", equalTo(0));
        assertNull(given().get(compute + "networks/net").jsonPath().get("peerings"));
        post(API + "/" + PEERING, Map.of("consumerNetwork", network)).then().statusCode(404)
                .body("error.message", equalTo("Producer tenant project not found for service: 'servicenetworking.googleapis.com' "
                        + "consumer network '" + network + "'."))
                .body("error.details[0].reason", equalTo("SN_PRODUCER_TENANT_PROJECT_NOT_FOUND"));
    }

    @Test
    void rangesChangeThroughAnUpdate() {
        connected(post(API, body(network, "first")), "first");
        connected(post(API, body(network, "first")), "first");
        JsonPath unchanged = operation(post(API, body(network)));
        assertEquals(PEERING, unchanged.getString("response.peering"));
        assertNull(unchanged.get("response.reservedPeeringRanges"));
        assertEquals(List.of("first"), listed());
        refused(post(API, body(network, "second")), "FLOW_SN_PF_UPDATE_PEERING_MODIFY_RANGE_IN_CREATE",
                "Cannot modify allocated ranges in CreateConnection. Please use UpdateConnection. Existing allocated IP ranges: [first]. "
                        + "To update to a new range or reconnect after deleting the VPC peering, please use UpdateConnection with the force "
                        + "flag set (e.g. 'gcloud services vpc-peerings update --ranges=<NEW_RANGE> --force').");
        connected(patch("", "first", "second"), "first", "second");
        refused(patch("", "second"), "FLOW_SN_PF_UPDATE_PEERING_NEEDS_FORCE_TO_REMOVE_PREVIOUSLY_ALLOCATED_RANGE",
                "Please set force field to true to remove any previously allocated range.");
        assertEquals(List.of("first", "second"), listed());
        for (String query : List.of("", "?force=true")) {
            refused(patch(query), "FLOW_SN_PF_SERVICE_REQUIRED_MINIMUM_SIZED_RANGE", TOO_SMALL);
            refused(patch(query, "none"), "FLOW_SN_PF_ALLOCATED_RANGE_NOT_IN_NETWORK", "Allocated IP range 'none' not found in network.");
        }
        connected(patch("?force=true&updateMask=nope", "second"), "second");
        assertEquals(List.of("second"), listed());
    }

    @Test
    void rangesMustBeReservedAndLargeEnough() {
        refused(post(API, body(network)), "FLOW_SN_PF_UPDATE_PEERING_NEEDS_VALID_RANGE", "Must provide at least one valid allocated range "
                + "having prefix length at most 24 when connecting to service 'servicenetworking.googleapis.com'.");
        refused(post(API, body(network, "small")), "FLOW_SN_PF_SERVICE_REQUIRED_MINIMUM_SIZED_RANGE", TOO_SMALL);
        refused(post(API, body(network, "none")), "FLOW_SN_PF_ALLOCATED_RANGE_NOT_IN_NETWORK", "Allocated IP range 'none' not found in network.");
        refused(post(API, body(network + "-missing", "first")),
                "FLOW_SN_PF_ALLOCATED_RANGE_NOT_IN_NETWORK", "Allocated IP range 'first' not found in network.");
        assertNull(given().get(compute + "networks/net").jsonPath().get("peerings"));
    }

    @Test
    void connectionOutlivesItsRangeButNotItsPeering() throws Exception {
        connected(post(API, body(network, "first")), "first");
        settled(given().delete(compute + "addresses/first"));
        assertEquals(List.of("first"), listed());
        refused(patch("", "first", "second"), "FLOW_SN_PF_ALLOCATED_RANGE_NOT_IN_NETWORK", "Allocated IP range 'first' not found in network.");
        settled(post(compute + "networks/net/removePeering", Map.of("name", PEERING)));
        given().queryParam("network", network).get(API).then().statusCode(200).body("size()", equalTo(0));
    }

    @Test
    void aRemovedPeeringComesBackWithTheSameRanges() throws Exception {
        connected(post(API, body(network, "first")), "first");
        settled(post(compute + "networks/net/removePeering", Map.of("name", PEERING)));
        refused(post(API, body(network, "second")), "FLOW_SN_PF_UPDATE_PEERING_MODIFY_RANGE_IN_CREATE",
                "Cannot modify allocated ranges in CreateConnection. Please use UpdateConnection. Existing allocated IP ranges: [first]. "
                        + "To update to a new range or reconnect after deleting the VPC peering, please use UpdateConnection with the force "
                        + "flag set (e.g. 'gcloud services vpc-peerings update --ranges=<NEW_RANGE> --force').");
        assertNull(peering());
        connected(post(API, body(network, "first")), "first");
        assertEquals("ACTIVE", peering().get("state"));
        settled(post(compute + "networks/net/removePeering", Map.of("name", PEERING)));
        connected(patch("?force=true", "second"), "second");
        assertEquals("ACTIVE", peering().get("state"));
        assertEquals(List.of("second"), listed());
    }

    @Test
    void connectionGoesWithItsNetwork() throws Exception {
        connected(post(API, body(network, "first")), "first");
        for (String range : List.of("first", "second", "small")) {
            settled(given().delete(compute + "addresses/" + range));
        }
        settled(given().delete(compute + "networks/net"));
        given().queryParam("network", network).get(API).then().statusCode(200).body("size()", equalTo(0));
        settled(post(compute + "networks", Map.of("name", "net", "autoCreateSubnetworks", false)));
        given().queryParam("network", network).get(API).then().statusCode(200).body("size()", equalTo(0));
    }

    @Test
    void refusedRequests() {
        for (Response response : List.of(given().get(API), post(API, Map.of()), post(API + "/x", Map.of()))) {
            response.then().statusCode(400).body("error.status", equalTo("INVALID_ARGUMENT"))
                    .body("error.message", equalTo("Invalid resource field value in the request."))
                    .body("error.details[0].reason", equalTo("RESOURCE_PROJECT_INVALID"));
        }
        given().queryParam("network", "nope").get(API).then().statusCode(403)
                .body("error.message", equalTo("Permission denied on resource project nope."));
        post("/v1/services/nope.googleapis.com/connections", body(network, "first")).then().statusCode(400)
                .body("error.message", equalTo("Peering service \"nope.googleapis.com\" not found."));
        given().get("/v1/operations/pssn.p24-1-none").then().statusCode(404)
                .body("error.message", equalTo("Could not find container for operation p24-1-none."));
        post(API, Map.of("network", network, "reservedPeeringRanges", "first")).then().statusCode(400);
    }
}
