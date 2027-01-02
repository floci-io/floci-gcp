package io.floci.gcp.services.pubsub;

import com.google.protobuf.Descriptors.Descriptor;
import com.google.protobuf.Descriptors.FieldDescriptor;
import com.google.pubsub.v1.Snapshot;
import com.google.pubsub.v1.Subscription;
import com.google.pubsub.v1.Topic;
import io.floci.gcp.core.common.GcpException;

import java.util.List;
import java.util.Set;

/** The checks Pub/Sub runs on the paths of an update mask. Paths are proto field paths. */
enum UpdateMaskPaths {

    SNAPSHOT(Snapshot.getDescriptor(), Set.of("name", "topic", "expire_time")),
    SUBSCRIPTION(Subscription.getDescriptor(), Set.of("name", "topic", "detached", "state", "filter",
            "enable_message_ordering", "analytics_hub_subscription_info", "cloud_storage_config.state")),
    TOPIC(Topic.getDescriptor(), Set.of("name", "satisfies_pzs"));

    private final Descriptor resource;
    private final Set<String> immutable;

    UpdateMaskPaths(Descriptor resource, Set<String> immutable) {
        this.resource = resource;
        this.immutable = immutable;
    }

    void requirePresent(List<String> paths) {
        if (paths.isEmpty()) {
            throw GcpException.invalidArgument("The update_mask in the Update" + resource.getName()
                    + "Request must be set, and must contain a non-empty paths list.");
        }
    }

    /** Refuses the first path that names no field or a field that cannot change. */
    void requireMutable(List<String> paths) {
        for (String path : paths) {
            if (!isField(path)) {
                throw refused("'" + path + "' is not a known " + resource.getName() + " field. Note that field paths"
                        + " must be of the form 'push_config' rather than 'pushConfig'.");
            }
            if (immutable.contains(path)) {
                throw refused("the '" + path + "' field in the " + resource.getName() + " is not mutable.");
            }
        }
    }

    private boolean isField(String path) {
        Descriptor message = resource;
        for (String name : path.split("\\.", -1)) {
            FieldDescriptor field = message == null ? null : message.findFieldByName(name);
            if (field == null) {
                return false;
            }
            boolean hasFields = field.getJavaType() == FieldDescriptor.JavaType.MESSAGE && !field.isRepeated();
            message = hasFields ? field.getMessageType() : null;
        }
        return true;
    }

    private GcpException refused(String reason) {
        return GcpException.invalidArgument(
                "Invalid update_mask provided in the Update" + resource.getName() + "Request: " + reason);
    }
}
