package io.github.externalvnc.service;

import io.github.externalvnc.common.FrameHealthReason;
import io.github.externalvnc.common.FrameHealthState;
import io.github.externalvnc.common.FramePipelineProgress;
import io.github.externalvnc.common.FrameRecoveryLevel;
import io.github.externalvnc.common.FrameRecoveryStatus;
import io.github.externalvnc.common.FrameRecoveryStatus.Phase;
import io.github.externalvnc.common.FrameRecoveryStatus.Result;
import io.github.externalvnc.common.LogLevel;
import io.github.externalvnc.common.OperationIdentity;
import io.github.externalvnc.common.OperationIdentity.OperationType;
import io.github.externalvnc.common.RecoveryRefreshEvent;
import io.github.externalvnc.common.RefreshReason;
import io.github.externalvnc.domain.FrameHealthMonitor;
import io.github.externalvnc.domain.FrameRecoveryBudget;
import io.github.externalvnc.domain.FrameRecoveryPolicy;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/**
 * Orchestrates single-flight tiered frame recovery (L1–L4) and manual refresh coordination
 * within one logical session (FR-08, FR-09, FR-10).
 *
 * <p>All evaluation and timeout handling is thread-safe and tagged with {@code (epoch, generation)}
 * so stale transport or layout callbacks are strictly ignored.
 */
final class FrameRecoveryController {
    static final long L1_TIMEOUT_MS = 3_000L;
    static final long L2_TIMEOUT_MS = 4_000L;
    static final long L3_TIMEOUT_MS = 10_000L;
    static final long L3_VERIFYING_TIMEOUT_MS = 6_000L;
    static final long L3_UNFLUSHED_SAFETY_MS = 15_000L;
    static final long MAX_LARGE_MESSAGE_EXTENSION_NS = TimeUnit.SECONDS.toNanos(60);
    static final long MIN_ACTIVE_BYTES_PER_SEC = 512L;

    interface Actions {
        default void triggerLocalRedraw(long epoch, long generation, boolean rebindOutput) { }
        default void triggerLocalRedraw(long epoch, long generation, long outputGeneration, boolean rebindOutput) {
            triggerLocalRedraw(epoch, generation, rebindOutput);
        }
        default boolean triggerLocalSnapshot(long epoch, long generation, FrameSnapshotCoordinator.Callback callback) {
            return false;
        }
        default boolean triggerLocalSnapshot(long epoch, long generation, long outputGeneration,
                                             FrameSnapshotCoordinator.Callback callback) {
            return triggerLocalSnapshot(epoch, generation, callback);
        }
        default boolean triggerRemoteRefresh(long epoch, long generation, RefreshReason reason) { return false; }
        default boolean triggerRemoteRefresh(OperationIdentity identity, RefreshReason reason) {
            return triggerRemoteRefresh(identity.session().transportEpoch(), identity.frame().frameGeneration(), reason);
        }
        default void cancelRemoteRefresh() { }
        default void cancelRemoteRefresh(OperationIdentity identity) { cancelRemoteRefresh(); }
        default void triggerLocalRedraw(OperationIdentity identity, boolean rebind) {
            triggerLocalRedraw(identity.session().transportEpoch(), identity.frame().frameGeneration(),
                    identity.output().outputGeneration(), rebind);
        }
        default boolean triggerLocalSnapshot(OperationIdentity identity, FrameSnapshotCoordinator.Callback callback) {
            return triggerLocalSnapshot(identity.session().transportEpoch(), identity.frame().frameGeneration(),
                    identity.output().outputGeneration(), callback);
        }
        default boolean triggerTransportReconnect(long epoch, String reason) { return false; }
        default boolean triggerTransportReconnect(OperationIdentity identity, String reason) {
            return triggerTransportReconnect(identity.session().transportEpoch(), reason);
        }
        void setDeltaSuppression(boolean suppress, boolean exhausted);
        void onStatusChanged(FrameRecoveryStatus status);
        void log(LogLevel level, String category, String message);
    }

    private final FrameHealthMonitor monitor;
    private final FrameRecoveryPolicy policy;
    private final FrameRecoveryBudget budget;
    private final LongSupplier clock;
    private final Actions actions;

    private FrameHealthState healthState = FrameHealthState.WAITING_SEED;
    private FrameHealthReason healthReason = FrameHealthReason.WAITING_INITIAL_SEED;
    private Phase phase = Phase.IDLE;
    private FrameRecoveryLevel activeLevel = FrameRecoveryLevel.NONE;
    private Result lastResult = Result.NONE;
    private FrameRecoveryLevel lastLevel = FrameRecoveryLevel.NONE;
    private int attemptInLevel;
    private int totalRecoveries;
    private long stateSinceNs;
    private boolean manualActive;
    private boolean exhausted;

    private FrameHealthState originState = FrameHealthState.WAITING_SEED;
    private long activeEpoch;
    private long activeGeneration;
    private long activeOutputGeneration;
    private long activeToken, logicalSessionId;
    private OperationIdentity remoteRefresh;
    private long remoteSendStartedAt;
    private Applied earlyApplied;

    private record Applied(long sequence, boolean baseline, long pixelAt, long appliedAt) { }
    private long targetDrawSequence;
    private long l2BaselineSequence;
    private long lastRecoveredSequence;
    private long priorPixelChangeNs;
    private long latestObservedPixelChangeNs;
    private long actionStartedNs;
    private long l3FlushedAtNs;
    private long l3VerifyingSinceNs;
    private boolean l3Flushed;
    private boolean l3ObservedPixels;
    private boolean l3RequiresFullSeed;
    private RefreshReason activeL3Reason;
    private boolean manualLocalRebuildPending;
    private long lastProbedInputSentNs;
    private long waitingSeedSinceNs;
    private long stableSyncedSinceNs;
    private long lastDebugLogNs;

    FrameRecoveryController(FrameHealthMonitor monitor, FrameRecoveryPolicy policy,
                            FrameRecoveryBudget budget, LongSupplier clock, Actions actions) {
        this.monitor = monitor;
        this.policy = policy;
        this.budget = budget;
        this.clock = clock;
        this.actions = actions;
        this.stateSinceNs = clock.getAsLong();
    }

    synchronized void resetForNewLogicalSession(long nowNs) {
        retireRemoteRefresh();
        activeToken++;
        budget.resetAll();
        healthState = FrameHealthState.WAITING_SEED;
        healthReason = FrameHealthReason.WAITING_INITIAL_SEED;
        phase = Phase.IDLE;
        activeLevel = FrameRecoveryLevel.NONE;
        lastResult = Result.NONE;
        lastLevel = FrameRecoveryLevel.NONE;
        attemptInLevel = 0;
        totalRecoveries = 0;
        stateSinceNs = nowNs;
        manualActive = false;
        exhausted = false;
        activeEpoch = 0L;
        activeGeneration = 0L;
        activeOutputGeneration = 0L;
        targetDrawSequence = 0L;
        l2BaselineSequence = 0L;
        lastRecoveredSequence = 0L;
        priorPixelChangeNs = 0L;
        actionStartedNs = 0L;
        l3FlushedAtNs = 0L;
        l3VerifyingSinceNs = 0L;
        l3Flushed = false;
        l3ObservedPixels = false;
        l3RequiresFullSeed = false;
        activeL3Reason = null;
        manualLocalRebuildPending = false;
        lastProbedInputSentNs = 0L;
        waitingSeedSinceNs = nowNs;
        stableSyncedSinceNs = 0L;
        publishStatusLocked();
    }

    synchronized void onTransportStarted(long nextEpoch, long nowNs) {
        onTransportStarted(0, nextEpoch, nowNs);
    }

    synchronized void onTransportStarted(long sessionId, long nextEpoch, long nowNs) {
        logicalSessionId = sessionId;
        remoteRefresh = null;
        earlyApplied = null;
        remoteSendStartedAt = 0;
        boolean wasL4 = activeLevel == FrameRecoveryLevel.L4_RECONNECT_TRANSPORT
                && (phase == Phase.RECOVERING || phase == Phase.VERIFYING);
        activeToken++;
        activeEpoch = nextEpoch;
        activeGeneration = 0L;
        manualActive = false;
        manualLocalRebuildPending = false;
        exhausted = false;
        l3Flushed = false;
        l3FlushedAtNs = 0L;
        l3VerifyingSinceNs = 0L;
        l3ObservedPixels = false;
        l3RequiresFullSeed = false;
        activeL3Reason = null;
        l2BaselineSequence = 0L;
        latestObservedPixelChangeNs = 0L;
        lastProbedInputSentNs = 0L;
        waitingSeedSinceNs = nowNs;
        stableSyncedSinceNs = 0L;
        if (wasL4) {
            phase = Phase.VERIFYING;
            healthState = FrameHealthState.RECOVERING;
            healthReason = FrameHealthReason.RECOVERY_ACTIVE;
        } else {
            phase = Phase.IDLE;
            activeLevel = FrameRecoveryLevel.NONE;
            attemptInLevel = 0;
            healthState = FrameHealthState.WAITING_SEED;
            healthReason = FrameHealthReason.WAITING_INITIAL_SEED;
        }
        stateSinceNs = nowNs;
        publishStatusLocked();
    }

    synchronized void onGenerationChanged(long epoch, long nextGeneration, long nowNs) {
        if (epoch != activeEpoch) return;
        activeGeneration = nextGeneration;
        waitingSeedSinceNs = nowNs;
        stableSyncedSinceNs = 0L;
        // A resize or remote display switch invalidates in-flight L1/L2/L3 recovery for the old layout (IT-12).
        if ((phase == Phase.RECOVERING || phase == Phase.VERIFYING)
                && activeLevel != FrameRecoveryLevel.L4_RECONNECT_TRANSPORT) {
            cancelActiveLocked("LAYOUT_CHANGED", nowNs, false);
        }
    }

    /** Cancels in-flight local-output recovery (L1/L2) when Pad/HDMI output generation changes (FIX-04). */
    synchronized void onOutputGenerationChanged(long nextOutputGeneration, long nowNs) {
        if (nextOutputGeneration <= 0L || nextOutputGeneration == activeOutputGeneration) return;
        activeOutputGeneration = nextOutputGeneration;
        if ((phase == Phase.RECOVERING || phase == Phase.VERIFYING)
                && (activeLevel == FrameRecoveryLevel.L1_LOCAL_REDRAW
                || activeLevel == FrameRecoveryLevel.L2_LOCAL_SNAPSHOT)) {
            cancelActiveLocked("OUTPUT_CHANGED", nowNs, false);
        }
    }

    /**
     * Evaluates current pipeline progress on the 1-second monitor cadence (safe to run on a
     * background scheduler thread independent of the Android UI main thread).
     */
    void evaluate(long nowNs, FramePipelineProgress.Snapshot progress,
                  boolean connected, boolean synced, boolean transportStalled,
                  boolean autoReconnect, boolean reconnectBudgetAvailable) {
        if (progress == null || !connected) return;

        Runnable postLockAction = null;
        synchronized (this) {
            if (progress.epoch() != activeEpoch) return;
            if (progress.lastActualPixelChangeNs() > latestObservedPixelChangeNs) {
                latestObservedPixelChangeNs = progress.lastActualPixelChangeNs();
            }
            if (progress.generation() != activeGeneration) {
                activeGeneration = progress.generation();
                if (!progress.framebufferComplete() && waitingSeedSinceNs == 0L) {
                    waitingSeedSinceNs = nowNs;
                }
            }
            if (progress.framebufferComplete()) {
                waitingSeedSinceNs = 0L;
            } else if (waitingSeedSinceNs == 0L) {
                waitingSeedSinceNs = nowNs;
            }

            // 1. If recovery is active, evaluate active-level timeout / large-message extension first.
            if (phase == Phase.RECOVERING || phase == Phase.VERIFYING) {
                if ((activeLevel == FrameRecoveryLevel.L1_LOCAL_REDRAW
                        || activeLevel == FrameRecoveryLevel.L2_LOCAL_SNAPSHOT)
                        && activeOutputGeneration > 0L
                        && progress.outputGeneration() > 0L
                        && progress.outputGeneration() != activeOutputGeneration) {
                    activeOutputGeneration = progress.outputGeneration();
                    cancelActiveLocked("OUTPUT_CHANGED", nowNs, false);
                    return;
                }
                if (activeLevel == FrameRecoveryLevel.L1_LOCAL_REDRAW) {
                    if (progress.drawnSequence() >= targetDrawSequence && targetDrawSequence > 0L) {
                        lastRecoveredSequence = progress.drawnSequence();
                        completeRecoveryLocked(nowNs, "DRAW_CONFIRMED");
                        return;
                    }
                    if (!progress.outputVisible() || progress.outputSwitching()) {
                        cancelActiveLocked("OUTPUT_SUSPENDED", nowNs, false);
                        return;
                    }
                    if (nowNs - actionStartedNs >= TimeUnit.MILLISECONDS.toNanos(L1_TIMEOUT_MS)) {
                        postLockAction = handleLevelFailureLocked(nowNs, progress, autoReconnect,
                                reconnectBudgetAvailable, "L1_TIMED_OUT");
                    }
                } else if (activeLevel == FrameRecoveryLevel.L3_REMOTE_REFRESH) {
                    boolean largeMessageActive = isLargeMessageActivelyReading(nowNs, progress, actionStartedNs);
                    if (!l3ObservedPixels && (logicalSessionId == 0 || l3Flushed)
                            && progress.lastActualPixelChangeNs() > Math.max(priorPixelChangeNs, remoteSendStartedAt - 1)) {
                        l3ObservedPixels = true;
                        l3VerifyingSinceNs = nowNs;
                        phase = Phase.VERIFYING;
                    }
                    boolean timedOut = false;
                    String timeoutReason = "L3_TIMED_OUT";
                    if (l3ObservedPixels) {
                        // FIX-01: L3 VERIFYING has an independent bounded timeout if full-frame UI apply stalls.
                        if (l3VerifyingSinceNs > 0L
                                && nowNs - l3VerifyingSinceNs >= TimeUnit.MILLISECONDS.toNanos(L3_VERIFYING_TIMEOUT_MS)) {
                            timedOut = true;
                            timeoutReason = "L3_VERIFY_TIMED_OUT";
                        }
                    } else if (!largeMessageActive) {
                        if (l3Flushed && nowNs - l3FlushedAtNs >= TimeUnit.MILLISECONDS.toNanos(L3_TIMEOUT_MS)) {
                            timedOut = true;
                        } else if (!l3Flushed && nowNs - actionStartedNs >= TimeUnit.MILLISECONDS.toNanos(L3_UNFLUSHED_SAFETY_MS)) {
                            timedOut = true;
                        }
                    }
                    if (timedOut) {
                        if (manualActive) {
                            actions.log(LogLevel.WARN, "FRAME_RECOVERY",
                                    "Refresh timed out epoch=" + activeEpoch + " generation=" + activeGeneration
                                            + " reason=" + timeoutReason);
                        }
                        postLockAction = handleLevelFailureLocked(nowNs, progress, autoReconnect,
                                reconnectBudgetAvailable, timeoutReason);
                    }
                }
            } else {
                // 2. Evaluate independent FrameHealthMonitor.
                boolean probeWaiting = activeLevel == FrameRecoveryLevel.L3_REMOTE_REFRESH && l3Flushed;
                var obs = new FrameHealthMonitor.Observation(
                        progress, true, false, exhausted, transportStalled,
                        probeWaiting, l3FlushedAtNs, priorPixelChangeNs,
                        waitingSeedSinceNs, lastProbedInputSentNs);
                FrameHealthMonitor.Assessment assessment = monitor.evaluate(nowNs, obs);
                FrameHealthState prevState = healthState;
                FrameHealthReason prevReason = healthReason;
                healthState = assessment.state();
                healthReason = assessment.reason();
                if (healthState != prevState || healthReason != prevReason) {
                    stateSinceNs = nowNs;
                    LogLevel logLevel = (healthState == FrameHealthState.CURRENT || healthState == FrameHealthState.IDLE
                            || healthState == FrameHealthState.SUSPENDED || healthState == FrameHealthState.WAITING_SEED)
                            ? LogLevel.DEBUG : LogLevel.INFO;
                    actions.log(logLevel, "FRAME_HEALTH",
                            "state=" + healthState + " reason=" + healthReason
                                    + " epoch=" + progress.epoch() + " gen=" + progress.generation()
                                    + " pub=" + progress.publishedSequence()
                                    + " enq=" + progress.enqueuedSequence()
                                    + " app=" + progress.appliedSequence()
                                    + " drw=" + progress.drawnSequence());
                    publishStatusLocked();
                } else if (nowNs - lastDebugLogNs >= TimeUnit.SECONDS.toNanos(4)) {
                    lastDebugLogNs = nowNs;
                    actions.log(LogLevel.DEBUG, "FRAME_HEALTH",
                            "state=" + healthState + " reason=" + healthReason
                                    + " pub=" + progress.publishedSequence()
                                    + " enq=" + progress.enqueuedSequence()
                                    + " app=" + progress.appliedSequence()
                                    + " drw=" + progress.drawnSequence());
                }

                // 3. Reset budgets after 60s of continuous healthy & synced stability.
                if (synced && (healthState == FrameHealthState.CURRENT || healthState == FrameHealthState.IDLE)) {
                    if (stableSyncedSinceNs == 0L) stableSyncedSinceNs = nowNs;
                    if (budget.onStableSince(stableSyncedSinceNs, nowNs)) {
                        actions.log(LogLevel.DEBUG, "FRAME_RECOVERY", "Recovery budget reset after 60s stable operation");
                    }
                } else {
                    stableSyncedSinceNs = 0L;
                }

                // 4. Select lowest-cost initial recovery action if evidence warrants it.
                if (healthState == FrameHealthState.DRAW_STALLED
                        || healthState == FrameHealthState.PUBLISH_STALLED
                        || healthState == FrameHealthState.APPLY_STALLED
                        || healthState == FrameHealthState.RECEIVE_STALLED
                        || (healthState == FrameHealthState.SUSPECTED && assessment.suggestRemoteProbe())
                        || (healthState == FrameHealthState.WAITING_SEED && assessment.suggestRemoteProbe())) {
                    FrameRecoveryLevel selected = policy.selectInitialLevel(
                            healthState, assessment.suggestRemoteProbe(), progress.framebufferComplete(),
                            autoReconnect, reconnectBudgetAvailable, budget, nowNs);
                    if (selected != FrameRecoveryLevel.NONE) {
                        originState = healthState;
                        if (healthState == FrameHealthState.SUSPECTED && progress.lastMeaningfulInputSentNs() > 0L) {
                            lastProbedInputSentNs = progress.lastMeaningfulInputSentNs();
                        }
                        postLockAction = startLevelLocked(selected, false, nowNs, progress);
                    } else if (healthState == FrameHealthState.DRAW_STALLED
                            || healthState == FrameHealthState.PUBLISH_STALLED
                            || healthState == FrameHealthState.APPLY_STALLED
                            || healthState == FrameHealthState.RECEIVE_STALLED) {
                        enterExhaustedLocked(nowNs, "BUDGET_EXHAUSTED");
                    }
                }
            }
        }
        if (postLockAction != null) postLockAction.run();
    }

    /**
     * Coordinated user-initiated manual refresh (FR-10 §5.32–5.33):
     * cancels conflicting automatic recovery, clears local exhaustion block, rebuilds local snapshot
     * immediately if valid/complete, and sends a coalesced remote full refresh + Apple re-subscribe.
     */
    boolean startManualRefresh(long nowNs, FramePipelineProgress.Snapshot progress) {
        if (progress == null) return false;
        Runnable action;
        synchronized (this) {
            if (progress.epoch() != activeEpoch) return false;
            if (phase == Phase.RECOVERING || phase == Phase.VERIFYING) {
                cancelActiveLocked("PREEMPTED_BY_MANUAL_REFRESH", nowNs, false);
            }
            exhausted = false;
            manualActive = true;
            originState = healthState;
            activeGeneration = progress.generation();
            if (progress.outputGeneration() > 0L) activeOutputGeneration = progress.outputGeneration();
            activeToken++;
            long token = activeToken;
            OperationIdentity request = beginRemoteRefresh(progress.generation());
            OperationIdentity local = operation(OperationType.LOCAL_SNAPSHOT, progress.generation(), progress.outputGeneration());
            long epoch = activeEpoch;
            long gen = activeGeneration;
            phase = Phase.RECOVERING;
            activeLevel = FrameRecoveryLevel.L3_REMOTE_REFRESH;
            healthState = FrameHealthState.RECOVERING;
            healthReason = FrameHealthReason.RECOVERY_ACTIVE;
            attemptInLevel = 1;
            totalRecoveries++;
            stateSinceNs = nowNs;
            actionStartedNs = nowNs;
            priorPixelChangeNs = progress.lastActualPixelChangeNs();
            l3Flushed = false;
            l3FlushedAtNs = 0L;
            l3VerifyingSinceNs = 0L;
            l3ObservedPixels = false;
            l3RequiresFullSeed = false;
            activeL3Reason = RefreshReason.USER_REFRESH;
            manualLocalRebuildPending = progress.framebufferComplete();
            actions.setDeltaSuppression(false, false);
            actions.log(LogLevel.INFO, "FRAME_RECOVERY",
                    "Manual refresh requested epoch=" + epoch + " generation=" + gen
                            + " localComplete=" + progress.framebufferComplete());
            publishStatusLocked();
            boolean tryLocal = progress.framebufferComplete();
            action = () -> {
                if (tryLocal) {
                    actions.triggerLocalSnapshot(local, new FrameSnapshotCoordinator.Callback() {
                        @Override public void onUnavailable(long e, long g) {
                            synchronized (FrameRecoveryController.this) {
                                if (activeToken == token) manualLocalRebuildPending = false;
                            }
                        }
                        @Override public void onTimedOut(long e, long g) {
                            synchronized (FrameRecoveryController.this) {
                                if (activeToken == token) manualLocalRebuildPending = false;
                            }
                        }
                    });
                }
                boolean sent = actions.triggerRemoteRefresh(request, RefreshReason.USER_REFRESH);
                if (!sent) {
                    synchronized (FrameRecoveryController.this) {
                        if (activeToken == token) {
                            retireRemoteRefresh();
                            phase = Phase.FAILED;
                            lastResult = Result.FAILED;
                            lastLevel = FrameRecoveryLevel.L3_REMOTE_REFRESH;
                            activeLevel = FrameRecoveryLevel.NONE;
                            activeL3Reason = null;
                            manualActive = false;
                            publishStatusLocked();
                        }
                    }
                }
            };
        }
        action.run();
        return true;
    }

    synchronized void onRefreshFlushed(long epoch, RefreshReason reason, long flushedAtNs, boolean appleResubscribed) {
        onRefreshFlushed(epoch, 0L, reason, flushedAtNs, appleResubscribed);
    }

    synchronized void onRefreshFlushed(long epoch, long generation, RefreshReason reason,
                                       long flushedAtNs, boolean appleResubscribed) {
        if (logicalSessionId != 0 || epoch != activeEpoch) return;
        if (generation > 0L && activeGeneration > 0L && generation != activeGeneration) return;
        if ((phase == Phase.RECOVERING || phase == Phase.VERIFYING)
                && activeLevel == FrameRecoveryLevel.L3_REMOTE_REFRESH) {
            if (activeL3Reason != null && reason != null && reason != activeL3Reason) return;
            if (flushedAtNs > 0L && flushedAtNs < actionStartedNs) return;
            l3Flushed = true;
            l3FlushedAtNs = flushedAtNs;
            if (manualActive) {
                actions.log(LogLevel.INFO, "FRAME_RECOVERY",
                        "Remote refresh sent reason=" + reason + " applePush=" + appleResubscribed);
            }
        }
    }

    void onRefreshTimedOut(long epoch, RefreshReason reason, long flushedAtNs,
                           FramePipelineProgress.Snapshot progress,
                           boolean autoReconnect, boolean reconnectBudgetAvailable) {
        onRefreshTimedOut(epoch, 0L, reason, flushedAtNs, progress, autoReconnect, reconnectBudgetAvailable);
    }

    void onRefreshTimedOut(long epoch, long generation, RefreshReason reason, long flushedAtNs,
                           FramePipelineProgress.Snapshot progress,
                           boolean autoReconnect, boolean reconnectBudgetAvailable) {
        Runnable postLock = null;
        synchronized (this) {
            if (logicalSessionId != 0 || epoch != activeEpoch) return;
            if (generation > 0L && activeGeneration > 0L && generation != activeGeneration) return;
            if ((phase == Phase.RECOVERING || phase == Phase.VERIFYING)
                    && activeLevel == FrameRecoveryLevel.L3_REMOTE_REFRESH
                    && !l3ObservedPixels) {
                if (activeL3Reason != null && reason != null && reason != activeL3Reason) return;
                if (!l3Flushed || (flushedAtNs > 0L && l3FlushedAtNs > 0L && flushedAtNs != l3FlushedAtNs)) return;
                long nowNs = clock.getAsLong();
                if (manualActive) {
                    actions.log(LogLevel.WARN, "FRAME_RECOVERY",
                            "Refresh timed out epoch=" + activeEpoch + " reason=" + reason);
                }
                postLock = handleLevelFailureLocked(nowNs, progress, autoReconnect,
                        reconnectBudgetAvailable, "COORDINATOR_TIMEOUT");
            }
        }
        if (postLock != null) postLock.run();
    }

    void onRemoteRefreshEvent(RecoveryRefreshEvent event, FramePipelineProgress.Snapshot progress,
                              boolean autoReconnect, boolean reconnectBudgetAvailable) {
        Runnable next = null;
        synchronized (this) {
            if (!event.identity().equals(remoteRefresh)) return;
            long now = clock.getAsLong();
            switch (event.phase()) {
                case SENDING -> remoteSendStartedAt = event.flushedAtNs();
                case FLUSHED -> {
                    l3Flushed = true;
                    l3FlushedAtNs = event.flushedAtNs();
                    if (manualActive) actions.log(LogLevel.INFO, "FRAME_RECOVERY",
                            "Remote refresh sent reason=" + event.reason() + " applePush=" + event.appleResubscribed());
                    if (earlyApplied != null) {
                        Applied applied = earlyApplied;
                        earlyApplied = null;
                        considerRemoteFrame(applied.sequence(), applied.baseline(), applied.pixelAt(), applied.appliedAt());
                    }
                }
                case TIMED_OUT -> {
                    if (l3Flushed && !l3ObservedPixels && l3FlushedAtNs == event.flushedAtNs()) {
                        next = handleLevelFailureLocked(now, progress, autoReconnect, reconnectBudgetAvailable,
                                "COORDINATOR_TIMEOUT");
                    }
                }
                case REJECTED -> enterExhaustedLocked(now, "L3_SEND_REJECTED");
                case SUPERSEDED, CANCELLED -> cancelActiveLocked(event.phase().name(), now, true);
            }
        }
        if (next != null) next.run();
    }

    synchronized boolean isCurrentOperation(OperationIdentity identity) {
        if (identity.operationType() == OperationType.FRAME_RECOVERY_L3) return identity.equals(remoteRefresh);
        return activeToken == identity.operationToken()
                && identity.matchesSession(logicalSessionId, activeEpoch)
                && identity.frame().frameGeneration() == activeGeneration
                && identity.matchesOutput(activeOutputGeneration);
    }

    private OperationIdentity operation(OperationType type, long generation, long output) {
        return OperationIdentity.of(logicalSessionId, activeEpoch, generation, 0, output, activeToken, type);
    }

    private OperationIdentity beginRemoteRefresh(long generation) {
        remoteSendStartedAt = 0;
        earlyApplied = null;
        remoteRefresh = operation(OperationType.FRAME_RECOVERY_L3, generation, 0);
        return remoteRefresh;
    }

    private void retireRemoteRefresh() {
        OperationIdentity previous = remoteRefresh;
        remoteRefresh = null;
        earlyApplied = null;
        if (previous != null) actions.cancelRemoteRefresh(previous);
    }

    /** Called by SessionService when a frame is applied on the UI thread (FR-04, FR-09 §5.31, FIX-07, UT-17/20/21). */
    synchronized void onFrameApplied(long epoch, long generation, long sequence, boolean fullFrame,
                                     long actualPixelChangeNs, long nowNs) {
        if (epoch != activeEpoch) return; // UT-20: Ignore stale epoch callbacks.

        // Even if previously exhausted, a newly applied valid complete frame restores health (FR-04, FIX-02, UT-11).
        if (fullFrame && exhausted && generation == activeGeneration) {
            exhausted = false;
            budget.resetCurrentFault();
            phase = Phase.SUCCEEDED;
            lastResult = Result.SUCCEEDED;
            lastRecoveredSequence = sequence;
            healthState = FrameHealthState.CURRENT;
            healthReason = FrameHealthReason.NONE;
            stateSinceNs = nowNs;
            actions.setDeltaSuppression(false, false);
            actions.log(LogLevel.INFO, "FRAME_RECOVERY",
                    "Recovered from exhausted state via valid complete frame gen=" + generation + " seq=" + sequence);
            publishStatusLocked();
            return;
        }

        if (phase != Phase.RECOVERING && phase != Phase.VERIFYING) return;

        if (activeLevel == FrameRecoveryLevel.L4_RECONNECT_TRANSPORT) {
            if (fullFrame) {
                activeGeneration = generation;
                lastRecoveredSequence = sequence;
                completeRecoveryLocked(nowNs, "TRANSPORT_RESYNCED");
            }
            return;
        }

        if (generation != activeGeneration) return; // UT-21: Ignore stale generation callbacks.

        if (activeLevel == FrameRecoveryLevel.L2_LOCAL_SNAPSHOT) {
            // FIX-07: Only confirm L2 once a full frame newer than the pre-recovery applied baseline is applied.
            if (fullFrame && sequence > l2BaselineSequence) {
                lastRecoveredSequence = sequence;
                completeRecoveryLocked(nowNs, "LOCAL_SNAPSHOT_APPLIED");
            }
            return;
        }

        if (activeLevel == FrameRecoveryLevel.L3_REMOTE_REFRESH) {
            if (manualActive && manualLocalRebuildPending && fullFrame && actualPixelChangeNs <= priorPixelChangeNs) {
                // Local snapshot rebuilt immediately while waiting for the remote full frame response.
                manualLocalRebuildPending = false;
                actions.log(LogLevel.INFO, "FRAME_RECOVERY",
                        "Local frame rebuilt epoch=" + epoch + " generation=" + generation + " seq=" + sequence);
                return;
            }
            if (logicalSessionId != 0 && !l3Flushed) {
                if (remoteSendStartedAt > 0 && actualPixelChangeNs >= remoteSendStartedAt && fullFrame) {
                    earlyApplied = new Applied(sequence, true, actualPixelChangeNs, nowNs);
                }
                return;
            }
            considerRemoteFrame(sequence, fullFrame, actualPixelChangeNs, nowNs);
        }
    }

    private void considerRemoteFrame(long sequence, boolean fullFrame, long actualPixelChangeNs, long now) {
        if (actualPixelChangeNs <= Math.max(priorPixelChangeNs, remoteSendStartedAt - 1)) return;
        if (!l3ObservedPixels) {
            l3ObservedPixels = true;
            l3VerifyingSinceNs = now;
            phase = Phase.VERIFYING;
        }
        if (l3RequiresFullSeed && !fullFrame) return;
        lastRecoveredSequence = sequence;
        if (manualActive) actions.log(LogLevel.INFO, "FRAME_RECOVERY",
                "Frame synchronized epoch=" + activeEpoch + " generation=" + activeGeneration + " seq=" + sequence);
        completeRecoveryLocked(now, "REMOTE_PIXELS_APPLIED");
    }

    /** Called by SessionService when RemoteFrameView completes drawing (FR-09 §5.31, UT-17/20/21). */
    synchronized void onFrameDrawn(long epoch, long generation, long sequence, long nowNs) {
        onFrameDrawn(epoch, generation, -1L, sequence, nowNs);
    }

    /** FIX-04: Output-generation-fenced draw confirmation so stale Pad/HDMI draw callbacks are ignored. */
    synchronized void onFrameDrawn(long epoch, long generation, long outputGeneration, long sequence, long nowNs) {
        if (epoch != activeEpoch || generation != activeGeneration) return;
        if (outputGeneration > 0L && activeOutputGeneration > 0L && outputGeneration != activeOutputGeneration) {
            return;
        }
        if ((phase == Phase.RECOVERING || phase == Phase.VERIFYING)
                && activeLevel == FrameRecoveryLevel.L1_LOCAL_REDRAW
                && sequence >= targetDrawSequence && targetDrawSequence > 0L) {
            lastRecoveredSequence = sequence;
            completeRecoveryLocked(nowNs, "LOCAL_REDRAW_CONFIRMED");
        }
    }

    synchronized long lastRecoveredSequence() { return lastRecoveredSequence; }

    synchronized void cancel(String reason) {
        cancelActiveLocked(reason, clock.getAsLong(), true);
    }

    synchronized FrameRecoveryStatus status() {
        return new FrameRecoveryStatus(
                healthState,
                healthReason,
                phase,
                activeLevel,
                lastResult,
                lastLevel,
                attemptInLevel,
                totalRecoveries,
                stateSinceNs,
                manualActive);
    }

    synchronized boolean isExhausted() { return exhausted; }

    private Runnable startLevelLocked(FrameRecoveryLevel level, boolean manual, long nowNs,
                                      FramePipelineProgress.Snapshot progress) {
        int attempt = manual ? 1 : budget.consume(level, nowNs);
        if (attempt <= 0) {
            enterExhaustedLocked(nowNs, "BUDGET_EXHAUSTED");
            return null;
        }
        activeToken++;
        long token = activeToken;
        long epoch = activeEpoch;
        long gen = progress.generation();
        activeGeneration = gen;
        if (progress.outputGeneration() > 0L) activeOutputGeneration = progress.outputGeneration();
        phase = Phase.RECOVERING;
        activeLevel = level;
        attemptInLevel = attempt;
        totalRecoveries++;
        manualActive = manual;
        actionStartedNs = nowNs;
        stateSinceNs = nowNs;
        if (originState == FrameHealthState.SUSPECTED && level == FrameRecoveryLevel.L3_REMOTE_REFRESH && !manual) {
            // Silent probe keeps healthState = SUSPECTED so canvas avoids flashing false warnings on static clicks.
            healthState = FrameHealthState.SUSPECTED;
            healthReason = FrameHealthReason.UNANSWERED_MEANINGFUL_INPUT;
        } else {
            healthState = FrameHealthState.RECOVERING;
            healthReason = FrameHealthReason.RECOVERY_ACTIVE;
        }
        actions.log(LogLevel.INFO, "FRAME_RECOVERY",
                "level=" + level + " attempt=" + attempt + " epoch=" + epoch + " generation=" + gen
                        + " outGen=" + activeOutputGeneration + " origin=" + originState);
        publishStatusLocked();

        long outGen = activeOutputGeneration;
        return switch (level) {
            case L1_LOCAL_REDRAW -> {
                targetDrawSequence = Math.max(1L, progress.appliedSequence());
                boolean rebind = attempt >= 2;
                OperationIdentity local = operation(OperationType.FRAME_RECOVERY_L1, gen, outGen);
                yield () -> actions.triggerLocalRedraw(local, rebind);
            }
            case L2_LOCAL_SNAPSHOT -> {
                l2BaselineSequence = progress.appliedSequence();
                actions.setDeltaSuppression(true, false);
                OperationIdentity local = operation(OperationType.FRAME_RECOVERY_L2, gen, outGen);
                yield () -> {
                    boolean started = actions.triggerLocalSnapshot(local, new FrameSnapshotCoordinator.Callback() {
                        @Override public void onUnavailable(long e, long g) {
                            handleAsyncSnapshotFailure(token, e, g, "L2_UNAVAILABLE");
                        }
                        @Override public void onTimedOut(long e, long g) {
                            handleAsyncSnapshotFailure(token, e, g, "L2_TIMED_OUT");
                        }
                    });
                    if (!started) {
                        handleAsyncSnapshotFailure(token, epoch, gen, "L2_REJECTED");
                    }
                };
            }
            case L3_REMOTE_REFRESH -> {
                priorPixelChangeNs = progress.lastActualPixelChangeNs();
                l3Flushed = false;
                l3FlushedAtNs = 0L;
                l3VerifyingSinceNs = 0L;
                l3ObservedPixels = false;
                l3RequiresFullSeed = originState == FrameHealthState.PUBLISH_STALLED
                        || originState == FrameHealthState.APPLY_STALLED
                        || originState == FrameHealthState.WAITING_SEED;
                RefreshReason reason = originState == FrameHealthState.SUSPECTED
                        ? RefreshReason.HEALTH_PROBE : RefreshReason.RENDER_RECOVERY;
                activeL3Reason = reason;
                OperationIdentity request = beginRemoteRefresh(gen);
                yield () -> {
                    boolean accepted = actions.triggerRemoteRefresh(request, reason);
                    if (!accepted) {
                        handleAsyncRefreshRejected(token, epoch, gen);
                    }
                };
            }
            case L4_RECONNECT_TRANSPORT -> {
                OperationIdentity reconnect = operation(OperationType.FRAME_RECOVERY_L4, gen, 0);
                yield () -> {
                    boolean reconnecting = actions.triggerTransportReconnect(reconnect, "FRAME_RECOVERY_L4");
                    if (!reconnecting) {
                        synchronized (FrameRecoveryController.this) {
                            if (activeToken == token) enterExhaustedLocked(clock.getAsLong(), "RECONNECT_BLOCKED");
                        }
                    }
                };
            }
            case L5_ENCODING_FALLBACK, NONE -> null;
        };
    }

    private void handleAsyncSnapshotFailure(long token, long epoch, long gen, String reason) {
        Runnable nextAction = null;
        synchronized (this) {
            if (activeToken != token || epoch != activeEpoch || gen != activeGeneration) return;
            long nowNs = clock.getAsLong();
            actions.log(LogLevel.WARN, "FRAME_RECOVERY",
                    "level=L2_LOCAL_SNAPSHOT result=FAILED reason=" + reason + " epoch=" + epoch);
            lastResult = "L2_TIMED_OUT".equals(reason) ? Result.TIMED_OUT : Result.FAILED;
            lastLevel = FrameRecoveryLevel.L2_LOCAL_SNAPSHOT;
            // Escalate to L3 if budget allows, else exhaust cleanly.
            if (budget.canConsume(FrameRecoveryLevel.L3_REMOTE_REFRESH, nowNs)) {
                activeLevel = FrameRecoveryLevel.NONE;
                phase = Phase.DETECTED;
                nextAction = startLevelWithGenerationLocked(FrameRecoveryLevel.L3_REMOTE_REFRESH, nowNs, gen,
                        Math.max(priorPixelChangeNs, latestObservedPixelChangeNs));
            } else {
                enterExhaustedLocked(nowNs, reason);
            }
        }
        if (nextAction != null) nextAction.run();
    }

    private void handleAsyncRefreshRejected(long token, long epoch, long gen) {
        synchronized (this) {
            if (activeToken != token || epoch != activeEpoch || gen != activeGeneration) return;
            enterExhaustedLocked(clock.getAsLong(), "L3_SEND_REJECTED");
        }
    }

    private Runnable startLevelWithGenerationLocked(FrameRecoveryLevel level, long nowNs, long gen, long priorPixels) {
        int attempt = budget.consume(level, nowNs);
        if (attempt <= 0) {
            enterExhaustedLocked(nowNs, "BUDGET_EXHAUSTED");
            return null;
        }
        activeToken++;
        long token = activeToken;
        long epoch = activeEpoch;
        activeGeneration = gen;
        phase = Phase.RECOVERING;
        activeLevel = level;
        attemptInLevel = attempt;
        totalRecoveries++;
        manualActive = false;
        actionStartedNs = nowNs;
        stateSinceNs = nowNs;
        healthState = FrameHealthState.RECOVERING;
        healthReason = FrameHealthReason.RECOVERY_ACTIVE;
        priorPixelChangeNs = priorPixels;
        l3Flushed = false;
        l3FlushedAtNs = 0L;
        l3VerifyingSinceNs = 0L;
        l3ObservedPixels = false;
        l3RequiresFullSeed = true;
        activeL3Reason = RefreshReason.RENDER_RECOVERY;
        actions.log(LogLevel.INFO, "FRAME_RECOVERY",
                "level=" + level + " attempt=" + attempt + " epoch=" + epoch + " generation=" + gen
                        + " escalatedFrom=L2_LOCAL_SNAPSHOT");
        publishStatusLocked();
        OperationIdentity request = beginRemoteRefresh(gen);
        return () -> {
            boolean accepted = actions.triggerRemoteRefresh(request, RefreshReason.RENDER_RECOVERY);
            if (!accepted) handleAsyncRefreshRejected(token, epoch, gen);
        };
    }

    private Runnable handleLevelFailureLocked(long nowNs, FramePipelineProgress.Snapshot progress,
                                              boolean autoReconnect, boolean reconnectBudgetAvailable,
                                              String reason) {
        FrameRecoveryLevel failed = activeLevel;
        boolean wasManual = manualActive;
        lastLevel = failed;
        lastResult = Result.TIMED_OUT;
        actions.log(LogLevel.WARN, "FRAME_RECOVERY",
                "level=" + failed + " result=TIMED_OUT reason=" + reason
                        + " epoch=" + activeEpoch + " generation=" + activeGeneration);
        if (failed == FrameRecoveryLevel.L3_REMOTE_REFRESH) {
            retireRemoteRefresh();
            activeL3Reason = null;
            if (originState == FrameHealthState.SUSPECTED) {
                // Probe timed out with zero pixel progress -> concrete evidence of remote pixel stall!
                originState = FrameHealthState.RECEIVE_STALLED;
            }
        }
        manualActive = false;
        manualLocalRebuildPending = false;
        if (wasManual) {
            // Manual refresh timed out cleanly; leave user in control rather than looping automatically.
            phase = Phase.FAILED;
            activeLevel = FrameRecoveryLevel.NONE;
            healthState = FrameHealthState.RECEIVE_STALLED;
            healthReason = FrameHealthReason.REMOTE_REFRESH_TIMED_OUT;
            stateSinceNs = nowNs;
            actions.setDeltaSuppression(false, false);
            publishStatusLocked();
            return null;
        }
        boolean fbComplete = progress != null && progress.framebufferComplete();
        FrameRecoveryLevel next = policy.selectNextEscalation(
                failed, originState, fbComplete, autoReconnect, reconnectBudgetAvailable, budget, nowNs);
        if (next != FrameRecoveryLevel.NONE && progress != null) {
            return startLevelLocked(next, false, nowNs, progress);
        }
        enterExhaustedLocked(nowNs, reason);
        return null;
    }

    private void completeRecoveryLocked(long nowNs, String detail) {
        FrameRecoveryLevel completed = activeLevel;
        retireRemoteRefresh();
        activeToken++;
        phase = Phase.SUCCEEDED;
        lastResult = Result.SUCCEEDED;
        lastLevel = completed;
        activeLevel = FrameRecoveryLevel.NONE;
        attemptInLevel = 0;
        manualActive = false;
        manualLocalRebuildPending = false;
        exhausted = false;
        l3Flushed = false;
        l3FlushedAtNs = 0L;
        l3VerifyingSinceNs = 0L;
        l3ObservedPixels = false;
        l3RequiresFullSeed = false;
        activeL3Reason = null;
        healthState = FrameHealthState.CURRENT;
        healthReason = FrameHealthReason.NONE;
        stateSinceNs = nowNs;
        budget.resetCurrentFault();
        actions.setDeltaSuppression(false, false);
        actions.log(LogLevel.INFO, "FRAME_RECOVERY",
                "result=SUCCESS level=" + completed + " detail=" + detail
                        + " epoch=" + activeEpoch + " generation=" + activeGeneration
                        + " seq=" + lastRecoveredSequence);
        publishStatusLocked();
    }

    private void enterExhaustedLocked(long nowNs, String reason) {
        retireRemoteRefresh();
        activeToken++;
        FrameRecoveryLevel prev = activeLevel;
        if (prev != FrameRecoveryLevel.NONE) lastLevel = prev;
        phase = Phase.EXHAUSTED;
        lastResult = Result.EXHAUSTED;
        activeLevel = FrameRecoveryLevel.NONE;
        manualActive = false;
        manualLocalRebuildPending = false;
        activeL3Reason = null;
        exhausted = true;
        healthState = FrameHealthState.RECOVERY_EXHAUSTED;
        healthReason = FrameHealthReason.BUDGET_EXHAUSTED;
        stateSinceNs = nowNs;
        // FR-04: Never permanently block complete frames; only pause untrusted deltas when local sync was broken.
        boolean keepDeltaSuppression = originState == FrameHealthState.PUBLISH_STALLED
                || originState == FrameHealthState.APPLY_STALLED;
        actions.setDeltaSuppression(keepDeltaSuppression, true);
        actions.log(LogLevel.WARN, "FRAME_RECOVERY",
                "result=EXHAUSTED reason=" + reason + " epoch=" + activeEpoch
                        + " generation=" + activeGeneration);
        publishStatusLocked();
    }

    private void cancelActiveLocked(String reason, long nowNs, boolean markCancelled) {
        boolean wasActive = phase == Phase.RECOVERING || phase == Phase.VERIFYING;
        activeToken++;
        if (wasActive && activeLevel == FrameRecoveryLevel.L3_REMOTE_REFRESH) {
            retireRemoteRefresh();
        }
        if (wasActive) {
            lastLevel = activeLevel;
            lastResult = Result.CANCELLED;
            actions.log(LogLevel.INFO, "FRAME_RECOVERY",
                    "result=CANCELLED level=" + activeLevel + " reason=" + reason
                            + " epoch=" + activeEpoch);
        }
        phase = markCancelled && wasActive ? Phase.CANCELLED : Phase.IDLE;
        activeLevel = FrameRecoveryLevel.NONE;
        attemptInLevel = 0;
        manualActive = false;
        manualLocalRebuildPending = false;
        l3Flushed = false;
        l3FlushedAtNs = 0L;
        l3VerifyingSinceNs = 0L;
        l3ObservedPixels = false;
        l3RequiresFullSeed = false;
        activeL3Reason = null;
        stateSinceNs = nowNs;
        if (wasActive) {
            actions.setDeltaSuppression(false, exhausted);
            publishStatusLocked();
        }
    }

    /**
     * FIX-05/06: Distinguishes genuine slow large-rectangle reception from pathological stalled
     * micro-progress using RectangleProgress and a hard 60-second extension ceiling.
     */
    private boolean isLargeMessageActivelyReading(long nowNs, FramePipelineProgress.Snapshot p, long recoveryStart) {
        long waitStarted = Math.min(recoveryStart, p.currentMsgStartNs());
        if (p.currentMsgStartNs() <= 0L || nowNs - waitStarted >= MAX_LARGE_MESSAGE_EXTENSION_NS) return false;
        io.github.externalvnc.common.RectangleProgress.Snapshot rect = p.rectangle();
        if (rect != null && rect.active()) {
            return !rect.isBoundedStalled(monitor.config().networkStallTimeoutNs(),
                    MAX_LARGE_MESSAGE_EXTENSION_NS, MIN_ACTIVE_BYTES_PER_SEC);
        }
        if (p.readBlockedSinceNs() <= 0L) return true;
        return nowNs - Math.max(p.lastNetReadNs(), p.readBlockedSinceNs()) < monitor.config().networkStallTimeoutNs();
    }

    private void publishStatusLocked() {
        actions.onStatusChanged(status());
    }
}
