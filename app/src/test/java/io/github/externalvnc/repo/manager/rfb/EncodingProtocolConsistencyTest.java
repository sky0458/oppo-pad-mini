package io.github.externalvnc.repo.manager.rfb;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import io.github.externalvnc.common.AuthMode;
import io.github.externalvnc.common.BusinessException;
import io.github.externalvnc.common.DesktopEvents;
import io.github.externalvnc.common.EncodingCapabilities;
import io.github.externalvnc.common.EncodingMode;
import io.github.externalvnc.common.EncodingSwitchEvent;
import io.github.externalvnc.common.EncodingSwitchEvent.Phase;
import io.github.externalvnc.common.FrameMetadata;
import io.github.externalvnc.common.FrameRegion;
import io.github.externalvnc.common.LogLevel;
import io.github.externalvnc.common.OperationIdentity;
import io.github.externalvnc.common.OperationIdentity.OperationType;
import io.github.externalvnc.common.RefreshReason;
import io.github.externalvnc.repo.manager.rfb.codec.EncodingId;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.Deflater;
import org.junit.Test;

/**
 * Protocol regression tests for FR-02 / BUG-02:
 * - RT-04: Delayed historical encoding rectangles arriving after switch commit or rollback still
 *   decode cleanly without tainting the framebuffer or resetting continuous Inflater streams.
 * - RT-05: Unadvertised encodings and failed encodings are always strictly rejected.
 */
public class EncodingProtocolConsistencyTest {
    private static final List<Integer> COMPAT = Arrays.asList(6, 1, 0, -223, -308);
    private static final List<Integer> ZRLE = Arrays.asList(16, 6, 1, 0, -223, -308);
    private static final List<Integer> MVS = Arrays.asList(1011, 1002, 16, 6, 1, 0, -223, -308, 1101, 1105);

    @Test public void rt04_historicalEncodingAllowedAfterCommitAndRollbackWhileFailedAndUnadvertisedRejected() {
        EncodingCapabilities initial = new EncodingCapabilities(
                EncodingMode.ARD_MVS_PREFERRED, EncodingMode.ARD_MVS_PREFERRED, true, "RGB565",
                new LinkedHashSet<>(Arrays.asList(0, 1, 6, 16, 1002, 1011)),
                MVS, Collections.emptySet(), Collections.emptySet(), Collections.emptySet(),
                0, EncodingCapabilities.FallbackReason.NONE);

        // Before wire flush: requested target must NOT mutate effectiveMode or advertised
        EncodingCapabilities requested = initial.withRuntimeSwitchRequested(EncodingMode.ZRLE_PREFERRED);
        assertEquals(EncodingMode.ARD_MVS_PREFERRED, requested.effectiveMode());
        assertEquals(EncodingMode.ZRLE_PREFERRED, requested.pendingTargetMode());
        assertEquals(MVS, requested.advertised());

        // Flushed MVS -> ZRLE -> committed
        EncodingCapabilities flushed = requested.withRuntimeSwitchFlushed(EncodingMode.ZRLE_PREFERRED, ZRLE);
        assertEquals(EncodingMode.ARD_MVS_PREFERRED, flushed.effectiveMode());
        EncodingCapabilities committed = flushed.withRuntimeSwitchCommitted(EncodingId.ZRLE);
        assertEquals(EncodingMode.ZRLE_PREFERRED, committed.effectiveMode());
        assertNull(committed.pendingTargetMode());
        assertTrue("Delayed historical MVS must still decode cleanly after MVS->ZRLE commit",
                committed.isAllowedEncoding(EncodingId.ARD_MVS));
        assertTrue("Historical ARD Thousands must still decode cleanly",
                committed.isAllowedEncoding(EncodingId.ARD_THOUSANDS));

        // Now rollback ZRLE -> COMPATIBLE after flushing: delayed ZRLE still allowed!
        EncodingCapabilities compatFlushed = committed.withRuntimeSwitchFlushed(EncodingMode.COMPATIBLE, COMPAT);
        EncodingCapabilities rolledBack = compatFlushed.withRuntimeSwitchRolledBack(EncodingMode.ZRLE_PREFERRED, ZRLE);
        assertEquals(EncodingMode.ZRLE_PREFERRED, rolledBack.effectiveMode());
        assertTrue("Delayed historical MVS still allowed after subsequent rollback",
                rolledBack.isAllowedEncoding(EncodingId.ARD_MVS));
        assertTrue("Delayed ZRLE still allowed after rollback",
                rolledBack.isAllowedEncoding(EncodingId.ZRLE));

        // Failure on MVS immediately blocks MVS even though it was historically advertised
        EncodingCapabilities failedMvs = rolledBack.withVerificationLevel(
                EncodingId.ARD_MVS, EncodingCapabilities.VerificationLevel.FAILED);
        assertFalse("Failed encoding must never remain allowed",
                failedMvs.isAllowedEncoding(EncodingId.ARD_MVS));
    }

    @Test public void rt05_neverAdvertisedEncodingRejectedAcrossMultipleSwitches() {
        EncodingCapabilities initial = new EncodingCapabilities(
                EncodingMode.COMPATIBLE, EncodingMode.COMPATIBLE, true, "RGB565",
                new LinkedHashSet<>(Arrays.asList(0, 1, 6, 16, 1002, 1011)),
                COMPAT, Collections.emptySet(), Collections.emptySet(), Collections.emptySet(),
                0, EncodingCapabilities.FallbackReason.NONE);

        EncodingCapabilities committed = initial
                .withRuntimeSwitchFlushed(EncodingMode.ZRLE_PREFERRED, ZRLE)
                .withRuntimeSwitchCommitted(EncodingId.ZRLE)
                .withRuntimeSwitchFlushed(EncodingMode.COMPATIBLE, COMPAT)
                .withRuntimeSwitchCommitted(EncodingId.ZLIB);

        assertTrue(committed.isAllowedEncoding(EncodingId.ZLIB));
        assertTrue(committed.isAllowedEncoding(EncodingId.ZRLE));
        assertTrue(committed.isAllowedEncoding(EncodingId.RAW));
        assertFalse("Unadvertised ARD_MVS must ALWAYS be rejected",
                committed.isAllowedEncoding(EncodingId.ARD_MVS));
        assertFalse("Unadvertised ARD_THOUSANDS must ALWAYS be rejected",
                committed.isAllowedEncoding(EncodingId.ARD_THOUSANDS));
    }

    @Test public void rt04_loopbackDelayedHistoricalZrleAfterCommitDecodesCleanlyWithContinuousInflater()
            throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch gotSecondSetEncodings = new CountDownLatch(1);
        CountDownLatch gotCommit = new CountDownLatch(1);
        AtomicInteger frames = new AtomicInteger();
        AtomicInteger lastPixel = new AtomicInteger();
        AtomicReference<BusinessException> clientError = new AtomicReference<>();
        AtomicReference<EncodingCapabilities> capsRef = new AtomicReference<>();

        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            Future<?> srv = pool.submit(() -> {
                Deflater zlibDef = new Deflater();
                Deflater zrleDef = new Deflater();
                try (Socket s = server.accept()) {
                    s.setSoTimeout(5000);
                    DataInputStream in = new DataInputStream(new BufferedInputStream(s.getInputStream()));
                    DataOutputStream out = new DataOutputStream(new BufferedOutputStream(s.getOutputStream()));
                    handshake(in, out, 16, 16);
                    // Wait for initial request -> send ZRLE frame #1 (red)
                    while (in.readUnsignedByte() != 3) {
                        // skip any extra packets
                    }
                    in.readFully(new byte[9]);
                    sendZrleSolidFrame(out, zrleDef, 16, 16, 0xf800);

                    // Wait for runtime SetEncodings(COMPATIBLE: Zlib, CopyRect, Raw — NO ZRLE!)
                    while (true) {
                        int type = in.read();
                        if (type == -1) break;
                        if (type == 2) {
                            in.readUnsignedByte();
                            int count = in.readUnsignedShort();
                            for (int i = 0; i < count; i++) in.readInt();
                            gotSecondSetEncodings.countDown();
                            // Send target Zlib frame #2 (green) -> client commits COMPATIBLE!
                            sendZlibFrame(out, zlibDef, 16, 16, 0x07e0);
                            assertTrue(gotCommit.await(4, TimeUnit.SECONDS));
                            // AFTER switch committed, send a delayed in-flight historical ZRLE frame #3 (blue)
                            // using the SAME continuous zrleDef! Must decode cleanly with zero taint/disconnect!
                            sendZrleSolidFrame(out, zrleDef, 16, 16, 0x001f);
                            // And follow with continuous Zlib frame #4 (white) to verify both Inflaters intact!
                            sendZlibFrame(out, zlibDef, 16, 16, 0xffff);
                        } else if (type == 3) {
                            in.readFully(new byte[9]);
                        }
                    }
                } catch (Exception ignored) {
                } finally {
                    zlibDef.end();
                    zrleDef.end();
                }
            });

            AtomicReference<RfbClient> clientRef = new AtomicReference<>();
            RfbClient client = new RfbClient("127.0.0.1", server.getLocalPort(), "", "", AuthMode.AUTO,
                    new DesktopEvents() {
                        @Override public void onConnected(String d, int w, int h) { }
                        @Override public void onEncodingCapabilities(EncodingCapabilities c) { capsRef.set(c); }
                        @Override public void onEncodingSwitchState(long tok, long gen, String st,
                                                                    boolean eff, boolean ign, String r) {
                            if ("EFFECTIVE".equals(st) && eff) gotCommit.countDown();
                        }
                        @Override public void onFrame(int w, int h, int[] px) {
                            lastPixel.set(px[0]);
                            int n = frames.incrementAndGet();
                            RfbClient c = clientRef.get();
                            if (c != null) c.notifyFrameAppliedForEncodingSwitch(1L, n);
                        }
                        @Override public void onError(BusinessException e) { clientError.set(e); }
                        @Override public void onDisconnected() { }
                        @Override public void onDiagnostic(LogLevel l, String m) { }
                    }, new TcpDialer(null), experiment -> true);
            clientRef.set(client);
            client.setEncodingMode(EncodingMode.ZRLE_PREFERRED);
            Future<?> cli = pool.submit(client::runBlocking);

            waitUntil(() -> frames.get() >= 1 && lastPixel.get() == 0xffff0000, 4000);
            assertTrue(client.requestRuntimeEncodingSwitch(EncodingMode.COMPATIBLE, true, 55L));
            assertTrue(gotSecondSetEncodings.await(4, TimeUnit.SECONDS));
            assertTrue("Switch to COMPATIBLE should commit", gotCommit.await(4, TimeUnit.SECONDS));

            // Wait for delayed historical ZRLE frame #3 AND subsequent continuous Zlib frame #4!
            waitUntil(() -> frames.get() >= 4 && lastPixel.get() == 0xffffffff, 4000);
            assertNull("Delayed historical ZRLE after commit must NOT cause error/disconnect", clientError.get());
            assertNotNull(capsRef.get());
            assertEquals(EncodingMode.COMPATIBLE, capsRef.get().effectiveMode());
            assertTrue(capsRef.get().historicallyAdvertised().contains(EncodingId.ZRLE));

            client.close();
            cli.get(3, TimeUnit.SECONDS);
            srv.get(3, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test public void rt31AndRt43AndRt51_cancelClaimedWriterBeforeBytesRequiresAnOrderedRollback() throws Exception {
        try (Wire wire = new Wire(true, false, 0)) {
            wire.startSwitch();
            wire.awaitPhase(Phase.SENDING);
            wire.client.cancelRuntimeEncodingSwitch(71L, "frame recovery");
            wire.awaitPhase(Phase.CANCEL_PENDING);
            assertEquals(COMPAT, wire.capabilities.get().advertised());
            assertTrue(wire.capabilities.get().isAllowedEncoding(EncodingId.ZRLE));
            OperationIdentity recovery = OperationIdentity.of(1L, 1L, 1L, 0L, 0L, 1L,
                    OperationType.FRAME_RECOVERY_L3);
            assertTrue(wire.client.requestRefresh(RefreshReason.RENDER_RECOVERY, recovery));
            wire.client.cancelPendingRefresh(recovery);
            wire.resume.countDown();

            assertEquals(ZRLE, wire.setEncodings());
            assertEquals(COMPAT, wire.setEncodings());
            wire.awaitPhase(Phase.ROLLBACK_VERIFYING);
            assertEquals(COMPAT, wire.capabilities.get().advertised());
            assertFalse(wire.capabilities.get().policyConfirmed());
            assertTrue(wire.client.sendKey(0x61, true).accepted());
            assertEquals(4, wire.nextMessage(4));
            assertEquals(0, wire.additionalFullRequests);
        }
    }

    @Test public void rt32_partialSetEncodingsTerminatesTransportWithSpecificFailure() throws Exception {
        try (Wire wire = new Wire(false, false, 2)) {
            wire.startSwitch();
            wire.nextMessage(2);
            assertEquals(6, wire.in.readAllBytes().length);
            wire.awaitPhase(Phase.SEND_OUTCOME_UNKNOWN);
            wire.awaitDisconnected();
            assertEquals(BusinessException.Code.ENCODING_SWITCH_UNCERTAIN, wire.failure.get().code());
            assertNull(wire.failure.get().encodingFailure());
            assertFalse(wire.client.sendKey(0x61, true).accepted());
        }
    }

    @Test public void rt33AndRt35AndRt36_cancelAfterBytesDoesNotLoseConcurrentReaderObservations() throws Exception {
        try (Wire wire = new Wire(false, true, 0)) {
            wire.startSwitch();
            assertEquals(ZRLE, wire.setEncodings());
            assertTrue(wire.bufferWritten.await(4, TimeUnit.SECONDS));
            wire.client.cancelRuntimeEncodingSwitch(71L, "quality changed");
            wire.awaitPhase(Phase.CANCEL_PENDING);
            sendZrleSolidFrame(wire.out, wire.zrle, 16, 16, 0x001f);
            assertEquals(Integer.valueOf(0xff0000ff), wire.pixels.poll(4, TimeUnit.SECONDS));
            assertTrue(wire.capabilities.get().observed().contains(EncodingId.ZRLE));
            assertEquals(COMPAT, wire.capabilities.get().advertised());
            assertEquals(EncodingMode.COMPATIBLE, wire.capabilities.get().effectiveMode());
            wire.resume.countDown();

            assertEquals(COMPAT, wire.setEncodings());
            wire.awaitPhase(Phase.ROLLBACK_VERIFYING);
            assertTrue(wire.capabilities.get().historicallyAdvertised().contains(EncodingId.ZRLE));
            assertTrue(wire.capabilities.get().observed().contains(EncodingId.ZRLE));
            assertEquals(EncodingCapabilities.VerificationLevel.SESSION_OBSERVED,
                    wire.capabilities.get().verificationLevel(EncodingId.ZRLE));
            sendZrleSolidFrame(wire.out, wire.zrle, 16, 16, 0x07e0);
            assertEquals(Integer.valueOf(0xff00ff00), wire.pixels.poll(4, TimeUnit.SECONDS));
            sendZlibFrame(wire.out, wire.zlib, 16, 16, 0xffff);
            assertEquals(Integer.valueOf(0xffffffff), wire.pixels.poll(4, TimeUnit.SECONDS));
            assertNull(wire.failure.get());
        }
    }

    @Test public void rt34_writerTimeoutClosesSocketBeforeDelayedSendResumes() throws Exception {
        try (Wire wire = new Wire(true, false, 0)) {
            wire.startSwitch();
            wire.awaitPhase(Phase.SENDING);
            wire.expireSwitch();
            wire.awaitPhase(Phase.SEND_OUTCOME_UNKNOWN);
            wire.resume.countDown();
            assertEquals(-1, wire.nextMessage(2));
            wire.awaitDisconnected();
            assertEquals(BusinessException.Code.ENCODING_SWITCH_UNCERTAIN, wire.failure.get().code());
        }
    }

    @Test public void rt38_partialRollbackAlsoTerminatesTransport() throws Exception {
        try (Wire wire = new Wire(false, false, 3)) {
            wire.startSwitch();
            assertEquals(ZRLE, wire.setEncodings());
            wire.awaitPhase(Phase.WAITING_TARGET_PIXELS);
            wire.client.cancelRuntimeEncodingSwitch(71L, "cancel");
            wire.nextMessage(2);
            assertEquals(6, wire.in.readAllBytes().length);
            wire.awaitPhase(Phase.ROLLBACK_FAILED);
            wire.awaitDisconnected();
            assertEquals(BusinessException.Code.ENCODING_SWITCH_UNCERTAIN, wire.failure.get().code());
        }
    }

    @Test public void rt39AndRt40_unconfirmedRollbackFreezesEncodingAndPreservesInput() throws Exception {
        try (Wire wire = new Wire(false, false, 0)) {
            wire.startSwitch();
            assertEquals(ZRLE, wire.setEncodings());
            wire.awaitPhase(Phase.WAITING_TARGET_PIXELS);
            wire.client.cancelRuntimeEncodingSwitch(71L, "cancel");
            assertEquals(COMPAT, wire.setEncodings());
            wire.awaitPhase(Phase.ROLLBACK_VERIFYING);
            assertFalse(wire.client.requestRuntimeEncodingSwitch(EncodingMode.ZRLE_PREFERRED, true, 72L));
            wire.expireSwitch();
            wire.awaitPhase(Phase.ROLLBACK_UNCONFIRMED);
            assertFalse(wire.client.requestRuntimeEncodingSwitch(EncodingMode.ZRLE_PREFERRED, true, 72L));
            assertFalse(wire.capabilities.get().policyConfirmed());
            assertTrue(wire.capabilities.get().isAllowedEncoding(EncodingId.ZRLE));
            assertTrue(wire.client.sendKey(0x61, true).accepted());
            assertEquals(4, wire.nextMessage(4));
            assertEquals(1, wire.in.readUnsignedByte());
            assertEquals(0, wire.in.readUnsignedShort());
            assertEquals(0x61, wire.in.readInt());
            assertNull(wire.failure.get());
        }
    }

    @Test public void localSnapshotAndUnrelatedPixelsCannotConfirmEncodingSwitch() throws Exception {
        try (Wire wire = new Wire(false, true, 0)) {
            wire.startSwitch();
            assertEquals(ZRLE, wire.setEncodings());
            assertTrue(wire.bufferWritten.await(4, TimeUnit.SECONDS));
            sendZrleSolidFrame(wire.out, wire.zrle, 16, 16, 0x001f);
            var target = wire.metadata.poll(4, TimeUnit.SECONDS);
            assertNotNull(target);
            assertTrue(target.encodingObservationGeneration() > 0);

            sendZlibFrame(wire.out, wire.zlib, 16, 16, 0x07e0);
            var unrelated = wire.metadata.poll(4, TimeUnit.SECONDS);
            assertNotNull(unrelated);
            assertEquals(0, unrelated.encodingObservationGeneration());
            wire.apply(unrelated);
            wire.resume.countDown();
            wire.awaitPhase(Phase.WAITING_FRAME_APPLY);

            assertTrue(wire.client.requestLocalFrameSnapshot(1L));
            var snapshot = wire.metadata.poll(4, TimeUnit.SECONDS);
            assertNotNull(snapshot);
            assertFalse(snapshot.pixelUpdateObserved());
            assertEquals(0, snapshot.encodingObservationGeneration());
            wire.apply(snapshot);
            assertEquals(EncodingMode.COMPATIBLE, wire.capabilities.get().effectiveMode());
            wire.apply(target);
            wire.awaitPhase(Phase.EFFECTIVE);
            assertEquals(EncodingMode.ZRLE_PREFERRED, wire.capabilities.get().effectiveMode());
        }
    }

    /** The test owns the server socket. Gates stop the real Writer on known packet boundaries. */
    private static final class Wire implements AutoCloseable {
        final ExecutorService worker = Executors.newSingleThreadExecutor();
        final CountDownLatch resume = new CountDownLatch(1);
        final CountDownLatch bufferWritten = new CountDownLatch(1);
        final BlockingQueue<EncodingSwitchEvent> events = new LinkedBlockingQueue<>();
        final BlockingQueue<Integer> pixels = new LinkedBlockingQueue<>();
        final BlockingQueue<FrameMetadata> metadata = new LinkedBlockingQueue<>();
        final AtomicReference<EncodingCapabilities> capabilities = new AtomicReference<>();
        final AtomicReference<BusinessException> failure = new AtomicReference<>();
        final Deflater zlib = new Deflater(), zrle = new Deflater();
        final RfbClient client;
        final Future<?> running;
        final Socket peer;
        final DataInputStream in;
        final DataOutputStream out;
        int additionalFullRequests;

        Wire(boolean beforeWrite, boolean afterWrite, int partialPacket) throws Exception {
            try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
                server.setSoTimeout(4000);
                TcpDialer dialer = new TcpDialer(new TcpDialer.NetworkAccess() {
                    @Override public InetAddress[] resolve(String host) { return new InetAddress[]{server.getInetAddress()}; }
                    @Override public Socket openSocket(InetAddress address) { return gatedSocket(afterWrite, partialPacket); }
                });
                client = new RfbClient(server.getInetAddress().getHostAddress(), server.getLocalPort(), "", "",
                        AuthMode.AUTO, new DesktopEvents() {
                            @Override public void onConnected(String name, int w, int h) { }
                            @Override public void onDisconnected() { }
                            @Override public void onDiagnostic(LogLevel level, String message) { }
                            @Override public void onError(BusinessException error) { failure.set(error); }
                            @Override public OperationIdentity.SessionIdentity sessionIdentity() {
                                return new OperationIdentity.SessionIdentity(1L, 1L);
                            }
                            @Override public void onEncodingCapabilities(EncodingCapabilities next) { capabilities.set(next); }
                            @Override public void onFrame(int w, int h, int[] data) { pixels.add(data[0]); }
                            @Override public void onValidatedFrame(FrameMetadata frame, int w, int h,
                                                                    List<FrameRegion> regions, int[] data, boolean owned) {
                                metadata.add(frame);
                                onFrame(w, h, data);
                            }
                            @Override public void onEncodingSwitchEvent(EncodingSwitchEvent event) {
                                events.add(event);
                                if (beforeWrite && event.phase() == Phase.SENDING) awaitWriterRelease();
                            }
                        }, dialer, experiment -> true);
                client.setEncodingMode(EncodingMode.COMPATIBLE);
                running = worker.submit(client::runBlocking);
                peer = server.accept();
            }
            peer.setSoTimeout(4000);
            in = new DataInputStream(new BufferedInputStream(peer.getInputStream()));
            out = new DataOutputStream(new BufferedOutputStream(peer.getOutputStream()));
            try {
                handshake(in, out, 16, 16);
                assertEquals(3, nextMessage(3));
                in.readFully(new byte[9]);
                sendZlibFrame(out, zlib, 16, 16, 0xf800);
                assertEquals(Integer.valueOf(0xffff0000), pixels.poll(4, TimeUnit.SECONDS));
                assertNotNull(metadata.poll(4, TimeUnit.SECONDS));
            } catch (Exception | AssertionError fault) {
                close();
                throw fault;
            }
        }

        private Socket gatedSocket(boolean afterWrite, int partialPacket) {
            return new Socket() {
                @Override public OutputStream getOutputStream() throws IOException {
                    return new FilterOutputStream(super.getOutputStream()) {
                        int setEncodings;
                        @Override public void write(byte[] bytes, int offset, int length) throws IOException {
                            boolean encodingPacket = length >= 4 && bytes[offset] == 2 && bytes[offset + 1] == 0;
                            if (encodingPacket && ++setEncodings == partialPacket) {
                                out.write(bytes, offset, 7);
                                throw new IOException("test peer gets the first seven bytes");
                            }
                            out.write(bytes, offset, length);
                            if (encodingPacket && afterWrite && setEncodings == 2) {
                                bufferWritten.countDown();
                                awaitWriterRelease();
                            }
                        }
                    };
                }
            };
        }

        private void awaitWriterRelease() {
            try {
                assertTrue(resume.await(4, TimeUnit.SECONDS));
            } catch (InterruptedException stopped) {
                Thread.currentThread().interrupt();
            }
        }

        void startSwitch() { assertTrue(client.requestRuntimeEncodingSwitch(EncodingMode.ZRLE_PREFERRED, true, 71L)); }
        void apply(FrameMetadata frame) {
            client.notifyFrameAppliedForEncodingSwitch(frame.encodingObservationGeneration(),
                    frame.frameGeneration(), frame.frameSequence());
        }
        void expireSwitch() { client.checkEncodingSwitchTimeout(System.nanoTime() + TimeUnit.SECONDS.toNanos(16)); }
        void awaitDisconnected() throws Exception { running.get(4, TimeUnit.SECONDS); }

        void awaitPhase(Phase phase) throws Exception {
            long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
            EncodingSwitchEvent event;
            while ((event = events.poll(Math.max(0, until - System.nanoTime()), TimeUnit.NANOSECONDS)) != null) {
                assertEquals(71L, event.switchToken());
                if (event.phase() == phase) return;
            }
            throw new AssertionError("Writer did not emit " + phase);
        }

        int nextMessage(int expected) throws IOException {
            int type;
            while ((type = in.read()) >= 0) {
                if (type == expected) return type;
                assertEquals("unexpected client packet", 3, type);
                if (in.readUnsignedByte() == 0) additionalFullRequests++;
                in.readFully(new byte[8]);
            }
            return -1;
        }

        List<Integer> setEncodings() throws IOException {
            assertEquals(2, nextMessage(2));
            assertEquals(0, in.readUnsignedByte());
            int count = in.readUnsignedShort();
            List<Integer> ids = new java.util.ArrayList<>(count);
            for (int i = 0; i < count; i++) ids.add(in.readInt());
            return ids;
        }

        @Override public void close() throws Exception {
            resume.countDown();
            client.close();
            peer.close();
            try {
                awaitDisconnected();
            } finally {
                worker.shutdownNow();
                zlib.end();
                zrle.end();
            }
        }
    }

    private static void handshake(DataInputStream in, DataOutputStream out, int w, int h) throws IOException {
        out.write("RFB 003.008\n".getBytes(StandardCharsets.US_ASCII));
        out.flush();
        in.readFully(new byte[12]);
        out.writeByte(1);
        out.writeByte(1);
        out.flush();
        assertEquals(1, in.readUnsignedByte());
        out.writeInt(0);
        out.flush();
        assertEquals(1, in.readUnsignedByte());
        out.writeShort(w);
        out.writeShort(h);
        out.write(new byte[16]);
        byte[] name = "Test".getBytes(StandardCharsets.UTF_8);
        out.writeInt(name.length);
        out.write(name);
        out.flush();
        assertEquals(0, in.readUnsignedByte());
        in.readFully(new byte[19]);
        assertEquals(2, in.readUnsignedByte());
        in.readUnsignedByte();
        int count = in.readUnsignedShort();
        for (int i = 0; i < count; i++) in.readInt();
    }

    private static void sendZlibFrame(DataOutputStream out, Deflater def, int w, int h, int rgb565)
            throws IOException {
        byte[] raw = new byte[w * h * 2];
        for (int i = 0; i < w * h; i++) {
            raw[i * 2] = (byte) (rgb565 & 0xff);
            raw[i * 2 + 1] = (byte) ((rgb565 >>> 8) & 0xff);
        }
        byte[] compressed = deflateSync(def, raw);
        out.writeByte(0);
        out.writeByte(0);
        out.writeShort(1);
        out.writeShort(0);
        out.writeShort(0);
        out.writeShort(w);
        out.writeShort(h);
        out.writeInt(EncodingId.ZLIB);
        out.writeInt(compressed.length);
        out.write(compressed);
        out.flush();
    }

    private static void sendZrleSolidFrame(DataOutputStream out, Deflater def, int w, int h, int rgb565)
            throws IOException {
        byte[] tile = new byte[]{1, (byte) (rgb565 & 0xff), (byte) ((rgb565 >>> 8) & 0xff)};
        byte[] compressed = deflateSync(def, tile);
        out.writeByte(0);
        out.writeByte(0);
        out.writeShort(1);
        out.writeShort(0);
        out.writeShort(0);
        out.writeShort(w);
        out.writeShort(h);
        out.writeInt(EncodingId.ZRLE);
        out.writeInt(compressed.length);
        out.write(compressed);
        out.flush();
    }

    private static byte[] deflateSync(Deflater def, byte[] input) {
        def.setInput(input);
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        byte[] buf = new byte[1024];
        while (true) {
            int n = def.deflate(buf, 0, buf.length, Deflater.SYNC_FLUSH);
            if (n > 0) baos.write(buf, 0, n);
            if (n < buf.length && def.needsInput()) break;
        }
        return baos.toByteArray();
    }

    private static void waitUntil(java.util.function.BooleanSupplier cond, long timeoutMs) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (!cond.getAsBoolean()) {
            if (System.currentTimeMillis() >= deadline) {
                throw new AssertionError("Timed out waiting for condition");
            }
            Thread.sleep(15);
        }
    }
}
