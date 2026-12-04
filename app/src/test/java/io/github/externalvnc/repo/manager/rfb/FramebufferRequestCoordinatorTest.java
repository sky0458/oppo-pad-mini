package io.github.externalvnc.repo.manager.rfb;

import io.github.externalvnc.common.OperationIdentity;
import io.github.externalvnc.common.OperationIdentity.OperationType;
import io.github.externalvnc.common.RecoveryRefreshEvent;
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
            assertFalse(requests.checkTimeout(schedule.clock.get(), false));

            // Writer flushes at t=16s -> transitions to WAITING_RESPONSE.
            long flushedAt = schedule.clock.get();
            requests.sent(taken, flushedAt);
            assertEquals(FramebufferRequestCoordinator.IntentState.WAITING_RESPONSE, requests.intentSnapshot().state());
            assertEquals(flushedAt, requests.intentSnapshot().flushedAtNs());

            // Active large message receiving bytes extends timeout window.
            schedule.clock.addAndGet(10_000_000_000L);
            assertFalse(requests.checkTimeout(schedule.clock.get(), true));

            // When not reading an active large message and 10s elapsed from flushedAt -> TIMED_OUT & releases waitFull.
            assertTrue(requests.checkTimeout(schedule.clock.get(), false));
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
}
