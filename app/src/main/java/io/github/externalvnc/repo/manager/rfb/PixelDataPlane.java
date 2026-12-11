package io.github.externalvnc.repo.manager.rfb;

import io.github.externalvnc.common.FrameCapture;
import io.github.externalvnc.common.FrameDelivery;
import io.github.externalvnc.common.FrameMetadata;
import io.github.externalvnc.common.OperationIdentity;
import io.github.externalvnc.repo.manager.rfb.codec.DecodeContext;
import io.github.externalvnc.repo.manager.rfb.codec.DecodeResult;
import io.github.externalvnc.repo.manager.rfb.codec.EncodingRegistry;
import java.io.IOException;
import java.util.function.Consumer;

/** Exactly one transport pixel owner. RfbClient alone parses control-plane metadata. */
interface PixelDataPlane {
    record Commit(boolean published, boolean first, long notifyGeneration) {
        static Commit none() { return new Commit(false, false, 0); }
    }

    void register(EncodingRegistry registry, DecodeContext context);
    void begin() throws IOException;
    default void rectangle(int index) { }
    default void mark(DecodeResult result, FrameUpdateEvidence.Snapshot evidence) { }
    /** Native transactions can report conservative changed-block evidence only after commit. */
    default boolean commitDamageKnown() { return false; }
    Commit commit(FrameUpdateEvidence.Snapshot evidence, Consumer<FrameMetadata> beforePublish) throws IOException;
    void end(boolean parsed);
    long resize(int width, int height) throws IOException;
    boolean requestSnapshot(long generation, OperationIdentity identity);
    boolean deferred();
    default FrameCapture capture(long generation, boolean baseline) { return null; }
    default FrameDelivery delivery(long generation, long output, boolean baseline) {
        return FrameDelivery.of(capture(generation, baseline));
    }
    void updateFinished(long generation, boolean first);
    default void trimBuffers() { }
    void close();
    void readerStopped();
}
