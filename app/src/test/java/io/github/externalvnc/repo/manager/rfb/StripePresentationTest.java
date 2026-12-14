package io.github.externalvnc.repo.manager.rfb;

import static org.junit.Assert.*;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Delayed;
import java.util.concurrent.FutureTask;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import org.junit.Test;

public final class StripePresentationTest {
    private static final int HEIGHT = 2160;
    private static final FrameUpdateEvidence.Band TOP = new FrameUpdateEvidence.Band(0, 1080);
    private static final FrameUpdateEvidence.Band BOTTOM = new FrameUpdateEvidence.Band(1080, 2160);

    @Test public void onlyAQualifiedIncompleteGroupSchedulesOneGenerationScopedWake() {
        var clock = new long[]{1};
        var notifications = new ArrayList<Long>();
        var timer = new Timer();
        try {
            var stripes = new StripePresentation(timer, () -> clock[0], new NativePlaneMetrics(), notifications::add);
            assertTrue(ready(stripes, TOP, 7, clock[0]++));
            assertTrue(timer.wakes.isEmpty());
            assertTrue(ready(stripes, BOTTOM, 7, clock[0]++));
            assertFalse(ready(stripes, TOP, 7, clock[0]));
            assertTrue(stripes.blocked());
            assertFalse(ready(stripes, TOP, 7, ++clock[0]));
            assertEquals(1, timer.wakes.size());
            assertEquals(FrameStripeGroup.WINDOW_NS, timer.wakes.get(0).delayNs);
            // Completion cancels a runnable that may already have left its queue.
            assertTrue(ready(stripes, BOTTOM, 7, ++clock[0]));
            timer.wakes.get(0).callback.run();
            assertTrue(notifications.isEmpty());
            assertFalse(stripes.blocked());

            assertFalse(ready(stripes, TOP, 7, ++clock[0]));
            stripes.reset();
            timer.wakes.get(1).callback.run();
            assertTrue(notifications.isEmpty());
            assertTrue(ready(stripes, TOP, 8, ++clock[0]));
            assertTrue(ready(stripes, BOTTOM, 8, ++clock[0]));
            assertFalse(ready(stripes, TOP, 8, ++clock[0]));
            clock[0] += FrameStripeGroup.WINDOW_NS;
            timer.wakes.get(2).run();
            assertEquals(List.of(8L), notifications);
            assertFalse(stripes.blocked());
            assertTrue(ready(stripes, TOP, 8, clock[0]));
            assertEquals(3, timer.wakes.size());
        } finally {
            timer.shutdownNow();
        }
    }

    private static boolean ready(StripePresentation stripes, FrameUpdateEvidence.Band band, long generation, long now) {
        var evidence = new FrameUpdateEvidence.Snapshot(generation, 3840L * 1080, now, 0, true, 0, band);
        return stripes.ready(evidence, true, HEIGHT, now);
    }

    private static final class Timer extends ScheduledThreadPoolExecutor {
        final List<Wake> wakes = new ArrayList<>();
        Timer() { super(1); }

        @Override public ScheduledFuture<?> schedule(Runnable command, long delay, TimeUnit unit) {
            var wake = new Wake(command, unit.toNanos(delay));
            wakes.add(wake);
            return wake;
        }
    }

    private static final class Wake extends FutureTask<Void> implements ScheduledFuture<Void> {
        final Runnable callback;
        final long delayNs;
        Wake(Runnable callback, long delayNs) {
            super(callback, null);
            this.callback = callback;
            this.delayNs = delayNs;
        }
        @Override public long getDelay(TimeUnit unit) { return unit.convert(delayNs, TimeUnit.NANOSECONDS); }
        @Override public int compareTo(Delayed other) {
            return Long.compare(delayNs, other.getDelay(TimeUnit.NANOSECONDS));
        }
    }
}
