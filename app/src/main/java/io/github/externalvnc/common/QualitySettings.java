package io.github.externalvnc.common;

/** User choices. Fixed FPS and maximum FPS use zero for their respective automatic defaults. */
public record QualitySettings(QualityMode mode, int fixedFps, int maximumFps,
                              Color color, boolean autoReconnect) {
    public enum Color { MODE_DEFAULT, RGB565, RGB888 }
    public static final QualitySettings DEFAULT = new QualitySettings(
            QualityMode.AUTO, 0, 0, Color.MODE_DEFAULT, true);

    public QualitySettings {
        if (mode == null) mode = QualityMode.AUTO;
        if (color == null) color = Color.MODE_DEFAULT;
        if (!FrameRate.supports(fixedFps)) fixedFps = 0;
        if (!FrameRate.supports(maximumFps) || maximumFps < mode.minimumFps || maximumFps > mode.maximumFps)
            maximumFps = 0;
    }

    public int cap() { return maximumFps == 0 ? mode.defaultMaximumFps : maximumFps; }
    public int initialFps() { return fixedFps == 0 ? Math.min(mode.initialFps, cap()) : fixedFps; }
    public boolean fastColor() { return color == Color.MODE_DEFAULT ? mode.fastColor : color == Color.RGB565; }
    public int reconnectFps(int previous) {
        return fixedFps == 0 ? Math.max(mode.minimumFps, Math.min(initialFps(), previous)) : fixedFps;
    }
}
