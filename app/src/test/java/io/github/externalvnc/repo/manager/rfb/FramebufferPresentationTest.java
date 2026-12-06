package io.github.externalvnc.repo.manager.rfb;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import io.github.externalvnc.common.BusinessException;
import io.github.externalvnc.common.DesktopEvents;
import io.github.externalvnc.common.FrameMetadata;
import io.github.externalvnc.common.FramePipelineProgress;
import io.github.externalvnc.common.FrameRegion;
import io.github.externalvnc.common.LogLevel;
import io.github.externalvnc.common.OperationIdentity;
import io.github.externalvnc.common.OperationIdentity.OperationType;
import io.github.externalvnc.common.PixelCopyStats.Cause;
import io.github.externalvnc.common.SessionMetrics;
import io.github.externalvnc.repo.manager.rfb.codec.DecodeResult;
import io.github.externalvnc.repo.manager.rfb.codec.EncodingId;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.Test;

public class FramebufferPresentationTest {
    @Test public void deferredCommitPublishesOnlyTrustedPixelsAndDoesNotCreateIdleBatches() throws Exception {
        var f = new Fixture(true);
        assertTrue(f.presentation.deferred());
        f.resize(64, 64);
        assertNull(f.presentation.capture(1, true));
        f.framebuffer.markValid(0, 0, 64, 64);
        assertNull(f.presentation.capture(1, true));
        assertTrue(f.commitPixel(1, 23));
        assertEquals(1, f.pipeline.snapshot().latestValidFrameSequence());
        assertEquals(0, f.pipeline.snapshot().publishedSequence());
        assertNull(f.presentation.capture(2, true));
        var first = f.presentation.capture(1, true);
        assertEquals(23, first.pixels()[0]);
        assertNotSame(f.framebuffer.pixels(), first.pixels());
        first.finish(true);
        assertNull(f.presentation.capture(1, false));
        assertFalse(f.commitPixel(2, 29));
        var delta = f.presentation.capture(1, false);
        assertNull(delta.pixels());
        assertEquals(29, delta.regions().get(0).argb[0]);
        assertTrue(delta.metadata().frameSequence() > first.metadata().frameSequence());
        delta.finish(true);
        assertNull(f.presentation.takeLegacySnapshot());
        f.presentation.close();
        f.available = false;
        assertNull(f.presentation.capture(1, true));
    }

    @Test public void newestOwnedSnapshotSurvivesGenericAndRetiredRequestsWithoutConsumingDeltas() throws Exception {
        var f = new Fixture(true);
        f.resize(64, 64);
        f.framebuffer.markValid(0, 0, 64, 64);
        f.commitPixel(1, 23);
        assertFalse(f.presentation.requestSnapshot(2, null));
        assertTrue(f.presentation.requestSnapshot(0, null));
        assertTrue(f.presentation.requestSnapshot(1, owner(2)));
        assertTrue(f.presentation.requestSnapshot(1, owner(1)));
        assertTrue(f.presentation.requestSnapshot(0, null));
        assertTrue(f.presentation.requestSnapshot(1, owner(3)));
        var snapshot = f.presentation.capture(1, false);
        assertEquals(owner(3), snapshot.metadata().snapshotIdentity());
        assertFalse(snapshot.metadata().pixelUpdateObserved());
        assertEquals(23, snapshot.pixels()[0]);
        snapshot.finish(true);
        assertEquals(List.of(true, true, true, true, true, false), f.signals);

        var delta = f.presentation.capture(1, false);
        assertEquals(23, delta.regions().get(0).argb[0]);
        assertNull(delta.metadata().snapshotIdentity());
        f.available = false;
        delta.finish(false);
        assertEquals(6, f.signals.size());
        assertFalse(f.presentation.requestSnapshot(1, owner(4)));
    }

    @Test public void newOutputUsesRebindReasonOnlyForAnExistingFramebuffer() throws Exception {
        var f = new Fixture(true);
        f.resize(64, 64);
        f.framebuffer.markValid(0, 0, 64, 64);
        f.commitPixel(1, 23);
        f.presentation.capture(1, true).finish(true);
        f.pipeline.recordOutputState(FramePipelineProgress.OutputType.HDMI, 2, true, false, 20);
        f.presentation.capture(1, true).finish(true);
        var reasons = f.metrics.timings().snapshot(false).pixels().copies();
        assertEquals(List.of(Cause.INITIAL_BASELINE, Cause.OUTPUT_REBIND),
                reasons.stream().map(stat -> stat.cause()).toList());
    }

    @Test public void aBusyReaderAndInterruptionDoNotLoseTheDeferredWake() throws Exception {
        var f = new Fixture(true);
        f.resize(64, 64);
        f.framebuffer.markValid(0, 0, 64, 64);
        f.commitPixel(1, 5);
        f.withLockedFramebuffer(() -> {
            assertNull(f.presentation.capture(1, false));
            Thread.currentThread().interrupt();
            try {
                assertNull(f.presentation.capture(1, false));
                assertTrue(Thread.currentThread().isInterrupted());
            } finally {
                Thread.interrupted();
            }
        });
        f.presentation.updateFinished(0, false);
        f.presentation.updateFinished(0, false);
        assertEquals(List.of(false), f.signals);
        var delivered = f.presentation.capture(1, false);
        assertEquals(5, delivered.regions().get(0).argb[0]);
        delivered.finish(true);
    }

    @Test public void incompleteMessageDefersCaptureAndLegacySnapshotUntilReaderCommits() throws Exception {
        var deferred = new Fixture(true);
        deferred.resize(16, 16);
        deferred.framebuffer.markValid(0, 0, 16, 16);
        deferred.commitPixel(1, 5);
        deferred.framebuffer.setUpdateInProgress(true);
        assertNull(deferred.presentation.capture(1, true));
        assertEquals(1, deferred.metrics.timings().snapshot(false).pixels().deferredCaptures());
        deferred.framebuffer.setUpdateInProgress(false);
        deferred.presentation.updateFinished(1, true);
        deferred.presentation.updateFinished(0, false);
        assertEquals(List.of(true), deferred.signals);

        var legacy = new Fixture(false);
        legacy.resize(16, 16);
        legacy.framebuffer.markValid(0, 0, 16, 16);
        legacy.framebuffer.setUpdateInProgress(true);
        assertTrue(legacy.presentation.requestSnapshot(1, owner(4)));
        assertNull(legacy.delivered);
        legacy.framebuffer.setUpdateInProgress(false);
        assertEquals(owner(4), legacy.presentation.takeLegacySnapshot().identity());
    }

    @Test public void legacySnapshotUsesIsolatedStorageAndOnlyQueuesWhileTheOwnerIsStillLive() throws Exception {
        var f = new Fixture(false);
        assertFalse(f.presentation.deferred());
        f.resize(16, 16);
        assertNull(f.presentation.capture(1, false));
        assertFalse(f.presentation.requestSnapshot(1, null));
        f.framebuffer.markValid(0, 0, 16, 16);
        f.commitPixel(1, 17);
        assertTrue(f.presentation.requestSnapshot(1, owner(2)));
        assertTrue(f.owned);
        assertNotSame(f.framebuffer.pixels(), f.delivered);
        assertEquals(17, f.delivered[0]);

        f.withLockedFramebuffer(() -> {
            Thread.currentThread().interrupt();
            try {
                assertFalse(f.presentation.requestSnapshot(1, null));
                assertTrue(Thread.currentThread().isInterrupted());
            } finally {
                Thread.interrupted();
            }
            assertTrue(f.presentation.requestSnapshot(1, owner(3)));
            f.availabilityChecks = 1;
            assertFalse(f.presentation.requestSnapshot(1, owner(4)));
            f.availabilityChecks = Long.MAX_VALUE;
        });
        assertEquals(owner(3), f.presentation.takeLegacySnapshot().identity());
        assertNull(f.presentation.takeLegacySnapshot());
        f.availabilityChecks = 1;
        assertFalse(f.presentation.requestSnapshot(1, null));
        f.presentation.close();
    }

    private static OperationIdentity owner(long token) {
        return OperationIdentity.of(1, 1, 1, 0, 1, token, OperationType.LOCAL_SNAPSHOT);
    }

    private static final class Fixture implements DesktopEvents {
        final boolean deferred;
        final AtomicLong clock = new AtomicLong(1);
        final FramebufferState framebuffer = new FramebufferState();
        final FramePipelineProgress pipeline = new FramePipelineProgress(1, clock::get);
        final SessionMetrics metrics = new SessionMetrics(clock::get);
        final FramebufferPresentation presentation;
        final List<Boolean> signals = new ArrayList<>();
        boolean available = true, owned;
        long availabilityChecks = Long.MAX_VALUE;
        int[] delivered;

        Fixture(boolean deferred) {
            this.deferred = deferred;
            presentation = new FramebufferPresentation(framebuffer, this, pipeline, metrics,
                    () -> available && availabilityChecks-- > 0);
        }

        void resize(int w, int h) throws Exception {
            long gen = framebuffer.resize(w, h);
            pipeline.recordGenerationChanged(gen, clock.incrementAndGet());
            presentation.reset(gen, w, h);
        }

        boolean commitPixel(long sequence, int color) {
            framebuffer.pixels()[0] = color;
            long now = clock.incrementAndGet();
            presentation.mark(new DecodeResult(EncodingId.RAW, 0, 0, 1, 1, 2, 0, 0, 2), now);
            while (framebuffer.sequence() < sequence) framebuffer.nextSequence();
            var meta = FrameMetadata.trusted(1, framebuffer.generation(), sequence, now, now, true, false, true, 0);
            return presentation.commit(meta, null, framebuffer.pixels());
        }

        void withLockedFramebuffer(Runnable test) throws Exception {
            var locked = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            Thread reader = new Thread(() -> {
                framebuffer.lock();
                locked.countDown();
                try {
                    release.await(3, TimeUnit.SECONDS);
                } catch (InterruptedException ending) {
                    Thread.currentThread().interrupt();
                } finally {
                    framebuffer.unlock();
                }
            });
            reader.start();
            try {
                assertTrue(locked.await(1, TimeUnit.SECONDS));
                test.run();
            } finally {
                release.countDown();
                reader.join(3_000);
            }
        }

        @Override public boolean usesFrameCapture() { return deferred; }
        @Override public void onFrameAvailable(long generation, boolean priority) { signals.add(priority); }
        @Override public void onConnected(String desktop, int w, int h) { }
        @Override public void onFrame(int w, int h, int[] pixels) { }
        @Override public void onError(BusinessException error) { }
        @Override public void onDisconnected() { }
        @Override public void onDiagnostic(LogLevel level, String message) { }
        @Override public void onValidatedFrame(FrameMetadata frame, int w, int h, List<FrameRegion> regions,
                                               int[] pixels, boolean owned) {
            delivered = pixels;
            this.owned = owned;
        }
    }
}
