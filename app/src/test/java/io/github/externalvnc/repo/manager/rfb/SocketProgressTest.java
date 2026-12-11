package io.github.externalvnc.repo.manager.rfb;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.concurrent.atomic.AtomicLong;
import io.github.externalvnc.common.SessionMetrics;
import org.junit.Test;
import static org.junit.Assert.*;

public class SocketProgressTest {
    @Test public void countsSuccessfulIoBelowBuffersAndDoesNotRecountBufferedReads() throws Exception {
        AtomicLong now = new AtomicLong(1);
        SessionMetrics metrics = new SessionMetrics(now::get);
        SocketProgress progress = new SocketProgress(metrics, now::get);
        var input = new BufferedInputStream(progress.input(new ByteArrayInputStream(new byte[]{1, 2, 3})));
        var wire = new ByteArrayOutputStream();
        var output = new BufferedOutputStream(progress.output(wire));
        assertEquals(1, input.read());
        assertEquals(3, metrics.snapshot(false).rxBytes());
        assertEquals(2, input.read());
        assertEquals(3, input.read());
        assertEquals(-1, input.read());
        assertEquals(3, metrics.snapshot(false).rxBytes());
        output.write(new byte[]{4, 5});
        assertEquals(0, metrics.snapshot(false).txBytes());
        output.flush();
        assertEquals(2, metrics.snapshot(false).txBytes());
        assertArrayEquals(new byte[]{4, 5}, wire.toByteArray());
        assertEquals(0, progress.readingSince);
        assertEquals(0, progress.writingSince);
    }
    @Test public void directReadPublishesBusyTimeAndCountsOnlySuccessfulBytes() throws Exception {
        AtomicLong now = new AtomicLong(10);
        SessionMetrics metrics = new SessionMetrics(now::get);
        SocketProgress progress = new SocketProgress(metrics, now::get);
        ByteBuffer target = ByteBuffer.allocateDirect(8);
        now.set(20);
        assertEquals(2, progress.readDirect(buffer -> {
            assertEquals(20, progress.readingSince);
            buffer.put((byte) 1).put((byte) 2);
            now.set(30);
            return 2;
        }, target));
        assertEquals(30, progress.lastRead);
        assertEquals(2, metrics.snapshot(false).rxBytes());
        assertEquals(0, progress.readingSince);
        assertEquals(-1, progress.readDirect(buffer -> -1, target));
        now.set(40);
        IOException expected = new IOException("fixture");
        assertSame(expected, assertThrows(IOException.class, () -> progress.readDirect(buffer -> {
            assertEquals(40, progress.readingSince);
            throw expected;
        }, target)));
        assertEquals(0, progress.readingSince);
        assertEquals(30, progress.lastRead);
        assertEquals(2, metrics.snapshot(false).rxBytes());
    }
}
