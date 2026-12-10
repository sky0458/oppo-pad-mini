package io.github.externalvnc.repo.manager.rfb;

import java.util.concurrent.TimeUnit;
import io.github.externalvnc.common.ConnectionHealth;
import io.github.externalvnc.common.TransportProgress;

import static io.github.externalvnc.common.ConnectionHealth.HEALTHY;
import static io.github.externalvnc.common.ConnectionHealth.IDLE;
import static io.github.externalvnc.common.ConnectionHealth.PROBING;
import static io.github.externalvnc.common.ConnectionHealth.SLOW;
import static io.github.externalvnc.common.ConnectionHealth.STALLED;
import static io.github.externalvnc.common.ConnectionHealth.SUSPECTED;

final class TransportHealthWatchdog {
    private static final long IDLE_NS = TimeUnit.SECONDS.toNanos(5);
    private static final long STALL_NS = TimeUnit.SECONDS.toNanos(15);
    private static final long SLOW_NS = TimeUnit.SECONDS.toNanos(60);

    record Progress(long read, long protocol, long readingSince, long writingSince,
                    long messageSince, long interaction, long waitingForSeedSince) {
        long inbound() { return Math.max(read, protocol); }

        TransportProgress ages(long now, long pixel, long write) {
            return new TransportProgress(age(now, read), age(now, protocol), age(now, pixel),
                    age(now, messageSince), age(now, readingSince), age(now, writingSince), age(now, write));
        }

        private static long age(long now, long timestamp) {
            return timestamp == 0 ? -1 : Math.max(0, TimeUnit.NANOSECONDS.toMillis(now - timestamp));
        }
    }
    record Decision(ConnectionHealth health, boolean requestProbe) { }

    private boolean pendingProbe;
    private long sentAt, evidenceAt;
    private boolean probed;

    synchronized void flushedProbe(long now, long priorProgress) {
        if (!pendingProbe || priorProgress > evidenceAt) {
            evidenceAt = priorProgress;
            sentAt = now;
            pendingProbe = true;
        }
        probed = true;
    }

    Decision check(long now, Progress progress) { return check(now, progress, 0L); }

    synchronized Decision check(long now, Progress progress, long ownedFlushNs) {
        long inbound = progress.inbound();
        if (pendingProbe && inbound > evidenceAt) pendingProbe = false;
        if (hardStall(now, progress) || probeTimedOut(now, progress, ownedFlushNs))
            return new Decision(STALLED, false);
        if (expired(now, progress.messageSince(), SLOW_NS))
            return new Decision(SLOW, false);
        if (pendingProbe) return new Decision(PROBING, false);
        return idleDecision(now, progress, inbound);
    }

    /** Passive probe admission only, after stall and in-flight probe decisions under the same monitor. */
    private Decision idleDecision(long now, Progress progress, long inbound) {
        boolean unansweredInput = progress.interaction() > inbound && expired(now, progress.interaction(), IDLE_NS);
        boolean incompleteSeed = expired(now, progress.waitingForSeedSince(), IDLE_NS);
        if (progress.messageSince() == 0 && (unansweredInput || incompleteSeed)) {
            boolean due = !probed || expired(now, sentAt, FramebufferRequestCoordinator.PROBE_INTERVAL_NS);
            return new Decision(due ? SUSPECTED : IDLE, due);
        }
        return new Decision(expired(now, inbound, IDLE_NS) ? IDLE : HEALTHY, false);
    }

    private static boolean hardStall(long now, Progress progress) {
        return expired(now, progress.writingSince(), STALL_NS)
                || (progress.messageSince() != 0 && progress.readingSince() != 0
                    && expired(now, Math.max(progress.read(), progress.readingSince()), STALL_NS));
    }

    private boolean probeTimedOut(long now, Progress progress, long ownedFlushNs) {
        if (!pendingProbe || progress.messageSince() != 0 || !expired(now, sentAt, STALL_NS)) return false;
        // A later, actually flushed L3 can finish its existing response window.
        // Bound the extension by the original probe, not a rolling sequence of retries.
        return !ownedResponseWindow(now, ownedFlushNs);
    }

    private boolean ownedResponseWindow(long now, long flush) {
        long response = FramebufferRequestCoordinator.FULL_RESPONSE_TIMEOUT_NS;
        return flush > sentAt && flush <= now && now - flush < response
                && now - sentAt < STALL_NS + response;
    }

    private static boolean expired(long now, long since, long threshold) {
        return since != 0 && now - since >= threshold;
    }
}
