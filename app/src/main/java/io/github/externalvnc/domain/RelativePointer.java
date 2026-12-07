package io.github.externalvnc.domain;

import io.github.externalvnc.common.InputSettings;
import io.github.externalvnc.common.InputSource;

/** One input surface's timing state. Fractions are preserved by the transport's pointer. */
public final class RelativePointer {
    private InputSource previousSource;
    private long previousMs;

    @FunctionalInterface public interface Move { void send(float x, float y); }

    public void move(InputSource source, float x, float y, float density, float areaDp, int interactionWidth, long timeMs,
                     InputSettings settings, Move output) {
        if (!Float.isFinite(x) || !Float.isFinite(y) || !Float.isFinite(density) || density <= 0) return;
        boolean touchpad = source == InputSource.TOUCHPAD;
        float normalization = normalization(source, density, areaDp);
        x *= normalization;
        y *= normalization;
        long elapsed = source == previousSource ? timeMs - previousMs : 0;
        previousSource = source;
        previousMs = timeMs;
        float gain = touchpad ? settings.touchpadSpeed() : settings.mouseSpeed();
        if (settings.pointerAcceleration() && source != InputSource.SCREEN_MOUSE)
            gain *= accelerate((float) Math.hypot(x, y), elapsed, touchpad ? 1.7f : 2.4f);
        // Normalize touch travel, not physical mouse DPI, against a 1080p reference width.
        // Apply after acceleration so a resolution change does not alter the speed curve.
        if (touchpad) gain *= Math.max(1f, Math.min(2.5f, interactionWidth / 1920f));
        output.send(x * gain, y * gain);
    }

    private static float normalization(InputSource source, float density, float areaDp) {
        return switch (source) {
            case CAPTURED_MOUSE -> 1f;
            case TOUCHPAD -> Math.max(.75f, Math.min(1.5f, 900f / Math.max(1f, areaDp))) / density;
            default -> 1f / density;
        };
    }

    static float accelerate(float displacement, long elapsed, float fast) {
        if (elapsed <= 0 || elapsed > 100) return 1f;
        float t = Math.max(0f, Math.min(1f, (displacement / elapsed - .18f) / (fast - .18f)));
        return 1f + 1.25f * t * t * (3f - 2f * t);
    }

    public void reset() {
        previousSource = null;
        previousMs = 0;
    }
}
