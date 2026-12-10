package io.github.externalvnc.service;

import io.github.externalvnc.common.InputDiagnostics;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.Test;
import static org.junit.Assert.*;

public class SessionCursorTest {
    private static final class Output implements SessionService.Observer {
        final List<SessionCursor.Position> positions = new ArrayList<>();
        @Override public void onState(SessionService.State state) { }
        @Override public void onFrame(SessionService.Frame frame) { }
        @Override public void onDisplaysChanged() { }
        @Override public void onCursor(int x, int y) {
            positions.add(new SessionCursor.Position(x, y));
        }
    }

    @Test public void rebindDoesNotConsumeQueuedMoveOrRecordItsAge() {
        AtomicLong clock = new AtomicLong(1);
        var metrics = new InputDiagnostics(clock::get);
        ArrayDeque<Runnable> ui = new ArrayDeque<>();
        var observer = new Output();
        var cursor = new SessionCursor(ui::add, () -> observer, metrics, clock::get);
        cursor.publishCurrent();
        assertEquals(List.of(new SessionCursor.Position(0, 0)), observer.positions);
        assertTrue(metrics.summary().contains("CURSOR_CALLBACKP95Ms=-1"));
        cursor.move(3, 4);
        clock.addAndGet(2_000_000);
        cursor.publishCurrent();
        assertTrue(metrics.summary().contains("CURSOR_CALLBACKP95Ms=-1"));
        cursor.move(5, 6);
        assertEquals(1, ui.size());
        ui.remove().run();
        assertEquals(new SessionCursor.Position(5, 6), observer.positions.get(2));
        assertTrue(metrics.summary().contains("CURSOR_CALLBACKP95Ms=2"));
        assertEquals(new SessionCursor.Position(5, 6), cursor.position());
    }

    @Test public void detachedOutputDoesNotRecordAnUnobservedCallback() {
        AtomicLong clock = new AtomicLong(1);
        var metrics = new InputDiagnostics(clock::get);
        ArrayDeque<Runnable> ui = new ArrayDeque<>();
        var observer = new AtomicReference<SessionService.Observer>(new Output());
        var cursor = new SessionCursor(ui::add, observer::get, metrics, clock::get);
        cursor.move(1, 2);
        observer.set(null);
        cursor.publishCurrent();
        ui.remove().run();
        cursor.move(3, 4);
        assertTrue(ui.isEmpty());
        assertTrue(metrics.summary().contains("CURSOR_CALLBACKP95Ms=-1"));
    }
}
