package io.floci.gcp.test;

import com.google.api.client.http.javanet.NetHttpTransport;
import com.google.api.client.json.gson.GsonFactory;
import com.google.api.gax.rpc.InvalidArgumentException;
import com.google.api.gax.rpc.PermissionDeniedException;
import com.google.api.services.cloudresourcemanager.CloudResourceManager;
import com.google.api.services.cloudresourcemanager.model.Binding;
import com.google.api.services.cloudresourcemanager.model.Expr;
import com.google.api.services.cloudresourcemanager.model.SetIamPolicyRequest;
import com.google.cloud.Identity;
import com.google.cloud.Policy;
import com.google.cloud.Role;
import com.google.cloud.bigtable.admin.v2.BigtableTableAdminClient;
import com.google.cloud.bigtable.admin.v2.models.CreateAuthorizedViewRequest;
import com.google.cloud.bigtable.admin.v2.models.CreateTableRequest;
import com.google.cloud.bigtable.admin.v2.models.FamilySubsets;
import com.google.cloud.bigtable.admin.v2.models.SubsetView;
import com.google.cloud.bigtable.data.v2.BigtableDataClient;
import com.google.cloud.bigtable.data.v2.models.AuthorizedViewId;
import com.google.cloud.bigtable.data.v2.models.Row;
import com.google.cloud.bigtable.data.v2.models.RowMutation;
import com.google.cloud.bigtable.data.v2.models.TableId;
import com.google.gson.JsonParser;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Bigtable table and authorized view IAM through the official admin and data clients, called with an emulator-issued
 * service-account token. Expects enforcement off unless {@code FLOCI_GCP_IAM_TEST_ENFORCEMENT=true}.
 */
class BigtableIamEnforcementTest {
    private static final String INSTANCE = "iam";

    private final boolean enforce = Boolean.parseBoolean(System.getenv("FLOCI_GCP_IAM_TEST_ENFORCEMENT"));
    private String project;
    private String email;
    private String token;
    private BigtableTableAdminClient setup;
    private BigtableTableAdminClient callerAdmin;
    private BigtableDataClient callerData;

    @BeforeEach
    void setup() throws Exception {
        project = TestFixtures.uniqueName("bt-iam-sdk");
        email = "caller@" + project + ".iam.gserviceaccount.com";
        TestFixtures.createServiceAccount(email);
        HttpRequest request = HttpRequest.newBuilder(URI.create(TestFixtures.endpoint()
                        + "/v1/projects/-/serviceAccounts/" + email + ":generateAccessToken"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(
                        "{\"scope\":[\"https://www.googleapis.com/auth/cloud-platform\"]}"))
                .build();
        try (HttpClient http = HttpClient.newHttpClient()) {
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
            assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
            token = JsonParser.parseString(response.body()).getAsJsonObject().get("accessToken").getAsString();
        }
        setup = TestFixtures.bigtableTableAdminClient(project, INSTANCE, null);
        callerAdmin = TestFixtures.bigtableTableAdminClient(project, INSTANCE, token);
        callerData = TestFixtures.bigtableDataClient(project, INSTANCE, token);
    }

    @AfterEach
    void close() {
        callerData.close();
        callerAdmin.close();
        setup.close();
    }

    @Test
    void tableReaderReadsButCannotWriteOrChangeThePolicy() throws IOException {
        setup.createTable(CreateTableRequest.of("readable").addFamily("cf"));
        setup.createTable(CreateTableRequest.of("sibling").addFamily("cf"));
        Policy policy = setup.setIamPolicy("readable", Policy.newBuilder()
                .addIdentity(Role.of("bigtable.reader"), Identity.serviceAccount(email)).build());
        assertThat(policy.getBindings().get(Role.of("bigtable.reader")))
                .containsExactly(Identity.serviceAccount(email));

        assertThat(callerData.readRow(TableId.of("readable"), "missing")).isNull();
        expectDenied(() -> callerData.mutateRow(RowMutation.create(TableId.of("readable"), "r1")
                .setCell("cf", "q", "v")));
        expectDenied(() -> callerData.readRow(TableId.of("sibling"), "r1"));
        expectDenied(() -> callerAdmin.setIamPolicy("readable", policy.toBuilder()
                .addIdentity(Role.of("bigtable.admin"), Identity.serviceAccount(email)).build()));

        List<String> requested = List.of("bigtable.tables.readRows", "bigtable.tables.mutateRows");
        assertThat(callerAdmin.testIamPermission("readable", requested.toArray(String[]::new)))
                .containsExactlyElementsOf(enforce ? requested.subList(0, 1) : requested);
        try (BigtableDataClient unauthenticated = TestFixtures.bigtableDataClient(project, INSTANCE, null)) {
            Row row = unauthenticated.readRow(TableId.of("readable"), "r1");
            assertThat(row == null).isEqualTo(enforce);
        }
    }

    @Test
    void projectConditionScopesTableAccess() throws IOException {
        setup.createTable(CreateTableRequest.of("allowed").addFamily("cf"));
        setup.createTable(CreateTableRequest.of("excluded").addFamily("cf"));
        grantProject("roles/bigtable.user", "resource.name == 'projects/" + project + "/instances/" + INSTANCE
                + "/tables/allowed'");

        callerData.mutateRow(RowMutation.create(TableId.of("allowed"), "r1").setCell("cf", "q", "v"));
        assertThat(callerData.readRow(TableId.of("allowed"), "r1").getKey().toStringUtf8()).isEqualTo("r1");
        expectDenied(() -> callerData.mutateRow(RowMutation.create(TableId.of("excluded"), "r1")
                .setCell("cf", "q", "v")));
        expectDenied(callerAdmin::listTables);
        expectDenied(() -> callerAdmin.deleteTable("allowed"));
        assertThat(setup.exists("allowed")).isEqualTo(enforce);
    }

    @Test
    void viewGrantReachesOnlyThatViewAndItInheritsTheTable() {
        setup.createTable(CreateTableRequest.of("viewed").addFamily("cf"));
        setup.createAuthorizedView(CreateAuthorizedViewRequest.of("viewed", "mine")
                .setAuthorizedViewType(SubsetView.create().addRowPrefix("r")
                        .setFamilySubsets("cf", FamilySubsets.create().addQualifierPrefix("")))
                .setDeletionProtection(false));
        setup.createAuthorizedView(CreateAuthorizedViewRequest.of("viewed", "other")
                .setAuthorizedViewType(SubsetView.create().addRowPrefix("r")).setDeletionProtection(false));
        Policy policy = setup.setAuthorizedViewIamPolicy("viewed", "mine", Policy.newBuilder()
                .addIdentity(Role.of("bigtable.user"), Identity.serviceAccount(email)).build());
        assertThat(policy.getBindings().get(Role.of("bigtable.user")))
                .containsExactly(Identity.serviceAccount(email));
        AuthorizedViewId mine = AuthorizedViewId.of("viewed", "mine");

        callerData.mutateRow(RowMutation.create(mine, "r1").setCell("cf", "q", "v"));
        assertThat(callerData.readRow(mine, "r1").getKey().toStringUtf8()).isEqualTo("r1");
        expectDenied(() -> callerData.readRow(TableId.of("viewed"), "r1"));
        expectDenied(() -> callerData.readRow(AuthorizedViewId.of("viewed", "other"), "r1"));
        expectDenied(() -> callerAdmin.setAuthorizedViewIamPolicy("viewed", "mine", policy));
        List<String> requested = List.of("bigtable.authorizedViews.readRows",
                "bigtable.authorizedViews.setIamPolicy");
        assertThat(callerAdmin.testAuthorizedViewIamPermission("viewed", "mine", requested.toArray(String[]::new)))
                .containsExactlyElementsOf(enforce ? requested.subList(0, 1) : requested);

        setup.setIamPolicy("viewed", Policy.newBuilder()
                .addIdentity(Role.of("bigtable.reader"), Identity.serviceAccount(email)).build());
        assertThat(callerData.readRow(AuthorizedViewId.of("viewed", "other"), "r1")).isNull();
    }

    @Test
    void domainScopedProjectsAreCheckedLikeOthers() throws IOException {
        String domainProject = "example.com:" + TestFixtures.uniqueName("bt-iam-domain");
        try (BigtableTableAdminClient domainSetup = TestFixtures.bigtableTableAdminClient(domainProject, INSTANCE, null);
                BigtableDataClient domainCaller = TestFixtures.bigtableDataClient(domainProject, INSTANCE, token)) {
            domainSetup.createTable(CreateTableRequest.of("readable").addFamily("cf"));
            domainSetup.createAuthorizedView(CreateAuthorizedViewRequest.of("readable", "v")
                    .setAuthorizedViewType(SubsetView.create().addRowPrefix("r")).setDeletionProtection(false));
            domainSetup.setIamPolicy("readable", Policy.newBuilder()
                    .addIdentity(Role.of("bigtable.reader"), Identity.serviceAccount(email)).build());

            assertThat(domainCaller.readRow(TableId.of("readable"), "missing")).isNull();
            assertThat(domainCaller.readRow(AuthorizedViewId.of("readable", "v"), "r1")).isNull();
            expectDenied(() -> domainCaller.mutateRow(RowMutation.create(TableId.of("readable"), "r1")
                    .setCell("cf", "q", "v")));
        }
    }

    @Test
    void publicPrincipalsCannotBeGranted() {
        setup.createTable(CreateTableRequest.of("t").addFamily("cf"));
        assertThatThrownBy(() -> setup.setIamPolicy("t", Policy.newBuilder()
                .addIdentity(Role.of("bigtable.reader"), Identity.allUsers()).build()))
                .isInstanceOf(InvalidArgumentException.class);
    }

    private void expectDenied(ThrowingCallable call) {
        if (enforce) {
            assertThatThrownBy(call).isInstanceOf(PermissionDeniedException.class);
        } else {
            try {
                call.call();
            } catch (Throwable t) {
                throw new AssertionError("expected success with enforcement off", t);
            }
        }
    }

    private void grantProject(String role, String expression) throws IOException {
        // Resource Manager's Policy is qualified: com.google.cloud.Policy is the Bigtable client's.
        CloudResourceManager manager = new CloudResourceManager.Builder(new NetHttpTransport(),
                GsonFactory.getDefaultInstance(), ignored -> {})
                .setRootUrl(TestFixtures.endpoint() + "/").setApplicationName("floci-bigtable-iam-compat").build();
        manager.projects().setIamPolicy(project, new SetIamPolicyRequest().setPolicy(
                new com.google.api.services.cloudresourcemanager.model.Policy().setVersion(3).setBindings(List.of(
                        new Binding().setRole(role).setMembers(List.of("serviceAccount:" + email))
                                .setCondition(new Expr().setTitle("scope").setExpression(expression))))))
                .execute();
    }
}
