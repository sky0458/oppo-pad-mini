package io.github.externalvnc.repo.manager.rfb;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import io.github.externalvnc.common.TrafficControlMode.ApplePushCapability;
import io.github.externalvnc.common.TrafficControlMode.ApplePushStatus;
import io.github.externalvnc.common.TrafficControlMode.PushMode;
import io.github.externalvnc.repo.manager.rfb.ApplePushController.VerifyOutcome;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.concurrent.TimeUnit;
import org.junit.Test;

/**
 * Unit tests for ApplePushController (FR-05, FR-06, UT-21, UT-22).
 */
public class ApplePushControllerTest {
    private static final long SEC = TimeUnit.SECONDS.toNanos(1);

    private static byte[] serialize(ApplePushController ctrl, int w, int h) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ctrl.writeSubscription(new DataOutputStream(out), w, h);
        return out.toByteArray();
    }

    @Test public void ut21_defaultPushMatchesExactWireBytesAndRefusesUnauthorizedExperimentalModes()
            throws IOException {
        ApplePushController ctrl = new ApplePushController(true);
        assertEquals(PushMode.DEFAULT_PUSH, ctrl.mode());
        assertTrue(ctrl.shouldUseServerPush());

        // Default wire bytes must remain identical to v0.14.1:
        // [0x09, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, wHi, wLo, hHi, hLo]
        byte[] expected = new byte[]{
                0x09, 0x00,
                0x00, 0x01,
                0x00, 0x00, 0x00, 0x00,
                0x00, 0x00, 0x00, 0x00,
                0x07, (byte) 0x80, 0x04, 0x38
        };
        assertArrayEquals(expected, serialize(ctrl, 1920, 1080));

        // Experimental modes MUST be rejected when experimentalAuthorized == false
        assertFalse(ctrl.requestThrottledPush(200, false, 500_000L, 30.0, 10 * SEC));
        assertFalse(ctrl.requestRequestPaced(false, 500_000L, 30.0, 10 * SEC));
        assertFalse(ctrl.requestRegionRestriction(0, 0, 960, 1080, 1920, 1080, false, 500_000L, 30.0, 10 * SEC));
        assertEquals(PushMode.DEFAULT_PUSH, ctrl.mode());
        assertFalse(ctrl.status(1920, 1080).isEffectiveAppleControl());
    }

    private static byte[] serializePendingAndMarkSent(ApplePushController ctrl, int w, int h, long nowNs)
            throws IOException {
        long token = ctrl.activeTransitionToken();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        assertTrue("Expected writeForToken to emit pending packet",
                ctrl.writeForToken(token, new DataOutputStream(out), w, h));
        assertTrue("Expected markSent to advance phase after wire flush", ctrl.markSent(token, nowNs));
        return out.toByteArray();
    }

    @Test public void ut21b_experimentalIntervalThrottleVerifiesRealRxDropAndRollsBackWhenIgnored()
            throws IOException {
        ApplePushController ctrl = new ApplePushController(true);
        assertTrue(ctrl.requestThrottledPush(250, true, 1_000_000L, 30.0, 10 * SEC));
        // Before wire flush: mode remains DEFAULT_PUSH and phase is WAITING_SEND!
        assertEquals(PushMode.DEFAULT_PUSH, ctrl.mode());
        assertEquals(io.github.externalvnc.common.TrafficControlMode.VerificationPhase.WAITING_SEND, ctrl.phase());
        assertTrue(ctrl.isVerifying());

        byte[] bytes = serializePendingAndMarkSent(ctrl, 1920, 1080, 10 * SEC);
        assertEquals(PushMode.THROTTLED_PUSH, ctrl.mode());
        assertEquals(16, bytes.length);
        assertEquals(0x09, bytes[0]);
        assertEquals(1, ((bytes[2] & 0xff) << 8) | (bytes[3] & 0xff)); // enabled=1
        int interval = ((bytes[4] & 0xff) << 24) | ((bytes[5] & 0xff) << 16)
                | ((bytes[6] & 0xff) << 8) | (bytes[7] & 0xff);
        assertEquals(250, interval);

        // Before min verify window -> PENDING
        assertEquals(VerifyOutcome.PENDING,
                ctrl.evaluateVerification(950_000L, 29.0, 20, true, false, 12 * SEC));
        // After verify timeout with active workload and NO real RX reduction -> ROLLED_BACK (ROLLING_BACK until flushed)
        assertEquals(VerifyOutcome.ROLLED_BACK,
                ctrl.evaluateVerification(950_000L, 29.0, 20, true, false, 21 * SEC));
        assertEquals(io.github.externalvnc.common.TrafficControlMode.VerificationPhase.ROLLING_BACK, ctrl.phase());
        // Flush rollback packet on wire -> completes restoration to DEFAULT_PUSH & UNSUPPORTED
        serializePendingAndMarkSent(ctrl, 1920, 1080, 21 * SEC);
        assertEquals(PushMode.DEFAULT_PUSH, ctrl.mode());
        assertTrue(ctrl.isCapabilityRejected(ApplePushCapability.INTERVAL_CONTROL_VERIFIED));
        assertTrue(ctrl.status(1920, 1080).rolledBack());
        // Subsequent attempt for rejected capability is refused in same transport epoch
        assertFalse(ctrl.requestThrottledPush(250, true, 1_000_000L, 30.0, 25 * SEC));

        // Fresh transport where server genuinely reduces RX by >= 20% under comparable active workload -> EFFECTIVE
        ApplePushController effectiveCtrl = new ApplePushController(true);
        assertTrue(effectiveCtrl.requestThrottledPush(200, true, 1_000_000L, 30.0, 10 * SEC));
        serializePendingAndMarkSent(effectiveCtrl, 1920, 1080, 10 * SEC);
        assertEquals(VerifyOutcome.EFFECTIVE,
                effectiveCtrl.evaluateVerification(500_000L, 12.0, 12, true, false, 15 * SEC));
        ApplePushStatus status = effectiveCtrl.status(1920, 1080);
        assertTrue(status.isEffectiveAppleControl());
        assertTrue(status.capabilities().contains(ApplePushCapability.INTERVAL_CONTROL_VERIFIED));
        assertEquals(io.github.externalvnc.common.TrafficControlMode.CapabilityVerificationLevel.SESSION_OBSERVED,
                effectiveCtrl.verificationLevel(ApplePushCapability.INTERVAL_CONTROL_VERIFIED));
    }

    @Test public void ut22_requestPacedDisablesServerPushOnlyAfterWireFlushAndRollsBackOnPixelStall() throws IOException {
        ApplePushController ctrl = new ApplePushController(true);
        assertTrue(ctrl.requestRequestPaced(true, 1_000_000L, 30.0, 10 * SEC));
        assertTrue("Before wire flush, shouldUseServerPush must stay true", ctrl.shouldUseServerPush());

        byte[] bytes = serializePendingAndMarkSent(ctrl, 1920, 1080, 10 * SEC);
        assertEquals(PushMode.REQUEST_PACED, ctrl.mode());
        assertFalse("After wire flush, REQUEST_PACED yields incremental control to FramebufferRequestCoordinator",
                ctrl.shouldUseServerPush());
        assertEquals(0, ((bytes[2] & 0xff) << 8) | (bytes[3] & 0xff)); // enabled=0

        // If server stops sending pixels -> stages rollback on timeout
        assertEquals(VerifyOutcome.ROLLED_BACK,
                ctrl.evaluateVerification(0L, 0.0, 0, false, false, 21 * SEC));
        assertEquals(io.github.externalvnc.common.TrafficControlMode.VerificationPhase.ROLLING_BACK, ctrl.phase());
        // Rollback wire flush restores enabled=1, interval=0 and server push!
        byte[] rollbackBytes = serializePendingAndMarkSent(ctrl, 1920, 1080, 21 * SEC);
        assertEquals(1, ((rollbackBytes[2] & 0xff) << 8) | (rollbackBytes[3] & 0xff));
        assertEquals(PushMode.DEFAULT_PUSH, ctrl.mode());
        assertTrue(ctrl.shouldUseServerPush());
    }

    @Test public void ut22b_regionSubscriptionRollsBackImmediatelyOnOutOfBoundsRectAndClearsOnResize()
            throws IOException {
        ApplePushController ctrl = new ApplePushController(true);
        assertTrue(ctrl.requestRegionRestriction(100, 50, 800, 600, 1920, 1080, true, 800_000L, 20.0, 10 * SEC));
        serializePendingAndMarkSent(ctrl, 1920, 1080, 10 * SEC);
        assertTrue(ctrl.isRegionRestricted());
        assertFalse(ctrl.isOutsideRestrictedRegion(100, 50, 400, 300));
        assertTrue(ctrl.isOutsideRestrictedRegion(0, 0, 1920, 1080));

        // Out-of-region rect immediately stages rollback even before minVerifyNs
        assertEquals(VerifyOutcome.ROLLED_BACK,
                ctrl.evaluateVerification(400_000L, 10.0, 10, true, true, 11 * SEC));
        serializePendingAndMarkSent(ctrl, 1920, 1080, 11 * SEC);
        assertFalse(ctrl.isRegionRestricted());
        assertTrue(ctrl.isCapabilityRejected(ApplePushCapability.REGION_CONTROL_VERIFIED));

        // Resize clears active region cleanly without marking interval rejected
        ApplePushController resizeCtrl = new ApplePushController(true);
        assertTrue(resizeCtrl.requestRegionRestriction(0, 0, 800, 600, 1920, 1080, true, 800_000L, 20.0, 10 * SEC));
        serializePendingAndMarkSent(resizeCtrl, 1920, 1080, 10 * SEC);
        assertTrue(resizeCtrl.onFramebufferResized(2560, 1440));
        assertFalse(resizeCtrl.isRegionRestricted());
    }

    @Test public void rt17_enqueueFailureRevertsPendingWithoutMutatingSentModeOrServerPush() throws IOException {
        ApplePushController ctrl = new ApplePushController(true);
        assertTrue(ctrl.requestRequestPaced(true, 1_000_000L, 30.0, 10 * SEC));
        long token = ctrl.activeTransitionToken();
        assertEquals(PushMode.DEFAULT_PUSH, ctrl.mode());
        assertEquals(PushMode.DEFAULT_PUSH, ctrl.effectiveMode());
        assertTrue(ctrl.shouldUseServerPush());

        // Simulate enqueueOutbound failure before Writer executes
        ctrl.onEnqueueFailed(token, "outbound_rejected");
        assertEquals(PushMode.DEFAULT_PUSH, ctrl.mode());
        assertEquals(PushMode.DEFAULT_PUSH, ctrl.effectiveMode());
        assertTrue("RT-17: Server push must remain untouched on enqueue failure", ctrl.shouldUseServerPush());
        assertFalse(ctrl.isVerifying());
        assertEquals(io.github.externalvnc.common.TrafficControlMode.VerificationPhase.FAILED, ctrl.phase());

        // Stale Writer attempting to write old token MUST be rejected!
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        assertFalse(ctrl.writeForToken(token, new DataOutputStream(out), 1920, 1080));
        assertEquals(0, out.size());
    }

    @Test public void rt18_idleDesktopDropReturnsInconclusiveInsteadOfFalseEffective() throws IOException {
        ApplePushController ctrl = new ApplePushController(true);
        assertTrue(ctrl.requestThrottledPush(250, true, 1_000_000L, 30.0, 10 * SEC));
        serializePendingAndMarkSent(ctrl, 1920, 1080, 10 * SEC);

        // User stops interacting (idle desktop: 0.2 FPS, 1 frame, 5 KB/s)
        // Before timeout -> PENDING (waits for active workload); at timeout -> INCONCLUSIVE (NOT EFFECTIVE!)
        assertEquals(VerifyOutcome.PENDING,
                ctrl.evaluateVerification(5_000L, 0.2, 1, true, false, 15 * SEC));
        assertEquals(VerifyOutcome.INCONCLUSIVE,
                ctrl.evaluateVerification(5_000L, 0.2, 1, true, false, 21 * SEC));
        assertFalse("RT-18: Idle drop must NOT verify throttling",
                ctrl.status(1920, 1080).isEffectiveAppleControl());
        assertFalse("RT-18: INCONCLUSIVE must NOT permanently reject server capability",
                ctrl.isCapabilityRejected(ApplePushCapability.INTERVAL_CONTROL_VERIFIED));
        // Complete rollback wire send -> ends cleanly in INCONCLUSIVE
        serializePendingAndMarkSent(ctrl, 1920, 1080, 21 * SEC);
        assertEquals(io.github.externalvnc.common.TrafficControlMode.VerificationPhase.INCONCLUSIVE, ctrl.phase());
        assertEquals(PushMode.DEFAULT_PUSH, ctrl.effectiveMode());
    }

    @Test public void rt19_rollbackRemainsRollingBackUntilWireFlushConfirms() throws IOException {
        ApplePushController ctrl = new ApplePushController(true);
        assertTrue(ctrl.requestThrottledPush(250, true, 1_000_000L, 30.0, 10 * SEC));
        serializePendingAndMarkSent(ctrl, 1920, 1080, 10 * SEC);
        assertEquals(VerifyOutcome.EFFECTIVE,
                ctrl.evaluateVerification(400_000L, 10.0, 10, true, false, 15 * SEC));
        assertEquals(PushMode.THROTTLED_PUSH, ctrl.effectiveMode());

        // Request rollback -> stays ROLLING_BACK until Writer flushes default 0x09!
        assertTrue(ctrl.rollbackToDefault("user_disabled", 20 * SEC));
        assertEquals(io.github.externalvnc.common.TrafficControlMode.VerificationPhase.ROLLING_BACK, ctrl.phase());
        assertTrue(ctrl.isVerifying());
        assertEquals("sentMode remains THROTTLED_PUSH until rollback packet flushes",
                PushMode.THROTTLED_PUSH, ctrl.mode());

        // Flush rollback packet -> verifies 16-byte default 0x09 (enabled=1, interval=0) and completes!
        byte[] rollback = serializePendingAndMarkSent(ctrl, 1920, 1080, 21 * SEC);
        assertEquals(1, ((rollback[2] & 0xff) << 8) | (rollback[3] & 0xff));
        assertEquals(0, ((rollback[4] & 0xff) << 24) | ((rollback[5] & 0xff) << 16)
                | ((rollback[6] & 0xff) << 8) | (rollback[7] & 0xff));
        assertEquals(PushMode.DEFAULT_PUSH, ctrl.mode());
        assertEquals(PushMode.DEFAULT_PUSH, ctrl.effectiveMode());
        assertFalse(ctrl.isVerifying());
    }

    @Test public void regionRestrictionRequestPacedTimeoutResizeClearAndRollbackEnqueueFailure()
            throws IOException {
        ApplePushController ctrl = new ApplePushController(true, 2 * SEC, 6 * SEC);
        assertTrue(ctrl.isAppleServer());
        assertEquals(PushMode.DEFAULT_PUSH, ctrl.desiredMode());
        assertEquals(PushMode.DEFAULT_PUSH, ctrl.pendingMode());
        assertEquals(0, ctrl.intervalMs());

        java.io.DataOutputStream devNull = new java.io.DataOutputStream(new java.io.ByteArrayOutputStream());
        assertFalse(ctrl.writeForToken(999L, devNull, 1920, 1080));

        // 1. REQUEST_PACED verified -> rollback enqueue failure marks FAILED cleanly
        assertTrue(ctrl.requestRequestPaced(true, 1_000_000L, 30.0, 10 * SEC));
        serializePendingAndMarkSent(ctrl, 1920, 1080, 10 * SEC);
        assertEquals(VerifyOutcome.EFFECTIVE,
                ctrl.evaluateVerification(500_000L, 10.0, 6, true, false, 13 * SEC));
        assertTrue(ctrl.rollbackToDefault("test", 14 * SEC));
        long rbTok = ctrl.activeTransitionToken();
        ctrl.onEnqueueFailed(rbTok, "writer_closed");
        assertEquals(io.github.externalvnc.common.TrafficControlMode.VerificationPhase.FAILED, ctrl.phase());

        // 2. Region restriction verify + resize clears restriction
        ApplePushController ctrl2 = new ApplePushController(true, 2 * SEC, 6 * SEC);
        assertTrue(ctrl2.requestRegionRestriction(100, 100, 400, 300, 1920, 1080, true, 1_000_000L, 30.0, 20 * SEC));
        serializePendingAndMarkSent(ctrl2, 1920, 1080, 20 * SEC);
        assertFalse(ctrl2.isOutsideRestrictedRegion(120, 120, 50, 50));
        assertTrue(ctrl2.isOutsideRestrictedRegion(0, 0, 1920, 1080));
        assertEquals(VerifyOutcome.EFFECTIVE,
                ctrl2.evaluateVerification(400_000L, 10.0, 6, true, false, 23 * SEC));
        assertTrue(ctrl2.onFramebufferResized(2560, 1440));
        assertFalse(ctrl2.isRegionRestricted());

        // 3. Region restriction out-of-bounds triggers rollback -> UNSUPPORTED
        ApplePushController ctrl3 = new ApplePushController(true, 2 * SEC, 6 * SEC);
        assertTrue(ctrl3.requestRegionRestriction(0, 0, 400, 300, 1920, 1080, true, 1_000_000L, 30.0, 30 * SEC));
        serializePendingAndMarkSent(ctrl3, 1920, 1080, 30 * SEC);
        assertEquals(VerifyOutcome.ROLLED_BACK,
                ctrl3.evaluateVerification(900_000L, 28.0, 10, true, true, 33 * SEC));
        assertTrue(ctrl3.isCapabilityRejected(
                io.github.externalvnc.common.TrafficControlMode.ApplePushCapability.REGION_CONTROL_VERIFIED));

        // 4. REQUEST_PACED with zero pixels after timeout rolls back
        ApplePushController ctrl4 = new ApplePushController(true, 2 * SEC, 6 * SEC);
        assertTrue(ctrl4.requestRequestPaced(true, 1_000_000L, 30.0, 40 * SEC));
        serializePendingAndMarkSent(ctrl4, 1920, 1080, 40 * SEC);
        assertEquals(VerifyOutcome.ROLLED_BACK,
                ctrl4.evaluateVerification(0L, 0.0, 0, false, false, 47 * SEC));
    }

    @Test public void claimedPushTimeoutSchedulesOneRestoreAndRejectsTheLateOriginalReceipt() throws IOException {
        var ctrl = new ApplePushController(true, 2 * SEC, 6 * SEC);
        var payload = new java.io.ByteArrayOutputStream();
        var out = new java.io.DataOutputStream(payload);
        assertTrue(ctrl.requestThrottledPush(400, true, 30_000L, 30, 10 * SEC));
        long claimed = ctrl.activeTransitionToken();
        assertTrue(ctrl.writeForToken(claimed, out, 1920, 1080));
        assertEquals(16, payload.size());

        long now = 10 * SEC + ApplePushController.DEFAULT_SEND_TIMEOUT_NS;
        assertEquals(VerifyOutcome.ROLLED_BACK, ctrl.evaluateVerification(0, 0, false, false, now));
        long restore = ctrl.activeTransitionToken();
        assertFalse(ctrl.markSent(claimed, now));
        assertFalse(ctrl.rollbackToDefault("duplicate recovery notification", now + SEC));
        assertEquals(restore, ctrl.activeTransitionToken());
        assertTrue(ctrl.writeForToken(restore, out, 1920, 1080));
        assertTrue(ctrl.markSent(restore, now + SEC));
        assertEquals(32, payload.size());
        assertEquals(PushMode.DEFAULT_PUSH, ctrl.mode());
        assertEquals(io.github.externalvnc.common.TrafficControlMode.VerificationPhase.FAILED, ctrl.phase());
    }
}
