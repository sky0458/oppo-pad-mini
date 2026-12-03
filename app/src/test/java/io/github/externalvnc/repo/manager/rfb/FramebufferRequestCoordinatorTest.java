package io.github.externalvnc.repo.manager.rfb;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ScheduledThreadPoolExecutor;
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
