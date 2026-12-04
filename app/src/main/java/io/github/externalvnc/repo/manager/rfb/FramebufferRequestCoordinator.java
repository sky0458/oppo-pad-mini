package io.github.externalvnc.repo.manager.rfb;

import io.github.externalvnc.common.FrameRate;
import io.github.externalvnc.common.OperationIdentity;
import io.github.externalvnc.common.RecoveryRefreshEvent;
import io.github.externalvnc.common.RecoveryRefreshEvent.Phase;
import io.github.externalvnc.common.RefreshReason;
import io.github.externalvnc.common.TrafficControlMode.ApplePushStatus;
import io.github.externalvnc.common.TrafficControlMode.PushMode;
import io.github.externalvnc.common.TrafficControlMode.VerificationPhase;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.function.Predicate;

/** Bounded pending intents, a reserved Writer batch and one waiting full response. */
final class FramebufferRequestCoordinator {
    static final long PROBE_INTERVAL_NS = TimeUnit.SECONDS.toNanos(30);
    static final long FULL_RESPONSE_TIMEOUT_NS = TimeUnit.SECONDS.toNanos(10);
    static final long MAX_FULL_WAIT_NS = TimeUnit.SECONDS.toNanos(60);
    private static final long MANUAL_INTERVAL_NS = TimeUnit.SECONDS.toNanos(1);

    enum IntentState { IDLE, QUEUED, SENT, WAITING_RESPONSE, RESPONSE_OBSERVED, TIMED_OUT, CANCELLED }
    enum AppleFallback { NONE, REQUEST_FULL, EXPIRED }

    record Intent(RefreshReason reason, long generation, OperationIdentity owner) {
        RecoveryRefreshEvent event(Phase phase, long flushedAt, boolean apple) {
            return new RecoveryRefreshEvent(owner, reason, phase, flushedAt, apple);
        }
    }

    record Request(long batch, RefreshReason reason, List<Intent> intents, long generation) {
        boolean manual() { return includes(RefreshReason.USER_REFRESH); }
        boolean healthProbe() { return includes(RefreshReason.HEALTH_PROBE); }
        private boolean includes(RefreshReason kind) { return intents.stream().anyMatch(i -> i.reason() == kind); }
        Request withIntents(List<Intent> remaining) {
            return new Request(batch, reason, Collections.unmodifiableList(remaining), generation);
        }
    }

    record IntentSnapshot(IntentState state, RefreshReason reason, long generation,
                          long queuedAtNs, long flushedAtNs, boolean waitingFull) { }
    record Expiration(Request request, long receiptNs) { }

    private final EnumMap<RefreshReason, Intent> pending = new EnumMap<>(RefreshReason.class);
    private final ScheduledExecutorService timer;
    private final Predicate<Request> postWriter;
    private final Consumer<RecoveryRefreshEvent> events;
    private final LongSupplier clock;
    private final long responseTimeout;
    private ScheduledFuture<?> wake;
    private long wakeVersion, nextBatch, newestOwner, cancelledThrough;
    private boolean enabled, stopped, push, readingMessage, ordinary, waitFull;
    private long lastOrdinary, lastUser, lastProbe, layoutGeneration = -1, latestGeneration;
    private boolean sentOrdinary, sentUser, sentProbe, ambiguousNext;
    private int fps = FrameRate.DEFAULT;
    private Request reserved, full;
    private IntentState fullState = IntentState.IDLE;
    private long fullQueuedAt, fullFlushedAt, fullReceiptAt;
    private boolean fullFencesRecovery;
    private long applePushRevision;
    private final AppleFallbackWindow appleFallback = new AppleFallbackWindow();

    FramebufferRequestCoordinator(ScheduledExecutorService timer, BooleanSupplier post, LongSupplier clock) {
        this(timer, ignored -> post.getAsBoolean(), clock, ignored -> { });
    }

    FramebufferRequestCoordinator(ScheduledExecutorService timer, Predicate<Request> post, LongSupplier clock,
                                  Consumer<RecoveryRefreshEvent> events) {
        this.timer = timer;
        postWriter = post;
        this.clock = clock;
        this.events = events;
        responseTimeout = FULL_RESPONSE_TIMEOUT_NS;
    }

    synchronized void start(boolean applePush) {
        if (stopped) return;
        enabled = true;
        push = applePush;
        offer(RefreshReason.INITIAL_SYNC, 0);
    }

    synchronized void setApplePushActive(boolean applePush) {
        if (push == applePush) return;
        push = applePush;
        if (!applePush) {
            ordinary = false;
            sentOrdinary = false;
        }
        arm();
    }

    synchronized void updateApplePush(ApplePushStatus status, long unconfirmedAt) {
        if (stopped || status.revision() <= applePushRevision) return;
        applePushRevision = status.revision();
        if (status.phase() == VerificationPhase.ROLLBACK_UNCONFIRMED) {
            appleFallback.start(unconfirmedAt);
            pending.remove(RefreshReason.APPLE_REARM);
            setApplePushActive(false);
        } else {
            setApplePushActive(status.mode() != PushMode.REQUEST_PACED);
        }
    }

    synchronized AppleFallback checkAppleFallback(long now) {
        return stopped ? AppleFallback.NONE : appleFallback.check(now);
    }

    synchronized void onTrustedAppleFallbackFrame(long now) {
        if (appleFallback.observeTrustedPixels(now)) arm();
    }

    private static final class AppleFallbackWindow {
        private long started;
        private boolean waiting, offeredFull, claimedFull;

        void start(long now) {
            waiting = true;
            started = now;
        }

        AppleFallback check(long now) {
            if (!waiting) return AppleFallback.NONE;
            long elapsed = now - started;
            if (elapsed >= 2 * FULL_RESPONSE_TIMEOUT_NS) return AppleFallback.EXPIRED;
            if (elapsed >= FULL_RESPONSE_TIMEOUT_NS && !offeredFull && !claimedFull) {
                offeredFull = true;
                return AppleFallback.REQUEST_FULL;
            }
            return AppleFallback.NONE;
        }

        boolean observeTrustedPixels(long now) {
            if (!waiting || now < started) return false;
            waiting = false;
            return true;
        }

        void claimFull() { claimedFull |= waiting; }
        boolean blocksFull() { return waiting && claimedFull; }
    }

    boolean offer(RefreshReason reason, long generation) { return offer(reason, generation, null); }

    boolean offer(RefreshReason reason, long generation, OperationIdentity owner) {
        List<Intent> replaced = new ArrayList<>();
        synchronized (this) {
            if (!enabled || stopped) return false;
            latestGeneration = Math.max(latestGeneration, generation);
            if (reason == RefreshReason.DESKTOP_RESIZE && !acceptLayoutRefresh(generation)) return true;
            Intent previous = pending.get(reason);
            if (owner == null && previous != null && previous.owner() != null) return true;
            if (owner != null) {
                if (alreadyAdmitted(previous, owner)) return true;
                if (owner.operationToken() <= Math.max(newestOwner, cancelledThrough)) return false;
                newestOwner = owner.operationToken();
                reserved = supersedeReason(reserved, reason, replaced);
                full = supersedeReason(full, reason, replaced);
            }
            if (previous != null) replaced.add(previous);
            pending.put(reason, new Intent(reason, generation, owner));
            arm();
        }
        publish(replaced, Phase.SUPERSEDED, 0, false);
        return true;
    }

    private boolean acceptLayoutRefresh(long generation) {
        if (layoutGeneration == generation) return false;
        layoutGeneration = generation;
        return true;
    }

    private static boolean sameOwner(Intent intent, OperationIdentity owner) {
        return intent != null && owner.equals(intent.owner());
    }

    private boolean alreadyAdmitted(Intent pendingIntent, OperationIdentity owner) {
        return sameOwner(pendingIntent, owner) || containsOwner(reserved, owner) || containsOwner(full, owner);
    }

    private static boolean containsOwner(Request request, OperationIdentity owner) {
        return request != null && request.intents().stream().anyMatch(intent -> sameOwner(intent, owner));
    }

    private static Request supersedeReason(Request request, RefreshReason reason, List<Intent> replaced) {
        if (request == null) return null;
        List<Intent> remaining = new ArrayList<>();
        for (Intent intent : request.intents()) {
            if (intent.reason() == reason) replaced.add(intent);
            else remaining.add(intent);
        }
        return request.withIntents(remaining);
    }

    void cancel(OperationIdentity owner) {
        if (owner == null) return;
        List<Intent> removed = new ArrayList<>();
        synchronized (this) {
            // A cancelled task can arrive for the first time after this call. Earlier callbacks
            // may still complete for already-admitted owners unless that exact owner was cancelled.
            cancelledThrough = Math.max(cancelledThrough, owner.operationToken());
            pending.values().removeIf(intent -> removeOwner(intent, owner, removed));
            reserved = withoutOwner(reserved, owner, removed);
            full = withoutOwner(full, owner, removed);
            arm();
        }
        publish(removed, Phase.CANCELLED, 0, false);
    }

    private static boolean removeOwner(Intent intent, OperationIdentity owner, List<Intent> removed) {
        if (!owner.equals(intent.owner())) return false;
        removed.add(intent);
        return true;
    }

    private static Request withoutOwner(Request request, OperationIdentity owner, List<Intent> removed) {
        if (request == null) return null;
        List<Intent> remaining = new ArrayList<>();
        for (Intent intent : request.intents()) {
            if (!removeOwner(intent, owner, removed)) remaining.add(intent);
        }
        return request.withIntents(remaining);
    }

    synchronized void clearHealthIntent() {
        Intent health = pending.get(RefreshReason.HEALTH_PROBE);
        if (health != null && health.owner() == null) {
            pending.remove(RefreshReason.HEALTH_PROBE);
            arm();
        }
    }

    synchronized void setFps(int target) {
        fps = FrameRate.normalize(target);
        arm();
    }

    synchronized long beginMessage(boolean pixelMessage, long lastRead) {
        readingMessage = true;
        return pixelMessage && !push && ordinary && !waitFull && !ambiguousNext && sentOrdinary
                && lastRead >= lastOrdinary ? lastRead - lastOrdinary : -1;
    }

    synchronized void endMessage(boolean pixelMessage) { endMessage(pixelMessage, pixelMessage); }

    synchronized void endMessage(boolean framebufferMessage, boolean pixelUpdated) {
        readingMessage = false;
        if (framebufferMessage) {
            ambiguousNext = ordinary && waitFull;
            if (pixelUpdated) {
                ordinary = false;
                waitFull = false;
                if (fullState == IntentState.WAITING_RESPONSE || fullState == IntentState.SENT) {
                    fullState = IntentState.RESPONSE_OBSERVED;
                }
            } else if (!push) {
                // Empty RFB replies release incremental pacing. An owned full batch still has its
                // own deadline until valid pixels arrive.
                ordinary = false;
                waitFull = false;
            }
        }
        arm();
    }

    synchronized Expiration expire(long now, boolean activeLargeMessage) {
        long elapsed = now - fullReceiptAt;
        if (fullState != IntentState.WAITING_RESPONSE || elapsed < responseTimeout
                || (activeLargeMessage && elapsed < MAX_FULL_WAIT_NS)) return null;
        fullState = IntentState.TIMED_OUT;
        waitFull = false;
        arm();
        return new Expiration(full, fullReceiptAt);
    }

    boolean checkTimeout(long now, boolean activeLargeMessage) { return expire(now, activeLargeMessage) != null; }

    synchronized IntentSnapshot intentSnapshot() {
        return new IntentSnapshot(fullState, full == null ? null : full.reason(),
                full == null ? 0 : full.generation(), fullQueuedAt, fullFlushedAt, waitFull);
    }

    Request take() {
        Request next;
        long generation;
        synchronized (this) {
            if (reserved == null) reserved = reserve();
            next = reserved;
            generation = latestGeneration;
        }
        return next == null ? null : begin(next, generation);
    }

    Request begin(Request queued, long frameGeneration) {
        List<Intent> stale = new ArrayList<>();
        Request result;
        synchronized (this) {
            if (stopped || reserved == null || reserved.batch() != queued.batch()) return null;
            Request candidate = reserved;
            reserved = null;
            List<Intent> eligible = new ArrayList<>();
            for (Intent intent : candidate.intents()) {
                if (intent.owner() != null && intent.generation() != frameGeneration) stale.add(intent);
                else eligible.add(intent);
            }
            result = claim(candidate, eligible, stale);
            arm();
        }
        publish(stale, Phase.CANCELLED, 0, false);
        return result;
    }

    private Request claim(Request candidate, List<Intent> intents, List<Intent> retired) {
        long now = clock.getAsLong();
        if (intents.isEmpty()) return null;
        RefreshReason reason = intents.get(0).reason();
        if (pausedAtBoundary(reason, now)) {
            for (Intent intent : intents) {
                if (pending.putIfAbsent(intent.reason(), intent) != null) retired.add(intent);
            }
            return null;
        }
        Request request = new Request(candidate.batch(), reason, Collections.unmodifiableList(intents),
                candidate.generation());
        if (reason == RefreshReason.INCREMENTAL) {
            ordinary = true;
            sentOrdinary = false;
        } else if (isFull(reason)) {
            appleFallback.claimFull();
            full = request;
            fullFencesRecovery = intents.stream().anyMatch(intent -> intent.owner() != null);
            waitFull = true;
            fullQueuedAt = now;
            fullFlushedAt = 0;
            fullState = IntentState.SENT;
        }
        return request;
    }

    private boolean pausedAtBoundary(RefreshReason reason, long now) {
        return readingMessage || delay(reason, now) > 0;
    }

    List<Intent> sent(Request request, long flushedAt) { return sent(request, flushedAt, flushedAt); }

    List<Intent> sent(Request request, long flushedAt, long receiptAt) {
        List<Intent> owners = Collections.emptyList();
        synchronized (this) {
            if (stopped) return owners;
            if (request.reason() == RefreshReason.INCREMENTAL) {
                lastOrdinary = flushedAt;
                sentOrdinary = true;
            } else if (full != null && full.batch() == request.batch()) {
                fullFlushedAt = flushedAt;
                fullReceiptAt = receiptAt;
                if (fullState == IntentState.SENT) fullState = IntentState.WAITING_RESPONSE;
                owners = full.intents();
            }
            if (request.healthProbe()) { lastProbe = flushedAt; sentProbe = true; }
            if (request.manual()) { lastUser = flushedAt; sentUser = true; }
            arm();
        }
        return owners;
    }

    void stop() {
        List<Intent> abandoned;
        synchronized (this) {
            stopped = true;
            wakeVersion++;
            abandoned = new ArrayList<>(pending.values());
            if (reserved != null) abandoned.addAll(reserved.intents());
            if (full != null && (fullState == IntentState.WAITING_RESPONSE || fullState == IntentState.SENT)) {
                abandoned.addAll(full.intents());
            }
            pending.clear();
            reserved = full = null;
            waitFull = false;
            fullState = IntentState.CANCELLED;
            if (wake != null) wake.cancel(false);
            wake = null;
        }
        publish(abandoned, Phase.CANCELLED, 0, false);
    }

    private static boolean isFull(RefreshReason reason) {
        return reason != RefreshReason.INCREMENTAL && reason != RefreshReason.APPLE_REARM;
    }

    private Request reserve() {
        if (!enabled || stopped || readingMessage || reserved != null) return null;
        long now = clock.getAsLong();
        RefreshReason reason = pending.keySet().stream().filter(candidate -> delay(candidate, now) == 0)
                .findFirst().orElse(RefreshReason.INCREMENTAL);
        if (delay(reason, now) != 0) return null;
        List<Intent> intents = new ArrayList<>();
        if (isFull(reason)) {
            for (Intent intent : pending.values()) if (isFull(intent.reason())) intents.add(intent);
            pending.values().removeAll(intents);
            if (push) pending.remove(RefreshReason.APPLE_REARM);
        } else {
            pending.remove(reason);
            intents.add(new Intent(reason, latestGeneration, null));
        }
        // Send the selected priority first. Other reasons retain their owners for result delivery.
        intents.sort((left, right) -> Boolean.compare(right.reason() == reason, left.reason() == reason));
        return new Request(++nextBatch, reason, Collections.unmodifiableList(intents), latestGeneration);
    }

    private long delay(RefreshReason reason, long now) {
        return switch (reason) {
            case INCREMENTAL -> push || ordinary || waitFull ? Long.MAX_VALUE
                    : remaining(sentOrdinary, lastOrdinary, 1_000_000_000L / fps, now);
            case USER_REFRESH -> waitsForFullResponse() ? Long.MAX_VALUE
                    : remaining(sentUser, lastUser, MANUAL_INTERVAL_NS, now);
            case HEALTH_PROBE -> waitsForFullResponse() ? Long.MAX_VALUE
                    : remaining(sentProbe, lastProbe, PROBE_INTERVAL_NS, now);
            case APPLE_REARM -> push ? 0 : Long.MAX_VALUE;
            case SUBSCRIPTION_REBIND, RENDER_RECOVERY -> waitsForFullResponse() ? Long.MAX_VALUE : 0;
            case INITIAL_SYNC, DESKTOP_RESIZE -> layoutDelay();
        };
    }

    private long layoutDelay() {
        return appleFallback.blocksFull() ? Long.MAX_VALUE : 0;
    }

    private boolean waitsForFullResponse() {
        return appleFallback.blocksFull() || waitFull || (fullFencesRecovery
                && (fullState == IntentState.WAITING_RESPONSE || fullState == IntentState.SENT));
    }

    private static long remaining(boolean sent, long last, long interval, long now) {
        return sent ? Math.max(0, interval - (now - last)) : 0;
    }

    private void arm() {
        long version = ++wakeVersion;
        if (wake != null) wake.cancel(false);
        wake = null;
        if (!enabled || stopped || readingMessage || reserved != null) return;
        long now = clock.getAsLong();
        long delay = delay(RefreshReason.INCREMENTAL, now);
        for (RefreshReason reason : pending.keySet()) delay = Math.min(delay, delay(reason, now));
        if (delay != Long.MAX_VALUE) wake = timer.schedule(() -> post(version), delay, TimeUnit.NANOSECONDS);
    }

    private void post(long version) {
        Request queued;
        synchronized (this) {
            if (version != wakeVersion) return;
            wake = null;
            reserved = queued = reserve();
            if (queued == null) arm();
        }
        if (queued == null || postWriter.test(queued)) return;
        List<Intent> rejected = Collections.emptyList();
        synchronized (this) {
            if (reserved != null && reserved.batch() == queued.batch()) {
                rejected = reserved.intents();
                reserved = null;
                long retry = ++wakeVersion;
                wake = timer.schedule(() -> post(retry), 10, TimeUnit.MILLISECONDS);
            }
        }
        publish(rejected, Phase.REJECTED, 0, false);
    }

    private void publish(List<Intent> intents, Phase phase, long time, boolean apple) {
        for (Intent intent : intents) publish(intent, phase, time, apple);
    }

    private void publish(Intent intent, Phase phase, long time, boolean apple) {
        if (intent != null && intent.owner() != null) events.accept(intent.event(phase, time, apple));
    }
}
