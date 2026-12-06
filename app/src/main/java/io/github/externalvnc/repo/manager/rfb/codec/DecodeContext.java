package io.github.externalvnc.repo.manager.rfb.codec;

import io.github.externalvnc.repo.manager.rfb.FramebufferState;
import java.io.IOException;
import java.util.Objects;
import java.util.function.LongSupplier;

/**
 * Per-transport context passed serially from the reader thread to each RectangleDecoder.
 * Holds small reusable transport-scoped byte scratch buffers so mixed-encoding sessions avoid
 * retaining full-rectangle arrays per decoder; stateful Inflaters stay strictly private per decoder.
 * Decoders borrow the scratch arrays during a rectangle and must release their references before
 * returning. The reader serializes all use and callers never publish scratch data as frame pixels.
 */
public final class DecodeContext {
    public static final int STREAM_CHUNK_BYTES = 32 * 1024;

    @FunctionalInterface
    public interface PayloadRead<T> { T read() throws IOException; }

    public interface ReadGate { <T> T read(PayloadRead<T> packet) throws IOException; }

    private final PixelFormat pixelFormat;
    private final FramebufferState framebuffer;
    private final LongSupplier clock;
    private final boolean appleServer;
    private final DecodeProgressObserver progress;
    private final ReadGate readGate;
    private final byte[] compressedChunk = new byte[STREAM_CHUNK_BYTES];
    private final byte[] inflateChunk = new byte[STREAM_CHUNK_BYTES];
    private final byte[] flushScratch = new byte[32];
    private byte[] wideRowScratch = new byte[0];

    public DecodeContext(PixelFormat pixelFormat, FramebufferState framebuffer,
                         LongSupplier clock, boolean appleServer) {
        this(pixelFormat, framebuffer, clock, appleServer, DecodeProgressObserver.NONE);
    }

    public DecodeContext(PixelFormat pixelFormat, FramebufferState framebuffer,
                         LongSupplier clock, boolean appleServer, DecodeProgressObserver progress) {
        this(pixelFormat, framebuffer, clock, appleServer, progress, null);
    }

    public DecodeContext(PixelFormat pixelFormat, FramebufferState framebuffer,
                         LongSupplier clock, boolean appleServer, DecodeProgressObserver progress, ReadGate readGate) {
        this.pixelFormat = Objects.requireNonNull(pixelFormat, "pixelFormat");
        this.framebuffer = Objects.requireNonNull(framebuffer, "framebuffer");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.appleServer = appleServer;
        this.progress = progress == null ? DecodeProgressObserver.NONE : progress;
        this.readGate = readGate;
    }

    public PixelFormat pixelFormat() { return pixelFormat; }
    public FramebufferState framebuffer() { return framebuffer; }
    public long nowNanos() { return clock.getAsLong(); }
    public boolean appleServer() { return appleServer; }
    public DecodeProgressObserver progress() { return progress; }

    /** The supplied operation may use private wire buffers but must never inspect or mutate pixels. */
    public <T> T readPayload(PayloadRead<T> packet) throws IOException {
        return readGate == null ? packet.read() : readGate.read(packet);
    }

    /** Fixed 32 KiB chunk buffer for streaming compressed input from the RFB socket. */
    public byte[] compressedChunk() { return compressedChunk; }

    /** Fixed 32 KiB chunk buffer for streaming inflated output on the reader thread. */
    public byte[] inflateChunk() { return inflateChunk; }

    /** Fixed 32-byte scratch buffer for draining zlib SYNC_FLUSH stream boundaries. */
    public byte[] flushScratch() { return flushScratch; }

    /**
     * Returns a reusable strip/row buffer of at least minBytes. Reuses the fixed 32 KiB inflateChunk
     * whenever minBytes fits (covering up to 8192 px wide 32 bpp rows with zero extra allocation).
     */
    public byte[] stripBuffer(int minBytes) {
        if (minBytes <= inflateChunk.length) return inflateChunk;
        if (wideRowScratch.length < minBytes) {
            wideRowScratch = new byte[minBytes];
        }
        return wideRowScratch;
    }

    public void validateBounds(RectangleHeader header) throws DecodeException {
        if (!framebuffer.containsRect(header.x(), header.y(), header.width(), header.height())) {
            throw new DecodeException(DecodeException.Reason.INVALID_BOUNDS, header.encodingId(),
                    "Rectangle outside framebuffer: " + header.x() + "," + header.y()
                            + " " + header.width() + "x" + header.height()
                            + " in " + framebuffer.width() + "x" + framebuffer.height());
        }
    }
}
