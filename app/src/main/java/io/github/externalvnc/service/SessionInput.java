package io.github.externalvnc.service;

import io.github.externalvnc.common.TrackpadPinchAction;
import io.github.externalvnc.common.TrackpadSettings;
import io.github.externalvnc.common.TrackpadSwipe;

import io.github.externalvnc.common.InputDiagnostics;
import io.github.externalvnc.common.InputDiagnostics.Stage;
import io.github.externalvnc.common.InputSettings;
import io.github.externalvnc.common.InputSource;
import io.github.externalvnc.common.ViewerSettings;
import io.github.externalvnc.domain.ViewerPreferences;
import io.github.externalvnc.domain.DisplayScopeController;
import io.github.externalvnc.domain.RelativePointer;
import io.github.externalvnc.domain.ScrollMotion;
import io.github.externalvnc.domain.RemoteSession;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import java.util.function.LongSupplier;
import java.util.concurrent.TimeUnit;

/** Admits keyboard and pointer commands against the current trusted viewer and viewport. */
public final class SessionInput {
    private final RemoteSession session;
    private final RelativePointer relative = new RelativePointer();
    private final ScrollMotion wheel = new ScrollMotion(), touch = new ScrollMotion();
    private final DisplayScopeController scope;
    private final BooleanSupplier admitted;
    private final Supplier<SessionCursor.Position> cursor;
    private final Supplier<InputDiagnostics> metrics;
    private final LongSupplier clock;
    private final Supplier<InputSettings> settings;
    private long keyboardFenceNs;
    private boolean keyboardFenceSet, keyboardFilterEnabled;

    SessionInput(RemoteSession session, DisplayScopeController scope,
                        BooleanSupplier admitted, Supplier<SessionCursor.Position> cursor,
                        Supplier<InputDiagnostics> metrics, LongSupplier clock, Supplier<InputSettings> settings) {
        this.session = session;
        this.scope = scope;
        this.admitted = admitted;
        this.cursor = cursor;
        this.metrics = metrics;
        this.clock = clock;
        this.settings = settings;
    }

    ViewerSettings changeKeyboardMapping(ViewerPreferences preferences, ViewerSettings active, boolean swap) {
        release();
        var saved = preferences.read();
        preferences.save(saved.withKeyboard(saved.keyboard.withSwap(swap)));
        return active == null ? null : active.withKeyboard(active.keyboard.withSwap(swap));
    }

    ViewerSettings changeTrackpadSettings(ViewerPreferences preferences, ViewerSettings active, TrackpadSettings next) {
        var saved = preferences.read();
        preferences.save(saved.withTrackpad(next));
        return active == null ? null : active.withTrackpad(next);
    }

    ViewerSettings changeInputSettings(ViewerPreferences preferences, ViewerSettings active, InputSettings next) {
        preferences.save(preferences.read().withInput(next));
        return applyInputSettings(active, next);
    }

    ViewerSettings applyInputSettings(ViewerSettings active, InputSettings next) {
        if (active == null || active.input.equals(next)) return active;
        InputSettings previous = active.input;
        applySettings(previous, next);
        return active.withInput(next);
    }

    void applySettings(InputSettings previous, InputSettings input) {
        if (previous.mouseSpeed() != input.mouseSpeed() || previous.touchpadSpeed() != input.touchpadSpeed()
                || previous.pointerAcceleration() != input.pointerAcceleration()) resetMotion();
        if (previous.wheelSpeed() != input.wheelSpeed() || previous.scrollAcceleration() != input.scrollAcceleration())
            resetScroll(false, true);
        if (previous.touchScrollSpeed() != input.touchScrollSpeed()
                || previous.scrollAcceleration() != input.scrollAcceleration() || previous.direction() != input.direction())
            resetScroll(true, true);
    }

    public void captured(InputSource source, int history, long ageMs) {
        InputDiagnostics input = metrics.get();
        if (input != null) input.captured(source, history, ageMs < 0 ? -1 : TimeUnit.MILLISECONDS.toNanos(ageMs));
    }

    public void converted(long durationNs) {
        InputDiagnostics input = metrics.get();
        if (input != null) input.timing(Stage.CONVERSION, durationNs);
    }

    boolean key(int sym, boolean down) { return admit() && session.key(sym, down); }

    boolean keyboardFilterEnabled() { return keyboardFilterEnabled; }

    void setKeyboardFilterEnabled(boolean enabled) {
        if (keyboardFilterEnabled && !enabled) release();
        keyboardFilterEnabled = enabled;
    }

    boolean hardwareKey(int sym, boolean down, boolean repeat, long ageMs) {
        if (!admit() || sym == 0) return false;
        // Compare elapsed intervals, not Android uptime and nanoTime origins.
        // The age describes this edge's eventTime, not getDownTime (which may
        // refer to a different key during chording).
        if (keyboardFenceSet && ageMs > TimeUnit.NANOSECONDS.toMillis(clock.getAsLong() - keyboardFenceNs)) {
            InputDiagnostics diagnostics = metrics.get();
            if (diagnostics != null) diagnostics.count(InputDiagnostics.Event.STALE_HARDWARE_KEY, 1);
            return true;
        }
        return session.hardwareKey(sym, down, repeat);
    }

    public void move(int x, int y) {
        if (!admit()) return;
        scope.recordInteractionCoordinate(x, y);
        session.move(x, y);
    }

    public void relative(InputSource source, float dx, float dy, float density, float areaDp, long timeMs) {
        if (!admit()) return;
        InputDiagnostics diagnostics = metrics.get();
        long start = clock.getAsLong();
        relative.move(source, dx, dy, density, areaDp, session.interactionWidth(), timeMs, settings.get(), (x, y) -> {
            diagnostics.timing(Stage.CONVERSION, clock.getAsLong() - start);
            diagnostics.motion(Math.abs(dx) + Math.abs(dy), Math.abs(x) + Math.abs(y));
            session.moveRelative(x, y);
        });
    }

    public void resetMotion() {
        relative.reset();
        session.resetPointerMotion();
    }

    public void wheel(float ticks, long timeMs) {
        if (!admitAtCursor()) return;
        long start = clock.getAsLong();
        var steps = wheel.wheel(ticks, timeMs, settings.get());
        recordScroll(false, ticks, start);
        sendScroll(false, steps);
    }

    public void touchScroll(float dyDp, boolean direct, long timeMs) {
        if (!admitAtCursor()) return;
        long start = clock.getAsLong();
        var steps = touch.touch(dyDp, timeMs, direct, settings.get());
        recordScroll(true, dyDp, start);
        sendScroll(true, steps);
    }

    public void trackpadSwipe(TrackpadSwipe swipe) {
        if (admit()) session.trackpadSwipe(swipe);
    }

    public void pinchZoom(boolean zoomIn, TrackpadPinchAction action) {
        if (admitAtCursor()) session.pinchZoom(zoomIn, action);
    }

    public void horizontalScroll(float dxDp, long timeMs) {
        if (!admitAtCursor()) return;
        long start = clock.getAsLong();
        var steps = touch.touch(dxDp, timeMs, false, settings.get());
        recordScroll(true, dxDp, start);
        if (steps.reversed()) session.discardScroll(true);
        if (steps.count() != 0) session.horizontalScroll(steps.count() > 0, Math.abs(steps.count()));
    }

    private void recordScroll(boolean touchpad, float raw, long start) {
        InputDiagnostics diagnostics = metrics.get();
        diagnostics.timing(Stage.CONVERSION, clock.getAsLong() - start);
        if (Float.isFinite(raw)) diagnostics.scroll(touchpad, Math.abs(raw));
    }

    private void sendScroll(boolean touchpad, ScrollMotion.Steps steps) {
        if (steps.reversed()) session.discardScroll(touchpad);
        int count = steps.count();
        if (count == 0) return;
        if (touchpad) session.scrollTouchpad(count > 0, Math.abs(count));
        else session.scroll(count > 0, Math.abs(count));
    }

    public void resetScroll(boolean touchpad, boolean discardQueued) {
        (touchpad ? touch : wheel).reset();
        if (discardQueued) session.discardScroll(touchpad);
    }

    public void release() {
        reset();
        session.releaseInput();
    }

    public void focus(boolean focused) {
        if (!focused) reset();
        session.focus(focused);
    }

    public void viewport(int x, int y, int width, int height) {
        scope.setLocalCropActive(width > 0 && height > 0);
        session.viewport(x, y, width, height);
    }

    public void relative(float dx, float dy) { if (admit()) session.moveRelative(dx, dy); }

    void reset() {
        keyboardFenceNs = clock.getAsLong();
        keyboardFenceSet = true;
        resetMotion();
        resetScroll(false, true);
        resetScroll(true, true);
    }

    public void buttons(int mask) {
        if (admitAtCursor()) session.buttons(mask);
    }

    public void click(int button) {
        if (admitAtCursor()) session.click(button);
    }

    public void scroll(boolean up, int steps) {
        if (admitAtCursor()) session.scroll(up, steps);
    }

    private boolean admit() {
        long start = clock.getAsLong();
        boolean accepted = admitted.getAsBoolean();
        InputDiagnostics diagnostics = metrics.get();
        if (diagnostics != null) diagnostics.timing(Stage.ADMISSION, clock.getAsLong() - start);
        return accepted;
    }

    private boolean admitAtCursor() {
        if (!admit()) return false;
        var position = cursor.get();
        scope.recordInteractionCoordinate(position.x(), position.y());
        return true;
    }
}
