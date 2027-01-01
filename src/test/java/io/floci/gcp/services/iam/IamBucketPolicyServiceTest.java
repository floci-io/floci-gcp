package io.floci.gcp.services.iam;

import io.floci.core.storage.InMemoryStorage;
import io.floci.gcp.config.EmulatorConfig;
import io.floci.gcp.services.credentials.CredentialTokenService;
import io.floci.gcp.services.credentials.GcsAuthorizationService;
import io.floci.gcp.services.credentials.StoredCredentialToken;
import io.floci.gcp.services.gcs.GcsIamAuthorizationAdapter;
import io.floci.gcp.services.gcs.GcsSignedUrlSigner;
import io.floci.gcp.services.gcs.GcsService;
import io.floci.gcp.services.gcs.model.GcsBucket;
import io.floci.gcp.services.iam.authorization.IamAuthorizationRegistry;
import io.floci.gcp.services.iam.authorization.IamAuthorizationService;
import io.floci.gcp.services.iam.authorization.IamPermissionCheck;
import io.floci.gcp.services.iam.authorization.IamRequestIdentity;
import io.floci.gcp.services.iam.model.StoredPolicy;
import io.floci.gcp.testing.ThreadStates;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

class IamBucketPolicyServiceTest {

    @Test
    void authorizationAndPolicyWriteExcludeConcurrentRevocation() throws Exception {
        String bucket = "concurrent-policy-bucket";
        assertRevocationExcluded(bucket, "buckets/" + bucket);
    }

    @Test
    void authorizationAndPolicyWriteExcludeConcurrentProjectRevocation() throws Exception {
        String bucket = "concurrent-project-policy-bucket";
        assertRevocationExcluded(bucket, "projects/test-project");
    }

    private static void assertRevocationExcluded(String bucket, String grantingResource) throws Exception {
        IamService iamService = new IamService(
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>());
        GcsService gcsService = mock(GcsService.class);
        GcsBucket storedBucket = new GcsBucket();
        storedBucket.setProjectId("test-project");
        when(gcsService.getBucket(bucket)).thenReturn(storedBucket);
        when(gcsService.bucketProject(bucket)).thenReturn("test-project");
        EmulatorConfig config = mock(EmulatorConfig.class);
        EmulatorConfig.ServicesConfig servicesConfig = mock(EmulatorConfig.ServicesConfig.class);
        EmulatorConfig.IamServiceConfig iamConfig = mock(EmulatorConfig.IamServiceConfig.class);
        when(config.services()).thenReturn(servicesConfig);
        when(servicesConfig.iam()).thenReturn(iamConfig);
        when(iamConfig.authorizationMode()).thenReturn(EmulatorConfig.IamAuthorizationMode.ENFORCE);
        Instant now = Instant.parse("2026-09-25T12:00:00Z");
        CredentialTokenService tokenService = new CredentialTokenService(
                new InMemoryStorage<>(), Clock.fixed(now, ZoneOffset.UTC));
        StoredCredentialToken token = tokenService.mintImpersonatedToken(
                "caller@example.test", now.plusSeconds(600));
        String authorization = "Bearer " + token.getTokenValue();
        IamPrincipalResolver principalResolver = new IamPrincipalResolver(tokenService);
        IamConditionEvaluator conditionEvaluator = mock(IamConditionEvaluator.class);
        @SuppressWarnings("unchecked")
        Instance<GcsService> gcsServices = mock(Instance.class);
        when(gcsServices.get()).thenReturn(gcsService);
        GcsIamAuthorizationAdapter adapter = new GcsIamAuthorizationAdapter(gcsServices);
        IamAuthorizationRegistry registry = new IamAuthorizationRegistry(List.of(adapter));
        IamRoleCatalog roleCatalog = new IamRoleCatalog(registry);
        IamPolicyEvaluator policyEvaluator = new IamPolicyEvaluator(
                roleCatalog, new IamResourceHierarchy(), conditionEvaluator);
        IamAuthorizationService sharedAuthorization = spy(new IamAuthorizationService(
                config, principalResolver, policyEvaluator, new IamResourceHierarchy(), roleCatalog,
                conditionEvaluator, iamService, registry, new IamRequestIdentity()));
        GcsIamAuthorizationService authorizationService = new GcsIamAuthorizationService(
                new GcsAuthorizationService(tokenService), sharedAuthorization, adapter, new GcsSignedUrlSigner());
        IamBucketPolicyService policyService = new IamBucketPolicyService(
                iamService,
                gcsService,
                authorizationService,
                conditionEvaluator);

        iamService.setPolicy(grantingResource, policy("roles/storage.admin"));

        CountDownLatch authorizationCompleted = new CountDownLatch(1);
        CountDownLatch allowPolicyWrite = new CountDownLatch(1);
        doAnswer(invocation -> {
            invocation.callRealMethod();
            authorizationCompleted.countDown();
            await(allowPolicyWrite);
            return null;
        }).when(sharedAuthorization).authorize(
                eq(authorization), same(adapter), any(IamPermissionCheck.class));

        StoredPolicy restoringPolicy = policy("roles/storage.admin");
        StoredPolicy revokedPolicy = new StoredPolicy();
        revokedPolicy.setBindings(List.of());
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<?> writer = executor.submit(
                    () -> policyService.setPolicy(bucket, authorization, restoringPolicy));
            assertTrue(authorizationCompleted.await(5, TimeUnit.SECONDS));

            AtomicReference<Thread> revokerThread = new AtomicReference<>();
            Future<?> revoker = executor.submit(() -> {
                revokerThread.set(Thread.currentThread());
                iamService.setPolicy(grantingResource, revokedPolicy);
            });
            ThreadStates.awaitBlockedOrDone(revokerThread, revoker);
            assertFalse(revoker.isDone());

            allowPolicyWrite.countDown();
            writer.get(5, TimeUnit.SECONDS);
            revoker.get(5, TimeUnit.SECONDS);
            assertTrue(iamService.getPolicy(grantingResource).getBindings().isEmpty());
        } finally {
            allowPolicyWrite.countDown();
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    private static StoredPolicy policy(String role) {
        StoredPolicy policy = new StoredPolicy();
        policy.setBindings(List.of(Map.of(
                "role", role,
                "members", List.of("serviceAccount:caller@example.test"))));
        return policy;
    }

    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(5, TimeUnit.SECONDS));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError("Interrupted while awaiting test latch", e);
        }
    }
}
