package io.github.externalvnc.service;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import io.github.externalvnc.common.FrameCapture;
import io.github.externalvnc.common.FrameDelivery;
import io.github.externalvnc.common.FrameMetadata;
import io.github.externalvnc.common.FramePipelineProgress;
import io.github.externalvnc.common.OperationIdentity;
import io.github.externalvnc.common.OperationIdentity.OperationType;
import io.github.externalvnc.common.SessionMetrics;
import io.github.externalvnc.domain.RemoteSession;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.Test;

public class SessionPresentationTest {
    private static final long NOW = 100;
    private final FramePipelineProgress pipeline = new FramePipelineProgress(2, () -> NOW);
    private final AtomicReference<SessionPresentation.Output> target = new AtomicReference<>();
    private final AtomicBoolean currentFrame = new AtomicBoolean(true);
    private final FrameSyncCoordinator sync = new FrameSyncCoordinator();
    private final SessionPresentation presentation = new SessionPresentation(() -> NOW,
            (delay, wake) -> () -> { }, Runnable::run, Runnable::run,
            new RemoteSession((profile, user, password, auth, events) -> {
                throw new AssertionError("Unexpected transport request");
            }), sync, new SessionMetrics(() -> NOW), pipeline,
            new OperationIdentity.SessionIdentity(1, 2), target::get,
            null, null, (frame, at) -> { }, frame -> currentFrame.get(),
            error -> { throw new AssertionError(error); }, new SessionPresentation.Trace(() -> false, (message, generation) -> { }));

    @Test public void legacySnapshotsRequireTrustedPixelsAndAnActiveOwner() {
        assertFalse(presentation.recordLegacy(null, identity -> true));
        var tainted = FrameMetadata.trusted(2, 1, 1, 10, 20, true, true, true, 0);
        assertFalse(presentation.recordLegacy(tainted, identity -> true));
        assertEquals(0, pipeline.snapshot().publishedSequence());

        pipeline.recordGenerationChanged(1, 15);
        pipeline.recordValidPixelDecoded(20, true, false);
        var frame = presentation.legacyMetadata(1, 2, 8, 4, null);
        assertEquals(20, frame.decodedAtNs());
        var owner = OperationIdentity.of(1, 2, 1, 2, 1, 1, OperationType.LOCAL_SNAPSHOT);
        var snapshot = frame.forSnapshot(owner);
        assertFalse(presentation.recordLegacy(snapshot, identity -> false));
        assertTrue(presentation.recordLegacy(snapshot, owner::equals));
        assertEquals(2, pipeline.snapshot().publishedSequence());
    }

    @Test public void cancelledJavaDeliveryFinishesUnderlyingCaptureExactlyOnce() {
        var count = new java.util.concurrent.atomic.AtomicInteger();
        var applied = new AtomicBoolean(true);
        var capture = new FrameCapture(FrameMetadata.legacy(2, 1, 1, true, NOW),
                8, 4, new int[32], null, accepted -> {
                    applied.set(accepted);
                    count.incrementAndGet();
                });
        var lease = FrameDelivery.of(capture);
        lease.close();
        lease.finish(true);
        assertFalse(applied.get());
        assertEquals(1, count.get());
    }

    @Test public void detachedAndSupersededOutputsCannotConsumePixels() {
        assertNull(presentation.capture());
        var delivery = new FrameDeliveryCoordinator(new SessionService.Observer() {
            @Override public void onState(SessionService.State state) { }
            @Override public void onCursor(int x, int y) { }
            @Override public void onDisplaysChanged() { }
            @Override public void onFrame(SessionService.Frame frame) {
                throw new AssertionError("Retired output applied stale pixels");
            }
        }, Runnable::run, () -> NOW, sync);
        var output = new SessionPresentation.Output(delivery, 1, 1);
        var meta = FrameMetadata.legacy(2, 1, 1, true, NOW);
        var capture = new FrameCapture(meta, 8, 4, new int[32], null, accepted -> { });
        var lease = FrameDelivery.of(capture);
        var batch = new SessionPresentation.Batch(output, lease, delivery.prepare(2, lease));
        target.set(new SessionPresentation.Output(delivery, 2, 1));
        assertFalse(presentation.apply(batch));
        target.set(output);
        currentFrame.set(false);
        assertFalse(presentation.apply(batch));
        assertFalse(presentation.workerRelease(batch));
        var asyncResult = new AtomicReference<Boolean>();
        presentation.applyAsync(batch, Runnable::run, asyncResult::set);
        assertEquals(Boolean.FALSE, asyncResult.get());
        presentation.release(batch, false);
    }
}
