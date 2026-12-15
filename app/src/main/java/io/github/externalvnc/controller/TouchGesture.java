package io.github.externalvnc.controller;

import io.github.externalvnc.common.TrackpadPinchAction;
import io.github.externalvnc.common.TrackpadSwipe;

import io.github.externalvnc.common.DesktopViewport;
import io.github.externalvnc.common.InputSource;

/** One touchscreen gesture. Local coordinates are converted against the image visible at touch-down. */
public final class TouchGesture {
    public interface Input {
        default boolean acceptsInput() { return true; }
        void absolute(int x, int y);
        void relative(InputSource source, float dx, float dy, long timeMs);
        default void resetPointerMotion() { }
        default void captured(InputSource source, int history, long eventTimeMs) { }
        void buttons(int mask);
        void click(int button);
        void wheel(float ticks, long timeMs);
        void touchScroll(float dy, boolean direct, long timeMs);
        default void horizontalScroll(float dx, long timeMs) { }
        default void swipe(TrackpadSwipe swipe) { }
        default void pinchZoom(boolean zoomIn, TrackpadPinchAction action) { }
        default void resetTouchScroll(boolean discardQueued) { }
    }

    private enum Phase { IDLE, TAP, MOVE, DRAG, HELD, TWO_FINGERS, SCROLLING, FINISHING }
    private final Input input;
    private final float slop;
    private Phase phase = Phase.IDLE;
    private DesktopViewport viewport;
    private boolean direct, twoFingerTap;
    private float startX, startY, lastX, lastY;

    public TouchGesture(Input input, float slop) {
        this.input = input;
        this.slop = slop;
    }

    public boolean down(float x, float y, boolean direct, DesktopViewport viewport) {
        cancel();
        if (direct && !viewport.contains(x, y)) return false;
        input.resetPointerMotion();
        this.direct = direct;
        this.viewport = viewport;
        startX = lastX = x;
        startY = lastY = y;
        phase = Phase.TAP;
        return true;
    }

    private void point(float x, float y) {
        input.absolute(viewport.remoteX(x), viewport.remoteY(y));
    }

    public void move(float x, float y) { move(x, y, 0); }

    void move(float x, float y, long timeMs) {
        if (phase != Phase.TAP && phase != Phase.MOVE && phase != Phase.DRAG) return;
        if (phase == Phase.TAP && Math.hypot(x - startX, y - startY) > slop) {
            if (direct) {
                point(startX, startY);
                input.buttons(1);
                phase = Phase.DRAG;
            } else phase = Phase.MOVE;
        }
        if (direct) {
            if (phase == Phase.DRAG) point(x, y);
        } else if (x != lastX || y != lastY) input.relative(InputSource.TOUCHPAD, x - lastX, y - lastY, timeMs);
        lastX = x;
        lastY = y;
    }

    public boolean longPress() {
        if (phase != Phase.TAP) return false;
        if (direct) {
            point(startX, startY);
            input.click(4);
            phase = Phase.HELD;
        } else {
            input.buttons(1);
            phase = Phase.DRAG;
        }
        return true;
    }

    public void secondFinger(float centerX, float centerY) {
        if (phase == Phase.IDLE || phase == Phase.FINISHING) return;
        if (phase == Phase.DRAG) input.buttons(0);
        input.resetPointerMotion();
        if (direct) point(lastX, lastY);
        twoFingerTap = !direct && phase == Phase.TAP;
        phase = Phase.TWO_FINGERS;
        startX = centerX;
        startY = lastY = centerY;
        input.resetTouchScroll(true);
    }

    public void scrollTo(float centerX, float centerY) { scrollTo(centerX, centerY, 0); }

    void scrollTo(float centerX, float centerY, long timeMs) {
        if (phase == Phase.TWO_FINGERS) {
            if (Math.hypot(centerX - startX, centerY - startY) > slop) twoFingerTap = false;
            if (Math.abs(centerY - startY) <= slop) return;
            phase = Phase.SCROLLING;
        }
        if (phase != Phase.SCROLLING) return;
        float dy = centerY - lastY;
        lastY = centerY;
        if (dy != 0f) input.touchScroll(dy, direct, timeMs);
    }

    public void fingerLifted() {
        if (phase == Phase.TWO_FINGERS || phase == Phase.SCROLLING) {
            input.resetTouchScroll(false);
            phase = Phase.FINISHING;
        }
    }

    public void up(float x, float y, long durationMs) {
        if (finish(x, y, durationMs)) input.click(1);
    }

    boolean finish(float x, float y, long durationMs) { return finish(x, y, durationMs, 0); }

    boolean finish(float x, float y, long durationMs, long timeMs) {
        if (phase == Phase.TAP || phase == Phase.DRAG || phase == Phase.MOVE) move(x, y, timeMs);
        boolean primary = phase == Phase.TAP && (direct || durationMs < 300);
        if (primary && direct) point(x, y);
        if (phase == Phase.FINISHING && twoFingerTap && durationMs < 300) input.click(4);
        if (phase == Phase.SCROLLING) input.resetTouchScroll(false);
        clear();
        return primary;
    }

    public void cancel() {
        if (phase == Phase.TWO_FINGERS || phase == Phase.SCROLLING || phase == Phase.FINISHING)
            input.resetTouchScroll(true);
        clear();
    }

    private void clear() {
        if (phase == Phase.DRAG) input.buttons(0);
        phase = Phase.IDLE;
        viewport = null;
        twoFingerTap = false;
    }
}
