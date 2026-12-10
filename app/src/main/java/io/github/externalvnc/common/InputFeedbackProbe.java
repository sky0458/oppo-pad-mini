package io.github.externalvnc.common;

import io.github.externalvnc.common.FramePipelineProgress.InputKind;
import java.util.concurrent.TimeUnit;

/** Non-causal proxy: one latest successfully flushed meaningful input and the next
 * accepted positive ordinary Native Post whose decoded evidence is no earlier.
 * Fixed histograms and a single pending marker; never stores key values or coordinates. */
final class InputFeedbackProbe {
    private static final long MAX_AGE_NS = TimeUnit.SECONDS.toNanos(2);
    private static final int[] LIMIT_MS = {1, 2, 3, 4, 5, 6, 8, 10, 15, 20, 25, 40, 50, 75, 80, 100, 120,
            150, 250, 500, 1000, 2000};
    private static final InputKind[] KINDS = InputKind.values();
    private final long[][] decode = new long[KINDS.length][LIMIT_MS.length];
    private final long[][] post = new long[KINDS.length][LIMIT_MS.length];
    private long serial, replaced, expired, invalidated, matched;
    private long flushedAt, generation, revision;
    private InputKind kind = InputKind.NONE;

    synchronized void flushed(InputKind next, long gen, long output, boolean visible, long now) {
        serial++;
        if (!visible || gen <= 0 || output <= 0 || now <= 0) {
            invalidate();
            return;
        }
        if (kind != InputKind.NONE) {
            if (now - flushedAt > MAX_AGE_NS) expired++;
            else replaced++;
        }
        kind = next;
        generation = gen;
        revision = output;
        flushedAt = now;
    }

    synchronized void post(long gen, long output, long decodedAt, long returnedAt, long bytes) {
        if (kind == InputKind.NONE || bytes <= 0) return;
        if (generation != gen || revision != output) {
            invalidate();
            return;
        }
        if (returnedAt - flushedAt > MAX_AGE_NS) {
            expired++;
            kind = InputKind.NONE;
            return;
        }
        if (decodedAt < flushedAt || returnedAt < decodedAt) return;
        decode[kind.ordinal()][bucket(decodedAt - flushedAt)]++;
        post[kind.ordinal()][bucket(returnedAt - flushedAt)]++;
        matched++;
        kind = InputKind.NONE;
    }

    synchronized void invalidate() {
        if (kind != InputKind.NONE) invalidated++;
        kind = InputKind.NONE;
    }

    private static int bucket(long nanos) {
        for (int i = 0; i < LIMIT_MS.length; i++) {
            if (nanos <= TimeUnit.MILLISECONDS.toNanos(LIMIT_MS[i])) return i;
        }
        return LIMIT_MS.length - 1;
    }

    private record Sample(long serial, long replaced, long expired, long invalidated, long matched,
                          boolean pending, long[][] decode, long[][] post) { }

    private synchronized Sample snapshot(long now) {
        // No later input or post is required to retire a marker on a static desktop.
        if (kind != InputKind.NONE && now - flushedAt > MAX_AGE_NS) {
            expired++;
            kind = InputKind.NONE;
        }
        return new Sample(serial, replaced, expired, invalidated, matched, kind != InputKind.NONE,
                copy(decode), copy(post));
    }

    private static long[][] copy(long[][] source) {
        long[][] target = new long[source.length][];
        for (int i = 0; i < source.length; i++) target[i] = source[i].clone();
        return target;
    }

    String summary(long now) {
        Sample s = snapshot(now);
        var line = new StringBuilder("inputFeedbackScope=transport inputFeedbackCausality=unproven"
                + " inputFeedbackStage=meaningfulFlushToAcceptedOrdinaryPostReturn inputFeedbackQuantile=histogramUpperBoundMs")
                .append(" inputProxyFlushSerial=").append(s.serial()).append(" inputProxyMatched=").append(s.matched())
                .append(" inputProxyReplaced=").append(s.replaced()).append(" inputProxyExpired=").append(s.expired())
                .append(" inputProxyInvalidated=").append(s.invalidated()).append(" inputProxyPending=").append(s.pending() ? 1 : 0);
        for (InputKind k : KINDS) {
            if (k == InputKind.NONE) continue;
            append(line, k.name() + "Decode", s.decode()[k.ordinal()]);
            append(line, k.name() + "Post", s.post()[k.ordinal()]);
        }
        return line.append(" physicalInputToDisplay=unavailable").toString();
    }

    private static void append(StringBuilder line, String name, long[] bins) {
        long count = 0;
        for (long bin : bins) count += bin;
        line.append(" inputProxy").append(name).append("Samples=").append(count)
                .append(" inputProxy").append(name).append("P95Ms=").append(percentile(bins, count, 95))
                .append(" inputProxy").append(name).append("P99Ms=").append(percentile(bins, count, 99));
    }

    private static int percentile(long[] bins, long count, int percentile) {
        if (count == 0) return -1;
        long rank = (count * percentile + 99) / 100;
        for (int i = 0; i < bins.length; i++) {
            rank -= bins[i];
            if (rank <= 0) return LIMIT_MS[i];
        }
        return -1;
    }
}
