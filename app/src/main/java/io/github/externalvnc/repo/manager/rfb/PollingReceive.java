package io.github.externalvnc.repo.manager.rfb;

import io.github.externalvnc.repo.manager.rfb.codec.WireInput;
import java.io.Closeable;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Objects;
import java.util.function.BooleanSupplier;

/** Reader-owned polling adapter. No Android dependency or FD ownership
 * knowledge escapes the connectivity factory. Zero means a poll timeout. */
final class PollingReceive implements TcpDialer.DirectReceive {
    private final WireInput.DirectReader reader;
    private final BooleanSupplier active;
    private final Closeable resource;
    private boolean closed;

    PollingReceive(WireInput.DirectReader reader, BooleanSupplier active, Closeable resource) {
        this.reader = Objects.requireNonNull(reader);
        this.active = Objects.requireNonNull(active);
        this.resource = Objects.requireNonNull(resource);
    }

    @Override public int read(ByteBuffer target) throws IOException {
        while (!closed && active.getAsBoolean()) {
            int count = reader.read(target);
            if (count != 0) return count;
        }
        throw new IOException("Native receive cancelled");
    }

    @Override public void close() throws IOException {
        if (closed) return;
        closed = true;
        resource.close();
    }
}
