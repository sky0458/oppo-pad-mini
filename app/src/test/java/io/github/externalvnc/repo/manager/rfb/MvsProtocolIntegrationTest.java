/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 *
 * Includes MVS test payloads derived from noVNC-ARD (ard/tests/test.mvs.js)
 * Repository: https://github.com/peetinc/noVNC-ARD
 * Commit: d699293635083c9e0c30c8f9480993865653772a
 * Original Copyright (c) 2026 Peet, Inc.
 * Modifications Copyright (c) 2026 Contributors to oppo-pad-mini
 */
package io.github.externalvnc.repo.manager.rfb;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import io.github.externalvnc.common.AuthMode;
import io.github.externalvnc.common.BusinessException;
import io.github.externalvnc.common.ConnectionMode;
import io.github.externalvnc.common.ConnectionProfile;
import io.github.externalvnc.common.DesktopEvents;
import io.github.externalvnc.common.EncodingCapabilities;
import io.github.externalvnc.common.EncodingMode;
import io.github.externalvnc.common.EncodingStatistics;
import io.github.externalvnc.common.FramePipelineProgress;
import io.github.externalvnc.common.FrameRegion;
import io.github.externalvnc.common.LogLevel;
import io.github.externalvnc.common.MvsStats;
import io.github.externalvnc.common.SessionMetrics;
import io.github.externalvnc.common.ViewerSettings;
import io.github.externalvnc.domain.RemoteSession;
import io.github.externalvnc.domain.SavedPasswords;
import io.github.externalvnc.domain.SavedProfiles;
import io.github.externalvnc.domain.ViewerPreferences;
import io.github.externalvnc.repo.PasswordStore;
import io.github.externalvnc.repo.ProfileStore;
import io.github.externalvnc.repo.ViewerSettingsStore;
import io.github.externalvnc.repo.manager.rfb.codec.EncodingId;
import io.github.externalvnc.repo.manager.rfb.codec.ard.mvs.MvsPacketReader;
import io.github.externalvnc.repo.manager.rfb.codec.ard.mvs.MvsTables;
import io.github.externalvnc.service.SessionService;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.zip.Deflater;
import org.junit.Test;

/**
 * End-to-end RFB / Apple 003.889 MVS protocol & SessionService integration tests (IT-01..IT-17, IT-19).
 */
public class MvsProtocolIntegrationTest {
    private static final String EOB = "1010";
    static final int GRAY = MvsTables.packArgb(148, 148, 148);
    static final int REDDISH = MvsTables.packArgb(151, 147, 148);

    private static byte[] bits(String... parts) {
        StringBuilder sb = new StringBuilder();
        for (String p : parts) {
            for (int i = 0; i < p.length(); i++) {
                char c = p.charAt(i);
                if (c == '0' || c == '1') sb.append(c);
            }
        }
        byte[] out = new byte[(sb.length() + 7) / 8];
        for (int i = 0; i < sb.length(); i++) {
            if (sb.charAt(i) == '1') out[i >> 3] |= (byte) (0x80 >>> (i & 7));
        }
        return out;
    }

    private static String markerBits(String text) {
        StringBuilder sb = new StringBuilder(text.length() * 8);
        for (int i = 0; i < text.length(); i++) {
            int b = text.charAt(i) & 0xff;
            for (int bit = 7; bit >= 0; bit--) sb.append(((b >>> bit) & 1) == 1 ? '1' : '0');
        }
        return sb.toString();
    }

    static byte[] full16x8Gray() {
        byte[] hdr = bits("0", "101 1 0000", markerBits("m"));
        byte[] body = bits("0 0 0", "00", "00", "1110 010 1", "0 01 0", "1", markerBits("m"));
        int bo = 6 + hdr.length;
        byte[] out = new byte[bo + body.length];
        out[0] = MvsPacketReader.UPDATE_FULL;
        out[1] = 15;
        out[2] = 25;
        out[3] = (byte) ((bo >>> 16) & 0xff);
        out[4] = (byte) ((bo >>> 8) & 0xff);
        out[5] = (byte) (bo & 0xff);
        System.arraycopy(hdr, 0, out, 6, hdr.length);
        System.arraycopy(body, 0, out, bo, body.length);
        return out;
    }

    private static byte[] full8x8Gray() {
        byte[] hdr = bits("0", "101 0", markerBits("m"));
        byte[] body = bits("0 0 0", "00", "00", "1110 010 1", "0 01 0", markerBits("m"));
        int bo = 6 + hdr.length;
        byte[] out = new byte[bo + body.length];
        out[0] = MvsPacketReader.UPDATE_FULL;
        out[1] = 15;
        out[2] = 25;
        out[3] = (byte) ((bo >>> 16) & 0xff);
        out[4] = (byte) ((bo >>> 8) & 0xff);
        out[5] = (byte) (bo & 0xff);
        System.arraycopy(hdr, 0, out, 6, hdr.length);
        System.arraycopy(body, 0, out, bo, body.length);
        return out;
    }

    static byte[] partial16x8CrUp() {
        byte[] body = bits("01", "000000", "1 0", EOB, "0", EOB, "00", markerBits("mvs"));
        byte[] out = new byte[3 + body.length];
        out[0] = MvsPacketReader.UPDATE_PARTIAL;
        out[1] = 14;
        out[2] = 19;
        System.arraycopy(body, 0, out, 3, body.length);
        return out;
    }

    static byte[] partial16x8Cache1OnTile1() {
        byte[] body = bits("00", "11 0 0000000000000001", markerBits("mvs"));
        byte[] out = new byte[3 + body.length];
        out[0] = MvsPacketReader.UPDATE_PARTIAL;
        out[1] = 14;
        out[2] = 19;
        System.arraycopy(body, 0, out, 3, body.length);
        return out;
    }

    static byte[] partial16x8AllSkip() {
        byte[] body = bits("00", "00", markerBits("mvs"));
        byte[] out = new byte[3 + body.length];
        out[0] = MvsPacketReader.UPDATE_PARTIAL;
        out[1] = 14;
        out[2] = 19;
        System.arraycopy(body, 0, out, 3, body.length);
        return out;
    }

    static byte[] quantUpdate(int value) {
        byte[] out = new byte[129];
        Arrays.fill(out, (byte) value);
        out[0] = MvsPacketReader.UPDATE_QUANTIZATION;
        return out;
    }

    @Test public void slowSecondRectangleCannotPublishDuringOutputRebindOrResize() throws Exception {
        verifySplitUpdate(false, SplitEnd.COMPLETE);
        verifySplitUpdate(true, SplitEnd.COMPLETE);
        verifySplitUpdate(false, SplitEnd.SET_DISPLAY);
    }

    @Test public void eofInvalidMarkerAndCloseRetireAnIncompleteUpdate() throws Exception {
        verifySplitUpdate(false, SplitEnd.EOF);
        verifySplitUpdate(false, SplitEnd.INVALID_MARKER);
        verifySplitUpdate(false, SplitEnd.READ_TIMEOUT);
        verifySplitUpdate(false, SplitEnd.CLOSE);
    }

    private enum SplitEnd { COMPLETE, SET_DISPLAY, EOF, INVALID_MARKER, READ_TIMEOUT, CLOSE }

    private static void verifySplitUpdate(boolean resize, SplitEnd end) throws Exception {
        var pipeline = new FramePipelineProgress(1, System::nanoTime);
        var metrics = new SessionMetrics(System::nanoTime);
        var baselineReady = new CountDownLatch(1);
        var sendUpdate = new CountDownLatch(1);
        var finishPayload = new CountDownLatch(1);
        var failure = new AtomicReference<BusinessException>();
        var worker = Executors.newFixedThreadPool(2);
        try (var server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            var peer = worker.submit(() -> splitPeer(server, resize, end, sendUpdate, finishPayload));
            DesktopEvents listener = new DesktopEvents() {
                @Override public SessionMetrics metrics() { return metrics; }
                @Override public FramePipelineProgress pipelineProgress() { return pipeline; }
                @Override public boolean usesFrameCapture() { return true; }
                @Override public void onFrameAvailable(long generation, boolean priority) { baselineReady.countDown(); }
                @Override public void onConnected(String name, int w, int h) { }
                @Override public void onFrame(int w, int h, int[] pixels) { fail("Expected deferred presentation"); }
                @Override public void onError(BusinessException error) { failure.set(error); }
                @Override public void onDisconnected() { }
                @Override public void onDiagnostic(LogLevel level, String message) { }
            };
            var dialer = end == SplitEnd.READ_TIMEOUT ? timeoutDialer() : new TcpDialer(null);
            try (var client = new RfbClient("127.0.0.1", server.getLocalPort(), "", "", AuthMode.AUTO, listener, dialer)) {
                client.setEncodingMode(EncodingMode.ARD_MVS_PREFERRED);
                var reader = worker.submit(client::runBlocking);
                try {
                    assertTrue(baselineReady.await(5, TimeUnit.SECONDS));
                    var original = client.captureFrame(1, true);
                    assertNotNull(original);
                    assertEquals(GRAY, original.pixels()[0]);
                    long seq = original.metadata().frameSequence();
                    if (!resize) original.finish(true);
                    sendUpdate.countDown();
                    awaitCondition(() -> {
                        var rectangle = pipeline.snapshot().rectangle();
                        return rectangle.active() && rectangle.encodingId() == EncodingId.ARD_MVS
                                && rectangle.payloadTotalBytes() > 0 && rectangle.payloadCompletedNs() == 0;
                    });

                    long generation = resize ? 2 : 1;
                    pipeline.recordOutputState(FramePipelineProgress.OutputType.HDMI, 2, true, false, System.nanoTime());
                    assertNull(client.captureFrame(generation, true));
                    assertEquals(1, metrics.timings().snapshot(false).pixels().deferredCaptures());
                    boolean selecting = end == SplitEnd.SET_DISPLAY;
                    if (selecting) assertTrue(client.selectAppleDisplay(202L));
                    if (end == SplitEnd.CLOSE) client.close();
                    finishPayload.countDown();
                    if (end == SplitEnd.COMPLETE || selecting) {
                        long expected = selecting ? 2 : generation;
                        awaitCondition(() -> {
                            var progress = pipeline.snapshot();
                            return progress.generation() == expected && progress.latestValidFrameSequence() > seq;
                        });
                        if (resize) {
                            assertNull(client.captureFrame(generation, true)); // Held by the old output.
                            original.finish(false);
                        }
                        var finalFrame = client.captureFrame(expected, true);
                        assertNotNull(finalFrame);
                        assertEquals(expected, finalFrame.metadata().frameGeneration());
                        int expectedFirst = selecting ? 0xff0000ff : 0xffffffff;
                        assertEquals(expectedFirst, finalFrame.pixels()[0]);
                        assertEquals(resize || selecting ? expectedFirst : GRAY,
                                finalFrame.pixels()[finalFrame.pixels().length - 1]);
                        original.finish(false); // An old or repeated acknowledgement cannot retire the new lease.
                        assertNull(client.captureFrame(expected, true));
                        finalFrame.finish(true);
                    } else {
                        reader.get(5, TimeUnit.SECONDS);
                        assertNull(client.captureFrame(generation, true));
                        if (end != SplitEnd.CLOSE) assertNotNull(failure.get());
                        if (end == SplitEnd.READ_TIMEOUT)
                            assertTrue(failure.get().getCause() instanceof java.net.SocketTimeoutException);
                    }
                } finally {
                    finishPayload.countDown();
                    client.close();
                    reader.get(5, TimeUnit.SECONDS);
                }
            }
            peer.get(5, TimeUnit.SECONDS);
        } finally {
            sendUpdate.countDown();
            finishPayload.countDown();
            worker.shutdownNow();
        }
    }

    private static TcpDialer timeoutDialer() {
        return new TcpDialer(new TcpDialer.NetworkAccess() {
            @Override public InetAddress[] resolve(String host) { return new InetAddress[]{InetAddress.getLoopbackAddress()}; }
            @Override public Socket openSocket(InetAddress address) {
                return new Socket() {
                    @Override public synchronized void setSoTimeout(int timeout) throws java.net.SocketException {
                        super.setSoTimeout(timeout == 0 ? 1200 : timeout);
                    }
                };
            }
        });
    }

    private static Void splitPeer(ServerSocket server, boolean resize, SplitEnd end, CountDownLatch sendUpdate,
                                  CountDownLatch finishPayload) throws Exception {
        try (Socket socket = server.accept()) {
            socket.setSoTimeout(5000);
            var in = new DataInputStream(new BufferedInputStream(socket.getInputStream()));
            var out = new DataOutputStream(new BufferedOutputStream(socket.getOutputStream()));
            handshake(in, out, true, 16, 8);
            readAppleInitialRequest(in);
            boolean selecting = end == SplitEnd.SET_DISPLAY;
            out.writeByte(0); out.writeByte(0); out.writeShort(selecting ? 2 : 1);
            if (selecting) writeAppleDisplayInfo2(out, 16, 8, 101, 101, 202);
            writeMvsRect(out, 0, 0, 16, 8, full16x8Gray());
            out.flush();
            assertTrue(sendUpdate.await(5, TimeUnit.SECONDS));

            out.writeByte(0); out.writeByte(0); out.writeShort(resize ? 3 : 2);
            if (resize) {
                out.writeInt(0); out.writeShort(32); out.writeShort(16); out.writeInt(EncodingId.DESKTOP_SIZE);
            }
            int w = resize ? 32 : 1, h = resize ? 16 : 1;
            out.writeInt(0); out.writeShort(w); out.writeShort(h); out.writeInt(EncodingId.RAW);
            byte[] white = new byte[w * h * 2];
            Arrays.fill(white, (byte) 0xff);
            out.write(white);
            out.writeInt(0); out.writeShort(16); out.writeShort(8); out.writeInt(EncodingId.ARD_MVS);
            byte[] skip = partial16x8AllSkip();
            out.writeInt(skip.length);
            out.writeByte(skip[0]);
            out.flush();
            assertTrue(finishPayload.await(5, TimeUnit.SECONDS));
            if (end == SplitEnd.EOF || end == SplitEnd.CLOSE) return null;
            if (end != SplitEnd.READ_TIMEOUT) {
                if (selecting) assertSetDisplay(in, 202);
                if (end == SplitEnd.INVALID_MARKER) skip[skip.length - 2] ^= (byte) 0xff;
                out.write(skip, 1, skip.length - 1);
                if (selecting) sendSelectedDisplay(out);
                out.flush();
            }
            while (in.read() != -1) { }
        }
        return null;
    }

    private static void assertSetDisplay(DataInputStream input, int expected) throws IOException {
        assertEquals(0x0d, input.readUnsignedByte());
        assertEquals(0, input.readUnsignedByte());
        assertEquals(0, input.readUnsignedShort());
        assertEquals(expected, input.readInt());
    }

    private static void sendSelectedDisplay(DataOutputStream out) throws IOException {
        out.writeByte(0); out.writeByte(0); out.writeShort(2);
        writeAppleDisplayInfo2(out, 16, 8, 202, 101, 202);
        out.writeInt(0); out.writeShort(16); out.writeShort(8); out.writeInt(EncodingId.RAW);
        for (int p = 0; p < 16 * 8; p++) {
            out.writeByte(0x1f);
            out.writeByte(0);
        }
    }

    private static void awaitCondition(BooleanSupplier ready) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
        while (!ready.getAsBoolean() && System.nanoTime() < deadline) TimeUnit.MILLISECONDS.sleep(2);
        assertTrue("Timed out waiting for Reader", ready.getAsBoolean());
    }

    private static int[] handshake(DataInputStream in, DataOutputStream out,
                                   boolean apple, int width, int height) throws IOException {
        out.writeBytes(apple ? "RFB 003.889\n" : "RFB 003.008\n");
        out.flush();
        byte[] greeting = new byte[12];
        in.readFully(greeting);
        assertEquals("RFB 003.008\n", new String(greeting, StandardCharsets.US_ASCII));
        out.writeByte(1); out.writeByte(1); out.flush();
        assertEquals(1, in.readUnsignedByte());
        out.writeInt(0); out.flush();
        assertEquals(1, in.readUnsignedByte());
        out.writeShort(width); out.writeShort(height); out.write(new byte[16]);
        out.writeInt(3); out.writeBytes("Mac"); out.flush();
        byte[] pf = new byte[20];
        in.readFully(pf);
        assertEquals(0, pf[0]);
        assertEquals(2, in.readUnsignedByte());
        assertEquals(0, in.readUnsignedByte());
        int[] encs = new int[in.readUnsignedShort()];
        for (int i = 0; i < encs.length; i++) encs[i] = in.readInt();
        return encs;
    }

    private static void readAppleInitialRequest(DataInputStream in) throws IOException {
        assertEquals(3, in.readUnsignedByte());
        assertFalse(in.readBoolean());
        in.readFully(new byte[8]);
        assertEquals(0x09, in.readUnsignedByte());
        in.readFully(new byte[15]);
    }

    private static void writeMvsRect(DataOutputStream out, int x, int y, int w, int h, byte[] payload)
            throws IOException {
        out.writeShort(x); out.writeShort(y); out.writeShort(w); out.writeShort(h);
        out.writeInt(EncodingId.ARD_MVS);
        out.writeInt(payload.length);
        out.write(payload);
    }

    private static void writeFragmented(OutputStream out, byte[] data, int chunk) throws IOException {
        for (int off = 0; off < data.length; off += chunk) {
            out.write(data, off, Math.min(chunk, data.length - off));
            out.flush();
        }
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

    @Test
    public void appleMvsFullLifecycleFragmentedSeedNonPixelUpdatesAndDirtyRegions() throws Exception {
        // Covers IT-01, IT-05, IT-06, IT-17
        ExecutorService threads = Executors.newFixedThreadPool(2);
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            CountDownLatch keyReceived = new CountDownLatch(1);
            CountDownLatch sendPartials = new CountDownLatch(1);
            Future<?> peer = threads.submit(() -> {
                try (Socket s = server.accept()) {
                    s.setSoTimeout(5000);
                    var in = new DataInputStream(new BufferedInputStream(s.getInputStream()));
                    var out = new DataOutputStream(new BufferedOutputStream(s.getOutputStream()));
                    int[] encs = handshake(in, out, true, 16, 8);
                    assertEquals(EncodingId.ARD_MVS, encs[0]);
                    assertEquals(EncodingId.ARD_THOUSANDS, encs[1]);
                    readAppleInitialRequest(in);

                    // 1. Quantization update (0x02, 0x0 rect, all 16s = default Y DC) fragmented in 5-byte chunks!
                    // Must NOT emit a validated frame or complete seed!
                    ByteArrayOutputStream m1 = new ByteArrayOutputStream();
                    DataOutputStream d1 = new DataOutputStream(m1);
                    d1.writeByte(0); d1.writeByte(0); d1.writeShort(1);
                    writeMvsRect(d1, 0, 0, 0, 0, quantUpdate(16));
                    writeFragmented(out, m1.toByteArray(), 5);

                    // 2. Partial-rect Full Update covering ONLY left half (0..7, 0..7): still incomplete!
                    ByteArrayOutputStream m2 = new ByteArrayOutputStream();
                    DataOutputStream d2 = new DataOutputStream(m2);
                    d2.writeByte(0); d2.writeByte(0); d2.writeShort(1);
                    writeMvsRect(d2, 0, 0, 8, 8, full8x8Gray());
                    writeFragmented(out, m2.toByteArray(), 3);

                    // 3. Partial-rect Full Update covering right half (8..15, 0..7): completes seed!
                    ByteArrayOutputStream m3 = new ByteArrayOutputStream();
                    DataOutputStream d3 = new DataOutputStream(m3);
                    d3.writeByte(0); d3.writeByte(0); d3.writeShort(1);
                    writeMvsRect(d3, 8, 0, 8, 8, full8x8Gray());
                    writeFragmented(out, m3.toByteArray(), 3);

                    assertTrue(sendPartials.await(5, TimeUnit.SECONDS));

                    // 4. All-Skip Partial Update (NO_PIXEL_CHANGE): must NOT emit frame or increment received!
                    out.writeByte(0); out.writeByte(0); out.writeShort(1);
                    writeMvsRect(out, 0, 0, 16, 8, partial16x8AllSkip());
                    out.flush();

                    // 5. Partial DCT changing ONLY tile 0 to REDDISH (dirty region = 8x8 at 0,0!)
                    out.writeByte(0); out.writeByte(0); out.writeShort(1);
                    writeMvsRect(out, 0, 0, 16, 8, partial16x8CrUp());
                    out.flush();

                    // 6. Wait for concurrent keyboard input (IT-17)
                    while (true) {
                        int msg = in.read();
                        if (msg == -1) break;
                        if (msg == 4) {
                            in.readUnsignedByte();
                            in.readUnsignedShort();
                            int key = in.readInt();
                            if (key == 0x0041) keyReceived.countDown();
                        } else if (msg == 5) {
                            in.readFully(new byte[5]);
                        }
                    }
                    return null;
                }
            });

            BlockingQueue<List<FrameRegion>> regionQueue = new LinkedBlockingQueue<>();
            BlockingQueue<int[]> frameQueue = new LinkedBlockingQueue<>();
            List<String> mvsLogs = new CopyOnWriteArrayList<>();
            AtomicReference<EncodingCapabilities> capsRef = new AtomicReference<>();
            SessionMetrics metrics = new SessionMetrics(System::nanoTime);

            try (RfbClient client = new RfbClient("127.0.0.1", server.getLocalPort(), "", "",
                    AuthMode.AUTO, new DesktopEvents() {
                @Override public SessionMetrics metrics() { return metrics; }
                @Override public boolean usesFrameRegions() { return true; }
                @Override public void onConnected(String n, int w, int h) { }
                @Override public void onEncodingCapabilities(EncodingCapabilities c) { capsRef.set(c); }
                @Override public void onFrame(int w, int h, int[] px) { }
                @Override public void onValidatedFrame(long g, long seq, int w, int h,
                                                       List<FrameRegion> regions, int[] px) {
                    regionQueue.add(regions == null ? List.of() : regions);
                    frameQueue.add(px.clone());
                }
                @Override public void onError(BusinessException e) { fail("Unexpected error: " + e); }
                @Override public void onDisconnected() { }
                @Override public void onDiagnostic(LogLevel l, String m) { }
                @Override public void onDiagnostic(LogLevel l, String cat, String m) {
                    if ("MVS".equals(cat)) mvsLogs.add(m);
                }
            })) {
                client.setEncodingMode(EncodingMode.ARD_MVS_PREFERRED);
                Future<?> run = threads.submit(client::runBlocking);
                try {
                    // Wait for first validated complete frame (only emitted after right half completes seed!)
                    int[] seedFrame = frameQueue.poll(5, TimeUnit.SECONDS);
                    assertNotNull(seedFrame);
                    assertEquals(GRAY, seedFrame[0]);
                    assertEquals(GRAY, seedFrame[8]);
                    // Quantization (m1) did NOT increment received; left half (m2) + right half (m3) = 2!
                    assertEquals(2, metrics.snapshot(false).received());
                    assertTrue(capsRef.get().observedArdMvs());

                    // Release All-Skip + Partial DCT and send concurrent key event
                    sendPartials.countDown();
                    assertNotNull(client.sendKey(0x0041, true));
                    assertTrue(keyReceived.await(5, TimeUnit.SECONDS));

                    // Only Partial DCT (NOT All-Skip!) should deliver a second validated frame
                    int[] partialFrame = frameQueue.poll(5, TimeUnit.SECONDS);
                    List<FrameRegion> regions = regionQueue.poll(5, TimeUnit.SECONDS); // pop seed regions
                    regions = regionQueue.poll(5, TimeUnit.SECONDS);                   // pop partial regions
                    assertNotNull(partialFrame);
                    assertNotNull(regions);
                    assertEquals(1, regions.size());
                    assertEquals(0, regions.get(0).x);
                    assertEquals(0, regions.get(0).y);
                    assertEquals(8, regions.get(0).width);
                    assertEquals(8, regions.get(0).height);
                    assertEquals(REDDISH, partialFrame[0]);
                    assertEquals(GRAY, partialFrame[8]);
                    // All-Skip (m4) did NOT inflate received frame count; only Partial DCT (m5) incremented it to 3!
                    assertEquals(3, metrics.snapshot(false).received());

                    EncodingStatistics stats = metrics.encodingSnapshot(false);
                    assertTrue(stats.observedArdMvs());
                    MvsStats mvs = stats.mvs();
                    assertNotNull(mvs);
                    assertEquals(1L, mvs.quantUpdates());
                    assertEquals(2L, mvs.fullUpdates());
                    assertEquals(2L, mvs.partialUpdates());
                    assertEquals(1, mvs.populatedCacheSlots());
                    assertTrue(mvsLogs.stream().anyMatch(s -> s.contains("MVS negotiated")));
                    assertTrue(mvsLogs.stream().anyMatch(s -> s.contains("MVS first observed")));
                    assertTrue(mvsLogs.stream().anyMatch(s -> s.contains("MVS baseline established")));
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

    @Test
    public void standardServerNeverSeesMvsAndUnadvertisedMvsRejectedAndIgnoredMvsStaysUnobserved()
            throws Exception {
        // Covers IT-02, IT-03, IT-04
        ExecutorService threads = Executors.newFixedThreadPool(2);
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            // 1. Standard RFB 003.008 under ARD_MVS_PREFERRED -> must NOT advertise 1011 or 1002
            Future<?> stdPeer = threads.submit(() -> {
                try (Socket s = server.accept()) {
                    s.setSoTimeout(5000);
                    var in = new DataInputStream(new BufferedInputStream(s.getInputStream()));
                    var out = new DataOutputStream(new BufferedOutputStream(s.getOutputStream()));
                    int[] encs = handshake(in, out, false, 8, 8);
                    assertEquals(EncodingId.ZRLE, encs[0]);
                    for (int enc : encs) assertFalse(EncodingId.isAppleEncoding(enc));
                    assertEquals(3, in.readUnsignedByte());
                    in.readFully(new byte[9]);
                    out.writeByte(0); out.writeByte(0); out.writeShort(1);
                    out.writeShort(0); out.writeShort(0); out.writeShort(8); out.writeShort(8);
                    out.writeInt(EncodingId.RAW);
                    out.write(new byte[8 * 8 * 2]);
                    out.flush();
                    while (in.read() != -1) { }
                    return null;
                }
            });
            CountDownLatch gotStdFrame = new CountDownLatch(1);
            AtomicReference<EncodingCapabilities> stdCaps = new AtomicReference<>();
            try (RfbClient client = new RfbClient("127.0.0.1", server.getLocalPort(), "", "",
                    AuthMode.AUTO, new DesktopEvents() {
                @Override public void onConnected(String n, int w, int h) { }
                @Override public void onEncodingCapabilities(EncodingCapabilities c) { stdCaps.set(c); }
                @Override public void onFrame(int w, int h, int[] px) { gotStdFrame.countDown(); }
                @Override public void onError(BusinessException e) { fail("Unexpected: " + e); }
                @Override public void onDisconnected() { }
                @Override public void onDiagnostic(LogLevel l, String m) { }
            })) {
                client.setEncodingMode(EncodingMode.ARD_MVS_PREFERRED);
                Future<?> run = threads.submit(client::runBlocking);
                try {
                    assertTrue(gotStdFrame.await(5, TimeUnit.SECONDS));
                    assertFalse(stdCaps.get().observedArdMvs());
                } finally {
                    client.close();
                    run.get(5, TimeUnit.SECONDS);
                }
            }
            stdPeer.get(5, TimeUnit.SECONDS);

            // 2. Apple 003.889 under AUTO (COMPATIBLE) sending unadvertised 1011 -> rejected!
            Future<?> roguePeer = threads.submit(() -> {
                try (Socket s = server.accept()) {
                    s.setSoTimeout(5000);
                    var in = new DataInputStream(new BufferedInputStream(s.getInputStream()));
                    var out = new DataOutputStream(new BufferedOutputStream(s.getOutputStream()));
                    int[] encs = handshake(in, out, true, 16, 8);
                    for (int enc : encs) assertFalse(enc == EncodingId.ARD_MVS);
                    readAppleInitialRequest(in);
                    out.writeByte(0); out.writeByte(0); out.writeShort(1);
                    writeMvsRect(out, 0, 0, 16, 8, full16x8Gray());
                    out.flush();
                    while (in.read() != -1) { }
                    return null;
                }
            });
            AtomicReference<BusinessException> rogueErr = new AtomicReference<>();
            AtomicInteger rogueFrames = new AtomicInteger();
            try (RfbClient client = new RfbClient("127.0.0.1", server.getLocalPort(), "", "",
                    AuthMode.AUTO, new DesktopEvents() {
                @Override public void onConnected(String n, int w, int h) { }
                @Override public void onFrame(int w, int h, int[] px) { rogueFrames.incrementAndGet(); }
                @Override public void onError(BusinessException e) { rogueErr.set(e); }
                @Override public void onDisconnected() { }
                @Override public void onDiagnostic(LogLevel l, String m) { }
            })) {
                client.setEncodingMode(EncodingMode.AUTO);
                client.runBlocking();
            }
            roguePeer.get(5, TimeUnit.SECONDS);
            assertEquals(0, rogueFrames.get());
            assertNotNull(rogueErr.get());
            assertNotNull(rogueErr.get().encodingFailure());
            assertEquals(EncodingId.ARD_MVS, rogueErr.get().encodingFailure().encodingId);
            assertEquals("UNADVERTISED_ENCODING", rogueErr.get().encodingFailure().reason);
        } finally {
            threads.shutdownNow();
        }
    }

    @Test
    public void mixedCodecResizeDisplaySwitchAndNonAlignedMultiDisplayOverLoopbackTcp() throws Exception {
        // Covers IT-07, IT-08, IT-09, IT-10
        ExecutorService threads = Executors.newFixedThreadPool(2);
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            Future<?> peer = threads.submit(() -> {
                Deflater zlibDef = new Deflater(Deflater.BEST_SPEED);
                try (Socket s = server.accept()) {
                    s.setSoTimeout(5000);
                    var in = new DataInputStream(new BufferedInputStream(s.getInputStream()));
                    var out = new DataOutputStream(new BufferedOutputStream(s.getOutputStream()));
                    handshake(in, out, true, 16, 8);
                    readAppleInitialRequest(in);

                    // Frame 1 (IT-07): MVS Full + Partial DCT (populates cache slot 1 = REDDISH) + Zlib on tile 1
                    out.writeByte(0); out.writeByte(0); out.writeShort(3);
                    writeMvsRect(out, 0, 0, 16, 8, full16x8Gray());
                    writeMvsRect(out, 0, 0, 16, 8, partial16x8CrUp()); // slot 1 = REDDISH
                    out.writeShort(8); out.writeShort(0); out.writeShort(8); out.writeShort(8);
                    out.writeInt(EncodingId.ZLIB);
                    byte[] rawBlue = new byte[8 * 8 * 2]; // RGB565 pure blue (0x001f LE)
                    for (int i = 0; i < 64; i++) rawBlue[i * 2] = 0x1f;
                    byte[] zBlue = compress(zlibDef, rawBlue);
                    out.writeInt(zBlue.length); out.write(zBlue);
                    out.flush();

                    // Frame 2 (IT-09): Apple DisplayInfo2 same-size display switch (activeDisplay 101 -> 202),
                    // followed by new MVS Full + Partial Cache reusing pre-switch slot 1!
                    out.writeByte(0); out.writeByte(0); out.writeShort(3);
                    writeAppleDisplayInfo2(out, 16, 8, 101);
                    writeAppleDisplayInfo2(out, 16, 8, 202);
                    writeMvsRect(out, 0, 0, 16, 8, full16x8Gray());
                    out.flush();

                    // Frame 3 (IT-08 & IT-10): DesktopSize resize to 32x16 + non-aligned (16,3) MVS Full +
                    // (0,0) MVS Full + Partial Cache slot 1 surviving BOTH DisplayInfo2 switch AND resize!
                    out.writeByte(0); out.writeByte(0); out.writeShort(4);
                    out.writeShort(0); out.writeShort(0); out.writeShort(32); out.writeShort(16);
                    out.writeInt(EncodingId.DESKTOP_SIZE);
                    // Fill whole 32x16 white via Raw first so framebuffer completes cleanly, then non-aligned MVS
                    out.writeShort(0); out.writeShort(0); out.writeShort(32); out.writeShort(16);
                    out.writeInt(EncodingId.RAW);
                    byte[] white = new byte[32 * 16 * 2];
                    Arrays.fill(white, (byte) 0xff);
                    out.write(white);
                    writeMvsRect(out, 16, 3, 16, 8, full16x8Gray());
                    writeMvsRect(out, 16, 3, 16, 8, partial16x8Cache1OnTile1()); // reuses pre-resize slot 1!
                    out.flush();

                    while (in.read() != -1) { }
                    return null;
                } finally {
                    zlibDef.end();
                }
            });

            BlockingQueue<int[]> frames = new LinkedBlockingQueue<>();
            try (RfbClient client = new RfbClient("127.0.0.1", server.getLocalPort(), "", "",
                    AuthMode.AUTO, new DesktopEvents() {
                @Override public void onConnected(String n, int w, int h) { }
                @Override public void onFrame(int w, int h, int[] px) { frames.add(px.clone()); }
                @Override public void onError(BusinessException e) { fail("Unexpected: " + e); }
                @Override public void onDisconnected() { }
                @Override public void onDiagnostic(LogLevel l, String m) { }
            })) {
                client.setEncodingMode(EncodingMode.ARD_MVS_PREFERRED);
                Future<?> run = threads.submit(client::runBlocking);
                try {
                    int[] f1 = frames.poll(5, TimeUnit.SECONDS);
                    assertNotNull(f1);
                    assertEquals(REDDISH, f1[0]);
                    assertEquals(0xff0000ff, f1[8]); // Zlib blue tile survived!

                    int[] f2 = frames.poll(5, TimeUnit.SECONDS);
                    assertNotNull(f2);
                    assertEquals(GRAY, f2[0]);

                    int[] f3 = frames.poll(5, TimeUnit.SECONDS);
                    assertNotNull(f3);
                    assertEquals(32 * 16, f3.length);
                    assertEquals(GRAY, f3[3 * 32 + 16]);      // non-aligned (16,3) tile 0
                    assertEquals(REDDISH, f3[3 * 32 + 24]);   // tile 1 loaded pre-resize cache slot 1!
                    assertEquals(0xffffffff, f3[2 * 32 + 16]); // untouched row above (16,3)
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

    @Test
    public void sessionServiceMvsFallbackLadderRespectsAutoReconnectAndPendingModeChange() throws Exception {
        // Covers IT-11, IT-12, IT-13, IT-14, IT-15, IT-16
        ExecutorService reader = Executors.newSingleThreadExecutor();
        ExecutorService serverPool = Executors.newCachedThreadPool();
        BlockingQueue<Runnable> ui = new LinkedBlockingQueue<>();
        try (ServerSocket server = new ServerSocket(0, 4, InetAddress.getLoopbackAddress())) {
            List<int[]> advertisedPerConn = new CopyOnWriteArrayList<>();
            AtomicInteger connNum = new AtomicInteger();
            CountDownLatch dropConn3 = new CountDownLatch(1);

            Future<?> peer = serverPool.submit(() -> {
                for (int c = 0; c < 4; c++) {
                    try (Socket s = server.accept()) {
                        s.setSoTimeout(5000);
                        int idx = connNum.incrementAndGet();
                        var in = new DataInputStream(new BufferedInputStream(s.getInputStream()));
                        var out = new DataOutputStream(new BufferedOutputStream(s.getOutputStream()));
                        int[] encs = handshake(in, out, true, 16, 8);
                        advertisedPerConn.add(encs);
                        readAppleInitialRequest(in);

                        if (idx == 1) {
                            // Conn 1 (ARD_MVS_PREFERRED): corrupt MVS -> auto-fallback to ARD_THOUSANDS_PREFERRED
                            out.writeByte(0); out.writeByte(0); out.writeShort(1);
                            writeMvsRect(out, 0, 0, 16, 8, new byte[]{0x01, 14, 19, 0, 0, 0, 0, 0});
                            out.flush();
                        } else if (idx == 2) {
                            // Conn 2 (ARD_THOUSANDS_PREFERRED): corrupt 1002 -> auto-fallback to ZRLE_PREFERRED
                            out.writeByte(0); out.writeByte(0); out.writeShort(1);
                            out.writeShort(0); out.writeShort(0); out.writeShort(16); out.writeShort(8);
                            out.writeInt(EncodingId.ARD_THOUSANDS);
                            out.writeInt(4); out.write(new byte[]{0x00, 0x01, 0x02, 0x03});
                            out.flush();
                        } else if (idx == 3) {
                            // Conn 3 (ZRLE_PREFERRED): valid Raw frame, then drop TCP once test requests it
                            out.writeByte(0); out.writeByte(0); out.writeShort(1);
                            out.writeShort(0); out.writeShort(0); out.writeShort(16); out.writeShort(8);
                            out.writeInt(EncodingId.RAW);
                            out.write(new byte[16 * 8 * 2]);
                            out.flush();
                            dropConn3.await(5, TimeUnit.SECONDS);
                        } else {
                            // Conn 4: pending EncodingMode change -> COMPATIBLE applied cleanly on reconnect!
                            out.writeByte(0); out.writeByte(0); out.writeShort(1);
                            out.writeShort(0); out.writeShort(0); out.writeShort(16); out.writeShort(8);
                            out.writeInt(EncodingId.RAW);
                            out.write(new byte[16 * 8 * 2]);
                            out.flush();
                            while (in.read() != -1) { }
                        }
                    } catch (IOException | InterruptedException ignored) { }
                }
                return null;
            });

            ConnectionProfile profile = new ConnectionProfile("p1", "Mac", "127.0.0.1",
                    server.getLocalPort(), "", AuthMode.AUTO, ConnectionMode.DIRECT, 0, 0);
            io.github.externalvnc.common.QualitySettings autoRetry =
                    new io.github.externalvnc.common.QualitySettings(
                            io.github.externalvnc.common.QualityMode.AUTO, 0, 0,
                            io.github.externalvnc.common.QualitySettings.Color.MODE_DEFAULT, true);
            AtomicReference<ViewerSettings> savedSettings = new AtomicReference<>(
                    new ViewerSettings(true, true, autoRetry,
                            EncodingMode.ARD_MVS_PREFERRED, 1f, 2f, 2.5f, 4f, .5f));
            SessionService service = new SessionService(
                    new RemoteSession((p, u, pass, m, e) -> new RfbClient(p.host, p.port, u, pass, m, e)),
                    new SavedProfiles(singleProfileStore(profile)),
                    new SavedPasswords(emptyPasswordStore()),
                    new ViewerPreferences(refSettingsStore(savedSettings)),
                    reader, ui::add, (lvl, cat, msg) -> { }, err -> { },
                    System::nanoTime, () -> 0.5, (delayMs, task) -> {
                        ui.add(task);
                        return () -> { };
                    });
            AtomicInteger framesSeen = new AtomicInteger();
            service.attach(new SessionService.Observer() {
                @Override public void onState(SessionService.State state) { }
                @Override public void onFrame(SessionService.Frame frame) {
                    service.frameApplied(frame, 0);
                    framesSeen.incrementAndGet();
                }
                @Override public void onCursor(int x, int y) { }
                @Override public void onDisplaysChanged() { }
            });

            try {
                service.start("p1", null);
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                while ((connNum.get() < 3 || framesSeen.get() < 1 || service.state() != SessionService.State.CONNECTED)
                        && System.nanoTime() < deadline) {
                    Runnable r = ui.poll(50, TimeUnit.MILLISECONDS);
                    if (r != null) r.run();
                }
                assertEquals(SessionService.State.CONNECTED, service.state());
                assertEquals(3, advertisedPerConn.size());
                assertEquals(EncodingId.ARD_MVS, advertisedPerConn.get(0)[0]);
                assertEquals(EncodingId.ARD_THOUSANDS, advertisedPerConn.get(1)[0]);
                assertEquals(EncodingId.ZRLE, advertisedPerConn.get(2)[0]);
                // User's saved EncodingMode must NEVER be mutated by automatic fallback!
                assertEquals(EncodingMode.ARD_MVS_PREFERRED, savedSettings.get().encodingMode);

                // IT-16: Change EncodingMode -> COMPATIBLE while connected (no silent disconnect!), then trigger drop
                service.changeEncodingMode(EncodingMode.COMPATIBLE);
                assertEquals(SessionService.State.CONNECTED, service.state());
                int beforeFrames = framesSeen.get();
                dropConn3.countDown();
                deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                while ((connNum.get() < 4 || framesSeen.get() <= beforeFrames
                        || service.state() != SessionService.State.CONNECTED)
                        && System.nanoTime() < deadline) {
                    Runnable r = ui.poll(50, TimeUnit.MILLISECONDS);
                    if (r != null) r.run();
                }
                assertEquals(SessionService.State.CONNECTED, service.state());
                assertEquals(4, advertisedPerConn.size());
                assertEquals(EncodingId.ZLIB, advertisedPerConn.get(3)[0]);
            } finally {
                service.disconnect();
            }
            peer.get(10, TimeUnit.SECONDS);
        } finally {
            reader.shutdownNow();
            serverPool.shutdownNow();
        }
    }

    @Test
    public void mvsFailureWithAutoReconnectDisabledStopsCleanlyAndAllowsManualDowngradedRetry() throws Exception {
        // Covers IT-13: autoReconnect=false MUST NOT auto-reconnect on MVS failure, and retryNow() uses ARD_THOUSANDS
        ExecutorService reader = Executors.newSingleThreadExecutor();
        ExecutorService serverPool = Executors.newCachedThreadPool();
        BlockingQueue<Runnable> ui = new LinkedBlockingQueue<>();
        try (ServerSocket server = new ServerSocket(0, 2, InetAddress.getLoopbackAddress())) {
            List<int[]> advertisedPerConn = new CopyOnWriteArrayList<>();
            AtomicInteger connNum = new AtomicInteger();

            Future<?> peer = serverPool.submit(() -> {
                for (int c = 0; c < 2; c++) {
                    try (Socket s = server.accept()) {
                        s.setSoTimeout(5000);
                        int idx = connNum.incrementAndGet();
                        var in = new DataInputStream(new BufferedInputStream(s.getInputStream()));
                        var out = new DataOutputStream(new BufferedOutputStream(s.getOutputStream()));
                        advertisedPerConn.add(handshake(in, out, true, 16, 8));
                        readAppleInitialRequest(in);
                        if (idx == 1) {
                            out.writeByte(0); out.writeByte(0); out.writeShort(1);
                            writeMvsRect(out, 0, 0, 16, 8, new byte[]{0x01, 14, 19, 0, 0, 0, 0, 0});
                            out.flush();
                        } else {
                            out.writeByte(0); out.writeByte(0); out.writeShort(1);
                            out.writeShort(0); out.writeShort(0); out.writeShort(16); out.writeShort(8);
                            out.writeInt(EncodingId.RAW);
                            out.write(new byte[16 * 8 * 2]);
                            out.flush();
                            while (in.read() != -1) { }
                        }
                    } catch (IOException ignored) { }
                }
                return null;
            });

            ConnectionProfile profile = new ConnectionProfile("p1", "Mac", "127.0.0.1",
                    server.getLocalPort(), "", AuthMode.AUTO, ConnectionMode.DIRECT, 0, 0);
            io.github.externalvnc.common.QualitySettings noRetry =
                    new io.github.externalvnc.common.QualitySettings(
                            io.github.externalvnc.common.QualityMode.AUTO, 0, 0,
                            io.github.externalvnc.common.QualitySettings.Color.MODE_DEFAULT, false);
            AtomicReference<ViewerSettings> savedSettings = new AtomicReference<>(
                    new ViewerSettings(true, true, noRetry,
                            EncodingMode.ARD_MVS_PREFERRED, 1f, 2f, 2.5f, 4f, .5f));
            SessionService service = new SessionService(
                    new RemoteSession((p, u, pass, m, e) -> new RfbClient(p.host, p.port, u, pass, m, e)),
                    new SavedProfiles(singleProfileStore(profile)),
                    new SavedPasswords(emptyPasswordStore()),
                    new ViewerPreferences(refSettingsStore(savedSettings)),
                    reader, ui::add, (lvl, cat, msg) -> { }, err -> { },
                    System::nanoTime, () -> 0.5, (delayMs, task) -> {
                        if (delayMs == 0) ui.add(task);
                        return () -> { };
                    });
            AtomicInteger framesSeen = new AtomicInteger();
            service.attach(new SessionService.Observer() {
                @Override public void onState(SessionService.State state) { }
                @Override public void onFrame(SessionService.Frame frame) { framesSeen.incrementAndGet(); }
                @Override public void onCursor(int x, int y) { }
                @Override public void onDisplaysChanged() { }
            });

            try {
                service.start("p1", null);
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (service.state() != SessionService.State.FAILED && System.nanoTime() < deadline) {
                    Runnable r = ui.poll(50, TimeUnit.MILLISECONDS);
                    if (r != null) r.run();
                }
                assertEquals(SessionService.State.FAILED, service.state());
                assertEquals(1, connNum.get());
                assertTrue(service.canRetry());
                assertEquals(EncodingMode.ARD_THOUSANDS_PREFERRED,
                        service.transportStatus().encoding().effectiveMode());

                assertTrue(service.retryNow());
                deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while ((framesSeen.get() < 1 || service.state() != SessionService.State.CONNECTED)
                        && System.nanoTime() < deadline) {
                    Runnable r = ui.poll(50, TimeUnit.MILLISECONDS);
                    if (r != null) r.run();
                }
                assertEquals(SessionService.State.CONNECTED, service.state());
                assertEquals(EncodingId.ARD_MVS, advertisedPerConn.get(0)[0]);
                assertEquals(EncodingId.ARD_THOUSANDS, advertisedPerConn.get(1)[0]);
                assertEquals(EncodingMode.ARD_MVS_PREFERRED, savedSettings.get().encodingMode);
            } finally {
                service.disconnect();
            }
            peer.get(5, TimeUnit.SECONDS);
        } finally {
            reader.shutdownNow();
            serverPool.shutdownNow();
        }
    }

    @Test
    public void mvsLoopbackSoak250FramesMaintainsMemoryStabilityAndReleasesOnClose() throws Exception {
        // Covers IT-19: 250 consecutive MVS frames (Quant + Full + Partial DCT/Cache/Skip) over real loopback TCP
        ExecutorService threads = Executors.newFixedThreadPool(2);
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            int totalFrames = 250;
            Future<?> peer = threads.submit(() -> {
                try (Socket s = server.accept()) {
                    s.setSoTimeout(10000);
                    var in = new DataInputStream(new BufferedInputStream(s.getInputStream()));
                    var out = new DataOutputStream(new BufferedOutputStream(s.getOutputStream()));
                    handshake(in, out, true, 16, 8);
                    readAppleInitialRequest(in);

                    byte[] full = full16x8Gray();
                    byte[] crUp = partial16x8CrUp();
                    byte[] cache1 = partial16x8Cache1OnTile1();
                    byte[] quant = quantUpdate(16);

                    for (int f = 0; f < totalFrames; f++) {
                        if (f % 50 == 0) {
                            out.writeByte(0); out.writeByte(0); out.writeShort(2);
                            writeMvsRect(out, 0, 0, 0, 0, quant);
                            writeMvsRect(out, 0, 0, 16, 8, full);
                        } else if ((f & 1) == 1) {
                            out.writeByte(0); out.writeByte(0); out.writeShort(1);
                            writeMvsRect(out, 0, 0, 16, 8, crUp);
                        } else {
                            out.writeByte(0); out.writeByte(0); out.writeShort(1);
                            writeMvsRect(out, 0, 0, 16, 8, cache1);
                        }
                        out.flush();
                    }
                    while (in.read() != -1) { }
                    return null;
                }
            });

            CountDownLatch done = new CountDownLatch(totalFrames);
            SessionMetrics metrics = new SessionMetrics(System::nanoTime);
            try (RfbClient client = new RfbClient("127.0.0.1", server.getLocalPort(), "", "",
                    AuthMode.AUTO, new DesktopEvents() {
                @Override public SessionMetrics metrics() { return metrics; }
                @Override public void onConnected(String n, int w, int h) { }
                @Override public void onFrame(int w, int h, int[] px) { done.countDown(); }
                @Override public void onError(BusinessException e) { fail("Soak error: " + e); }
                @Override public void onDisconnected() { }
                @Override public void onDiagnostic(LogLevel l, String m) { }
            })) {
                client.setEncodingMode(EncodingMode.ARD_MVS_PREFERRED);
                Future<?> run = threads.submit(client::runBlocking);
                try {
                    assertTrue("250-frame MVS soak timed out", done.await(15, TimeUnit.SECONDS));
                    MvsStats mvs = metrics.encodingSnapshot(false).mvs();
                    assertNotNull(mvs);
                    assertEquals(5L, mvs.quantUpdates());
                    assertEquals(5L, mvs.fullUpdates());
                    assertEquals(245L, mvs.partialUpdates());
                    assertTrue(mvs.renderCacheHits() > 100);
                    assertEquals(0L, mvs.invalidCacheRefs());
                    assertEquals(0L, mvs.baselineMissing());
                    assertTrue(mvs.estimatedMemoryBytes() < 12L * 1024L * 1024L);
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

    private static void writeAppleDisplayInfo2(DataOutputStream out, int w, int h, int activeId) throws IOException {
        writeAppleDisplayInfo2(out, w, h, activeId, activeId);
    }

    private static void writeAppleDisplayInfo2(DataOutputStream out, int w, int h, int activeId, int... displays) throws IOException {
        out.writeShort(0); out.writeShort(0); out.writeShort(w); out.writeShort(h);
        out.writeInt(EncodingId.ARD_DISPLAY_INFO_2);
        out.writeShort(20 + 56 * displays.length);
        out.writeShort(1); out.writeInt(0);
        out.writeShort(w); out.writeShort(h);
        out.writeInt(activeId);
        out.writeInt(0);
        out.writeShort(displays.length);
        for (int display : displays) {
            out.writeDouble(1); out.writeDouble(1);
            out.writeInt(display);
            for (int g = 0; g < 2; g++) {
                out.writeShort(0); out.writeShort(0); out.writeShort(h); out.writeShort(w);
            }
            out.writeInt(1);
            out.write(new byte[16]);
        }
    }

    private static ProfileStore singleProfileStore(ConnectionProfile profile) {
        return new ProfileStore() {
            @Override public List<ConnectionProfile> list() { return List.of(profile); }
            @Override public ConnectionProfile find(String id) { return profile; }
            @Override public String defaultId() { return profile.id; }
            @Override public void upsert(ConnectionProfile v) { }
            @Override public void makeDefault(String id) { }
            @Override public void remove(String id) { }
        };
    }

    private static PasswordStore emptyPasswordStore() {
        return new PasswordStore() {
            @Override public boolean hasSavedPassword(String id) { return false; }
            @Override public String load(String id) { return null; }
            @Override public void save(String id, String pw) { }
            @Override public void remove(String id) { }
        };
    }

    private static ViewerSettingsStore refSettingsStore(AtomicReference<ViewerSettings> ref) {
        return new ViewerSettingsStore() {
            @Override public ViewerSettings read(ViewerSettings defaults) { return ref.get(); }
            @Override public void save(ViewerSettings settings) { ref.set(settings); }
        };
    }
}
