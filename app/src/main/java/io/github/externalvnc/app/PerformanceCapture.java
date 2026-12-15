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
            "FRAME_RECOVERY", "FRAME_SYNC", "TRANSPORT_LIVENESS", "DISPLAY_SCOPE", "SESSION_VISIBILITY", "INPUT_FEEDBACK", "PRESENTER_CPU", "NATIVE_SOAK", "NETWORK_RECEIVE");
    private static final int SOAK_SECONDS = 7200;
    private static final int ANOMALY_BYTES = 128 * 1024;
    // 240 ordinary 30s summaries including optional GPU deltas and recent
    // latencies. Reserve from sampled detail, never grow the 512 KiB budget
    // or reduce anomaly retention. 240 * (1140 + 12) < 272 KiB.
    private static final int SOAK_SUMMARY_BYTES = 272 * 1024;
    private static final long SOAK_INTERVAL_NS = TimeUnit.SECONDS.toNanos(120);
    private static final Set<String> SOAK_SAMPLES = Set.of("NATIVE_PLANE", "NATIVE_MVS", "NATIVE_MVS_PROFILE",
            "FRAME_PERFORMANCE", "INPUT_FEEDBACK", "INPUT_ACTIVITY", "FRAME_HEALTH", "PRESENTER_CPU", "NETWORK_RECEIVE");
    private static final Set<String> SOAK_EVENTS = Set.of("CONNECT", "FRAME_RECOVERY", "FRAME_RECOVERY_TIMING",
            "TRANSPORT_LIVENESS", "DISPLAY_SCOPE", "SESSION_VISIBILITY", "INPUT_QUEUE", "HEALTH", "RESOLUTION");
    // Reserve space for fixed label/time arrays from detail, without evicting soak summaries.
    private static final int SCENE_BUDGET = 1024;
    private final long[] sceneTimes = new long[64];
    private final CaptureScene[] scenes = new CaptureScene[sceneTimes.length];
    private int sceneCount;
    private final LongSupplier clock;
    private CaptureBuffer data, events, summaries;
    private final java.util.Map<String, Long> lastSample = new java.util.HashMap<>();
    private long filteredRecords;
    private long session, startNs, durationNs, elapsedNs, droppedBefore, serial;
    private boolean active;
    private Instant started;
    private String environment;

    PerformanceCapture(LongSupplier clock) { this.clock = clock; }

    synchronized void start(int seconds, long sessionId, String environment, Instant started, long dropped) throws IOException {
        if (sessionId <= 0) throw new IOException("No remote session");
        if (seconds != 30 && seconds != 60 && seconds != 120 && seconds != SOAK_SECONDS)
            throw new IOException("Unsupported capture duration");
        NativeProfilingControl.stop(session);
        boolean soak = seconds == SOAK_SECONDS;
        sceneCount = 0;
        int detail = MAX_BYTES - SCENE_BUDGET;
        data = new CaptureBuffer(soak ? detail - ANOMALY_BYTES - SOAK_SUMMARY_BYTES : detail);
        events = soak ? new CaptureBuffer(ANOMALY_BYTES) : null;
        summaries = soak ? new CaptureBuffer(SOAK_SUMMARY_BYTES) : null;
        lastSample.clear();
        filteredRecords = 0;
        session = sessionId;
        serial++;
        startNs = clock.getAsLong();
        durationNs = TimeUnit.SECONDS.toNanos(seconds);
        elapsedNs = 0;
        active = true;
        this.started = started;
        this.environment = environment;
        droppedBefore = dropped;
        if (!soak) NativeProfilingControl.start(session, startNs, durationNs);
    }

    synchronized boolean markScene(long sessionId, CaptureScene scene) {
        update(false);
        if (!active || session != sessionId || scene == null || sceneCount == scenes.length) return false;
        sceneTimes[sceneCount] = startNs + elapsedNs;
        scenes[sceneCount++] = scene;
        return true;
    }

    private String sceneHistory() {
        StringBuilder result = new StringBuilder();
        for (int i = 0; i < sceneCount; i++) {
            result.append("Capture Scene: sampledAtNs=").append(sceneTimes[i])
                    .append(" scene=").append(scenes[i].name()).append('\n');
        }
        return result.toString();
    }

    synchronized void record(String category, DiagnosticContext context, byte[] encoded) {
        if (!active || context.sessionId() != session) return;
        update(false);
        if (!active) return;
        if (events == null) {
            if (CATEGORIES.contains(category)) data.append(encoded, elapsedNs);
        } else recordSoak(category, encoded);
    }

    /** Existing diagnostic writer only; fixed categories, no high-detail profiling request. */
    private void recordSoak(String category, byte[] encoded) {
        if ("NATIVE_SOAK".equals(category)) {
            summaries.append(encoded, elapsedNs);
        } else if (SOAK_EVENTS.contains(category)) {
            events.append(encoded, elapsedNs);
        } else if (SOAK_SAMPLES.contains(category)) {
            long bucket = elapsedNs / SOAK_INTERVAL_NS;
            Long previous = lastSample.get(category);
            if (previous != null && previous == bucket) {
                filteredRecords++;
                return;
            }
            data.append(encoded, elapsedNs);
            lastSample.put(category, bucket);
        }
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
                + " appWideDroppedSinceStart=" + Math.max(0, dropped - droppedBefore)
                + (events == null ? "" : soakStatus());
    }

    private String soakStatus() {
        return " mode=SOAK sampleIntervalMs=120000 filteredRecords=" + filteredRecords
                + " eventRecords=" + events.records() + " eventOccupiedBytes=" + events.occupied()
                + " eventOmittedRecords=" + events.omitted() + " eventFirstMs=" + millis(events.firstNs())
                + " eventLastMs=" + millis(events.lastNs())
                + " summaryRecords=" + summaries.records()
                + " summaryOccupiedBytes=" + summaries.occupied()
                + " summaryOmittedRecords=" + summaries.omitted()
                + " summaryFirstMs=" + millis(summaries.firstNs())
                + " summaryLastMs=" + millis(summaries.lastNs())
                + " totalOccupiedBytes=" + (data.occupied() + events.occupied() + summaries.occupied());
    }

    private static long millis(long ns) { return ns < 0 ? -1 : TimeUnit.NANOSECONDS.toMillis(ns); }

    record ArchiveWindow(long serial, long delayNs) { }

    synchronized ArchiveWindow archiveWindow(long sessionId) {
        if (data == null || sessionId != session) return null;
        update(false);
        if (hasRecords()) return new ArchiveWindow(serial, 0);
        return active ? new ArchiveWindow(serial, Math.min(durationNs - elapsedNs,
                TimeUnit.SECONDS.toNanos(60))) : null;
    }

    synchronized DiagnosticArchive.CaptureStatus archiveStatus(long token) {
        if (data == null || serial != token) return DiagnosticArchive.CaptureStatus.CAPTURE_REPLACED_OR_CLEARED;
        return hasRecords() ? DiagnosticArchive.CaptureStatus.AVAILABLE : DiagnosticArchive.CaptureStatus.CAPTURE_EMPTY;
    }

    private boolean hasRecords() {
        return data.records() > 0 || events != null && (events.records() > 0 || summaries.records() > 0);
    }

    synchronized String export(boolean stop, long dropped) throws IOException {
        if (data == null) throw new IOException("No performance capture");
        String state = status(stop, dropped);
        return "Performance Capture Schema: 2\nCapture Scope: SESSION\nCapture Session: " + session
                + "\nCapture Start: " + started + "\nCapture End (monotonic estimate): " + started.plusNanos(elapsedNs)
                + "\nCapture Environment: " + environment + "\nCapture Status: " + state
                + "\nCapture clock: ordered diagnostic writer observation time; immutable prefix and rolling tail; gaps possible\n"
                + sceneHistory() + data.text() + (events == null ? "" : "\nSoak events (separate retained chronology):\n" + events.text()
                        + "\nSoak summaries (separate retained chronology):\n" + summaries.text());
    }

    synchronized void clear() {
        NativeProfilingControl.stop(session);
        data = events = summaries = null;
        lastSample.clear();
        active = false;
        sceneCount = 0;
        environment = null;
        started = null;
    }
}
