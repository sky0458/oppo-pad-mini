package io.github.externalvnc.repo.manager.rfb;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import io.github.externalvnc.common.SessionMetrics;
import org.junit.Test;
import static org.junit.Assert.*;
import static io.github.externalvnc.common.InputResult.*;
import static io.github.externalvnc.repo.manager.rfb.OutboundScheduler.Kind.*;

public class OutboundSchedulerTest {
    @Test public void orderedBarriersConstrainMotionAndWheelMerging() {
        ArrayDeque<Runnable> writer = new ArrayDeque<>();
        List<String> wire = new ArrayList<>();
        var queue = new OutboundScheduler(writer::add, work -> wire.add(
                work.kind + "/" + work.x + "/" + work.buttons + "/" + work.direction + "/" + work.count),
                new SessionMetrics(() -> 1), () -> 1);
        assertEquals(ACCEPTED, queue.offer(work(MOVE, 1, 0, 0, 1), false));
        assertEquals(COALESCED, queue.offer(work(MOVE, 2, 0, 0, 1), false));
        queue.offer(work(INPUT, 0, 1, 0, 1), false);
        queue.offer(work(MOVE, 3, 1, 0, 1), false);
        queue.offer(work(WHEEL, 3, 1, 8, 6), false);
        assertEquals(COALESCED, queue.offer(work(WHEEL, 3, 1, 8, 2), false));
        assertEquals(ACCEPTED, queue.offer(work(WHEEL, 3, 1, 8, 1), false));
        queue.offer(work(WHEEL, 3, 1, 16, 1), false);
        queue.offer(work(MOVE, 4, 1, 0, 1), false);
        assertEquals(1, writer.size());
        writer.remove().run();
        assertEquals(List.of("MOVE/2/0/0/1", "INPUT/0/1/0/1", "MOVE/3/1/0/1", "WHEEL/3/1/8/8",
                "WHEEL/3/1/8/1", "WHEEL/3/1/16/1", "MOVE/4/1/0/1"), wire);
    }

    @Test public void dragSamplesRemainOrderedAndHoverMergeDoesNotCrossWindow() {
        AtomicLong clock = new AtomicLong(1);
        ArrayDeque<Runnable> writer = new ArrayDeque<>();
        List<Integer> xs = new ArrayList<>();
        var queue = new OutboundScheduler(writer::add, work -> xs.add(work.x),
                new SessionMetrics(clock::get), clock::get);
        assertEquals(ACCEPTED, queue.offer(work(MOVE, 1, 0, 0, 1), false));
        clock.addAndGet(17_000_000L);
        assertEquals(ACCEPTED, queue.offer(work(MOVE, 2, 0, 0, 1), false));
        assertEquals(ACCEPTED, queue.offer(work(INPUT, 2, 1, 0, 1), false));
        assertEquals(ACCEPTED, queue.offer(work(MOVE, 3, 1, 0, 1), false));
        assertEquals(ACCEPTED, queue.offer(work(MOVE, 4, 1, 0, 1), false));
        assertEquals(ACCEPTED, queue.offer(work(INPUT, 4, 0, 0, 1), true));
        writer.remove().run();
        assertEquals(List.of(1, 2, 2, 3, 4, 4), xs);
    }

    @Test public void saturatedSemanticInputPreemptsHoverWithoutMovingTheBarriers() {
        ArrayDeque<Runnable> writer = new ArrayDeque<>();
        List<Integer> xs = new ArrayList<>();
        var queue = new OutboundScheduler(writer::add, work -> xs.add(work.x),
                new SessionMetrics(() -> 1), () -> 1);
        assertEquals(ACCEPTED, queue.offer(work(MOVE, -9, 0, 0, 1), false));
        for (int i = 0; i < 111; i++) assertEquals(ACCEPTED, queue.offer(work(INPUT, i, 1, 0, 1), false));
        assertEquals(ACCEPTED, queue.offer(work(INPUT, 111, 1, 0, 1), false));
        writer.remove().run();
        assertEquals(java.util.stream.IntStream.range(0, 112).boxed().toList(), xs);
    }

    @Test public void wheelCapacityRejectsEntireActionWithoutSilentPartialAdmission() {
        ArrayDeque<Runnable> writer = new ArrayDeque<>();
        List<Integer> sent = new ArrayList<>();
        var queue = new OutboundScheduler(writer::add, work -> sent.add(work.count),
                new SessionMetrics(() -> 1), () -> 1);
        int cap = OutboundScheduler.MAX_PENDING_WHEEL;
        assertEquals(ACCEPTED, queue.offer(work(WHEEL, 3, 0, 8, cap - 2), false));
        assertEquals(REJECTED, queue.offer(work(WHEEL, 3, 0, 16, 3), false));
        assertEquals(ACCEPTED, queue.offer(work(WHEEL, 3, 0, 16, 2), false));
        writer.remove().run();
        assertEquals(cap, sent.stream().mapToInt(Integer::intValue).sum());
    }

    @Test public void blockedWriterCannotFillReservedReleaseOrCloseSlotsWithNormalEvents() {
        ArrayDeque<Runnable> writer = new ArrayDeque<>();
        SessionMetrics metrics = new SessionMetrics(() -> 1);
        var queue = new OutboundScheduler(writer::add, work -> {}, metrics, () -> 1);
        for (int i = 0; i < 112; i++) assertEquals(ACCEPTED, queue.offer(work(INPUT, i, 1, 0, 1), false));
        assertEquals(REJECTED, queue.offer(work(INPUT, 0, 1, 0, 1), false));
        for (int i = 0; i < 15; i++) assertEquals(ACCEPTED, queue.offer(work(INPUT, i, 0, 0, 1), true));
        assertEquals(REJECTED, queue.offer(work(INPUT, 0, 0, 0, 1), true));
        assertEquals(ACCEPTED, queue.offer(work(CLEANUP, 0, 0, 0, 1), true));
        assertEquals(128, metrics.snapshot(false).inputDepth());
        assertEquals(1, writer.size());
        queue.stop();
        writer.remove().run();
        assertEquals(0, metrics.snapshot(false).inputDepth());
    }

    @Test public void outputBoundaryCancelsQueuedOldMotionWithoutDiscardingAcceptedEdges() {
        ArrayDeque<Runnable> writer = new ArrayDeque<>();
        List<String> sent = new ArrayList<>();
        SessionMetrics metrics = new SessionMetrics(() -> 1);
        var queue = new OutboundScheduler(writer::add, work -> sent.add(work.kind + "/" + work.x),
                metrics, () -> 1);
        queue.offer(work(MOVE, 7, 0, 0, 1), false);
        queue.offer(work(INPUT, 7, 1, 0, 1), false);
        queue.offer(work(MOVE, 8, 1, 0, 1), false);
        queue.offer(work(WHEEL, 8, 1, 8, 9), false);
        queue.offer(work(CONTROL, 0, 0, 0, 1), true);
        queue.cancelPointerMotion();
        queue.offer(work(INPUT, 8, 0, 0, 1), true);
        queue.offer(work(MOVE, 12, 0, 0, 1), false);
        writer.remove().run();
        assertEquals(List.of("INPUT/7", "CONTROL/0", "INPUT/8", "MOVE/12"), sent);
        assertTrue(metrics.interaction().summary().contains("MOVE_CANCELLED=2"));
        assertTrue(metrics.interaction().summary().contains("WHEEL_CANCELLED=9"));
        assertTrue(metrics.interaction().summary().contains("pendingWheel=0"));
    }

    @Test public void discardingOldTouchpadWheelKeepsPhysicalWheelAndInputBarriers() {
        ArrayDeque<Runnable> writer = new ArrayDeque<>();
        List<OutboundScheduler.Kind> wire = new ArrayList<>();
        var queue = new OutboundScheduler(writer::add, work -> wire.add(work.kind), new SessionMetrics(() -> 1), () -> 1);
        queue.offer(work(TOUCHPAD_WHEEL, 3, 0, 8, 1), false);
        assertEquals(ACCEPTED, queue.offer(work(WHEEL, 3, 0, 8, 1), false));
        queue.offer(work(INPUT, 0, 0, 0, 1), true);
        queue.offer(work(TOUCHPAD_WHEEL, 3, 0, 8, 1), false);
        queue.discardWheel(TOUCHPAD_WHEEL);
        queue.offer(work(TOUCHPAD_WHEEL, 3, 0, 16, 1), false);
        writer.remove().run();
        assertEquals(List.of(WHEEL, INPUT, TOUCHPAD_WHEEL), wire);
    }

    @Test public void stalledTouchpadExpiresBeforePhysicalWheelAndPreservesRelease() {
        AtomicLong clock = new AtomicLong(1);
        ArrayDeque<Runnable> writer = new ArrayDeque<>();
        List<OutboundScheduler.Kind> sent = new ArrayList<>();
        SessionMetrics metrics = new SessionMetrics(clock::get);
        var queue = new OutboundScheduler(writer::add, work -> sent.add(work.kind), metrics, clock::get);
        queue.offer(work(TOUCHPAD_WHEEL, 3, 0, 8, 4), false);
        queue.offer(work(WHEEL, 3, 0, 8, 1), false);
        clock.addAndGet(OutboundScheduler.TOUCHPAD_MAX_AGE_NS);
        // Keep the release fresh so the independent 8 ms priority rule is not triggered.
        queue.offer(work(INPUT, 0, 0, 0, 1), true);
        queue.offer(work(TOUCHPAD_WHEEL, 3, 0, 16, 1), false);
        writer.remove().run();
        assertEquals(List.of(WHEEL, INPUT, TOUCHPAD_WHEEL), sent);
        assertTrue(metrics.interaction().summary().contains("WHEEL_EXPIRED=4"));
    }

    @Test public void largeWheelIsDeliveredInBoundedBatchesBeforeOrderedKey() {
        ArrayDeque<Runnable> writer = new ArrayDeque<>();
        List<Integer> sent = new ArrayList<>();
        var queue = new OutboundScheduler(writer::add, work -> sent.add(work.kind.wheel() ? work.count : 0),
                new SessionMetrics(() -> 1), () -> 1);
        assertEquals(ACCEPTED, queue.offer(work(WHEEL, 3, 0, 8, 35), false));
        assertEquals(ACCEPTED, queue.offer(work(INPUT, 0, 0, 0, 1), false));
        writer.remove().run();
        assertEquals(List.of(8, 8, 8, 8, 3, 0), sent);
    }

    @Test public void stalledFirstBatchExpiresBacklogAndKeepsOrderedRelease() {
        AtomicLong clock = new AtomicLong(1);
        SessionMetrics metrics = new SessionMetrics(clock::get);
        ArrayDeque<Runnable> writer = new ArrayDeque<>();
        List<String> sent = new ArrayList<>();
        var queue = new OutboundScheduler(writer::add, work -> {
            sent.add(work.kind + "/" + work.count);
            clock.addAndGet(OutboundScheduler.WHEEL_MAX_AGE_NS);
        }, metrics, clock::get);
        assertEquals(REJECTED, queue.offer(work(WHEEL, 3, 0, 8, 520), false));
        assertEquals(ACCEPTED, queue.offer(work(WHEEL, 3, 0, 8, OutboundScheduler.MAX_PENDING_WHEEL), false));
        assertEquals(REJECTED, queue.offer(work(WHEEL, 3, 0, 8, 1), false));
        assertEquals(ACCEPTED, queue.offer(work(INPUT, 0, 0, 0, 1), true));
        writer.remove().run();
        assertEquals(List.of("WHEEL/8", "INPUT/1"), sent);
        assertTrue(metrics.interaction().summary().contains("WHEEL_REJECTED=521"));
        assertTrue(metrics.interaction().summary().contains("WHEEL_EXPIRED=504"));
        assertTrue(metrics.interaction().summary().contains("pendingWheel=0"));
    }

    @Test public void newWheelUsesExpiredCapacityWithoutDroppingOrderedInput() {
        AtomicLong clock = new AtomicLong(1);
        ArrayDeque<Runnable> writer = new ArrayDeque<>();
        List<String> sent = new ArrayList<>();
        var queue = new OutboundScheduler(writer::add, work -> sent.add(work.kind + "/" + work.count),
                new SessionMetrics(clock::get), clock::get);
        assertFalse(queue.pending());
        assertEquals(ACCEPTED, queue.offer(work(WHEEL, 1, 0, 8, OutboundScheduler.MAX_PENDING_WHEEL), false));
        assertEquals(ACCEPTED, queue.offer(work(INPUT, 1, 0, 0, 1), true));
        assertTrue(queue.pending());
        clock.addAndGet(OutboundScheduler.WHEEL_MAX_AGE_NS);
        assertEquals(ACCEPTED, queue.offer(work(TOUCHPAD_WHEEL, 1, 0, 16, 3), false));
        writer.remove().run();
        assertEquals(List.of("INPUT/1", "TOUCHPAD_WHEEL/3"), sent);
        assertFalse(queue.pending());
        queue.offer(work(WHEEL, 1, 0, 8, 3), false);
        queue.stop();
        assertEquals(CLOSED, queue.offer(work(INPUT, 1, 0, 0, 1), true));
        writer.remove().run();
        assertFalse(queue.pending());
    }

    @Test public void wheelAtDistinctCoordinatesOrTimesKeepsIndependentBatches() {
        AtomicLong clock = new AtomicLong(1);
        ArrayDeque<Runnable> writer = new ArrayDeque<>();
        List<String> sent = new ArrayList<>();
        var queue = new OutboundScheduler(writer::add, work -> sent.add(work.x + "/" + work.y),
                new SessionMetrics(clock::get), clock::get);
        assertEquals(ACCEPTED, queue.offer(work(WHEEL, 1, 0, 8, 1), false));
        assertEquals(ACCEPTED, queue.offer(work(WHEEL, 2, 0, 8, 1), false));
        var lower = new OutboundScheduler.Work(WHEEL, 2, 1, 0, 8, 1, true, ignored -> {});
        assertEquals(ACCEPTED, queue.offer(lower, false));
        clock.addAndGet(20_000_000L);
        assertEquals(ACCEPTED, queue.offer(new OutboundScheduler.Work(WHEEL, 2, 1, 0, 8, 1,
                true, null, ignored -> {}), false));
        writer.remove().run();
        assertEquals(List.of("1/0", "2/0", "2/1", "2/1"), sent);
    }

    @Test public void waitingKeyCancelsWheelPrefixWithoutReordering() {
        AtomicLong clock = new AtomicLong(1);
        SessionMetrics metrics = new SessionMetrics(clock::get);
        ArrayDeque<Runnable> writer = new ArrayDeque<>();
        List<String> sent = new ArrayList<>();
        var queue = new OutboundScheduler(writer::add, work -> {
            sent.add(work.kind + "/" + work.count);
            clock.addAndGet(OutboundScheduler.CRITICAL_WAIT_NS);
        }, metrics, clock::get);
        queue.offer(work(WHEEL, 3, 0, 8, 64), false);
        queue.offer(work(MOVE, 4, 0, 0, 1), false);
        queue.offer(work(INPUT, 4, 0, 0, 1), true);
        queue.offer(work(WHEEL, 4, 0, 8, 2), false);
        writer.remove().run();
        assertEquals(List.of("WHEEL/8", "MOVE/1", "INPUT/1", "WHEEL/2"), sent);
        assertTrue(metrics.interaction().summary().contains("WHEEL_PREEMPTED=56"));
        assertTrue(metrics.interaction().summary().contains("pendingWheel=0"));
    }

    @Test public void protocolBarrierPreservesWheelAndKeyOrder() {
        AtomicLong clock = new AtomicLong(1);
        ArrayDeque<Runnable> writer = new ArrayDeque<>();
        List<String> sent = new ArrayList<>();
        var queue = new OutboundScheduler(writer::add, work -> {
            sent.add(work.kind + "/" + work.count);
            clock.addAndGet(OutboundScheduler.CRITICAL_WAIT_NS);
        }, new SessionMetrics(clock::get), clock::get);
        queue.offer(work(WHEEL, 3, 0, 8, 16), false);
        queue.offer(work(CONTROL, 0, 0, 0, 1), true);
        queue.offer(work(INPUT, 0, 0, 0, 1), true);
        writer.remove().run();
        assertEquals(List.of("WHEEL/8", "WHEEL/8", "CONTROL/1", "INPUT/1"), sent);
    }

    @Test public void routineRefreshDoesNotShieldWheelStormFromWaitingInput() {
        AtomicLong clock = new AtomicLong(1);
        SessionMetrics metrics = new SessionMetrics(clock::get);
        ArrayDeque<Runnable> writer = new ArrayDeque<>();
        List<String> sent = new ArrayList<>();
        var queue = new OutboundScheduler(writer::add, work -> {
            sent.add(work.kind + "/" + work.count);
            clock.addAndGet(OutboundScheduler.CRITICAL_WAIT_NS);
        }, metrics, clock::get);
        queue.offer(work(WHEEL, 3, 0, 8, 64), false);
        var refresh = work(INCREMENTAL_REFRESH, 0, 0, 0, 1);
        assertFalse(refresh.input());
        queue.offer(refresh, false);
        queue.offer(work(INPUT, 0, 0, 0, 1), true);
        queue.offer(work(TOUCHPAD_WHEEL, 3, 0, 8, 2), false);
        writer.remove().run();
        assertEquals(List.of("WHEEL/8", "INCREMENTAL_REFRESH/1", "INPUT/1", "TOUCHPAD_WHEEL/2"), sent);
        assertTrue(metrics.interaction().summary().contains("WHEEL_PREEMPTED=56"));
    }

    @Test public void semanticControlStillFencesWheelEvenWithRoutineRefresh() {
        AtomicLong clock = new AtomicLong(1);
        ArrayDeque<Runnable> writer = new ArrayDeque<>();
        List<String> sent = new ArrayList<>();
        var queue = new OutboundScheduler(writer::add, work -> {
            sent.add(work.kind + "/" + work.count);
            clock.addAndGet(OutboundScheduler.CRITICAL_WAIT_NS);
        }, new SessionMetrics(clock::get), clock::get);
        queue.offer(work(WHEEL, 3, 0, 8, 16), false);
        queue.offer(work(INCREMENTAL_REFRESH, 0, 0, 0, 1), false);
        queue.offer(work(CONTROL, 0, 0, 0, 1), true);
        queue.offer(work(INPUT, 0, 0, 0, 1), true);
        writer.remove().run();
        assertEquals(List.of("WHEEL/8", "WHEEL/8", "INCREMENTAL_REFRESH/1", "CONTROL/1", "INPUT/1"), sent);
    }

    private static OutboundScheduler.Work work(OutboundScheduler.Kind kind, int x, int buttons,
                                                 int direction, int count) {
        return new OutboundScheduler.Work(kind, x, 0, buttons, direction, count, false, ignored -> {});
    }
}
