package io.github.externalvnc.controller;

import io.github.externalvnc.common.FrameDelivery;
import io.github.externalvnc.common.FrameMetadata;
import io.github.externalvnc.common.PresentationContinuation;
import io.github.externalvnc.common.PresentationFlightRunner;
import io.github.externalvnc.common.PresentOutcome;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.RejectedExecutionException;
import org.junit.Test;
import static org.junit.Assert.*;

public class PreparedVulkanDeliveryTest {
    private static final class Harness implements FrameDelivery, PresentationContinuation {
        final ArrayDeque<Runnable> worker = new ArrayDeque<>(), timers = new ArrayDeque<>();
        final List<PresentationFlightRunner.Completion> results = new ArrayList<>();
        final List<PresentOutcome> proofs = new ArrayList<>();
        long now, bytes = 64, delay;
        int steps, progress, cancelled, invalidated, abandoned, finishes;
        boolean current = true, rejectWorker, rejectTimer;
        Step next = Step.BUSY;
        final PresentationFlightRunner task = new PresentationFlightRunner(this, () -> current, job -> {
            if (rejectWorker) throw new RejectedExecutionException();
            worker.add(job);
        }, (ns, wake) -> {
            if (rejectTimer) throw new RejectedExecutionException();
            delay = ns;
            timers.add(wake);
        }, () -> now, (result, failure) -> results.add(result));
        @Override public FrameMetadata metadata() { return FrameMetadata.legacy(1, 2, 3, true, 0); }
        @Override public int width() { return 4; }
        @Override public int height() { return 4; }
        @Override public long gpuUploadedBytes() { return bytes; }
        @Override public boolean noVisibleChange() { return bytes == 0; }
        @Override public void finish(boolean applied) { finishes++; }
        @Override public Step advance() {
            steps++;
            return progress-- > 0 ? Step.PROGRESS : next;
        }
        @Override public void cancel() { cancelled++; }
        @Override public void invalidate() { invalidated++; }
        @Override public void abandon() { abandoned++; }
        void resume() { timers.remove().run(); worker.remove().run(); }
    }

    @Test public void busyYieldsAndDuplicateWakeCannotDuplicateCompletion() {
        var h = new Harness();
        h.task.run();
        assertEquals(100_000L, h.delay);
        assertEquals(1, h.timers.size());
        assertTrue(h.results.isEmpty());
        Runnable wake = h.timers.remove();
        wake.run();
        wake.run();
        assertEquals(1, h.worker.size());
        h.next = PresentationContinuation.Step.APPLIED;
        h.now = 400_000;
        h.worker.remove().run();
        assertEquals(1, h.results.size());
        assertTrue(h.results.get(0).applied());
        assertEquals(400_000L, h.results.get(0).durationNs());
        assertEquals(0, h.cancelled);
        assertEquals(0, h.finishes);
        h.task.run();
        assertEquals(2, h.steps);
    }

    @Test public void progressBurstYieldsAndNoChangeIsSuccessful() {
        var h = new Harness();
        h.progress = 10;
        h.next = PresentationContinuation.Step.APPLIED;
        h.bytes = 0;
        h.task.run();
        assertEquals(8, h.steps);
        assertEquals(0, h.delay);
        h.resume();
        assertEquals(11, h.steps);
        assertTrue(h.results.get(0).applied());
        assertEquals(0, h.finishes);
    }

    @Test public void staleAndTimeoutNeverAdvanceAgainOrFinishLease() {
        for (boolean stale : new boolean[]{true, false}) {
            var h = new Harness();
            h.task.run();
            h.current = !stale;
            h.now = 250_000_000;
            h.resume();
            assertEquals(1, h.steps);
            assertEquals(stale ? PresentationFlightRunner.State.STALE : PresentationFlightRunner.State.FAILED, h.results.get(0).state());
            assertEquals(stale ? 0 : 1, h.cancelled);
            assertEquals(stale ? 1 : 0, h.invalidated);
            assertEquals(0, h.finishes);
        }
    }

    @Test public void rejectedDispatchAbandonsAndRejectedTimerCancels() {
        var h = new Harness();
        h.task.run();
        h.rejectWorker = true;
        h.timers.remove().run();
        assertEquals(1, h.abandoned);
        assertEquals(0, h.cancelled);
        assertEquals(PresentationFlightRunner.State.FAILED, h.results.get(0).state());
        assertEquals(0, h.finishes);
        var timer = new Harness();
        timer.rejectTimer = true;
        timer.task.run();
        assertEquals(1, timer.cancelled);
        assertEquals(0, timer.abandoned);
        assertEquals(PresentationFlightRunner.State.FAILED, timer.results.get(0).state());
        assertEquals(0, timer.finishes);
    }

    private static final class AdmissionProducer implements VulkanSurfaceProducer {
        int prepares, starts;
        Preparation state = Preparation.BUSY;
        final Harness harness;
        AdmissionProducer(Harness harness) { this.harness = harness; }
        @Override public Preparation tryPrepare(java.util.concurrent.Executor worker,
                                               java.util.function.BooleanSupplier current) {
            prepares++;
            return state;
        }
        @Override public PresentationContinuation start(FrameDelivery delivery,
                                                         java.util.function.BooleanSupplier current) {
            starts++;
            return harness;
        }
        @Override public void retire() { }
        @Override public VulkanOutputOwner.State state() { return null; }
    }

    private static PresentationFlightRunner admissionTask(Harness h, AdmissionProducer producer) {
        var target = new NativeSurfaceTarget(new Object(),
                new NativeSurfaceGeometry(0, 0, 4, 4, 0, 0, 4, 4), producer);
        var prepared = new PreparedVulkanDelivery(h, target, h.worker::add, () -> h.current);
        return new PresentationFlightRunner(prepared, () -> h.current, h.worker::add,
                (ns, wake) -> h.timers.add(wake), () -> h.now, (completion, failure) -> {
                    h.results.add(completion);
                    h.proofs.add(prepared.result(completion));
                });
    }

    @Test public void admissionBusyYieldsThenStartsFreshFlightExactlyOnce() {
        var h = new Harness();
        var producer = new AdmissionProducer(h);
        var task = admissionTask(h, producer);
        task.run();
        assertEquals(1, producer.prepares);
        assertEquals(0, producer.starts);
        assertTrue(h.results.isEmpty());
        producer.state = VulkanSurfaceProducer.Preparation.READY;
        h.now = 200_000_000;
        h.next = PresentationContinuation.Step.BUSY;
        h.resume();
        assertEquals(1, producer.starts);
        h.now = 300_000_000;
        h.next = PresentationContinuation.Step.APPLIED;
        h.resume();
        assertEquals(PresentOutcome.draw(64), h.proofs.get(0));
        assertEquals(100_000_000L, h.results.get(0).durationNs());
        assertEquals(2, producer.prepares);
        assertEquals(0, h.finishes);
    }

    @Test public void expiredOrStaleAdmissionNeverStartsOrFinishesLease() {
        for (boolean stale : new boolean[]{false, true}) {
            var h = new Harness();
            var producer = new AdmissionProducer(h);
            admissionTask(h, producer).run();
            h.current = !stale;
            h.now = 250_000_000;
            h.resume();
            assertEquals(stale ? PresentationFlightRunner.State.STALE : PresentationFlightRunner.State.FAILED, h.results.get(0).state());
            assertEquals(1, producer.prepares);
            assertEquals(0, producer.starts);
            assertEquals(0, h.finishes);
        }
    }

    @Test public void successfulStepWithoutNativeProofIsRejected() {
        var h = new Harness();
        h.next = PresentationContinuation.Step.APPLIED;
        h.bytes = -1;
        var producer = new AdmissionProducer(h);
        producer.state = VulkanSurfaceProducer.Preparation.READY;
        admissionTask(h, producer).run();
        assertEquals(PresentOutcome.FAILED, h.proofs.get(0));
        assertEquals(1, h.cancelled);
        assertEquals(0, h.finishes);
    }
}
