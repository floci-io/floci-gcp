package io.floci.gcp.services.clouddns;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.Test;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.matchesPattern;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;

@QuarkusTest
class CloudDnsRestIntegrationTest {

    private static final String JSON = "application/json";

    private static String zones(String project) {
        return "/dns/v1/projects/" + project + "/managedZones";
    }

    private static String createZone(String project, String name, String dnsName) {
        return given().contentType(JSON)
                .body("{\"name\":\"%s\",\"dnsName\":\"%s\",\"description\":\"test zone\"}".formatted(name, dnsName))
                .when().post(zones(project))
                .then().statusCode(200)
                .extract().path("id");
    }

    private static String rrset(String name, String type, int ttl, String... rrdatas) {
        StringBuilder values = new StringBuilder();
        for (String rrdata : rrdatas) {
            values.append(values.isEmpty() ? "" : ",").append('"').append(rrdata.replace("\"", "\\\"")).append('"');
        }
        return "{\"name\":\"%s\",\"type\":\"%s\",\"ttl\":%d,\"rrdatas\":[%s]}".formatted(name, type, ttl, values);
    }

    private static ValidatableResponse change(String project, String zone, String additions, String deletions,
                                              int status) {
        return given().contentType(JSON)
                .body("{\"additions\":[%s],\"deletions\":[%s]}".formatted(additions, deletions))
                .when().post(zones(project) + "/" + zone + "/changes")
                .then().statusCode(status);
    }

    @Test
    void createReturnsWhatCloudDnsFillsIn() {
        given().contentType(JSON)
                .body("{\"name\":\"filled\",\"dnsName\":\"filled.example.\",\"description\":\"d\","
                        + "\"labels\":{\"team\":\"dns\"},\"privateVisibilityConfig\":{\"networks\":[]}}")
                .when().post(zones("dns-create"))
                .then().statusCode(200)
                .body("kind", equalTo("dns#managedZone"))
                .body("id", matchesPattern("[1-9][0-9]*"))
                .body("name", equalTo("filled"))
                .body("dnsName", equalTo("filled.example."))
                .body("description", equalTo("d"))
                .body("visibility", equalTo("public"))
                .body("labels.team", equalTo("dns"))
                .body("peeringConfig", nullValue())
                .body("privateVisibilityConfig", nullValue())
                .body("creationTime", matchesPattern("\\d{4}-\\d\\d-\\d\\dT\\d\\d:\\d\\d:\\d\\d\\.\\d{3}Z"))
                .body("nameServers", contains("ns-cloud-a1.googledomains.com.", "ns-cloud-a2.googledomains.com.",
                        "ns-cloud-a3.googledomains.com.", "ns-cloud-a4.googledomains.com."));

        given().when().get(zones("dns-create") + "/filled/rrsets")
                .then().statusCode(200)
                .body("kind", equalTo("dns#resourceRecordSetsListResponse"))
                .body("rrsets.type", contains("NS", "SOA"))
                .body("rrsets.name", contains("filled.example.", "filled.example."))
                .body("rrsets.ttl", contains(21600, 21600))
                .body("rrsets[1].rrdatas", contains(
                        "ns-cloud-a1.googledomains.com. cloud-dns-hostmaster.google.com. 1 21600 3600 259200 300"));

        given().when().get(zones("dns-create") + "/filled/changes/0")
                .then().statusCode(200)
                .body("status", equalTo("done"))
                .body("additions", hasSize(2));
    }

    @Test
    void zoneIsAddressedByNameOrNumericId() {
        String id = createZone("dns-by-id", "by-id", "by-id.example.");

        given().when().get(zones("dns-by-id") + "/" + id)
                .then().statusCode(200).body("name", equalTo("by-id"));
        given().when().get(zones("dns-by-id") + "/" + id + "/rrsets")
                .then().statusCode(200).body("rrsets", hasSize(2));
        change("dns-by-id", id, rrset("a.by-id.example.", "A", 300, "10.0.0.1"), "", 200);
        change("dns-by-id", id, "", rrset("a.by-id.example.", "A", 300, "10.0.0.1"), 200);
        given().when().delete(zones("dns-by-id") + "/" + id).then().statusCode(200);
        given().when().get(zones("dns-by-id") + "/by-id")
                .then().statusCode(404)
                .body("error.code", equalTo(404))
                .body("error.errors[0].reason", equalTo("notFound"))
                .body("error.message",
                        equalTo("The 'parameters.managedZone' resource named 'by-id' does not exist."));
    }

    @Test
    void duplicateZoneAndInvalidZonesAreRefused() {
        createZone("dns-invalid", "dup", "dup.example.");

        given().contentType(JSON).body("{\"name\":\"dup\",\"dnsName\":\"other.example.\",\"description\":\"d\"}")
                .when().post(zones("dns-invalid"))
                .then().statusCode(409).body("error.errors[0].reason", equalTo("alreadyExists"));
        given().contentType(JSON).body("{\"name\":\"nodot\",\"dnsName\":\"nodot.example\",\"description\":\"d\"}")
                .when().post(zones("dns-invalid"))
                .then().statusCode(400)
                .body("error.errors[0].reason", equalTo("invalid"))
                .body("error.message", equalTo("Invalid value for 'entity.managedZone.dnsName': 'nodot.example'"));
        given().contentType(JSON).body("{\"name\":\"Bad_Name\",\"dnsName\":\"bad.example.\",\"description\":\"d\"}")
                .when().post(zones("dns-invalid"))
                .then().statusCode(400)
                .body("error.errors[0].reason", equalTo("invalid"))
                .body("error.message", equalTo("Invalid value for 'entity.managedZone.name': 'Bad_Name'"));
        given().contentType(JSON).body("{\"name\":\"nodesc\",\"dnsName\":\"nodesc.example.\"}")
                .when().post(zones("dns-invalid"))
                .then().statusCode(400).body("error.errors[0].reason", equalTo("required"));
    }

    @Test
    void listPagesAndFiltersByDnsName() {
        createZone("dns-list", "zone-b", "b.example.");
        createZone("dns-list", "zone-a", "a.example.");
        createZone("dns-list", "zone-c", "c.example.");

        String token = given().queryParam("maxResults", 2).when().get(zones("dns-list"))
                .then().statusCode(200)
                .body("kind", equalTo("dns#managedZonesListResponse"))
                .body("managedZones.name", contains("zone-a", "zone-b"))
                .body("nextPageToken", notNullValue())
                .extract().path("nextPageToken");
        given().queryParam("maxResults", 2).queryParam("pageToken", token).when().get(zones("dns-list"))
                .then().statusCode(200)
                .body("managedZones.name", contains("zone-c"))
                .body("nextPageToken", nullValue());
        given().queryParam("dnsName", "b.example.").when().get(zones("dns-list"))
                .then().statusCode(200).body("managedZones.name", contains("zone-b"));
        given().queryParam("maxResults", 0).when().get(zones("dns-list"))
                .then().statusCode(400).body("error.errors[0].reason", equalTo("invalid"));
        given().queryParam("dnsName", "aaaaa").when().get(zones("dns-list"))
                .then().statusCode(400).body("error.errors[0].reason", equalTo("invalid"));
        given().queryParam("type", "A").when().get(zones("dns-list") + "/zone-a/rrsets")
                .then().statusCode(400)
                .body("error.message", equalTo("Invalid value for 'parameters.name': ''"));
        given().when().get(zones("dns-list-empty"))
                .then().statusCode(200).body("managedZones", hasSize(0));
    }

    @Test
    void projectsAreIsolated() {
        createZone("dns-tenant-a", "shared", "shared.example.");

        given().when().get(zones("dns-tenant-b") + "/shared").then().statusCode(404);
        given().when().get(zones("dns-tenant-b")).then().statusCode(200).body("managedZones", hasSize(0));
        createZone("dns-tenant-b", "shared", "shared.example.");
        change("dns-tenant-a", "shared", rrset("a.shared.example.", "A", 300, "10.0.0.1"), "", 200);
        given().when().get(zones("dns-tenant-b") + "/shared/rrsets")
                .then().statusCode(200).body("rrsets", hasSize(2));
    }

    @Test
    void changeReplacesARecordSetByDeletingAndAddingItInOneRequest() {
        String project = "dns-replace";
        createZone(project, "replace", "replace.example.");
        String base = zones(project) + "/replace";

        given().contentType(JSON)
                .body("{\"additions\":[" + rrset("www.replace.example.", "A", 300, "10.0.0.1") + ","
                        + rrset("txt.replace.example.", "TXT", 300, "\"heritage=external-dns,external-dns/owner=x\"")
                        + "]}")
                .when().post(base + "/changes")
                .then().statusCode(200)
                .body("kind", equalTo("dns#change"))
                .body("id", equalTo("1"))
                .body("status", equalTo("pending"))
                .body("additions", hasSize(2))
                .body("deletions", hasSize(0));
        given().when().get(base + "/changes/1").then().statusCode(200).body("status", equalTo("done"));

        change(project, "replace", rrset("www.replace.example.", "A", 60, "10.0.0.2", "10.0.0.3"),
                rrset("www.replace.example.", "A", 300, "10.0.0.1"), 200);

        given().queryParam("name", "www.replace.example.").queryParam("type", "A").when().get(base + "/rrsets")
                .then().statusCode(200)
                .body("rrsets", hasSize(1))
                .body("rrsets[0].kind", equalTo("dns#resourceRecordSet"))
                .body("rrsets[0].ttl", equalTo(60))
                .body("rrsets[0].rrdatas", contains("10.0.0.2", "10.0.0.3"));
        given().queryParam("name", "txt.replace.example.").when().get(base + "/rrsets")
                .then().statusCode(200)
                .body("rrsets[0].rrdatas", contains("\"heritage=external-dns,external-dns/owner=x\""));
        given().queryParam("sortOrder", "descending").when().get(base + "/changes")
                .then().statusCode(200)
                .body("kind", equalTo("dns#changesListResponse"))
                .body("changes.id", contains("2", "1", "0"));
    }

    @Test
    void refusedChangeAppliesNothing() {
        String project = "dns-atomic";
        createZone(project, "atomic", "atomic.example.");
        String base = zones(project) + "/atomic";
        change(project, "atomic", rrset("keep.atomic.example.", "A", 300, "10.0.0.1"), "", 200);

        given().contentType(JSON)
                .body("{\"additions\":[" + rrset("new.atomic.example.", "A", 300, "10.0.0.9") + ","
                        + rrset("keep.atomic.example.", "A", 300, "10.0.0.2") + "]}")
                .when().post(base + "/changes")
                .then().statusCode(409)
                .body("error.errors[0].reason", equalTo("alreadyExists"))
                .body("error.message", equalTo(
                        "The resource 'entity.change.additions[keep.atomic.example.][A]' named 'keep.atomic.example. (A)'"
                                + " already exists"));

        given().contentType(JSON)
                .body("{\"additions\":[" + rrset("new.atomic.example.", "A", 300, "10.0.0.9") + "],\"deletions\":["
                        + rrset("keep.atomic.example.", "A", 301, "10.0.0.1") + "]}")
                .when().post(base + "/changes")
                .then().statusCode(412)
                .body("error.errors[0].reason", equalTo("conditionNotMet"))
                .body("error.message", equalTo("Precondition not met for 'entity.change.deletions[keep.atomic.example.][A]'"));

        change(project, "atomic", "", rrset("gone.atomic.example.", "A", 300, "10.0.0.1"), 404)
                .body("error.message", equalTo("The 'entity.change.deletions[gone.atomic.example.][A]' resource"
                        + " named 'gone.atomic.example. (A)' does not exist."));
        change(project, "atomic", rrset("www.elsewhere.example.", "A", 300, "10.0.0.1"), "", 400)
                .body("error.message", equalTo("Invalid value for"
                        + " 'entity.change.additions[www.elsewhere.example.][A].name': 'www.elsewhere.example.'"));
        change(project, "atomic", rrset("bad.atomic.example.", "A", 300, "not-an-ip"), "", 400)
                .body("error.message", equalTo("Invalid value for"
                        + " 'entity.change.additions[bad.atomic.example.][A].rrdata[0]': 'not-an-ip'"));
        change(project, "atomic", rrset("keep.atomic.example.", "CNAME", 300, "target.example."), "", 400)
                .body("error.errors[0].reason", equalTo("cnameResourceRecordSetConflict"));

        given().when().get(base + "/rrsets")
                .then().statusCode(200)
                .body("rrsets.name", contains("atomic.example.", "atomic.example.", "keep.atomic.example."));
        given().when().get(base + "/changes").then().statusCode(200).body("changes.id", contains("0", "1"));
    }

    @Test
    void recordSetsAreStoredInTheFormCloudDnsReturns() {
        String project = "dns-normal";
        createZone(project, "normal", "normal.example.");
        String base = zones(project) + "/normal";

        given().contentType(JSON)
                .body("{\"additions\":[" + rrset("WWW.normal.example.", "A", 300, "10.0.0.2", "10.0.0.1") + ","
                        + rrset("txt.normal.example.", "TXT", 300, "unquoted", "two words", "\"kept as is\"") + ","
                        + rrset("six.normal.example.", "AAAA", 60, "2001:0db8:0000:0000:0000:0000:0000:0001") + ","
                        + rrset("b.a.normal.example.", "CNAME", 60, "Target.Example.org.") + ","
                        + "{\"name\":\"nottl.normal.example.\",\"type\":\"A\",\"rrdatas\":[\"10.0.0.3\"]},"
                        + rrset("*.normal.example.", "A", 60, "10.0.0.4") + "]}")
                .when().post(base + "/changes")
                .then().statusCode(200)
                .body("additions.name", contains("*.normal.example.", "b.a.normal.example.",
                        "nottl.normal.example.", "six.normal.example.", "txt.normal.example.",
                        "www.normal.example."));

        given().when().get(base + "/rrsets")
                .then().statusCode(200)
                .body("rrsets.name", contains("normal.example.", "normal.example.", "*.normal.example.",
                        "b.a.normal.example.", "nottl.normal.example.", "six.normal.example.",
                        "txt.normal.example.", "www.normal.example."))
                .body("rrsets[2].signatureRrdatas", hasSize(0))
                .body("rrsets[3].rrdatas", contains("target.example.org."))
                .body("rrsets[4].ttl", equalTo(0))
                .body("rrsets[5].rrdatas", contains("2001:db8::1"))
                .body("rrsets[6].rrdatas", contains("\"unquoted\"", "\"two\" \"words\"", "\"kept as is\""))
                .body("rrsets[7].rrdatas", contains("10.0.0.2", "10.0.0.1"));
        given().queryParam("name", "WWW.normal.example.").when().get(base + "/rrsets")
                .then().statusCode(200).body("rrsets", hasSize(1));

        given().contentType(JSON)
                .body("{\"additions\":[" + rrset("mx.normal.example.", "MX", 60, "10 mail.example.org") + "]}")
                .when().post(base + "/changes")
                .then().statusCode(400)
                .body("error.message", equalTo("Invalid value for"
                        + " 'entity.change.additions[mx.normal.example.][MX].rrdata[0]': '10 mail.example.org'"));
        given().contentType(JSON)
                .body("{\"additions\":[{\"name\":\"e.normal.example.\",\"type\":\"A\",\"rrdatas\":[]}]}")
                .when().post(base + "/changes")
                .then().statusCode(400)
                .body("error.message", equalTo(
                        "Invalid value for 'entity.change.additions[e.normal.example.][A].rrdata': '<empty>'"));
        given().contentType(JSON)
                .body("{\"deletions\":[" + rrset("normal.example.", "SOA", 21600,
                        "ns-cloud-a1.googledomains.com. cloud-dns-hostmaster.google.com. 1 21600 3600 259200 300")
                        + "]}")
                .when().post(base + "/changes")
                .then().statusCode(400)
                .body("error.errors[0].reason", equalTo("invalidZoneApex"))
                .body("error.message", equalTo("The resource record set"
                        + " 'entity.change.deletions[normal.example.][SOA]' is invalid because a zone must"
                        + " contain exactly one resource record set of type 'SOA' at the apex."));
        given().contentType(JSON).body("{\"name\":\"blank\",\"dnsName\":\"blank.example.\",\"description\":\"\"}")
                .when().post(zones(project))
                .then().statusCode(200).body("description", equalTo(""));
    }

    @Test
    void zoneWithRecordsCannotBeDeleted() {
        String project = "dns-not-empty";
        createZone(project, "full", "full.example.");
        change(project, "full", rrset("www.full.example.", "A", 300, "10.0.0.1"), "", 200);

        given().when().delete(zones(project) + "/full")
                .then().statusCode(400)
                .body("error.errors[0].reason", equalTo("containerNotEmpty"))
                .body("error.message",
                        equalTo("The resource named 'full' cannot be deleted because it contains one or more"
                                + " 'resource records'."));

        change(project, "full", "", rrset("www.full.example.", "A", 300, "10.0.0.1"), 200);
        given().when().delete(zones(project) + "/full").then().statusCode(200);
        createZone(project, "full", "full.example.");
        given().when().get(zones(project) + "/full/changes")
                .then().statusCode(200).body("changes.id", contains("0"));
    }

    @Test
    void patchChangesDescriptionAndLabelsAndReturnsAnOperation() {
        String project = "dns-patch";
        String id = createZone(project, "patched", "patched.example.");

        given().contentType(JSON).body("{\"description\":\"after\",\"labels\":{\"env\":\"dev\"}}")
                .when().patch(zones(project) + "/patched")
                .then().statusCode(200)
                .body("kind", equalTo("dns#operation"))
                .body("status", equalTo("done"))
                .body("type", equalTo("update"))
                .body("zoneContext.oldValue.description", equalTo("test zone"))
                .body("zoneContext.newValue.description", equalTo("after"));
        String operation = given().when().get(zones(project) + "/patched/operations")
                .then().statusCode(200)
                .body("kind", equalTo("dns#managedZoneOperationsListResponse"))
                .body("operations", hasSize(1))
                .extract().path("operations[0].id");
        given().when().get(zones(project) + "/patched/operations/" + operation)
                .then().statusCode(200).body("status", equalTo("done"));
        given().when().get(zones(project) + "/patched")
                .then().statusCode(200)
                .body("description", equalTo("after"))
                .body("labels.env", equalTo("dev"))
                .body("id", equalTo(id))
                .body("dnsName", equalTo("patched.example."));

        given().contentType(JSON).body("{\"description\":\"replaced\"}")
                .when().put(zones(project) + "/patched")
                .then().statusCode(200);
        given().when().get(zones(project) + "/patched")
                .then().statusCode(200)
                .body("description", equalTo("replaced"))
                .body("labels", nullValue());
    }

    @Test
    void recordSetsAreManagedOneByOne() {
        String project = "dns-rrsets";
        createZone(project, "single", "single.example.");
        String base = zones(project) + "/single/rrsets";

        given().contentType(JSON).body(rrset("mail.single.example.", "MX", 300, "10 mx.single.example."))
                .when().post(base)
                .then().statusCode(200)
                .body("kind", equalTo("dns#resourceRecordSet"))
                .body("rrdatas", contains("10 mx.single.example."));
        given().contentType(JSON).body(rrset("mail.single.example.", "MX", 300, "20 mx.single.example."))
                .when().post(base)
                .then().statusCode(409).body("error.errors[0].reason", equalTo("alreadyExists"));

        given().when().get(base + "/mail.single.example./MX")
                .then().statusCode(200).body("ttl", equalTo(300));
        given().contentType(JSON).body("{\"ttl\":60}")
                .when().patch(base + "/mail.single.example./MX")
                .then().statusCode(200)
                .body("ttl", equalTo(60))
                .body("rrdatas", contains("10 mx.single.example."));
        given().when().delete(base + "/mail.single.example./MX").then().statusCode(200);
        given().when().get(base + "/mail.single.example./MX")
                .then().statusCode(404).body("error.errors[0].reason", equalTo("notFound"));
        given().when().delete(base + "/mail.single.example./MX")
                .then().statusCode(404)
                .body("error.message",
                        equalTo("The 'parameters.name' resource named 'mail.single.example.' does not exist."));
    }
}
