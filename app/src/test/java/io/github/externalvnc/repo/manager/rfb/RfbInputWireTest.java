package io.github.externalvnc.repo.manager.rfb;

import io.github.externalvnc.common.SessionMetrics;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import org.junit.Test;
import static org.junit.Assert.*;

public class RfbInputWireTest {
    private static final class Trace extends OutputStream {
        final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        int writes, flushes;
        boolean failFlush;

        @Override public void write(int value) {
            writes++;
            bytes.write(value);
        }

        @Override public void write(byte[] value, int offset, int length) {
            writes++;
            bytes.write(value, offset, length);
        }

        @Override public void flush() throws IOException {
            flushes++;
            if (failFlush) throw new IOException("test flush failure");
        }
    }

    private static void referencePointer(DataOutputStream out, int x, int y, int mask) throws IOException {
        out.writeByte(5);
        out.writeByte(mask);
        out.writeShort(x);
        out.writeShort(y);
    }

    private static void referenceKey(DataOutputStream out, int keysym, boolean pressed) throws IOException {
        out.writeByte(4);
        out.writeByte(pressed ? 1 : 0);
        out.writeShort(0);
        out.writeInt(keysym);
    }

    @Test public void mixedInputEncodingMatchesReferenceAndPreservesFlushBoundaries() throws IOException {
        Trace trace = new Trace();
        var wire = new RfbInputWire(() -> new DataOutputStream(trace), new SessionMetrics(() -> 1));
        var expected = new ByteArrayOutputStream();
        var reference = new DataOutputStream(expected);
        wire.pointer(0xabcd, 0xfedc, 3);
        referencePointer(reference, 0xabcd, 0xfedc, 3);
        assertTrue(wire.held());
        wire.key(0x0101f600, true);
        referenceKey(reference, 0x0101f600, true);
        for (int count : new int[]{1, 3, 8, 9, 17}) {
            wire.pulses(65535, 0x8001, 3, 16, count);
            for (int i = 0; i < count; i++) {
                referencePointer(reference, 65535, 0x8001, 19);
                referencePointer(reference, 65535, 0x8001, 3);
            }
        }
        wire.key(0x0101f600, false);
        referenceKey(reference, 0x0101f600, false);
        assertTrue(wire.held());
        wire.pointer(0, 0, 0);
        referencePointer(reference, 0, 0, 0);
        assertFalse(wire.held());
        assertArrayEquals(expected.toByteArray(), trace.bytes.toByteArray());
        assertEquals(9, trace.flushes);
        assertEquals(12, trace.writes);
    }

    @Test public void appleRepeatUsesOneWriteAndFlushWithoutReleasingShift() throws IOException {
        Trace trace = new Trace();
        var wire = new RfbInputWire(() -> new DataOutputStream(trace), new SessionMetrics(() -> 1));
        var expected = new ByteArrayOutputStream();
        var reference = new DataOutputStream(expected);
        wire.key(0xffe1, true);
        referenceKey(reference, 0xffe1, true);
        wire.key(0xff08, true, true); // no prior wire down: no synthetic release
        referenceKey(reference, 0xff08, true);
        wire.key(0xff08, true, true);
        referenceKey(reference, 0xff08, false);
        referenceKey(reference, 0xff08, true);
        wire.key(0xff08, false);
        referenceKey(reference, 0xff08, false);
        assertTrue(wire.held());
        wire.key(0xffe1, false);
        referenceKey(reference, 0xffe1, false);
        assertFalse(wire.held());
        assertArrayEquals(expected.toByteArray(), trace.bytes.toByteArray());
        assertEquals(5, trace.writes);
        assertEquals(5, trace.flushes);
    }

    @Test public void failedFlushDoesNotCertifyNewHeldState() throws IOException {
        Trace trace = new Trace();
        var wire = new RfbInputWire(() -> new DataOutputStream(trace), new SessionMetrics(() -> 1));
        trace.failFlush = true;
        assertThrows(IOException.class, () -> wire.key(0xffe1, true));
        assertFalse(wire.held());
        trace.failFlush = false;
        wire.key(0xffe1, true);
        assertTrue(wire.held());
        trace.failFlush = true;
        assertThrows(IOException.class, () -> wire.key(0xffe1, false));
        assertTrue(wire.held());
        assertThrows(IOException.class, () -> wire.pointer(1, 2, 0));
        assertTrue(wire.held());
    }
}
