package org.adaway.broadcast;

import org.junit.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

import static org.adaway.broadcast.BootAttempt.Result.*;
import static org.junit.Assert.*;

public class BootAttemptTest {
    private static final BooleanSupplier YES = () -> true;
    private static final BooleanSupplier NO = () -> false;
    private static final BooleanSupplier NEVER = () -> {
        throw new AssertionError("unexpected I/O");
    };
    private final BootAttempt attempt = new BootAttempt();

    @Test public void stoppedOrDisabledDoesNotProbe() {
        assertEquals(STOPPED, attempt.run(YES, NEVER, NEVER, NEVER));
        assertEquals(DISABLED, attempt.run(NO, NO, NEVER, NEVER));
    }

    @Test public void waitForRootAndConfirmReadinessSeparately() {
        assertEquals(WAIT_ROOT, attempt.run(NO, YES, NO, NEVER));
        assertEquals(RETRY, attempt.run(NO, YES, YES, NO));
        assertEquals(READY, attempt.run(NO, YES, YES, YES));
    }

    @Test public void cancellationAndOptOutWhileProbingPreventStart() {
        AtomicBoolean stopped = new AtomicBoolean();
        assertEquals(STOPPED, attempt.run(stopped::get, YES, () -> {
            stopped.set(true);
            return true;
        }, NEVER));
        AtomicBoolean enabled = new AtomicBoolean(true);
        assertEquals(DISABLED, attempt.run(NO, enabled::get, () -> {
            enabled.set(false);
            return true;
        }, NEVER));
    }

    @Test public void lateSuccessCannotOverrideCancellation() {
        AtomicBoolean stopped = new AtomicBoolean();
        assertEquals(STOPPED, attempt.run(stopped::get, YES, YES, () -> {
            stopped.set(true);
            return true;
        }));
    }

    @Test public void failuresReleaseAdmission() {
        try {
            attempt.run(NO, YES, YES, () -> { throw new IllegalStateException("test"); });
            fail("Expected failure");
        } catch (IllegalStateException expected) {
            assertEquals("test", expected.getMessage());
        }
        assertEquals(READY, attempt.run(NO, YES, YES, YES));
    }

    @Test public void workerDoesNotRepeatInFlightForegroundProbe() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        FutureTask<BootAttempt.Result> first = new FutureTask<>(() ->
                attempt.run(NO, YES, () -> {
                    entered.countDown();
                    try {
                        return release.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return false;
                    }
                }, YES));
        new Thread(first).start();
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            assertEquals(BUSY, attempt.run(NO, YES, NEVER, NEVER));
        } finally {
            release.countDown();
        }
        assertEquals(READY, first.get(5, TimeUnit.SECONDS));
        assertEquals(READY, attempt.run(NO, YES, YES, YES));
    }
}
