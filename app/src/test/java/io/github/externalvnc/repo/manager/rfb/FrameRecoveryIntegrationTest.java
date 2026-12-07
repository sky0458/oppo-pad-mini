package io.github.externalvnc.repo.manager.rfb;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import io.github.externalvnc.common.AuthMode;
import io.github.externalvnc.common.BusinessException;
import io.github.externalvnc.common.ConnectionMode;
import io.github.externalvnc.common.ConnectionProfile;
import io.github.externalvnc.common.EncodingMode;
import io.github.externalvnc.common.FrameHealthState;
import io.github.externalvnc.common.FramePipelineProgress;
import io.github.externalvnc.common.FrameRecoveryLevel;
import io.github.externalvnc.common.FrameRecoveryStatus;
import io.github.externalvnc.common.FrameRegion;
import io.github.externalvnc.common.FrameSyncState;
import io.github.externalvnc.common.LogLevel;
import io.github.externalvnc.common.MvsStats;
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
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.zip.Deflater;
import org.junit.Test;

/**
 * End-to-end fault-injection integration tests for v0.14.1 frame freeze detection and tiered
 * recovery over real loopback TCP RFB streams (IT-01..IT-12, IT-14..IT-18, Key Scenarios A–D).
 *
 * <p>IT-13 (Pad/HDMI output switching during recovery and UI diagnostics) is covered in
 * {@code LocalOutputTest} under Robolectric.
 */
public class FrameRecoveryIntegrationTest {
    private static final long SEC = TimeUnit.SECONDS.toNanos(1);

    /** Deterministic SessionService harness wired to real RfbClient sockets over loopback TCP. */
    private static final class Harness implements AutoCloseable {
        final ExecutorService readerPool = Executors.newCachedThreadPool();
        final ExecutorService uiPool = Executors.newSingleThreadExecutor();
        final AtomicLong clockOffsetNs = new AtomicLong();
        final ManualScheduler scheduler = new ManualScheduler();
        final List<String> logs = new CopyOnWriteArrayList<>();
        final List<BusinessException> failures = new CopyOnWriteArrayList<>();
        final TestObserver observer = new TestObserver();
        final SessionService service;
        final ConnectionProfile profile;

        Harness(int port, EncodingMode encodingMode, boolean autoReconnect) {
            profile = new ConnectionProfile("p1", "Mac", "127.0.0.1", port, "",
                    AuthMode.AUTO, ConnectionMode.DIRECT, 0, 0);
            io.github.externalvnc.common.QualitySettings quality =
                    new io.github.externalvnc.common.QualitySettings(
                            io.github.externalvnc.common.QualityMode.AUTO, 0, 0,
                            io.github.externalvnc.common.QualitySettings.Color.MODE_DEFAULT, autoReconnect);
            AtomicReference<ViewerSettings> settingsRef = new AtomicReference<>(
                    new ViewerSettings(true, true, quality, encodingMode, 1f, 2f, 2.5f, 4f, .5f));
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
            service = new SessionService(
                    remote,
                    new SavedProfiles(profileStore),
                    new SavedPasswords(passwordStore),
                    new ViewerPreferences(settingsStore),
                    readerPool,
                    uiPool,
                    (level, cat, msg) -> logs.add(level + ":" + cat + ":" + msg),
                    failures::add,
                    () -> System.nanoTime() + clockOffsetNs.get(),
                    () -> 0.5,
                    scheduler);
            observer.service = service;
            runOnUi(() -> {
                service.attach(observer);
                service.setOutputState(FramePipelineProgress.OutputType.PAD, 1L, true, false);
                service.start(profile.id, null);
                service.input().focus(true);
            });
        }

        void runOnUi(Runnable task) {
            try {
                uiPool.submit(task).get(10, TimeUnit.SECONDS);
            } catch (Exception e) {
                throw new AssertionError("UI task failed", e);
            }
        }

        <T> T callOnUi(Callable<T> task) {
            try {
                return uiPool.submit(task).get(10, TimeUnit.SECONDS);
            } catch (Exception e) {
                throw new AssertionError("UI call failed", e);
            }
        }

        void advanceAndTick(long deltaNs) {
            // The UI may have just published a state and still be scheduling its next deadline.
            runOnUi(() -> {
                clockOffsetNs.addAndGet(deltaNs);
                List<Runnable> due = scheduler.drainDue(System.nanoTime() + clockOffsetNs.get());
                for (Runnable task : due) task.run();
            });
        }

        @Override public void close() throws InterruptedException {
            try {
                runOnUi(() -> {
                    service.disconnect();
                    service.detach(observer);
                });
                readerPool.shutdown();
                assertTrue("RFB reader stopped after disconnect", readerPool.awaitTermination(5, TimeUnit.SECONDS));
                uiPool.shutdown();
                assertTrue("UI drained transport callbacks", uiPool.awaitTermination(5, TimeUnit.SECONDS));
            } finally {
                readerPool.shutdownNow();
                uiPool.shutdownNow();
            }
        }
    }

    private static final class ManualScheduler implements SessionService.DelayScheduler {
        private static final class Entry {
            final long dueAtNs;
            final Runnable task;
            volatile boolean cancelled;

            Entry(long dueAtNs, Runnable task) {
                this.dueAtNs = dueAtNs;
                this.task = task;
            }
        }

        private final List<Entry> entries = new ArrayList<>();
        private final AtomicLong lastNowNs = new AtomicLong(System.nanoTime());

        @Override public synchronized Runnable schedule(long delayMillis, Runnable task) {
            long base = Math.max(System.nanoTime(), lastNowNs.get());
            Entry e = new Entry(base + TimeUnit.MILLISECONDS.toNanos(Math.max(0L, delayMillis)), task);
            entries.add(e);
            return () -> e.cancelled = true;
        }

        synchronized List<Runnable> drainDue(long nowNs) {
            if (nowNs > lastNowNs.get()) lastNowNs.set(nowNs);
            List<Runnable> ready = new ArrayList<>();
            List<Entry> remaining = new ArrayList<>();
            for (Entry e : entries) {
                if (e.cancelled) continue;
                if (e.dueAtNs <= nowNs) ready.add(e.task);
                else remaining.add(e);
            }
            entries.clear();
            entries.addAll(remaining);
            return ready;
        }

        synchronized int activeCount() {
            int n = 0;
            for (Entry e : entries) if (!e.cancelled) n++;
            return n;
        }
    }

    private static final class TestObserver implements SessionService.Observer {
        volatile SessionService service;
        volatile boolean autoApply = true;
        volatile boolean autoDraw = true;
        volatile boolean autoRespondToRedraw = false;
        final List<SessionService.Frame> frames = new CopyOnWriteArrayList<>();
        final AtomicInteger redrawRequests = new AtomicInteger();
        final AtomicInteger rebindRequests = new AtomicInteger();
        volatile SessionService.Frame lastFrame;
        volatile int[] canvas;
        volatile int canvasWidth;
        volatile int canvasHeight;

        @Override public void onState(SessionService.State state) { }

        @Override public void onFrame(SessionService.Frame frame) {
            frames.add(frame);
            lastFrame = frame;
            if (frame.pixels != null) {
                canvasWidth = frame.width;
                canvasHeight = frame.height;
                canvas = Arrays.copyOf(frame.pixels, frame.pixels.length);
            } else if (frame.regions != null && canvas != null
                    && canvasWidth == frame.width && canvasHeight == frame.height) {
                for (FrameRegion r : frame.regions) {
                    for (int row = 0; row < r.height; row++) {
                        System.arraycopy(r.argb, r.offset + row * r.stride,
                                canvas, (r.y + row) * canvasWidth + r.x, r.width);
                    }
                }
            }
            if (autoApply) {
                service.frameApplied(frame, 200_000L);
                if (autoDraw) {
                    service.frameDrawn(frame.epoch, frame.generation, frame.sequence);
                }
            }
        }

        @Override public void onLocalRedrawRequested(boolean rebindOutput) {
            redrawRequests.incrementAndGet();
            if (rebindOutput) rebindRequests.incrementAndGet();
            if (autoRespondToRedraw && lastFrame != null) {
                service.frameDrawn(lastFrame.epoch, lastFrame.generation, lastFrame.sequence);
            }
        }

        @Override public void onCursor(int x, int y) { }
        @Override public void onDisplaysChanged() { }
    }

    // --- Wire protocol helpers ---

    private static void await(BooleanSupplier cond, String message) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!cond.getAsBoolean() && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertTrue(message, cond.getAsBoolean());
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
        in.readFully(new byte[20]); // SetPixelFormat
        assertEquals(2, in.readUnsignedByte()); // SetEncodings
        in.readUnsignedByte();
        int count = in.readUnsignedShort();
        int[] encs = new int[count];
        for (int i = 0; i < count; i++) encs[i] = in.readInt();
        return encs;
    }

    private static void writeRectHeader(DataOutputStream out, int x, int y, int w, int h, int enc)
            throws IOException {
        out.writeShort(x); out.writeShort(y); out.writeShort(w); out.writeShort(h);
        out.writeInt(enc);
    }

    private static void sendRaw565(DataOutputStream out, int x, int y, int w, int h, int rgb565)
            throws IOException {
        out.writeByte(0); out.writeByte(0); out.writeShort(1);
        writeRectHeader(out, x, y, w, h, EncodingId.RAW);
        for (int i = 0; i < w * h; i++) {
            out.writeByte(rgb565 & 0xff);
            out.writeByte((rgb565 >>> 8) & 0xff);
        }
        out.flush();
    }

    private static void sendZlib565(DataOutputStream out, Deflater def, int x, int y, int w, int h, int rgb565)
            throws IOException {
        out.writeByte(0); out.writeByte(0); out.writeShort(1);
        writeRectHeader(out, x, y, w, h, EncodingId.ZLIB);
        byte[] raw = new byte[w * h * 2];
        for (int i = 0; i < w * h; i++) {
            raw[i * 2] = (byte) (rgb565 & 0xff);
            raw[i * 2 + 1] = (byte) ((rgb565 >>> 8) & 0xff);
        }
        writeDeflated(out, def, raw);
        out.flush();
    }

    private static void sendZrleRaw565(DataOutputStream out, Deflater def, int x, int y, int w, int h, int rgb565)
            throws IOException {
        out.writeByte(0); out.writeByte(0); out.writeShort(1);
        writeRectHeader(out, x, y, w, h, EncodingId.ZRLE);
        byte[] tile = new byte[1 + w * h * 2];
        tile[0] = 0; // raw tile subencoding
        for (int i = 0; i < w * h; i++) {
            tile[1 + i * 2] = (byte) (rgb565 & 0xff);
            tile[1 + i * 2 + 1] = (byte) ((rgb565 >>> 8) & 0xff);
        }
        writeDeflated(out, def, tile);
        out.flush();
    }

    private static void sendCopyRect(DataOutputStream out, int dstX, int dstY, int w, int h, int srcX, int srcY)
            throws IOException {
        out.writeByte(0); out.writeByte(0); out.writeShort(1);
        writeRectHeader(out, dstX, dstY, w, h, EncodingId.COPY_RECT);
        out.writeShort(srcX);
        out.writeShort(srcY);
        out.flush();
    }

    private static void sendDesktopSizeResize(DataOutputStream out, int w, int h) throws IOException {
        out.writeByte(0); out.writeByte(0); out.writeShort(1);
        writeRectHeader(out, 0, 0, w, h, -223);
        out.flush();
    }

    private static void sendMvs(DataOutputStream out, int w, int h, byte[] payload) throws IOException {
        out.writeByte(0); out.writeByte(0); out.writeShort(1);
        writeRectHeader(out, 0, 0, w, h, EncodingId.ARD_MVS);
        out.writeInt(payload.length);
        out.write(payload);
        out.flush();
    }

    private static void sendAppleCursorPos(DataOutputStream out, int x, int y) throws IOException {
        out.writeByte(0); out.writeByte(0); out.writeShort(1);
        writeRectHeader(out, x, y, 0, 0, EncodingId.ARD_CURSOR_POS);
        out.flush();
    }

    private static void sendAppleServerAck(DataOutputStream out) throws IOException {
        out.writeByte(0x14);
        out.writeByte(0);
        out.writeShort(4);
        out.writeShort(0);
        out.writeShort(1);
        out.flush();
    }

    private static void writeDeflated(DataOutputStream out, Deflater def, byte[] raw) throws IOException {
        def.setInput(raw);
        byte[] buf = new byte[Math.max(128, raw.length * 2 + 64)];
        int n = def.deflate(buf, 0, buf.length, Deflater.SYNC_FLUSH);
        out.writeInt(n);
        out.write(buf, 0, n);
    }

    /** Consumes client RFB messages, invoking callbacks for non-incremental 0x03, 0x09, key, pointer. */
    private static int readClientMessage(DataInputStream in, AtomicInteger fullReqs,
                                         AtomicInteger appleSubs, AtomicInteger keys,
                                         AtomicInteger pointers) throws IOException {
        int type = in.read();
        if (type == -1) return -1;
        switch (type) {
            case 3 -> {
                boolean inc = in.readBoolean();
                in.readFully(new byte[8]);
                if (!inc && fullReqs != null) fullReqs.incrementAndGet();
            }
            case 0x09 -> {
                in.readFully(new byte[15]);
                if (appleSubs != null) appleSubs.incrementAndGet();
            }
            case 4 -> {
                in.readFully(new byte[7]);
                if (keys != null) keys.incrementAndGet();
            }
            case 5 -> {
                in.readFully(new byte[5]);
                if (pointers != null) pointers.incrementAndGet();
            }
            default -> throw new IOException("Unexpected client msg type=" + type);
        }
        return type;
    }

    // -------------------------------------------------------------------------
    // IT-01 & IT-04: Apple push stall triggers bounded L3 (0x03+0x09) and recovers without reconnect
    // -------------------------------------------------------------------------
    @Test public void it01And04_applePushStallTriggersResubscribeAndRecoversWithoutReconnect() throws Exception {
        ExecutorService serverExec = Executors.newSingleThreadExecutor();
        AtomicInteger authCount = new AtomicInteger();
        AtomicInteger fullReqs = new AtomicInteger();
        AtomicInteger appleSubs = new AtomicInteger();
        AtomicInteger keys = new AtomicInteger();
        CountDownLatch allowRecoveryFrame = new CountDownLatch(1);
        try (ServerSocket ss = new ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))) {
            Future<?> serverTask = serverExec.submit(() -> {
                try (Socket s = ss.accept()) {
                    s.setSoTimeout(10_000);
                    DataInputStream in = new DataInputStream(new BufferedInputStream(s.getInputStream()));
                    DataOutputStream out = new DataOutputStream(new BufferedOutputStream(s.getOutputStream()));
                    handshake(in, out, true, 8, 4);
                    authCount.incrementAndGet();
                    // Read initial 0x03 + 0x09 (may include SUBSCRIPTION_REBIND)
                    while (appleSubs.get() < 1) readClientMessage(in, fullReqs, appleSubs, keys, null);
                    sendRaw565(out, 0, 0, 8, 4, 0xf800); // red seed
                    int subsBeforeProbe = appleSubs.get();
                    // Wait for key input + L3 resubscribe (0x03 + 0x09)
                    while (appleSubs.get() <= subsBeforeProbe) {
                        int t = readClientMessage(in, fullReqs, appleSubs, keys, null);
                        if (t == -1) return null;
                    }
                    assertTrue(allowRecoveryFrame.await(5, TimeUnit.SECONDS));
                    sendRaw565(out, 0, 0, 8, 4, 0x07e0); // green recovery frame
                    while (readClientMessage(in, fullReqs, appleSubs, keys, null) != -1) { }
                } catch (IOException ignored) { }
                return null;
            });

            try (Harness h = new Harness(ss.getLocalPort(), EncodingMode.COMPATIBLE, true)) {
                await(() -> h.service.frameSync() == FrameSyncState.SYNCED
                        && h.observer.canvas != null && h.observer.canvas[0] == 0xffff0000, "initial seed");
                int subsBefore = appleSubs.get();
                // Meaningful key input, then silence for 6s -> SUSPECTED -> L3 (0x03 + 0x09)
                h.runOnUi(() -> assertTrue(h.service.key(0x0061, true)));
                await(() -> keys.get() >= 1 && h.service.pipelineSnapshot().lastMeaningfulInputSentNs() > 0L,
                        "key delivered");

                h.advanceAndTick(6 * SEC);
                await(() -> appleSubs.get() > subsBefore && fullReqs.get() >= 2,
                        "IT-01: L3 Apple 0x03+0x09 resubscribe expected");
                assertEquals(FrameHealthState.SUSPECTED, h.service.recoveryStatus().healthState());
                assertEquals(FrameRecoveryLevel.L3_REMOTE_REFRESH, h.service.recoveryStatus().activeLevel());

                // Server restores pixel flow -> recovers without reconnecting (IT-04)
                allowRecoveryFrame.countDown();
                await(() -> h.observer.canvas != null && h.observer.canvas[0] == 0xff00ff00
                        && h.service.recoveryStatus().lastResult() == FrameRecoveryStatus.Result.SUCCEEDED,
                        "IT-04: green pixel recovery");
                assertEquals(1, authCount.get());
                assertEquals(FrameHealthState.CURRENT, h.service.recoveryStatus().healthState());
                assertEquals(0, h.service.transportStatus().encoding().fallbackCount());
            }
            serverTask.get(5, TimeUnit.SECONDS);
        } finally {
            serverExec.shutdownNow();
        }
    }

    // -------------------------------------------------------------------------
    // IT-02 & Key Scenario B: Continuous Cursor / ServerAck without pixels NEVER confirms recovery
    // -------------------------------------------------------------------------
    @Test public void it02AndScenarioB_nonPixelControlAndCursorTrafficDoesNotConfirmRecovery() throws Exception {
        ExecutorService serverExec = Executors.newCachedThreadPool();
        AtomicInteger authCount = new AtomicInteger();
        AtomicInteger epoch1AppleSubs = new AtomicInteger();
        AtomicInteger epoch1Keys = new AtomicInteger();
        AtomicBoolean stopNoise = new AtomicBoolean();
        try (ServerSocket ss = new ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))) {
            Future<?> serverTask = serverExec.submit(() -> {
                // Connection 1: initial red seed, then ONLY Cursor (-232) and ServerAck (0x14), NO pixels!
                try (Socket s1 = ss.accept()) {
                    s1.setSoTimeout(10_000);
                    DataInputStream in = new DataInputStream(new BufferedInputStream(s1.getInputStream()));
                    DataOutputStream out = new DataOutputStream(new BufferedOutputStream(s1.getOutputStream()));
                    handshake(in, out, true, 8, 4);
                    authCount.incrementAndGet();
                    while (epoch1AppleSubs.get() < 1) readClientMessage(in, null, epoch1AppleSubs, epoch1Keys, null);
                    sendRaw565(out, 0, 0, 8, 4, 0xf800);
                    Future<?> noise = serverExec.submit(() -> {
                        try {
                            int x = 1;
                            while (!stopNoise.get() && !s1.isClosed()) {
                                synchronized (out) {
                                    sendAppleCursorPos(out, x++ & 7, 1);
                                    sendAppleServerAck(out);
                                }
                                Thread.sleep(40);
                            }
                        } catch (Exception ignored) { }
                    });
                    try {
                        while (readClientMessage(in, null, epoch1AppleSubs, epoch1Keys, null) != -1) { }
                    } finally {
                        stopNoise.set(true);
                        noise.cancel(true);
                    }
                } catch (IOException ignored) { }

                // Connection 2 (after L4 reconnect): delivers real blue pixels
                try (Socket s2 = ss.accept()) {
                    s2.setSoTimeout(10_000);
                    DataInputStream in = new DataInputStream(new BufferedInputStream(s2.getInputStream()));
                    DataOutputStream out = new DataOutputStream(new BufferedOutputStream(s2.getOutputStream()));
                    handshake(in, out, true, 8, 4);
                    authCount.incrementAndGet();
                    AtomicInteger subs2 = new AtomicInteger();
                    while (subs2.get() < 1) readClientMessage(in, null, subs2, null, null);
                    sendRaw565(out, 0, 0, 8, 4, 0x001f); // blue
                    while (readClientMessage(in, null, subs2, null, null) != -1) { }
                } catch (IOException ignored) { }
                return null;
            });

            try (Harness h = new Harness(ss.getLocalPort(), EncodingMode.COMPATIBLE, true)) {
                await(() -> h.service.frameSync() == FrameSyncState.SYNCED, "seed synced");
                long seedPixelNs = h.service.pipelineSnapshot().lastActualPixelChangeNs();
                int subsBefore = epoch1AppleSubs.get();

                h.runOnUi(() -> h.service.input().click(1));
                await(() -> h.service.pipelineSnapshot().lastMeaningfulInputSentNs() > 0L, "click sent");

                // 6s -> L3 attempt #1 (SUSPECTED silent probe)
                long refreshBefore = h.service.pipelineSnapshot().lastRefreshSentNs();
                h.advanceAndTick(6 * SEC);
                await(() -> epoch1AppleSubs.get() > subsBefore
                                && h.service.pipelineSnapshot().lastRefreshSentNs() > refreshBefore,
                        "L3 attempt 1 sent");
                long refresh1Ns = h.service.pipelineSnapshot().lastRefreshSentNs();
                Thread.sleep(150); // let multiple Cursor & ServerAck packets arrive
                assertEquals("Non-pixel Cursor/Ack must not advance lastActualPixelChangeNs",
                        seedPixelNs, h.service.pipelineSnapshot().lastActualPixelChangeNs());
                assertTrue("Recovery must still be active despite Cursor/Ack traffic",
                        h.service.recoveryStatus().recovering());

                // 11s -> L3 attempt #1 times out -> escalates to L3 attempt #2
                int subsAfter1 = epoch1AppleSubs.get();
                h.advanceAndTick(11 * SEC);
                await(() -> epoch1AppleSubs.get() > subsAfter1
                        && h.service.pipelineSnapshot().lastRefreshSentNs() > refresh1Ns, "L3 attempt 2 sent");
                Thread.sleep(150);
                assertEquals(seedPixelNs, h.service.pipelineSnapshot().lastActualPixelChangeNs());

                // 11s -> L3 attempt #2 times out -> escalates to L4 reconnect -> epoch 2 delivers blue frame
                h.advanceAndTick(11 * SEC);
                await(() -> h.service.state() == SessionService.State.RECONNECT_WAIT || authCount.get() == 2,
                        "L4 reconnect scheduled");
                h.advanceAndTick(2 * SEC);
                await(() -> authCount.get() == 2 && h.observer.canvas != null
                        && h.observer.canvas[0] == 0xff0000ff, "L4 reconnect restored real pixels");
                assertEquals(FrameRecoveryStatus.Result.SUCCEEDED, h.service.recoveryStatus().lastResult());
                assertEquals(0, h.service.transportStatus().encoding().fallbackCount());
            }
            serverTask.get(5, TimeUnit.SECONDS);
        } finally {
            stopNoise.set(true);
            serverExec.shutdownNow();
        }
    }

    // -------------------------------------------------------------------------
    // IT-03: MVS QuantizationUpdate and Partial All-Skip NEVER confirm seed or recovery
    // -------------------------------------------------------------------------
    @Test public void it03_mvsQuantizationAndAllSkipDoNotConfirmSeedOrRecovery() throws Exception {
        ExecutorService serverExec = Executors.newSingleThreadExecutor();
        CountDownLatch allowFullSeed = new CountDownLatch(1);
        CountDownLatch allowRealPartial = new CountDownLatch(1);
        AtomicInteger appleSubs = new AtomicInteger();
        AtomicInteger keys = new AtomicInteger();
        try (ServerSocket ss = new ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))) {
            Future<?> serverTask = serverExec.submit(() -> {
                try (Socket s = ss.accept()) {
                    s.setSoTimeout(10_000);
                    DataInputStream in = new DataInputStream(new BufferedInputStream(s.getInputStream()));
                    DataOutputStream out = new DataOutputStream(new BufferedOutputStream(s.getOutputStream()));
                    handshake(in, out, true, 16, 8);
                    while (appleSubs.get() < 1) readClientMessage(in, null, appleSubs, keys, null);

                    // Phase 1: ONLY MVS QuantizationUpdate (0x02) -> must NOT complete seed!
                    sendMvs(out, 16, 8, MvsProtocolIntegrationTest.quantUpdate(16));
                    assertTrue(allowFullSeed.await(5, TimeUnit.SECONDS));

                    // Phase 2: Real MVS Full seed (gray)
                    sendMvs(out, 16, 8, MvsProtocolIntegrationTest.full16x8Gray());

                    // Wait for key + L3 resubscribe
                    int subsBefore = appleSubs.get();
                    while (appleSubs.get() <= subsBefore) {
                        if (readClientMessage(in, null, appleSubs, keys, null) == -1) return null;
                    }

                    // Phase 3: Answer L3 with ONLY QuantizationUpdate + Partial All-Skip -> must NOT confirm!
                    sendMvs(out, 16, 8, MvsProtocolIntegrationTest.quantUpdate(16));
                    sendMvs(out, 16, 8, MvsProtocolIntegrationTest.partial16x8AllSkip());
                    assertTrue(allowRealPartial.await(5, TimeUnit.SECONDS));

                    // Phase 4: Send real changed MVS Partial (CrUp -> tile 0 becomes REDDISH)
                    sendMvs(out, 16, 8, MvsProtocolIntegrationTest.partial16x8CrUp());
                    while (readClientMessage(in, null, appleSubs, keys, null) != -1) { }
                } catch (IOException ignored) { }
                return null;
            });

            try (Harness h = new Harness(ss.getLocalPort(), EncodingMode.ARD_MVS_PREFERRED, true)) {
                await(() -> h.service.pipelineSnapshot() != null
                        && h.service.pipelineSnapshot().lastMvsStateUpdateNs() > 0L, "quant received");
                assertFalse("QuantizationUpdate alone must not mark framebuffer complete",
                        h.service.pipelineSnapshot().framebufferComplete());
                assertEquals(0L, h.service.pipelineSnapshot().lastActualPixelChangeNs());
                assertEquals(FrameSyncState.WAITING_SEED, h.service.frameSync());

                allowFullSeed.countDown();
                await(() -> h.service.frameSync() == FrameSyncState.SYNCED
                        && h.observer.canvas != null && h.observer.canvas[0] == MvsProtocolIntegrationTest.GRAY,
                        "MVS full seed synced");
                long seedPixelNs = h.service.pipelineSnapshot().lastActualPixelChangeNs();
                int subsBefore = appleSubs.get();

                // Trigger L3 via meaningful input + 6s silence
                h.runOnUi(() -> h.service.key(0x0061, true));
                await(() -> keys.get() >= 1 && h.service.pipelineSnapshot().lastMeaningfulInputSentNs() > 0L,
                        "key sent");
                h.advanceAndTick(6 * SEC);
                await(() -> appleSubs.get() > subsBefore, "L3 sent");

                // Wait for Quant + All-Skip to be processed
                await(() -> {
                    MvsStats mvs = h.service.transportStatus().encodingStats() == null ? null
                            : h.service.transportStatus().encodingStats().mvs();
                    return mvs != null && mvs.quantUpdates() >= 2 && mvs.partialUpdates() >= 1;
                }, "Quant + All-Skip decoded");
                assertEquals("Quant + All-Skip must not advance lastActualPixelChangeNs",
                        seedPixelNs, h.service.pipelineSnapshot().lastActualPixelChangeNs());
                assertTrue("L3 must still be awaiting real pixel change",
                        h.service.recoveryStatus().recovering());

                // Now send actual pixel-changing MVS Partial -> recovers cleanly!
                allowRealPartial.countDown();
                await(() -> h.observer.canvas[0] == MvsProtocolIntegrationTest.REDDISH
                        && h.service.recoveryStatus().lastResult() == FrameRecoveryStatus.Result.SUCCEEDED,
                        "real MVS partial confirmed recovery");
                assertEquals(0, h.service.transportStatus().encoding().fallbackCount());
            }
            serverTask.get(5, TimeUnit.SECONDS);
        } finally {
            serverExec.shutdownNow();
        }
    }

    // -------------------------------------------------------------------------
    // IT-05: Unanswered full refresh times out from flushedAt without deadlocking waitFull
    // -------------------------------------------------------------------------
    @Test public void it05_unansweredFullRefreshTimesOutFromFlushedAtAndEscalatesCleanly() throws Exception {
        ExecutorService serverExec = Executors.newSingleThreadExecutor();
        AtomicInteger fullReqs = new AtomicInteger();
        AtomicInteger appleSubs = new AtomicInteger();
        AtomicInteger keys = new AtomicInteger();
        try (ServerSocket ss = new ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))) {
            Future<?> serverTask = serverExec.submit(() -> {
                try (Socket s = ss.accept()) {
                    s.setSoTimeout(10_000);
                    DataInputStream in = new DataInputStream(new BufferedInputStream(s.getInputStream()));
                    DataOutputStream out = new DataOutputStream(new BufferedOutputStream(s.getOutputStream()));
                    handshake(in, out, true, 8, 4);
                    while (appleSubs.get() < 1) readClientMessage(in, fullReqs, appleSubs, keys, null);
                    sendRaw565(out, 0, 0, 8, 4, 0xf800);

                    // Swallow the 1st L3 refresh completely (zero reply), answer ONLY the 2nd L3 refresh!
                    int baseSubs = appleSubs.get();
                    while (appleSubs.get() < baseSubs + 2) {
                        if (readClientMessage(in, fullReqs, appleSubs, keys, null) == -1) return null;
                    }
                    sendRaw565(out, 0, 0, 8, 4, 0x07e0);
                    while (readClientMessage(in, fullReqs, appleSubs, keys, null) != -1) { }
                } catch (IOException ignored) { }
                return null;
            });

            try (Harness h = new Harness(ss.getLocalPort(), EncodingMode.COMPATIBLE, true)) {
                await(() -> h.service.frameSync() == FrameSyncState.SYNCED, "seed");
                int baseSubs = appleSubs.get();
                h.runOnUi(() -> h.service.key(0x0062, true));
                await(() -> keys.get() >= 1 && h.service.pipelineSnapshot().lastMeaningfulInputSentNs() > 0L, "key");

                long seedFlush = h.service.pipelineSnapshot().lastRefreshSentNs();
                h.advanceAndTick(6 * SEC);
                await(() -> appleSubs.get() >= baseSubs + 1
                        && h.service.pipelineSnapshot().lastRefreshSentNs() > seedFlush, "1st L3 flushed");
                long firstFlush = h.service.pipelineSnapshot().lastRefreshSentNs();

                // 11s timeout releases coordinator waitFull and triggers 2nd L3
                h.advanceAndTick(11 * SEC);
                await(() -> appleSubs.get() >= baseSubs + 2
                        && h.service.pipelineSnapshot().lastRefreshSentNs() > firstFlush, "2nd L3 flushed");
                await(() -> h.observer.canvas[0] == 0xff00ff00
                        && h.service.recoveryStatus().lastResult() == FrameRecoveryStatus.Result.SUCCEEDED,
                        "2nd L3 restored green frame");
            }
            serverTask.get(5, TimeUnit.SECONDS);
        } finally {
            serverExec.shutdownNow();
        }
    }

    // -------------------------------------------------------------------------
    // IT-06: Persistent remote failure respects autoReconnect=false (EXHAUSTED) and autoReconnect=true (L4)
    // -------------------------------------------------------------------------
    @Test public void it06_persistentFailureRespectsAutoReconnectOffAndOnWithoutEncodingDowngrade() throws Exception {
        // Part 1: autoReconnect=false -> exhausts without reconnecting
        verifyPersistentFailure(false);
        // Part 2: autoReconnect=true -> escalates to L4 reconnect, preserving encoding mode
        verifyPersistentFailure(true);
    }

    private void verifyPersistentFailure(boolean autoReconnect) throws Exception {
        ExecutorService serverExec = Executors.newSingleThreadExecutor();
        AtomicInteger authCount = new AtomicInteger();
        AtomicInteger subs1 = new AtomicInteger();
        AtomicInteger keys1 = new AtomicInteger();
        try (ServerSocket ss = new ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))) {
            Future<?> serverTask = serverExec.submit(() -> {
                try (Socket s1 = ss.accept()) {
                    s1.setSoTimeout(10_000);
                    DataInputStream in = new DataInputStream(new BufferedInputStream(s1.getInputStream()));
                    DataOutputStream out = new DataOutputStream(new BufferedOutputStream(s1.getOutputStream()));
                    handshake(in, out, true, 8, 4);
                    authCount.incrementAndGet();
                    while (subs1.get() < 1) readClientMessage(in, null, subs1, keys1, null);
                    sendRaw565(out, 0, 0, 8, 4, 0xf800);
                    while (readClientMessage(in, null, subs1, keys1, null) != -1) { }
                } catch (IOException ignored) { }

                if (autoReconnect) {
                    try (Socket s2 = ss.accept()) {
                        s2.setSoTimeout(10_000);
                        DataInputStream in = new DataInputStream(new BufferedInputStream(s2.getInputStream()));
                        DataOutputStream out = new DataOutputStream(new BufferedOutputStream(s2.getOutputStream()));
                        handshake(in, out, true, 8, 4);
                        authCount.incrementAndGet();
                        AtomicInteger subs2 = new AtomicInteger();
                        while (subs2.get() < 1) readClientMessage(in, null, subs2, null, null);
                        sendRaw565(out, 0, 0, 8, 4, 0x001f);
                        while (readClientMessage(in, null, subs2, null, null) != -1) { }
                    } catch (IOException ignored) { }
                }
                return null;
            });

            try (Harness h = new Harness(ss.getLocalPort(), EncodingMode.ZRLE_PREFERRED, autoReconnect)) {
                await(() -> h.service.frameSync() == FrameSyncState.SYNCED, "seed");
                int baseSubs = subs1.get();
                h.runOnUi(() -> h.service.key(0x0063, true));
                await(() -> keys1.get() >= 1 && h.service.pipelineSnapshot().lastMeaningfulInputSentNs() > 0L, "key");

                long refreshBefore = h.service.pipelineSnapshot().lastRefreshSentNs();
                h.advanceAndTick(6 * SEC);
                await(() -> subs1.get() >= baseSubs + 1
                                && h.service.pipelineSnapshot().lastRefreshSentNs() > refreshBefore,
                        "L3 #1");
                long refresh1Ns = h.service.pipelineSnapshot().lastRefreshSentNs();
                h.advanceAndTick(11 * SEC);
                await(() -> subs1.get() >= baseSubs + 2
                                && h.service.pipelineSnapshot().lastRefreshSentNs() > refresh1Ns,
                        "L3 #2");
                h.advanceAndTick(11 * SEC);

                if (!autoReconnect) {
                    await(() -> h.service.recoveryStatus().exhausted(), "expected RECOVERY_EXHAUSTED");
                    assertEquals(1, authCount.get());
                    assertEquals(SessionService.State.CONNECTED, h.service.state());
                    assertEquals(EncodingMode.ZRLE_PREFERRED,
                            h.service.transportStatus().encoding().effectiveMode());
                } else {
                    await(() -> h.service.state() == SessionService.State.RECONNECT_WAIT || authCount.get() == 2,
                            "L4 reconnect scheduled");
                    h.advanceAndTick(2 * SEC);
                    await(() -> authCount.get() == 2 && h.observer.canvas != null
                            && h.observer.canvas[0] == 0xff0000ff, "L4 reconnect succeeded");
                    assertEquals(EncodingMode.ZRLE_PREFERRED,
                            h.service.transportStatus().encoding().effectiveMode());
                    assertEquals(0, h.service.transportStatus().encoding().fallbackCount());
                }
            }
            serverTask.get(5, TimeUnit.SECONDS);
        } finally {
            serverExec.shutdownNow();
        }
    }

    // -------------------------------------------------------------------------
    // IT-07 & Key Scenario D: Valid FramebufferState + stalled UI apply recovers via L2 without remote refresh
    // -------------------------------------------------------------------------
    @Test public void it07AndScenarioD_stalledUiApplyRecoversViaL2LocalSnapshotWithoutRemoteRefresh()
            throws Exception {
        ExecutorService serverExec = Executors.newSingleThreadExecutor();
        AtomicInteger fullReqs = new AtomicInteger();
        AtomicInteger appleSubs = new AtomicInteger();
        CountDownLatch sendSecondUpdate = new CountDownLatch(1);
        try (ServerSocket ss = new ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))) {
            Future<?> serverTask = serverExec.submit(() -> {
                try (Socket s = ss.accept()) {
                    s.setSoTimeout(10_000);
                    DataInputStream in = new DataInputStream(new BufferedInputStream(s.getInputStream()));
                    DataOutputStream out = new DataOutputStream(new BufferedOutputStream(s.getOutputStream()));
                    handshake(in, out, true, 8, 4);
                    while (appleSubs.get() < 1) readClientMessage(in, fullReqs, appleSubs, null, null);
                    sendRaw565(out, 0, 0, 8, 4, 0xf800); // red seed (seq=1)
                    assertTrue(sendSecondUpdate.await(5, TimeUnit.SECONDS));
                    sendRaw565(out, 0, 0, 4, 4, 0x07e0); // partial green delta (seq=2)
                    while (readClientMessage(in, fullReqs, appleSubs, null, null) != -1) { }
                } catch (IOException ignored) { }
                return null;
            });

            try (Harness h = new Harness(ss.getLocalPort(), EncodingMode.COMPATIBLE, true)) {
                await(() -> h.service.frameSync() == FrameSyncState.SYNCED, "seed synced");
                int fullReqsBefore = fullReqs.get();

                // Simulate stalled UI apply: frame #2 is decoded into FramebufferState and enqueued, not applied
                h.observer.autoApply = false;
                sendSecondUpdate.countDown();
                await(() -> h.service.pipelineSnapshot().enqueuedSequence() >= 2L
                                && h.observer.lastFrame != null && h.observer.lastFrame.sequence >= 2L,
                        "seq 2 enqueued and delivered without apply");
                assertEquals(1L, h.service.pipelineSnapshot().appliedSequence());

                // Re-enable UI apply on uiPool so the upcoming L2 local snapshot can be applied
                h.runOnUi(() -> h.observer.autoApply = true);
                h.advanceAndTick(4 * SEC);

                await(() -> h.service.recoveryStatus().lastResult() == FrameRecoveryStatus.Result.SUCCEEDED
                        && h.service.recoveryStatus().lastLevel() == FrameRecoveryLevel.L2_LOCAL_SNAPSHOT,
                        "IT-07: L2 local snapshot recovery expected");
                assertEquals("L2 must rebuild latest green pixels from authoritative FramebufferState",
                        0xff00ff00, h.observer.canvas[0]);
                assertEquals(0xffff0000, h.observer.canvas[7]);
                assertEquals("L2 recovery must not send extra remote full refresh",
                        fullReqsBefore, fullReqs.get());
            }
            serverTask.get(5, TimeUnit.SECONDS);
        } finally {
            serverExec.shutdownNow();
        }
    }

    // -------------------------------------------------------------------------
    // IT-08: Single applied frame with stalled draw callback recovers via L1 without remote refresh
    // -------------------------------------------------------------------------
    @Test public void it08_stalledDrawCallbackRecoversViaL1LocalRedrawWithoutRemoteRefresh() throws Exception {
        ExecutorService serverExec = Executors.newSingleThreadExecutor();
        AtomicInteger fullReqs = new AtomicInteger();
        AtomicInteger appleSubs = new AtomicInteger();
        CountDownLatch sendSingleUpdate = new CountDownLatch(1);
        try (ServerSocket ss = new ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))) {
            Future<?> serverTask = serverExec.submit(() -> {
                try (Socket s = ss.accept()) {
                    s.setSoTimeout(10_000);
                    DataInputStream in = new DataInputStream(new BufferedInputStream(s.getInputStream()));
                    DataOutputStream out = new DataOutputStream(new BufferedOutputStream(s.getOutputStream()));
                    handshake(in, out, true, 8, 4);
                    while (appleSubs.get() < 1) readClientMessage(in, fullReqs, appleSubs, null, null);
                    sendRaw565(out, 0, 0, 8, 4, 0xf800);
                    assertTrue(sendSingleUpdate.await(5, TimeUnit.SECONDS));
                    sendRaw565(out, 0, 0, 2, 2, 0x07e0); // ONLY 1 update (proves no >=3 frames threshold!)
                    while (readClientMessage(in, fullReqs, appleSubs, null, null) != -1) { }
                } catch (IOException ignored) { }
                return null;
            });

            try (Harness h = new Harness(ss.getLocalPort(), EncodingMode.COMPATIBLE, true)) {
                await(() -> h.service.frameSync() == FrameSyncState.SYNCED, "seed");
                int fullReqsBefore = fullReqs.get();

                // Apply succeeds, onDraw callback stalls!
                h.observer.autoDraw = false;
                h.observer.autoRespondToRedraw = true;
                sendSingleUpdate.countDown();
                await(() -> h.service.pipelineSnapshot().appliedSequence() >= 2L, "single frame applied");
                assertEquals(1L, h.service.pipelineSnapshot().drawnSequence());

                h.advanceAndTick(4 * SEC);
                await(() -> h.observer.redrawRequests.get() >= 1
                        && h.service.recoveryStatus().lastResult() == FrameRecoveryStatus.Result.SUCCEEDED
                        && h.service.recoveryStatus().lastLevel() == FrameRecoveryLevel.L1_LOCAL_REDRAW,
                        "IT-08: L1 local redraw recovery expected");
                assertEquals("L1 must not trigger remote full refresh", fullReqsBefore, fullReqs.get());
                assertEquals(2L, h.service.pipelineSnapshot().drawnSequence());
            }
            serverTask.get(5, TimeUnit.SECONDS);
        } finally {
            serverExec.shutdownNow();
        }
    }

    // -------------------------------------------------------------------------
    // IT-09 & Key Scenario A: Exhausted recovery restores display & input when a valid complete frame arrives
    // -------------------------------------------------------------------------
    @Test public void it09AndScenarioA_exhaustedRecoveryRestoresDisplayAndInputOnValidCompleteFrame()
            throws Exception {
        ExecutorService serverExec = Executors.newSingleThreadExecutor();
        AtomicInteger appleSubs = new AtomicInteger();
        CountDownLatch sendDeltaThenComplete = new CountDownLatch(1);
        try (ServerSocket ss = new ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))) {
            Future<?> serverTask = serverExec.submit(() -> {
                try (Socket s = ss.accept()) {
                    s.setSoTimeout(10_000);
                    DataInputStream in = new DataInputStream(new BufferedInputStream(s.getInputStream()));
                    DataOutputStream out = new DataOutputStream(new BufferedOutputStream(s.getOutputStream()));
                    handshake(in, out, true, 8, 4);
                    while (appleSubs.get() < 1) readClientMessage(in, null, appleSubs, null, null);
                    sendRaw565(out, 0, 0, 8, 4, 0xf800); // initial red seed
                    assertTrue(sendDeltaThenComplete.await(5, TimeUnit.SECONDS));
                    // 1) Partial delta (must be suppressed while exhausted/desynced)
                    sendRaw565(out, 0, 0, 2, 2, 0x07e0);
                    Thread.sleep(100);
                    // 2) Valid full-screen complete frame (must NEVER be blocked!)
                    sendRaw565(out, 0, 0, 8, 4, 0x001f);
                    while (readClientMessage(in, null, appleSubs, null, null) != -1) { }
                } catch (Exception ignored) { }
                return null;
            });

            try (Harness h = new Harness(ss.getLocalPort(), EncodingMode.COMPATIBLE, true)) {
                await(() -> h.service.frameSync() == FrameSyncState.SYNCED, "seed");
                assertTrue(h.callOnUi(h.service::acceptsInput));

                // Exhaust render recovery budget (3 calls in <30s)
                h.runOnUi(() -> {
                    h.service.recoverFrame();
                    h.service.recoverFrame();
                    assertFalse(h.service.recoverFrame());
                });
                assertTrue(h.service.isAutoRecoveryExhausted());
                assertTrue(h.service.isSuppressingUntrustedDeltas());
                assertFalse(h.callOnUi(h.service::acceptsInput));

                sendDeltaThenComplete.countDown();
                await(() -> h.service.frameSync() == FrameSyncState.SYNCED
                        && !h.service.isAutoRecoveryExhausted()
                        && !h.service.isSuppressingUntrustedDeltas()
                        && h.observer.canvas[0] == 0xff0000ff,
                        "IT-09: complete frame must heal exhausted state");
                assertTrue("Input must be re-enabled only after complete frame applied",
                        h.callOnUi(h.service::acceptsInput));
            }
            serverTask.get(5, TimeUnit.SECONDS);
        } finally {
            serverExec.shutdownNow();
        }
    }

    // -------------------------------------------------------------------------
    // IT-10: Disconnect during active recovery cancels all timers and tasks cleanly
    // -------------------------------------------------------------------------
    @Test public void it10_disconnectDuringActiveRecoveryCancelsAllTimersAndTasks() throws Exception {
        ExecutorService serverExec = Executors.newSingleThreadExecutor();
        AtomicInteger appleSubs = new AtomicInteger();
        AtomicInteger keys = new AtomicInteger();
        try (ServerSocket ss = new ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))) {
            Future<?> serverTask = serverExec.submit(() -> {
                try (Socket s = ss.accept()) {
                    s.setSoTimeout(10_000);
                    DataInputStream in = new DataInputStream(new BufferedInputStream(s.getInputStream()));
                    DataOutputStream out = new DataOutputStream(new BufferedOutputStream(s.getOutputStream()));
                    handshake(in, out, true, 8, 4);
                    while (appleSubs.get() < 1) readClientMessage(in, null, appleSubs, keys, null);
                    sendRaw565(out, 0, 0, 8, 4, 0xf800);
                    while (readClientMessage(in, null, appleSubs, keys, null) != -1) { }
                } catch (IOException ignored) { }
                return null;
            });

            try (Harness h = new Harness(ss.getLocalPort(), EncodingMode.COMPATIBLE, true)) {
                await(() -> h.service.frameSync() == FrameSyncState.SYNCED, "seed");
                int baseSubs = appleSubs.get();
                h.runOnUi(() -> h.service.key(0x0064, true));
                await(() -> keys.get() >= 1 && h.service.pipelineSnapshot().lastMeaningfulInputSentNs() > 0L, "key");
                h.advanceAndTick(6 * SEC);
                await(() -> appleSubs.get() > baseSubs && h.service.recoveryStatus().recovering(), "L3 active");

                // Disconnect right in the middle of L3 recovery
                h.runOnUi(h.service::disconnect);
                assertEquals(SessionService.State.DISCONNECTED, h.service.state());
                assertEquals(FrameRecoveryStatus.Phase.CANCELLED, h.service.recoveryStatus().phase());
                assertEquals(0, h.scheduler.activeCount());

                // Advancing clock further must do nothing and cause zero failures
                h.advanceAndTick(30 * SEC);
                assertEquals(SessionService.State.DISCONNECTED, h.service.state());
                assertTrue(h.failures.isEmpty());
            }
            serverTask.get(5, TimeUnit.SECONDS);
        } finally {
            serverExec.shutdownNow();
        }
    }

    // -------------------------------------------------------------------------
    // IT-11: Manual refresh preempts active recovery and logs segmented local+remote steps
    // -------------------------------------------------------------------------
    @Test public void it11_manualRefreshPreemptsActiveRecoveryAndLogsFullLifecycle() throws Exception {
        ExecutorService serverExec = Executors.newSingleThreadExecutor();
        AtomicInteger appleSubs = new AtomicInteger();
        AtomicInteger keys = new AtomicInteger();
        CountDownLatch sendManualFrame = new CountDownLatch(1);
        try (ServerSocket ss = new ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))) {
            Future<?> serverTask = serverExec.submit(() -> {
                try (Socket s = ss.accept()) {
                    s.setSoTimeout(10_000);
                    DataInputStream in = new DataInputStream(new BufferedInputStream(s.getInputStream()));
                    DataOutputStream out = new DataOutputStream(new BufferedOutputStream(s.getOutputStream()));
                    handshake(in, out, true, 8, 4);
                    while (appleSubs.get() < 1) readClientMessage(in, null, appleSubs, keys, null);
                    sendRaw565(out, 0, 0, 8, 4, 0xf800);
                    int base = appleSubs.get();
                    // Wait for automatic probe #1, then manual refresh #2
                    while (appleSubs.get() < base + 2) {
                        if (readClientMessage(in, null, appleSubs, keys, null) == -1) return null;
                    }
                    assertTrue(sendManualFrame.await(5, TimeUnit.SECONDS));
                    sendRaw565(out, 0, 0, 8, 4, 0x07e0);
                    while (readClientMessage(in, null, appleSubs, keys, null) != -1) { }
                } catch (Exception ignored) { }
                return null;
            });

            try (Harness h = new Harness(ss.getLocalPort(), EncodingMode.COMPATIBLE, true)) {
                await(() -> h.service.frameSync() == FrameSyncState.SYNCED, "seed");
                int base = appleSubs.get();
                long seedFlush = h.service.pipelineSnapshot().lastRefreshSentNs();
                h.runOnUi(() -> h.service.key(0x0065, true));
                await(() -> keys.get() >= 1 && h.service.pipelineSnapshot().lastMeaningfulInputSentNs() > 0L, "key");
                h.advanceAndTick(6 * SEC);
                await(() -> appleSubs.get() >= base + 1 && h.service.recoveryStatus().recovering()
                        && h.service.pipelineSnapshot().lastRefreshSentNs() > seedFlush, "auto L3 flushed");

                // Preempt with manual refresh; hold the simulated remote reply until local rebuild
                // and remote refresh flush have both executed so the segmented lifecycle is deterministic.
                h.runOnUi(() -> assertTrue(h.service.refreshAndRebuild()));
                await(() -> findLogIndex(h.logs, "Local frame rebuilt") > findLogIndex(h.logs, "Manual refresh requested"),
                        "manual local snapshot applied before advancing its deadline");
                // The cancelled probe still owns its physical response window.
                h.advanceAndTick(11 * SEC);
                await(() -> {
                    int req = findLogIndex(h.logs, "Manual refresh requested");
                    return appleSubs.get() >= base + 2
                            && req >= 0
                            && findLogIndex(h.logs, "Local frame rebuilt") > req
                            && findLogIndex(h.logs, "Remote refresh sent") > req;
                }, "manual USER_REFRESH flushed and local rebuild applied");
                sendManualFrame.countDown();

                await(() -> h.observer.canvas[0] == 0xff00ff00
                        && h.service.recoveryStatus().lastResult() == FrameRecoveryStatus.Result.SUCCEEDED,
                        "manual refresh synchronized");

                int idxReq = findLogIndex(h.logs, "Manual refresh requested");
                int idxLocal = findLogIndex(h.logs, "Local frame rebuilt");
                int idxRemote = findLogIndex(h.logs, "Remote refresh sent");
                int idxSync = findLogIndex(h.logs, "Frame synchronized");
                assertTrue("Missing Manual refresh requested: " + h.logs, idxReq >= 0);
                assertTrue("Missing Local frame rebuilt: " + h.logs, idxLocal > idxReq);
                assertTrue("Missing Remote refresh sent: " + h.logs, idxRemote > idxReq);
                assertTrue("Missing Frame synchronized: " + h.logs, idxSync > idxLocal && idxSync > idxRemote);
            }
            serverTask.get(5, TimeUnit.SECONDS);
        } finally {
            serverExec.shutdownNow();
        }
    }

    // -------------------------------------------------------------------------
    // IT-12: Resize mid-recovery cancels old generation recovery and cleanly syncs new layout
    // -------------------------------------------------------------------------
    @Test public void it12_resizeDuringActiveRecoveryCancelsOldRecoveryAndValidatesNewGeneration()
            throws Exception {
        ExecutorService serverExec = Executors.newSingleThreadExecutor();
        AtomicInteger appleSubs = new AtomicInteger();
        AtomicInteger keys = new AtomicInteger();
        CountDownLatch allowResize = new CountDownLatch(1);
        try (ServerSocket ss = new ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))) {
            Future<?> serverTask = serverExec.submit(() -> {
                try (Socket s = ss.accept()) {
                    s.setSoTimeout(10_000);
                    DataInputStream in = new DataInputStream(new BufferedInputStream(s.getInputStream()));
                    DataOutputStream out = new DataOutputStream(new BufferedOutputStream(s.getOutputStream()));
                    handshake(in, out, true, 8, 4);
                    while (appleSubs.get() < 1) readClientMessage(in, null, appleSubs, keys, null);
                    sendRaw565(out, 0, 0, 8, 4, 0xf800);
                    int base = appleSubs.get();
                    while (appleSubs.get() <= base) {
                        if (readClientMessage(in, null, appleSubs, keys, null) == -1) return null;
                    }
                    assertTrue(allowResize.await(5, TimeUnit.SECONDS));
                    // Resize mid-recovery to 12x6, then send complete green seed for new generation!
                    sendDesktopSizeResize(out, 12, 6);
                    sendRaw565(out, 0, 0, 12, 6, 0x07e0);
                    while (readClientMessage(in, null, appleSubs, keys, null) != -1) { }
                } catch (Exception ignored) { }
                return null;
            });

            try (Harness h = new Harness(ss.getLocalPort(), EncodingMode.COMPATIBLE, true)) {
                await(() -> h.service.frameSync() == FrameSyncState.SYNCED && h.observer.canvasWidth == 8, "seed 8x4");
                long gen1 = h.service.pipelineSnapshot().generation();
                int base = appleSubs.get();
                h.runOnUi(() -> h.service.key(0x0066, true));
                await(() -> keys.get() >= 1 && h.service.pipelineSnapshot().lastMeaningfulInputSentNs() > 0L, "key");
                h.advanceAndTick(6 * SEC);
                await(() -> appleSubs.get() > base && h.service.recoveryStatus().recovering(), "L3 active before resize");
                allowResize.countDown();

                await(() -> h.observer.canvasWidth == 12 && h.observer.canvasHeight == 6
                        && h.service.frameSync() == FrameSyncState.SYNCED
                        && h.service.pipelineSnapshot().generation() > gen1,
                        "IT-12: resized 12x6 synchronized");
                assertEquals(0xff00ff00, h.observer.canvas[0]);
                assertTrue("Old generation recovery should be cancelled on LAYOUT_CHANGED: " + h.logs,
                        findLogIndex(h.logs, "LAYOUT_CHANGED") >= 0);
            }
            serverTask.get(5, TimeUnit.SECONDS);
        } finally {
            serverExec.shutdownNow();
        }
    }

    // -------------------------------------------------------------------------
    // IT-14: Mixed codecs (Raw + Zlib + ZRLE + CopyRect) across L1/L2/L3 keep Inflaters intact
    // -------------------------------------------------------------------------
    @Test public void it14_mixedCodecsRawZlibZrleCopyRectSurviveL1L2L3RecoveryWithIntactInflaters()
            throws Exception {
        ExecutorService serverExec = Executors.newSingleThreadExecutor();
        AtomicInteger appleSubs = new AtomicInteger();
        CountDownLatch step2Zlib = new CountDownLatch(1);
        CountDownLatch step3ZrleAfterL1L2 = new CountDownLatch(1);
        CountDownLatch step4CopyAfterL3 = new CountDownLatch(1);
        try (ServerSocket ss = new ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))) {
            Future<?> serverTask = serverExec.submit(() -> {
                Deflater zlibDef = new Deflater(Deflater.BEST_SPEED);
                Deflater zrleDef = new Deflater(Deflater.BEST_SPEED);
                try (Socket s = ss.accept()) {
                    s.setSoTimeout(10_000);
                    DataInputStream in = new DataInputStream(new BufferedInputStream(s.getInputStream()));
                    DataOutputStream out = new DataOutputStream(new BufferedOutputStream(s.getOutputStream()));
                    handshake(in, out, true, 8, 4);
                    while (appleSubs.get() < 1) readClientMessage(in, null, appleSubs, null, null);
                    // 1) Raw seed (red)
                    sendRaw565(out, 0, 0, 8, 4, 0xf800);
                    assertTrue(step2Zlib.await(5, TimeUnit.SECONDS));
                    // 2) Stateful Zlib update on left 4x4 (green) -> populates Zlib Inflater history
                    sendZlib565(out, zlibDef, 0, 0, 4, 4, 0x07e0);
                    assertTrue(step3ZrleAfterL1L2.await(5, TimeUnit.SECONDS));
                    // 3) Stateful ZRLE update on top-right 4x2 (blue) -> populates ZRLE Inflater history
                    sendZrleRaw565(out, zrleDef, 4, 0, 4, 2, 0x001f);
                    // Wait for L3 refresh
                    int base = appleSubs.get();
                    while (appleSubs.get() <= base) {
                        if (readClientMessage(in, null, appleSubs, null, null) == -1) return null;
                    }
                    assertTrue(step4CopyAfterL3.await(5, TimeUnit.SECONDS));
                    // 4) After L3: continuation Zlib + continuation ZRLE + CopyRect (proves Inflaters NOT reset!)
                    sendZlib565(out, zlibDef, 4, 2, 4, 2, 0xffe0); // yellow via continued Zlib stream
                    sendZrleRaw565(out, zrleDef, 0, 2, 2, 2, 0x07ff); // cyan via continued ZRLE stream
                    sendCopyRect(out, 2, 2, 2, 2, 0, 2); // copy cyan from (0,2) to (2,2)
                    while (readClientMessage(in, null, appleSubs, null, null) != -1) { }
                } catch (Exception ignored) {
                } finally {
                    zlibDef.end();
                    zrleDef.end();
                }
                return null;
            });

            try (Harness h = new Harness(ss.getLocalPort(), EncodingMode.ZRLE_PREFERRED, true)) {
                await(() -> h.service.frameSync() == FrameSyncState.SYNCED && h.observer.canvas[0] == 0xffff0000,
                        "Raw seed");

                // Trigger L1 (stalled draw on Zlib update)
                h.observer.autoDraw = false;
                h.observer.autoRespondToRedraw = true;
                step2Zlib.countDown();
                await(() -> h.service.pipelineSnapshot().appliedSequence() >= 2L, "Zlib applied");
                h.advanceAndTick(4 * SEC);
                await(() -> h.service.recoveryStatus().lastLevel() == FrameRecoveryLevel.L1_LOCAL_REDRAW
                        && h.service.recoveryStatus().lastResult() == FrameRecoveryStatus.Result.SUCCEEDED,
                        "L1 recovered");

                // Trigger L2 (stalled apply on ZRLE update)
                h.observer.autoDraw = true;
                h.observer.autoApply = false;
                step3ZrleAfterL1L2.countDown();
                await(() -> h.service.pipelineSnapshot().enqueuedSequence() >= 3L
                                && h.observer.lastFrame != null && h.observer.lastFrame.sequence >= 3L,
                        "ZRLE enqueued and delivered without apply");
                h.runOnUi(() -> h.observer.autoApply = true);
                h.advanceAndTick(4 * SEC);
                await(() -> h.service.recoveryStatus().lastLevel() == FrameRecoveryLevel.L2_LOCAL_SNAPSHOT
                        && h.service.recoveryStatus().lastResult() == FrameRecoveryStatus.Result.SUCCEEDED,
                        "L2 recovered");

                // Trigger L3 via manual refresh, then verify continued Zlib + ZRLE + CopyRect decode cleanly!
                int base = appleSubs.get();
                h.runOnUi(() -> assertTrue(h.service.refreshAndRebuild()));
                await(() -> appleSubs.get() > base, "L3 sent");
                step4CopyAfterL3.countDown();

                await(() -> h.observer.canvas[2 * 8 + 2] == 0xff00ffff && h.observer.canvas[2 * 8 + 4] == 0xffffff00,
                        "IT-14: continued Zlib + ZRLE + CopyRect decoded without Inflater corruption");
                assertEquals(0xff00ff00, h.observer.canvas[0]); // green (0,0)
                assertEquals(0xff0000ff, h.observer.canvas[4]); // blue (4,0)
                assertEquals(0xff00ffff, h.observer.canvas[2 * 8]); // cyan (0,2)
                assertEquals(0xff00ffff, h.observer.canvas[2 * 8 + 2]); // CopyRect cyan (2,2)
                assertEquals(0xffffff00, h.observer.canvas[2 * 8 + 4]); // yellow (4,2)
                assertEquals(0, h.service.transportStatus().encoding().fallbackCount());
            }
            serverTask.get(5, TimeUnit.SECONDS);
        } finally {
            serverExec.shutdownNow();
        }
    }

    // -------------------------------------------------------------------------
    // IT-15: MVS continuous Full & Partial updates across L1/L2/L3 preserve baseline & 65,000-slot cache
    // -------------------------------------------------------------------------
    @Test public void it15_mvsContinuousFullAndPartialUpdatesSurviveL1L2L3WithoutBaselineOrCacheCorruption()
            throws Exception {
        ExecutorService serverExec = Executors.newSingleThreadExecutor();
        AtomicInteger appleSubs = new AtomicInteger();
        CountDownLatch sendPartialCrUp = new CountDownLatch(1);
        CountDownLatch sendCacheRefAfterL3 = new CountDownLatch(1);
        try (ServerSocket ss = new ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))) {
            Future<?> serverTask = serverExec.submit(() -> {
                try (Socket s = ss.accept()) {
                    s.setSoTimeout(10_000);
                    DataInputStream in = new DataInputStream(new BufferedInputStream(s.getInputStream()));
                    DataOutputStream out = new DataOutputStream(new BufferedOutputStream(s.getOutputStream()));
                    handshake(in, out, true, 16, 8);
                    while (appleSubs.get() < 1) readClientMessage(in, null, appleSubs, null, null);
                    // Populate MVS quant + baseline via Full (both tiles GRAY)
                    sendMvs(out, 16, 8, MvsProtocolIntegrationTest.quantUpdate(16));
                    sendMvs(out, 16, 8, MvsProtocolIntegrationTest.full16x8Gray());
                    assertTrue(sendPartialCrUp.await(5, TimeUnit.SECONDS));
                    // Partial CrUp updates tile 0 to REDDISH AND stores it in MVS cache slot 1!
                    sendMvs(out, 16, 8, MvsProtocolIntegrationTest.partial16x8CrUp());

                    int base = appleSubs.get();
                    while (appleSubs.get() <= base) {
                        if (readClientMessage(in, null, appleSubs, null, null) == -1) return null;
                    }
                    assertTrue(sendCacheRefAfterL3.await(5, TimeUnit.SECONDS));
                    // After L1 + L2 + L3: send Partial referencing cache slot 1 on tile 1 (NO new Quant/Full!)
                    sendMvs(out, 16, 8, MvsProtocolIntegrationTest.partial16x8Cache1OnTile1());
                    while (readClientMessage(in, null, appleSubs, null, null) != -1) { }
                } catch (Exception ignored) { }
                return null;
            });

            try (Harness h = new Harness(ss.getLocalPort(), EncodingMode.ARD_MVS_PREFERRED, true)) {
                await(() -> h.service.frameSync() == FrameSyncState.SYNCED
                        && h.observer.canvas[0] == MvsProtocolIntegrationTest.GRAY, "MVS seed");

                // Exercise L1 redraw on Partial CrUp
                h.observer.autoDraw = false;
                h.observer.autoRespondToRedraw = true;
                sendPartialCrUp.countDown();
                await(() -> h.observer.canvas[0] == MvsProtocolIntegrationTest.REDDISH, "Partial CrUp applied");
                h.advanceAndTick(4 * SEC);
                await(() -> h.service.recoveryStatus().lastLevel() == FrameRecoveryLevel.L1_LOCAL_REDRAW
                        && h.service.recoveryStatus().lastResult() == FrameRecoveryStatus.Result.SUCCEEDED,
                        "L1 done");

                // Exercise L2 + L3 via manual refresh (local snapshot rebuild + remote 0x03+0x09)
                h.observer.autoDraw = true;
                int base = appleSubs.get();
                h.runOnUi(() -> assertTrue(h.service.refreshAndRebuild()));
                await(() -> appleSubs.get() > base, "L3 sent");
                sendCacheRefAfterL3.countDown();

                // Verify tile 1 (x=8, y=0) turns REDDISH directly from MVS cache slot 1 with 0 errors!
                await(() -> h.observer.canvas[8] == MvsProtocolIntegrationTest.REDDISH
                        && h.service.recoveryStatus().lastResult() == FrameRecoveryStatus.Result.SUCCEEDED,
                        "IT-15: MVS cache slot 1 survived L1/L2/L3 intact");
                MvsStats mvs = h.service.transportStatus().encodingStats().mvs();
                assertNotNull(mvs);
                assertEquals(0L, mvs.baselineMissing());
                assertEquals(0L, mvs.invalidCacheRefs());
                assertTrue(mvs.cacheRefs() >= 1L);
                assertEquals(EncodingMode.ARD_MVS_PREFERRED,
                        h.service.transportStatus().encoding().effectiveMode());
                assertEquals(0, h.service.transportStatus().encoding().fallbackCount());
            }
            serverTask.get(5, TimeUnit.SECONDS);
        } finally {
            serverExec.shutdownNow();
        }
    }

    // -------------------------------------------------------------------------
    // IT-16: Slow chunked large rectangle extends L3 timeout without duplicate refresh storm
    // -------------------------------------------------------------------------
    @Test public void it16_slowChunkedLargeRectangleExtendsL3TimeoutWithoutRefreshStorm() throws Exception {
        ExecutorService serverExec = Executors.newSingleThreadExecutor();
        AtomicInteger appleSubs = new AtomicInteger();
        AtomicInteger keys = new AtomicInteger();
        CountDownLatch headerSent = new CountDownLatch(1);
        CountDownLatch releaseRest = new CountDownLatch(1);
        try (ServerSocket ss = new ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))) {
            Future<?> serverTask = serverExec.submit(() -> {
                try (Socket s = ss.accept()) {
                    s.setSoTimeout(10_000);
                    DataInputStream in = new DataInputStream(new BufferedInputStream(s.getInputStream()));
                    DataOutputStream out = new DataOutputStream(new BufferedOutputStream(s.getOutputStream()));
                    handshake(in, out, true, 16, 8);
                    while (appleSubs.get() < 1) readClientMessage(in, null, appleSubs, keys, null);
                    sendRaw565(out, 0, 0, 16, 8, 0xf800);

                    int base = appleSubs.get();
                    while (appleSubs.get() <= base) {
                        if (readClientMessage(in, null, appleSubs, keys, null) == -1) return null;
                    }
                    // Start sending a FramebufferUpdate, flush header + first half of pixels, then pause
                    out.writeByte(0); out.writeByte(0); out.writeShort(1);
                    writeRectHeader(out, 0, 0, 16, 8, EncodingId.RAW);
                    for (int i = 0; i < 64; i++) {
                        out.writeByte(0xe0);
                        out.writeByte(0x07);
                    }
                    out.flush();
                    headerSent.countDown();
                    assertTrue(releaseRest.await(5, TimeUnit.SECONDS));
                    for (int i = 0; i < 64; i++) {
                        out.writeByte(0xe0);
                        out.writeByte(0x07);
                    }
                    out.flush();
                    while (readClientMessage(in, null, appleSubs, keys, null) != -1) { }
                } catch (Exception ignored) { }
                return null;
            });

            try (Harness h = new Harness(ss.getLocalPort(), EncodingMode.COMPATIBLE, true)) {
                await(() -> h.service.frameSync() == FrameSyncState.SYNCED, "seed");
                int base = appleSubs.get();
                h.runOnUi(() -> h.service.key(0x0067, true));
                await(() -> keys.get() >= 1 && h.service.pipelineSnapshot().lastMeaningfulInputSentNs() > 0L, "key");

                h.advanceAndTick(6 * SEC);
                await(() -> appleSubs.get() == base + 1, "L3 #1 sent");
                assertTrue(headerSent.await(5, TimeUnit.SECONDS));
                await(() -> h.service.pipelineSnapshot().currentMsgStartNs() > 0L, "reader in mid-message");

                // Advance 6s (total 12s > 10s L3 timeout, < 15s net stall): active large message MUST extend L3!
                h.advanceAndTick(6 * SEC);
                assertEquals("Must NOT trigger duplicate refresh storm while large rectangle is reading",
                        base + 1, appleSubs.get());
                assertTrue(h.service.recoveryStatus().recovering());

                // Finish chunk -> recovers cleanly on the single refresh!
                releaseRest.countDown();
                await(() -> h.observer.canvas[0] == 0xff00ff00
                        && h.service.recoveryStatus().lastResult() == FrameRecoveryStatus.Result.SUCCEEDED,
                        "chunked large frame recovered");
                assertEquals(base + 1, appleSubs.get());
            }
            serverTask.get(5, TimeUnit.SECONDS);
        } finally {
            serverExec.shutdownNow();
        }
    }

    // -------------------------------------------------------------------------
    // IT-17: Stale Transport epoch delayed callbacks never pollute new Transport epoch
    // -------------------------------------------------------------------------
    @Test public void it17_staleTransportEpochDelayedCallbacksNeverPolluteNewEpoch() throws Exception {
        ExecutorService serverExec = Executors.newSingleThreadExecutor();
        AtomicInteger authCount = new AtomicInteger();
        try (ServerSocket ss = new ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))) {
            Future<?> serverTask = serverExec.submit(() -> {
                for (int conn = 0; conn < 2; conn++) {
                    try (Socket s = ss.accept()) {
                        s.setSoTimeout(10_000);
                        DataInputStream in = new DataInputStream(new BufferedInputStream(s.getInputStream()));
                        DataOutputStream out = new DataOutputStream(new BufferedOutputStream(s.getOutputStream()));
                        handshake(in, out, true, 8, 4);
                        int id = authCount.incrementAndGet();
                        AtomicInteger subs = new AtomicInteger();
                        while (subs.get() < 1) readClientMessage(in, null, subs, null, null);
                        sendRaw565(out, 0, 0, 8, 4, id == 1 ? 0xf800 : 0x07e0);
                        while (readClientMessage(in, null, subs, null, null) != -1) { }
                    } catch (IOException ignored) { }
                }
                return null;
            });

            try (Harness h = new Harness(ss.getLocalPort(), EncodingMode.COMPATIBLE, true)) {
                await(() -> h.service.frameSync() == FrameSyncState.SYNCED && h.observer.lastFrame != null, "epoch 1");
                SessionService.Frame staleEpoch1Frame = h.observer.lastFrame;
                long epoch1 = staleEpoch1Frame.epoch;

                // Trigger clean manual reconnect to epoch 2
                h.runOnUi(h.service::retryNow);
                await(() -> h.service.state() == SessionService.State.RECONNECT_WAIT || authCount.get() == 2,
                        "manual reconnect scheduled");
                h.advanceAndTick(2 * SEC);
                await(() -> authCount.get() == 2 && h.service.frameSync() == FrameSyncState.SYNCED
                        && h.service.pipelineSnapshot().epoch() > epoch1, "epoch 2 synced");

                long epoch2 = h.service.pipelineSnapshot().epoch();
                long app2 = h.service.pipelineSnapshot().appliedSequence();
                long drw2 = h.service.pipelineSnapshot().drawnSequence();

                // Inject delayed callbacks from stale epoch 1
                h.runOnUi(() -> {
                    assertFalse(h.service.acceptsFrame(staleEpoch1Frame));
                    h.service.frameApplied(staleEpoch1Frame, 100_000L);
                    h.service.frameDrawn(epoch1, staleEpoch1Frame.generation, staleEpoch1Frame.sequence + 99);
                });

                FramePipelineProgress.Snapshot snap = h.service.pipelineSnapshot();
                assertEquals(epoch2, snap.epoch());
                assertEquals(app2, snap.appliedSequence());
                assertEquals(drw2, snap.drawnSequence());
                assertEquals(0xff00ff00, h.observer.canvas[0]);
            }
            serverTask.get(5, TimeUnit.SECONDS);
        } finally {
            serverExec.shutdownNow();
        }
    }

    // -------------------------------------------------------------------------
    // IT-18 & Key Scenario C: 30-min static desktop zero false triggers + abrupt TCP drop reconnect
    // -------------------------------------------------------------------------
    @Test public void it18AndScenarioC_staticDesktop30MinutesZeroFalseTriggersAndTcpDropRecovers()
            throws Exception {
        ExecutorService serverExec = Executors.newSingleThreadExecutor();
        AtomicInteger authCount = new AtomicInteger();
        AtomicInteger appleSubs = new AtomicInteger();
        AtomicInteger pointers = new AtomicInteger();
        CountDownLatch dropFirstSocket = new CountDownLatch(1);
        try (ServerSocket ss = new ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))) {
            Future<?> serverTask = serverExec.submit(() -> {
                // Connection 1: 30-minute simulated static desktop, then abrupt TCP drop
                try (Socket s1 = ss.accept()) {
                    s1.setSoTimeout(10_000);
                    DataInputStream in = new DataInputStream(new BufferedInputStream(s1.getInputStream()));
                    DataOutputStream out = new DataOutputStream(new BufferedOutputStream(s1.getOutputStream()));
                    handshake(in, out, true, 8, 4);
                    authCount.incrementAndGet();
                    while (appleSubs.get() < 1) readClientMessage(in, null, appleSubs, null, pointers);
                    sendRaw565(out, 0, 0, 8, 4, 0xf800);
                    // Wait for pointer move and 30-min static test, then close socket abruptly
                    while (!dropFirstSocket.await(15, TimeUnit.MILLISECONDS)) {
                        if (in.available() > 0) readClientMessage(in, null, appleSubs, null, pointers);
                    }
                    s1.setSoLinger(true, 0);
                } catch (Exception ignored) { }

                // Connection 2: auto-reconnect restores green desktop
                try (Socket s2 = ss.accept()) {
                    s2.setSoTimeout(10_000);
                    DataInputStream in = new DataInputStream(new BufferedInputStream(s2.getInputStream()));
                    DataOutputStream out = new DataOutputStream(new BufferedOutputStream(s2.getOutputStream()));
                    handshake(in, out, true, 8, 4);
                    authCount.incrementAndGet();
                    AtomicInteger subs2 = new AtomicInteger();
                    while (subs2.get() < 1) readClientMessage(in, null, subs2, null, null);
                    sendRaw565(out, 0, 0, 8, 4, 0x07e0);
                    while (readClientMessage(in, null, subs2, null, null) != -1) { }
                } catch (IOException ignored) { }
                return null;
            });

            try (Harness h = new Harness(ss.getLocalPort(), EncodingMode.COMPATIBLE, true)) {
                await(() -> h.service.frameSync() == FrameSyncState.SYNCED, "seed");
                int subsAfterSeed = appleSubs.get();

                // Simulate 30 minutes of static desktop with plain pointer movement (Scenario C)
                h.runOnUi(() -> h.service.move(4, 2));
                for (int minute = 0; minute < 30; minute++) {
                    h.advanceAndTick(60 * SEC);
                }
                FrameRecoveryStatus status = h.service.recoveryStatus();
                assertEquals("30-min static desktop must stay IDLE", FrameHealthState.IDLE, status.healthState());
                assertEquals("Zero automatic recoveries on static desktop", 0, status.totalRecoveries());
                assertEquals("Zero extra Apple resubscribes on static desktop", subsAfterSeed, appleSubs.get());
                assertEquals(1, authCount.get());
                assertEquals(0, h.service.transportStatus().encoding().fallbackCount());

                // IT-18: Abrupt TCP drop triggers existing auto-reconnect cleanly
                dropFirstSocket.countDown();
                await(() -> h.service.state() == SessionService.State.RECONNECT_WAIT
                        || authCount.get() == 2, "reconnect scheduled after TCP drop");
                h.advanceAndTick(5 * SEC);
                await(() -> authCount.get() == 2 && h.service.frameSync() == FrameSyncState.SYNCED
                        && h.observer.canvas[0] == 0xff00ff00, "IT-18: reconnected after TCP drop");
            }
            serverTask.get(5, TimeUnit.SECONDS);
        } finally {
            serverExec.shutdownNow();
        }
    }

    private static int findLogIndex(List<String> logs, String needle) {
        for (int i = 0; i < logs.size(); i++) {
            if (logs.get(i).contains(needle)) return i;
        }
        return -1;
    }
}
