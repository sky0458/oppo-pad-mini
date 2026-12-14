package io.github.externalvnc.app;

/** Operator labels only. A remote player's window state cannot be inferred from a VNC viewport. */
public enum CaptureScene {
    MIXED, FULLSCREEN_VIDEO, WINDOWED_VIDEO, STATIC, SCROLL, INTERACTIVE, FULLSCREEN_CUTS
}
