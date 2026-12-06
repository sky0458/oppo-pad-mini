package io.github.externalvnc.repo.manager.rfb;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import io.github.externalvnc.common.BusinessException;
import io.github.externalvnc.common.DesktopEvents;
import io.github.externalvnc.common.LogLevel;
import io.github.externalvnc.repo.manager.rfb.codec.EncodingId;
import java.util.ArrayList;
import java.util.concurrent.TimeUnit;
import org.junit.Test;

public class FramebufferUpdateStatsTest {
    @Test public void fastUpdatesAreSummarizedAndGeometryChangesAreReportedImmediately() {
        var messages = new ArrayList<String>();
        var listener = new DesktopEvents() {
            @Override public void onConnected(String name, int width, int height) { }
            @Override public void onFrame(int width, int height, int[] pixels) { }
            @Override public void onDisconnected() { }
            @Override public void onError(BusinessException error) { throw new AssertionError(error); }

            @Override public void onDiagnostic(LogLevel level, String message) {
                assertEquals(LogLevel.DEBUG, level);
                messages.add(message);
            }
        };
        var stats = new FramebufferUpdateStats();
        long initial = TimeUnit.SECONDS.toNanos(5);
        stats.pixelRectangle(EncodingId.RAW);
        stats.finish(listener, 1, 3840, 2160, initial);
        for (int i = 1; i <= 300; i++) {
            stats.pixelRectangle(EncodingId.ARD_MVS);
            stats.finish(listener, 1, 3840, 2160, initial + TimeUnit.MILLISECONDS.toNanos(i));
        }
        assertEquals(1, messages.size());
        stats.finish(listener, 0, 3840, 2160, initial + TimeUnit.SECONDS.toNanos(2));
        assertEquals(2, messages.size());
        assertTrue(messages.get(1).contains("updates=301 rects=300"));
        assertTrue(messages.get(1).contains("ard1011=300"));
        stats.resized();
        stats.finish(listener, 1, 900, 1440, initial + TimeUnit.SECONDS.toNanos(3));
        assertEquals(3, messages.size());
        assertTrue(messages.get(2).contains("updates=1 rects=1"));
        assertTrue(messages.get(2).contains("desktopSize=1 size=900x1440"));
    }
}
