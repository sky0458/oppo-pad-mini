package io.github.externalvnc.repo.manager.rfb.codec;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Per-transport registry mapping RFB pixel encoding IDs to dedicated RectangleDecoder instances.
 * Never shared across physical connections; closing releases every registered decoder.
 */
public final class EncodingRegistry implements AutoCloseable {
    private final Map<Integer, RectangleDecoder> decoders = new LinkedHashMap<>();
    private boolean closed;

    public void register(RectangleDecoder decoder) {
        if (closed) throw new IllegalStateException("EncodingRegistry is closed");
        Objects.requireNonNull(decoder, "decoder");
        decoders.put(decoder.encodingId(), decoder);
    }

    public RectangleDecoder find(int encodingId) {
        return closed ? null : decoders.get(encodingId);
    }

    public boolean supports(int encodingId) {
        return !closed && decoders.containsKey(encodingId);
    }

    public Set<Integer> registeredIds() {
        return Collections.unmodifiableSet(new LinkedHashSet<>(decoders.keySet()));
    }

    public void onResize(int width, int height) {
        if (closed) return;
        for (RectangleDecoder decoder : decoders.values()) {
            decoder.onResize(width, height);
        }
    }

    public void onLayoutChanged(long layoutGeneration) {
        if (closed) return;
        for (RectangleDecoder decoder : decoders.values()) {
            decoder.onLayoutChanged(layoutGeneration);
        }
    }

    public boolean isClosed() { return closed; }

    /**
     * Reader teardown: close every decoder before releasing the owning transport's pixel budget,
     * including when a decoder reports a cleanup failure. The reader calls this once at retirement.
     */
    public void closeAndRelease(Runnable releaseOwner) {
        Objects.requireNonNull(releaseOwner, "releaseOwner");
        try {
            close();
        } finally {
            releaseOwner.run();
        }
    }

    @Override public void close() {
        if (closed) return;
        closed = true;
        RuntimeException failure = null;
        for (RectangleDecoder decoder : decoders.values()) {
            try {
                decoder.close();
            } catch (RuntimeException error) {
                if (failure == null) failure = error;
                else failure.addSuppressed(error);
            }
        }
        decoders.clear();
        if (failure != null) throw failure;
    }
}
