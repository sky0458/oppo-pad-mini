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
            String detail) {

        public ApplePushStatus {
            mode = mode == null ? PushMode.STANDARD_RFB : mode;
            capabilities = capabilities == null || capabilities.isEmpty()
                    ? Collections.emptySet()
                    : Collections.unmodifiableSet(EnumSet.copyOf(capabilities));
            detail = detail == null ? "" : detail;
        }

        public static ApplePushStatus standardRfb() {
            return new ApplePushStatus(PushMode.STANDARD_RFB, false, 0, 0, 0, 0, 0,
                    Collections.emptySet(), false, false, "");
        }

        public static ApplePushStatus defaultPush(int width, int height) {
            return new ApplePushStatus(PushMode.DEFAULT_PUSH, false, 0, 0, 0,
                    Math.max(0, width), Math.max(0, height),
                    EnumSet.of(ApplePushCapability.DEFAULT_PUSH_ONLY), false, false, "");
        }

        public boolean isApplePush() {
            return mode != PushMode.STANDARD_RFB;
        }

        /** True only when a non-default Apple control mode is currently verified and active. */
        public boolean isEffectiveAppleControl() {
            if (verifying || rolledBack) return false;
            return (mode == PushMode.THROTTLED_PUSH
                    && capabilities.contains(ApplePushCapability.INTERVAL_CONTROL_VERIFIED))
                    || (mode == PushMode.REQUEST_PACED
                    && capabilities.contains(ApplePushCapability.REQUEST_PACING_VERIFIED))
                    || (regionRestricted
                    && capabilities.contains(ApplePushCapability.REGION_CONTROL_VERIFIED));
        }
    }
}
