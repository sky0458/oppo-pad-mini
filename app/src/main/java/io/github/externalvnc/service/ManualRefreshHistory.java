package io.github.externalvnc.service;

import io.github.externalvnc.common.FramePipelineProgress;
import java.util.concurrent.TimeUnit;

/** Used under the recovery controller's monitor. Timeout receipts alone do not establish a stall. */
final class ManualRefreshHistory {
    private static final long WINDOW_NS = TimeUnit.SECONDS.toNanos(90);
    private long previousFailureNs;
    private long protocolAtFailureNs;
    private long generation;
    private long trustedPixelAtNs;
    private boolean transportStalled;
    private boolean reconnectRequired;

    void reset() {
        previousFailureNs = 0;
        protocolAtFailureNs = 0;
        generation = 0;
        trustedPixelAtNs = 0;
        transportStalled = reconnectRequired = false;
    }

    void observe(FramePipelineProgress.Snapshot progress, boolean stalled) {
        transportStalled = stalled;
        long trustedPixels = progress.framebufferComplete() ? progress.lastValidPixelDecodeNs() : 0;
        if (generation != progress.generation() || trustedPixelAtNs < trustedPixels) {
            generation = progress.generation();
            trustedPixelAtNs = trustedPixels;
            previousFailureNs = 0;
            reconnectRequired = false;
        }
    }

    boolean timedOut(FramePipelineProgress.Snapshot progress, long now, long flushedAt, boolean sawPixels) {
        if (progress == null) return false;
        observe(progress, transportStalled);
        if (flushedAt <= 0 || sawPixels || progress.lastValidPixelDecodeNs() >= flushedAt) return false;
        boolean corroborated = transportStalled || unansweredInteraction(progress);
        boolean consecutive = previousFailureNs > 0 && now - previousFailureNs <= WINDOW_NS;
        previousFailureNs = now;
        protocolAtFailureNs = progress.lastProtocolMsgNs();
        reconnectRequired = consecutive && corroborated;
        return reconnectRequired;
    }

    boolean reconnectRequired() { return reconnectRequired; }

    private boolean unansweredInteraction(FramePipelineProgress.Snapshot progress) {
        long input = progress.lastMeaningfulInputSentNs();
        return input > progress.lastValidPixelDecodeNs() && input <= previousFailureNs
                && progress.lastProtocolMsgNs() <= protocolAtFailureNs
                && progress.currentMsgStartNs() == 0;
    }
}
