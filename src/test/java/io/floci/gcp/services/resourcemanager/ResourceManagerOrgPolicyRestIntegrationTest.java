package io.floci.gcp.services.resourcemanager;

import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;

@QuarkusTest
class ResourceManagerOrgPolicyRestIntegrationTest {

    private static final String SKIP_NETWORK = "constraints/compute.skipDefaultNetworkCreation";

    private static void post(String project, String method, String body) {
        given().urlEncodingEnabled(false).contentType("application/json").body(body)
                .when().post("/v1/projects/" + project + ":" + method)
                .then().statusCode(200);
    }

    @Test
    void setThenGetReadsBackTheStoredPolicy() {
        String project = "crm-orgpolicy-roundtrip";

        String etag = given().urlEncodingEnabled(false).contentType("application/json")
                .body("{\"policy\":{\"constraint\":\"" + SKIP_NETWORK + "\",\"booleanPolicy\":{\"enforced\":true}}}")
                .when().post("/v1/projects/" + project + ":setOrgPolicy")
                .then().statusCode(200)
                .body("constraint", equalTo(SKIP_NETWORK))
                .body("booleanPolicy.enforced", equalTo(true))
                .body("etag", notNullValue())
                .body("updateTime", notNullValue())
                .extract().path("etag");

        given().urlEncodingEnabled(false).contentType("application/json")
                .body("{\"constraint\":\"" + SKIP_NETWORK + "\"}")
                .when().post("/v1/projects/" + project + ":getOrgPolicy")
                .then().statusCode(200)
                .body("constraint", equalTo(SKIP_NETWORK))
                .body("booleanPolicy.enforced", equalTo(true))
                .body("etag", equalTo(etag));
    }

    @Test
    void listPolicyValuesSurviveTheRoundTrip() {
        String project = "crm-orgpolicy-listpolicy";
        String constraint = "constraints/compute.trustedImageProjects";

        given().urlEncodingEnabled(false).contentType("application/json")
                .body("{\"policy\":{\"constraint\":\"" + constraint + "\",\"listPolicy\":"
                        + "{\"allowedValues\":[\"projects/a\",\"projects/b\"],\"inheritFromParent\":true}}}")
                .when().post("/v1/projects/" + project + ":setOrgPolicy")
                .then().statusCode(200);

        given().urlEncodingEnabled(false).contentType("application/json")
                .body("{\"constraint\":\"" + constraint + "\"}")
                .when().post("/v1/projects/" + project + ":getOrgPolicy")
                .then().statusCode(200)
                .body("listPolicy.allowedValues", contains("projects/a", "projects/b"))
                .body("listPolicy.inheritFromParent", equalTo(true));
    }

    @Test
    void getOfAConstraintWithoutAPolicyReturnsTheConstraintAndTheUnsetEtag() {
        given().urlEncodingEnabled(false).contentType("application/json")
                .body("{\"constraint\":\"" + SKIP_NETWORK + "\"}")
                .when().post("/v1/projects/crm-orgpolicy-unset:getOrgPolicy")
                .then().statusCode(200)
                .body("constraint", equalTo(SKIP_NETWORK))
                .body("etag", equalTo("BwVUSr8Q7Ng="))
                .body("booleanPolicy", nullValue());
    }

    @Test
    void listReturnsTheProjectPoliciesAndClearRemovesOne() {
        String project = "crm-orgpolicy-list";
        String serialPort = "constraints/compute.disableSerialPortAccess";

        post(project, "setOrgPolicy", "{\"policy\":{\"constraint\":\"" + SKIP_NETWORK
                + "\",\"booleanPolicy\":{\"enforced\":true}}}");
        post(project, "setOrgPolicy", "{\"policy\":{\"constraint\":\"" + serialPort
                + "\",\"booleanPolicy\":{\"enforced\":true}}}");

        given().urlEncodingEnabled(false).contentType("application/json").body("{}")
                .when().post("/v1/projects/" + project + ":listOrgPolicies")
                .then().statusCode(200)
                .body("policies", hasSize(2))
                .body("policies.constraint", contains(serialPort, SKIP_NETWORK));

        given().urlEncodingEnabled(false).contentType("application/json")
                .body("{\"constraint\":\"" + SKIP_NETWORK + "\"}")
                .when().post("/v1/projects/" + project + ":clearOrgPolicy")
                .then().statusCode(200);

        given().urlEncodingEnabled(false).contentType("application/json").body("{}")
                .when().post("/v1/projects/" + project + ":listOrgPolicies")
                .then().statusCode(200)
                .body("policies", hasSize(1))
                .body("policies[0].constraint", equalTo(serialPort));

        given().urlEncodingEnabled(false).contentType("application/json")
                .body("{\"constraint\":\"" + SKIP_NETWORK + "\"}")
                .when().post("/v1/projects/" + project + ":getOrgPolicy")
                .then().statusCode(200)
                .body("booleanPolicy", nullValue());
    }

    @Test
    void listForAProjectWithoutPoliciesIsEmpty() {
        given().urlEncodingEnabled(false).contentType("application/json").body("{}")
                .when().post("/v1/projects/crm-orgpolicy-empty:listOrgPolicies")
                .then().statusCode(200)
                .body("policies", nullValue())
                .body("nextPageToken", nullValue());
    }

    @Test
    void policiesAreScopedToTheirProject() {
        post("crm-orgpolicy-scope-a", "setOrgPolicy", "{\"policy\":{\"constraint\":\"" + SKIP_NETWORK
                + "\",\"booleanPolicy\":{\"enforced\":true}}}");

        given().urlEncodingEnabled(false).contentType("application/json")
                .body("{\"constraint\":\"" + SKIP_NETWORK + "\"}")
                .when().post("/v1/projects/crm-orgpolicy-scope-b:getOrgPolicy")
                .then().statusCode(200)
                .body("booleanPolicy", nullValue());
    }

    @Test
    void aRequestWithoutAConstraintIsRefused() {
        given().urlEncodingEnabled(false).contentType("application/json")
                .body("{\"policy\":{\"booleanPolicy\":{\"enforced\":true}}}")
                .when().post("/v1/projects/crm-orgpolicy-invalid:setOrgPolicy")
                .then().statusCode(400).body("error.status", equalTo("INVALID_ARGUMENT"));

        given().urlEncodingEnabled(false).contentType("application/json").body("{}")
                .when().post("/v1/projects/crm-orgpolicy-invalid:getOrgPolicy")
                .then().statusCode(400).body("error.status", equalTo("INVALID_ARGUMENT"));

        given().urlEncodingEnabled(false).contentType("application/json").body("{}")
                .when().post("/v1/projects/crm-orgpolicy-invalid:clearOrgPolicy")
                .then().statusCode(400).body("error.status", equalTo("INVALID_ARGUMENT"));
    }

    @Test
    void aConstraintNameOutsideTheApiFormIsRefused() {
        String base = "/v1/projects/crm-orgpolicy-names";
        for (String constraint : List.of("compute.skipDefaultNetworkCreation", "constraints/x", "constraints/a.b.c",
                "constraints/a_b.c", "constraints/a.b/c", "constraints/.b", "constraints/a.", "constraints/a.b ")) {
            String named = "{\"constraint\":\"" + constraint + "\"}";
            Map<String, String> bodies = Map.of("getOrgPolicy", named, "clearOrgPolicy", named, "setOrgPolicy",
                    "{\"policy\":{\"constraint\":\"" + constraint + "\",\"booleanPolicy\":{\"enforced\":true}}}");
            bodies.forEach((method, body) -> given().urlEncodingEnabled(false).contentType("application/json").body(body)
                    .when().post(base + ":" + method)
                    .then().statusCode(400)
                    .body("error.status", equalTo("INVALID_ARGUMENT"))
                    .body("error.message", equalTo(constraint + " constraint must be of the form: "
                            + "constraints/[service].[constraint name], e.g. constraints/serviceuser.services"))
                    .body("error.details[0].reason", equalTo("INVALID_CONSTRAINT_NAME"))
                    .body("error.details[0].domain", equalTo("orgpolicy.googleapis.com")));
        }
        post("crm-orgpolicy-names", "getOrgPolicy", "{\"constraint\":\"constraints/custom.myRule\"}");
    }

    @Test
    void aStaleEtagNeitherReplacesNorClearsThePolicy() {
        String project = "crm-orgpolicy-etag";
        String set = "{\"policy\":{\"constraint\":\"" + SKIP_NETWORK + "\",\"booleanPolicy\":{\"enforced\":true}";
        String stale = given().urlEncodingEnabled(false).contentType("application/json").body(set + "}}")
                .when().post("/v1/projects/" + project + ":setOrgPolicy")
                .then().statusCode(200).extract().path("etag");
        String current = given().urlEncodingEnabled(false).contentType("application/json")
                .body(set + ",\"etag\":\"" + stale + "\"}}")
                .when().post("/v1/projects/" + project + ":setOrgPolicy")
                .then().statusCode(200).extract().path("etag");

        given().urlEncodingEnabled(false).contentType("application/json")
                .body(set + ",\"etag\":\"" + stale + "\"}}")
                .when().post("/v1/projects/" + project + ":setOrgPolicy")
                .then().statusCode(409).body("error.status", equalTo("ABORTED"));
        given().urlEncodingEnabled(false).contentType("application/json")
                .body("{\"constraint\":\"" + SKIP_NETWORK + "\",\"etag\":\"" + stale + "\"}")
                .when().post("/v1/projects/" + project + ":clearOrgPolicy")
                .then().statusCode(409).body("error.status", equalTo("ABORTED"));
        given().urlEncodingEnabled(false).contentType("application/json")
                .body("{\"constraint\":\"" + SKIP_NETWORK + "\"}")
                .when().post("/v1/projects/" + project + ":getOrgPolicy")
                .then().statusCode(200).body("etag", equalTo(current));

        given().urlEncodingEnabled(false).contentType("application/json")
                .body("{\"constraint\":\"" + SKIP_NETWORK + "\",\"etag\":\"" + current + "\"}")
                .when().post("/v1/projects/" + project + ":clearOrgPolicy")
                .then().statusCode(200);
    }

    @Test
    void aPolicyWithTwoPolicyTypesIsRefused() {
        given().urlEncodingEnabled(false).contentType("application/json")
                .body("{\"policy\":{\"constraint\":\"" + SKIP_NETWORK
                        + "\",\"booleanPolicy\":{\"enforced\":true},\"listPolicy\":{}}}")
                .when().post("/v1/projects/crm-orgpolicy-shape:setOrgPolicy")
                .then().statusCode(400).body("error.status", equalTo("INVALID_ARGUMENT"));
    }

    @Test
    void theMethodsAreNotReadableWithGet() {
        String base = "/v1/projects/crm-orgpolicy-get";

        given().urlEncodingEnabled(false).when().get(base + ":setOrgPolicy").then().statusCode(405);
        given().urlEncodingEnabled(false).when().get(base + ":getOrgPolicy").then().statusCode(405);
        given().urlEncodingEnabled(false).when().get(base + ":listOrgPolicies").then().statusCode(405);
        given().urlEncodingEnabled(false).when().get(base + ":clearOrgPolicy").then().statusCode(405);
    }
}
