package io.github.externalvnc.repo.manager.rfb;

import io.github.externalvnc.common.DesktopEvents;
import io.github.externalvnc.common.FrameMetadata;
import io.github.externalvnc.common.FramePipelineProgress;
import io.github.externalvnc.common.FrameRegion;
import io.github.externalvnc.common.LogLevel;
import io.github.externalvnc.repo.manager.rfb.codec.DecodeResult;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;

/** Compatibility delivery for listeners that consume frame callbacks instead of capture leases. */
final class LegacyFramebufferDelivery {
    private final FramebufferState framebuffer;
    private final DesktopEvents listener;
    private final FramePipelineProgress pipeline;

    LegacyFramebufferDelivery(FramebufferState framebuffer, DesktopEvents listener, FramePipelineProgress pipeline) {
        this.framebuffer = framebuffer;
        this.listener = listener;
        this.pipeline = pipeline;
    }

    boolean request(FramebufferPresentation.SnapshotRequest request, BooleanSupplier current, BooleanSupplier defer) {
        boolean acquired;
        try {
            acquired = framebuffer.tryLock(200);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return false;
        }
        if (!acquired) return defer.getAsBoolean();
        try {
            if (framebuffer.updateInProgress()) return defer.getAsBoolean();
            return current.getAsBoolean() && publish(request);
        } finally {
            framebuffer.unlock();
        }
    }

    private boolean publish(FramebufferPresentation.SnapshotRequest request) {
        var snapshot = framebuffer.snapshotFullLocked();
        if (snapshot == null) return false;
        long now = pipeline.nowNs();
        pipeline.recordValidatedFramePublished(snapshot.generation(), snapshot.sequence(), true, now);
        listener.onDiagnostic(LogLevel.DEBUG, "FRAME_SYNC",
                "Local frame snapshot published gen=" + snapshot.generation() + " seq=" + snapshot.sequence()
                        + " size=" + snapshot.width() + "x" + snapshot.height());
        FrameMetadata metadata = FrameMetadata.trusted(0L, snapshot.generation(), snapshot.sequence(), 0L, now,
                true, false, false, 0L);
        listener.onValidatedFrame(metadata.forSnapshot(request.identity()), snapshot.width(), snapshot.height(),
                null, snapshot.pixels(), true);
        return true;
    }

    List<FrameRegion> patches() {
        return framebuffer.isComplete() && listener.usesFrameRegions() ? new ArrayList<>() : null;
    }

    List<FrameRegion> append(List<FrameRegion> patches, DecodeResult result, boolean sameGeometry, long dirtyPixels) {
        List<DecodeResult.DirtyRect> dirtyRects = result.dirtyRects();
        if (!sameGeometry || dirtyRects.isEmpty() || patches.size() + dirtyRects.size() > 128
                || dirtyPixels > framebuffer.pixels().length) return null;
        for (DecodeResult.DirtyRect dirty : dirtyRects) {
            patches.add(framebuffer.snapshotRegion(dirty.x(), dirty.y(), dirty.width(), dirty.height()));
        }
        return patches;
    }
}
