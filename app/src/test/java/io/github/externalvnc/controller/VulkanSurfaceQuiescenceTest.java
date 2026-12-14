package io.github.externalvnc.controller;

import io.github.externalvnc.common.FrameDelivery;
import io.github.externalvnc.common.PresentationContinuation;
import java.lang.reflect.Proxy;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import org.junit.Test;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.Assert.*;

public class VulkanSurfaceQuiescenceTest {
    private static final NativeSurfaceGeometry CROP = new NativeSurfaceGeometry(0, 0, 4, 5, 0, 0, 4, 5);

    private static final class Backend implements VulkanOutputOwner.Backend {
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final AtomicInteger closes = new AtomicInteger();
        final boolean blockPlan;
        final boolean sparse;
        boolean blockStage;
        Backend(boolean blockPlan) { this(blockPlan, false); }
        Backend(boolean blockPlan, boolean sparse) {
            this.blockPlan = blockPlan;
            this.sparse = sparse;
        }
        void block() { entered.countDown(); await(release); }
        @Override public long sharedArenaBytes() { return sparse ? 0 : 80; }
        @Override public VulkanAdmission.Route route() {
            return sparse ? VulkanAdmission.Route.COMPAT_SPARSE_COMPUTE : VulkanAdmission.Route.DIRECT_MAPPED;
        }
        @Override public int planSparse(long capture, int x, int y, int width, int height, long[] out) {
            out[1] = 1;
            out[2] = (long) width * height * 4;
            out[3] = 1;
            out[4] = out[2];
            return 2;
        }
        @Override public int beginSparse(long capture) { return VulkanSurfaceSession.OK; }
        @Override public int prepareDirect(long capture) {
            if (blockStage) block();
            return VulkanSurfaceSession.OK;
        }
        @Override public int advanceSparse(long capture) {
            if (blockStage) block();
            return VulkanSurfaceSession.SPARSE_STAGED;
        }
        @Override public int finishSparse(long capture) { block(); return VulkanSurfaceSession.SPARSE_FINAL; }
        @Override public int planDirect(long capture, int x, int y, int width, int height, long[] out) {
            if (blockPlan) block();
            out[1] = 1;
            out[4] = width;
            out[5] = height;
            return 2;
        }
        @Override public int present() { block(); return VulkanSurfaceSession.OK; }
        @Override public boolean acknowledgeLease(long capture) { throw new AssertionError(); }
        @Override public int retire() { return VulkanSurfaceSession.OK; }
        @Override public int tryClose() { closes.incrementAndGet(); return VulkanSurfaceSession.OK; }
    }

    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(5, SECONDS));
        } catch (InterruptedException interrupt) {
            Thread.currentThread().interrupt();
            throw new AssertionError(interrupt);
        }
    }

    private static FrameDelivery delivery() {
        return (FrameDelivery) Proxy.newProxyInstance(FrameDelivery.class.getClassLoader(),
                new Class<?>[]{FrameDelivery.class}, (proxy, method, args) -> {
                    if (method.getName().equals("claimGpuCapture")) return 1L;
                    throw new AssertionError(method);
                });
    }

    @Test public void workerPlanningDoesNotHoldSurfaceDestructionOrTouchOldSurfaceAfterSeal() throws Exception {
        var worker = Executors.newSingleThreadExecutor();
        var callback = Executors.newSingleThreadExecutor();
        var backend = new Backend(true);
        try {
            var owner = worker.submit(() -> new VulkanOutputOwner(backend, CROP, 0, worker,
                    (delay, wake) -> { }, System::nanoTime)).get(5, SECONDS);
            var target = new NativeSurfaceTarget(new Object(), CROP, owner);
            var advance = worker.submit(() -> target.continueWorker(delivery(), () -> true).advance());
            await(backend.entered);
            callback.submit(target::retire).get(3, SECONDS);
            assertEquals(VulkanOutputOwner.State.RETIRING, target.gpuState());
            assertEquals(0, backend.closes.get());
            backend.release.countDown();
            assertEquals(PresentationContinuation.Step.FAILED, advance.get(5, SECONDS));
            worker.submit(() -> { }).get(5, SECONDS);
            assertEquals(1, backend.closes.get());
        } finally {
            backend.release.countDown();
            worker.shutdownNow();
            callback.shutdownNow();
        }
    }

    @Test public void bothRoutesStageOffTheSurfaceReservation() throws Exception {
        for (boolean sparse : new boolean[]{false, true}) {
            var worker = Executors.newSingleThreadExecutor();
            var callback = Executors.newSingleThreadExecutor();
            var backend = new Backend(false, sparse);
            backend.blockStage = true;
            try {
                var owner = worker.submit(() -> new VulkanOutputOwner(backend, CROP, 80, worker,
                        (delay, wake) -> { }, System::nanoTime)).get(5, SECONDS);
                var target = new NativeSurfaceTarget(new Object(), CROP, owner);
                var advance = worker.submit(() -> {
                    var flight = target.continueWorker(delivery(), () -> true);
                    assertEquals(PresentationContinuation.Step.PROGRESS, flight.advance());
                    if (sparse) assertEquals(PresentationContinuation.Step.PROGRESS, flight.advance());
                    assertEquals(PresentationContinuation.Step.FAILED, flight.advance());
                    assertEquals(PresentationContinuation.Step.FAILED, flight.advance());
                });
                await(backend.entered);
                callback.submit(target::retire).get(3, SECONDS);
                assertEquals(0, backend.closes.get());
                backend.release.countDown();
                advance.get(5, SECONDS);
                worker.submit(() -> { }).get(5, SECONDS);
                assertEquals(1, backend.closes.get());
            } finally {
                backend.release.countDown();
                worker.shutdownNow();
                callback.shutdownNow();
            }
        }
    }

    @Test public void coldLibraryProbeCannotHoldDestroyedSurfaceOrStartLateOpen() throws Exception {
        var worker = Executors.newSingleThreadExecutor();
        var callback = Executors.newSingleThreadExecutor();
        var probe = new Backend(false);
        var lazy = new LazyVulkanOutput(CROP, 80, ignored -> {
            throw new AssertionError("late native open");
        }, ignored -> { throw new AssertionError(ignored); }, () -> { }, ignored -> { }, () -> {
            probe.block();
            return true;
        });
        var target = new NativeSurfaceTarget(new Object(), CROP, lazy);
        var request = new VulkanAdmission(VulkanAdmission.Route.COMPAT_SPARSE_COMPUTE, 1, 2);
        try {
            var prepare = worker.submit(() -> target.prepareGpuStep(worker, () -> true, request));
            await(probe.entered);
            callback.submit(target::retire).get(3, SECONDS);
            probe.release.countDown();
            assertEquals(VulkanSurfaceProducer.Preparation.FAILED, prepare.get(5, SECONDS));
            assertNull(target.gpuState());
        } finally {
            probe.release.countDown();
            worker.shutdownNow();
            callback.shutdownNow();
        }
    }

    @Test public void destructionDrainsActualSurfaceAccessBeforeWorkerRetirement() throws Exception {
        assertDrain(true, false);
        assertDrain(false, false);
        assertDrain(false, true);
    }

    private static void assertWaiting(Thread callback) {
        long until = System.nanoTime() + SECONDS.toNanos(2);
        while (callback.getState() != Thread.State.WAITING && System.nanoTime() < until) {
            LockSupport.parkNanos(100_000);
        }
        assertEquals(Thread.State.WAITING, callback.getState());
    }

    private static void assertDrain(boolean coldOpen, boolean sparse) throws Exception {
        var worker = Executors.newSingleThreadExecutor();
        var callback = Executors.newSingleThreadExecutor();
        var backend = new Backend(false, sparse);
        var lazy = new LazyVulkanOutput(CROP, 80, () -> {
            if (coldOpen) backend.block();
            return VulkanOpenResult.ready(backend);
        }, ignored -> { throw new AssertionError(ignored); }, () -> { });
        var target = new NativeSurfaceTarget(new Object(), CROP, lazy);
        try {
            var active = worker.submit(() -> {
                if (!target.prepareGpu(worker, () -> true)) return;
                var flight = target.continueWorker(delivery(), () -> true);
                assertEquals(PresentationContinuation.Step.PROGRESS, flight.advance());
                if (sparse) assertEquals(PresentationContinuation.Step.PROGRESS, flight.advance());
                assertEquals(PresentationContinuation.Step.PROGRESS, flight.advance());
                assertEquals(PresentationContinuation.Step.FAILED, flight.advance());
            });
            await(backend.entered);
            var sealed = new CountDownLatch(1);
            var callbackThread = new AtomicReference<Thread>();
            var retired = callback.submit(() -> {
                callbackThread.set(Thread.currentThread());
                target.stopAdmission();
                sealed.countDown();
                target.retire();
            });
            await(sealed);
            assertWaiting(callbackThread.get());
            assertFalse(retired.isDone());
            assertEquals(0, backend.closes.get());
            backend.release.countDown();
            active.get(5, SECONDS);
            retired.get(5, SECONDS);
            worker.submit(() -> { }).get(5, SECONDS);
            assertEquals(VulkanOutputOwner.State.CLOSED, target.gpuState());
            assertEquals(1, backend.closes.get());
        } finally {
            backend.release.countDown();
            worker.shutdownNow();
            callback.shutdownNow();
        }
    }
}
