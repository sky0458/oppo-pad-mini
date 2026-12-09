package io.github.externalvnc.domain;

import io.github.externalvnc.common.FrameHealthState;
import io.github.externalvnc.common.FrameRecoveryLevel;
import org.junit.Test;
import static org.junit.Assert.assertEquals;

public class FrameRecoveryPolicyEvidenceTest {
    private final FrameRecoveryPolicy policy = new FrameRecoveryPolicy();

    @Test public void distinguishesUnflushedResponseAndVerificationTimeouts() {
        var l3 = FrameRecoveryLevel.L3_REMOTE_REFRESH;
        assertEquals("L3_UNFLUSHED_TIMEOUT", policy.timeoutEvidence(l3, false, "L3_TIMED_OUT"));
        assertEquals("L3_TIMED_OUT", policy.timeoutEvidence(l3, true, "L3_TIMED_OUT"));
        assertEquals("L3_VERIFY_TIMED_OUT", policy.timeoutEvidence(l3, true, "L3_VERIFY_TIMED_OUT"));
        assertEquals("COORDINATOR_TIMEOUT", policy.timeoutEvidence(l3, true, "COORDINATOR_TIMEOUT"));
        assertEquals("L1_TIMED_OUT", policy.timeoutEvidence(FrameRecoveryLevel.L1_LOCAL_REDRAW, false, "L1_TIMED_OUT"));
    }

    @Test public void onlyFlushedProbeWithoutPixelsSupportsReceiveStall() {
        var suspected = FrameHealthState.SUSPECTED;
        assertEquals(suspected, policy.afterRemoteRefreshFailure(suspected, false, false));
        assertEquals(suspected, policy.afterRemoteRefreshFailure(suspected, true, true));
        assertEquals(FrameHealthState.RECEIVE_STALLED, policy.afterRemoteRefreshFailure(suspected, true, false));
        assertEquals(FrameHealthState.APPLY_STALLED,
                policy.afterRemoteRefreshFailure(FrameHealthState.APPLY_STALLED, true, false));
        assertEquals(FrameHealthState.RECEIVE_STALLED,
                policy.afterRemoteRefreshFailure(FrameHealthState.RECEIVE_STALLED, false, false));
    }
}
