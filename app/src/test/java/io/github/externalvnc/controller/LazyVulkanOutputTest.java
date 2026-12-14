package io.github.externalvnc.controller;

import io.github.externalvnc.common.FrameDelivery;
import io.github.externalvnc.common.PresentationContinuation;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Test;
import static org.junit.Assert.*;

public class LazyVulkanOutputTest {
    private static final NativeSurfaceGeometry CROP = new NativeSurfaceGeometry(0, 0, 4, 5, 0, 0, 4, 5);

    private static final class Backend implements VulkanOutputOwner.Backend {
        int retire, close;
        boolean surfaceChanged;
        @Override public boolean surfaceChanged() { return surfaceChanged; }
        @Override public VulkanAdmission.Route route() { return VulkanAdmission.Route.DIRECT_MAPPED; }
        @Override public int planDirect(long capture, int x, int y, int width, int height, long[] plan) { return -1; }
        @Override public int present() { return 0; }
        @Override public boolean acknowledgeLease(long capture) { return false; }
        @Override public int retire() { retire++; return 0; }
        @Override public int tryClose() { close++; return 0; }
    }

    private static FrameDelivery lease() {
        return (FrameDelivery) Proxy.newProxyInstance(FrameDelivery.class.getClassLoader(),
                new Class<?>[]{FrameDelivery.class}, (proxy, method, args) -> {
                    if (method.getName().equals("claimGpuCapture")) return 1L;
                    throw new AssertionError(method);
                });
    }

    @Test public void lazyOpenOccursOnceOnPreparedRouteAndFailureIsOneShot() {
        var opens = new AtomicInteger();
        var backend = new Backend();
        var failures = new ArrayList<String>();
        var lazy = new LazyVulkanOutput(CROP, 80, () -> {
            opens.incrementAndGet();
            return VulkanOpenResult.ready(backend);
        }, failures::add, () -> { });
        assertEquals(0, opens.get());
        assertFalse(lazy.prepare(Runnable::run, () -> false));
        assertEquals(0, opens.get());
        assertTrue(lazy.prepare(Runnable::run, () -> true));
        assertTrue(lazy.prepare(Runnable::run, () -> true));
        assertEquals(1, opens.get());
        var continuation = lazy.start(lease(), () -> true);
        assertEquals(PresentationContinuation.Step.FAILED, continuation.advance());
        assertEquals(VulkanOutputOwner.State.CLOSED, lazy.state());
        assertEquals(1, backend.retire);
        assertEquals(1, backend.close);
        continuation.cancel();
        lazy.fail();
        assertEquals(List.of("GPU flight unconfirmed"), failures);
        assertFalse(lazy.prepare(Runnable::run, () -> true));
        assertEquals(1, opens.get());
    }

    @Test public void explicitInvalidationAndStaleIdentityRebuildWithoutCpuFallback() {
        for (boolean stale : new boolean[]{false, true}) {
            var backend = new Backend();
            var failures = new ArrayList<String>();
            var invalidations = new AtomicInteger();
            var current = new java.util.concurrent.atomic.AtomicBoolean(true);
            var lazy = new LazyVulkanOutput(CROP, 80, () -> VulkanOpenResult.ready(backend),
                    failures::add, invalidations::incrementAndGet);
            assertTrue(lazy.prepare(Runnable::run, current::get));
            var continuation = lazy.start(lease(), current::get);
            if (stale) {
                current.set(false);
                assertEquals(PresentationContinuation.Step.FAILED, continuation.advance());
            } else continuation.invalidate();
            continuation.invalidate();
            continuation.cancel();
            lazy.fail();
            assertEquals(VulkanOutputOwner.State.CLOSED, lazy.state());
            assertEquals(1, backend.retire);
            assertEquals(1, backend.close);
            assertEquals(1, invalidations.get());
            assertTrue(failures.isEmpty());
            assertFalse(lazy.prepare(Runnable::run, () -> true));
        }
    }

    @Test public void classifiedWsiFailureUsesOnlyRecoverableCallbackAfterFencingOwner() {
        var backend = new Backend();
        backend.surfaceChanged = true;
        var recoveries = new AtomicInteger();
        var lazy = new LazyVulkanOutput(CROP, 80, ignored -> VulkanOpenResult.ready(backend),
                reason -> { throw new AssertionError(reason); }, () -> { throw new AssertionError(); },
                ignored -> { }, () -> true, recoveries::incrementAndGet);
        assertTrue(lazy.prepare(Runnable::run, () -> true));
        var continuation = lazy.start(lease(), () -> true);
        assertEquals(PresentationContinuation.Step.FAILED, continuation.advance());
        continuation.cancel();
        lazy.fail();
        assertEquals(1, recoveries.get());
        assertEquals(1, backend.close);
        assertEquals(VulkanOutputOwner.State.CLOSED, lazy.state());
    }

    @Test public void unavailableOwnerNeverReopensOrUsesCpu() {
        var opens = new AtomicInteger();
        var failures = new ArrayList<String>();
        var lazy = new LazyVulkanOutput(CROP, 80, () -> {
            opens.incrementAndGet();
            return VulkanOpenResult.UNAVAILABLE;
        }, failures::add, () -> { });
        var target = new NativeSurfaceTarget(new Object(), CROP, lazy);
        assertTrue(target.usesGpu());
        assertEquals(-1, target.post(lease(), () -> true));
        assertFalse(target.prepareGpu(Runnable::run, () -> true));
        assertFalse(target.prepareGpu(Runnable::run, () -> true));
        assertEquals(PresentationContinuation.Step.FAILED, target.continueWorker(lease(), () -> true).advance());
        assertEquals(1, opens.get());
        assertEquals(1, failures.size());
    }

    @Test public void intentionalRetirementDoesNotReportFallbackOrReopen() {
        var backend = new Backend();
        var failures = new ArrayList<String>();
        var lazy = new LazyVulkanOutput(CROP, 80, () -> VulkanOpenResult.ready(backend), failures::add, () -> { });
        assertTrue(lazy.prepare(Runnable::run, () -> true));
        lazy.retire();
        lazy.fail();
        assertFalse(lazy.prepare(Runnable::run, () -> true));
        assertEquals(1, backend.retire);
        assertEquals(1, backend.close);
        assertTrue(failures.isEmpty());
    }

    @Test public void retirementBeforePendingFlightCancellationNeverSignalsFallback() {
        var backend = new Backend();
        var failures = new ArrayList<String>();
        var lazy = new LazyVulkanOutput(CROP, 80, () -> VulkanOpenResult.ready(backend), failures::add, () -> { });
        assertTrue(lazy.prepare(Runnable::run, () -> true));
        var continuation = lazy.start(lease(), () -> true);
        lazy.retire();
        continuation.cancel();
        assertEquals(PresentationContinuation.Step.FAILED, continuation.advance());
        assertEquals(VulkanOutputOwner.State.CLOSED, lazy.state());
        assertEquals(1, backend.retire);
        assertEquals(1, backend.close);
        assertTrue(failures.isEmpty());
    }

    @Test public void busyAdmissionDoesNotPermanentlyDisableGpu() {
        var opens = new AtomicInteger();
        var backend = new Backend();
        var failures = new ArrayList<String>();
        var lazy = new LazyVulkanOutput(CROP, 80,
                () -> opens.incrementAndGet() == 1 ? VulkanOpenResult.BUSY : VulkanOpenResult.ready(backend),
                failures::add, () -> { });
        assertEquals(VulkanSurfaceProducer.Preparation.BUSY, lazy.tryPrepare(Runnable::run, () -> true));
        assertTrue(failures.isEmpty());
        assertEquals(VulkanSurfaceProducer.Preparation.READY, lazy.tryPrepare(Runnable::run, () -> true));
        assertEquals(2, opens.get());
        lazy.retire();
        assertEquals(1, backend.close);
        assertTrue(failures.isEmpty());
    }

    @Test public void staleIdentityDuringOpenRetiresExactlyOnceWithoutFallback() {
        var current = new java.util.concurrent.atomic.AtomicBoolean(true);
        var backend = new Backend();
        var failures = new ArrayList<String>();
        var lazy = new LazyVulkanOutput(CROP, 80, () -> {
            current.set(false);
            return VulkanOpenResult.ready(backend);
        }, failures::add, () -> { });
        assertEquals(VulkanSurfaceProducer.Preparation.FAILED, lazy.tryPrepare(Runnable::run, current::get));
        assertEquals(VulkanOutputOwner.State.CLOSED, lazy.state());
        assertEquals(1, backend.retire);
        assertEquals(1, backend.close);
        assertTrue(failures.isEmpty());
        lazy.retire();
        assertEquals(1, backend.close);
    }

    @Test public void openerExceptionLatchesFallbackAndNeverRetries() {
        var opens = new AtomicInteger();
        var failures = new ArrayList<String>();
        var lazy = new LazyVulkanOutput(CROP, 80, () -> {
            opens.incrementAndGet();
            throw new IllegalStateException("fixture open failed");
        }, failures::add, () -> { });
        assertFalse(lazy.prepare(Runnable::run, () -> true));
        assertFalse(lazy.prepare(Runnable::run, () -> true));
        assertEquals(1, opens.get());
        assertEquals(List.of("IllegalStateException: fixture open failed"), failures);
    }

    @Test public void openedSurfaceCannotBeReusedForAnotherAdmissionRouteOrGeometry() {
        var opens = new ArrayList<VulkanAdmission>();
        var opened = new VulkanAdmission(VulkanAdmission.Route.DIRECT_MAPPED, 2, 3);
        var lazy = new LazyVulkanOutput(CROP, 80, request -> {
            opens.add(request);
            return VulkanOpenResult.ready(new Backend());
        }, reason -> { throw new AssertionError(reason); }, () -> { }, ignored -> { }, () -> true);
        assertEquals(VulkanSurfaceProducer.Preparation.READY, lazy.tryPrepare(Runnable::run, () -> true, opened));
        assertEquals(VulkanSurfaceProducer.Preparation.FAILED, lazy.tryPrepare(Runnable::run, () -> true,
                new VulkanAdmission(VulkanAdmission.Route.COMPAT_SPARSE_COMPUTE, 2, 3)));
        assertEquals(VulkanSurfaceProducer.Preparation.FAILED, lazy.tryPrepare(Runnable::run, () -> true,
                new VulkanAdmission(VulkanAdmission.Route.DIRECT_MAPPED, 2, 4)));
        assertEquals(List.of(opened), opens);
        lazy.retire();
    }

    @Test public void retiredBeforePreparationNeverTouchesNative() {
        var lazy = new LazyVulkanOutput(CROP, 80, () -> { throw new AssertionError("unexpected open"); },
                reason -> { throw new AssertionError(reason); }, () -> { });
        lazy.retire();
        assertFalse(lazy.prepare(Runnable::run, () -> true));
        assertEquals(PresentationContinuation.Step.FAILED, lazy.start(lease(), () -> true).advance());
    }
}
