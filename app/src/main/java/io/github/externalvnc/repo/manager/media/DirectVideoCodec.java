package io.github.externalvnc.repo.manager.media;

import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaFormat;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.view.Surface;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;

/** Single decoder/output binding. Replace only after its borrowed Surface is retired. */
public final class DirectVideoCodec implements AutoCloseable {
    public enum Failure { HARDWARE_UNAVAILABLE, CODEC, REFERENCE_RESET, FORMAT_CHANGED, SURFACE_RETIRE }

    /** Callbacks run on the decoder owner and must not block or throw. */
    public interface Listener {
        void rendered(long generation, long outputToken, long frameId, long renderNanos);
        void failed(long generation, long outputToken, Failure failure);
        /** Called after codec release returns. The Surface owner may now release or reuse it. */
        void retired(long generation, long outputToken);
    }

    private static final int IN_FLIGHT = 8;
    private final long generation, outputToken;
    private final int expectedWidth, expectedHeight;
    private final EncodedVideoQueue queue = new EncodedVideoQueue();
    private final Listener listener;
    private final HandlerThread thread = new HandlerThread("hp-direct-video");
    private final Handler handler;
    private final AtomicBoolean wakeQueued = new AtomicBoolean();
    private final AtomicBoolean closing = new AtomicBoolean();
    private final ArrayDeque<Integer> inputs = new ArrayDeque<>(IN_FLIGHT);
    private final Map<Long, Long> decoding = new HashMap<>();
    private final Map<Long, Long> rendering = new LinkedHashMap<>();
    private final CountDownLatch released = new CountDownLatch(1);
    private volatile boolean quiescent;
    private MediaCodec codec;
    private long ticket, newestOutputFrame, newestInputFrame;

    /**
     * Takes a dedicated configured format (including Annex B csd buffers); caller must not mutate
     * it. This codec owns the queue; offer sends four-byte-prefix AUs without waiting.
     * Never changes codec, profile, dimensions or chroma to rescue a failed qualification.
     */
    public DirectVideoCodec(String hardwareName, MediaFormat format, Surface surface,
                            int fps, long generation, long outputToken, Listener listener) {
        if (generation <= 0 || outputToken <= 0) throw new IllegalArgumentException("Missing video scope");
        expectedWidth = format.getInteger(MediaFormat.KEY_WIDTH);
        expectedHeight = format.getInteger(MediaFormat.KEY_HEIGHT);
        if (expectedWidth <= 0 || expectedHeight <= 0) throw new IllegalArgumentException("Missing video size");
        Objects.requireNonNull(surface);
        queue.begin(generation, fps);
        this.listener = Objects.requireNonNull(listener);
        this.generation = generation;
        this.outputToken = outputToken;
        thread.start();
        handler = new Handler(thread.getLooper());
        handler.post(() -> open(hardwareName, format, surface));
    }

    private void open(String name, MediaFormat format, Surface surface) {
        if (closing.get()) return;
        try {
            if (!surface.isValid() || !qualifies(name, format)) {
                fail(Failure.HARDWARE_UNAVAILABLE);
                return;
            }
            codec = MediaCodec.createByCodecName(name);
            codec.setCallback(new Callbacks(), handler);
            codec.setOnFrameRenderedListener(this::onRendered, handler);
            codec.configure(format, surface, null, 0);
            codec.start();
        } catch (IOException | RuntimeException unavailable) {
            fail(Failure.CODEC);
        }
    }

    private static boolean qualifies(String name, MediaFormat format) {
        String mime = format.getString(MediaFormat.KEY_MIME);
        if (!MediaFormat.MIMETYPE_VIDEO_AVC.equals(mime) && !MediaFormat.MIMETYPE_VIDEO_HEVC.equals(mime))
            return false;
        for (MediaCodecInfo info : new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos()) {
            if (info.getName().equals(name) && !info.isEncoder() && confirmedHardware(info))
                return info.getCapabilitiesForType(mime).isFormatSupported(format);
        }
        return false;
    }

    private static boolean confirmedHardware(MediaCodecInfo info) {
        if (Build.VERSION.SDK_INT >= 29) return info.isHardwareAccelerated() && !info.isSoftwareOnly();
        // Older platform APIs cannot distinguish vendor software from hardware reliably.
        return false;
    }

    public EncodedVideoQueue.Admission offer(EncodedVideoQueue.Unit unit, long nowNs) {
        if (closing.get()) return EncodedVideoQueue.Admission.STALE;
        var status = queue.offer(unit, nowNs);
        if (status == EncodedVideoQueue.Admission.ACCEPTED
                || status == EncodedVideoQueue.Admission.RESTART_REQUIRED) signalInput();
        return status;
    }

    private void signalInput() {
        if (!closing.get() && wakeQueued.compareAndSet(false, true)) handler.post(() -> {
            wakeQueued.set(false);
            feedSafely();
        });
    }

    private void feedSafely() {
        try {
            feed();
        } catch (RuntimeException error) {
            fail(Failure.CODEC);
        }
    }

    private void feed() {
        while (!closing.get() && codec != null && !inputs.isEmpty() && decoding.size() < IN_FLIGHT) {
            var unit = queue.poll(generation, System.nanoTime());
            if (unit == null) break;
            if (!submit(unit)) {
                fail(Failure.REFERENCE_RESET);
                return;
            }
        }
        if (queue.restartRequired(generation)) fail(Failure.REFERENCE_RESET);
    }

    private boolean submit(EncodedVideoQueue.Unit unit) {
        if (unit.bands() != 1 || unit.band() != 0 || unit.submittedMask() != 1 || !unit.frameEnd())
            return false;
        // A compressed gap invalidates references even when transport did not mark it.
        if (newestInputFrame != 0 && unit.frameId() - newestInputFrame != 1) return false;
        int index = inputs.removeFirst();
        ByteBuffer buffer = codec.getInputBuffer(index);
        if (buffer == null) return false;
        buffer.clear();
        if (ticket == Long.MAX_VALUE || !CodecAccessUnit.write(unit.payload(), buffer)) return false;
        // Codec echoes this ticket. No assumption about a shared RTP/platform clock.
        long stamp = ++ticket;
        decoding.put(stamp, unit.frameId());
        codec.queueInputBuffer(index, 0, unit.payloadBytes(), stamp, 0);
        newestInputFrame = unit.frameId();
        return true;
    }

    private final class Callbacks extends MediaCodec.Callback {
        @Override public void onInputBufferAvailable(MediaCodec source, int index) {
            if (!current(source)) return;
            if (inputs.size() >= IN_FLIGHT) {
                fail(Failure.REFERENCE_RESET);
                return;
            }
            inputs.addLast(index);
            feedSafely();
        }

        @Override public void onOutputBufferAvailable(MediaCodec source, int index, MediaCodec.BufferInfo info) {
            if (!current(source)) return;
            try {
                output(source, index, info);
                feed();
            } catch (RuntimeException error) {
                fail(Failure.CODEC);
            }
        }

        @Override public void onError(MediaCodec source, MediaCodec.CodecException error) {
            if (current(source)) fail(Failure.CODEC);
        }

        @Override public void onOutputFormatChanged(MediaCodec source, MediaFormat format) {
            if (!current(source)) return;
            try {
                if (visibleExtent(format, MediaFormat.KEY_WIDTH, "crop-left", "crop-right") != expectedWidth
                        || visibleExtent(format, MediaFormat.KEY_HEIGHT, "crop-top", "crop-bottom") != expectedHeight)
                    fail(Failure.FORMAT_CHANGED);
            } catch (RuntimeException error) {
                fail(Failure.CODEC);
            }
        }
    }

    private static int visibleExtent(MediaFormat format, String sizeKey, String startKey, String endKey) {
        int size = format.getInteger(sizeKey);
        boolean hasStart = format.containsKey(startKey), hasEnd = format.containsKey(endKey);
        if (!(hasStart || hasEnd)) return size;
        if (!(hasStart && hasEnd)) return -1;
        int start = format.getInteger(startKey), end = format.getInteger(endKey);
        return start >= 0 && end >= start && end < size ? end - start + 1 : -1;
    }

    private void output(MediaCodec source, int index, MediaCodec.BufferInfo info) {
        if ((info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
            source.releaseOutputBuffer(index, false);
            return;
        }
        Long frame = decoding.remove(info.presentationTimeUs);
        if (frame == null || (info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
            fail(Failure.REFERENCE_RESET);
            return;
        }
        // Dropping an already decoded picture does not drop codec references.
        boolean present = frame > newestOutputFrame;
        if (present) {
            newestOutputFrame = frame;
            if (rendering.size() == IN_FLIGHT) rendering.remove(rendering.keySet().iterator().next());
            rendering.put(info.presentationTimeUs, frame);
            // The synthetic input ticket is not a presentation clock. For a
            // SurfaceView ask for the first vsync at/after the local timestamp.
            source.releaseOutputBuffer(index, System.nanoTime());
        } else {
            source.releaseOutputBuffer(index, false);
        }
    }

    private void onRendered(MediaCodec source, long stamp, long renderNanos) {
        if (!current(source)) return;
        Long frame = rendering.remove(stamp);
        if (frame == null) return;
        try {
            listener.rendered(generation, outputToken, frame, renderNanos);
        } catch (RuntimeException failure) {
            fail(Failure.CODEC);
        }
    }

    private boolean current(MediaCodec source) { return !closing.get() && source == codec; }

    private void fail(Failure failure) {
        if (!closing.compareAndSet(false, true)) return;
        try {
            listener.failed(generation, outputToken, failure);
        } finally {
            release();
        }
    }

    @Override public void close() {
        if (closing.compareAndSet(false, true)) handler.post(this::release);
    }

    /**
     * Exact binding barrier for surfaceDestroyed. Never declares success on a timeout.
     * Owner callbacks must never wait for the Surface thread or invoke this method.
     */
    public boolean stopAndAwaitSurface(long expectedGeneration, long expectedOutputToken) {
        if (expectedGeneration != generation || expectedOutputToken != outputToken) return false;
        if (Looper.myLooper() == handler.getLooper()) throw new IllegalStateException("Cannot await codec owner");
        close();
        boolean interrupted = false;
        for (;;) {
            try {
                released.await();
                break;
            } catch (InterruptedException error) {
                interrupted = true;
            }
        }
        if (interrupted) Thread.currentThread().interrupt();
        return quiescent;
    }

    private void release() {
        queue.retire(generation);
        MediaCodec retiring = codec;
        codec = null;
        inputs.clear();
        decoding.clear();
        rendering.clear();
        try {
            if (retiring != null) retiring.release();
            quiescent = true;
        } catch (RuntimeException failure) {
            listener.failed(generation, outputToken, Failure.SURFACE_RETIRE);
        } finally {
            released.countDown();
            thread.quitSafely();
        }
        if (quiescent) listener.retired(generation, outputToken);
    }
}
