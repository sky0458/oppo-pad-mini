package io.github.externalvnc.app;

import io.github.externalvnc.common.DiagnosticContext;
import io.github.externalvnc.common.NativeProfilingControl;
import java.io.IOException;
import java.time.Instant;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/** One process-local, session-scoped capture. AppLog's existing writer is the owner.
 * No timer/thread, no additional per-entry allocation, no dependency on file rotation. */
final class PerformanceCapture {
    static final int MAX_BYTES = 512 * 1024;
    private static final Set<String> CATEGORIES = Set.of("NATIVE_PLANE", "NATIVE_MVS", "NATIVE_MVS_PROFILE", "FRAME_PERFORMANCE",
            "INPUT_PERFORMANCE", "INPUT_ACTIVITY", "QUALITY", "TRAFFIC", "TRAFFIC_PRESSURE",
            "FRAME_RECOVERY", "FRAME_SYNC", "TRANSPORT_LIVENESS", "DISPLAY_SCOPE", "SESSION_VISIBILITY", "INPUT_FEEDBACK");
    private final LongSupplier clock;
    private CaptureBuffer data;
    private long session, startNs, durationNs, elapsedNs, droppedBefore;
    private boolean active;
    private Instant started;
    private String environment;

    PerformanceCapture(LongSupplier clock) { this.clock = clock; }

    synchronized void start(int seconds, long sessionId, String environment, Instant started, long dropped) throws IOException {
        if (sessionId <= 0) throw new IOException("No remote session");
        if (seconds != 30 && seconds != 60 && seconds != 120) throw new IOException("Unsupported capture duration");
        data = new CaptureBuffer(MAX_BYTES);
        session = sessionId;
        startNs = clock.getAsLong();
        durationNs = TimeUnit.SECONDS.toNanos(seconds);
        elapsedNs = 0;
        active = true;
        this.started = started;
        this.environment = environment;
        droppedBefore = dropped;
        NativeProfilingControl.start(session, startNs, durationNs);
    }

    synchronized void record(String category, DiagnosticContext context, byte[] encoded) {
        if (!active || context.sessionId() != session || !CATEGORIES.contains(category)) return;
        update(false);
        if (!active) return;
        data.append(encoded, elapsedNs);
    }

    private void update(boolean stop) {
        if (!active) return;
        elapsedNs = Math.min(durationNs, Math.max(0, clock.getAsLong() - startNs));
        if (stop || elapsedNs >= durationNs) {
            active = false;
            NativeProfilingControl.stop(session);
        }
    }

    synchronized String status(boolean stop, long dropped) {
        if (data == null) return "state=EMPTY";
        update(stop);
        return "state=" + (active ? "RUNNING" : "COMPLETE") + " elapsedMs=" + TimeUnit.NANOSECONDS.toMillis(elapsedNs)
                + " requestedMs=" + TimeUnit.NANOSECONDS.toMillis(durationNs) + " records=" + data.records()
                + " retainedBytes=" + data.bytes() + " occupiedBytes=" + data.occupied()
                + " omittedRecords=" + data.omitted()
                + " firstRecordMs=" + millis(data.firstNs()) + " prefixEndMs=" + millis(data.prefixEndNs())
                + " tailStartMs=" + millis(data.tailStartNs()) + " lastRecordMs=" + millis(data.lastNs())
                + " appWideDroppedSinceStart=" + Math.max(0, dropped - droppedBefore);
    }

    private static long millis(long ns) { return ns < 0 ? -1 : TimeUnit.NANOSECONDS.toMillis(ns); }

    synchronized String export(boolean stop, long dropped) throws IOException {
        if (data == null) throw new IOException("No performance capture");
        String state = status(stop, dropped);
        return "Performance Capture Schema: 2\nCapture Scope: SESSION\nCapture Session: " + session
                + "\nCapture Start: " + started + "\nCapture End (monotonic estimate): " + started.plusNanos(elapsedNs)
                + "\nCapture Environment: " + environment + "\nCapture Status: " + state
                + "\nCapture clock: ordered diagnostic writer observation time; immutable prefix and rolling tail; gaps possible\n"
                + data.text();
    }

    synchronized void clear() {
        NativeProfilingControl.stop(session);
        data = null;
        active = false;
        environment = null;
        started = null;
    }
}
