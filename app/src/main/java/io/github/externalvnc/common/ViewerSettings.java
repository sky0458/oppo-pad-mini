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
    public final float cursorScale, mouseSpeed, mouseWheelSpeed, touchScrollSpeed, buttonOpacity;

    public ViewerSettings(boolean directTouch, boolean immersiveMouse, boolean fastColor, int targetFps,
                          float cursorScale, float mouseSpeed, float mouseWheelSpeed,
                          float touchScrollSpeed, float buttonOpacity) {
        this.directTouch = directTouch;
        this.immersiveMouse = immersiveMouse;
        this.fastColor = fastColor;
        this.targetFps = targetFps;
        this.cursorScale = cursorScale;
        this.mouseSpeed = mouseSpeed;
        this.mouseWheelSpeed = mouseWheelSpeed;
        this.touchScrollSpeed = touchScrollSpeed;
        this.buttonOpacity = buttonOpacity;
    }
}
