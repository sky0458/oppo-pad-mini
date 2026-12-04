package io.github.externalvnc.repo.manager.rfb.quality;

import io.github.externalvnc.common.EncodingCapabilities;
import io.github.externalvnc.common.EncodingMode;
import io.github.externalvnc.common.EncodingSwitchEvent;
import io.github.externalvnc.repo.manager.rfb.codec.EncodingId;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * Pure-Java fully-bounded runtime mid-session {@code SetEncodings} coordinator (FR-03, BUG-03,
 * RT-06..RT-10, UT-29..UT-33).
 *
 * <p>Every non-terminal state has an explicit monotonic timeout plus a hard 60-second overall
 * transaction ceiling so an encoding switch can never hang indefinitely or leave
 * {@code verifyingAction = true} stuck. Enqueue, wire send start (with token re-verification),
 * wire flush, target pixel observation, exact {@code (targetFrameGeneration, targetFrameSequence)}
 * UI apply confirmation, and rollback wire confirmation are strictly separated.
 */
public final class EncodingSwitchCoordinator {
    public static final long DEFAULT_WAITING_BOUNDARY_TIMEOUT_NS = TimeUnit.SECONDS.toNanos(15);
    public static final long DEFAULT_QUEUED_TIMEOUT_NS = TimeUnit.SECONDS.toNanos(5);
    public static final long DEFAULT_SENDING_TIMEOUT_NS = TimeUnit.SECONDS.toNanos(15);
    public static final long DEFAULT_VERIFY_TIMEOUT_NS = TimeUnit.SECONDS.toNanos(10);
    public static final long DEFAULT_WAITING_APPLY_TIMEOUT_NS = TimeUnit.SECONDS.toNanos(5);
    public static final long DEFAULT_ROLLING_BACK_TIMEOUT_NS = TimeUnit.SECONDS.toNanos(10);
    public static final long DEFAULT_ROLLBACK_VERIFYING_TIMEOUT_NS = TimeUnit.SECONDS.toNanos(10);
    public static final long DEFAULT_MAX_TOTAL_SWITCH_NS = TimeUnit.SECONDS.toNanos(60);

    public record Config(
            long waitingBoundaryTimeoutNs,
            long queuedTimeoutNs,
            long sendingTimeoutNs,
            long waitingPixelsTimeoutNs,
            long waitingApplyTimeoutNs,
            long rollingBackTimeoutNs,
            long rollbackVerifyingTimeoutNs,
            long maxTotalSwitchNs) {

        public static Config defaults() {
            return new Config(
                    DEFAULT_WAITING_BOUNDARY_TIMEOUT_NS,
                    DEFAULT_QUEUED_TIMEOUT_NS,
                    DEFAULT_SENDING_TIMEOUT_NS,
                    DEFAULT_VERIFY_TIMEOUT_NS,
                    DEFAULT_WAITING_APPLY_TIMEOUT_NS,
                    DEFAULT_ROLLING_BACK_TIMEOUT_NS,
                    DEFAULT_ROLLBACK_VERIFYING_TIMEOUT_NS,
                    DEFAULT_MAX_TOTAL_SWITCH_NS);
        }
    }

    public enum State {
        IDLE,
        REQUESTED,
        WAITING_SAFE_BOUNDARY,
        QUEUED,
        SENDING,
        FLUSHED,
        WAITING_TARGET_PIXELS,
        WAITING_FRAME_APPLY,
        EFFECTIVE,
        ROLLING_BACK,
        ROLLBACK_VERIFYING,
        FAILED,
        CANCELLED
    }

    public enum TimeoutOutcome {
        NONE,
        FAILED_BEFORE_WIRE,
        ROLLBACK_SERVER_IGNORED,
        ROLLBACK_VERIFY_TIMEOUT,
        ROLLBACK_APPLY_TIMEOUT,
        ROLLBACK_TIMED_OUT
    }

    public record Plan(
            long switchGeneration,
            long switchToken,
            EncodingMode priorMode,
            EncodingMode targetMode,
            List<Integer> priorAdvertised,
            List<Integer> targetAdvertised,
            int targetPrimaryEncodingId) { }

    public record CancelResult(Plan plan, boolean wireWasSent) { }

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
            long targetFrameGeneration,
            long targetFrameSequence,
            EncodingSwitchEvent.Reason reasonCode,
            String reason) { }

    private final Config config;

    private State state = State.IDLE;
    private long switchGeneration;
    private long switchToken;
    private EncodingMode priorMode;
    private EncodingMode targetMode;
    private List<Integer> priorAdvertised = Collections.emptyList();
    private List<Integer> targetAdvertised = Collections.emptyList();
    private int targetPrimaryEncodingId = -1;
    private long startedAtNs;
    private long stateEnteredAtNs;
    private long flushedAtNs;
    private boolean wireSent;
    private boolean targetObserved;
    private boolean pixelUpdated;
    private boolean oldEncodingPixelsAfterFlush;
    private boolean frameApplied;
    private boolean serverIgnoredSwitch;
    private long targetFrameGeneration = -1L;
    private long targetFrameSequence = -1L;
    private EncodingSwitchEvent.Reason reasonCode = EncodingSwitchEvent.Reason.NONE;
    private String reason = "";

    public EncodingSwitchCoordinator() {
        this(Config.defaults());
    }

    public EncodingSwitchCoordinator(long verifyTimeoutNs) {
        long clamped = Math.max(TimeUnit.MILLISECONDS.toNanos(200), verifyTimeoutNs);
        this.config = new Config(
                DEFAULT_WAITING_BOUNDARY_TIMEOUT_NS,
                DEFAULT_QUEUED_TIMEOUT_NS,
                DEFAULT_SENDING_TIMEOUT_NS,
                clamped,
                DEFAULT_WAITING_APPLY_TIMEOUT_NS,
                DEFAULT_ROLLING_BACK_TIMEOUT_NS,
                DEFAULT_ROLLBACK_VERIFYING_TIMEOUT_NS,
                Math.max(DEFAULT_MAX_TOTAL_SWITCH_NS, clamped * 3L));
    }

    public EncodingSwitchCoordinator(Config config) {
        this.config = config == null ? Config.defaults() : config;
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
        return switch (state) {
            case REQUESTED, WAITING_SAFE_BOUNDARY, QUEUED, SENDING, FLUSHED,
                    WAITING_TARGET_PIXELS, WAITING_FRAME_APPLY,
                    ROLLING_BACK, ROLLBACK_VERIFYING -> true;
            case IDLE, EFFECTIVE, FAILED, CANCELLED -> false;
        };
    }

    public synchronized boolean isServerUnsupported() {
        return serverIgnoredSwitch;
    }

    public synchronized boolean isWaitingSafeBoundary() {
        return state == State.WAITING_SAFE_BOUNDARY;
    }

    public synchronized boolean wasWireSent() {
        return wireSent;
    }

    /** Convenience overload using {@link System#nanoTime()}. */
    public synchronized Plan requestSwitch(EncodingMode currentEffective,
                                           EncodingMode requestedTarget,
                                           List<Integer> currentAdvertised,
                                           List<Integer> nextAdvertised,
                                           boolean appleServer,
                                           boolean experimentalAuthorized,
                                           long token) {
        return requestSwitch(currentEffective, requestedTarget, currentAdvertised, nextAdvertised,
                appleServer, experimentalAuthorized, token, System.nanoTime());
    }

    /**
     * Initiates a mid-session encoding switch request. Transitions
     * {@code IDLE/terminal -> REQUESTED -> WAITING_SAFE_BOUNDARY} with monotonic start timestamp.
     */
    public synchronized Plan requestSwitch(EncodingMode currentEffective,
                                           EncodingMode requestedTarget,
                                           List<Integer> currentAdvertised,
                                           List<Integer> nextAdvertised,
                                           boolean appleServer,
                                           boolean experimentalAuthorized,
                                           long token,
                                           long nowNs) {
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
        startedAtNs = nowNs;
        stateEnteredAtNs = nowNs;
        flushedAtNs = 0L;
        wireSent = false;
        targetObserved = false;
        pixelUpdated = false;
        oldEncodingPixelsAfterFlush = false;
        frameApplied = false;
        targetFrameGeneration = -1L;
        targetFrameSequence = -1L;
        reasonCode = EncodingSwitchEvent.Reason.REQUESTED;
        reason = "requested";

        state = State.WAITING_SAFE_BOUNDARY;
        return currentPlanLocked();
    }

    /** Compatibility overload using {@link System#nanoTime()}. */
    public synchronized Plan takeReadyForBoundaryFlush() {
        return takeReadyForBoundaryFlush(System.nanoTime());
    }

    /**
     * Called when the reader reaches a safe RFB message boundary (never mid-rectangle).
     * Transitions {@code WAITING_SAFE_BOUNDARY -> QUEUED} and returns the switch {@link Plan}.
     */
    public synchronized Plan takeReadyForBoundaryFlush(long nowNs) {
        if (state != State.WAITING_SAFE_BOUNDARY) return null;
        state = State.QUEUED;
        stateEnteredAtNs = nowNs;
        reasonCode = EncodingSwitchEvent.Reason.QUEUED;
        reason = "boundary_flush_queued";
        return currentPlanLocked();
    }

    /**
     * Fails immediately if outbound queue rejected the task before the Writer could execute (RT-07).
     * No wire packet was sent, so no rollback SetEncodings is needed.
     */
    public synchronized Plan onEnqueueFailed(long expectedSwitchGeneration, long nowNs) {
        if (state != State.QUEUED || switchGeneration != expectedSwitchGeneration) return null;
        Plan plan = currentPlanLocked();
        state = State.FAILED;
        stateEnteredAtNs = nowNs;
        reasonCode = EncodingSwitchEvent.Reason.SEND_REJECTED;
        reason = "outbound_rejected";
        return plan;
    }

    /**
     * Called on the Writer thread immediately before writing {@code SetEncodings} on the wire (RT-08).
     * Re-verifies generation & state so a cancelled or timed-out switch NEVER writes to the socket.
     */
    public synchronized boolean beginSending(long expectedSwitchGeneration, long nowNs) {
        if (state != State.QUEUED || switchGeneration != expectedSwitchGeneration) return false;
        state = State.SENDING;
        stateEnteredAtNs = nowNs;
        reasonCode = EncodingSwitchEvent.Reason.SENDING;
        reason = "sending";
        return true;
    }

    /** Marks the outbound {@code SetEncodings} flushed on the wire and enters {@link State#WAITING_TARGET_PIXELS} (or promotes if fast loopback already delivered/applied target frame). */
    public synchronized boolean markFlushed(long expectedSwitchGeneration, long nowNs) {
        if ((state != State.SENDING && state != State.QUEUED)
                || switchGeneration != expectedSwitchGeneration) {
            return false;
        }
        wireSent = true;
        flushedAtNs = nowNs;
        stateEnteredAtNs = nowNs;
        if (targetObserved && pixelUpdated && targetFrameGeneration >= 0L && frameApplied) {
            commitEffectiveLocked();
            return true;
        }
        if (targetObserved && pixelUpdated && targetFrameGeneration >= 0L) {
            state = State.WAITING_FRAME_APPLY;
            reasonCode = EncodingSwitchEvent.Reason.TARGET_PIXELS_OBSERVED;
            reason = "waiting_frame_apply";
            return true;
        }
        state = State.WAITING_TARGET_PIXELS;
        reasonCode = EncodingSwitchEvent.Reason.FLUSHED;
        reason = "waiting_target_pixels";
        return true;
    }

    /** Records an I/O or execution failure during Writer send before flush completed. */
    public synchronized Plan onSendFailed(long expectedSwitchGeneration, long nowNs) {
        if ((state != State.QUEUED && state != State.SENDING)
                || switchGeneration != expectedSwitchGeneration) {
            return null;
        }
        Plan plan = currentPlanLocked();
        state = State.FAILED;
        stateEnteredAtNs = nowNs;
        reasonCode = EncodingSwitchEvent.Reason.SEND_FAILED;
        reason = "send_failed";
        return plan;
    }

    /**
     * Records one decoded pixel rectangle during verification.
     * Non-pixel state updates (e.g., MVS {@code QuantizationUpdate} / {@code STATE_UPDATE})
     * NEVER count as target encoding verification or pixel delivery (UT-30).
     */
    public synchronized boolean onDecodedRectangle(int encodingId, boolean updatesPixels) {
        if (!updatesPixels) return false;
        if (state == State.ROLLBACK_VERIFYING) {
            if (EncodingCapabilities.isPixelEncoding(encodingId) && priorAdvertised.contains(encodingId)) {
                state = State.FAILED;
                reason = "rollback_verified";
                return true;
            }
            return false;
        }
        if (state != State.SENDING && state != State.WAITING_TARGET_PIXELS
                && state != State.WAITING_FRAME_APPLY) {
            return false;
        }
        pixelUpdated = true;
        if (encodingId == targetPrimaryEncodingId) {
            targetObserved = true;
            return true;
        } else if (state != State.SENDING
                && EncodingCapabilities.isPixelEncoding(encodingId)
                && priorAdvertised.contains(encodingId)) {
            oldEncodingPixelsAfterFlush = true;
        }
        return false;
    }

    /**
     * Binds the exact validated frame {@code (frameGeneration, frameSequence)} that carries the
     * observed target-encoded pixels and transitions {@code WAITING_TARGET_PIXELS -> WAITING_FRAME_APPLY}
     * with its own bounded 5-second timeout (FR-03, RT-09, RT-10).
     */
    public synchronized boolean onTargetFramePublished(long frameGeneration, long frameSequence, long nowNs) {
        if (state == State.SENDING && targetObserved && pixelUpdated) {
            if (targetFrameGeneration < 0L) {
                targetFrameGeneration = frameGeneration;
                targetFrameSequence = frameSequence;
            }
            return true;
        }
        if (state != State.WAITING_TARGET_PIXELS || !targetObserved || !pixelUpdated) return false;
        targetFrameGeneration = frameGeneration;
        targetFrameSequence = frameSequence;
        state = State.WAITING_FRAME_APPLY;
        stateEnteredAtNs = nowNs;
        reasonCode = EncodingSwitchEvent.Reason.TARGET_PIXELS_OBSERVED;
        reason = "waiting_frame_apply";
        return true;
    }

    /** Legacy zero-arg overload for unit tests that do not bind a specific frame sequence. */
    public synchronized boolean onFrameApplied() {
        if (state == State.WAITING_FRAME_APPLY) {
            if (targetFrameGeneration >= 0L) return false;
            return commitEffectiveLocked();
        }
        if (state == State.WAITING_TARGET_PIXELS && targetObserved && pixelUpdated && targetFrameGeneration < 0L) {
            return commitEffectiveLocked();
        }
        return false;
    }

    /**
     * Confirms UI apply ONLY when {@code frameGeneration == targetFrameGeneration} AND
     * {@code frameSequence >= targetFrameSequence} (FR-03, RT-09, RT-10).
     */
    public synchronized boolean onFrameApplied(long frameGeneration, long frameSequence) {
        if (state == State.SENDING && targetObserved && pixelUpdated && targetFrameGeneration >= 0L
                && frameGeneration == targetFrameGeneration && frameSequence >= targetFrameSequence) {
            frameApplied = true;
            return false; // Wait for markFlushed to confirm wire write succeeded before committing.
        }
        if (state == State.WAITING_FRAME_APPLY) {
            if (targetFrameGeneration >= 0L) {
                if (frameGeneration != targetFrameGeneration || frameSequence < targetFrameSequence) {
                    return false;
                }
            }
            return commitEffectiveLocked();
        }
        if (state == State.WAITING_TARGET_PIXELS && targetObserved && pixelUpdated && targetFrameGeneration < 0L) {
            return commitEffectiveLocked();
        }
        return false;
    }

    private boolean commitEffectiveLocked() {
        frameApplied = true;
        state = State.EFFECTIVE;
        reasonCode = EncodingSwitchEvent.Reason.VERIFIED_EFFECTIVE;
        reason = "verified_effective";
        return true;
    }

    /**
     * Checks bounded timeout for EVERY non-terminal state plus the hard overall transaction ceiling
     * (FR-03, BUG-03, RT-06).
     */
    public synchronized TimeoutOutcome checkTimeout(long nowNs) {
        if (!isInFlight()) return TimeoutOutcome.NONE;

        if (startedAtNs > 0L && nowNs - startedAtNs >= config.maxTotalSwitchNs()) {
            state = State.FAILED;
            stateEnteredAtNs = nowNs;
            reasonCode = EncodingSwitchEvent.Reason.TOTAL_CEILING_TIMEOUT;
            reason = "total_ceiling_timeout";
            return wireSent ? TimeoutOutcome.ROLLBACK_TIMED_OUT : TimeoutOutcome.FAILED_BEFORE_WIRE;
        }

        long elapsedInState = Math.max(0L, nowNs - stateEnteredAtNs);
        return switch (state) {
            case REQUESTED, WAITING_SAFE_BOUNDARY -> {
                if (elapsedInState < config.waitingBoundaryTimeoutNs()) yield TimeoutOutcome.NONE;
                state = State.FAILED;
                stateEnteredAtNs = nowNs;
                reasonCode = EncodingSwitchEvent.Reason.BOUNDARY_TIMEOUT;
                reason = "waiting_boundary_timeout";
                yield TimeoutOutcome.FAILED_BEFORE_WIRE;
            }
            case QUEUED -> {
                if (elapsedInState < config.queuedTimeoutNs()) yield TimeoutOutcome.NONE;
                state = State.FAILED;
                stateEnteredAtNs = nowNs;
                reasonCode = EncodingSwitchEvent.Reason.QUEUE_TIMEOUT;
                reason = "queued_timeout";
                yield TimeoutOutcome.FAILED_BEFORE_WIRE;
            }
            case SENDING -> {
                if (elapsedInState < config.sendingTimeoutNs()) yield TimeoutOutcome.NONE;
                state = State.FAILED;
                stateEnteredAtNs = nowNs;
                reasonCode = EncodingSwitchEvent.Reason.SEND_TIMEOUT;
                reason = "sending_timeout";
                yield TimeoutOutcome.FAILED_BEFORE_WIRE;
            }
            case FLUSHED, WAITING_TARGET_PIXELS -> {
                long ref = flushedAtNs > 0L ? flushedAtNs : stateEnteredAtNs;
                if (nowNs - ref < config.waitingPixelsTimeoutNs()) yield TimeoutOutcome.NONE;
                state = State.ROLLING_BACK;
                stateEnteredAtNs = nowNs;
                if (oldEncodingPixelsAfterFlush && !targetObserved) {
                    serverIgnoredSwitch = true;
                    reasonCode = EncodingSwitchEvent.Reason.SERVER_IGNORED;
                    reason = "server_ignored_set_encodings";
                    yield TimeoutOutcome.ROLLBACK_SERVER_IGNORED;
                }
                reasonCode = EncodingSwitchEvent.Reason.VERIFY_TIMEOUT;
                reason = "verify_timeout";
                yield TimeoutOutcome.ROLLBACK_VERIFY_TIMEOUT;
            }
            case WAITING_FRAME_APPLY -> {
                if (elapsedInState < config.waitingApplyTimeoutNs()) yield TimeoutOutcome.NONE;
                state = State.ROLLING_BACK;
                stateEnteredAtNs = nowNs;
                reasonCode = EncodingSwitchEvent.Reason.APPLY_TIMEOUT;
                reason = "waiting_apply_timeout";
                yield TimeoutOutcome.ROLLBACK_APPLY_TIMEOUT;
            }
            case ROLLING_BACK -> {
                if (elapsedInState < config.rollingBackTimeoutNs()) yield TimeoutOutcome.NONE;
                state = State.FAILED;
                stateEnteredAtNs = nowNs;
                reasonCode = EncodingSwitchEvent.Reason.ROLLBACK_TIMEOUT;
                reason = "rollback_send_timeout";
                yield TimeoutOutcome.ROLLBACK_TIMED_OUT;
            }
            case ROLLBACK_VERIFYING -> {
                if (elapsedInState < config.rollbackVerifyingTimeoutNs()) yield TimeoutOutcome.NONE;
                state = State.FAILED;
                stateEnteredAtNs = nowNs;
                reasonCode = EncodingSwitchEvent.Reason.ROLLBACK_TIMEOUT;
                reason = "rollback_verify_timeout";
                yield TimeoutOutcome.ROLLBACK_TIMED_OUT;
            }
            case IDLE, EFFECTIVE, FAILED, CANCELLED -> TimeoutOutcome.NONE;
        };
    }

    public synchronized boolean beginRollbackSend(long expectedSwitchGeneration) {
        return state == State.ROLLING_BACK && switchGeneration == expectedSwitchGeneration;
    }

    public synchronized boolean markRollbackFlushed(long expectedSwitchGeneration, long nowNs,
                                                    boolean waitForPriorPixels) {
        if (state != State.ROLLING_BACK || switchGeneration != expectedSwitchGeneration) return false;
        stateEnteredAtNs = nowNs;
        if (waitForPriorPixels) {
            state = State.ROLLBACK_VERIFYING;
            return true;
        }
        state = State.FAILED;
        return true;
    }

    public synchronized Plan rollbackPlan() {
        return currentPlanLocked();
    }

    public synchronized void completeRollback(String failReason) {
        if (state == State.ROLLING_BACK || state == State.ROLLBACK_VERIFYING) {
            state = State.FAILED;
            if (failReason != null && !failReason.isEmpty()) reason = failReason;
        }
    }

    /** Preempts any in-flight switch cleanly and reports whether wire SetEncodings was already sent. */
    public synchronized CancelResult cancelDetailed(String cancelReason, EncodingSwitchEvent.Reason code) {
        if (!isInFlight()) return null;
        Plan plan = currentPlanLocked();
        boolean sent = wireSent;
        state = State.CANCELLED;
        reasonCode = code == null ? EncodingSwitchEvent.Reason.CANCELLED_PREEMPT : code;
        reason = cancelReason == null ? "cancelled" : cancelReason;
        return new CancelResult(plan, sent);
    }

    /** Preempts any in-flight switch cleanly (compatibility helper returning the cancelled Plan). */
    public synchronized Plan cancel(String cancelReason) {
        CancelResult res = cancelDetailed(cancelReason, EncodingSwitchEvent.Reason.CANCELLED_PREEMPT);
        return res == null ? null : res.plan();
    }

    public synchronized Snapshot snapshot() {
        return new Snapshot(state, switchGeneration, switchToken, priorMode, targetMode,
                targetPrimaryEncodingId, targetObserved, pixelUpdated, frameApplied,
                serverIgnoredSwitch, targetFrameGeneration, targetFrameSequence, reasonCode, reason);
    }

    public synchronized EncodingSwitchEvent toEvent() {
        EncodingSwitchEvent.Phase phase = switch (state) {
            case IDLE, REQUESTED -> EncodingSwitchEvent.Phase.REQUESTED;
            case WAITING_SAFE_BOUNDARY -> EncodingSwitchEvent.Phase.WAITING_SAFE_BOUNDARY;
            case QUEUED -> EncodingSwitchEvent.Phase.QUEUED;
            case SENDING -> EncodingSwitchEvent.Phase.SENDING;
            case FLUSHED, WAITING_TARGET_PIXELS -> EncodingSwitchEvent.Phase.WAITING_TARGET_PIXELS;
            case WAITING_FRAME_APPLY -> EncodingSwitchEvent.Phase.WAITING_FRAME_APPLY;
            case EFFECTIVE -> EncodingSwitchEvent.Phase.EFFECTIVE;
            case ROLLING_BACK -> EncodingSwitchEvent.Phase.ROLLING_BACK;
            case ROLLBACK_VERIFYING -> EncodingSwitchEvent.Phase.ROLLBACK_VERIFYING;
            case FAILED -> EncodingSwitchEvent.Phase.FAILED;
            case CANCELLED -> EncodingSwitchEvent.Phase.CANCELLED;
        };
        return new EncodingSwitchEvent(switchToken, switchGeneration, phase, priorMode, targetMode,
                state == State.EFFECTIVE, serverIgnoredSwitch, reasonCode);
    }

    private Plan currentPlanLocked() {
        if (priorMode == null || targetMode == null) return null;
        return new Plan(switchGeneration, switchToken, priorMode, targetMode,
                priorAdvertised, targetAdvertised, targetPrimaryEncodingId);
    }
}
