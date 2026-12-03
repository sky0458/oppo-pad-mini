package io.github.externalvnc.repo.manager.rfb;

import java.util.EnumSet;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;
import io.github.externalvnc.common.FrameRate;
import io.github.externalvnc.common.RefreshReason;

import static io.github.externalvnc.common.RefreshReason.*;

/** One pending writer task, one logical update batch, and a coalesced set of repair intents. */
final class FramebufferRequestCoordinator {
    static final long PROBE_INTERVAL_NS = TimeUnit.SECONDS.toNanos(30);
    private static final long MANUAL_INTERVAL_NS = TimeUnit.SECONDS.toNanos(1);
    private final EnumSet<RefreshReason> pending = EnumSet.noneOf(RefreshReason.class);
    private final ScheduledExecutorService timer;
    private final BooleanSupplier postWriter;
    private final LongSupplier clock;
    private ScheduledFuture<?> wake;
    private long wakeVersion;
    private boolean enabled, stopped, push, writerQueued, readingMessage, ordinary, waitFull;
    private long lastOrdinary, lastUser, lastProbe, layoutGeneration = -1;
    private boolean sentOrdinary, sentUser, sentProbe, ambiguousNext;
    private int fps = FrameRate.DEFAULT;

    record Request(RefreshReason reason, boolean healthProbe, boolean manual) { }

    FramebufferRequestCoordinator(ScheduledExecutorService timer, BooleanSupplier postWriter,
                                  LongSupplier clock) {
        this.timer = timer;
        this.postWriter = postWriter;
        this.clock = clock;
    }

    synchronized void start(boolean applePush) {
        if (stopped) return;
        enabled = true;
        push = applePush;
        offer(INITIAL_SYNC, 0);
    }

    synchronized boolean offer(RefreshReason reason, long generation) {
        if (!enabled || stopped) return false;
        if (reason == DESKTOP_RESIZE) {
            if (layoutGeneration == generation) return true;
            layoutGeneration = generation;
        }
        pending.add(reason);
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
        readingMessage = false;
        if (pixelMessage) {
            // The peer can fulfill an incremental and a full request with one update or two.
            // Retire the batch at a boundary. A trailing update is safe to decode independently.
            ambiguousNext = ordinary && waitFull;
            ordinary = false;
            waitFull = false;
        }
        // A non-frame message proves liveness. The next rate-limited repaint is allowed,
        // while an ordinary damage request may still be waiting on the server.
        if (!pixelMessage && waitFull) waitFull = false;
        arm();
    }

    synchronized Request take() {
        writerQueued = false;
        long now = clock.getAsLong();
        RefreshReason reason = next(now);
        if (reason == null) {
            arm();
            return null;
        }
        boolean full = reason != INCREMENTAL && reason != APPLE_REARM;
        boolean manual = full && pending.contains(USER_REFRESH);
        boolean health = full && pending.contains(HEALTH_PROBE);
        if (reason == INCREMENTAL) {
            ordinary = true;
            sentOrdinary = false;
        } else if (reason != APPLE_REARM) {
            waitFull = true;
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
        return new Request(reason, health, manual);
    }

    synchronized void sent(Request request, long flushedAt) {
        if (request.reason() == INCREMENTAL) {
            lastOrdinary = flushedAt;
            sentOrdinary = true;
        }
        if (request.healthProbe()) lastProbe = flushedAt;
        if (request.manual()) lastUser = flushedAt;
        arm();
    }

    synchronized void stop() {
        stopped = true;
        wakeVersion++;
        pending.clear();
        if (wake != null) wake.cancel(false);
        wake = null;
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
