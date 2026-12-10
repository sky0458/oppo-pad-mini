package io.github.externalvnc.service;

import io.github.externalvnc.common.LogLevel;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;

/**
 * Lightweight defensive main-thread responsiveness detector (FR-14).
 *
 * <p>Reuses {@link SessionService}'s existing 1-second background monitor tick (creates no extra
 * threads), keeps at most one in-flight ping, pauses automatically when backgrounded or detached,
 * and rate-limits stack-frame diagnostics without restarting Activities or terminating the process.
 */
final class MainThreadHeartbeat {
    static final long UNRESPONSIVE_THRESHOLD_NS = TimeUnit.SECONDS.toNanos(5);
    static final long REPORT_COOLDOWN_NS = TimeUnit.SECONDS.toNanos(30);
    private static final int MAX_STACK_FRAMES = 10;

    private final Executor uiDispatcher;
    private final SessionService.DiagnosticLog log;
    private final LongSupplier clock;
    private final long unresponsiveThresholdNs;
    private final long reportCooldownNs;

    private final AtomicLong pendingPingId = new AtomicLong();
    private final AtomicLong pendingSentNs = new AtomicLong();
    private final AtomicLong lastReportNs = new AtomicLong();
    private final AtomicReference<Thread> observedUiThread = new AtomicReference<>();
    private final AtomicInteger unresponsiveReports = new AtomicInteger();
    private volatile long lastAckLatencyMs = -1L;

    MainThreadHeartbeat(Executor uiDispatcher, SessionService.DiagnosticLog log) {
        this(uiDispatcher, log, System::nanoTime, UNRESPONSIVE_THRESHOLD_NS, REPORT_COOLDOWN_NS);
    }

    MainThreadHeartbeat(Executor uiDispatcher, SessionService.DiagnosticLog log, LongSupplier clock) {
        this(uiDispatcher, log, clock, UNRESPONSIVE_THRESHOLD_NS, REPORT_COOLDOWN_NS);
    }

    MainThreadHeartbeat(Executor uiDispatcher, SessionService.DiagnosticLog log, LongSupplier clock,
                        long unresponsiveThresholdNs, long reportCooldownNs) {
        this.uiDispatcher = uiDispatcher;
        this.log = log;
        this.clock = clock == null ? System::nanoTime : clock;
        this.unresponsiveThresholdNs = Math.max(TimeUnit.MILLISECONDS.toNanos(100), unresponsiveThresholdNs);
        this.reportCooldownNs = Math.max(TimeUnit.MILLISECONDS.toNanos(500), reportCooldownNs);
    }

    /** Called from the background monitor scheduler once per second. */
    void poll(long nowNs, boolean foregroundVisible) {
        if (!foregroundVisible) {
            reset();
            return;
        }
        long sentAt = pendingSentNs.get();
        if (sentAt != 0L) {
            long elapsedNs = nowNs - sentAt;
            if (elapsedNs >= unresponsiveThresholdNs) {
                long prevReport = lastReportNs.get();
                if (prevReport == 0L || nowNs - prevReport >= reportCooldownNs) {
                    if (lastReportNs.compareAndSet(prevReport, nowNs)) {
                        unresponsiveReports.incrementAndGet();
                        long ageMs = TimeUnit.NANOSECONDS.toMillis(elapsedNs);
                        log.accept(LogLevel.WARN, "RENDER",
                                "MainThreadHeartbeat unresponsive ageMs=" + ageMs + stackSummary());
                    }
                }
            }
            return; // At most one in-flight ping at any time.
        }
        long id = pendingPingId.incrementAndGet();
        if (pendingSentNs.compareAndSet(0L, nowNs)) {
            uiDispatcher.execute(() -> {
                observedUiThread.set(Thread.currentThread());
                if (pendingPingId.get() == id) {
                    long started = pendingSentNs.getAndSet(0L);
                    if (started > 0L) {
                        long ackNow = clock.getAsLong();
                        lastAckLatencyMs = ackNow >= started
                                ? TimeUnit.NANOSECONDS.toMillis(ackNow - started) : 0L;
                    }
                }
            });
        }
    }

    void reset() {
        pendingPingId.incrementAndGet();
        pendingSentNs.set(0L);
    }

    int unresponsiveReports() { return unresponsiveReports.get(); }
    long lastAckLatencyMs() { return lastAckLatencyMs; }
    boolean hasPendingPing() { return pendingSentNs.get() != 0L; }

    private String stackSummary() {
        Thread uiThread = observedUiThread.get();
        if (uiThread == null) return "";
        StackTraceElement[] frames = uiThread.getStackTrace();
        if (frames == null || frames.length == 0) return "";
        StringBuilder sb = new StringBuilder(" stack=");
        int count = Math.min(MAX_STACK_FRAMES, frames.length);
        for (int i = 0; i < count; i++) {
            if (i > 0) sb.append("<-");
            StackTraceElement f = frames[i];
            sb.append(f.getClassName()).append('.').append(f.getMethodName()).append(':').append(f.getLineNumber());
        }
        return sb.toString();
    }
}
