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

    record Intent(RefreshReason reason, long generation, OperationIdentity owner, long offeredAtNs) {
        Intent(RefreshReason reason, long generation, OperationIdentity owner) {
            this(reason, generation, owner, 0L);
        }

        static Intent admitted(RefreshReason reason, long generation, OperationIdentity owner, LongSupplier clock) {
            return new Intent(reason, generation, owner, owner == null ? 0L : clock.getAsLong());
        }

        // Owned L3 already consumes the bounded recovery budget; an ownerless
        // health probe instead uses the ordinary 30-second anti-storm interval.
        long probeInterval() {
            return owner != null && owner.operationType() == OperationIdentity.OperationType.FRAME_RECOVERY_L3
                    ? 0L : PROBE_INTERVAL_NS;
        }

        RecoveryRefreshEvent event(Phase phase, long flushedAt, boolean apple) {
            return new RecoveryRefreshEvent(owner, reason, phase, flushedAt, apple);
        }
    }

    record Request(long batch, RefreshReason reason, List<Intent> intents, long generation, long reservedAtNs) {
        Request(long batch, RefreshReason reason, List<Intent> intents, long generation) {
            this(batch, reason, intents, generation, 0L);
        }

        boolean manual() { return includes(RefreshReason.USER_REFRESH); }
        boolean healthProbe() { return includes(RefreshReason.HEALTH_PROBE); }
        private boolean includes(RefreshReason kind) { return intents.stream().anyMatch(i -> i.reason() == kind); }
        Request withIntents(List<Intent> remaining) {
            return new Request(batch, reason, Collections.unmodifiableList(remaining), generation, reservedAtNs);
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
    }

    synchronized void start(boolean applePush) {
        if (stopped) return;
        enabled = true;
        push = applePush;
        offer(RefreshReason.INITIAL_SYNC, 0);
    }

    synchronized void updateApplePush(ApplePushStatus status, long unconfirmedAt) {
        if (stopped || !appleFallback.update(status, unconfirmedAt)) return;
        if (push == appleFallback.push) return;
        push = appleFallback.push;
        ordinary &= push;
        sentOrdinary &= push;
        arm();
    }

    synchronized AppleFallback checkAppleFallback(long now) {
        return stopped ? AppleFallback.NONE : appleFallback.check(now, fullState, fullFlushedAt);
    }

    synchronized void onTrustedAppleFallbackFrame(long now) {
        if (appleFallback.observeTrustedPixels(now)) arm();
    }

    private static final class AppleFallbackWindow {
        private long revision, started, lastTrustedFrame = Long.MIN_VALUE;
        private boolean push, waiting, offeredFull, claimedFull;

        boolean update(ApplePushStatus status, long unconfirmedAt) {
            if (status.revision() <= revision) return false;
            revision = status.revision();
            if (status.phase() == VerificationPhase.ROLLBACK_UNCONFIRMED) {
                beginEpisode(unconfirmedAt);
                push = false;
            } else {
                push = status.mode() != PushMode.REQUEST_PACED;
            }
            return true;
        }

        private void beginEpisode(long unconfirmedAt) {
            if (unconfirmedAt > started) {
                offeredFull = false;
                claimedFull = false;
            }
            started = Math.max(started, unconfirmedAt);
            waiting = lastTrustedFrame < started;
        }

        AppleFallback check(long now, IntentState state, long flush) {
            if (!waiting) return AppleFallback.NONE;
            long elapsed = now - started;
            if (elapsed >= 2 * FULL_RESPONSE_TIMEOUT_NS) {
                return responseWindow(now, elapsed, state, flush) ? AppleFallback.NONE : AppleFallback.EXPIRED;
            }
            if (elapsed >= FULL_RESPONSE_TIMEOUT_NS && !offeredFull && !claimedFull) {
                offeredFull = true;
                return AppleFallback.REQUEST_FULL;
            }
            return AppleFallback.NONE;
        }

        /** Only the full request claimed during this episode can defer its terminal deadline.
         * No grace for queued, stale, future or terminal requests; original episode anchors cap. */
        private boolean responseWindow(long now, long elapsed, IntentState state, long flush) {
            return claimedFull && state == IntentState.WAITING_RESPONSE
                    && flush >= started && flush > 0 && flush <= now
                    && now - flush < FULL_RESPONSE_TIMEOUT_NS
                    && elapsed < 3 * FULL_RESPONSE_TIMEOUT_NS;
        }

        boolean observeTrustedPixels(long now) {
            lastTrustedFrame = Math.max(lastTrustedFrame, now);
            if (!waiting || lastTrustedFrame < started) return false;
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
                reserved = withoutIntents(reserved, intent -> intent.reason() == reason, replaced);
                full = withoutIntents(full, intent -> intent.reason() == reason, replaced);
            }
            if (previous != null) replaced.add(previous);
            pending.put(reason, Intent.admitted(reason, generation, owner, clock));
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

    void cancel(OperationIdentity owner) {
        if (owner == null) return;
        List<Intent> removed = new ArrayList<>();
        synchronized (this) {
            // A cancelled task can arrive for the first time after this call. Earlier callbacks
            // may still complete for already-admitted owners unless that exact owner was cancelled.
            cancelledThrough = Math.max(cancelledThrough, owner.operationToken());
            pending.values().removeIf(intent -> removeOwner(intent, owner, removed));
            reserved = withoutIntents(reserved, intent -> owner.equals(intent.owner()), removed);
            full = withoutIntents(full, intent -> owner.equals(intent.owner()), removed);
            arm();
        }
        publish(removed, Phase.CANCELLED, 0, false);
    }

    private static boolean removeOwner(Intent intent, OperationIdentity owner, List<Intent> removed) {
        if (!owner.equals(intent.owner())) return false;
        removed.add(intent);
        return true;
    }

    private static Request withoutIntents(Request request, Predicate<Intent> remove, List<Intent> retired) {
        if (request == null) return null;
        List<Intent> remaining = new ArrayList<>();
        for (Intent intent : request.intents()) {
            if (remove.test(intent)) retired.add(intent);
            else remaining.add(intent);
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
        if (fullState != IntentState.WAITING_RESPONSE || elapsed < FULL_RESPONSE_TIMEOUT_NS
                || (activeLargeMessage && elapsed < MAX_FULL_WAIT_NS)) return null;
        fullState = IntentState.TIMED_OUT;
        waitFull = false;
        arm();
        return new Expiration(full, fullReceiptAt);
    }

    synchronized IntentSnapshot intentSnapshot() {
        return new IntentSnapshot(fullState, full == null ? null : full.reason(),
                full == null ? 0 : full.generation(), fullQueuedAt, fullFlushedAt, waitFull);
    }

    /** One watchdog observation; capture under the existing monitor, log outside it. */
    synchronized RecoveryRequestObservation recoveryObservation(long now) {
        var selected = RecoveryRequestObservation.select(pending.values(), reserved, full, fullState);
        if (selected == null) return null;
        return selected.observe(now, readingMessage, reserved, waitsForFullResponse(), appleFallback.blocksFull(),
                delay(selected.intent().reason(), selected.intent(), now), fullQueuedAt, fullFlushedAt);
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
            if (!ownsReservation(queued)) return null;
            Request candidate = reserved;
            reserved = null;
            List<Intent> eligible = new ArrayList<>();
            for (Intent intent : candidate.intents()) {
                if (isStale(intent, frameGeneration)) stale.add(intent);
                else eligible.add(intent);
            }
            result = claim(candidate, eligible, stale);
            arm();
        }
        publish(stale, Phase.CANCELLED, 0, false);
        return result;
    }

    private static boolean isStale(Intent intent, long frameGeneration) {
        return (intent.owner() != null || intent.reason() == RefreshReason.APPLE_REARM)
                && intent.generation() != frameGeneration;
    }

    private Request claim(Request candidate, List<Intent> intents, List<Intent> retired) {
        long now = clock.getAsLong();
        if (intents.isEmpty()) return null;
        RefreshReason reason = intents.get(0).reason();
        if (pausedAtBoundary(intents.get(0), now)) {
            for (Intent intent : intents) {
                if (pending.putIfAbsent(intent.reason(), intent) != null) retired.add(intent);
            }
            return null;
        }
        Request request = new Request(candidate.batch(), reason, Collections.unmodifiableList(intents),
                candidate.generation(), candidate.reservedAtNs());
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

    private boolean pausedAtBoundary(Intent selected, long now) {
        // The selected intent has already left pending. Re-check its actual
        // owner after cancellation/supersession rather than looking at the map.
        return readingMessage || delay(selected.reason(), selected, now) > 0;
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
        RefreshReason reason = pending.keySet().stream()
                .filter(candidate -> delay(candidate, pending.get(candidate), now) == 0)
                .findFirst().orElse(RefreshReason.INCREMENTAL);
        if (delay(reason, pending.get(reason), now) != 0) return null;
        List<Intent> intents = new ArrayList<>();
        if (isFull(reason)) {
            for (Intent intent : pending.values()) if (isFull(intent.reason())) intents.add(intent);
            pending.values().removeAll(intents);
            // A display selection intentionally suppresses the default
            // subscription write. Do not consume a pending rearm as though
            // that selected full request had transmitted it.
            if (reason != RefreshReason.DISPLAY_SELECTION) pending.remove(RefreshReason.APPLE_REARM);
        } else {
            Intent intent = pending.remove(reason);
            intents.add(intent == null ? new Intent(reason, latestGeneration, null) : intent);
        }
        // Send the selected priority first. Other reasons retain their owners for result delivery.
        intents.sort((left, right) -> Boolean.compare(right.reason() == reason, left.reason() == reason));
        return new Request(++nextBatch, reason, Collections.unmodifiableList(intents), latestGeneration, now);
    }

    /** Reads coordinator state only while the caller holds this monitor. */
    private long delay(RefreshReason reason, Intent intent, long now) {
        return switch (reason) {
            case INCREMENTAL -> push || ordinary || waitFull ? Long.MAX_VALUE
                    : RequestPacing.remaining(sentOrdinary, lastOrdinary, 1_000_000_000L / fps, now);
            case APPLE_REARM -> push ? 0 : Long.MAX_VALUE;
            default -> fullRequestDelay(reason, intent, now);
        };
    }

    private long fullRequestDelay(RefreshReason reason, Intent intent, long now) {
        return switch (reason) {
            case USER_REFRESH -> RequestPacing.fullDelay(waitsForFullResponse(),
                    sentUser, lastUser, MANUAL_INTERVAL_NS, now);
            case HEALTH_PROBE -> RequestPacing.fullDelay(waitsForFullResponse(),
                    sentProbe, lastProbe, intent.probeInterval(), now);
            case INITIAL_SYNC, DESKTOP_RESIZE -> appleFallback.blocksFull() ? Long.MAX_VALUE : 0;
            default -> RequestPacing.fullDelay(waitsForFullResponse(), false, 0, 0, now);
        };
    }

    private boolean waitsForFullResponse() {
        return appleFallback.blocksFull() || waitFull || (fullFencesRecovery
                && (fullState == IntentState.WAITING_RESPONSE || fullState == IntentState.SENT));
    }

    /** Stateless arithmetic: never reads the coordinator or acquires another monitor. */
    private static final class RequestPacing {
        private RequestPacing() { }

        static long fullDelay(boolean blocked, boolean sent, long last, long interval, long now) {
            return blocked ? Long.MAX_VALUE : remaining(sent, last, interval, now);
        }

        static long remaining(boolean sent, long last, long interval, long now) {
            return sent ? Math.max(0, interval - (now - last)) : 0;
        }
    }

    private void arm() {
        long version = ++wakeVersion;
        if (wake != null) wake.cancel(false);
        wake = null;
        if (!enabled || stopped || readingMessage || reserved != null) return;
        long now = clock.getAsLong();
        long delay = delay(RefreshReason.INCREMENTAL, null, now);
        for (Intent intent : pending.values()) {
            delay = Math.min(delay, delay(intent.reason(), intent, now));
        }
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
            if (ownsReservation(queued)) {
                rejected = reserved.intents();
                reserved = null;
                long retry = ++wakeVersion;
                wake = timer.schedule(() -> post(retry), 10, TimeUnit.MILLISECONDS);
            }
        }
        publish(rejected, Phase.REJECTED, 0, false);
    }

    private boolean ownsReservation(Request request) {
        return reserved != null && reserved.batch() == request.batch();
    }

    private void publish(List<Intent> intents, Phase phase, long time, boolean apple) {
        for (Intent intent : intents) publish(intent, phase, time, apple);
    }

    private void publish(Intent intent, Phase phase, long time, boolean apple) {
        if (intent != null && intent.owner() != null) events.accept(intent.event(phase, time, apple));
    }
}
