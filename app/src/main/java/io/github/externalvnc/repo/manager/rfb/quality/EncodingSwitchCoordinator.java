package io.github.externalvnc.repo.manager.rfb.quality;

import io.github.externalvnc.common.EncodingCapabilities;
import io.github.externalvnc.common.EncodingMode;
import io.github.externalvnc.repo.manager.rfb.codec.EncodingId;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * Pure-Java 9-state runtime mid-session {@code SetEncodings} coordinator (FR-11, UT-29..UT-33).
 *
 * <p>Core safety guarantees:
 * <ul>
 *   <li>Strictly gated behind user's explicit {@code experimentalRuntimeEncodingSwitch} toggle.</li>
 *   <li>Flushes only on a clean RFB message boundary (never mid-rectangle or mid-stream).</li>
 *   <li>NEVER resets Zlib/ZRLE {@code Inflater} streams or clears MVS 65,000-slot cache/baseline
 *       slabs (UT-33).</li>
 *   <li>Verification requires observing the target encoding WITH real pixel updates AND UI frame
 *       apply confirmation — never on {@code SetEncodings} flush or MVS {@code QuantizationUpdate}
 *       alone (UT-30).</li>
 *   <li>Detects servers that ignore mid-session {@code SetEncodings}, rolls back cleanly without
 *       disconnecting, and falls back to "effective on next reconnect" (UT-31).</li>
 * </ul>
 */
public final class EncodingSwitchCoordinator {
    public static final long DEFAULT_VERIFY_TIMEOUT_NS = TimeUnit.SECONDS.toNanos(8);

    public enum State {
        IDLE,
        REQUESTED,
        WAITING_SAFE_BOUNDARY,
        FLUSHED,
        VERIFYING,
        EFFECTIVE,
        ROLLING_BACK,
        FAILED,
        CANCELLED
    }

    public enum TimeoutOutcome {
        NONE,
        ROLLBACK_SERVER_IGNORED,
        ROLLBACK_VERIFY_TIMEOUT
    }

    public record Plan(
            long switchGeneration,
            long switchToken,
            EncodingMode priorMode,
            EncodingMode targetMode,
            List<Integer> priorAdvertised,
            List<Integer> targetAdvertised,
            int targetPrimaryEncodingId) { }

    public record Snapshot(
            State state,
            long switchGeneration,
            long switchToken,
            EncodingMode priorMode,
            EncodingMode targetMode,
            int targetPrimaryEncodingId,
            boolean targetObserved,
            boolean pixelUpdated,
            boolean frameApplied,
            boolean serverIgnoredSwitch,
            String reason) { }

    private final long verifyTimeoutNs;

    private State state = State.IDLE;
    private long switchGeneration;
    private long switchToken;
    private EncodingMode priorMode;
    private EncodingMode targetMode;
    private List<Integer> priorAdvertised = Collections.emptyList();
    private List<Integer> targetAdvertised = Collections.emptyList();
    private int targetPrimaryEncodingId = -1;
    private long flushedAtNs;
    private boolean targetObserved;
    private boolean pixelUpdated;
    private boolean oldEncodingPixelsAfterFlush;
    private boolean frameApplied;
    private boolean serverIgnoredSwitch;
    private String reason = "";

    public EncodingSwitchCoordinator() {
        this(DEFAULT_VERIFY_TIMEOUT_NS);
    }

    public EncodingSwitchCoordinator(long verifyTimeoutNs) {
        this.verifyTimeoutNs = Math.max(TimeUnit.MILLISECONDS.toNanos(200), verifyTimeoutNs);
    }

    public static int primaryEncodingForMode(EncodingMode mode, boolean appleServer) {
        EncodingMode effective = EncodingPolicy.resolveEffectiveMode(mode, appleServer);
        return switch (effective) {
            case ARD_MVS_PREFERRED -> appleServer ? EncodingId.ARD_MVS : EncodingId.ZRLE;
            case ARD_THOUSANDS_PREFERRED -> appleServer ? EncodingId.ARD_THOUSANDS : EncodingId.ZRLE;
            case ZRLE_PREFERRED -> EncodingId.ZRLE;
            case AUTO, COMPATIBLE -> EncodingId.ZLIB;
        };
    }

    public synchronized boolean isInFlight() {
        return state == State.REQUESTED || state == State.WAITING_SAFE_BOUNDARY
                || state == State.FLUSHED || state == State.VERIFYING || state == State.ROLLING_BACK;
    }

    public synchronized boolean isServerUnsupported() {
        return serverIgnoredSwitch;
    }

    public synchronized boolean isWaitingSafeBoundary() {
        return state == State.WAITING_SAFE_BOUNDARY;
    }

    /**
     * Initiates a mid-session encoding switch request. Transitions
     * {@code IDLE/terminal -> REQUESTED -> WAITING_SAFE_BOUNDARY}.
     */
    public synchronized Plan requestSwitch(EncodingMode currentEffective,
                                           EncodingMode requestedTarget,
                                           List<Integer> currentAdvertised,
                                           List<Integer> nextAdvertised,
                                           boolean appleServer,
                                           boolean experimentalAuthorized,
                                           long token) {
        if (!experimentalAuthorized || serverIgnoredSwitch || isInFlight()) return null;
        if (requestedTarget == null || currentEffective == null) return null;
        EncodingMode resolvedTarget = EncodingPolicy.resolveEffectiveMode(requestedTarget, appleServer);
        if (resolvedTarget == currentEffective) return null;
        if (currentAdvertised == null || nextAdvertised == null || nextAdvertised.isEmpty()) return null;

        int primaryId = primaryEncodingForMode(resolvedTarget, appleServer);
        if (!nextAdvertised.contains(primaryId)) return null;

        state = State.REQUESTED;
        switchGeneration++;
        switchToken = token;
        priorMode = currentEffective;
        targetMode = resolvedTarget;
        priorAdvertised = Collections.unmodifiableList(new ArrayList<>(currentAdvertised));
        targetAdvertised = Collections.unmodifiableList(new ArrayList<>(nextAdvertised));
        targetPrimaryEncodingId = primaryId;
        flushedAtNs = 0L;
        targetObserved = false;
        pixelUpdated = false;
        oldEncodingPixelsAfterFlush = false;
        frameApplied = false;
        reason = "requested";

        state = State.WAITING_SAFE_BOUNDARY;
        return currentPlanLocked();
    }

    /**
     * Called when the reader reaches a safe RFB message boundary (never mid-rectangle).
     * Returns the switch {@link Plan} to flush on the writer thread, or null if none is waiting.
     */
    public synchronized Plan takeReadyForBoundaryFlush() {
        if (state != State.WAITING_SAFE_BOUNDARY) return null;
        state = State.FLUSHED;
        reason = "boundary_flush_scheduled";
        return currentPlanLocked();
    }

    /** Marks the outbound {@code SetEncodings} + refresh sequence flushed and starts verification. */
    public synchronized boolean markFlushed(long expectedSwitchGeneration, long nowNs) {
        if (state != State.FLUSHED || switchGeneration != expectedSwitchGeneration) return false;
        flushedAtNs = nowNs;
        state = State.VERIFYING;
        reason = "verifying";
        return true;
    }

    /**
     * Records one decoded pixel rectangle during {@link State#VERIFYING}.
     * Non-pixel state updates (e.g., MVS {@code QuantizationUpdate} / {@code STATE_UPDATE})
     * NEVER count as target encoding verification or pixel delivery (UT-30).
     */
    public synchronized void onDecodedRectangle(int encodingId, boolean updatesPixels) {
        if (state != State.VERIFYING || !updatesPixels) return;
        pixelUpdated = true;
        if (encodingId == targetPrimaryEncodingId) {
            targetObserved = true;
        } else if (EncodingCapabilities.isPixelEncoding(encodingId) && priorAdvertised.contains(encodingId)) {
            oldEncodingPixelsAfterFlush = true;
        }
    }

    /**
     * Called after the UI applies a validated frame. Transitions {@code VERIFYING -> EFFECTIVE}
     * ONLY when target encoding was observed with genuine pixel updates (UT-30).
     */
    public synchronized boolean onFrameApplied() {
        if (state != State.VERIFYING) return false;
        if (!targetObserved || !pixelUpdated) return false;
        frameApplied = true;
        state = State.EFFECTIVE;
        reason = "verified_effective";
        return true;
    }

    /** Checks verification timeout; initiates rollback if target encoding never became effective. */
    public synchronized TimeoutOutcome checkTimeout(long nowNs) {
        if (state != State.VERIFYING || flushedAtNs == 0L) return TimeoutOutcome.NONE;
        if (nowNs - flushedAtNs < verifyTimeoutNs) return TimeoutOutcome.NONE;
        state = State.ROLLING_BACK;
        if (oldEncodingPixelsAfterFlush && !targetObserved) {
            serverIgnoredSwitch = true;
            reason = "server_ignored_set_encodings";
            return TimeoutOutcome.ROLLBACK_SERVER_IGNORED;
        }
        reason = "verify_timeout";
        return TimeoutOutcome.ROLLBACK_VERIFY_TIMEOUT;
    }

    public synchronized Plan rollbackPlan() {
        return currentPlanLocked();
    }

    public synchronized void completeRollback(String failReason) {
        if (state == State.ROLLING_BACK) {
            state = State.FAILED;
            if (failReason != null && !failReason.isEmpty()) reason = failReason;
        }
    }

    /** Preempts any in-flight switch cleanly (e.g., recovery, disconnect, manual refresh, user change). */
    public synchronized Plan cancel(String cancelReason) {
        if (!isInFlight()) return null;
        Plan plan = currentPlanLocked();
        state = State.CANCELLED;
        reason = cancelReason == null ? "cancelled" : cancelReason;
        return plan;
    }

    public synchronized Snapshot snapshot() {
        return new Snapshot(state, switchGeneration, switchToken, priorMode, targetMode,
                targetPrimaryEncodingId, targetObserved, pixelUpdated, frameApplied,
                serverIgnoredSwitch, reason);
    }

    private Plan currentPlanLocked() {
        if (priorMode == null || targetMode == null) return null;
        return new Plan(switchGeneration, switchToken, priorMode, targetMode,
                priorAdvertised, targetAdvertised, targetPrimaryEncodingId);
    }
}
