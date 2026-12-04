package io.github.externalvnc.repo.manager.rfb;

import static io.github.externalvnc.common.TrafficControlMode.ApplePushCapability.DEFAULT_PUSH_ONLY;
import static io.github.externalvnc.common.TrafficControlMode.ApplePushCapability.INTERVAL_CONTROL_VERIFIED;
import static io.github.externalvnc.common.TrafficControlMode.ApplePushCapability.REGION_CONTROL_VERIFIED;
import static io.github.externalvnc.common.TrafficControlMode.CapabilityVerificationLevel.DEVICE_VERIFIED;
import static io.github.externalvnc.common.TrafficControlMode.CapabilityVerificationLevel.IMPLEMENTED;
import static io.github.externalvnc.common.TrafficControlMode.CapabilityVerificationLevel.SESSION_OBSERVED;
import static io.github.externalvnc.common.TrafficControlMode.CapabilityVerificationLevel.UNKNOWN;
import static io.github.externalvnc.common.TrafficControlMode.CapabilityVerificationLevel.UNSUPPORTED;
import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import io.github.externalvnc.common.TrafficControlMode.PushMode;
import io.github.externalvnc.common.TrafficControlMode.VerificationPhase;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.Test;

public class ApplePushControllerTest {
    private static final long SEC = TimeUnit.SECONDS.toNanos(1);
    private static final int W = 1920, H = 1080;
    private static final byte[] DEFAULT_PACKET = {9, 0, 0, 1, 0, 0, 0, 0, 0, 0, 0, 0, 7, (byte) 128, 4, 56};

    @Test public void stableDefaultBytesAreOnlyWrittenForApple() throws IOException {
        var data = new ByteArrayOutputStream();
        var out = new DataOutputStream(data);
        var rfb = new ApplePushController(false);
        assertFalse(rfb.writeDefaultSubscription(out, W, H));
        assertEquals(0, rfb.requestRequestPaced(1_000_000, 30, 0));
        assertEquals(0, data.size());
        assertEquals(PushMode.STANDARD_RFB, rfb.status(W, H).mode());
        assertEquals(UNKNOWN, rfb.verificationLevel(DEFAULT_PUSH_ONLY));

        var apple = new ApplePushController(true);
        assertTrue(apple.writeDefaultSubscription(out, W, H));
        assertArrayEquals(DEFAULT_PACKET, data.toByteArray());
        assertEquals(DEVICE_VERIFIED, apple.verificationLevel(DEFAULT_PUSH_ONLY));
        assertEquals(PushMode.DEFAULT_PUSH, apple.status(W, H).effectiveMode());
        assertFalse(apple.onFramebufferResized(SEC).changed());
    }

    @Test public void queueRejectionCancellationAndDeadlineDoNotChangeSentMode() {
        var apple = new ApplePushController(true);
        long rejected = throttle(apple, 0);
        assertTrue(apple.enqueueFailed(rejected, SEC).changed());
        assertPhase(apple, VerificationPhase.FAILED);
        assertEquals(PushMode.DEFAULT_PUSH, apple.status(W, H).effectiveMode());
        assertNull(apple.claim(rejected, SEC));

        long cancelled = throttle(apple, SEC);
        assertFalse(apple.enqueueFailed(rejected, SEC).changed());
        assertTrue(apple.cancel("recovery", SEC).changed());
        assertPhase(apple, VerificationPhase.CANCELLED);
        assertNull(apple.claim(cancelled, SEC));
        assertFalse(apple.flushed(cancelled, SEC).changed());
        assertEquals(PushMode.DEFAULT_PUSH, apple.status(W, H).mode());

        long expired = throttle(apple, SEC);
        assertFalse(apple.checkDeadline(5 * SEC).changed());
        assertNull(apple.claim(expired, 6 * SEC));
        assertTrue(apple.checkDeadline(6 * SEC).changed());
        assertPhase(apple, VerificationPhase.FAILED);
        assertNull(apple.claim(0, SEC));
        assertEquals(0, apple.rollbackUnconfirmedAt());
    }

    @Test public void cancellationAfterClaimWaitsForReceiptAndSendsOneRollbackAcrossRepeatedSchedules() throws Exception {
        ExecutorService writer = Executors.newSingleThreadExecutor();
        try {
            for (int iteration = 0; iteration < 100; iteration++) {
                var apple = new ApplePushController(true);
                long target = throttle(apple, 0);
                boolean pauseBeforeWrite = iteration % 2 == 0;
                var paused = new CountDownLatch(1);
                var proceed = new CountDownLatch(1);
                var wire = new ByteArrayOutputStream();
                var result = writer.submit(() -> {
                    var subscription = apple.claim(target, SEC);
                    assertNotNull(subscription);
                    if (pauseBeforeWrite) awaitRelease(paused, proceed);
                    subscription.write(new DataOutputStream(wire), W, H);
                    if (!pauseBeforeWrite) awaitRelease(paused, proceed);
                    return apple.flushed(target, 3 * SEC);
                });
                assertTrue(paused.await(2, TimeUnit.SECONDS));
                try {
                    assertTrue(apple.cancel("recovery", 2 * SEC).changed());
                    assertPhase(apple, VerificationPhase.CANCEL_PENDING);
                    assertEquals(PushMode.DEFAULT_PUSH, apple.status(W, H).mode());
                    assertNull(apple.claim(target, 2 * SEC));
                    assertEquals(0, apple.requestRequestPaced(1_000_000, 30, 2 * SEC));
                } finally {
                    proceed.countDown();
                }
                long rollback = result.get(2, TimeUnit.SECONDS).rollbackToken();
                assertTrue(rollback > target);
                assertPhase(apple, VerificationPhase.ROLLING_BACK);
                assertFalse(apple.flushed(target, 3 * SEC).changed());
                assertFalse(apple.cancel("duplicate", 3 * SEC).changed());
                byte[] restore = write(apple.claim(rollback, 4 * SEC));
                assertArrayEquals(DEFAULT_PACKET, restore);
                assertTrue(apple.flushed(rollback, 4 * SEC).changed());
                assertFalse(apple.flushed(rollback, 4 * SEC).changed());
                assertArrayEquals(new byte[]{9, 0, 0, 1, 0, 0, 0, (byte) 250, 0, 0, 0, 0, 7, (byte) 128, 4, 56},
                        wire.toByteArray());
                assertUnconfirmed(apple, PushMode.DEFAULT_PUSH);
            }
        } finally {
            writer.shutdownNow();
            assertTrue(writer.awaitTermination(2, TimeUnit.SECONDS));
        }
    }

    @Test public void claimedSendTimeoutRetainsOriginalDeadlineAndRejectsLateResults() {
        var apple = new ApplePushController(true);
        long target = throttle(apple, 0);
        assertNotNull(apple.claim(target, SEC));
        assertTrue(apple.cancel("HDMI", 4 * SEC).changed());
        var expired = apple.checkDeadline(5 * SEC);
        assertTrue(expired.changed());
        assertEquals(0, expired.rollbackToken());
        assertPhase(apple, VerificationPhase.SEND_OUTCOME_UNKNOWN);
        assertFalse(apple.flushed(target, 6 * SEC).changed());
        assertFalse(apple.writeFailed(target).changed());
        assertEquals(0, apple.requestRequestPaced(100, 2, 6 * SEC));
        assertNull(apple.status(W, H).effectiveMode());
    }

    @Test public void timeoutAndWriteFailureDistinguishAnUnsentRollbackFromBrokenFraming() {
        var queued = new ApplePushController(true);
        long rollback = flushedThrottleAndCancel(queued);
        assertFalse(queued.checkDeadline(11 * SEC).changed());
        assertTrue(queued.checkDeadline(12 * SEC).changed());
        assertUnconfirmed(queued, PushMode.THROTTLED_PUSH);
        assertNull(queued.claim(rollback, 12 * SEC));

        var blocked = new ApplePushController(true);
        rollback = flushedThrottleAndCancel(blocked);
        assertNotNull(blocked.claim(rollback, 3 * SEC));
        assertPhase(blocked, VerificationPhase.ROLLBACK_SENDING);
        assertTrue(blocked.checkDeadline(12 * SEC).changed());
        assertPhase(blocked, VerificationPhase.SEND_OUTCOME_UNKNOWN);
        assertFalse(blocked.flushed(rollback, 12 * SEC).changed());

        var rejected = new ApplePushController(true);
        rollback = flushedThrottleAndCancel(rejected);
        assertTrue(rejected.enqueueFailed(rollback, 3 * SEC).changed());
        assertUnconfirmed(rejected, PushMode.THROTTLED_PUSH);

        var partial = new ApplePushController(true);
        rollback = flushedThrottleAndCancel(partial);
        assertNotNull(partial.claim(rollback, 3 * SEC));
        assertFalse(partial.writeFailed(rollback - 1).changed());
        assertTrue(partial.writeFailed(rollback).changed());
        assertPhase(partial, VerificationPhase.SEND_OUTCOME_UNKNOWN);
    }

    @Test public void pixelsAndLowerTrafficRemainObservationsAndWatchdogClosesVerification() throws IOException {
        var apple = new ApplePushController(true, 2 * SEC, 6 * SEC);
        long target = throttle(apple, 0);
        assertNotNull(apple.claim(target, SEC));
        assertTrue(apple.flushed(target, SEC).changed());
        assertEquals(IMPLEMENTED, apple.verificationLevel(INTERVAL_CONTROL_VERIFIED));
        apple.observe(0, 0, 0, false, false, 3 * SEC);
        apple.observe(3_000, 4, 2, true, false, 3 * SEC);
        apple.observe(3_000, .5, 8, true, false, 3 * SEC);
        apple.observe(3_000, 10, 8, true, false, 2 * SEC);
        apple.observe(-1, 10, 8, true, false, 3 * SEC);
        apple.observe(900_000, 10, 8, true, false, 3 * SEC);
        assertEquals(IMPLEMENTED, apple.verificationLevel(INTERVAL_CONTROL_VERIFIED));
        apple.observe(3_000, 10, 8, true, false, 4 * SEC);
        assertEquals(SESSION_OBSERVED, apple.verificationLevel(INTERVAL_CONTROL_VERIFIED));
        assertNull(apple.status(W, H).effectiveMode());
        assertFalse(apple.status(W, H).isEffectiveAppleControl());

        long rollback = apple.checkDeadline(7 * SEC).rollbackToken();
        assertArrayEquals(DEFAULT_PACKET, write(apple.claim(rollback, 7 * SEC)));
        apple.flushed(rollback, 7 * SEC);
        assertFalse(apple.observe(0, 0, 0, true, false, 8 * SEC).changed());
        assertUnconfirmed(apple, PushMode.DEFAULT_PUSH);
    }

    @Test public void requestPacingSendsDisabledPushAndTimesOutWithoutPixelEvidence() throws IOException {
        var apple = new ApplePushController(true);
        long target = apple.requestRequestPaced(1_000, 24, 0);
        byte[] packet = write(apple.claim(target, SEC));
        assertEquals(0, ByteBuffer.wrap(packet).getShort(2));
        assertEquals(0, ByteBuffer.wrap(packet).getInt(4));
        apple.flushed(target, SEC);
        assertEquals(PushMode.REQUEST_PACED, apple.status(W, H).mode());
        apple.observe(1000, 22, 5, true, false, 6 * SEC);
        apple.observe(1000, 15, 5, true, false, 6 * SEC);
        long rollback = apple.observe(0, 0, 0, false, false, 11 * SEC).rollbackToken();
        assertArrayEquals(DEFAULT_PACKET, write(apple.claim(rollback, 11 * SEC)));
    }

    @Test public void outOfBoundsEvidenceAndGeometryChangeUseAnOwnedRegionRollback() throws IOException {
        var apple = new ApplePushController(true);
        assertEquals(0, apple.requestRegionRestriction(0, 0, W, H, W, H, 1_000, 30, 0));
        assertEquals(0, apple.requestRegionRestriction(0, 0, 0, H, W, H, 1_000, 30, 0));
        assertEquals(0, apple.requestRegionRestriction(0, 0, W, 0, W, H, 1_000, 30, 0));
        assertEquals(0, apple.requestRegionRestriction(0, 0, W, H, 0, H, 1_000, 30, 0));
        assertEquals(0, apple.requestRegionRestriction(0, 0, W, H, W, 0, 1_000, 30, 0));
        long target = apple.requestRegionRestriction(100, 50, 800, 600, W, H, 1_000, 30, 0);
        byte[] region = write(apple.claim(target, SEC));
        assertEquals(800, ByteBuffer.wrap(region).getShort(12));
        assertFalse(apple.isOutsideRestrictedRegion(100, 50, 800, 600));
        assertTrue(apple.isOutsideRestrictedRegion(99, 50, 12, 12));
        assertTrue(apple.isOutsideRestrictedRegion(100, 49, 12, 12));
        assertTrue(apple.isOutsideRestrictedRegion(899, 50, 2, 12));
        assertTrue(apple.isOutsideRestrictedRegion(100, 649, 12, 2));
        apple.flushed(target, SEC);
        assertTrue(apple.status(W, H).regionRestricted());
        long rollback = apple.observe(0, 0, 0, true, true, 2 * SEC).rollbackToken();
        assertTrue(rollback > target);
        assertEquals(UNSUPPORTED, apple.verificationLevel(REGION_CONTROL_VERIFIED));
        assertArrayEquals(DEFAULT_PACKET, write(apple.claim(rollback, SEC * 2)));

        var resized = new ApplePushController(true);
        long original = resized.requestRegionRestriction(100, 50, 800, 600, W, H, 1_000, 30, 0);
        assertNotNull(resized.claim(original, SEC));
        assertTrue(resized.onFramebufferResized(SEC).changed());
        assertPhase(resized, VerificationPhase.CANCEL_PENDING);
        rollback = resized.flushed(original, SEC).rollbackToken();
        assertTrue(rollback > original);
        assertNull(resized.claim(original, 2 * SEC));
    }

    private static long throttle(ApplePushController apple, long now) {
        long token = apple.requestThrottledPush(250, 1_000_000, 30, now);
        assertTrue(token > 0);
        return token;
    }

    private static long flushedThrottleAndCancel(ApplePushController apple) {
        long target = throttle(apple, 0);
        assertNotNull(apple.claim(target, SEC));
        assertTrue(apple.flushed(target, SEC).changed());
        return apple.cancel("recovery", 2 * SEC).rollbackToken();
    }

    private static byte[] write(ApplePushController.Subscription subscription) throws IOException {
        assertNotNull(subscription);
        var wire = new ByteArrayOutputStream();
        subscription.write(new DataOutputStream(wire), W, H);
        return wire.toByteArray();
    }

    private static void awaitRelease(CountDownLatch paused, CountDownLatch proceed) throws InterruptedException {
        paused.countDown();
        assertTrue(proceed.await(2, TimeUnit.SECONDS));
    }

    private static void assertPhase(ApplePushController apple, VerificationPhase phase) {
        assertEquals(phase, apple.status(W, H).phase());
    }

    private static void assertUnconfirmed(ApplePushController apple, PushMode sent) {
        var status = apple.status(W, H);
        assertEquals(VerificationPhase.ROLLBACK_UNCONFIRMED, status.phase());
        assertEquals(sent, status.mode());
        assertNull(status.effectiveMode());
        assertFalse(status.rolledBack());
        assertFalse(status.isTransitionInFlight());
        assertFalse(apple.allowsPrivateControl());
    }
}
