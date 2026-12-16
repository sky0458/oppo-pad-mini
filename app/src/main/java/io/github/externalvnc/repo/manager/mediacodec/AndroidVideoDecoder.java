package io.github.externalvnc.repo.manager.mediacodec;

import android.media.Image;
import android.media.MediaCodec;
import android.media.MediaFormat;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * A single-owner, synchronous Android AVC decoder for already-validated local input.
 * Delivers borrowed output images, without choosing wire formats, rendering, or keeping a queue.
 */
final class AndroidVideoDecoder implements AutoCloseable {
    enum Input { ACCEPTED, WOULD_BLOCK, STALE }
    enum Output { PROGRESS, WOULD_BLOCK, END, STALE }

    @FunctionalInterface
    interface FrameSink {
        void accept(long presentationUs, Image image) throws IOException;
    }

    private static final long POLL_US = 5_000;
    private final Thread owner = Thread.currentThread();
    private final MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
    private final int maxUnitBytes;
    private final AtomicBoolean outputBorrowed = new AtomicBoolean();
    private MediaCodec codec;
    private long generation, lastPresentationUs = -1;
    private boolean endQueued, closed;

    AndroidVideoDecoder(int maxUnitBytes) {
        if (maxUnitBytes <= 0) throw new IllegalArgumentException("Expected a positive access-unit limit");
        this.maxUnitBytes = maxUnitBytes;
    }

    /** Retire the old instance, then configure a fresh instance with the approved codec data. */
    String restart(long nextGeneration, MediaFormat verifiedFormat) throws IOException {
        requireOwner();
        if (closed) throw new IllegalStateException("Decoder already closed");
        if (nextGeneration <= generation) throw new IllegalArgumentException("Expected a newer decoder generation");
        if (!MediaFormat.MIMETYPE_VIDEO_AVC.equals(verifiedFormat.getString(MediaFormat.KEY_MIME)))
            throw new IllegalArgumentException("Expected an AVC configuration");
        releaseActive();
        generation = nextGeneration;
        lastPresentationUs = -1;
        endQueued = false;
        codec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
        try {
            codec.configure(verifiedFormat, null, null, 0);
            codec.start();
            return codec.getName();
        } catch (RuntimeException failure) {
            discardAfter(failure);
            throw failure;
        }
    }

    Input submit(long expected, ByteBuffer payload, long presentationUs, boolean verifiedSync) throws IOException {
        requireOwner();
        if (!current(expected)) return Input.STALE;
        int size = Objects.requireNonNull(payload).remaining();
        if (size <= 0 || size > maxUnitBytes) throw new IllegalArgumentException("Invalid AVC access-unit length");
        int flags = verifiedSync ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0;
        return write(payload, size, presentationUs, flags);
    }

    Input end(long expected, long presentationUs) throws IOException {
        requireOwner();
        if (!current(expected)) return Input.STALE;
        return write(null, 0, presentationUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
    }

    private Input write(ByteBuffer payload, int size, long presentationUs, int flags) throws IOException {
        if (endQueued || presentationUs <= lastPresentationUs)
            throw new IllegalStateException("Unexpected AVC input order");
        try {
            int index = codec.dequeueInputBuffer(POLL_US);
            if (index < 0) return Input.WOULD_BLOCK;
            if (payload != null) fill(index, payload, size);
            codec.queueInputBuffer(index, 0, size, presentationUs, flags);
            lastPresentationUs = presentationUs;
            endQueued = flags == MediaCodec.BUFFER_FLAG_END_OF_STREAM;
            return Input.ACCEPTED;
        } catch (IOException | RuntimeException failure) {
            discardAfter(failure);
            throw failure;
        }
    }

    private void fill(int index, ByteBuffer payload, int size) throws IOException {
        ByteBuffer target = codec.getInputBuffer(index);
        if (target == null || target.capacity() < size) throw new IOException("AVC input buffer cannot hold unit");
        target.clear();
        target.put(payload.duplicate());
    }

    Output poll(long expected, FrameSink sink) throws IOException {
        requireOwner();
        if (!current(expected)) return Output.STALE;
        try {
            int index = codec.dequeueOutputBuffer(info, POLL_US);
            if (index == MediaCodec.INFO_TRY_AGAIN_LATER) return Output.WOULD_BLOCK;
            if (index < 0) return Output.PROGRESS; // Format and buffer-availability notifications.
            deliver(index, sink);
            return (info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0 ? Output.END : Output.PROGRESS;
        } catch (IOException | RuntimeException failure) {
            discardAfter(failure);
            throw failure;
        }
    }

    private void deliver(int index, FrameSink sink) throws IOException {
        MediaCodec active = codec;
        outputBorrowed.set(true);
        try {
            if (info.size <= 0 || (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) return;
            try (Image image = active.getOutputImage(index)) {
                if (image == null) throw new IOException("Decoded image is not available for pixel evidence");
                sink.accept(info.presentationTimeUs, image);
            }
        } finally {
            try {
                active.releaseOutputBuffer(index, false);
            } finally {
                outputBorrowed.set(false);
            }
        }
    }

    private boolean current(long expected) {
        return codec != null && expected == generation;
    }

    private void discardAfter(Throwable original) {
        try {
            releaseActive();
        } catch (RuntimeException cleanup) {
            if (cleanup != original) original.addSuppressed(cleanup);
        }
    }

    private void releaseActive() {
        MediaCodec old = codec;
        codec = null;
        if (old != null) old.release();
    }

    @Override public void close() {
        requireOwner();
        closed = true;
        releaseActive();
    }

    private void requireOwner() {
        if (Thread.currentThread() != owner) throw new IllegalStateException("Decoder called outside its owner");
        if (outputBorrowed.get()) throw new IllegalStateException("Decoder operation during a borrowed output callback");
    }
}
