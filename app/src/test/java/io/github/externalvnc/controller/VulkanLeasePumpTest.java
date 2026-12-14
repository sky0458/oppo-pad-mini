package io.github.externalvnc.controller;

import io.github.externalvnc.common.FrameDelivery;
import io.github.externalvnc.common.FrameMetadata;
import io.github.externalvnc.common.GpuPresentationTiming;
import io.github.externalvnc.common.PresentationContinuation;
import java.util.ArrayList;
import java.util.List;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class VulkanLeasePumpTest {
    private static final NativeSurfaceGeometry CROP = new NativeSurfaceGeometry(7, 11, 4, 5, 0, 0, 4, 5);

    @Test public void admissionRejectsInvalidSourceGeometryAndInsufficientStaging() {
        var invalid = List.of(
                new NativeSurfaceGeometry(-1, 0, 4, 5, 0, 0, 4, 5),
                new NativeSurfaceGeometry(0, -1, 4, 5, 0, 0, 4, 5),
                new NativeSurfaceGeometry(0, 0, 0, 5, 0, 0, 4, 5),
                new NativeSurfaceGeometry(0, 0, 4, 0, 0, 0, 4, 5),
                new NativeSurfaceGeometry(Integer.MAX_VALUE, 0, 4, 5, 0, 0, 4, 5),
                new NativeSurfaceGeometry(0, Integer.MAX_VALUE, 4, 5, 0, 0, 4, 5));
        for (var geometry : invalid) {
            org.junit.Assert.assertThrows(IllegalArgumentException.class,
                    () -> new VulkanLeasePump(new Backend(), geometry, 32));
        }
        org.junit.Assert.assertThrows(IllegalArgumentException.class,
                () -> new VulkanLeasePump(new Backend(), CROP, 15));
        var backend = new Backend();
        new VulkanLeasePump(backend, CROP, 16);
        assertTrue(backend.calls.isEmpty());
    }

    private static final class Backend implements VulkanOutputOwner.Backend {
        final List<String> calls = new ArrayList<>();
        final long[] plan = {0, 8, 0, 0, 4, 5};
        int kind = 2;
        int busyUpload;
        int busyPresent;
        int busyCommit;
        int uploadStatus = VulkanSurfaceSession.OK;
        boolean ack = true;
        int closeStatus = VulkanSurfaceSession.OK;
        int statsCalls;
        boolean fused;
        int busyFinal;
        boolean sparse;
        long shared;
        @Override public long sharedArenaBytes() { return shared; }
        final long[] sparsePlan = {0, 8, 80, 1, 80};
        final java.util.ArrayDeque<Integer> sparseSteps = new java.util.ArrayDeque<>();
        int busySparseBegin;
        @Override public boolean stats(long[] target) {
            statsCalls++;
            target[3] = 128;
            target[4] = 64;
            target[5] = 44;
            return true;
        }
        @Override public int planLease(long id, int x, int y, int w, int h, long[] target) {
            assertEquals(42, id);
            assertEquals(7, x);
            assertEquals(11, y);
            assertEquals(4, w);
            assertEquals(5, h);
            System.arraycopy(plan, 0, target, 0, 6);
            calls.add("plan");
            return kind;
        }
        @Override public int begin(long base, long target, boolean seed) {
            calls.add("begin:" + base + ":" + target + ":" + seed);
            return VulkanSurfaceSession.OK;
        }
        @Override public int uploadLease(long id, int sx, int sy, int x, int y, int w, int h) {
            assertEquals(42, id);
            assertEquals(7 + x, sx);
            assertEquals(11 + y, sy);
            calls.add("upload:" + x + ":" + y + ":" + w + ":" + h);
            if (busyUpload > 0) {
                busyUpload--;
                return VulkanSurfaceSession.BUSY;
            }
            return uploadStatus;
        }
        @Override public boolean supportsFusedUpload() { return fused; }
        @Override public boolean supportsSparseUpload() { return sparse; }
        @Override public int planSparse(long id, int x, int y, int w, int h, long[] target) {
            assertEquals(42, id);
            assertEquals(7, x);
            assertEquals(11, y);
            assertEquals(4, w);
            assertEquals(5, h);
            assertEquals(5, target.length);
            System.arraycopy(sparsePlan, 0, target, 0, 5);
            calls.add("sparsePlan");
            return kind;
        }
        @Override public int beginSparse(long id) {
            assertEquals(42, id);
            calls.add("sparseBegin");
            if (busySparseBegin > 0) {
                busySparseBegin--;
                return VulkanSurfaceSession.SPARSE_QUEUE_BUSY;
            }
            return VulkanSurfaceSession.OK;
        }
        @Override public int advanceSparse(long id) {
            assertEquals(42, id);
            calls.add("sparseAdvance");
            return sparseSteps.remove();
        }
        @Override public int uploadLease(long id, int sx, int sy, int x, int y, int w, int h, boolean finalBand) {
            if (!finalBand) return uploadLease(id, sx, sy, x, y, w, h);
            assertEquals(42, id);
            assertEquals(7 + x, sx);
            assertEquals(11 + y, sy);
            calls.add("fused:" + x + ":" + y + ":" + w + ":" + h);
            if (busyFinal > 0) {
                busyFinal--;
                return VulkanSurfaceSession.BUSY;
            }
            return uploadStatus;
        }
        @Override public int commit() {
            calls.add("commit");
            if (busyCommit > 0) {
                busyCommit--;
                return VulkanSurfaceSession.BUSY;
            }
            return VulkanSurfaceSession.OK;
        }
        @Override public int present() {
            calls.add("present");
            if (busyPresent > 0) {
                busyPresent--;
                return VulkanSurfaceSession.BUSY;
            }
            return VulkanSurfaceSession.OK;
        }
        @Override public boolean acknowledgeLease(long id) {
            assertEquals(42, id);
            calls.add("ack");
            return ack;
        }
        @Override public int retire() {
            calls.add("retire");
            return VulkanSurfaceSession.OK;
        }
        @Override public int tryClose() {
            calls.add("close");
            return closeStatus;
        }
    }

    private static final class Lease implements FrameDelivery {
        final List<Long> acknowledgements = new ArrayList<>();
        final List<Boolean> finishes = new ArrayList<>();
        boolean confirmed = true;
        boolean directChanged;
        long shared;
        @Override public void recordSharedArena(long bytes) { shared = bytes; }
        @Override public boolean recordDirectAcknowledgement(long capture, boolean changed) {
            directChanged = changed;
            return recordGpuAcknowledgement(capture, 0);
        }
        boolean claimed;
        long[] timing, allocation;
        @Override public void recordGpuAllocation(long image, long staging, long capacity, long format) {
            allocation = new long[]{image, staging, capacity, format};
        }
        @Override public void recordGpuTiming(long[] sample) { timing = sample.clone(); }
        @Override public FrameMetadata metadata() { return null; }
        @Override public int width() { return 11; }
        @Override public int height() { return 16; }
        @Override public long claimGpuCapture() {
            if (claimed) return 0;
            claimed = true;
            return 42;
        }
        @Override public boolean recordGpuAcknowledgement(long capture, long bytes) {
            assertEquals(42, capture);
            acknowledgements.add(bytes);
            return confirmed;
        }
        @Override public void finish(boolean applied) { finishes.add(applied); }
    }

    @Test public void directBypassesEveryUploadStepAndConfirmsOnlyAfterFence() {
        var backend = new Backend();
        backend.shared = 100356096;
        backend.busyPresent = 1;
        backend.sparse = true;
        var pump = new VulkanLeasePump(backend, CROP, 0);
        var lease = new Lease();
        assertTrue(pump.start(lease));
        assertEquals(VulkanLeasePump.Result.PROGRESS, pump.advance(() -> true));
        assertEquals(VulkanLeasePump.Result.BUSY, pump.advance(() -> true));
        assertTrue(lease.acknowledgements.isEmpty());
        assertEquals(VulkanLeasePump.Result.PROGRESS, pump.advance(() -> true));
        assertEquals(VulkanLeasePump.Result.APPLIED, pump.advance(() -> true));
        assertEquals(List.of("plan", "present", "present", "ack"), backend.calls);
        assertEquals(List.of(0L), lease.acknowledgements);
        assertEquals(backend.shared, lease.shared);
        assertTrue(lease.directChanged);
        backend.kind = 0;
        var unchanged = new Lease();
        assertTrue(pump.start(unchanged));
        assertEquals(VulkanLeasePump.Result.PROGRESS, pump.advance(() -> true));
        assertEquals(VulkanLeasePump.Result.UNCHANGED, pump.advance(() -> true));
        assertFalse(unchanged.directChanged);
    }

    @Test public void directCancellationWhileFencePendingNeverAcknowledges() {
        var backend = new Backend();
        backend.shared = 4096;
        backend.busyPresent = 1;
        var pump = new VulkanLeasePump(backend, CROP, 0);
        var lease = new Lease();
        assertTrue(pump.start(lease));
        assertEquals(VulkanLeasePump.Result.PROGRESS, pump.advance(() -> true));
        assertEquals(VulkanLeasePump.Result.BUSY, pump.advance(() -> true));
        assertEquals(VulkanLeasePump.Result.FAILED, pump.advance(() -> false));
        assertEquals(List.of("plan", "present", "retire"), backend.calls);
        assertTrue(lease.acknowledgements.isEmpty());
    }

    @Test public void seedUsesBoundedRowsAndRetriesOnlyBusyOperation() {
        var backend = new Backend();
        backend.busyUpload = 1;
        backend.busyPresent = 1;
        var pump = new VulkanLeasePump(backend, CROP, 32);
        var lease = new Lease();
        assertTrue(pump.start(lease));
        assertFalse(pump.start(new Lease()));
        for (int i = 0; i < 10; i++) {
            var expected = switch (i) {
                case 2, 7 -> VulkanLeasePump.Result.BUSY;
                case 9 -> VulkanLeasePump.Result.APPLIED;
                default -> VulkanLeasePump.Result.PROGRESS;
            };
            assertEquals(expected, pump.advance(() -> true));
        }
        assertEquals(List.of("plan", "begin:0:8:true", "upload:0:0:4:2", "upload:0:0:4:2",
                "upload:0:2:4:2", "upload:0:4:4:1", "commit", "present", "present", "ack"), backend.calls);
        assertEquals(List.of(80L), lease.acknowledgements);
        assertTrue(lease.finishes.isEmpty());
        assertEquals(VulkanLeasePump.Result.IDLE, pump.advance(() -> true));
    }

    @Test public void fusedFinalBandRetriesWithoutCommitOrPresentAndPreservesExactProof() {
        var backend = new Backend();
        backend.fused = true;
        backend.busyFinal = 1;
        var pump = new VulkanLeasePump(backend, CROP, 32);
        var lease = new Lease();
        assertTrue(pump.start(lease));
        for (int i = 0; i < 4; i++) assertEquals(VulkanLeasePump.Result.PROGRESS, pump.advance(() -> true));
        assertEquals(VulkanLeasePump.Result.BUSY, pump.advance(() -> true));
        assertEquals(VulkanLeasePump.Result.PROGRESS, pump.advance(() -> true));
        assertEquals(VulkanLeasePump.Result.APPLIED, pump.advance(() -> true));
        assertEquals(List.of("plan", "begin:0:8:true", "upload:0:0:4:2", "upload:0:2:4:2",
                "fused:0:4:4:1", "fused:0:4:4:1", "ack"), backend.calls);
        assertEquals(List.of(80L), lease.acknowledgements);
        assertEquals(3, lease.timing[GpuPresentationTiming.CHUNKS]);
        assertEquals(1, lease.timing[GpuPresentationTiming.FUSED_ROUTE]);
        assertEquals(0, lease.timing[GpuPresentationTiming.COMMIT]);
        assertEquals(0, lease.timing[GpuPresentationTiming.PRESENT]);
        assertTrue(lease.finishes.isEmpty());
        backend.calls.clear();
        backend.kind = 0;
        var unchanged = new Lease();
        assertTrue(pump.start(unchanged));
        assertEquals(VulkanLeasePump.Result.PROGRESS, pump.advance(() -> true));
        assertEquals(VulkanLeasePump.Result.UNCHANGED, pump.advance(() -> true));
        assertEquals(List.of("plan", "ack"), backend.calls);
        assertEquals(0, unchanged.timing[GpuPresentationTiming.FUSED_ROUTE]);
    }

    @Test public void sparseWorkerOwnsAllBatchesAndReportsActualBytes() {
        var backend = new Backend();
        backend.sparse = true;
        backend.kind = 1;
        System.arraycopy(new long[]{8, 10, 8, 2, 80}, 0, backend.sparsePlan, 0, 5);
        backend.busySparseBegin = 1;
        backend.sparseSteps.addAll(List.of(VulkanSurfaceSession.BUSY, VulkanSurfaceSession.SPARSE_FINAL));
        var pump = new VulkanLeasePump(backend, CROP, 32);
        var lease = new Lease();
        assertTrue(pump.start(lease));
        for (var expected : List.of(VulkanLeasePump.Result.PROGRESS, VulkanLeasePump.Result.BUSY,
                VulkanLeasePump.Result.PROGRESS, VulkanLeasePump.Result.BUSY, VulkanLeasePump.Result.PROGRESS,
                VulkanLeasePump.Result.APPLIED)) assertEquals(expected, pump.advance(() -> true));
        assertEquals(List.of("sparsePlan", "sparseBegin", "sparseBegin", "sparseAdvance", "sparseAdvance", "ack"), backend.calls);
        assertEquals(List.of(8L), lease.acknowledgements);
        assertEquals(1, lease.timing[GpuPresentationTiming.CHUNKS]);
        assertEquals(1, lease.timing[GpuPresentationTiming.FUSED_ROUTE]);
        assertEquals(0, lease.timing[GpuPresentationTiming.COMMIT]);
        assertEquals(0, lease.timing[GpuPresentationTiming.PRESENT]);
        assertTrue(lease.finishes.isEmpty());
        backend.calls.clear();
        backend.kind = 0;
        System.arraycopy(new long[]{10, 11, 0, 0, 0}, 0, backend.sparsePlan, 0, 5);
        var unchanged = new Lease();
        assertTrue(pump.start(unchanged));
        assertEquals(VulkanLeasePump.Result.PROGRESS, pump.advance(() -> true));
        assertEquals(VulkanLeasePump.Result.UNCHANGED, pump.advance(() -> true));
        assertEquals(List.of("sparsePlan", "ack"), backend.calls);
        assertEquals(List.of(0L), unchanged.acknowledgements);
        assertEquals(0, unchanged.timing[GpuPresentationTiming.FUSED_ROUTE]);
    }

    @Test public void sparseBusyGapsPartitionByObservedBlockerAndResetOnNextLease() {
        var backend = new Backend();
        backend.sparse = true;
        backend.busySparseBegin = 1;
        backend.sparseSteps.addAll(List.of(VulkanSurfaceSession.OK, VulkanSurfaceSession.SPARSE_QUEUE_BUSY,
                VulkanSurfaceSession.SPARSE_QUEUE_BUSY, VulkanSurfaceSession.BUSY, VulkanSurfaceSession.SPARSE_FINAL));
        var clock = new java.util.concurrent.atomic.AtomicLong();
        var pump = new VulkanLeasePump(backend, CROP, 48, () -> clock.addAndGet(1000));
        var lease = new Lease();
        assertTrue(pump.start(lease));
        for (int i = 0; i < 9; i++) {
            var expected = switch (i) {
                case 1, 4, 5, 6 -> VulkanLeasePump.Result.BUSY;
                case 8 -> VulkanLeasePump.Result.APPLIED;
                default -> VulkanLeasePump.Result.PROGRESS;
            };
            assertEquals(expected, pump.advance(() -> true));
        }
        assertEquals(2, lease.timing[GpuPresentationTiming.CHUNKS]);
        assertEquals(4, lease.timing[GpuPresentationTiming.BUSY_COUNT]);
        assertEquals(4000, lease.timing[GpuPresentationTiming.BUSY_GAP]);
        assertEquals(1, lease.timing[GpuPresentationTiming.PREVIOUS_POLLS]);
        assertEquals(1000, lease.timing[GpuPresentationTiming.PREVIOUS_GAP]);
        assertEquals(2, lease.timing[GpuPresentationTiming.STANDALONE_POLLS]);
        assertEquals(2000, lease.timing[GpuPresentationTiming.STANDALONE_GAP]);
        assertEquals(1, lease.timing[GpuPresentationTiming.WSI_POLLS]);
        assertEquals(1000, lease.timing[GpuPresentationTiming.WSI_GAP]);

        var next = new Lease();
        backend.sparseSteps.add(VulkanSurfaceSession.SPARSE_FINAL);
        assertTrue(pump.start(next));
        for (int i = 0; i < 3; i++) assertEquals(VulkanLeasePump.Result.PROGRESS, pump.advance(() -> true));
        assertEquals(VulkanLeasePump.Result.APPLIED, pump.advance(() -> true));
        for (int i = GpuPresentationTiming.PREVIOUS_POLLS; i < GpuPresentationTiming.LENGTH; i++)
            assertEquals(0, next.timing[i]);
    }

    @Test public void sparseSeedWaitsForNativeFinalAndRejectsStaleOrFailedProof() {
        for (boolean stale : new boolean[]{false, true}) {
            var backend = new Backend();
            backend.sparse = true;
            backend.sparseSteps.addAll(List.of(VulkanSurfaceSession.OK, VulkanSurfaceSession.OK,
                    stale ? VulkanSurfaceSession.SPARSE_FINAL : VulkanSurfaceSession.BLOCKED));
            var pump = new VulkanLeasePump(backend, CROP, 32);
            var lease = new Lease();
            assertTrue(pump.start(lease));
            for (int i = 0; i < 4; i++) assertEquals(VulkanLeasePump.Result.PROGRESS, pump.advance(() -> true));
            var result = pump.advance(() -> true);
            if (stale) {
                assertEquals(VulkanLeasePump.Result.PROGRESS, result);
                result = pump.advance(() -> false);
            }
            assertEquals(VulkanLeasePump.Result.FAILED, result);
            assertEquals(List.of("sparsePlan", "sparseBegin", "sparseAdvance", "sparseAdvance", "sparseAdvance", "retire"), backend.calls);
            assertTrue(lease.acknowledgements.isEmpty());
            assertTrue(lease.finishes.isEmpty());
        }
    }

    @Test public void sparseMetadataRejectsInvalidSeedDeltaAndNoChange() {
        for (int kind = 0; kind <= 2; kind++) {
            var backend = new Backend();
            backend.sparse = true;
            backend.kind = kind;
            System.arraycopy(new long[]{kind == 2 ? 0 : 8, 10, 4, 33, 80}, 0, backend.sparsePlan, 0, 5);
            var pump = new VulkanLeasePump(backend, CROP, 80);
            var lease = new Lease();
            assertTrue(pump.start(lease));
            assertEquals(VulkanLeasePump.Result.FAILED, pump.advance(() -> true));
            assertEquals(List.of("sparsePlan", "retire"), backend.calls);
            assertTrue(lease.acknowledgements.isEmpty());
        }
        assertFalse(VulkanSparsePlan.valid(2, new long[]{0, 8, 76, 1, 80}, 4, 5));
        assertFalse(VulkanSparsePlan.valid(1, new long[]{8, 8, 4, 1, 80}, 4, 5));
        assertFalse(VulkanSparsePlan.valid(0, new long[]{8, 10, 4, 1, 80}, 4, 5));
        assertFalse(VulkanSparsePlan.valid(1, new long[]{8, 10, 5, 1, 80}, 4, 5));
        assertFalse(VulkanSparsePlan.valid(1, new long[]{8, 10, 4, 1, 80}, Integer.MAX_VALUE, Integer.MAX_VALUE));
    }

    @Test public void staleOrBlockedFinalBandNeverAcknowledgesOrFinishesLease() {
        for (boolean stale : new boolean[]{true, false}) {
            var backend = new Backend();
            backend.fused = true;
            backend.uploadStatus = stale ? VulkanSurfaceSession.OK : VulkanSurfaceSession.BLOCKED;
            var pump = new VulkanLeasePump(backend, CROP, 80);
            var lease = new Lease();
            assertTrue(pump.start(lease));
            assertEquals(VulkanLeasePump.Result.PROGRESS, pump.advance(() -> true));
            assertEquals(VulkanLeasePump.Result.PROGRESS, pump.advance(() -> true));
            var result = pump.advance(() -> true);
            if (stale) {
                assertEquals(VulkanLeasePump.Result.PROGRESS, result);
                result = pump.advance(() -> false);
            }
            assertEquals(VulkanLeasePump.Result.FAILED, result);
            assertEquals(List.of("plan", "begin:0:8:true", "fused:0:0:4:5", "retire"), backend.calls);
            assertTrue(lease.acknowledgements.isEmpty());
            assertTrue(lease.finishes.isEmpty());
            assertNull(lease.timing);
        }
    }

    @Test public void deltaAndUnchangedReuseOneOwnerWithoutRedundantPresent() {
        var backend = new Backend();
        backend.kind = 1;
        System.arraycopy(new long[]{8, 10, 1, 2, 3, 5}, 0, backend.plan, 0, 6);
        var pump = new VulkanLeasePump(backend, CROP, 32);
        var delta = new Lease();
        assertTrue(pump.start(delta));
        for (int i = 0; i < 5; i++) assertEquals(VulkanLeasePump.Result.PROGRESS, pump.advance(() -> true));
        assertEquals(VulkanLeasePump.Result.APPLIED, pump.advance(() -> true));
        assertEquals(List.of("plan", "begin:8:10:false", "upload:1:2:2:3", "commit", "present", "ack"),
                backend.calls);
        backend.calls.clear();
        backend.kind = 0;
        var unchanged = new Lease();
        assertTrue(pump.start(unchanged));
        assertEquals(VulkanLeasePump.Result.PROGRESS, pump.advance(() -> true));
        assertEquals(VulkanLeasePump.Result.UNCHANGED, pump.advance(() -> true));
        assertEquals(List.of("plan", "ack"), backend.calls);
        assertEquals(List.of(24L), delta.acknowledgements);
        assertTrue(delta.finishes.isEmpty());
        assertEquals(List.of(0L), unchanged.acknowledgements);
        assertTrue(unchanged.finishes.isEmpty());
    }

    @Test public void staleGenerationAfterPlanRetiresWithoutFinishingBorrowedLease() {
        var backend = new Backend();
        var pump = new VulkanLeasePump(backend, CROP, 32);
        var lease = new Lease();
        assertTrue(pump.start(lease));
        assertEquals(VulkanLeasePump.Result.PROGRESS, pump.advance(() -> true));
        assertEquals(VulkanLeasePump.Result.FAILED, pump.advance(() -> false));
        pump.cancel();
        assertFalse(pump.start(new Lease()));
        assertEquals(List.of("plan", "retire"), backend.calls);
        assertTrue(lease.finishes.isEmpty());
        assertTrue(lease.acknowledgements.isEmpty());
    }

    @Test public void incompleteSeedCannotBeginOrAcknowledge() {
        var backend = new Backend();
        backend.plan[5] = 4;
        var pump = new VulkanLeasePump(backend, CROP, 32);
        var lease = new Lease();
        assertTrue(pump.start(lease));
        assertEquals(VulkanLeasePump.Result.FAILED, pump.advance(() -> true));
        assertEquals(List.of("plan", "retire"), backend.calls);
        assertTrue(lease.finishes.isEmpty());
        assertTrue(lease.acknowledgements.isEmpty());
    }

    @Test public void falseNativeAcknowledgementAndFalseDeliveryProofBothRetire() {
        for (boolean nativeAck : new boolean[]{false, true}) {
            var backend = new Backend();
            backend.kind = 0;
            backend.ack = nativeAck;
            var pump = new VulkanLeasePump(backend, CROP, 32);
            var lease = new Lease();
            lease.confirmed = false;
            assertTrue(pump.start(lease));
            assertEquals(VulkanLeasePump.Result.PROGRESS, pump.advance(() -> true));
            assertEquals(VulkanLeasePump.Result.FAILED, pump.advance(() -> true));
            assertEquals(List.of("plan", "ack", "retire"), backend.calls);
            assertTrue(lease.finishes.isEmpty());
            assertEquals(nativeAck ? List.of(0L) : List.of(), lease.acknowledgements);
        }
    }

    @Test public void blockedUploadStopsAdmissionWithoutFalseConfirmation() {
        var backend = new Backend();
        backend.uploadStatus = VulkanSurfaceSession.BLOCKED;
        var pump = new VulkanLeasePump(backend, CROP, 32);
        var lease = new Lease();
        assertTrue(pump.start(lease));
        assertEquals(VulkanLeasePump.Result.PROGRESS, pump.advance(() -> true));
        assertEquals(VulkanLeasePump.Result.PROGRESS, pump.advance(() -> true));
        assertEquals(VulkanLeasePump.Result.FAILED, pump.advance(() -> true));
        assertEquals(List.of("plan", "begin:0:8:true", "upload:0:0:4:2", "retire"), backend.calls);
        assertTrue(lease.finishes.isEmpty());
        assertTrue(lease.acknowledgements.isEmpty());
        assertFalse(pump.start(new Lease()));
    }

    @Test public void commitFenceBusyAndStaleAfterPresentNeverFinishTrue() {
        var backend = new Backend();
        backend.busyCommit = 1;
        var pump = new VulkanLeasePump(backend, CROP, 80);
        var lease = new Lease();
        assertTrue(pump.start(lease));
        for (int i = 0; i < 3; i++) assertEquals(VulkanLeasePump.Result.PROGRESS, pump.advance(() -> true));
        assertEquals(VulkanLeasePump.Result.BUSY, pump.advance(() -> true));
        assertEquals(VulkanLeasePump.Result.PROGRESS, pump.advance(() -> true));
        assertEquals(VulkanLeasePump.Result.PROGRESS, pump.advance(() -> true));
        assertTrue(lease.finishes.isEmpty());
        assertEquals(VulkanLeasePump.Result.FAILED, pump.advance(() -> false));
        assertEquals(List.of("plan", "begin:0:8:true", "upload:0:0:4:5", "commit", "commit", "present",
                "retire"), backend.calls);
        assertTrue(lease.finishes.isEmpty());
        assertTrue(lease.acknowledgements.isEmpty());
    }

    @Test public void commonContinuationNeverFinishesAndQuarantinesWithoutNativeCall() {
        var backend = new Backend();
        var pump = new VulkanLeasePump(backend, CROP, 80);
        var lease = new Lease();
        var continuation = VulkanWorkerContinuation.start(pump, lease, () -> true);
        assertEquals(PresentationContinuation.Step.PROGRESS, continuation.advance());
        continuation.abandon();
        assertEquals(List.of("plan"), backend.calls);
        assertFalse(pump.start(new Lease()));
        assertTrue(lease.finishes.isEmpty());
        continuation.cancel();
        assertEquals(List.of("plan", "retire"), backend.calls);
    }

    @Test public void commonContinuationMapsUnchangedToLogicalSuccessOnly() {
        var backend = new Backend();
        backend.kind = 0;
        var pump = new VulkanLeasePump(backend, CROP, 80);
        var lease = new Lease();
        var continuation = VulkanWorkerContinuation.start(pump, lease, () -> true);
        assertEquals(PresentationContinuation.Step.PROGRESS, continuation.advance());
        assertEquals(PresentationContinuation.Step.APPLIED, continuation.advance());
        assertEquals(List.of(0L), lease.acknowledgements);
        assertTrue(lease.finishes.isEmpty());
        lease.finish(true); // scheduler, not renderer
        assertEquals(List.of(true), lease.finishes);
    }

    @Test public void selectedGpuSurfaceRejectsCpuAndDoesNotFallThroughOnFailedClaim() {
        var backend = new Backend();
        var gpu = new VulkanOutputOwner(backend, CROP, 80, Runnable::run, (delay, wake) -> { }, () -> 0);
        var target = new NativeSurfaceTarget(new Object(), CROP, gpu);
        var lease = new Lease();
        assertTrue(target.usesGpu());
        assertEquals(-1, target.post(lease, () -> true));
        assertFalse(lease.claimed);
        lease.claimed = true;
        var continuation = target.continueWorker(lease, () -> true);
        assertEquals(PresentationContinuation.Step.FAILED, continuation.advance());
        continuation.cancel();
        assertEquals(List.of("retire", "close"), backend.calls);
        assertEquals(VulkanOutputOwner.State.CLOSED, target.gpuState());
        assertTrue(lease.finishes.isEmpty());
    }

    @Test public void surfaceRetirementFencesGpuBeforeNextNativeOperation() {
        var backend = new Backend();
        var gpu = new VulkanOutputOwner(backend, CROP, 80, Runnable::run, (delay, wake) -> { }, () -> 0);
        var target = new NativeSurfaceTarget(new Object(), CROP, gpu);
        var lease = new Lease();
        var continuation = target.continueWorker(lease, () -> true);
        assertEquals(PresentationContinuation.Step.PROGRESS, continuation.advance());
        target.retire();
        assertEquals(List.of("plan", "retire", "close"), backend.calls);
        assertEquals(PresentationContinuation.Step.FAILED, continuation.advance());
        assertEquals(List.of("plan", "retire", "close"), backend.calls);
        assertEquals(-1, target.post(lease, () -> true));
        assertTrue(lease.finishes.isEmpty());
    }

    @Test public void gpuOwnerRetirementRetriesOnlyOnWorkerAndOnlyOneWake() {
        var backend = new Backend();
        backend.closeStatus = VulkanSurfaceSession.BUSY;
        var worker = new java.util.ArrayDeque<Runnable>();
        var timers = new java.util.ArrayDeque<Runnable>();
        var owner = new VulkanOutputOwner(backend, CROP, 80, worker::add,
                (delay, wake) -> { assertEquals(1_000_000L, delay); timers.add(wake); }, () -> 0);
        owner.retire();
        owner.retire();
        assertEquals(VulkanOutputOwner.State.RETIRING, owner.state());
        assertTrue(backend.calls.isEmpty());
        assertEquals(1, worker.size());
        worker.remove().run();
        assertEquals(List.of("retire", "close"), backend.calls);
        assertEquals(1, timers.size());
        assertTrue(worker.isEmpty());
        Runnable wake = timers.remove();
        wake.run();
        wake.run();
        assertEquals(1, worker.size());
        backend.closeStatus = VulkanSurfaceSession.OK;
        worker.remove().run();
        assertEquals(List.of("retire", "close", "close"), backend.calls);
        assertEquals(VulkanOutputOwner.State.CLOSED, owner.state());
        assertTrue(timers.isEmpty());
        assertEquals(PresentationContinuation.Step.FAILED, owner.start(new Lease(), () -> true).advance());
    }

    @Test public void gpuOwnerTimeoutRetainsUnprovenResourceWithoutClaimingClosed() {
        var backend = new Backend();
        backend.closeStatus = VulkanSurfaceSession.BUSY;
        var time = new java.util.concurrent.atomic.AtomicLong();
        var timers = new java.util.ArrayDeque<Runnable>();
        var owner = new VulkanOutputOwner(backend, CROP, 80, Runnable::run,
                (delay, wake) -> timers.add(wake), time::get);
        owner.retire();
        time.set(2_000_000_000L);
        timers.remove().run();
        assertEquals(VulkanOutputOwner.State.BLOCKED, owner.state());
        assertEquals(List.of("retire", "close", "close"), backend.calls);
        owner.retire();
        assertTrue(timers.isEmpty());
        assertEquals(PresentationContinuation.Step.FAILED, owner.start(new Lease(), () -> true).advance());
    }

    @Test public void gpuOwnerWorkerRejectionNeverCallsNativeAndDropsBorrowedLease() {
        var backend = new Backend();
        var owner = new VulkanOutputOwner(backend, CROP, 80, work -> {
            throw new java.util.concurrent.RejectedExecutionException();
        }, (delay, wake) -> { }, () -> 0);
        var lease = new Lease();
        var continuation = owner.start(lease, () -> true);
        assertEquals(PresentationContinuation.Step.PROGRESS, continuation.advance());
        continuation.abandon();
        assertEquals(VulkanOutputOwner.State.BLOCKED, owner.state());
        assertEquals(List.of("plan"), backend.calls);
        assertEquals(PresentationContinuation.Step.FAILED, continuation.advance());
        assertTrue(lease.finishes.isEmpty());
    }

    @Test public void gpuOwnerRejectsForeignWorkerAndBlockedDriver() throws Exception {
        var backend = new Backend();
        var work = new java.util.ArrayDeque<Runnable>();
        var owner = new VulkanOutputOwner(backend, CROP, 80, work::add, (delay, wake) -> { }, () -> 0);
        owner.retire();
        var task = new java.util.concurrent.FutureTask<>(work.remove(), null);
        new Thread(task).start();
        task.get(5, java.util.concurrent.TimeUnit.SECONDS);
        assertEquals(VulkanOutputOwner.State.BLOCKED, owner.state());
        assertTrue(backend.calls.isEmpty());
        backend.closeStatus = VulkanSurfaceSession.BLOCKED;
        var blocked = new VulkanOutputOwner(backend, CROP, 80, Runnable::run, (delay, wake) -> { }, () -> 0);
        blocked.retire();
        assertEquals(VulkanOutputOwner.State.BLOCKED, blocked.state());
        assertEquals(List.of("retire", "close"), backend.calls);
    }

    @Test public void gpuOwnerRejectedTimerRetainsNativeReservation() {
        var backend = new Backend();
        backend.closeStatus = VulkanSurfaceSession.BUSY;
        var owner = new VulkanOutputOwner(backend, CROP, 80, Runnable::run, (delay, wake) -> {
            throw new java.util.concurrent.RejectedExecutionException();
        }, () -> 0);
        owner.retire();
        assertEquals(VulkanOutputOwner.State.BLOCKED, owner.state());
        assertEquals(List.of("retire", "close"), backend.calls);
    }

    @Test public void timedFlightSeparatesHostCallsBusyWakeAndNoChange() {
        var backend = new Backend();
        backend.busyUpload = 1;
        backend.busyPresent = 1;
        var clock = new java.util.concurrent.atomic.AtomicLong();
        var pump = new VulkanLeasePump(backend, CROP, 32, () -> clock.addAndGet(100));
        var seed = new Lease();
        assertTrue(pump.start(seed));
        for (int i = 0; i < 10; i++) pump.advance(() -> true);
        assertEquals(2, seed.timing[GpuPresentationTiming.BUSY_COUNT]);
        assertEquals(200, seed.timing[GpuPresentationTiming.BUSY_GAP]);
        assertEquals(3, seed.timing[GpuPresentationTiming.CHUNKS]);
        assertEquals(400, seed.timing[GpuPresentationTiming.UPLOAD]);
        assertEquals(200, seed.timing[GpuPresentationTiming.PRESENT]);
        assertEquals(2_000, seed.timing[GpuPresentationTiming.ELAPSED]);
        assertEquals(2, seed.timing[GpuPresentationTiming.KIND]);
        backend.kind = 0;
        var unchanged = new Lease();
        assertTrue(pump.start(unchanged));
        pump.advance(() -> true);
        assertEquals(VulkanLeasePump.Result.UNCHANGED, pump.advance(() -> true));
        assertEquals(0, unchanged.timing[GpuPresentationTiming.CHUNKS]);
        assertEquals(0, unchanged.timing[GpuPresentationTiming.BUSY_COUNT]);
        assertEquals(0, unchanged.timing[GpuPresentationTiming.UPLOAD]);
        assertEquals(400, unchanged.timing[GpuPresentationTiming.ELAPSED]);
        assertEquals(3, seed.timing[GpuPresentationTiming.CHUNKS]);
    }

    @Test public void failedProofDoesNotPublishSuccessfulTiming() {
        var backend = new Backend();
        backend.kind = 0;
        backend.ack = false;
        var pump = new VulkanLeasePump(backend, CROP, 32);
        var lease = new Lease();
        assertTrue(pump.start(lease));
        pump.advance(() -> true);
        assertEquals(VulkanLeasePump.Result.FAILED, pump.advance(() -> true));
        assertTrue(lease.timing == null);
    }

    @Test public void allocationIsReportedOnceForTheOwnerNotEveryFrame() {
        var backend = new Backend();
        backend.kind = 0;
        var pump = new VulkanLeasePump(backend, CROP, 32);
        var first = new Lease();
        assertTrue(pump.start(first));
        pump.advance(() -> true);
        assertEquals(VulkanLeasePump.Result.UNCHANGED, pump.advance(() -> true));
        org.junit.Assert.assertArrayEquals(new long[]{128, 64, 32, 44}, first.allocation);
        var next = new Lease();
        assertTrue(pump.start(next));
        pump.advance(() -> true);
        assertEquals(VulkanLeasePump.Result.UNCHANGED, pump.advance(() -> true));
        assertEquals(1, backend.statsCalls);
        assertTrue(next.allocation == null);
    }
}
