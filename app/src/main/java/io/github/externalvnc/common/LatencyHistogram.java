package io.github.externalvnc.common;

final class LatencyHistogram {
    private LatencyHistogram() { }

    static final int[] LATENCY_MS = {
            1, 2, 4, 6, 8, 10, 12, 15, 20, 25, 30, 40, 50, 60, 70, 80, 90, 100, 120,
            140, 150, 175, 200, 250, 350, 500, 750, 1000, 2000, 5000, 15000, 60000
    };

    static void record(int[] histogram, long durationNs) {
        if (durationNs < 0) return;
        long ms = (durationNs + 999_999L) / 1_000_000L;
        int slot = 0;
        while (slot < LATENCY_MS.length - 1 && ms > LATENCY_MS[slot]) slot++;
        histogram[slot]++;
    }

    static int percentile(int[] histogram, int pct, int minSamples) {
        int samples = 0;
        for (int count : histogram) samples += count;
        if (samples < minSamples) return -1;
        int rank = (samples * pct + 99) / 100;
        for (int i = 0; i < histogram.length; i++) {
            rank -= histogram[i];
            if (rank <= 0) return LATENCY_MS[i];
        }
        return -1;
    }
}
