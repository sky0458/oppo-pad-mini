package io.github.externalvnc.repo.manager.rfb;

import io.github.externalvnc.common.SessionMetrics;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import org.junit.Test;
import static org.junit.Assert.*;

public class RfbInputWireTest {
    @Test public void appleGesturesAreSingleWriterTransactionsAndDoNotReleasePhysicalKeys() throws IOException {
        var trace = new Trace();
        var wire = new RfbInputWire(() -> new DataOutputStream(trace), new SessionMetrics(() -> 1));
        var bytes = new ByteArrayOutputStream();
        var ref = new DataOutputStream(bytes);
        int[] modifiers = {0xffe3, 0xffe3, 0xffe3, 0xffe3, 0xffeb, 0xffeb};
        int[] keys = {0xff53, 0xff51, 0xff52, 0xff54, '[', ']'};
        int index = 0;
        for (var swipe : io.github.externalvnc.common.TrackpadSwipe.values()) {
            wire.swipe(swipe);
            referenceKey(ref, modifiers[index], true);
            referenceKey(ref, keys[index], true);
            referenceKey(ref, keys[index], false);
            referenceKey(ref, modifiers[index++], false);
        }
        wire.pinchZoom(5, 6, true, io.github.externalvnc.common.TrackpadPinchAction.COMMAND_ZOOM);
        referenceKey(ref, 0xffeb, true);
        referenceKey(ref, '=', true);
        referenceKey(ref, '=', false);
        referenceKey(ref, 0xffeb, false);
        wire.pinchZoom(5, 6, false, io.github.externalvnc.common.TrackpadPinchAction.CTRL_SCROLL);
        referenceKey(ref, 0xffe3, true);
        referencePointer(ref, 5, 6, 16);
        referencePointer(ref, 5, 6, 0);
        referenceKey(ref, 0xffe3, false);
        wire.pinchZoom(5, 6, true, io.github.externalvnc.common.TrackpadPinchAction.NONE);
        wire.horizontal(2, 4, true, 1);
        referenceKey(ref, 0xffe1, true);
        referencePointer(ref, 2, 4, 8);
        referencePointer(ref, 2, 4, 0);
        referenceKey(ref, 0xffe1, false);
        assertEquals(9, trace.flushes);
        assertFalse(wire.held());
        wire.key(0xffe3, true);
        referenceKey(ref, 0xffe3, true);
        wire.swipe(io.github.externalvnc.common.TrackpadSwipe.APP_WINDOWS);
        wire.pinchZoom(5, 6, true, io.github.externalvnc.common.TrackpadPinchAction.COMMAND_ZOOM);
        wire.horizontal(2, 4, true, 1);
        assertTrue(wire.held());
        assertArrayEquals(bytes.toByteArray(), trace.bytes.toByteArray());
    }

    @Test public void schedulerPreservesRealDragCoordinatesAndClickWireEdges() throws IOException {
        var trace = new Trace();
        var metrics = new SessionMetrics(() -> 1);
        var wire = new RfbInputWire(() -> new DataOutputStream(trace), metrics);
        var pointer = new RfbPointerInput(wire);
        var tasks = new java.util.ArrayDeque<Runnable>();
        var scheduler = new OutboundScheduler(tasks::add, work -> {
            try { work.write.run(work.count); }
            catch (IOException error) { throw new java.io.UncheckedIOException(error); }
        }, metrics, () -> 1);
        var move = OutboundScheduler.Kind.MOVE;
        var input = OutboundScheduler.Kind.INPUT;
        scheduler.offer(pointer.pointer(move, 1, 2, 0, false, null), false);
        scheduler.offer(pointer.pointer(move, 3, 4, 0, false, null), false);
        scheduler.offer(pointer.pointer(input, 3, 4, 1, false, null), false);
        scheduler.offer(pointer.pointer(move, 5, 7, 1, false, null), false);
        scheduler.offer(pointer.pointer(move, 8, 10, 1, false, null), false);
        scheduler.offer(pointer.pointer(input, 8, 10, 0, false, null), true);
        scheduler.offer(pointer.click(12, 14, 0, 4), false);
        tasks.remove().run();

        var expected = new ByteArrayOutputStream();
        var reference = new DataOutputStream(expected);
        referencePointer(reference, 3, 4, 0);
        referencePointer(reference, 3, 4, 1);
        referencePointer(reference, 5, 7, 1);
        referencePointer(reference, 8, 10, 1);
        referencePointer(reference, 8, 10, 0);
        referencePointer(reference, 12, 14, 4);
        referencePointer(reference, 12, 14, 0);
        assertArrayEquals(expected.toByteArray(), trace.bytes.toByteArray());
        assertEquals(6, trace.flushes);
        assertFalse(wire.held());
    }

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
