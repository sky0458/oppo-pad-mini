package io.github.externalvnc.repo.manager.rfb;

import io.github.externalvnc.common.BoundedMessageProgress;
import io.github.externalvnc.common.RectangleProgress;
import io.github.externalvnc.common.OperationIdentity;
import io.github.externalvnc.common.OperationIdentity.OperationType;
import io.github.externalvnc.common.RecoveryRefreshEvent;
import io.github.externalvnc.common.TrafficControlMode.ApplePushStatus;
import io.github.externalvnc.common.TrafficControlMode.PushMode;
import io.github.externalvnc.common.TrafficControlMode.VerificationPhase;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.Test;
import static io.github.externalvnc.common.RefreshReason.*;
import static org.junit.Assert.*;

public class FramebufferRequestCoordinatorTest {
    @Test public void displaySelectionDoesNotConsumePendingRearm() throws Exception {
        try (var f = new Fixture()) {
            var q = f.requests;
            q.start(true);
            f.send(INITIAL_SYNC);
            f.update();
            q.beginMessage(false, f.clock.get());
            q.offer(DISPLAY_SELECTION, 1);
            q.offer(APPLE_REARM, 1);
            q.endMessage(false, false);
            f.send(DISPLAY_SELECTION);
            f.update();
            f.send(APPLE_REARM);
            assertNull(q.take());
        }
    }

    @Test public void rearmFromRetiredGeometryCannotReachWriter() throws Exception {
        try (var f = new Fixture()) {
            var q = f.requests;
            q.start(true);
            f.send(INITIAL_SYNC);
            f.update();
            q.beginMessage(false, f.clock.get());
            q.offer(APPLE_REARM, 1);
            q.offer(DESKTOP_RESIZE, 2);
            q.endMessage(false, false);
            f.send(DESKTOP_RESIZE);
            f.update();
            assertNull(q.take());
        }
    }

    @Test public void rateChangeReplacesPendingWakeAndDoesNotBurst() throws Exception {
        try (var schedule = new Fixture()) {
            var requests = schedule.requests;
            requests.start(false);
            schedule.send(INITIAL_SYNC);
            schedule.update();
            schedule.send(INCREMENTAL);
            schedule.update();
            requests.setFps(5);
            schedule.clock.addAndGet(199_000_000);
            assertNull(requests.take());
            requests.setFps(60);
            schedule.send(INCREMENTAL);
            schedule.update();
            assertNull(requests.take());
            for (int fps : new int[]{10, 15, 20, 30, 90}) requests.setFps(fps);
            assertTrue(schedule.timer.getQueue().size() <= 1);
            schedule.clock.addAndGet(12_000_000);
            schedule.send(INCREMENTAL);
            assertNull(requests.take());
        }
    }

    @Test public void overlapHandlesSeparateResponsesAndDefersRequestsDuringPartialMessages() throws Exception {
        try (var schedule = new Fixture()) {
            var requests = schedule.requests;
            requests.start(false);
            schedule.send(INITIAL_SYNC);
            schedule.update();
            schedule.send(INCREMENTAL);
            assertTrue(requests.offer(USER_REFRESH, 1));
            assertTrue(requests.offer(HEALTH_PROBE, 1));
            var full = schedule.send(USER_REFRESH);
            assertTrue(full.healthProbe());
            assertTrue(full.manual());
            assertTrue(requests.offer(USER_REFRESH, 1));
            assertNull(requests.take());
            schedule.clock.addAndGet(40_000_000);
            assertEquals(-1, requests.beginMessage(true, schedule.clock.get()));
            assertTrue(requests.offer(DESKTOP_RESIZE, 2));
            assertNull(requests.take());
            requests.endMessage(true);
            schedule.send(DESKTOP_RESIZE);
            assertTrue(requests.offer(DESKTOP_RESIZE, 2));
            schedule.update(); // A distinct trailing update still advances the reader.
            schedule.send(INCREMENTAL);
            assertNull(requests.take());
        }
    }

    @Test public void ut25WaitFullTimesOutFromActualFlushWithoutInfiniteResend() throws Exception {
        try (var schedule = new Fixture()) {
            var requests = schedule.requests;
            requests.start(true); // Apple Push mode
            schedule.send(INITIAL_SYNC);
            schedule.update();

            // Enqueue L3 recovery request at t=1s; do NOT flush yet (Writer blocked).
            schedule.clock.set(1_000_000_000L);
            assertTrue(requests.offer(RENDER_RECOVERY, 1));
            var taken = requests.take();
            assertNotNull(taken);
            assertEquals(RENDER_RECOVERY, taken.reason());
            assertEquals(FramebufferRequestCoordinator.IntentState.SENT, requests.intentSnapshot().state());
            assertTrue(requests.intentSnapshot().waitingFull());

            // 15s pass before Writer actually flushes -> must NOT time out until flushedAt + 10s.
            schedule.clock.addAndGet(15_000_000_000L);
            assertNull(requests.expire(schedule.clock.get(), false));

            // Writer flushes at t=16s -> transitions to WAITING_RESPONSE.
            long flushedAt = schedule.clock.get();
            requests.sent(taken, flushedAt);
            assertEquals(FramebufferRequestCoordinator.IntentState.WAITING_RESPONSE, requests.intentSnapshot().state());
            assertEquals(flushedAt, requests.intentSnapshot().flushedAtNs());

            // Active large message receiving bytes extends timeout window.
            schedule.clock.addAndGet(10_000_000_000L);
            assertNull(requests.expire(schedule.clock.get(), true));

            // When not reading an active large message and 10s elapsed from flushedAt -> TIMED_OUT & releases waitFull.
            assertNotNull(requests.expire(schedule.clock.get(), false));
            assertEquals(FramebufferRequestCoordinator.IntentState.TIMED_OUT, requests.intentSnapshot().state());
            assertFalse(requests.intentSnapshot().waitingFull());
            // Must NOT auto-re-enqueue infinite full refreshes on its own.
            assertNull(requests.take());

            // Subsequent escalated recovery or manual refresh is no longer permanently blocked by stale waitFull.
            assertTrue(requests.offer(USER_REFRESH, 1));
            schedule.send(USER_REFRESH);
        }
    }

    @Test public void ut26DuplicateRefreshRequestsCoalesceAndThrottleWithoutBursting() throws Exception {
        try (var schedule = new Fixture()) {
            var requests = schedule.requests;
            requests.start(true);
            schedule.send(INITIAL_SYNC);
            schedule.update();

            // Multiple duplicate refresh intents coalesce into a single wire request.
            assertTrue(requests.offer(USER_REFRESH, 1));
            assertTrue(requests.offer(USER_REFRESH, 1));
            assertTrue(requests.offer(RENDER_RECOVERY, 1));
            assertTrue(requests.offer(HEALTH_PROBE, 1));
            var sent = schedule.send(RENDER_RECOVERY);
            assertTrue(sent.manual());
            assertTrue(sent.healthProbe());

            // While waiting for response, further duplicate refreshes are held back without bursting.
            assertTrue(requests.offer(USER_REFRESH, 1));
            assertNull(requests.take());
        }
    }

    @Test public void ut27NonPixelMessagesNeverConfirmRecoveryOrClearAppleWaitFull() throws Exception {
        try (var schedule = new Fixture()) {
            var requests = schedule.requests;
            requests.start(true); // Apple Push mode
            schedule.send(INITIAL_SYNC);
            schedule.update();

            schedule.clock.set(2_000_000_000L);
            assertTrue(requests.offer(RENDER_RECOVERY, 1));
            schedule.send(RENDER_RECOVERY);
            assertEquals(FramebufferRequestCoordinator.IntentState.WAITING_RESPONSE, requests.intentSnapshot().state());

            // Non-FramebufferUpdate message (e.g., ServerAck / Apple StateChange / Bell) must NOT clear waitFull or confirm.
            requests.beginMessage(false, schedule.clock.get());
            requests.endMessage(false, false);
            assertTrue(requests.intentSnapshot().waitingFull());
            assertEquals(FramebufferRequestCoordinator.IntentState.WAITING_RESPONSE, requests.intentSnapshot().state());

            // Non-pixel FramebufferUpdate (e.g., Cursor / MVS QuantizationUpdate / MVS All-Skip) must NOT confirm recovery.
            requests.beginMessage(true, schedule.clock.get());
            requests.endMessage(true, false);
            assertTrue(requests.intentSnapshot().waitingFull());
            assertEquals(FramebufferRequestCoordinator.IntentState.WAITING_RESPONSE, requests.intentSnapshot().state());

            // Genuine pixel-updating FramebufferUpdate confirms RESPONSE_OBSERVED and clears waitFull.
            requests.beginMessage(true, schedule.clock.get());
            requests.endMessage(true, true);
            assertFalse(requests.intentSnapshot().waitingFull());
            assertEquals(FramebufferRequestCoordinator.IntentState.RESPONSE_OBSERVED, requests.intentSnapshot().state());
        }
    }

    @Test public void rt41AndRt43_newerTokenAndCancellationFenceAnAlreadyQueuedWriter() throws Exception {
        try (OwnedRequests fixture = new OwnedRequests()) {
            var older = fixture.owner(1);
            var latest = fixture.owner(2);
            assertTrue(fixture.requests.offer(RENDER_RECOVERY, 1, older));
            var staleWriter = fixture.queued();
            assertTrue(fixture.requests.offer(RENDER_RECOVERY, 1, latest));
            assertEquals(older, fixture.event(RecoveryRefreshEvent.Phase.SUPERSEDED).identity());
            assertNull("The old Writer cannot transmit the newer request", fixture.requests.begin(staleWriter, 1));

            var currentWriter = fixture.queued();
            fixture.requests.cancel(latest);
            assertEquals(latest, fixture.event(RecoveryRefreshEvent.Phase.CANCELLED).identity());
            assertNull("Cancelled owner cannot reach a protocol write", fixture.requests.begin(currentWriter, 1));
            assertFalse(fixture.requests.offer(RENDER_RECOVERY, 1, older));
            assertFalse(fixture.requests.offer(RENDER_RECOVERY, 1, latest));
            assertNull(fixture.requests.take());
        }
    }

    @Test public void rt44_refreshMergeTransfersOnlySurvivingIntentToWireAndReceipt() throws Exception {
        try (OwnedRequests fixture = new OwnedRequests()) {
            var automatic = fixture.owner(1);
            var manual = fixture.owner(2);
            fixture.requests.beginMessage(false, fixture.time.get());
            assertTrue(fixture.requests.offer(RENDER_RECOVERY, 1, automatic));
            assertTrue(fixture.requests.offer(USER_REFRESH, 1, manual));
            fixture.requests.endMessage(false, false);
            var batch = fixture.queued();
            assertEquals(2, batch.intents().size());

            fixture.requests.cancel(automatic);
            assertEquals(automatic, fixture.event(RecoveryRefreshEvent.Phase.CANCELLED).identity());
            var actual = fixture.requests.begin(batch, 1);
            assertEquals(USER_REFRESH, actual.reason());
            assertEquals(manual, actual.intents().get(0).owner());
            assertEquals(List.of(manual), fixture.requests.sent(actual, fixture.time.get()).stream()
                    .map(FramebufferRequestCoordinator.Intent::owner).toList());

            fixture.time.addAndGet(FramebufferRequestCoordinator.FULL_RESPONSE_TIMEOUT_NS);
            assertNull(fixture.requests.expire(fixture.time.get(), true));
            var expired = fixture.requests.expire(fixture.time.get(), false);
            assertEquals(manual, expired.request().intents().get(0).owner());
            assertFalse(fixture.requests.intentSnapshot().waitingFull());
        }
    }

    @Test public void repeatedOwnedRequestsRemainBoundedAcrossCancellationAndLateWriters() throws Exception {
        try (OwnedRequests fixture = new OwnedRequests()) {
            for (int token = 1; token <= 100; token++) {
                var identity = fixture.owner(token);
                assertTrue(fixture.requests.offer(RENDER_RECOVERY, 1, identity));
                var queued = fixture.queued();
                fixture.requests.cancel(identity);
                assertNull(fixture.requests.begin(queued, 1));
                assertEquals(identity, fixture.event(RecoveryRefreshEvent.Phase.CANCELLED).identity());
                assertFalse(fixture.requests.offer(RENDER_RECOVERY, 1, identity));
            }
            assertTrue(fixture.timer.getQueue().isEmpty());
            assertTrue(fixture.writer.isEmpty());
        }
    }

    @Test public void resizedFramebufferRejectsOldOwnedRequestAtWriterClaim() throws Exception {
        try (OwnedRequests fixture = new OwnedRequests()) {
            var old = fixture.owner(1);
            assertTrue(fixture.requests.offer(RENDER_RECOVERY, 1, old));
            var queued = fixture.queued();
            assertNull(fixture.requests.begin(queued, 2));
            assertEquals(old, fixture.event(RecoveryRefreshEvent.Phase.CANCELLED).identity());
            assertEquals(FramebufferRequestCoordinator.IntentState.RESPONSE_OBSERVED,
                    fixture.requests.intentSnapshot().state());
            assertNull(fixture.requests.take());
        }
    }

    @Test public void responseBeforeWriterReceiptNeverReopensCompletedFullFence() throws Exception {
        try (var f = new OwnedRequests()) {
            var owner = f.owner(1);
            assertTrue(f.requests.offer(RENDER_RECOVERY, 1, owner));
            var claimed = f.requests.begin(f.queued(), 1);
            assertEquals(FramebufferRequestCoordinator.IntentState.SENT, f.requests.intentSnapshot().state());
            // Reader may finish immediately after actual socket flush but before writer
            // publishes its receipt. The receipt must not resurrect WAITING_RESPONSE.
            f.requests.beginMessage(true, f.time.get());
            f.time.incrementAndGet();
            f.requests.endMessage(true, true);
            f.time.incrementAndGet();
            assertEquals(1, f.requests.sent(claimed, f.time.get()).size());
            assertEquals(FramebufferRequestCoordinator.IntentState.RESPONSE_OBSERVED, f.requests.intentSnapshot().state());
            assertFalse(f.requests.intentSnapshot().waitingFull());
            assertNull(f.requests.expire(f.time.get() + 60_000_000_000L, false));
            assertTrue(f.requests.offer(RENDER_RECOVERY, 1, f.owner(2)));
            var next = f.requests.begin(f.queued(), 1);
            assertNotNull(next);
            assertTrue(next.batch() > claimed.batch());
            // A delayed receipt of an old batch cannot replace the new batch's receipt.
            assertTrue(f.requests.sent(claimed, f.time.get()).isEmpty());
            assertEquals(0L, f.requests.intentSnapshot().flushedAtNs());
            assertEquals(FramebufferRequestCoordinator.IntentState.SENT, f.requests.intentSnapshot().state());
        }
    }

    @Test public void cancelledOwnerAfterClaimCannotReceiveLateFlushOrLendGrace() throws Exception {
        try (var f = new OwnedRequests()) {
            var owner = f.owner(1);
            assertTrue(f.requests.offer(RENDER_RECOVERY, 1, owner));
            var claimed = f.requests.begin(f.queued(), 1);
            f.requests.cancel(owner);
            assertEquals(owner, f.event(RecoveryRefreshEvent.Phase.CANCELLED).identity());
            f.time.incrementAndGet();
            assertTrue(f.requests.sent(claimed, f.time.get()).isEmpty());
            assertNull(f.requests.recoveryObservation(f.time.get()));
            // The already-written full request still has its transport fence;
            // cancellation retires the owner, not the bytes already on the wire.
            assertEquals(FramebufferRequestCoordinator.IntentState.WAITING_RESPONSE, f.requests.intentSnapshot().state());
            assertTrue(f.requests.intentSnapshot().waitingFull());
            f.requests.endMessage(true, true);
            assertFalse(f.requests.intentSnapshot().waitingFull());
            assertNull(f.requests.expire(f.time.get() + 60_000_000_000L, false));
        }
    }

    @Test public void recoveryObservationSeparatesReaderBoundaryReservationClaimAndResponse() throws Exception {
        try (var f = new OwnedRequests()) {
            var owner = f.owner(1);
            long offered = f.time.get();
            f.requests.beginMessage(false, offered);
            assertTrue(f.requests.offer(RENDER_RECOVERY, 1, owner));
            var pending = f.requests.recoveryObservation(offered);
            assertEquals(owner, pending.intent().owner());
            assertEquals("PENDING", pending.stage());
            assertTrue(pending.readerBoundary());
            assertEquals(offered, pending.intent().offeredAtNs());
            assertEquals(0L, pending.reservedAtNs());
            f.time.addAndGet(2_000_000_000L);
            f.requests.endMessage(false, false);
            var queued = f.queued();
            var reserved = f.requests.recoveryObservation(f.time.get());
            assertEquals("RESERVED", reserved.stage());
            assertEquals(f.time.get(), reserved.reservedAtNs());
            f.time.addAndGet(1_000_000_000L);
            var actual = f.requests.begin(queued, 1);
            var sending = f.requests.recoveryObservation(f.time.get());
            assertEquals("SENT", sending.stage());
            assertEquals(f.time.get(), sending.claimAtNs());
            assertEquals(reserved.reservedAtNs(), sending.reservedAtNs());
            assertEquals(0L, sending.flushedAtNs());
            f.time.addAndGet(1_000_000_000L);
            f.requests.sent(actual, f.time.get());
            var waiting = f.requests.recoveryObservation(f.time.get());
            assertEquals("WAITING_RESPONSE", waiting.stage());
            assertEquals(f.time.get(), waiting.flushedAtNs());
            f.requests.cancel(owner);
            assertNull(f.requests.recoveryObservation(f.time.get()));
        }
    }

    @Test public void onlyCurrentFlushedRecoveryOwnerCanDeferPassiveWatchdog() throws Exception {
        var listener = (io.github.externalvnc.common.DesktopEvents) java.lang.reflect.Proxy.newProxyInstance(
                io.github.externalvnc.common.DesktopEvents.class.getClassLoader(),
                new Class<?>[]{io.github.externalvnc.common.DesktopEvents.class}, (proxy, method, args) -> null);
        try (var f = new OwnedRequests()) {
            var owner = f.owner(1);
            f.requests.beginMessage(false, f.time.get());
            assertTrue(f.requests.offer(RENDER_RECOVERY, 1, owner));
            assertEquals(0L, RecoveryRequestObservation.logAndOwnedFlush(listener,
                    f.requests.recoveryObservation(f.time.get()), 1));
            f.requests.endMessage(false, false);
            var claimed = f.requests.begin(f.queued(), 1);
            assertEquals(0L, RecoveryRequestObservation.logAndOwnedFlush(listener,
                    f.requests.recoveryObservation(f.time.get()), 1));
            f.requests.sent(claimed, f.time.get());
            var waiting = f.requests.recoveryObservation(f.time.get());
            assertEquals(f.time.get(), RecoveryRequestObservation.logAndOwnedFlush(listener, waiting, 1));
            assertEquals(0L, RecoveryRequestObservation.logAndOwnedFlush(listener, waiting, 2));
            f.requests.cancel(owner);
            assertEquals(0L, RecoveryRequestObservation.logAndOwnedFlush(listener,
                    f.requests.recoveryObservation(f.time.get()), 1));
        }
    }

    @Test public void recoveryObservationShowsFullFenceAndNeverResurrectsCancelledOwner() throws Exception {
        try (var f = new OwnedRequests()) {
            var first = f.owner(1);
            var second = f.owner(2);
            assertTrue(f.requests.offer(RENDER_RECOVERY, 1, first));
            var claimed = f.requests.begin(f.queued(), 1);
            f.requests.sent(claimed, f.time.get());
            assertTrue(f.requests.offer(USER_REFRESH, 1, second));
            var pending = f.requests.recoveryObservation(f.time.get());
            assertEquals(second, pending.intent().owner());
            assertEquals("PENDING", pending.stage());
            assertTrue(pending.fullFence());
            assertEquals(Long.MAX_VALUE, pending.eligibilityDelayNs());
            f.requests.cancel(second);
            assertEquals(first, f.requests.recoveryObservation(f.time.get()).intent().owner());
            f.requests.cancel(first);
            assertNull(f.requests.recoveryObservation(f.time.get()));
        }
    }

    private static final class OwnedRequests implements AutoCloseable {
        final AtomicLong time = new AtomicLong(TimeUnit.SECONDS.toNanos(1));
        final BlockingQueue<FramebufferRequestCoordinator.Request> writer = new LinkedBlockingQueue<>();
        final BlockingQueue<RecoveryRefreshEvent> events = new LinkedBlockingQueue<>();
        final ScheduledThreadPoolExecutor timer = new ScheduledThreadPoolExecutor(1);
        final FramebufferRequestCoordinator requests =
                new FramebufferRequestCoordinator(timer, writer::offer, time::get, events::add);

        OwnedRequests() throws InterruptedException {
            timer.setRemoveOnCancelPolicy(true);
            requests.start(true);
            var seed = requests.begin(queued(), 1);
            requests.sent(seed, time.get());
            requests.endMessage(true, true);
        }

        OperationIdentity owner(long token) {
            return OperationIdentity.of(7, 3, 1, 0, 0, token, OperationType.FRAME_RECOVERY_L3);
        }

        FramebufferRequestCoordinator.Request queued() throws InterruptedException {
            var request = writer.poll(3, TimeUnit.SECONDS);
            assertNotNull(request);
            return request;
        }

        RecoveryRefreshEvent event(RecoveryRefreshEvent.Phase phase) throws InterruptedException {
            var event = events.poll(3, TimeUnit.SECONDS);
            assertNotNull(event);
            assertEquals(phase, event.phase());
            return event;
        }

        @Override public void close() {
            requests.stop();
            timer.shutdownNow();
        }
    }

    private static final class Fixture implements AutoCloseable {
        final AtomicLong clock = new AtomicLong(1);
        final ScheduledThreadPoolExecutor timer = new ScheduledThreadPoolExecutor(1);
        final FramebufferRequestCoordinator requests = new FramebufferRequestCoordinator(timer, () -> true, clock::get);

        Fixture() throws InterruptedException {
            timer.setRemoveOnCancelPolicy(true);
            // Hold timer execution so the test advances only the coordinator's injected clock.
            CountDownLatch running = new CountDownLatch(1);
            timer.execute(() -> {
                running.countDown();
                try { new CountDownLatch(1).await(); }
                catch (InterruptedException stopped) { Thread.currentThread().interrupt(); }
            });
            assertTrue(running.await(2, java.util.concurrent.TimeUnit.SECONDS));
        }

        FramebufferRequestCoordinator.Request send(io.github.externalvnc.common.RefreshReason reason) {
            var request = requests.take();
            assertNotNull(request);
            assertEquals(reason, request.reason());
            requests.sent(request, clock.get());
            return request;
        }

        void update() {
            requests.beginMessage(true, clock.get());
            requests.endMessage(true);
        }

        @Override public void close() {
            requests.stop();
            timer.shutdownNow();
        }
    }
    @Test public void unknownAppleStateUsesPacedIncrementalsAndOnlyOneFullRefreshBeforeDeadline() throws Exception {
        try (var schedule = new Fixture()) {
            var requests = schedule.requests;
            long start = schedule.clock.get();
            long response = FramebufferRequestCoordinator.FULL_RESPONSE_TIMEOUT_NS;
            requests.start(true);
            schedule.send(INITIAL_SYNC);
            schedule.update();
            assertTrue(requests.offer(APPLE_REARM, 1));
            requests.updateApplePush(pushStatus(2, VerificationPhase.ROLLBACK_UNCONFIRMED, PushMode.DEFAULT_PUSH),
                    start);
            requests.updateApplePush(pushStatus(1, VerificationPhase.WAITING_VERIFY, PushMode.THROTTLED_PUSH),
                    start);
            schedule.send(INCREMENTAL);
            assertNull(requests.take());
            assertEquals(FramebufferRequestCoordinator.AppleFallback.NONE, requests.checkAppleFallback(start - 1));
            assertEquals(FramebufferRequestCoordinator.AppleFallback.REQUEST_FULL,
                    requests.checkAppleFallback(start + response));
            assertEquals(FramebufferRequestCoordinator.AppleFallback.NONE,
                    requests.checkAppleFallback(start + response + 1));
            schedule.clock.set(start + response);
            assertTrue(requests.offer(SUBSCRIPTION_REBIND, 1));
            schedule.send(SUBSCRIPTION_REBIND);
            assertTrue(requests.offer(USER_REFRESH, 1));
            assertTrue(requests.offer(DESKTOP_RESIZE, 2));
            assertNull(requests.take());
            requests.onTrustedAppleFallbackFrame(start - 1);
            assertEquals(FramebufferRequestCoordinator.AppleFallback.EXPIRED,
                    requests.checkAppleFallback(start + 2 * response));
            requests.onTrustedAppleFallbackFrame(start + 2 * response);
            schedule.update();
            assertEquals(FramebufferRequestCoordinator.AppleFallback.NONE,
                    requests.checkAppleFallback(start + 3 * response));
            assertNotNull(requests.take());
        }
    }

    @Test public void appleFallbackLateFlushHasOnlyRemainingResponseWindow() throws Exception {
        try (var f = new Fixture()) {
            var q = f.requests;
            long start = f.clock.get();
            long timeout = FramebufferRequestCoordinator.FULL_RESPONSE_TIMEOUT_NS;
            q.start(true);
            f.send(INITIAL_SYNC);
            f.update();
            q.updateApplePush(pushStatus(2, VerificationPhase.ROLLBACK_UNCONFIRMED, PushMode.DEFAULT_PUSH), start);
            assertEquals(FramebufferRequestCoordinator.AppleFallback.REQUEST_FULL, q.checkAppleFallback(start + timeout));
            f.clock.set(start + 2 * timeout - 1);
            assertTrue(q.offer(SUBSCRIPTION_REBIND, 1));
            var claimed = q.take();
            assertNotNull(claimed);
            // A claimed request alone is not proof of successful wire transmission.
            assertEquals(FramebufferRequestCoordinator.AppleFallback.EXPIRED, q.checkAppleFallback(start + 2 * timeout));
            long flush = f.clock.get();
            q.sent(claimed, flush);
            assertEquals(FramebufferRequestCoordinator.AppleFallback.NONE, q.checkAppleFallback(start + 2 * timeout));
            assertEquals(FramebufferRequestCoordinator.AppleFallback.NONE, q.checkAppleFallback(flush + timeout - 1));
            assertEquals(FramebufferRequestCoordinator.AppleFallback.EXPIRED, q.checkAppleFallback(flush + timeout));
            assertEquals(FramebufferRequestCoordinator.AppleFallback.EXPIRED, q.checkAppleFallback(start + 3 * timeout));
            q.onTrustedAppleFallbackFrame(flush + timeout);
            assertEquals(FramebufferRequestCoordinator.AppleFallback.NONE, q.checkAppleFallback(start + 3 * timeout));
        }
    }

    @Test public void appleFallbackEpisodeDoesNotReusePreviousFullOrReopenConfirmedEpisode() throws Exception {
        try (var f = new Fixture()) {
            var q = f.requests;
            long start = f.clock.get();
            long timeout = FramebufferRequestCoordinator.FULL_RESPONSE_TIMEOUT_NS;
            q.start(true);
            f.send(INITIAL_SYNC);
            f.update();
            q.updateApplePush(pushStatus(2, VerificationPhase.ROLLBACK_UNCONFIRMED, PushMode.DEFAULT_PUSH), start);
            f.clock.set(start + timeout);
            assertEquals(FramebufferRequestCoordinator.AppleFallback.REQUEST_FULL, q.checkAppleFallback(f.clock.get()));
            q.offer(SUBSCRIPTION_REBIND, 1);
            f.send(SUBSCRIPTION_REBIND);
            f.clock.incrementAndGet();
            q.onTrustedAppleFallbackFrame(f.clock.get());
            f.update();
            q.updateApplePush(pushStatus(3, VerificationPhase.ROLLBACK_UNCONFIRMED, PushMode.DEFAULT_PUSH), start);
            assertEquals(FramebufferRequestCoordinator.AppleFallback.NONE, q.checkAppleFallback(start + 3 * timeout));
            long next = start + 4 * timeout;
            f.clock.set(next);
            q.updateApplePush(pushStatus(4, VerificationPhase.ROLLBACK_UNCONFIRMED, PushMode.DEFAULT_PUSH), next);
            // An old/stale revision and an unchanged episode timestamp must not move this deadline.
            q.updateApplePush(pushStatus(3, VerificationPhase.ROLLBACK_UNCONFIRMED, PushMode.DEFAULT_PUSH), next + timeout);
            assertEquals(FramebufferRequestCoordinator.AppleFallback.REQUEST_FULL, q.checkAppleFallback(next + timeout));
            q.updateApplePush(pushStatus(5, VerificationPhase.ROLLBACK_UNCONFIRMED, PushMode.DEFAULT_PUSH), next);
            assertEquals(FramebufferRequestCoordinator.AppleFallback.NONE, q.checkAppleFallback(next + timeout + 1));
            assertEquals(FramebufferRequestCoordinator.AppleFallback.EXPIRED, q.checkAppleFallback(next + 2 * timeout));
        }
    }

    @Test public void newGeometryCanClaimFallbackFullBeforeWatchdogAndProgressCannotExtendFullWaitForever() throws Exception {
        try (var schedule = new Fixture()) {
            var requests = schedule.requests;
            long start = schedule.clock.get();
            requests.start(true);
            schedule.send(INITIAL_SYNC);
            schedule.update();
            requests.updateApplePush(pushStatus(1, VerificationPhase.WAITING_VERIFY, PushMode.REQUEST_PACED), 0);
            requests.updateApplePush(pushStatus(2, VerificationPhase.ROLLBACK_UNCONFIRMED, PushMode.DEFAULT_PUSH),
                    start);
            requests.offer(DESKTOP_RESIZE, 2);
            schedule.send(DESKTOP_RESIZE);
            assertEquals(FramebufferRequestCoordinator.AppleFallback.NONE,
                    requests.checkAppleFallback(start + FramebufferRequestCoordinator.FULL_RESPONSE_TIMEOUT_NS));
            long ceiling = start + FramebufferRequestCoordinator.MAX_FULL_WAIT_NS;
            assertNull(requests.expire(ceiling - 1, true));
            assertNotNull(requests.expire(ceiling, true));
            requests.stop();
            requests.updateApplePush(pushStatus(3, VerificationPhase.IDLE, PushMode.DEFAULT_PUSH), start);
            assertEquals(FramebufferRequestCoordinator.AppleFallback.NONE, requests.checkAppleFallback(ceiling));
        }
    }

    private static ApplePushStatus pushStatus(long revision, VerificationPhase phase, PushMode mode) {
        return new ApplePushStatus(mode, false, 0, 0, 0, 16, 16,
                java.util.Set.of(), false, false, "", phase, null, revision);
    }
    @Test public void queuedHealthProbeCanBeClearedButOwnedRecoverySurvivesWatchdogCleanup() throws Exception {
        try (var fixture = new Fixture()) {
            var queue = fixture.requests;
            assertFalse(queue.offer(HEALTH_PROBE, 0));
            queue.start(true);
            fixture.send(INITIAL_SYNC);
            fixture.update();
            assertTrue(queue.offer(HEALTH_PROBE, 1));
            queue.clearHealthIntent();
            assertNull(queue.take());

            var owner = OperationIdentity.of(2, 1, 1, 0, 0, 1, OperationType.FRAME_RECOVERY_L3);
            assertTrue(queue.offer(HEALTH_PROBE, 1, owner));
            assertTrue(queue.offer(HEALTH_PROBE, 1, owner));
            assertTrue(queue.offer(HEALTH_PROBE, 1));
            queue.clearHealthIntent();
            var actual = fixture.send(HEALTH_PROBE);
            assertEquals(List.of(owner), actual.intents().stream()
                    .map(FramebufferRequestCoordinator.Intent::owner).toList());
            assertTrue(queue.offer(HEALTH_PROBE, 1, owner));
            assertNull(queue.take());
            queue.stop();
            queue.start(true);
            assertFalse(queue.offer(HEALTH_PROBE, 1));
            assertTrue(queue.sent(actual, fixture.clock.get()).isEmpty());
        }
    }

    @Test public void ownedRecoveryBypassesPassiveProbeCooldownAtReservationAndClaim() throws Exception {
        try (var f = new Fixture()) {
            var queue = f.requests;
            queue.start(true);
            f.send(INITIAL_SYNC);
            f.update();
            // Relative clock from real log: 02.622 -> 15.631 -> 30.639.
            long probe = TimeUnit.MILLISECONDS.toNanos(2622);
            long recovery = TimeUnit.MILLISECONDS.toNanos(15631);
            f.clock.set(probe);
            assertTrue(queue.offer(HEALTH_PROBE, 1));
            f.send(HEALTH_PROBE);
            f.update();

            f.clock.set(recovery);
            assertTrue(queue.offer(HEALTH_PROBE, 1));
            assertNull("ordinary probe must remain throttled", queue.take());
            var owner = OperationIdentity.of(2, 1, 1, 0, 0, 1, OperationType.FRAME_RECOVERY_L3);
            assertTrue(queue.offer(HEALTH_PROBE, 1, owner));
            queue.clearHealthIntent();
            var request = queue.take();
            assertNotNull("owned L3 must not wait past its safety deadline", request);
            assertEquals(HEALTH_PROBE, request.reason());
            assertEquals(owner, request.intents().get(0).owner());
            assertEquals(FramebufferRequestCoordinator.IntentState.SENT, queue.intentSnapshot().state());
            assertNull(queue.expire(recovery + TimeUnit.SECONDS.toNanos(15), false));
            long flush = recovery + TimeUnit.MILLISECONDS.toNanos(2);
            assertEquals(List.of(owner), queue.sent(request, flush).stream()
                    .map(FramebufferRequestCoordinator.Intent::owner).toList());
            assertNull(queue.expire(flush + FramebufferRequestCoordinator.FULL_RESPONSE_TIMEOUT_NS - 1, false));
            f.clock.set(flush + TimeUnit.MILLISECONDS.toNanos(441));
            f.update();
            assertEquals(FramebufferRequestCoordinator.IntentState.RESPONSE_OBSERVED, queue.intentSnapshot().state());

            // Owned send still updates the passive anti-storm timestamp.
            assertTrue(queue.offer(HEALTH_PROBE, 1));
            f.clock.set(flush + FramebufferRequestCoordinator.PROBE_INTERVAL_NS - 1);
            assertNull(queue.take());
            f.clock.incrementAndGet();
            f.send(HEALTH_PROBE);
        }
    }

    @Test public void ownedProbeRespectsFullFenceReaderBoundaryAndCancellation() throws Exception {
        try (var f = new Fixture()) {
            var queue = f.requests;
            queue.start(true);
            f.send(INITIAL_SYNC);
            f.update();
            f.clock.set(TimeUnit.SECONDS.toNanos(1));
            assertTrue(queue.offer(HEALTH_PROBE, 1));
            f.send(HEALTH_PROBE);
            var owner = OperationIdentity.of(2, 1, 1, 0, 0, 1, OperationType.FRAME_RECOVERY_L3);
            assertTrue(queue.offer(HEALTH_PROBE, 1, owner));
            assertNull("existing full response still fences owned probe", queue.take());
            queue.beginMessage(true, f.clock.get());
            assertNull("no write across reader boundary", queue.take());
            queue.endMessage(true, false);
            assertNull("state-only update does not release Apple full fence", queue.take());
            f.update();
            queue.beginMessage(false, f.clock.get());
            assertNull(queue.take());
            queue.endMessage(false, false);
            queue.cancel(owner);
            assertNull(queue.take());
            assertFalse(queue.offer(HEALTH_PROBE, 1, owner));
            var next = OperationIdentity.of(2, 1, 1, 0, 0, 2, OperationType.FRAME_RECOVERY_L3);
            assertTrue(queue.offer(HEALTH_PROBE, 1, next));
            var request = f.send(HEALTH_PROBE);
            assertEquals(next, request.intents().get(0).owner());
            assertTrue(queue.offer(HEALTH_PROBE, 1, next));
            assertNull("same owner cannot send twice", queue.take());
        }
    }

    @Test public void realWatchdogPredicateExtendsHealthyRectangleButExpiresMicroProgress() throws Exception {
        try (var f = new OwnedRequests()) {
            var owner = f.owner(1);
            assertTrue(f.requests.offer(RENDER_RECOVERY, 1, owner));
            var sent = f.requests.begin(f.queued(), 1);
            long flush = f.time.get();
            f.requests.sent(sent, flush);
            var rect = new RectangleProgress();
            rect.start(6, 3840, 2160, 8_388_608L, flush);
            long ten = flush + TimeUnit.SECONDS.toNanos(10);
            rect.payloadConsumed(65_536, ten);
            assertNull(f.requests.expire(ten,
                    BoundedMessageProgress.allowsTransportExtension(ten, flush, ten, ten, rect)));
            long stopped = ten + TimeUnit.SECONDS.toNanos(15);
            // Socket bytes can arrive without advancing the current rectangle.
            var expired = f.requests.expire(stopped,
                    BoundedMessageProgress.allowsTransportExtension(stopped, flush, stopped, stopped, rect));
            assertNotNull(expired);
            assertEquals(owner, expired.request().intents().get(0).owner());
            assertEquals(FramebufferRequestCoordinator.IntentState.TIMED_OUT, f.requests.intentSnapshot().state());
            assertNull(f.requests.expire(stopped, false));
        }
    }

    @Test public void writerSelectedBeforeReaderBoundaryDefersExactlyOneOwnedRequest() throws Exception {
        try (var fixture = new OwnedRequests()) {
            var owner = fixture.owner(1);
            assertTrue(fixture.requests.offer(RENDER_RECOVERY, 1, owner));
            var before = fixture.queued();
            fixture.requests.beginMessage(false, fixture.time.get());
            assertNull(fixture.requests.begin(before, 1));
            fixture.requests.endMessage(false, false);
            var after = fixture.queued();
            assertNotEquals(before.batch(), after.batch());
            assertNull(fixture.requests.begin(before, 1));
            assertEquals(owner, fixture.requests.begin(after, 1).intents().get(0).owner());
        }
    }
}
