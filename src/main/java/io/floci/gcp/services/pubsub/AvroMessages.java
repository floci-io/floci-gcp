package io.floci.gcp.services.pubsub;

import io.floci.gcp.core.common.GcpException;
import org.apache.avro.Schema;

/** Checks a message against an Avro schema in the encoding of its topic. */
final class AvroMessages {

    enum Encoding { JSON, BINARY }

    private AvroMessages() {}

    static void validate(Schema schema, Encoding encoding, byte[] data) {
        switch (encoding) {
            case JSON -> AvroJsonMessage.validate(schema, data);
            case BINARY -> AvroBinaryMessage.validate(schema, data);
        }
    }

    /** Pub/Sub ends the reason with a period of its own, so a reason that is a sentence ends with two. */
    static GcpException refused(String reason) {
        return GcpException.invalidArgument("Invalid data in message: " + reason + ".");
    }
}
