package io.github.externalvnc.repo.manager.rfb.quality;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import io.github.externalvnc.common.EncodingCapabilities;
import io.github.externalvnc.common.EncodingMode;
import io.github.externalvnc.repo.manager.rfb.codec.EncodingId;
import io.github.externalvnc.repo.manager.rfb.quality.EncodingSwitchCoordinator.State;
import io.github.externalvnc.repo.manager.rfb.quality.EncodingSwitchCoordinator.TimeoutOutcome;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.Test;

/**
 * Unit tests for FR-10/FR-11 EncodingCapabilities layering and 9-state EncodingSwitchCoordinator
 * (UT-29 through UT-33).
 */
public class EncodingSwitchCoordinatorTest {
    private static final long SEC = TimeUnit.SECONDS.toNanos(1);
    private static final List<Integer> COMPAT_LIST = Arrays.asList(6, 1, 0, -223, -308);
    private static final List<Integer> ZRLE_LIST = Arrays.asList(16, 6, 1, 0, -223, -308);
    private static final List<Integer> MVS_LIST = Arrays.asList(1011, 1002, 16, 6, 1, 0, -223, -308, 1101, 1105);

    @Test public void ut29_refusesUnauthorizedAndEnforcesSingleFlightSafeBoundaryTransitions() {
        EncodingSwitchCoordinator coord = new EncodingSwitchCoordinator();
        // Default OFF -> refused
        assertNull(coord.requestSwitch(EncodingMode.COMPATIBLE, EncodingMode.ZRLE_PREFERRED,
                COMPAT_LIST, ZRLE_LIST, false, false, 1L));
        assertEquals(State.IDLE, coord.snapshot().state());

        // Authorized -> WAITING_SAFE_BOUNDARY
        var plan = coord.requestSwitch(EncodingMode.COMPATIBLE, EncodingMode.ZRLE_PREFERRED,
                COMPAT_LIST, ZRLE_LIST, false, true, 1L);
        assertNotNull(plan);
        assertEquals(1L, plan.switchGeneration());
        assertEquals(EncodingId.ZRLE, plan.targetPrimaryEncodingId());
        assertEquals(State.WAITING_SAFE_BOUNDARY, coord.snapshot().state());

        // Concurrent request while in-flight is rejected
        assertNull(coord.requestSwitch(EncodingMode.COMPATIBLE, EncodingMode.ARD_MVS_PREFERRED,
                COMPAT_LIST, MVS_LIST, true, true, 2L));

        // Safe boundary -> QUEUED -> SENDING -> WAITING_TARGET_PIXELS
        var flushPlan = coord.takeReadyForBoundaryFlush(10 * SEC);
        assertNotNull(flushPlan);
        assertEquals(State.QUEUED, coord.snapshot().state());
        assertTrue(coord.beginSending(plan.switchGeneration(), 10 * SEC));
        assertEquals(State.SENDING, coord.snapshot().state());
        assertTrue(coord.markFlushed(plan.switchGeneration(), 10 * SEC));
        assertEquals(State.WAITING_TARGET_PIXELS, coord.snapshot().state());
    }

    @Test public void ut30_neverConfirmsOnFlushOrMvsQuantizationAloneRequiresTargetPixelsAndUiApply() {
        EncodingSwitchCoordinator coord = new EncodingSwitchCoordinator();
        var plan = coord.requestSwitch(EncodingMode.ZRLE_PREFERRED, EncodingMode.ARD_MVS_PREFERRED,
                ZRLE_LIST, MVS_LIST, true, true, 10L, 10 * SEC);
        assertNotNull(plan);
        assertNotNull(coord.takeReadyForBoundaryFlush(10 * SEC));
        assertTrue(coord.beginSending(plan.switchGeneration(), 10 * SEC));
        assertTrue(coord.markFlushed(plan.switchGeneration(), 10 * SEC));

        // 1. Flush alone + UI apply -> NOT effective
        assertFalse(coord.onFrameApplied(1L, 1L));
        assertEquals(State.WAITING_TARGET_PIXELS, coord.snapshot().state());

        // 2. MVS QuantizationUpdate (STATE_UPDATE, updatesPixels=false) -> NEVER confirms!
        coord.onDecodedRectangle(EncodingId.ARD_MVS, false);
        assertFalse(coord.onFrameApplied(1L, 1L));
        assertFalse(coord.snapshot().targetObserved());

        // 3. Old encoding pixels (ZRLE) during transition -> NOT effective!
        coord.onDecodedRectangle(EncodingId.ZRLE, true);
        assertFalse(coord.onFrameApplied(1L, 1L));
        assertEquals(State.WAITING_TARGET_PIXELS, coord.snapshot().state());

        // 4. Genuine target encoding pixels (ARD_MVS, updatesPixels=true) + UI apply -> EFFECTIVE!
        coord.onDecodedRectangle(EncodingId.ARD_MVS, true);
        assertTrue(coord.snapshot().targetObserved());
        assertTrue(coord.onTargetFramePublished(1L, 1L, 11 * SEC));
        assertTrue(coord.onFrameApplied(1L, 1L));
        assertEquals(State.EFFECTIVE, coord.snapshot().state());
    }

    @Test public void ut31_serverIgnoringSetEncodingsRollsBackAndMarksUnsupportedWithoutDisconnect() {
        EncodingSwitchCoordinator coord = new EncodingSwitchCoordinator(5 * SEC);
        var plan = coord.requestSwitch(EncodingMode.COMPATIBLE, EncodingMode.ZRLE_PREFERRED,
                COMPAT_LIST, ZRLE_LIST, false, true, 20L, 10 * SEC);
        assertNotNull(plan);
        assertNotNull(coord.takeReadyForBoundaryFlush(10 * SEC));
        assertTrue(coord.beginSending(plan.switchGeneration(), 10 * SEC));
        assertTrue(coord.markFlushed(plan.switchGeneration(), 10 * SEC));

        // Server keeps sending Zlib (old encoding) and ignores SetEncodings
        coord.onDecodedRectangle(EncodingId.ZLIB, true);
        assertEquals(TimeoutOutcome.NONE, coord.checkTimeout(13 * SEC));
        assertEquals(TimeoutOutcome.ROLLBACK_SERVER_IGNORED, coord.checkTimeout(16 * SEC));
        assertEquals(State.ROLLBACK_REQUESTED, coord.snapshot().state());
        assertTrue(coord.isServerUnsupported());

        assertNotNull(coord.takeRollbackForBoundaryFlush(16 * SEC));
        assertTrue(coord.beginRollbackSend(plan.switchGeneration(), 16 * SEC));
        assertTrue(coord.markRollbackFlushed(plan.switchGeneration(), 16 * SEC));
        assertEquals(TimeoutOutcome.ROLLBACK_TIMED_OUT, coord.checkTimeout(26 * SEC));
        assertEquals(State.ROLLBACK_UNCONFIRMED, coord.snapshot().state());

        // Further mid-session switches on this transport are refused -> safe fallback to reconnect
        assertNull(coord.requestSwitch(EncodingMode.COMPATIBLE, EncodingMode.ZRLE_PREFERRED,
                COMPAT_LIST, ZRLE_LIST, false, true, 21L));
    }

    @Test public void ut32_transitionAllowedAcceptsOnlyPriorAdvertisedNeverOpensUnadvertised() {
        EncodingCapabilities initial = new EncodingCapabilities(
                EncodingMode.ZRLE_PREFERRED, EncodingMode.ZRLE_PREFERRED, true, "RGB565",
                new LinkedHashSet<>(Arrays.asList(0, 1, 6, 16, 1002, 1011)),
                ZRLE_LIST, Collections.emptySet(), Collections.emptySet(), Collections.emptySet(),
                0, EncodingCapabilities.FallbackReason.NONE);

        // Switching ZRLE_PREFERRED -> COMPATIBLE: ZRLE (16) moves into bounded transitionAllowed & historicallyAdvertised
        EncodingCapabilities pending = initial.withRuntimeSwitchFlushed(EncodingMode.COMPATIBLE, COMPAT_LIST);
        assertEquals(ZRLE_LIST, pending.initialAdvertised());
        assertEquals(COMPAT_LIST, pending.advertised());
        assertEquals("effectiveMode must stay prior until verified commit",
                EncodingMode.ZRLE_PREFERRED, pending.effectiveMode());
        assertEquals(EncodingMode.COMPATIBLE, pending.pendingTargetMode());
        assertTrue("In-flight old ZRLE packet must still be allowed during transition",
                pending.isAllowedEncoding(EncodingId.ZRLE));
        assertTrue(pending.isAllowedEncoding(EncodingId.ZLIB));
        assertTrue(pending.isAllowedEncoding(EncodingId.RAW));
        assertFalse("Unadvertised ARD_THOUSANDS must remain strictly rejected!",
                pending.isAllowedEncoding(EncodingId.ARD_THOUSANDS));
        assertFalse("Unadvertised ARD_MVS must remain strictly rejected!",
                pending.isAllowedEncoding(EncodingId.ARD_MVS));

        // Once committed, transitionAllowed closes cleanly, effectiveMode promotes to COMPATIBLE,
        // and historically advertised ZRLE remains decodable for delayed in-flight server packets (FR-02)!
        EncodingCapabilities committed = pending.withRuntimeSwitchCommitted(EncodingId.ZLIB);
        assertTrue(committed.transitionAllowed().isEmpty());
        assertEquals(EncodingMode.COMPATIBLE, committed.effectiveMode());
        assertTrue("RT-04: Delayed historical ZRLE must still decode cleanly",
                committed.isAllowedEncoding(EncodingId.ZRLE));
        assertFalse("RT-05: Unadvertised ARD_MVS must remain strictly rejected after commit",
                committed.isAllowedEncoding(EncodingId.ARD_MVS));
        assertTrue(committed.verified().contains(EncodingId.ZLIB));

        // Marking ZRLE failed immediately revokes it from allowed encodings
        EncodingCapabilities failedZrle = committed.withVerificationLevel(
                EncodingId.ZRLE, EncodingCapabilities.VerificationLevel.FAILED);
        assertFalse("Failed historical encoding must be immediately rejected",
                failedZrle.isAllowedEncoding(EncodingId.ZRLE));
    }

    @Test public void ut33_cancelPreemptsCleanlyWithoutTouchingStatefulDecoders() {
        EncodingSwitchCoordinator coord = new EncodingSwitchCoordinator();
        var plan = coord.requestSwitch(EncodingMode.COMPATIBLE, EncodingMode.ZRLE_PREFERRED,
                COMPAT_LIST, ZRLE_LIST, false, true, 30L);
        assertNotNull(plan);
        assertNotNull(coord.takeReadyForBoundaryFlush());

        var cancelled = coord.cancel("FRAME_RECOVERY_PREEMPT");
        assertNotNull(cancelled);
        assertEquals(State.CANCELLED, coord.snapshot().state());
        assertFalse(coord.isInFlight());
    }
}
