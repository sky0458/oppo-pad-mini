package io.github.externalvnc.service;

import io.github.externalvnc.common.FramePipelineProgress;
import java.util.concurrent.TimeUnit;

/** Owned by FrameRecoveryController under its lock. Only retain timestamps and sequence numbers. */
final class RemoteRefreshEvidence {
    record Applied(long sequence, boolean baseline, long pixelAt, long appliedAt) { }

    long priorPixelNs, sentAt, flushedAtNs, verifyingSinceNs;
    boolean flushed, observed, requiresSeed;
    private Applied early, pending;
    private boolean repairSent;

    void reset(long prior, boolean needsSeed) {
        priorPixelNs = prior;
        requiresSeed = needsSeed;
        sentAt = flushedAtNs = verifyingSinceNs = 0;
        repairSent = observed = flushed = false;
        outputChanged();
    }

    void outputChanged() { early = pending = null; }

    void flush(long at) {
        flushed = true;
        flushedAtNs = at;
        if (sentAt == 0) sentAt = at;
    }

    void observe(long now) {
        observed = true;
        verifyingSinceNs = now;
    }

    void awaitDraw(long sequence, boolean baseline, long pixelAt, long now, boolean requireSend) {
        if (requiresSeed && !baseline) return;
        if (requireSend && (sentAt == 0 || pixelAt < sentAt)) return;
        // A draw may trail application by several frames during login. Keep
        // the first qualifying sequence until the current output catches up.
        if (pending == null || sequence < pending.sequence()) {
            pending = new Applied(sequence, baseline, pixelAt, now);
        }
    }

    Applied drawn(long sequence) {
        if (pending == null || sequence < pending.sequence()) return null;
        Applied applied = pending;
        pending = null;
        return applied;
    }

    void recordEarly(long sequence, boolean baseline, long pixelAt, long now) {
        if (sentAt <= 0 || pixelAt < sentAt || pixelAt <= priorPixelNs || requiresSeed && !baseline) return;
        if (early == null || sequence > early.sequence()) early = new Applied(sequence, baseline, pixelAt, now);
    }

    Applied takeEarly() {
        Applied applied = early;
        early = null;
        return applied;
    }

    boolean claimRepair(FramePipelineProgress.Snapshot p, long output, long now) {
        if (repairSent || !observed || now - verifyingSinceNs < TimeUnit.SECONDS.toNanos(1)) return false;
        if (!p.serverPush() || !p.framebufferComplete() || !p.outputVisible()
                || p.outputSwitching() || p.outputGeneration() != output) return false;
        long expected = Math.max(p.nativePixelCommitFrameSequence(), p.latestValidFrameSequence());
        if (p.lastDrawnNs() >= verifyingSinceNs && p.drawnSequence() >= expected) return false;
        repairSent = true;
        return true;
    }

    String timeout(long now, long startedAt, boolean largeMessage) {
        if (observed) {
            long limit = TimeUnit.MILLISECONDS.toNanos(FrameRecoveryController.L3_VERIFYING_TIMEOUT_MS);
            return verifyingSinceNs > 0 && now - verifyingSinceNs >= limit ? "L3_VERIFY_TIMED_OUT" : null;
        }
        if (largeMessage) return null;
        long elapsed = now - (flushed ? flushedAtNs : startedAt);
        long limit = flushed ? FrameRecoveryController.L3_TIMEOUT_MS : FrameRecoveryController.L3_UNFLUSHED_SAFETY_MS;
        return elapsed >= TimeUnit.MILLISECONDS.toNanos(limit) ? "L3_TIMED_OUT" : null;
    }
}
