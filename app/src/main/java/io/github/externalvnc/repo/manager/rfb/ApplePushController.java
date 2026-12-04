package io.github.externalvnc.repo.manager.rfb;

import io.github.externalvnc.common.TrafficControlMode.ApplePushCapability;
import io.github.externalvnc.common.TrafficControlMode.ApplePushStatus;
import io.github.externalvnc.common.TrafficControlMode.CapabilityVerificationLevel;
import io.github.externalvnc.common.TrafficControlMode.PushMode;
import io.github.externalvnc.common.TrafficControlMode.VerificationPhase;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * Protocol-layer controller for Apple Screen Sharing {@code AutoFBUpdate (0x09)} subscriptions
 * (FR-05, FR-06, BUG-06, RT-17..RT-19).
 *
 * <p>Strictly separates {@code desiredMode}, {@code pendingMode}, {@code sentMode}, and
 * {@code effectiveMode}:
 * <ul>
 *   <li>Never mutates {@code sentMode}, {@code effectiveMode}, {@code shouldUseServerPush()}, or
 *       {@code verifyStartNs} until the Writer actually writes and flushes {@code 0x09} on the
 *       wire (RT-17).</li>
 *   <li>Requires comparable active workload ({@code receivedFrames >= 3 && observedRxFps >= 1.0})
 *       before crediting a traffic drop to server throttling; idle drops return
 *       {@link VerifyOutcome#INCONCLUSIVE} rather than falsely verifying throttling (RT-18).</li>
 *   <li>Tracks rollback transitions explicitly in {@link VerificationPhase#ROLLING_BACK} until
 *       rollback {@code 0x09 enabled=1, interval=0} is confirmed flushed on the wire (RT-19).</li>
 * </ul>
 */
public final class ApplePushController {
    static final long DEFAULT_MIN_VERIFY_NS = TimeUnit.SECONDS.toNanos(4);
    static final long DEFAULT_VERIFY_TIMEOUT_NS = TimeUnit.SECONDS.toNanos(10);
    static final long DEFAULT_SEND_TIMEOUT_NS = TimeUnit.SECONDS.toNanos(5);
    static final long DEFAULT_ROLLBACK_TIMEOUT_NS = TimeUnit.SECONDS.toNanos(10);
    /** Require at least 20% actual RX bytes/sec drop to claim throttle/region effectiveness. */
    static final double MIN_RX_REDUCTION_RATIO = 0.20;
    /** Minimum baseline traffic (16 KB/s) needed to measure meaningful reduction without static noise. */
    static final long MIN_MEASURABLE_BASELINE_BPS = 16_000L;
    /** Minimum active frames in window to confirm comparable non-idle workload (RT-18). */
    public static final int MIN_COMPARABLE_WINDOW_FRAMES = 3;
    /** Minimum observed RX FPS to confirm comparable non-idle workload (RT-18). */
    public static final double MIN_COMPARABLE_OBSERVED_FPS = 1.0;

    public enum VerifyOutcome {
        NOT_VERIFYING,
        PENDING,
        EFFECTIVE,
        INCONCLUSIVE,
        ROLLED_BACK
    }

    private final boolean appleServer;
    private final long minVerifyNs;
    private final long verifyTimeoutNs;

    private final EnumSet<ApplePushCapability> verifiedCapabilities = EnumSet.noneOf(ApplePushCapability.class);
    private final EnumSet<ApplePushCapability> rejectedCapabilities = EnumSet.noneOf(ApplePushCapability.class);
    private final Map<ApplePushCapability, CapabilityVerificationLevel> verificationLevels =
            new EnumMap<>(ApplePushCapability.class);

    // Confirmed wire / active state
    private PushMode effectiveMode;
    private PushMode sentMode;
    private boolean sentRegionRestricted;
    private int sentIntervalMs;
    private int sentRegionX;
    private int sentRegionY;
    private int sentRegionWidth;
    private int sentRegionHeight;

    // Desired / pending state awaiting Writer flush
    private PushMode desiredMode;
    private PushMode pendingMode;
    private boolean pendingRegionRestricted;
    private int pendingIntervalMs;
    private int pendingRegionX;
    private int pendingRegionY;
    private int pendingRegionWidth;
    private int pendingRegionHeight;

    private VerificationPhase phase = VerificationPhase.IDLE;
    private VerificationPhase postRollbackPhase = VerificationPhase.IDLE;
    private long activeTransitionToken;
    private long wireWriteStartedToken;
    private ApplePushCapability verifyingCapability;
    private long requestedAtNs;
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
        PushMode initial = appleServer ? PushMode.DEFAULT_PUSH : PushMode.STANDARD_RFB;
        this.effectiveMode = initial;
        this.sentMode = initial;
        this.desiredMode = initial;
        this.pendingMode = initial;
        if (appleServer) {
            verifiedCapabilities.add(ApplePushCapability.DEFAULT_PUSH_ONLY);
            verificationLevels.put(ApplePushCapability.DEFAULT_PUSH_ONLY,
                    CapabilityVerificationLevel.DEVICE_VERIFIED);
            verificationLevels.put(ApplePushCapability.INTERVAL_CONTROL_VERIFIED,
                    CapabilityVerificationLevel.IMPLEMENTED);
            verificationLevels.put(ApplePushCapability.REQUEST_PACING_VERIFIED,
                    CapabilityVerificationLevel.IMPLEMENTED);
            verificationLevels.put(ApplePushCapability.REGION_CONTROL_VERIFIED,
                    CapabilityVerificationLevel.IMPLEMENTED);
        }
    }

    public synchronized boolean isAppleServer() { return appleServer; }
    /** Returns the currently active wire-confirmed mode (never an unsent pending request). */
    public synchronized PushMode mode() { return sentMode; }
    public synchronized PushMode effectiveMode() { return effectiveMode; }
    public synchronized PushMode desiredMode() { return desiredMode; }
    public synchronized PushMode pendingMode() { return pendingMode; }
    public synchronized VerificationPhase phase() { return phase; }
    public synchronized long activeTransitionToken() { return activeTransitionToken; }
    public synchronized boolean isRegionRestricted() { return sentRegionRestricted; }
    public synchronized int intervalMs() { return sentIntervalMs; }
    public synchronized boolean isVerifying() {
        return phase == VerificationPhase.WAITING_SEND
                || phase == VerificationPhase.WAITING_VERIFY
                || phase == VerificationPhase.ROLLING_BACK;
    }

    public synchronized CapabilityVerificationLevel verificationLevel(ApplePushCapability cap) {
        return verificationLevels.getOrDefault(cap, CapabilityVerificationLevel.UNKNOWN);
    }

    /**
     * Returns true when {@link FramebufferRequestCoordinator} should operate in server-push mode.
     * Driven strictly by wire-confirmed {@code sentMode}, NEVER by an unsent pending request (RT-17).
     */
    public synchronized boolean shouldUseServerPush() {
        return appleServer && sentMode != PushMode.REQUEST_PACED;
    }

    public synchronized boolean isCapabilityRejected(ApplePushCapability cap) {
        return rejectedCapabilities.contains(cap);
    }

    /**
     * Writes the exact 16-byte Apple {@code AutoFBUpdate (0x09)} wire message matching the
     * wire-confirmed {@code sentMode} (used by ordinary full refreshes / APPLE_REARM).
     */
    public void writeSubscription(DataOutputStream output, int fbWidth, int fbHeight) throws IOException {
        Subscription subscription;
        synchronized (this) {
            if (!appleServer) return;
            subscription = new Subscription(sentMode, sentIntervalMs, sentRegionRestricted, sentRegionX,
                    sentRegionY, sentRegionWidth, sentRegionHeight);
        }
        subscription.write(output, fbWidth, fbHeight);
    }

    /** Snapshot the owned command under the state lock. The Writer does I/O after releasing it. */
    public boolean writeForToken(long token, DataOutputStream output, int fbWidth, int fbHeight) throws IOException {
        Subscription subscription;
        synchronized (this) {
            if (!appleServer || token <= 0L || token != activeTransitionToken) return false;
            if (phase != VerificationPhase.WAITING_SEND && phase != VerificationPhase.ROLLING_BACK) return false;
            wireWriteStartedToken = token;
            subscription = new Subscription(pendingMode, pendingIntervalMs, pendingRegionRestricted,
                    pendingRegionX, pendingRegionY, pendingRegionWidth, pendingRegionHeight);
        }
        subscription.write(output, fbWidth, fbHeight);
        return true;
    }

    private record Subscription(PushMode mode, int interval, boolean region, int x, int y, int width, int height) {
        void write(DataOutputStream output, int fbWidth, int fbHeight) throws IOException {
            writePacket(output, fbWidth, fbHeight, mode, interval, region, x, y, width, height);
        }
    }

    private static void writePacket(DataOutputStream output, int fbWidth, int fbHeight,
                                    PushMode targetMode, int targetIntervalMs,
                                    boolean regionOn, int regX, int regY, int regW, int regH)
            throws IOException {
        int w = Math.max(0, Math.min(65535, fbWidth));
        int h = Math.max(0, Math.min(65535, fbHeight));
        int enabled;
        int interval;
        int rx = 0, ry = 0, rw = w, rh = h;
        if (targetMode == PushMode.REQUEST_PACED) {
            enabled = 0;
            interval = 0;
        } else {
            enabled = 1;
            interval = targetMode == PushMode.THROTTLED_PUSH ? Math.max(1, targetIntervalMs) : 0;
            if (regionOn && regW > 0 && regH > 0
                    && regX >= 0 && regY >= 0
                    && regX + regW <= w && regY + regH <= h) {
                rx = regX;
                ry = regY;
                rw = regW;
                rh = regH;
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
     * Stages experimental interval throttling ({@code 0x09 enabled=1, intervalMs > 0}) in
     * {@link VerificationPhase#WAITING_SEND}. Does NOT mutate {@code sentMode} or start verification
     * until {@link #markSent(long, long)} confirms wire flush (FR-06, RT-17).
     */
    public synchronized boolean requestThrottledPush(int requestedIntervalMs,
                                                     boolean experimentalAuthorized,
                                                     long baselineBps,
                                                     double baselineFps,
                                                     long nowNs) {
        if (!appleServer || !experimentalAuthorized || isVerifying()) return false;
        if (rejectedCapabilities.contains(ApplePushCapability.INTERVAL_CONTROL_VERIFIED)) return false;
        int clamped = Math.max(50, Math.min(2000, requestedIntervalMs));
        desiredMode = PushMode.THROTTLED_PUSH;
        pendingMode = PushMode.THROTTLED_PUSH;
        pendingIntervalMs = clamped;
        pendingRegionRestricted = sentRegionRestricted;
        pendingRegionX = sentRegionX;
        pendingRegionY = sentRegionY;
        pendingRegionWidth = sentRegionWidth;
        pendingRegionHeight = sentRegionHeight;
        activeTransitionToken++;
        phase = VerificationPhase.WAITING_SEND;
        verifyingCapability = ApplePushCapability.INTERVAL_CONTROL_VERIFIED;
        requestedAtNs = nowNs;
        verifyStartNs = 0L;
        baselineBytesPerSec = Math.max(0L, baselineBps);
        baselineRxFps = Math.max(0.0, baselineFps);
        rolledBack = false;
        detail = "intervalMs=" + clamped;
        return true;
    }

    /**
     * Stages experimental request-paced mode ({@code 0x09 enabled=0}) in
     * {@link VerificationPhase#WAITING_SEND}. {@link #shouldUseServerPush()} remains unchanged until
     * {@link #markSent(long, long)} confirms wire flush (RT-17).
     */
    public synchronized boolean requestRequestPaced(boolean experimentalAuthorized,
                                                    long baselineBps,
                                                    double baselineFps,
                                                    long nowNs) {
        if (!appleServer || !experimentalAuthorized || isVerifying()) return false;
        if (rejectedCapabilities.contains(ApplePushCapability.REQUEST_PACING_VERIFIED)) return false;
        desiredMode = PushMode.REQUEST_PACED;
        pendingMode = PushMode.REQUEST_PACED;
        pendingIntervalMs = 0;
        pendingRegionRestricted = false;
        pendingRegionX = pendingRegionY = pendingRegionWidth = pendingRegionHeight = 0;
        activeTransitionToken++;
        phase = VerificationPhase.WAITING_SEND;
        verifyingCapability = ApplePushCapability.REQUEST_PACING_VERIFIED;
        requestedAtNs = nowNs;
        verifyStartNs = 0L;
        baselineBytesPerSec = Math.max(0L, baselineBps);
        baselineRxFps = Math.max(0.0, baselineFps);
        rolledBack = false;
        detail = "requestPaced";
        return true;
    }

    /** Stages experimental sub-region subscription in {@link VerificationPhase#WAITING_SEND}. */
    public synchronized boolean requestRegionRestriction(int x, int y, int w, int h,
                                                         int fbWidth, int fbHeight,
                                                         boolean experimentalAuthorized,
                                                         long baselineBps,
                                                         double baselineFps,
                                                         long nowNs) {
        if (!appleServer || !experimentalAuthorized || isVerifying()) return false;
        if (rejectedCapabilities.contains(ApplePushCapability.REGION_CONTROL_VERIFIED)) return false;
        if (w <= 0 || h <= 0 || fbWidth <= 0 || fbHeight <= 0) return false;
        int cx = Math.max(0, Math.min(x, fbWidth - 1));
        int cy = Math.max(0, Math.min(y, fbHeight - 1));
        int cw = Math.min(w, fbWidth - cx);
        int ch = Math.min(h, fbHeight - cy);
        if (cw <= 0 || ch <= 0 || ((long) cw * ch >= (long) fbWidth * fbHeight)) return false;
        PushMode nextMode = sentMode == PushMode.REQUEST_PACED ? PushMode.DEFAULT_PUSH : sentMode;
        desiredMode = nextMode;
        pendingMode = nextMode;
        pendingIntervalMs = nextMode == PushMode.THROTTLED_PUSH ? sentIntervalMs : 0;
        pendingRegionRestricted = true;
        pendingRegionX = cx;
        pendingRegionY = cy;
        pendingRegionWidth = cw;
        pendingRegionHeight = ch;
        activeTransitionToken++;
        phase = VerificationPhase.WAITING_SEND;
        verifyingCapability = ApplePushCapability.REGION_CONTROL_VERIFIED;
        requestedAtNs = nowNs;
        verifyStartNs = 0L;
        baselineBytesPerSec = Math.max(0L, baselineBps);
        baselineRxFps = Math.max(0.0, baselineFps);
        rolledBack = false;
        detail = "region=" + cx + "," + cy + "+" + cw + "x" + ch;
        return true;
    }

    /**
     * Called ONLY AFTER Writer successfully writes and flushes {@code 0x09} on the wire (FR-06).
     * Commits {@code sentMode} (and rollback completion if {@link VerificationPhase#ROLLING_BACK})
     * and starts {@code verifyStartNs} when entering {@link VerificationPhase#WAITING_VERIFY}.
     */
    public synchronized boolean markSent(long token, long nowNs) {
        if (!appleServer || token <= 0L || token != activeTransitionToken) return false;
        if (phase == VerificationPhase.WAITING_SEND) {
            sentMode = pendingMode;
            sentIntervalMs = pendingIntervalMs;
            sentRegionRestricted = pendingRegionRestricted;
            sentRegionX = pendingRegionX;
            sentRegionY = pendingRegionY;
            sentRegionWidth = pendingRegionWidth;
            sentRegionHeight = pendingRegionHeight;
            verifyStartNs = nowNs;
            phase = VerificationPhase.WAITING_VERIFY;
            return true;
        }
        if (phase == VerificationPhase.ROLLING_BACK) {
            sentMode = PushMode.DEFAULT_PUSH;
            effectiveMode = PushMode.DEFAULT_PUSH;
            desiredMode = PushMode.DEFAULT_PUSH;
            pendingMode = PushMode.DEFAULT_PUSH;
            sentIntervalMs = pendingIntervalMs = 0;
            sentRegionRestricted = pendingRegionRestricted = false;
            sentRegionX = sentRegionY = sentRegionWidth = sentRegionHeight = 0;
            pendingRegionX = pendingRegionY = pendingRegionWidth = pendingRegionHeight = 0;
            phase = postRollbackPhase;
            verifyingCapability = null;
            return true;
        }
        return false;
    }

    /**
     * Reverts pending state cleanly if outbound enqueue fails before Writer touches the wire (RT-17).
     * Leaves {@code sentMode}, {@code effectiveMode}, and {@link #shouldUseServerPush()} untouched!
     */
    public synchronized void onEnqueueFailed(long token, String reason) {
        if (token <= 0L || token != activeTransitionToken) return;
        activeTransitionToken++;
        if (phase == VerificationPhase.WAITING_SEND) {
            desiredMode = effectiveMode;
            pendingMode = sentMode;
            pendingIntervalMs = sentIntervalMs;
            pendingRegionRestricted = sentRegionRestricted;
            pendingRegionX = sentRegionX;
            pendingRegionY = sentRegionY;
            pendingRegionWidth = sentRegionWidth;
            pendingRegionHeight = sentRegionHeight;
            verifyingCapability = null;
            verifyStartNs = 0L;
            phase = VerificationPhase.FAILED;
            detail = reason == null ? "enqueue_rejected" : reason;
        } else if (phase == VerificationPhase.ROLLING_BACK) {
            phase = VerificationPhase.FAILED;
            detail = reason == null ? "rollback_enqueue_rejected" : reason;
        }
    }

    /**
     * Checks whether a rectangle reported by the server falls outside the active restricted region.
     */
    public synchronized boolean isOutsideRestrictedRegion(int x, int y, int w, int h) {
        if (w <= 0 || h <= 0) return false;
        if (sentRegionRestricted) {
            return x < sentRegionX || y < sentRegionY
                    || x + w > sentRegionX + sentRegionWidth
                    || y + h > sentRegionY + sentRegionHeight;
        }
        if (phase == VerificationPhase.WAITING_SEND && pendingRegionRestricted
                && wireWriteStartedToken == activeTransitionToken) {
            return x < pendingRegionX || y < pendingRegionY
                    || x + w > pendingRegionX + pendingRegionWidth
                    || y + h > pendingRegionY + pendingRegionHeight;
        }
        return false;
    }

    /** Backward-compatible 5-arg overload deriving approximate window frame count from observed FPS. */
    public synchronized VerifyOutcome evaluateVerification(long observedBytesPerSec,
                                                           double observedRxFps,
                                                           boolean receivedPixelsSinceSwitch,
                                                           boolean rectOutsideRegionObserved,
                                                           long nowNs) {
        int inferredFrames = observedRxFps >= MIN_COMPARABLE_OBSERVED_FPS
                ? Math.max(MIN_COMPARABLE_WINDOW_FRAMES, (int) Math.round(observedRxFps * 2.0))
                : (int) Math.floor(Math.max(0.0, observedRxFps) * 2.0);
        return evaluateVerification(observedBytesPerSec, observedRxFps, inferredFrames,
                receivedPixelsSinceSwitch, rectOutsideRegionObserved, nowNs);
    }

    /**
     * Evaluates an in-progress experimental Apple Push transition using real observed network bytes,
     * comparable active workload guard (RT-18), and pixel liveness.
     */
    public synchronized VerifyOutcome evaluateVerification(long observedBytesPerSec,
                                                           double observedRxFps,
                                                           int observedWindowFrames,
                                                           boolean receivedPixelsSinceSwitch,
                                                           boolean rectOutsideRegionObserved,
                                                           long nowNs) {
        if (phase == VerificationPhase.WAITING_SEND) {
            if (requestedAtNs > 0L && nowNs - requestedAtNs >= DEFAULT_SEND_TIMEOUT_NS) {
                if (wireWriteStartedToken == activeTransitionToken) {
                    stageRollbackLocked(VerificationPhase.FAILED, "claimed_send_timeout", nowNs);
                } else {
                    onEnqueueFailed(activeTransitionToken, "send_timeout");
                }
                return VerifyOutcome.ROLLED_BACK;
            }
            return VerifyOutcome.PENDING;
        }
        if (phase == VerificationPhase.ROLLING_BACK) {
            if (requestedAtNs > 0L && nowNs - requestedAtNs >= DEFAULT_ROLLBACK_TIMEOUT_NS) {
                phase = VerificationPhase.FAILED;
                detail = "rollback_send_timeout";
                return VerifyOutcome.ROLLED_BACK;
            }
            return VerifyOutcome.PENDING;
        }
        if (phase != VerificationPhase.WAITING_VERIFY || verifyingCapability == null) {
            return VerifyOutcome.NOT_VERIFYING;
        }

        long elapsedNs = nowNs - verifyStartNs;
        if (verifyingCapability == ApplePushCapability.REGION_CONTROL_VERIFIED && rectOutsideRegionObserved) {
            return startRollbackInternal(verifyingCapability, true, VerificationPhase.UNSUPPORTED,
                    "server_ignored_region", nowNs);
        }
        if (elapsedNs < minVerifyNs) {
            return VerifyOutcome.PENDING;
        }
        if (!receivedPixelsSinceSwitch) {
            if (elapsedNs >= verifyTimeoutNs) {
                return startRollbackInternal(verifyingCapability, true, VerificationPhase.UNSUPPORTED,
                        "no_pixels_timeout", nowNs);
            }
            return VerifyOutcome.PENDING;
        }

        // RT-18: Comparable active workload guard! If the user stopped interacting and desktop went
        // idle, NEVER attribute the natural silence to server-side throttling!
        boolean comparableWorkload = observedWindowFrames >= MIN_COMPARABLE_WINDOW_FRAMES
                && observedRxFps >= MIN_COMPARABLE_OBSERVED_FPS;
        if (!comparableWorkload) {
            if (elapsedNs >= verifyTimeoutNs) {
                return startRollbackInternal(verifyingCapability, false, VerificationPhase.INCONCLUSIVE,
                        "workload_inconclusive", nowNs);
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
            verificationLevels.put(verifyingCapability, CapabilityVerificationLevel.SESSION_OBSERVED);
            effectiveMode = sentMode;
            phase = VerificationPhase.EFFECTIVE;
            verifyingCapability = null;
            rolledBack = false;
            return VerifyOutcome.EFFECTIVE;
        }
        if (elapsedNs >= verifyTimeoutNs) {
            return startRollbackInternal(verifyingCapability, true, VerificationPhase.UNSUPPORTED,
                    "no_real_traffic_reduction", nowNs);
        }
        return VerifyOutcome.PENDING;
    }

    /**
     * Initiates rollback to safe full-screen {@link PushMode#DEFAULT_PUSH} (RT-19).
     * Enters {@link VerificationPhase#ROLLING_BACK} when wire state needs restoration, or reverts
     * immediately without wire traffic if the request had never been flushed yet.
     */
    public synchronized boolean rollbackToDefault(String reason) {
        return rollbackToDefault(reason, System.nanoTime());
    }

    public synchronized boolean rollbackToDefault(String reason, long nowNs) {
        if (!appleServer || phase == VerificationPhase.ROLLING_BACK) return false;
        boolean wireAlreadyWritten = wireWriteStartedToken == activeTransitionToken
                && (pendingMode != PushMode.DEFAULT_PUSH || pendingRegionRestricted);
        boolean needsWireRestore = sentMode != PushMode.DEFAULT_PUSH
                || sentRegionRestricted
                || wireAlreadyWritten;
        boolean hadPending = phase == VerificationPhase.WAITING_SEND
                || phase == VerificationPhase.WAITING_VERIFY;
        if (!needsWireRestore && !hadPending) return false;

        if (!needsWireRestore) {
            // Never flushed on the wire -> cancel pending cleanly without sending redundant 0x09!
            activeTransitionToken++;
            desiredMode = PushMode.DEFAULT_PUSH;
            pendingMode = PushMode.DEFAULT_PUSH;
            pendingIntervalMs = 0;
            pendingRegionRestricted = false;
            pendingRegionX = pendingRegionY = pendingRegionWidth = pendingRegionHeight = 0;
            verifyingCapability = null;
            phase = VerificationPhase.IDLE;
            rolledBack = true;
            detail = reason == null ? "cancelled_before_send" : reason;
            return false; // No wire packet needed!
        }

        if (phase == VerificationPhase.WAITING_VERIFY && verifyingCapability != null) {
            rejectedCapabilities.add(verifyingCapability);
            verificationLevels.put(verifyingCapability, CapabilityVerificationLevel.UNSUPPORTED);
        }
        stageRollbackLocked(VerificationPhase.IDLE, reason == null ? "rollback" : reason, nowNs);
        return true;
    }

    /** Clears sub-region bounds on framebuffer geometry changes without rejecting interval mode. */
    public synchronized boolean onFramebufferResized(int newWidth, int newHeight) {
        if (!appleServer) return false;
        if (!sentRegionRestricted && !pendingRegionRestricted) return false;
        sentRegionRestricted = pendingRegionRestricted = false;
        sentRegionX = sentRegionY = pendingRegionX = pendingRegionY = 0;
        sentRegionWidth = pendingRegionWidth = Math.max(0, newWidth);
        sentRegionHeight = pendingRegionHeight = Math.max(0, newHeight);
        if (verifyingCapability == ApplePushCapability.REGION_CONTROL_VERIFIED) {
            verifyingCapability = null;
            phase = VerificationPhase.IDLE;
        }
        detail = "region_cleared_on_resize";
        return true;
    }

    private VerifyOutcome startRollbackInternal(ApplePushCapability cap, boolean markRejected,
                                                VerificationPhase targetPostPhase, String reason,
                                                long nowNs) {
        if (markRejected && cap != null) {
            rejectedCapabilities.add(cap);
            verificationLevels.put(cap, CapabilityVerificationLevel.UNSUPPORTED);
        }
        stageRollbackLocked(targetPostPhase, reason, nowNs);
        return targetPostPhase == VerificationPhase.INCONCLUSIVE
                ? VerifyOutcome.INCONCLUSIVE : VerifyOutcome.ROLLED_BACK;
    }

    private void stageRollbackLocked(VerificationPhase targetPostPhase, String reason, long nowNs) {
        activeTransitionToken++;
        desiredMode = PushMode.DEFAULT_PUSH;
        pendingMode = PushMode.DEFAULT_PUSH;
        pendingIntervalMs = 0;
        pendingRegionRestricted = false;
        pendingRegionX = pendingRegionY = pendingRegionWidth = pendingRegionHeight = 0;
        postRollbackPhase = targetPostPhase;
        phase = VerificationPhase.ROLLING_BACK;
        requestedAtNs = nowNs;
        rolledBack = true;
        detail = reason;
    }

    public synchronized ApplePushStatus status(int fbWidth, int fbHeight) {
        if (!appleServer) return ApplePushStatus.standardRfb();
        EnumSet<ApplePushCapability> caps = verifiedCapabilities.isEmpty()
                ? EnumSet.of(ApplePushCapability.DEFAULT_PUSH_ONLY)
                : EnumSet.copyOf(verifiedCapabilities);
        int rw = sentRegionRestricted ? sentRegionWidth : Math.max(0, fbWidth);
        int rh = sentRegionRestricted ? sentRegionHeight : Math.max(0, fbHeight);
        return new ApplePushStatus(sentMode, sentRegionRestricted, sentIntervalMs,
                sentRegionRestricted ? sentRegionX : 0,
                sentRegionRestricted ? sentRegionY : 0,
                rw, rh, caps, isVerifying(), rolledBack, detail, phase);
    }
}
