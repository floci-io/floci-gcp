package io.floci.gcp.services.iam;

import io.floci.gcp.core.common.GcpException;
import io.floci.gcp.services.gcs.model.GcsBucket;
import io.floci.gcp.services.iam.model.StoredPolicy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.util.Map;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * Coordinates bucket lifecycle operations with IAM policy state,
 * acquiring the IAM policy lock before GCS bucket mutation locks.
 */
@ApplicationScoped
public class IamBucketLifecycleService {

    private static final Logger LOG = Logger.getLogger(IamBucketLifecycleService.class);

    private final IamService iamService;
    private final IamBucketPolicyBootstrapService bootstrapService;

    @Inject
    public IamBucketLifecycleService(IamService iamService,
            IamBucketPolicyBootstrapService bootstrapService) {
        this.iamService = iamService;
        this.bootstrapService = bootstrapService;
    }

    public void registerBucketResolver(Consumer<String> requireBucketExists) {
        iamService.registerPolicyResourceResolver("buckets/*",
                resource -> requireBucketExists.accept(resource.substring("buckets/".length())));
    }

    public <T> T createBucket(String bucket, String authorization,
            Function<Runnable, T> createBucket) {
        StoredPolicy initialPolicy = bootstrapService.initialBucketPolicy(authorization);
        return iamService.createResourceAndPolicy(policyResource(bucket), initialPolicy, createBucket);
    }

    /** {@code deleteBucket} receives the bucket's stored policy, null when it has none. */
    public boolean deleteBucketIfEmpty(String bucket, Predicate<StoredPolicy> deleteBucket) {
        return iamService.deleteResourceAndPolicyIf(policyResource(bucket), deleteBucket);
    }

    /** {@code restoreBucket} passes on the policy the bucket was deleted with, null when it had none. */
    public <T> T restoreBucket(String bucket, Function<Consumer<StoredPolicy>, T> restoreBucket) {
        return iamService.restoreResourceAndPolicy(policyResource(bucket), restoreBucket);
    }

    public <T> T updateBucket(String bucket, Supplier<T> updateBucket) {
        return iamService.withPolicyLock(policyResource(bucket), updateBucket);
    }

    public void validateIamConfiguration(String bucket, Map<String, Object> iamConfiguration) {
        if (!GcsBucket.uniformBucketLevelAccessEnabled(iamConfiguration)
                && hasConditionalBindings(bucket, iamService.getPolicy(policyResource(bucket)))) {
            throw GcpException.invalidArgument(
                    "Cannot disable uniform bucket-level access while IAM Conditions are configured");
        }
    }

    private static boolean hasConditionalBindings(String bucket, StoredPolicy policy) {
        try {
            return IamPolicyNormalizer.normalize(policy).bindings().stream()
                    .anyMatch(binding -> binding.condition() != null);
        } catch (RuntimeException e) {
            LOG.warnf(e, "IAM policy validation failed closed for bucket=%s", bucket);
            return true;
        }
    }

    private static String policyResource(String bucket) {
        return IamResource.gcsBucket(bucket).policyResource();
    }
}
