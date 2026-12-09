package io.floci.gcp.services.secretmanager;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;

/**
 * The writable fields of a secret, as a create or an update sends them over either transport; null where the
 * request leaves one out. {@code expireTime} and {@code ttl} are the two members of the {@code expiration} oneof.
 */
public record SecretFields(String replicationType, Map<String, String> labels, Map<String, String> annotations,
                           Instant expireTime, Duration ttl) {
}
