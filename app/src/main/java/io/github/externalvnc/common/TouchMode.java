package io.github.externalvnc.common;

public enum TouchMode {
    TOUCHPAD, DIRECT, APPLE_TRACKPAD;

    public static TouchMode legacy(boolean direct) { return direct ? DIRECT : TOUCHPAD; }

    public TouchMode forOutput(boolean pad) {
        return !pad && this == DIRECT ? TOUCHPAD : this;
    }
}
