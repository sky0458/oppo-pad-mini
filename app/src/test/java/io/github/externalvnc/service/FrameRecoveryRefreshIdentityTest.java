package io.github.externalvnc.service;

import static io.github.externalvnc.common.FrameRecoveryStatus.Phase.CANCELLED;
import static io.github.externalvnc.common.FrameRecoveryStatus.Phase.EXHAUSTED;
import static io.github.externalvnc.common.FrameRecoveryStatus.Phase.FAILED;
import static io.github.externalvnc.common.FrameRecoveryStatus.Phase.RECOVERING;
import static io.github.externalvnc.common.FrameRecoveryStatus.Phase.SUCCEEDED;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import io.github.externalvnc.common.FramePipelineProgress;
import io.github.externalvnc.common.FrameRecoveryStatus;
import io.github.externalvnc.common.FrameRecoveryLevel;
import io.github.externalvnc.common.FrameHealthState;
import io.github.externalvnc.common.FrameHealthReason;
import io.github.externalvnc.common.LogLevel;
import io.github.externalvnc.common.OperationIdentity;
import io.github.externalvnc.common.RecoveryRefreshEvent;
import io.github.externalvnc.common.RecoveryRefreshEvent.Phase;
import io.github.externalvnc.common.RefreshReason;
import io.github.externalvnc.domain.FrameHealthMonitor;
import io.github.externalvnc.domain.FrameRecoveryBudget;
import io.github.externalvnc.domain.FrameRecoveryPolicy;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.Test;

public class FrameRecoveryRefreshIdentityTest {
    private static final long SEC = TimeUnit.SECONDS.toNanos(1);

    @Test public void onlyAPhysicalSendAndItsFlushCanConfirmAnEarlyAppliedFrame() {
        var fixture = new Fixture();
        fixture.manual();
        var first = fixture.refresh;
        fixture.apply(2, true);
        assertEquals(RECOVERING, fixture.recovery.status().phase());
        fixture.event(first, Phase.SENDING, fixture.now);
        fixture.apply(3, false);
        fixture.apply(4, true);
        assertEquals(RECOVERING, fixture.recovery.status().phase());
        fixture.event(first, Phase.FLUSHED, fixture.now);
        assertEquals(SUCCEEDED, fixture.recovery.status().phase());
        assertEquals(4, fixture.recovery.lastRecoveredSequence());
        fixture.event(first, Phase.TIMED_OUT, fixture.now);
        assertEquals(SUCCEEDED, fixture.recovery.status().phase());
    }

    @Test public void priorTokenCannotCancelOrConfirmManualRefreshWithinTheSameGeneration() {
        var fixture = new Fixture();
        fixture.manual();
        OperationIdentity retired = fixture.refresh;
        fixture.manual();
        assertEquals(retired, fixture.refresh);
        fixture.event(retired, Phase.FLUSHED, fixture.now);
        fixture.event(retired, Phase.TIMED_OUT, fixture.now);
        fixture.manual();
        assertNotEquals(retired, fixture.refresh);
        for (var phase : Phase.values()) fixture.event(retired, phase, fixture.now);
        assertTrue(fixture.recovery.isCurrentOperation(fixture.refresh));
        assertFalse(fixture.recovery.isCurrentOperation(retired));
        assertEquals(RECOVERING, fixture.recovery.status().phase());
        assertEquals(List.of(retired), fixture.cancelled);
        fixture.event(fixture.refresh, Phase.SUPERSEDED, fixture.now);
        assertEquals(CANCELLED, fixture.recovery.status().phase());
        assertEquals(List.of(retired, fixture.refresh), fixture.cancelled);
    }

    @Test public void obsoleteGenerationTimeoutAndPreFlushTimeoutAreIgnoredButMatchingFlushExpires() {
        var fixture = new Fixture();
        fixture.manual();
        var active = fixture.refresh;
        fixture.event(active, Phase.TIMED_OUT, fixture.now);
        assertEquals(RECOVERING, fixture.recovery.status().phase());
        fixture.event(active, Phase.FLUSHED, fixture.now);
        fixture.event(active, Phase.TIMED_OUT, fixture.now + 1);
        assertEquals(RECOVERING, fixture.recovery.status().phase());
        fixture.event(active, Phase.TIMED_OUT, fixture.now);
        assertEquals(FAILED, fixture.recovery.status().phase());
        assertFalse(fixture.recovery.isCurrentOperation(active));

        fixture.manual();
        active = fixture.refresh;
        fixture.progress.recordGenerationChanged(2, ++fixture.now);
        fixture.recovery.onGenerationChanged(1, 2, fixture.now);
        fixture.event(active, Phase.FLUSHED, fixture.now);
        assertFalse(fixture.recovery.isCurrentOperation(active));
        fixture.manual();
        assertEquals(2, fixture.refresh.frame().frameGeneration());
    }

    @Test public void localSnapshotTimeoutDoesNotHideRemoteRefreshAndQueueRejectionRetiresIt() {
        for (boolean timedOut : new boolean[]{true, false}) {
            var fixture = new Fixture();
            fixture.manual();
            assertTrue(fixture.recovery.isCurrentOperation(fixture.snapshot));
            if (timedOut) fixture.snapshotCallback.onTimedOut(1, 1);
            else fixture.snapshotCallback.onUnavailable(1, 1);
            fixture.event(fixture.refresh, Phase.REJECTED, fixture.now);
            assertEquals(EXHAUSTED, fixture.recovery.status().phase());
            fixture.apply(2, false);
            assertEquals(EXHAUSTED, fixture.recovery.status().phase());
            fixture.apply(3, true);
            assertEquals(SUCCEEDED, fixture.recovery.status().phase());
            assertFalse(fixture.recovery.isExhausted());
        }
        var fixture = new Fixture();
        fixture.acceptRefresh = false;
        fixture.manual();
        assertEquals(FAILED, fixture.recovery.status().phase());
    }

    @Test public void continuouslyNewLargeMessagesCannotRenewTheSameRecoveryDeadline() {
        var fixture = new Fixture();
        fixture.manual();
        long started = fixture.now;
        fixture.event(fixture.refresh, Phase.FLUSHED, started);
        for (long elapsed = 5; elapsed <= 60; elapsed += 5) {
            fixture.now = started + (elapsed - 1) * SEC;
            fixture.progress.recordMessageStarted(fixture.now);
            fixture.progress.rectangleProgress().start(16, 2560, 1440, 1_000_000, fixture.now);
            fixture.now += SEC;
            fixture.progress.rectangleProgress().payloadConsumed(32_768, fixture.now);
            fixture.recovery.evaluate(fixture.now, fixture.progress.snapshot(fixture.now), true, true,
                    false, false, false);
            assertEquals(elapsed < 60 ? RECOVERING : FAILED, fixture.recovery.status().phase());
        }
        assertEquals(1, fixture.cancelled.size());
    }

    @Test public void boundOfReconnectVerificationStillAllowsTheFirstTrustedFrameToRecover() {
        for (boolean deliverFrame : new boolean[]{false, true}) {
            var fixture = new Fixture();
            fixture.reconnectAllowed = true;
            fixture.stallTransportAndExpireTwoRefreshes(true, true);
            assertEquals(FrameRecoveryLevel.L4_RECONNECT_TRANSPORT, fixture.recovery.status().activeLevel());
            assertEquals(1, fixture.reconnects);
            assertTrue(fixture.recovery.isCurrentOperation(fixture.reconnect));
            fixture.recovery.onTransportStarted(3, 2, fixture.now);
            fixture.recovery.onGenerationChanged(2, 5, fixture.now);
            assertEquals(FrameRecoveryStatus.Phase.VERIFYING, fixture.recovery.status().phase());
            fixture.recovery.onFrameApplied(1, 1, 2, true, fixture.now, fixture.now);
            fixture.recovery.onFrameApplied(2, 5, 2, false, fixture.now, fixture.now);
            assertEquals(FrameRecoveryStatus.Phase.VERIFYING, fixture.recovery.status().phase());

            var nextTransport = new FramePipelineProgress(2, () -> fixture.now);
            nextTransport.recordGenerationChanged(5, fixture.now);
            if (!deliverFrame) {
                fixture.now += 61 * SEC;
                fixture.recovery.evaluate(fixture.now, nextTransport.snapshot(fixture.now),
                        true, false, false, true, true);
                assertEquals(EXHAUSTED, fixture.recovery.status().phase());
            }
            fixture.recovery.onFrameApplied(2, 5, 3, true, fixture.now, fixture.now);
            assertEquals(SUCCEEDED, fixture.recovery.status().phase());
            assertEquals(3, fixture.recovery.lastRecoveredSequence());
        }
    }

    @Test public void reconnectBudgetAndTransportRejectionEndRecoveryWithoutAnotherAttempt() {
        for (boolean budgetAvailable : new boolean[]{false, true}) {
            var fixture = new Fixture();
            fixture.stallTransportAndExpireTwoRefreshes(true, budgetAvailable);
            assertEquals(EXHAUSTED, fixture.recovery.status().phase());
            assertEquals(budgetAvailable ? 1 : 0, fixture.reconnects);
        }
    }

    @Test public void localOutputJobsAreCancelledOnChangeWhileCurrentDrawCanCompleteWithoutCallback() {
        for (int change = 0; change < 4; change++) {
            var fixture = new Fixture();
            fixture.now += 5 * SEC;
            fixture.progress.recordValidatedFramePublished(1, 2, true, fixture.now);
            fixture.progress.recordFrameEnqueued(1, 2, 1, fixture.now, fixture.now);
            fixture.progress.recordFrameApplied(1, 2, fixture.now);
            fixture.now += 5 * SEC;
            fixture.tick(false);
            assertEquals(FrameRecoveryLevel.L1_LOCAL_REDRAW, fixture.recovery.status().activeLevel());
            fixture.now += SEC;
            if (change == 0) {
                fixture.progress.recordFrameDrawn(1, 2, fixture.now);
            } else {
                fixture.progress.recordOutputState(FramePipelineProgress.OutputType.HDMI,
                        change == 1 ? 2 : 1, change != 2, change == 3, fixture.now);
            }
            fixture.tick(false);
            assertEquals(change == 0 ? SUCCEEDED : FrameRecoveryStatus.Phase.IDLE, fixture.recovery.status().phase());
        }
    }

    @Test public void snapshotFailureReleasesOnlyCurrentTaskAndRequiresACompleteRemoteSeed() {
        for (int failure = 0; failure < 3; failure++) {
            var fixture = new Fixture();
            fixture.acceptSnapshot = failure != 0;
            fixture.now += 5 * SEC;
            fixture.progress.recordValidatedFramePublished(1, 2, true, fixture.now);
            fixture.now += 5 * SEC;
            fixture.tick(false);
            if (failure != 0) {
                assertEquals(FrameRecoveryLevel.L2_LOCAL_SNAPSHOT, fixture.recovery.status().activeLevel());
                var snapshot = fixture.snapshot;
                assertTrue(fixture.recovery.isCurrentOperation(snapshot));
                var stale = OperationIdentity.of(3, 1, 2, 0, 1, snapshot.operationToken(), snapshot.operationType());
                assertFalse(fixture.recovery.isCurrentOperation(stale));
                fixture.snapshotCallback.onUnavailable(9, 1);
                fixture.snapshotCallback.onUnavailable(1, 9);
                assertEquals(FrameRecoveryLevel.L2_LOCAL_SNAPSHOT, fixture.recovery.status().activeLevel());
                if (failure == 1) fixture.snapshotCallback.onUnavailable(1, 1);
                else fixture.snapshotCallback.onTimedOut(1, 1);
                assertFalse(fixture.recovery.isCurrentOperation(snapshot));
            }
            assertEquals(FrameRecoveryLevel.L3_REMOTE_REFRESH, fixture.recovery.status().activeLevel());
            fixture.event(fixture.refresh, Phase.SENDING, fixture.now);
            fixture.event(fixture.refresh, Phase.FLUSHED, fixture.now);
            fixture.apply(3, false);
            assertEquals(FrameRecoveryStatus.Phase.VERIFYING, fixture.recovery.status().phase());
            fixture.apply(4, true);
            assertEquals(SUCCEEDED, fixture.recovery.status().phase());
        }
    }

    @Test public void incompleteSeedAndWriterWithoutFlushHaveBoundedWait() {
        var fixture = new Fixture();
        fixture.now += 3 * SEC;
        fixture.progress.recordGenerationChanged(2, fixture.now);
        fixture.tick(false);
        assertEquals(FrameHealthState.WAITING_SEED, fixture.recovery.status().healthState());
        fixture.now += 11 * SEC;
        fixture.tick(false);
        assertEquals(FrameRecoveryLevel.L3_REMOTE_REFRESH, fixture.recovery.status().activeLevel());
        var first = fixture.refresh;
        fixture.now += 14 * SEC;
        fixture.tick(false);
        assertEquals(first, fixture.refresh);
        fixture.now += 2 * SEC;
        fixture.tick(false);
        assertNotEquals(first, fixture.refresh);
        assertFalse(fixture.recovery.isCurrentOperation(first));
    }

    @Test public void watchdogSeeingNewLayoutBeforeCallbackRetiresTheOldWriterAdmission() {
        var fixture = new Fixture();
        fixture.manual();
        var old = fixture.refresh;
        fixture.event(old, Phase.SENDING, fixture.now);
        var priorLayout = fixture.progress.snapshot(fixture.now);
        fixture.progress.recordGenerationChanged(2, ++fixture.now);
        fixture.tick(false);
        assertFalse(fixture.recovery.isCurrentOperation(old));
        fixture.event(old, Phase.FLUSHED, fixture.now);
        fixture.recovery.evaluate(fixture.now, priorLayout, true, true, false, false, false);
        fixture.manual();
        assertEquals(2, fixture.refresh.frame().frameGeneration());
        fixture.recovery.onGenerationChanged(1, 1, ++fixture.now);
        assertTrue(fixture.recovery.isCurrentOperation(fixture.refresh));
    }

    @Test public void legacyRefreshReceiptMustMatchCurrentPhaseEpochGenerationAndReason() {
        var fixture = new Fixture();
        fixture.recovery.onTransportStarted(1, fixture.now);
        fixture.recovery.onRefreshFlushed(1, 1, RefreshReason.USER_REFRESH, fixture.now, true);
        fixture.recovery.onRefreshTimedOut(1, 1, RefreshReason.USER_REFRESH, fixture.now,
                fixture.progress.snapshot(fixture.now), false, false);
        fixture.manual();
        long started = fixture.now;
        fixture.recovery.onRefreshFlushed(2, 1, RefreshReason.USER_REFRESH, started, true);
        fixture.recovery.onRefreshFlushed(1, 2, RefreshReason.USER_REFRESH, started, true);
        fixture.recovery.onRefreshFlushed(1, 1, RefreshReason.HEALTH_PROBE, started, true);
        fixture.recovery.onRefreshFlushed(1, 1, RefreshReason.USER_REFRESH, started - 1, true);
        fixture.recovery.onRefreshTimedOut(1, RefreshReason.USER_REFRESH, started,
                fixture.progress.snapshot(fixture.now), false, false);
        assertEquals(RECOVERING, fixture.recovery.status().phase());

        fixture.recovery.onRefreshFlushed(1, 1, null, started, true);
        fixture.recovery.onRefreshTimedOut(1, 1, RefreshReason.USER_REFRESH, started + 1,
                fixture.progress.snapshot(fixture.now), false, false);
        assertEquals(RECOVERING, fixture.recovery.status().phase());
        fixture.recovery.onRefreshTimedOut(1, RefreshReason.USER_REFRESH, started,
                fixture.progress.snapshot(fixture.now), false, false);
        assertEquals(FAILED, fixture.recovery.status().phase());
    }

    @Test public void pixelDecodeWithoutUiApplyStopsResponseTimeoutButStillHasVerificationDeadline() {
        var fixture = new Fixture();
        fixture.manual();
        var identity = fixture.refresh;
        long receipt = fixture.now;
        fixture.event(identity, Phase.FLUSHED, receipt);
        fixture.now += SEC;
        fixture.progress.recordValidPixelDecoded(fixture.now, true, false);
        fixture.tick(false);
        assertEquals(FrameRecoveryStatus.Phase.VERIFYING, fixture.recovery.status().phase());
        fixture.event(identity, Phase.TIMED_OUT, receipt);
        assertEquals(FrameRecoveryStatus.Phase.VERIFYING, fixture.recovery.status().phase());
        fixture.now += 7 * SEC;
        fixture.tick(false);
        assertEquals(FAILED, fixture.recovery.status().phase());
    }

    @Test public void recoveryTimingSeparatesAdmissionSendFlushPixelAndApply() {
        var fixture = new Fixture();
        fixture.manual();
        var owner = fixture.refresh;
        fixture.now += 2 * SEC;
        fixture.event(owner, Phase.SENDING, fixture.now);
        fixture.now += SEC;
        fixture.event(owner, Phase.FLUSHED, fixture.now);
        fixture.now += 2 * SEC;
        long pixelAt = fixture.now;
        fixture.progress.recordValidPixelDecoded(pixelAt, true, true);
        fixture.tick(false);
        fixture.tick(false);
        fixture.now += SEC;
        fixture.recovery.onFrameApplied(1, 1, 2, true, pixelAt, fixture.now);
        assertEquals(SUCCEEDED, fixture.recovery.status().phase());
        var timing = fixture.logs.stream().filter(message -> message.startsWith("schema=1 event=")).toList();
        assertEquals(3, timing.size());
        assertTrue(timing.stream().allMatch(message -> message.contains(" token=" + owner.operationToken() + " ")));
        assertTrue(timing.get(0).contains("event=FLUSHED"));
        assertTrue(timing.get(0).contains("admissionToSendMs=2000 sendToFlushMs=1000"));
        assertTrue(timing.get(1).contains("event=PIXEL_OBSERVED"));
        assertTrue(timing.get(1).contains("flushToPixelMs=2000"));
        assertTrue(timing.get(2).contains("event=APPLIED"));
        assertTrue(timing.get(2).contains("pixelToEventMs=1000"));
    }

    @Test public void recoveryTimingDoesNotTurnPreFlushPixelsOrMissingSendingIntoZeroDelay() {
        var early = new Fixture();
        early.manual();
        var owner = early.refresh;
        early.event(owner, Phase.SENDING, early.now);
        early.apply(2, true);
        early.now += SEC;
        early.event(owner, Phase.FLUSHED, early.now);
        assertEquals(SUCCEEDED, early.recovery.status().phase());
        assertTrue(early.logs.stream().anyMatch(message -> message.startsWith("schema=1 event=APPLIED")
                && message.contains("flushToPixelMs=-1") && message.contains("sendToPixelMs=1000")));

        var unsent = new Fixture();
        unsent.manual();
        unsent.now += 15 * SEC;
        unsent.tick(false);
        assertTrue(unsent.logs.stream().anyMatch(message -> message.startsWith("schema=1 event=L3_UNFLUSHED_TIMEOUT")
                && message.contains("admissionToSendMs=-1") && message.contains("snapshot=matched")));
    }

    @Test public void timeoutCallbackBeforeMonitorTickHonorsCurrentPixelEvidence() {
        var fixture = new Fixture();
        fixture.manual();
        var owner = fixture.refresh;
        long sent = fixture.now;
        fixture.event(owner, Phase.SENDING, sent);
        fixture.event(owner, Phase.FLUSHED, sent);
        fixture.now += 10 * SEC;
        fixture.progress.recordValidPixelDecoded(fixture.now, true, true);
        fixture.event(owner, Phase.TIMED_OUT, sent);
        assertEquals(FrameRecoveryStatus.Phase.VERIFYING, fixture.recovery.status().phase());
        assertTrue(fixture.cancelled.isEmpty());
        fixture.now += 5 * SEC;
        fixture.event(owner, Phase.TIMED_OUT, sent);
        fixture.tick(false);
        assertEquals(FrameRecoveryStatus.Phase.VERIFYING, fixture.recovery.status().phase());
        fixture.now += SEC;
        fixture.tick(false);
        assertEquals(FAILED, fixture.recovery.status().phase());
        assertTrue(fixture.logs.stream().anyMatch(message -> message.contains("L3_VERIFY_TIMED_OUT")));
        assertEquals(List.of(owner), fixture.cancelled);
    }

    @Test public void timeoutRaceStillRequiresCurrentPixelsAndPhysicalSend() {
        for (int scenario = 0; scenario < 5; scenario++) {
            var fixture = new Fixture();
            fixture.manual();
            var owner = fixture.refresh;
            fixture.now += SEC;
            if (scenario == 0) fixture.progress.recordValidPixelDecoded(fixture.now, true, true);
            long sent = ++fixture.now;
            fixture.event(owner, Phase.SENDING, sent);
            fixture.event(owner, Phase.FLUSHED, sent);
            fixture.now += 10 * SEC;
            var progress = fixture.progress;
            if (scenario == 1) {
                progress.recordMvsStateUpdate(fixture.now);
                progress.recordProtocolMessageCompleted(fixture.now, true);
                progress.recordValidPixelDecoded(fixture.now, false, true);
            } else if (scenario == 2 || scenario == 3) {
                progress = new FramePipelineProgress(scenario == 2 ? 9 : 1, () -> fixture.now);
                progress.recordGenerationChanged(scenario == 3 ? 9 : 1, fixture.now);
                progress.recordValidPixelDecoded(fixture.now, true, true);
            }
            fixture.recovery.onRemoteRefreshEvent(new RecoveryRefreshEvent(owner, RefreshReason.USER_REFRESH,
                    Phase.TIMED_OUT, sent, true), scenario == 4 ? null : progress.snapshot(fixture.now),
                    false, false);
            assertEquals(FAILED, fixture.recovery.status().phase());
            assertEquals(List.of(owner), fixture.cancelled);
        }
    }

    @Test public void legacyTimeoutAlsoReconcilesPixelsBeforeFailure() {
        var fixture = new Fixture();
        fixture.recovery.onTransportStarted(1, fixture.now);
        fixture.manual();
        long sent = fixture.now;
        fixture.recovery.onRefreshFlushed(1, 1, RefreshReason.USER_REFRESH, sent, false);
        fixture.now += 10 * SEC;
        fixture.progress.recordValidPixelDecoded(fixture.now, true, false);
        fixture.recovery.onRefreshTimedOut(1, 1, RefreshReason.USER_REFRESH, sent,
                fixture.progress.snapshot(fixture.now), false, false);
        assertEquals(FrameRecoveryStatus.Phase.VERIFYING, fixture.recovery.status().phase());
        fixture.apply(2, true);
        assertEquals(SUCCEEDED, fixture.recovery.status().phase());
    }

    @Test public void twoRemoteRefreshesThenUnavailableSnapshotRespectTheExistingWindowBudget() {
        var fixture = new Fixture();
        fixture.stallTransportAndExpireTwoRefreshes(false, false);
        assertEquals(EXHAUSTED, fixture.recovery.status().phase());
        fixture.apply(2, true);
        assertEquals(SUCCEEDED, fixture.recovery.status().phase());
        fixture.progress.recordFrameEnqueued(1, 2, 0, 0, fixture.now);
        fixture.progress.recordFrameDrawn(1, 2, fixture.now);
        fixture.now += SEC;
        fixture.progress.recordValidatedFramePublished(1, 3, true, fixture.now);
        fixture.now += 5 * SEC;
        fixture.tick(false);
        assertEquals(FrameRecoveryLevel.L2_LOCAL_SNAPSHOT, fixture.recovery.status().activeLevel());
        fixture.snapshotCallback.onUnavailable(1, 1);
        assertEquals(EXHAUSTED, fixture.recovery.status().phase());
        assertEquals(2, fixture.cancelled.size());
    }

    @Test public void retiredSnapshotCallbackCannotConsumeARecoveryAfterManualRefreshOrOutputChange() {
        var fixture = new Fixture();
        fixture.now += 5 * SEC;
        fixture.progress.recordValidatedFramePublished(1, 2, true, fixture.now);
        fixture.now += 5 * SEC;
        fixture.tick(false);
        assertEquals(FrameRecoveryLevel.L2_LOCAL_SNAPSHOT, fixture.recovery.status().activeLevel());
        var old = fixture.snapshot;
        var callback = fixture.snapshotCallback;
        fixture.recovery.onOutputGenerationChanged(0, fixture.now);
        fixture.recovery.onOutputGenerationChanged(1, fixture.now);
        assertTrue(fixture.recovery.isCurrentOperation(old));
        fixture.recovery.onOutputGenerationChanged(2, fixture.now);
        assertFalse(fixture.recovery.isCurrentOperation(old));
        fixture.manual();
        callback.onTimedOut(1, 1);
        callback.onUnavailable(1, 1);
        assertEquals(FrameRecoveryLevel.L3_REMOTE_REFRESH, fixture.recovery.status().activeLevel());
        assertTrue(fixture.recovery.isCurrentOperation(fixture.refresh));
    }

    @Test public void rejectedAutomaticRefreshTerminatesWithoutRetryingTheRetiredRequest() {
        var fixture = new Fixture();
        fixture.acceptRefresh = false;
        fixture.now += 6 * SEC;
        fixture.recovery.evaluate(fixture.now, fixture.progress.snapshot(fixture.now), true, true, true, false, false);
        var rejected = fixture.refresh;
        assertEquals(EXHAUSTED, fixture.recovery.status().phase());
        assertFalse(fixture.recovery.isCurrentOperation(rejected));
        assertEquals(List.of(rejected), fixture.cancelled);
        fixture.event(rejected, Phase.FLUSHED, fixture.now);
        fixture.event(rejected, Phase.TIMED_OUT, fixture.now);
        assertEquals(List.of(rejected), fixture.cancelled);
        assertEquals(0, fixture.reconnects);
    }

    @Test public void noPipelineOrStaleEpochCannotAffectOwnedLocalSnapshot() {
        var fixture = new Fixture();
        fixture.manual();
        var before = fixture.refresh;
        var local = fixture.snapshot;
        var stale = new FramePipelineProgress(2, () -> fixture.now);
        assertFalse(fixture.recovery.startManualRefresh(fixture.now, null));
        assertFalse(fixture.recovery.startManualRefresh(fixture.now, stale.snapshot(fixture.now)));
        fixture.recovery.evaluate(fixture.now, null, true, false, false, false, false);
        fixture.recovery.evaluate(fixture.now, fixture.progress.snapshot(fixture.now),
                false, true, false, false, false);
        fixture.recovery.evaluate(fixture.now, stale.snapshot(fixture.now), true, false, true, true, true);
        fixture.recovery.onGenerationChanged(2, 3, fixture.now);
        assertTrue(fixture.recovery.isCurrentOperation(before));
        assertFalse(fixture.recovery.isCurrentOperation(OperationIdentity.of(9, 1, 1, 0, 1,
                local.operationToken(), local.operationType())));
        assertFalse(fixture.recovery.isCurrentOperation(OperationIdentity.of(3, 1, 1, 0, 2,
                local.operationToken(), local.operationType())));
    }

    @Test public void oldLocalRebuildCallbacksAreDiscardedAfterAnotherManualRefresh() {
        var fixture = new Fixture();
        fixture.manual();
        var previous = fixture.snapshotCallback;
        fixture.manual();
        var current = fixture.refresh;
        previous.onUnavailable(1, 1);
        previous.onTimedOut(1, 1);
        fixture.recovery.onRefreshFlushed(1, 1, RefreshReason.USER_REFRESH, fixture.now, true);
        fixture.now += 12 * SEC;
        fixture.tick(false);
        assertTrue(fixture.recovery.isCurrentOperation(current));
        assertEquals(RECOVERING, fixture.recovery.status().phase());
        fixture.event(current, Phase.FLUSHED, fixture.now);
        fixture.now += 2 * SEC;
        fixture.tick(false);
        assertEquals(RECOVERING, fixture.recovery.status().phase());
    }

    @Test public void unclassifiedMessageCanExtendRefreshOnlyWhileReaderMakesProgress() {
        for (boolean blocked : new boolean[]{false, true}) {
            var fixture = new Fixture();
            fixture.manual();
            fixture.event(fixture.refresh, Phase.FLUSHED, fixture.now);
            fixture.progress.recordMessageStarted(fixture.now);
            long blockedAt = blocked ? fixture.now : 0;
            fixture.now += 11 * SEC;
            fixture.progress.recordSocketState(fixture.now - SEC, 0, blockedAt, 0);
            fixture.tick(false);
            assertEquals(RECOVERING, fixture.recovery.status().phase());

            fixture.now += 16 * SEC;
            fixture.progress.recordSocketState(fixture.now - 16 * SEC, 0, fixture.now - 16 * SEC, 0);
            fixture.tick(false);
            assertEquals(FAILED, fixture.recovery.status().phase());
        }
    }

    @Test public void automaticLegacyRefreshCanEndWithMissingProgressWithoutDispatchingNewRequests() {
        var fixture = new Fixture();
        fixture.recovery.onTransportStarted(1, fixture.now);
        fixture.now += 5 * SEC;
        fixture.recovery.evaluate(fixture.now, fixture.progress.snapshot(fixture.now), true, true, true, false, false);
        var request = fixture.refresh;
        fixture.recovery.onRefreshFlushed(1, 1, RefreshReason.RENDER_RECOVERY, 0, true);
        fixture.recovery.onRefreshTimedOut(1, 1, RefreshReason.RENDER_RECOVERY, 1,
                null, false, false);
        assertEquals(EXHAUSTED, fixture.recovery.status().phase());
        assertEquals(List.of(request), fixture.cancelled);
    }

    @Test public void laterTransportFaultAfterTwoRefreshesKeepsBudgetExhaustedUntilTrustedPixels() {
        var fixture = new Fixture();
        fixture.stallTransportAndExpireTwoRefreshes(false, false);
        fixture.apply(2, true);
        assertEquals(SUCCEEDED, fixture.recovery.status().phase());
        fixture.tick(true);
        assertEquals(EXHAUSTED, fixture.recovery.status().phase());
        assertEquals(2, fixture.cancelled.size());
    }

    @Test public void continuousHealthyOutputReplenishesOnlyAfterFullStabilityWindow() {
        var fixture = new Fixture();
        fixture.stallTransportAndExpireTwoRefreshes(false, false);
        fixture.apply(2, true);
        fixture.progress.recordFrameEnqueued(1, 2, 0, 0, fixture.now);
        fixture.progress.recordFrameDrawn(1, 2, fixture.now);
        fixture.tick(false);
        fixture.now += 60 * SEC;
        fixture.tick(false);
        assertTrue(fixture.logs.stream().anyMatch(message -> message.contains("budget reset after 60s")));
        fixture.tick(true);
        assertEquals(FrameRecoveryLevel.L3_REMOTE_REFRESH, fixture.recovery.status().activeLevel());
    }

    @Test public void l4AndL1WaitThroughTheirDeadlineBeforeRequiringFallback() {
        var network = new Fixture();
        network.reconnectAllowed = true;
        network.stallTransportAndExpireTwoRefreshes(true, true);
        network.now += 20 * SEC;
        network.tick(false);
        assertEquals(FrameRecoveryLevel.L4_RECONNECT_TRANSPORT, network.recovery.status().activeLevel());

        var local = new Fixture();
        local.now += 5 * SEC;
        local.progress.recordValidatedFramePublished(1, 2, true, local.now);
        local.progress.recordFrameEnqueued(1, 2, 1, local.now, local.now);
        local.progress.recordFrameApplied(1, 2, local.now);
        local.now += 5 * SEC;
        local.tick(false);
        local.now += SEC;
        local.tick(false);
        assertEquals(FrameRecoveryLevel.L1_LOCAL_REDRAW, local.recovery.status().activeLevel());
    }

    @Test public void consecutiveManualWireTimeoutsUseExistingReconnectBudgetAndKeepThePromptVisible() {
        for (boolean autoReconnect : new boolean[]{false, true}) {
            for (boolean budgetAvailable : new boolean[]{false, true}) {
                var fixture = new Fixture();
                fixture.reconnectAllowed = true;
                fixture.now += SEC;
                fixture.progress.recordMeaningfulInputSent(FramePipelineProgress.InputKind.CLICK, fixture.now);
                fixture.manualTimeout(autoReconnect, budgetAvailable);
                assertEquals(FAILED, fixture.recovery.status().phase());
                assertEquals(0, fixture.reconnects);
                fixture.now += TimeUnit.MILLISECONDS.toNanos(59_055);
                fixture.manualTimeout(autoReconnect, budgetAvailable);
                if (autoReconnect && budgetAvailable) {
                    assertEquals(FrameRecoveryLevel.L4_RECONNECT_TRANSPORT, fixture.recovery.status().activeLevel());
                    assertEquals(1, fixture.reconnects);
                    continue;
                }
                assertEquals(FrameHealthReason.MANUAL_RECONNECT_REQUIRED, fixture.recovery.status().healthReason());
                fixture.now += SEC;
                fixture.tick(false);
                assertEquals(FrameHealthReason.MANUAL_RECONNECT_REQUIRED, fixture.recovery.status().healthReason());
                assertEquals(0, fixture.reconnects);
                fixture.apply(2, true);
                fixture.tick(false);
                assertNotEquals(FrameHealthReason.MANUAL_RECONNECT_REQUIRED, fixture.recovery.status().healthReason());
            }
        }
    }

    @Test public void manualRefreshNeverReconnectsAnIdleOrRecoveringDesktop() {
        var fixture = new Fixture();
        fixture.reconnectAllowed = true;
        fixture.manualTimeout(true, true);
        fixture.now += 60 * SEC;
        fixture.manualTimeout(true, true);
        assertEquals(FrameHealthReason.REMOTE_REFRESH_TIMED_OUT, fixture.recovery.status().healthReason());
        assertEquals(0, fixture.reconnects);

        fixture.progress.recordMeaningfulInputSent(FramePipelineProgress.InputKind.KEY, ++fixture.now);
        fixture.manualTimeout(true, true);
        fixture.apply(2, true);
        fixture.now += 60 * SEC;
        fixture.manualTimeout(true, true);
        assertEquals(FrameHealthReason.REMOTE_REFRESH_TIMED_OUT, fixture.recovery.status().healthReason());
        assertEquals(0, fixture.reconnects);
    }

    @Test public void remoteApplicationNeedsTheCurrentOutputsDrawAndRejectsEmptyUpdates() {
        var f = new Fixture();
        f.manual();
        f.event(f.refresh, Phase.SENDING, f.now);
        f.event(f.refresh, Phase.FLUSHED, f.now);
        f.recovery.onOutputApplied(1, 1, 1, 2, true, 0, f.now);
        f.recovery.onFrameDrawn(1, 1, 1, 2, f.now);
        assertNotEquals(SUCCEEDED, f.recovery.status().phase());
        f.recovery.onOutputApplied(1, 1, 1, 3, true, ++f.now, f.now);
        f.recovery.onFrameDrawn(1, 1, 2, 3, f.now);
        f.recovery.onFrameDrawn(1, 1, 1, 2, f.now);
        assertNotEquals(SUCCEEDED, f.recovery.status().phase());
        f.recovery.onOutputGenerationChanged(2, f.now);
        f.recovery.onFrameDrawn(1, 1, 2, 3, f.now);
        assertNotEquals(SUCCEEDED, f.recovery.status().phase());
        f.recovery.onOutputApplied(1, 1, 2, 4, false, ++f.now, f.now);
        f.recovery.onFrameDrawn(1, 1, 2, 4, f.now);
        assertEquals(SUCCEEDED, f.recovery.status().phase());
    }

    @Test public void drawCanTrailAppliedLoginFramesButNeedsTheBoundOutput() {
        var f = new Fixture();
        f.manual();
        f.event(f.refresh, Phase.SENDING, f.now);
        f.event(f.refresh, Phase.FLUSHED, f.now);
        f.recovery.onOutputApplied(1, 1, 1, 2, false, ++f.now, f.now);
        f.recovery.onOutputApplied(1, 1, 1, 3, false, ++f.now, f.now);
        f.recovery.onFrameDrawn(1, 1, 3, f.now);
        f.recovery.onFrameDrawn(1, 1, 1, 1, f.now);
        assertNotEquals(SUCCEEDED, f.recovery.status().phase());
        f.recovery.onFrameDrawn(1, 1, 1, 2, f.now);
        assertEquals(SUCCEEDED, f.recovery.status().phase());
        assertEquals(2, f.recovery.lastRecoveredSequence());
    }

    @Test public void earlyDrawnDeltaCanConfirmOnlyAfterMatchingFlushOnTrustedOutput() {
        var f = new Fixture();
        f.manual();
        f.event(f.refresh, Phase.SENDING, f.now);
        f.recovery.onOutputApplied(1, 1, 1, 2, false, ++f.now, f.now);
        f.recovery.onFrameDrawn(1, 1, 1, 2, f.now);
        assertNotEquals(SUCCEEDED, f.recovery.status().phase());
        f.event(f.refresh, Phase.FLUSHED, ++f.now);
        assertEquals(SUCCEEDED, f.recovery.status().phase());
        var needsSeed = new RemoteRefreshEvidence();
        needsSeed.reset(1, true);
        needsSeed.sentAt = 2;
        needsSeed.recordEarly(3, false, 3, 4);
        assertNull(needsSeed.takeEarly());
    }

    @Test public void appleInputProbeRebuildsOnceAndRepairsMissingOutputWithoutAnotherNetworkRequest() {
        var f = new Fixture();
        f.progress.setServerPush(true);
        f.now += 3 * SEC;
        f.progress.recordMeaningfulInputSent(FramePipelineProgress.InputKind.KEY, f.now);
        f.now += SEC;
        f.tick(false);
        assertNotNull(f.snapshot);
        var owner = f.refresh;
        assertNotNull(owner);
        f.recovery.onOutputApplied(1, 1, 1, 2, true, 0, f.now);
        assertTrue(f.logs.stream().anyMatch(m -> m.contains("Probe snapshot delivered epoch=1")));
        f.event(owner, Phase.SENDING, f.now);
        f.event(owner, Phase.FLUSHED, f.now);
        f.progress.recordValidPixelDecoded(++f.now, true, true);
        f.tick(false);
        f.now += SEC;
        f.tick(false);
        f.now += SEC;
        f.tick(false);
        assertEquals(1, f.repairs);
        assertEquals(owner, f.refresh);
        assertEquals(2, f.rebuilds);
    }

    @Test public void outputAppliedAndDrawnEnforceEpochGenerationOutputAndLegacyMode() {
        var f = new Fixture();
        f.manual();
        f.event(f.refresh, Phase.SENDING, f.now);
        f.event(f.refresh, Phase.FLUSHED, f.now);
        f.recovery.onOutputApplied(9, 1, 1, 2, true, ++f.now, f.now);
        f.recovery.onOutputApplied(1, 1, 9, 2, true, ++f.now, f.now);
        f.recovery.onOutputApplied(1, 9, 1, 2, true, ++f.now, f.now);
        assertEquals(RECOVERING, f.recovery.status().phase());

        var legacy = new Fixture();
        legacy.recovery.onTransportStarted(1, legacy.now);
        legacy.manual();
        legacy.recovery.onOutputApplied(1, 1, 1, 2, true, ++legacy.now, legacy.now);
        legacy.recovery.onFrameDrawn(1, 1, 1, 2, legacy.now);
        assertEquals(SUCCEEDED, legacy.recovery.status().phase());

        var local = new Fixture();
        local.now += 5 * SEC;
        local.progress.recordValidatedFramePublished(1, 2, true, local.now);
        local.progress.recordFrameEnqueued(1, 2, 1, local.now, local.now);
        local.progress.recordFrameApplied(1, 2, local.now);
        local.now += 5 * SEC;
        local.tick(false);
        assertEquals(FrameRecoveryLevel.L1_LOCAL_REDRAW, local.recovery.status().activeLevel());
        local.recovery.onOutputApplied(1, 1, 1, 2, true, ++local.now, local.now);
        local.recovery.onFrameDrawn(1, 1, 1, 1, local.now);
        assertEquals(RECOVERING, local.recovery.status().phase());
        local.recovery.onFrameDrawn(1, 1, 1, 2, local.now);
        assertEquals(SUCCEEDED, local.recovery.status().phase());
        local.recovery.onFrameDrawn(1, 1, 1, 3, local.now);
        assertEquals(SUCCEEDED, local.recovery.status().phase());
    }

    @Test public void inputProbeSkipsLocalRebuildUnlessServerPushFramebufferAndOutputAreReady() {
        var nonPush = new Fixture();
        nonPush.progress.setServerPush(false);
        nonPush.now += 3 * SEC;
        nonPush.progress.recordMeaningfulInputSent(FramePipelineProgress.InputKind.KEY, nonPush.now);
        nonPush.now += 6 * SEC;
        nonPush.tick(false);
        assertNotNull(nonPush.refresh);
        assertEquals(0, nonPush.rebuilds);

        var waitingSeed = new Fixture();
        waitingSeed.progress.setServerPush(true);
        waitingSeed.now += 3 * SEC;
        waitingSeed.progress.recordGenerationChanged(2, waitingSeed.now);
        waitingSeed.tick(false);
        waitingSeed.now += 11 * SEC;
        waitingSeed.tick(false);
        assertNotNull(waitingSeed.refresh);
        assertEquals(0, waitingSeed.rebuilds);

        for (boolean switching : new boolean[]{false, true}) {
            var retry = new Fixture();
            retry.progress.setServerPush(true);
            retry.now += 3 * SEC;
            retry.progress.recordMeaningfulInputSent(FramePipelineProgress.InputKind.KEY, retry.now);
            retry.now += SEC;
            retry.tick(false);
            var first = retry.refresh;
            assertNotNull(first);
            assertEquals(1, retry.rebuilds);
            retry.progress.recordOutputState(FramePipelineProgress.OutputType.PAD, 1, switching, switching, ++retry.now);
            retry.now += 16 * SEC;
            retry.tick(false);
            assertNotEquals(first, retry.refresh);
            assertEquals(1, retry.rebuilds);
        }
    }

    private static final class Fixture implements FrameRecoveryActions {
        int repairs, rebuilds;
        @Override public void triggerLocalRedraw(OperationIdentity identity, boolean rebind) {
            if (rebind) repairs++;
        }
        long now = SEC;
        final FramePipelineProgress progress = new FramePipelineProgress(1, () -> now);
        final FrameRecoveryController recovery = new FrameRecoveryController(new FrameHealthMonitor(),
                new FrameRecoveryPolicy(), new FrameRecoveryBudget(), () -> now, this);
        final List<OperationIdentity> cancelled = new ArrayList<>();
        final List<String> logs = new ArrayList<>();
        OperationIdentity refresh, snapshot;
        FrameSnapshotCoordinator.Callback snapshotCallback;
        boolean acceptRefresh = true, acceptSnapshot = true, reconnectAllowed;
        int reconnects;
        OperationIdentity reconnect;

        Fixture() {
            recovery.resetForNewLogicalSession(now);
            recovery.onTransportStarted(3, 1, now);
            progress.recordGenerationChanged(1, now);
            progress.recordOutputState(FramePipelineProgress.OutputType.PAD, 1, true, false, now);
            progress.recordValidPixelDecoded(now, true, false);
            progress.recordValidatedFramePublished(1, 1, true, now);
            progress.recordFrameApplied(1, 1, now);
            progress.recordFrameDrawn(1, 1, now);
        }

        void tick(boolean transportStalled) {
            recovery.evaluate(now, progress.snapshot(now), true, progress.snapshot(now).framebufferComplete(),
                    transportStalled, reconnectAllowed, true);
        }

        void stallTransportAndExpireTwoRefreshes(boolean autoReconnect, boolean budgetAvailable) {
            now += 5 * SEC;
            recovery.evaluate(now, progress.snapshot(now), true, true, true, autoReconnect, budgetAvailable);
            for (int i = 0; i < 2; i++) {
                var identity = refresh;
                recovery.onRemoteRefreshEvent(new RecoveryRefreshEvent(identity, RefreshReason.RENDER_RECOVERY,
                        Phase.FLUSHED, now, true), progress.snapshot(now), autoReconnect, budgetAvailable);
                long receipt = now;
                now += 10 * SEC;
                recovery.onRemoteRefreshEvent(new RecoveryRefreshEvent(identity, RefreshReason.RENDER_RECOVERY,
                        Phase.TIMED_OUT, receipt, true), progress.snapshot(now), autoReconnect, budgetAvailable);
            }
        }

        void manual() {
            now += SEC;
            assertTrue(recovery.startManualRefresh(now, progress.snapshot(now)));
        }

        void manualTimeout(boolean autoReconnect, boolean budgetAvailable) {
            manual();
            long sendAt = now;
            for (Phase phase : List.of(Phase.SENDING, Phase.FLUSHED)) {
                recovery.onRemoteRefreshEvent(new RecoveryRefreshEvent(refresh, RefreshReason.USER_REFRESH,
                        phase, sendAt, true), progress.snapshot(now), autoReconnect, budgetAvailable);
            }
            now += 10 * SEC;
            recovery.onRemoteRefreshEvent(new RecoveryRefreshEvent(refresh, RefreshReason.USER_REFRESH,
                    Phase.TIMED_OUT, sendAt, true), progress.snapshot(now), autoReconnect, budgetAvailable);
        }

        void event(OperationIdentity owner, Phase phase, long receipt) {
            recovery.onRemoteRefreshEvent(new RecoveryRefreshEvent(owner, RefreshReason.USER_REFRESH, phase,
                    receipt, true), progress.snapshot(now), false, false);
        }

        void apply(long seq, boolean full) {
            now += SEC;
            var gen = progress.snapshot(now).generation();
            progress.recordValidPixelDecoded(now, true, false);
            progress.recordValidatedFramePublished(gen, seq, full, now);
            progress.recordFrameApplied(gen, seq, now);
            recovery.onFrameApplied(1, gen, seq, full, now, now);
        }

        @Override public boolean triggerRemoteRefresh(OperationIdentity owner, RefreshReason reason) {
            refresh = owner;
            return acceptRefresh;
        }
        @Override public boolean triggerLocalSnapshot(OperationIdentity owner, FrameSnapshotCoordinator.Callback callback) {
            rebuilds++;
            snapshot = owner;
            snapshotCallback = callback;
            return acceptSnapshot;
        }
        @Override public boolean triggerTransportReconnect(OperationIdentity owner, String reason) {
            reconnect = owner;
            reconnects++;
            return reconnectAllowed;
        }
        @Override public void cancelRemoteRefresh(OperationIdentity owner) { cancelled.add(owner); }
        @Override public void setDeltaSuppression(boolean suppress, boolean exhausted) { }
        @Override public void onStatusChanged(FrameRecoveryStatus status) { }
        @Override public void log(LogLevel level, String category, String message) { logs.add(message); }
    }
}
