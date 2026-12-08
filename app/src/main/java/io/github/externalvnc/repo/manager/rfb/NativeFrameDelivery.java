package io.github.externalvnc.repo.manager.rfb;

import io.github.externalvnc.common.FrameDelivery;
import io.github.externalvnc.common.FrameMetadata;
import io.github.externalvnc.repo.manager.rfb.codec.NativeWireSession;
import java.nio.ByteBuffer;
import java.util.function.BiConsumer;

/** Exact-once lease owner; the controller never receives canonical Native pointers. */
final class NativeFrameDelivery implements FrameDelivery {
    private final NativeWireSession.PublishedLease published;
    private final FrameMetadata metadata;
    private final int width, height;
    private final long output;
    private final BiConsumer<NativeFrameDelivery, Boolean> completed;
    private final NativePlaneMetrics metrics;
    private boolean finished;

    NativeFrameDelivery(NativeWireSession.PublishedLease published, FrameMetadata metadata,
                        int width, int height, long output, BiConsumer<NativeFrameDelivery, Boolean> completed,
                        NativePlaneMetrics metrics) {
        this.published = published;
        this.metadata = metadata;
        this.width = width;
        this.height = height;
        this.output = output;
        this.completed = completed;
        this.metrics = metrics;
    }

    @Override public FrameMetadata metadata() { return metadata; }
    @Override public int width() { return width; }
    @Override public int height() { return height; }
    @Override public boolean nativePixels() { return true; }
    long output() { return output; }

    @Override public synchronized long applyNative(ByteBuffer destination, int strideBytes) {
        if (finished) return -1;
        long copied = published.lease().apply(destination, strideBytes);
        metrics.delivery(copied);
        return copied;
    }

    @Override public synchronized void finish(boolean applied) {
        if (finished) return;
        finished = true;
        boolean acknowledged = false;
        try {
            acknowledged = published.lease().finish(applied) && applied;
        } finally {
            metrics.applied(acknowledged);
            completed.accept(this, acknowledged);
        }
    }
}
