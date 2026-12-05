package io.github.externalvnc.service;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.PriorityQueue;
import java.util.concurrent.RejectedExecutionException;
import org.junit.Test;

public class PresentationSchedulerTest {
    @Test public void deliversLatestFrameWithinEveryFixedCapAndStaysIdle() {
        for (int cap : new int[]{5, 10, 20, 30}) {
            Harness h = new Harness();
            h.scheduler.limit(cap);
            for (int frame = 1; frame <= 120; frame++) {
                h.advanceTo(frame * 1_000L / 60);
                h.offer(frame, false);
                h.drain();
            }
            h.advanceTo(2_500);
            assertEquals(Integer.valueOf(120), h.target.frames.get(h.target.frames.size() - 1));
            assertTrue(h.target.frames.size() >= cap * 2 - 2);
            assertTrue(h.target.frames.size() <= cap * 2 + 1);
            for (int i = 1; i < h.target.starts.size(); i++)
                assertTrue(h.target.starts.get(i) - h.target.starts.get(i - 1) >= 1_000L / cap);
            assertEquals(h.target.frames.size(), h.target.captures);
            assertEquals(h.target.captures, h.target.released);
            int total = h.target.frames.size();
            h.advanceTo(5_000);
            assertEquals(total, h.target.frames.size());
            assertEquals(0, h.target.due);
        }
    }

    @Test public void blockedUiKeepsOneLeaseAndPresentsFinalPixelsAfterDiscard() {
        Harness h = new Harness();
        h.offer(1, false);
        h.runTimer();
        h.worker.removeFirst().run();
        for (int value = 2; value < 30; value++) h.offer(value, false);
        h.offer(30, true);
        assertEquals(1, h.target.captures);
        assertEquals(1, h.ui.size());
        assertTrue(h.timers.isEmpty());

        h.target.ready = false;
        h.ui.removeFirst().run();
        assertFalse(h.target.lastAccepted);
        assertEquals(1, h.target.released);
        h.target.ready = true;
        h.offer(31, true);
        h.advanceTo(120);
        assertEquals(List.of(31), h.target.frames);
        assertTrue(h.target.lastAccepted);
    }

    @Test public void priorityAndCapChangesCancelWakeRevisionsAndClosingReleasesQueuedLease() {
        Harness h = new Harness();
        h.scheduler.limit(5);
        h.offer(1, true);
        h.advanceTo(2);
        h.offer(2, true); // The second priority request remains paced.
        h.scheduler.limit(5);
        h.advanceTo(90);
        assertEquals(List.of(1), h.target.frames);
        h.scheduler.limit(30);
        h.advanceTo(90);
        assertEquals(List.of(1, 2), h.target.frames);
        h.offer(3, true);
        h.advanceTo(150);
        assertEquals(List.of(1, 2, 3), h.target.frames);

        h.offer(4, false);
        h.scheduler.suspend();
        h.advanceTo(350);
        assertEquals(List.of(1, 2, 3), h.target.frames);
        h.scheduler.limit(30);
        h.offer(5, false);
        h.runTimer();
        h.worker.removeFirst().run();
        h.target.ready = false;
        h.scheduler.close();
        h.ui.removeFirst().run();
        assertEquals(4, h.target.released);
        h.offer(6, true);
        h.scheduler.limit(60);
        h.advanceTo(1000);
        assertEquals(List.of(1, 2, 3), h.target.frames);
    }

    @Test public void emptyOrRejectedWorkCannotLeaveTheSchedulerBusy() {
        Harness h = new Harness();
        h.target.ready = false;
        h.offer(1, false);
        h.target.ready = true;
        h.offer(2, false);
        h.target.ready = false;
        h.runTimer(); // Visibility changed after arm and before wake.
        h.target.ready = true;
        h.offer(3, false);
        h.runTimer();
        h.target.ready = false;
        h.worker.removeFirst().run(); // Visibility changed after wake and before worker.
        h.target.ready = true;
        h.offer(0, false);
        h.advanceTo(2);
        assertEquals(0, h.target.released);

        h.rejectWorker = true;
        h.offer(4, false);
        h.advanceTo(3);
        h.rejectWorker = false;
        h.rejectUi = true;
        h.offer(5, false);
        h.advanceTo(4);
        h.rejectUi = false;
        h.target.throwOnApply = true;
        h.offer(6, false);
        h.advanceTo(60);
        h.target.throwOnApply = false;
        h.offer(7, false);
        h.advanceTo(160);
        assertEquals(3, h.target.failures);
        assertEquals(3, h.target.released);
        assertEquals(List.of(7), h.target.frames);
    }

    private static final class Harness {
        long timeMs = 1;
        boolean rejectWorker, rejectUi;
        final ArrayDeque<Runnable> worker = new ArrayDeque<>();
        final ArrayDeque<Runnable> ui = new ArrayDeque<>();
        final PriorityQueue<Wake> timers = new PriorityQueue<>(Comparator.comparingLong(Wake::at));
        final Target target = new Target(this);
        final PresentationScheduler<Integer> scheduler = new PresentationScheduler<>(
                () -> timeMs * 1_000_000, this::schedule, work -> submit(rejectWorker, worker, work),
                work -> submit(rejectUi, ui, work), target);

        private record Wake(long at, Runnable task) { }

        Runnable schedule(long delayNs, Runnable task) {
            var wake = new Wake(timeMs + (delayNs + 999_999) / 1_000_000, task);
            timers.add(wake);
            return () -> { }; // Model a cancelled callback that was already handed off.
        }

        void offer(int value, boolean priority) {
            target.latest = value;
            scheduler.request(priority);
        }

        void advanceTo(long end) {
            while (!timers.isEmpty() && timers.peek().at() <= end) {
                timeMs = Math.max(timeMs, timers.peek().at());
                drain();
            }
            timeMs = Math.max(timeMs, end);
        }

        void drain() {
            while (!timers.isEmpty() && timers.peek().at() <= timeMs) {
                runTimer();
                while (!worker.isEmpty()) worker.removeFirst().run();
                while (!ui.isEmpty()) ui.removeFirst().run();
            }
        }

        void runTimer() { timers.remove().task().run(); }

        private static void submit(boolean reject, ArrayDeque<Runnable> queue, Runnable task) {
            if (reject) throw new RejectedExecutionException();
            queue.addLast(task);
        }
    }

    private static final class Target implements PresentationScheduler.Target<Integer> {
        final Harness h;
        final List<Integer> frames = new ArrayList<>();
        final List<Long> starts = new ArrayList<>();
        boolean ready = true, lastAccepted, throwOnApply;
        int latest, captures, released, failures;
        long due;

        Target(Harness h) { this.h = h; }
        @Override public boolean ready() { return ready; }
        @Override public Integer capture() {
            if (latest == 0) return null;
            captures++;
            int captured = latest;
            latest = 0;
            return captured;
        }
        @Override public void queued(Integer batch) { }
        @Override public boolean apply(Integer batch) {
            if (throwOnApply) throw new IllegalStateException();
            frames.add(batch);
            starts.add(h.timeMs);
            return true;
        }
        @Override public void release(Integer batch, boolean applied) {
            lastAccepted = applied;
            released++;
        }
        @Override public void due(long atNs) { due = atNs; }
        @Override public void failed(RuntimeException error) { failures++; }
    }
}
