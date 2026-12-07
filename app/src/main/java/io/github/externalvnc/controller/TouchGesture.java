package io.github.externalvnc.controller;

import io.github.externalvnc.common.DesktopViewport;
import io.github.externalvnc.common.InputSource;
import io.github.externalvnc.common.TouchScrollDirection;
import io.github.externalvnc.common.ViewerSettings;

/** One touchscreen gesture. Local coordinates are converted against the image visible at touch-down. */
public final class TouchGesture {
    public interface Input {
        void absolute(int x, int y);
        void relative(InputSource source, float dx, float dy, long timeMs);
        default void resetPointerMotion() { }
        void buttons(int mask);
        void click(int button);
        void scroll(boolean up, int steps);
        default void scrollTouchpad(boolean up, int steps) { scroll(up, steps); }
    }

    private enum Phase { IDLE, TAP, MOVE, DRAG, HELD, TWO_FINGERS, SCROLLING, FINISHING }
    private final Input input;
    private final float slop;
    private Phase phase = Phase.IDLE;
    private DesktopViewport viewport;
    private boolean direct, twoFingerTap;
    private float startX, startY, lastX, lastY, wheel;
    private float scrollSpeed = ViewerSettings.DEFAULT_TOUCH_SCROLL_SPEED;
    private TouchScrollDirection scrollDirection = TouchScrollDirection.NATURAL;

    public TouchGesture(Input input, float slop) {
        this.input = input;
        this.slop = slop;
    }

    public void setScrollSpeed(float speed) { scrollSpeed = speed; }

    void setScrollDirection(TouchScrollDirection direction) {
        if (direction == scrollDirection) return;
        scrollDirection = direction;
        wheel = 0;
        if (phase == Phase.TWO_FINGERS) startY = lastY;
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
        wheel = 0;
    }

    public void scrollTo(float centerX, float centerY) {
        if (phase == Phase.TWO_FINGERS) {
            if (Math.hypot(centerX - startX, centerY - startY) > slop) twoFingerTap = false;
            if (Math.abs(centerY - startY) <= slop) return;
            phase = Phase.SCROLLING;
        }
        if (phase != Phase.SCROLLING) return;
        wheel += centerY - lastY;
        lastY = centerY;
        float threshold = 30f / scrollSpeed;
        int steps = Math.min(8, (int) (Math.abs(wheel) / threshold));
        if (steps > 0) {
            boolean up = wheel < 0;
            if (direct) input.scroll(up, steps);
            else input.scrollTouchpad(scrollDirection == TouchScrollDirection.NATURAL ? !up : up, steps);
            wheel -= Math.copySign(steps * threshold, wheel);
        }
    }

    public void fingerLifted() {
        if (phase == Phase.TWO_FINGERS || phase == Phase.SCROLLING) phase = Phase.FINISHING;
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
        cancel();
        return primary;
    }

    public void cancel() {
        if (phase == Phase.DRAG) input.buttons(0);
        phase = Phase.IDLE;
        viewport = null;
        twoFingerTap = false;
    }
}
