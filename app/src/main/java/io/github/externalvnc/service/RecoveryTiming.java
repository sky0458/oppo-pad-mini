package io.github.externalvnc.service;

import io.github.externalvnc.common.FramePipelineProgress;
import io.github.externalvnc.common.LogLevel;
import io.github.externalvnc.common.OperationIdentity;
import java.util.concurrent.TimeUnit;

/** Low-frequency, owner-correlated L3 timing evidence; never consulted by recovery policy. */
final class RecoveryTiming {
    private RecoveryTiming() { }

    static void log(FrameRecoveryActions actions, OperationIdentity owner, String event,
                    long admittedAt, long sendingAt, long flushedAt, long verifyingAt,
                    long pixelAt, long eventAt, FramePipelineProgress.Snapshot progress) {
        if (owner == null) return;
        actions.log(LogLevel.DEBUG, "FRAME_RECOVERY_TIMING",
                "schema=1 event=" + event
                        + " logical=" + owner.session().logicalSessionId()
                        + " epoch=" + owner.session().transportEpoch()
                        + " gen=" + owner.frame().frameGeneration()
                        + " token=" + owner.operationToken()
                        + " admittedNs=" + admittedAt + " sendingNs=" + sendingAt
                        + " flushedNs=" + flushedAt + " pixelNs=" + pixelAt
                        + " verifyingNs=" + verifyingAt + " eventNs=" + eventAt
                        + " admissionToSendMs=" + elapsedMs(admittedAt, sendingAt)
                        + " sendToFlushMs=" + elapsedMs(sendingAt, flushedAt)
                        + " flushToPixelMs=" + elapsedMs(flushedAt, pixelAt)
                        + " sendToPixelMs=" + elapsedMs(sendingAt, pixelAt)
                        + " pixelToEventMs=" + elapsedMs(pixelAt, eventAt)
                        + " admissionToEventMs=" + elapsedMs(admittedAt, eventAt)
                        + " verifyAgeMs=" + elapsedMs(verifyingAt, eventAt)
                        + sourceEvidence(owner, progress));
    }

    private static String sourceEvidence(OperationIdentity owner, FramePipelineProgress.Snapshot p) {
        if (p == null || !owner.matchesEpochAndGeneration(p.epoch(), p.generation())) {
            return " snapshot=unavailable";
        }
        return " snapshot=matched snapshotNs=" + p.capturedAtNs()
                + " readAgeMs=" + p.ageMs(p.lastNetReadNs())
                + " protocolAgeMs=" + p.ageMs(p.lastProtocolMsgNs())
                + " decodeAgeMs=" + p.ageMs(p.lastValidPixelDecodeNs())
                + " pixelEvidenceAgeMs=" + p.ageMs(p.lastActualPixelChangeNs())
                + " readBlockedAgeMs=" + p.ageMs(p.readBlockedSinceNs())
                + " writeBlockedAgeMs=" + p.ageMs(p.writeBlockedSinceNs())
                + " messageAgeMs=" + p.ageMs(p.currentMsgStartNs())
                + " nativeCommitSourceSeq=" + p.nativePixelCommitSourceSequence()
                + " nativeCommitFrameSeq=" + p.nativePixelCommitFrameSequence()
                + " nativeCommitDecodedNs=" + p.nativePixelCommitDecodedNs()
                + " nativeCommitNs=" + p.nativePixelCommitNs()
                + " nativeCommitAgeMs=" + p.ageMs(p.nativePixelCommitNs())
                + " nativeDecodeToCommitMs=" + elapsedMs(p.nativePixelCommitDecodedNs(), p.nativePixelCommitNs())
                + " framebufferComplete=" + p.framebufferComplete()
                + " trustedSeq=" + p.latestValidFrameSequence()
                + " publishedSeq=" + p.publishedSequence()
                + " appliedSeq=" + p.appliedSequence()
                + " drawnSeq=" + p.drawnSequence();
    }

    /** Unknown or reordered observations are not zero latency. */
    private static long elapsedMs(long start, long end) {
        return start <= 0L || end < start ? -1L : TimeUnit.NANOSECONDS.toMillis(end - start);
    }
}
