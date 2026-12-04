package io.github.externalvnc.service;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import io.github.externalvnc.common.FrameHealthReason;
import io.github.externalvnc.common.FrameHealthState;
import io.github.externalvnc.common.FrameRecoveryLevel;
import io.github.externalvnc.common.FrameRecoveryStatus;
import io.github.externalvnc.common.FrameSyncState;
import io.github.externalvnc.common.OperationIdentity.OperationType;
import org.junit.Test;

/**
 * Unit tests for FR-12 TrafficActionCoordinator priority arbitration and 6-tuple task token fencing.
 */
public class TrafficActionCoordinatorTest {
    @Test public void shouldPauseAutoTrafficDuringRecoveryWaitingSeedManualRefreshOrOutputSwitch() {
        FrameRecoveryStatus healthy = new FrameRecoveryStatus(
                FrameHealthState.CURRENT, FrameHealthReason.NONE,
                FrameRecoveryStatus.Phase.IDLE, FrameRecoveryLevel.NONE,
                FrameRecoveryStatus.Result.NONE, FrameRecoveryLevel.NONE, 0, 0, 0L, false);
        assertFalse(TrafficActionCoordinator.shouldPauseAutoTraffic(
                true, false, false, FrameSyncState.SYNCED, healthy));
        assertTrue(TrafficActionCoordinator.shouldPauseAutoTraffic(
                true, false, false, FrameSyncState.WAITING_SEED, healthy));
        assertTrue(TrafficActionCoordinator.shouldPauseAutoTraffic(
                true, false, false, FrameSyncState.DESYNCED, healthy));
        assertTrue(TrafficActionCoordinator.shouldPauseAutoTraffic(
                true, true, false, FrameSyncState.SYNCED, healthy));
        assertTrue(TrafficActionCoordinator.shouldPauseAutoTraffic(
                true, false, true, FrameSyncState.SYNCED, healthy));

        FrameRecoveryStatus recovering = new FrameRecoveryStatus(
                FrameHealthState.RECOVERING, FrameHealthReason.UNANSWERED_MEANINGFUL_INPUT,
                FrameRecoveryStatus.Phase.RECOVERING, FrameRecoveryLevel.L2_LOCAL_SNAPSHOT,
                FrameRecoveryStatus.Result.NONE, FrameRecoveryLevel.NONE, 1, 1, 0L, false);
        assertTrue(TrafficActionCoordinator.shouldPauseAutoTraffic(
                true, false, false, FrameSyncState.SYNCED, recovering));

        FrameRecoveryStatus manualRefresh = new FrameRecoveryStatus(
                FrameHealthState.RECOVERING, FrameHealthReason.RECOVERY_ACTIVE,
                FrameRecoveryStatus.Phase.RECOVERING, FrameRecoveryLevel.L3_REMOTE_REFRESH,
                FrameRecoveryStatus.Result.NONE, FrameRecoveryLevel.NONE, 1, 1, 0L, true);
        assertTrue(TrafficActionCoordinator.shouldPauseAutoTraffic(
                true, false, false, FrameSyncState.SYNCED, manualRefresh));
    }

    @Test public void sixTupleTaskTokenFencesStaleEpochGenerationOutputAndPreemption() {
        TrafficActionCoordinator coord = new TrafficActionCoordinator();
        var token = coord.beginAction(1L, 2L, 3L, 4L, 5L, true);
        assertNotNull(token);
        assertTrue(coord.matchesCurrent(token, 1L, 2L, 3L, 4L));

        // The transport and remote geometry own encoding verification.
        assertFalse(coord.matchesCurrent(token, 99L, 2L, 3L, 4L));
        assertFalse(coord.matchesCurrent(token, 1L, 99L, 3L, 4L));
        assertFalse(coord.matchesCurrent(token, 1L, 2L, 99L, 4L));
        assertTrue(coord.matchesCurrent(token, 1L, 2L, 3L, 99L));

        // Preemption clears active token
        coord.clearActive();
        assertFalse(coord.matchesCurrent(token, 1L, 2L, 3L, 4L));
    }

    @Test public void applePushSurvivesBothGeometryAndOutputWhileLocalTokensRequireTheirBinding() {
        var traffic = new TrafficActionCoordinator();
        var push = traffic.beginAction(1, 2, 3, 4, 5, OperationType.APPLE_PUSH_CHANGE);
        assertTrue(traffic.matchesCurrent(push, 1, 2, 9, 9));
        assertFalse(traffic.matchesCurrent(push, 1, 3, 9, 9));
        var generic = traffic.beginAction(1, 2, 3, 4, 6, false);
        assertTrue(traffic.matchesCurrent(generic, 1, 2, 3, 4));
        assertFalse(traffic.matchesCurrent(generic, 1, 2, 3, 5));
        var unspecified = traffic.beginAction(1, 2, 3, 4, 7, (OperationType) null);
        assertTrue(traffic.matchesCurrent(unspecified, 1, 2, 3, 4));
        assertFalse(traffic.matchesCurrent(generic, 1, 2, 3, 4));
    }

    @Test public void terminalManualRecoveryRestoresAutomaticTrafficEligibility() {
        assertFalse(TrafficActionCoordinator.shouldPauseAutoTraffic(
                true, false, false, FrameSyncState.SYNCED, null));
        for (var phase : new FrameRecoveryStatus.Phase[]{
                FrameRecoveryStatus.Phase.IDLE, FrameRecoveryStatus.Phase.SUCCEEDED, FrameRecoveryStatus.Phase.CANCELLED}) {
            assertFalse(TrafficActionCoordinator.shouldPauseAutoTraffic(true, false, false,
                    FrameSyncState.SYNCED, recovery(FrameHealthState.CURRENT, phase, FrameRecoveryLevel.NONE, true)));
        }
        assertTrue(TrafficActionCoordinator.shouldPauseAutoTraffic(true, false, false, FrameSyncState.SYNCED,
                recovery(FrameHealthState.CURRENT, FrameRecoveryStatus.Phase.FAILED, FrameRecoveryLevel.NONE, true)));
        assertFalse(TrafficActionCoordinator.shouldPauseAutoTraffic(true, false, false, FrameSyncState.SYNCED,
                recovery(FrameHealthState.SUSPECTED, FrameRecoveryStatus.Phase.DETECTED, FrameRecoveryLevel.NONE, false)));
        assertTrue(TrafficActionCoordinator.shouldPauseAutoTraffic(true, false, false, FrameSyncState.SYNCED,
                recovery(FrameHealthState.SUSPECTED, FrameRecoveryStatus.Phase.DETECTED,
                        FrameRecoveryLevel.L3_REMOTE_REFRESH, false)));
        assertTrue(TrafficActionCoordinator.shouldPauseAutoTraffic(true, false, false, FrameSyncState.SYNCED,
                recovery(FrameHealthState.SUSPECTED, FrameRecoveryStatus.Phase.DETECTED, FrameRecoveryLevel.NONE, true)));
    }

    private static FrameRecoveryStatus recovery(FrameHealthState health, FrameRecoveryStatus.Phase phase,
                                                FrameRecoveryLevel level, boolean manual) {
        return new FrameRecoveryStatus(health, FrameHealthReason.NONE, phase, level,
                FrameRecoveryStatus.Result.NONE, FrameRecoveryLevel.NONE, 0, 0, 0L, manual);
    }
}
