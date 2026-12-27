package io.floci.gcp.services.gcs.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.floci.gcp.services.iam.model.StoredPolicy;
import io.quarkus.runtime.annotations.RegisterForReflection;

/** A soft-deleted bucket generation, with the IAM policy {@code buckets.restore} gives back to it. */
@RegisterForReflection
@JsonInclude(JsonInclude.Include.NON_NULL)
public class SoftDeletedBucket {

    private GcsBucket bucket;
    private StoredPolicy iamPolicy;

    public SoftDeletedBucket() {
    }

    public SoftDeletedBucket(GcsBucket bucket, StoredPolicy iamPolicy) {
        this.bucket = bucket;
        this.iamPolicy = iamPolicy;
    }

    public GcsBucket getBucket() { return bucket; }
    public void setBucket(GcsBucket bucket) { this.bucket = bucket; }

    public StoredPolicy getIamPolicy() { return iamPolicy; }
    public void setIamPolicy(StoredPolicy iamPolicy) { this.iamPolicy = iamPolicy; }
}
