package io.github.externalvnc.repo.manager.rfb;

import java.util.EnumSet;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;
import io.github.externalvnc.common.FrameRate;
import io.github.externalvnc.common.RefreshReason;

import static io.github.externalvnc.common.RefreshReason.APPLE_REARM;
import static io.github.externalvnc.common.RefreshReason.DESKTOP_RESIZE;
import static io.github.externalvnc.common.RefreshReason.HEALTH_PROBE;
import static io.github.externalvnc.common.RefreshReason.INCREMENTAL;
import static io.github.externalvnc.common.RefreshReason.INITIAL_SYNC;
import static io.github.externalvnc.common.RefreshReason.RENDER_RECOVERY;
import static io.github.externalvnc.common.RefreshReason.SUBSCRIPTION_REBIND;
import static io.github.externalvnc.common.RefreshReason.USER_REFRESH;

/**
 * One pending writer task, one logical update batch, and a coalesced set of repair intents with
 * explicit recovery intent lifecycle and bounded {@code waitFull} timeout handling (FR-07).
 */
final class FramebufferRequestCoordinator {
    static final long PROBE_INTERVAL_NS = TimeUnit.SECONDS.toNanos(30);
    static final long FULL_RESPONSE_TIMEOUT_NS = TimeUnit.SECONDS.toNanos(10);
    private static final long MANUAL_INTERVAL_NS = TimeUnit.SECONDS.toNanos(1);

    enum IntentState {
        IDLE,
        QUEUED,
        SENT,
        WAITING_RESPONSE,
        RESPONSE_OBSERVED,
        COMPLETED,
        TIMED_OUT,
        CANCELLED
    }

    record Request(RefreshReason reason, boolean healthProbe, boolean manual, long generation) { }

    record IntentSnapshot(IntentState state, RefreshReason reason, long generation,
                          long queuedAtNs, long flushedAtNs, boolean waitingFull) { }

    private final EnumSet<RefreshReason> pending = EnumSet.noneOf(RefreshReason.class);
    private final ScheduledExecutorService timer;
    private final BooleanSupplier postWriter;
    private final LongSupplier clock;
    private final long fullResponseTimeoutNs;
    private ScheduledFuture<?> wake;
    private long wakeVersion;
    private boolean enabled, stopped, push, writerQueued, readingMessage, ordinary, waitFull;
    private long lastOrdinary, lastUser, lastProbe, layoutGeneration = -1;
    private boolean sentOrdinary, sentUser, sentProbe, ambiguousNext;
    private int fps = FrameRate.DEFAULT;

    private IntentState intentState = IntentState.IDLE;
    private RefreshReason activeFullReason;
    private long activeFullGeneration;
    private long latestOfferedGeneration;
    private long fullQueuedAt, fullFlushedAt;
    private boolean fullFlushed;

    FramebufferRequestCoordinator(ScheduledExecutorService timer, BooleanSupplier postWriter,
                                  LongSupplier clock) {
        this(timer, postWriter, clock, FULL_RESPONSE_TIMEOUT_NS);
    }

    FramebufferRequestCoordinator(ScheduledExecutorService timer, BooleanSupplier postWriter,
                                  LongSupplier clock, long fullResponseTimeoutNs) {
        this.timer = timer;
        this.postWriter = postWriter;
        this.clock = clock;
        this.fullResponseTimeoutNs = Math.max(TimeUnit.MILLISECONDS.toNanos(500), fullResponseTimeoutNs);
    }

    synchronized void start(boolean applePush) {
        if (stopped) return;
        enabled = true;
        push = applePush;
        offer(INITIAL_SYNC, 0);
    }

    /** Dynamically toggles server-push mode (used only when experimental REQUEST_PACED activates/rolls back). */
    synchronized void setApplePushActive(boolean applePush) {
        if (stopped || push == applePush) return;
        push = applePush;
        if (!applePush) {
            ordinary = false;
            sentOrdinary = false;
        }
        arm();
    }

    synchronized boolean offer(RefreshReason reason, long generation) {
        if (!enabled || stopped) return false;
        if (generation > 0L) latestOfferedGeneration = generation;
        if (reason == DESKTOP_RESIZE) {
            if (layoutGeneration == generation) return true;
            layoutGeneration = generation;
        }
        pending.add(reason);
        if (isFullReason(reason) && !waitFull
                && intentState != IntentState.SENT && intentState != IntentState.WAITING_RESPONSE) {
            intentState = IntentState.QUEUED;
            activeFullReason = reason;
            activeFullGeneration = generation;
            fullQueuedAt = clock.getAsLong();
        }
        arm();
        return true;
    }

    synchronized void clearHealthIntent() {
        if (pending.remove(HEALTH_PROBE)) arm();
    }

    synchronized void setFps(int target) {
        fps = FrameRate.normalize(target);
        arm();
    }

    synchronized long beginMessage(boolean pixelMessage, long lastRead) {
        readingMessage = true;
        // An overlapping full request or unsolicited/buffered data has no unique request timestamp.
        return pixelMessage && !push && ordinary && !waitFull && !ambiguousNext && sentOrdinary
                && lastRead >= lastOrdinary ? lastRead - lastOrdinary : -1;
    }

    synchronized void endMessage(boolean pixelMessage) {
        endMessage(pixelMessage, pixelMessage);
    }

    /**
     * Ends processing of one server RFB message.
     *
     * <p>Only genuine pixel-updating {@code FramebufferUpdate} messages confirm a waiting recovery
     * intent ({@link IntentState#RESPONSE_OBSERVED}). Non-pixel server messages (Cursor, ServerAck,
     * StateChange, Bell, DisplayInfo2, MVS QuantizationUpdate, or MVS Partial All-Skip) never
     * confirm frame recovery and never clear Apple Push {@code waitFull}.
     */
    synchronized void endMessage(boolean isFramebufferUpdateMessage, boolean pixelUpdated) {
        readingMessage = false;
        if (isFramebufferUpdateMessage) {
            // The peer can fulfill an incremental and a full request with one update or two.
            ambiguousNext = ordinary && waitFull;
            if (pixelUpdated) {
                ordinary = false;
                waitFull = false;
                fullFlushed = false;
                if (intentState == IntentState.WAITING_RESPONSE || intentState == IntentState.SENT) {
                    intentState = IntentState.RESPONSE_OBSERVED;
                }
            } else if (!push) {
                // Standard RFB servers may coalesce an empty FramebufferUpdate before the next
                // incremental request; release wire pacing without confirming recovery.
                ordinary = false;
                waitFull = false;
            }
        }
        arm();
    }

    /**
     * Checks whether a flushed full refresh / recovery request has exceeded its response window
     * from {@code fullFlushedAt}. Never times out while Writer is still blocked (handled by
     * TransportHealthWatchdog) or while a large message is actively streaming bytes.
     *
     * <p>On timeout, releases {@code waitFull} so subsequent escalated recovery or manual refresh
     * is not permanently blocked, without auto-re-enqueuing infinite full refreshes.
     */
    synchronized boolean checkTimeout(long now, boolean activeLargeMessage) {
        if (intentState != IntentState.WAITING_RESPONSE || !fullFlushed || activeLargeMessage) {
            return false;
        }
        if (now - fullFlushedAt < fullResponseTimeoutNs) return false;
        intentState = IntentState.TIMED_OUT;
        waitFull = false;
        fullFlushed = false;
        arm();
        return true;
    }

    synchronized void markCompleted() {
        if (intentState == IntentState.RESPONSE_OBSERVED
                || intentState == IntentState.WAITING_RESPONSE
                || intentState == IntentState.SENT) {
            intentState = IntentState.COMPLETED;
        }
    }

    synchronized void cancelRecoveryIntent() {
        pending.remove(USER_REFRESH);
        pending.remove(HEALTH_PROBE);
        pending.remove(RENDER_RECOVERY);
        pending.remove(SUBSCRIPTION_REBIND);
        if (intentState == IntentState.QUEUED || intentState == IntentState.SENT
                || intentState == IntentState.WAITING_RESPONSE) {
            intentState = IntentState.CANCELLED;
        }
        waitFull = false;
        fullFlushed = false;
        arm();
    }

    synchronized IntentSnapshot intentSnapshot() {
        return new IntentSnapshot(intentState, activeFullReason, activeFullGeneration,
                fullQueuedAt, fullFlushedAt, waitFull);
    }

    synchronized Request take() {
        writerQueued = false;
        long now = clock.getAsLong();
        RefreshReason reason = next(now);
        if (reason == null) {
            arm();
            return null;
        }
        boolean full = isFullReason(reason);
        boolean manual = full && pending.contains(USER_REFRESH);
        boolean health = full && pending.contains(HEALTH_PROBE);
        long gen = latestOfferedGeneration;
        if (reason == INCREMENTAL) {
            ordinary = true;
            sentOrdinary = false;
        } else if (full) {
            waitFull = true;
            fullFlushed = false;
            fullQueuedAt = now;
            activeFullReason = reason;
            activeFullGeneration = gen;
            intentState = IntentState.SENT;
            if (manual) {
                sentUser = true;
                lastUser = now;
            }
            if (health) {
                sentProbe = true;
                lastProbe = now;
            }
            pending.clear();
        }
        pending.remove(reason);
        return new Request(reason, health, manual, gen);
    }

    synchronized void sent(Request request, long flushedAt) {
        if (request.reason() == INCREMENTAL) {
            lastOrdinary = flushedAt;
            sentOrdinary = true;
        } else if (isFullReason(request.reason())) {
            fullFlushedAt = flushedAt;
            fullFlushed = true;
            if (intentState == IntentState.SENT) {
                intentState = IntentState.WAITING_RESPONSE;
            }
        }
        if (request.healthProbe()) lastProbe = flushedAt;
        if (request.manual()) lastUser = flushedAt;
        arm();
    }

    synchronized void stop() {
        stopped = true;
        wakeVersion++;
        pending.clear();
        waitFull = false;
        fullFlushed = false;
        intentState = IntentState.CANCELLED;
        if (wake != null) wake.cancel(false);
        wake = null;
    }

    private static boolean isFullReason(RefreshReason reason) {
        return reason != INCREMENTAL && reason != APPLE_REARM;
    }

    private RefreshReason next(long now) {
        if (!enabled || stopped || readingMessage) return null;
        for (RefreshReason reason : pending) {
            if (delay(reason, now) == 0) return reason;
        }
        return delay(INCREMENTAL, now) == 0 ? INCREMENTAL : null;
    }

    private long delay(RefreshReason reason, long now) {
        return switch (reason) {
            case INCREMENTAL -> push || ordinary || waitFull ? Long.MAX_VALUE
                    : remaining(sentOrdinary, lastOrdinary, 1_000_000_000L / fps, now);
            case USER_REFRESH -> waitFull ? Long.MAX_VALUE
                    : remaining(sentUser, lastUser, MANUAL_INTERVAL_NS, now);
            case HEALTH_PROBE -> waitFull ? Long.MAX_VALUE
                    : remaining(sentProbe, lastProbe, PROBE_INTERVAL_NS, now);
            case APPLE_REARM -> push ? 0 : Long.MAX_VALUE;
            case SUBSCRIPTION_REBIND, RENDER_RECOVERY -> waitFull ? Long.MAX_VALUE : 0;
            case INITIAL_SYNC, DESKTOP_RESIZE -> 0;
        };
    }

    private static long remaining(boolean sent, long last, long interval, long now) {
        return sent ? Math.max(0, interval - (now - last)) : 0;
    }

    private void arm() {
        long version = ++wakeVersion;
        if (wake != null) wake.cancel(false);
        wake = null;
        if (!enabled || stopped || readingMessage || writerQueued) return;
        long now = clock.getAsLong();
        long delay = delay(INCREMENTAL, now);
        for (RefreshReason reason : pending) delay = Math.min(delay, delay(reason, now));
        if (delay != Long.MAX_VALUE) {
            // Signal the existing writer. Timer callbacks never write to the socket.
            wake = timer.schedule(() -> post(version), delay, TimeUnit.NANOSECONDS);
        }
    }

    private synchronized void post(long version) {
        if (version != wakeVersion) return;
        wake = null;
        if (writerQueued || next(clock.getAsLong()) == null) {
            arm();
            return;
        }
        writerQueued = true;
        if (!postWriter.getAsBoolean()) writerQueued = false;
    }
}
