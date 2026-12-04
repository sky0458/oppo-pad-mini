package io.github.externalvnc.common;

/**
 * Strongly-typed lifecycle event emitted by mid-session {@code SetEncodings} transitions (FR-03, FR-09).
 * Replaces string-driven state parsing across the Repo -> Service -> Domain boundary.
 */
public record EncodingSwitchEvent(
        long switchToken,
        long switchGeneration,
        Phase phase,
        EncodingMode priorMode,
        EncodingMode targetMode,
        boolean effective,
        boolean serverIgnored,
        Reason reason) {

    public enum Phase {
        REQUESTED,
        WAITING_SAFE_BOUNDARY,
        QUEUED,
        SENDING,
        CANCEL_PENDING,
        WAITING_TARGET_PIXELS,
        WAITING_FRAME_APPLY,
        EFFECTIVE,
        ROLLBACK_REQUESTED,
        ROLLBACK_QUEUED,
        ROLLBACK_SENDING,
        ROLLBACK_VERIFYING,
        ROLLBACK_UNCONFIRMED,
        ROLLBACK_FAILED,
        SEND_OUTCOME_UNKNOWN,
        FAILED,
        CANCELLED
    }

    public enum Reason {
        NONE,
        REQUESTED,
        BOUNDARY_READY,
        QUEUED,
        SENDING,
        FLUSHED,
        TARGET_PIXELS_OBSERVED,
        VERIFIED_EFFECTIVE,
        BOUNDARY_TIMEOUT,
        QUEUE_TIMEOUT,
        SEND_TIMEOUT,
        SEND_REJECTED,
        SEND_FAILED,
        SERVER_IGNORED,
        VERIFY_TIMEOUT,
        APPLY_TIMEOUT,
        ROLLBACK_TIMEOUT,
        ROLLBACK_FLUSHED,
        ROLLBACK_OBSERVED,
        ROLLBACK_REJECTED,
        ROLLBACK_SEND_FAILED,
        TOTAL_CEILING_TIMEOUT,
        CANCELLED_PREEMPT,
        CANCELLED_USER,
        CANCELLED_DISCONNECT
    }

    public EncodingSwitchEvent {
        phase = phase == null ? Phase.FAILED : phase;
        reason = reason == null ? Reason.NONE : reason;
    }

    public boolean isTerminal() {
        return switch (phase) {
            case EFFECTIVE, FAILED, CANCELLED, ROLLBACK_UNCONFIRMED, ROLLBACK_FAILED, SEND_OUTCOME_UNKNOWN -> true;
            default -> false;
        };
    }
}
