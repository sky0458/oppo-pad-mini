package io.github.externalvnc.service;

import io.github.externalvnc.common.FrameRecoveryStatus;
import io.github.externalvnc.common.LogLevel;
import io.github.externalvnc.common.OperationIdentity;
import io.github.externalvnc.common.RefreshReason;

/** Actions admitted by recovery, implemented by the session that owns the transport and output. */
interface FrameRecoveryActions {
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
