package io.github.externalvnc.repo.manager.rfb;

import io.github.externalvnc.common.AuthMode;
import io.github.externalvnc.common.BusinessException;
import io.github.externalvnc.common.ConnectionMode;
import io.github.externalvnc.common.ConnectionProfile;
import io.github.externalvnc.common.DesktopEvents;
import io.github.externalvnc.common.EncodingCapabilities;
import io.github.externalvnc.common.EncodingMode;
import io.github.externalvnc.common.EncodingStatistics;
import io.github.externalvnc.common.LogLevel;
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
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.Deflater;
import org.junit.Test;
import static org.junit.Assert.*;

/**
 * End-to-end RFB protocol integration tests covering IT-01..IT-14, UT-02, UT-30 and UT-35.
 */
public class EncodingProtocolIntegrationTest {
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
        out.writeInt(4); out.writeBytes("Test"); out.flush();
        byte[] pf = new byte[20];
        in.readFully(pf);
        assertEquals(0, pf[0]);
        assertEquals(2, in.readUnsignedByte());
        assertEquals(0, in.readUnsignedByte());
        int[] encs = new int[in.readUnsignedShort()];
        for (int i = 0; i < encs.length; i++) encs[i] = in.readInt();
        return encs;
    }

    private static boolean readUpdateRequest(DataInputStream in, boolean apple) throws IOException {
        int type = in.readUnsignedByte();
        assertEquals(3, type);
        boolean inc = in.readBoolean();
        in.readFully(new byte[8]);
        if (apple && !inc) {
            assertEquals(0x09, in.readUnsignedByte());
            in.readFully(new byte[15]);
        }
        return inc;
    }

    private static void rectHeader(DataOutputStream out, int x, int y, int w, int h, int enc) throws IOException {
        out.writeShort(x); out.writeShort(y); out.writeShort(w); out.writeShort(h); out.writeInt(enc);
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

    private static void writeFragmented(OutputStream out, byte[] data, int chunk) throws IOException {
        for (int off = 0; off < data.length; off += chunk) {
            out.write(data, off, Math.min(chunk, data.length - off));
            out.flush();
        }
    }

    @Test public void standardServerSelectsZrleOrFallsBackToZlibAndTracksObservedTruthfully() throws Exception {
        // IT-01 & IT-02 & IT-03 & IT-13:
        // Connection 1: ZRLE_PREFERRED -> server sends multi-message seed split across Raw + Zlib + ZRLE + CopyRect.
        // Connection 2: ZRLE_PREFERRED -> server ignores ZRLE and sends ONLY Zlib -> observed must NOT contain ZRLE!
        ExecutorService threads = Executors.newFixedThreadPool(2);
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            Future<?> peer1 = threads.submit(() -> {
                Deflater zlibDef = new Deflater(Deflater.BEST_SPEED);
                Deflater zrleDef = new Deflater(Deflater.BEST_SPEED);
                try (Socket s = server.accept()) {
                    s.setSoTimeout(5000);
                    var in = new DataInputStream(new BufferedInputStream(s.getInputStream()));
                    var out = new DataOutputStream(new BufferedOutputStream(s.getOutputStream()));
                    int[] encs = handshake(in, out, false, 4, 4);
                    assertEquals(EncodingId.ZRLE, encs[0]);
                    assertFalse(readUpdateRequest(in, false));

                    // IT-13: First frame split across TWO FramebufferUpdate messages!
                    // Message 1: row 0 (Raw red), row 1 (Zlib green)
                    out.writeByte(0); out.writeByte(0); out.writeShort(2);
                    rectHeader(out, 0, 0, 4, 1, EncodingId.RAW);
                    for (int i = 0; i < 4; i++) { out.writeByte(0x00); out.writeByte(0xf8); }
                    rectHeader(out, 0, 1, 4, 1, EncodingId.ZLIB);
                    byte[] zRow = compress(zlibDef, new byte[]{(byte) 0xe0, 0x07, (byte) 0xe0, 0x07, (byte) 0xe0, 0x07, (byte) 0xe0, 0x07});
                    out.writeInt(zRow.length); out.write(zRow);
                    out.flush();
                    assertTrue(readUpdateRequest(in, false));

                    // Message 2: row 2 (ZRLE solid blue), row 3 (CopyRect from row 0)
                    out.writeByte(0); out.writeByte(0); out.writeShort(2);
                    rectHeader(out, 0, 2, 4, 1, EncodingId.ZRLE);
                    byte[] zrRow = compress(zrleDef, new byte[]{1, 0x1f, 0x00});
                    out.writeInt(zrRow.length); out.write(zrRow);
                    rectHeader(out, 0, 3, 4, 1, EncodingId.COPY_RECT);
                    out.writeShort(0); out.writeShort(0);
                    out.flush();
                    while (in.read() != -1) { }
                    return null;
                } finally {
                    zlibDef.end();
                    zrleDef.end();
                }
            });

            BlockingQueue<int[]> frames = new LinkedBlockingQueue<>();
            AtomicReference<EncodingCapabilities> capsRef = new AtomicReference<>();
            SessionMetrics metrics = new SessionMetrics(System::nanoTime);
            try (RfbClient client = new RfbClient("127.0.0.1", server.getLocalPort(), "", "",
                    AuthMode.AUTO, new DesktopEvents() {
                @Override public SessionMetrics metrics() { return metrics; }
                @Override public void onConnected(String n, int w, int h) { }
                @Override public void onEncodingCapabilities(EncodingCapabilities c) { capsRef.set(c); }
                @Override public void onFrame(int w, int h, int[] px) { frames.add(px.clone()); }
                @Override public void onError(BusinessException e) { fail("Unexpected error: " + e); }
                @Override public void onDisconnected() { }
                @Override public void onDiagnostic(LogLevel l, String m) { }
            })) {
                client.setEncodingMode(EncodingMode.ZRLE_PREFERRED);
                Future<?> run = threads.submit(client::runBlocking);
                try {
                    int[] img = frames.poll(5, TimeUnit.SECONDS);
                    assertNotNull(img);
                    assertEquals(16, img.length);
                    assertEquals(0xffff0000, img[0]);  // Raw red
                    assertEquals(0xff00ff00, img[4]);  // Zlib green
                    assertEquals(0xff0000ff, img[8]);  // ZRLE blue
                    assertEquals(0xffff0000, img[12]); // CopyRect red
                    assertEquals(Set.of(EncodingId.RAW, EncodingId.ZLIB, EncodingId.ZRLE, EncodingId.COPY_RECT),
                            capsRef.get().observed());
                    EncodingStatistics stats = metrics.encodingSnapshot(false);
                    assertEquals(4, stats.entries().size());
                } finally {
                    client.close();
                    run.get(5, TimeUnit.SECONDS);
                }
            }
            peer1.get(5, TimeUnit.SECONDS);

            // IT-02: Server ignores ZRLE and falls back to Zlib only.
            Future<?> peer2 = threads.submit(() -> {
                Deflater zlibDef = new Deflater(Deflater.BEST_SPEED);
                try (Socket s = server.accept()) {
                    s.setSoTimeout(5000);
                    var in = new DataInputStream(new BufferedInputStream(s.getInputStream()));
                    var out = new DataOutputStream(new BufferedOutputStream(s.getOutputStream()));
                    int[] encs = handshake(in, out, false, 2, 2);
                    assertEquals(EncodingId.ZRLE, encs[0]);
                    assertFalse(readUpdateRequest(in, false));
                    out.writeByte(0); out.writeByte(0); out.writeShort(1);
                    rectHeader(out, 0, 0, 2, 2, EncodingId.ZLIB);
                    byte[] z = compress(zlibDef, new byte[]{0, (byte) 0xf8, 0, (byte) 0xf8, 0, (byte) 0xf8, 0, (byte) 0xf8});
                    out.writeInt(z.length); out.write(z); out.flush();
                    while (in.read() != -1) { }
                    return null;
                } finally {
                    zlibDef.end();
                }
            });
            frames.clear();
            capsRef.set(null);
            try (RfbClient client = new RfbClient("127.0.0.1", server.getLocalPort(), "", "",
                    AuthMode.AUTO, new DesktopEvents() {
                @Override public void onConnected(String n, int w, int h) { }
                @Override public void onEncodingCapabilities(EncodingCapabilities c) { capsRef.set(c); }
                @Override public void onFrame(int w, int h, int[] px) { frames.add(px.clone()); }
                @Override public void onError(BusinessException e) { fail("Unexpected error: " + e); }
                @Override public void onDisconnected() { }
                @Override public void onDiagnostic(LogLevel l, String m) { }
            })) {
                client.setEncodingMode(EncodingMode.ZRLE_PREFERRED);
                Future<?> run = threads.submit(client::runBlocking);
                try {
                    assertNotNull(frames.poll(5, TimeUnit.SECONDS));
                    assertEquals(Set.of(EncodingId.ZLIB), capsRef.get().observed());
                    assertFalse(capsRef.get().observed().contains(EncodingId.ZRLE));
                } finally {
                    client.close();
                    run.get(5, TimeUnit.SECONDS);
                }
            }
            peer2.get(5, TimeUnit.SECONDS);
        } finally {
            threads.shutdownNow();
        }
    }

    @Test public void appleServerMixedArdThousandsZlibDesktopSizeAndFragmentedTcp() throws Exception {
        // IT-04, IT-05, IT-06, IT-07:
        // Apple 003.889 server receives 1002 first, sends fragmented ARD Thousands + Zlib + DesktopSize resize + input.
        ExecutorService threads = Executors.newFixedThreadPool(2);
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            CountDownLatch keyReceived = new CountDownLatch(1);
            Future<?> peer = threads.submit(() -> {
                Deflater ardDef = new Deflater(Deflater.BEST_SPEED);
                Deflater zlibDef = new Deflater(Deflater.BEST_SPEED);
                try (Socket s = server.accept()) {
                    s.setSoTimeout(5000);
                    var in = new DataInputStream(new BufferedInputStream(s.getInputStream()));
                    OutputStream rawOut = s.getOutputStream();
                    var out = new DataOutputStream(new BufferedOutputStream(rawOut));
                    int[] encs = handshake(in, out, true, 4, 2);
                    assertEquals(EncodingId.ARD_THOUSANDS, encs[0]);
                    assertEquals(EncodingId.ZRLE, encs[1]);
                    assertFalse(readUpdateRequest(in, true));

                    // Build update with ARD Thousands (top row) + Zlib (bottom row), delivered in 3-byte TCP chunks (IT-07).
                    ByteArrayOutputStream packet = new ByteArrayOutputStream();
                    DataOutputStream p = new DataOutputStream(packet);
                    p.writeByte(0); p.writeByte(0); p.writeShort(2);
                    rectHeader(p, 0, 0, 4, 1, EncodingId.ARD_THOUSANDS);
                    byte[] rgb555Top = {0x7c, 0x00, 0x03, (byte) 0xe0, 0x00, 0x1f, 0x7f, (byte) 0xff};
                    byte[] ardComp = compress(ardDef, rgb555Top);
                    p.writeInt(ardComp.length); p.write(ardComp);
                    rectHeader(p, 0, 1, 4, 1, EncodingId.ZLIB);
                    byte[] rgb565Bot = {0x1f, 0x00, (byte) 0xe0, 0x07, 0x00, (byte) 0xf8, 0x00, 0x00};
                    byte[] zComp = compress(zlibDef, rgb565Bot);
                    p.writeInt(zComp.length); p.write(zComp);
                    writeFragmented(rawOut, packet.toByteArray(), 3);

                    // IT-06: Resize via DesktopSize (-223) + ARD Thousands new generation in same update.
                    ByteArrayOutputStream resizePkt = new ByteArrayOutputStream();
                    DataOutputStream rp = new DataOutputStream(resizePkt);
                    rp.writeByte(0); rp.writeByte(0); rp.writeShort(2);
                    rectHeader(rp, 0, 0, 2, 2, EncodingId.DESKTOP_SIZE);
                    rectHeader(rp, 0, 0, 2, 2, EncodingId.ARD_THOUSANDS);
                    byte[] ard2 = compress(ardDef, new byte[]{0x03, (byte) 0xe0, 0x03, (byte) 0xe0, 0x03, (byte) 0xe0, 0x03, (byte) 0xe0});
                    rp.writeInt(ard2.length); rp.write(ard2);
                    writeFragmented(rawOut, resizePkt.toByteArray(), 5);

                    // Read resize full refresh + key event to confirm AutoFBUpdate & input work alongside 1002.
                    for (int t; (t = in.read()) != -1;) {
                        if (t == 3) { in.readFully(new byte[9]); }
                        else if (t == 0x09) { in.readFully(new byte[15]); }
                        else if (t == 4) {
                            in.readUnsignedByte(); in.readUnsignedShort();
                            if (in.readInt() == 0x61) keyReceived.countDown();
                        }
                    }
                    return null;
                } finally {
                    ardDef.end();
                    zlibDef.end();
                }
            });

            BlockingQueue<int[]> frames = new LinkedBlockingQueue<>();
            AtomicReference<EncodingCapabilities> capsRef = new AtomicReference<>();
            try (RfbClient client = new RfbClient("127.0.0.1", server.getLocalPort(), "", "",
                    AuthMode.AUTO, new DesktopEvents() {
                @Override public void onConnected(String n, int w, int h) { }
                @Override public void onEncodingCapabilities(EncodingCapabilities c) { capsRef.set(c); }
                @Override public void onFrame(int w, int h, int[] px) { frames.add(px.clone()); }
                @Override public void onError(BusinessException e) { fail("Unexpected error: " + e); }
                @Override public void onDisconnected() { }
                @Override public void onDiagnostic(LogLevel l, String m) { }
            })) {
                client.setEncodingMode(EncodingMode.ARD_THOUSANDS_PREFERRED);
                Future<?> run = threads.submit(client::runBlocking);
                try {
                    int[] first = frames.poll(5, TimeUnit.SECONDS);
                    assertArrayEquals(new int[]{
                            0xffff0000, 0xff00ff00, 0xff0000ff, 0xffffffff,
                            0xff0000ff, 0xff00ff00, 0xffff0000, 0xff000000
                    }, first);
                    int[] second = frames.poll(5, TimeUnit.SECONDS);
                    assertArrayEquals(new int[]{0xff00ff00, 0xff00ff00, 0xff00ff00, 0xff00ff00}, second);
                    assertTrue(capsRef.get().observedArdThousands());
                    assertTrue(capsRef.get().observed().contains(EncodingId.ZLIB));
                    assertTrue(client.sendKey(0x61, true).accepted());
                    assertTrue(keyReceived.await(5, TimeUnit.SECONDS));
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

    @Test public void unknownEncodingAndInvalidCompressedLengthFailWithoutPublishingTaintedFrames() throws Exception {
        // UT-02, UT-30, IT-11: Unknown encoding (999) and invalid length (-5) must taint & close cleanly.
        ExecutorService threads = Executors.newFixedThreadPool(2);
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            for (int scenario = 0; scenario < 2; scenario++) {
                int currentScenario = scenario;
                Future<?> peer = threads.submit(() -> {
                    try (Socket s = server.accept()) {
                        s.setSoTimeout(5000);
                        var in = new DataInputStream(new BufferedInputStream(s.getInputStream()));
                        var out = new DataOutputStream(new BufferedOutputStream(s.getOutputStream()));
                        handshake(in, out, false, 4, 2);
                        assertFalse(readUpdateRequest(in, false));
                        out.writeByte(0); out.writeByte(0); out.writeShort(2);
                        // First rect covers top half cleanly, second rect fails -> MUST NOT publish frame!
                        rectHeader(out, 0, 0, 4, 1, EncodingId.RAW);
                        out.write(new byte[8]);
                        if (currentScenario == 0) {
                            rectHeader(out, 0, 1, 4, 1, 999); // Unknown encoding
                            out.write(new byte[]{1, 2, 3, 4});
                        } else {
                            rectHeader(out, 0, 1, 4, 1, EncodingId.ZRLE);
                            out.writeInt(-5); // Invalid compressed length
                        }
                        out.flush();
                        in.read();
                        return null;
                    }
                });
                AtomicInteger publishedFrames = new AtomicInteger();
                AtomicReference<BusinessException> failure = new AtomicReference<>();
                try (RfbClient client = new RfbClient("127.0.0.1", server.getLocalPort(), "", "",
                        AuthMode.AUTO, new DesktopEvents() {
                    @Override public void onConnected(String n, int w, int h) { }
                    @Override public void onFrame(int w, int h, int[] px) { publishedFrames.incrementAndGet(); }
                    @Override public void onError(BusinessException e) { failure.set(e); }
                    @Override public void onDisconnected() { }
                    @Override public void onDiagnostic(LogLevel l, String m) { }
                })) {
                    client.setEncodingMode(EncodingMode.ZRLE_PREFERRED);
                    client.runBlocking();
                }
                peer.get(5, TimeUnit.SECONDS);
                assertEquals(0, publishedFrames.get());
                assertNotNull(failure.get());
                assertEquals(BusinessException.Code.PROTOCOL_ERROR, failure.get().code());
                assertNotNull(failure.get().encodingFailure());
                assertEquals(currentScenario == 0 ? 999 : EncodingId.ZRLE, failure.get().encodingFailure().encodingId);
            }
        } finally {
            threads.shutdownNow();
        }
    }

    @Test public void highDecodeLoadPreservesOrderedKeyAndPointerEvents() throws Exception {
        // IT-10: Stream large 128x128 ZRLE updates while verifying 30 ordered key events arrive in exact order.
        ExecutorService threads = Executors.newFixedThreadPool(2);
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            List<Integer> receivedKeys = new ArrayList<>();
            CountDownLatch allKeys = new CountDownLatch(30);
            Future<?> peer = threads.submit(() -> {
                Deflater zrleDef = new Deflater(Deflater.BEST_SPEED);
                try (Socket s = server.accept()) {
                    s.setSoTimeout(8000);
                    var in = new DataInputStream(new BufferedInputStream(s.getInputStream()));
                    var out = new DataOutputStream(new BufferedOutputStream(s.getOutputStream()));
                    handshake(in, out, false, 128, 128);
                    assertFalse(readUpdateRequest(in, false));
                    // Build 4 solid 64x64 tiles for a 128x128 ZRLE frame.
                    byte[] zrlePayload = new byte[]{1, 0x00, (byte) 0xf8, 1, (byte) 0xe0, 0x07,
                            1, 0x1f, 0x00, 1, (byte) 0xff, (byte) 0xff};
                    for (int f = 0; f < 5; f++) {
                        out.writeByte(0); out.writeByte(0); out.writeShort(1);
                        rectHeader(out, 0, 0, 128, 128, EncodingId.ZRLE);
                        byte[] comp = compress(zrleDef, zrlePayload);
                        out.writeInt(comp.length); out.write(comp);
                    }
                    out.flush();
                    for (int t; (t = in.read()) != -1;) {
                        if (t == 3) in.readFully(new byte[9]);
                        else if (t == 4) {
                            boolean down = in.readBoolean();
                            in.readUnsignedShort();
                            int key = in.readInt();
                            if (down) {
                                receivedKeys.add(key);
                                allKeys.countDown();
                            }
                        } else if (t == 5) in.readFully(new byte[5]);
                    }
                    return null;
                } finally {
                    zrleDef.end();
                }
            });

            CountDownLatch firstFrame = new CountDownLatch(1);
            try (RfbClient client = new RfbClient("127.0.0.1", server.getLocalPort(), "", "",
                    AuthMode.AUTO, new DesktopEvents() {
                @Override public void onConnected(String n, int w, int h) { }
                @Override public void onFrame(int w, int h, int[] px) { firstFrame.countDown(); }
                @Override public void onError(BusinessException e) { fail("Unexpected error: " + e); }
                @Override public void onDisconnected() { }
                @Override public void onDiagnostic(LogLevel l, String m) { }
            })) {
                client.setEncodingMode(EncodingMode.ZRLE_PREFERRED);
                Future<?> run = threads.submit(client::runBlocking);
                try {
                    assertTrue(firstFrame.await(5, TimeUnit.SECONDS));
                    for (int i = 0; i < 30; i++) {
                        assertTrue(client.sendKey(0x61 + i, true).accepted());
                        assertTrue(client.sendKey(0x61 + i, false).accepted());
                    }
                    assertTrue(allKeys.await(5, TimeUnit.SECONDS));
                } finally {
                    client.close();
                    run.get(5, TimeUnit.SECONDS);
                }
            }
            peer.get(5, TimeUnit.SECONDS);
            assertEquals(30, receivedKeys.size());
            for (int i = 0; i < 30; i++) assertEquals(Integer.valueOf(0x61 + i), receivedKeys.get(i));
        } finally {
            threads.shutdownNow();
        }
    }

    @Test public void decodeFailureFallsBackToCompatibleFencesOldTransportAndKeepsUserSetting() throws Exception {
        // IT-08, IT-09, IT-12, IT-14:
        // Connection 1 (ZRLE_PREFERRED): server sends corrupt ZRLE -> triggers automatic fallback to COMPATIBLE.
        // Connection 2 (COMPATIBLE): fresh Zlib Inflater succeeds cleanly; user's saved EncodingMode stays ZRLE_PREFERRED.
        // Static idle ticks afterwards must NOT trigger any further fallback.
        ExecutorService reader = Executors.newSingleThreadExecutor();
        ExecutorService serverPool = Executors.newCachedThreadPool();
        BlockingQueue<Runnable> ui = new LinkedBlockingQueue<>();
        AtomicLong nanos = new AtomicLong(1);
        List<Runnable> scheduled = new ArrayList<>();
        try (ServerSocket server = new ServerSocket(0, 4, InetAddress.getLoopbackAddress())) {
            AtomicInteger connections = new AtomicInteger();
            List<int[]> seenEncodings = new ArrayList<>();
            Future<?> acceptLoop = serverPool.submit(() -> {
                while (!server.isClosed()) {
                    Socket s;
                    try { s = server.accept(); } catch (IOException closed) { break; }
                    int attempt = connections.incrementAndGet();
                    serverPool.submit(() -> {
                        Deflater def = new Deflater(Deflater.BEST_SPEED);
                        try (Socket conn = s) {
                            conn.setSoTimeout(5000);
                            var in = new DataInputStream(new BufferedInputStream(conn.getInputStream()));
                            var out = new DataOutputStream(new BufferedOutputStream(conn.getOutputStream()));
                            int[] encs = handshake(in, out, false, 2, 2);
                            synchronized (seenEncodings) { seenEncodings.add(encs); }
                            assertFalse(readUpdateRequest(in, false));
                            if (attempt == 1) {
                                // Corrupt ZRLE stream triggers decode failure + fallback.
                                out.writeByte(0); out.writeByte(0); out.writeShort(1);
                                rectHeader(out, 0, 0, 2, 2, EncodingId.ZRLE);
                                out.writeInt(4);
                                out.write(new byte[]{0x77, 0x66, 0x55, 0x44});
                                out.flush();
                                in.read();
                            } else {
                                // Compatible Zlib stream with fresh Deflater succeeds cleanly.
                                out.writeByte(0); out.writeByte(0); out.writeShort(1);
                                rectHeader(out, 0, 0, 2, 2, EncodingId.ZLIB);
                                byte[] z = compress(def, new byte[]{0, (byte) 0xf8, 0, (byte) 0xf8, 0, (byte) 0xf8, 0, (byte) 0xf8});
                                out.writeInt(z.length); out.write(z);
                                out.flush();
                                while (in.read() != -1) { }
                            }
                        } catch (IOException ignored) {
                        } finally {
                            def.end();
                        }
                    });
                }
            });

            ConnectionProfile profile = new ConnectionProfile("p1", "Test", "127.0.0.1",
                    server.getLocalPort(), "", AuthMode.AUTO, ConnectionMode.DIRECT, 0, 0);
            AtomicReference<ViewerSettings> savedSettings = new AtomicReference<>(
                    new ViewerSettings(true, true, io.github.externalvnc.common.QualitySettings.DEFAULT,
                            EncodingMode.ZRLE_PREFERRED, 1f, 2f, 2.5f, 4f, .5f));
            SessionService service = new SessionService(
                    new RemoteSession((p, u, pass, m, e) -> new RfbClient(p.host, p.port, u, pass, m, e)),
                    new SavedProfiles(new ProfileStore() {
                        @Override public List<ConnectionProfile> list() { return List.of(profile); }
                        @Override public ConnectionProfile find(String id) { return profile; }
                        @Override public String defaultId() { return "p1"; }
                        @Override public void upsert(ConnectionProfile v) { }
                        @Override public void makeDefault(String id) { }
                        @Override public void remove(String id) { }
                    }),
                    new SavedPasswords(new PasswordStore() {
                        @Override public boolean hasSavedPassword(String id) { return false; }
                        @Override public String load(String id) { return null; }
                        @Override public void save(String id, String pw) { }
                        @Override public void remove(String id) { }
                    }),
                    new ViewerPreferences(new ViewerSettingsStore() {
                        @Override public ViewerSettings read(ViewerSettings d) { return savedSettings.get(); }
                        @Override public void save(ViewerSettings v) { savedSettings.set(v); }
                    }),
                    reader, ui::add, (lvl, cat, msg) -> { }, err -> { },
                    nanos::get, () -> 0.5, (delayMs, task) -> {
                        if (delayMs == 0) ui.add(task);
                        else synchronized (scheduled) { scheduled.add(task); }
                        return () -> { synchronized (scheduled) { scheduled.remove(task); } };
                    });

            AtomicReference<SessionService.Frame> frameRef = new AtomicReference<>();
            service.attach(new SessionService.Observer() {
                @Override public void onState(SessionService.State state) { }
                @Override public void onFrame(SessionService.Frame frame) { frameRef.set(frame); }
                @Override public void onCursor(int x, int y) { }
                @Override public void onDisplaysChanged() { }
            });
            try {
                service.start("p1", null);
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
                while ((frameRef.get() == null || service.transportStatus().encoding() == null
                        || service.transportStatus().encoding().observed().isEmpty())
                        && System.nanoTime() < deadline) {
                    Runnable r = ui.poll(50, TimeUnit.MILLISECONDS);
                    if (r != null) r.run();
                }
                assertNotNull("Fallback compatible connection should deliver valid frame", frameRef.get());
                assertEquals(2L, frameRef.get().epoch);
                assertEquals(0xffff0000, frameRef.get().pixels[0]);
                // Verify saved preference was NEVER mutated by fallback.
                assertEquals(EncodingMode.ZRLE_PREFERRED, savedSettings.get().encodingMode);
                // Verify fallback metadata reported accurately.
                EncodingCapabilities caps = service.transportStatus().encoding();
                assertEquals(EncodingMode.COMPATIBLE, caps.effectiveMode());
                assertEquals(1, caps.fallbackCount());
                assertEquals(EncodingCapabilities.FallbackReason.DECODE_ERROR, caps.fallbackReason());
                assertEquals(Set.of(EncodingId.ZLIB), caps.observed());
                // Connection 1 advertised ZRLE; connection 2 fell back to COMPATIBLE (Zlib first, no ZRLE).
                synchronized (seenEncodings) {
                    assertEquals(2, seenEncodings.size());
                    assertEquals(EncodingId.ZRLE, seenEncodings.get(0)[0]);
                    assertEquals(EncodingId.ZLIB, seenEncodings.get(1)[0]);
                    assertTrue(Arrays.stream(seenEncodings.get(1)).noneMatch(id -> id == EncodingId.ZRLE));
                }

                // IT-14: Static idle desktop must NOT trigger additional fallbacks.
                service.frameApplied(frameRef.get(), 1_000_000L);
                nanos.addAndGet(TimeUnit.MINUTES.toNanos(5));
                List<Runnable> ticks;
                synchronized (scheduled) { ticks = new ArrayList<>(scheduled); }
                for (Runnable t : ticks) t.run();
                assertEquals(SessionService.State.CONNECTED, service.state());
                assertEquals(1, service.transportStatus().encoding().fallbackCount());
            } finally {
                service.disconnect();
                server.close();
                acceptLoop.cancel(true);
            }
        } finally {
            reader.shutdownNow();
            serverPool.shutdownNow();
        }
    }

    @Test public void appleCompatHandshakeWithMacAccountAndVncPasswordWorksWithArdThousands() throws Exception {
        // FR-05 §4.20 + IT-04: verify 003.889 -> 003.008 compat handshake with Mac Account (type 30)
        // and VNC Password (type 2), DisplayInfo2, SetDisplay and ARD Thousands (1002) RGB555.
        ExecutorService threads = Executors.newSingleThreadExecutor();
        try {
            // Case 1: Mac Account (Apple DH type 30) + Apple DisplayInfo2 + SetDisplay + ARD Thousands
            try (io.github.externalvnc.fixture.LoopbackDesktop macServer =
                         io.github.externalvnc.fixture.LoopbackDesktop.appleServer("test-mac", "fixture-pass")) {
                macServer.advertiseAppleLayout();
                macServer.usePixelCodec(io.github.externalvnc.fixture.LoopbackDesktop.PixelCodec.ARD_THOUSANDS);
                BlockingQueue<int[]> frames = new LinkedBlockingQueue<>();
                AtomicReference<EncodingCapabilities> capsRef = new AtomicReference<>();
                try (RfbClient client = new RfbClient("127.0.0.1", macServer.port(), "test-mac", "fixture-pass",
                        AuthMode.MAC_ACCOUNT, new DesktopEvents() {
                    @Override public void onConnected(String n, int w, int h) { }
                    @Override public void onEncodingCapabilities(EncodingCapabilities c) { capsRef.set(c); }
                    @Override public void onFrame(int w, int h, int[] px) { frames.add(px.clone()); }
                    @Override public void onError(BusinessException e) { fail("Unexpected error: " + e); }
                    @Override public void onDisconnected() { }
                    @Override public void onDiagnostic(LogLevel l, String m) { }
                })) {
                    client.setEncodingMode(EncodingMode.ARD_THOUSANDS_PREFERRED);
                    Future<?> run = threads.submit(client::runBlocking);
                    try {
                        int[] full = frames.poll(5, TimeUnit.SECONDS);
                        assertNotNull(full);
                        assertEquals(32, full.length);
                        assertEquals(0xffff0000, full[0]);
                        assertEquals(0xffff00ff, full[31]);
                        assertTrue(capsRef.get().observedArdThousands());
                        assertEquals(EncodingId.ARD_THOUSANDS, macServer.advertisedEncodings.get(0)[0]);
                        assertTrue(client.supportsDisplaySwitch());
                        assertTrue(client.selectAppleDisplay((long) io.github.externalvnc.fixture.LoopbackDesktop.FIRST_DISPLAY));
                        int[] switched = null;
                        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                        while (System.nanoTime() < deadline) {
                            int[] next = frames.poll(200, TimeUnit.MILLISECONDS);
                            if (next != null && next.length == 16) {
                                switched = next;
                                break;
                            }
                        }
                        assertNotNull("Expected 4x4 frame after Apple SetDisplay", switched);
                        assertEquals(16, switched.length);
                        assertEquals(0xffff0000, switched[0]);
                    } finally {
                        client.close();
                        run.get(5, TimeUnit.SECONDS);
                    }
                }
            }

            // Case 2: VNC Password (type 2) + ARD Thousands
            try (io.github.externalvnc.fixture.LoopbackDesktop vncServer =
                         io.github.externalvnc.fixture.LoopbackDesktop.appleServer(null, "vncpass")) {
                vncServer.usePixelCodec(io.github.externalvnc.fixture.LoopbackDesktop.PixelCodec.ARD_THOUSANDS);
                BlockingQueue<int[]> frames = new LinkedBlockingQueue<>();
                AtomicReference<EncodingCapabilities> capsRef = new AtomicReference<>();
                try (RfbClient client = new RfbClient("127.0.0.1", vncServer.port(), "", "vncpass",
                        AuthMode.VNC_PASSWORD, new DesktopEvents() {
                    @Override public void onConnected(String n, int w, int h) { }
                    @Override public void onEncodingCapabilities(EncodingCapabilities c) { capsRef.set(c); }
                    @Override public void onFrame(int w, int h, int[] px) { frames.add(px.clone()); }
                    @Override public void onError(BusinessException e) { fail("Unexpected error: " + e); }
                    @Override public void onDisconnected() { }
                    @Override public void onDiagnostic(LogLevel l, String m) { }
                })) {
                    client.setEncodingMode(EncodingMode.ARD_THOUSANDS_PREFERRED);
                    Future<?> run = threads.submit(client::runBlocking);
                    try {
                        int[] full = frames.poll(5, TimeUnit.SECONDS);
                        assertNotNull(full);
                        assertEquals(0xffff0000, full[0]);
                        assertTrue(capsRef.get().observedArdThousands());
                    } finally {
                        client.close();
                        run.get(5, TimeUnit.SECONDS);
                    }
                }
            }
        } finally {
            threads.shutdownNow();
        }
    }

    @Test public void compatibleModeRejectsUnadvertisedExperimentalEncodingsAndAllowsRaw() throws Exception {
        // P1 Issue 3 regression: COMPATIBLE mode must reject unadvertised ZRLE (16) and ARD Thousands (1002)
        // with UNADVERTISED_ENCODING without decoding or publishing frames, while permitting RFC 6143 Raw (0).
        ExecutorService threads = Executors.newFixedThreadPool(2);
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            // Case 1: Standard server violates COMPATIBLE SetEncodings by sending ZRLE (16).
            // Case 2: Apple server violates COMPATIBLE SetEncodings by sending ARD Thousands (1002).
            int[] unauthorizedEncodings = {EncodingId.ZRLE, EncodingId.ARD_THOUSANDS};
            boolean[] appleFlags = {false, true};
            for (int c = 0; c < 2; c++) {
                int badEnc = unauthorizedEncodings[c];
                boolean apple = appleFlags[c];
                Future<?> peer = threads.submit(() -> {
                    Deflater def = new Deflater(Deflater.BEST_SPEED);
                    try (Socket s = server.accept()) {
                        s.setSoTimeout(5000);
                        var in = new DataInputStream(new BufferedInputStream(s.getInputStream()));
                        var out = new DataOutputStream(new BufferedOutputStream(s.getOutputStream()));
                        int[] encs = handshake(in, out, apple, 2, 2);
                        assertTrue(Arrays.stream(encs).noneMatch(id -> id == badEnc));
                        assertFalse(readUpdateRequest(in, apple));
                        out.writeByte(0); out.writeByte(0); out.writeShort(1);
                        rectHeader(out, 0, 0, 2, 2, badEnc);
                        byte[] payload = badEnc == EncodingId.ZRLE
                                ? compress(def, new byte[]{1, 0x00, (byte) 0xf8})
                                : compress(def, new byte[]{0x7c, 0x00, 0x7c, 0x00, 0x7c, 0x00, 0x7c, 0x00});
                        out.writeInt(payload.length); out.write(payload);
                        out.flush();
                        in.read();
                        return null;
                    } finally {
                        def.end();
                    }
                });
                AtomicInteger publishedFrames = new AtomicInteger();
                AtomicReference<BusinessException> failure = new AtomicReference<>();
                AtomicReference<EncodingCapabilities> capsRef = new AtomicReference<>();
                try (RfbClient client = new RfbClient("127.0.0.1", server.getLocalPort(), "", "",
                        AuthMode.AUTO, new DesktopEvents() {
                    @Override public void onConnected(String n, int w, int h) { }
                    @Override public void onEncodingCapabilities(EncodingCapabilities cap) { capsRef.set(cap); }
                    @Override public void onFrame(int w, int h, int[] px) { publishedFrames.incrementAndGet(); }
                    @Override public void onError(BusinessException e) { failure.set(e); }
                    @Override public void onDisconnected() { }
                    @Override public void onDiagnostic(LogLevel l, String m) { }
                })) {
                    client.setEncodingMode(EncodingMode.COMPATIBLE);
                    client.runBlocking();
                }
                peer.get(5, TimeUnit.SECONDS);
                assertEquals("Unadvertised encoding must not publish frame", 0, publishedFrames.get());
                assertNotNull(failure.get());
                assertEquals(BusinessException.Code.PROTOCOL_ERROR, failure.get().code());
                assertNotNull(failure.get().encodingFailure());
                assertEquals(badEnc, failure.get().encodingFailure().encodingId);
                assertEquals("UNADVERTISED_ENCODING", failure.get().encodingFailure().reason);
                assertTrue(capsRef.get().observed().isEmpty());
            }

            // Case 3: Standard server sends Raw (0) under COMPATIBLE -> always allowed per RFC 6143 §7.5.4.
            Future<?> rawPeer = threads.submit(() -> {
                try (Socket s = server.accept()) {
                    s.setSoTimeout(5000);
                    var in = new DataInputStream(new BufferedInputStream(s.getInputStream()));
                    var out = new DataOutputStream(new BufferedOutputStream(s.getOutputStream()));
                    handshake(in, out, false, 2, 1);
                    assertFalse(readUpdateRequest(in, false));
                    out.writeByte(0); out.writeByte(0); out.writeShort(1);
                    rectHeader(out, 0, 0, 2, 1, EncodingId.RAW);
                    out.write(new byte[]{0x00, (byte) 0xf8, 0x1f, 0x00});
                    out.flush();
                    while (in.read() != -1) { }
                    return null;
                }
            });
            BlockingQueue<int[]> frames = new LinkedBlockingQueue<>();
            try (RfbClient client = new RfbClient("127.0.0.1", server.getLocalPort(), "", "",
                    AuthMode.AUTO, new DesktopEvents() {
                @Override public void onConnected(String n, int w, int h) { }
                @Override public void onFrame(int w, int h, int[] px) { frames.add(px.clone()); }
                @Override public void onError(BusinessException e) { fail("Unexpected error: " + e); }
                @Override public void onDisconnected() { }
                @Override public void onDiagnostic(LogLevel l, String m) { }
            })) {
                client.setEncodingMode(EncodingMode.COMPATIBLE);
                Future<?> run = threads.submit(client::runBlocking);
                try {
                    int[] img = frames.poll(5, TimeUnit.SECONDS);
                    assertArrayEquals(new int[]{0xffff0000, 0xff0000ff}, img);
                } finally {
                    client.close();
                    run.get(5, TimeUnit.SECONDS);
                }
            }
            rawPeer.get(5, TimeUnit.SECONDS);
        } finally {
            threads.shutdownNow();
        }
    }

    @Test public void disabledAutoReconnectDoesNotAutoFallbackButAllowsManualRetryWithSaferEncoding() throws Exception {
        // P1 Issue 1 regression: when autoReconnect=false, experimental encoding failure must NOT auto-reconnect;
        // it must fail cleanly, record the stepped-down tier without mutating saved preferences,
        // and allow explicit manual retryNow() to connect using the stepped-down COMPATIBLE tier.
        ExecutorService reader = Executors.newSingleThreadExecutor();
        ExecutorService serverPool = Executors.newCachedThreadPool();
        BlockingQueue<Runnable> ui = new LinkedBlockingQueue<>();
        AtomicLong nanos = new AtomicLong(1);
        try (ServerSocket server = new ServerSocket(0, 4, InetAddress.getLoopbackAddress())) {
            AtomicInteger connections = new AtomicInteger();
            List<int[]> seenEncodings = new ArrayList<>();
            Future<?> acceptLoop = serverPool.submit(() -> {
                while (!server.isClosed()) {
                    Socket s;
                    try { s = server.accept(); } catch (IOException closed) { break; }
                    int attempt = connections.incrementAndGet();
                    serverPool.submit(() -> {
                        Deflater def = new Deflater(Deflater.BEST_SPEED);
                        try (Socket conn = s) {
                            conn.setSoTimeout(5000);
                            var in = new DataInputStream(new BufferedInputStream(conn.getInputStream()));
                            var out = new DataOutputStream(new BufferedOutputStream(conn.getOutputStream()));
                            int[] encs = handshake(in, out, false, 2, 2);
                            synchronized (seenEncodings) { seenEncodings.add(encs); }
                            assertFalse(readUpdateRequest(in, false));
                            if (attempt == 1) {
                                // Corrupt ZRLE stream triggers encoding fallback evaluation.
                                out.writeByte(0); out.writeByte(0); out.writeShort(1);
                                rectHeader(out, 0, 0, 2, 2, EncodingId.ZRLE);
                                out.writeInt(4);
                                out.write(new byte[]{0x77, 0x66, 0x55, 0x44});
                                out.flush();
                                in.read();
                            } else {
                                out.writeByte(0); out.writeByte(0); out.writeShort(1);
                                rectHeader(out, 0, 0, 2, 2, EncodingId.ZLIB);
                                byte[] z = compress(def, new byte[]{0, (byte) 0xf8, 0, (byte) 0xf8, 0, (byte) 0xf8, 0, (byte) 0xf8});
                                out.writeInt(z.length); out.write(z);
                                out.flush();
                                while (in.read() != -1) { }
                            }
                        } catch (IOException ignored) {
                        } finally {
                            def.end();
                        }
                    });
                }
            });

            ConnectionProfile profile = new ConnectionProfile("p1", "Test", "127.0.0.1",
                    server.getLocalPort(), "", AuthMode.AUTO, ConnectionMode.DIRECT, 0, 0);
            io.github.externalvnc.common.QualitySettings noAutoReconnect =
                    new io.github.externalvnc.common.QualitySettings(
                            io.github.externalvnc.common.QualityMode.AUTO, 0, 0,
                            io.github.externalvnc.common.QualitySettings.Color.MODE_DEFAULT, false);
            AtomicReference<ViewerSettings> savedSettings = new AtomicReference<>(
                    new ViewerSettings(true, true, noAutoReconnect,
                            EncodingMode.ZRLE_PREFERRED, 1f, 2f, 2.5f, 4f, .5f));
            SessionService service = new SessionService(
                    new RemoteSession((p, u, pass, m, e) -> new RfbClient(p.host, p.port, u, pass, m, e)),
                    new SavedProfiles(new ProfileStore() {
                        @Override public List<ConnectionProfile> list() { return List.of(profile); }
                        @Override public ConnectionProfile find(String id) { return profile; }
                        @Override public String defaultId() { return "p1"; }
                        @Override public void upsert(ConnectionProfile v) { }
                        @Override public void makeDefault(String id) { }
                        @Override public void remove(String id) { }
                    }),
                    new SavedPasswords(new PasswordStore() {
                        @Override public boolean hasSavedPassword(String id) { return false; }
                        @Override public String load(String id) { return null; }
                        @Override public void save(String id, String pw) { }
                        @Override public void remove(String id) { }
                    }),
                    new ViewerPreferences(new ViewerSettingsStore() {
                        @Override public ViewerSettings read(ViewerSettings d) { return savedSettings.get(); }
                        @Override public void save(ViewerSettings v) { savedSettings.set(v); }
                    }),
                    reader, ui::add, (lvl, cat, msg) -> { }, err -> { },
                    nanos::get, () -> 0.5, (delayMs, task) -> {
                        if (delayMs == 0) ui.add(task);
                        return () -> { };
                    });

            AtomicReference<SessionService.Frame> frameRef = new AtomicReference<>();
            service.attach(new SessionService.Observer() {
                @Override public void onState(SessionService.State state) { }
                @Override public void onFrame(SessionService.Frame frame) { frameRef.set(frame); }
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
                assertEquals("autoReconnect=false must enter FAILED without auto-reconnecting",
                        SessionService.State.FAILED, service.state());
                assertEquals("Must not open a second connection automatically", 1, connections.get());
                assertTrue("Manual retry must remain available with stepped-down tier", service.canRetry());
                assertEquals(EncodingMode.ZRLE_PREFERRED, savedSettings.get().encodingMode);
                assertEquals(EncodingMode.COMPATIBLE, service.transportStatus().encoding().effectiveMode());
                assertEquals(1, service.transportStatus().encoding().fallbackCount());

                // User explicitly triggers manual retryNow() -> reconnects using stepped-down COMPATIBLE tier!
                assertTrue(service.retryNow());
                deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while ((frameRef.get() == null || service.state() != SessionService.State.CONNECTED)
                        && System.nanoTime() < deadline) {
                    Runnable r = ui.poll(50, TimeUnit.MILLISECONDS);
                    if (r != null) r.run();
                }
                assertEquals(SessionService.State.CONNECTED, service.state());
                assertNotNull(frameRef.get());
                assertEquals(0xffff0000, frameRef.get().pixels[0]);
                assertEquals(EncodingMode.ZRLE_PREFERRED, savedSettings.get().encodingMode);
                synchronized (seenEncodings) {
                    assertEquals(2, seenEncodings.size());
                    assertEquals(EncodingId.ZRLE, seenEncodings.get(0)[0]);
                    assertEquals(EncodingId.ZLIB, seenEncodings.get(1)[0]);
                    assertTrue(Arrays.stream(seenEncodings.get(1)).noneMatch(id -> id == EncodingId.ZRLE));
                }
            } finally {
                service.disconnect();
                server.close();
                acceptLoop.cancel(true);
            }
        } finally {
            reader.shutdownNow();
            serverPool.shutdownNow();
        }
    }

    @Test public void pendingEncodingChangeAppliesOnAutoReconnectAndUnchangedFallbackPersists() throws Exception {
        // FR-02 / IT-20 regression:
        // Attempt 1 (ZRLE_PREFERRED): corrupt ZRLE -> auto-falls back to COMPATIBLE.
        // Attempt 2 (COMPATIBLE): delivers valid frame, then server drops TCP -> auto-reconnect MUST stay on COMPATIBLE!
        // Attempt 3 (COMPATIBLE): delivers valid frame, user calls changeEncodingMode(ZRLE_PREFERRED), then server drops TCP
        // -> auto-reconnect MUST apply the newly chosen ZRLE_PREFERRED and reset fallback state!
        // Attempt 4 (ZRLE_PREFERRED): valid ZRLE delivers frame cleanly!
        ExecutorService reader = Executors.newSingleThreadExecutor();
        ExecutorService serverPool = Executors.newCachedThreadPool();
        BlockingQueue<Runnable> ui = new LinkedBlockingQueue<>();
        AtomicLong nanos = new AtomicLong(1);
        List<Socket> activeSockets = new ArrayList<>();
        try (ServerSocket server = new ServerSocket(0, 8, InetAddress.getLoopbackAddress())) {
            AtomicInteger connections = new AtomicInteger();
            List<int[]> seenEncodings = new ArrayList<>();
            Future<?> acceptLoop = serverPool.submit(() -> {
                while (!server.isClosed()) {
                    Socket s;
                    try { s = server.accept(); } catch (IOException closed) { break; }
                    synchronized (activeSockets) { activeSockets.add(s); }
                    int attempt = connections.incrementAndGet();
                    serverPool.submit(() -> {
                        Deflater def = new Deflater(Deflater.BEST_SPEED);
                        try (Socket conn = s) {
                            conn.setSoTimeout(5000);
                            var in = new DataInputStream(new BufferedInputStream(conn.getInputStream()));
                            var out = new DataOutputStream(new BufferedOutputStream(conn.getOutputStream()));
                            int[] encs = handshake(in, out, false, 2, 2);
                            synchronized (seenEncodings) { seenEncodings.add(encs); }
                            assertFalse(readUpdateRequest(in, false));
                            if (attempt == 1) {
                                // Corrupt ZRLE triggers fallback to COMPATIBLE.
                                out.writeByte(0); out.writeByte(0); out.writeShort(1);
                                rectHeader(out, 0, 0, 2, 2, EncodingId.ZRLE);
                                out.writeInt(4);
                                out.write(new byte[]{0x77, 0x66, 0x55, 0x44});
                                out.flush();
                                in.read();
                            } else if (attempt == 2 || attempt == 3) {
                                out.writeByte(0); out.writeByte(0); out.writeShort(1);
                                rectHeader(out, 0, 0, 2, 2, EncodingId.ZLIB);
                                byte[] z = compress(def, new byte[]{0, (byte) 0xf8, 0, (byte) 0xf8, 0, (byte) 0xf8, 0, (byte) 0xf8});
                                out.writeInt(z.length); out.write(z);
                                out.flush();
                                while (in.read() != -1) { }
                            } else {
                                out.writeByte(0); out.writeByte(0); out.writeShort(1);
                                rectHeader(out, 0, 0, 2, 2, EncodingId.ZRLE);
                                byte[] zr = compress(def, new byte[]{1, 0x1f, 0x00});
                                out.writeInt(zr.length); out.write(zr);
                                out.flush();
                                while (in.read() != -1) { }
                            }
                        } catch (IOException ignored) {
                        } finally {
                            def.end();
                        }
                    });
                }
            });

            ConnectionProfile profile = new ConnectionProfile("p1", "Test", "127.0.0.1",
                    server.getLocalPort(), "", AuthMode.AUTO, ConnectionMode.DIRECT, 0, 0);
            AtomicReference<ViewerSettings> savedSettings = new AtomicReference<>(
                    new ViewerSettings(true, true, io.github.externalvnc.common.QualitySettings.DEFAULT,
                            EncodingMode.ZRLE_PREFERRED, 1f, 2f, 2.5f, 4f, .5f));
            SessionService service = new SessionService(
                    new RemoteSession((p, u, pass, m, e) -> new RfbClient(p.host, p.port, u, pass, m, e)),
                    new SavedProfiles(new ProfileStore() {
                        @Override public List<ConnectionProfile> list() { return List.of(profile); }
                        @Override public ConnectionProfile find(String id) { return profile; }
                        @Override public String defaultId() { return "p1"; }
                        @Override public void upsert(ConnectionProfile v) { }
                        @Override public void makeDefault(String id) { }
                        @Override public void remove(String id) { }
                    }),
                    new SavedPasswords(new PasswordStore() {
                        @Override public boolean hasSavedPassword(String id) { return false; }
                        @Override public String load(String id) { return null; }
                        @Override public void save(String id, String pw) { }
                        @Override public void remove(String id) { }
                    }),
                    new ViewerPreferences(new ViewerSettingsStore() {
                        @Override public ViewerSettings read(ViewerSettings d) { return savedSettings.get(); }
                        @Override public void save(ViewerSettings v) { savedSettings.set(v); }
                    }),
                    reader, ui::add, (lvl, cat, msg) -> { }, err -> { },
                    nanos::get, () -> 0.5, (delayMs, task) -> {
                        ui.add(task);
                        return () -> { };
                    });

            AtomicReference<SessionService.Frame> frameRef = new AtomicReference<>();
            service.attach(new SessionService.Observer() {
                @Override public void onState(SessionService.State state) { }
                @Override public void onFrame(SessionService.Frame frame) { frameRef.set(frame); }
                @Override public void onCursor(int x, int y) { }
                @Override public void onDisplaysChanged() { }
            });
            try {
                service.start("p1", null);
                // Wait for attempt 2 (COMPATIBLE) frame (epoch == 2).
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(6);
                while ((frameRef.get() == null || frameRef.get().epoch < 2) && System.nanoTime() < deadline) {
                    Runnable r = ui.poll(50, TimeUnit.MILLISECONDS);
                    if (r != null) r.run();
                }
                assertNotNull(frameRef.get());
                assertEquals(2L, frameRef.get().epoch);
                assertEquals(EncodingMode.COMPATIBLE, service.transportStatus().encoding().effectiveMode());

                // Drop socket 2 without changing settings -> attempt 3 MUST preserve COMPATIBLE fallback!
                synchronized (activeSockets) { activeSockets.get(activeSockets.size() - 1).close(); }
                deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(6);
                while (frameRef.get().epoch < 3 && System.nanoTime() < deadline) {
                    Runnable r = ui.poll(50, TimeUnit.MILLISECONDS);
                    if (r != null) r.run();
                }
                assertEquals(3L, frameRef.get().epoch);
                assertEquals(EncodingMode.COMPATIBLE, service.transportStatus().encoding().effectiveMode());
                assertEquals(1, service.transportStatus().encoding().fallbackCount());

                // Now user switches encoding mode to AUTO, then explicitly selects ZRLE_PREFERRED;
                // drop socket 3 -> attempt 4 MUST apply the newly pending ZRLE_PREFERRED & reset fallback!
                service.changeEncodingMode(EncodingMode.AUTO);
                service.changeEncodingMode(EncodingMode.ARD_THOUSANDS_PREFERRED); // pending new mode (non-Apple -> ZRLE first)
                synchronized (activeSockets) { activeSockets.get(activeSockets.size() - 1).close(); }
                deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(6);
                while (frameRef.get().epoch < 4 && System.nanoTime() < deadline) {
                    Runnable r = ui.poll(50, TimeUnit.MILLISECONDS);
                    if (r != null) r.run();
                }
                assertEquals(4L, frameRef.get().epoch);
                assertEquals(0xff0000ff, frameRef.get().pixels[0]); // ZRLE solid blue decoded!
                assertEquals(0, service.transportStatus().encoding().fallbackCount());
                synchronized (seenEncodings) {
                    assertEquals(4, seenEncodings.size());
                    assertEquals(EncodingId.ZRLE, seenEncodings.get(0)[0]);
                    assertEquals(EncodingId.ZLIB, seenEncodings.get(1)[0]);
                    assertEquals(EncodingId.ZLIB, seenEncodings.get(2)[0]); // Still COMPATIBLE!
                    assertEquals(EncodingId.ZRLE, seenEncodings.get(3)[0]); // Pending change applied!
                }
            } finally {
                service.disconnect();
                server.close();
                acceptLoop.cancel(true);
            }
        } finally {
            reader.shutdownNow();
            serverPool.shutdownNow();
        }
    }
}
