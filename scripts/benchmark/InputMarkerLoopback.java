import io.github.externalvnc.common.QualityMode;
import io.github.externalvnc.common.QualitySettings;
import io.github.externalvnc.repo.manager.rfb.codec.PixelReader;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLongArray;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;

/** Matches a synthetic keysym to a distinct remote pixel and then to the JVM output's draw callback. */
public final class InputMarkerLoopback {
    private static final int TRIGGERS = 12, TAG_KEY = 0x4100, TAG_PIXEL = 0x7c00;
    private static final int META = 0xffe7, TAB = 0xff09;
    private static final ThreadLocal<Integer> PRODUCER = new ThreadLocal<>();
    private static volatile InputMarkerLoopback active;
    private final AtomicLongArray captured = new AtomicLongArray(TRIGGERS);
    private final AtomicLongArray enqueued = new AtomicLongArray(TRIGGERS);
    private final AtomicLongArray wireStarted = new AtomicLongArray(TRIGGERS);
    private final AtomicLongArray wireReturned = new AtomicLongArray(TRIGGERS);
    private final AtomicLongArray peerRead = new AtomicLongArray(TRIGGERS);
    private final AtomicLongArray pixelFlushed = new AtomicLongArray(TRIGGERS);
    private final AtomicLongArray drew = new AtomicLongArray(TRIGGERS);
    private final AtomicInteger duplicate = new AtomicInteger();
    private final AtomicLongArray overwritten = new AtomicLongArray(TRIGGERS);
    private final AtomicInteger wheel = new AtomicInteger(), moves = new AtomicInteger();
    private final List<Integer> sent = new ArrayList<>(), received = new ArrayList<>();
    private final int width, height;

    private InputMarkerLoopback(String scenario) {
        width = "large-reader".equals(scenario) ? 1920 : 320;
        height = "large-reader".equals(scenario) ? 1080 : 180;
    }

    public static void main(String[] args) throws Exception {
        int hz = Integer.parseInt(args[0]), fps = Integer.parseInt(args[1]);
        String scenario = args[2];
        var trial = new InputMarkerLoopback(scenario);
        active = trial;
        try {
            trial.run(hz, fps, scenario);
        } finally {
            active = null;
        }
    }

    public static void producer(int key, boolean down) {
        if (down && tagged(key)) PRODUCER.set(key - TAG_KEY);
    }

    public static void producerDone() { PRODUCER.remove(); }

    public static void enqueue() {
        Integer id = PRODUCER.get();
        var trial = active;
        if (id != null && trial != null) trial.enqueued.compareAndSet(id, 0, System.nanoTime());
    }

    public static void wireStart(int key, boolean down) {
        var trial = active;
        if (trial != null && down && tagged(key)) trial.wireStarted.compareAndSet(key - TAG_KEY, 0, System.nanoTime());
    }

    public static void wireReturned(int key, boolean down) {
        var trial = active;
        if (trial != null && down && tagged(key)) trial.wireReturned.compareAndSet(key - TAG_KEY, 0, System.nanoTime());
    }

    private static boolean tagged(int key) { return key >= TAG_KEY && key < TAG_KEY + TRIGGERS; }

    private void run(int hz, int fps, String scenario) throws Exception {
        var threads = Executors.newFixedThreadPool(2);
        var failure = new AtomicReference<Throwable>();
        var seed = new CountDownLatch(1);
        var closing = new AtomicBoolean();
        try (var server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            var peer = threads.submit(() -> {
                try (Socket socket = server.accept()) {
                    serve(socket);
                } catch (SocketException disconnected) {
                    if (!closing.get()) throw disconnected;
                }
                return null;
            });
            int offered = 0;
            int limit;
            var quality = new QualitySettings(QualityMode.HIGH, fps, 0, QualitySettings.Color.RGB565, false);
            try (var viewer = new LoopbackViewer(server.getInetAddress().getHostAddress(), server.getLocalPort(),
                    quality, threads, seed::countDown, failure::set)) {
                if (!seed.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("Seed not drawn", failure.get());
                viewer.observeFirstPixel(this::drewPixel);
                limit = viewer.presentationLimit();
                StageTiming.begin();
                for (int index = 0; index < TRIGGERS; index++) {
                    offered += offerMotion(viewer, hz);
                    if (index % 3 == 0) viewer.scroll(35);
                    captured.set(index, System.nanoTime());
                    if ("ui-stall".equals(scenario)) viewer.blockOutputFor(45);
                    send(viewer, META, true);
                    send(viewer, TAB, true);
                    send(viewer, TAB, true);
                    send(viewer, TAB, false);
                    send(viewer, META, false);
                    send(viewer, TAG_KEY + index, true);
                    send(viewer, TAG_KEY + index, false);
                    if (index < TRIGGERS - 3) awaitDraw(index);
                }
                awaitDraw(TRIGGERS - 1);
                StageTiming.end();
                closing.set(true);
            }
            peer.get(5, TimeUnit.SECONDS);
            if (failure.get() != null || !sent.equals(received))
                throw new IllegalStateException("Ordered key delivery failed", failure.get());
            System.out.printf("scope=syntheticJvmAppliedPixels offered=%d cap=%d motionPackets=%d wheelPresses=%d repeatedPixelObservations=%d%n",
                    offered, limit, moves.get(), wheel.get(), duplicate.get());
            for (int i = 0; i < TRIGGERS; i++) {
                long draw = drew.get(i);
                long receivedAt = peerRead.get(i);
                String result = draw > 0 ? "VISIBLE_SIMULATED" : overwritten.get(i) > 0 ? "COALESCED"
                        : receivedAt == 0 ? "MISSING_WIRE" : "MISSING_PIXEL";
                long offeredAt = enqueued.get(i), writerAt = wireStarted.get(i), returnedAt = wireReturned.get(i);
                if (!(captured.get(i) <= offeredAt && offeredAt <= writerAt && writerAt <= returnedAt
                        && returnedAt > 0 && writerAt <= receivedAt))
                    throw new AssertionError("Missing or out of order queue/writer/peer marker " + (i + 1));
                // A loopback peer may consume a successful write before the
                // writer observes flush return. Do not impose the opposite.
                if (draw > 0 && !(receivedAt <= pixelFlushed.get(i) && pixelFlushed.get(i) <= draw))
                    throw new AssertionError("Invalid marker pixel order " + (i + 1));
                System.out.printf("session=1 id=%d result=%s captureNs=%d enqueueNs=%d writerNs=%d writerReturnedNs=%d "
                                + "peerNs=%d markerFlushStartNs=%d appliedNs=%d%n",
                        i + 1, result, captured.get(i), offeredAt, writerAt, returnedAt, receivedAt,
                        pixelFlushed.get(i), draw);
            }
            for (int i = TRIGGERS - 3; i < TRIGGERS - 1; i++) {
                if (overwritten.get(i) == 0 || drew.get(i) != 0) throw new AssertionError("Injected coalescing not observed");
            }
        } finally {
            threads.shutdownNow();
        }
    }

    private int offerMotion(LoopbackViewer viewer, int hz) throws Exception {
        long start = System.nanoTime(), period = 1_000_000_000L / hz;
        int samples = hz / 8;
        for (int i = 0; i < samples; i++) {
            long due = start + i * period;
            while (System.nanoTime() < due) LockSupport.parkNanos(due - System.nanoTime());
            viewer.move((2 * i + 1) % width, (3 * i + 1) % height);
        }
        return samples;
    }

    private void send(LoopbackViewer viewer, int symbol, boolean down) throws Exception {
        if (!viewer.key(symbol, down)) throw new IllegalStateException("Input rejected by trusted viewer");
        sent.add(down ? symbol : -symbol);
    }

    private void awaitDraw(int index) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (drew.get(index) == 0 && System.nanoTime() < deadline) Thread.sleep(1);
        if (drew.get(index) == 0) throw new IllegalStateException("TIMEOUT: no applied response for marker " + (index + 1));
    }

    private void drewPixel(int color) {
        for (int i = 0; i < TRIGGERS; i++) {
            if (color == PixelReader.decodeRgb565(TAG_PIXEL + i) && peerRead.get(i) > 0)
                if (!drew.compareAndSet(i, 0, System.nanoTime())) duplicate.incrementAndGet();
        }
    }

    private void serve(Socket socket) throws IOException {
        socket.setTcpNoDelay(true);
        var in = new DataInputStream(new BufferedInputStream(socket.getInputStream()));
        var out = new DataOutputStream(new BufferedOutputStream(socket.getOutputStream()));
        handshake(in, out);
        byte[] surface = new byte[width * height * 2];
        int tag = -1, generation = 0;
        for (int type; (type = in.read()) != -1;) {
            switch (type) {
                case 3 -> {
                    boolean incremental = in.readBoolean();
                    in.skipNBytes(8);
                    if (tag >= 0 && (tag < TRIGGERS - 3 || tag == TRIGGERS - 1)) {
                        writeRectangle(out, 0, 0, 1, 1);
                        out.writeByte(TAG_PIXEL + tag);
                        out.writeByte((TAG_PIXEL + tag) >>> 8);
                        // Record the final flush handoff before the peer can decode the marker.
                        pixelFlushed.set(tag, System.nanoTime());
                        out.flush();
                        tag = -1;
                    } else {
                        int top = incremental ? 1 : 0;
                        writeRectangle(out, 0, top, width, height - top);
                        Arrays.fill(surface, (byte) ++generation);
                        out.write(surface, 0, width * (height - top) * 2);
                        out.flush();
                    }
                }
                case 4 -> {
                    boolean down = in.readBoolean();
                    in.readUnsignedShort();
                    int key = in.readInt();
                    received.add(down ? key : -key);
                    if (down && key >= TAG_KEY && key < TAG_KEY + TRIGGERS) {
                        if (tag >= 0) overwritten.set(tag, 1);
                        tag = key - TAG_KEY;
                        peerRead.set(tag, System.nanoTime());
                    }
                }
                case 5 -> {
                    int buttons = in.readUnsignedByte();
                    in.skipNBytes(4);
                    if ((buttons & 24) != 0) wheel.incrementAndGet();
                    else moves.incrementAndGet();
                }
                default -> throw new IOException("Unexpected RFB client message " + type);
            }
        }
    }

    private void handshake(DataInputStream in, DataOutputStream out) throws IOException {
        out.writeBytes("RFB 003.008\n");
        out.flush();
        in.skipNBytes(12);
        out.writeShort(0x0101);
        out.flush();
        if (in.readUnsignedByte() != 1) throw new IOException("Expected No Authentication");
        out.writeInt(0);
        out.flush();
        if (in.readUnsignedByte() != 1) throw new IOException("Expected ClientInit shared flag");
        out.writeShort(width);
        out.writeShort(height);
        out.write(new byte[16]);
        out.writeInt(0);
        out.flush();
        if (in.readUnsignedByte() != 0) throw new IOException("Expected pixel format");
        in.skipNBytes(3);
        if (in.readUnsignedByte() != 16) throw new IOException("Expected RGB565");
        in.skipNBytes(15);
        if (in.readUnsignedShort() != 0x0200) throw new IOException("Expected SetEncodings");
        in.skipNBytes(in.readUnsignedShort() * 4);
    }

    private static void writeRectangle(DataOutputStream out, int x, int y, int width, int height) throws IOException {
        out.writeInt(1);
        out.writeShort(x);
        out.writeShort(y);
        out.writeShort(width);
        out.writeShort(height);
        out.writeInt(0);
    }

}
