package io.github.externalvnc.common;

import java.util.Arrays;
import java.util.function.LongSupplier;

/** Per-transport counters and latency histograms. A fixed ring retains at most 20 seconds. */
public final class SessionMetrics {
    public static final long WINDOW_NS = 2_000_000_000L;
    private static final int WINDOWS = 10;
    private static final int[] LATENCY_MS = {
            1, 2, 4, 6, 8, 10, 12, 15, 20, 25, 30, 40, 50, 60, 70, 80, 90, 100, 120,
            140, 150, 175, 200, 250, 350, 500, 750, 1000, 2000, 5000, 15000, 60000
    };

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

    private static final class Bucket {
        long interval = -1, rx, tx, dirty, oldestRenderMs;
        int received, applied, drawn, requests, full, collapsed, input, inputPeak, renderPeak;
        final int[] firstByte = new int[LATENCY_MS.length], decode = firstByte.clone(),
                apply = firstByte.clone(), wait = firstByte.clone(), send = firstByte.clone();

        void reset(long next) {
            interval = next;
            rx = tx = dirty = oldestRenderMs = 0;
            received = applied = drawn = requests = full = collapsed = input = inputPeak = renderPeak = 0;
            for (int[] histogram : new int[][]{firstByte, decode, apply, wait, send})
                Arrays.fill(histogram, 0);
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
            oldestRenderMs = Math.max(oldestRenderMs, source.oldestRenderMs);
            for (int i = 0; i < LATENCY_MS.length; i++) {
                firstByte[i] += source.firstByte[i];
                decode[i] += source.decode[i];
                apply[i] += source.apply[i];
                wait[i] += source.wait[i];
                send[i] += source.send[i];
            }
        }
    }

    private final LongSupplier clock;
    private final long start;
    private final Bucket[] buckets = new Bucket[WINDOWS];
    private int renderDepth, inputDepth;
    private long oldestRender, oldestInput;
    private long newestDrawGeneration = -1, newestDrawSequence = -1;

    public SessionMetrics(LongSupplier clock) {
        this.clock = clock;
        start = clock.getAsLong();
        Arrays.setAll(buckets, ignored -> new Bucket());
    }

    private Bucket current() {
        long interval = (clock.getAsLong() - start) / WINDOW_NS;
        Bucket bucket = buckets[(int) (interval % WINDOWS)];
        if (bucket.interval != interval) bucket.reset(interval);
        return bucket;
    }

    public synchronized void read(int bytes) { current().rx += bytes; }
    public synchronized void written(int bytes) { current().tx += bytes; }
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
    public synchronized void applied(long durationNs) {
        Bucket bucket = current();
        bucket.applied++;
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
        Bucket total = new Bucket();
        long duration;
        if (latestWindow) {
            if (interval > 0) {
                Bucket bucket = buckets[(int) ((interval - 1) % WINDOWS)];
                if (bucket.interval == interval - 1) total.add(bucket);
            }
            duration = interval == 0 ? 0 : WINDOW_NS;
        } else {
            long first = Math.max(0, interval - WINDOWS + 1);
            for (Bucket bucket : buckets) {
                if (bucket.interval >= first && bucket.interval <= interval) total.add(bucket);
            }
            duration = elapsed - first * WINDOW_NS;
        }
        return new Sample(duration, total.rx, total.tx, total.received, total.applied, total.drawn,
                total.requests, total.full, total.collapsed, total.received == 0 ? -1
                : (int) (total.dirty / total.received), total.input, Math.max(total.inputPeak, inputDepth),
                renderDepth, age(now, oldestRender, renderDepth), inputDepth, age(now, oldestInput, inputDepth),
                percentile(total.firstByte, 90), percentile(total.decode, 90), percentile(total.apply, 90),
                percentile(total.wait, 90), percentile(total.wait, 95), percentile(total.send, 90),
                Math.max(total.renderPeak, renderDepth), Math.max(total.oldestRenderMs, age(now, oldestRender, renderDepth)),
                percentile(total.decode, 50), percentile(total.decode, 95), percentile(total.apply, 50),
                percentile(total.apply, 95), percentile(total.wait, 50));
    }

    public long completedWindows() { return (clock.getAsLong() - start) / WINDOW_NS; }

    private static long age(long now, long oldest, int depth) {
        return depth == 0 ? 0 : (now - oldest) / 1_000_000;
    }

    private static void record(int[] histogram, long durationNs) {
        if (durationNs < 0) return;
        long ms = (durationNs + 999_999L) / 1_000_000L;
        int slot = 0;
        while (slot < LATENCY_MS.length - 1 && ms > LATENCY_MS[slot]) slot++;
        histogram[slot]++;
    }

    private static int percentile(int[] histogram, int pct) {
        int samples = 0;
        for (int count : histogram) samples += count;
        if (samples < 3) return -1;
        int rank = (samples * pct + 99) / 100;
        for (int i = 0; i < histogram.length; i++) {
            rank -= histogram[i];
            if (rank <= 0) return LATENCY_MS[i];
        }
        return -1;
    }
}
