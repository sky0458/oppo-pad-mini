package io.github.externalvnc.repo.manager.rfb;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.ByteBuffer;
import io.github.externalvnc.repo.manager.rfb.codec.WireInput;
import java.util.function.LongSupplier;
import io.github.externalvnc.common.SessionMetrics;

/** Tracks actual socket operations underneath the protocol's buffered streams. */
final class SocketProgress {
    private final SessionMetrics metrics;
    private final LongSupplier clock;
    volatile long lastRead, lastWrite, readingSince, writingSince;

    SocketProgress(SessionMetrics metrics, LongSupplier clock) {
        this.metrics = metrics;
        this.clock = clock;
        lastRead = clock.getAsLong();
    }

    InputStream input(InputStream socket) {
        return new InputStream() {
            private final byte[] single = new byte[1];

            @Override public int available() throws IOException { return socket.available(); }

            @Override public int read() throws IOException {
                return read(single, 0, 1) < 0 ? -1 : single[0] & 0xff;
            }

            @Override public int read(byte[] bytes, int offset, int length) throws IOException {
                beginRead();
                try {
                    int count = socket.read(bytes, offset, length);
                    recordRead(count);
                    return count;
                } finally { endRead(); }
            }
        };
    }

    // The watchdog observes these volatile timestamps during the blocking call.
    private void beginRead() { readingSince = clock.getAsLong(); }
    private void endRead() { readingSince = 0; }

    private void recordRead(int count) {
        if (count > 0) {
            lastRead = clock.getAsLong();
            metrics.read(count);
        }
    }

    int readDirect(WireInput.DirectReader reader, ByteBuffer target) throws IOException {
        beginRead();
        try {
            int n = reader.read(target);
            recordRead(n);
            return n;
        } finally { endRead(); }
    }

    /**
     * Keep channel writes independent of the socket adapter's blocking-mode
     * monitor. A reader may hold that monitor while waiting for the server's
     * next message; the server may itself be waiting for our request.
     * The channel remains blocking and owned by TcpDialer for its lifetime.
     */
    OutputStream output(Socket socket) throws IOException {
        var channel = socket.getChannel();
        if (channel == null) return output(socket.getOutputStream());
        return output(new OutputStream() {
            private final byte[] single = new byte[1];

            @Override public void write(int value) throws IOException {
                single[0] = (byte) value;
                write(single, 0, 1);
            }

            @Override public void write(byte[] bytes, int offset, int length) throws IOException {
                var buffer = ByteBuffer.wrap(bytes, offset, length);
                while (buffer.hasRemaining()) {
                    if (channel.write(buffer) <= 0)
                        throw new IOException("Blocking channel write made no progress");
                }
            }
        });
    }

    OutputStream output(OutputStream socket) {
        return new OutputStream() {
            private final byte[] single = new byte[1];

            @Override public void flush() throws IOException {
                writingSince = clock.getAsLong();
                try {
                    socket.flush();
                    lastWrite = clock.getAsLong();
                } finally {
                    writingSince = 0;
                }
            }

            @Override public void write(int value) throws IOException {
                single[0] = (byte) value;
                write(single, 0, 1);
            }

            @Override public void write(byte[] bytes, int offset, int length) throws IOException {
                writingSince = clock.getAsLong();
                try {
                    socket.write(bytes, offset, length);
                    lastWrite = clock.getAsLong();
                    metrics.written(length);
                } finally {
                    writingSince = 0;
                }
            }
        };
    }
}
