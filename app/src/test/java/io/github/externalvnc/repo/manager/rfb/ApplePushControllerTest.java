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

    @Test public void ut21b_experimentalIntervalThrottleVerifiesRealRxDropAndRollsBackWhenIgnored()
            throws IOException {
        ApplePushController ctrl = new ApplePushController(true);
        assertTrue(ctrl.requestThrottledPush(250, true, 1_000_000L, 30.0, 10 * SEC));
        assertEquals(PushMode.THROTTLED_PUSH, ctrl.mode());
        assertTrue(ctrl.isVerifying());

        byte[] bytes = serialize(ctrl, 1920, 1080);
        assertEquals(16, bytes.length);
        assertEquals(0x09, bytes[0]);
        assertEquals(1, ((bytes[2] & 0xff) << 8) | (bytes[3] & 0xff)); // enabled=1
        int interval = ((bytes[4] & 0xff) << 24) | ((bytes[5] & 0xff) << 16)
                | ((bytes[6] & 0xff) << 8) | (bytes[7] & 0xff);
        assertEquals(250, interval);

        // Before min verify window -> PENDING
        assertEquals(VerifyOutcome.PENDING,
                ctrl.evaluateVerification(950_000L, 29.0, true, false, 12 * SEC));
        // After verify timeout with NO real RX reduction -> ROLLED_BACK and capability rejected
        assertEquals(VerifyOutcome.ROLLED_BACK,
                ctrl.evaluateVerification(950_000L, 29.0, true, false, 21 * SEC));
        assertEquals(PushMode.DEFAULT_PUSH, ctrl.mode());
        assertTrue(ctrl.isCapabilityRejected(ApplePushCapability.INTERVAL_CONTROL_VERIFIED));
        assertTrue(ctrl.status(1920, 1080).rolledBack());
        // Subsequent attempt for rejected capability is refused in same transport epoch
        assertFalse(ctrl.requestThrottledPush(250, true, 1_000_000L, 30.0, 25 * SEC));

        // Fresh transport where server genuinely reduces RX by >= 20% -> EFFECTIVE
        ApplePushController effectiveCtrl = new ApplePushController(true);
        assertTrue(effectiveCtrl.requestThrottledPush(200, true, 1_000_000L, 30.0, 10 * SEC));
        assertEquals(VerifyOutcome.EFFECTIVE,
                effectiveCtrl.evaluateVerification(500_000L, 12.0, true, false, 15 * SEC));
        ApplePushStatus status = effectiveCtrl.status(1920, 1080);
        assertTrue(status.isEffectiveAppleControl());
        assertTrue(status.capabilities().contains(ApplePushCapability.INTERVAL_CONTROL_VERIFIED));
    }

    @Test public void ut22_requestPacedDisablesServerPushAndRollsBackOnPixelStall() throws IOException {
        ApplePushController ctrl = new ApplePushController(true);
        assertTrue(ctrl.requestRequestPaced(true, 1_000_000L, 30.0, 10 * SEC));
        assertEquals(PushMode.REQUEST_PACED, ctrl.mode());
        assertFalse("REQUEST_PACED must yield incremental control to FramebufferRequestCoordinator",
                ctrl.shouldUseServerPush());

        byte[] bytes = serialize(ctrl, 1920, 1080);
        assertEquals(0, ((bytes[2] & 0xff) << 8) | (bytes[3] & 0xff)); // enabled=0

        // If server stops sending pixels -> rolls back cleanly on timeout
        assertEquals(VerifyOutcome.ROLLED_BACK,
                ctrl.evaluateVerification(0L, 0.0, false, false, 21 * SEC));
        assertEquals(PushMode.DEFAULT_PUSH, ctrl.mode());
        assertTrue(ctrl.shouldUseServerPush());
    }

    @Test public void ut22b_regionSubscriptionRollsBackImmediatelyOnOutOfBoundsRectAndClearsOnResize()
            throws IOException {
        ApplePushController ctrl = new ApplePushController(true);
        assertTrue(ctrl.requestRegionRestriction(100, 50, 800, 600, 1920, 1080, true, 800_000L, 20.0, 10 * SEC));
        assertTrue(ctrl.isRegionRestricted());
        assertFalse(ctrl.isOutsideRestrictedRegion(100, 50, 400, 300));
        assertTrue(ctrl.isOutsideRestrictedRegion(0, 0, 1920, 1080));

        // Out-of-region rect immediately rolls back even before minVerifyNs
        assertEquals(VerifyOutcome.ROLLED_BACK,
                ctrl.evaluateVerification(400_000L, 10.0, true, true, 11 * SEC));
        assertFalse(ctrl.isRegionRestricted());
        assertTrue(ctrl.isCapabilityRejected(ApplePushCapability.REGION_CONTROL_VERIFIED));

        // Resize clears active region cleanly without marking interval rejected
        ApplePushController resizeCtrl = new ApplePushController(true);
        assertTrue(resizeCtrl.requestRegionRestriction(0, 0, 800, 600, 1920, 1080, true, 800_000L, 20.0, 10 * SEC));
        assertTrue(resizeCtrl.onFramebufferResized(2560, 1440));
        assertFalse(resizeCtrl.isRegionRestricted());
    }
}
