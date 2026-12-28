package io.floci.gcp.services.compute;

import io.floci.gcp.core.common.GcpException;
import io.floci.gcp.core.common.JsonNodes;
import jakarta.enterprise.context.ApplicationScoped;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;
import java.time.Instant;
import java.util.*;
import static io.floci.gcp.services.compute.ComputeService.*;

@ApplicationScoped
public class ComputeWorkloadResources implements ComputeResourceHandler {
    public boolean handles(String kind) { return Set.of("instances", "disks").contains(kind); }
    public void create(ComputeService.Context c, ObjectNode r) {
        c.scope("zones");
        if (c.collection().equals("disks")) { disk(c, r); return; }
        machine(c, r);
        ComputeResourcePolicyResources.validateAttached(c, r, "instances");
        List<ObjectNode> nics = objectArray(r, "networkInterfaces");
        if (nics.size() != 1) { throw GcpException.unimplemented("Exactly one IPv4 NIC is required"); }
        ObjectNode nic = nics.getFirst();
        String region = c.scope().substring(6, c.scope().lastIndexOf('-'));
        if (!nic.hasNonNull("subnetwork") && nic.hasNonNull("network")) {
            // An auto mode network has one automatic subnet per region, so naming the network is enough.
            ObjectNode network = c.reference(nic, "network", "networks");
            if (JsonNodes.asBoolean(network.path("autoCreateSubnetworks"))) {
                nic.put("subnetwork", "regions/" + region + "/subnetworks/" + JsonNodes.text(network.path("name")));
            }
        }
        ObjectNode subnet = c.reference(nic, "subnetwork", "subnetworks");
        if (!JsonNodes.text(subnet.path("region")).equals(c.link("regions/" + region))) { throw GcpException.invalidArgument("VM and subnet regions differ"); }
        if (nic.has("network")) {
            c.reference(nic, "network", "networks");
            if (!nic.path("network").equals(subnet.path("network"))) { throw GcpException.invalidArgument("NIC network does not own subnet"); }
        }
        nic.set("network", subnet.path("network")); nic.put("name", "nic0");
        nic.put("networkIP", ComputeNetworkResources.allocatePrivate(c, subnet, JsonNodes.text(nic.path("networkIP"), "")));
        for (ObjectNode access : objectArray(nic, "accessConfigs")) { access(c, r, access); }
        if (nic.path("accessConfigs").size() > 1) { throw GcpException.invalidArgument("One IPv4 access config is supported"); }
        ObjectNode metadata = objectField(r, "metadata");
        objectArray(metadata, "items");
        metadata.put("fingerprint", fingerprint());
        ObjectNode tags = objectField(r, "tags");
        for (JsonNode tag : tags.path("items")) { name(JsonNodes.text(tag)); }
        tags.put("fingerprint", fingerprint());
        List<ObjectNode> disks = objectArray(r, "disks");
        if (disks.isEmpty()) { throw GcpException.invalidArgument("A boot disk is required"); }
        int index = 0, boots = 0;
        for (ObjectNode attachment : disks) {
            if (JsonNodes.asBoolean(attachment.path("boot"))) { boots++; }
            if (attachment.has("initializeParams")) {
                if (attachment.has("source")) { throw GcpException.invalidArgument("Specify source or initializeParams, not both"); }
                ObjectNode params = requireObject(attachment.remove("initializeParams"), "initializeParams");
                String diskName = JsonNodes.text(params.path("diskName"), c.name() + (index == 0 ? "" : "-disk-" + index));
                name(diskName);
                String key = c.scope() + "/disks/" + diskName;
                if (c.state.resources.containsKey(key)) { throw GcpException.alreadyExists("Disk already exists: " + diskName); }
                ObjectNode disk = params.deepCopy();
                disk.put("name", diskName).put("id", Long.toString(++c.state.sequence)).put("kind", "compute#disk")
                        .put("selfLink", c.link(key)).put("zone", c.link(c.scope())).put("creationTimestamp", Instant.now().toString())
                        .put("labelFingerprint", fingerprint());
                if (params.has("diskSizeGb")) { disk.set("sizeGb", params.get("diskSizeGb")); }
                if (params.has("diskType")) { disk.set("type", params.get("diskType")); }
                disk.remove(List.of("diskSizeGb", "diskType", "diskName"));
                disk(c.child(key), disk);
                c.put(key, disk);
                attachment.put("source", c.link(key));
                attach(c, r, attachment, index++, true);
            } else { attach(c, r, attachment, index++, false); }
        }
        if (boots != 1) { throw GcpException.invalidArgument("Exactly one boot disk is required"); }
        c.transition(r, "PROVISIONING", "RUNNING");
        r.put("lastStartTimestamp", Instant.now().toString());
        c.runtime(ComputeInstanceRuntime.Kind.LAUNCH, r);
    }
    private void machine(ComputeService.Context c, ObjectNode r) {
        c.reference(r, "machineType", "machineTypes");
        if (!JsonNodes.text(r.path("machineType")).startsWith(c.link(c.scope() + "/machineTypes/"))) { throw GcpException.invalidArgument("Machine type must be in VM zone"); }
        for (ObjectNode accelerator : objectArray(r, "guestAccelerators")) {
            c.reference(accelerator, "acceleratorType", "acceleratorTypes");
            if (!JsonNodes.text(accelerator.path("acceleratorType")).startsWith(c.link(c.scope() + "/acceleratorTypes/"))) {
                throw GcpException.invalidArgument("Accelerator type must be in VM zone");
            }
            integer(JsonNodes.text(accelerator.path("acceleratorCount")), 1, 4, "acceleratorCount");
        }
        if (r.has("scheduling")) { requireObject(r.get("scheduling"), "scheduling"); }
        if (!r.path("guestAccelerators").isEmpty() && !JsonNodes.text(r.path("scheduling").path("onHostMaintenance")).equals("TERMINATE")) {
            throw GcpException.invalidArgument("GPU instances require onHostMaintenance=TERMINATE");
        }
    }
    private void disk(ComputeService.Context c, ObjectNode r) {
        c.scope("zones");
        if (!r.has("type")) { r.put("type", c.scope() + "/diskTypes/pd-standard"); }
        c.reference(r, "type", "diskTypes");
        if (!JsonNodes.text(r.path("type")).startsWith(c.link(c.scope() + "/diskTypes/"))) { throw GcpException.invalidArgument("Disk type must be in disk zone"); }
        int sources = 0, sourceSize = 0;
        for (String source : List.of("sourceImage", "sourceSnapshot")) {
            if (r.has(source)) {
                sources++;
                ObjectNode original = c.reference(r, source, source.equals("sourceImage") ? "images" : "snapshots");
                sourceSize = JsonNodes.asInt(original.path("diskSizeGb"));
                r.put(source + "Id", JsonNodes.text(original.path("id")));
                if (source.equals("sourceImage") && !ComputePublicImages.isPublicReference(JsonNodes.text(r.path(source)))) {
                    ObjectNode image = c.object();
                    if (original.has("name")) { image.set("name", original.get("name")); }
                    if (original.has("family")) { image.set("family", original.get("family")); }
                    c.state.diskImages.put(c.key(), image);
                }
            }
        }
        if (sources > 1) { throw GcpException.invalidArgument("Only one disk source is allowed"); }
        int size = integer(JsonNodes.text(r.path("sizeGb"), Integer.toString(Math.max(sourceSize, 10))), 1, 65536, "sizeGb");
        if (size < sourceSize) { throw GcpException.invalidArgument("Disk is smaller than its source"); }
        r.put("sizeGb", Integer.toString(size));
        performance(r); labels(r.path("labels"));
        ComputeResourcePolicyResources.validateAttached(c, r, "disks");
        r.putArray("users"); c.transition(r, "CREATING", "READY");
    }
    private static void performance(ObjectNode r) {
        String type = JsonNodes.text(r.path("type")); type = type.substring(type.lastIndexOf('/') + 1);
        if (!type.startsWith("hyperdisk-") && (r.has("provisionedIops") || r.has("provisionedThroughput"))) {
            throw GcpException.invalidArgument("Provisioned performance requires a supported Hyperdisk type");
        }
        if (r.has("provisionedIops")) {
            if (type.equals("hyperdisk-throughput")) { throw GcpException.invalidArgument("This disk type does not support provisionedIops"); }
            int min = type.equals("hyperdisk-balanced") ? 3000 : 2;
            int max = type.equals("hyperdisk-balanced") ? 160000 : 350000;
            r.put("provisionedIops", Integer.toString(integer(JsonNodes.text(r.path("provisionedIops")), min, max, "provisionedIops")));
        }
        if (r.has("provisionedThroughput")) {
            if (type.equals("hyperdisk-extreme")) { throw GcpException.invalidArgument("This disk type does not support provisionedThroughput"); }
            r.put("provisionedThroughput", Integer.toString(integer(JsonNodes.text(r.path("provisionedThroughput")), type.equals("hyperdisk-balanced") ? 140 : 10, 2400, "provisionedThroughput")));
        }
    }
    public void update(ComputeService.Context c, ObjectNode r, ObjectNode body, String verb) {
        if (!c.collection().equals("disks")) { ComputeResourceHandler.super.update(c, r, body, verb); return; }
        if (body.has("type") && !c.path(JsonNodes.text(body.path("type"))).equals(c.path(JsonNodes.text(r.path("type"))))) {
            throw GcpException.unimplemented("Disk type changes are not implemented");
        }
        for (String field : List.of("sizeGb", "provisionedIops", "provisionedThroughput")) {
            if (body.has(field)) {
                if (field.equals("sizeGb") && JsonNodes.asLong(body.path(field)) < JsonNodes.asLong(r.path(field))) { throw GcpException.invalidArgument("Disk shrinking is not supported"); }
                r.set(field, body.get(field));
            }
        }
        if (body.has("sizeGb")) { r.put("sizeGb", Integer.toString(integer(JsonNodes.text(body.path("sizeGb")), 1, 65536, "sizeGb"))); }
        performance(r);
    }
    public void action(ComputeService.Context c, ObjectNode r, String action, ObjectNode body, Map<String,String> query) {
        if (c.collection().equals("disks")) {
            if (action.equals("resize")) { update(c, r, body, "PATCH"); return; }
            if (action.equals("addResourcePolicies") || action.equals("removeResourcePolicies")) {
                ComputeResourcePolicyResources.change(c, r, body, action.startsWith("add")); return;
            }
            ComputeResourceHandler.super.action(c, r, action, body, query); return;
        }
        switch (action) {
            case "start" -> {
                requireState(r, "TERMINATED");
                for (JsonNode nic : r.path("networkInterfaces")) {
                    for (JsonNode access : nic.path("accessConfigs")) { if (!access.has("natIP")) { access(c, r, (ObjectNode) access); } }
                }
                c.transition(r, "PROVISIONING", "RUNNING"); r.put("lastStartTimestamp", Instant.now().toString());
                c.runtime(ComputeInstanceRuntime.Kind.START, r);
            }
            case "stop" -> {
                requireState(r, "RUNNING");
                for (JsonNode nic : r.path("networkInterfaces")) {
                    for (JsonNode access : nic.path("accessConfigs")) {
                        String ip = JsonNodes.text(access.path("natIP"));
                        if (reserved(c, ip) == null) { ((ObjectNode) access).remove("natIP"); }
                    }
                }
                c.transition(r, "STOPPING", "TERMINATED"); r.put("lastStopTimestamp", Instant.now().toString());
                c.runtime(ComputeInstanceRuntime.Kind.STOP, r);
            }
            case "reset" -> {
                requireState(r, "RUNNING"); r.put("lastStartTimestamp", Instant.now().toString());
                c.runtime(ComputeInstanceRuntime.Kind.RESTART, r);
            }
            case "setMachineType" -> {
                requireState(r, "TERMINATED"); r.put("machineType", required(body, "machineType")); machine(c, r);
                // The container is recreated with the new limits on the next start.
                c.runtime(ComputeInstanceRuntime.Kind.REMOVE, r);
            }
            case "addResourcePolicies", "removeResourcePolicies" ->
                    ComputeResourcePolicyResources.change(c, r, body, action.startsWith("add"));
            case "setMetadata", "setTags" -> {
                String field = action.equals("setTags") ? "tags" : "metadata";
                checkFingerprint((ObjectNode) r.get(field), body, "fingerprint");
                if (field.equals("tags")) { for (JsonNode tag : body.path("items")) { name(JsonNodes.text(tag)); } }
                if (field.equals("metadata")) { objectArray(body, "items"); }
                ObjectNode replacement = body.deepCopy(); replacement.put("fingerprint", fingerprint()); r.set(field, replacement);
                if (field.equals("metadata") && ComputeService.STARTED.contains(JsonNodes.text(r.path("status")))) {
                    c.runtime(ComputeInstanceRuntime.Kind.METADATA, r);
                }
            }
            case "attachDisk" -> {
                if (JsonNodes.asBoolean(body.path("boot"))) { throw GcpException.invalidArgument("A boot disk is already attached"); }
                attach(c, r, body, r.path("disks").size(), false); r.withArray("disks").add(body);
            }
            case "detachDisk" -> {
                String device = query.get("deviceName");
                ObjectNode attachment = attachment(r, device);
                if (JsonNodes.asBoolean(attachment.path("boot"))) { throw GcpException.failedPrecondition("Cannot detach the boot disk"); }
                detach(c, r, attachment);
                ArrayNode disks = (ArrayNode) r.get("disks");
                for (int i = 0; i < disks.size(); i++) { if (JsonNodes.text(disks.get(i).path("deviceName")).equals(device)) { disks.remove(i); break; } }
            }
            case "setDiskAutoDelete" -> {
                if (!Set.of("true", "false").contains(query.getOrDefault("autoDelete", ""))) { throw GcpException.invalidArgument("autoDelete is required"); }
                attachment(r, query.get("deviceName")).put("autoDelete", Boolean.parseBoolean(query.get("autoDelete")));
            }
            case "addAccessConfig" -> {
                ObjectNode nic = nic(r, query.get("networkInterface"));
                if (!nic.path("accessConfigs").isEmpty()) { throw GcpException.alreadyExists("An external access config already exists"); }
                access(c, r, body); nic.withArray("accessConfigs").add(body);
            }
            case "deleteAccessConfig" -> {
                ObjectNode nic = nic(r, query.get("networkInterface"));
                boolean matches = false;
                for (JsonNode access : nic.path("accessConfigs")) {
                    if (JsonNodes.text(access.path("name")).equals(query.get("accessConfig"))) { release(c, JsonNodes.text(access.path("natIP")), JsonNodes.text(r.path("selfLink"))); matches = true; }
                }
                if (!matches) { throw GcpException.notFound("Access config not found"); }
                nic.putArray("accessConfigs");
            }
            default -> ComputeResourceHandler.super.action(c, r, action, body, query);
        }
    }
    public void delete(ComputeService.Context c, ObjectNode r) {
        if (c.collection().equals("disks")) {
            if (!r.path("users").isEmpty()) { throw GcpException.failedPrecondition("Disk is attached"); }
            return;
        }
        if (JsonNodes.asBoolean(r.path("deletionProtection"))) { throw GcpException.failedPrecondition("Deletion protection is enabled"); }
        for (JsonNode disk : r.path("disks")) {
            detach(c, r, (ObjectNode) disk);
            if (JsonNodes.asBoolean(disk.path("autoDelete"))) {
                String diskKey = c.path(JsonNodes.text(disk.path("source")));
                c.state.resources.remove(diskKey);
                c.state.diskImages.remove(diskKey);
                c.dropIamPolicy(diskKey);
            }
        }
        for (JsonNode nic : r.path("networkInterfaces")) {
            for (JsonNode access : nic.path("accessConfigs")) { release(c, JsonNodes.text(access.path("natIP")), JsonNodes.text(r.path("selfLink"))); }
        }
        c.runtime(ComputeInstanceRuntime.Kind.REMOVE, r);
    }
    private void attach(ComputeService.Context c, ObjectNode instance, ObjectNode attachment, int index, boolean creating) {
        String source = required(attachment, "source");
        if (!c.path(source).startsWith(c.scope() + "/disks/")) { throw GcpException.invalidArgument("Disk and VM zones differ"); }
        ObjectNode disk = c.require(source);
        if (!creating) { c.ready(disk); }
        if (!disk.path("users").isEmpty()) { throw GcpException.failedPrecondition("Disk is already attached"); }
        String device = JsonNodes.text(attachment.path("deviceName"), JsonNodes.text(disk.path("name"))); name(device);
        for (JsonNode existing : instance.path("disks")) {
            if (existing != attachment && JsonNodes.text(existing.path("deviceName")).equals(device)) { throw GcpException.invalidArgument("Duplicate deviceName"); }
        }
        attachment.put("source", JsonNodes.text(disk.path("selfLink"))).put("deviceName", device).put("index", index)
                .put("type", "PERSISTENT").put("mode", JsonNodes.text(attachment.path("mode"), "READ_WRITE"));
        if (!Set.of("READ_WRITE", "READ_ONLY").contains(JsonNodes.text(attachment.path("mode")))) { throw GcpException.invalidArgument("Invalid disk mode"); }
        attachment.put("diskSizeGb", JsonNodes.text(disk.path("sizeGb")));
        disk.withArray("users").add(JsonNodes.text(instance.path("selfLink")));
    }
    private void detach(ComputeService.Context c, ObjectNode instance, ObjectNode attachment) {
        ObjectNode disk = c.require(JsonNodes.text(attachment.path("source")));
        disk.putArray("users");
    }
    private static void requireState(ObjectNode r, String status) {
        if (!JsonNodes.text(r.path("status")).equals(status)) { throw GcpException.failedPrecondition("Instance must be " + status); }
    }
    private static ObjectNode attachment(ObjectNode r, String name) {
        for (JsonNode disk : r.path("disks")) { if (JsonNodes.text(disk.path("deviceName")).equals(name)) { return (ObjectNode) disk; } }
        throw GcpException.notFound("Disk attachment not found");
    }
    private static ObjectNode nic(ObjectNode r, String name) {
        for (JsonNode nic : r.path("networkInterfaces")) { if (JsonNodes.text(nic.path("name")).equals(name)) { return (ObjectNode) nic; } }
        throw GcpException.notFound("Network interface not found");
    }
    private static ObjectNode reserved(ComputeService.Context c, String ip) {
        return c.state.resources.values().stream().filter(a -> JsonNodes.text(a.path("kind")).equals("compute#address")
                && JsonNodes.text(a.path("address")).equals(ip)).findFirst().orElse(null);
    }
    private static void access(ComputeService.Context c, ObjectNode instance, ObjectNode access) {
        if (!JsonNodes.text(access.path("type"), "ONE_TO_ONE_NAT").equals("ONE_TO_ONE_NAT")) { throw GcpException.unimplemented("Only IPv4 ONE_TO_ONE_NAT is supported"); }
        access.put("type", "ONE_TO_ONE_NAT").put("name", JsonNodes.text(access.path("name"), "External NAT"));
        if (access.has("natIP")) {
            ObjectNode address = reserved(c, JsonNodes.text(access.path("natIP")));
            if (address == null || !address.path("users").isEmpty() || !JsonNodes.text(address.path("addressType")).equals("EXTERNAL")) { throw GcpException.invalidArgument("natIP must be an available reserved external address"); }
            String region = c.scope().substring(6, c.scope().lastIndexOf('-'));
            if (!JsonNodes.text(address.path("region")).equals(c.link("regions/" + region))) { throw GcpException.invalidArgument("External address and instance regions differ"); }
            ComputeNetworkResources.claim(address, JsonNodes.text(instance.path("selfLink")));
        } else { access.put("natIP", ComputeNetworkResources.allocateExternal(c)); }
    }
    private static void release(ComputeService.Context c, String ip, String instance) {
        ObjectNode address = reserved(c, ip);
        if (address != null) { ComputeNetworkResources.release(address, instance); }
    }
}
