package io.github.externalvnc.common;

public final class RemoteDisplay {
    public final long id;
    public final int x, y, width, height;
    public final boolean primary;

    public RemoteDisplay(long id, int x, int y, int width, int height, boolean primary) {
        this.id = id;
        this.x = x;
        this.y = y;
        this.width = width;
        this.height = height;
        this.primary = primary;
    }
}
