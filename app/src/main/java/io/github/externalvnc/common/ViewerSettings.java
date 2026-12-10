package io.github.externalvnc.common;

/** Local input and presentation preferences. The selected Android display is session-local. */
public final class ViewerSettings {
    public static final float MIN_BUTTON_OPACITY = .2f;
    public static final float DEFAULT_BUTTON_OPACITY = .5f;
    public static final float MIN_TOUCH_SCROLL_SPEED = .5f;
    public static final float MAX_TOUCH_SCROLL_SPEED = 8f;
    public static final float DEFAULT_TOUCH_SCROLL_SPEED = 4f;

    public final boolean directTouch, immersiveMouse, fastColor;
    public final int targetFps;
    public final QualitySettings quality;
    public final EncodingMode encodingMode;
    public final TrafficControlPreferences trafficControl;
    public final TouchScrollDirection touchScrollDirection;
    public final KeyboardAppearance keyboard;
    public final InputSettings input;
    public final float cursorScale, mouseSpeed, mouseWheelSpeed, touchScrollSpeed, buttonOpacity;

    public ViewerSettings(boolean directTouch, boolean immersiveMouse, boolean fastColor, int targetFps,
                          float cursorScale, float mouseSpeed, float mouseWheelSpeed,
                          float touchScrollSpeed, float buttonOpacity) {
        this(directTouch, immersiveMouse, new QualitySettings(QualityMode.AUTO, FrameRate.normalize(targetFps),
                0, fastColor ? QualitySettings.Color.RGB565 : QualitySettings.Color.RGB888, true),
                EncodingMode.AUTO, TrafficControlPreferences.defaults(),
                cursorScale, mouseSpeed, mouseWheelSpeed, touchScrollSpeed, buttonOpacity);
    }

    public ViewerSettings(boolean directTouch, boolean immersiveMouse, QualitySettings quality,
                          float cursorScale, float mouseSpeed, float mouseWheelSpeed,
                          float touchScrollSpeed, float buttonOpacity) {
        this(directTouch, immersiveMouse, quality, EncodingMode.AUTO, TrafficControlPreferences.defaults(),
                cursorScale, mouseSpeed, mouseWheelSpeed, touchScrollSpeed, buttonOpacity);
    }

    public ViewerSettings(boolean directTouch, boolean immersiveMouse, QualitySettings quality,
                          EncodingMode encodingMode, float cursorScale, float mouseSpeed,
                          float mouseWheelSpeed, float touchScrollSpeed, float buttonOpacity) {
        this(directTouch, immersiveMouse, quality, encodingMode, TrafficControlPreferences.defaults(),
                cursorScale, mouseSpeed, mouseWheelSpeed, touchScrollSpeed, buttonOpacity);
    }

    public ViewerSettings(boolean directTouch, boolean immersiveMouse, QualitySettings quality,
                          EncodingMode encodingMode, TrafficControlPreferences trafficControl,
                          float cursorScale, float mouseSpeed,
                          float mouseWheelSpeed, float touchScrollSpeed, float buttonOpacity) {
        this(directTouch, immersiveMouse, quality, encodingMode, trafficControl, cursorScale, mouseSpeed,
                mouseWheelSpeed, touchScrollSpeed, buttonOpacity, TouchScrollDirection.NATURAL);
    }

    public ViewerSettings(boolean directTouch, boolean immersiveMouse, QualitySettings quality,
                          EncodingMode encodingMode, TrafficControlPreferences trafficControl,
                          float cursorScale, float mouseSpeed, float mouseWheelSpeed, float touchScrollSpeed,
                          float buttonOpacity, TouchScrollDirection touchScrollDirection) {
        this(directTouch, immersiveMouse, quality, encodingMode, trafficControl, cursorScale, mouseSpeed,
                mouseWheelSpeed, touchScrollSpeed, buttonOpacity, touchScrollDirection, KeyboardAppearance.DEFAULT);
    }

    public ViewerSettings(boolean directTouch, boolean immersiveMouse, QualitySettings quality,
                          EncodingMode encodingMode, TrafficControlPreferences trafficControl,
                          float cursorScale, float mouseSpeed, float mouseWheelSpeed, float touchScrollSpeed,
                          float buttonOpacity, TouchScrollDirection touchScrollDirection, KeyboardAppearance keyboard) {
        this(directTouch, immersiveMouse, quality, encodingMode, trafficControl, cursorScale, buttonOpacity,
                keyboard, new InputSettings(mouseSpeed, mouseSpeed, mouseWheelSpeed, touchScrollSpeed,
                        false, false, touchScrollDirection));
    }

    public ViewerSettings(boolean directTouch, boolean immersiveMouse, QualitySettings quality,
                          EncodingMode encodingMode, TrafficControlPreferences trafficControl,
                          float cursorScale, float buttonOpacity, KeyboardAppearance keyboard, InputSettings input) {
        this.directTouch = directTouch;
        this.immersiveMouse = immersiveMouse;
        this.quality = quality;
        this.encodingMode = encodingMode == null ? EncodingMode.AUTO : encodingMode;
        this.trafficControl = trafficControl == null ? TrafficControlPreferences.defaults() : trafficControl;
        this.fastColor = quality.fastColor();
        this.targetFps = quality.initialFps();
        this.cursorScale = cursorScale;
        this.input = input;
        this.mouseSpeed = input.mouseSpeed();
        this.mouseWheelSpeed = input.wheelSpeed();
        this.touchScrollSpeed = input.touchScrollSpeed();
        this.buttonOpacity = buttonOpacity;
        this.touchScrollDirection = input.direction();
        this.keyboard = keyboard;
    }

    public ViewerSettings withQuality(QualitySettings value) {
        return new ViewerSettings(directTouch, immersiveMouse, value, encodingMode, trafficControl,
                cursorScale, buttonOpacity, keyboard, input);
    }

    public ViewerSettings withEncodingMode(EncodingMode value) {
        return new ViewerSettings(directTouch, immersiveMouse, quality, value, trafficControl,
                cursorScale, buttonOpacity, keyboard, input);
    }

    public ViewerSettings withTrafficControl(TrafficControlPreferences value) {
        return new ViewerSettings(directTouch, immersiveMouse, quality, encodingMode, value,
                cursorScale, buttonOpacity, keyboard, input);
    }

    public ViewerSettings withTouchScrollDirection(TouchScrollDirection value) {
        return withInput(input.withDirection(value));
    }

    public ViewerSettings withKeyboard(KeyboardAppearance next) {
        return new ViewerSettings(directTouch, immersiveMouse, quality, encodingMode, trafficControl,
                cursorScale, buttonOpacity, next, input);
    }

    public ViewerSettings withInput(InputSettings next) {
        return new ViewerSettings(directTouch, immersiveMouse, quality, encodingMode, trafficControl,
                cursorScale, buttonOpacity, keyboard, next);
    }
}
