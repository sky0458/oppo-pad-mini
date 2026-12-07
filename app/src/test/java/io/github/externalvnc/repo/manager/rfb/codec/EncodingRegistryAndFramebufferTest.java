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

    @Test public void ownerReleaseRunsAfterAllDecoderClosuresEvenWhenOneFails() {
        verifyOwnerRelease(false);
        verifyOwnerRelease(true);
    }

    private static void verifyOwnerRelease(boolean fail) {
        AtomicInteger order = new AtomicInteger();
        IllegalStateException failure = new IllegalStateException("decoder cleanup failed");
        var registry = new EncodingRegistry();
        registry.register(new RectangleDecoder() {
            @Override public int encodingId() { return EncodingId.RAW; }
            @Override public DecodeResult decode(DataInputStream in, RectangleHeader h, DecodeContext c) {
                throw new UnsupportedOperationException();
            }
            @Override public void close() {
                assertEquals(0, order.getAndIncrement());
                if (fail) throw failure;
            }
        });
        registry.register(new RectangleDecoder() {
            @Override public int encodingId() { return EncodingId.ZLIB; }
            @Override public DecodeResult decode(DataInputStream in, RectangleHeader h, DecodeContext c) {
                throw new UnsupportedOperationException();
            }
            @Override public void close() { assertEquals(1, order.getAndIncrement()); }
        });
        Runnable release = () -> {
            assertTrue(registry.isClosed());
            assertNull(registry.find(EncodingId.RAW));
            assertEquals(2, order.getAndIncrement());
        };
        if (fail) {
            assertSame(failure, assertThrows(IllegalStateException.class, () -> registry.closeAndRelease(release)));
        } else {
            registry.closeAndRelease(release);
        }
        assertEquals(3, order.get());
        registry.close();
        assertEquals(3, order.get());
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
        assertFalse(state.isValid(0, 0, 1, 1));
        state.markValid(0, 0, 2, 2);
        assertTrue(state.isValid(0, 0, 2, 2));
        assertTrue(state.isValid(1, 1, 1, 1));
        assertFalse(state.isValid(0, 0, 3, 2));
        state.markValid(0, 0, 3, 3);
        assertTrue(state.isComplete());
        assertTrue(state.isValid(0, 0, 3, 3));
        state.markTainted();
        assertFalse(state.isValid(0, 0, 3, 3));

        // Oversized dimensions exceeding MAX_PIXELS are rejected.
        DecodeException oversized = assertThrows(DecodeException.class, () -> state.resize(5000, 5000));
        assertEquals(DecodeException.Reason.INVALID_BOUNDS, oversized.reason());
    }

    @Test public void decodeResultSeparatesPixelStateAndNoChangeEffectsAndNotifiesLayoutChanges() {
        DecodeResult stateUpdate = DecodeResult.stateUpdate(EncodingId.ARD_MVS, 133L, 100L, 200L);
        assertEquals(DecodeEffect.STATE_UPDATE, stateUpdate.effect());
        assertFalse(stateUpdate.updatesPixels());
        assertEquals(0L, stateUpdate.pixelCount());
        assertEquals(0L, stateUpdate.rawReferenceBytes());
        assertTrue(stateUpdate.dirtyRects().isEmpty());

        DecodeResult noChange = DecodeResult.noPixelChange(EncodingId.ARD_MVS, 0, 0, 64, 64, 24L, 50L, 90L, 64);
        assertEquals(DecodeEffect.NO_PIXEL_CHANGE, noChange.effect());
        assertFalse(noChange.updatesPixels());
        assertEquals(0L, noChange.pixelCount());
        assertEquals(64, noChange.tilesDecoded());
        assertEquals(0, noChange.tilesChanged());

        var dirty = java.util.List.of(
                new DecodeResult.DirtyRect(0, 0, 8, 8),
                new DecodeResult.DirtyRect(56, 56, 8, 8));
        DecodeResult partial = DecodeResult.partialPixelUpdate(
                EncodingId.ARD_MVS, 0, 0, 64, 64, 120L, 10L, 20L, 512L, 128L, dirty, 64, 2);
        assertEquals(DecodeEffect.PIXEL_UPDATE, partial.effect());
        assertTrue(partial.updatesPixels());
        assertEquals(128L, partial.pixelCount());
        assertEquals(2, partial.dirtyRects().size());
        assertEquals(2, partial.tilesChanged());

        AtomicInteger layoutSeen = new AtomicInteger();
        try (EncodingRegistry reg = new EncodingRegistry()) {
            reg.register(new RectangleDecoder() {
                @Override public int encodingId() { return EncodingId.ARD_MVS; }
                @Override public DecodeResult decode(DataInputStream in, RectangleHeader h, DecodeContext c) {
                    return stateUpdate;
                }
                @Override public void onLayoutChanged(long layoutGeneration) {
                    layoutSeen.set((int) layoutGeneration);
                }
            });
            reg.onLayoutChanged(7L);
            assertEquals(7, layoutSeen.get());
        }
    }
}
