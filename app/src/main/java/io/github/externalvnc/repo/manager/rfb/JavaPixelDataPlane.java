package io.github.externalvnc.repo.manager.rfb;

import io.github.externalvnc.common.DesktopEvents;
import io.github.externalvnc.common.FrameCapture;
import io.github.externalvnc.common.FrameMetadata;
import io.github.externalvnc.common.FramePipelineProgress;
import io.github.externalvnc.common.FrameRegion;
import io.github.externalvnc.common.OperationIdentity;
import io.github.externalvnc.common.SessionMetrics;
import io.github.externalvnc.repo.manager.rfb.codec.DecodeContext;
import io.github.externalvnc.repo.manager.rfb.codec.DecodeResult;
import io.github.externalvnc.repo.manager.rfb.codec.EncodingRegistry;
import java.io.IOException;
import java.util.List;
import java.util.function.Consumer;

/** Reference path: existing Java canonical storage, damage planner and presentation. */
final class JavaPixelDataPlane implements PixelDataPlane {
    private final ReaderFramebufferAccess reader;
    private final FramebufferPresentation presentation;
    private final FramebufferState framebuffer;
    private final DesktopEvents listener;
    private final FramePipelineProgress pipeline;
    private final SessionMetrics metrics;
    private long initialGeneration;
    private List<FrameRegion> patches;

    JavaPixelDataPlane(ReaderFramebufferAccess reader, FramebufferPresentation presentation,
                       DesktopEvents listener, FramePipelineProgress pipeline, SessionMetrics metrics) {
        this.reader = reader;
        this.presentation = presentation;
        this.framebuffer = reader.framebuffer();
        this.listener = listener;
        this.pipeline = pipeline;
        this.metrics = metrics;
    }

    @Override public void register(EncodingRegistry registry, DecodeContext context) {
        RectangleDecodeDispatcher.registerDecoders(registry, context.appleServer(), listener, metrics, reader,
                presentation::reserveCodecScratch);
    }

    @Override public void begin() {
        reader.begin();
        initialGeneration = framebuffer.generation();
        patches = presentation.legacyPatches();
    }

    @Override public void rectangle(int index) { reader.rectangle(index); }

    @Override public void mark(DecodeResult result, FrameUpdateEvidence.Snapshot evidence) {
        presentation.mark(result, evidence.decodedAtNs());
        patches = presentation.appendLegacyPatches(patches, result,
                initialGeneration == evidence.generation(), evidence.pixels());
    }

    @Override public Commit commit(FrameUpdateEvidence.Snapshot evidence, Consumer<FrameMetadata> beforePublish) {
        var snapshot = presentation.takeLegacySnapshot();
        if ((!evidence.hasPixels() && snapshot == null) || !framebuffer.isComplete()) return Commit.none();
        if (initialGeneration != evidence.generation() || snapshot != null) patches = null;
        long sequence = framebuffer.nextSequence();
        var meta = FrameMetadata.trusted(0, evidence.generation(), sequence,
                evidence.decodedAtNs(), pipeline.nowNs(), true, false,
                evidence.hasPixels(), evidence.encodingObservation());
        if (!evidence.hasPixels() && snapshot != null) meta = meta.forSnapshot(snapshot.identity());
        beforePublish.accept(meta);
        boolean first = presentation.commit(meta, patches, framebuffer.pixels());
        return new Commit(true, first, deferred() ? meta.frameGeneration() : 0);
    }

    @Override public void end(boolean parsed) {
        patches = null;
        reader.end(parsed);
    }

    @Override public long resize(int width, int height) throws IOException {
        var layout = reader.prepareResize(() -> presentation.prepareResize(width, height));
        framebuffer.lock();
        try { return presentation.install(layout); }
        finally { framebuffer.unlock(); }
    }

    @Override public boolean requestSnapshot(long generation, OperationIdentity identity) {
        return presentation.requestSnapshot(generation, identity);
    }
    @Override public boolean deferred() { return presentation.deferred(); }
    @Override public FrameCapture capture(long generation, boolean baseline) { return presentation.capture(generation, baseline); }
    @Override public void updateFinished(long generation, boolean first) { presentation.updateFinished(generation, first); }
    @Override public void trimBuffers() { presentation.trimBuffers(); }
    @Override public void close() { presentation.close(); }
    @Override public void readerStopped() { presentation.readerStopped(); }
}
