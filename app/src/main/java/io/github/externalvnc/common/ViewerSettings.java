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
    public final float cursorScale, mouseSpeed, mouseWheelSpeed, touchScrollSpeed, buttonOpacity;

    public ViewerSettings(boolean directTouch, boolean immersiveMouse, boolean fastColor, int targetFps,
                          float cursorScale, float mouseSpeed, float mouseWheelSpeed,
                          float touchScrollSpeed, float buttonOpacity) {
        this(directTouch, immersiveMouse, new QualitySettings(QualityMode.AUTO, FrameRate.normalize(targetFps),
                0, fastColor ? QualitySettings.Color.RGB565 : QualitySettings.Color.RGB888, true),
                EncodingMode.AUTO, cursorScale, mouseSpeed, mouseWheelSpeed, touchScrollSpeed, buttonOpacity);
    }

    public ViewerSettings(boolean directTouch, boolean immersiveMouse, QualitySettings quality,
                          float cursorScale, float mouseSpeed, float mouseWheelSpeed,
                          float touchScrollSpeed, float buttonOpacity) {
        this(directTouch, immersiveMouse, quality, EncodingMode.AUTO,
                cursorScale, mouseSpeed, mouseWheelSpeed, touchScrollSpeed, buttonOpacity);
    }

    public ViewerSettings(boolean directTouch, boolean immersiveMouse, QualitySettings quality,
                          EncodingMode encodingMode, float cursorScale, float mouseSpeed,
                          float mouseWheelSpeed, float touchScrollSpeed, float buttonOpacity) {
        this.directTouch = directTouch;
        this.immersiveMouse = immersiveMouse;
        this.quality = quality;
        this.encodingMode = encodingMode == null ? EncodingMode.AUTO : encodingMode;
        this.fastColor = quality.fastColor();
        this.targetFps = quality.initialFps();
        this.cursorScale = cursorScale;
        this.mouseSpeed = mouseSpeed;
        this.mouseWheelSpeed = mouseWheelSpeed;
        this.touchScrollSpeed = touchScrollSpeed;
        this.buttonOpacity = buttonOpacity;
    }

    public ViewerSettings withQuality(QualitySettings value) {
        return new ViewerSettings(directTouch, immersiveMouse, value, encodingMode, cursorScale, mouseSpeed,
                mouseWheelSpeed, touchScrollSpeed, buttonOpacity);
    }

    public ViewerSettings withEncodingMode(EncodingMode value) {
        return new ViewerSettings(directTouch, immersiveMouse, quality, value, cursorScale, mouseSpeed,
                mouseWheelSpeed, touchScrollSpeed, buttonOpacity);
    }
}
