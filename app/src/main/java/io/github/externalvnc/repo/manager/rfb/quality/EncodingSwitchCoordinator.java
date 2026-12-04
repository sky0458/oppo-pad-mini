package io.github.externalvnc.repo.manager.rfb.quality;

import io.github.externalvnc.common.EncodingCapabilities;
import io.github.externalvnc.common.EncodingMode;
import io.github.externalvnc.common.EncodingSwitchEvent;
import io.github.externalvnc.common.EncodingSwitchEvent.Reason;
import io.github.externalvnc.repo.manager.rfb.codec.EncodingId;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;

/** Owns the transaction and all changes to the transport's immutable capability snapshot. */
public final class EncodingSwitchCoordinator {
    public static final long DEFAULT_WAITING_BOUNDARY_TIMEOUT_NS = TimeUnit.SECONDS.toNanos(15);
    public static final long DEFAULT_QUEUED_TIMEOUT_NS = TimeUnit.SECONDS.toNanos(5);
    public static final long DEFAULT_SENDING_TIMEOUT_NS = TimeUnit.SECONDS.toNanos(15);
    public static final long DEFAULT_VERIFY_TIMEOUT_NS = TimeUnit.SECONDS.toNanos(10);
    public static final long DEFAULT_WAITING_APPLY_TIMEOUT_NS = TimeUnit.SECONDS.toNanos(5);
    public static final long DEFAULT_ROLLING_BACK_TIMEOUT_NS = TimeUnit.SECONDS.toNanos(10);
    public static final long DEFAULT_ROLLBACK_VERIFYING_TIMEOUT_NS = TimeUnit.SECONDS.toNanos(10);
    public static final long DEFAULT_MAX_TOTAL_SWITCH_NS = TimeUnit.SECONDS.toNanos(60);

    public record Config(long waitingBoundaryTimeoutNs, long queuedTimeoutNs, long sendingTimeoutNs,
                         long waitingPixelsTimeoutNs, long waitingApplyTimeoutNs, long rollingBackTimeoutNs,
                         long rollbackVerifyingTimeoutNs, long maxTotalSwitchNs) {
        public static Config defaults() {
            return new Config(DEFAULT_WAITING_BOUNDARY_TIMEOUT_NS, DEFAULT_QUEUED_TIMEOUT_NS,
                    DEFAULT_SENDING_TIMEOUT_NS, DEFAULT_VERIFY_TIMEOUT_NS, DEFAULT_WAITING_APPLY_TIMEOUT_NS,
                    DEFAULT_ROLLING_BACK_TIMEOUT_NS, DEFAULT_ROLLBACK_VERIFYING_TIMEOUT_NS,
                    DEFAULT_MAX_TOTAL_SWITCH_NS);
        }
    }

    public enum State {
        IDLE, WAITING_SAFE_BOUNDARY, QUEUED, SENDING, CANCEL_PENDING,
        WAITING_TARGET_PIXELS, WAITING_FRAME_APPLY, EFFECTIVE,
        ROLLBACK_REQUESTED, ROLLBACK_QUEUED, ROLLBACK_SENDING, ROLLBACK_VERIFYING,
        ROLLBACK_UNCONFIRMED, ROLLBACK_FAILED, SEND_OUTCOME_UNKNOWN, FAILED, CANCELLED
    }

    public enum TimeoutOutcome {
        NONE, FAILED_BEFORE_WIRE, ROLLBACK_SERVER_IGNORED, ROLLBACK_VERIFY_TIMEOUT,
        ROLLBACK_APPLY_TIMEOUT, ROLLBACK_TIMED_OUT, SEND_UNKNOWN
    }

    public record Plan(long switchGeneration, long switchToken, EncodingMode priorMode,
                       EncodingMode targetMode, List<Integer> priorAdvertised,
                       List<Integer> targetAdvertised, int targetPrimaryEncodingId) {
        public Plan {
            priorAdvertised = Collections.unmodifiableList(new ArrayList<>(priorAdvertised));
            targetAdvertised = Collections.unmodifiableList(new ArrayList<>(targetAdvertised));
        }
    }

    public record CancelResult(Plan plan, boolean wireWasSent) { }

    public record Snapshot(State state, long switchGeneration, long switchToken, EncodingMode priorMode,
                           EncodingMode targetMode, int targetPrimaryEncodingId, boolean targetObserved,
                           boolean pixelUpdated, boolean frameApplied, boolean serverIgnoredSwitch,
                           long targetFrameGeneration, long targetFrameSequence,
                           Reason reasonCode, String reason, boolean rollbackObserved) { }

    private final Config config;
    private volatile EncodingCapabilities capabilities;
    private long capabilitiesRevision;
    private State state = State.IDLE;
    private Plan plan;
    private long nextGeneration, startedAt, enteredAt, rollbackStartedAt;
    private boolean wireSent, targetObserved, pixelUpdated, priorObserved, frameApplied;
    private boolean serverIgnored, rollbackObserved, frozen;
    private long targetFrameGeneration = -1, targetFrameSequence = -1;
    private Reason reason = Reason.NONE;

    public EncodingSwitchCoordinator() { this(Config.defaults()); }

    public EncodingSwitchCoordinator(long verifyTimeoutNs) {
        this(new Config(DEFAULT_WAITING_BOUNDARY_TIMEOUT_NS, DEFAULT_QUEUED_TIMEOUT_NS,
                DEFAULT_SENDING_TIMEOUT_NS, Math.max(TimeUnit.MILLISECONDS.toNanos(200), verifyTimeoutNs),
                DEFAULT_WAITING_APPLY_TIMEOUT_NS, DEFAULT_ROLLING_BACK_TIMEOUT_NS,
                DEFAULT_ROLLBACK_VERIFYING_TIMEOUT_NS, DEFAULT_MAX_TOTAL_SWITCH_NS));
    }

    public EncodingSwitchCoordinator(Config config) { this.config = config == null ? Config.defaults() : config; }

    public record CapabilityPublication(long revision, EncodingCapabilities capabilities) { }

    public synchronized void initialize(EncodingCapabilities negotiated) { publish(negotiated); }
    public EncodingCapabilities capabilities() { return capabilities; }
    public synchronized CapabilityPublication capabilityPublication() {
        return new CapabilityPublication(capabilitiesRevision, capabilities);
    }

    private void publish(EncodingCapabilities next) {
        if (capabilities == next) return;
        capabilities = next;
        capabilitiesRevision++;
    }

    public static int primaryEncodingForMode(EncodingMode mode, boolean appleServer) {
        return switch (EncodingPolicy.resolveEffectiveMode(mode, appleServer)) {
            case ARD_MVS_PREFERRED -> EncodingId.ARD_MVS;
            case ARD_THOUSANDS_PREFERRED -> EncodingId.ARD_THOUSANDS;
            case ZRLE_PREFERRED -> EncodingId.ZRLE;
            case AUTO, COMPATIBLE -> EncodingId.ZLIB;
        };
    }

    public synchronized boolean isInFlight() {
        return switch (state) {
            case WAITING_SAFE_BOUNDARY, QUEUED, SENDING, CANCEL_PENDING, WAITING_TARGET_PIXELS,
                    WAITING_FRAME_APPLY, ROLLBACK_REQUESTED, ROLLBACK_QUEUED, ROLLBACK_SENDING,
                    ROLLBACK_VERIFYING -> true;
            default -> false;
        };
    }

    public synchronized boolean isServerUnsupported() { return serverIgnored; }
    public synchronized boolean isWaitingSafeBoundary() { return state == State.WAITING_SAFE_BOUNDARY; }
    public synchronized boolean wasWireSent() { return wireSent; }

    public synchronized Plan requestSwitch(EncodingMode currentEffective, EncodingMode requestedTarget,
                                           List<Integer> currentAdvertised, List<Integer> nextAdvertised,
                                           boolean appleServer, boolean authorized, long token) {
        return requestSwitch(currentEffective, requestedTarget, currentAdvertised, nextAdvertised,
                appleServer, authorized, token, System.nanoTime());
    }

    public synchronized Plan requestSwitch(EncodingMode currentEffective, EncodingMode requestedTarget,
                                           List<Integer> currentAdvertised, List<Integer> nextAdvertised,
                                           boolean appleServer, boolean authorized, long token, long now) {
        if (!authorized || frozen || isInFlight() || requestedTarget == null) return null;
        if (capabilities != null) {
            currentEffective = capabilities.effectiveMode();
            currentAdvertised = capabilities.advertised();
        }
        EncodingMode target = EncodingPolicy.resolveEffectiveMode(requestedTarget, appleServer);
        if (currentEffective == null || target == currentEffective
                || currentAdvertised == null || nextAdvertised == null) return null;
        int primary = primaryEncodingForMode(target, appleServer);
        if (!nextAdvertised.contains(primary)) return null;
        plan = new Plan(++nextGeneration, token, currentEffective, target, currentAdvertised, nextAdvertised,
                primary);
        startedAt = now;
        wireSent = targetObserved = pixelUpdated = priorObserved = frameApplied = false;
        rollbackObserved = serverIgnored = false;
        targetFrameGeneration = targetFrameSequence = -1;
        if (capabilities != null) publish(capabilities.withRuntimeSwitchRequested(target));
        enter(State.WAITING_SAFE_BOUNDARY, Reason.REQUESTED, now);
        return plan;
    }

    public synchronized Plan requestAutomaticSwitch(EncodingMode target, List<Integer> proposed,
                                                    long token, long now) {
        EncodingCapabilities current = capabilities;
        if (current == null || !current.policyConfirmed() || target == null) return null;
        if (target.isExperimental() && !current.appleServer()) return null;
        int primary = primaryEncodingForMode(target, current.appleServer());
        if (!current.isDeviceVerified(primary)) return null;
        List<Integer> allowed = new ArrayList<>(proposed);
        allowed.removeIf(id -> EncodingCapabilities.isPixelEncoding(id) && !current.isDeviceVerified(id));
        return requestSwitch(current.effectiveMode(), target, current.advertised(), allowed,
                current.appleServer(), true, token, now);
    }

    public synchronized Plan takeReadyForBoundaryFlush() { return takeReadyForBoundaryFlush(System.nanoTime()); }

    public synchronized Plan takeReadyForBoundaryFlush(long now) {
        if (state != State.WAITING_SAFE_BOUNDARY) return null;
        enter(State.QUEUED, Reason.QUEUED, now);
        return plan;
    }

    public synchronized Plan takeRollbackForBoundaryFlush(long now) {
        if (state != State.ROLLBACK_REQUESTED) return null;
        enter(State.ROLLBACK_QUEUED, reason, now);
        return plan;
    }

    /** A new message started while the work waited behind another write. */
    public synchronized void deferQueued(long generation, boolean rollback, long now) {
        if (!matches(generation)) return;
        if (rollback && state == State.ROLLBACK_QUEUED) enter(State.ROLLBACK_REQUESTED, reason, now);
        if (!rollback && state == State.QUEUED) enter(State.WAITING_SAFE_BOUNDARY, reason, now);
    }

    public synchronized Plan onEnqueueFailed(long generation, long now) {
        if (!matches(generation)) return null;
        if (state == State.ROLLBACK_QUEUED) {
            freeze(State.ROLLBACK_FAILED, Reason.ROLLBACK_REJECTED, now);
        } else if (state == State.QUEUED) {
            abortBeforeWire(State.FAILED, Reason.SEND_REJECTED, now);
        } else return null;
        return plan;
    }

    public synchronized boolean beginSending(long generation, long now) {
        if (state != State.QUEUED || !matches(generation)) return false;
        if (capabilities != null) publish(capabilities.withRuntimeSendStarted(plan.targetAdvertised()));
        enter(State.SENDING, Reason.SENDING, now);
        return true;
    }

    public synchronized boolean beginRollbackSend(long generation, long now) {
        if (state != State.ROLLBACK_QUEUED || !matches(generation)) return false;
        enter(State.ROLLBACK_SENDING, reason, now);
        return true;
    }

    public synchronized boolean markFlushed(long generation, long now) {
        if (!isSendingTarget() || !matches(generation)) return false;
        wireSent = true;
        if (capabilities != null) {
            publish(capabilities.withRuntimeSwitchFlushed(plan.targetMode(), plan.targetAdvertised()));
        }
        if (state == State.CANCEL_PENDING) requestRollback(reason, now);
        else if (frameApplied) commit(now);
        else if (targetFrameGeneration >= 0) enter(State.WAITING_FRAME_APPLY, Reason.TARGET_PIXELS_OBSERVED, now);
        else enter(State.WAITING_TARGET_PIXELS, Reason.FLUSHED, now);
        return true;
    }

    public synchronized boolean markRollbackFlushed(long generation, long now) {
        if (state != State.ROLLBACK_SENDING || !matches(generation)) return false;
        if (capabilities != null) publish(capabilities.withUnconfirmedPolicy(plan.priorAdvertised()));
        enter(State.ROLLBACK_VERIFYING, Reason.ROLLBACK_FLUSHED, now);
        return true;
    }

    public synchronized Plan onSendFailed(long generation, long now) {
        if (!matches(generation)) return null;
        if (isSendingTarget()) freeze(State.SEND_OUTCOME_UNKNOWN, Reason.SEND_FAILED, now);
        else if (state == State.ROLLBACK_SENDING) freeze(State.ROLLBACK_FAILED, Reason.ROLLBACK_SEND_FAILED, now);
        else return null;
        return plan;
    }

    /** Returns the switch generation only for target pixels observed in the active transaction. */
    public synchronized long observeRectangle(int encodingId, boolean updatesPixels) {
        if (capabilities != null) publish(capabilities.withObserved(encodingId));
        if (!updatesPixels) return 0;
        if (state == State.ROLLBACK_VERIFYING) {
            recordRollbackEvidence(encodingId);
            return 0;
        }
        if (!observesTargetPixels()) return 0;
        pixelUpdated = true;
        if (encodingId == plan.targetPrimaryEncodingId()) {
            targetObserved = true;
            return plan.switchGeneration();
        }
        if (wireSent && plan.priorAdvertised().contains(encodingId)) priorObserved = true;
        return 0;
    }

    private boolean observesTargetPixels() {
        return state == State.SENDING || state == State.WAITING_TARGET_PIXELS || state == State.WAITING_FRAME_APPLY;
    }

    private void recordRollbackEvidence(int encodingId) {
        if (plan.priorAdvertised().contains(encodingId)) {
            rollbackObserved = true;
            reason = Reason.ROLLBACK_OBSERVED;
        }
    }

    public boolean onDecodedRectangle(int encodingId, boolean updatesPixels) {
        return observeRectangle(encodingId, updatesPixels) != 0;
    }

    public synchronized boolean onTargetFramePublished(long switchGeneration, long frameGeneration,
                                                        long frameSequence, long now) {
        if (!matches(switchGeneration) || !targetObserved || targetFrameGeneration >= 0) return false;
        if (state != State.SENDING && state != State.WAITING_TARGET_PIXELS) return false;
        targetFrameGeneration = frameGeneration;
        targetFrameSequence = frameSequence;
        if (wireSent) enter(State.WAITING_FRAME_APPLY, Reason.TARGET_PIXELS_OBSERVED, now);
        return true;
    }

    public synchronized boolean onTargetFramePublished(long frameGeneration, long frameSequence, long now) {
        return onTargetFramePublished(nextGeneration, frameGeneration, frameSequence, now);
    }

    public synchronized boolean onFrameApplied(long frameGeneration, long frameSequence) {
        return onFrameApplied(nextGeneration, frameGeneration, frameSequence);
    }

    public synchronized boolean onFrameApplied(long switchGeneration, long frameGeneration, long frameSequence) {
        if (!matches(switchGeneration) || targetFrameGeneration < 0
                || frameGeneration != targetFrameGeneration || frameSequence < targetFrameSequence) return false;
        if (state == State.SENDING) frameApplied = true;
        if (state != State.WAITING_FRAME_APPLY) return false;
        commit(System.nanoTime());
        return true;
    }

    public synchronized TimeoutOutcome checkTimeout(long now) {
        if (!isInFlight()) return TimeoutOutcome.NONE;
        boolean ceiling = now - startedAt >= config.maxTotalSwitchNs();
        long elapsed = now - enteredAt;
        return switch (state) {
            case WAITING_SAFE_BOUNDARY -> beforeWireTimeout(elapsed, config.waitingBoundaryTimeoutNs(),
                    ceiling, Reason.BOUNDARY_TIMEOUT, now);
            case QUEUED -> beforeWireTimeout(elapsed, config.queuedTimeoutNs(), ceiling, Reason.QUEUE_TIMEOUT, now);
            case SENDING, CANCEL_PENDING -> sendingTimeout(elapsed, config.sendingTimeoutNs(), ceiling, now);
            case WAITING_TARGET_PIXELS -> targetTimeout(elapsed, ceiling, now);
            case WAITING_FRAME_APPLY -> verificationTimeout(elapsed, config.waitingApplyTimeoutNs(),
                    ceiling, Reason.APPLY_TIMEOUT, TimeoutOutcome.ROLLBACK_APPLY_TIMEOUT, now);
            case ROLLBACK_REQUESTED, ROLLBACK_QUEUED -> rollbackTimeout(now - rollbackStartedAt,
                    config.rollingBackTimeoutNs(), ceiling, now);
            case ROLLBACK_SENDING -> sendingTimeout(now - rollbackStartedAt, config.rollingBackTimeoutNs(),
                    ceiling, now);
            case ROLLBACK_VERIFYING -> rollbackTimeout(elapsed, config.rollbackVerifyingTimeoutNs(), ceiling, now);
            default -> TimeoutOutcome.NONE;
        };
    }

    private TimeoutOutcome beforeWireTimeout(long elapsed, long limit, boolean ceiling, Reason why, long now) {
        if (!ceiling && elapsed < limit) return TimeoutOutcome.NONE;
        abortBeforeWire(State.FAILED, ceiling ? Reason.TOTAL_CEILING_TIMEOUT : why, now);
        return TimeoutOutcome.FAILED_BEFORE_WIRE;
    }

    private TimeoutOutcome sendingTimeout(long elapsed, long limit, boolean ceiling, long now) {
        if (!ceiling && elapsed < limit) return TimeoutOutcome.NONE;
        freeze(State.SEND_OUTCOME_UNKNOWN, ceiling ? Reason.TOTAL_CEILING_TIMEOUT : Reason.SEND_TIMEOUT, now);
        return TimeoutOutcome.SEND_UNKNOWN;
    }

    private TimeoutOutcome targetTimeout(long elapsed, boolean ceiling, long now) {
        boolean ignored = priorObserved && !targetObserved;
        TimeoutOutcome result = verificationTimeout(elapsed, config.waitingPixelsTimeoutNs(), ceiling,
                ignored ? Reason.SERVER_IGNORED : Reason.VERIFY_TIMEOUT,
                ignored ? TimeoutOutcome.ROLLBACK_SERVER_IGNORED : TimeoutOutcome.ROLLBACK_VERIFY_TIMEOUT, now);
        if (result == TimeoutOutcome.ROLLBACK_SERVER_IGNORED) serverIgnored = true;
        return result;
    }

    private TimeoutOutcome verificationTimeout(long elapsed, long limit, boolean ceiling, Reason why,
                                               TimeoutOutcome outcome, long now) {
        if (ceiling) return rollbackTimeout(elapsed, limit, true, now);
        if (elapsed < limit) return TimeoutOutcome.NONE;
        requestRollback(why, now);
        return outcome;
    }

    private TimeoutOutcome rollbackTimeout(long elapsed, long limit, boolean ceiling, long now) {
        if (!ceiling && elapsed < limit) return TimeoutOutcome.NONE;
        freeze(State.ROLLBACK_UNCONFIRMED, ceiling ? Reason.TOTAL_CEILING_TIMEOUT : Reason.ROLLBACK_TIMEOUT, now);
        return TimeoutOutcome.ROLLBACK_TIMED_OUT;
    }

    public synchronized CancelResult cancelDetailed(String detail, Reason why) {
        return cancelDetailed(why == null ? Reason.CANCELLED_PREEMPT : why, System.nanoTime());
    }

    public synchronized CancelResult cancelOwned(long token, Reason why, long now) {
        return plan == null || plan.switchToken() != token ? null : cancelDetailed(why, now);
    }

    public synchronized CancelResult cancelDetailed(Reason why, long now) {
        switch (state) {
            case WAITING_SAFE_BOUNDARY, QUEUED -> abortBeforeWire(State.CANCELLED, why, now);
            case SENDING -> state = State.CANCEL_PENDING; // Preserve the original send deadline.
            case WAITING_TARGET_PIXELS, WAITING_FRAME_APPLY -> requestRollback(why, now);
            default -> { return null; }
        }
        if (state == State.CANCEL_PENDING) reason = why;
        return new CancelResult(plan, wireSent);
    }

    public synchronized Plan cancel(String detail) {
        CancelResult result = cancelDetailed(detail, Reason.CANCELLED_PREEMPT);
        return result == null ? null : result.plan();
    }

    public synchronized void transportClosed(long now) {
        if (!isInFlight()) return;
        switch (state) {
            case WAITING_SAFE_BOUNDARY, QUEUED -> abortBeforeWire(State.CANCELLED, Reason.CANCELLED_DISCONNECT, now);
            case SENDING, CANCEL_PENDING, ROLLBACK_SENDING ->
                    freeze(State.SEND_OUTCOME_UNKNOWN, Reason.CANCELLED_DISCONNECT, now);
            default -> freeze(State.ROLLBACK_UNCONFIRMED, Reason.CANCELLED_DISCONNECT, now);
        }
    }

    public synchronized Snapshot snapshot() {
        return new Snapshot(state, nextGeneration, plan == null ? 0 : plan.switchToken(),
                plan == null ? null : plan.priorMode(), plan == null ? null : plan.targetMode(),
                plan == null ? -1 : plan.targetPrimaryEncodingId(), targetObserved, pixelUpdated, frameApplied,
                serverIgnored, targetFrameGeneration, targetFrameSequence, reason, reason.name(), rollbackObserved);
    }

    public synchronized EncodingSwitchEvent toEvent() {
        EncodingSwitchEvent.Phase phase = state == State.IDLE
                ? EncodingSwitchEvent.Phase.REQUESTED : EncodingSwitchEvent.Phase.valueOf(state.name());
        return new EncodingSwitchEvent(plan == null ? 0 : plan.switchToken(), nextGeneration, phase,
                plan == null ? null : plan.priorMode(), plan == null ? null : plan.targetMode(),
                state == State.EFFECTIVE, serverIgnored, reason);
    }

    private boolean matches(long generation) { return plan != null && generation == plan.switchGeneration(); }
    private boolean isSendingTarget() { return state == State.SENDING || state == State.CANCEL_PENDING; }

    private void enter(State next, Reason why, long now) {
        state = next;
        reason = why;
        enteredAt = now;
    }

    private void abortBeforeWire(State next, Reason why, long now) {
        if (capabilities != null) publish(capabilities.withRuntimeSwitchRolledBack(
                plan.priorMode(), plan.priorAdvertised()));
        enter(next, why, now);
    }

    private void requestRollback(Reason why, long now) {
        rollbackStartedAt = now;
        enter(State.ROLLBACK_REQUESTED, why, now);
    }

    private void freeze(State next, Reason why, long now) {
        frozen = true;
        if (capabilities != null) publish(capabilities.withUnconfirmedPolicy(capabilities.advertised()));
        enter(next, why, now);
    }

    private void commit(long now) {
        frameApplied = true;
        if (capabilities != null) publish(capabilities.withRuntimeSwitchCommitted(plan.targetPrimaryEncodingId()));
        enter(State.EFFECTIVE, Reason.VERIFIED_EFFECTIVE, now);
    }
}
