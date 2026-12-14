package io.github.externalvnc.common;

import io.github.externalvnc.common.FramePipelineProgress.InputKind;
import java.util.concurrent.TimeUnit;

/** Non-causal proxy: bounded latest/first flush markers per input kind.
 * A changed, accepted Native frame may correlate with multiple kinds, never
 * proves which input caused the frame, and never stores key values or coordinates. */
final class InputFeedbackProbe {
    private static final long MAX_AGE_NS = TimeUnit.SECONDS.toNanos(2);
    private static final int[] LIMIT_MS = {1, 2, 3, 4, 5, 6, 8, 10, 15, 20, 25, 40, 50, 75, 80, 100, 120,
            150, 250, 500, 1000, 2000};
    private static final InputKind[] KINDS = InputKind.values();
    private final long[][] decode = new long[KINDS.length][LIMIT_MS.length];
    private final long[][] post = new long[KINDS.length][LIMIT_MS.length];
    private final long[][] firstPost = new long[KINDS.length][LIMIT_MS.length];
    private final long[] first = new long[KINDS.length], latest = new long[KINDS.length];
    private final long[] kindFlushes = new long[KINDS.length], kindReplaced = new long[KINDS.length];
    private long serial, replaced, expired, invalidated, matched, dropped, truncated;
    private long generation, revision;
    private int pendingMask;

    synchronized void flushed(InputKind next, long gen, long output, boolean visible, long now) {
        if (next == null || next == InputKind.NONE) return;
        serial++;
        int k = next.ordinal();
        kindFlushes[k]++;
        if (!visible || gen <= 0 || output <= 0 || now <= 0) {
            dropped++;
            invalidate();
            return;
        }
        if (generation != gen || revision != output) invalidate();
        generation = gen;
        revision = output;
        expire(k, now);
        if (latest[k] != 0) {
            replaced++;
            kindReplaced[k]++;
            if (now - first[k] > MAX_AGE_NS) {
                truncated++;
                first[k] = now;
            }
        } else first[k] = now;
        latest[k] = now;
        pendingMask |= 1 << k;
    }

    synchronized void post(long gen, long output, long decodedAt, long returnedAt, PresentOutcome outcome) {
        if (!outcome.changed() || pendingMask == 0) return;
        if (generation != gen || revision != output) {
            invalidate();
            return;
        }
        if (returnedAt < decodedAt) return;
        for (int bits = pendingMask; bits != 0; bits &= bits - 1) {
            match(Integer.numberOfTrailingZeros(bits), decodedAt, returnedAt);
        }
    }

    private void match(int k, long decodedAt, long returnedAt) {
        expire(k, returnedAt);
        long flush = latest[k];
        if (flush == 0 || decodedAt < flush) return;
        decode[k][bucket(decodedAt - flush)]++;
        post[k][bucket(returnedAt - flush)]++;
        if (returnedAt - first[k] <= MAX_AGE_NS) {
            firstPost[k][bucket(returnedAt - first[k])]++;
        } else truncated++;
        matched++;
        clear(k);
    }

    private void expire(int k, long now) {
        if (latest[k] != 0 && now - latest[k] > MAX_AGE_NS) {
            expired++;
            clear(k);
        }
    }

    private void clear(int k) {
        latest[k] = 0;
        first[k] = 0;
        pendingMask &= ~(1 << k);
    }

    synchronized void invalidate() {
        for (int bits = pendingMask; bits != 0; bits &= bits - 1) {
            invalidated++;
            clear(Integer.numberOfTrailingZeros(bits));
        }
    }

    private static int bucket(long nanos) {
        for (int i = 0; i < LIMIT_MS.length; i++) {
            if (nanos <= TimeUnit.MILLISECONDS.toNanos(LIMIT_MS[i])) return i;
        }
        return LIMIT_MS.length - 1;
    }

    private record Sample(long[] totals, long[][] decode, long[][] post, long[][] firstPost,
                          long[] kindFlushes, long[] kindReplaced) { }

    private synchronized Sample snapshot(long now) {
        // No later input or post is required to retire a marker on a static desktop.
        for (int bits = pendingMask; bits != 0; bits &= bits - 1) {
            expire(Integer.numberOfTrailingZeros(bits), now);
        }
        long pending = Integer.bitCount(pendingMask);
        return new Sample(new long[]{serial, matched, replaced, expired, invalidated, pending, dropped, truncated},
                copy(decode), copy(post), copy(firstPost), kindFlushes.clone(), kindReplaced.clone());
    }

    private static long[][] copy(long[][] source) {
        long[][] target = new long[source.length][];
        for (int i = 0; i < source.length; i++) target[i] = source[i].clone();
        return target;
    }

    String summary(long now) {
        Sample s = snapshot(now);
        var line = new StringBuilder("inputFeedbackScope=transport inputFeedbackCausality=unproven"
                + " inputFeedbackStage=meaningfulFlushToAcceptedOrdinaryPostReturn inputFeedbackQuantile=histogramUpperBoundMs"
                + " inputFeedbackSchema=2 inputFeedbackPolicy=latestPerKind"
                + " inputFeedbackFirstPostPolicy=firstFlushToLatestEligiblePost inputFeedbackMultiMatch=true");
        String[] names = {"FlushSerial", "Matched", "Replaced", "Expired", "Invalidated", "Pending",
                "Dropped", "FirstTruncated"};
        for (int i = 0; i < names.length; i++) {
            line.append(" inputProxy").append(names[i]).append('=').append(s.totals()[i]);
        }
        for (InputKind k : KINDS) {
            if (k == InputKind.NONE) continue;
            int i = k.ordinal();
            line.append(" inputProxy").append(k.name()).append("FlushSerial=").append(s.kindFlushes()[i])
                    .append(" inputProxy").append(k.name()).append("Replaced=").append(s.kindReplaced()[i]);
            append(line, k.name() + "Decode", s.decode()[i]);
            append(line, k.name() + "Post", s.post()[i]);
            append(line, k.name() + "FirstPost", s.firstPost()[i]);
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
