package io.github.externalvnc.common;

import java.util.concurrent.atomic.AtomicLong;
import org.junit.Test;
import static org.junit.Assert.*;

public class SessionMetricsTest {
    @Test public void separatesWireBytesPixelUpdatesApplicationAndDistinctDraws() {
        AtomicLong clock = new AtomicLong();
        SessionMetrics metrics = new SessionMetrics(clock::get);
        metrics.read(600);
        metrics.written(30);
        metrics.requested(false);
        metrics.received(4_000_000, -1, 150);
        metrics.applied(1_000_000);
        metrics.drawn(1, 2);
        metrics.drawn(1, 2); // Repaint or cursor invalidation.
        metrics.drawn(1, 1); // Superseded frame.
        clock.set(SessionMetrics.WINDOW_NS);
        SessionMetrics.Sample sample = metrics.snapshot(true);
        assertEquals(600, sample.rxBytes());
        assertEquals(30, sample.txBytes());
        assertEquals(.5f, sample.receiveFps(), 0f);
        assertEquals(.5f, sample.applyFps(), 0f);
        assertEquals(.5f, sample.drawFps(), 0f);
        assertEquals(100, sample.dirtyPercent());
        assertEquals(-1, sample.firstByteP90Ms());
        assertEquals(-1, sample.decodeP90Ms());
        clock.set(25_000_000_000L);
        assertEquals(0, metrics.snapshot(false).rxBytes());
    }

    @Test public void completedWindowRetainsQueuePressureAfterTheMainThreadCatchesUp() {
        AtomicLong clock = new AtomicLong();
        SessionMetrics metrics = new SessionMetrics(clock::get);
        metrics.renderQueue(3, clock.get());
        clock.set(800_000_000);
        metrics.renderQueue(0, 0);
        clock.set(SessionMetrics.WINDOW_NS);
        SessionMetrics.Sample sample = metrics.snapshot(true);
        assertEquals(0, sample.renderDepth());
        assertEquals(3, sample.renderPeak());
        assertEquals(800, sample.peakRenderAgeMs());
    }
}
