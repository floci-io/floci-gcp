package io.floci.gcp.services.compute;

import java.util.Map;
import java.util.Optional;

import static java.util.Map.entry;

/**
 * The subnet range an auto mode network gets in each region, from
 * <a href="https://docs.cloud.google.com/vpc/docs/subnets#ip-ranges">Auto mode IPv4 ranges</a>.
 */
final class ComputeAutoSubnets {
    /** The block every auto mode range comes from. */
    static final String BLOCK = "10.128.0.0/9";

    private static final Map<String, String> RANGES = Map.ofEntries(
            entry("africa-south1", "10.218.0.0/20"),
            entry("asia-east1", "10.140.0.0/20"),
            entry("asia-east2", "10.170.0.0/20"),
            entry("asia-northeast1", "10.146.0.0/20"),
            entry("asia-northeast2", "10.174.0.0/20"),
            entry("asia-northeast3", "10.178.0.0/20"),
            entry("asia-south1", "10.160.0.0/20"),
            entry("asia-south2", "10.190.0.0/20"),
            entry("asia-southeast1", "10.148.0.0/20"),
            entry("asia-southeast2", "10.184.0.0/20"),
            entry("asia-southeast3", "10.232.0.0/20"),
            entry("australia-southeast1", "10.152.0.0/20"),
            entry("australia-southeast2", "10.192.0.0/20"),
            entry("europe-central2", "10.186.0.0/20"),
            entry("europe-north1", "10.166.0.0/20"),
            entry("europe-north2", "10.226.0.0/20"),
            entry("europe-southwest1", "10.204.0.0/20"),
            entry("europe-west1", "10.132.0.0/20"),
            entry("europe-west10", "10.214.0.0/20"),
            entry("europe-west12", "10.210.0.0/20"),
            entry("europe-west2", "10.154.0.0/20"),
            entry("europe-west3", "10.156.0.0/20"),
            entry("europe-west4", "10.164.0.0/20"),
            entry("europe-west6", "10.172.0.0/20"),
            entry("europe-west8", "10.198.0.0/20"),
            entry("europe-west9", "10.200.0.0/20"),
            entry("me-central1", "10.212.0.0/20"),
            entry("me-central2", "10.216.0.0/20"),
            entry("me-west1", "10.208.0.0/20"),
            entry("northamerica-northeast1", "10.162.0.0/20"),
            entry("northamerica-northeast2", "10.188.0.0/20"),
            entry("northamerica-south1", "10.224.0.0/20"),
            entry("southamerica-east1", "10.158.0.0/20"),
            entry("southamerica-west1", "10.194.0.0/20"),
            entry("us-central1", "10.128.0.0/20"),
            entry("us-east1", "10.142.0.0/20"),
            entry("us-east4", "10.150.0.0/20"),
            entry("us-east5", "10.202.0.0/20"),
            entry("us-south1", "10.206.0.0/20"),
            entry("us-west1", "10.138.0.0/20"),
            entry("us-west2", "10.168.0.0/20"),
            entry("us-west3", "10.180.0.0/20"),
            entry("us-west4", "10.182.0.0/20"));

    private ComputeAutoSubnets() {}

    /** Empty for a region Google has published no auto mode range for. */
    static Optional<String> range(String region) { return Optional.ofNullable(RANGES.get(region)); }
}
