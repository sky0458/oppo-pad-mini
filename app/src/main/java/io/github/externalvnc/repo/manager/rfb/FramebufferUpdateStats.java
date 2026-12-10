package io.github.externalvnc.repo.manager.rfb;

import io.github.externalvnc.common.DesktopEvents;
import io.github.externalvnc.common.LogLevel;
import io.github.externalvnc.repo.manager.rfb.codec.EncodingId;
import java.util.concurrent.TimeUnit;

/** Reader-only counters for parsed framebuffer messages in a bounded reporting interval. */
final class FramebufferUpdateStats {
    private static final long REPORT_INTERVAL_NS = TimeUnit.SECONDS.toNanos(2);
    private long nextReport;
    private int updates, rectangles, raw, zlib, zrle, thousands, mvs, copy, resize;

    private void reset() { updates = rectangles = raw = zlib = zrle = thousands = mvs = copy = resize = 0; }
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

    void finish(DesktopEvents listener, int parsedRectangles, int width, int height) {
        finish(listener, parsedRectangles, width, height, System.nanoTime());
    }

    void finish(DesktopEvents listener, int parsedRectangles, int width, int height, long now) {
        updates++;
        rectangles += parsedRectangles;
        if (nextReport != 0 && now < nextReport && resize == 0) return;
        listener.onDiagnostic(LogLevel.DEBUG, "FramebufferUpdates updates=" + updates + " rects=" + rectangles
                + " raw=" + raw + " zlib=" + zlib + " zrle=" + zrle + " ard1002=" + thousands
                + " ard1011=" + mvs + " copy=" + copy + " desktopSize=" + resize + " size=" + width + "x" + height);
        nextReport = now + REPORT_INTERVAL_NS;
        reset();
    }
}
