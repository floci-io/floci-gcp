package io.floci.gcp.test;

import com.google.api.client.googleapis.json.GoogleJsonResponseException;
import com.google.api.client.http.javanet.NetHttpTransport;
import com.google.api.client.json.gson.GsonFactory;
import com.google.api.services.dns.Dns;
import com.google.api.services.dns.model.Change;
import com.google.api.services.dns.model.ManagedZone;
import com.google.api.services.dns.model.Operation;
import com.google.api.services.dns.model.ResourceRecordSet;
import com.google.api.services.dns.model.ResourceRecordSetsListResponse;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

/**
 * Cloud DNS v1 through the Google API client for Java: managed zones addressed by name and by
 * numeric id, atomic changes, and the per-record rrsets calls.
 */
class CloudDnsTest {

    private static Dns dns;
    private static String project;

    @BeforeAll
    static void setUp() {
        dns = new Dns.Builder(new NetHttpTransport(), GsonFactory.getDefaultInstance(), request -> { })
                .setRootUrl(TestFixtures.endpoint() + "/")
                .setApplicationName("floci-dns-compat")
                .build();
        project = TestFixtures.projectId();
    }

    private static ManagedZone createZone(String name) throws IOException {
        return dns.managedZones().create(project, new ManagedZone()
                .setName(name)
                .setDnsName(name + ".example.com.")
                .setDescription("created by sdk-test-java")).execute();
    }

    private static ResourceRecordSet recordSet(String name, String type, int ttl, String... rrdatas) {
        return new ResourceRecordSet().setName(name).setType(type).setTtl(ttl).setRrdatas(List.of(rrdatas));
    }

    private static void deleteZoneAndItsRecordSets(String zone) throws IOException {
        List<ResourceRecordSet> added = new ArrayList<>();
        for (ResourceRecordSet set : dns.resourceRecordSets().list(project, zone).execute().getRrsets()) {
            if (!set.getType().equals("NS") && !set.getType().equals("SOA")) {
                added.add(set);
            }
        }
        if (!added.isEmpty()) {
            dns.changes().create(project, zone, new Change().setDeletions(added)).execute();
        }
        dns.managedZones().delete(project, zone).execute();
    }

    private static GoogleJsonResponseException refused(DnsCall call) {
        return catchThrowableOfType(GoogleJsonResponseException.class, call::run);
    }

    @FunctionalInterface
    private interface DnsCall {
        void run() throws IOException;
    }

    @Test
    void zoneGetsServerFieldsAndDefaultRecordSets() throws IOException {
        String name = TestFixtures.uniqueName("java-zone");
        ManagedZone zone = createZone(name);
        try {
            assertThat(zone.getId()).isNotNull();
            assertThat(zone.getId().signum()).isPositive();
            assertThat(zone.getVisibility()).isEqualTo("public");
            assertThat(zone.getNameServers()).hasSize(4);
            assertThat(zone.getCreationTime()).isNotBlank();
            assertThat(zone.getPeeringConfig()).isNull();

            assertThat(dns.managedZones().get(project, zone.getId().toString()).execute().getName())
                    .isEqualTo(name);
            assertThat(dns.managedZones().list(project).setDnsName(zone.getDnsName()).execute().getManagedZones())
                    .extracting(ManagedZone::getName).containsExactly(name);

            List<ResourceRecordSet> defaults = dns.resourceRecordSets().list(project, name).execute().getRrsets();
            assertThat(defaults).extracting(ResourceRecordSet::getType).containsExactly("NS", "SOA");
            assertThat(defaults).allSatisfy(set -> assertThat(set.getName()).isEqualTo(zone.getDnsName()));
        } finally {
            dns.managedZones().delete(project, name).execute();
        }

        GoogleJsonResponseException gone = refused(() -> dns.managedZones().get(project, name).execute());
        assertThat(gone.getStatusCode()).isEqualTo(404);
        assertThat(gone.getDetails().getErrors().getFirst().getReason()).isEqualTo("notFound");
    }

    @Test
    void changeReplacesARecordSetAtomicallyAndRefusesWhatDoesNotMatch() throws IOException {
        String name = TestFixtures.uniqueName("java-change");
        ManagedZone zone = createZone(name);
        String zoneId = zone.getId().toString();
        String www = "www." + zone.getDnsName();
        ResourceRecordSet first = recordSet(www, "A", 300, "10.0.0.1");
        ResourceRecordSet owner = recordSet("txt." + zone.getDnsName(), "TXT", 300,
                "\"heritage=external-dns,external-dns/owner=java\"");

        try {
            Change created = dns.changes().create(project, name, new Change().setAdditions(List.of(first, owner)))
                    .execute();
            assertThat(created.getId()).isEqualTo("1");
            assertThat(dns.changes().get(project, zoneId, "1").execute().getStatus()).isEqualTo("done");

            GoogleJsonResponseException duplicate = refused(() -> dns.changes()
                    .create(project, name, new Change().setAdditions(List.of(first))).execute());
            assertThat(duplicate.getStatusCode()).isEqualTo(409);
            assertThat(duplicate.getDetails().getErrors().getFirst().getReason()).isEqualTo("alreadyExists");

            ResourceRecordSet second = recordSet(www, "A", 60, "10.0.0.2", "10.0.0.3");
            dns.changes().create(project, zoneId, new Change()
                    .setDeletions(List.of(first)).setAdditions(List.of(second))).execute();

            GoogleJsonResponseException stale = refused(() -> dns.changes().create(project, name, new Change()
                    .setDeletions(List.of(first))
                    .setAdditions(List.of(recordSet("new." + zone.getDnsName(), "A", 300, "10.0.0.9")))).execute());
            assertThat(stale.getStatusCode()).isEqualTo(412);
            assertThat(stale.getDetails().getErrors().getFirst().getReason()).isEqualTo("conditionNotMet");

            ResourceRecordSetsListResponse byName = dns.resourceRecordSets().list(project, name)
                    .setName(www).setType("A").execute();
            assertThat(byName.getRrsets()).singleElement().satisfies(set -> {
                assertThat(set.getTtl()).isEqualTo(60);
                assertThat(set.getRrdatas()).containsExactly("10.0.0.2", "10.0.0.3");
            });

            GoogleJsonResponseException notEmpty = refused(() -> dns.managedZones().delete(project, zoneId).execute());
            assertThat(notEmpty.getStatusCode()).isEqualTo(400);
            assertThat(notEmpty.getDetails().getErrors().getFirst().getReason()).isEqualTo("containerNotEmpty");

            List<ResourceRecordSet> leftovers = new ArrayList<>();
            String pageToken = null;
            do {
                ResourceRecordSetsListResponse page = dns.resourceRecordSets().list(project, zoneId)
                        .setMaxResults(2).setPageToken(pageToken).execute();
                for (ResourceRecordSet set : page.getRrsets()) {
                    if (!set.getType().equals("NS") && !set.getType().equals("SOA")) {
                        leftovers.add(set);
                    }
                }
                pageToken = page.getNextPageToken();
            } while (pageToken != null);
            // The refused change added nothing: new. is absent.
            assertThat(leftovers).extracting(ResourceRecordSet::getName).containsExactly(owner.getName(), www);
        } finally {
            deleteZoneAndItsRecordSets(name);
        }
    }

    @Test
    void recordSetsAreManagedOneByOneAndAZoneUpdateReturnsAnOperation() throws IOException {
        String name = TestFixtures.uniqueName("java-rrset");
        ManagedZone zone = createZone(name);
        String record = "app." + zone.getDnsName();
        try {
            ResourceRecordSet created = dns.resourceRecordSets()
                    .create(project, name, recordSet(record, "CNAME", 300, "target.example.com.")).execute();
            assertThat(created.getKind()).isEqualTo("dns#resourceRecordSet");

            GoogleJsonResponseException duplicate = refused(() -> dns.resourceRecordSets()
                    .create(project, name, recordSet(record, "CNAME", 300, "other.example.com.")).execute());
            assertThat(duplicate.getStatusCode()).isEqualTo(409);

            GoogleJsonResponseException conflict = refused(() -> dns.resourceRecordSets()
                    .create(project, name, recordSet(record, "A", 300, "10.0.0.1")).execute());
            assertThat(conflict.getStatusCode()).isEqualTo(400);
            assertThat(conflict.getDetails().getErrors().getFirst().getReason())
                    .isEqualTo("cnameResourceRecordSetConflict");

            ResourceRecordSet patched = dns.resourceRecordSets()
                    .patch(project, name, record, "CNAME", recordSet(record, "CNAME", 120, "other.example.com."))
                    .execute();
            assertThat(patched.getTtl()).isEqualTo(120);
            assertThat(dns.resourceRecordSets().get(project, name, record, "CNAME").execute().getRrdatas())
                    .containsExactly("other.example.com.");

            dns.resourceRecordSets().delete(project, name, record, "CNAME").execute();
            GoogleJsonResponseException missing = refused(
                    () -> dns.resourceRecordSets().get(project, name, record, "CNAME").execute());
            assertThat(missing.getStatusCode()).isEqualTo(404);

            Operation operation = dns.managedZones().patch(project, name, new ManagedZone()
                    .setDescription("patched").setLabels(Map.of("suite", "java"))).execute();
            assertThat(dns.managedZoneOperations().get(project, name, operation.getId()).execute().getStatus())
                    .isEqualTo("done");
            ManagedZone updated = dns.managedZones().get(project, name).execute();
            assertThat(updated.getDescription()).isEqualTo("patched");
            assertThat(updated.getLabels()).containsEntry("suite", "java");
        } finally {
            dns.managedZones().delete(project, name).execute();
        }
    }
}
