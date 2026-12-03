package io.github.externalvnc.common;

public enum QualityMode {
    AUTO(5, 30, 60, 90, true),
    HIGH(15, 60, 60, 90, false),
    BALANCED(10, 20, 30, 30, true),
    WEAK_NETWORK(5, 10, 15, 15, true);

    public final int minimumFps, initialFps, defaultMaximumFps, maximumFps;
    public final boolean fastColor;

    QualityMode(int minimumFps, int initialFps, int defaultMaximumFps, int maximumFps, boolean fastColor) {
        this.minimumFps = minimumFps;
        this.initialFps = initialFps;
        this.defaultMaximumFps = defaultMaximumFps;
        this.maximumFps = maximumFps;
        this.fastColor = fastColor;
    }
}
