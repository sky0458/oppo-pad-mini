package io.github.externalvnc.controller;

import io.github.externalvnc.common.InputSource;
import io.github.externalvnc.common.TrackpadPinchAction;
import io.github.externalvnc.common.TrackpadSettings;
import io.github.externalvnc.common.TrackpadSwipe;
import io.github.externalvnc.common.TrackpadThreeFingerAction;

/** One owner per contact sequence. Coordinates and slop are in local pixels. */
final class AppleTrackpad {
    private enum Phase { IDLE, TAP, MOVE, DRAG, PAIR, SCROLL, PINCH, SWIPE, IGNORE }
    private static final int TAP_MS = 280;
    private static final int COAST_GAP_MS = 64;
    private static final int MAX_PINCH_STEPS = 4;
    private final TouchGesture.Input input;
    private final float slop, density;
    private final int doubleTapMs;
    private TrackpadSettings config = TrackpadSettings.DEFAULT;
    private Phase phase = Phase.IDLE;
    private long downAt, previousAt, lastTapAt = -1;
    private float startX, startY, lastX, lastY, lastTapX, lastTapY, span, pinchAnchor;
    private boolean secondary, horizontal;
    private float velocity;
    private long coastAt, coastStart;

    AppleTrackpad(TouchGesture.Input input, float slop, float density, int doubleTapMs) {
        this.input = input;
        this.slop = slop;
        this.density = density;
        this.doubleTapMs = doubleTapMs;
    }

    void setConfig(TrackpadSettings next) {
        TrackpadSettings resolved = next == null ? TrackpadSettings.DEFAULT : next;
        if (resolved.equals(config)) return;
        cancel();
        config = resolved;
    }

    void down(float x, float y, long time) {
        boolean doubleTap = lastTapAt >= 0 && time >= lastTapAt && time - lastTapAt <= doubleTapMs
                && Math.hypot(x - lastTapX, y - lastTapY) <= 32 * density;
        cancel();
        input.resetPointerMotion();
        downAt = time;
        anchor(x, y, time);
        phase = doubleTap ? Phase.DRAG : Phase.TAP;
        if (doubleTap) input.buttons(1);
    }

    private void anchor(float x, float y, long time) {
        startX = lastX = x;
        startY = lastY = y;
        previousAt = time;
    }

    void add(int fingers, float x, float y, float distance, long time) {
        if (phase == Phase.IDLE || phase == Phase.IGNORE) return;
        secondary = fingers == 2 && phase == Phase.TAP;
        if (phase == Phase.DRAG) input.buttons(0);
        input.resetPointerMotion();
        input.resetTouchScroll(true);
        velocity = 0;
        span = distance;
        anchor(x, y, time);
        phase = switch (fingers) {
            case 2 -> Phase.PAIR;
            case 3 -> config.threeFinger() == TrackpadThreeFingerAction.DISABLED ? Phase.IGNORE : Phase.SWIPE;
            default -> Phase.IGNORE;
        };
    }

    void move(float x, float y, float distance, long time) {
        switch (phase) {
            case TAP, MOVE, DRAG -> pointer(x, y, time);
            case PAIR, SCROLL -> pair(x, y, distance, time);
            case PINCH -> pinch(distance);
            case SWIPE -> swipe(x - startX, y - startY);
            default -> { }
        }
    }

    private void pointer(float x, float y, long time) {
        if (phase == Phase.TAP) {
            if (Math.hypot(x - startX, y - startY) <= slop) return;
            phase = Phase.MOVE;
        }
        if (x != lastX || y != lastY) {
            input.relative(InputSource.TOUCHPAD, x - lastX, y - lastY, time);
        }
        lastX = x;
        lastY = y;
    }

    private void pair(float x, float y, float distance, long time) {
        float dx = x - startX, dy = y - startY;
        double travel = Math.hypot(dx, dy);
        if (Math.abs(distance - span) > Math.max(slop, travel * .75)) {
            secondary = false;
            velocity = 0;
            input.resetTouchScroll(true);
            if (config.pinch() == TrackpadPinchAction.NONE) {
                phase = Phase.IGNORE;
                return;
            }
            phase = Phase.PINCH;
            pinchAnchor = span;
            pinch(distance);
            return;
        }
        if (phase == Phase.PAIR) {
            if (travel <= slop) return;
            secondary = false;
            horizontal = Math.abs(dx) > Math.abs(dy);
            phase = Phase.SCROLL;
        }
        scrollMove(x, y, time);
    }

    private void scrollMove(float x, float y, long time) {
        float delta = horizontal ? x - lastX : y - lastY;
        if (delta == 0) return;
        long elapsed = time - previousAt;
        if (delta * velocity < 0 || elapsed > 80) velocity = 0;
        if (elapsed > 0 && elapsed <= 80) {
            velocity = .45f * velocity + .55f * delta / elapsed;
        }
        scroll(delta, time);
        previousAt = time;
        lastX = x;
        lastY = y;
    }

    private void scroll(float delta, long time) {
        if (horizontal) input.horizontalScroll(delta, time);
        else input.touchScroll(delta, false, time);
    }

    private void pinch(float distance) {
        if (config.pinch() == TrackpadPinchAction.NONE) {
            phase = Phase.IGNORE;
            return;
        }
        float step = Math.max(slop, 28f * density);
        float delta = distance - pinchAnchor;
        int steps = Math.min(MAX_PINCH_STEPS, (int) (Math.abs(delta) / step));
        if (steps <= 0) return;
        boolean zoomIn = delta > 0;
        for (int i = 0; i < steps; i++) input.pinchZoom(zoomIn, config.pinch());
        pinchAnchor += (zoomIn ? steps : -steps) * step;
    }

    private void swipe(float dx, float dy) {
        if (config.threeFinger() == TrackpadThreeFingerAction.DISABLED) {
            phase = Phase.IGNORE;
            return;
        }
        float ax = Math.abs(dx), ay = Math.abs(dy);
        if (Math.max(ax, ay) < 48 * density || Math.max(ax, ay) < 1.35f * Math.min(ax, ay)) return;
        phase = Phase.IGNORE;
        input.swipe(resolveSwipe(dx, dy, ax > ay));
    }

    private TrackpadSwipe resolveSwipe(float dx, float dy, boolean horizontal) {
        if (!horizontal) return dy < 0 ? TrackpadSwipe.MISSION_CONTROL : TrackpadSwipe.APP_WINDOWS;
        if (config.threeFinger() == TrackpadThreeFingerAction.NAVIGATION) {
            return dx < 0 ? TrackpadSwipe.NAV_FORWARD : TrackpadSwipe.NAV_BACK;
        }
        return dx < 0 ? TrackpadSwipe.NEXT_SPACE : TrackpadSwipe.PREVIOUS_SPACE;
    }

    void lift(boolean last, long time) {
        if (!last) {
            if (phase == Phase.SCROLL && time - previousAt <= COAST_GAP_MS) {
                velocity = Math.max(-2 * density, Math.min(2 * density, velocity));
                coastStart = coastAt = time;
            } else velocity = 0;
            phase = Phase.IGNORE;
            return;
        }
        if (phase == Phase.DRAG) input.buttons(0);
        if (time - downAt < TAP_MS) {
            if (phase == Phase.TAP) {
                input.click(1);
                lastTapAt = time;
                lastTapX = lastX;
                lastTapY = lastY;
            } else if (secondary) input.click(4);
        }
        if (time - previousAt > COAST_GAP_MS) velocity = 0;
        phase = Phase.IDLE;
        secondary = false;
        if (!coasting()) input.resetTouchScroll(false);
    }

    boolean coasting() {
        return phase == Phase.IDLE && Math.abs(velocity) >= .035f * density;
    }

    boolean tick(long time) {
        if (!coasting()) return false;
        long dt = time - coastAt;
        if (dt <= 0) return true;
        if (dt > COAST_GAP_MS) {
            cancel();
            return false;
        }
        if (time - coastStart > 700) velocity = 0;
        if (velocity != 0) {
            double decay = Math.exp(-dt / 145.0);
            scroll((float) (velocity * 145 * (1 - decay)), time);
            velocity *= (float) decay;
        }
        coastAt = time;
        if (coasting()) return true;
        velocity = 0;
        input.resetTouchScroll(false);
        return false;
    }

    void cancel() {
        if (phase == Phase.DRAG) input.buttons(0);
        // The writer may still hold wheel steps after local inertia ended.
        input.resetTouchScroll(true);
        velocity = 0;
        lastTapAt = -1;
        secondary = false;
        phase = Phase.IDLE;
    }
}
