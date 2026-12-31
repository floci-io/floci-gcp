package io.floci.gcp.services.datastore;

import com.google.datastore.v1.Key;
import com.google.datastore.v1.Value;
import com.google.protobuf.ByteString;
import com.google.protobuf.Timestamp;
import com.google.type.LatLng;
import io.floci.gcp.core.common.GcpException;

/**
 * Datastore's order over values: by type first, where integers and timestamps count as one type and so do strings
 * and blobs, then within the type.
 *
 * @see <a href="https://docs.cloud.google.com/datastore/docs/concepts/entities#value_type_ordering">Value type
 *      ordering</a>
 */
final class DatastoreValueOrder {

    private DatastoreValueOrder() {}

    static int compare(Value left, Value right) {
        int byType = Integer.compare(typeRank(left), typeRank(right));
        if (byType != 0) {
            return byType;
        }
        return switch (left.getValueTypeCase()) {
            case INTEGER_VALUE, TIMESTAMP_VALUE -> Long.compare(integerOf(left), integerOf(right));
            case BOOLEAN_VALUE -> Boolean.compare(left.getBooleanValue(), right.getBooleanValue());
            case STRING_VALUE, BLOB_VALUE -> compareBytes(bytesOf(left), bytesOf(right));
            case DOUBLE_VALUE -> Double.compare(left.getDoubleValue(), right.getDoubleValue());
            case GEO_POINT_VALUE -> compareGeoPoints(left.getGeoPointValue(), right.getGeoPointValue());
            case KEY_VALUE -> compareKeys(left.getKeyValue(), right.getKeyValue());
            default -> 0;
        };
    }

    /** By ancestor path, kind and identifier, where numeric ids come before names. */
    static int compareKeys(Key left, Key right) {
        int length = Math.min(left.getPathCount(), right.getPathCount());
        for (int i = 0; i < length; i++) {
            int byElement = comparePathElements(left.getPath(i), right.getPath(i));
            if (byElement != 0) {
                return byElement;
            }
        }
        return Integer.compare(left.getPathCount(), right.getPathCount());
    }

    private static int comparePathElements(Key.PathElement left, Key.PathElement right) {
        int byKind = compareBytes(left.getKindBytes(), right.getKindBytes());
        if (byKind != 0) {
            return byKind;
        }
        if (left.hasName() != right.hasName()) {
            return left.hasName() ? 1 : -1;
        }
        return left.hasName()
                ? compareBytes(left.getNameBytes(), right.getNameBytes())
                : Long.compare(left.getId(), right.getId());
    }

    private static int typeRank(Value value) {
        return switch (value.getValueTypeCase()) {
            case NULL_VALUE, VALUETYPE_NOT_SET -> 0;
            case INTEGER_VALUE, TIMESTAMP_VALUE -> 1;
            case BOOLEAN_VALUE -> 2;
            case STRING_VALUE, BLOB_VALUE -> 3;
            case DOUBLE_VALUE -> 4;
            case GEO_POINT_VALUE -> 5;
            case KEY_VALUE -> 6;
            case ENTITY_VALUE, ARRAY_VALUE ->
                    throw GcpException.invalidArgument("Entity and array values cannot be compared");
        };
    }

    /** A timestamp counts as its microseconds since the epoch. */
    private static long integerOf(Value value) {
        if (value.hasIntegerValue()) {
            return value.getIntegerValue();
        }
        Timestamp timestamp = value.getTimestampValue();
        return timestamp.getSeconds() * 1_000_000 + timestamp.getNanos() / 1_000;
    }

    private static ByteString bytesOf(Value value) {
        return value.hasStringValue() ? value.getStringValueBytes() : value.getBlobValue();
    }

    private static int compareBytes(ByteString left, ByteString right) {
        return ByteString.unsignedLexicographicalComparator().compare(left, right);
    }

    private static int compareGeoPoints(LatLng left, LatLng right) {
        int byLatitude = Double.compare(left.getLatitude(), right.getLatitude());
        return byLatitude != 0 ? byLatitude : Double.compare(left.getLongitude(), right.getLongitude());
    }
}
