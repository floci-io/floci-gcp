package io.floci.gcp.core.common;

import com.google.protobuf.Descriptors.FieldDescriptor;
import com.google.protobuf.FieldMask;
import com.google.protobuf.Message;
import com.google.protobuf.util.FieldMaskUtil;

import java.util.Collection;

/** Applies the {@code updateMask} of a REST update to a protobuf resource. */
public final class ProtoFieldMasks {

    private ProtoFieldMasks() {}

    /**
     * Overwrites the masked fields or, without a mask, every field the request sets. {@code *} is a full
     * replacement (AIP-134): it also clears the fields the request leaves out.
     */
    public static void merge(Message requested, String updateMask, Message.Builder target) {
        String paths = updateMask == null ? "" : updateMask.replace(" ", "");
        FieldMask mask;
        if (paths.isEmpty() || paths.equals("*")) {
            Collection<FieldDescriptor> fields = paths.isEmpty()
                    ? requested.getAllFields().keySet() : requested.getDescriptorForType().getFields();
            mask = FieldMask.newBuilder().addAllPaths(fields.stream().map(FieldDescriptor::getName).toList()).build();
        } else {
            mask = FieldMaskUtil.fromJsonString(paths);
            if (!FieldMaskUtil.isValid(requested.getDescriptorForType(), mask)) {
                throw GcpException.invalidArgument("Invalid update_mask: " + updateMask);
            }
        }
        FieldMaskUtil.merge(mask, requested, target, new FieldMaskUtil.MergeOptions()
                .setReplaceMessageFields(true)
                .setReplaceRepeatedFields(true)
                .setReplacePrimitiveFields(true));
    }
}
