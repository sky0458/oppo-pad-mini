package io.github.externalvnc.common;

import java.util.List;
import java.util.function.Consumer;

/** An isolated batch borrowed for synchronous application on one output. Finish exactly once. */
public record FrameCapture(FrameMetadata metadata, int width, int height, int[] pixels,
                           List<FrameRegion> regions, Consumer<Boolean> completion) {
    public void finish(boolean applied) {
        completion.accept(applied);
    }
}
