package io.github.externalvnc.common;

/** User choices. Fixed FPS and maximum FPS use zero for their respective automatic defaults. */
public record QualitySettings(QualityMode mode, int fixedFps, int maximumFps,
                              Color color, boolean autoReconnect, int requestFixedFps, int requestMaximumFps) {
    public enum Color { MODE_DEFAULT, RGB565, RGB888 }
    public static final QualitySettings DEFAULT = new QualitySettings(
            QualityMode.AUTO, 0, 0, Color.MODE_DEFAULT, true);

    public QualitySettings(QualityMode mode, int fixedFps, int maximumFps, Color color, boolean autoReconnect) {
        this(mode, fixedFps, maximumFps, color, autoReconnect, fixedFps, maximumFps);
    }

    public QualitySettings {
        if (mode == null) mode = QualityMode.AUTO;
        if (color == null) color = Color.MODE_DEFAULT;
        if (!FrameRate.supports(fixedFps)) fixedFps = 0;
        if (!FrameRate.supports(requestFixedFps)) requestFixedFps = 0;
        maximumFps = validCap(mode, maximumFps);
        requestMaximumFps = validCap(mode, requestMaximumFps);
    }

    private static int validCap(QualityMode mode, int fps) {
        return FrameRate.supports(fps) && fps >= mode.minimumFps && fps <= mode.maximumFps ? fps : 0;
    }

    public QualitySettings requestPolicy() {
        return new QualitySettings(mode, requestFixedFps, requestMaximumFps, color, autoReconnect);
    }

    public QualitySettings withPresentationRate(int fixed, int maximum) {
        return new QualitySettings(mode, fixed, maximum, color, autoReconnect, requestFixedFps, requestMaximumFps);
    }

    public QualitySettings withRequestRate(int fixed, int maximum) {
        return new QualitySettings(mode, fixedFps, maximumFps, color, autoReconnect, fixed, maximum);
    }

    public QualitySettings withMode(QualityMode next) {
        return new QualitySettings(next, fixedFps, 0, color, autoReconnect, requestFixedFps, 0);
    }

    public QualitySettings withColor(Color next) {
        return new QualitySettings(mode, fixedFps, maximumFps, next, autoReconnect, requestFixedFps, requestMaximumFps);
    }

    public QualitySettings withAutoReconnect(boolean enabled) {
        return new QualitySettings(mode, fixedFps, maximumFps, color, enabled, requestFixedFps, requestMaximumFps);
    }

    public int cap() { return maximumFps == 0 ? mode.defaultMaximumFps : maximumFps; }
    public int initialFps() { return fixedFps == 0 ? Math.min(mode.initialFps, cap()) : fixedFps; }
    public boolean fastColor() { return color == Color.MODE_DEFAULT ? mode.fastColor : color == Color.RGB565; }
    public int reconnectFps(int previous) {
        return fixedFps == 0 ? Math.max(mode.minimumFps, Math.min(initialFps(), previous)) : fixedFps;
    }
}
