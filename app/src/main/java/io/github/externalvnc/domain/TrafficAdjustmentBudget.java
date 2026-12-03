package io.github.externalvnc.domain;

import java.util.concurrent.TimeUnit;

/**
 * Pure-Java cooldown, single-flight action token, and control-transient exclusion budget (FR-08,
 * UT-34).
 *
 * <p>Guarantees that full-frame refresh bursts triggered by our own control actions (display switch,
 * encoding switch, Apple Push change, or manual refresh) never trigger a feedback-loop downgrade.
 */
public final class TrafficAdjustmentBudget {
    public static final long DEFAULT_NORMAL_COOLDOWN_NS = TimeUnit.SECONDS.toNanos(15);
    public static final long DEFAULT_ENCODING_COOLDOWN_NS = TimeUnit.SECONDS.toNanos(60);
    public static final long DEFAULT_TRANSIENT_EXCLUSION_NS = TimeUnit.SECONDS.toNanos(6);

    private final long normalCooldownNs;
    private final long encodingCooldownNs;
    private long actionToken;
    private long lastNormalActionNs;
    private long lastEncodingActionNs;
    private long controlTransientUntilNs;

    public TrafficAdjustmentBudget() {
        this(DEFAULT_NORMAL_COOLDOWN_NS, DEFAULT_ENCODING_COOLDOWN_NS);
    }

    public TrafficAdjustmentBudget(long normalCooldownNs, long encodingCooldownNs) {
        this.normalCooldownNs = Math.max(0L, normalCooldownNs);
        this.encodingCooldownNs = Math.max(0L, encodingCooldownNs);
    }

    public void reset() {
        lastNormalActionNs = 0L;
        lastEncodingActionNs = 0L;
        controlTransientUntilNs = 0L;
    }

    public long nextToken() {
        return ++actionToken;
    }

    public long currentToken() {
        return actionToken;
    }

    public boolean canAdjustNormal(long nowNs) {
        if (isInControlTransient(nowNs)) return false;
        return lastNormalActionNs == 0L || nowNs - lastNormalActionNs >= normalCooldownNs;
    }

    public boolean canAdjustEncoding(long nowNs) {
        if (isInControlTransient(nowNs)) return false;
        return lastEncodingActionNs == 0L || nowNs - lastEncodingActionNs >= encodingCooldownNs;
    }

    public boolean isInControlTransient(long nowNs) {
        return controlTransientUntilNs > 0L && nowNs < controlTransientUntilNs;
    }

    public void beginControlTransient(long nowNs, long durationNs) {
        long until = nowNs + Math.max(0L, durationNs);
        if (until > controlTransientUntilNs) {
            controlTransientUntilNs = until;
        }
    }

    public void beginControlTransient(long nowNs) {
        beginControlTransient(nowNs, DEFAULT_TRANSIENT_EXCLUSION_NS);
    }

    public void recordNormalAction(long nowNs) {
        lastNormalActionNs = nowNs;
    }

    public void recordEncodingAction(long nowNs) {
        lastNormalActionNs = nowNs;
        lastEncodingActionNs = nowNs;
    }

    public long normalCooldownNs() { return normalCooldownNs; }
    public long encodingCooldownNs() { return encodingCooldownNs; }
}
