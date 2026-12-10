package io.github.externalvnc.repo.manager.rfb;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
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
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.Test;

public class FramebufferPresentationTest {
    @Test public void nativeCodecReservationRequiresDeferredOwnershipAndIsReleasedWithReader() throws Exception {
        var legacy = new Fixture(false);
        assertFalse(legacy.presentation.reserveCodecScratch(4096));
        var f = new Fixture(true);
        f.resize(64, 64);
        assertTrue(f.presentation.reserveCodecScratch(4096));
        assertFalse(f.presentation.reserveCodecScratch(4096));
        f.presentation.close();
        f.presentation.readerStopped();
        assertFalse(f.presentation.reserveCodecScratch(4096));
    }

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

    @Test public void retirementBetweenSnapshotChecksCannotEnqueueAnOwnedSnapshot() throws Exception {
        var f = new Fixture(true);
        f.resize(64, 64);
        f.framebuffer.markValid(0, 0, 64, 64);
        f.commitPixel(1, 7);
        f.availabilityChecks = 1;
        assertFalse(f.presentation.requestSnapshot(1, owner(3)));
        assertTrue(f.signals.isEmpty());
    }

    @Test public void finalDamageSurvivesExhaustedTimersUntilTheReaderLeavesItsTransaction() throws Exception {
        var f = new Fixture(true);
        f.resize(16, 16);
        f.framebuffer.markValid(0, 0, 16, 16);
        f.commitPixel(1, 7);
        f.presentation.capture(1, true).finish(true);
        f.commitPixel(2, 29);
        f.uncommitted = true;
        for (int retry = 0; retry < 3; retry++) {
            assertNull(f.presentation.capture(1, false));
            f.timers.remove().run();
        }
        assertNull(f.presentation.capture(1, false));
        assertTrue(f.timers.isEmpty());
        f.uncommitted = false;
        f.presentation.updateFinished(0, false);
        assertEquals(4, f.signals.size());
        var delivered = f.presentation.capture(1, false);
        assertEquals(29, delivered.regions().get(0).argb[0]);
        delivered.finish(true);
        assertNull(f.presentation.capture(1, false));
        assertTrue(f.timers.isEmpty());
    }

    @Test public void denseCaptureReusesAFullArrayWithoutASecondLockAcquisition() throws Exception {
        var f = new Fixture(true);
        f.resize(16, 16);
        f.framebuffer.markValid(0, 0, 16, 16);
        f.commitPixel(1, 7);
        var first = f.presentation.capture(1, true);
        first.finish(true);
        f.presentation.mark(new DecodeResult(EncodingId.RAW, 0, 0, 16, 16, 512, 0, 0, 256), 5);
        f.commitPixel(2, 29);
        long before = f.availabilityChecks;
        var delivered = f.presentation.capture(1, false);
        assertEquals(3, before - f.availabilityChecks);
        assertTrue(first.pixels() == delivered.pixels());
        assertEquals(29, delivered.pixels()[0]);
        delivered.finish(true);
        assertNull(f.presentation.capture(1, false));
        assertEquals(1, f.metrics.timings().snapshot(false).pixels().arrayAllocations());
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

    @Test public void replansGrowingDamageAndFallsBackOnceWithTheLatestCommittedPixels() throws Exception {
        var f = new Fixture(true);
        f.resize(64, 64);
        f.framebuffer.markValid(0, 0, 64, 64);
        f.commitPixel(1, 23);
        f.presentation.capture(1, true).finish(true);
        f.commitPixel(2, 29);
        long initialCheck = f.availabilityChecks;
        f.checkAvailability = () -> {
            if (f.availabilityChecks == initialCheck - 2) f.commitRun(3, 64, 64, 31);
            if (f.availabilityChecks == initialCheck - 3) f.commitRun(4, 128, 64, 37);
        };

        var latest = f.presentation.capture(1, false);
        assertEquals(4, latest.metadata().frameSequence());
        assertEquals(29, latest.pixels()[0]);
        assertEquals(31, latest.pixels()[64]);
        assertEquals(37, latest.pixels()[128]);
        latest.finish(true);
        assertNull(f.presentation.capture(1, false));
        var stats = f.metrics.timings().snapshot(false).pixels();
        assertEquals(2, stats.replans());
        assertEquals(1, stats.copies().stream().filter(copy -> copy.cause() == Cause.CONCURRENT_DAMAGE_FALLBACK)
                .findFirst().orElseThrow().count());
    }

    @Test public void smallConcurrentGrowthExtendsPreparedCaptureWithoutFullCopy() throws Exception {
        var f = new Fixture(true);
        f.resize(64, 64);
        f.framebuffer.markValid(0, 0, 64, 64);
        f.commitPixel(1, 23);
        f.presentation.capture(1, true).finish(true);
        f.commitPixel(2, 29);
        long initialCheck = f.availabilityChecks;
        f.checkAvailability = () -> {
            if (f.availabilityChecks == initialCheck - 2) f.commitPixel(3, 10, 31);
        };
        var latest = f.presentation.capture(1, false);
        assertNull(latest.pixels());
        assertEquals(3, latest.metadata().frameSequence());
        assertEquals(29, latest.regions().get(0).argb[latest.regions().get(0).offset]);
        assertEquals(31, latest.regions().get(1).argb[latest.regions().get(1).offset]);
        latest.finish(true);
        assertNull(f.presentation.capture(1, false));
        var stats = f.metrics.timings().snapshot(false).pixels();
        assertEquals(0, stats.replans());
        assertEquals(1, stats.copies().stream().filter(copy -> copy.cause() == Cause.CONCURRENT_DAMAGE_EXTENSION)
                .findFirst().orElseThrow().count());
    }

    @Test public void aPlanDeferredAfterReservationRestoresTheDamageBeforeSchedulingItsRetry() throws Exception {
        var f = new Fixture(true);
        f.resize(64, 64);
        f.framebuffer.markValid(0, 0, 64, 64);
        f.commitPixel(1, 23);
        f.presentation.capture(1, true).finish(true);
        f.commitPixel(2, 29);
        long firstCaptureCheck = f.availabilityChecks - 1;
        f.checkAvailability = () -> {
            if (f.availabilityChecks == firstCaptureCheck) f.uncommitted = true;
        };
        assertNull(f.presentation.capture(1, false));
        assertEquals(1, f.timers.size());
        assertEquals(1, f.metrics.timings().snapshot(false).pixels().deferredCaptures());
        f.uncommitted = false;
        f.timers.remove().run();
        var finalPixels = f.presentation.capture(1, false);
        assertEquals(29, finalPixels.regions().get(0).argb[0]);
        finalPixels.finish(true);
        assertNull(f.presentation.capture(1, false));
    }

    @Test public void losingTheTransportAfterTheLastCaptureCheckPreventsPublication() throws Exception {
        var f = new Fixture(true);
        f.resize(64, 64);
        f.framebuffer.markValid(0, 0, 64, 64);
        f.commitPixel(1, 23);
        f.presentation.capture(1, true).finish(true);
        long sequence = f.pipeline.snapshot().publishedSequence();
        f.commitPixel(2, 29);
        long lastCaptureCheck = f.availabilityChecks - 2;
        f.checkAvailability = () -> {
            if (f.availabilityChecks == lastCaptureCheck) f.available = false;
        };
        assertNull(f.presentation.capture(1, false));
        assertEquals(sequence, f.pipeline.snapshot().publishedSequence());
        assertTrue(f.signals.isEmpty());
        assertEquals(0, f.metrics.timings().snapshot(false).pixels().resources().leasedBytes());
    }

    @Test public void losingOutputDuringCopyKeepsTheFinalPixelsForTheNewOutput() throws Exception {
        var f = new Fixture(true);
        f.resize(64, 64);
        f.framebuffer.markValid(0, 0, 64, 64);
        f.commitPixel(1, 23);
        f.presentation.capture(1, true).finish(true);
        f.commitPixel(2, 29);
        long finalCopyCheck = f.availabilityChecks - 3;
        f.checkAvailability = () -> {
            if (f.availabilityChecks == finalCopyCheck)
                f.pipeline.recordOutputState(FramePipelineProgress.OutputType.HDMI, 2, true, false, f.clock.incrementAndGet());
        };
        assertNull(f.presentation.capture(1, false));
        var seed = f.presentation.capture(1, true);
        assertEquals(29, seed.pixels()[0]);
        seed.finish(true);
    }

    @Test public void overlappingOutputChangeAbortsAPlanWithoutConsumingItsDamage() throws Exception {
        var f = new Fixture(true);
        f.resize(64, 64);
        f.framebuffer.markValid(0, 0, 64, 64);
        f.commitPixel(1, 23);
        f.presentation.capture(1, true).finish(true);
        f.commitPixel(2, 29);
        long initialCheck = f.availabilityChecks;
        f.checkAvailability = () -> {
            if (f.availabilityChecks == initialCheck - 2)
                f.pipeline.recordOutputState(FramePipelineProgress.OutputType.HDMI, 2, true, false, f.clock.incrementAndGet());
        };
        assertNull(f.presentation.capture(1, false));
        var seed = f.presentation.capture(1, true);
        assertEquals(29, seed.pixels()[0]);
        seed.finish(true);
        assertNull(f.presentation.capture(1, false));
    }

    @Test public void closeAfterAvailabilityCheckFencesDamageMergeAndPublication() throws Exception {
        var f = new Fixture(true);
        f.resize(64, 64);
        f.framebuffer.markValid(0, 0, 64, 64);
        f.commitPixel(1, 23);
        f.presentation.capture(1, true).finish(true);
        long published = f.pipeline.snapshot().publishedSequence();
        f.commitPixel(2, 29);

        var checked = new CountDownLatch(1);
        var closed = new CountDownLatch(1);
        long finalCheck = f.availabilityChecks - 2;
        f.checkAvailability = () -> {
            if (f.availabilityChecks != finalCheck) return;
            checked.countDown();
            try {
                assertTrue(closed.await(3, TimeUnit.SECONDS));
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
                throw new AssertionError(error);
            }
        };
        var result = new FutureTask<>(() -> f.presentation.capture(1, false));
        var capture = new Thread(result, "capture-close-test");
        capture.start();
        try {
            assertTrue(checked.await(3, TimeUnit.SECONDS));
            f.available = false;
            f.presentation.close();
            f.presentation.close();
        } finally {
            closed.countDown();
        }
        assertNull(result.get(3, TimeUnit.SECONDS));
        assertEquals(published, f.pipeline.snapshot().publishedSequence());
        assertEquals(0, f.metrics.timings().snapshot(false).pixels().resources().leasedBytes());
    }

    @Test public void trimWakesDeferredCaptureAndLeavesTheCurrentPixelsAvailable() throws Exception {
        var f = new Fixture(true);
        assertEquals(BusinessException.Code.PROTOCOL_ERROR,
                assertThrows(BusinessException.class, () -> f.resize(0, 16)).code());
        f.resize(16, 16);
        f.framebuffer.markValid(0, 0, 16, 16);
        f.commitPixel(1, 17);
        f.presentation.trimBuffers();
        assertTrue(f.signals.isEmpty());
        f.uncommitted = true;
        assertNull(f.presentation.capture(1, true));
        f.uncommitted = false;
        f.presentation.trimBuffers();
        assertEquals(List.of(false), f.signals);
        var frame = f.presentation.capture(1, true);
        assertEquals(17, frame.pixels()[0]);
        frame.finish(true);
        new Fixture(false).presentation.trimBuffers();
    }

    @Test public void closeKeepsReaderStorageChargedUntilTheReaderStops() throws Exception {
        var f = new Fixture(true);
        f.resize(32, 32);
        var prepared = f.presentation.prepareResize(64, 32);
        f.available = false;
        f.presentation.close();
        f.presentation.updateFinished(0, false);
        assertThrows(java.io.InterruptedIOException.class, () -> f.presentation.install(prepared));
        var retired = f.metrics.timings().snapshot(false).pixels().resources();
        assertEquals(4096, retired.retiredBytes());
        assertEquals(8192, retired.reservedBytes());
        f.presentation.readerStopped();
        var released = f.metrics.timings().snapshot(false).pixels().resources();
        assertEquals(0, released.reservedBytes());
        assertEquals(0, released.retiredBytes());
    }

    @Test public void legacyPatchesFallBackWhenTheirGeometryOrCostIsUnsuitable() throws Exception {
        var f = new Fixture(false);
        f.resize(16, 16);
        f.framebuffer.markValid(0, 0, 16, 16);
        f.commitPixel(1, 17);
        var patch = new DecodeResult(EncodingId.RAW, 0, 0, 1, 1, 2, 0, 0, 2);
        var empty = DecodeResult.noPixelChange(EncodingId.ARD_MVS, 0, 0, 16, 16, 2, 0, 0, 4);
        var patches = new ArrayList<FrameRegion>();
        assertNull(f.presentation.appendLegacyPatches(patches, patch, false, 1));
        assertNull(f.presentation.appendLegacyPatches(patches, empty, true, 1));
        assertNull(f.presentation.appendLegacyPatches(patches, patch, true, 257));
        f.presentation.appendLegacyPatches(patches, patch, true, 1);
        assertEquals(17, patches.get(0).argb[0]);
        var many = java.util.Collections.nCopies(128, patches.get(0));
        assertNull(f.presentation.appendLegacyPatches(many, patch, true, 128));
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
        deferred.uncommitted = true;
        assertNull(deferred.presentation.capture(1, true));
        assertEquals(1, deferred.metrics.timings().snapshot(false).pixels().deferredCaptures());
        deferred.uncommitted = false;
        deferred.presentation.updateFinished(1, true);
        deferred.presentation.updateFinished(0, false);
        assertEquals(List.of(true), deferred.signals);

        var legacy = new Fixture(false);
        legacy.resize(16, 16);
        legacy.framebuffer.markValid(0, 0, 16, 16);
        legacy.uncommitted = true;
        assertTrue(legacy.presentation.requestSnapshot(1, owner(4)));
        assertNull(legacy.delivered);
        legacy.uncommitted = false;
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
        boolean uncommitted;
        final AtomicLong clock = new AtomicLong(1);
        final FramebufferState framebuffer = new FramebufferState(() -> uncommitted);
        final FramePipelineProgress pipeline = new FramePipelineProgress(1, clock::get);
        final SessionMetrics metrics = new SessionMetrics(clock::get);
        final FramebufferPresentation presentation;
        final List<Boolean> signals = new ArrayList<>();
        final java.util.ArrayDeque<Runnable> timers = new java.util.ArrayDeque<>();
        boolean available = true, owned;
        long availabilityChecks = Long.MAX_VALUE;
        Runnable checkAvailability = () -> { };
        int[] delivered;

        Fixture(boolean deferred) {
            this.deferred = deferred;
            presentation = new FramebufferPresentation(framebuffer, this, pipeline, metrics, () -> {
                boolean allows = available && availabilityChecks > 0;
                checkAvailability.run();
                if (allows) availabilityChecks--;
                return allows;
            }, timers::add);
        }

        void resize(int w, int h) throws Exception {
            long gen = presentation.install(presentation.prepareResize(w, h));
            pipeline.recordGenerationChanged(gen, clock.incrementAndGet());
        }

        boolean commitPixel(long sequence, int color) {
            return commitPixel(sequence, 0, color);
        }

        boolean commitPixel(long sequence, int x, int color) {
            return commitRun(sequence, x, 1, color);
        }

        boolean commitRun(long sequence, int start, int width, int color) {
            java.util.Arrays.fill(framebuffer.pixels(), start, start + width, color);
            long now = clock.incrementAndGet();
            int x = start % framebuffer.width(), y = start / framebuffer.width();
            presentation.mark(new DecodeResult(EncodingId.RAW, x, y, width, 1, 2, 0, 0, 2), now);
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
