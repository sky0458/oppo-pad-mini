package io.github.externalvnc.service;

import io.github.externalvnc.common.AuthMode;
import io.github.externalvnc.common.FrameDelivery;
import io.github.externalvnc.common.FrameMetadata;
import io.github.externalvnc.common.FramePipelineProgress;
import io.github.externalvnc.common.FrameRecoveryStatus;
import io.github.externalvnc.common.LogLevel;
import io.github.externalvnc.common.OperationIdentity;
import io.github.externalvnc.common.SessionMetrics;
import io.github.externalvnc.domain.FrameHealthMonitor;
import io.github.externalvnc.domain.FrameRecoveryBudget;
import io.github.externalvnc.domain.FrameRecoveryPolicy;
import io.github.externalvnc.domain.RemoteSession;
import io.github.externalvnc.repo.RemoteConnection;
import java.lang.reflect.Proxy;
import java.util.ArrayDeque;
import java.util.concurrent.Executor;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.assertThrows;

/** Deterministic native consumer contract; actual native codec/lease pixels are covered by JNI preflight. */
public class NativePresentationTest {
    private static final long NOW = 100_000_000L;

    private static final class Lease implements FrameDelivery {
        final FrameMetadata meta;
        final boolean baseline, unchanged;
        boolean posted, finished, acknowledged, brokenMetadata;
        int releases;

        Lease(long generation, long sequence, boolean baseline, boolean unchanged) {
            meta = FrameMetadata.trusted(2, generation, sequence, NOW - 10, NOW - 5,
                    true, false, true, 0);
            this.baseline = baseline;
            this.unchanged = unchanged;
        }
        @Override public FrameMetadata metadata() {
            if (brokenMetadata) throw new IllegalStateException("broken lease metadata");
            return meta;
        }
        @Override public int width() { return 8; }
        @Override public int height() { return 4; }
        @Override public boolean nativePixels() { return true; }
        @Override public boolean completeBaseline() { return baseline; }
        @Override public boolean noVisibleChange() { return posted && unchanged; }
        @Override public long applyNativeSurface(Object surface, int x, int y, int width, int height) {
            posted = true;
            return unchanged ? 0 : 128;
        }
        @Override public void finish(boolean applied) {
            releases++;
            finished = true;
            acknowledged = applied;
        }
    }

    private static final class Harness implements SessionService.Observer {
        final FrameSyncCoordinator sync = new FrameSyncCoordinator();
        final FramePipelineProgress pipeline = new FramePipelineProgress(2, () -> NOW);
        final SessionMetrics metrics = new SessionMetrics(() -> NOW);
        final AtomicReference<FrameDelivery> next = new AtomicReference<>();
        final ArrayDeque<Runnable> uiQueue = new ArrayDeque<>();
        final FrameDeliveryCoordinator delivery = new FrameDeliveryCoordinator(this, this::dispatchUi, () -> NOW, sync);
        final AtomicReference<SessionPresentation.Output> binding =
                new AtomicReference<>(new SessionPresentation.Output(delivery, 1, 1));
        final RemoteSession remote = new RemoteSession((profile, user, password, auth, events) ->
                (RemoteConnection) Proxy.newProxyInstance(RemoteConnection.class.getClassLoader(),
                        new Class<?>[]{RemoteConnection.class}, (proxy, method, args) -> {
                            if ("captureDelivery".equals(method.getName())) return next.getAndSet(null);
                            return null;
                        }));
        final FrameRecoveryController recovery = new FrameRecoveryController(new FrameHealthMonitor(),
                new FrameRecoveryPolicy(), new FrameRecoveryBudget(), () -> NOW, new FrameRecoveryActions() {
                    @Override public void setDeltaSuppression(boolean suppress, boolean exhausted) { }
                    @Override public void onStatusChanged(FrameRecoveryStatus status) { }
                    @Override public void log(LogLevel level, String category, String message) { }
                });
        final SessionPresentation presentation = new SessionPresentation(() -> NOW,
                (delay, wake) -> () -> { }, Runnable::run, Runnable::run, remote, sync, metrics, pipeline,
                new OperationIdentity.SessionIdentity(1, 2), binding::get,
                new FrameSnapshotCoordinator(Runnable::run, (delay, task) -> () -> { }), recovery,
                (frame, at) -> { }, this::acceptsFrame, error -> { throw new AssertionError(error); },
                new SessionPresentation.Trace(() -> false, (message, generation) -> { }));
        boolean ignore, rebindDuringApply, acceptFrame = true, workerEnabled, specialEnabled, blockUi;
        int received, workerPosts, workerStatuses;

        Harness() {
            remote.start(null, "", "", AuthMode.AUTO, 30, false, null);
            remote.connected();
            recovery.onTransportStarted(1, 2, NOW);
            recovery.onGenerationChanged(2, 1, NOW);
            recovery.onOutputGenerationChanged(1, NOW);
            pipeline.recordGenerationChanged(1, NOW);
            pipeline.recordOutputState(FramePipelineProgress.OutputType.PAD, 1, true, false, NOW);
        }

        private void dispatchUi(Runnable status) {
            if (blockUi) uiQueue.add(status);
            else status.run();
        }

        private boolean acceptsFrame(SessionService.Frame frame) { return acceptFrame; }

        SessionPresentation.Batch capture(Lease lease) {
            next.set(lease);
            var batch = presentation.capture();
            assertNotNull(batch);
            presentation.queued(batch);
            return batch;
        }

        boolean submit(Lease lease) {
            var batch = capture(lease);
            boolean applied = presentation.apply(batch);
            presentation.release(batch, applied);
            assertEquals(1, lease.releases);
            assertEquals(applied, lease.acknowledged);
            return applied;
        }

        @Override public void onFrame(SessionService.Frame frame) {
            received++;
            if (ignore) return;
            frame.nativeDelivery.applyNativeSurface(this, 0, 0, frame.width, frame.height);
            presentation.onApplied(frame, 1);
            if (!frame.nativeDelivery.noVisibleChange())
                presentation.onDrawn(frame.generation, 1, frame.sequence, 1, frame.decodedAtNs);
            if (rebindDuringApply) binding.set(new SessionPresentation.Output(delivery, 2, 1));
        }
        @Override public boolean prepareNativeFrame(SessionService.Frame frame, long revision, Executor worker,
                                                    BooleanSupplier current, Consumer<SessionService.NativePostResult> done) {
            if (!specialEnabled) return false;
            worker.execute(() -> {
                long bytes = current.getAsBoolean()
                        ? frame.nativeDelivery.applyNativeSurface(this, 0, 0, frame.width, frame.height) : -1;
                done.accept(new SessionService.NativePostResult(bytes, () -> {
                    presentation.onApplied(frame, 1);
                    if (bytes > 0) presentation.onDrawn(frame.generation, revision, frame.sequence, 1, frame.decodedAtNs);
                }));
            });
            return true;
        }

        @Override public boolean nativeWorkerReady(long revision) { return workerEnabled; }

        @Override public long onNativeFrameWorker(SessionService.Frame frame, long revision,
                                                  java.util.function.BooleanSupplier current) {
            if (!current.getAsBoolean() || ignore) return -1;
            workerPosts++;
            long bytes = frame.nativeDelivery.applyNativeSurface(this, 0, 0, frame.width, frame.height);
            if (rebindDuringApply) binding.set(new SessionPresentation.Output(delivery, revision + 1, 1));
            return bytes;
        }

        @Override public void onNativeFrameStatus(SessionService.Frame frame, long revision, long atNs) {
            workerStatuses++;
            presentation.onWorkerStatus(frame, revision, atNs);
        }

        @Override public void onState(SessionService.State state) { }
        @Override public void onCursor(int x, int y) { }
        @Override public void onDisplaysChanged() { }
    }

    @Test public void nativeBaselineAndVisibleDeltaAreAppliedWithoutJavaPixelArrays() {
        var h = new Harness();
        var seed = new Lease(1, 1, true, false);
        var batch = h.capture(seed);
        assertSame(seed, batch.frame.nativeDelivery);
        assertNull(batch.frame.pixels);
        assertNull(batch.frame.regions);
        assertTrue(batch.frame.completeBaseline);
        assertTrue(h.presentation.apply(batch));
        h.presentation.release(batch, true);
        assertTrue(seed.acknowledged);
        assertEquals(1, h.sync.appliedGeneration());
        assertEquals(1, h.pipeline.snapshot().drawnSequence());
        var delta = new Lease(1, 2, false, false);
        assertTrue(h.submit(delta));
        assertEquals(2, h.metrics.snapshot(false).drawn());
        assertEquals(2, h.pipeline.snapshot().drawnSequence());
    }

    @Test public void unchangedCropRetiresLogicalProgressWithoutInventingDraws() {
        var h = new Harness();
        assertTrue(h.submit(new Lease(1, 1, true, false)));
        var unchanged = new Lease(1, 2, false, true);
        assertTrue(h.submit(unchanged));
        assertEquals(2, h.sync.drawnSequence());
        assertEquals(2, h.pipeline.snapshot().drawnSequence());
        assertEquals(1, h.metrics.snapshot(false).drawn());
        h.presentation.onDrawn(1, 1, 2, 1, NOW - 10);
        assertEquals(1, h.metrics.snapshot(false).drawn());
    }

    @Test public void nativeApplyRejectsUnacknowledgedOrWrongGenerationAndRebindDuringApply() {
        var h = new Harness();
        h.ignore = true;
        assertFalse(h.submit(new Lease(1, 1, true, false)));
        h.sync.onFrameApplied(2, 2, true, NOW);
        assertFalse(h.submit(new Lease(1, 2, true, false)));
        h.ignore = false;
        h.rebindDuringApply = true;
        assertFalse(h.submit(new Lease(1, 3, true, false)));
        assertEquals(3, h.received);
    }

    @Test public void asyncDeliveryChecksBindingAdmissionAndAcknowledgement() {
        var h = new Harness();
        var result = new AtomicReference<Boolean>();
        var lease = new Lease(1, 1, true, false);
        var batch = h.capture(lease);
        assertTrue(h.presentation.workerRelease(batch));
        h.acceptFrame = false;
        h.presentation.applyAsync(batch, Runnable::run, result::set);
        assertEquals(Boolean.FALSE, result.get());
        assertFalse(lease.posted);
        h.acceptFrame = true;
        h.presentation.applyAsync(batch, Runnable::run, result::set);
        assertEquals(Boolean.TRUE, result.get());
        assertTrue(lease.posted);
        h.presentation.release(batch, true);
        assertTrue(lease.acknowledged);

        h.ignore = true;
        var ignored = new Lease(1, 2, false, false);
        var ignoredBatch = h.capture(ignored);
        h.presentation.applyAsync(ignoredBatch, Runnable::run, result::set);
        assertEquals(Boolean.FALSE, result.get());
        h.presentation.release(ignoredBatch, false);
        assertEquals(1, ignored.releases);
        h.ignore = false;

        var stale = new Lease(1, 3, false, false);
        var staleBatch = h.capture(stale);
        h.rebindDuringApply = true;
        h.presentation.applyAsync(staleBatch, Runnable::run, result::set);
        assertEquals(Boolean.FALSE, result.get());
        h.presentation.release(staleBatch, true);
        assertFalse(stale.acknowledged);
        assertEquals(1, stale.releases);

        var retired = new Lease(1, 4, false, false);
        var retiredBatch = h.capture(retired);
        h.binding.set(new SessionPresentation.Output(h.delivery, 3, 1));
        h.presentation.applyAsync(retiredBatch, Runnable::run, result::set);
        assertEquals(Boolean.FALSE, result.get());
        assertFalse(retired.posted);
        h.presentation.release(retiredBatch, false);
        assertEquals(1, retired.releases);
    }

    @Test public void workerOwnsPostAndNativeRetirementWithRevisionFencedProgress() {
        var h = new Harness();
        assertFalse(h.presentation.workerReady());
        assertTrue(h.submit(new Lease(1, 1, true, false)));
        h.workerEnabled = true;
        assertTrue(h.presentation.workerReady());
        var visible = new Lease(1, 2, false, false);
        var batch = h.capture(visible);
        assertTrue(h.presentation.workerEligible(batch));
        assertTrue(h.presentation.applyWorker(batch));
        h.presentation.release(batch, true);
        assertEquals(1, visible.releases);
        assertTrue(visible.acknowledged);
        assertEquals(2, h.pipeline.snapshot().drawnSequence());
        assertEquals(2, h.metrics.snapshot(false).drawn());
        assertEquals(1, h.workerStatuses);

        var unchanged = new Lease(1, 3, false, true);
        var next = h.capture(unchanged);
        assertTrue(h.presentation.applyWorker(next));
        h.presentation.release(next, true);
        assertEquals(3, h.pipeline.snapshot().drawnSequence());
        assertEquals(2, h.metrics.snapshot(false).drawn());
        assertEquals(2, h.workerStatuses);

        h.rebindDuringApply = true;
        var stale = new Lease(1, 4, false, false);
        var staleBatch = h.capture(stale);
        assertFalse(h.presentation.applyWorker(staleBatch));
        h.presentation.release(staleBatch, false);
        assertFalse(stale.acknowledged);
        assertEquals(1, stale.releases);
        assertEquals(3, h.pipeline.snapshot().drawnSequence());
    }

    @Test public void workerRejectsUnreadyAndFailedPostWithoutStatus() {
        var h = new Harness();
        h.workerEnabled = true;
        var seed = h.capture(new Lease(1, 1, true, false));
        assertFalse(h.presentation.workerReady());
        assertFalse(h.presentation.workerEligible(seed));
        h.presentation.release(seed, false);
        assertTrue(h.submit(new Lease(1, 2, true, false)));
        h.ignore = true;
        var failed = new Lease(1, 3, false, false);
        var batch = h.capture(failed);
        assertFalse(h.presentation.applyWorker(batch));
        h.presentation.release(batch, false);
        assertFalse(failed.acknowledged);
        assertEquals(0, h.workerStatuses);
    }

    @Test public void specialPostRetiresBeforeBlockedUiAndOnlyThenConfirmsBaseline() {
        var h = new Harness();
        h.specialEnabled = true;
        h.blockUi = true;
        var lease = new Lease(1, 1, true, false);
        var batch = h.capture(lease);
        var result = new AtomicReference<Boolean>();
        h.presentation.applyAsync(batch, Runnable::run, result::set);
        assertEquals(Boolean.TRUE, result.get());
        assertTrue(lease.posted);
        assertFalse(lease.finished);
        h.presentation.release(batch, true);
        assertTrue(lease.acknowledged);
        assertEquals(1, lease.releases);
        assertFalse(h.presentation.ready());
        assertEquals(0, h.sync.appliedSequence());
        assertEquals(1, h.uiQueue.size());
        h.uiQueue.remove().run();
        assertTrue(h.presentation.ready());
        assertEquals(1, h.sync.appliedSequence());
        assertEquals(1, h.pipeline.snapshot().drawnSequence());
    }

    @Test public void retiredSpecialStatusCannotAcknowledgeReplacementOutput() {
        var h = new Harness();
        h.specialEnabled = true;
        h.blockUi = true;
        var lease = new Lease(1, 1, true, false);
        var batch = h.capture(lease);
        h.presentation.applyAsync(batch, Runnable::run, applied -> h.presentation.release(batch, applied));
        assertEquals(1, lease.releases);
        h.binding.set(new SessionPresentation.Output(h.delivery, 2, 1));
        assertTrue(h.presentation.ready());
        h.uiQueue.remove().run();
        assertEquals(0, h.sync.appliedSequence());
        assertEquals(1, lease.releases);
    }

    @Test public void retiredBindingAndPreparationFailureReleaseWithoutAcknowledging() {
        var h = new Harness();
        var retired = new Lease(1, 1, true, false);
        var batch = h.capture(retired);
        h.binding.set(new SessionPresentation.Output(h.delivery, 2, 1));
        assertFalse(h.presentation.apply(batch));
        h.presentation.release(batch, false);
        assertFalse(retired.posted);
        assertFalse(retired.acknowledged);
        assertEquals(1, retired.releases);
        assertNull(h.presentation.capture());
        var broken = new Lease(1, 2, true, false);
        broken.brokenMetadata = true;
        h.next.set(broken);
        assertThrows(IllegalStateException.class, h.presentation::capture);
        assertTrue(broken.finished);
        assertFalse(broken.acknowledged);
        assertEquals(1, broken.releases);
    }
}
