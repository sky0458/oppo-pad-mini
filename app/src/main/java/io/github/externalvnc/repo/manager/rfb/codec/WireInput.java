package io.github.externalvnc.repo.manager.rfb.codec;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.util.Objects;

/** Single protocol reader. The same buffer survives authentication and direct
 * receive, so prefetched bytes cannot be lost at the handshake boundary. */
public final class WireInput extends DataInputStream {
    private static final int BUFFER_BYTES = 65536;
    @FunctionalInterface public interface DirectReader {
        int read(ByteBuffer target) throws IOException;
    }

    private final Buffered source;
    private final DirectReader configuredReader;
    private volatile DirectReader activeReader;
    // Sole reader owns the counters; watchdog reads published totals. Publish
    // once per payload, not on every fragmented socket read.
    private long directBytes, bufferedBytes, directReads;
    private volatile long publishedDirectBytes, publishedBufferedBytes, publishedDirectReads;

    public WireInput(InputStream input, DirectReader reader) {
        this(new Buffered(input), reader);
    }

    private WireInput(Buffered source, DirectReader reader) {
        super(source);
        this.source = source;
        this.configuredReader = reader;
    }

    /** Reader-only; authentication retains Socket InputStream timeout semantics. */
    public void activateDirect() { activeReader = configuredReader; }
    public boolean directEnabled() { return activeReader != null; }

    /** Install a reader-owned platform backend before the first payload. */
    public void activateDirect(DirectReader reader) {
        if (activeReader != null || reader == null) throw new IllegalStateException("Invalid direct receiver");
        activeReader = reader;
    }

    public String receiveSummary() {
        return "wireReceiveV=1 direct=" + directEnabled() + " directBytes=" + publishedDirectBytes
                + " bufferedBytes=" + publishedBufferedBytes + " directReads=" + publishedDirectReads;
    }

    /** Read exactly bytes, consuming buffered prefix before touching the socket.
     * Caller must not retry on another backend after partial consumption. */
    boolean readDirect(ByteBuffer target, int bytes, DecodeContext context) throws IOException {
        if (!directEnabled() || !target.isDirect()) return false;
        if (bytes < 0 || bytes > target.capacity() || target.isReadOnly())
            throw new IOException("Invalid direct receive bounds");
        target.clear();
        target.limit(bytes);
        try {
            int prefix = source.drain(target);
            bufferedBytes += prefix;
            report(context, prefix);
            while (target.position() < bytes) {
                int end = target.position() + Math.min(bytes - target.position(), BUFFER_BYTES);
                target.limit(end);
                while (target.hasRemaining()) readChunk(target);
                report(context, end);
            }
            return true;
        } finally {
            target.limit(target.capacity());
            publishedDirectBytes = directBytes;
            publishedBufferedBytes = bufferedBytes;
            publishedDirectReads = directReads;
        }
    }

    private void readChunk(ByteBuffer target) throws IOException {
        int count = activeReader.read(target);
        if (count < 0) throw new EOFException("Truncated direct payload");
        if (count == 0) throw new IOException("Blocking direct receive made no progress");
        directReads++;
        directBytes += count;
    }

    private static void report(DecodeContext context, int consumed) {
        if (context != null && consumed > 0)
            context.progress().onPayloadConsumed(consumed, context.nowNanos());
    }

    private static final class Buffered extends BufferedInputStream {
        Buffered(InputStream input) {
            super(Objects.requireNonNull(input), BUFFER_BYTES);
        }

        /** No mark/reset is used by the RFB protocol. Drain only bytes actually
         * already read from the original socket, with no additional read-ahead. */
        synchronized int drain(ByteBuffer target) throws IOException {
            if (buf == null) throw new IOException("Receive buffer closed");
            if (markpos >= 0) throw new IOException("Cannot direct read with active mark");
            int n = Math.min(count - pos, target.remaining());
            target.put(buf, pos, n);
            pos += n;
            return n;
        }
    }
}
