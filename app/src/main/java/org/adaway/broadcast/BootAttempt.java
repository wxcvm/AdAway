package org.adaway.broadcast;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

/** One non-blocking admission gate shared by both boot executors. The native
 * listener lifecycle still owns cross-process locking and identity checks. */
final class BootAttempt {
    enum Result { READY, DISABLED, STOPPED, BUSY, WAIT_ROOT, RETRY }

    private final AtomicBoolean running = new AtomicBoolean();

    Result run(BooleanSupplier stopped, BooleanSupplier enabled,
               BooleanSupplier rootReady, BooleanSupplier reconcile) {
        if (stopped.getAsBoolean()) return Result.STOPPED;
        if (!enabled.getAsBoolean()) return Result.DISABLED;
        if (!running.compareAndSet(false, true)) return Result.BUSY;
        try {
            boolean root = rootReady.getAsBoolean();
            if (stopped.getAsBoolean()) return Result.STOPPED;
            if (!enabled.getAsBoolean()) return Result.DISABLED;
            if (!root) return Result.WAIT_ROOT;
            boolean ready = reconcile.getAsBoolean();
            if (stopped.getAsBoolean()) return Result.STOPPED;
            if (!enabled.getAsBoolean()) return Result.DISABLED;
            return ready ? Result.READY : Result.RETRY;
        } finally {
            running.set(false);
        }
    }
}
