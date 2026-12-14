package io.github.externalvnc.service;

import io.github.externalvnc.common.PresentOutcome;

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
        FrameMetadata meta;
        final boolean baseline, unchanged;
        boolean posted, finished, acknowledged, brokenMetadata, rejectAck;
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
        @Override public boolean finishAcknowledged(boolean applied) {
            finish(applied && !rejectAck);
            return acknowledged;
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
                (frame, at) -> { }, this::acceptsFrame, this::presentationFailure,
                new SessionPresentation.Trace(() -> false, (message, generation) -> { }));
        boolean ignore, rebindDuringApply, acceptFrame = true, workerEnabled, specialEnabled, blockUi;
        int received, workerPosts, workerStatuses;
        boolean rejectSurface, allowExpectedFailure;
        int presentationFailures;

        private void presentationFailure(RuntimeException error) {
            if (!allowExpectedFailure) throw new AssertionError(error);
            presentationFailures++;
        }
        NativePostResult overridePrepared;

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
                                                    BooleanSupplier current, Consumer<NativePostResult> done) {
            if (!specialEnabled) return false;
            worker.execute(() -> {
                if (overridePrepared != null) {
                    done.accept(overridePrepared);
                    return;
                }
                long bytes = current.getAsBoolean()
                        ? frame.nativeDelivery.applyNativeSurface(this, 0, 0, frame.width, frame.height) : -1;
                done.accept(new NativePostResult(PresentOutcome.nativeWindow(bytes), () -> {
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
            if (rejectSurface) return -2;
            long bytes = frame.nativeDelivery.applyNativeSurface(this, 0, 0, frame.width, frame.height);
            if (rebindDuringApply) binding.set(new SessionPresentation.Output(delivery, revision + 1, 1));
            return bytes;
        }

        @Override public void onNativeFrameStatus(SessionService.Frame frame, long revision, long atNs) {
            workerStatuses++;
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

    @Test public void workerAdmissionRejectsNoOutputJavaSnapshotEncodingAndUnsynchronizedFrames() {
        var h = new Harness();
        var original = h.binding.get();
        h.binding.set(null);
        assertFalse(h.presentation.ready());
        assertFalse(h.presentation.workerReady());
        h.binding.set(original);
        assertTrue(h.submit(new Lease(1, 1, true, false)));
        assertFalse(h.presentation.workerReady());
        var ordinary = h.capture(new Lease(1, 2, false, false));
        assertFalse(h.presentation.workerEligible(ordinary));
        h.workerEnabled = true;
        assertTrue(h.presentation.workerEligible(ordinary));
        h.sync.setRecoverySuppression(true, false, true);
        assertFalse(h.presentation.workerEligible(ordinary));
        assertEquals(FrameDelivery.PresentationRoute.UI_BASELINE_PENDING, ordinary.ordinaryUiRoute);
        h.sync.setRecoverySuppression(false, false, false);
        h.presentation.release(ordinary, false);

        var encoding = new Lease(1, 3, false, false);
        encoding.meta = FrameMetadata.trusted(2, 1, 3, NOW - 10, NOW - 5, true, false, true, 7);
        var encodedBatch = h.capture(encoding);
        assertFalse(h.presentation.workerEligible(encodedBatch));
        h.presentation.release(encodedBatch, false);
        var javaFrame = new SessionService.Frame(2, 1, 4, 8, 4, null, null,
                NOW, 0, NOW, NOW, false, false, 0, null);
        assertFalse(h.presentation.workerEligible(new SessionPresentation.Batch(original, encoding, javaFrame)));
    }

    @Test public void workerRetirementRejectsFailedAckAndStaleProgressWithoutStatus() {
        var h = new Harness();
        assertTrue(h.submit(new Lease(1, 1, true, false)));
        h.workerEnabled = true;
        var rejected = new Lease(1, 2, false, false);
        rejected.rejectAck = true;
        var batch = h.capture(rejected);
        assertTrue(h.presentation.applyWorker(batch));
        assertFalse(h.presentation.releaseAccepted(batch, true));
        assertFalse(rejected.acknowledged);
        assertEquals(1, rejected.releases);
        assertEquals(0, h.workerStatuses);

        var invalid = h.capture(new Lease(1, 3, false, false));
        h.acceptFrame = false;
        assertFalse(h.presentation.applyWorker(invalid));
        h.presentation.release(invalid, false);
        h.acceptFrame = true;
        var stale = h.capture(new Lease(1, 4, false, false));
        assertTrue(h.presentation.applyWorker(stale));
        h.pipeline.recordOutputState(FramePipelineProgress.OutputType.PAD, 2, true, false, NOW);
        assertFalse(h.presentation.releaseAccepted(stale, true));
        assertEquals(0, h.workerStatuses);
        assertEquals(1, h.pipeline.snapshot().drawnSequence());
    }

    @Test public void workerUiStatusRejectsStaleAndDuplicateUpdatesAndHandlesNoPixelEvidence() {
        var h = new Harness();
        assertTrue(h.submit(new Lease(1, 1, true, false)));
        var lease = new Lease(1, 2, false, false);
        lease.meta = FrameMetadata.trusted(2, 1, 2, 0, NOW - 5, true, false, false, 0);
        var batch = h.capture(lease);
        h.blockUi = true;
        assertTrue(h.presentation.applyWorker(batch));
        h.presentation.release(batch, true);
        assertEquals(1, h.uiQueue.size());
        h.acceptFrame = false;
        h.uiQueue.remove().run();
        assertEquals(0, h.workerStatuses);
        h.acceptFrame = true;
        assertTrue(h.presentation.onWorkerStatus(batch.frame, 1, NOW, 0));
        assertFalse(h.presentation.onWorkerStatus(batch.frame, 1, NOW, 0));
        h.sync.setRecoverySuppression(true, false, true);
        assertFalse(h.presentation.onWorkerStatus(batch.frame, 1, NOW, 0));
        h.presentation.observed(batch, new PresentationScheduler.Timing(NOW, NOW, NOW, NOW, NOW,
                NOW, NOW, NOW, NOW, 1, NOW, false, true));
    }

    @Test public void workerMailboxKeepsLatestFrameAndPixelEvidenceWithoutRetainingLease() {
        var h = new Harness();
        var first = h.capture(new Lease(1, 1, false, false));
        var laterLease = new Lease(1, 2, false, true);
        laterLease.meta = FrameMetadata.trusted(2, 1, 2, 0, NOW - 5, true, false, false, 0);
        var later = h.capture(laterLease);
        var one = NativeOutputDelivery.Progress.from(first.frame, 1, NOW, status -> true);
        var two = NativeOutputDelivery.Progress.from(later.frame, 1, NOW + 5, status -> true);
        var merged = one.merge(two);
        assertEquals(2, merged.frame().sequence);
        assertEquals(NOW - 10, merged.pixelChangeNs());
        assertNull(merged.frame().nativeDelivery);
        assertNull(merged.frame().pixels);
        assertNull(merged.frame().regions);
        var rebound = NativeOutputDelivery.Progress.from(later.frame, 2, NOW + 5, status -> true);
        assertSame(rebound, one.merge(rebound));
        assertEquals(0, rebound.pixelChangeNs());
        assertSame(merged, merged.merge(one));
        h.presentation.release(first, false);
        h.presentation.release(later, false);
    }

    @Test public void delayedOldStatusCannotEvictPendingCurrentOutputOrTransport() {
        var old = status(2, 1, 40, 1, NOW - 10);
        var resized = status(2, 2, 1, 1, 0);
        var rebound = status(2, 2, 2, 2, 0);
        var reconnected = status(3, 1, 1, 2, 0);
        assertSame(resized, old.merge(resized));
        assertSame(resized, resized.merge(old));
        assertSame(rebound, resized.merge(rebound));
        assertSame(rebound, rebound.merge(resized));
        assertSame(rebound, rebound.merge(status(2, 1, 99, 3, NOW)));
        assertSame(reconnected, rebound.merge(reconnected));
        assertSame(reconnected, reconnected.merge(rebound));
        assertEquals(0L, reconnected.pixelChangeNs());

        var ui = new ArrayDeque<Runnable>();
        var seen = new AtomicReference<NativeOutputDelivery.Progress>();
        var mailbox = new NativeStatusMailbox<NativeOutputDelivery.Progress>(
                ui::addLast, NativeOutputDelivery.Progress::merge, seen::set);
        mailbox.publish(old);
        mailbox.publish(resized);
        mailbox.publish(rebound);
        mailbox.publish(reconnected);
        mailbox.publish(old);
        mailbox.publish(rebound);
        assertEquals(1, ui.size());
        ui.removeFirst().run();
        assertSame(reconnected, seen.get());
        assertTrue(ui.isEmpty());
    }

    private static NativeOutputDelivery.Progress status(long epoch, long generation, long sequence,
                                                         long revision, long decodedAt) {
        var frame = new SessionService.Frame(epoch, generation, sequence, 8, 4,
                null, null, NOW, 0, decodedAt, NOW, false, decodedAt > 0, 0, null);
        return NativeOutputDelivery.Progress.from(frame, revision, NOW, ignored -> true);
    }

    @Test public void specialResultFailureMissingStatusAndRejectedAckNeverConfirmBaseline() {
        var h = new Harness();
        h.specialEnabled = true;
        var statuses = new java.util.concurrent.atomic.AtomicInteger();
        h.overridePrepared = new NativePostResult(PresentOutcome.STALE, null);
        var missing = h.capture(new Lease(1, 1, true, false));
        h.presentation.applyAsync(missing, Runnable::run, applied -> h.presentation.release(missing, applied));
        assertTrue(h.presentation.ready());
        h.overridePrepared = new NativePostResult(PresentOutcome.FAILED, statuses::incrementAndGet);
        var failed = h.capture(new Lease(1, 2, true, false));
        h.presentation.applyAsync(failed, Runnable::run, applied -> h.presentation.release(failed, applied));
        assertEquals(1, statuses.get());
        assertTrue(h.presentation.ready());

        h.overridePrepared = new NativePostResult(PresentOutcome.draw(128), statuses::incrementAndGet);
        var lease = new Lease(1, 3, true, false);
        lease.rejectAck = true;
        var rejected = h.capture(lease);
        h.presentation.applyAsync(rejected, Runnable::run, applied -> h.presentation.release(rejected, applied));
        assertEquals(1, statuses.get());
        assertFalse(lease.acknowledged);
        assertTrue(h.presentation.ready());

        var retired = h.capture(new Lease(1, 4, true, false));
        h.presentation.applyAsync(retired, Runnable::run, applied -> {
            h.acceptFrame = false;
            h.presentation.release(retired, applied);
        });
        assertEquals(1, statuses.get());
        assertEquals(0, h.sync.appliedSequence());
    }

    @Test public void explicitNativeFailureRetriesAfterLeaseRetirementButStaleOrAckFailureDoesNot() {
        var h = new Harness();
        assertTrue(h.submit(new Lease(1, 1, true, false)));
        h.workerEnabled = true;
        h.rejectSurface = true;
        var failed = h.capture(new Lease(1, 2, false, false));
        assertFalse(h.presentation.applyWorker(failed));
        assertFalse(h.presentation.releaseAccepted(failed, false));
        assertEquals(50_000_000L, h.presentation.retryDelayNs(failed));
        assertTrue(((Lease) failed.capture).finished);
        h.binding.set(new SessionPresentation.Output(h.delivery, 2, 1));
        var stale = h.capture(new Lease(1, 3, false, false));
        assertFalse(h.presentation.applyWorker(stale));
        h.acceptFrame = false;
        assertFalse(h.presentation.releaseAccepted(stale, false));
        assertEquals(0L, h.presentation.retryDelayNs(stale));
        h.acceptFrame = true;
        h.rejectSurface = false;
        var lease = new Lease(1, 4, false, false);
        lease.rejectAck = true;
        var ack = h.capture(lease);
        assertTrue(h.presentation.applyWorker(ack));
        assertFalse(h.presentation.releaseAccepted(ack, true));
        assertEquals(0L, h.presentation.retryDelayNs(ack));
    }

    @Test public void ordinaryRetryExhaustionReportsOnceAndSuccessfulNativeAckResetsBudget() {
        var h = new Harness();
        assertTrue(h.submit(new Lease(1, 1, true, false)));
        h.workerEnabled = true;
        h.rejectSurface = true;
        h.allowExpectedFailure = true;
        for (int i = 0; i < 5; i++) {
            var batch = h.capture(new Lease(1, i + 2, false, false));
            assertFalse(h.presentation.applyWorker(batch));
            assertFalse(h.presentation.releaseAccepted(batch, false));
            assertEquals(i < 3 ? 50_000_000L << i : 0L, h.presentation.retryDelayNs(batch));
        }
        assertEquals(1, h.presentationFailures);
        h.rejectSurface = false;
        var success = h.capture(new Lease(1, 7, false, false));
        assertTrue(h.presentation.applyWorker(success));
        assertTrue(h.presentation.releaseAccepted(success, true));
        h.rejectSurface = true;
        var again = h.capture(new Lease(1, 8, false, false));
        assertFalse(h.presentation.applyWorker(again));
        assertFalse(h.presentation.releaseAccepted(again, false));
        assertEquals(50_000_000L, h.presentation.retryDelayNs(again));
        assertEquals(1, h.presentationFailures);
    }

    @Test public void specialExplicitPostRejectionUsesBoundedRetryWithoutRepeatedFailureUiWake() {
        var h = new Harness();
        h.specialEnabled = true;
        var statuses = new java.util.concurrent.atomic.AtomicInteger();
        h.overridePrepared = new NativePostResult(PresentOutcome.RETRY, statuses::incrementAndGet);
        for (int i = 0; i < 5; i++) {
            var batch = h.capture(new Lease(1, i + 1, true, false));
            h.presentation.applyAsync(batch, Runnable::run, applied -> h.presentation.release(batch, applied));
            assertEquals(i < 3 ? 50_000_000L << i : 0L, h.presentation.retryDelayNs(batch));
            assertEquals(i < 3 ? 0 : 1, statuses.get());
            assertTrue(h.presentation.ready());
            assertEquals(1, ((Lease) batch.capture).releases);
        }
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
