package io.floci.gcp.test;

import com.google.api.client.googleapis.json.GoogleJsonResponseException;
import com.google.api.services.iam.v1.Iam;
import com.google.api.services.iam.v1.model.Aws;
import com.google.api.services.iam.v1.model.ListWorkloadIdentityPoolProvidersResponse;
import com.google.api.services.iam.v1.model.ListWorkloadIdentityPoolsResponse;
import com.google.api.services.iam.v1.model.Oidc;
import com.google.api.services.iam.v1.model.Operation;
import com.google.api.services.iam.v1.model.WorkloadIdentityPool;
import com.google.api.services.iam.v1.model.WorkloadIdentityPoolProvider;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Creates and fetches workload identity pools and providers through the official IAM v1 REST
 * client. Only the control plane is covered; the emulator does not implement the STS token
 * exchange that federates external credentials.
 */
class WorkloadIdentityPoolsTest {

    private static final String PROJECT = TestFixtures.projectId();
    private static final String LOCATION = "global";
    private static final String PARENT = "projects/" + PROJECT + "/locations/" + LOCATION;

    private static final String POOL_ID = TestFixtures.uniqueName("java-wif-pool");
    private static final String OIDC_PROVIDER_ID = TestFixtures.uniqueName("java-wif-oidc");
    private static final String AWS_PROVIDER_ID = TestFixtures.uniqueName("java-wif-aws");

    @Test
    void createsAndFetchesPoolsAndProviders() throws IOException {
        Iam iam = TestFixtures.iamClient();
        String poolName = PARENT + "/workloadIdentityPools/" + POOL_ID;

        try {
            Operation poolCreated = iam.projects().locations().workloadIdentityPools()
                    .create(PARENT, new WorkloadIdentityPool()
                            .setDisplayName("java wif pool")
                            .setDescription("created by the Java SDK compatibility test"))
                    .setWorkloadIdentityPoolId(POOL_ID)
                    .execute();

            assertThat(poolCreated.getDone()).isTrue();
            assertThat(poolCreated.getName())
                    .contains("/workloadIdentityPools/" + POOL_ID + "/operations/");

            WorkloadIdentityPool pool = iam.projects().locations().workloadIdentityPools()
                    .get(poolName)
                    .execute();

            assertThat(pool.getName()).endsWith("/workloadIdentityPools/" + POOL_ID);
            assertThat(pool.getState()).isEqualTo("ACTIVE");
            assertThat(pool.getDisplayName()).isEqualTo("java wif pool");
            assertThat(pool.getDescription()).isEqualTo("created by the Java SDK compatibility test");

            ListWorkloadIdentityPoolsResponse pools = iam.projects().locations()
                    .workloadIdentityPools()
                    .list(PARENT)
                    .execute();

            assertThat(pools.getWorkloadIdentityPools().stream()
                    .map(WorkloadIdentityPool::getName)
                    .anyMatch(name -> name.endsWith("/workloadIdentityPools/" + POOL_ID)))
                    .isTrue();

            Operation oidcCreated = iam.projects().locations().workloadIdentityPools().providers()
                    .create(pool.getName(), new WorkloadIdentityPoolProvider()
                            .setDisplayName("java wif oidc provider")
                            .setAttributeMapping(Map.of("google.subject", "assertion.sub"))
                            .setOidc(new Oidc()
                                    .setIssuerUri("https://example.com")
                                    .setAllowedAudiences(List.of("floci-java-aud"))))
                    .setWorkloadIdentityPoolProviderId(OIDC_PROVIDER_ID)
                    .execute();

            assertThat(oidcCreated.getDone()).isTrue();
            assertThat(oidcCreated.getName())
                    .contains("/providers/" + OIDC_PROVIDER_ID + "/operations/");

            WorkloadIdentityPoolProvider oidc = iam.projects().locations().workloadIdentityPools()
                    .providers()
                    .get(pool.getName() + "/providers/" + OIDC_PROVIDER_ID)
                    .execute();

            assertThat(oidc.getState()).isEqualTo("ACTIVE");
            assertThat(oidc.getAttributeMapping()).containsEntry("google.subject", "assertion.sub");
            assertThat(oidc.getOidc().getIssuerUri()).isEqualTo("https://example.com");
            assertThat(oidc.getOidc().getAllowedAudiences()).containsExactly("floci-java-aud");

            Operation awsCreated = iam.projects().locations().workloadIdentityPools().providers()
                    .create(pool.getName(), new WorkloadIdentityPoolProvider()
                            .setDisplayName("java wif aws provider")
                            .setAws(new Aws().setAccountId("123456789012")))
                    .setWorkloadIdentityPoolProviderId(AWS_PROVIDER_ID)
                    .execute();

            assertThat(awsCreated.getDone()).isTrue();

            WorkloadIdentityPoolProvider aws = iam.projects().locations().workloadIdentityPools()
                    .providers()
                    .get(pool.getName() + "/providers/" + AWS_PROVIDER_ID)
                    .execute();

            assertThat(aws.getState()).isEqualTo("ACTIVE");
            assertThat(aws.getAws().getAccountId()).isEqualTo("123456789012");

            ListWorkloadIdentityPoolProvidersResponse providers = iam.projects().locations()
                    .workloadIdentityPools()
                    .providers()
                    .list(pool.getName())
                    .execute();

            assertThat(providers.getWorkloadIdentityPoolProviders().stream()
                    .map(WorkloadIdentityPoolProvider::getName)
                    .anyMatch(name -> name.endsWith("/providers/" + OIDC_PROVIDER_ID)))
                    .isTrue();
            assertThat(providers.getWorkloadIdentityPoolProviders().stream()
                    .map(WorkloadIdentityPoolProvider::getName)
                    .anyMatch(name -> name.endsWith("/providers/" + AWS_PROVIDER_ID)))
                    .isTrue();
        } finally {
            deleteIgnoringMissing(() -> iam.projects().locations().workloadIdentityPools().providers()
                    .delete(poolName + "/providers/" + OIDC_PROVIDER_ID).execute());
            deleteIgnoringMissing(() -> iam.projects().locations().workloadIdentityPools().providers()
                    .delete(poolName + "/providers/" + AWS_PROVIDER_ID).execute());
            deleteIgnoringMissing(() -> iam.projects().locations().workloadIdentityPools()
                    .delete(poolName).execute());
        }
    }

    private static void deleteIgnoringMissing(IamCall call) throws IOException {
        try {
            call.run();
        } catch (GoogleJsonResponseException e) {
            if (e.getStatusCode() != 404) {
                throw e;
            }
        }
    }

    private interface IamCall {
        void run() throws IOException;
    }
}
