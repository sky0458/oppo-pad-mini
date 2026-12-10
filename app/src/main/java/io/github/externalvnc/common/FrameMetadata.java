package io.github.externalvnc.common;

/**
 * Immutable per-frame provenance and trustworthiness metadata captured at publish time (FR-04, FR-05).
 *
 * <p>Explicitly separates partial update rectangles from whether the Reader's underlying
 * {@code FramebufferState} is complete and untainted, and binds each frame's own decode/publish
 * timestamps so UI apply confirmation never reads global mutable latest-frame state.
 */
public record FrameMetadata(
        long transportEpoch,
        long frameGeneration,
        long frameSequence,
        long decodedAtNs,
        long publishedAtNs,
        boolean framebufferCompleteTrusted,
        boolean framebufferTainted,
        boolean pixelUpdateObserved,
        long encodingObservationGeneration,
        OperationIdentity snapshotIdentity) {

    public FrameMetadata(long transportEpoch, long frameGeneration, long frameSequence,
                         long decodedAtNs, long publishedAtNs, boolean framebufferCompleteTrusted,
                         boolean framebufferTainted, boolean pixelUpdateObserved, long encodingObservationGeneration) {
        this(transportEpoch, frameGeneration, frameSequence, decodedAtNs, publishedAtNs, framebufferCompleteTrusted,
                framebufferTainted, pixelUpdateObserved, encodingObservationGeneration, null);
    }

    public FrameMetadata forSnapshot(OperationIdentity identity) {
        return new FrameMetadata(transportEpoch, frameGeneration, frameSequence, decodedAtNs, publishedAtNs,
                framebufferCompleteTrusted, framebufferTainted, pixelUpdateObserved, encodingObservationGeneration, identity);
    }

    public FrameMetadata publishedAt(long sequence, long nowNs) {
        return new FrameMetadata(transportEpoch, frameGeneration, sequence, decodedAtNs, nowNs,
                framebufferCompleteTrusted, framebufferTainted, pixelUpdateObserved, encodingObservationGeneration,
                snapshotIdentity);
    }

    public static FrameMetadata trusted(long transportEpoch, long frameGeneration, long frameSequence,
                                        long decodedAtNs, long publishedAtNs,
                                        boolean framebufferCompleteTrusted,
                                        boolean framebufferTainted,
                                        boolean pixelUpdateObserved,
                                        long encodingObservationGeneration) {
        return new FrameMetadata(transportEpoch, frameGeneration, frameSequence,
                decodedAtNs, publishedAtNs,
                framebufferCompleteTrusted && !framebufferTainted,
                framebufferTainted,
                pixelUpdateObserved,
                encodingObservationGeneration);
    }

    public static FrameMetadata legacy(long transportEpoch, long frameGeneration, long frameSequence,
                                       boolean fullRegions, long nowNs) {
        return new FrameMetadata(transportEpoch, frameGeneration, frameSequence,
                nowNs, nowNs, fullRegions, false, true, 0L);
    }
}
