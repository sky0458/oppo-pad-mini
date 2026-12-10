package io.github.externalvnc.service;

import io.github.externalvnc.common.AuthMode;
import io.github.externalvnc.common.BusinessException;
import io.github.externalvnc.common.DesktopEvents;
import io.github.externalvnc.common.FrameRegion;
import io.github.externalvnc.common.LogLevel;
import io.github.externalvnc.common.OperationIdentity;
import io.github.externalvnc.common.OperationIdentity.OperationType;
import io.github.externalvnc.repo.manager.rfb.FramebufferState;
import io.github.externalvnc.repo.manager.rfb.RfbClient;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.Test;
import static org.junit.Assert.*;

/** Deterministic tests for L2 local complete-frame snapshot recovery (UT-13, UT-14, UT-15). */
public class LocalSnapshotRecoveryTest {
    @Test public void ut13ConcurrentFramebufferWritesAndSnapshotsNeverTearOrExposeLiveBuffer() throws Exception {
        FramebufferState state = new FramebufferState();
        state.resize(64, 32);
        state.lock();
        try {
            Arrays.fill(state.pixels(), 0xff102030);
            state.markValid(0, 0, 64, 32);
        } finally {
            state.unlock();
        }

        // Tainted or incomplete state must never yield a snapshot.
        state.lock();
        try {
            state.markTainted();
            assertNull(state.snapshotFullLocked());
        } finally {
            state.unlock();
        }
        state.resize(64, 32);
        assertNull(state.trySnapshotFull(50)); // Incomplete coverage.

        state.lock();
        try {
            Arrays.fill(state.pixels(), 0xff010101);
            state.markValid(0, 0, 64, 32);
        } finally {
            state.unlock();
        }

        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch writerDone = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<?> writer = pool.submit(() -> {
                started.countDown();
                for (int frame = 1; frame <= 80; frame++) {
                    int color = 0xff000000 | (frame << 16) | (frame << 8) | frame;
                    state.lock();
                    try {
                        Arrays.fill(state.pixels(), color);
                        state.nextSequence();
                    } finally {
                        state.unlock();
                    }
                }
                writerDone.countDown();
            });
            assertTrue(started.await(2, TimeUnit.SECONDS));
            int snapshotsTaken = 0;
            long prevSeq = 0;
            while (writerDone.getCount() > 0 || snapshotsTaken < 10) {
                FramebufferState.FullSnapshot snap = state.trySnapshotFull(50);
                if (snap == null) continue;
                snapshotsTaken++;
                assertTrue("Snapshot sequences must strictly increase", snap.sequence() > prevSeq);
                prevSeq = snap.sequence();
                // Every pixel in a single snapshot must be uniform (zero torn reads between uniform fills).
                int first = snap.pixels()[0];
                for (int px : snap.pixels()) {
                    assertEquals("Torn framebuffer read detected", first, px);
                }
                // Mutating returned snapshot must never mutate FramebufferState's internal buffer.
                snap.pixels()[0] = 0xdeadbeef;
                assertNotEquals(0xdeadbeef, state.pixels()[0]);
                if (snapshotsTaken >= 25 && writerDone.getCount() == 0) break;
            }
            writer.get(5, TimeUnit.SECONDS);
            assertTrue(snapshotsTaken >= 10);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test public void ut14LocalSnapshotAndSubsequentDeltaMaintainStrictSequenceOrderOnQuietAndActiveTcp()
            throws Exception {
        ExecutorService threads = Executors.newFixedThreadPool(2);
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            CountDownLatch sendDelta = new CountDownLatch(1);
            AtomicInteger fullRequests = new AtomicInteger();
            Future<?> peer = threads.submit(() -> {
                try (Socket s = server.accept()) {
                    s.setSoTimeout(5000);
                    var in = new DataInputStream(new BufferedInputStream(s.getInputStream()));
                    var out = new DataOutputStream(new BufferedOutputStream(s.getOutputStream()));
                    out.writeBytes("RFB 003.889\n");
                    out.flush();
                    in.readFully(new byte[12]);
                    out.writeByte(1); out.writeByte(1); out.flush();
                    assertEquals(1, in.readUnsignedByte());
                    out.writeInt(0); out.flush();
                    assertEquals(1, in.readUnsignedByte());
                    out.writeShort(4); out.writeShort(2); out.write(new byte[16]);
                    out.writeInt(3); out.writeBytes("Mac"); out.flush();
                    in.readFully(new byte[20]); // SetPixelFormat
                    assertEquals(2, in.readUnsignedByte());
                    in.readUnsignedByte();
                    int encCount = in.readUnsignedShort();
                    for (int i = 0; i < encCount; i++) in.readInt();

                    // Initial Apple full request + subscription.
                    assertEquals(3, in.readUnsignedByte());
                    assertEquals(0, in.readUnsignedByte());
                    in.readFully(new byte[8]);
                    assertEquals(0x09, in.readUnsignedByte());
                    in.readFully(new byte[15]);
                    fullRequests.incrementAndGet();

                    // Send initial full 4x2 red frame.
                    out.writeByte(0); out.writeByte(0); out.writeShort(1);
                    out.writeShort(0); out.writeShort(0); out.writeShort(4); out.writeShort(2); out.writeInt(0);
                    for (int i = 0; i < 8; i++) { out.writeByte(0x00); out.writeByte(0xf8); }
                    out.flush();

                    // Stay completely silent while client executes L2 local snapshot!
                    assertTrue(sendDelta.await(5, TimeUnit.SECONDS));

                    // Send a 1x1 green delta at (0,0).
                    out.writeByte(0); out.writeByte(0); out.writeShort(1);
                    out.writeShort(0); out.writeShort(0); out.writeShort(1); out.writeShort(1); out.writeInt(0);
                    out.writeByte(0xe0); out.writeByte(0x07);
                    out.flush();
                    while (in.read() != -1) { }
                    return null;
                }
            });

            record Event(long gen, long seq, boolean full, int pixel0) { }
            BlockingQueue<Event> frames = new LinkedBlockingQueue<>();
            try (RfbClient client = new RfbClient("127.0.0.1", server.getLocalPort(), "", "",
                    AuthMode.AUTO, new DesktopEvents() {
                @Override public boolean usesFrameRegions() { return true; }
                @Override public void onConnected(String n, int w, int h) { }
                @Override public void onFrame(int w, int h, int[] px) { }
                @Override public void onValidatedFrame(long gen, long seq, int w, int h,
                                                       List<FrameRegion> regions, int[] pixels) {
                    int px0 = regions == null ? pixels[0] : regions.get(0).argb[0];
                    frames.add(new Event(gen, seq, regions == null, px0));
                }
                @Override public void onError(BusinessException e) { fail("Unexpected error: " + e); }
                @Override public void onDisconnected() { }
                @Override public void onDiagnostic(LogLevel l, String m) { }
            })) {
                Future<?> run = threads.submit(client::runBlocking);
                try {
                    Event initial = frames.poll(5, TimeUnit.SECONDS);
                    assertNotNull(initial);
                    assertTrue(initial.full());
                    assertEquals(0xffff0000, initial.pixel0());

                    // Trigger L2 local snapshot while TCP is completely quiet (Reader blocked in readUnsignedByte).
                    assertTrue(client.requestLocalFrameSnapshot());
                    Event snap = frames.poll(2, TimeUnit.SECONDS);
                    assertNotNull("L2 local snapshot must succeed on quiet TCP without remote refresh", snap);
                    assertEquals(initial.gen(), snap.gen());
                    assertTrue(snap.seq() > initial.seq());
                    assertTrue(snap.full());
                    assertEquals(0xffff0000, snap.pixel0());
                    // Zero extra remote full refresh sent!
                    assertEquals(1, fullRequests.get());

                    // Subsequent incremental delta must receive strictly greater sequence.
                    sendDelta.countDown();
                    Event delta = frames.poll(5, TimeUnit.SECONDS);
                    assertNotNull(delta);
                    assertEquals(snap.gen(), delta.gen());
                    assertTrue(delta.seq() > snap.seq());
                    assertFalse(delta.full());
                    assertEquals(0xff00ff00, delta.pixel0());
                } finally {
                    client.close();
                    run.get(5, TimeUnit.SECONDS);
                }
            }
            peer.get(5, TimeUnit.SECONDS);
        } finally {
            threads.shutdownNow();
        }
    }

    @Test public void ut15SnapshotCoordinatorCoalescesDuplicatesAndEnforcesBoundedTimeout() {
        record Job(long deadline, Runnable task) { }
        AtomicLong clock = new AtomicLong(1_000L);
        ArrayDeque<Job> jobs = new ArrayDeque<>();
        SessionService.DelayScheduler scheduler = (delayMs, task) -> {
            Job j = new Job(clock.get() + delayMs, task);
            jobs.add(j);
            return () -> jobs.remove(j);
        };
        FrameSnapshotCoordinator coordinator = new FrameSnapshotCoordinator(Runnable::run, scheduler, 4_000L);

        AtomicInteger triggers = new AtomicInteger();
        AtomicInteger timeouts = new AtomicInteger();
        AtomicInteger unavailable = new AtomicInteger();
        FrameSnapshotCoordinator.Callback cb = new FrameSnapshotCoordinator.Callback() {
            @Override public void onUnavailable(long epoch, long generation) { unavailable.incrementAndGet(); }
            @Override public void onTimedOut(long epoch, long generation) { timeouts.incrementAndGet(); }
        };

        // Coalescing duplicate requests for the same (epoch, generation).
        assertTrue(coordinator.request(2L, 1L, () -> { triggers.incrementAndGet(); return true; }, cb));
        assertTrue(coordinator.request(2L, 1L, () -> { triggers.incrementAndGet(); return true; }, cb));
        assertTrue(coordinator.isInFlight());
        assertEquals(1, triggers.get());

        // Timeout fires cleanly at 4000ms and clears single-flight state.
        clock.addAndGet(4_000L);
        List<Job> due = new ArrayList<>(jobs);
        for (Job j : due) if (jobs.remove(j)) j.task().run();
        assertEquals(1, timeouts.get());
        assertFalse(coordinator.isInFlight());

        // Immediate unavailable signal cancels timeout and reports unavailable.
        assertTrue(coordinator.request(2L, 1L, () -> false, cb));
        assertEquals(1, unavailable.get());
        assertFalse(coordinator.isInFlight());
        assertTrue(jobs.isEmpty());

        // Successful delivery cancels pending timeout.
        assertTrue(coordinator.request(2L, 2L, () -> true, cb));
        assertTrue(coordinator.markDelivered(2L, 2L));
        assertFalse(coordinator.isInFlight());
        assertTrue(jobs.isEmpty());
    }

    @Test public void outputRebindRetiresQueuedSnapshotAndRejectsItsLateDeliveryAndTimeout() {
        ArrayDeque<Runnable> worker = new ArrayDeque<>(), timeouts = new ArrayDeque<>();
        var coordinator = new FrameSnapshotCoordinator(worker::add, (delay, task) -> {
            timeouts.add(task);
            return () -> { };
        });
        var pad = OperationIdentity.of(1, 2, 2, 0, 3, 1, OperationType.FRAME_RECOVERY_L2);
        var hdmi = OperationIdentity.of(1, 2, 2, 0, 4, 2, OperationType.FRAME_RECOVERY_L2);
        AtomicInteger accepted = new AtomicInteger();
        assertTrue(coordinator.request(pad, () -> {
            throw new AssertionError("Retired snapshot must never reach the framebuffer");
        }, null));
        assertTrue(coordinator.request(hdmi, () -> accepted.incrementAndGet() > 0, null));
        worker.remove().run();
        timeouts.remove().run();
        assertTrue(coordinator.isInFlight());
        assertFalse(coordinator.markDelivered(2, 2, pad));
        assertFalse(coordinator.markDelivered(2, 2, null));
        assertFalse(coordinator.markDelivered(3, 2, hdmi));
        assertFalse(coordinator.markDelivered(2, 3, hdmi));
        worker.remove().run();
        assertEquals(1, accepted.get());
        assertTrue(coordinator.markDelivered(2, 2, hdmi));
        timeouts.remove().run();
        assertFalse(coordinator.isInFlight());

        assertTrue(coordinator.request(3, 1, () -> { throw new IllegalStateException("decode closed"); }, null));
        worker.remove().run();
        assertFalse(coordinator.isInFlight());
        assertTrue(coordinator.request(3, 2, () -> true, null));
        timeouts.remove().run();
        assertTrue(coordinator.isInFlight());
        timeouts.remove().run();
        assertFalse(coordinator.isInFlight());
        worker.remove().run();
    }

    @Test public void failureReturningAfterANewTransportSnapshotCannotCancelIt() {
        ArrayDeque<Runnable> workers = new ArrayDeque<>();
        var coordinator = new FrameSnapshotCoordinator(workers::add, (delay, task) -> () -> { });
        var original = OperationIdentity.of(1, 2, 3, 0, 4, 1, OperationType.FRAME_RECOVERY_L2);
        var resized = OperationIdentity.of(1, 2, 4, 0, 4, 2, OperationType.FRAME_RECOVERY_L2);
        var reconnected = OperationIdentity.of(1, 3, 1, 0, 5, 3, OperationType.FRAME_RECOVERY_L2);
        AtomicInteger unavailable = new AtomicInteger();
        var callback = new FrameSnapshotCoordinator.Callback() {
            @Override public void onUnavailable(long epoch, long generation) { unavailable.incrementAndGet(); }
            @Override public void onTimedOut(long epoch, long generation) { throw new AssertionError(); }
        };
        assertTrue(coordinator.request(original, () -> {
            assertTrue(coordinator.request(resized, () -> { throw new AssertionError("retired resize"); }, callback));
            assertTrue(coordinator.request(reconnected, () -> true, callback));
            return false;
        }, callback));
        workers.remove().run();
        assertTrue(coordinator.isInFlight());
        assertEquals(0, unavailable.get());
        assertFalse(coordinator.markDelivered(2, 3, original));
        workers.remove().run();
        workers.remove().run();
        assertTrue(coordinator.markDelivered(3, 1, reconnected));
    }
}
