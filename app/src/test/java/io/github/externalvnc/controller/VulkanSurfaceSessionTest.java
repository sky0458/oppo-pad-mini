package io.github.externalvnc.controller;

import java.lang.reflect.Constructor;
import java.nio.ByteBuffer;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class VulkanSurfaceSessionTest {
    private static VulkanSurfaceSession session(long generation) throws Exception {
        return session(generation, 0);
    }

    private static VulkanSurfaceSession session(long generation, long arenaBytes) throws Exception {
        Constructor<VulkanSurfaceSession> constructor =
                VulkanSurfaceSession.class.getDeclaredConstructor(
                        long.class, VulkanSurfaceAdmission.Ticket.class, long.class, boolean.class, java.util.function.Consumer.class, long.class);
        constructor.setAccessible(true);
        return constructor.newInstance(generation, new VulkanSurfaceAdmission().tryClaim(), 8L * 1024 * 1024, false,
                (java.util.function.Consumer<String>) ignored -> { }, arenaBytes);
    }

    @Test public void directSessionReportsActualAllocationAndNoStaging() throws Exception {
        var direct = session(9, 100356096);
        assertFalse(direct.supportsSparseUpload());
        assertEquals(0, direct.stagingCapacity(33554432));
        assertEquals(100356096, direct.sharedArenaBytes());
    }

    @Test public void experimentalOwnerRequiresExactSparseAbi() throws Exception {
        assertFalse(VulkanSurfaceSession.acceptsAbi(0));
        assertFalse(VulkanSurfaceSession.acceptsAbi(7));
        assertFalse(VulkanSurfaceSession.acceptsAbi(8));
        assertFalse(VulkanSurfaceSession.acceptsAbi(9));
        assertFalse(VulkanSurfaceSession.acceptsAbi(10));
        assertFalse(VulkanSurfaceSession.acceptsAbi(11));
        assertFalse(VulkanSurfaceSession.acceptsAbi(12));
        assertFalse(VulkanSurfaceSession.acceptsAbi(13));
        assertFalse(VulkanSurfaceSession.acceptsAbi(14));
        assertFalse(VulkanSurfaceSession.acceptsAbi(15));
        assertFalse(VulkanSurfaceSession.acceptsAbi(16));
        assertFalse(VulkanSurfaceSession.acceptsAbi(17));
        assertTrue(VulkanSurfaceSession.acceptsAbi(18));
        assertFalse(VulkanSurfaceSession.acceptsAbi(19));
        assertEquals(33_553_408, VulkanSurfaceSession.payloadCapacity(33_554_432, true));
        assertEquals(16777216, VulkanSurfaceSession.payloadCapacity(16777216, false));
        assertEquals(16776192, VulkanSurfaceSession.payloadCapacity(16777216, true));
        assertTrue(session(7).supportsSparseUpload());
    }

    @Test public void smoothSurfaceUsesViewportWithoutChangingDesktopOrCpuGeometry() {
        var crop = new NativeSurfaceGeometry(44, 13, 3840, 2160, 0, 131, 2520, 1418);
        var smooth = io.github.externalvnc.common.RenderProfile.SMOOTH;
        var local = crop.forProfile(true, smooth);
        assertEquals(3840, local.width());
        assertEquals(2160, local.height());
        assertEquals(44, local.x());
        assertEquals(13, local.y());
        assertEquals(2520, local.bufferWidth());
        assertEquals(1418, local.bufferHeight());
        assertEquals(crop, crop.forProfile(false, smooth));
        assertEquals(crop, crop.forProfile(true, io.github.externalvnc.common.RenderProfile.ORIGINAL));
        var larger = new NativeSurfaceGeometry(0, 0, 640, 480, 0, 0, 1280, 960);
        assertEquals(larger, larger.forProfile(true, smooth));
    }

    @Test public void closedGenerationNeverEntersNative() throws Exception {
        var closed = session(0);
        assertEquals(VulkanSurfaceSession.INVALID, closed.poll());
        assertEquals(VulkanSurfaceSession.INVALID, closed.tryClose());
        assertFalse(closed.stats(new long[VulkanSurfaceSession.STATS_COUNT]));
    }

    @Test public void foreignWorkerCannotTouchAnyNativeOperation() throws Exception {
        var owned = session(7);
        var task = new FutureTask<>(() -> {
            assertEquals(VulkanSurfaceSession.INVALID, owned.begin(0, 1, true));
            assertEquals(VulkanSurfaceSession.INVALID, owned.upload(0, 0, 1, 1, 4,
                    ByteBuffer.allocateDirect(4), 4));
            assertEquals(VulkanSurfaceSession.INVALID, owned.uploadLease(1, 0, 0, 0, 0, 1, 1));
            assertEquals(VulkanSurfaceSession.INVALID, owned.uploadLease(1, 0, 0, 0, 0, 1, 1, true));
            assertEquals(-1, owned.planLease(1, 0, 0, 1, 1, new long[6]));
            assertEquals(-1, owned.planSparse(1, 0, 0, 1, 1, new long[5]));
            assertEquals(VulkanSurfaceSession.INVALID, owned.beginSparse(1));
            assertEquals(VulkanSurfaceSession.INVALID, owned.advanceSparse(1));
            assertFalse(owned.acknowledgeLease(1));
            assertEquals(VulkanSurfaceSession.INVALID, owned.poll());
            assertEquals(VulkanSurfaceSession.INVALID, owned.commit());
            assertEquals(VulkanSurfaceSession.INVALID, owned.abort());
            assertEquals(VulkanSurfaceSession.INVALID, owned.present());
            assertEquals(VulkanSurfaceSession.INVALID, owned.retire());
            assertEquals(VulkanSurfaceSession.INVALID, owned.tryClose());
            assertFalse(owned.stats(new long[VulkanSurfaceSession.STATS_COUNT]));
            return true;
        });
        Thread worker = new Thread(task, "foreign-vulkan-worker-test");
        worker.start();
        assertEquals(Boolean.TRUE, task.get(5, TimeUnit.SECONDS));
    }

    @Test public void invalidSparseArgumentsNeverEnterNative() throws Exception {
        var owned = session(7);
        assertEquals(-1, owned.planSparse(0, 0, 0, 1, 1, new long[5]));
        assertEquals(-1, owned.planSparse(1, -1, 0, 1, 1, new long[5]));
        assertEquals(-1, owned.planSparse(1, 0, -1, 1, 1, new long[5]));
        assertEquals(-1, owned.planSparse(1, 0, 0, 0, 1, new long[5]));
        assertEquals(-1, owned.planSparse(1, 0, 0, 1, 0, new long[5]));
        assertEquals(-1, owned.planSparse(1, 0, 0, 1, 1, null));
        assertEquals(-1, owned.planSparse(1, 0, 0, 1, 1, new long[6]));
        assertEquals(VulkanSurfaceSession.INVALID, owned.beginSparse(0));
        assertEquals(VulkanSurfaceSession.INVALID, owned.advanceSparse(-1));
        var closed = session(0);
        assertEquals(-1, closed.planSparse(1, 0, 0, 1, 1, new long[5]));
        assertEquals(VulkanSurfaceSession.INVALID, closed.beginSparse(1));
        assertEquals(VulkanSurfaceSession.INVALID, closed.advanceSparse(1));
    }

    @Test public void invalidInputBufferNeverEntersNative() throws Exception {
        var owned = session(7);
        assertEquals(VulkanSurfaceSession.INVALID, owned.upload(0, 0, 1, 1, 4, null, 4));
        assertEquals(VulkanSurfaceSession.INVALID, owned.upload(0, 0, 1, 1, 4,
                ByteBuffer.allocate(4), 4));
        ByteBuffer offset = ByteBuffer.allocateDirect(8);
        offset.position(4);
        assertEquals(VulkanSurfaceSession.INVALID, owned.upload(0, 0, 1, 1, 4, offset, 4));
        assertEquals(VulkanSurfaceSession.INVALID, owned.upload(0, 0, 1, 1, 4,
                ByteBuffer.allocateDirect(4), 8));
        assertEquals(VulkanSurfaceSession.INVALID, owned.uploadLease(0, 0, 0, 0, 0, 1, 1));
        assertEquals(VulkanSurfaceSession.INVALID, owned.uploadLease(1, -1, 0, 0, 0, 1, 1));
        assertEquals(VulkanSurfaceSession.INVALID, owned.uploadLease(1, 0, 0, 0, 0, 0, 1));
        assertEquals(-1, owned.planLease(0, 0, 0, 1, 1, new long[6]));
        assertEquals(-1, owned.planLease(1, 0, 0, 1, 1, new long[5]));
        assertEquals(-1, owned.planLease(1, -1, 0, 1, 1, new long[6]));
        assertFalse(owned.acknowledgeLease(0));
        assertFalse(owned.stats(new long[1]));
    }
}
