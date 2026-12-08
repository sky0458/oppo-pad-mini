package io.github.externalvnc.common;

/** Independent gains for relative movement and discrete RFB wheel input. */
public record InputSettings(float mouseSpeed, float touchpadSpeed, float wheelSpeed, float touchScrollSpeed,
                            boolean pointerAcceleration, boolean scrollAcceleration, TouchScrollDirection direction) {
    public static final float MIN_GAIN = .25f, MAX_POINTER_GAIN = 16f, MAX_SCROLL_GAIN = 48f;
    public static final InputSettings DEFAULT = new InputSettings(3f, 3f, 5f, 8f, true, true, TouchScrollDirection.NATURAL);

    public InputSettings {
        mouseSpeed = bound(mouseSpeed, MAX_POINTER_GAIN, 3f);
        touchpadSpeed = bound(touchpadSpeed, MAX_POINTER_GAIN, 3f);
        wheelSpeed = bound(wheelSpeed, MAX_SCROLL_GAIN, 5f);
        touchScrollSpeed = bound(touchScrollSpeed, MAX_SCROLL_GAIN, 8f);
        if (direction == null) direction = TouchScrollDirection.NATURAL;
    }

    public InputSettings withDirection(TouchScrollDirection next) {
        return new InputSettings(mouseSpeed, touchpadSpeed, wheelSpeed, touchScrollSpeed,
                pointerAcceleration, scrollAcceleration, next);
    }

    private static float bound(float value, float limit, float fallback) {
        return Float.isFinite(value) ? Math.max(MIN_GAIN, Math.min(limit, value)) : fallback;
    }
}
