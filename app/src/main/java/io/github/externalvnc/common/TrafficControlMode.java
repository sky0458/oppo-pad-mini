package io.github.externalvnc.common;

import java.util.Collections;
import java.util.EnumSet;
import java.util.Set;

/**
 * Pure-Java representation of the active traffic pacing mode and Apple Push capability verification
 * state (FR-05, FR-06).
 *
 * <p>Truthfully distinguishes standard RFB client-paced incremental mode from Apple Screen Sharing
 * default push and experimental (default-OFF) push throttling / request pacing / region modes.
 */
public final class TrafficControlMode {
    private TrafficControlMode() { }

    public enum PushMode {
        /** Standard RFB server: client drives incremental FramebufferUpdateRequest paced by FPS. */
        STANDARD_RFB,
        /** Apple Screen Sharing default push: 0x09 enabled=1, interval=0, full framebuffer. */
        DEFAULT_PUSH,
        /** Experimental (default-OFF): Apple 0x09 enabled=1 with non-zero intervalMs. */
        THROTTLED_PUSH,
        /** Experimental (default-OFF): Apple 0x09 enabled=0 + standard RFB incremental pacing. */
        REQUEST_PACED
    }

    /**
     * Capability verification level for Apple Push controls on the current server transport.
     * Loopback tests verify the state machine, while real macOS behavior must be verified per session.
     */
    public enum ApplePushCapability {
        UNKNOWN,
        DEFAULT_PUSH_ONLY,
        INTERVAL_CONTROL_VERIFIED,
        REQUEST_PACING_VERIFIED,
        REGION_CONTROL_VERIFIED,
        UNSUPPORTED
    }

    /** Truthful UI and protocol lifecycle phase for experimental Apple Push transitions (FR-06). */
    public enum VerificationPhase {
        IDLE,
        REQUESTED,
        WAITING_SEND,
        SENDING,
        CANCEL_PENDING,
        WAITING_VERIFY,
        EFFECTIVE,
        ROLLING_BACK,
        ROLLBACK_SENDING,
        ROLLBACK_UNCONFIRMED,
        SEND_OUTCOME_UNKNOWN,
        INCONCLUSIVE,
        UNSUPPORTED,
        FAILED,
        CANCELLED;

        public boolean applePushInFlight() {
            return switch (this) {
                case REQUESTED, WAITING_SEND, SENDING, CANCEL_PENDING, WAITING_VERIFY,
                        ROLLING_BACK, ROLLBACK_SENDING -> true;
                default -> false;
            };
        }

        public boolean applePushUncertain() {
            return this == ROLLBACK_UNCONFIRMED || this == SEND_OUTCOME_UNKNOWN;
        }
    }

    /** Distinguishes code/CI verification from live session observation and real-device acceptance. */
    public enum CapabilityVerificationLevel {
        UNKNOWN,
        IMPLEMENTED,
        AUTOMATION_VERIFIED,
        SESSION_OBSERVED,
        DEVICE_VERIFIED,
        UNSUPPORTED,
        FAILED
    }

    /** Immutable snapshot of Apple Push / RFB pacing state for UI, logging, and controllers. */
    public record ApplePushStatus(
            PushMode mode,
            boolean regionRestricted,
            int intervalMs,
            int regionX,
            int regionY,
            int regionWidth,
            int regionHeight,
            Set<ApplePushCapability> capabilities,
            boolean verifying,
            boolean rolledBack,
            String detail,
            VerificationPhase phase,
            PushMode effectiveMode,
            long revision) {

        public ApplePushStatus(PushMode mode, boolean regionRestricted, int intervalMs,
                               int regionX, int regionY, int regionWidth, int regionHeight,
                               Set<ApplePushCapability> capabilities, boolean verifying,
                               boolean rolledBack, String detail, VerificationPhase phase) {
            this(mode, regionRestricted, intervalMs, regionX, regionY, regionWidth, regionHeight,
                    capabilities, verifying, rolledBack, detail, phase,
                    phase == VerificationPhase.IDLE || phase == VerificationPhase.EFFECTIVE ? mode : null, 0L);
        }

        public ApplePushStatus(PushMode mode, boolean regionRestricted, int intervalMs,
                               int regionX, int regionY, int regionWidth, int regionHeight,
                               Set<ApplePushCapability> capabilities, boolean verifying,
                               boolean rolledBack, String detail) {
            this(mode, regionRestricted, intervalMs, regionX, regionY, regionWidth, regionHeight,
                    capabilities, verifying, rolledBack, detail,
                    verifying ? VerificationPhase.WAITING_VERIFY
                            : rolledBack ? VerificationPhase.UNSUPPORTED
                            : (mode == PushMode.THROTTLED_PUSH || mode == PushMode.REQUEST_PACED
                            || regionRestricted) ? VerificationPhase.EFFECTIVE
                            : VerificationPhase.IDLE);
        }

        public ApplePushStatus {
            mode = mode == null ? PushMode.STANDARD_RFB : mode;
            EnumSet<ApplePushCapability> snapshot = EnumSet.noneOf(ApplePushCapability.class);
            if (capabilities != null) snapshot.addAll(capabilities);
            capabilities = Collections.unmodifiableSet(snapshot);
            detail = detail == null ? "" : detail;
            phase = phase == null ? VerificationPhase.IDLE : phase;
        }

        public static ApplePushStatus standardRfb() {
            return new ApplePushStatus(PushMode.STANDARD_RFB, false, 0, 0, 0, 0, 0,
                    Collections.emptySet(), false, false, "", VerificationPhase.IDLE);
        }

        public static ApplePushStatus defaultPush(int width, int height) {
            return new ApplePushStatus(PushMode.DEFAULT_PUSH, false, 0, 0, 0,
                    Math.max(0, width), Math.max(0, height),
                    EnumSet.of(ApplePushCapability.DEFAULT_PUSH_ONLY), false, false, "",
                    VerificationPhase.IDLE);
        }

        public boolean isApplePush() {
            return mode != PushMode.STANDARD_RFB;
        }

        public boolean isTransitionInFlight() {
            return verifying || phase.applePushInFlight();
        }

        /** True only when a non-default Apple control mode is currently verified and active. */
        public boolean isEffectiveAppleControl() {
            if (isTransitionInFlight() || rolledBack || phase != VerificationPhase.EFFECTIVE) return false;
            return (mode == PushMode.THROTTLED_PUSH
                    && capabilities.contains(ApplePushCapability.INTERVAL_CONTROL_VERIFIED))
                    || (mode == PushMode.REQUEST_PACED
                    && capabilities.contains(ApplePushCapability.REQUEST_PACING_VERIFIED))
                    || (regionRestricted
                    && capabilities.contains(ApplePushCapability.REGION_CONTROL_VERIFIED));
        }
    }
}
