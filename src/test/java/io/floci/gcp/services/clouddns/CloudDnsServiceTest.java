package io.floci.gcp.services.clouddns;

import io.floci.core.storage.InMemoryStorage;
import io.floci.core.storage.PersistentStorage;
import io.floci.core.storage.StorageException;
import io.floci.gcp.core.common.GcpException;
import io.floci.gcp.services.clouddns.model.ManagedZoneRecord;
import io.floci.gcp.services.clouddns.model.RecordSet;
import io.floci.gcp.testing.ThreadStates;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.core.type.TypeReference;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CloudDnsServiceTest {

    private static final String PROJECT = "unit-project";

    private static final Map<String, Object> ZONE =
            Map.of("name", "unit", "dnsName", "unit.example.", "description", "unit zone");

    private static final Map<String, Object> WWW = Map.of(
            "name", "www.unit.example.", "type", "A", "ttl", 300, "rrdatas", List.of("10.0.0.1"));

    /** Runs a hook once, on the first read of a key that passes {@code trigger}. */
    private static final class HookedStore<V> extends InMemoryStorage<String, V> {

        private final AtomicReference<Runnable> hook = new AtomicReference<>();
        private volatile String trigger = "";

        void onRead(String keyFragment, Runnable action) {
            trigger = keyFragment;
            hook.set(action);
        }

        @Override
        public Optional<V> get(String key) {
            Optional<V> read = super.get(key);
            if (key.contains(trigger)) {
                Runnable action = hook.getAndSet(null);
                if (action != null) {
                    action.run();
                }
            }
            return read;
        }
    }

    private final HookedStore<ManagedZoneRecord> zones = new HookedStore<>();
    private final HookedStore<RecordSet> recordSets = new HookedStore<>();
    private final InMemoryStorage<String, Map<String, Object>> changes = new InMemoryStorage<>();
    private final InMemoryStorage<String, Map<String, Object>> operations = new InMemoryStorage<>();
    private final CloudDnsService service = new CloudDnsService(zones, recordSets, changes, operations, null, null);

    private static Map<String, Object> a(String name, String address) {
        return Map.of("name", name, "type", "A", "ttl", 300, "rrdatas", List.of(address));
    }

    private static Map<String, Object> additions(Object... sets) {
        return Map.of("additions", List.of(sets));
    }

    private GcpException refused(Runnable request) {
        return assertThrows(GcpException.class, request::run);
    }

    private List<String> names(Map<String, Object> listing, String field, String property) {
        List<String> found = new ArrayList<>();
        for (Object item : (List<?>) listing.get(field)) {
            found.add((String) ((Map<?, ?>) item).get(property));
        }
        return found;
    }

    private Thread startBlocked(AtomicReference<Throwable> failure, Runnable request) {
        Thread thread = new Thread(() -> {
            try {
                request.run();
            } catch (RuntimeException e) {
                failure.set(e);
            }
        });
        thread.start();
        try {
            ThreadStates.awaitBlockedOrDone(thread);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
        return thread;
    }

    /** Starts {@code competitor} while {@code holder} is inside the write lock; returns what refused it. */
    private <V> GcpException raced(HookedStore<V> store, String readKey, Runnable holder, Runnable competitor)
            throws InterruptedException {
        AtomicReference<Throwable> failure = new AtomicReference<>();
        AtomicReference<Thread> started = new AtomicReference<>();
        store.onRead(readKey, () -> started.set(startBlocked(failure, competitor)));

        holder.run();
        started.get().join(Duration.ofSeconds(10).toMillis());

        assertEquals(Thread.State.TERMINATED, started.get().getState());
        return (GcpException) failure.get();
    }

    private GcpException zoneDeleteDuring(Runnable mutation) throws InterruptedException {
        return raced(recordSets, "/rrsets/A/", mutation, () -> service.deleteZone(PROJECT, "unit"));
    }

    private GcpException duringZoneDelete(Runnable mutation) throws InterruptedException {
        GcpException refused = raced(zones, "/managedZones/unit", () -> service.deleteZone(PROJECT, "unit"),
                mutation);
        assertTrue(recordSets.keys().isEmpty());
        assertTrue(changes.keys().isEmpty());
        assertTrue(operations.keys().isEmpty());
        assertTrue(zones.keys().isEmpty());
        return refused;
    }

    @Test
    void zoneDeleteDuringAChangeWaitsAndThenFindsTheZoneNotEmpty() throws InterruptedException {
        service.createZone(PROJECT, ZONE);

        GcpException refused = zoneDeleteDuring(() -> service.createChange(PROJECT, "unit", additions(WWW)));

        assertEquals("containerNotEmpty", refused.getReason());
        assertEquals(3, recordSets.keys().size());
    }

    @Test
    void zoneDeleteDuringARecordSetCreateWaitsAndThenFindsTheZoneNotEmpty() throws InterruptedException {
        service.createZone(PROJECT, ZONE);

        GcpException refused = zoneDeleteDuring(() -> service.createRecordSet(PROJECT, "unit", WWW));

        assertEquals("containerNotEmpty", refused.getReason());
        assertEquals(3, recordSets.keys().size());
    }

    @Test
    void zoneDeleteDuringARecordSetPatchWaitsAndThenFindsTheZoneNotEmpty() throws InterruptedException {
        service.createZone(PROJECT, ZONE);
        service.createRecordSet(PROJECT, "unit", WWW);

        GcpException refused = zoneDeleteDuring(
                () -> service.patchRecordSet(PROJECT, "unit", "www.unit.example.", "A", Map.of("ttl", 60)));

        assertEquals("containerNotEmpty", refused.getReason());
        assertEquals(60, service.getRecordSet(PROJECT, "unit", "www.unit.example.", "A").get("ttl"));
    }

    @Test
    void zoneDeleteDuringARecordSetDeleteWaitsAndThenRemovesTheEmptiedZone() throws InterruptedException {
        service.createZone(PROJECT, ZONE);
        service.createRecordSet(PROJECT, "unit", WWW);

        GcpException refused = zoneDeleteDuring(
                () -> service.deleteRecordSet(PROJECT, "unit", "www.unit.example.", "A"));

        assertNull(refused);
        assertTrue(recordSets.keys().isEmpty());
        assertTrue(zones.keys().isEmpty());
    }

    @Test
    void changeDuringAZoneDeleteWaitsAndLeavesNoOrphanedRecordSet() throws InterruptedException {
        service.createZone(PROJECT, ZONE);

        GcpException refused = duringZoneDelete(() -> service.createChange(PROJECT, "unit", additions(WWW)));

        assertEquals(404, refused.getHttpStatus());
    }

    @Test
    void recordSetCreateDuringAZoneDeleteWaitsAndLeavesNoOrphanedRecordSet() throws InterruptedException {
        service.createZone(PROJECT, ZONE);

        GcpException refused = duringZoneDelete(() -> service.createRecordSet(PROJECT, "unit", WWW));

        assertEquals(404, refused.getHttpStatus());
    }

    @Test
    void zoneUpdateDuringAZoneDeleteWaitsAndNeitherRevivesTheZoneNorLeavesAnOperation()
            throws InterruptedException {
        service.createZone(PROJECT, ZONE);

        GcpException refused = duringZoneDelete(
                () -> service.updateZone(PROJECT, "unit", Map.of("description", "late"), false));

        assertEquals(404, refused.getHttpStatus());
    }

    @Test
    void secondCreateOfAZoneWaitsForTheFirstAndIsRefused() throws InterruptedException {
        GcpException refused = raced(zones, "/managedZones/unit", () -> service.createZone(PROJECT, ZONE),
                () -> service.createZone(PROJECT, ZONE));

        assertEquals(409, refused.getHttpStatus());
        assertEquals(1, zones.keys().size());
        assertEquals(2, recordSets.keys().size());
        assertEquals(1, changes.keys().size());
    }

    @Test
    void refusedChangeLeavesEveryStoreUntouched() {
        service.createZone(PROJECT, ZONE);
        service.createChange(PROJECT, "unit", Map.of("additions", List.of(WWW)));

        Map<String, Object> other = Map.of(
                "name", "other.unit.example.", "type", "A", "ttl", 300, "rrdatas", List.of("10.0.0.2"));
        Map<String, Object> missing = Map.of(
                "name", "missing.unit.example.", "type", "A", "ttl", 300, "rrdatas", List.of("10.0.0.3"));
        GcpException refused = assertThrows(GcpException.class, () -> service.createChange(PROJECT, "unit",
                Map.of("deletions", List.of(WWW, missing), "additions", List.of(other))));

        assertEquals(404, refused.getHttpStatus());
        assertEquals("The 'entity.change.deletions[missing.unit.example.][A]' resource named 'missing.unit.example. (A)' does not exist.",
                refused.getMessage());
        assertEquals(3, recordSets.keys().size());
        assertEquals(2, changes.keys().size());
    }

    @Test
    void apexSoaAndNsCanBeReplacedButNotRemoved() {
        service.createZone(PROJECT, ZONE);
        Map<String, Object> soa = Map.of("name", "unit.example.", "type", "SOA", "ttl", 21600, "rrdatas", List.of(
                "ns-cloud-a1.googledomains.com. cloud-dns-hostmaster.google.com. 1 21600 3600 259200 300"));
        Map<String, Object> bumped = Map.of("name", "unit.example.", "type", "SOA", "ttl", 21600, "rrdatas", List.of(
                "ns-cloud-a1.googledomains.com. cloud-dns-hostmaster.google.com. 2 21600 3600 259200 300"));

        GcpException refused = assertThrows(GcpException.class,
                () -> service.createChange(PROJECT, "unit", Map.of("deletions", List.of(soa))));
        assertEquals("invalidZoneApex", refused.getReason());

        service.createChange(PROJECT, "unit", Map.of("deletions", List.of(soa), "additions", List.of(bumped)));
        assertEquals(bumped.get("rrdatas"),
                service.getRecordSet(PROJECT, "unit", "unit.example.", "SOA").get("rrdatas"));

        Map<String, Object> ns = service.getRecordSet(PROJECT, "unit", "unit.example.", "NS");
        assertEquals("invalidZoneApex", refused(() -> service.createChange(PROJECT, "unit",
                Map.of("deletions", List.of(ns)))).getReason());
        GcpException perRecord = refused(() -> service.deleteRecordSet(PROJECT, "unit", "unit.example.", "SOA"));
        assertEquals("invalidZoneApex", perRecord.getReason());
        assertEquals("The resource record set 'parameters.name' is invalid because a zone must contain exactly"
                + " one resource record set of type 'SOA' at the apex.", perRecord.getMessage());
        assertEquals(2, recordSets.keys().size());
    }

    @Test
    void recordNamesCompareCaseInsensitively() {
        service.createZone(PROJECT, ZONE);
        service.createChange(PROJECT, "unit", Map.of("additions", List.of(WWW)));
        Map<String, Object> upper = Map.of(
                "name", "WWW.unit.example.", "type", "A", "ttl", 300, "rrdatas", List.of("10.0.0.1"));

        GcpException refused = assertThrows(GcpException.class,
                () -> service.createChange(PROJECT, "unit", Map.of("additions", List.of(upper))));
        assertEquals(409, refused.getHttpStatus());
        service.createChange(PROJECT, "unit", Map.of("deletions", List.of(upper)));
        assertEquals(2, recordSets.keys().size());
    }

    @Test
    void ttlOutsideTheIntegerRangeIsRefusedWithTheValueSent() {
        service.createZone(PROJECT, ZONE);
        for (Object ttl : List.of(4294967596L, 1.9, "300")) {
            Map<String, Object> set = Map.of(
                    "name", "www.unit.example.", "type", "A", "ttl", ttl, "rrdatas", List.of("10.0.0.1"));

            GcpException refused = refused(() -> service.createChange(PROJECT, "unit", additions(set)));

            assertEquals("Invalid value for 'entity.change.additions[www.unit.example.][A].ttl': '" + ttl + "'",
                    refused.getMessage());
        }
        assertEquals(2, recordSets.keys().size());
    }

    @Test
    void cnameSharesANameWithNoOtherTypeUnlessTheSameChangeRemovesIt() {
        service.createZone(PROJECT, ZONE);
        service.createChange(PROJECT, "unit", additions(WWW));
        Map<String, Object> alias = Map.of(
                "name", "www.unit.example.", "type", "CNAME", "ttl", 300, "rrdatas", List.of("target.example."));

        assertEquals("cnameResourceRecordSetConflict",
                refused(() -> service.createChange(PROJECT, "unit", additions(alias))).getReason());
        service.createChange(PROJECT, "unit", Map.of("deletions", List.of(WWW), "additions", List.of(alias)));
        assertEquals(List.of("target.example."),
                service.getRecordSet(PROJECT, "unit", "www.unit.example.", "CNAME").get("rrdatas"));

        Map<String, Object> both = Map.of(
                "name", "both.unit.example.", "type", "CNAME", "ttl", 300, "rrdatas", List.of("target.example."));
        assertEquals("cnameResourceRecordSetConflict", refused(() -> service.createChange(PROJECT, "unit",
                additions(a("both.unit.example.", "10.0.0.5"), both))).getReason());
        Map<String, Object> apex = Map.of(
                "name", "unit.example.", "type", "CNAME", "ttl", 300, "rrdatas", List.of("target.example."));
        assertEquals("cnameResourceRecordSetConflict",
                refused(() -> service.createChange(PROJECT, "unit", additions(apex))).getReason());
        assertEquals(3, recordSets.keys().size());
    }

    @Test
    void setNamedTwiceInOneChangeIsRefused() {
        service.createZone(PROJECT, ZONE);
        service.createChange(PROJECT, "unit", additions(WWW));
        Map<String, Object> other = a("other.unit.example.", "10.0.0.2");

        assertEquals(404, refused(() -> service.createChange(PROJECT, "unit",
                Map.of("deletions", List.of(WWW, WWW)))).getHttpStatus());
        assertEquals(409, refused(() -> service.createChange(PROJECT, "unit", additions(other, other)))
                .getHttpStatus());
        assertEquals(3, recordSets.keys().size());
    }

    @Test
    void lookupOfAnUnsupportedTypeFindsNothing() {
        service.createZone(PROJECT, ZONE);
        service.createChange(PROJECT, "unit", additions(WWW));
        Map<String, Object> slashed = Map.of(
                "name", "www.unit.example.", "type", "A/x", "ttl", 300, "rrdatas", List.of("10.0.0.1"));

        assertEquals(404, refused(() -> service.getRecordSet(PROJECT, "unit", "www.unit.example.", "A/x"))
                .getHttpStatus());
        assertEquals(404, refused(() -> service.createChange(PROJECT, "unit",
                Map.of("deletions", List.of(slashed)))).getHttpStatus());
        assertEquals(3, recordSets.keys().size());
    }

    @Test
    void malformedBodiesAreRefused() {
        service.createZone(PROJECT, ZONE);

        assertEquals("required", refused(() -> service.createZone(PROJECT, null)).getReason());
        assertEquals("Invalid value for 'entity.managedZone.visibility': '7'", refused(() -> service.createZone(
                PROJECT, Map.of("name", "v", "dnsName", "v.example.", "description", "", "visibility", 7)))
                .getMessage());
        assertEquals("required", refused(() -> service.createChange(PROJECT, "unit", null)).getReason());
        assertEquals("Invalid value for 'entity.change.additions': 'x'",
                refused(() -> service.createChange(PROJECT, "unit", Map.of("additions", "x"))).getMessage());
        assertEquals("required",
                refused(() -> service.createChange(PROJECT, "unit", additions("x"))).getReason());
        assertEquals("required", refused(() -> service.createRecordSet(PROJECT, "unit", null)).getReason());
        Map<String, Object> numbers = Map.of(
                "name", "www.unit.example.", "type", "A", "ttl", 300, "rrdatas", List.of(1));
        assertEquals("Invalid value for 'entity.change.additions[www.unit.example.][A].rrdata': '1'",
                refused(() -> service.createChange(PROJECT, "unit", additions(numbers))).getMessage());
        assertEquals(2, recordSets.keys().size());
    }

    @Test
    void patchKeepsTheFieldsItOmitsAndUpdateClearsThem() {
        Map<String, Object> labelled = Map.of("name", "unit", "dnsName", "unit.example.", "description", "first",
                "labels", Map.of("team", "dns"));
        service.createZone(PROJECT, labelled);

        service.updateZone(PROJECT, "unit", Map.of("description", "second"), false);
        assertEquals(Map.of("team", "dns"), service.getZone(PROJECT, "unit").get("labels"));
        service.updateZone(PROJECT, "unit", Map.of("description", ""), false);
        assertEquals("", service.getZone(PROJECT, "unit").get("description"));

        assertEquals("required", refused(() -> service.updateZone(PROJECT, "unit", Map.of(), true)).getReason());
        assertEquals(400, refused(() -> service.updateZone(PROJECT, "unit",
                Map.of("description", "x".repeat(1025)), false)).getHttpStatus());
        assertEquals(Map.of("team", "dns"), service.getZone(PROJECT, "unit").get("labels"));

        service.updateZone(PROJECT, "unit", Map.of("description", "third"), true);
        assertEquals("third", service.getZone(PROJECT, "unit").get("description"));
        assertFalse(service.getZone(PROJECT, "unit").containsKey("labels"));
        assertEquals(3, names(service.listOperations(PROJECT, "unit", null, null, "id"), "operations", "id").size());
        assertEquals(400, refused(() -> service.listOperations(PROJECT, "unit", null, null, "size"))
                .getHttpStatus());
    }

    @Test
    void labelWithAnEmptyValueIsKeptOnCreateAndUpdate() {
        Map<String, Object> labelled = Map.of("name", "unit", "dnsName", "unit.example.", "description", "d",
                "labels", Map.of("env", ""));
        assertEquals(Map.of("env", ""), service.createZone(PROJECT, labelled).get("labels"));

        service.updateZone(PROJECT, "unit", Map.of("labels", Map.of("team", "")), false);
        assertEquals(Map.of("team", ""), service.getZone(PROJECT, "unit").get("labels"));
        service.updateZone(PROJECT, "unit", Map.of("labels", Map.of()), false);
        assertFalse(service.getZone(PROJECT, "unit").containsKey("labels"));
    }

    @Test
    void changesListInNumericOrderAcrossPages() {
        service.createZone(PROJECT, ZONE);
        for (int i = 1; i <= 11; i++) {
            service.createChange(PROJECT, "unit", additions(a("host" + i + ".unit.example.", "10.0.0." + i)));
        }

        Map<String, Object> first = service.listChanges(PROJECT, "unit", 10, null, null, null);
        assertEquals(List.of("0", "1", "2", "3", "4", "5", "6", "7", "8", "9"), names(first, "changes", "id"));
        Map<String, Object> second = service.listChanges(PROJECT, "unit", 10, (String) first.get("nextPageToken"),
                null, null);
        assertEquals(List.of("10", "11"), names(second, "changes", "id"));
        assertFalse(second.containsKey("nextPageToken"));
        assertEquals("11", names(service.listChanges(PROJECT, "unit", 1, null, "changeSequence", "descending"),
                "changes", "id").getFirst());
        assertEquals(400, refused(() -> service.listChanges(PROJECT, "unit", null, null, null, "sideways"))
                .getHttpStatus());

        Map<String, Object> sets = service.listRecordSets(PROJECT, "unit", 5000, null, null, null);
        assertEquals(13, ((List<?>) sets.get("rrsets")).size());
        Map<String, Object> page = service.listRecordSets(PROJECT, "unit", 12, null, null, null);
        assertEquals(1, ((List<?>) service.listRecordSets(PROJECT, "unit", 12,
                (String) page.get("nextPageToken"), null, null).get("rrsets")).size());
    }

    @Test
    void recordSetsListFromTheApexDownByLabelNotByText() {
        service.createZone(PROJECT, ZONE);
        service.createChange(PROJECT, "unit", additions(a("a.b.unit.example.", "10.0.0.1"),
                a("ab.unit.example.", "10.0.0.2"), a("b.a.unit.example.", "10.0.0.3")));

        assertEquals(List.of("unit.example.", "unit.example.", "b.a.unit.example.", "ab.unit.example.",
                        "a.b.unit.example."),
                names(service.listRecordSets(PROJECT, "unit", null, null, null, null), "rrsets", "name"));
    }

    @Test
    void numericZoneIdReachesEveryResourceButOnlyInItsOwnProject() {
        String id = (String) service.createZone(PROJECT, ZONE).get("id");
        service.createRecordSet(PROJECT, id, WWW);
        Map<String, Object> operation = service.updateZone(PROJECT, id, Map.of("description", "by id"), false);

        assertEquals(60, service.patchRecordSet(PROJECT, id, "www.unit.example.", "A", Map.of("ttl", 60))
                .get("ttl"));
        assertEquals(60, service.getRecordSet(PROJECT, id, "www.unit.example.", "A").get("ttl"));
        assertEquals("done", service.getOperation(PROJECT, id, (String) operation.get("id")).get("status"));
        assertEquals("done", service.getChange(PROJECT, id, "0").get("status"));
        service.deleteRecordSet(PROJECT, id, "www.unit.example.", "A");

        assertEquals(404, refused(() -> service.getZone("other-project", id)).getHttpStatus());
        assertEquals(404, refused(() -> service.createRecordSet("other-project", id, WWW)).getHttpStatus());
    }

    @Test
    void changeWhoseRecordSetsCannotBeSavedLeavesTheZoneAsItWas(@TempDir Path tempDir) throws Exception {
        Path file = tempDir.resolve("clouddns-rrsets.json");
        PersistentStorage<String, RecordSet> savedRecordSets =
                new PersistentStorage<>(file, new TypeReference<Map<String, RecordSet>>() {});
        CloudDnsService saving = new CloudDnsService(zones, savedRecordSets, changes, operations, null, null);
        saving.createZone(PROJECT, ZONE);
        saving.createRecordSet(PROJECT, "unit", WWW);
        int changesBefore = ((List<?>) saving.listChanges(PROJECT, "unit", null, null, null, null)
                .get("changes")).size();
        // A directory where the store writes its temporary file makes every save of the store fail.
        Files.createDirectory(tempDir.resolve("clouddns-rrsets.json.tmp"));

        assertThrows(StorageException.class, () -> saving.createChange(PROJECT, "unit", Map.of(
                "deletions", List.of(WWW), "additions", List.of(a("www.unit.example.", "10.0.0.2")))));

        assertEquals(List.of("10.0.0.1"), saving.getRecordSet(PROJECT, "unit", "www.unit.example.", "A")
                .get("rrdatas"));
        assertTrue(names(saving.listRecordSets(PROJECT, "unit", null, null, null, null), "rrsets", "name")
                .contains("www.unit.example."));
        assertEquals(changesBefore, ((List<?>) saving.listChanges(PROJECT, "unit", null, null, null, null)
                .get("changes")).size());
        PersistentStorage<String, RecordSet> reloaded =
                new PersistentStorage<>(file, new TypeReference<Map<String, RecordSet>>() {});
        reloaded.load();
        assertEquals(savedRecordSets.keys(), reloaded.keys());
        // The batch replaces a set under the same key, so the saved address is what shows a write that slipped through.
        assertEquals(List.of(List.of("10.0.0.1")), reloaded.scan(key -> true).stream()
                .filter(set -> set.name().equals("www.unit.example.") && set.type().equals("A"))
                .map(RecordSet::rrdatas).toList());
    }
}
