package io.github.externalvnc.repo.manager.rfb.codec;

import io.github.externalvnc.repo.manager.rfb.FramebufferState;
import io.github.externalvnc.repo.manager.rfb.codec.ard.mvs.MvsPacketReader;
import java.io.DataInputStream;
import java.io.IOException;
import java.util.function.IntPredicate;
import java.util.function.LongSupplier;

/**
 * Alpha.3 wire-to-native candidate. Owns all currently advertised pixel encodings
 * with transport-scoped codec state and replaceable geometry; no Java canonical pixels.
 * RFB production control-plane and output integration remain separate gates.
 */
public final class NativeWireSession implements AutoCloseable {
    private static final long LIMIT = 160L * 1024 * 1024;
    private final NativeFrameSession session;
    private final NativeWireGeometry geometry;
    private final NativeLosslessReader lossless;
    private final DecodeContext context;
    private final NativeWireRectangles rectangles;
    private final NativeReaderTiming timing = new NativeReaderTiming(System::nanoTime, NativeFrameSession::threadCpuNanos,
            Boolean.parseBoolean(System.getProperty("externalvnc.readerTiming", "true")));
    private final NativeWirePublication publication;
    private boolean closed;
    private boolean updating;
    private long affectedPixels;
    private long lastPixelDecodedAtNs;

    /** Read once on the RFB thread for the exact geometry, not during a presentation. */
    public record ArenaAdmission(boolean requested, String reason, int width, int height, long requiredBytes,
                                 long nativeBudgetBytes, long mappedBytes, int nativeStatus) {
        public String fields() {
            return "uvppRequested=" + requested + " uvppReason=" + reason + " geometry=" + width + "x" + height
                    + " uvppRequiredBytes=" + requiredBytes + " uvppBudgetBytes=" + nativeBudgetBytes
                    + " sharedArenaBytes=" + mappedBytes + " uvppNativeStatus=" + nativeStatus;
        }
    }

    public record RectangleOutcome(DecodeResult result) {
        public DecodeEffect effect() { return result.effect(); }
        public long affectedPixels() { return result.affectedPixels(); }
    }
    public record UpdateOutcome(long sequence, long affectedPixels, boolean hasDamage) {
        public UpdateOutcome(long sequence, long affectedPixels) {
            this(sequence, affectedPixels, affectedPixels > 0);
        }
        public boolean publishable() { return sequence > 0 && affectedPixels > 0; }
    }

    /** Exact native version and its reader-side timing evidence, published together. */
    public record Publication(UpdateOutcome outcome, long decodedAtNs, long committedAtNs) { }

    /** A lease and its matching immutable publication; no pixels or mutable reader state escape. */
    public record PublishedLease(Publication publication, NativeFrameSession.Lease lease) implements AutoCloseable {
        @Override public void close() { lease.close(); }
    }

    private NativeWireSession(NativeFrameSession session, NativeWireGeometry geometry, NativeLosslessReader lossless,
                              DecodeContext context, boolean apple) {
        this.session = session;
        this.publication = new NativeWirePublication(session, context::nowNanos);
        this.geometry = geometry;
        this.lossless = lossless;
        this.context = context;
        this.rectangles = new NativeWireRectangles(session, geometry, lossless, context, apple, timing);
    }

    private static boolean supported(PixelFormat format) {
        return format.isRgb565Le() || format.isRgb888Le();
    }

    private static int wireBytes(int width, int height) {
        return MvsPacketReader.maxPayloadBytes(width, height);
    }

    public static long requiredBytes(int width, int height, int tileWidth, int tileHeight, int outputStride) {
        return requiredBytes(width, height, tileWidth, tileHeight, outputStride, false);
    }

    public static long requiredBytes(int width, int height, int tileWidth, int tileHeight, int outputStride,
                                     boolean incremental) {
        long store = NativeFrameSession.requiredBytes(width, height, tileWidth, tileHeight, outputStride, incremental);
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
        return open(logical, transport, geometry, width, height, tileWidth, tileHeight, outputStride,
                pixelBudget, codecBudget, format, apple, clock, progress, false);
    }

    public static NativeWireSession open(long logical, long transport, long geometry, int width, int height,
                                         int tileWidth, int tileHeight, int outputStride,
                                         long pixelBudget, long codecBudget, PixelFormat format, boolean apple,
                                         LongSupplier clock, DecodeProgressObserver progress, boolean incremental) {
        return open(logical, transport, geometry, width, height, tileWidth, tileHeight, outputStride,
                pixelBudget, codecBudget, format, apple, clock, progress, incremental, false);
    }

    /** One frozen opt-in per connection; budget or ABI rejection keeps the existing store. */
    public static NativeWireSession open(long logical, long transport, long geometry, int width, int height,
                                         int tileWidth, int tileHeight, int outputStride,
                                         long pixelBudget, long codecBudget, PixelFormat format, boolean apple,
                                         LongSupplier clock, DecodeProgressObserver progress, boolean incremental,
                                         boolean requestSharedArena) {
        if (!supported(format) || !Boolean.parseBoolean(System.getProperty("externalvnc.nativeZlib", "true"))) return null;
        var spec = new NativeWireGeometry.Spec(width, height, tileWidth, tileHeight, outputStride,
                Math.min(pixelBudget, LIMIT), incremental, requestSharedArena);
        if (!spec.fits()) return null;
        var session = NativeFrameSession.CodecSelection.open(logical, transport, geometry, width, height,
                tileWidth, tileHeight, outputStride, spec.nativeBudget(), codecBudget, incremental, spec.canRequestMapping());
        return session == null ? null : allocate(session, spec, format, apple, clock, progress);
    }

    private static NativeWireSession allocate(NativeFrameSession session, NativeWireGeometry.Spec spec,
                                              PixelFormat format, boolean apple, LongSupplier clock,
                                              DecodeProgressObserver progress) {
        NativeWireGeometry geometry = null;
        NativeLosslessReader lossless = null;
        try {
            geometry = new NativeWireGeometry(session, spec);
            // Metadata-only context: no resize or Java pixel allocation.
            var context = new DecodeContext(format, new FramebufferState(), clock, apple, progress);
            lossless = new NativeLosslessReader(session, context);
            return new NativeWireSession(session, geometry, lossless, context, apple);
        } catch (RuntimeException | LinkageError | OutOfMemoryError failure) {
            try {
                if (lossless != null) lossless.close();
            } finally {
                try { if (geometry != null) geometry.close(); }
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
                long geometry = in.readLong();
                RectangleHeader h = new RectangleHeader((int) (geometry >>> 48), (int) (geometry >>> 32) & 0xffff,
                        (int) (geometry >>> 16) & 0xffff, (int) geometry & 0xffff, in.readInt());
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
        timing.startBegin();
        session.begin();
        timing.endBegin();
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
            RectangleOutcome result = new RectangleOutcome(rectangles.decode(in, h));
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
            timing.startCommit();
            var result = publication.commit(affectedPixels, lastPixelDecodedAtNs);
            timing.endCommit();
            return result;
        } finally {
            updating = false;
        }
    }

    /** Reader-owned geometry change; codec streams remain transport-scoped. */
    public synchronized void resize(long generation, int width, int height, int stride) throws IOException {
        if (closed) throw new IOException("Native session closed");
        publication.invalidate();
        geometry.resize(generation, width, height, stride);
        affectedPixels = 0;
        lastPixelDecodedAtNs = 0;
    }

    /** Called also for metadata/control-plane failures during the enclosing update. */
    public synchronized void abortUpdate() {
        if (!updating) return;
        updating = false;
        session.abort();
    }

    /** Invoked by the socket reader, not a presentation or input thread. */
    public synchronized boolean mvsStats(long[] destination) {
        return !closed && session.mvsStats(destination);
    }

    public synchronized boolean setMvsProfiling(boolean enabled) {
        return !closed && session.setMvsProfiling(enabled);
    }

    public synchronized boolean mvsProfileStats(long[] destination) {
        return !closed && session.mvsProfileStats(destination);
    }

    public synchronized boolean storeStats(long[] destination) {
        return !closed && session.storeStats(destination);
    }

    public synchronized long sharedArenaBytes() { return session.sharedArenaBytes(); }

    public synchronized ArenaAdmission arenaAdmission() { return geometry.admission(); }

    public synchronized long reservedBytes() { return geometry.reservedBytes(session.sharedArenaBytes()); }

    public synchronized String readerTimingSummary() { return timing.summary(); }

    public String codecPolicy() { return session.codecPolicy(); }

    public NativeFrameSession.Lease acquire(long outputGeneration) {
        var published = acquirePublished(outputGeneration);
        return published == null ? null : published.lease();
    }

    /** Capture cannot observe a native commit before its matching publication evidence. */
    public PublishedLease acquirePublished(long outputGeneration) {
        return publication.acquire(outputGeneration);
    }

    @Override public synchronized void close() {
        if (closed) return;
        closed = true;
        publication.retire();
        try { abortUpdate(); }
        finally { release(); }
    }

    private void release() {
        try { lossless.close(); }
        finally {
            try { geometry.close(); }
            finally { session.close(); }
        }
    }
}
