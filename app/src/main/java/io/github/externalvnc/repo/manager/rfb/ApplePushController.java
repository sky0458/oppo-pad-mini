package io.github.externalvnc.repo.manager.rfb;

import io.github.externalvnc.common.TrafficControlMode.ApplePushCapability;
import io.github.externalvnc.common.TrafficControlMode.ApplePushStatus;
import io.github.externalvnc.common.TrafficControlMode.PushMode;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.EnumSet;
import java.util.concurrent.TimeUnit;

/**
 * Protocol-layer controller for Apple Screen Sharing {@code AutoFBUpdate (0x09)} subscriptions
 * (FR-05, FR-06).
 *
 * <p>Default behavior strictly preserves {@link PushMode#DEFAULT_PUSH}
 * ({@code enabled=1, intervalMs=0, rect=0,0,fbW,fbH}). Experimental interval throttling,
 * {@code enabled=0} request pacing, and sub-region subscriptions are only activated when explicitly
 * authorized by the user's experimental toggle, must verify genuine RX traffic reduction plus pixel
 * liveness, and automatically roll back to {@link PushMode#DEFAULT_PUSH} on failure or non-effect.
 */
public final class ApplePushController {
    static final long DEFAULT_MIN_VERIFY_NS = TimeUnit.SECONDS.toNanos(4);
    static final long DEFAULT_VERIFY_TIMEOUT_NS = TimeUnit.SECONDS.toNanos(10);
    /** Require at least 20% actual RX bytes/sec drop to claim throttle/region effectiveness. */
    static final double MIN_RX_REDUCTION_RATIO = 0.20;
    /** Minimum baseline traffic (16 KB/s) needed to measure meaningful reduction without static noise. */
    static final long MIN_MEASURABLE_BASELINE_BPS = 16_000L;

    public enum VerifyOutcome {
        NOT_VERIFYING,
        PENDING,
        EFFECTIVE,
        ROLLED_BACK
    }

    private final boolean appleServer;
    private final long minVerifyNs;
    private final long verifyTimeoutNs;

    private final EnumSet<ApplePushCapability> verifiedCapabilities = EnumSet.noneOf(ApplePushCapability.class);
    private final EnumSet<ApplePushCapability> rejectedCapabilities = EnumSet.noneOf(ApplePushCapability.class);

    private PushMode mode;
    private boolean regionRestricted;
    private int intervalMs;
    private int regionX;
    private int regionY;
    private int regionWidth;
    private int regionHeight;

    private boolean verifying;
    private ApplePushCapability verifyingCapability;
    private long verifyStartNs;
    private long baselineBytesPerSec;
    private double baselineRxFps;
    private boolean rolledBack;
    private String detail = "";

    public ApplePushController(boolean appleServer) {
        this(appleServer, DEFAULT_MIN_VERIFY_NS, DEFAULT_VERIFY_TIMEOUT_NS);
    }

    ApplePushController(boolean appleServer, long minVerifyNs, long verifyTimeoutNs) {
        this.appleServer = appleServer;
        this.minVerifyNs = Math.max(TimeUnit.MILLISECONDS.toNanos(100), minVerifyNs);
        this.verifyTimeoutNs = Math.max(this.minVerifyNs, verifyTimeoutNs);
        this.mode = appleServer ? PushMode.DEFAULT_PUSH : PushMode.STANDARD_RFB;
        if (appleServer) {
            verifiedCapabilities.add(ApplePushCapability.DEFAULT_PUSH_ONLY);
        }
    }

    public synchronized boolean isAppleServer() { return appleServer; }
    public synchronized PushMode mode() { return mode; }
    public synchronized boolean isRegionRestricted() { return regionRestricted; }
    public synchronized int intervalMs() { return intervalMs; }
    public synchronized boolean isVerifying() { return verifying; }

    /**
     * Returns true when {@link FramebufferRequestCoordinator} should operate in server-push mode
     * (suppressing ordinary incremental {@code 0x03} polling). Returns false for standard RFB or
     * while experimental {@link PushMode#REQUEST_PACED} has disabled {@code 0x09}.
     */
    public synchronized boolean shouldUseServerPush() {
        return appleServer && mode != PushMode.REQUEST_PACED;
    }

    public synchronized boolean isCapabilityRejected(ApplePushCapability cap) {
        return rejectedCapabilities.contains(cap);
    }

    /**
     * Writes the exact 16-byte Apple {@code AutoFBUpdate (0x09)} wire message matching current state.
     * In {@link PushMode#DEFAULT_PUSH}, bytes are identical to v0.14.1:
     * {@code [0x09, 0x00, u16(1), u32(0), u16(0), u16(0), u16(fbW), u16(fbH)]}.
     */
    public synchronized void writeSubscription(DataOutputStream output, int fbWidth, int fbHeight)
            throws IOException {
        if (!appleServer) return;
        int w = Math.max(0, Math.min(65535, fbWidth));
        int h = Math.max(0, Math.min(65535, fbHeight));
        int enabled;
        int interval;
        int rx = 0, ry = 0, rw = w, rh = h;
        if (mode == PushMode.REQUEST_PACED) {
            enabled = 0;
            interval = 0;
        } else {
            enabled = 1;
            interval = mode == PushMode.THROTTLED_PUSH ? Math.max(1, intervalMs) : 0;
            if (regionRestricted && regionWidth > 0 && regionHeight > 0
                    && regionX >= 0 && regionY >= 0
                    && regionX + regionWidth <= w && regionY + regionHeight <= h) {
                rx = regionX;
                ry = regionY;
                rw = regionWidth;
                rh = regionHeight;
            }
        }
        output.writeByte(0x09);
        output.writeByte(0);
        output.writeShort(enabled);
        output.writeInt(interval);
        output.writeShort(rx);
        output.writeShort(ry);
        output.writeShort(rw);
        output.writeShort(rh);
    }

    /**
     * Attempts experimental interval throttling ({@code 0x09 enabled=1, intervalMs > 0}).
     * Refused immediately unless {@code experimentalAuthorized} is true and the capability was not
     * already rejected during this transport epoch.
     */
    public synchronized boolean requestThrottledPush(int requestedIntervalMs,
                                                     boolean experimentalAuthorized,
                                                     long baselineBps,
                                                     double baselineFps,
                                                     long nowNs) {
        if (!appleServer || !experimentalAuthorized || verifying) return false;
        if (rejectedCapabilities.contains(ApplePushCapability.INTERVAL_CONTROL_VERIFIED)) return false;
        int clamped = Math.max(50, Math.min(2000, requestedIntervalMs));
        mode = PushMode.THROTTLED_PUSH;
        intervalMs = clamped;
        verifying = true;
        verifyingCapability = ApplePushCapability.INTERVAL_CONTROL_VERIFIED;
        verifyStartNs = nowNs;
        baselineBytesPerSec = Math.max(0L, baselineBps);
        baselineRxFps = Math.max(0.0, baselineFps);
        rolledBack = false;
        detail = "intervalMs=" + clamped;
        return true;
    }

    /**
     * Attempts experimental request-paced mode ({@code 0x09 enabled=0} + standard incremental 0x03).
     */
    public synchronized boolean requestRequestPaced(boolean experimentalAuthorized,
                                                    long baselineBps,
                                                    double baselineFps,
                                                    long nowNs) {
        if (!appleServer || !experimentalAuthorized || verifying) return false;
        if (rejectedCapabilities.contains(ApplePushCapability.REQUEST_PACING_VERIFIED)) return false;
        mode = PushMode.REQUEST_PACED;
        intervalMs = 0;
        regionRestricted = false;
        verifying = true;
        verifyingCapability = ApplePushCapability.REQUEST_PACING_VERIFIED;
        verifyStartNs = nowNs;
        baselineBytesPerSec = Math.max(0L, baselineBps);
        baselineRxFps = Math.max(0.0, baselineFps);
        rolledBack = false;
        detail = "requestPaced";
        return true;
    }

    /**
     * Attempts experimental sub-region subscription ({@code 0x09 enabled=1, x,y,w,h}).
     */
    public synchronized boolean requestRegionRestriction(int x, int y, int w, int h,
                                                         int fbWidth, int fbHeight,
                                                         boolean experimentalAuthorized,
                                                         long baselineBps,
                                                         double baselineFps,
                                                         long nowNs) {
        if (!appleServer || !experimentalAuthorized || verifying) return false;
        if (rejectedCapabilities.contains(ApplePushCapability.REGION_CONTROL_VERIFIED)) return false;
        if (w <= 0 || h <= 0 || fbWidth <= 0 || fbHeight <= 0) return false;
        int cx = Math.max(0, Math.min(x, fbWidth - 1));
        int cy = Math.max(0, Math.min(y, fbHeight - 1));
        int cw = Math.min(w, fbWidth - cx);
        int ch = Math.min(h, fbHeight - cy);
        if (cw <= 0 || ch <= 0 || ((long) cw * ch >= (long) fbWidth * fbHeight)) return false;
        if (mode == PushMode.REQUEST_PACED) mode = PushMode.DEFAULT_PUSH;
        regionRestricted = true;
        regionX = cx;
        regionY = cy;
        regionWidth = cw;
        regionHeight = ch;
        verifying = true;
        verifyingCapability = ApplePushCapability.REGION_CONTROL_VERIFIED;
        verifyStartNs = nowNs;
        baselineBytesPerSec = Math.max(0L, baselineBps);
        baselineRxFps = Math.max(0.0, baselineFps);
        rolledBack = false;
        detail = "region=" + cx + "," + cy + "+" + cw + "x" + ch;
        return true;
    }

    /**
     * Checks whether a rectangle reported by the server falls outside the active restricted region.
     * Used to detect servers that ignore the sub-region bounds in {@code AutoFBUpdate (0x09)}.
     */
    public synchronized boolean isOutsideRestrictedRegion(int x, int y, int w, int h) {
        if (!regionRestricted || w <= 0 || h <= 0) return false;
        return x < regionX || y < regionY
                || x + w > regionX + regionWidth
                || y + h > regionY + regionHeight;
    }

    /**
     * Evaluates an in-progress experimental Apple Push transition using real observed network bytes
     * and pixel liveness. Never relies on local target FPS to declare success.
     */
    public synchronized VerifyOutcome evaluateVerification(long observedBytesPerSec,
                                                           double observedRxFps,
                                                           boolean receivedPixelsSinceSwitch,
                                                           boolean rectOutsideRegionObserved,
                                                           long nowNs) {
        if (!verifying || verifyingCapability == null) return VerifyOutcome.NOT_VERIFYING;
        long elapsedNs = nowNs - verifyStartNs;
        if (verifyingCapability == ApplePushCapability.REGION_CONTROL_VERIFIED && rectOutsideRegionObserved) {
            return rollbackInternal(verifyingCapability, "server_ignored_region");
        }
        if (elapsedNs < minVerifyNs) {
            return VerifyOutcome.PENDING;
        }
        // Must still receive real pixel updates; otherwise experimental mode stalled updates!
        if (!receivedPixelsSinceSwitch) {
            if (elapsedNs >= verifyTimeoutNs) {
                return rollbackInternal(verifyingCapability, "no_pixels_timeout");
            }
            return VerifyOutcome.PENDING;
        }
        boolean measurableBaseline = baselineBytesPerSec >= MIN_MEASURABLE_BASELINE_BPS;
        boolean rxReduced = measurableBaseline
                && observedBytesPerSec <= (long) (baselineBytesPerSec * (1.0 - MIN_RX_REDUCTION_RATIO));
        boolean fpsReduced = baselineRxFps >= 4.0
                && observedRxFps <= baselineRxFps * (1.0 - MIN_RX_REDUCTION_RATIO);

        boolean effective;
        if (verifyingCapability == ApplePushCapability.REGION_CONTROL_VERIFIED) {
            effective = !rectOutsideRegionObserved && (rxReduced || !measurableBaseline);
        } else {
            effective = rxReduced || (!measurableBaseline && fpsReduced);
        }

        if (effective) {
            verifiedCapabilities.add(verifyingCapability);
            verifying = false;
            verifyingCapability = null;
            rolledBack = false;
            return VerifyOutcome.EFFECTIVE;
        }
        if (elapsedNs >= verifyTimeoutNs) {
            return rollbackInternal(verifyingCapability, "no_real_traffic_reduction");
        }
        return VerifyOutcome.PENDING;
    }

    /** Immediately resets to safe full-screen DEFAULT_PUSH (e.g., on recovery, resize, or user disable). */
    public synchronized boolean rollbackToDefault(String reason) {
        if (!appleServer) return false;
        boolean changed = mode != PushMode.DEFAULT_PUSH || regionRestricted || verifying;
        if (verifying && verifyingCapability != null) {
            rejectedCapabilities.add(verifyingCapability);
        }
        mode = PushMode.DEFAULT_PUSH;
        regionRestricted = false;
        intervalMs = 0;
        regionX = regionY = regionWidth = regionHeight = 0;
        verifying = false;
        verifyingCapability = null;
        if (changed) {
            rolledBack = true;
            detail = reason == null ? "rollback" : reason;
        }
        return changed;
    }

    /** Clears sub-region bounds on framebuffer geometry changes without rejecting interval mode. */
    public synchronized boolean onFramebufferResized(int newWidth, int newHeight) {
        if (!appleServer) return false;
        if (!regionRestricted) return false;
        regionRestricted = false;
        regionX = regionY = 0;
        regionWidth = Math.max(0, newWidth);
        regionHeight = Math.max(0, newHeight);
        if (verifying && verifyingCapability == ApplePushCapability.REGION_CONTROL_VERIFIED) {
            verifying = false;
            verifyingCapability = null;
        }
        detail = "region_cleared_on_resize";
        return true;
    }

    private VerifyOutcome rollbackInternal(ApplePushCapability failedCap, String reason) {
        rejectedCapabilities.add(failedCap);
        mode = PushMode.DEFAULT_PUSH;
        regionRestricted = false;
        intervalMs = 0;
        regionX = regionY = regionWidth = regionHeight = 0;
        verifying = false;
        verifyingCapability = null;
        rolledBack = true;
        detail = reason;
        return VerifyOutcome.ROLLED_BACK;
    }

    public synchronized ApplePushStatus status(int fbWidth, int fbHeight) {
        if (!appleServer) return ApplePushStatus.standardRfb();
        EnumSet<ApplePushCapability> caps = verifiedCapabilities.isEmpty()
                ? EnumSet.of(ApplePushCapability.DEFAULT_PUSH_ONLY)
                : EnumSet.copyOf(verifiedCapabilities);
        int rw = regionRestricted ? regionWidth : Math.max(0, fbWidth);
        int rh = regionRestricted ? regionHeight : Math.max(0, fbHeight);
        return new ApplePushStatus(mode, regionRestricted, intervalMs,
                regionRestricted ? regionX : 0, regionRestricted ? regionY : 0, rw, rh,
                caps, verifying, rolledBack, detail);
    }
}
