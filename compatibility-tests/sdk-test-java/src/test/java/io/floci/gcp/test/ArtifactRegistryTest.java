package io.floci.gcp.test;

import com.google.api.gax.rpc.NotFoundException;
import com.google.devtools.artifactregistry.v1.ArtifactRegistryClient;
import com.google.devtools.artifactregistry.v1.Repository;
import com.google.iam.v1.Binding;
import com.google.iam.v1.GetIamPolicyRequest;
import com.google.iam.v1.Policy;
import com.google.iam.v1.SetIamPolicyRequest;
import com.google.protobuf.FieldMask;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class ArtifactRegistryTest {

    private static final String PARENT = "projects/" + TestFixtures.projectId() + "/locations/us-west1";
    private static final String REPOSITORY_ID = "images-" + Long.toString(System.currentTimeMillis(), 36);
    private static final String REPOSITORY = PARENT + "/repositories/" + REPOSITORY_ID;

    private static ArtifactRegistryClient client;

    @BeforeAll
    static void setUp() throws IOException {
        client = TestFixtures.artifactRegistryClient();
    }

    @AfterAll
    static void tearDown() {
        if (client != null) {
            client.close();
        }
    }

    @Test
    @Order(1)
    void createRepository() throws Exception {
        Repository created = client.createRepositoryAsync(PARENT, Repository.newBuilder()
                        .setFormat(Repository.Format.DOCKER)
                        .setDescription("compat")
                        .putLabels("env", "test")
                        .build(), REPOSITORY_ID)
                .get(30, TimeUnit.SECONDS);

        assertThat(created.getName()).isEqualTo(REPOSITORY);
        Repository read = client.getRepository(REPOSITORY);
        assertThat(read.getFormat()).isEqualTo(Repository.Format.DOCKER);
        assertThat(read.getMode()).isEqualTo(Repository.Mode.STANDARD_REPOSITORY);
        assertThat(read.getRegistryUri())
                .isEqualTo("us-west1-docker.pkg.dev/" + TestFixtures.projectId() + "/" + REPOSITORY_ID);
        assertThat(read.hasCreateTime()).isTrue();
    }

    @Test
    @Order(2)
    void listRepositories() {
        List<String> names = new ArrayList<>();
        for (Repository repository : client.listRepositories(PARENT).iterateAll()) {
            names.add(repository.getName());
        }
        assertThat(names).contains(REPOSITORY);
    }

    @Test
    @Order(3)
    void updateChangesOnlyTheMaskedField() {
        client.updateRepository(Repository.newBuilder()
                        .setName(REPOSITORY)
                        .setDescription("changed")
                        .putLabels("env", "ignored")
                        .build(),
                FieldMask.newBuilder().addPaths("description").build());

        Repository read = client.getRepository(REPOSITORY);
        assertThat(read.getDescription()).isEqualTo("changed");
        assertThat(read.getLabelsMap()).containsEntry("env", "test");
    }

    @Test
    @Order(4)
    void iamPolicyRoundTrips() {
        Binding binding = Binding.newBuilder()
                .setRole("roles/artifactregistry.reader")
                .addMembers("user:compat@example.com")
                .build();
        client.setIamPolicy(SetIamPolicyRequest.newBuilder()
                .setResource(REPOSITORY)
                .setPolicy(Policy.newBuilder().addBindings(binding))
                .build());

        Policy policy = client.getIamPolicy(GetIamPolicyRequest.newBuilder().setResource(REPOSITORY).build());
        assertThat(policy.getBindingsList()).containsExactly(binding);
    }

    @Test
    @Order(5)
    void deleteRepository() throws Exception {
        client.deleteRepositoryAsync(REPOSITORY).get(30, TimeUnit.SECONDS);

        assertThatThrownBy(() -> client.getRepository(REPOSITORY)).isInstanceOf(NotFoundException.class);
    }
}
