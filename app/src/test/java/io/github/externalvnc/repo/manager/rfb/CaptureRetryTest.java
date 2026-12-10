package io.github.externalvnc.repo.manager.rfb;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import io.github.externalvnc.common.SessionMetrics;
import java.util.ArrayDeque;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.Test;

public class CaptureRetryTest {
    @Test public void coalescesConcurrentSourcesAndLimitsTimerRetriesUntilTheReaderMakesProgress() {
        var now = new AtomicLong(1);
        var metrics = new SessionMetrics(now::get);
        var tasks = new ArrayDeque<Runnable>();
        var wakes = new AtomicInteger();
        var retry = new CaptureRetry(tasks::add, () -> true, now::get, metrics.timings(), wakes::incrementAndGet);
        retry.woke();

        for (int i = 0; i < 3; i++) {
            retry.waiting();
            retry.deferred();
            retry.deferred();
            assertEquals(1, tasks.size());
            now.addAndGet(TimeUnit.MILLISECONDS.toNanos(48));
            tasks.remove().run();
            retry.woke();
            assertFalse(retry.consume());
        }
        retry.waiting();
        retry.deferred();
        assertTrue(tasks.isEmpty());
        assertEquals(3, wakes.get());
        retry.deferred();
        assertEquals(1, metrics.timings().snapshot(false).presentation().captureRetryExhaustions());

        retry.readerFinished();
        assertTrue(retry.consume());
        retry.woke();
        retry.delivered();
        retry.woke();
        var pixels = metrics.timings().snapshot(false).pixels();
        assertEquals(4, pixels.retryWakes());
        assertEquals(TimeUnit.MILLISECONDS.toNanos(144), pixels.longestDeferredNs());

        retry.waiting();
        retry.deferred();
        tasks.remove().run();
        assertEquals(4, wakes.get());
    }

    @Test public void pendingTimerCannotNotifyAnAcquiredOrRetiredCapture() {
        var now = new AtomicLong(1);
        var available = new AtomicBoolean(true);
        var tasks = new ArrayDeque<Runnable>();
        var wakes = new AtomicInteger();
        var retry = new CaptureRetry(tasks::add, available::get, now::get,
                new SessionMetrics(now::get).timings(), wakes::incrementAndGet);
        retry.waiting();
        retry.deferred();
        retry.acquired();
        tasks.remove().run();
        retry.waiting();
        retry.deferred();
        available.set(false);
        tasks.remove().run();
        assertEquals(0, wakes.get());
    }

    @Test public void budgetDeferralLeavesOneWakeAndSeparatesItFromLockMisses() {
        var now = new AtomicLong(1);
        var tasks = new ArrayDeque<Runnable>();
        var timings = new SessionMetrics(now::get).timings();
        var wakes = new AtomicInteger();
        var retry = new CaptureRetry(tasks::add, () -> true, now::get, timings, wakes::incrementAndGet);
        try (var lock = new FramebufferCaptureLock(new FramebufferState(), retry, timings)) {
            assertTrue(lock.acquire());
            lock.unlock();
            lock.budgetDeferred();
            assertTrue(lock.deferred());
        }
        assertEquals(1, tasks.size());
        tasks.remove().run();
        assertEquals(1, wakes.get());
        assertEquals(1, timings.snapshot(false).pixels().budgetDeferrals());
        assertEquals(0, timings.snapshot(false).pixels().lockMisses());
    }
}
