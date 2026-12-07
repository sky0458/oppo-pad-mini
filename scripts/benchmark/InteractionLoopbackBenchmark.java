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
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLongArray;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;

/** Matches a synthetic keysym to a distinct remote pixel and then to the JVM output's draw callback. */
public final class InteractionLoopbackBenchmark {
    private static final int TRIGGERS = 12, TAG_KEY = 0x4100, TAG_PIXEL = 0x7c00;
    private static final int META = 0xffe7, TAB = 0xff09;
    private final AtomicLongArray captured = new AtomicLongArray(TRIGGERS);
    private final AtomicLongArray peerRead = new AtomicLongArray(TRIGGERS);
    private final AtomicLongArray pixelFlushed = new AtomicLongArray(TRIGGERS);
    private final AtomicLongArray drew = new AtomicLongArray(TRIGGERS);
    private final AtomicInteger wheel = new AtomicInteger(), moves = new AtomicInteger();
    private final List<Integer> sent = new ArrayList<>(), received = new ArrayList<>();
    private final int width, height;

    private InteractionLoopbackBenchmark(String scenario) {
        width = "large-reader".equals(scenario) ? 1920 : 320;
        height = "large-reader".equals(scenario) ? 1080 : 180;
    }

    public static void main(String[] args) throws Exception {
        int hz = Integer.parseInt(args[0]), fps = Integer.parseInt(args[1]);
        String scenario = args[2];
        var trial = new InteractionLoopbackBenchmark(scenario);
        trial.run(hz, fps, scenario);
    }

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
                    awaitDraw(index);
                }
                StageTiming.end();
                closing.set(true);
            }
            peer.get(5, TimeUnit.SECONDS);
            if (failure.get() != null || !sent.equals(received))
                throw new IllegalStateException("Ordered key delivery failed", failure.get());
            System.out.printf(Locale.ROOT, "%s,%d,%d,%d,%d,%d,%d,%d,%d,%.3f,%.3f,%.3f%n",
                    scenario, hz, fps, limit, offered, moves.get(), wheel.get(), received.size(), TRIGGERS,
                    percentile(captured, peerRead), percentile(peerRead, pixelFlushed), percentile(captured, drew));
            for (int i = 0; i < TRIGGERS; i++) {
                System.err.printf(Locale.ROOT, "ECHO index=%d captureToPeerNs=%d peerToPixelFlushNs=%d pixelFlushToDrawNs=%d captureToDrawNs=%d%n",
                        i, peerRead.get(i) - captured.get(i), pixelFlushed.get(i) - peerRead.get(i),
                        drew.get(i) - pixelFlushed.get(i), drew.get(i) - captured.get(i));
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
        if (drew.get(index) == 0) throw new IllegalStateException("No applied response for marker " + index);
    }

    private void drewPixel(int color) {
        for (int i = 0; i < TRIGGERS; i++) {
            if (color == PixelReader.decodeRgb565(TAG_PIXEL + i) && peerRead.get(i) > 0)
                drew.compareAndSet(i, 0, System.nanoTime());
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
                    if (tag >= 0) {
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

    private static double percentile(AtomicLongArray starts, AtomicLongArray ends) {
        long[] times = new long[TRIGGERS];
        for (int i = 0; i < times.length; i++) times[i] = ends.get(i) - starts.get(i);
        Arrays.sort(times);
        return times[(times.length * 95 + 99) / 100 - 1] / 1e6;
    }
}
