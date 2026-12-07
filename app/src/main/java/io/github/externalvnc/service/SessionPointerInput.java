package io.github.externalvnc.service;

import io.github.externalvnc.common.InputSettings;
import io.github.externalvnc.common.InputSource;
import io.github.externalvnc.domain.DisplayScopeController;
import io.github.externalvnc.domain.RelativePointer;
import io.github.externalvnc.domain.ScrollMotion;
import io.github.externalvnc.domain.RemoteSession;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/** Routes pointer input for the trusted viewport and records the last interaction position. */
final class SessionPointerInput {
    private final RemoteSession session;
    private final RelativePointer relative = new RelativePointer();
    private final ScrollMotion wheel = new ScrollMotion(), touch = new ScrollMotion();
    private final DisplayScopeController scope;
    private final BooleanSupplier admitted;
    private final Supplier<SessionCursor.Position> cursor;

    SessionPointerInput(RemoteSession session, DisplayScopeController scope,
                        BooleanSupplier admitted, Supplier<SessionCursor.Position> cursor) {
        this.session = session;
        this.scope = scope;
        this.admitted = admitted;
        this.cursor = cursor;
    }

    void move(int x, int y) {
        if (!admitted.getAsBoolean()) return;
        scope.recordInteractionCoordinate(x, y);
        session.move(x, y);
    }

    void relative(InputSource source, float dx, float dy, float density, float areaDp, long timeMs, InputSettings input) {
        if (admitted.getAsBoolean()) relative.move(source, dx, dy, density, areaDp, timeMs, input, session::moveRelative);
    }

    void resetMotion() {
        relative.reset();
        session.resetPointerMotion();
    }

    void wheel(float ticks, long timeMs, InputSettings input) {
        if (admitAtCursor()) sendScroll(false, wheel.wheel(ticks, timeMs, input));
    }

    void touchScroll(float dyDp, boolean direct, long timeMs, InputSettings input) {
        if (admitAtCursor()) sendScroll(true, touch.touch(dyDp, timeMs, direct, input));
    }

    private void sendScroll(boolean touchpad, ScrollMotion.Steps steps) {
        if (steps.reversed()) session.discardScroll(touchpad);
        int count = steps.count();
        if (count == 0) return;
        if (touchpad) session.scrollTouchpad(count > 0, Math.abs(count));
        else session.scroll(count > 0, Math.abs(count));
    }

    void resetScroll(boolean touchpad, boolean discardQueued) {
        (touchpad ? touch : wheel).reset();
        if (discardQueued) session.discardScroll(touchpad);
    }

    void reset() {
        resetMotion();
        resetScroll(false, true);
        resetScroll(true, true);
    }

    void buttons(int mask) {
        if (admitAtCursor()) session.buttons(mask);
    }

    void click(int button) {
        if (admitAtCursor()) session.click(button);
    }

    void scroll(boolean up, int steps) {
        if (admitAtCursor()) session.scroll(up, steps);
    }

    void scrollTouchpad(boolean up, int steps) {
        if (admitAtCursor()) session.scrollTouchpad(up, steps);
    }

    private boolean admitAtCursor() {
        if (!admitted.getAsBoolean()) return false;
        var position = cursor.get();
        scope.recordInteractionCoordinate(position.x(), position.y());
        return true;
    }
}
