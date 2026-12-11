package io.github.externalvnc.repo.manager.rfb;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Test;
import static org.junit.Assert.*;

public class PollingReceiveTest {
    @Test public void retriesTimeoutButPreservesBytesAndEof() throws Exception {
        var calls = new AtomicInteger();
        var closes = new AtomicInteger();
        try (var receive = new PollingReceive(target -> {
            int call = calls.getAndIncrement();
            if (call == 0) return 0;
            if (call == 1) { target.put((byte) 42); return 1; }
            return -1;
        }, () -> true, () -> closes.incrementAndGet())) {
            ByteBuffer target = ByteBuffer.allocateDirect(8);
            assertEquals(1, receive.read(target));
            assertEquals(42, target.get(0));
            assertEquals(-1, receive.read(target));
            assertEquals(3, calls.get());
        }
        assertEquals(1, closes.get());
    }

    @Test public void cancellationAndFailedCloseAreNeverRetried() throws Exception {
        var active = new AtomicBoolean(true);
        var reads = new AtomicInteger();
        var closes = new AtomicInteger();
        IOException failure = new IOException("fixture close");
        var receive = new PollingReceive(target -> {
            reads.incrementAndGet();
            active.set(false);
            return 0;
        }, active::get, () -> { closes.incrementAndGet(); throw failure; });
        assertThrows(IOException.class, () -> receive.read(ByteBuffer.allocateDirect(8)));
        assertEquals(1, reads.get());
        assertSame(failure, assertThrows(IOException.class, receive::close));
        receive.close();
        assertEquals(1, closes.get());
        assertThrows(IOException.class, () -> receive.read(ByteBuffer.allocateDirect(8)));
        assertEquals(1, reads.get());
    }
}
