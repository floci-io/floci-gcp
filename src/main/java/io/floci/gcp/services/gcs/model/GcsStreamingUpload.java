package io.floci.gcp.services.gcs.model;

import io.floci.gcp.core.common.GcpException;

import java.util.Arrays;

public final class GcsStreamingUpload {

    private final GcsObjectMeta object;
    private final GcsObjectPreconditions preconditions;
    private final Long expectedSize;
    private final Integer expectedCrc32c;
    private final byte[] expectedMd5;
    private byte[] data = new byte[0];
    private GcsObjectMeta finalizedObject;
    private long lastTouchedMillis = System.currentTimeMillis();
    private boolean evicted;
    private boolean cancelled;

    public GcsStreamingUpload(GcsObjectMeta object, GcsObjectPreconditions preconditions,
            Long expectedSize, Integer expectedCrc32c, byte[] expectedMd5) {
        this.object = object;
        this.preconditions = preconditions;
        this.expectedSize = expectedSize;
        this.expectedCrc32c = expectedCrc32c;
        this.expectedMd5 = expectedMd5 != null ? expectedMd5.clone() : null;
    }

    public GcsObjectMeta object() {
        return object;
    }

    public GcsObjectPreconditions preconditions() {
        return preconditions;
    }

    public Long expectedSize() {
        return expectedSize;
    }

    public Integer expectedCrc32c() {
        return expectedCrc32c;
    }

    public byte[] expectedMd5() {
        return expectedMd5 != null ? expectedMd5.clone() : null;
    }

    /**
     * Wall-clock time of the last write to this session, so an abandoned stream can be evicted
     * rather than holding its buffered bytes for the lifetime of the process.
     */
    public synchronized long lastTouchedMillis() {
        return lastTouchedMillis;
    }

    /**
     * Marks this session dropped by the idle sweep.
     *
     * <p>A writer looks the session up before it takes this monitor, so the sweep can remove the
     * map entry in between. The writer still has to acquire this monitor to append, so recording
     * the eviction on the session itself is what stops it writing into an orphaned object and
     * acknowledging a persisted size for bytes no later chunk could ever find.
     */
    public synchronized void markEvicted() {
        evicted = true;
    }

    public synchronized boolean isEvicted() {
        return evicted;
    }

    /**
     * Marks this session dropped by {@code CancelResumableWrite}. Recorded on the session for the
     * same reason as {@link #markEvicted()}: a writer that looked it up before the cancel must
     * still fail once it takes this monitor.
     */
    public synchronized void markCancelled() {
        cancelled = true;
    }

    public synchronized boolean isCancelled() {
        return cancelled;
    }

    public synchronized void touch() {
        lastTouchedMillis = System.currentTimeMillis();
    }

    public synchronized long size() {
        return data.length;
    }

    public synchronized byte[] data() {
        return data.clone();
    }

    /**
     * Fails unless the session is still in the map. A caller that looked the session up before
     * taking this monitor calls it to catch an eviction or cancel that landed in between.
     */
    public synchronized void requireOpen() {
        if (evicted) {
            throw GcpException.notFound(
                    "Upload session has expired and is no longer available");
        }
        if (cancelled) {
            throw GcpException.notFound(
                    "Upload session has been cancelled and is no longer available");
        }
    }

    public synchronized void append(long offset, byte[] chunk) {
        requireOpen();
        lastTouchedMillis = System.currentTimeMillis();
        if (finalizedObject != null) {
            return;
        }
        if (offset < 0) {
            throw GcpException.outOfRange(
                    "Write offset must not be negative: " + offset);
        }
        if (offset > data.length) {
            throw GcpException.outOfRange(
                    "Write offset exceeds persisted size: " + offset);
        }
        int skip = (int) Math.min(data.length - offset, chunk.length);
        byte[] remaining = Arrays.copyOfRange(chunk, skip, chunk.length);
        if (remaining.length == 0) {
            return;
        }
        byte[] combined = Arrays.copyOf(data, data.length + remaining.length);
        System.arraycopy(remaining, 0, combined, data.length, remaining.length);
        data = combined;
    }

    public synchronized GcsObjectMeta finalizedObject() {
        return finalizedObject;
    }

    public synchronized void finalizeWith(GcsObjectMeta value) {
        finalizedObject = value;
        data = new byte[0];
        lastTouchedMillis = System.currentTimeMillis();
    }
}
