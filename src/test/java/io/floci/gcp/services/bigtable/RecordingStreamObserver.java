package io.floci.gcp.services.bigtable;

import io.grpc.stub.ServerCallStreamObserver;

import java.util.ArrayList;
import java.util.List;

/** A server stream that records what it gets and is ready for a given number of messages at a time. */
final class RecordingStreamObserver<T> extends ServerCallStreamObserver<T> {

    final List<T> messages = new ArrayList<>();
    boolean completed;
    Throwable error;
    private int readyFor;
    private boolean cancelled;
    private Runnable onReady = () -> {
    };
    private Runnable onCancel = () -> {
    };

    /** @param readyFor how many messages the stream takes before it stops being ready */
    RecordingStreamObserver(int readyFor) {
        this.readyFor = readyFor;
    }

    /** Takes {@code count} more messages and signals that the stream is ready. */
    void grant(int count) {
        readyFor += count;
        onReady.run();
    }

    void cancel() {
        cancelled = true;
        onCancel.run();
    }

    @Override
    public void onNext(T value) {
        messages.add(value);
        readyFor--;
    }

    @Override
    public void onError(Throwable t) {
        error = t;
    }

    @Override
    public void onCompleted() {
        completed = true;
    }

    @Override
    public boolean isReady() {
        return readyFor > 0;
    }

    @Override
    public boolean isCancelled() {
        return cancelled;
    }

    @Override
    public void setOnReadyHandler(Runnable onReadyHandler) {
        onReady = onReadyHandler;
    }

    @Override
    public void setOnCancelHandler(Runnable onCancelHandler) {
        onCancel = onCancelHandler;
    }

    @Override
    public void setCompression(String compression) {
    }

    @Override
    public void disableAutoInboundFlowControl() {
    }

    @Override
    public void request(int count) {
    }

    @Override
    public void setMessageCompression(boolean enable) {
    }
}
