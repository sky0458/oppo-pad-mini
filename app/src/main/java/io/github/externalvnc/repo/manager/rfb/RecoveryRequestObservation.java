package io.github.externalvnc.repo.manager.rfb;

import io.github.externalvnc.common.DesktopEvents;
import io.github.externalvnc.common.LogLevel;
import io.github.externalvnc.common.OperationIdentity;
import io.github.externalvnc.repo.manager.rfb.FramebufferRequestCoordinator.Intent;
import io.github.externalvnc.repo.manager.rfb.FramebufferRequestCoordinator.IntentState;
import io.github.externalvnc.repo.manager.rfb.FramebufferRequestCoordinator.Request;
import java.util.Collection;
import java.util.concurrent.TimeUnit;

/** Immutable watchdog evidence. Observations never admit or reorder requests. */
record RecoveryRequestObservation(Intent intent, String stage, long observedAtNs, long batch,
                                  long reservedAtNs, long claimAtNs, long flushedAtNs,
                                  boolean readerBoundary, boolean otherReservation,
                                  boolean fullFence, boolean appleFence, long eligibilityDelayNs) {
    record Selected(Intent intent, String stage, Request request) {
        RecoveryRequestObservation observe(long now, boolean reading, Request reserved,
                                           boolean fullFence, boolean appleFence, long delay,
                                           long claimAt, long flushedAt) {
            boolean pending = request == null;
            boolean waiting = pending || request == reserved;
            return new RecoveryRequestObservation(intent, stage, now,
                    pending ? 0 : request.batch(), pending ? 0 : request.reservedAtNs(),
                    waiting ? 0 : claimAt, waiting ? 0 : flushedAt,
                    reading, reserved != null && request != reserved, fullFence, appleFence, delay);
        }
    }

    /** Prefer the newest currently retained owner, not an obsolete token watermark. */
    static Selected select(Collection<Intent> pending, Request reserved, Request full, IntentState state) {
        Selected latest = latest(null, pending, "PENDING", null);
        latest = latest(latest, reserved, "RESERVED");
        return latest(latest, full, state.name());
    }

    private static Selected latest(Selected previous, Request request, String stage) {
        return request == null ? previous : latest(previous, request.intents(), stage, request);
    }

    private static Selected latest(Selected previous, Collection<Intent> intents, String stage, Request request) {
        Selected result = previous;
        for (Intent intent : intents) {
            if (intent.owner() != null && (result == null
                    || intent.owner().operationToken() > result.intent().owner().operationToken())) {
                result = new Selected(intent, stage, request);
            }
        }
        return result;
    }

    /** Conservative: only the newest retained owner with an actual current-geometry flush
     * can lend its response window to the passive transport probe. Pending or terminal owners
     * deliberately yield no grace. The watchdog independently enforces its absolute deadline. */
    static long logAndOwnedFlush(DesktopEvents listener, RecoveryRequestObservation o, long generation) {
        logWait(listener, o);
        return o != null && "WAITING_RESPONSE".equals(o.stage())
                && o.intent().generation() == generation
                && o.intent().owner().operationType() == OperationIdentity.OperationType.FRAME_RECOVERY_L3
                ? o.flushedAtNs() : 0L;
    }

    static void logWait(DesktopEvents listener, RecoveryRequestObservation o) {
        if (o == null) return;
        listener.onDiagnostic(LogLevel.DEBUG, "FRAME_RECOVERY_QUEUE",
                "schema=1 event=OBSERVED" + identity(o.intent()) + " stage=" + o.stage()
                        + " batch=" + o.batch() + " offeredNs=" + o.intent().offeredAtNs()
                        + " reservedNs=" + o.reservedAtNs() + " claimNs=" + o.claimAtNs()
                        + " flushedNs=" + o.flushedAtNs() + " observedNs=" + o.observedAtNs()
                        + " offeredAgeMs=" + elapsedMs(o.intent().offeredAtNs(), o.observedAtNs())
                        + " readerBoundary=" + o.readerBoundary() + " otherReservation=" + o.otherReservation()
                        + " fullFence=" + o.fullFence() + " appleFence=" + o.appleFence()
                        + " eligibilityDelayMs=" + eligibilityMs(o.eligibilityDelayNs()));
    }

    static void logClaim(DesktopEvents listener, Request request) {
        for (Intent intent : request.intents()) {
            if (intent.owner() == null) continue;
            long now = System.nanoTime();
            listener.onDiagnostic(LogLevel.DEBUG, "FRAME_RECOVERY_QUEUE",
                    "schema=1 event=CLAIM_OBSERVED" + identity(intent) + " batch=" + request.batch()
                            + " offeredNs=" + intent.offeredAtNs() + " reservedNs=" + request.reservedAtNs()
                            + " observedNs=" + now
                            + " offerToReserveMs=" + elapsedMs(intent.offeredAtNs(), request.reservedAtNs())
                            + " reserveToClaimObservedMs=" + elapsedMs(request.reservedAtNs(), now));
        }
    }

    private static String identity(Intent intent) {
        OperationIdentity owner = intent.owner();
        return " logical=" + owner.session().logicalSessionId() + " epoch=" + owner.session().transportEpoch()
                + " gen=" + owner.frame().frameGeneration() + " token=" + owner.operationToken()
                + " reason=" + intent.reason();
    }

    private static long eligibilityMs(long delay) {
        return delay == Long.MAX_VALUE ? -1L : TimeUnit.NANOSECONDS.toMillis(delay);
    }

    private static long elapsedMs(long start, long end) {
        return start <= 0L || end < start ? -1L : TimeUnit.NANOSECONDS.toMillis(end - start);
    }
}
