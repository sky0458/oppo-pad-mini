package io.github.externalvnc.repo.manager.rfb;

import io.github.externalvnc.common.DesktopEvents;
import io.github.externalvnc.common.LogLevel;
import io.github.externalvnc.repo.manager.rfb.codec.EncodingId;

/** Reader-only counters for the current FramebufferUpdate. */
final class FramebufferUpdateStats {
    private int count, raw, zlib, zrle, thousands, mvs, copy, resize;

    void begin() { raw = zlib = zrle = thousands = mvs = copy = resize = 0; }
    void resized() { resize++; }

    void pixelRectangle(int encoding) {
        switch (encoding) {
            case EncodingId.RAW -> raw++;
            case EncodingId.ZLIB -> zlib++;
            case EncodingId.ZRLE -> zrle++;
            case EncodingId.ARD_THOUSANDS -> thousands++;
            case EncodingId.ARD_MVS -> mvs++;
            case EncodingId.COPY_RECT -> copy++;
            default -> { }
        }
    }

    void finish(DesktopEvents listener, int rectangles, int width, int height) {
        count++;
        if (count <= 8 || count % 60 == 0 || resize > 0)
            listener.onDiagnostic(LogLevel.DEBUG, "FramebufferUpdate #" + count + " rects=" + rectangles
                    + " raw=" + raw + " zlib=" + zlib + " zrle=" + zrle + " ard1002=" + thousands
                    + " ard1011=" + mvs + " copy=" + copy + " desktopSize=" + resize + " size=" + width + "x" + height);
    }
}
