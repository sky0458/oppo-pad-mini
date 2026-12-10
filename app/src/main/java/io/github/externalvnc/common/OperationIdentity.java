package io.github.externalvnc.common;

/**
 * Unified immutable asynchronous operation identity model shared across Controller, Service,
 * Domain, and Repo boundaries (FR-05, BUG-07).
 *
 * <p>Every asynchronous recovery, snapshot, Apple Push, display scope, and encoding switch task
 * carries an {@link OperationIdentity} that is validated at submission, execution, wire write,
 * callback, UI apply, timeout, and cancellation checkpoints so stale tasks can never produce
 * cross-session, cross-epoch, cross-generation, or cross-output side effects.
 */
public record OperationIdentity(
        SessionIdentity session,
        FrameIdentity frame,
        OutputIdentity output,
        long operationToken,
        OperationType operationType) {

    public record SessionIdentity(long logicalSessionId, long transportEpoch) { }

    public record FrameIdentity(long frameGeneration, long frameSequence) { }

    public record OutputIdentity(long outputGeneration) { }

    public enum OperationType {
        FRAME_RECOVERY_L1,
        FRAME_RECOVERY_L2,
        FRAME_RECOVERY_L3,
        FRAME_RECOVERY_L4,
        LOCAL_SNAPSHOT,
        APPLE_PUSH_CHANGE,
        DISPLAY_SCOPE_SWITCH,
        ENCODING_SWITCH,
        REMOTE_RESOLUTION,
        ADAPTIVE_FPS,
        TRAFFIC_ACTION
    }

    public OperationIdentity {
        session = session == null ? new SessionIdentity(0L, 0L) : session;
        frame = frame == null ? new FrameIdentity(0L, 0L) : frame;
        output = output == null ? new OutputIdentity(0L) : output;
        operationType = operationType == null ? OperationType.TRAFFIC_ACTION : operationType;
    }

    public static OperationIdentity of(long logicalSessionId, long transportEpoch,
                                       long frameGeneration, long frameSequence,
                                       long outputGeneration, long operationToken,
                                       OperationType type) {
        return new OperationIdentity(
                new SessionIdentity(logicalSessionId, transportEpoch),
                new FrameIdentity(frameGeneration, frameSequence),
                new OutputIdentity(outputGeneration),
                operationToken,
                type);
    }

    public boolean matchesSession(long logicalSessionId, long transportEpoch) {
        return session.logicalSessionId() == logicalSessionId
                && session.transportEpoch() == transportEpoch;
    }

    public boolean matchesEpochAndGeneration(long transportEpoch, long frameGeneration) {
        return session.transportEpoch() == transportEpoch
                && frame.frameGeneration() == frameGeneration;
    }

    public boolean matchesOutput(long outputGeneration) {
        return output.outputGeneration() <= 0L || outputGeneration <= 0L
                || output.outputGeneration() == outputGeneration;
    }

    public boolean matchesFull(long logicalSessionId, long transportEpoch,
                               long frameGeneration, long outputGeneration) {
        return matchesSession(logicalSessionId, transportEpoch)
                && frame.frameGeneration() == frameGeneration
                && output.outputGeneration() == outputGeneration;
    }

    /**
     * Validates identity for operations (specifically {@link OperationType#DISPLAY_SCOPE_SWITCH})
     * whose intended server-side effect is a framebuffer geometry change that advances
     * {@code frameGeneration}, while strictly preserving session, epoch, and output fencing.
     */
    public boolean matchesAllowingGenerationAdvance(long logicalSessionId, long transportEpoch,
                                                    long frameGeneration, long outputGeneration) {
        return matchesSession(logicalSessionId, transportEpoch)
                && frameGeneration >= frame.frameGeneration()
                && output.outputGeneration() == outputGeneration;
    }
}
