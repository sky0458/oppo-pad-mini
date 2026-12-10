package io.github.externalvnc.service;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import io.github.externalvnc.common.FrameMetadata;
import io.github.externalvnc.common.FramePipelineProgress;
import io.github.externalvnc.common.FrameRegion;
import io.github.externalvnc.common.SessionMetrics;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;
import org.junit.Test;

public class FrameDeliveryCoordinatorTest {
    @Test public void geometryDoesNotPromoteSparseOverlapsToCompleteFrames() {
        assertFalse(FrameDeliveryCoordinator.isFullScreenRegions(List.of(rect(0, 0, 4, 4)), 0, 4));
        assertFalse(FrameDeliveryCoordinator.isFullScreenRegions(List.of(rect(0, 0, 4, 4)), 4, 0));
        assertFalse(FrameDeliveryCoordinator.isFullScreenRegions(List.of(), 4, 4));
        assertFalse(FrameDeliveryCoordinator.isFullScreenRegions(List.of(rect(0, 1, 4, 4)), 4, 4));
        assertFalse(FrameDeliveryCoordinator.isFullScreenRegions(List.of(rect(0, 0, 4, 2),
                rect(0, 0, 4, 2), rect(0, 0, 0, 4), rect(0, 4, 4, 2)), 4, 4));
        assertFalse(FrameDeliveryCoordinator.isFullScreenRegions(List.of(rect(0, 0, 2, 4),
                rect(0, 0, 2, 4), rect(5, 0, 3, 4), rect(1, 0, 3, 0)), 4, 4));
        assertTrue(FrameDeliveryCoordinator.isFullScreenRegions(List.of(rect(-2, 0, 4, 4),
                rect(2, 0, 3, 4), rect(5, 0, 3, 4), rect(1, 0, 3, 0)), 4, 4));
    }

    @Test public void coalescedFullSnapshotCannotInheritEncodingEvidenceFromDroppedPatch() {
        var fixture = new Output();
        fixture.sync.onFrameApplied(1, 1, true, 1);
        fixture.enqueue(meta(1, 2, true, false, true, 0), null, new int[16], true);
        fixture.flush();
        fixture.delivered.clear();

        var changed = List.of(rect(1, 1, 1, 1));
        fixture.enqueue(meta(1, 3, true, false, true, 71), changed, new int[16], false);
        fixture.enqueue(meta(1, 3, true, false, true, 71), changed, new int[16], false);
        fixture.enqueue(meta(1, 4, true, true, true, 71), changed, new int[16], false);
        fixture.enqueue(meta(2, 5, true, false, true, 71), changed, new int[16], false);
        int[] complete = new int[16];
        fixture.enqueue(meta(1, 6, true, false, false, 0), null, complete, true);
        fixture.flush();
        assertEquals(1, fixture.delivered.size());
        var snapshot = fixture.delivered.get(0);
        assertEquals(6, snapshot.sequence);
        assertSame(complete, snapshot.pixels);
        assertNull(snapshot.regions);
        assertFalse(snapshot.pixelUpdateObserved);
        assertEquals(0L, snapshot.encodingObservationGeneration);
    }

    @Test public void overloadKeepsOneCompleteBaselineAndOldOutputRejectsQueuedDelta() {
        var fixture = new Output();
        fixture.sync.onFrameApplied(1, 1, true, 1);
        var full = rect(0, 0, 4, 4);
        fixture.enqueue(meta(1, 2, true, false, true, 0), List.of(full), new int[16], false);
        fixture.flush();
        assertSame(full.argb, fixture.delivered.get(0).pixels);
        fixture.delivered.clear();
        for (long sequence = 3; sequence <= 7; sequence++) {
            fixture.enqueue(meta(1, sequence, true, false, true, 0), List.of(rect(0, 0, 1, 1)), new int[16], false);
        }
        assertEquals(1, fixture.ui.size());
        fixture.flush();
        assertEquals(1, fixture.delivered.size());
        assertEquals(7, fixture.delivered.get(0).sequence);
        assertTrue(fixture.delivered.get(0).completeBaseline);
        fixture.delivered.clear();

        fixture.accepts = ignored -> false;
        fixture.enqueue(meta(1, 8, true, false, true, 0), List.of(rect(0, 0, 1, 1)), new int[16], false);
        fixture.flush();
        assertTrue(fixture.delivered.isEmpty());
    }

    @Test public void outputRebindWaitsForTrustedCompletePixelsAndIgnoresRetiredEpoch() {
        var fixture = new Output();
        fixture.sync.enterManualRenderRecovery(false);
        var patch = List.of(rect(0, 0, 1, 1));
        fixture.enqueue(null, patch, null, false);
        fixture.enqueue(meta(1, 2, false, false, true, 0), patch, null, false);
        fixture.enqueue(meta(1, 3, true, false, true, 0), patch, null, false);
        fixture.enqueue(meta(1, 4, true, false, true, 0), patch, new int[8], false);
        assertTrue(fixture.ui.isEmpty());
        fixture.enqueue(meta(1, 5, true, false, true, 0), patch, new int[16], false);
        assertEquals(1, fixture.ui.size());
        fixture.live = false;
        fixture.enqueue(meta(1, 6, true, false, true, 0), patch, new int[16], false);
        fixture.flush();
        assertTrue(fixture.delivered.isEmpty());
    }

    private static FrameRegion rect(int x, int y, int w, int h) {
        return new FrameRegion(x, y, w, h, new int[w * h]);
    }

    private static FrameMetadata meta(long gen, long seq, boolean complete, boolean tainted,
                                      boolean pixels, long observation) {
        return new FrameMetadata(1, gen, seq, 1, 1, complete, tainted, pixels, observation);
    }

    private static final class Output implements SessionService.Observer {
        final ArrayDeque<Runnable> ui = new ArrayDeque<>();
        final List<SessionService.Frame> delivered = new ArrayList<>();
        final FrameSyncCoordinator sync = new FrameSyncCoordinator();
        final FrameDeliveryCoordinator frames = new FrameDeliveryCoordinator(this, ui::add, () -> 1, sync);
        final SessionMetrics metrics = new SessionMetrics(() -> 1);
        final FramePipelineProgress progress = new FramePipelineProgress(1, () -> 1);
        boolean live = true;
        Predicate<SessionService.Frame> accepts = frame -> true;

        void enqueue(FrameMetadata meta, List<FrameRegion> regions, int[] pixels, boolean owned) {
            frames.enqueue(1, 1, meta, 4, 4, regions, pixels, owned, metrics, progress, () -> live, accepts);
        }

        void flush() { while (!ui.isEmpty()) ui.remove().run(); }
        @Override public void onState(SessionService.State state) { }
        @Override public void onFrame(SessionService.Frame frame) { delivered.add(frame); }
        @Override public void onCursor(int x, int y) { }
        @Override public void onDisplaysChanged() { }
    }
}
