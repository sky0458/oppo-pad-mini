package io.github.externalvnc.service;

import io.github.externalvnc.common.FrameRegion;
import io.github.externalvnc.common.FrameDelivery;
import io.github.externalvnc.common.FrameMetadata;
import io.github.externalvnc.common.OperationIdentity;
import java.util.List;

/** Complete seed or immutable dirty regions from a validated generation, with per-frame metadata. */
class SessionFrame {
    public final long epoch, generation, sequence;
    public final int width, height;
    public final int[] pixels;
    public final FrameDelivery nativeDelivery;
    public final List<FrameRegion> regions;
    public final long decodedAtNs;
    public final long publishedAtNs;
    public final boolean completeBaseline;
    public final boolean pixelUpdateObserved;
    public final long encodingObservationGeneration;
    final OperationIdentity snapshotIdentity;
    private final long queuedAt;
    private final int storedPixels;

    SessionFrame(long epoch, long generation, long sequence, int width, int height,
          int[] pixels, List<FrameRegion> regions, long queuedAt, int storedPixels,
          long decodedAtNs, long publishedAtNs, boolean completeBaseline,
          boolean pixelUpdateObserved, long encodingObservationGeneration, OperationIdentity snapshotIdentity) {
        this(epoch, generation, sequence, width, height, pixels, regions, queuedAt, storedPixels, decodedAtNs,
                publishedAtNs, completeBaseline, pixelUpdateObserved, encodingObservationGeneration, snapshotIdentity, null);
    }

    SessionFrame(FrameDelivery delivery, long queuedAt) {
        this(delivery, delivery.metadata(), queuedAt);
    }

    private SessionFrame(FrameDelivery delivery, FrameMetadata meta, long queuedAt) {
        this(meta.transportEpoch(), meta.frameGeneration(), meta.frameSequence(), delivery.width(), delivery.height(),
                null, null, queuedAt, 0, meta.decodedAtNs(), meta.publishedAtNs(), delivery.completeBaseline(),
                meta.pixelUpdateObserved(), meta.encodingObservationGeneration(), meta.snapshotIdentity(), delivery);
    }

    private SessionFrame(long epoch, long generation, long sequence, int width, int height,
                         int[] pixels, List<FrameRegion> regions, long queuedAt, int storedPixels,
                         long decodedAtNs, long publishedAtNs, boolean completeBaseline,
                         boolean pixelUpdateObserved, long encodingObservationGeneration, OperationIdentity snapshotIdentity,
                         FrameDelivery nativeDelivery) {
        this.nativeDelivery = nativeDelivery;
        this.epoch = epoch;
        this.generation = generation;
        this.sequence = sequence;
        this.width = width;
        this.height = height;
        this.pixels = pixels;
        this.regions = regions;
        this.queuedAt = queuedAt;
        this.storedPixels = storedPixels;
        this.decodedAtNs = decodedAtNs;
        this.publishedAtNs = publishedAtNs;
        this.completeBaseline = completeBaseline;
        this.pixelUpdateObserved = pixelUpdateObserved;
        this.encodingObservationGeneration = encodingObservationGeneration;
        this.snapshotIdentity = snapshotIdentity;
    }

    long queuedAt() { return queuedAt; }
    int storedPixels() { return storedPixels; }
}
