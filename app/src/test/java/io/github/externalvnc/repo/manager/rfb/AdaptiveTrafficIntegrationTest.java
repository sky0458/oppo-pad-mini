package io.github.externalvnc.repo.manager.rfb;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import io.github.externalvnc.common.AuthMode;
import io.github.externalvnc.common.BusinessException;
import io.github.externalvnc.common.ConnectionMode;
import io.github.externalvnc.common.ConnectionProfile;
import io.github.externalvnc.common.DesktopEvents;
import io.github.externalvnc.common.DisplayScopeStatus;
import io.github.externalvnc.common.EncodingCapabilities;
import io.github.externalvnc.common.EncodingMode;
import io.github.externalvnc.common.FramePipelineProgress;
import io.github.externalvnc.common.FrameRegion;
import io.github.externalvnc.common.FrameSyncState;
import io.github.externalvnc.common.LogLevel;
import io.github.externalvnc.common.QualityMode;
import io.github.externalvnc.common.QualitySettings;
import io.github.externalvnc.common.RemoteDisplay;
import io.github.externalvnc.common.SessionMetrics;
import io.github.externalvnc.common.TrafficControlMode.ApplePushCapability;
import io.github.externalvnc.common.TrafficControlMode.ApplePushStatus;
import io.github.externalvnc.common.TrafficControlMode.VerificationPhase;
import io.github.externalvnc.common.TrafficExperiment;
import io.github.externalvnc.common.TrafficControlMode.PushMode;
import io.github.externalvnc.common.TrafficControlPreferences;
import io.github.externalvnc.common.TrafficEstimate;
import io.github.externalvnc.common.ViewerSettings;
import io.github.externalvnc.domain.RemoteSession;
import io.github.externalvnc.domain.SavedPasswords;
import io.github.externalvnc.domain.SavedProfiles;
import io.github.externalvnc.domain.ViewerPreferences;
import io.github.externalvnc.repo.PasswordStore;
import io.github.externalvnc.repo.ProfileStore;
import io.github.externalvnc.repo.ViewerSettingsStore;
import io.github.externalvnc.repo.manager.rfb.codec.EncodingId;
import io.github.externalvnc.service.SessionService;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.FilterOutputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.Deflater;
import org.junit.After;
import org.junit.Test;

/**
 * End-to-end loopback TCP protocol and session integration tests for v0.15.0 Adaptive Traffic
 * Control (IT-01 through IT-15, IT-17, IT-18).
 *
 * <p>IT-16 (UI & Pad/HDMI switching) is verified under Robolectric in {@code LocalOutputTest}.
 */
public class AdaptiveTrafficIntegrationTest {
    private static final long SEC = TimeUnit.SECONDS.toNanos(1);
    private final ScheduledThreadPoolExecutor timers = new ScheduledThreadPoolExecutor(1);

    @After public void closeTimers() throws InterruptedException {
        timers.shutdownNow();
        assertTrue(timers.awaitTermination(3, TimeUnit.SECONDS));
    }

    private static int[] handshake(DataInputStream in, DataOutputStream out,
                                   boolean apple, int width, int height) throws IOException {
        out.writeBytes(apple ? "RFB 003.889\n" : "RFB 003.008\n");
        out.flush();
        byte[] greeting = new byte[12];
        in.readFully(greeting);
        assertEquals("RFB 003.008\n", new String(greeting, StandardCharsets.US_ASCII));
        out.writeByte(1); out.writeByte(1); out.flush(); // Security None
        assertEquals(1, in.readUnsignedByte());
        out.writeInt(0); out.flush();
        assertEquals(1, in.readUnsignedByte()); // ClientInit shared
        out.writeShort(width); out.writeShort(height); out.write(new byte[16]);
        out.writeInt(4); out.writeBytes("Mac!"); out.flush();
        byte[] pf = new byte[20];
        in.readFully(pf);
        assertEquals(0, pf[0]);
        assertEquals(2, in.readUnsignedByte());
        assertEquals(0, in.readUnsignedByte());
        int[] encs = new int[in.readUnsignedShort()];
        for (int i = 0; i < encs.length; i++) encs[i] = in.readInt();
        return encs;
    }

    private static void sendRawFrame(DataOutputStream out, int w, int h, int rgb565) throws IOException {
        out.writeByte(0); out.writeByte(0); out.writeShort(1);
        out.writeShort(0); out.writeShort(0); out.writeShort(w); out.writeShort(h);
        out.writeInt(EncodingId.RAW);
        byte lo = (byte) (rgb565 & 0xff), hi = (byte) ((rgb565 >>> 8) & 0xff);
        byte[] buf = new byte[w * h * 2];
        for (int i = 0; i < buf.length; i += 2) { buf[i] = lo; buf[i + 1] = hi; }
        out.write(buf);
        out.flush();
    }

    private static byte[] compress(Deflater def, byte[] raw) {
        def.setInput(raw);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] tmp = new byte[Math.max(256, raw.length + 128)];
        while (true) {
            int n = def.deflate(tmp, 0, tmp.length, Deflater.SYNC_FLUSH);
            if (n > 0) out.write(tmp, 0, n);
            if (n < tmp.length) break;
        }
        return out.toByteArray();
    }

    private static void sendZlibFrame(DataOutputStream out, Deflater def, int w, int h, int rgb565)
            throws IOException {
        byte lo = (byte) (rgb565 & 0xff), hi = (byte) ((rgb565 >>> 8) & 0xff);
        byte[] raw = new byte[w * h * 2];
        for (int i = 0; i < raw.length; i += 2) { raw[i] = lo; raw[i + 1] = hi; }
        byte[] compressed = compress(def, raw);
        out.writeByte(0); out.writeByte(0); out.writeShort(1);
        out.writeShort(0); out.writeShort(0); out.writeShort(w); out.writeShort(h);
        out.writeInt(EncodingId.ZLIB);
        out.writeInt(compressed.length);
        out.write(compressed);
        out.flush();
    }

    private static void sendZrleSolidFrame(DataOutputStream out, Deflater def, int w, int h, int rgb565)
            throws IOException {
        // ZRLE subencoding 1 (solid tile) for single <=64x64 tile in 16bpp RGB565 LE (CPIXEL = 2 bytes)
        byte[] tile = new byte[]{1, (byte) (rgb565 & 0xff), (byte) ((rgb565 >>> 8) & 0xff)};
        byte[] compressed = compress(def, tile);
        out.writeByte(0); out.writeByte(0); out.writeShort(1);
        out.writeShort(0); out.writeShort(0); out.writeShort(w); out.writeShort(h);
        out.writeInt(EncodingId.ZRLE);
        out.writeInt(compressed.length);
        out.write(compressed);
        out.flush();
    }

    private static void sendAppleDisplayInfo2(DataOutputStream out, int fbW, int fbH,
                                              long activeDisplayId, RemoteDisplay... displays)
            throws IOException {
        int payloadLen = 20 + displays.length * 56;
        ByteBuffer buf = ByteBuffer.allocate(payloadLen).order(ByteOrder.BIG_ENDIAN);
        buf.putShort(6, (short) fbW);
        buf.putShort(8, (short) fbH);
        buf.putInt(10, (int) activeDisplayId);
        buf.putShort(18, (short) displays.length);
        for (int i = 0; i < displays.length; i++) {
            RemoteDisplay d = displays[i];
            int at = 20 + i * 56;
            buf.putInt(at + 16, (int) d.id);
            buf.putShort(at + 28, (short) d.y);
            buf.putShort(at + 30, (short) d.x);
            buf.putShort(at + 32, (short) (d.y + d.height));
            buf.putShort(at + 34, (short) (d.x + d.width));
            buf.putInt(at + 36, d.primary ? 1 : 0);
        }
        out.writeByte(0x51);
        out.writeShort(payloadLen);
        out.write(buf.array());
        out.flush();
    }

    private static void waitUntil(java.util.function.BooleanSupplier cond, long timeoutMs) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        while (System.nanoTime() < deadline) {
            if (cond.getAsBoolean()) return;
            Thread.sleep(10);
        }
        assertTrue("Timed out waiting for condition", cond.getAsBoolean());
    }

    @Test public void it01_standardRfbIncrementalFpsPacingReducesRealRxBytes() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        AtomicInteger frames = new AtomicInteger();
        CountDownLatch highPhaseDone = new CountDownLatch(1);
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            Future<?> srv = pool.submit(() -> {
                try (Socket s = server.accept()) {
                    s.setSoTimeout(5000);
                    DataInputStream in = new DataInputStream(new BufferedInputStream(s.getInputStream()));
                    DataOutputStream out = new DataOutputStream(new BufferedOutputStream(s.getOutputStream()));
                    handshake(in, out, false, 16, 16);
                    while (true) {
                        int type = in.read();
                        if (type == -1) break;
                        if (type == 3) {
                            in.readFully(new byte[9]);
                            sendRawFrame(out, 16, 16, 0xf800);
                        }
                    }
                } catch (IOException ignored) { }
            });

            SessionMetrics metrics = new SessionMetrics(System::nanoTime);
            RfbClient client = new RfbClient("127.0.0.1", server.getLocalPort(), "", "", AuthMode.AUTO,
                    new DesktopEvents() {
                        @Override public SessionMetrics metrics() { return metrics; }
                        @Override public void onConnected(String d, int w, int h) { }
                        @Override public void onFrame(int w, int h, int[] px) {
                            assertEquals(0xffff0000, px[0]);
                            if (frames.incrementAndGet() >= 5) highPhaseDone.countDown();
                        }
                        @Override public void onError(BusinessException e) { }
                        @Override public void onDisconnected() { }
                        @Override public void onDiagnostic(LogLevel l, String m) { }
                    });
            client.setTargetFps(60);
            Future<?> cli = pool.submit(client::runBlocking);
            assertTrue(highPhaseDone.await(5, TimeUnit.SECONDS));
            long rxAtHighStart = metrics.totalRfbRxBytes();
            Thread.sleep(250);
            long highDelta = metrics.totalRfbRxBytes() - rxAtHighStart;

            client.setTargetFps(5);
            Thread.sleep(100);
            long rxAtLowStart = metrics.totalRfbRxBytes();
            Thread.sleep(300);
            long lowDelta = metrics.totalRfbRxBytes() - rxAtLowStart;

            assertTrue("Standard RFB 5 FPS must receive substantially fewer bytes than 60 FPS ("
                    + lowDelta + " vs " + highDelta + ")", lowDelta < highDelta);
            client.close();
            cli.get(3, TimeUnit.SECONDS);
            srv.get(3, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test public void it02_appleDefaultPushIgnoresFpsDropAndReportsTruthfulStatus() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        BlockingQueue<byte[]> pushPackets = new LinkedBlockingQueue<>();
        AtomicInteger receivedFrames = new AtomicInteger();
        AtomicReference<ApplePushStatus> pushStatus = new AtomicReference<>();
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            Future<?> srv = pool.submit(() -> {
                try (Socket s = server.accept()) {
                    s.setSoTimeout(5000);
                    DataInputStream in = new DataInputStream(new BufferedInputStream(s.getInputStream()));
                    DataOutputStream out = new DataOutputStream(new BufferedOutputStream(s.getOutputStream()));
                    handshake(in, out, true, 16, 16);
                    // Read initial 0x03 + 0x09
                    assertEquals(3, in.readUnsignedByte());
                    in.readFully(new byte[9]);
                    assertEquals(0x09, in.readUnsignedByte());
                    byte[] sub = new byte[15];
                    in.readFully(sub);
                    pushPackets.add(sub);
                    // Push 4 frames regardless of client FPS changes
                    for (int i = 0; i < 4; i++) {
                        sendRawFrame(out, 16, 16, 0x07e0);
                        Thread.sleep(30);
                    }
                    Thread.sleep(200);
                } catch (Exception ignored) { }
            });

            RfbClient client = new RfbClient("127.0.0.1", server.getLocalPort(), "", "", AuthMode.AUTO,
                    new DesktopEvents() {
                        @Override public void onConnected(String d, int w, int h) { }
                        @Override public void onFrame(int w, int h, int[] px) { receivedFrames.incrementAndGet(); }
                        @Override public void onApplePushStatusChanged(ApplePushStatus st) { pushStatus.set(st); }
                        @Override public void onError(BusinessException e) { }
                        @Override public void onDisconnected() { }
                        @Override public void onDiagnostic(LogLevel l, String m) { }
                    });
            Future<?> cli = pool.submit(client::runBlocking);
            byte[] sub = pushPackets.poll(5, TimeUnit.SECONDS);
            assertNotNull(sub);
            // Verify default wire values: enabled=1 (bytes 1..2), interval=0 (bytes 3..6)
            assertEquals(1, ((sub[1] & 0xff) << 8) | (sub[2] & 0xff));
            assertEquals(0, ((sub[3] & 0xff) << 24) | ((sub[4] & 0xff) << 16)
                    | ((sub[5] & 0xff) << 8) | (sub[6] & 0xff));

            client.setTargetFps(5);
            waitUntil(() -> receivedFrames.get() >= 4, 4000);
            assertEquals(PushMode.DEFAULT_PUSH, pushStatus.get().mode());
            assertFalse("DEFAULT_PUSH must never claim effective Apple push throttling",
                    pushStatus.get().isEffectiveAppleControl());
            client.close();
            cli.get(3, TimeUnit.SECONDS);
            srv.get(3, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test public void appleCommandsAndFallbackUseExactWirePacketsOnSeparateTransports() throws Exception {
        appleExperimentOnWire(TrafficExperiment.APPLE_INTERVAL, true);
        appleExperimentOnWire(TrafficExperiment.APPLE_REQUEST_PACING, true);
        appleExperimentOnWire(TrafficExperiment.APPLE_REGION, true);
    }

    @Test public void unverifiedReleaseCannotSendPrivateExperimentsEvenWithUserAuthorization() throws Exception {
        appleExperimentOnWire(TrafficExperiment.APPLE_INTERVAL, false);
    }

    private void appleExperimentOnWire(TrafficExperiment experiment, boolean enabledInFixture) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        BlockingQueue<int[]> pushUpdates = new LinkedBlockingQueue<>();
        AtomicInteger incrementalRequests = new AtomicInteger();
        CountDownLatch connected = new CountDownLatch(1);
        CountDownLatch frameReceived = new CountDownLatch(1);
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            Future<?> srv = pool.submit(() -> {
                try (Socket s = server.accept()) {
                    s.setSoTimeout(5000);
                    DataInputStream in = new DataInputStream(new BufferedInputStream(s.getInputStream()));
                    DataOutputStream out = new DataOutputStream(new BufferedOutputStream(s.getOutputStream()));
                    handshake(in, out, true, 16, 16);
                    while (true) {
                        int type = in.read();
                        if (type == -1) break;
                        if (type == 3) {
                            boolean inc = in.readBoolean();
                            in.readFully(new byte[8]);
                            if (inc) incrementalRequests.incrementAndGet();
                            sendRawFrame(out, 16, 16, 0x001f);
                        } else if (type == 0x09) {
                            in.readUnsignedByte();
                            int enabled = in.readUnsignedShort();
                            int interval = in.readInt();
                            int rx = in.readUnsignedShort(), ry = in.readUnsignedShort();
                            int rw = in.readUnsignedShort(), rh = in.readUnsignedShort();
                            pushUpdates.add(new int[]{enabled, interval, rx, ry, rw, rh});
                            // Send a full-screen 16x16 frame even if client requested a smaller region
                            if (enabled == 1 && rw < 16) {
                                sendRawFrame(out, 16, 16, 0x001f);
                            }
                        }
                    }
                } catch (IOException ignored) { }
            });

            DesktopEvents events = new DesktopEvents() {
                @Override public void onConnected(String d, int w, int h) { connected.countDown(); }
                @Override public void onFrame(int w, int h, int[] px) { frameReceived.countDown(); }
                @Override public void onError(BusinessException e) { }
                @Override public void onDisconnected() { }
                @Override public void onDiagnostic(LogLevel l, String m) { }
            };
            RfbClient client = enabledInFixture
                    ? new RfbClient("127.0.0.1", server.getLocalPort(), "", "", AuthMode.AUTO,
                            events, new TcpDialer(null), selected -> selected == experiment)
                    : new RfbClient("127.0.0.1", server.getLocalPort(), "", "", AuthMode.AUTO, events);
            Future<?> cli = pool.submit(client::runBlocking);
            assertTrue(connected.await(5, TimeUnit.SECONDS));
            assertArrayEquals(new int[]{1, 0, 0, 0, 16, 16}, pushUpdates.poll(5, TimeUnit.SECONDS));
            assertTrue(frameReceived.await(5, TimeUnit.SECONDS));

            if (enabledInFixture) {
                boolean admitted = switch (experiment) {
                    case APPLE_INTERVAL -> client.requestApplePushThrottle(250, true, 1_000_000L, 30.0);
                    case APPLE_REQUEST_PACING -> client.requestAppleRequestPaced(true, 1_000_000L, 30.0);
                    case APPLE_REGION -> client.requestAppleRegionSubscription(0, 0, 8, 8, true, 1_000_000L, 30.0);
                    default -> throw new AssertionError(experiment);
                };
                assertTrue(admitted);
                int[] requested = pushUpdates.poll(5, TimeUnit.SECONDS);
                assertNotNull(requested);
                assertEquals(experiment == TrafficExperiment.APPLE_REQUEST_PACING ? 0 : 1, requested[0]);
                assertEquals(experiment == TrafficExperiment.APPLE_INTERVAL ? 250 : 0, requested[1]);
                assertEquals(experiment == TrafficExperiment.APPLE_REGION ? 8 : 16, requested[4]);
                if (experiment == TrafficExperiment.APPLE_REGION) {
                    waitUntil(() -> client.evaluateApplePushVerification(500_000, 15).phase()
                            == VerificationPhase.ROLLBACK_UNCONFIRMED, 3000);
                } else {
                    if (experiment == TrafficExperiment.APPLE_REQUEST_PACING) {
                        waitUntil(() -> incrementalRequests.get() > 0, 3000);
                    }
                    assertTrue(client.rollbackApplePush("test_rollback"));
                }
                assertArrayEquals(new int[]{1, 0, 0, 0, 16, 16}, pushUpdates.poll(5, TimeUnit.SECONDS));
                waitUntil(() -> client.applePushStatus().phase() == VerificationPhase.ROLLBACK_UNCONFIRMED, 3000);
                assertNull(client.applePushStatus().effectiveMode());
                int previous = incrementalRequests.get();
                waitUntil(() -> incrementalRequests.get() > previous, 3000);
            }
            assertFalse(client.requestApplePushThrottle(250, true, 1_000_000L, 30));
            assertFalse(client.requestAppleRequestPaced(true, 1_000_000L, 30));
            assertFalse(client.requestAppleRegionSubscription(0, 0, 8, 8, true, 1_000_000L, 30));
            assertFalse(client.requestRuntimeEncodingSwitch(EncodingMode.ZRLE_PREFERRED, true, 41));
            assertFalse(client.requestAutomaticEncodingSwitch(EncodingMode.ZRLE_PREFERRED, 42));
            assertNull(pushUpdates.poll(150, TimeUnit.MILLISECONDS));

            client.close();
            cli.get(3, TimeUnit.SECONDS);
            srv.get(3, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test public void incompleteAppleControlTerminatesOnlyThatTransportWithTypedFailure() throws Exception {
        try (var wire = new AppleWire(AppleWriteGate.PARTIAL_TARGET)) {
            assertTrue(wire.throttle());
            assertArrayEquals(new byte[]{9, 0, 0, 1, 0}, wire.input.readAllBytes());
            wire.assertUncertainFailure();
        }
    }

    @Test public void watchdogClosesClaimedTargetAndClaimedRollbackWithoutWritingLateBytes() throws Exception {
        for (var gate : List.of(AppleWriteGate.BEFORE_TARGET, AppleWriteGate.BEFORE_ROLLBACK)) {
            try (var wire = new AppleWire(gate)) {
                // A watchdog close may reset TCP if the peer's baseline
                // bytes are still unread. Prove the seed was consumed first
                // so the exact EOF/no-late-bytes assertion is meaningful.
                assertTrue(wire.seedDelivered.await(4, TimeUnit.SECONDS));
                assertTrue(wire.throttle());
                if (gate == AppleWriteGate.BEFORE_ROLLBACK) {
                    assertEquals(250, wire.readSubscription());
                    assertTrue(wire.client.rollbackApplePush("test"));
                }
                assertTrue(wire.writerAtGate.await(4, TimeUnit.SECONDS));
                wire.client.checkApplePushDeadline(System.nanoTime() + 11 * SEC);
                assertArrayEquals(new byte[0], wire.input.readAllBytes());
                wire.assertUncertainFailure();
            }
        }
    }

    @Test public void cancellingAfterBytesBeforeFlushReceiptSendsOneRestoreThenPacesNormally() throws Exception {
        try (var wire = new AppleWire(AppleWriteGate.AFTER_TARGET)) {
            assertTrue(wire.throttle());
            assertEquals(250, wire.readSubscription());
            assertTrue(wire.writerAtGate.await(4, TimeUnit.SECONDS));
            assertTrue(wire.client.rollbackApplePush("display changed"));
            assertEquals(VerificationPhase.CANCEL_PENDING, wire.client.applePushStatus().phase());
            assertFalse(wire.client.rollbackApplePush("duplicate"));
            wire.releaseWriter.countDown();
            assertEquals(0, wire.readSubscription());
            assertEquals(3, wire.input.readUnsignedByte());
            assertTrue(wire.input.readBoolean());
            wire.input.readFully(new byte[8]);
            assertEquals(VerificationPhase.ROLLBACK_UNCONFIRMED, wire.client.applePushStatus().phase());
            assertNull(wire.client.applePushStatus().effectiveMode());
        }
    }

    private enum AppleWriteGate { PARTIAL_TARGET, BEFORE_TARGET, AFTER_TARGET, BEFORE_ROLLBACK }

    private static final class AppleWire implements AutoCloseable {
        final CountDownLatch seedDelivered = new CountDownLatch(1);
        final CountDownLatch writerAtGate = new CountDownLatch(1);
        final CountDownLatch releaseWriter = new CountDownLatch(1);
        final ExecutorService reader = Executors.newSingleThreadExecutor();
        final AtomicReference<BusinessException> failure = new AtomicReference<>();
        final RfbClient client;
        final Future<?> running;
        final Socket peer;
        final DataInputStream input;

        AppleWire(AppleWriteGate gate) throws Exception {
            try (var server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
                server.setSoTimeout(4000);
                var dialer = new TcpDialer(new TcpDialer.NetworkAccess() {
                    @Override public InetAddress[] resolve(String host) {
                        return new InetAddress[]{server.getInetAddress()};
                    }
                    @Override public Socket openSocket(InetAddress address) {
                        return gatedSocket(gate);
                    }
                });
                client = new RfbClient(server.getInetAddress().getHostAddress(), server.getLocalPort(), "", "",
                        AuthMode.AUTO, new DesktopEvents() {
                            @Override public void onConnected(String desktop, int width, int height) { }
                            @Override public void onFrame(int w, int h, int[] pixels) { seedDelivered.countDown(); }
                            @Override public void onError(BusinessException error) { failure.set(error); }
                            @Override public void onDisconnected() { }
                            @Override public void onDiagnostic(LogLevel level, String message) { }
                        }, dialer, feature -> feature == TrafficExperiment.APPLE_INTERVAL);
                running = reader.submit(client::runBlocking);
                peer = server.accept();
            }
            peer.setSoTimeout(4000);
            input = new DataInputStream(peer.getInputStream());
            try {
                var output = new DataOutputStream(peer.getOutputStream());
                handshake(input, output, true, 16, 16);
                assertEquals(3, input.readUnsignedByte());
                assertFalse(input.readBoolean());
                input.readFully(new byte[8]);
                assertEquals(0, readSubscription());
                sendRawFrame(output, 16, 16, 0x001f);
            } catch (Exception | AssertionError error) {
                close();
                throw error;
            }
        }

        private Socket gatedSocket(AppleWriteGate gate) {
            return new Socket() {
                @Override public OutputStream getOutputStream() throws IOException {
                    return new FilterOutputStream(super.getOutputStream()) {
                        private int controls;

                        @Override public void write(byte[] data, int offset, int length) throws IOException {
                            int packet = length == 16 && data[offset] == 9 ? ++controls : 0;
                            if (packet == 1 && gate == AppleWriteGate.PARTIAL_TARGET) {
                                out.write(data, offset, 5);
                                throw new IOException("Interrupted Apple subscription");
                            }
                            if ((packet == 1 && gate == AppleWriteGate.BEFORE_TARGET)
                                    || (packet == 2 && gate == AppleWriteGate.BEFORE_ROLLBACK)) pause();
                            out.write(data, offset, length);
                            if (packet == 1 && gate == AppleWriteGate.AFTER_TARGET) pause();
                        }

                        private void pause() throws IOException {
                            writerAtGate.countDown();
                            try {
                                if (!releaseWriter.await(4, TimeUnit.SECONDS)) throw new IOException("Writer gate expired");
                            } catch (InterruptedException stopped) {
                                Thread.currentThread().interrupt();
                                throw new IOException(stopped);
                            }
                        }
                    };
                }
            };
        }

        boolean throttle() { return client.requestApplePushThrottle(250, true, 1_000_000, 30); }

        int readSubscription() throws IOException {
            assertEquals(9, input.readUnsignedByte());
            assertEquals(0, input.readUnsignedByte());
            assertEquals(1, input.readUnsignedShort());
            int interval = input.readInt();
            assertEquals(0, input.readUnsignedShort());
            assertEquals(0, input.readUnsignedShort());
            assertEquals(16, input.readUnsignedShort());
            assertEquals(16, input.readUnsignedShort());
            return interval;
        }

        void assertUncertainFailure() throws Exception {
            running.get(4, TimeUnit.SECONDS);
            assertNotNull(failure.get());
            assertEquals(BusinessException.Code.APPLE_PUSH_SEND_UNCERTAIN, failure.get().code());
            assertNull(failure.get().encodingFailure());
            assertFalse(client.sendKey(0x61, true).accepted());
        }

        @Override public void close() throws Exception {
            client.close();
            releaseWriter.countDown();
            peer.close();
            try {
                running.get(4, TimeUnit.SECONDS);
            } finally {
                reader.shutdownNow();
            }
        }
    }

    @Test public void it06And07_multiDisplaySetDisplayReducesServerAreaAndRestoresAllDisplays()
            throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        int width = 4740, height = 2160, singleWidth = width / 2;
        RemoteDisplay d1 = new RemoteDisplay(101L, 0, 0, singleWidth, height, true);
        RemoteDisplay d2 = new RemoteDisplay(202L, singleWidth, 0, singleWidth, height, false);
        BlockingQueue<Long> setDisplayCalls = new LinkedBlockingQueue<>();
        BlockingQueue<Integer> keys = new LinkedBlockingQueue<>();
        BlockingQueue<List<Integer>> pointerPositions = new LinkedBlockingQueue<>();
        AtomicBoolean honorSetDisplay = new AtomicBoolean(true);

        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            Future<?> srv = pool.submit(() -> {
                try (Socket s = server.accept()) {
                    s.setSoTimeout(5000);
                    DataInputStream in = new DataInputStream(new BufferedInputStream(s.getInputStream()));
                    DataOutputStream out = new DataOutputStream(new BufferedOutputStream(s.getOutputStream()));
                    handshake(in, out, true, width, height);
                    boolean sentInitial = false;
                    boolean refreshRequested = false;
                    int currentWidth = width;
                    while (true) {
                        int type = in.read();
                        if (type == -1) break;
                        if (type == 3) {
                            in.readFully(new byte[9]);
                            if (!sentInitial) {
                                sentInitial = true;
                                sendAppleDisplayInfo2(out, width, height, 0L, d1, d2);
                            }
                            int pixel = currentWidth == width ? 0x07e0 : 0xf800;
                            sendRawFrame(out, currentWidth, height, refreshRequested ? 0x001f : pixel);
                        } else if (type == 0x09) {
                            in.readFully(new byte[15]);
                        } else if (type == 0x0d) {
                            int all = in.readUnsignedByte();
                            in.readUnsignedShort();
                            long id = in.readInt() & 0xffffffffL;
                            setDisplayCalls.add(all == 1 ? -1L : id);
                            if (honorSetDisplay.get()) {
                                currentWidth = all == 1 ? width : singleWidth;
                                sendAppleDisplayInfo2(out, currentWidth, height, all == 1 ? 0L : id, d1, d2);
                                sendRawFrame(out, currentWidth, height, all == 1 ? 0x07e0 : 0xf800);
                            }
                        } else if (type == 4) {
                            boolean down = in.readBoolean();
                            in.readUnsignedShort();
                            int key = in.readInt();
                            keys.add(down ? key : -key);
                            if (!down && key == 0x63) refreshRequested = true;
                        } else if (type == 5) {
                            in.readUnsignedByte();
                            pointerPositions.add(List.of(in.readUnsignedShort(), in.readUnsignedShort()));
                        }
                    }
                } catch (IOException ignored) { }
            });

            ConnectionProfile profile = new ConnectionProfile("p", "Mac", "127.0.0.1",
                    server.getLocalPort(), "", AuthMode.AUTO, ConnectionMode.DIRECT, 0, 0);
            ExecutorService ui = Executors.newSingleThreadExecutor();
            try {
                SessionService svc = buildSessionService(profile, EncodingMode.COMPATIBLE,
                        TrafficControlPreferences.defaults().withWeakNetSingleDisplay(true), pool, ui,
                        new AtomicLong(), new CopyOnWriteArrayList<>());
                AtomicInteger lastWidth = new AtomicInteger();
                AtomicInteger lastPixel = new AtomicInteger();
                ui.submit(() -> {
                    svc.attach(new SessionService.Observer() {
                        @Override public void onState(SessionService.State st) { }
                        @Override public void onFrame(SessionService.Frame f) {
                            svc.frameApplied(f, 1_000_000L);
                            lastWidth.set(f.width);
                            lastPixel.set(f.pixels != null ? f.pixels[0] : f.regions.get(0).argb[0]);
                        }
                        @Override public void onCursor(int x, int y) { }
                        @Override public void onDisplaysChanged() { }
                    });
                    svc.start(profile.id, null);
                    svc.input().focus(true);
                }).get(3, TimeUnit.SECONDS);

                waitUntil(() -> svc.getRemoteDisplays().size() == 2 && svc.acceptsInput()
                        && lastWidth.get() == width && lastPixel.get() == 0xff00ff00, 4000);
                ui.submit(() -> svc.move(singleWidth + 16, height / 2)).get(3, TimeUnit.SECONDS);
                assertEquals(List.of(singleWidth + 16, height / 2), pointerPositions.poll(4, TimeUnit.SECONDS));
                ui.submit(() -> {
                    assertTrue(svc.key(0x61, true));
                    assertTrue(svc.key(0x61, false));
                    assertTrue(svc.selectAppleDisplay(202L));
                }).get(3, TimeUnit.SECONDS);
                assertEquals(Long.valueOf(202L), setDisplayCalls.poll(5, TimeUnit.SECONDS));
                waitUntil(() -> svc.displayScopeStatus().serverReducedArea()
                        && svc.displayScopeStatus().mode() == DisplayScopeStatus.ScopeMode.SINGLE_DISPLAY
                        && lastWidth.get() == singleWidth && lastPixel.get() == 0xffff0000
                        && svc.acceptsInput(), 4000);
                assertEquals(50.0, svc.displayScopeStatus().areaReductionPercent(), 1.0);

                ui.submit(() -> {
                    assertTrue(svc.key(0x62, true));
                    assertTrue(svc.key(0x62, false));
                    assertTrue(svc.restoreAllDisplays());
                }).get(3, TimeUnit.SECONDS);
                assertEquals(Long.valueOf(-1L), setDisplayCalls.poll(5, TimeUnit.SECONDS));
                waitUntil(() -> svc.displayScopeStatus().mode() == DisplayScopeStatus.ScopeMode.ALL_DISPLAYS
                        && lastWidth.get() == width && lastPixel.get() == 0xff00ff00
                        && svc.acceptsInput(), 4000);
                ui.submit(() -> {
                    assertTrue(svc.key(0x63, true));
                    assertTrue(svc.key(0x63, false));
                    assertTrue(svc.refreshAndRebuild());
                }).get(3, TimeUnit.SECONDS);
                for (int expected : new int[]{0x61, -0x61, 0x62, -0x62, 0x63, -0x63}) {
                    assertEquals(Integer.valueOf(expected), keys.poll(4, TimeUnit.SECONDS));
                }
                waitUntil(() -> lastWidth.get() == width && lastPixel.get() == 0xff0000ff
                        && svc.acceptsInput(), 4000);

                // IT-07: If server ignores SetDisplay, serverReducedArea stays false
                honorSetDisplay.set(false);
                ui.submit(() -> assertTrue(svc.selectAppleDisplay(101L))).get(3, TimeUnit.SECONDS);
                assertEquals(Long.valueOf(101L), setDisplayCalls.poll(5, TimeUnit.SECONDS));
                Thread.sleep(150);
                assertFalse("Ignored SetDisplay must NEVER claim server area reduction",
                        svc.displayScopeStatus().serverReducedArea());

                ui.submit(svc::disconnect).get(3, TimeUnit.SECONDS);
            } finally {
                ui.shutdownNow();
            }
            srv.get(3, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test public void it08And10_runtimeSetEncodingsHandlesInFlightZlibAndPreservesStatefulInflater()
            throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch secondSetEncodingsSeen = new CountDownLatch(1);
        AtomicReference<int[]> secondAdvertised = new AtomicReference<>();
        AtomicInteger lastPixel = new AtomicInteger();
        AtomicInteger frameCount = new AtomicInteger();
        AtomicReference<String> switchFinalState = new AtomicReference<>();
        AtomicReference<EncodingCapabilities> latestCaps = new AtomicReference<>();

        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            Future<?> srv = pool.submit(() -> {
                Deflater zlibDef = new Deflater();
                Deflater zrleDef = new Deflater();
                try (Socket s = server.accept()) {
                    s.setSoTimeout(5000);
                    DataInputStream in = new DataInputStream(new BufferedInputStream(s.getInputStream()));
                    DataOutputStream out = new DataOutputStream(new BufferedOutputStream(s.getOutputStream()));
                    handshake(in, out, false, 16, 16);
                    // Initial full request -> send Zlib frame #1 (red) using persistent zlibDef
                    assertEquals(3, in.readUnsignedByte());
                    in.readFully(new byte[9]);
                    sendZlibFrame(out, zlibDef, 16, 16, 0xf800);

                    // Wait for client's mid-session SetEncodings(ZRLE_PREFERRED)
                    while (true) {
                        int type = in.read();
                        if (type == -1) break;
                        if (type == 2) {
                            in.readUnsignedByte();
                            int[] encs = new int[in.readUnsignedShort()];
                            for (int i = 0; i < encs.length; i++) encs[i] = in.readInt();
                            secondAdvertised.set(encs);
                            secondSetEncodingsSeen.countDown();
                            // Send an IN-FLIGHT old Zlib frame #2 (green) using SAME continuous zlibDef!
                            // Proves bounded transitionAllowed + zero Zlib Inflater reset (IT-08 & IT-10)!
                            sendZlibFrame(out, zlibDef, 16, 16, 0x07e0);
                            // Then send new ZRLE frame #3 (blue) using zrleDef!
                            sendZrleSolidFrame(out, zrleDef, 16, 16, 0x001f);
                            // And a second continuous ZRLE frame #4 (white) to prove ZRLE Inflater continuity!
                            sendZrleSolidFrame(out, zrleDef, 16, 16, 0xffff);
                        } else if (type == 3) {
                            in.readFully(new byte[9]);
                        }
                    }
                } catch (IOException ignored) {
                } finally {
                    zlibDef.end();
                    zrleDef.end();
                }
            });

            AtomicReference<RfbClient> clientRef = new AtomicReference<>();
            RfbClient client = new RfbClient("127.0.0.1", server.getLocalPort(), "", "", AuthMode.AUTO,
                    new DesktopEvents() {
                        @Override public void onConnected(String d, int w, int h) { }
                        @Override public void onEncodingCapabilities(EncodingCapabilities c) { latestCaps.set(c); }
                        @Override public void onEncodingSwitchState(long tok, long gen, String st,
                                                                    boolean eff, boolean ign, String r) {
                            switchFinalState.set(st);
                        }
                        @Override public void onFrame(int w, int h, int[] px) {
                            lastPixel.set(px[0]);
                            int n = frameCount.incrementAndGet();
                            RfbClient c = clientRef.get();
                            if (c != null && n >= 3) c.notifyFrameAppliedForEncodingSwitch(1L, n);
                        }
                        @Override public void onError(BusinessException e) { }
                        @Override public void onDisconnected() { }
                        @Override public void onDiagnostic(LogLevel l, String m) { }
                    }, new TcpDialer(null), option -> option == TrafficExperiment.RUNTIME_ENCODING);
            clientRef.set(client);
            client.setEncodingMode(EncodingMode.COMPATIBLE);
            Future<?> cli = pool.submit(client::runBlocking);

            waitUntil(() -> frameCount.get() >= 1 && lastPixel.get() == 0xffff0000, 4000);
            assertTrue(client.requestRuntimeEncodingSwitch(EncodingMode.ZRLE_PREFERRED, true, 77L));
            assertTrue(secondSetEncodingsSeen.await(5, TimeUnit.SECONDS));
            assertTrue(Arrays.stream(secondAdvertised.get()).anyMatch(id -> id == EncodingId.ZRLE));

            waitUntil(() -> frameCount.get() >= 4 && "EFFECTIVE".equals(switchFinalState.get()), 4000);
            assertEquals(0xffffffff, lastPixel.get());
            assertTrue(latestCaps.get().verified().contains(EncodingId.ZRLE));
            assertTrue("transitionAllowed must close after commit", latestCaps.get().transitionAllowed().isEmpty());

            client.close();
            cli.get(3, TimeUnit.SECONDS);
            srv.get(3, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test public void it09And11_unadvertisedEncodingRejectedDuringSwitchAndCancelRestoresPriorList()
            throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        AtomicReference<BusinessException> clientError = new AtomicReference<>();
        CountDownLatch gotFrame = new CountDownLatch(1);
        CountDownLatch gotSecondSetEncodings = new CountDownLatch(1);
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            Future<?> srv = pool.submit(() -> {
                try (Socket s = server.accept()) {
                    s.setSoTimeout(5000);
                    DataInputStream in = new DataInputStream(new BufferedInputStream(s.getInputStream()));
                    DataOutputStream out = new DataOutputStream(new BufferedOutputStream(s.getOutputStream()));
                    handshake(in, out, true, 16, 16);
                    while (true) {
                        int type = in.read();
                        if (type == -1) break;
                        if (type == 3) {
                            in.readFully(new byte[9]);
                            sendRawFrame(out, 16, 16, 0x07e0);
                        } else if (type == 0x09) {
                            in.readFully(new byte[15]);
                        } else if (type == 2) {
                            in.readUnsignedByte();
                            int count = in.readUnsignedShort();
                            for (int i = 0; i < count; i++) in.readInt();
                            gotSecondSetEncodings.countDown();
                            // IT-11: Maliciously send unadvertised ARD_THOUSANDS (1002) during ZRLE->COMPAT switch!
                            out.writeByte(0); out.writeByte(0); out.writeShort(1);
                            out.writeShort(0); out.writeShort(0); out.writeShort(16); out.writeShort(16);
                            out.writeInt(EncodingId.ARD_THOUSANDS);
                            out.flush();
                        }
                    }
                } catch (IOException ignored) { }
            });

            RfbClient client = new RfbClient("127.0.0.1", server.getLocalPort(), "", "", AuthMode.AUTO,
                    new DesktopEvents() {
                        @Override public void onConnected(String d, int w, int h) { }
                        @Override public void onFrame(int w, int h, int[] px) { gotFrame.countDown(); }
                        @Override public void onError(BusinessException e) { clientError.set(e); }
                        @Override public void onDisconnected() { }
                        @Override public void onDiagnostic(LogLevel l, String m) { }
                    }, new TcpDialer(null), option -> option == TrafficExperiment.RUNTIME_ENCODING);
            client.setEncodingMode(EncodingMode.ZRLE_PREFERRED);
            Future<?> cli = pool.submit(client::runBlocking);
            assertTrue(gotFrame.await(5, TimeUnit.SECONDS));

            assertTrue(client.requestRuntimeEncodingSwitch(EncodingMode.COMPATIBLE, true, 88L));
            assertTrue(gotSecondSetEncodings.await(5, TimeUnit.SECONDS));
            waitUntil(() -> clientError.get() != null, 4000);
            assertNotNull(clientError.get().encodingFailure());
            assertEquals("UNADVERTISED_ENCODING", clientError.get().encodingFailure().reason);
            assertEquals(EncodingId.ARD_THOUSANDS, clientError.get().encodingFailure().encodingId);

            cli.get(3, TimeUnit.SECONDS);
            srv.get(3, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test public void it12And13And14_reconnectPreservesCumulativeTrafficAndManualRefreshPreempts()
            throws Exception {
        ExecutorService pool = Executors.newCachedThreadPool();
        AtomicInteger connections = new AtomicInteger();
        CountDownLatch secondConnFrameSent = new CountDownLatch(1);
        try (ServerSocket server = new ServerSocket(0, 2, InetAddress.getLoopbackAddress())) {
            Future<?> srv = pool.submit(() -> {
                for (int conn = 1; conn <= 2; conn++) {
                    try (Socket s = server.accept()) {
                        s.setSoTimeout(5000);
                        int c = connections.incrementAndGet();
                        DataInputStream in = new DataInputStream(new BufferedInputStream(s.getInputStream()));
                        DataOutputStream out = new DataOutputStream(new BufferedOutputStream(s.getOutputStream()));
                        handshake(in, out, false, 16, 16);
                        assertEquals(3, in.readUnsignedByte());
                        in.readFully(new byte[9]);
                        sendRawFrame(out, 16, 16, c == 1 ? 0xf800 : 0x07e0);
                        if (c == 1) {
                            Thread.sleep(120);
                            // Drop connection 1 to trigger auto-reconnect!
                        } else {
                            secondConnFrameSent.countDown();
                            while (in.read() != -1) { /* hold open until client closes */ }
                        }
                    } catch (Exception ignored) { }
                }
            });

            ConnectionProfile profile = new ConnectionProfile("p", "Mac", "127.0.0.1",
                    server.getLocalPort(), "", AuthMode.AUTO, ConnectionMode.DIRECT, 0, 0);
            ExecutorService ui = Executors.newSingleThreadExecutor();
            AtomicLong clockOffset = new AtomicLong();
            try {
                SessionService svc = buildSessionService(profile, EncodingMode.COMPATIBLE,
                        TrafficControlPreferences.defaults(), pool, ui, clockOffset, new CopyOnWriteArrayList<>());
                ui.submit(() -> {
                    svc.attach(new SessionService.Observer() {
                        @Override public void onState(SessionService.State st) { }
                        @Override public void onFrame(SessionService.Frame f) {
                            svc.frameApplied(f, 1_000_000L);
                        }
                        @Override public void onCursor(int x, int y) { }
                        @Override public void onDisplaysChanged() { }
                    });
                    svc.start(profile.id, null);
                    svc.input().focus(true);
                }).get(3, TimeUnit.SECONDS);

                waitUntil(() -> connections.get() == 1 && svc.transportStatus().traffic().sessionRxBytes() > 500L, 4000);
                long rxAfterEpoch1 = svc.transportStatus().traffic().sessionRxBytes();

                // Wait for automatic reconnect on epoch 2 -> cumulative bytes must keep growing monotonically!
                assertTrue(secondConnFrameSent.await(6, TimeUnit.SECONDS));
                waitUntil(() -> svc.state() == SessionService.State.CONNECTED
                        && svc.transportStatus().epoch() >= 2
                        && svc.transportStatus().traffic().sessionRxBytes() > rxAfterEpoch1, 5000);

                // IT-12/13: Manual refresh preempts auto traffic cleanly without crash or losing cumulative bytes
                long rxBeforeManual = svc.transportStatus().traffic().sessionRxBytes();
                ui.submit(() -> svc.refreshAndRebuild()).get(3, TimeUnit.SECONDS);
                assertTrue(svc.transportStatus().traffic().sessionRxBytes() >= rxBeforeManual);

                // Disconnect -> TrafficEstimate transitions cleanly to PAUSED while preserving total bytes
                ui.submit(svc::disconnect).get(3, TimeUnit.SECONDS);
                TrafficEstimate paused = svc.transportStatus().traffic();
                assertEquals(TrafficEstimate.State.PAUSED, paused.state());
                assertTrue(paused.sessionRxBytes() >= rxBeforeManual);
            } finally {
                ui.shutdownNow();
            }
            srv.get(3, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test public void it15And17And18_highLoadInputOrderResizeAndWeakNetStabilityLoop() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        List<String> wireEvents = new CopyOnWriteArrayList<>();
        CountDownLatch allKeysReceived = new CountDownLatch(4);
        AtomicInteger frameUpdates = new AtomicInteger();
        AtomicInteger lastW = new AtomicInteger();
        AtomicInteger lastH = new AtomicInteger();

        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            Future<?> srv = pool.submit(() -> {
                try (Socket s = server.accept()) {
                    s.setSoTimeout(5000);
                    DataInputStream in = new DataInputStream(new BufferedInputStream(s.getInputStream()));
                    DataOutputStream out = new DataOutputStream(new BufferedOutputStream(s.getOutputStream()));
                    handshake(in, out, false, 16, 8);
                    int step = 0;
                    while (true) {
                        int type = in.read();
                        if (type == -1) break;
                        if (type == 3) {
                            in.readFully(new byte[9]);
                            step++;
                            if (step == 3) {
                                // IT-17: DesktopSize resize 16x8 -> 24x12 + full frame
                                out.writeByte(0); out.writeByte(0); out.writeShort(2);
                                out.writeShort(0); out.writeShort(0); out.writeShort(24); out.writeShort(12);
                                out.writeInt(EncodingId.DESKTOP_SIZE);
                                out.writeShort(0); out.writeShort(0); out.writeShort(24); out.writeShort(12);
                                out.writeInt(EncodingId.RAW);
                                byte[] px = new byte[24 * 12 * 2];
                                out.write(px);
                                out.flush();
                            } else {
                                int w = step >= 3 ? 24 : 16;
                                int h = step >= 3 ? 12 : 8;
                                sendRawFrame(out, w, h, (step & 1) == 0 ? 0x07e0 : 0xf800);
                            }
                        } else if (type == 4) {
                            boolean down = in.readBoolean();
                            in.readUnsignedShort();
                            int key = in.readInt();
                            wireEvents.add((down ? "D:" : "U:") + key);
                            allKeysReceived.countDown();
                        } else if (type == 5) {
                            in.readFully(new byte[5]);
                        }
                    }
                } catch (IOException ignored) { }
            });

            RfbClient client = new RfbClient("127.0.0.1", server.getLocalPort(), "", "", AuthMode.AUTO,
                    new DesktopEvents() {
                        @Override public void onConnected(String d, int w, int h) { }
                        @Override public void onFrame(int w, int h, int[] px) {
                            lastW.set(w);
                            lastH.set(h);
                            frameUpdates.incrementAndGet();
                        }
                        @Override public void onError(BusinessException e) { }
                        @Override public void onDisconnected() { }
                        @Override public void onDiagnostic(LogLevel l, String m) { }
                    });
            client.setTargetFps(30);
            Future<?> cli = pool.submit(client::runBlocking);

            waitUntil(() -> frameUpdates.get() >= 5 && lastW.get() == 24 && lastH.get() == 12, 4000);
            // Submit ordered key sequence while varying FPS (IT-15 + IT-18)
            client.setTargetFps(5);
            assertTrue(client.sendKey(0x61, true).accepted());
            assertTrue(client.sendKey(0x62, true).accepted());
            client.setTargetFps(30);
            assertTrue(client.sendKey(0x62, false).accepted());
            assertTrue(client.sendKey(0x61, false).accepted());
            assertTrue(allKeysReceived.await(4, TimeUnit.SECONDS));
            assertEquals(Arrays.asList("D:97", "D:98", "U:98", "U:97"), wireEvents);

            client.close();
            cli.get(3, TimeUnit.SECONDS);
            srv.get(3, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
    }

    private SessionService buildSessionService(ConnectionProfile profile,
                                                      EncodingMode encodingMode,
                                                      TrafficControlPreferences tcPrefs,
                                                      ExecutorService reader,
                                                      ExecutorService ui,
                                                      AtomicLong clockOffset,
                                                      List<String> logs) {
        QualitySettings quality = new QualitySettings(QualityMode.AUTO, 0, 0,
                QualitySettings.Color.RGB565, true);
        AtomicReference<ViewerSettings> settingsRef = new AtomicReference<>(
                new ViewerSettings(true, true, quality, encodingMode, tcPrefs, 1f, 2f, 2.5f, 4f, .5f));
        ProfileStore profileStore = new ProfileStore() {
            @Override public List<ConnectionProfile> list() { return List.of(profile); }
            @Override public ConnectionProfile find(String id) { return profile; }
            @Override public String defaultId() { return profile.id; }
            @Override public void upsert(ConnectionProfile v) { }
            @Override public void makeDefault(String id) { }
            @Override public void remove(String id) { }
        };
        PasswordStore passwordStore = new PasswordStore() {
            @Override public boolean hasSavedPassword(String id) { return false; }
            @Override public String load(String id) { return null; }
            @Override public void save(String id, String pw) { }
            @Override public void remove(String id) { }
        };
        ViewerSettingsStore settingsStore = new ViewerSettingsStore() {
            @Override public ViewerSettings read(ViewerSettings defaults) { return settingsRef.get(); }
            @Override public void save(ViewerSettings settings) { settingsRef.set(settings); }
        };
        RemoteSession remote = new RemoteSession((p, u, pass, m, events) ->
                new RfbClient(p.host, p.port, u, pass, m, events));
        return new SessionService(
                remote,
                new SavedProfiles(profileStore),
                new SavedPasswords(passwordStore),
                new ViewerPreferences(settingsStore),
                reader,
                ui,
                (level, cat, msg) -> logs.add(level + ":" + cat + ":" + msg),
                err -> { },
                () -> System.nanoTime() + clockOffset.get(),
                () -> 0.5,
                (delayMs, task) -> {
                    var fut = timers.schedule(
                            () -> ui.execute(task), delayMs, TimeUnit.MILLISECONDS);
                    return () -> fut.cancel(false);
                });
    }
}
