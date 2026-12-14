package io.floci.gcp.test;

import com.google.api.gax.rpc.InvalidArgumentException;
import com.google.cloud.secretmanager.v1.CreateSecretRequest;
import com.google.cloud.secretmanager.v1.ProjectName;
import com.google.cloud.secretmanager.v1.Replication;
import com.google.cloud.secretmanager.v1.Secret;
import com.google.cloud.secretmanager.v1.SecretManagerServiceClient;
import com.google.cloud.secretmanager.v1.SecretName;
import com.google.cloud.secretmanager.v1.UpdateSecretRequest;
import com.google.protobuf.Duration;
import com.google.protobuf.FieldMask;
import com.google.protobuf.Timestamp;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.time.Instant;
import java.util.Map;
import java.util.stream.StreamSupport;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Labels, annotations and expiration through the Secret Manager client library, on both of its transports: gRPC,
 * and HttpJson, which sends the REST requests (with {@code updateMask} as a query parameter) that Terraform and
 * Pulumi also send.
 */
class SecretManagerMetadataTest {

    private static final String PROJECT_ID = TestFixtures.projectId();

    @ParameterizedTest
    @ValueSource(strings = {"grpc", "httpjson"})
    void labelsAnnotationsAndExpirationSurviveCreateGetListAndMaskedUpdates(String transport) throws IOException {
        String secretId = TestFixtures.uniqueName("metadata-" + transport);
        SecretName name = SecretName.of(PROJECT_ID, secretId);
        try (SecretManagerServiceClient client = "grpc".equals(transport)
                ? TestFixtures.secretManagerClient()
                : TestFixtures.secretManagerHttpJsonClient()) {
            Instant before = Instant.now();
            Secret created = client.createSecret(CreateSecretRequest.newBuilder()
                    .setParent(ProjectName.of(PROJECT_ID).toString())
                    .setSecretId(secretId)
                    .setSecret(Secret.newBuilder()
                            .setReplication(Replication.newBuilder()
                                    .setAutomatic(Replication.Automatic.getDefaultInstance()))
                            .putLabels("team", "payments")
                            .putLabels("tier", "")
                            .putAnnotations("owner.example", "platform")
                            .setTtl(Duration.newBuilder().setSeconds(3600)))
                    .build());
            try {
                assertThat(created.getLabelsMap()).isEqualTo(Map.of("team", "payments", "tier", ""));
                assertThat(created.getAnnotationsMap()).isEqualTo(Map.of("owner.example", "platform"));
                // ttl is input only: it sets expireTime and is not returned.
                assertThat(created.hasTtl()).isFalse();
                Instant expireTime = instant(created.getExpireTime());
                assertThat(expireTime).isBetween(before.plusSeconds(3590), Instant.now().plusSeconds(3610));

                Secret read = client.getSecret(name);
                assertThat(read.getLabelsMap()).isEqualTo(created.getLabelsMap());
                assertThat(read.getAnnotationsMap()).isEqualTo(created.getAnnotationsMap());
                assertThat(read.getExpireTime()).isEqualTo(created.getExpireTime());

                Secret listed = StreamSupport.stream(
                                client.listSecrets(ProjectName.of(PROJECT_ID)).iterateAll().spliterator(), false)
                        .filter(secret -> secret.getName().equals(name.toString()))
                        .findFirst()
                        .orElseThrow();
                assertThat(listed.getLabelsMap()).isEqualTo(created.getLabelsMap());

                // A mask naming only labels replaces them and leaves the other fields as they were.
                Secret relabelled = client.updateSecret(UpdateSecretRequest.newBuilder()
                        .setSecret(Secret.newBuilder().setName(name.toString()).putLabels("team", "billing"))
                        .setUpdateMask(FieldMask.newBuilder().addPaths("labels"))
                        .build());
                assertThat(relabelled.getLabelsMap()).isEqualTo(Map.of("team", "billing"));
                assertThat(relabelled.getAnnotationsMap()).isEqualTo(created.getAnnotationsMap());
                assertThat(relabelled.getExpireTime()).isEqualTo(created.getExpireTime());

                // A masked field the request leaves out is cleared.
                Secret cleared = client.updateSecret(UpdateSecretRequest.newBuilder()
                        .setSecret(Secret.newBuilder().setName(name.toString()))
                        .setUpdateMask(FieldMask.newBuilder().addPaths("annotations").addPaths("expire_time"))
                        .build());
                assertThat(cleared.getLabelsMap()).isEqualTo(Map.of("team", "billing"));
                assertThat(cleared.getAnnotationsMap()).isEmpty();
                assertThat(cleared.hasExpireTime()).isFalse();

                // update_mask is required.
                assertThatThrownBy(() -> client.updateSecret(UpdateSecretRequest.newBuilder()
                        .setSecret(Secret.newBuilder().setName(name.toString()).putLabels("team", "other"))
                        .build()))
                        .isInstanceOf(InvalidArgumentException.class);
                assertThat(client.getSecret(name).getLabelsMap()).isEqualTo(Map.of("team", "billing"));
            } finally {
                client.deleteSecret(name);
            }
        }
    }

    private static Instant instant(Timestamp timestamp) {
        return Instant.ofEpochSecond(timestamp.getSeconds(), timestamp.getNanos());
    }
}
