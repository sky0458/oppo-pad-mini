package io.github.externalvnc.domain;

import io.github.externalvnc.common.FrameHealthReason;
import io.github.externalvnc.common.BoundedMessageProgress;
import io.github.externalvnc.common.FrameHealthState;
import io.github.externalvnc.common.FramePipelineProgress;
import java.util.concurrent.TimeUnit;

/**
 * Pure-Java independent frame pipeline health evaluator (FR-02 & FR-03).
 *
 * <p>Decouples frame-progress liveness from {@code TransportHealthWatchdog}. Evaluates immutable
 * {@link FramePipelineProgress.Snapshot} records using centralized monotonic thresholds, protecting
 * static desktops, backgrounded/switching outputs, MVS non-pixel updates, and actively streaming
 * large messages from false stall triggers.
 */
public final class FrameHealthMonitor {
    public record Config(
            long checkIntervalNs,
            long localStallWindowNs,
            long meaningfulInputWindowNs,
            long remoteRecoveryWindowNs,
            long networkStallTimeoutNs,
            long largeMessageSlowThresholdNs,
            long outputSwitchGraceNs,
            long seedWaitSuspectedNs,
            long currentFreshWindowNs) {
        public static final Config DEFAULT = new Config(
                TimeUnit.SECONDS.toNanos(1),
                TimeUnit.SECONDS.toNanos(3),
                TimeUnit.SECONDS.toNanos(5),
                TimeUnit.SECONDS.toNanos(10),
                TimeUnit.SECONDS.toNanos(15),
                TimeUnit.SECONDS.toNanos(60),
                TimeUnit.SECONDS.toNanos(2),
                TimeUnit.SECONDS.toNanos(10),
                TimeUnit.SECONDS.toNanos(5));
    }

    public record Observation(
            FramePipelineProgress.Snapshot progress,
            boolean connected,
            boolean recoveryActive,
            boolean recoveryExhausted,
            boolean transportStalled,
            boolean remoteProbeActive,
            long remoteProbeSentNs,
            long remoteProbePriorPixelNs,
            long waitingSeedSinceNs,
            long lastProbedInputSentNs) {
    }

    public record Assessment(
            FrameHealthState state,
            FrameHealthReason reason,
            boolean suggestRemoteProbe,
            long stalledDurationMs) {
    }

    private final Config config;

    public FrameHealthMonitor() {
        this(Config.DEFAULT);
    }

    public FrameHealthMonitor(Config config) {
        this.config = config == null ? Config.DEFAULT : config;
    }

    public Config config() { return config; }

    public Assessment evaluate(long nowNs, Observation obs) {
        if (obs == null || !obs.connected() || obs.progress() == null) {
            return new Assessment(FrameHealthState.WAITING_SEED, FrameHealthReason.WAITING_INITIAL_SEED, false, 0L);
        }
        FramePipelineProgress.Snapshot p = obs.progress();

        if (obs.transportStalled()) {
            return new Assessment(FrameHealthState.RECEIVE_STALLED, FrameHealthReason.TRANSPORT_STALLED, false, 0L);
        }
        if (obs.recoveryExhausted()) {
            return new Assessment(FrameHealthState.RECOVERY_EXHAUSTED, FrameHealthReason.BUDGET_EXHAUSTED, false, 0L);
        }
        if (obs.recoveryActive()) {
            return new Assessment(FrameHealthState.RECOVERING, FrameHealthReason.RECOVERY_ACTIVE, false, 0L);
        }

        boolean largeMessageActive = isLargeMessageActivelyReading(nowNs, p);
        if (largeMessageActive && expired(nowNs, p.currentMsgStartNs(), config.largeMessageSlowThresholdNs())) {
            return new Assessment(FrameHealthState.DECODE_SLOW, FrameHealthReason.LARGE_MESSAGE_READING,
                    false, durationMs(nowNs, p.currentMsgStartNs()));
        }

        // Background and output-switching suspension (FR-02 §5.8, UT-09, UT-10).
        if (!p.outputVisible()) {
            return new Assessment(FrameHealthState.SUSPENDED, FrameHealthReason.OUTPUT_BACKGROUNDED, false, 0L);
        }
        if (p.outputSwitching() || (p.outputChangedNs() > 0L
                && nowNs >= p.outputChangedNs()
                && nowNs - p.outputChangedNs() < config.outputSwitchGraceNs())) {
            return new Assessment(FrameHealthState.SUSPENDED, FrameHealthReason.OUTPUT_SWITCHING, false, 0L);
        }

        // Waiting for complete valid seed frame (FR-02, UT-06).
        if (!p.framebufferComplete()) {
            if (!largeMessageActive) {
                Assessment probe = assessRemoteProbe(nowNs, obs);
                if (probe != null && probe.state() == FrameHealthState.RECEIVE_STALLED) return probe;
            }
            if (!obs.remoteProbeActive() && !largeMessageActive
                    && expired(nowNs, obs.waitingSeedSinceNs(), config.seedWaitSuspectedNs())) {
                return new Assessment(FrameHealthState.SUSPECTED, FrameHealthReason.PIXEL_PROGRESS_MISSING,
                        true, durationMs(nowNs, obs.waitingSeedSinceNs()));
            }
            FrameHealthReason waitReason = largeMessageActive
                    ? FrameHealthReason.LARGE_MESSAGE_READING
                    : FrameHealthReason.WAITING_INITIAL_SEED;
            return new Assessment(FrameHealthState.WAITING_SEED, waitReason, false, 0L);
        }

        // Local pipeline lag detection (FR-03 §5.9, UT-04, UT-05): single pending frame is sufficient.
        Assessment presentation = assessPresentation(nowNs, p);
        if (presentation != null) return presentation;
        if (p.publishedSequence() > p.enqueuedSequence()) {
            long since = lagBaseline(p.publishLagSinceNs(), p.lastPublishedNs(), p.outputChangedNs());
            if (expired(nowNs, since, config.localStallWindowNs())) {
                return new Assessment(FrameHealthState.PUBLISH_STALLED, FrameHealthReason.PUBLISH_LAG,
                        false, durationMs(nowNs, since));
            }
        }
        if (p.enqueuedSequence() > p.appliedSequence()) {
            long since = lagBaseline(p.applyLagSinceNs(), p.lastEnqueuedNs(), p.outputChangedNs());
            if (expired(nowNs, since, config.localStallWindowNs())) {
                return new Assessment(FrameHealthState.APPLY_STALLED, FrameHealthReason.APPLY_LAG,
                        false, durationMs(nowNs, since));
            }
        }
        if (p.appliedSequence() > p.drawnSequence()) {
            long since = lagBaseline(p.drawLagSinceNs(), p.lastAppliedNs(), p.outputChangedNs());
            if (expired(nowNs, since, config.localStallWindowNs())) {
                return new Assessment(FrameHealthState.DRAW_STALLED, FrameHealthReason.DRAW_LAG,
                        false, durationMs(nowNs, since));
            }
        }

        // Active large message reading bytes: never falsely mark remote stall or re-probe (UT-08).
        if (largeMessageActive) {
            return new Assessment(FrameHealthState.CURRENT, FrameHealthReason.LARGE_MESSAGE_READING, false, 0L);
        }

        // Active remote probe evaluation (FR-03 §5.10, FR-06 §5.20): only real pixel progress confirms recovery.
        Assessment probe = assessRemoteProbe(nowNs, obs);
        if (probe != null) return probe;

        // Meaningful input unanswered -> SUSPECTED with at most one bounded probe per input burst (UT-02, UT-03, UT-06, UT-07).
        Assessment input = assessInput(nowNs, obs);
        if (input != null) return input;

        // Fresh pixel change vs normal static desktop (UT-01).
        if (p.lastActualPixelChangeNs() > 0L
                && nowNs >= p.lastActualPixelChangeNs()
                && nowNs - p.lastActualPixelChangeNs() < config.currentFreshWindowNs()) {
            return new Assessment(FrameHealthState.CURRENT, FrameHealthReason.NONE, false, 0L);
        }
        return new Assessment(FrameHealthState.IDLE, FrameHealthReason.STATIC_DESKTOP, false, 0L);
    }

    private Assessment assessInput(long nowNs, Observation obs) {
        FramePipelineProgress.Snapshot p = obs.progress();
        long oldest = p.oldestUnansweredInputNs();
        if (oldest <= obs.lastProbedInputSentNs()) return null;
        if (!expired(nowNs, oldest, inputWindow(p, oldest))) return null;
        return new Assessment(FrameHealthState.SUSPECTED, FrameHealthReason.UNANSWERED_MEANINGFUL_INPUT,
                true, durationMs(nowNs, oldest));
    }

    private long inputWindow(FramePipelineProgress.Snapshot p, long oldest) {
        // The first minute after a trusted Apple seed (including display
        // selection) is the login-sensitive window. One probe per burst;
        // steady state retains the normal configured observation interval.
        long seed = p.lastCompleteSeedNs();
        boolean startup = p.serverPush() && seed > 0 && oldest >= seed
                && oldest - seed < TimeUnit.SECONDS.toNanos(60);
        long inbound = Math.max(p.lastProtocolMsgNs(), p.lastNetReadNs());
        // Keepalives and empty Apple updates can continue while the lock screen is static.
        boolean waking = p.serverPush() && (quietBeforeInput(inbound, oldest)
                || quietBeforeInput(p.lastActualPixelChangeNs(), oldest));
        return startup || waking ? Math.min(config.meaningfulInputWindowNs(), TimeUnit.SECONDS.toNanos(1))
                : config.meaningfulInputWindowNs();
    }

    private static boolean quietBeforeInput(long at, long input) {
        return at > 0 && input - at >= TimeUnit.SECONDS.toNanos(30);
    }

    private Assessment assessRemoteProbe(long nowNs, Observation obs) {
        FramePipelineProgress.Snapshot p = obs.progress();
        long sentAt = obs.remoteProbeSentNs();
        if (!obs.remoteProbeActive() || sentAt <= 0L
                || p.lastActualPixelChangeNs() > obs.remoteProbePriorPixelNs()) return null;
        long duration = durationMs(nowNs, sentAt);
        if (!expired(nowNs, sentAt, config.remoteRecoveryWindowNs())) {
            return new Assessment(FrameHealthState.SUSPECTED, FrameHealthReason.PIXEL_PROGRESS_MISSING, false, duration);
        }
        FrameHealthReason reason = hasRecentNonPixelTraffic(p, sentAt)
                ? FrameHealthReason.NON_PIXEL_ONLY_TRAFFIC : FrameHealthReason.REMOTE_REFRESH_TIMED_OUT;
        return new Assessment(FrameHealthState.RECEIVE_STALLED, reason, false, duration);
    }

    private Assessment assessPresentation(long nowNs, FramePipelineProgress.Snapshot p) {
        // The Native trusted sequence also advances on no-damage commits.
        // Only the separate pixel-bearing delivery watermark requires a Post.
        long expected = p.nativePixelCommitSourceSequence() > 0
                ? p.nativePixelCommitFrameSequence() : p.latestValidFrameSequence();
        if (expected <= p.publishedSequence()
                || !expired(nowNs, p.presentationDueNs(), config.localStallWindowNs())) return null;
        if (isLargeMessageActivelyReading(nowNs, p)) return null;
        return new Assessment(FrameHealthState.PUBLISH_STALLED, FrameHealthReason.PUBLISH_LAG,
                false, durationMs(nowNs, p.presentationDueNs()));
    }

    private boolean isLargeMessageActivelyReading(long nowNs, FramePipelineProgress.Snapshot p) {
        return BoundedMessageProgress.hasRecentProgress(nowNs, p.currentMsgStartNs(), p.lastNetReadNs(),
                p.readBlockedSinceNs(), p.rectangle(), config.networkStallTimeoutNs(),
                BoundedMessageProgress.MIN_BYTES_PER_SEC);
    }

    private static boolean hasRecentNonPixelTraffic(FramePipelineProgress.Snapshot p, long sinceNs) {
        return p.lastProtocolMsgNs() > sinceNs
                || p.lastNetReadNs() > sinceNs
                || p.lastMvsStateUpdateNs() > sinceNs
                || p.lastFramebufferUpdateNs() > sinceNs;
    }

    private static long lagBaseline(long lagSinceNs, long upstreamNs, long outputChangedNs) {
        long base = lagSinceNs > 0L ? lagSinceNs : upstreamNs;
        return Math.max(base, outputChangedNs);
    }

    private static boolean expired(long nowNs, long sinceNs, long thresholdNs) {
        return sinceNs > 0L && nowNs >= sinceNs && nowNs - sinceNs >= thresholdNs;
    }

    private static long durationMs(long nowNs, long sinceNs) {
        return sinceNs <= 0L || nowNs <= sinceNs ? 0L : TimeUnit.NANOSECONDS.toMillis(nowNs - sinceNs);
    }
}
