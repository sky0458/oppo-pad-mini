package io.github.externalvnc.service;

import io.github.externalvnc.common.FramePipelineProgress;
import java.util.concurrent.TimeUnit;

/** Used under the recovery controller's monitor. Timeout receipts alone do not establish a stall. */
final class ManualRefreshHistory {
    private static final long WINDOW_NS = TimeUnit.SECONDS.toNanos(90);
    private long previousFailureNs;
    private long generation;
    private long trustedPixelAtNs;
    private boolean transportStalled;

    void reset() {
        previousFailureNs = 0;
        generation = 0;
        trustedPixelAtNs = 0;
        transportStalled = false;
    }

    void observe(FramePipelineProgress.Snapshot progress, boolean stalled) {
        transportStalled = stalled;
        long trustedPixels = progress.framebufferComplete() ? progress.lastValidPixelDecodeNs() : 0;
        if (generation != progress.generation() || trustedPixelAtNs < trustedPixels) {
            generation = progress.generation();
            trustedPixelAtNs = trustedPixels;
            previousFailureNs = 0;
        }
    }

    boolean timedOut(FramePipelineProgress.Snapshot progress, long now, long flushedAt, boolean sawPixels) {
        if (progress == null) return false;
        observe(progress, transportStalled);
        if (flushedAt <= 0 || sawPixels || progress.lastValidPixelDecodeNs() >= flushedAt) return false;
        long previous = previousFailureNs;
        previousFailureNs = now;
        return previous > 0 && now - previous <= WINDOW_NS
                && (transportStalled || unansweredInteraction(progress, previous));
    }

    private static boolean unansweredInteraction(FramePipelineProgress.Snapshot progress, long previousFailure) {
        long input = progress.lastMeaningfulInputSentNs();
        return input > progress.lastValidPixelDecodeNs() && input <= previousFailure
                && progress.currentMsgStartNs() == 0;
    }
}
