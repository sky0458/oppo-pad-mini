package io.github.externalvnc.common;

/** Immutable snapshot of frame health and tiered recovery state for UI and diagnostics (FR-09/FR-12). */
public record FrameRecoveryStatus(
        FrameHealthState healthState,
        FrameHealthReason healthReason,
        Phase phase,
        FrameRecoveryLevel activeLevel,
        Result lastResult,
        FrameRecoveryLevel lastLevel,
        int attemptInLevel,
        int totalRecoveries,
        long stateSinceNs,
        boolean manual) {

    public enum Phase {
        IDLE,
        DETECTED,
        RECOVERING,
        VERIFYING,
        SUCCEEDED,
        FAILED,
        EXHAUSTED,
        CANCELLED
    }

    public enum Result {
        NONE,
        SUCCEEDED,
        TIMED_OUT,
        FAILED,
        EXHAUSTED,
        CANCELLED
    }

    public static FrameRecoveryStatus initial() {
        return new FrameRecoveryStatus(
                FrameHealthState.WAITING_SEED,
                FrameHealthReason.WAITING_INITIAL_SEED,
                Phase.IDLE,
                FrameRecoveryLevel.NONE,
                Result.NONE,
                FrameRecoveryLevel.NONE,
                0,
                0,
                0L,
                false);
    }

    public boolean recovering() {
        return phase == Phase.RECOVERING || phase == Phase.VERIFYING;
    }

    public boolean exhausted() {
        return phase == Phase.EXHAUSTED || healthState == FrameHealthState.RECOVERY_EXHAUSTED;
    }
}
