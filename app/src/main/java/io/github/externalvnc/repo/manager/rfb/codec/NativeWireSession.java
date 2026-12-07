package io.github.externalvnc.repo.manager.rfb.codec;

import io.github.externalvnc.repo.manager.rfb.FramebufferState;
import io.github.externalvnc.repo.manager.rfb.codec.ard.mvs.MvsPacketReader;
import java.io.DataInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.function.IntPredicate;
import java.util.function.LongSupplier;

/**
 * Alpha.3 wire-to-native candidate. Owns all currently advertised pixel encodings
 * for one fixed geometry; no Java canonical pixels are created. RFB control-plane
 * metadata, geometry changes, and recovery are still integration gates.
 */
public final class NativeWireSession implements AutoCloseable {
    private static final long LIMIT = 160L * 1024 * 1024;
    private final NativeFrameSession session;
    private final NativeWireMemory memory;
    private final NativeLosslessReader lossless;
    private final DecodeContext context;
    private final int width, height;
    private final boolean apple;
    // The reader monitor may be held during socket reads. Never use it for capture.
    private final Object publicationLock = new Object();
    private Publication latestPublication;
    private boolean publicationClosed;
    private boolean closed;
    private boolean updating;
    private long affectedPixels;
    private long lastPixelDecodedAtNs;

    public record RectangleOutcome(DecodeEffect effect, long affectedPixels) { }
    public record UpdateOutcome(long sequence, long affectedPixels) {
        public boolean publishable() { return sequence > 0 && affectedPixels > 0; }
    }

    /** Exact native version and its reader-side timing evidence, published together. */
    public record Publication(UpdateOutcome outcome, long decodedAtNs, long committedAtNs) { }

    /** A lease and its matching immutable publication; no pixels or mutable reader state escape. */
    public record PublishedLease(Publication publication, NativeFrameSession.Lease lease) implements AutoCloseable {
        @Override public void close() { lease.close(); }
    }

    private NativeWireSession(NativeFrameSession session, NativeWireMemory memory, NativeLosslessReader lossless,
                              DecodeContext context, int width, int height, boolean apple) {
        this.session = session;
        this.memory = memory;
        this.lossless = lossless;
        this.context = context;
        this.width = width;
        this.height = height;
        this.apple = apple;
    }

    private static boolean supported(PixelFormat format) {
        return format.isRgb565Le() || format.isRgb888Le();
    }

    private static int wireBytes(int width, int height) {
        return MvsPacketReader.maxPayloadBytes(width, height);
    }

    public static long requiredBytes(int width, int height, int tileWidth, int tileHeight, int outputStride) {
        long store = NativeFrameSession.requiredBytes(width, height, tileWidth, tileHeight, outputStride);
        return store < 0 ? -1 : store + wireBytes(width, height) + NativeLosslessReader.RESERVATION_BYTES;
    }

    public static NativeWireSession open(long logical, long transport, long geometry, int width, int height,
                                         int tileWidth, int tileHeight, int outputStride,
                                         long pixelBudget, long codecBudget, PixelFormat format, boolean apple) {
        return open(logical, transport, geometry, width, height, tileWidth, tileHeight, outputStride,
                pixelBudget, codecBudget, format, apple, System::nanoTime, DecodeProgressObserver.NONE);
    }

    /** Production control-plane clock and progress are injected; no Java pixel surface is allocated. */
    public static NativeWireSession open(long logical, long transport, long geometry, int width, int height,
                                         int tileWidth, int tileHeight, int outputStride,
                                         long pixelBudget, long codecBudget, PixelFormat format, boolean apple,
                                         LongSupplier clock, DecodeProgressObserver progress) {
        if (!supported(format) || !Boolean.parseBoolean(System.getProperty("externalvnc.nativeZlib", "true"))) return null;
        long required = requiredBytes(width, height, tileWidth, tileHeight, outputStride);
        long budget = Math.min(pixelBudget, LIMIT);
        if (required < 0 || required > budget) return null;
        int wire = wireBytes(width, height);
        long remaining = budget - wire - NativeLosslessReader.RESERVATION_BYTES;
        var session = NativeFrameSession.open(logical, transport, geometry, width, height,
                tileWidth, tileHeight, outputStride, remaining, codecBudget);
        if (session == null) return null;
        return allocate(session, width, height, wire, format, apple, clock, progress);
    }

    private static NativeWireSession allocate(NativeFrameSession session, int width, int height, int wire,
                                              PixelFormat format, boolean apple, LongSupplier clock,
                                              DecodeProgressObserver progress) {
        NativeWireMemory memory = null;
        NativeLosslessReader lossless = null;
        try {
            memory = new NativeWireMemory(wire);
            // Metadata-only context: no resize or Java pixel allocation.
            var context = new DecodeContext(format, new FramebufferState(), clock, apple, progress);
            lossless = new NativeLosslessReader(session, context);
            return new NativeWireSession(session, memory, lossless, context, width, height, apple);
        } catch (RuntimeException | LinkageError | OutOfMemoryError failure) {
            try {
                if (lossless != null) lossless.close();
            } finally {
                try { if (memory != null) memory.close(); }
                finally { session.close(); }
            }
            return null;
        }
    }

    /** Reads exactly count pixel rectangles after the control-plane update header.
     * Metadata must be handled by the control plane, not silently consumed as pixels.
     * A malformed/unsupported rectangle retires the whole transaction and its stream state.
     */
    public synchronized long readUpdate(DataInputStream in, int count, IntPredicate advertised) throws IOException {
        if (closed || count < 0 || count > 65535) throw new IOException("Invalid native update");
        beginUpdate();
        try {
            for (int i = 0; i < count; i++) {
                RectangleHeader h = new RectangleHeader(in.readUnsignedShort(), in.readUnsignedShort(),
                        in.readUnsignedShort(), in.readUnsignedShort(), in.readInt());
                readRectangle(in, h, advertised);
            }
            return finishUpdate().sequence();
        } finally {
            if (updating) abortUpdate();
        }
    }

    /** The RFB reader may interleave validated control-plane metadata between pixel rectangles. */
    public synchronized void beginUpdate() throws IOException {
        if (closed || updating) throw new IOException("Invalid native transaction start");
        session.begin();
        affectedPixels = 0;
        lastPixelDecodedAtNs = 0;
        updating = true;
    }

    public synchronized RectangleOutcome readRectangle(DataInputStream in, RectangleHeader h, IntPredicate advertised)
            throws IOException {
        if (!updating) throw new IOException("No native transaction");
        boolean success = false;
        try {
            if (!advertised.test(h.encodingId()))
                throw new DecodeException(DecodeException.Reason.UNADVERTISED_ENCODING, h.encodingId(), "Unadvertised encoding");
            RectangleOutcome result = rectangle(in, h);
            affectedPixels += result.affectedPixels();
            if (result.affectedPixels() > 0) lastPixelDecodedAtNs = context.nowNanos();
            success = true;
            return result;
        } catch (IllegalStateException failure) {
            throw new DecodeException(DecodeException.Reason.INVALID_DATA, h.encodingId(),
                    "Native rectangle transaction failed", failure);
        } finally {
            try { if (!success) abortUpdate(); }
            finally { context.progress().onRectangleEnd(); }
        }
    }

    public synchronized UpdateOutcome finishUpdate() throws IOException {
        if (!updating) throw new IOException("No native transaction");
        try {
            // Only the commit and metadata publication are fenced against acquisition.
            // The potentially long socket read and decoder calls never hold this lock.
            synchronized (publicationLock) {
                var outcome = new UpdateOutcome(session.commitAuto(), affectedPixels);
                if (outcome.sequence() > 0) {
                    latestPublication = new Publication(outcome, lastPixelDecodedAtNs, context.nowNanos());
                }
                return outcome;
            }
        } finally {
            updating = false;
        }
    }

    /** Called also for metadata/control-plane failures during the enclosing update. */
    public synchronized void abortUpdate() {
        if (!updating) return;
        updating = false;
        session.abort();
    }

    private RectangleOutcome rectangle(DataInputStream in, RectangleHeader h) throws IOException {
        ByteBuffer wire = memory.buffer();
        if (h.encodingId() == EncodingId.ARD_MVS && apple) {
            return mvs(in, h, wire);
        }
        validate(h);
        switch (h.encodingId()) {
            case EncodingId.RAW -> lossless.raw(in, h, wire);
            case EncodingId.ZLIB -> lossless.compressed(in, h, false);
            case EncodingId.ZRLE -> lossless.zrle(in, h, wire);
            case EncodingId.COPY_RECT -> copy(in, h);
            case EncodingId.ARD_THOUSANDS -> {
                if (!apple) throw unsupported(h);
                lossless.compressed(in, h, true);
            }
            default -> throw unsupported(h);
        }
        return new RectangleOutcome(DecodeEffect.PIXEL_UPDATE, (long) h.width() * h.height());
    }

    private void copy(DataInputStream in, RectangleHeader h) throws IOException {
        var progress = context.progress();
        progress.onRectangleStart(h.encodingId(), h.width(), h.height(), 4, context.nowNanos());
        int sourceX = in.readUnsignedShort();
        int sourceY = in.readUnsignedShort();
        progress.onPayloadConsumed(4, context.nowNanos());
        progress.onPayloadCompleted(context.nowNanos());
        session.copyRect(sourceX, sourceY, h.x(), h.y(), h.width(), h.height());
        progress.onDecodeProgress(0, (long) h.width() * h.height(), context.nowNanos());
    }

    private RectangleOutcome mvs(DataInputStream in, RectangleHeader h, ByteBuffer wire) throws IOException {
        long length = Integer.toUnsignedLong(in.readInt());
        if (length < 1 || length > MvsPacketReader.maxPayloadBytes(h.width(), h.height())
                || length > wire.capacity())
            throw new DecodeException(DecodeException.Reason.INVALID_LENGTH, h.encodingId(), "Invalid MVS payload");
        var progress = context.progress();
        progress.onRectangleStart(h.encodingId(), h.width(), h.height(), length, context.nowNanos());
        NativeLosslessReader.readDirect(in, wire, (int) length, context);
        progress.onPayloadCompleted(context.nowNanos());
        boolean quant = (wire.get(0) & 255) == MvsPacketReader.UPDATE_QUANTIZATION;
        if (!quant) validate(h);
        long changed = session.mvs(h.x(), h.y(), h.width(), h.height(), wire, (int) length);
        progress.onDecodeProgress(length, changed, context.nowNanos());
        DecodeEffect effect = quant ? DecodeEffect.STATE_UPDATE
                : changed == 0 ? DecodeEffect.NO_PIXEL_CHANGE : DecodeEffect.PIXEL_UPDATE;
        return new RectangleOutcome(effect, changed);
    }

    private void validate(RectangleHeader h) throws DecodeException {
        if (h.width() <= 0 || h.height() <= 0 || (long) h.x() + h.width() > width
                || (long) h.y() + h.height() > height)
            throw new DecodeException(DecodeException.Reason.INVALID_BOUNDS, h.encodingId(), "Native rectangle bounds");
    }

    private static DecodeException unsupported(RectangleHeader h) {
        return new DecodeException(DecodeException.Reason.UNKNOWN_ENCODING, h.encodingId(), "Unsupported native pixel encoding");
    }

    public NativeFrameSession.Lease acquire(long outputGeneration) {
        var published = acquirePublished(outputGeneration);
        return published == null ? null : published.lease();
    }

    /** Capture cannot observe a native commit before its matching publication evidence. */
    public PublishedLease acquirePublished(long outputGeneration) {
        synchronized (publicationLock) {
            if (publicationClosed || latestPublication == null) return null;
            var lease = session.acquire(outputGeneration);
            if (lease == null) return null;
            if (lease.sequence() != latestPublication.outcome().sequence()) {
                lease.close();
                throw new IllegalStateException("Native publication sequence mismatch");
            }
            return new PublishedLease(latestPublication, lease);
        }
    }

    @Override public synchronized void close() {
        if (closed) return;
        closed = true;
        synchronized (publicationLock) {
            publicationClosed = true;
            latestPublication = null;
        }
        try { abortUpdate(); }
        finally { release(); }
    }

    private void release() {
        try { lossless.close(); }
        finally {
            try { memory.close(); }
            finally { session.close(); }
        }
    }
}
