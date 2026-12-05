package io.github.externalvnc.repo.manager.rfb;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import io.github.externalvnc.common.BusinessException;
import io.github.externalvnc.common.DesktopEvents;
import io.github.externalvnc.common.LogLevel;
import io.github.externalvnc.common.OperationIdentity.SessionIdentity;
import io.github.externalvnc.common.RemoteDisplay;
import io.github.externalvnc.common.RemoteResolution.Phase;
import io.github.externalvnc.common.RemoteResolution.Size;
import io.github.externalvnc.repo.manager.rfb.AppleDisplayProtocol.ExtendedDesktopSizePayload;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.Test;

public class RfbResolutionTest {
    private static final int WIDTH = 16, HEIGHT = 12;
    private static final int NEXT_WIDTH = 20, NEXT_HEIGHT = 18;
    private static final int SCREEN = 42, FLAGS = 7;
    private final Observer events = new Observer();
    private final AtomicBoolean verified = new AtomicBoolean(true);
    private final RfbResolution adapter = new RfbResolution(new SessionIdentity(3, 5), events, verified::get);

    @Test public void advertisedGeometryAloneDoesNotAuthorizeChangingTheServer() {
        verified.set(false);
        assertEquals(Phase.UNAVAILABLE, adapter.status().phase());
        assertNull(adapter.restorable(1));
        announce(1, WIDTH, HEIGHT);
        assertFalse(adapter.supported());
        assertEquals(Phase.UNVERIFIED, adapter.status().phase());
        assertNull(adapter.queue(1, WIDTH, HEIGHT, NEXT_WIDTH, NEXT_HEIGHT, 1));
        assertTrue(adapter.status().verifiedModes().isEmpty());
        assertTrue(events.support.isEmpty());
        verified.set(true);
        assertTrue(adapter.supported());
        adapter.independentGeometry(2);
        assertFalse(adapter.supported());
        assertEquals(Phase.UNAVAILABLE, adapter.status().phase());
    }

    @Test public void unavailableScreenAndInvalidShapeNeverReachTheWriter() {
        announce(1, WIDTH, HEIGHT);
        for (int[] invalid : new int[][]{{0, 1}, {1, 0}, {65536, 1}, {1, 65536}, {4096, 4097}}) {
            assertNull(adapter.queue(1, WIDTH, HEIGHT, invalid[0], invalid[1], 1));
        }
        assertNull(adapter.queue(2, WIDTH, HEIGHT, NEXT_WIDTH, NEXT_HEIGHT, 1));
        adapter.response(0, 0, new ExtendedDesktopSizePayload(1, SCREEN, FLAGS, List.of()),
                WIDTH, HEIGHT, 1, 2);
        assertFalse(adapter.supported());
        assertEquals(List.of(true, false), events.support);
        assertNull(adapter.queue(1, WIDTH, HEIGHT, NEXT_WIDTH, NEXT_HEIGHT, 3));
    }

    @Test public void requestedLayoutNeedsAFullApplyAndIndependentLayoutClearsRestore() {
        announce(1, WIDTH, HEIGHT);
        announce(1, WIDTH, HEIGHT); // Repeated metadata retains the same binding and capability.
        var resize = requireCommand(1);
        assertEquals(SCREEN, resize.screen());
        assertEquals(FLAGS, resize.flags());
        adapter.onEnqueued(resize, true);
        assertTrue(adapter.claim(resize, 1, 2));
        assertFalse(adapter.flushed(resize, 3));
        adapter.response(1, 0, layout(1, SCREEN, FLAGS, 0, NEXT_WIDTH, NEXT_HEIGHT),
                NEXT_WIDTH, NEXT_HEIGHT, 2, 4);
        adapter.applied(1, NEXT_WIDTH, NEXT_HEIGHT);
        assertEquals(Phase.WAITING_BASELINE, adapter.status().phase());
        adapter.applied(2, NEXT_WIDTH, NEXT_HEIGHT);
        assertEquals(Phase.EFFECTIVE, adapter.status().phase());
        assertEquals(new Size(WIDTH, HEIGHT), adapter.restorable(2));

        adapter.response(2, 0, layout(1, SCREEN, FLAGS, 1, NEXT_WIDTH, NEXT_HEIGHT),
                NEXT_WIDTH, NEXT_HEIGHT, 2, 5);
        assertEquals(Phase.IDLE, adapter.status().phase());
        assertNull(adapter.restorable(2));
        adapter.response(0, 0, layout(1, SCREEN, FLAGS + 1, 1, NEXT_WIDTH, NEXT_HEIGHT),
                NEXT_WIDTH, NEXT_HEIGHT, 2, 6);
        adapter.response(0, 0, layout(1, SCREEN + 1, FLAGS + 1, 1, NEXT_WIDTH, NEXT_HEIGHT),
                NEXT_WIDTH, NEXT_HEIGHT, 2, 7);
        adapter.response(0, 0, layout(2, SCREEN + 1, FLAGS + 1, 1, NEXT_WIDTH, NEXT_HEIGHT),
                NEXT_WIDTH, NEXT_HEIGHT, 2, 8);
        assertFalse(adapter.supported());
        assertEquals(List.of(true, false), events.support);
    }

    @Test public void queueAndSendExpiryExposeDistinctResultsAndCallbacks() {
        announce(1, WIDTH, HEIGHT);
        var rejected = requireCommand(1);
        adapter.onEnqueued(rejected, false);
        assertEquals(Phase.REJECTED, adapter.status().phase());
        assertFalse(adapter.claim(rejected, 1, 2));
        int changes = events.statusChanges;
        assertFalse(adapter.expire(3));
        assertEquals(changes, events.statusChanges);

        var pending = requireCommand(1);
        assertTrue(adapter.claim(pending, 1, 4));
        assertTrue(adapter.expire(TimeUnit.SECONDS.toNanos(6)));
        assertEquals(Phase.UNCONFIRMED, adapter.status().phase());
        assertEquals(changes + 1, events.statusChanges);
    }

    private void announce(long generation, int width, int height) {
        adapter.response(0, 0, layout(1, SCREEN, FLAGS, 0, width, height), width, height, generation, 1);
    }

    private ResolutionController.Command requireCommand(long generation) {
        var command = adapter.queue(generation, WIDTH, HEIGHT, NEXT_WIDTH, NEXT_HEIGHT, 1);
        assertNotNull(command);
        return command;
    }

    private static ExtendedDesktopSizePayload layout(int count, int id, int flags, int x, int w, int h) {
        return new ExtendedDesktopSizePayload(count, id, flags, List.of(new RemoteDisplay(id, x, 0, w, h, true)));
    }

    private static final class Observer implements DesktopEvents {
        final List<Boolean> support = new ArrayList<>();
        int statusChanges;
        @Override public void onConnected(String desktop, int w, int h) { }
        @Override public void onFrame(int w, int h, int[] pixels) { }
        @Override public void onError(BusinessException error) { }
        @Override public void onDisconnected() { }
        @Override public void onDiagnostic(LogLevel level, String message) { }
        @Override public void onResolutionChanged() { statusChanges++; }
        @Override public void onResizeCapabilityChanged(boolean supported) { support.add(supported); }
    }
}
