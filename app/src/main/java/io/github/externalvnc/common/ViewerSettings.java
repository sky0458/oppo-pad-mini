package io.github.externalvnc.common;

/** Local input and presentation preferences. The selected Android display is session-local. */
public final class ViewerSettings {
    public static final float MIN_BUTTON_OPACITY = .2f;
    public static final float DEFAULT_BUTTON_OPACITY = .5f;
    public static final float MIN_TOUCH_SCROLL_SPEED = .5f;
    public static final float MAX_TOUCH_SCROLL_SPEED = 8f;
    public static final float DEFAULT_TOUCH_SCROLL_SPEED = 4f;

    public final boolean directTouch, immersiveMouse, fastColor;
    public final TouchMode touchMode;
    public final RenderProfile renderProfile;
    public final int targetFps;
    public final QualitySettings quality;
    public final EncodingMode encodingMode;
    public final TrafficControlPreferences trafficControl;
    public final TouchScrollDirection touchScrollDirection;
    public final KeyboardAppearance keyboard;
    public final InputSettings input;
    public final TrackpadSettings trackpad;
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
        this(TouchMode.legacy(directTouch), RenderProfile.ORIGINAL, immersiveMouse, quality, encodingMode,
                trafficControl, cursorScale, buttonOpacity, keyboard, input);
    }

    public ViewerSettings(TouchMode touchMode, RenderProfile renderProfile, boolean immersiveMouse,
                          QualitySettings quality, EncodingMode encodingMode, TrafficControlPreferences trafficControl,
                          float cursorScale, float buttonOpacity, KeyboardAppearance keyboard, InputSettings input) {
        this(touchMode, renderProfile, immersiveMouse, quality, encodingMode, trafficControl,
                cursorScale, buttonOpacity, keyboard, input, TrackpadSettings.DEFAULT);
    }

    public ViewerSettings(TouchMode touchMode, RenderProfile renderProfile, boolean immersiveMouse,
                          QualitySettings quality, EncodingMode encodingMode, TrafficControlPreferences trafficControl,
                          float cursorScale, float buttonOpacity, KeyboardAppearance keyboard, InputSettings input,
                          TrackpadSettings trackpad) {
        this.touchMode = touchMode == null ? TouchMode.TOUCHPAD : touchMode;
        this.renderProfile = renderProfile == null ? RenderProfile.ORIGINAL : renderProfile;
        this.directTouch = this.touchMode == TouchMode.DIRECT;
        this.immersiveMouse = immersiveMouse;
        this.quality = quality;
        this.encodingMode = encodingMode == null ? EncodingMode.AUTO : encodingMode;
        this.trafficControl = trafficControl == null ? TrafficControlPreferences.defaults() : trafficControl;
        this.fastColor = quality.fastColor();
        this.targetFps = quality.initialFps();
        this.cursorScale = cursorScale;
        this.input = input;
        this.trackpad = trackpad == null ? TrackpadSettings.DEFAULT : trackpad;
        this.mouseSpeed = input.mouseSpeed();
        this.mouseWheelSpeed = input.wheelSpeed();
        this.touchScrollSpeed = input.touchScrollSpeed();
        this.buttonOpacity = buttonOpacity;
        this.touchScrollDirection = input.direction();
        this.keyboard = keyboard;
    }

    public ViewerSettings withModes(TouchMode touch, RenderProfile render) {
        return new ViewerSettings(touch, render, immersiveMouse, quality, encodingMode, trafficControl,
                cursorScale, buttonOpacity, keyboard, input, trackpad);
    }

    public ViewerSettings withQuality(QualitySettings value) {
        return new ViewerSettings(touchMode, renderProfile, immersiveMouse, value, encodingMode, trafficControl,
                cursorScale, buttonOpacity, keyboard, input, trackpad);
    }

    public ViewerSettings withEncodingMode(EncodingMode value) {
        return new ViewerSettings(touchMode, renderProfile, immersiveMouse, quality, value, trafficControl,
                cursorScale, buttonOpacity, keyboard, input, trackpad);
    }

    public ViewerSettings withTrafficControl(TrafficControlPreferences value) {
        return new ViewerSettings(touchMode, renderProfile, immersiveMouse, quality, encodingMode, value,
                cursorScale, buttonOpacity, keyboard, input, trackpad);
    }

    public ViewerSettings withTouchScrollDirection(TouchScrollDirection value) {
        return withInput(input.withDirection(value));
    }

    public ViewerSettings withKeyboard(KeyboardAppearance next) {
        return new ViewerSettings(touchMode, renderProfile, immersiveMouse, quality, encodingMode, trafficControl,
                cursorScale, buttonOpacity, next, input, trackpad);
    }

    public ViewerSettings withInput(InputSettings next) {
        return new ViewerSettings(touchMode, renderProfile, immersiveMouse, quality, encodingMode, trafficControl,
                cursorScale, buttonOpacity, keyboard, next, trackpad);
    }

    public ViewerSettings withTrackpad(TrackpadSettings next) {
        return new ViewerSettings(touchMode, renderProfile, immersiveMouse, quality, encodingMode, trafficControl,
                cursorScale, buttonOpacity, keyboard, input, next);
    }
}
