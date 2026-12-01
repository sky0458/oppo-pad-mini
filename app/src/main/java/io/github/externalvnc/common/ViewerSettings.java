package io.github.externalvnc.common;

/** Local input and presentation preferences. The selected Android display is session-local. */
public final class ViewerSettings {
    public final boolean directTouch, immersiveMouse, fastColor;
    public final int targetFps;
    public final float cursorScale, mouseSpeed, scrollSpeed;

    public ViewerSettings(boolean directTouch, boolean immersiveMouse, boolean fastColor, int targetFps,
                          float cursorScale, float mouseSpeed, float scrollSpeed) {
        this.directTouch = directTouch;
        this.immersiveMouse = immersiveMouse;
        this.fastColor = fastColor;
        this.targetFps = targetFps;
        this.cursorScale = cursorScale;
        this.mouseSpeed = mouseSpeed;
        this.scrollSpeed = scrollSpeed;
    }
}
