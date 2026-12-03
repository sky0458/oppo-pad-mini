package io.github.externalvnc.service;

import io.github.externalvnc.common.BusinessException;
import io.github.externalvnc.common.EncodingCapabilities;
import io.github.externalvnc.common.EncodingMode;
import io.github.externalvnc.common.FrameHealthState;
import io.github.externalvnc.common.FramePipelineProgress;
import io.github.externalvnc.common.FrameRecoveryLevel;
import io.github.externalvnc.common.FrameRecoveryStatus;
import io.github.externalvnc.common.LogLevel;
import io.github.externalvnc.common.RefreshReason;
import io.github.externalvnc.domain.EncodingFallbackState;
import io.github.externalvnc.domain.FrameHealthMonitor;
import io.github.externalvnc.domain.FrameRecoveryBudget;
import io.github.externalvnc.domain.FrameRecoveryPolicy;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.Test;
import static org.junit.Assert.*;

/** Deterministic unit tests for FrameRecoveryPolicy, Budget, and Controller (UT-16..UT-24). */
public class FrameRecoveryStateMachineTest {
    private static final long SEC = TimeUnit.SECONDS.toNanos(1);

    private static final class Harness {
        final AtomicLong clock = new AtomicLong(1 * SEC);
        final FrameHealthMonitor monitor = new FrameHealthMonitor();
        final FrameRecoveryPolicy policy = new FrameRecoveryPolicy();
        final FrameRecoveryBudget budget = new FrameRecoveryBudget();
        final List<String> calls = new ArrayList<>();
        final List<String> logs = new ArrayList<>();
        final AtomicBoolean snapshotAvailable = new AtomicBoolean(true);
        final AtomicReference<FrameSnapshotCoordinator.Callback> lastSnapshotCallback = new AtomicReference<>();
        final AtomicInteger reconnects = new AtomicInteger();
        final AtomicInteger remoteCancels = new AtomicInteger();
        boolean suppressDeltas, exhaustedFlag;
        FrameRecoveryStatus latestStatus = FrameRecoveryStatus.initial();

        final FrameRecoveryController controller = new FrameRecoveryController(
                monitor, policy, budget, clock::get, new FrameRecoveryController.Actions() {
            @Override public void triggerLocalRedraw(long epoch, long gen, boolean rebind) {
                calls.add("L1:" + epoch + ":" + gen + ":" + rebind);
            }
            @Override public boolean triggerLocalSnapshot(long epoch, long gen,
                                                          FrameSnapshotCoordinator.Callback callback) {
                calls.add("L2:" + epoch + ":" + gen);
                lastSnapshotCallback.set(callback);
                return snapshotAvailable.get();
            }
            @Override public boolean triggerRemoteRefresh(long epoch, long gen, RefreshReason reason) {
                calls.add("L3:" + epoch + ":" + gen + ":" + reason);
                return true;
            }
            @Override public void cancelRemoteRefresh() { remoteCancels.incrementAndGet(); }
            @Override public boolean triggerTransportReconnect(long epoch, String reason) {
                calls.add("L4:" + epoch + ":" + reason);
                reconnects.incrementAndGet();
                return true;
            }
            @Override public void setDeltaSuppression(boolean suppress, boolean exhausted) {
                suppressDeltas = suppress;
                exhaustedFlag = exhausted;
            }
            @Override public void onStatusChanged(FrameRecoveryStatus status) { latestStatus = status; }
            @Override public void log(LogLevel level, String category, String message) {
                logs.add(category + ":" + message);
            }
        });

        FramePipelineProgress startSynced(long epoch) {
            controller.onTransportStarted(epoch, clock.get());
            FramePipelineProgress p = new FramePipelineProgress(epoch, clock::get);
            p.recordOutputState(FramePipelineProgress.OutputType.PAD, 1L, true, false, clock.get());
            p.recordGenerationChanged(1L, clock.get());
            clock.addAndGet(3 * SEC);
            p.recordValidPixelDecoded(clock.get(), true, false);
            p.recordValidatedFramePublished(1L, 1L, true, clock.get());
            p.recordFrameEnqueued(1L, 1L, 1, clock.get(), clock.get());
            p.recordFrameApplied(1L, 1L, clock.get());
            p.recordFrameDrawn(1L, 1L, clock.get());
            p.recordProtocolMessageCompleted(clock.get(), true);
            return p;
        }
    }

    @Test public void ut16SelectsLowestCostLevelAndEscalatesBoundedlyWithoutLoops() {
        Harness h = new Harness();
        FramePipelineProgress p = h.startSynced(1L);

        // Apply frame #2 but never draw it -> DRAW_STALLED after 3s -> starts at L1 (attempt 1, rebind=false).
        h.clock.addAndGet(5 * SEC);
        p.recordValidPixelDecoded(h.clock.get(), true, false);
        p.recordValidatedFramePublished(1L, 2L, true, h.clock.get());
        p.recordFrameEnqueued(1L, 2L, 1, h.clock.get(), h.clock.get());
        p.recordFrameApplied(1L, 2L, h.clock.get());

        h.clock.addAndGet(3 * SEC);
        h.controller.evaluate(h.clock.get(), p.snapshot(h.clock.get()), true, true, false, true, true);
        assertEquals(List.of("L1:1:1:false"), h.calls);
        assertEquals(FrameRecoveryLevel.L1_LOCAL_REDRAW, h.latestStatus.activeLevel());

        // L1 attempt 1 times out after 3s -> L1 attempt 2 (rebind=true).
        h.clock.addAndGet(3 * SEC);
        h.controller.evaluate(h.clock.get(), p.snapshot(h.clock.get()), true, true, false, true, true);
        assertEquals(List.of("L1:1:1:false", "L1:1:1:true"), h.calls);

        // L1 attempt 2 times out after 3s -> escalates to L2 local snapshot (not L1 loop!).
        h.clock.addAndGet(3 * SEC);
        h.controller.evaluate(h.clock.get(), p.snapshot(h.clock.get()), true, true, false, true, true);
        assertEquals(3, h.calls.size());
        assertEquals("L2:1:1", h.calls.get(2));
        assertEquals(FrameRecoveryLevel.L2_LOCAL_SNAPSHOT, h.latestStatus.activeLevel());

        // L2 times out -> escalates to L3 remote refresh (attempt 1).
        h.clock.addAndGet(4 * SEC);
        h.lastSnapshotCallback.get().onTimedOut(1L, 1L);
        assertEquals("L3:1:1:RENDER_RECOVERY", h.calls.get(3));
        assertEquals(FrameRecoveryLevel.L3_REMOTE_REFRESH, h.latestStatus.activeLevel());

        // L3 attempt 1 flushed + times out after 10s -> L3 attempt 2 (within 60s budget=2).
        h.controller.onRefreshFlushed(1L, RefreshReason.RENDER_RECOVERY, h.clock.get(), true);
        h.clock.addAndGet(10 * SEC);
        h.controller.evaluate(h.clock.get(), p.snapshot(h.clock.get()), true, true, false, true, true);
        assertEquals("L3:1:1:RENDER_RECOVERY", h.calls.get(4));

        // L3 attempt 2 times out -> DRAW_STALLED origin does NOT blindly trigger L4 reconnect -> EXHAUSTED.
        h.controller.onRefreshFlushed(1L, RefreshReason.RENDER_RECOVERY, h.clock.get(), true);
        h.clock.addAndGet(10 * SEC);
        h.controller.evaluate(h.clock.get(), p.snapshot(h.clock.get()), true, true, false, true, true);
        assertEquals(FrameRecoveryStatus.Phase.EXHAUSTED, h.latestStatus.phase());
        assertEquals(0, h.reconnects.get());
    }

    @Test public void ut17VerifiesActualSuccessPerFaultTypeBeforeMarkingSucceeded() {
        // 1. L1 requires actual drawnSequence >= targetSequence.
        Harness h1 = new Harness();
        FramePipelineProgress p1 = h1.startSynced(1L);
        h1.clock.addAndGet(5 * SEC);
        p1.recordValidatedFramePublished(1L, 2L, true, h1.clock.get());
        p1.recordFrameEnqueued(1L, 2L, 1, h1.clock.get(), h1.clock.get());
        p1.recordFrameApplied(1L, 2L, h1.clock.get());
        h1.clock.addAndGet(3 * SEC);
        h1.controller.evaluate(h1.clock.get(), p1.snapshot(h1.clock.get()), true, true, false, true, true);
        assertEquals(FrameRecoveryStatus.Phase.RECOVERING, h1.latestStatus.phase());
        // Drawing sequence 1 does not satisfy target sequence 2.
        h1.controller.onFrameDrawn(1L, 1L, 1L, h1.clock.get());
        assertEquals(FrameRecoveryStatus.Phase.RECOVERING, h1.latestStatus.phase());
        // Drawing sequence 2 succeeds!
        h1.controller.onFrameDrawn(1L, 1L, 2L, h1.clock.get());
        assertEquals(FrameRecoveryStatus.Phase.SUCCEEDED, h1.latestStatus.phase());
        assertEquals(FrameRecoveryStatus.Result.SUCCEEDED, h1.latestStatus.lastResult());

        // 2. L3 requires actual pixel update + apply (non-pixel or flush alone never succeeds).
        Harness h3 = new Harness();
        FramePipelineProgress p3 = h3.startSynced(2L);
        h3.clock.addAndGet(5 * SEC);
        p3.recordMeaningfulInputSent(FramePipelineProgress.InputKind.CLICK, h3.clock.get());
        h3.clock.addAndGet(5 * SEC);
        h3.controller.evaluate(h3.clock.get(), p3.snapshot(h3.clock.get()), true, true, false, true, true);
        assertEquals(FrameRecoveryLevel.L3_REMOTE_REFRESH, h3.latestStatus.activeLevel());
        long priorPixelNs = p3.snapshot(h3.clock.get()).lastActualPixelChangeNs();
        h3.controller.onRefreshFlushed(2L, RefreshReason.HEALTH_PROBE, h3.clock.get(), true);
        // Applying a frame with NO newer pixel timestamp does NOT succeed L3.
        h3.controller.onFrameApplied(2L, 1L, 2L, true, priorPixelNs, h3.clock.get());
        assertEquals(FrameRecoveryStatus.Phase.RECOVERING, h3.latestStatus.phase());
        // Real pixels arrive and apply -> SUCCEEDED!
        h3.clock.addAndGet(1 * SEC);
        p3.recordValidPixelDecoded(h3.clock.get(), true, false);
        h3.controller.onFrameApplied(2L, 1L, 3L, true, h3.clock.get(), h3.clock.get());
        assertEquals(FrameRecoveryStatus.Phase.SUCCEEDED, h3.latestStatus.phase());
    }

    @Test public void ut18EnforcesRecoveryBudgetAndResetsOnlyAfterSixtySecondsStability() {
        FrameRecoveryBudget budget = new FrameRecoveryBudget();
        long t = 10 * SEC;
        assertEquals(1, budget.consume(FrameRecoveryLevel.L1_LOCAL_REDRAW, t));
        assertEquals(2, budget.consume(FrameRecoveryLevel.L1_LOCAL_REDRAW, t));
        assertEquals(0, budget.consume(FrameRecoveryLevel.L1_LOCAL_REDRAW, t));

        assertEquals(1, budget.consume(FrameRecoveryLevel.L2_LOCAL_SNAPSHOT, t));
        assertEquals(0, budget.consume(FrameRecoveryLevel.L2_LOCAL_SNAPSHOT, t));

        assertEquals(1, budget.consume(FrameRecoveryLevel.L3_REMOTE_REFRESH, t));
        assertEquals(2, budget.consume(FrameRecoveryLevel.L3_REMOTE_REFRESH, t + 5 * SEC));
        assertEquals(0, budget.consume(FrameRecoveryLevel.L3_REMOTE_REFRESH, t + 10 * SEC));

        // 59 seconds of stability is NOT enough to reset.
        assertFalse(budget.onStableSince(t, t + 59 * SEC));
        assertFalse(budget.canConsume(FrameRecoveryLevel.L1_LOCAL_REDRAW, t + 59 * SEC));

        // 60 seconds of continuous stability resets all fault counters cleanly.
        assertTrue(budget.onStableSince(t, t + 60 * SEC));
        assertTrue(budget.canConsume(FrameRecoveryLevel.L1_LOCAL_REDRAW, t + 60 * SEC));
        assertTrue(budget.canConsume(FrameRecoveryLevel.L2_LOCAL_SNAPSHOT, t + 60 * SEC));
        assertTrue(budget.canConsume(FrameRecoveryLevel.L3_REMOTE_REFRESH, t + 60 * SEC));
    }

    @Test public void ut19CancelsActiveRecoveryOnDisconnectOrManualReconnect() {
        Harness h = new Harness();
        FramePipelineProgress p = h.startSynced(1L);
        h.clock.addAndGet(5 * SEC);
        p.recordMeaningfulInputSent(FramePipelineProgress.InputKind.KEY, h.clock.get());
        h.clock.addAndGet(5 * SEC);
        h.controller.evaluate(h.clock.get(), p.snapshot(h.clock.get()), true, true, false, true, true);
        assertEquals(FrameRecoveryLevel.L3_REMOTE_REFRESH, h.latestStatus.activeLevel());

        h.controller.cancel("USER_EXIT");
        assertEquals(FrameRecoveryStatus.Phase.CANCELLED, h.latestStatus.phase());
        assertEquals(FrameRecoveryStatus.Result.CANCELLED, h.latestStatus.lastResult());
        assertEquals(1, h.remoteCancels.get());
    }

    @Test public void ut20AndUt21IsolateStaleEpochAndGenerationCallbacks() {
        Harness h = new Harness();
        FramePipelineProgress p = h.startSynced(2L);
        h.clock.addAndGet(5 * SEC);
        p.recordValidatedFramePublished(1L, 2L, true, h.clock.get());
        p.recordFrameEnqueued(1L, 2L, 1, h.clock.get(), h.clock.get());
        p.recordFrameApplied(1L, 2L, h.clock.get());
        h.clock.addAndGet(3 * SEC);
        h.controller.evaluate(h.clock.get(), p.snapshot(h.clock.get()), true, true, false, true, true);
        assertEquals(FrameRecoveryStatus.Phase.RECOVERING, h.latestStatus.phase());

        // UT-20: Stale epoch draw callback must be ignored.
        h.controller.onFrameDrawn(1L, 1L, 99L, h.clock.get());
        assertEquals(FrameRecoveryStatus.Phase.RECOVERING, h.latestStatus.phase());

        // UT-21: Stale generation draw callback must be ignored, and generation change cancels in-flight L1.
        h.controller.onFrameDrawn(2L, 0L, 99L, h.clock.get());
        assertEquals(FrameRecoveryStatus.Phase.RECOVERING, h.latestStatus.phase());

        h.controller.onGenerationChanged(2L, 2L, h.clock.get());
        assertEquals(FrameRecoveryStatus.Phase.IDLE, h.latestStatus.phase());
        assertEquals(FrameRecoveryLevel.NONE, h.latestStatus.activeLevel());
    }

    @Test public void ut22RespectsAutoReconnectDisabledAndPromptsInsteadOfReconnecting() {
        Harness h = new Harness();
        FramePipelineProgress p = h.startSynced(1L);
        h.clock.addAndGet(5 * SEC);
        p.recordMeaningfulInputSent(FramePipelineProgress.InputKind.CLICK, h.clock.get());
        h.clock.addAndGet(5 * SEC);

        // Probe #1 (L3 attempt 1) -> timeout -> Probe #2 (L3 attempt 2) -> timeout.
        h.controller.evaluate(h.clock.get(), p.snapshot(h.clock.get()), true, true, false, false, true);
        h.controller.onRefreshFlushed(1L, RefreshReason.HEALTH_PROBE, h.clock.get(), true);
        h.clock.addAndGet(10 * SEC);
        h.controller.evaluate(h.clock.get(), p.snapshot(h.clock.get()), true, true, false, false, true);
        h.controller.onRefreshFlushed(1L, RefreshReason.RENDER_RECOVERY, h.clock.get(), true);
        h.clock.addAndGet(10 * SEC);
        h.controller.evaluate(h.clock.get(), p.snapshot(h.clock.get()), true, true, false, false, true);

        // autoReconnect=false -> MUST NOT trigger L4 reconnect, enters EXHAUSTED cleanly!
        assertEquals(0, h.reconnects.get());
        assertEquals(FrameRecoveryStatus.Phase.EXHAUSTED, h.latestStatus.phase());
        assertEquals(FrameHealthState.RECOVERY_EXHAUSTED, h.latestStatus.healthState());
    }

    @Test public void ut23AndUt24NetworkStallNeverDowngradesEncodingWhileExplicitCodecFailureDoes() {
        FrameRecoveryPolicy policy = new FrameRecoveryPolicy();
        EncodingFallbackState fallback = new EncodingFallbackState();
        fallback.reset(EncodingMode.ARD_MVS_PREFERRED);

        // UT-23: Transport stall / network drop / render failure must NEVER trigger encoding downgrade.
        assertFalse(policy.shouldTriggerEncodingFallback(
                new BusinessException(BusinessException.Code.TRANSPORT_STALLED), fallback, true, true));
        assertFalse(policy.shouldTriggerEncodingFallback(
                new BusinessException(BusinessException.Code.CONNECTION_FAILED), fallback, true, true));
        assertFalse(policy.shouldTriggerEncodingFallback(
                new BusinessException(BusinessException.Code.RENDER_FAILED), fallback, true, true));
        assertEquals(EncodingMode.ARD_MVS_PREFERRED, fallback.effectiveMode());
        assertEquals(0, fallback.fallbackCount());

        // UT-24: Explicit MVS codec failure triggers ordered downgrade 1011 -> 1002 -> 16 -> COMPATIBLE.
        assertTrue(policy.shouldTriggerEncodingFallback(
                BusinessException.encodingFailure(EncodingCapabilities.ENCODING_ARD_MVS, "INVALID_DATA", null),
                fallback, true, true));
        assertEquals(EncodingMode.ARD_THOUSANDS_PREFERRED, fallback.effectiveMode());
        assertTrue(policy.shouldTriggerEncodingFallback(
                BusinessException.encodingFailure(EncodingCapabilities.ENCODING_ARD_THOUSANDS, "INVALID_DATA", null),
                fallback, true, true));
        assertEquals(EncodingMode.ZRLE_PREFERRED, fallback.effectiveMode());
        assertTrue(policy.shouldTriggerEncodingFallback(
                BusinessException.encodingFailure(EncodingCapabilities.ENCODING_ZRLE, "INVALID_DATA", null),
                fallback, true, true));
        assertEquals(EncodingMode.COMPATIBLE, fallback.effectiveMode());
    }

    @Test public void manualRefreshLogsLocalRebuildRemoteSendAndSynchronizedOrTimedOut() {
        Harness h = new Harness();
        FramePipelineProgress p = h.startSynced(1L);
        long priorPixels = p.snapshot(h.clock.get()).lastActualPixelChangeNs();

        assertTrue(h.controller.startManualRefresh(h.clock.get(), p.snapshot(h.clock.get())));
        assertTrue(h.calls.contains("L2:1:1"));
        assertTrue(h.calls.contains("L3:1:1:USER_REFRESH"));
        assertTrue(h.logs.stream().anyMatch(s -> s.contains("Manual refresh requested")));

        // Local snapshot applies first (same prior pixel timestamp).
        h.controller.onFrameApplied(1L, 1L, 2L, true, priorPixels, h.clock.get());
        assertTrue(h.logs.stream().anyMatch(s -> s.contains("Local frame rebuilt")));

        // Remote refresh flushes, then new remote pixels arrive and apply.
        h.clock.addAndGet(1 * SEC);
        h.controller.onRefreshFlushed(1L, RefreshReason.USER_REFRESH, h.clock.get(), true);
        assertTrue(h.logs.stream().anyMatch(s -> s.contains("Remote refresh sent")));
        h.clock.addAndGet(1 * SEC);
        p.recordValidPixelDecoded(h.clock.get(), true, false);
        h.controller.onFrameApplied(1L, 1L, 3L, true, h.clock.get(), h.clock.get());
        assertTrue(h.logs.stream().anyMatch(s -> s.contains("Frame synchronized")));
        assertEquals(FrameRecoveryStatus.Phase.SUCCEEDED, h.latestStatus.phase());
    }
}
