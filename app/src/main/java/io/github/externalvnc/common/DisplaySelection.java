package io.github.externalvnc.common;

import java.util.List;

/** Remote selection and its evidence, independent of the Android output window. */
public record DisplaySelection(List<RemoteDisplay> screens, boolean serverSelection, Target selected,
                               Crop crop, Target pending, boolean unconfirmed, boolean selectedOnServer) {
    public DisplaySelection {
        screens = List.copyOf(screens);
    }

    public record Target(Long displayId) {
        public static final Target ALL = new Target(null);
    }

    public record Crop(int x, int y, int width, int height) {
        public boolean fits(int framebufferWidth, int framebufferHeight) {
            return x >= 0 && y >= 0 && width > 0 && height > 0
                    && (long) x + width <= framebufferWidth && (long) y + height <= framebufferHeight;
        }
    }
}
