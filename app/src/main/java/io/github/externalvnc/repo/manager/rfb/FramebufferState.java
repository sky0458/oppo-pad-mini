package io.github.externalvnc.repo.manager.rfb;

import io.github.externalvnc.common.FrameRegion;
import io.github.externalvnc.repo.manager.rfb.codec.DecodeException;
import io.github.externalvnc.repo.manager.rfb.codec.EncodingId;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BooleanSupplier;

/**
 * Reader-owned framebuffer pixels, validity coverage, generation and frame sequence.
 * Initial zeroes are never publishable until every pixel of the current generation is valid.
 *
 * <p>The pixel lock guards framebuffer mutations and copies. An update in progress may release
 * the lock during isolated wire reads while the publication fence still protects the whole message.
 */
public final class FramebufferState {
    public static final int MAX_PIXELS = 16_777_216;

    /** Isolated copy owned by frame delivery. Recipients can adopt it for read-only rendering. */
    public record FullSnapshot(long generation, long sequence, int width, int height, int[] pixels) { }

    record Surface(int width, int height, int[] storage, FrameCoverage validity) { }

    private final ReentrantLock lock = new ReentrantLock(true);
    private final BooleanSupplier uncommittedPixels;
    private volatile int width;
    private volatile int height;
    private volatile long generation;
    private long sequence;
    private int[] pixels;
    private FrameCoverage coverage;
    private boolean tainted;

    public FramebufferState() { this(() -> false); }

    FramebufferState(BooleanSupplier uncommittedPixels) { this.uncommittedPixels = uncommittedPixels; }

    public void lock() { lock.lock(); }
    public void unlock() { lock.unlock(); }

    boolean updateInProgress() { return uncommittedPixels.getAsBoolean(); }

    public boolean tryLock(long timeoutMs) throws InterruptedException {
        return lock.tryLock(Math.max(0L, timeoutMs), TimeUnit.MILLISECONDS);
    }

    public int width() { return width; }
    public int height() { return height; }
    public long generation() { return generation; }
    public long sequence() { return sequence; }
    public long nextSequence() { return ++sequence; }
    /**
     * Borrowed mutable array for the reader and its decoders while holding the framebuffer lock.
     * Callers may write their rectangle only. Publish regions or snapshots across threads and
     * discard this reference before releasing the lock.
     */
    public int[] pixels() { return pixels; }
    public boolean isTainted() { return tainted; }

    /** Replaces the framebuffer buffer and advances generation. */
    public long resize(int nextWidth, int nextHeight) throws DecodeException {
        return install(allocate(nextWidth, nextHeight, checkedPixels(nextWidth, nextHeight)));
    }

    static Surface allocate(int width, int height, int count) {
        return new Surface(width, height, new int[count], new FrameCoverage(width, height));
    }

    long install(Surface surface) {
        pixels = surface.storage();
        coverage = surface.validity();
        width = surface.width();
        height = surface.height();
        tainted = false;
        return ++generation;
    }

    /** Native canonical owner: geometry and identity only, without Java coverage or pixels. */
    long installMetadata(int nextWidth, int nextHeight) throws DecodeException {
        checkedPixels(nextWidth, nextHeight);
        return install(new Surface(nextWidth, nextHeight, null, null));
    }

    void releaseStorage() {
        pixels = null;
        coverage = null;
        tainted = true;
    }

    static int checkedPixels(int nextWidth, int nextHeight) throws DecodeException {
        if (nextWidth < 1 || nextHeight < 1 || (long) nextWidth * nextHeight > MAX_PIXELS) {
            throw new DecodeException(DecodeException.Reason.INVALID_BOUNDS, EncodingId.DESKTOP_SIZE,
                    "Invalid framebuffer " + nextWidth + "x" + nextHeight);
        }
        return nextWidth * nextHeight;
    }

    public boolean containsRect(int x, int y, int w, int h) {
        return pixels != null && w > 0 && h > 0 && x >= 0 && y >= 0
                && (long) x + w <= width && (long) y + h <= height;
    }

    public void markValid(int x, int y, int w, int h) {
        if (coverage != null) coverage.mark(x, y, w, h);
    }

    public boolean isValid(int x, int y, int w, int h) {
        return !tainted && containsRect(x, y, w, h) && coverage != null && coverage.isValid(x, y, w, h);
    }

    public void copyRect(int sourceX, int sourceY, int x, int y, int w, int h) throws DecodeException {
        if (!containsRect(x, y, w, h) || !containsRect(sourceX, sourceY, w, h)) {
            throw new DecodeException(DecodeException.Reason.INVALID_BOUNDS, EncodingId.COPY_RECT,
                    "CopyRect outside framebuffer");
        }
        coverage.copy(sourceX, sourceY, x, y, w, h, pixels);
    }

    /** Marks the current framebuffer state untrustworthy after a decode or protocol failure. */
    public void markTainted() { tainted = true; }

    public boolean isComplete() {
        return !tainted && coverage != null && coverage.complete();
    }

    /**
     * Clones the complete validated framebuffer and allocates the next monotonic sequence number.
     * Caller MUST hold {@link #lock()} so pixel copy and sequence ordering remain atomic with updates.
     */
    public FullSnapshot snapshotFullLocked() {
        if (updateInProgress() || !isComplete()) return null;
        int[] copy = pixels.clone();
        long seq = nextSequence();
        return new FullSnapshot(generation, seq, width, height, copy);
    }

    /** Attempts a bounded thread-safe full snapshot without blocking indefinitely behind slow reads. */
    public FullSnapshot trySnapshotFull(long timeoutMs) throws InterruptedException {
        if (!tryLock(timeoutMs)) return null;
        try {
            return snapshotFullLocked();
        } finally {
            unlock();
        }
    }

    public FrameRegion snapshotRegion(int x, int y, int w, int h) {
        int[] copy = new int[w * h];
        copyRegion(x, y, w, h, copy);
        return new FrameRegion(x, y, w, h, copy);
    }

    void copyRegion(int x, int y, int w, int h, int[] destination) {
        copyRegion(x, y, w, h, destination, 0);
    }

    void copyRegion(int x, int y, int w, int h, int[] destination, int offset) {
        for (int row = 0; row < h; row++) {
            System.arraycopy(pixels, (y + row) * width + x, destination, offset + row * w, w);
        }
    }
}
