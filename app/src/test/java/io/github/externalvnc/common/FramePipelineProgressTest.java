package io.github.externalvnc.common;

import java.util.concurrent.atomic.AtomicLong;
import org.junit.Test;
import static org.junit.Assert.*;

/** Verifies FR-01 end-to-end FramePipelineProgress monotonic tracking and epoch/generation isolation. */
public class FramePipelineProgressTest {
    private static final long MS = 1_000_000L;

    @Test public void nativeCommitIsSeparateFromDecodePublicationAndOutputRebuild() {
        var p = new FramePipelineProgress(7, () -> 200 * MS);
        p.recordGenerationChanged(1, 10 * MS);
        p.recordValidPixelDecoded(20 * MS, true, true);
        assertEquals(0L, p.snapshot().nativePixelCommitNs());
        p.recordNativeFrameCommitted(FrameMetadata.trusted(7, 1, 5, 20 * MS, 30 * MS,
                true, false, true, 0), 3);
        var committed = p.snapshot();
        assertEquals(3L, committed.nativePixelCommitSourceSequence());
        assertEquals(5L, committed.nativePixelCommitFrameSequence());
        assertEquals(20 * MS, committed.nativePixelCommitDecodedNs());
        assertEquals(30 * MS, committed.nativePixelCommitNs());
        assertEquals(0L, committed.publishedSequence());
        assertEquals(30 * MS, committed.lastCompleteSeedNs());
        p.recordValidatedFramePublished(1, 8, true, 40 * MS);
        p.recordFrameDrawn(1, 8, 50 * MS);
        p.resetOutputSequences(60 * MS);
        p.recordNativeFrameCommitted(FrameMetadata.trusted(7, 1, 9, 0, 70 * MS,
                true, false, false, 0), 4);
        assertEquals(9L, p.snapshot().latestValidFrameSequence());
        assertEquals(3L, p.snapshot().nativePixelCommitSourceSequence());
        assertEquals(30 * MS, p.snapshot().nativePixelCommitNs());
        p.recordNativeFrameCommitted(FrameMetadata.trusted(7, 1, 5, 19 * MS, 80 * MS,
                true, false, true, 0), 3);
        assertEquals(30 * MS, p.snapshot().nativePixelCommitNs());
        p.recordNativeFrameCommitted(FrameMetadata.trusted(7, 1, 10, 85 * MS, 90 * MS,
                true, false, true, 0), 5);
        assertEquals(5L, p.snapshot().nativePixelCommitSourceSequence());
        assertEquals(90 * MS, p.snapshot().nativePixelCommitNs());
    }

    @Test public void nativeCommitEvidenceIsFencedByTransportAndGeometry() {
        var p = new FramePipelineProgress(7, () -> 200 * MS);
        p.recordGenerationChanged(1, 10 * MS);
        p.recordNativeFrameCommitted(FrameMetadata.trusted(7, 1, 1, 20 * MS, 30 * MS,
                true, false, true, 0), 1);
        p.recordGenerationChanged(2, 40 * MS);
        p.recordNativeFrameCommitted(FrameMetadata.trusted(7, 1, 100, 50 * MS, 60 * MS,
                true, false, true, 0), 100);
        p.recordNativeFrameCommitted(FrameMetadata.trusted(6, 2, 100, 50 * MS, 60 * MS,
                true, false, true, 0), 100);
        assertEquals(0L, p.snapshot().nativePixelCommitSourceSequence());
        assertEquals(0L, p.snapshot().nativePixelCommitFrameSequence());
        assertEquals(0L, p.snapshot().nativePixelCommitDecodedNs());
        assertEquals(0L, p.snapshot().nativePixelCommitNs());
        assertFalse(p.snapshot().framebufferComplete());
        p.recordNativeFrameCommitted(FrameMetadata.trusted(7, 2, 1, 70 * MS, 80 * MS,
                true, false, true, 0), 1);
        p.recordFramebufferTainted();
        assertFalse(p.snapshot().framebufferComplete());
        assertEquals(80 * MS, p.snapshot().nativePixelCommitNs()); // history, not present trust
    }

    @Test public void tracksAllPipelineStagesAndIsolatesSequencesByGeneration() {
        AtomicLong clock = new AtomicLong(1000L * MS);
        FramePipelineProgress progress = new FramePipelineProgress(7L, clock::get);
        progress.setServerPush(true);

        progress.recordSocketState(1000L * MS, 1005L * MS, 0L, 0L);
        progress.recordMessageStarted(1010L * MS);
        progress.recordGenerationChanged(1L, 1012L * MS);
        progress.recordObservedEncoding("ARD MVS (1011)");
        progress.recordMvsStateUpdate(1015L * MS);

        // MVS quantization update must NOT mark valid pixels or actual pixel changes.
        FramePipelineProgress.Snapshot afterQuant = progress.snapshot(1020L * MS);
        assertEquals(7L, afterQuant.epoch());
        assertEquals(1L, afterQuant.generation());
        assertTrue(afterQuant.serverPush());
        assertEquals(1015L * MS, afterQuant.lastMvsStateUpdateNs());
        assertEquals(0L, afterQuant.lastValidPixelDecodeNs());
        assertEquals(0L, afterQuant.lastActualPixelChangeNs());
        assertEquals(0L, afterQuant.lastMvsPixelUpdateNs());
        assertFalse(afterQuant.framebufferComplete());

        // Real MVS pixel update + full publish -> enqueue -> apply -> draw.
        progress.recordValidPixelDecoded(1030L * MS, true, true);
        progress.recordValidatedFramePublished(1L, 5L, true, 1035L * MS);
        assertEquals(1035L * MS, progress.snapshot(1036L * MS).publishLagSinceNs());
        progress.recordProtocolMessageCompleted(1036L * MS, true);
        progress.recordFrameEnqueued(1L, 5L, 1, 1037L * MS, 1037L * MS);
        assertEquals(0L, progress.snapshot(1038L * MS).publishLagSinceNs());
        assertEquals(1037L * MS, progress.snapshot(1038L * MS).applyLagSinceNs());
        // Additional enqueued frames while apply is stalled keep the original lag-start timestamp.
        progress.recordValidatedFramePublished(1L, 6L, true, 1040L * MS);
        progress.recordFrameEnqueued(1L, 6L, 2, 1037L * MS, 1041L * MS);
        assertEquals(1037L * MS, progress.snapshot(1042L * MS).applyLagSinceNs());
        progress.recordFrameApplied(1L, 5L, 1045L * MS);
        assertEquals(1045L * MS, progress.snapshot(1046L * MS).drawLagSinceNs());
        progress.recordFrameApplied(1L, 6L, 1047L * MS);
        assertEquals(0L, progress.snapshot(1048L * MS).applyLagSinceNs());
        assertEquals(1045L * MS, progress.snapshot(1048L * MS).drawLagSinceNs());
        progress.recordFrameDrawn(1L, 6L, 1050L * MS);
        assertEquals(0L, progress.snapshot(1051L * MS).drawLagSinceNs());
        progress.recordOutputState(FramePipelineProgress.OutputType.HDMI, 2L, true, false, 1052L * MS);
        progress.recordMeaningfulInputAccepted(FramePipelineProgress.InputKind.CLICK, 1060L * MS);
        progress.recordMeaningfulInputSent(FramePipelineProgress.InputKind.CLICK, 1062L * MS);

        FramePipelineProgress.Snapshot snap = progress.snapshot(1100L * MS);
        assertTrue(snap.framebufferComplete());
        assertEquals(1035L * MS, snap.lastCompleteSeedNs());
        assertEquals(6L, snap.latestValidFrameSequence());
        assertEquals(6L, snap.publishedSequence());
        assertEquals(6L, snap.enqueuedSequence());
        assertEquals(6L, snap.appliedSequence());
        assertEquals(6L, snap.drawnSequence());
        assertEquals(FramePipelineProgress.OutputType.HDMI, snap.outputType());
        assertEquals(2L, snap.outputGeneration());
        assertTrue(snap.outputVisible());
        assertEquals(FramePipelineProgress.InputKind.CLICK, snap.lastMeaningfulInputKind());
        assertEquals(1062L * MS, snap.lastMeaningfulInputSentNs());
        assertEquals(0L, snap.currentMsgStartNs());
        assertEquals(70L, snap.ageMs(snap.lastValidPixelDecodeNs()));

        // Stale generation callbacks must be ignored after generation advances.
        progress.recordGenerationChanged(2L, 1200L * MS);
        progress.recordValidatedFramePublished(1L, 7L, true, 1210L * MS);
        progress.recordFrameEnqueued(1L, 7L, 1, 1211L * MS, 1211L * MS);
        progress.recordFrameApplied(1L, 7L, 1212L * MS);
        progress.recordFrameDrawn(1L, 7L, 1213L * MS);

        FramePipelineProgress.Snapshot afterGen2 = progress.snapshot(1220L * MS);
        assertEquals(2L, afterGen2.generation());
        assertFalse(afterGen2.framebufferComplete());
        assertEquals(0L, afterGen2.publishedSequence());
        assertEquals(0L, afterGen2.enqueuedSequence());
        assertEquals(0L, afterGen2.appliedSequence());
        assertEquals(0L, afterGen2.drawnSequence());
    }

    @Test public void noDamageSuppressionRequiresStableTrustedPushAndNoOutstandingRefresh() {
        FramePipelineProgress p = new FramePipelineProgress(7, () -> 100 * MS);
        p.recordGenerationChanged(1, MS);
        p.setServerPush(true);
        p.recordOutputState(FramePipelineProgress.OutputType.HDMI, 3, true, false, 2 * MS);
        assertFalse(p.maySkipNativeNoDamage());
        p.recordNativeFrameCommitted(FrameMetadata.trusted(7, 1, 1, 3 * MS, 4 * MS,
                true, false, true, 0), 1);
        p.recordFrameDrawn(1, 1, 5 * MS);
        assertTrue(p.maySkipNativeNoDamage());
        p.recordNativeFrameCommitted(FrameMetadata.trusted(7, 1, 2, 6 * MS, 7 * MS,
                true, false, true, 0), 2, false);
        assertEquals(1, p.snapshot().nativePixelCommitSourceSequence());
        assertEquals(2, p.snapshot().latestValidFrameSequence());
        p.recordRefreshSent(8 * MS);
        assertFalse(p.maySkipNativeNoDamage());
        p.recordFrameDrawn(1, 2, 9 * MS);
        assertFalse(p.maySkipNativeNoDamage());
        p.recordNativeFrameCommitted(FrameMetadata.trusted(7, 1, 3, 9 * MS, 10 * MS,
                true, false, true, 0), 3);
        assertFalse(p.maySkipNativeNoDamage());
        p.recordFrameDrawn(1, 3, 10 * MS);
        assertTrue(p.maySkipNativeNoDamage());
        p.recordOutputState(FramePipelineProgress.OutputType.HDMI, 4, true, true, 10 * MS);
        assertFalse(p.maySkipNativeNoDamage());
        p.setServerPush(false);
        p.recordOutputState(FramePipelineProgress.OutputType.HDMI, 4, true, false, 11 * MS);
        assertFalse(p.maySkipNativeNoDamage());
    }


    @Test public void unansweredBurstSurvivesRepeatedInputButNotOutputRetirement() {
        var p = new FramePipelineProgress(7, () -> 10000 * MS);
        p.recordGenerationChanged(1, MS);
        p.recordOutputState(FramePipelineProgress.OutputType.HDMI, 3, true, false, 2 * MS);
        p.recordMeaningfulInputSent(FramePipelineProgress.InputKind.KEY, 100 * MS);
        p.recordMeaningfulInputSent(FramePipelineProgress.InputKind.KEY, 300 * MS);
        p.recordValidPixelDecoded(350 * MS, false, true);
        assertEquals(100 * MS, p.snapshot().oldestUnansweredInputNs());
        p.recordValidPixelDecoded(400 * MS, true, true);
        assertEquals(0L, p.snapshot().oldestUnansweredInputNs());
        p.recordMeaningfulInputSent(FramePipelineProgress.InputKind.KEY, 500 * MS);
        assertEquals(500 * MS, p.snapshot().oldestUnansweredInputNs());
        p.recordOutputVisible(false, 600 * MS);
        assertEquals(0L, p.snapshot().oldestUnansweredInputNs());
        p.recordMeaningfulInputSent(FramePipelineProgress.InputKind.KEY, 700 * MS);
        p.recordOutputVisible(true, 800 * MS);
        assertEquals(0L, p.snapshot().oldestUnansweredInputNs());
        p.recordMeaningfulInputSent(FramePipelineProgress.InputKind.KEY, 900 * MS);
        p.recordGenerationChanged(2, 1000 * MS);
        assertEquals(0L, p.snapshot().oldestUnansweredInputNs());
    }

}
