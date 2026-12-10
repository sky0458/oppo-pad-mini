package io.github.externalvnc.domain;

import java.util.Arrays;
import io.github.externalvnc.common.FrameRate;
import io.github.externalvnc.common.QualitySettings;
import io.github.externalvnc.common.SessionMetrics.Sample;
import io.github.externalvnc.common.TransportProgress;

/** Evaluates each completed window once. The use case applies decisions to the current transport. */
public final class AdaptiveQualityController {
    public enum Stage { FIXED, WARMING_UP, IDLE, UNKNOWN, STABLE, DEGRADED, RECOVERING }
    public enum Reason { NONE, USER_CHANGED, LOCAL_RENDER_PRESSURE, RECEIVE_DECODE_PRESSURE,
        INPUT_BACKLOG, RECOVERY_PROBE, PROBE_REVERTED }
    public record Decision(int fps, Stage stage, Reason reason) { }

    private static final long SECOND = 1_000_000_000L;
    private static final int[] RATES = FrameRate.values();
    private final QualitySettings policy;
    private int fps, warmup, stressed, stable, highInput, collapses, probeFrom, probeFps, externalCapFps;
    private long changedAt, downAt, blockedUntil;
    private boolean adjusted, downshifted;

    public AdaptiveQualityController(QualitySettings policy, int startFps) {
        this.policy = policy;
        fps = policy.fixedFps() > 0 ? policy.fixedFps()
                : Math.max(policy.mode().minimumFps, Math.min(FrameRate.normalize(startFps), policy.cap()));
    }

    /**
     * Applies an external ceiling (e.g., soft traffic budget FPS cap) and synchronizes the internal
     * target FPS so the next evaluation does not snap back up or probe past the budget ceiling.
     */
    public void applyExternalFpsCap(int newFps, int capFps, long now) {
        if (policy.fixedFps() != 0) return;
        externalCapFps = capFps > 0 ? Math.max(policy.mode().minimumFps, Math.min(FrameRate.normalize(capFps), policy.cap())) : 0;
        if (newFps > 0) {
            fps = Math.max(policy.mode().minimumFps, Math.min(FrameRate.normalize(newFps), effectiveCap()));
            probeFrom = 0;
            stable = 0;
            stressed = 0;
            downAt = changedAt = now;
            adjusted = downshifted = true;
        }
    }

    /** Updates or clears the external FPS cap without forcing an immediate FPS change. */
    public void updateExternalFpsCap(int capFps) {
        if (policy.fixedFps() != 0) return;
        externalCapFps = capFps > 0 ? Math.max(policy.mode().minimumFps, Math.min(FrameRate.normalize(capFps), policy.cap())) : 0;
    }

    /** Clears any active external soft-budget FPS cap. */
    public void clearExternalFpsCap() {
        externalCapFps = 0;
    }

    public int effectiveCap() {
        return externalCapFps > 0 ? Math.min(policy.cap(), externalCapFps) : policy.cap();
    }

    public int currentFps() {
        return fps;
    }

    public Decision evaluate(Sample sample, TransportProgress progress, long now) {
        if (policy.fixedFps() != 0) return result(Stage.FIXED, Reason.NONE);
        if (sample.elapsedNs() == 0) return result(Stage.UNKNOWN, Reason.NONE);
        double period = 1000.0 / fps;
        boolean agePressure = sample.renderPeak() >= 3 && sample.peakRenderAgeMs() > Math.max(2 * period, 100);
        boolean render = agePressure || sample.collapsedFrames() > 0 || sample.applyP90Ms() > .7 * period;
        boolean ongoing = progress != null && progress.messageAgeMs() > Math.max(1.5 * period, 80)
                && sample.rxBytes() > 0;
        boolean decode = (sample.received() >= 3 || ongoing) && sample.receiveFps() < .7 * fps
                && (sample.decodeP90Ms() > Math.max(1.5 * period, 80) || ongoing);
        boolean queuedInput = sample.inputPeak() >= 64 || sample.inputAgeMs() > 150;
        if (sample.received() < 3 && !render && !ongoing && !queuedInput && sample.inputWaitP90Ms() <= 150)
            return result(sample.received() == 0 && sample.inputDepth() == 0 ? Stage.IDLE : Stage.UNKNOWN, Reason.NONE);

        warmup++;
        highInput = queuedInput ? highInput + 1 : 0;
        collapses = sample.collapsedFrames() > 0 ? collapses + 1 : 0;
        boolean input = sample.inputWaitP90Ms() > 150 || highInput >= 2;
        Reason reason = input ? Reason.INPUT_BACKLOG : render ? Reason.LOCAL_RENDER_PRESSURE
                : decode ? Reason.RECEIVE_DECODE_PRESSURE : Reason.NONE;
        if (reason != Reason.NONE) {
            stable = 0;
            stressed++;
            if (warmup >= 2 && stressed >= 2 && cooled(now)) {
                if (probeFrom > 0) {
                    fps = probeFrom;
                    probeFrom = 0;
                    blockedUntil = now + 30 * SECOND;
                    return down(now, Reason.PROBE_REVERTED);
                }
                int steps = highInput >= 2 || collapses >= 2 || (agePressure && sample.renderPeak() >= 4) ? 2 : 1;
                int lower = RATES[Math.max(0, Arrays.binarySearch(RATES, fps) - steps)];
                if (fps > policy.mode().minimumFps) {
                    fps = Math.max(policy.mode().minimumFps, lower);
                    return down(now, reason);
                }
            }
            return result(warmup < 2 ? Stage.WARMING_UP : Stage.DEGRADED, Reason.NONE);
        }
        stressed = 0;
        boolean stableEnough = sample.decodeP90Ms() >= 0 && sample.decodeP90Ms() < Math.max(1.5 * period, 80)
                && sample.applyP90Ms() >= 0 && sample.applyP90Ms() <= .7 * period
                && sample.renderDepth() <= 1 && !queuedInput;
        stable = stableEnough ? stable + 1 : 0;
        int cap = effectiveCap();
        if (stable >= 5) {
            probeFrom = 0;
            if (fps < cap && cooled(now) && (!downshifted || now - downAt >= 15 * SECOND)) {
                int idx = Arrays.binarySearch(RATES, fps);
                if (idx >= 0 && idx + 1 < RATES.length) {
                    int higher = RATES[idx + 1];
                    if (higher <= cap && (higher != probeFps || now >= blockedUntil)) {
                        probeFrom = fps;
                        probeFps = higher;
                        fps = higher;
                        stable = 0;
                        changedAt = now;
                        adjusted = true;
                        return result(Stage.RECOVERING, Reason.RECOVERY_PROBE);
                    }
                }
            }
        }
        return result(warmup < 2 ? Stage.WARMING_UP
                : probeFrom > 0 ? Stage.RECOVERING : Stage.STABLE, Reason.NONE);
    }

    private boolean cooled(long now) { return !adjusted || now - changedAt >= 4 * SECOND; }

    private Decision down(long now, Reason reason) {
        stressed = 0;
        downAt = changedAt = now;
        adjusted = downshifted = true;
        return result(Stage.DEGRADED, reason);
    }

    private Decision result(Stage stage, Reason reason) { return new Decision(fps, stage, reason); }
}
