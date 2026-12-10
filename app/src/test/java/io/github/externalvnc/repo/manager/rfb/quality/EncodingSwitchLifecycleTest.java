package io.github.externalvnc.repo.manager.rfb.quality;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import io.github.externalvnc.common.EncodingMode;
import io.github.externalvnc.common.EncodingCapabilities;
import io.github.externalvnc.common.EncodingSwitchEvent;
import io.github.externalvnc.repo.manager.rfb.codec.EncodingId;
import io.github.externalvnc.repo.manager.rfb.quality.EncodingSwitchCoordinator.State;
import io.github.externalvnc.repo.manager.rfb.quality.EncodingSwitchCoordinator.TimeoutOutcome;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import org.junit.Test;

/**
 * Exhaustive bounded lifecycle regression tests for FR-03 / BUG-03 (RT-06, RT-07, RT-08, RT-09, RT-10).
 */
public class EncodingSwitchLifecycleTest {
    private static final long SEC = TimeUnit.SECONDS.toNanos(1);
    private static final List<Integer> COMPAT = Arrays.asList(6, 1, 0, -223, -308);
    private static final List<Integer> ZRLE = Arrays.asList(16, 6, 1, 0, -223, -308);

    @Test public void rt06_everyNonTerminalStateHasBoundedTimeoutAndHard60sCeiling() {
        // 1. WAITING_SAFE_BOUNDARY timeout (15s)
        EncodingSwitchCoordinator c1 = new EncodingSwitchCoordinator();
        assertNotNull(c1.requestSwitch(EncodingMode.COMPATIBLE, EncodingMode.ZRLE_PREFERRED,
                COMPAT, ZRLE, false, true, 1L, 10 * SEC));
        assertEquals(TimeoutOutcome.NONE, c1.checkTimeout(24 * SEC));
        assertEquals(TimeoutOutcome.FAILED_BEFORE_WIRE, c1.checkTimeout(25 * SEC));
        assertEquals(State.FAILED, c1.snapshot().state());
        assertEquals(EncodingSwitchEvent.Reason.BOUNDARY_TIMEOUT, c1.snapshot().reasonCode());
        assertFalse(c1.isInFlight());

        // 2. QUEUED timeout (5s)
        EncodingSwitchCoordinator c2 = new EncodingSwitchCoordinator();
        assertNotNull(c2.requestSwitch(EncodingMode.COMPATIBLE, EncodingMode.ZRLE_PREFERRED,
                COMPAT, ZRLE, false, true, 2L, 10 * SEC));
        assertNotNull(c2.takeReadyForBoundaryFlush(11 * SEC));
        assertEquals(TimeoutOutcome.NONE, c2.checkTimeout(15 * SEC));
        assertEquals(TimeoutOutcome.FAILED_BEFORE_WIRE, c2.checkTimeout(16 * SEC));
        assertEquals(State.FAILED, c2.snapshot().state());
        assertEquals(EncodingSwitchEvent.Reason.QUEUE_TIMEOUT, c2.snapshot().reasonCode());

        // 3. SENDING timeout (15s)
        EncodingSwitchCoordinator c3 = new EncodingSwitchCoordinator();
        var p3 = c3.requestSwitch(EncodingMode.COMPATIBLE, EncodingMode.ZRLE_PREFERRED,
                COMPAT, ZRLE, false, true, 3L, 10 * SEC);
        assertNotNull(c3.takeReadyForBoundaryFlush(11 * SEC));
        assertTrue(c3.beginSending(p3.switchGeneration(), 12 * SEC));
        assertEquals(TimeoutOutcome.NONE, c3.checkTimeout(26 * SEC));
        assertEquals(TimeoutOutcome.SEND_UNKNOWN, c3.checkTimeout(27 * SEC));
        assertEquals(State.SEND_OUTCOME_UNKNOWN, c3.snapshot().state());
        assertEquals(EncodingSwitchEvent.Reason.SEND_TIMEOUT, c3.snapshot().reasonCode());

        // 4. WAITING_FRAME_APPLY timeout (5s) -> enters ROLLING_BACK -> ROLLING_BACK timeout (10s) -> FAILED
        EncodingSwitchCoordinator c4 = new EncodingSwitchCoordinator();
        var p4 = c4.requestSwitch(EncodingMode.COMPATIBLE, EncodingMode.ZRLE_PREFERRED,
                COMPAT, ZRLE, false, true, 4L, 10 * SEC);
        assertNotNull(c4.takeReadyForBoundaryFlush(10 * SEC));
        assertTrue(c4.beginSending(p4.switchGeneration(), 10 * SEC));
        assertTrue(c4.markFlushed(p4.switchGeneration(), 10 * SEC));
        assertTrue(c4.onDecodedRectangle(EncodingId.ZRLE, true));
        assertTrue(c4.onTargetFramePublished(1L, 5L, 12 * SEC));
        assertEquals(State.WAITING_FRAME_APPLY, c4.snapshot().state());
        assertEquals(TimeoutOutcome.NONE, c4.checkTimeout(16 * SEC));
        assertEquals(TimeoutOutcome.ROLLBACK_APPLY_TIMEOUT, c4.checkTimeout(17 * SEC));
        assertEquals(State.ROLLBACK_REQUESTED, c4.snapshot().state());
        assertEquals(TimeoutOutcome.NONE, c4.checkTimeout(26 * SEC));
        assertEquals(TimeoutOutcome.ROLLBACK_TIMED_OUT, c4.checkTimeout(27 * SEC));
        assertEquals(State.ROLLBACK_UNCONFIRMED, c4.snapshot().state());

        // 5. ROLLBACK_VERIFYING timeout (10s) -> FAILED
        EncodingSwitchCoordinator c5 = new EncodingSwitchCoordinator();
        var p5 = c5.requestSwitch(EncodingMode.COMPATIBLE, EncodingMode.ZRLE_PREFERRED,
                COMPAT, ZRLE, false, true, 5L, 10 * SEC);
        assertNotNull(c5.takeReadyForBoundaryFlush(10 * SEC));
        assertTrue(c5.beginSending(p5.switchGeneration(), 10 * SEC));
        assertTrue(c5.markFlushed(p5.switchGeneration(), 10 * SEC));
        assertEquals(TimeoutOutcome.ROLLBACK_VERIFY_TIMEOUT, c5.checkTimeout(21 * SEC));
        assertNotNull(c5.takeRollbackForBoundaryFlush(22 * SEC));
        assertTrue(c5.beginRollbackSend(p5.switchGeneration(), 22 * SEC));
        assertTrue(c5.markRollbackFlushed(p5.switchGeneration(), 22 * SEC));
        assertEquals(State.ROLLBACK_VERIFYING, c5.snapshot().state());
        assertEquals(TimeoutOutcome.NONE, c5.checkTimeout(31 * SEC));
        assertEquals(TimeoutOutcome.ROLLBACK_TIMED_OUT, c5.checkTimeout(32 * SEC));
        assertEquals(State.ROLLBACK_UNCONFIRMED, c5.snapshot().state());

        // 6. Hard 60s overall transaction ceiling overrides everything
        EncodingSwitchCoordinator c6 = new EncodingSwitchCoordinator();
        var p6 = c6.requestSwitch(EncodingMode.COMPATIBLE, EncodingMode.ZRLE_PREFERRED,
                COMPAT, ZRLE, false, true, 6L, 10 * SEC);
        assertNotNull(c6.takeReadyForBoundaryFlush(24 * SEC));
        assertTrue(c6.beginSending(p6.switchGeneration(), 28 * SEC));
        assertTrue(c6.markFlushed(p6.switchGeneration(), 42 * SEC));
        assertTrue(c6.onDecodedRectangle(EncodingId.ZRLE, true));
        assertTrue(c6.onTargetFramePublished(1L, 10L, 50 * SEC));
        assertEquals(TimeoutOutcome.ROLLBACK_APPLY_TIMEOUT, c6.checkTimeout(56 * SEC));
        assertNotNull(c6.takeRollbackForBoundaryFlush(65 * SEC));
        assertTrue(c6.beginRollbackSend(p6.switchGeneration(), 65 * SEC));
        assertTrue(c6.markRollbackFlushed(p6.switchGeneration(), 65 * SEC));
        // At 70s (= 10s start + 60s ceiling), even though ROLLBACK_VERIFYING only elapsed 5s -> HARD CEILING!
        assertEquals(TimeoutOutcome.ROLLBACK_TIMED_OUT, c6.checkTimeout(70 * SEC));
        assertEquals(State.ROLLBACK_UNCONFIRMED, c6.snapshot().state());
        assertEquals(EncodingSwitchEvent.Reason.TOTAL_CEILING_TIMEOUT, c6.snapshot().reasonCode());
    }

    @Test public void rt07_outboundEnqueueFailureImmediatelyTerminatesSwitchAndEmitsFailedEvent() {
        EncodingSwitchCoordinator coord = new EncodingSwitchCoordinator();
        var plan = coord.requestSwitch(EncodingMode.COMPATIBLE, EncodingMode.ZRLE_PREFERRED,
                COMPAT, ZRLE, false, true, 77L, 10 * SEC);
        assertNotNull(coord.takeReadyForBoundaryFlush(10 * SEC));
        assertNotNull(coord.onEnqueueFailed(plan.switchGeneration(), 10 * SEC));
        assertEquals(State.FAILED, coord.snapshot().state());
        assertFalse(coord.isInFlight());
        EncodingSwitchEvent ev = coord.toEvent();
        assertEquals(EncodingSwitchEvent.Phase.FAILED, ev.phase());
        assertEquals(EncodingSwitchEvent.Reason.SEND_REJECTED, ev.reason());
        assertFalse(ev.effective());
        assertTrue(ev.isTerminal());
    }

    @Test public void rt37_rejectedRollbackPreservesLastFlushedEncodingsAndFreezesSwitches() {
        EncodingSwitchCoordinator coord = new EncodingSwitchCoordinator();
        var caps = new EncodingCapabilities(EncodingMode.COMPATIBLE, EncodingMode.COMPATIBLE,
                false, "RGB565", Set.of(0, 1, 6, 16), COMPAT, Set.of(), Set.of(0, 1, 6), Set.of(), 0, null);
        coord.initialize(caps);
        assertNull(coord.requestAutomaticSwitch(EncodingMode.ZRLE_PREFERRED, ZRLE, 1L, 10 * SEC));
        coord.initialize(caps.withVerificationLevel(EncodingId.ZRLE, EncodingCapabilities.VerificationLevel.DEVICE_VERIFIED));
        var plan = coord.requestAutomaticSwitch(EncodingMode.ZRLE_PREFERRED,
                List.of(16, 1002, 6, 1, 0, -223, -308), 2L, 10 * SEC);
        assertEquals(ZRLE, plan.targetAdvertised());
        assertNotNull(coord.takeReadyForBoundaryFlush(10 * SEC));
        assertTrue(coord.beginSending(plan.switchGeneration(), 10 * SEC));
        assertNull(coord.cancelOwned(1L, EncodingSwitchEvent.Reason.CANCELLED_USER, 10 * SEC));
        assertTrue(coord.markFlushed(plan.switchGeneration(), 10 * SEC));
        assertNotNull(coord.cancelOwned(2L, EncodingSwitchEvent.Reason.CANCELLED_USER, 11 * SEC));
        assertNotNull(coord.takeRollbackForBoundaryFlush(11 * SEC));
        assertNotNull(coord.onEnqueueFailed(plan.switchGeneration(), 11 * SEC));
        assertEquals(ZRLE, coord.capabilities().advertised());
        assertEquals(State.ROLLBACK_FAILED, coord.snapshot().state());
        assertEquals(EncodingSwitchEvent.Reason.ROLLBACK_REJECTED, coord.toEvent().reason());
        assertFalse(coord.capabilities().policyConfirmed());
        assertTrue(coord.capabilities().isAllowedEncoding(EncodingId.ZRLE));
        assertNull(coord.requestAutomaticSwitch(EncodingMode.ZRLE_PREFERRED, ZRLE, 3L, 12 * SEC));
    }

    @Test public void renewedMessageBoundaryPreservesTheOriginalRollbackDeadline() {
        var coord = new EncodingSwitchCoordinator();
        var plan = coord.requestSwitch(EncodingMode.COMPATIBLE, EncodingMode.ZRLE_PREFERRED,
                COMPAT, ZRLE, false, true, 99L, 10 * SEC);
        long generation = plan.switchGeneration();
        assertNotNull(coord.takeReadyForBoundaryFlush(10 * SEC));
        coord.deferQueued(generation + 1, false, 11 * SEC);
        assertEquals(State.QUEUED, coord.snapshot().state());
        coord.deferQueued(generation, false, 11 * SEC);
        assertEquals(State.WAITING_SAFE_BOUNDARY, coord.snapshot().state());
        assertNotNull(coord.takeReadyForBoundaryFlush(11 * SEC));
        assertTrue(coord.beginSending(generation, 11 * SEC));
        assertTrue(coord.markFlushed(generation, 12 * SEC));
        assertNotNull(coord.cancelOwned(99L, EncodingSwitchEvent.Reason.CANCELLED_USER, 13 * SEC));
        assertNotNull(coord.takeRollbackForBoundaryFlush(14 * SEC));
        coord.deferQueued(generation, true, 20 * SEC);
        assertEquals(State.ROLLBACK_REQUESTED, coord.snapshot().state());
        assertNotNull(coord.takeRollbackForBoundaryFlush(21 * SEC));
        assertTrue(coord.beginRollbackSend(generation, 21 * SEC));
        assertEquals(TimeoutOutcome.NONE, coord.checkTimeout(22 * SEC));
        assertEquals(TimeoutOutcome.SEND_UNKNOWN, coord.checkTimeout(23 * SEC));
        assertEquals(State.SEND_OUTCOME_UNKNOWN, coord.snapshot().state());
        assertFalse(coord.markRollbackFlushed(generation, 24 * SEC));
    }

    @Test public void rt08_cancelledQueuedTaskRefusesBeginSendingSoWriterNeverWritesStaleSetEncodings() {
        EncodingSwitchCoordinator coord = new EncodingSwitchCoordinator();
        var plan = coord.requestSwitch(EncodingMode.COMPATIBLE, EncodingMode.ZRLE_PREFERRED,
                COMPAT, ZRLE, false, true, 88L, 10 * SEC);
        assertNotNull(coord.takeReadyForBoundaryFlush(10 * SEC));
        assertEquals(State.QUEUED, coord.snapshot().state());

        // Preempted / cancelled BEFORE Writer pops the queued task!
        var cancelled = coord.cancelDetailed("PREEMPTED_BY_RECOVERY",
                EncodingSwitchEvent.Reason.CANCELLED_PREEMPT);
        assertNotNull(cancelled);
        assertFalse("Wire was never written -> no rollback SetEncodings needed", cancelled.wireWasSent());
        assertEquals(State.CANCELLED, coord.snapshot().state());

        // Writer pops the stale queued task -> beginSending MUST return false and skip wire write!
        assertFalse("RT-08: Stale queued Writer task must NOT begin sending",
                coord.beginSending(plan.switchGeneration(), 11 * SEC));
        assertFalse(coord.markFlushed(plan.switchGeneration(), 11 * SEC));
    }

    @Test public void rt09AndRt10_applyConfirmationStrictlyRequiresExactTargetFrameGenerationAndSequence() {
        EncodingSwitchCoordinator coord = new EncodingSwitchCoordinator();
        var plan = coord.requestSwitch(EncodingMode.COMPATIBLE, EncodingMode.ZRLE_PREFERRED,
                COMPAT, ZRLE, false, true, 99L, 10 * SEC);
        assertNotNull(coord.takeReadyForBoundaryFlush(10 * SEC));
        assertTrue(coord.beginSending(plan.switchGeneration(), 10 * SEC));
        assertTrue(coord.markFlushed(plan.switchGeneration(), 10 * SEC));

        // Target ZRLE pixels decoded and published as frame (gen=2, seq=10)
        assertTrue(coord.onDecodedRectangle(EncodingId.ZRLE, true));
        assertTrue(coord.onTargetFramePublished(2L, 10L, 11 * SEC));
        assertEquals(State.WAITING_FRAME_APPLY, coord.snapshot().state());

        // RT-09: Older frame seq=9 (gen=2) applied on UI MUST NOT confirm!
        assertFalse("Older frame seq=9 must NOT confirm target seq=10", coord.onFrameApplied(2L, 9L));
        assertEquals(State.WAITING_FRAME_APPLY, coord.snapshot().state());

        // Wrong generation gen=1 seq=15 MUST NOT confirm!
        assertFalse("Stale generation gen=1 must NOT confirm gen=2", coord.onFrameApplied(1L, 15L));
        assertEquals(State.WAITING_FRAME_APPLY, coord.snapshot().state());

        // RT-10: Exact target (gen=2, seq=10) confirms EFFECTIVE!
        assertTrue(coord.onFrameApplied(2L, 10L));
        assertEquals(State.EFFECTIVE, coord.snapshot().state());
        assertTrue(coord.toEvent().effective());
    }
    @Test public void automaticAdmissionRequiresConfirmedDeviceAndAdvertisesOnlyVerifiedPixels() {
        var coordinator = new EncodingSwitchCoordinator((EncodingSwitchCoordinator.Config) null);
        var reason = EncodingCapabilities.VerificationLevel.DEVICE_VERIFIED;
        var requested = List.of(EncodingId.ARD_THOUSANDS, EncodingId.ZLIB, -223);
        assertNull(coordinator.requestAutomaticSwitch(EncodingMode.ARD_THOUSANDS_PREFERRED, requested, 19, SEC));
        assertEquals(0, coordinator.toEvent().switchToken());
        var base = new EncodingCapabilities(EncodingMode.AUTO, EncodingMode.COMPATIBLE, true, "RGB565",
                Set.of(EncodingId.ZLIB, EncodingId.ARD_THOUSANDS), List.of(EncodingId.ZLIB), Set.of(),
                Set.of(EncodingId.ZLIB), Set.of(), 0, null).withVerificationLevel(EncodingId.ARD_THOUSANDS, reason);
        coordinator.initialize(base.withUnconfirmedPolicy(List.of(EncodingId.ZLIB)));
        assertNull(coordinator.requestAutomaticSwitch(EncodingMode.ARD_THOUSANDS_PREFERRED, requested, 19, SEC));
        coordinator.initialize(base);
        assertNull(coordinator.requestAutomaticSwitch(null, requested, 19, SEC));
        var plan = coordinator.requestAutomaticSwitch(EncodingMode.ARD_THOUSANDS_PREFERRED,
                List.of(EncodingId.ARD_THOUSANDS, EncodingId.ZRLE, EncodingId.ZLIB, -223), 19, SEC);
        assertNotNull(plan);
        assertEquals(requested, plan.targetAdvertised());
        assertEquals(EncodingId.ARD_THOUSANDS, plan.targetPrimaryEncodingId());
        var standard = new EncodingSwitchCoordinator();
        standard.initialize(new EncodingCapabilities(EncodingMode.AUTO, EncodingMode.COMPATIBLE, false, "RGB565",
                Set.of(EncodingId.ZLIB), List.of(EncodingId.ZLIB), Set.of(), Set.of(EncodingId.ZLIB), Set.of(), 0, null));
        assertNull(standard.requestAutomaticSwitch(EncodingMode.ARD_THOUSANDS_PREFERRED, requested, 19, SEC));
    }

    @Test public void invalidIntentListsDoNotCreateAnOwnedSwitchOrAcceptStaleWriter() {
        var coordinator = new EncodingSwitchCoordinator();
        assertNull(coordinator.requestSwitch(null, EncodingMode.ZRLE_PREFERRED, COMPAT, ZRLE, false, true, 1));
        assertNull(coordinator.requestSwitch(EncodingMode.COMPATIBLE, null, COMPAT, ZRLE, false, true, 1));
        assertNull(coordinator.requestSwitch(EncodingMode.COMPATIBLE, EncodingMode.COMPATIBLE,
                COMPAT, COMPAT, false, true, 1));
        assertNull(coordinator.requestSwitch(EncodingMode.COMPATIBLE, EncodingMode.ZRLE_PREFERRED,
                null, ZRLE, false, true, 1));
        assertNull(coordinator.requestSwitch(EncodingMode.COMPATIBLE, EncodingMode.ZRLE_PREFERRED,
                COMPAT, null, false, true, 1));
        assertNull(coordinator.requestSwitch(EncodingMode.COMPATIBLE, EncodingMode.ZRLE_PREFERRED,
                COMPAT, COMPAT, false, true, 1));

        var plan = coordinator.requestSwitch(EncodingMode.COMPATIBLE, EncodingMode.ZRLE_PREFERRED,
                COMPAT, ZRLE, false, true, 2, SEC);
        assertTrue(coordinator.isWaitingSafeBoundary());
        assertNull(coordinator.onEnqueueFailed(plan.switchGeneration() + 1, SEC));
        assertNull(coordinator.onEnqueueFailed(plan.switchGeneration(), SEC));
        assertNull(coordinator.cancelOwned(3, EncodingSwitchEvent.Reason.CANCELLED_USER, SEC));
        assertNotNull(coordinator.takeReadyForBoundaryFlush(SEC));
        assertFalse(coordinator.beginSending(plan.switchGeneration() + 1, SEC));
        coordinator.deferQueued(plan.switchGeneration(), false, 2 * SEC);
        assertTrue(coordinator.isWaitingSafeBoundary());
        assertNotNull(coordinator.takeReadyForBoundaryFlush(2 * SEC));
        coordinator.transportClosed(2 * SEC);
        assertEquals(State.CANCELLED, coordinator.snapshot().state());
        assertFalse(coordinator.markFlushed(plan.switchGeneration(), 2 * SEC));
        assertNull(coordinator.cancel("already terminal"));
    }

    @Test public void rollbackWriterReceiptsStayOwnedAndStopOnTransportTermination() {
        var coordinator = new EncodingSwitchCoordinator();
        var plan = coordinator.requestSwitch(EncodingMode.COMPATIBLE, EncodingMode.ZRLE_PREFERRED,
                COMPAT, ZRLE, false, true, 4, SEC);
        long generation = plan.switchGeneration();
        assertFalse(coordinator.beginRollbackSend(generation, SEC));
        coordinator.takeReadyForBoundaryFlush(SEC);
        assertTrue(coordinator.beginSending(generation, SEC));
        assertFalse(coordinator.markFlushed(generation + 1, SEC));
        assertFalse(coordinator.onTargetFramePublished(generation + 1, 1, 2, SEC));
        assertFalse(coordinator.onTargetFramePublished(generation, 1, 2, SEC));
        assertTrue(coordinator.markFlushed(generation, SEC));
        assertNotNull(coordinator.cancelDetailed("manual refresh", null));
        assertNull(coordinator.cancelDetailed("already rolling back", null));
        assertNotNull(coordinator.takeRollbackForBoundaryFlush(2 * SEC));
        assertFalse(coordinator.beginRollbackSend(generation + 1, 2 * SEC));
        assertTrue(coordinator.beginRollbackSend(generation, 2 * SEC));
        assertFalse(coordinator.markRollbackFlushed(generation + 1, 2 * SEC));
        assertNull(coordinator.onSendFailed(generation + 1, 2 * SEC));
        coordinator.transportClosed(2 * SEC);
        assertEquals(State.SEND_OUTCOME_UNKNOWN, coordinator.snapshot().state());
        assertFalse(coordinator.markRollbackFlushed(generation, 3 * SEC));
        assertEquals(TimeoutOutcome.NONE, coordinator.checkTimeout(20 * SEC));
    }

    @Test public void totalDeadlineCanBeReachedWhileActualWriterIsStillSending() {
        var config = new EncodingSwitchCoordinator.Config(30 * SEC, 30 * SEC, 30 * SEC, 30 * SEC,
                30 * SEC, 30 * SEC, 30 * SEC, 5 * SEC);
        var coordinator = new EncodingSwitchCoordinator(config);
        var plan = coordinator.requestSwitch(EncodingMode.COMPATIBLE, EncodingMode.ZRLE_PREFERRED,
                COMPAT, ZRLE, false, true, 4, SEC);
        coordinator.takeReadyForBoundaryFlush(3 * SEC);
        assertTrue(coordinator.beginSending(plan.switchGeneration(), 4 * SEC));
        assertEquals(TimeoutOutcome.SEND_UNKNOWN, coordinator.checkTimeout(6 * SEC));
        assertEquals(EncodingSwitchEvent.Reason.TOTAL_CEILING_TIMEOUT, coordinator.snapshot().reasonCode());
    }
}
