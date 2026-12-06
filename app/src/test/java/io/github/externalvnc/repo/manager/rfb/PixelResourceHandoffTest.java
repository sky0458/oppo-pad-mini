package io.github.externalvnc.repo.manager.rfb;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import io.github.externalvnc.common.AuthMode;
import io.github.externalvnc.common.BusinessException;
import io.github.externalvnc.common.DesktopEvents;
import io.github.externalvnc.common.LogLevel;
import io.github.externalvnc.common.OperationIdentity.SessionIdentity;
import io.github.externalvnc.common.SessionMetrics;
import io.github.externalvnc.fixture.LoopbackDesktop;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import org.junit.Test;

public class PixelResourceHandoffTest {
    @Test public void replacementWaitsForTheOldCaptureLeaseAfterTheReaderReturns() throws Exception {
        var handoff = new PixelResourceHandoff();
        var first = new CaptureEvents(1);
        var second = new CaptureEvents(2);
        var workers = Executors.newFixedThreadPool(2);
        try (var oldPeer = new LoopbackDesktop(); var newPeer = new LoopbackDesktop();
             var old = client(oldPeer, first, handoff); var next = client(newPeer, second, handoff)) {
            newPeer.changePixels();
            var oldRun = workers.submit(old::runBlocking);
            assertTrue(first.seed.await(3, TimeUnit.SECONDS));
            var batch = old.captureFrame(first.identity, 1, true);
            assertNotNull(batch);
            int oldPixel = batch.pixels()[0];
            try {
                old.close();
                oldRun.get(3, TimeUnit.SECONDS);
                assertEquals(0, first.resources().canonicalBytes());
                assertEquals(8 * 4 * Integer.BYTES, first.resources().retiredBytes());

                var nextRun = workers.submit(next::runBlocking);
                await(() -> newPeer.authentications.get() == 1);
                assertFalse(second.seed.await(100, TimeUnit.MILLISECONDS));
                assertEquals(0, next.getFramebufferWidth());
                batch.finish(false);
                assertTrue(second.seed.await(3, TimeUnit.SECONDS));
                assertNull(next.captureFrame(first.identity, 1, true));
                var fresh = next.captureFrame(second.identity, 1, true);
                assertNotNull(fresh);
                batch.finish(false);
                assertNull(next.captureFrame(second.identity, 1, true));
                try {
                    assertTrue(oldPixel != fresh.pixels()[0]);
                    assertEquals(0, first.resources().retiredBytes());
                    assertNull(first.failure);
                    assertNull(second.failure);
                } finally {
                    fresh.finish(true);
                }
                next.close();
                nextRun.get(3, TimeUnit.SECONDS);
            } finally {
                batch.finish(false);
            }
        } finally {
            workers.shutdownNow();
            assertTrue(workers.awaitTermination(3, TimeUnit.SECONDS));
        }
    }

    @Test public void ownerMayReenterAndAnotherReaderIsBoundedWhileItRemainsLive() throws Exception {
        var handoff = new PixelResourceHandoff(TimeUnit.MILLISECONDS.toNanos(20));
        Object first = new Object(), next = new Object();
        assertEquals(PixelResourceHandoff.Result.ADMITTED, handoff.acquire(first, () -> false));
        assertEquals(PixelResourceHandoff.Result.ADMITTED, handoff.acquire(first, () -> false));
        handoff.release(next);
        assertEquals(PixelResourceHandoff.Result.TIMED_OUT, handoff.acquire(next, () -> false));
        handoff.release(first);
        assertEquals(PixelResourceHandoff.Result.ADMITTED, handoff.acquire(next, () -> false));
    }

    @Test public void admissionReportsTypedTimeoutCancellationAndInterruption() throws Exception {
        var handoff = new PixelResourceHandoff(0);
        var occupied = new Object();
        var next = new Object();
        handoff.enter(occupied, () -> false);
        var timeout = assertThrows(BusinessException.class, () -> handoff.enter(next, () -> false));
        assertEquals(BusinessException.Code.FRAMEBUFFER_MEMORY_LIMIT, timeout.code());
        assertTrue(timeout.getCause() instanceof java.util.concurrent.TimeoutException);
        assertThrows(java.io.InterruptedIOException.class, () -> handoff.enter(next, () -> true));
        handoff.release(occupied);
        handoff.cancelled();
        handoff.enter(next, () -> false);

        var waiting = new PixelResourceHandoff();
        waiting.enter(occupied, () -> false);
        Thread.currentThread().interrupt();
        try {
            var interrupted = assertThrows(java.io.InterruptedIOException.class, () -> waiting.enter(next, () -> false));
            assertTrue(interrupted.getCause() instanceof InterruptedException);
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
            waiting.release(occupied);
        }
    }

    @Test public void cancellationWakesAReaderWithoutGivingItTheBudget() throws Exception {
        var handoff = new PixelResourceHandoff();
        var entered = new CountDownLatch(1);
        var cancelled = new AtomicBoolean();
        var worker = Executors.newSingleThreadExecutor();
        try {
            assertEquals(PixelResourceHandoff.Result.ADMITTED, handoff.acquire(new Object(), () -> false));
            var next = worker.submit(() -> handoff.acquire(new Object(), () -> {
                entered.countDown();
                return cancelled.get();
            }));
            assertTrue(entered.await(1, TimeUnit.SECONDS));
            cancelled.set(true);
            handoff.cancelled();
            assertEquals(PixelResourceHandoff.Result.CANCELLED, next.get(1, TimeUnit.SECONDS));
        } finally {
            worker.shutdownNow();
        }
    }

    private static void await(BooleanSupplier check) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (!check.getAsBoolean() && System.nanoTime() < deadline) TimeUnit.MILLISECONDS.sleep(2);
        assertTrue(check.getAsBoolean());
    }

    private static RfbClient client(LoopbackDesktop desktop, CaptureEvents events, PixelResourceHandoff handoff) {
        return new RfbClient("127.0.0.1", desktop.port(), "", "", AuthMode.AUTO, events, new TcpDialer(null),
                experiment -> false, false, handoff);
    }

    private static final class CaptureEvents implements DesktopEvents {
        final SessionIdentity identity;
        final SessionMetrics metrics = new SessionMetrics(System::nanoTime);
        final CountDownLatch seed = new CountDownLatch(1);
        volatile BusinessException failure;

        CaptureEvents(long epoch) { identity = new SessionIdentity(1, epoch); }
        io.github.externalvnc.common.PixelCopyStats.Resources resources() {
            return metrics.timings().snapshot(false).pixels().resources();
        }
        @Override public SessionMetrics metrics() { return metrics; }
        @Override public SessionIdentity sessionIdentity() { return identity; }
        @Override public boolean usesFrameCapture() { return true; }
        @Override public void onConnected(String desktop, int w, int h) { }
        @Override public void onFrameAvailable(long generation, boolean priority) { seed.countDown(); }
        @Override public void onFrame(int w, int h, int[] pixels) { throw new AssertionError("Expected a capture lease"); }
        @Override public void onError(BusinessException error) { failure = error; }
        @Override public void onDisconnected() { }
        @Override public void onDiagnostic(LogLevel level, String message) { }
    }
}
