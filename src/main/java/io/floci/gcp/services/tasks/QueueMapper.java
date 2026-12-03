package io.floci.gcp.services.tasks;

import com.google.cloud.tasks.v2.AppEngineRouting;
import com.google.cloud.tasks.v2.HttpTarget;
import com.google.cloud.tasks.v2.Queue;
import com.google.cloud.tasks.v2.RateLimits;
import com.google.cloud.tasks.v2.RetryConfig;
import com.google.cloud.tasks.v2.StackdriverLoggingConfig;
import com.google.protobuf.Duration;
import com.google.protobuf.FieldMask;
import com.google.protobuf.Timestamp;
import com.google.protobuf.util.Durations;
import com.google.protobuf.util.FieldMaskUtil;
import io.floci.gcp.core.common.GcpException;
import io.floci.gcp.core.common.ProtoJson;
import io.floci.gcp.services.tasks.model.StoredQueue;

import java.text.ParseException;
import java.time.Instant;

/**
 * Proto and model mapping for Cloud Tasks queues, shared by the gRPC and REST transports.
 *
 * <p>Defaults for settable fields left unset on create come from the Cloud Tasks "Configure queues"
 * guide, which shows a created queue with {@code maxDispatchesPerSecond 500}, {@code maxConcurrentDispatches 1000},
 * {@code maxAttempts 100}, {@code minBackoff 0.100s}, {@code maxBackoff 3600s}, {@code maxDoublings 16}.
 * {@code maxRetryDuration}, the logging config, the HTTP target and the App Engine override have no default and
 * stay absent. {@code maxAttempts == -1} means unlimited attempts and is kept as given. Proto3 scalars carry no
 * presence, so {@code 0} in a settable scalar means "unset" and takes the default.
 */
final class QueueMapper {

    static final double DEFAULT_MAX_DISPATCHES_PER_SECOND = 500.0;
    static final int DEFAULT_MAX_CONCURRENT_DISPATCHES = 1000;
    static final int DEFAULT_MAX_BURST_SIZE = 500;
    static final int DEFAULT_MAX_ATTEMPTS = 100;
    static final int DEFAULT_MAX_DOUBLINGS = 16;
    static final Duration DEFAULT_MIN_BACKOFF = Durations.fromMillis(100);
    static final Duration DEFAULT_MAX_BACKOFF = Durations.fromSeconds(3600);

    private static final double MAX_DISPATCHES_PER_SECOND_LIMIT = 500.0;
    private static final int MAX_CONCURRENT_DISPATCHES_LIMIT = 5000;

    private QueueMapper() {}

    /** The stored queue as the API returns it, with defaults applied to anything an older version did not store. */
    static Queue toProto(StoredQueue stored) {
        Queue.State state;
        try {
            state = Queue.State.valueOf(stored.getState());
        } catch (Exception e) {
            state = Queue.State.RUNNING;
        }
        RetryConfig.Builder retry = RetryConfig.newBuilder()
                .setMaxAttempts(stored.getMaxAttempts())
                .setMaxDoublings(stored.getMaxDoublings() == null ? 0 : stored.getMaxDoublings());
        if (stored.getMaxRetryDuration() != null) {
            retry.setMaxRetryDuration(parseDuration(stored.getMaxRetryDuration()));
        }
        if (stored.getMinBackoff() != null) {
            retry.setMinBackoff(parseDuration(stored.getMinBackoff()));
        }
        if (stored.getMaxBackoff() != null) {
            retry.setMaxBackoff(parseDuration(stored.getMaxBackoff()));
        }
        Queue.Builder builder = Queue.newBuilder()
                .setName(stored.getName())
                .setState(state)
                .setRateLimits(RateLimits.newBuilder()
                        .setMaxDispatchesPerSecond(stored.getMaxDispatchesPerSecond())
                        .setMaxConcurrentDispatches(stored.getMaxConcurrentDispatches())
                        .setMaxBurstSize(stored.getMaxBurstSize() > 0 ? stored.getMaxBurstSize() : DEFAULT_MAX_BURST_SIZE))
                .setRetryConfig(retry);
        if (stored.getStackdriverLoggingConfigJson() != null) {
            builder.setStackdriverLoggingConfig(
                    ProtoJson.merge(stored.getStackdriverLoggingConfigJson(), StackdriverLoggingConfig.newBuilder()));
        }
        if (stored.getHttpTargetJson() != null) {
            builder.setHttpTarget(ProtoJson.merge(stored.getHttpTargetJson(), HttpTarget.newBuilder()));
        }
        if (stored.getAppEngineRoutingOverrideJson() != null) {
            builder.setAppEngineRoutingOverride(
                    ProtoJson.merge(stored.getAppEngineRoutingOverrideJson(), AppEngineRouting.newBuilder()));
        }
        if (stored.getPurgeTime() != null) {
            Instant purged = Instant.parse(stored.getPurgeTime());
            builder.setPurgeTime(Timestamp.newBuilder().setSeconds(purged.getEpochSecond()).setNanos(purged.getNano()));
        }
        return applyDefaults(builder.build());
    }

    /** Defaults and validation, for a queue a client wants stored. Stored queues are read with defaults only. */
    static Queue normalize(Queue queue) {
        Queue defaulted = applyDefaults(queue);
        validate(defaulted.toBuilder());
        return defaulted;
    }

    /** Fills every settable field the request left unset with its default. */
    private static Queue applyDefaults(Queue queue) {
        Queue.Builder builder = queue.toBuilder();
        RateLimits.Builder limits = builder.getRateLimitsBuilder();
        if (limits.getMaxDispatchesPerSecond() == 0) {
            limits.setMaxDispatchesPerSecond(DEFAULT_MAX_DISPATCHES_PER_SECOND);
        }
        if (limits.getMaxConcurrentDispatches() == 0) {
            limits.setMaxConcurrentDispatches(DEFAULT_MAX_CONCURRENT_DISPATCHES);
        }
        RetryConfig.Builder retry = builder.getRetryConfigBuilder();
        if (retry.getMaxAttempts() == 0) {
            retry.setMaxAttempts(DEFAULT_MAX_ATTEMPTS);
        }
        if (!retry.hasMinBackoff()) {
            retry.setMinBackoff(DEFAULT_MIN_BACKOFF);
        }
        if (!retry.hasMaxBackoff()) {
            retry.setMaxBackoff(DEFAULT_MAX_BACKOFF);
        }
        if (retry.getMaxDoublings() == 0) {
            retry.setMaxDoublings(DEFAULT_MAX_DOUBLINGS);
        }
        return builder.build();
    }

    private static void validate(Queue.Builder queue) {
        RateLimits.Builder limits = queue.getRateLimitsBuilder();
        if (limits.getMaxDispatchesPerSecond() < 0 || limits.getMaxDispatchesPerSecond() > MAX_DISPATCHES_PER_SECOND_LIMIT) {
            throw GcpException.invalidArgument("rate_limits.max_dispatches_per_second must be between 0 and 500");
        }
        if (limits.getMaxConcurrentDispatches() < 0 || limits.getMaxConcurrentDispatches() > MAX_CONCURRENT_DISPATCHES_LIMIT) {
            throw GcpException.invalidArgument("rate_limits.max_concurrent_dispatches must be between 0 and 5000");
        }
        RetryConfig.Builder retry = queue.getRetryConfigBuilder();
        if (retry.getMaxAttempts() < -1) {
            throw GcpException.invalidArgument("retry_config.max_attempts must be greater than or equal to -1");
        }
        if (retry.getMaxDoublings() < 0) {
            throw GcpException.invalidArgument("retry_config.max_doublings must not be negative");
        }
        if (retry.hasMaxRetryDuration() && Durations.isNegative(retry.getMaxRetryDuration())) {
            throw GcpException.invalidArgument("retry_config.max_retry_duration must not be negative");
        }
        double ratio = queue.getStackdriverLoggingConfig().getSamplingRatio();
        if (ratio < 0 || ratio > 1) {
            throw GcpException.invalidArgument("stackdriver_logging_config.sampling_ratio must be between 0.0 and 1.0");
        }
    }

    /**
     * Copies every settable field of an already normalized queue into {@code target}. Name, state, create
     * time, purge time and max burst size are server-owned and left alone.
     */
    static void copySettableFields(Queue normalized, StoredQueue target) {
        target.setMaxDispatchesPerSecond(normalized.getRateLimits().getMaxDispatchesPerSecond());
        target.setMaxConcurrentDispatches(normalized.getRateLimits().getMaxConcurrentDispatches());
        RetryConfig retry = normalized.getRetryConfig();
        target.setMaxAttempts(retry.getMaxAttempts());
        target.setMaxRetryDuration(retry.hasMaxRetryDuration() ? Durations.toString(retry.getMaxRetryDuration()) : null);
        target.setMinBackoff(retry.hasMinBackoff() ? Durations.toString(retry.getMinBackoff()) : null);
        target.setMaxBackoff(retry.hasMaxBackoff() ? Durations.toString(retry.getMaxBackoff()) : null);
        target.setMaxDoublings(retry.getMaxDoublings());
        target.setStackdriverLoggingConfigJson(
                normalized.hasStackdriverLoggingConfig() ? ProtoJson.print(normalized.getStackdriverLoggingConfig()) : null);
        target.setHttpTargetJson(normalized.hasHttpTarget() ? ProtoJson.print(normalized.getHttpTarget()) : null);
        // AppEngineRouting.host is output only.
        target.setAppEngineRoutingOverrideJson(normalized.hasAppEngineRoutingOverride()
                ? ProtoJson.print(normalized.getAppEngineRoutingOverride().toBuilder().clearHost()) : null);
    }

    /**
     * The queue an UpdateQueue call produces. An empty mask replaces every settable field, as the API documents;
     * otherwise only the masked paths are taken from {@code requested}. Output-only fields keep their stored values.
     */
    static Queue applyUpdate(Queue existing, Queue requested, FieldMask mask) {
        Queue.Builder builder;
        if (mask.getPathsCount() == 0) {
            builder = requested.toBuilder();
        } else {
            builder = existing.toBuilder();
            FieldMaskUtil.merge(mask, requested, builder, new FieldMaskUtil.MergeOptions()
                    .setReplaceMessageFields(true)
                    .setReplaceRepeatedFields(true)
                    .setReplacePrimitiveFields(true));
        }
        builder.setName(existing.getName()).setState(existing.getState());
        if (existing.hasPurgeTime()) {
            builder.setPurgeTime(existing.getPurgeTime());
        } else {
            builder.clearPurgeTime();
        }
        builder.getRateLimitsBuilder().setMaxBurstSize(existing.getRateLimits().getMaxBurstSize());
        return normalize(builder.build());
    }

    /** Parses a REST (camelCase) or gRPC (snake_case) update mask. */
    static FieldMask parseMask(String updateMask) {
        if (updateMask == null || updateMask.isBlank()) {
            return FieldMask.getDefaultInstance();
        }
        return validMask(FieldMaskUtil.fromJsonString(updateMask.replace(" ", "")));
    }

    static FieldMask validMask(FieldMask mask) {
        if (!FieldMaskUtil.isValid(Queue.class, mask)) {
            throw GcpException.invalidArgument("Invalid update_mask: " + FieldMaskUtil.toString(mask));
        }
        return mask;
    }

    private static Duration parseDuration(String value) {
        try {
            return Durations.parse(value);
        } catch (ParseException e) {
            throw GcpException.internal("Stored queue has an invalid duration: " + value);
        }
    }
}
