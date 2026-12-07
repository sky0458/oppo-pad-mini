package io.github.externalvnc.common;

import java.util.Arrays;
import java.util.function.LongSupplier;

/** Bounded input aggregates separate from frame counters. No coordinates or key values are retained. */
public final class InputDiagnostics {
    private static final long WINDOW_NS = SessionMetrics.WINDOW_NS;
    private static final int WINDOWS = 10;
    public enum Event { MERGED, REJECTED, WHEEL_QUEUED, WHEEL_SENT, WHEEL_CANCELLED, WHEEL_EXPIRED, WHEEL_REJECTED, WHEEL_PREEMPTED }
    public enum Stage { CAPTURE_AGE, CONVERSION, ADMISSION, WRITER_WAIT, WRITE, FLUSH, CURSOR_CALLBACK }

    private static final int[] LIMIT_MS = {1, 2, 3, 4, 5, 6, 8, 10, 15, 20, 25, 40, 50, 75, 100, 150, 250, 500, 1000};
    private static final InputSource[] SOURCES = InputSource.values();
    private static final Stage[] STAGES = Stage.values();
    private static final int EVENTS = Event.values().length;

    private static final class Window {
        long interval = Long.MIN_VALUE;
        final long[] counts = new long[EVENTS], sources = new long[SOURCES.length];
        final int[][] times = new int[STAGES.length][LIMIT_MS.length + 1];
        long history;
        double rawMotion, convertedMotion, wheelMotion, touchMotion;

        void reset(long interval) {
            this.interval = interval;
            Arrays.fill(counts, 0);
            Arrays.fill(sources, 0);
            for (int[] histogram : times) Arrays.fill(histogram, 0);
            history = 0;
            rawMotion = convertedMotion = wheelMotion = touchMotion = 0;
        }

        void add(Window other) {
            for (int i = 0; i < counts.length; i++) counts[i] += other.counts[i];
            for (int i = 0; i < sources.length; i++) sources[i] += other.sources[i];
            for (int i = 0; i < times.length; i++) {
                for (int j = 0; j < times[i].length; j++) times[i][j] += other.times[i][j];
            }
            history += other.history;
            rawMotion += other.rawMotion;
            convertedMotion += other.convertedMotion;
            wheelMotion += other.wheelMotion;
            touchMotion += other.touchMotion;
        }
    }

    private final LongSupplier clock;
    private final Window[] ring = new Window[WINDOWS];
    private int pendingWheel;

    public InputDiagnostics(LongSupplier clock) {
        this.clock = clock;
        Arrays.setAll(ring, unused -> new Window());
    }

    private Window current() {
        long interval = Math.floorDiv(clock.getAsLong(), WINDOW_NS);
        Window window = ring[Math.floorMod(interval, WINDOWS)];
        if (window.interval != interval) window.reset(interval);
        return window;
    }

    public synchronized void count(Event type, int amount) { current().counts[type.ordinal()] += amount; }

    public synchronized void pendingWheel(int count) { pendingWheel = count; }

    public synchronized void captured(InputSource source, int history, long ageNs) {
        Window window = current();
        window.sources[source.ordinal()]++;
        window.history += history;
        record(window, Stage.CAPTURE_AGE, ageNs);
    }

    public synchronized void timing(Stage stage, long durationNs) { record(current(), stage, durationNs); }

    public synchronized void motion(double raw, double converted) {
        Window window = current();
        window.rawMotion += raw;
        window.convertedMotion += converted;
    }

    public synchronized void scroll(boolean touch, double raw) {
        Window window = current();
        if (touch) window.touchMotion += raw;
        else window.wheelMotion += raw;
    }

    public synchronized String summary() {
        long interval = Math.floorDiv(clock.getAsLong(), WINDOW_NS);
        Window total = new Window();
        for (Window window : ring) {
            if (window.interval >= interval - WINDOWS + 1 && window.interval <= interval) total.add(window);
        }
        StringBuilder line = new StringBuilder("windowMaxMs=20000");
        for (InputSource source : SOURCES)
            line.append(' ').append(source).append('=').append(total.sources[source.ordinal()]);
        line.append(" history=").append(total.history)
                .append(" motionRawAbs=").append(Math.round(total.rawMotion))
                .append(" motionRemoteAbs=").append(Math.round(total.convertedMotion))
                .append(" wheelTicksAbsMilli=").append(Math.round(total.wheelMotion * 1000))
                .append(" twoFingerDpAbs=").append(Math.round(total.touchMotion));
        for (Event event : Event.values())
            line.append(' ').append(event).append('=').append(total.counts[event.ordinal()]);
        line.append(" pendingWheel=").append(pendingWheel);
        for (Stage stage : STAGES) {
            line.append(' ').append(stage).append("P95Ms=").append(percentile(total.times[stage.ordinal()], 95));
        }
        return line.append(" WRITER_WAITP99Ms=").append(percentile(total.times[Stage.WRITER_WAIT.ordinal()], 99))
                .append(" remoteResponse=unmeasured").toString();
    }

    private static void record(Window window, Stage stage, long durationNs) {
        if (durationNs < 0) return;
        int bucket = 0;
        while (bucket < LIMIT_MS.length && durationNs > LIMIT_MS[bucket] * 1_000_000L) bucket++;
        window.times[stage.ordinal()][bucket]++;
    }

    private static int percentile(int[] histogram, int percentile) {
        long sum = 0;
        for (int count : histogram) sum += count;
        if (sum == 0) return -1;
        long rank = (sum * percentile + 99) / 100;
        for (int i = 0; i < LIMIT_MS.length; i++) {
            rank -= histogram[i];
            if (rank <= 0) return LIMIT_MS[i];
        }
        return LIMIT_MS[LIMIT_MS.length - 1] + 1;
    }
}
