package io.github.externalvnc.service;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import io.github.externalvnc.common.PresentationContinuation;
import io.github.externalvnc.common.PresentOutcome;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.PriorityQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import org.junit.Test;

public class PresentationSchedulerTest {
    @Test public void unchangedNativeAckDoesNotSpendNextPhysicalSlot() {
        Harness h = new Harness();
        h.target.direct = true;
        h.scheduler.limit(60);
        h.offer(1, false);
        h.drain();
        h.target.noPost = 2;
        h.advanceTo(18);
        h.offer(2, false);
        h.drain();
        h.offer(3, false);
        h.drain();
        assertEquals(List.of(1, 2, 3), h.target.frames);
        assertEquals(List.of(1L, 18L, 18L), h.target.starts);
        assertEquals(3, h.target.released);
        h.offer(4, false);
        h.drain();
        assertEquals(3, h.target.frames.size());
        h.advanceTo(35);
        assertEquals(List.of(1, 2, 3, 4), h.target.frames);
    }

    @Test public void thermalCapRetainsAlreadyOwnedFlightAndRepacesTheNextOne() {
        Harness h = new Harness();
        h.scheduler.limit(60);
        h.offer(1, false);
        h.runTimer();
        h.worker.removeFirst().run();
        assertEquals(1, h.ui.size());
        h.offer(2, false);
        h.scheduler.limitAfterFlight(30);
        assertEquals(0, h.target.released);
        h.ui.removeFirst().run();
        assertEquals(List.of(1), h.target.frames);
        assertTrue(h.target.lastAccepted);
        h.advanceTo(18);
        assertEquals(List.of(1), h.target.frames);
        h.advanceTo(35);
        assertEquals(List.of(1, 2), h.target.frames);
        assertEquals(2, h.target.released);
    }

    @Test public void eightMillisecondCaptureFitsWithinTheThirtyFpsPeriod() {
        Harness h = new Harness();
        h.captureMs = 8;
        h.duringCapture = () -> h.offer(h.target.lastCaptured + 1, false);
        for (int frame = 1; frame <= 180; frame++) {
            h.advanceTo(frame * 1_000L / 60);
            h.offer(frame, false);
            h.drain();
        }
        long count = h.target.starts.stream().filter(start -> start >= 1_000 && start < 3_000).count();
        assertTrue("Expected 28–30 applies/s with 8 ms capture, observed " + count / 2.0
                + " and first applies " + h.target.starts.subList(0, Math.min(8, h.target.starts.size())),
                count >= 56 && count <= 60);
        var sample = h.target.observations.get(7);
        assertEquals(TimeUnit.MILLISECONDS.toNanos(8), sample.capturedAt() - sample.capturedFrom());
        assertTrue(sample.captureDue() < sample.deadline());
        assertTrue(sample.appliedFrom() >= sample.deadline());
        assertEquals(sample.capturedFrom() - sample.captureDue(), sample.startDelay());
        assertEquals(TimeUnit.MILLISECONDS.toNanos(8), sample.captureTime());
        assertTrue(sample.appliedInterval() >= sample.interval());
        assertTrue(h.target.observations.stream().anyMatch(timing ->
                timing.nextCaptureDue() > timing.appliedFrom()));
    }

    @Test public void acceptedDirectZeroBytesAndUploadedDrawsShareThirtySixtyNinetyCadence() {
        for (int fps : new int[]{30, 60, 90}) {
            List<Long> firstRoute = null;
            for (long bytes : new long[]{0, 4096}) {
                Harness h = new Harness();
                h.target.direct = true;
                h.target.outcome = PresentOutcome.draw(bytes);
                h.scheduler.limit(fps);
                for (int frame = 1; frame <= 400; frame++) {
                    h.advanceTo(frame * 1_000L / 144);
                    h.offer(frame, false);
                    h.drain();
                }
                var acceptedTimes = h.target.observations.stream().filter(PresentationScheduler.Timing::applied)
                        .map(PresentationScheduler.Timing::appliedFrom).toList();
                assertTrue(acceptedTimes.size() > 2 * fps);
                long interval = (1_000_000_000L + fps - 1) / fps;
                for (int i = 1; i < acceptedTimes.size(); i++)
                    assertTrue(acceptedTimes.get(i) - acceptedTimes.get(i - 1) >= interval);
                if (firstRoute == null) firstRoute = acceptedTimes;
                else assertEquals(firstRoute, acceptedTimes);
            }
        }
    }

    @Test public void fastAndVariableCapturesMaintainPacingAtSixtyAndNinetyFps() {
        for (int fps : new int[]{60, 90}) {
            Harness h = new Harness();
            h.scheduler.limit(fps);
            for (int frame = 1; frame <= 400; frame++) {
                h.advanceTo(frame * 1_000L / 144);
                h.captureMs = 2 + frame % 4;
                h.offer(frame, false);
                h.drain();
            }
            long count = h.target.starts.stream().filter(start -> start >= 750 && start < 2_750).count();
            assertTrue("Applied " + count + " frames in two seconds at " + fps, count >= 2L * fps - 7);
            assertTrue(count <= 2L * fps);
            for (int i = 1; i < h.target.observations.size(); i++) {
                var previous = h.target.observations.get(i - 1);
                var current = h.target.observations.get(i);
                assertTrue(current.appliedFrom() - previous.appliedFrom() >= current.interval());
            }
        }
    }

    @Test public void longCapturesCoalesceToLatestWithoutCatchingUp() {
        Harness h = new Harness();
        h.captureMs = 85;
        int[] next = {2};
        h.duringCapture = () -> {
            for (int count = 0; count < 5 && next[0] <= 90; count++) h.offer(next[0]++, false);
        };
        h.offer(1, false);
        h.advanceTo(2_000);
        assertEquals(Integer.valueOf(90), h.target.frames.get(h.target.frames.size() - 1));
        assertTrue(h.target.frames.size() < 22);
        for (int i = 1; i < h.target.starts.size(); i++)
            assertTrue(h.target.starts.get(i) - h.target.starts.get(i - 1) >= 85);
        assertTrue(h.target.observations.stream().anyMatch(timing -> timing.skippedSlots() >= 1));
    }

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

    @Test public void repeatedGenerationChangesReuseOnePhysicalUiWake() {
        Harness h = new Harness();
        for (int frame = 1; frame <= 12; frame++) {
            h.offer(frame, false);
            h.runTimer();
            h.worker.removeFirst().run();
            assertEquals(1, h.ui.size());
            if (frame < 12) h.scheduler.reset();
        }
        assertEquals(11, h.target.released);
        assertEquals(0, h.target.frames.size());
        h.ui.removeFirst().run();
        assertEquals(List.of(12), h.target.frames);
        assertEquals(12, h.target.released);
        assertTrue(h.timers.isEmpty());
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
        h.scheduler.resume();
        h.offer(5, false);
        h.runTimer();
        h.worker.removeFirst().run();
        h.target.ready = false;
        h.scheduler.close();
        assertEquals(4, h.target.released);
        h.ui.removeFirst().run();
        assertEquals(4, h.target.released);
        h.offer(6, true);
        h.scheduler.limit(60);
        h.advanceTo(1000);
        assertEquals(List.of(1, 2, 3), h.target.frames);
    }

    @Test public void oldUiWakeCanRunBeforeTheReplacementCaptureFinishes() {
        Harness h = new Harness();
        h.offer(1, false);
        h.runTimer();
        h.worker.removeFirst().run();
        h.scheduler.reset();
        h.offer(2, false);
        h.runTimer();
        h.ui.removeFirst().run();
        assertTrue(h.target.frames.isEmpty());
        h.worker.removeFirst().run();
        h.ui.removeFirst().run();
        assertEquals(List.of(2), h.target.frames);
        assertEquals(2, h.target.released);
    }

    @Test public void capChangeRetiresAnEarlyBatchEvenIfItsCancelledDeadlineCallbackRunsDuringRelease() {
        Harness h = new Harness();
        h.captureMs = 10;
        h.offer(1, false);
        h.drain();
        h.captureMs = 0;
        h.offer(2, false);
        h.advanceTo(35);
        assertEquals(2, h.target.captures);
        assertTrue(h.ui.isEmpty());
        h.target.duringRelease = h.timers.remove().task();
        h.scheduler.limit(60);
        h.target.duringRelease = () -> { };
        h.offer(3, false);
        h.advanceTo(70);
        assertEquals(List.of(1, 3), h.target.frames);
        assertEquals(3, h.target.released);
    }

    @Test public void uiSubmissionFailureAfterCloseDoesNotReleaseAnAlreadyDiscardedLease() {
        Harness h = new Harness();
        h.beforeUiSubmission = h.scheduler::close;
        h.rejectUi = true;
        h.offer(1, false);
        h.drain();
        assertEquals(1, h.target.failures);
        assertEquals(1, h.target.released);
        assertTrue(h.target.frames.isEmpty());
    }

    @Test public void errorsAndCapChangesDuringCaptureLeaveExactlyOneOwnerForTheLatestBatch() {
        Harness h = new Harness();
        h.duringCapture = () -> {
            throw new IllegalStateException("capture failed");
        };
        h.offer(1, false);
        h.drain();
        assertEquals(1, h.target.failures);

        h.duringCapture = () -> {
            h.scheduler.limit(20);
            h.offer(3, false);
            h.duringCapture = () -> { };
        };
        h.offer(2, false);
        h.drain();
        assertEquals(List.of(3), h.target.frames);
        assertEquals(2, h.target.released);

        h.target.throwOnQueue = true;
        h.offer(4, false);
        h.advanceTo(100);
        assertEquals(2, h.target.failures);
        assertEquals(3, h.target.released);
        assertEquals(List.of(3), h.target.frames);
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
        var rejectedWorker = h.target.observations.get(h.target.observations.size() - 1);
        assertEquals(-1, rejectedWorker.startDelay());
        assertEquals(-1, rejectedWorker.captureTime());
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

    @Test public void asyncApplyRetainsOneFlightAndReleasesOnWorkerExactlyOnce() {
        Harness h = new Harness();
        h.target.async = true;
        h.offer(1, false);
        h.runTimer();
        h.worker.removeFirst().run();
        h.ui.removeFirst().run();
        assertTrue(h.target.frames.isEmpty());
        assertEquals(1, h.worker.size());
        for (int frame = 2; frame <= 20; frame++) h.offer(frame, false);
        assertEquals(1, h.target.captures);
        h.worker.removeFirst().run();
        assertEquals(List.of(1), h.target.frames);
        assertEquals(0, h.target.released);
        long firstCompletion = h.timeNs;
        h.ui.removeFirst().run();
        assertEquals(1, h.worker.size());
        h.worker.removeFirst().run();
        assertEquals(1, h.target.released);
        assertTrue(h.target.lastAccepted);
        assertEquals(1, h.target.observations.size());
        assertEquals(firstCompletion, h.target.observations.get(0).appliedAt());
        h.timeNs = Math.max(h.timeNs, h.timers.peek().at());
        h.runTimer();
        h.worker.removeFirst().run();
        h.ui.removeFirst().run();
        h.worker.removeFirst().run();
        h.ui.removeFirst().run();
        h.worker.removeFirst().run();
        assertEquals(List.of(1, 20), h.target.frames);
        assertEquals(2, h.target.released);
    }

    @Test public void rejectedReleaseExecutorStillRetiresLeaseAndReportsFailure() {
        Harness h = new Harness();
        h.target.async = true;
        h.offer(1, false);
        h.runTimer();
        h.worker.removeFirst().run();
        h.ui.removeFirst().run();
        h.worker.removeFirst().run();
        h.rejectWorker = true;
        h.ui.removeFirst().run();
        assertEquals(1, h.target.failures);
        assertEquals(1, h.target.released);
        assertTrue(h.worker.isEmpty());
        assertEquals(1, h.target.observations.size());
    }

    @Test public void closedAsyncFlightDoesNotAdmitAnotherCaptureBeforeCompletion() {
        Harness h = new Harness();
        h.target.async = true;
        h.offer(1, false);
        h.runTimer();
        h.worker.removeFirst().run();
        h.ui.removeFirst().run();
        h.scheduler.close();
        h.offer(2, true);
        assertEquals(1, h.target.captures);
        h.worker.removeFirst().run();
        h.ui.removeFirst().run();
        h.worker.removeFirst().run();
        assertEquals(1, h.target.released);
        assertTrue(h.timers.isEmpty());
        assertEquals(1, h.target.captures);
    }

    @Test public void stableWorkerDoesNotWaitForUiAndCoalescesToLatest() {
        Harness h = new Harness();
        h.target.direct = true;
        h.target.async = true;
        h.captureMs = 3;
        h.offer(1, false);
        h.runTimer();
        h.worker.removeFirst().run();
        assertEquals(List.of(1), h.target.frames);
        assertEquals(1, h.target.released);
        assertTrue(h.ui.isEmpty());
        h.offer(2, false);
        h.offer(3, false);
        h.advanceTo(100);
        assertEquals(List.of(1, 3), h.target.frames);
        assertEquals(2, h.target.released);
        assertTrue(h.ui.isEmpty());
        var second = h.target.observations.get(1);
        assertEquals(TimeUnit.MILLISECONDS.toNanos(2), second.deadline() - second.captureDue());
        assertTrue(second.appliedFrom() >= second.deadline());
    }

    @Test public void smoothProfileUsesMeasuredLeadAndNewestCommitWithinCap() {
        Harness h = new Harness();
        h.target.direct = true;
        h.scheduler.limit(60);
        h.scheduler.profile(io.github.externalvnc.common.RenderProfile.SMOOTH);
        h.captureMs = 5;
        h.offer(1, false);
        h.drain();
        h.offer(2, false);
        h.offer(3, false);
        h.advanceTo(50);
        assertEquals(List.of(1, 3), h.target.frames);
        var second = h.target.observations.get(1);
        assertEquals(4_000_000L, second.deadline() - second.captureDue());
        assertTrue(second.appliedFrom() >= second.deadline());
        assertEquals(h.target.captures, h.target.released);
    }

    @Test public void nativeCaptureLeadImprovesCadenceWithoutBreakingCapOrUsingUi() {
        Harness h = new Harness();
        h.target.direct = true;
        h.scheduler.limit(60);
        h.captureMs = 3;
        h.duringCapture = () -> {
            if (h.target.lastCaptured < 130) h.offer(h.target.lastCaptured + 1, false);
        };
        h.offer(1, false);
        h.advanceTo(2000);
        assertTrue("bounded lead should exceed 110 applies in 2 seconds", h.target.frames.size() >= 110);
        assertTrue(h.target.frames.size() <= 120);
        assertTrue(h.ui.isEmpty());
        assertEquals(h.target.captures, h.target.released);
        for (var timing : h.target.observations) {
            assertTrue(timing.appliedFrom() >= timing.deadline());
            if (timing.previousApply() != PresentationScheduler.UNSET)
                assertTrue(timing.appliedInterval() >= timing.interval());
        }
    }

    @Test public void earlyNativeCaptureWaitsOnWorkerAndResetRetiresExactlyOnce() {
        Harness h = new Harness();
        h.target.direct = true;
        h.captureMs = 3;
        h.offer(1, false);
        h.drain();
        h.captureMs = 0;
        h.offer(2, false);
        h.timeNs = h.timers.peek().at();
        h.runTimer();
        h.worker.removeFirst().run();
        assertEquals(2, h.target.captures);
        assertEquals(1, h.target.released);
        assertTrue(h.ui.isEmpty());
        h.scheduler.reset();
        assertEquals(2, h.target.released);
        h.offer(3, false);
        h.drain();
        h.advanceTo(100);
        assertEquals(List.of(1, 3), h.target.frames);
        assertEquals(3, h.target.released);
        assertTrue(h.ui.isEmpty());
    }

    @Test public void closeWhileEarlyNativeLeaseWaitsFencesCancelledDeadlineCallback() {
        Harness h = new Harness();
        h.target.direct = true;
        h.captureMs = 3;
        h.offer(1, false);
        h.drain();
        h.captureMs = 0;
        h.offer(2, false);
        h.timeNs = h.timers.peek().at();
        h.runTimer();
        h.worker.removeFirst().run();
        assertEquals(2, h.target.captures);
        assertEquals(1, h.target.released);
        h.scheduler.close();
        assertEquals(2, h.target.released);
        h.advanceTo(100); // Harness deliberately delivers cancelled timer callbacks.
        assertEquals(List.of(1), h.target.frames);
        assertEquals(2, h.target.released);
        assertTrue(h.worker.isEmpty());
        assertTrue(h.ui.isEmpty());
    }

    @Test public void earlyNativeCaptureInvalidatedDuringCaptureIsNeverPosted() {
        Harness h = earlyNativeHarness();
        h.duringCapture = () -> h.target.ready = false;
        captureEarly(h);
        assertEquals(List.of(1), h.target.frames);
        assertEquals(2, h.target.released);
        assertFalse(h.target.lastAccepted);
        assertTrue(h.ui.isEmpty());
    }

    @Test public void rejectedEarlyDeadlineTimerRetiresCapturedLeaseExactlyOnce() {
        Harness h = earlyNativeHarness();
        h.duringCapture = () -> h.rejectTimer = true;
        captureEarly(h);
        assertEquals(1, h.target.failures);
        assertEquals(2, h.target.released);
        assertFalse(h.target.lastAccepted);
        assertEquals(List.of(1), h.target.frames);
        h.rejectTimer = false;
        h.duringCapture = () -> { };
        h.offer(3, false);
        h.advanceTo(100);
        assertEquals(List.of(1, 3), h.target.frames);
        assertEquals(3, h.target.released);
        assertTrue(h.ui.isEmpty());
    }

    @Test public void rejectedWorkerAtPreparedDeadlineRetiresExactlyOnce() {
        Harness h = earlyNativeHarness();
        captureEarly(h);
        assertEquals(1, h.target.released);
        h.rejectWorker = true;
        h.advanceTo(100);
        assertEquals(1, h.target.failures);
        assertEquals(2, h.target.released);
        assertEquals(List.of(1), h.target.frames);
        assertTrue(h.ui.isEmpty());
        h.rejectWorker = false;
        h.offer(3, false);
        h.advanceTo(200);
        assertEquals(List.of(1, 3), h.target.frames);
        assertEquals(3, h.target.released);
    }

    @Test public void duplicatePreparedWakeCannotDispatchOrRetireSameLeaseTwice() {
        Harness h = earlyNativeHarness();
        captureEarly(h);
        var wake = h.timers.remove();
        h.timeNs = wake.at();
        wake.task().run();
        wake.task().run();
        assertEquals(1, h.worker.size());
        h.worker.removeFirst().run();
        assertEquals(List.of(1, 2), h.target.frames);
        assertEquals(2, h.target.released);
        assertTrue(h.ui.isEmpty());
    }

    private static Harness earlyNativeHarness() {
        Harness h = new Harness();
        h.target.direct = true;
        h.captureMs = 3;
        h.offer(1, false);
        h.drain();
        h.captureMs = 0;
        h.offer(2, false);
        return h;
    }

    private static void captureEarly(Harness h) {
        h.timeNs = h.timers.peek().at();
        h.runTimer();
        h.worker.removeFirst().run();
    }

    @Test public void earlyNativeCaptureResumesAtDeadlineWithoutUi() {
        Harness h = new Harness();
        h.target.direct = true;
        h.captureMs = 3;
        h.offer(1, false);
        h.drain();
        h.captureMs = 0;
        h.offer(2, false);
        h.advanceTo(100);
        assertEquals(List.of(1, 2), h.target.frames);
        assertEquals(2, h.target.released);
        assertTrue(h.ui.isEmpty());
        var timing = h.target.observations.get(1);
        assertEquals(timing.deadline(), timing.appliedFrom());
    }

    @Test public void blockedNativeStagesCoalesceWithoutBacklogOrUiDependency() {
        for (int blockedMs : new int[]{10, 30, 100, 500}) {
            Harness h = new Harness();
            h.target.direct = true;
            h.target.duringApply = () -> {
                h.timeNs += TimeUnit.MILLISECONDS.toNanos(blockedMs);
                for (int value = 2; value <= 30; value++) h.offer(value, false);
                h.target.duringApply = () -> { };
            };
            h.offer(1, false);
            h.runTimer();
            h.worker.removeFirst().run();
            assertEquals(1, h.target.captures);
            assertEquals(1, h.target.released);
            assertTrue(h.ui.isEmpty());
            h.advanceTo(1_000);
            assertEquals(List.of(1, 30), h.target.frames);
            assertEquals(2, h.target.released);
            assertTrue(h.ui.isEmpty());
        }
    }

    @Test public void directWorkerFailureStillRetiresExactlyOnce() {
        Harness h = new Harness();
        h.target.direct = true;
        h.target.throwOnApply = true;
        h.offer(1, false);
        h.drain();
        assertEquals(1, h.target.released);
        assertEquals(1, h.target.failures);
        assertFalse(h.target.lastAccepted);
        h.target.throwOnApply = false;
        h.offer(2, false);
        h.advanceTo(100);
        assertEquals(List.of(2), h.target.frames);
        assertEquals(2, h.target.released);
    }

    @Test public void rejectedLogicalAckDoesNotAdvanceDirectOrUiPacing() {
        for (boolean direct : new boolean[]{true, false}) {
            Harness h = new Harness();
            h.target.direct = direct;
            h.target.rejectAck = true;
            h.offer(1, false);
            h.drain();
            assertEquals(1, h.target.released);
            assertFalse(h.target.observations.get(0).applied());
            assertEquals(-1, h.target.observations.get(0).appliedInterval());
            h.target.rejectAck = false;
            h.offer(2, false);
            h.drain();
            assertEquals(List.of(1, 2), h.target.frames);
            assertTrue(h.target.observations.get(1).applied());
            assertEquals(PresentationScheduler.UNSET, h.target.observations.get(1).previousApply());
            assertEquals(2, h.target.released);
        }
    }

    @Test public void asyncWorkerRetirementReportsRejectedAckInsteadOfPostSuccess() {
        Harness h = new Harness();
        h.target.async = true;
        h.target.rejectAck = true;
        h.offer(1, false);
        h.runTimer();
        h.worker.removeFirst().run();
        h.ui.removeFirst().run();
        h.worker.removeFirst().run();
        assertEquals(List.of(1), h.target.frames);
        h.ui.removeFirst().run();
        assertEquals(0, h.target.released);
        h.worker.removeFirst().run();
        assertEquals(1, h.target.released);
        assertFalse(h.target.observations.get(0).applied());
        h.target.rejectAck = false;
        h.offer(2, false);
        h.runTimer();
        h.worker.removeFirst().run();
        h.ui.removeFirst().run();
        h.worker.removeFirst().run();
        h.ui.removeFirst().run();
        h.worker.removeFirst().run();
        assertEquals(2, h.target.released);
        assertEquals(PresentationScheduler.UNSET, h.target.observations.get(1).previousApply());
        assertTrue(h.target.observations.get(1).applied());
    }

    @Test public void retryBackoffRecapturesLatestAfterRetirementAndDoesNotBypassDelay() {
        Harness h = new Harness();
        h.target.direct = true;
        h.target.rejectAck = true;
        h.target.retryDelay = TimeUnit.MILLISECONDS.toNanos(50);
        h.offer(1, false);
        h.drain();
        assertEquals(1, h.target.released);
        h.target.rejectAck = false;
        h.target.retryDelay = 0;
        h.offer(2, true);
        h.advanceTo(50);
        assertEquals(List.of(1), h.target.frames);
        h.advanceTo(51);
        assertEquals(List.of(1, 2), h.target.frames);
        assertEquals(2, h.target.released);
        h.advanceTo(500);
        assertEquals(2, h.target.released);
    }

    @Test public void staticDesktopRetryNeedsNoNewFrameNotification() {
        Harness h = new Harness();
        h.target.direct = true;
        h.target.rejectAck = true;
        h.target.retryDelay = TimeUnit.MILLISECONDS.toNanos(50);
        // Model invalidated publication history: a fresh lease is available
        // even though the transport never commits another frame.
        h.target.duringRelease = () -> h.target.latest = 1;
        h.offer(1, false);
        h.drain();
        assertEquals(1, h.target.released);
        h.target.rejectAck = false;
        h.target.retryDelay = 0;
        h.target.duringRelease = () -> { };
        h.advanceTo(50);
        assertEquals(1, h.target.captures);
        h.advanceTo(51);
        assertEquals(List.of(1, 1), h.target.frames);
        assertEquals(2, h.target.captures);
        assertEquals(2, h.target.released);
        assertTrue(h.target.lastAccepted);
        h.advanceTo(500);
        assertEquals(2, h.target.released);
    }

    @Test public void resetAndCloseFencePendingRetryAndWakePendingDoesNotCreateWork() {
        Harness h = new Harness();
        h.target.direct = true;
        h.target.rejectAck = true;
        h.target.retryDelay = TimeUnit.MILLISECONDS.toNanos(50);
        h.scheduler.wakePending();
        assertTrue(h.timers.isEmpty());
        h.offer(1, false);h.drain();
        h.scheduler.reset();
        h.target.rejectAck = false;
        h.target.retryDelay = 0;
        h.offer(2, false);h.drain();
        assertEquals(List.of(1, 2), h.target.frames);
        h.scheduler.close();
        h.advanceTo(500);
        assertEquals(2, h.target.released);
    }


    private static final class Continuation implements PresentationContinuation {
        int advances, cancelled, invalidated, abandoned;
        int progress;
        Step outcome = Step.BUSY;
        @Override public Step advance() {
            advances++;
            if (progress > 0) {
                progress--;
                return Step.PROGRESS;
            }
            return outcome;
        }
        @Override public void cancel() { cancelled++; }
        @Override public void invalidate() { invalidated++; }
        @Override public void abandon() { abandoned++; }
    }

    @Test public void continuedWorkerWaitsWithoutUiOrSecondCaptureAndRejectsDuplicateWake() {
        Harness h = new Harness();
        h.target.direct = true;
        var continuation = new Continuation();
        continuation.progress = 2;
        h.target.continuation = continuation;
        h.offer(1, false);
        h.drain();
        assertEquals(3, continuation.advances);
        assertEquals(1, h.target.captures);
        assertEquals(0, h.target.released);
        assertTrue(h.worker.isEmpty());
        assertTrue(h.ui.isEmpty());
        assertEquals(1, h.timers.size());
        for (int value = 2; value <= 20; value++) h.offer(value, false);
        assertEquals(1, h.target.captures);
        var wake = h.timers.remove();
        h.timeNs = wake.at();
        wake.task().run();
        wake.task().run();
        assertEquals(1, h.worker.size());
        continuation.outcome = PresentationContinuation.Step.APPLIED;
        h.worker.removeFirst().run();
        assertEquals(1, h.target.released);
        assertTrue(h.target.lastAccepted);
        assertEquals(0, continuation.cancelled);
        assertTrue(h.ui.isEmpty());
        h.target.continuation = null;
        h.advanceTo(100);
        assertEquals(List.of(20), h.target.frames);
        assertEquals(2, h.target.released);
    }

    @Test public void continuedWorkerUsesBoundedProgressiveBusyPollsAndResetsOnProgress() {
        Harness h = new Harness();
        h.target.direct = true;
        var continuation = new Continuation();
        h.target.continuation = continuation;
        h.offer(1, false);
        h.drain();
        long[] expectedDelays = {100_000L, 150_000L, 250_000L, 250_000L};
        for (long expected : expectedDelays) {
            var wake = h.timers.remove();
            assertEquals(h.timeNs + expected, wake.at());
            h.timeNs = wake.at();
            wake.task().run();
            h.worker.removeFirst().run();
        }
        // A PROGRESS step resets the busy streak back to the shortest bounded poll.
        continuation.progress = 1;
        var resetWake = h.timers.remove();
        assertEquals(h.timeNs + 250_000L, resetWake.at());
        h.timeNs = resetWake.at();
        resetWake.task().run();
        h.worker.removeFirst().run();
        var afterProgress = h.timers.remove();
        assertEquals(h.timeNs + 100_000L, afterProgress.at());
        continuation.outcome = PresentationContinuation.Step.APPLIED;
        h.timeNs = afterProgress.at();
        afterProgress.task().run();
        h.worker.removeFirst().run();
        assertEquals(1, h.target.released);
        assertTrue(h.target.lastAccepted);
        assertEquals(0, continuation.cancelled);
    }

    @Test public void continuedWorkerConsumesItsOwnFrameIntervalWithoutAnExtraWait() {
        for (long finishMs : new long[]{5, 30}) {
            Harness h = new Harness();
            h.scheduler.limit(60);
            h.target.direct = true;
            var continuation = new Continuation();
            h.target.continuation = continuation;
            h.offer(1, false);
            h.drain();
            h.offer(2, false);
            continuation.outcome = PresentationContinuation.Step.APPLIED;
            h.target.continuation = null;
            h.timeNs = TimeUnit.MILLISECONDS.toNanos(finishMs);
            h.drain();
            h.advanceTo(60);
            assertEquals(2, h.target.captures);
            assertEquals(2, h.target.released);
            assertEquals(0, continuation.cancelled);
            var first = h.target.observations.get(0);
            var second = h.target.observations.get(1);
            assertEquals(Math.max(first.appliedAt(), first.appliedFrom() + first.interval()), second.appliedFrom());
            assertTrue(h.ui.isEmpty());
        }
    }

    @Test public void continuedWorkerResetWaitsForOwningWorkerBeforeRelease() {
        Harness h = new Harness();
        h.target.direct = true;
        var continuation = new Continuation();
        h.target.continuation = continuation;
        h.offer(1, false);
        h.drain();
        h.scheduler.reset();
        assertEquals(0, h.target.released);
        h.target.continuation = null;
        h.offer(2, false);
        h.advanceTo(100);
        assertEquals(1, continuation.advances);
        assertEquals(0, continuation.cancelled);
        assertEquals(1, continuation.invalidated);
        assertEquals(List.of(2), h.target.frames);
        assertEquals(2, h.target.released);
        assertTrue(h.ui.isEmpty());
    }

    @Test public void continuedWorkerTimeoutIsFailClosed() {
        Harness h = new Harness();
        h.target.direct = true;
        var continuation = new Continuation();
        h.target.continuation = continuation;
        h.offer(1, false);
        h.drain();
        h.advanceTo(300);
        assertEquals(1, continuation.cancelled);
        assertEquals(0, continuation.invalidated);
        assertEquals(1, h.target.released);
        assertFalse(h.target.lastAccepted);
        assertTrue(h.timers.isEmpty());
        assertTrue(h.ui.isEmpty());
    }

    @Test public void continuedWorkerRejectedDispatchQuarantinesWithoutForeignNativeCall() {
        Harness h = new Harness();
        h.target.direct = true;
        var continuation = new Continuation();
        h.target.continuation = continuation;
        h.offer(1, false);
        h.drain();
        h.rejectWorker = true;
        h.advanceTo(2);
        assertEquals(0, continuation.cancelled);
        assertEquals(1, continuation.abandoned);
        assertEquals(1, h.target.failures);
        assertEquals(1, h.target.released);
        assertFalse(h.target.lastAccepted);
    }

    @Test public void continuedWorkerRejectedTimerCancelsOnWorker() {
        Harness h = new Harness();
        h.target.direct = true;
        var continuation = new Continuation();
        h.target.continuation = continuation;
        h.offer(1, false);
        h.runTimer();
        h.rejectTimer = true;
        h.worker.removeFirst().run();
        assertEquals(1, continuation.cancelled);
        assertEquals(0, continuation.abandoned);
        assertEquals(1, h.target.failures);
        assertEquals(1, h.target.released);
        assertFalse(h.target.lastAccepted);
    }

    @Test public void continuedWorkerYieldsAfterBoundedProgressBurst() {
        Harness h = new Harness();
        h.target.direct = true;
        var continuation = new Continuation();
        continuation.progress = 20;
        continuation.outcome = PresentationContinuation.Step.APPLIED;
        h.target.continuation = continuation;
        h.offer(1, false);
        h.runTimer();
        h.worker.removeFirst().run();
        assertEquals(8, continuation.advances);
        assertEquals(0, h.target.released);
        assertEquals(1, h.timers.size());
        h.drain();
        assertEquals(21, continuation.advances);
        assertEquals(1, h.target.released);
        assertTrue(h.target.lastAccepted);
    }

    @Test public void rejectedFinalNativeAckRetiresContinuationBeforeNextCapture() {
        Harness h = new Harness();
        h.target.direct = true;
        h.target.rejectAck = true;
        var continuation = new Continuation();
        continuation.outcome = PresentationContinuation.Step.APPLIED;
        h.target.continuation = continuation;
        h.offer(1, false);
        h.drain();
        assertEquals(1, h.target.released);
        assertFalse(h.target.lastAccepted);
        assertEquals(1, continuation.cancelled);
        assertTrue(h.ui.isEmpty());
    }

    private static final class Harness {
        long timeNs = TimeUnit.MILLISECONDS.toNanos(1);
        long captureMs;
        Runnable duringCapture = () -> { };
        Runnable beforeUiSubmission = () -> { };
        boolean rejectWorker, rejectUi, rejectTimer;
        final ArrayDeque<Runnable> worker = new ArrayDeque<>();
        final ArrayDeque<Runnable> ui = new ArrayDeque<>();
        final PriorityQueue<Wake> timers = new PriorityQueue<>(Comparator.comparingLong(Wake::at));
        final Target target = new Target(this);
        final PresentationScheduler<Integer> scheduler = new PresentationScheduler<>(
                () -> timeNs, this::schedule, work -> submit(rejectWorker, worker, work),
                work -> {
                    beforeUiSubmission.run();
                    submit(rejectUi, ui, work);
                }, target);

        private record Wake(long at, Runnable task) { }

        Runnable schedule(long delayNs, Runnable task) {
            if (rejectTimer) throw new RejectedExecutionException("timer rejected");
            var wake = new Wake(timeNs + delayNs, task);
            timers.add(wake);
            return () -> { }; // Model a cancelled callback that was already handed off.
        }

        void offer(int value, boolean priority) {
            target.latest = value;
            scheduler.request(priority);
        }

        void advanceTo(long end) {
            long endNs = TimeUnit.MILLISECONDS.toNanos(end);
            while (!timers.isEmpty() && timers.peek().at() <= endNs) {
                timeNs = Math.max(timeNs, timers.peek().at());
                drain();
            }
            timeNs = Math.max(timeNs, endNs);
        }

        void drain() {
            while (!timers.isEmpty() && timers.peek().at() <= timeNs) {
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
        final List<PresentationScheduler.Timing> observations = new ArrayList<>();
        boolean ready = true, lastAccepted, throwOnApply, throwOnQueue, async, direct, rejectAck;
        PresentationContinuation continuation;
        PresentOutcome outcome = PresentOutcome.draw(4);
        int latest, lastCaptured, captures, released, failures, noPost;
        long due, retryDelay;
        Runnable duringRelease = () -> { };
        Runnable duringApply = () -> { };

        Target(Harness h) { this.h = h; }
        @Override public boolean ready() { return ready; }
        @Override public Integer capture() {
            if (latest == 0) return null;
            captures++;
            int captured = latest;
            lastCaptured = captured;
            latest = 0;
            h.duringCapture.run();
            h.timeNs += TimeUnit.MILLISECONDS.toNanos(h.captureMs);
            return captured;
        }
        @Override public void queued(Integer batch) {
            if (throwOnQueue) throw new IllegalStateException("queue failed");
        }
        @Override public boolean apply(Integer batch) {
            if (throwOnApply) throw new IllegalStateException();
            frames.add(batch);
            starts.add(TimeUnit.NANOSECONDS.toMillis(h.timeNs));
            duringApply.run();
            return true;
        }
        @Override public void applyAsync(Integer batch, java.util.concurrent.Executor worker,
                                         java.util.function.Consumer<Boolean> done) {
            if (!async) {
                PresentationScheduler.Target.super.applyAsync(batch, worker, done);
                return;
            }
            worker.execute(() -> {
                boolean result = apply(batch);
                h.ui.addLast(() -> {
                    done.accept(result);
                    h.timeNs++; // A later, contradictory duplicate cannot change the outcome or timestamp.
                    done.accept(!result);
                });
            });
        }
        @Override public boolean workerReady() { return direct; }
        @Override public boolean workerEligible(Integer batch) { return direct; }
        @Override public boolean applyWorker(Integer batch) { return apply(batch); }
        @Override public PresentationContinuation workerContinuation(Integer batch) {
            return continuation;
        }
        @Override public boolean countsForPacing(Integer batch) { return (batch == noPost ? PresentOutcome.UNCHANGED : outcome).changed(); }
        @Override public boolean workerRelease(Integer batch) { return async; }
        @Override public void release(Integer batch, boolean applied) {
            lastAccepted = applied;
            released++;
            duringRelease.run();
        }
        @Override public boolean releaseAccepted(Integer batch, boolean applied) {
            release(batch, applied && !rejectAck);
            return lastAccepted;
        }
        @Override public long retryDelayNs(Integer batch) { return retryDelay; }
        @Override public void due(long atNs) { due = atNs; }
        @Override public void failed(RuntimeException error) { failures++; }
        @Override public void observed(Integer batch, PresentationScheduler.Timing timing) { observations.add(timing); }
    }
}
