package io.github.externalvnc.repo.manager.rfb.codec;

import io.github.externalvnc.repo.manager.rfb.FramebufferState;
import java.io.DataInputStream;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Test;
import static org.junit.Assert.*;

/** Covers UT-01, UT-31 and UT-35: EncodingRegistry lifecycle and FramebufferState generations. */
public class EncodingRegistryAndFramebufferTest {
    @Test public void registryRegistersFindsAndClosesAllDecoders() {
        AtomicInteger closed = new AtomicInteger();
        RectangleDecoder first = new RectangleDecoder() {
            @Override public int encodingId() { return EncodingId.RAW; }
            @Override public DecodeResult decode(DataInputStream in, RectangleHeader h, DecodeContext c) {
                throw new UnsupportedOperationException();
            }
            @Override public void close() { closed.incrementAndGet(); }
        };
        RectangleDecoder second = new RectangleDecoder() {
            @Override public int encodingId() { return EncodingId.ZLIB; }
            @Override public DecodeResult decode(DataInputStream in, RectangleHeader h, DecodeContext c) {
                throw new UnsupportedOperationException();
            }
            @Override public void close() { closed.incrementAndGet(); }
        };

        EncodingRegistry registry = new EncodingRegistry();
        registry.register(first);
        registry.register(second);
        assertSame(first, registry.find(EncodingId.RAW));
        assertSame(second, registry.find(EncodingId.ZLIB));
        assertNull(registry.find(EncodingId.ARD_MVS));
        assertTrue(registry.supports(EncodingId.RAW));
        assertFalse(registry.supports(EncodingId.ARD_MVS));
        assertEquals(Set.of(EncodingId.RAW, EncodingId.ZLIB), registry.registeredIds());

        registry.close();
        assertTrue(registry.isClosed());
        assertEquals(2, closed.get());
        assertNull(registry.find(EncodingId.RAW));
        assertThrows(IllegalStateException.class, () -> registry.register(first));
        // Closing twice is a safe no-op.
        registry.close();
        assertEquals(2, closed.get());
    }

    @Test public void framebufferStateTracksGenerationsBoundsAndTaintIsolation() throws Exception {
        FramebufferState state = new FramebufferState();
        assertFalse(state.isComplete());
        assertEquals(1L, state.resize(4, 2));
        assertEquals(4, state.width());
        assertEquals(2, state.height());
        assertTrue(state.containsRect(0, 0, 4, 2));
        assertFalse(state.containsRect(3, 0, 2, 1));
        assertFalse(state.containsRect(0, 0, 0, 1));
        assertFalse(state.containsRect(Integer.MAX_VALUE, 0, 2, 1));

        state.markValid(0, 0, 4, 2);
        assertTrue(state.isComplete());

        // Tainting prevents publishing even when coverage was complete.
        state.markTainted();
        assertTrue(state.isTainted());
        assertFalse(state.isComplete());

        // Resize creates a clean new generation and clears taint.
        assertEquals(2L, state.resize(3, 3));
        assertFalse(state.isTainted());
        assertFalse(state.isComplete());

        // Oversized dimensions exceeding MAX_PIXELS are rejected.
        DecodeException oversized = assertThrows(DecodeException.class, () -> state.resize(5000, 5000));
        assertEquals(DecodeException.Reason.INVALID_BOUNDS, oversized.reason());
    }
}
