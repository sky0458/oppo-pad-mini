package io.github.externalvnc.service;

import io.github.externalvnc.common.FrameCapture;
import io.github.externalvnc.common.FrameDelivery;
import io.github.externalvnc.common.FrameMetadata;
import io.github.externalvnc.common.FramePipelineProgress;
import io.github.externalvnc.common.FrameRegion;
import io.github.externalvnc.common.SessionMetrics;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.Executor;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;
import java.util.function.Predicate;

/**
 * Owns the bounded UI frame delivery queue, trusted complete-framebuffer baseline promotion
 * (FR-04), exact multi-rect full-screen coverage check (FIX-03), overload coalescing, and
 * UI-thread draining for one attached {@link SessionService.Observer} (FR-11).
 */
final class FrameDeliveryCoordinator {
    final SessionService.Observer observer;
    private final Executor ui;
    private final LongSupplier clock;
    private final FrameSyncCoordinator syncState;
    private final ArrayDeque<SessionService.Frame> frames = new ArrayDeque<>(4);
    private boolean scheduled;
    private final NativeStatusMailbox nativeStatus;

    private long lastLog;
    private long generation = -1L;
    private long lastEnqueuedSequence;
    private int storedPixels;

    FrameDeliveryCoordinator(SessionService.Observer observer, Executor ui,
                             LongSupplier clock, FrameSyncCoordinator syncState) {
        this.observer = observer;
        this.ui = ui;
        this.clock = clock;
        this.syncState = syncState;
        nativeStatus = new NativeStatusMailbox(ui);
    }

    long lastLogNs() { return lastLog; }
    void setLastLogNs(long nowNs) { lastLog = nowNs; }

    SessionService.Frame prepare(long epoch, FrameDelivery delivery) {
        if (delivery.nativePixels()) return new SessionService.Frame(delivery, clock.getAsLong());
        return prepare(epoch, delivery.javaCapture());
    }

    SessionService.Frame prepare(long epoch, FrameCapture capture) {
        FrameMetadata meta = capture.metadata();
        int stored = capture.pixels() == null ? capture.regions().stream().mapToInt(FrameRegion::pixelCount).sum()
                : capture.pixels().length;
        return new SessionService.Frame(epoch, meta.frameGeneration(), meta.frameSequence(), capture.width(),
                capture.height(), capture.pixels(), capture.regions(), clock.getAsLong(), stored,
                meta.decodedAtNs(), meta.publishedAtNs(), capture.pixels() != null,
                meta.pixelUpdateObserved(), meta.encodingObservationGeneration(), meta.snapshotIdentity());
    }

    boolean apply(SessionService.Frame frame) {
        observer.onFrame(frame);
        return acknowledged(frame);
    }

    void applyAsync(SessionService.Frame frame, Executor worker, BooleanSupplier current,
                    java.util.function.Consumer<Boolean> done) {
        observer.onFrameAsync(frame, worker, ui, current,
                applied -> done.accept(applied && acknowledged(frame)));
    }

    boolean workerReady(long revision) { return observer.nativeWorkerReady(revision); }

    long postWorker(SessionService.Frame frame, long revision, BooleanSupplier current) {
        return observer.onNativeFrameWorker(frame, revision, current);
    }

    boolean prepareNative(SessionService.Frame frame, long revision, Executor worker, BooleanSupplier current,
                          java.util.function.Consumer<SessionService.NativePostResult> done) {
        return observer.prepareNativeFrame(frame, revision, worker, current, done);
    }

    void dispatchSpecialStatus(Runnable status, Runnable complete) {
        try {
            ui.execute(() -> {
                try { status.run(); } finally { complete.run(); }
            });
        } catch (java.util.concurrent.RejectedExecutionException rejected) {
            complete.run();
        }
    }

    void publishWorkerStatus(SessionService.Frame frame, long revision, long atNs, BooleanSupplier admit) {
        nativeStatus.publish(() -> {
            if (admit.getAsBoolean()) observer.onNativeFrameStatus(frame, revision, atNs);
        });
    }

    private boolean acknowledged(SessionService.Frame frame) {
        return syncState.appliedSequence() == frame.sequence
                && (frame.nativeDelivery == null || syncState.appliedGeneration() == frame.generation);
    }

    synchronized void enqueue(long epoch, long expectedGeneration,
                              FrameMetadata meta, int w, int h,
                              List<FrameRegion> regions, int[] framebuffer, boolean pixelsOwned,
                              SessionMetrics metrics, FramePipelineProgress pipeline,
                              BooleanSupplier stillActive,
                              Predicate<SessionService.Frame> acceptsFrame) {
        if (meta == null || meta.framebufferTainted()) return;
        long gen = meta.frameGeneration();
        long sequence = meta.frameSequence();
        if (!stillActive.getAsBoolean() || gen != expectedGeneration) return;
        if (generation == gen && sequence <= lastEnqueuedSequence) return;
        boolean fullRegions = isFullScreenRegions(regions, w, h);
        boolean uiNeedsBaseline = syncState.needsBaseline(gen);
        boolean canPromoteTrustedBaseline = uiNeedsBaseline
                && meta.framebufferCompleteTrusted()
                && framebuffer != null
                && w > 0 && h > 0
                && framebuffer.length == (long) w * h;
        if (syncState.isSuppressingUntrustedDeltas() && !fullRegions && !canPromoteTrustedBaseline) {
            return;
        }
        int dirty = regions == null ? (framebuffer == null ? 0 : framebuffer.length)
                : regions.stream().mapToInt(FrameRegion::pixelCount).sum();
        int fbLen = framebuffer == null ? dirty : framebuffer.length;
        boolean overloaded = frames.size() >= 4 || storedPixels + dirty > fbLen;
        long now = clock.getAsLong();
        if (fullRegions || canPromoteTrustedBaseline || generation != gen || overloaded) {
            if (generation == gen && overloaded && !frames.isEmpty()) metrics.collapsed();
            frames.clear();
            FrameRegion only = fullRegions && regions != null && regions.size() == 1 ? regions.get(0) : null;
            int[] seed = seedPixels(only, w, h, framebuffer, pixelsOwned);
            frames.add(new SessionService.Frame(epoch, gen, sequence, w, h, seed, null,
                    now, seed.length,
                    meta.decodedAtNs(), meta.publishedAtNs(), true,
                    meta.pixelUpdateObserved(), meta.encodingObservationGeneration(), meta.snapshotIdentity()));
            storedPixels = seed.length;
        } else {
            frames.add(new SessionService.Frame(epoch, gen, sequence, w, h, null, regions,
                    now, dirty,
                    meta.decodedAtNs(), meta.publishedAtNs(), false,
                    meta.pixelUpdateObserved(), meta.encodingObservationGeneration(), meta.snapshotIdentity()));
            storedPixels += dirty;
        }
        generation = gen;
        lastEnqueuedSequence = sequence;
        SessionService.Frame first = frames.peekFirst();
        pipeline.recordFrameEnqueued(gen, sequence, frames.size(),
                first == null ? 0L : first.queuedAt(), now);
        recordDepth(metrics, pipeline);
        if (!scheduled) {
            scheduled = true;
            ui.execute(() -> drain(metrics, pipeline, stillActive, acceptsFrame));
        }
    }

    private void recordDepth(SessionMetrics metrics, FramePipelineProgress pipeline) {
        SessionService.Frame first = frames.peekFirst();
        long oldest = first == null ? 0L : first.queuedAt();
        metrics.renderQueue(frames.size(), oldest);
        pipeline.recordRenderQueueState(frames.size(), oldest);
    }

    private void drain(SessionMetrics metrics, FramePipelineProgress pipeline,
                       BooleanSupplier stillActive, Predicate<SessionService.Frame> acceptsFrame) {
        for (int i = 0; i < 2; i++) {
            SessionService.Frame frame;
            synchronized (this) {
                if (!stillActive.getAsBoolean()) return;
                frame = frames.poll();
                if (frame == null) {
                    scheduled = false;
                    return;
                }
                storedPixels -= frame.storedPixels();
                recordDepth(metrics, pipeline);
            }
            if (acceptsFrame.test(frame)) observer.onFrame(frame);
        }
        ui.execute(() -> drain(metrics, pipeline, stillActive, acceptsFrame));
    }

    private static int[] seedPixels(FrameRegion region, int width, int height, int[] pixels, boolean owned) {
        if (region != null && region.x == 0 && region.y == 0 && region.width == width && region.height == height
                && region.isPackedArray()) return region.argb;
        return owned ? pixels : pixels.clone();
    }

    /** Accepts both single-rectangle and tiled full-screen updates as trusted seeds. */
    static boolean isFullScreenRegions(List<FrameRegion> regions, int w, int h) {
        if (regions == null) return true;
        if (w <= 0 || h <= 0 || regions.isEmpty()) return false;
        if (regions.size() == 1) {
            FrameRegion r = regions.get(0);
            return r.x == 0 && r.y == 0 && r.width == w && r.height == h;
        }
        long areaSum = 0L;
        int n = regions.size();
        int[] ys = new int[n * 2 + 2];
        int yCount = 0;
        ys[yCount++] = 0;
        ys[yCount++] = h;
        for (int i = 0; i < n; i++) {
            FrameRegion r = regions.get(i);
            if (r.width <= 0 || r.height <= 0) continue;
            int x0 = Math.max(0, r.x), x1 = Math.min(w, r.x + r.width);
            int y0 = Math.max(0, r.y), y1 = Math.min(h, r.y + r.height);
            if (x1 <= x0 || y1 <= y0) continue;
            areaSum += (long) (x1 - x0) * (y1 - y0);
            ys[yCount++] = y0;
            ys[yCount++] = y1;
        }
        if (areaSum < (long) w * h) return false;
        Arrays.sort(ys, 0, yCount);
        int[] xs = new int[n * 2];
        for (int yi = 0; yi + 1 < yCount; yi++) {
            int bandTop = ys[yi], bandBot = ys[yi + 1];
            if (bandBot <= bandTop) continue;
            int intervals = 0;
            for (int i = 0; i < n; i++) {
                FrameRegion r = regions.get(i);
                if (r.width <= 0 || r.height <= 0) continue;
                int y0 = Math.max(0, r.y), y1 = Math.min(h, r.y + r.height);
                if (y0 <= bandTop && y1 >= bandBot) {
                    int x0 = Math.max(0, r.x), x1 = Math.min(w, r.x + r.width);
                    if (x1 > x0) {
                        xs[intervals * 2] = x0;
                        xs[intervals * 2 + 1] = x1;
                        intervals++;
                    }
                }
            }
            if (intervals == 0) return false;
            int covered = 0;
            while (covered < w) {
                int best = covered;
                for (int k = 0; k < intervals; k++) {
                    if (xs[k * 2] <= covered && xs[k * 2 + 1] > best) {
                        best = xs[k * 2 + 1];
                    }
                }
                if (best == covered) return false;
                covered = best;
            }
        }
        return true;
    }
}
