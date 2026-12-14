package io.github.externalvnc.service;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import io.github.externalvnc.common.FrameCapture;
import io.github.externalvnc.common.FrameDelivery;
import io.github.externalvnc.common.FrameMetadata;
import io.github.externalvnc.common.FramePipelineProgress;
import io.github.externalvnc.common.OperationIdentity;
import io.github.externalvnc.common.OperationIdentity.OperationType;
import io.github.externalvnc.common.PresentationContinuation;
import io.github.externalvnc.common.PresentOutcome;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;
import io.github.externalvnc.common.SessionMetrics;
import io.github.externalvnc.domain.RemoteSession;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.Test;

public class SessionPresentationTest {
    private static final long NOW = 100;
    private final FramePipelineProgress pipeline = new FramePipelineProgress(2, () -> NOW);
    private final AtomicReference<SessionPresentation.Output> target = new AtomicReference<>();
    private final AtomicBoolean currentFrame = new AtomicBoolean(true);
    private final FrameSyncCoordinator sync = new FrameSyncCoordinator();
    private final FrameRecoveryController recovery = new FrameRecoveryController(
            new io.github.externalvnc.domain.FrameHealthMonitor(), new io.github.externalvnc.domain.FrameRecoveryPolicy(),
            new io.github.externalvnc.domain.FrameRecoveryBudget(), () -> NOW, new FrameRecoveryActions() {
                @Override public void setDeltaSuppression(boolean suppress, boolean exhausted) { }
                @Override public void onStatusChanged(io.github.externalvnc.common.FrameRecoveryStatus status) { }
                @Override public void log(io.github.externalvnc.common.LogLevel level, String category, String message) { }
            });
    private final SessionPresentation presentation = new SessionPresentation(() -> NOW,
            (delay, wake) -> () -> { }, Runnable::run, Runnable::run,
            new RemoteSession((profile, user, password, auth, events) -> {
                throw new AssertionError("Unexpected transport request");
            }), sync, new SessionMetrics(() -> NOW), pipeline,
            new OperationIdentity.SessionIdentity(1, 2), target::get,
            null, recovery, (frame, at) -> { }, frame -> currentFrame.get(),
            error -> { throw new AssertionError(error); }, new SessionPresentation.Trace(() -> false, (message, generation) -> { }));

    @Test public void legacySnapshotsRequireTrustedPixelsAndAnActiveOwner() {
        assertFalse(presentation.recordLegacy(null, identity -> true));
        var tainted = FrameMetadata.trusted(2, 1, 1, 10, 20, true, true, true, 0);
        assertFalse(presentation.recordLegacy(tainted, identity -> true));
        assertEquals(0, pipeline.snapshot().publishedSequence());

        pipeline.recordGenerationChanged(1, 15);
        pipeline.recordValidPixelDecoded(20, true, false);
        var frame = presentation.legacyMetadata(1, 2, 8, 4, null);
        assertEquals(20, frame.decodedAtNs());
        var owner = OperationIdentity.of(1, 2, 1, 2, 1, 1, OperationType.LOCAL_SNAPSHOT);
        var snapshot = frame.forSnapshot(owner);
        assertFalse(presentation.recordLegacy(snapshot, identity -> false));
        assertTrue(presentation.recordLegacy(snapshot, owner::equals));
        assertEquals(2, pipeline.snapshot().publishedSequence());
    }

    @Test public void cancelledJavaDeliveryFinishesUnderlyingCaptureExactlyOnce() {
        var count = new java.util.concurrent.atomic.AtomicInteger();
        var applied = new AtomicBoolean(true);
        var capture = new FrameCapture(FrameMetadata.legacy(2, 1, 1, true, NOW),
                8, 4, new int[32], null, accepted -> {
                    applied.set(accepted);
                    count.incrementAndGet();
                });
        var lease = FrameDelivery.of(capture);
        lease.close();
        lease.finish(true);
        assertFalse(applied.get());
        assertEquals(1, count.get());
    }

    @Test public void detachedAndSupersededOutputsCannotConsumePixels() {
        assertNull(presentation.capture());
        var delivery = new FrameDeliveryCoordinator(new SessionService.Observer() {
            @Override public void onState(SessionService.State state) { }
            @Override public void onCursor(int x, int y) { }
            @Override public void onDisplaysChanged() { }
            @Override public void onFrame(SessionService.Frame frame) {
                throw new AssertionError("Retired output applied stale pixels");
            }
        }, Runnable::run, () -> NOW, sync);
        var output = new SessionPresentation.Output(delivery, 1, 1);
        var meta = FrameMetadata.legacy(2, 1, 1, true, NOW);
        var capture = new FrameCapture(meta, 8, 4, new int[32], null, accepted -> { });
        var lease = FrameDelivery.of(capture);
        var batch = new SessionPresentation.Batch(output, lease, delivery.prepare(2, lease));
        target.set(new SessionPresentation.Output(delivery, 2, 1));
        assertFalse(presentation.apply(batch));
        target.set(output);
        currentFrame.set(false);
        assertFalse(presentation.apply(batch));
        assertFalse(presentation.workerRelease(batch));
        var asyncResult = new AtomicReference<Boolean>();
        presentation.applyAsync(batch, Runnable::run, asyncResult::set);
        assertEquals(Boolean.FALSE, asyncResult.get());
        presentation.release(batch, false);
    }

    private static final class GpuLease implements FrameDelivery {
        long bytes = -1;
        PresentationRoute route;
        int finishes;
        @Override public void recordPresentationRoute(PresentationRoute selected) { route = selected; }
        boolean accepted, finalAck = true, directChanged;
        @Override public boolean noVisibleChange() { return bytes == 0 && !directChanged; }
        @Override public FrameMetadata metadata() { return FrameMetadata.legacy(2, 1, 2, false, NOW); }
        @Override public int width() { return 8; }
        @Override public int height() { return 4; }
        @Override public boolean nativePixels() { return true; }
        @Override public long gpuUploadedBytes() { return bytes; }
        @Override public void finish(boolean applied) { finishes++; accepted = applied; }
        @Override public boolean finishAcknowledged(boolean applied) { finish(applied); return applied && finalAck; }
    }

    private static final class GpuObserver implements SessionService.Observer {
        final GpuLease lease;
        final long proof;
        boolean enabled = true, ready = true;
        int gpuCalls, cpuCalls;
        NativePostResult prepared;
        GpuObserver(GpuLease lease, long proof) { this.lease = lease; this.proof = proof; }
        @Override public void onState(SessionService.State state) { }
        @Override public void onCursor(int x, int y) { }
        @Override public void onDisplaysChanged() { }
        @Override public void onFrame(SessionService.Frame frame) { throw new AssertionError("UI frame route"); }
        @Override public boolean prepareNativeFrame(SessionService.Frame frame, long revision,
                java.util.concurrent.Executor worker, BooleanSupplier current,
                java.util.function.Consumer<NativePostResult> done) {
            if (prepared == null) return false;
            lease.bytes = proof;
            done.accept(prepared);
            return true;
        }
        @Override public boolean nativeWorkerReady(long revision) { return ready && revision == 7; }
        @Override public boolean nativeContinuationReady(long revision) { return enabled && revision == 7; }
        @Override public long onNativeFrameWorker(SessionService.Frame frame, long revision, BooleanSupplier current) {
            cpuCalls++;
            return 4;
        }
        @Override public PresentationContinuation onNativeFrameContinuation(SessionService.Frame frame, long revision,
                BooleanSupplier current) {
            gpuCalls++;
            assertEquals(7, revision);
            assertTrue(frame.nativeDelivery == lease);
            return new PresentationContinuation() {
                @Override public Step advance() {
                    if (!current.getAsBoolean()) return Step.FAILED;
                    lease.bytes = proof;
                    return Step.APPLIED;
                }
                @Override public void cancel() { }
                @Override public void invalidate() { }
                @Override public void abandon() { }
            };
        }
    }

    private SessionPresentation.Batch gpuBatch(GpuObserver observer, List<Runnable> ui) {
        pipeline.recordGenerationChanged(1, NOW);
        pipeline.recordOutputState(FramePipelineProgress.OutputType.HDMI, 7, true, false, NOW);
        sync.onFrameApplied(1, 1, true, NOW);
        var delivery = new FrameDeliveryCoordinator(observer, ui::add, () -> NOW, sync);
        var binding = new SessionPresentation.Output(delivery, 7, 1);
        target.set(binding);
        return new SessionPresentation.Batch(binding, observer.lease, delivery.prepare(2, observer.lease));
    }

    @Test public void ordinaryUiReasonComesFromAdmissionEvenWhenTheOutputBecomesReady() {
        var lease = new GpuLease();
        var observer = new GpuObserver(lease, -1);
        observer.prepared = new NativePostResult(PresentOutcome.STALE, null);
        var batch = gpuBatch(observer, new ArrayList<>());
        observer.ready = false;
        assertFalse(presentation.workerEligible(batch));
        observer.ready = true;
        presentation.applyAsync(batch, Runnable::run, applied -> assertFalse(applied));
        assertEquals(FrameDelivery.PresentationRoute.UI_OUTPUT_UNBOUND, lease.route);
        assertFalse(presentation.releaseAccepted(batch, false));
        assertEquals(1, lease.finishes);
    }

    @Test public void gpuOrdinaryProofPublishesOnlyAfterSoleLeaseRelease() {
        var lease = new GpuLease();
        var observer = new GpuObserver(lease, 32);
        var ui = new ArrayList<Runnable>();
        var batch = gpuBatch(observer, ui);
        assertTrue(presentation.workerEligible(batch));
        var continuation = presentation.workerContinuation(batch);
        assertEquals(PresentationContinuation.Step.APPLIED, continuation.advance());
        assertEquals(FrameDelivery.PresentationRoute.WORKER, lease.route);
        assertEquals(0, lease.finishes);
        assertEquals(0, pipeline.snapshot().appliedSequence());
        assertTrue(presentation.releaseAccepted(batch, true));
        assertEquals(1, lease.finishes);
        assertTrue(lease.accepted);
        assertEquals(32, batch.outcome.bytes());
        assertTrue(presentation.countsForPacing(batch));
        assertEquals(2, pipeline.snapshot().appliedSequence());
        assertEquals(1, ui.size());
        assertEquals(1, observer.gpuCalls);
        assertEquals(0, observer.cpuCalls);
    }

    @Test public void zeroByteDirectDrawConsumesCadenceAndRecordsInputOnWorker() {
        directDrawRecordsProof(false);
    }

    @Test public void zeroByteDirectDrawConsumesCadenceAndRecordsInputAfterUiPreparation() {
        directDrawRecordsProof(true);
    }

    private void directDrawRecordsProof(boolean prepared) {
        var lease = new GpuLease();
        lease.directChanged = true;
        var observer = new GpuObserver(lease, 0);
        var ui = new ArrayList<Runnable>();
        var batch = gpuBatch(observer, ui);
        pipeline.recordMeaningfulInputSent(FramePipelineProgress.InputKind.KEY, NOW - 1);
        if (prepared) {
            observer.prepared = new NativePostResult(PresentOutcome.draw(0),
                    () -> presentation.onApplied(batch.frame, 0),
                    new NativeGpuPost(0, () -> { throw new AssertionError("valid direct proof"); }));
            presentation.applyAsync(batch, Runnable::run, applied -> assertTrue(applied));
        } else {
            assertEquals(PresentationContinuation.Step.APPLIED, presentation.workerContinuation(batch).advance());
        }
        assertTrue(presentation.releaseAccepted(batch, true));
        assertTrue(presentation.countsForPacing(batch));
        assertEquals(0, batch.outcome.bytes());
        assertEquals(1, lease.finishes);
        assertEquals(1, ui.size());
        ui.remove(0).run();
        assertTrue(pipeline.inputFeedbackSummary().contains("inputProxyMatched=1"));
        assertEquals(2, pipeline.snapshot().drawnSequence());
    }

    @Test public void gpuNoChangeDoesNotConsumePhysicalPacingSlot() {
        var lease = new GpuLease();
        var batch = gpuBatch(new GpuObserver(lease, 0), new ArrayList<>());
        assertEquals(PresentationContinuation.Step.APPLIED, presentation.workerContinuation(batch).advance());
        assertTrue(presentation.releaseAccepted(batch, true));
        assertEquals(0, batch.outcome.bytes());
        assertFalse(presentation.countsForPacing(batch));
        assertEquals(1, lease.finishes);
    }

    @Test public void gpuMissingProofOrStaleOutputCannotAdvanceProgress() {
        for (long proof : new long[]{-1, 32}) {
            var lease = new GpuLease();
            var observer = new GpuObserver(lease, proof);
            var ui = new ArrayList<Runnable>();
            var batch = gpuBatch(observer, ui);
            currentFrame.set(true);
            assertEquals(PresentationContinuation.Step.APPLIED, presentation.workerContinuation(batch).advance());
            if (proof > 0) currentFrame.set(false);
            assertFalse(presentation.releaseAccepted(batch, true));
            assertEquals(1, lease.finishes);
            assertFalse(lease.accepted);
            assertEquals(0, pipeline.snapshot().appliedSequence());
            assertTrue(ui.isEmpty());
            assertEquals(0, observer.cpuCalls);
        }
    }

    @Test public void disabledGpuCapabilityPreservesSynchronousCpuRoute() {
        var lease = new GpuLease();
        var observer = new GpuObserver(lease, 32);
        observer.enabled = false;
        var batch = gpuBatch(observer, new ArrayList<>());
        assertNull(presentation.workerContinuation(batch));
        assertTrue(presentation.applyWorker(batch));
        assertTrue(presentation.releaseAccepted(batch, true));
        assertEquals(1, observer.cpuCalls);
        assertEquals(0, observer.gpuCalls);
        assertEquals(1, lease.finishes);
    }

    @Test public void gpuPreparedFramePublishesUiOnlyAfterExactNativeFinish() {
        var lease = new GpuLease();
        var observer = new GpuObserver(lease, 32);
        var ui = new ArrayList<Runnable>();
        var status = new java.util.concurrent.atomic.AtomicInteger();
        var rejected = new java.util.concurrent.atomic.AtomicInteger();
        observer.prepared = new NativePostResult(PresentOutcome.draw(32), status::incrementAndGet,
                new NativeGpuPost(15, rejected::incrementAndGet));
        var batch = gpuBatch(observer, ui);
        var completed = new AtomicBoolean();
        presentation.applyAsync(batch, Runnable::run, completed::set);
        assertTrue(completed.get());
        assertEquals(0, lease.finishes);
        assertTrue(ui.isEmpty());
        assertTrue(presentation.releaseAccepted(batch, true));
        assertEquals(1, lease.finishes);
        assertTrue(lease.accepted);
        assertEquals(0, status.get());
        assertEquals(0, rejected.get());
        assertEquals(32, batch.outcome.bytes());
        assertEquals(15, batch.workerDuration);
        assertEquals(1, ui.size());
        ui.remove(0).run();
        assertEquals(1, status.get());
    }

    @Test public void gpuPreparedNoChangeSkipsPacingAndRejectedFinalProofRetiresOwner() {
        for (boolean finalAck : new boolean[]{true, false}) {
            var lease = new GpuLease();
            lease.finalAck = finalAck;
            var observer = new GpuObserver(lease, 0);
            var ui = new ArrayList<Runnable>();
            var rejected = new java.util.concurrent.atomic.AtomicInteger();
            observer.prepared = new NativePostResult(PresentOutcome.UNCHANGED, () -> { },
                    new NativeGpuPost(1, rejected::incrementAndGet));
            var batch = gpuBatch(observer, ui);
            presentation.applyAsync(batch, Runnable::run, applied -> assertTrue(applied));
            assertEquals(finalAck, presentation.releaseAccepted(batch, true));
            assertFalse(presentation.countsForPacing(batch));
            assertEquals(1, lease.finishes);
            assertEquals(finalAck ? 0 : 1, rejected.get());
            assertEquals(finalAck ? 1 : 0, ui.size());
            if (finalAck) ui.remove(0).run();
        }
    }

    @Test public void gpuPreparedWrongByteProofAndStaleBindingNeverAcknowledge() {
        for (boolean stale : new boolean[]{false, true}) {
            currentFrame.set(true);
            var lease = new GpuLease();
            var observer = new GpuObserver(lease, stale ? 32 : 16);
            var ui = new ArrayList<Runnable>();
            var rejected = new java.util.concurrent.atomic.AtomicInteger();
            observer.prepared = new NativePostResult(PresentOutcome.draw(32), () -> { },
                    new NativeGpuPost(1, rejected::incrementAndGet));
            var batch = gpuBatch(observer, ui);
            presentation.applyAsync(batch, Runnable::run, applied -> assertTrue(applied));
            if (stale) currentFrame.set(false);
            assertFalse(presentation.releaseAccepted(batch, true));
            assertEquals(1, lease.finishes);
            assertFalse(lease.accepted);
            assertEquals(1, rejected.get());
            assertTrue(ui.isEmpty());
        }
    }
}
