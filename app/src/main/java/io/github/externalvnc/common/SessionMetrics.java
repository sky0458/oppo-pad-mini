package io.github.externalvnc.common;

import static io.github.externalvnc.common.LatencyHistogram.LATENCY_MS;
import static io.github.externalvnc.common.LatencyHistogram.percentile;
import static io.github.externalvnc.common.LatencyHistogram.record;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.function.LongSupplier;

/** Per-transport counters and latency histograms. A fixed ring retains at most 20 seconds. */
public final class SessionMetrics {
    public static final long WINDOW_NS = 2_000_000_000L;
    private static final int WINDOWS = 10;
    private static final int[] TRACKED_ENCODINGS = {
            EncodingCapabilities.ENCODING_RAW,
            EncodingCapabilities.ENCODING_COPY_RECT,
            EncodingCapabilities.ENCODING_ZLIB,
            EncodingCapabilities.ENCODING_ZRLE,
            EncodingCapabilities.ENCODING_ARD_THOUSANDS,
            EncodingCapabilities.ENCODING_ARD_MVS,
            Integer.MIN_VALUE // OTHER
    };
    private static final int SLOT_OTHER = TRACKED_ENCODINGS.length - 1;

    public enum Stage { PAYLOAD_READ, DECODE, LOCK_WAIT, LOCK_HELD, COPY, UI_QUEUE, DRAW, DECODE_TO_DRAW,
        READER_LOCK_WAIT, READER_LOCK_HELD, CAPTURE_LOCK_WAIT, CAPTURE_LOCK_HELD, PIXEL_COMMIT, PIXEL_PLAN, CAPTURE_START_DELAY, CAPTURE_DURATION,
        PRESENTATION_INTERVAL, PRESENTATION_OVERRUN }

    public record Performance(long elapsedNs, long payloadP95Ms, long decodeP50Ms, long decodeP95Ms,
                              long decodeP99Ms, long lockWaitP95Ms, long lockHeldP95Ms, long copyP95Ms,
                              long uiQueueP95Ms, long drawP95Ms, long decodeToDrawP95Ms, long copyBytes,
                              long copyNs, int fullCopies, int baselineCopies, int committed, int published,
                              long protocolUpdates, long decodedPixels, long applyWorkNs, PixelCopyStats pixels,
                              long readerWaitP95Ms, long readerHeldP95Ms, long captureWaitP95Ms,
                              long captureHeldP95Ms, long commitP95Ms, long planP95Ms, long planWorkNs,
                              Presentation presentation) { }

    public record Presentation(int targetFps, float captureFps, float applyFps, float drawFps, int attempts,
                               long schedulingDelayP95Ms, long captureP95Ms, long intervalP95Ms,
                               int deadlineMisses, long skippedSlots, int captureRetryExhaustions,
                               long overrunP50Ms, long overrunP95Ms, long overrunP99Ms) { }

    public record ControlWindow(long number, long startedAtNs, Sample rates, Performance stages) { }

    public record Sample(long elapsedNs, long rxBytes, long txBytes,
                         int received, int applied, int drawn, int requests, int fullRequests,
                         int collapsedFrames, int dirtyPercent, int inputCount, int inputPeak,
                         int renderDepth, long renderAgeMs, int inputDepth, long inputAgeMs,
                         long firstByteP90Ms, long decodeP90Ms, long applyP90Ms,
                         long inputWaitP90Ms, long inputWaitP95Ms, long sendP90Ms,
                         int renderPeak, long peakRenderAgeMs, long decodeP50Ms, long decodeP95Ms,
                         long applyP50Ms, long applyP95Ms, long inputWaitP50Ms) {
        private float rate(int count) { return elapsedNs >= WINDOW_NS ? count * 1e9f / elapsedNs : -1; }
        public float receiveFps() { return rate(received); }
        public float applyFps() { return rate(applied); }
        public float drawFps() { return rate(drawn); }
        public float rxMbps() { return elapsedNs >= WINDOW_NS ? rxBytes * 8000f / elapsedNs : -1; }
        public float txMbps() { return elapsedNs >= WINDOW_NS ? txBytes * 8000f / elapsedNs : -1; }
    }

    private static final class EncodingSlot {
        long rects, pixels, payloadBytes, rawReferenceBytes, readNs, decodeNs, errors;
        final int[] decodeHistogram = new int[LATENCY_MS.length];

        void reset() {
            rects = pixels = payloadBytes = rawReferenceBytes = readNs = decodeNs = errors = 0;
            Arrays.fill(decodeHistogram, 0);
        }

        void add(EncodingSlot source) {
            rects += source.rects;
            pixels += source.pixels;
            payloadBytes += source.payloadBytes;
            rawReferenceBytes += source.rawReferenceBytes;
            readNs += source.readNs;
            decodeNs += source.decodeNs;
            errors += source.errors;
            for (int i = 0; i < LATENCY_MS.length; i++) {
                decodeHistogram[i] += source.decodeHistogram[i];
            }
        }
    }

    private static final class Bucket {
        long interval = -1, rx, tx, dirty, oldestRenderMs;
        int received, applied, drawn, requests, full, collapsed, input, inputPeak, renderPeak;
        final int[] firstByte = new int[LATENCY_MS.length], decode = firstByte.clone(),
                apply = firstByte.clone(), wait = firstByte.clone(), send = firstByte.clone();
        final EncodingSlot[] encodings = new EncodingSlot[TRACKED_ENCODINGS.length];
        final int[][] stages = new int[Stage.values().length][LATENCY_MS.length];
        final PixelCopyStats.Window pixels = new PixelCopyStats.Window();
        long copyBytes, copyNs, protocolUpdates, decodedPixels, applyWorkNs, planWorkNs;
        int fullCopies, baselineCopies, committed, published;
        int captures, captureAttempts, deadlineMisses, captureRetryExhaustions;
        long skippedSlots;

        Bucket() {
            Arrays.setAll(encodings, ignored -> new EncodingSlot());
        }

        void reset(long next) {
            interval = next;
            rx = tx = dirty = oldestRenderMs = 0;
            received = applied = drawn = requests = full = collapsed = input = inputPeak = renderPeak = 0;
            fullCopies = baselineCopies = committed = published = 0;
            captures = captureAttempts = deadlineMisses = captureRetryExhaustions = 0;
            skippedSlots = 0;
            copyBytes = copyNs = protocolUpdates = decodedPixels = applyWorkNs = planWorkNs = 0;
            pixels.reset();
            for (int[] histogram : new int[][]{firstByte, decode, apply, wait, send})
                Arrays.fill(histogram, 0);
            for (int[] histogram : stages) Arrays.fill(histogram, 0);
            for (EncodingSlot slot : encodings) slot.reset();
        }

        void add(Bucket source) {
            rx += source.rx;
            tx += source.tx;
            dirty += source.dirty;
            received += source.received;
            applied += source.applied;
            drawn += source.drawn;
            requests += source.requests;
            full += source.full;
            collapsed += source.collapsed;
            input += source.input;
            inputPeak = Math.max(inputPeak, source.inputPeak);
            renderPeak = Math.max(renderPeak, source.renderPeak);
            copyBytes += source.copyBytes;
            copyNs += source.copyNs;
            fullCopies += source.fullCopies;
            baselineCopies += source.baselineCopies;
            committed += source.committed;
            published += source.published;
            captures += source.captures;
            captureAttempts += source.captureAttempts;
            deadlineMisses += source.deadlineMisses;
            captureRetryExhaustions += source.captureRetryExhaustions;
            skippedSlots += source.skippedSlots;
            protocolUpdates += source.protocolUpdates;
            decodedPixels += source.decodedPixels;
            applyWorkNs += source.applyWorkNs;
            planWorkNs += source.planWorkNs;
            pixels.merge(source.pixels);
            oldestRenderMs = Math.max(oldestRenderMs, source.oldestRenderMs);
            for (int i = 0; i < LATENCY_MS.length; i++) {
                firstByte[i] += source.firstByte[i];
                decode[i] += source.decode[i];
                apply[i] += source.apply[i];
                wait[i] += source.wait[i];
                send[i] += source.send[i];
            }
            for (int stage = 0; stage < stages.length; stage++) {
                for (int i = 0; i < LATENCY_MS.length; i++) stages[stage][i] += source.stages[stage][i];
            }
            for (int i = 0; i < encodings.length; i++) {
                encodings[i].add(source.encodings[i]);
            }
        }
    }

    private final LongSupplier clock;
    private final InputDiagnostics interaction;
    private final long start;
    private final Bucket[] buckets = new Bucket[WINDOWS];
    private int renderDepth, inputDepth;
    private int presentationTarget = 30;
    private RenderProfile renderProfile = RenderProfile.ORIGINAL;
    private long oldestRender, oldestInput;
    private long newestDrawGeneration = -1, newestDrawSequence = -1;
    private long totalRfbRxBytes, totalRfbTxBytes;
    private float peakRxMbps = -1f;
    private int encodingFallbackCount;
    private MvsStats mvsStats;

    public SessionMetrics(LongSupplier clock) {
        this.clock = clock;
        interaction = new InputDiagnostics(clock);
        start = clock.getAsLong();
        Arrays.setAll(buckets, ignored -> new Bucket());
    }

    public InputDiagnostics interaction() { return interaction; }

    private Bucket current() {
        long interval = (clock.getAsLong() - start) / WINDOW_NS;
        Bucket bucket = buckets[(int) (interval % WINDOWS)];
        if (bucket.interval != interval) {
            if (bucket.interval >= 0) recordPeakFromCompleted(bucket);
            bucket.reset(interval);
        }
        return bucket;
    }

    private void recordPeakFromCompleted(Bucket bucket) {
        float mbps = bucket.rx * 8000f / WINDOW_NS;
        if (mbps > peakRxMbps) peakRxMbps = mbps;
    }

    private void refreshPeaks(long currentInterval) {
        for (Bucket bucket : buckets) {
            if (bucket.interval >= 0 && bucket.interval < currentInterval) {
                recordPeakFromCompleted(bucket);
            }
        }
    }

    public synchronized void read(int bytes) {
        if (bytes <= 0) return;
        current().rx += bytes;
        totalRfbRxBytes += bytes;
    }

    public synchronized void written(int bytes) {
        if (bytes <= 0) return;
        current().tx += bytes;
        totalRfbTxBytes += bytes;
    }

    public synchronized long totalRfbRxBytes() { return totalRfbRxBytes; }
    public synchronized long totalRfbTxBytes() { return totalRfbTxBytes; }

    public synchronized void requested(boolean full) {
        Bucket bucket = current();
        if (full) bucket.full++;
        else bucket.requests++;
    }

    public synchronized void received(long decodeNs, long firstByteNs, int dirtyPercent) {
        Bucket bucket = current();
        bucket.received++;
        bucket.dirty += Math.min(100, Math.max(0, dirtyPercent));
        record(bucket.decode, decodeNs);
        record(bucket.firstByte, firstByteNs);
    }

    public void decodedRectangle(int encodingId, long pixels, long payloadBytes,
                                 long rawReferenceBytes, long readNs, long decodeNs) {
        decodedRectangle(encodingId, pixels, payloadBytes, rawReferenceBytes, readNs, decodeNs, 0, 0);
    }

    public synchronized void decodedRectangle(int encodingId, long pixels, long payloadBytes,
                                              long rawReferenceBytes, long readNs, long decodeNs,
                                              int visitedTiles, int writtenTiles) {
        Bucket bucket = current();
        EncodingSlot slot = bucket.encodings[slotFor(encodingId)];
        slot.rects++;
        slot.pixels += Math.max(0L, pixels);
        slot.payloadBytes += Math.max(0L, payloadBytes);
        slot.rawReferenceBytes += Math.max(0L, rawReferenceBytes);
        slot.readNs += Math.max(0L, readNs);
        slot.decodeNs += Math.max(0L, decodeNs);
        record(slot.decodeHistogram, decodeNs);
        bucket.decodedPixels += Math.max(0L, pixels);
        bucket.pixels.decodedTiles(visitedTiles, writtenTiles);
        record(bucket.stages[Stage.PAYLOAD_READ.ordinal()], readNs);
        record(bucket.stages[Stage.DECODE.ordinal()], decodeNs);
    }

    private final FrameTimings frameTimings = new FrameTimings();

    public FrameTimings timings() { return frameTimings; }

    /** Stage samples share the transport's clock and bounded window ring. */
    public final class FrameTimings {
        private FrameTimings() { }

        public void recordStage(Stage stage, long durationNs) {
            synchronized (SessionMetrics.this) {
                record(current().stages[stage.ordinal()], durationNs);
            }
        }

        public void recordPixelCopy(long pixels, long durationNs, boolean fullCopy, boolean baseline) {
            synchronized (SessionMetrics.this) {
                pixelCopy(current(), pixels, durationNs, fullCopy, baseline);
            }
        }

        public void capturePixels(PixelCopyStats.Cause cause, long actual, long planned, long pixels, long durationNs) {
            synchronized (SessionMetrics.this) {
                Bucket bucket = current();
                pixelCopy(bucket, pixels, durationNs, cause.full(), cause.baseline());
                bucket.pixels.capture(cause, actual, planned, pixels, durationNs);
            }
        }

        public void recordLock(long waitNs, long heldNs, boolean reader) {
            synchronized (SessionMetrics.this) {
                Bucket bucket = current();
                record(bucket.stages[Stage.LOCK_WAIT.ordinal()], waitNs);
                record(bucket.stages[Stage.LOCK_HELD.ordinal()], heldNs);
                record(bucket.stages[(reader ? Stage.READER_LOCK_WAIT : Stage.CAPTURE_LOCK_WAIT).ordinal()], waitNs);
                record(bucket.stages[(reader ? Stage.READER_LOCK_HELD : Stage.CAPTURE_LOCK_HELD).ordinal()], heldNs);
            }
        }

        public void captureLockMissed(long waitNs) {
            captureLockMissed(waitNs, -1);
        }

        public void captureLockMissed(long waitNs, long heldNs) {
            synchronized (SessionMetrics.this) {
                Bucket bucket = current();
                bucket.pixels.lockMissed();
                record(bucket.stages[Stage.CAPTURE_LOCK_WAIT.ordinal()], waitNs);
                record(bucket.stages[Stage.CAPTURE_LOCK_HELD.ordinal()], heldNs);
            }
        }

        public void captureBuffer(int length, boolean full, boolean reused) {
            captureBuffer(length, length, full, reused);
        }

        public void captureBuffer(int length, int used, boolean full, boolean reused) {
            synchronized (SessionMetrics.this) { current().pixels.buffer(length, used, full, reused); }
        }

        public void captureResources(PixelCopyStats.Resources resources) {
            synchronized (SessionMetrics.this) { current().pixels.resources(resources, clock.getAsLong()); }
        }

        public void capturePoolIdle(int bytes) {
            synchronized (SessionMetrics.this) { current().pixels.poolIdle(bytes); }
        }

        public void captureDeferred() {
            synchronized (SessionMetrics.this) { current().pixels.captureDeferred(); }
        }

        public void budgetDeferred() {
            synchronized (SessionMetrics.this) { current().pixels.budgetDeferred(); }
        }

        public void captureReplanned() {
            synchronized (SessionMetrics.this) { current().pixels.replanned(); }
        }

        public void captureRetryWake(long delayNs) {
            synchronized (SessionMetrics.this) { current().pixels.retryWake(delayNs); }
        }

        public void captureRetryExhausted() {
            synchronized (SessionMetrics.this) { current().captureRetryExhaustions++; }
        }

        public void renderProfile(RenderProfile profile) {
            synchronized (SessionMetrics.this) { renderProfile = profile; }
        }

        public String renderSettings() {
            synchronized (SessionMetrics.this) {
                return " renderProfile=" + renderProfile + " presentationLimitFps=" + presentationTarget;
            }
        }

        public void presentationTarget(int target) {
            synchronized (SessionMetrics.this) { presentationTarget = target; }
        }

        public void presentationAttempt(boolean captured, long startDelayNs, long captureNs, long intervalNs,
                                        long overrunNs, long skippedSlots) {
            synchronized (SessionMetrics.this) {
                Bucket bucket = current();
                if (captured) bucket.captures++;
                if (startDelayNs >= 0) bucket.captureAttempts++;
                if (overrunNs > 2_000_000L) bucket.deadlineMisses++;
                bucket.skippedSlots += skippedSlots;
                record(bucket.stages[Stage.PRESENTATION_OVERRUN.ordinal()], overrunNs);
                record(bucket.stages[Stage.CAPTURE_START_DELAY.ordinal()], startDelayNs);
                record(bucket.stages[Stage.CAPTURE_DURATION.ordinal()], captureNs);
                record(bucket.stages[Stage.PRESENTATION_INTERVAL.ordinal()], intervalNs);
            }
        }

        public void planPixels(long durationNs, int candidates, int patches) {
            synchronized (SessionMetrics.this) {
                Bucket bucket = current();
                bucket.planWorkNs += durationNs;
                bucket.pixels.planned(candidates, patches);
                record(bucket.stages[Stage.PIXEL_PLAN.ordinal()], durationNs);
            }
        }

        private static void pixelCopy(Bucket bucket, long pixels, long durationNs, boolean full, boolean baseline) {
            bucket.copyBytes += pixels * Integer.BYTES;
            bucket.copyNs += durationNs;
            if (full) bucket.fullCopies++;
            if (baseline) bucket.baselineCopies++;
            record(bucket.stages[Stage.COPY.ordinal()], durationNs);
        }

        public void updateParsed() {
            synchronized (SessionMetrics.this) { current().protocolUpdates++; }
        }

        public void frameCommitted() {
            synchronized (SessionMetrics.this) { current().committed++; }
        }

        public void framePublished() {
            synchronized (SessionMetrics.this) { current().published++; }
        }

        public Performance snapshot(boolean latestWindow) {
            synchronized (SessionMetrics.this) {
                long elapsed = clock.getAsLong() - start, interval = elapsed / WINDOW_NS;
                return performance(aggregate(latestWindow, interval), windowDuration(latestWindow, elapsed, interval), presentationTarget);
            }
        }

        private static Performance performance(Bucket total, long duration, int target) {
            return new Performance(duration,
                    stagePercentile(total, Stage.PAYLOAD_READ, 95), stagePercentile(total, Stage.DECODE, 50),
                    stagePercentile(total, Stage.DECODE, 95), stagePercentile(total, Stage.DECODE, 99),
                    stagePercentile(total, Stage.LOCK_WAIT, 95), stagePercentile(total, Stage.LOCK_HELD, 95),
                    stagePercentile(total, Stage.COPY, 95), stagePercentile(total, Stage.UI_QUEUE, 95),
                    stagePercentile(total, Stage.DRAW, 95), stagePercentile(total, Stage.DECODE_TO_DRAW, 95),
                    total.copyBytes, total.copyNs, total.fullCopies, total.baselineCopies, total.committed,
                    total.published, total.protocolUpdates, total.decodedPixels, total.applyWorkNs, total.pixels.snapshot(),
                    stagePercentile(total, Stage.READER_LOCK_WAIT, 95), stagePercentile(total, Stage.READER_LOCK_HELD, 95),
                    stagePercentile(total, Stage.CAPTURE_LOCK_WAIT, 95), stagePercentile(total, Stage.CAPTURE_LOCK_HELD, 95),
                    stagePercentile(total, Stage.PIXEL_COMMIT, 95), stagePercentile(total, Stage.PIXEL_PLAN, 95),
                    total.planWorkNs, presentation(total, duration, target));
        }

        private static Presentation presentation(Bucket total, long duration, int target) {
            float rate = duration >= WINDOW_NS ? 1e9f / duration : 0;
            return new Presentation(target, total.captures * rate, total.applied * rate, total.drawn * rate,
                    total.captureAttempts, stagePercentile(total, Stage.CAPTURE_START_DELAY, 95),
                    stagePercentile(total, Stage.CAPTURE_DURATION, 95), stagePercentile(total, Stage.PRESENTATION_INTERVAL, 95),
                    total.deadlineMisses, total.skippedSlots, total.captureRetryExhaustions,
                    stagePercentile(total, Stage.PRESENTATION_OVERRUN, 50),
                    stagePercentile(total, Stage.PRESENTATION_OVERRUN, 95),
                    stagePercentile(total, Stage.PRESENTATION_OVERRUN, 99));
        }

        private static long stagePercentile(Bucket bucket, Stage stage, int percentile) {
            return percentile(bucket.stages[stage.ordinal()], percentile, 3);
        }
    }

    public synchronized void decodeError(int encodingId) {
        current().encodings[slotFor(encodingId)].errors++;
    }

    public synchronized void setEncodingFallbackCount(int count) {
        encodingFallbackCount = Math.max(0, count);
    }

    public synchronized void updateMvsStats(MvsStats stats) {
        mvsStats = stats;
    }

    public synchronized void applied(long durationNs) {
        Bucket bucket = current();
        bucket.applied++;
        bucket.applyWorkNs += Math.max(0, durationNs);
        record(bucket.apply, durationNs);
    }

    public synchronized void drawn(long generation, long sequence) {
        if (generation < newestDrawGeneration
                || (generation == newestDrawGeneration && sequence <= newestDrawSequence)) return;
        newestDrawGeneration = generation;
        newestDrawSequence = sequence;
        current().drawn++;
    }

    public synchronized void collapsed() { current().collapsed++; }

    public synchronized void renderQueue(int depth, long oldestAtNs) {
        Bucket bucket = current();
        bucket.renderPeak = Math.max(bucket.renderPeak, depth);
        bucket.oldestRenderMs = Math.max(bucket.oldestRenderMs, age(clock.getAsLong(), oldestRender, renderDepth));
        renderDepth = depth;
        oldestRender = oldestAtNs;
    }

    public synchronized void inputQueue(int depth, long oldestAtNs) {
        inputDepth = depth;
        oldestInput = oldestAtNs;
        Bucket bucket = current();
        bucket.inputPeak = Math.max(bucket.inputPeak, depth);
    }

    public synchronized void inputStarted(long waitNs) {
        Bucket bucket = current();
        bucket.input++;
        record(bucket.wait, waitNs);
    }

    public synchronized void inputSent(long sendNs) { record(current().send, sendNs); }

    /** Last completed 2-second window for control; the recent ring for presentation. */
    public synchronized Sample snapshot(boolean latestWindow) {
        long now = clock.getAsLong(), elapsed = now - start, interval = elapsed / WINDOW_NS;
        refreshPeaks(interval);
        return sample(aggregate(latestWindow, interval), now, windowDuration(latestWindow, elapsed, interval));
    }

    /** Rates and stage timings share one clock read and one completed bucket. */
    public synchronized ControlWindow controlWindowAfter(long previous) {
        long now = clock.getAsLong();
        long interval = (now - start) / WINDOW_NS;
        if (interval <= previous) return null;
        refreshPeaks(interval);
        Bucket total = aggregate(true, interval);
        return new ControlWindow(interval, start + (interval - 1) * WINDOW_NS,
                sample(total, now, WINDOW_NS), FrameTimings.performance(total, WINDOW_NS, presentationTarget));
    }

    private Sample sample(Bucket total, long now, long duration) {
        return new Sample(duration, total.rx, total.tx, total.received, total.applied, total.drawn,
                total.requests, total.full, total.collapsed, total.received == 0 ? -1
                : (int) (total.dirty / total.received), total.input, Math.max(total.inputPeak, inputDepth),
                renderDepth, age(now, oldestRender, renderDepth), inputDepth, age(now, oldestInput, inputDepth),
                percentile(total.firstByte, 90, 3), percentile(total.decode, 90, 3), percentile(total.apply, 90, 3),
                percentile(total.wait, 90, 3), percentile(total.wait, 95, 3), percentile(total.send, 90, 3),
                Math.max(total.renderPeak, renderDepth), Math.max(total.oldestRenderMs, age(now, oldestRender, renderDepth)),
                percentile(total.decode, 50, 3), percentile(total.decode, 95, 3), percentile(total.apply, 50, 3),
                percentile(total.apply, 95, 3), percentile(total.wait, 50, 3));
    }

    /** Per-encoding breakdown over the bounded window ring, plus cumulative RFB byte counters. */
    public synchronized EncodingStatistics encodingSnapshot(boolean latestWindow) {
        long now = clock.getAsLong(), elapsed = now - start, interval = elapsed / WINDOW_NS;
        refreshPeaks(interval);
        Bucket total = aggregate(latestWindow, interval);

        long sumPayload = 0, sumPixels = 0, sumDecodeNs = 0;
        long comparableRaw = 0, comparablePayload = 0;
        int[] combinedDecodeHist = new int[LATENCY_MS.length];
        for (int i = 0; i < TRACKED_ENCODINGS.length; i++) {
            EncodingSlot slot = total.encodings[i];
            sumPayload += slot.payloadBytes;
            sumPixels += slot.pixels;
            sumDecodeNs += slot.decodeNs;
            if (TRACKED_ENCODINGS[i] != EncodingCapabilities.ENCODING_COPY_RECT
                    && TRACKED_ENCODINGS[i] != EncodingCapabilities.ENCODING_ARD_MVS
                    && slot.rawReferenceBytes > 0 && slot.payloadBytes > 0) {
                comparableRaw += slot.rawReferenceBytes;
                comparablePayload += slot.payloadBytes;
            }
            for (int b = 0; b < LATENCY_MS.length; b++) {
                combinedDecodeHist[b] += slot.decodeHistogram[b];
            }
        }

        List<EncodingStatistics.Entry> entries = new ArrayList<>();
        int activeId = EncodingStatistics.NONE;
        String activeName = null;
        long activePixels = -1;
        long activePayload = -1;
        boolean observedArdThousands = false;
        boolean observedArdMvs = false;
        long mvsP50 = -1, mvsP95 = -1;

        for (int i = 0; i < TRACKED_ENCODINGS.length; i++) {
            EncodingSlot slot = total.encodings[i];
            if (slot.rects == 0 && slot.errors == 0) continue;
            int id = TRACKED_ENCODINGS[i];
            String name = id == Integer.MIN_VALUE ? "Other" : EncodingCapabilities.encodingName(id);
            double byteShare = sumPayload > 0 ? (double) slot.payloadBytes / sumPayload : 0.0;
            double pixelShare = sumPixels > 0 ? (double) slot.pixels / sumPixels : 0.0;
            double decodeShare = sumDecodeNs > 0 ? (double) slot.decodeNs / sumDecodeNs : 0.0;
            long slotP50 = percentile(slot.decodeHistogram, 50, 1);
            long slotP95 = percentile(slot.decodeHistogram, 95, 1);
            entries.add(new EncodingStatistics.Entry(
                    id, name, slot.rects, slot.pixels, slot.payloadBytes, slot.rawReferenceBytes,
                    slot.readNs, slot.decodeNs, slotP50, slotP95,
                    slot.errors, byteShare, pixelShare, decodeShare));
            if (id == EncodingCapabilities.ENCODING_ARD_THOUSANDS && slot.rects > 0) {
                observedArdThousands = true;
            }
            if (id == EncodingCapabilities.ENCODING_ARD_MVS && slot.rects > 0) {
                observedArdMvs = true;
                mvsP50 = slotP50;
                mvsP95 = slotP95;
            }
            if (slot.rects > 0 && (slot.pixels > activePixels
                    || (slot.pixels == activePixels && slot.payloadBytes > activePayload))) {
                activePixels = slot.pixels;
                activePayload = slot.payloadBytes;
                activeId = id;
                activeName = name;
            }
        }
        entries.sort(Comparator.comparingLong(EncodingStatistics.Entry::payloadBytes).reversed()
                .thenComparing(Comparator.comparingLong(EncodingStatistics.Entry::rectangleCount).reversed()));

        double overallRatio = comparableRaw > 0 && comparablePayload > 0
                ? (double) comparableRaw / comparablePayload : Double.NaN;
        double overallSavings = comparableRaw > 0 && comparablePayload > 0
                ? 1.0 - (double) comparablePayload / comparableRaw : Double.NaN;
        float averageRxMbps = elapsed >= WINDOW_NS ? totalRfbRxBytes * 8000f / elapsed : -1f;
        float effectivePeak = peakRxMbps >= 0 ? peakRxMbps : averageRxMbps;
        MvsStats enrichedMvs = mvsStats == null ? null : mvsStats.withDecodeLatency(mvsP50, mvsP95);

        return new EncodingStatistics(entries, activeId, activeName, observedArdThousands, observedArdMvs,
                overallRatio, overallSavings,
                percentile(combinedDecodeHist, 50, 1),
                percentile(combinedDecodeHist, 95, 1),
                totalRfbRxBytes, totalRfbTxBytes, averageRxMbps, effectivePeak, encodingFallbackCount,
                enrichedMvs);
    }

    private Bucket aggregate(boolean latestWindow, long interval) {
        Bucket total = new Bucket();
        if (latestWindow) {
            if (interval > 0) {
                Bucket bucket = buckets[(int) ((interval - 1) % WINDOWS)];
                if (bucket.interval == interval - 1) total.add(bucket);
            }
        } else {
            long first = Math.max(0, interval - WINDOWS + 1);
            for (Bucket bucket : buckets) {
                if (bucket.interval >= first && bucket.interval <= interval) total.add(bucket);
            }
        }
        return total;
    }

    private static long windowDuration(boolean latestWindow, long elapsed, long interval) {
        if (latestWindow) return interval == 0 ? 0 : WINDOW_NS;
        long first = Math.max(0, interval - WINDOWS + 1);
        return elapsed - first * WINDOW_NS;
    }

    private static int slotFor(int encodingId) {
        return switch (encodingId) {
            case EncodingCapabilities.ENCODING_RAW -> 0;
            case EncodingCapabilities.ENCODING_COPY_RECT -> 1;
            case EncodingCapabilities.ENCODING_ZLIB -> 2;
            case EncodingCapabilities.ENCODING_ZRLE -> 3;
            case EncodingCapabilities.ENCODING_ARD_THOUSANDS -> 4;
            case EncodingCapabilities.ENCODING_ARD_MVS -> 5;
            default -> SLOT_OTHER;
        };
    }

    public long completedWindows() { return (clock.getAsLong() - start) / WINDOW_NS; }

    private static long age(long now, long oldest, int depth) {
        return depth == 0 ? 0 : (now - oldest) / 1_000_000;
    }

}
