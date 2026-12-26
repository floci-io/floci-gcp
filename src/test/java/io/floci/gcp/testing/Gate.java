package io.floci.gcp.testing;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Holds the first task inside a storage write until the second is blocked on the service's monitor. */
public final class Gate {

    private final CountDownLatch entered = new CountDownLatch(1);
    private final CountDownLatch release = new CountDownLatch(1);

    /** Called by the storage write the first task is held in. */
    public void pass() {
        entered.countDown();
        try {
            assertTrue(release.await(10, TimeUnit.SECONDS), "the gate was never released");
        } catch (InterruptedException e) {
            throw new AssertionError(e);
        }
    }

    public void runSecondWhileFirstIsInside(FutureTask<?> first, FutureTask<?> second) throws InterruptedException {
        new Thread(first, "first").start();
        assertTrue(entered.await(10, TimeUnit.SECONDS), "the first task never reached its write");
        Thread waiting = new Thread(second, "second");
        waiting.start();
        try {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (waiting.getState() != Thread.State.BLOCKED && !second.isDone() && System.nanoTime() < deadline) {
                Thread.onSpinWait();
            }
            assertFalse(second.isDone(), "the second task ran while the first held the lock");
            assertEquals(Thread.State.BLOCKED, waiting.getState());
        } finally {
            release.countDown();
        }
    }
}
