import io.github.externalvnc.common.BusinessException;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.zip.CRC32;
import java.util.zip.Deflater;

/** An Apple Push peer sending ordered RGB565 Raw, persistent Zlib and CopyRect updates at 60 Hz. */
public final class ApplePresentationBenchmark {
    private static final int PATCH = 16;
    private static final int SEED_COLOR = 0x07e0;
    private static final int FINAL_COLOR = 0xffff;
    private final int width, height, count;
    private final long pauseMs;
    private final CRC32 expected = new CRC32();
    private final CountDownLatch start = new CountDownLatch(1);
    private final CountDownLatch firstFrame = new CountDownLatch(1);
    private final CountDownLatch lastPacket = new CountDownLatch(1);
    private volatile long lastPacketAt;

    private ApplePresentationBenchmark(int width, int height, int count, long pauseMs) {
        this.width = width;
        this.height = height;
        this.count = count;
        this.pauseMs = pauseMs;
    }

    public static void main(String[] args) throws Exception {
        int width = Integer.parseInt(args[0]), height = Integer.parseInt(args[1]), fps = Integer.parseInt(args[2]);
        int count = Integer.parseInt(args[3]);
        long stall = Long.parseLong(args[4]);
        new ApplePresentationBenchmark(width, height, count, stall).run(fps);
    }

    private void run(int fps) throws Exception {
        var reader = Executors.newSingleThreadExecutor();
        var peer = Executors.newSingleThreadExecutor();
        var pauses = Executors.newSingleThreadScheduledExecutor();
        var failure = new AtomicReference<BusinessException>();
        boolean adaptive = Boolean.getBoolean("externalvnc.benchmark.adaptive");
        int delay = Integer.getInteger("externalvnc.benchmark.applyDelayMs", 0);
        var quality = new io.github.externalvnc.common.QualitySettings(io.github.externalvnc.common.QualityMode.AUTO,
                adaptive ? 0 : fps, fps, io.github.externalvnc.common.QualitySettings.Color.RGB565, false);
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            var accepted = peer.submit(() -> {
                serve(server);
                return null;
            });
            try (LoopbackViewer viewer = new LoopbackViewer("127.0.0.1", server.getLocalPort(), quality, reader,
                    firstFrame::countDown, failure::set, TimeUnit.MILLISECONDS.toNanos(delay))) {
                check(firstFrame.await(8, TimeUnit.SECONDS), "Initial baseline timed out " + failure.get());
                viewer.startMeasurement();
                if (pauseMs > 0) pauses.schedule(() -> viewer.blockOutputFor(pauseMs), 1000, TimeUnit.MILLISECONDS);
                start.countDown();
                check(lastPacket.await(5L + count / 60, TimeUnit.SECONDS), "Peer failed to finish offering updates");
                long limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
                while (viewer.pixel(0) != argb(FINAL_COLOR) && failure.get() == null && System.nanoTime() < limit)
                    TimeUnit.MILLISECONDS.sleep(5);
                check(failure.get() == null, "Viewer failed " + failure.get());
                check(viewer.pixel(0) == argb(FINAL_COLOR), "Last update never reached the output");
                var measured = viewer.stopMeasurement();
                long actual = viewer.checksum();
                check(actual == expected.getValue(), "Final pixels differ: expected " + expected.getValue() + " actual " + actual);
                if (adaptive && delay > 0) check(viewer.presentationLimit() < fps, "Presentation did not adapt to UI pressure");
                System.out.printf("%d,%d,%d,%d,%d,%s,%d,PASS%n", width, height, fps, count, pauseMs,
                        measured.csv(lastPacketAt), actual);
                if (Boolean.getBoolean("externalvnc.benchmark.telemetry")) viewer.reportTelemetry(measured);
            }
            accepted.get(5, TimeUnit.SECONDS);
        } finally {
            start.countDown();
            pauses.shutdownNow();
            reader.shutdownNow();
            peer.shutdownNow();
        }
    }

    private void serve(ServerSocket server) throws Exception {
        try (Socket socket = server.accept()) {
            socket.setTcpNoDelay(true);
            socket.setSoTimeout(12_000);
            var in = new DataInputStream(new BufferedInputStream(socket.getInputStream()));
            var out = new DataOutputStream(new BufferedOutputStream(socket.getOutputStream(), 1 << 16));
            handshake(in, out);
            sendSeed(out);
            check(start.await(10, TimeUnit.SECONDS), "Viewer did not apply seed");
            sendPatches(out);
            while (in.read() != -1) { }
        }
    }

    private void handshake(DataInputStream in, DataOutputStream out) throws IOException {
        out.writeBytes("RFB 003.889\n");
        out.flush();
        in.skipNBytes(12);
        out.writeByte(1);
        out.writeByte(1);
        out.flush();
        check(in.readUnsignedByte() == 1, "Expected None authentication for loopback");
        out.writeInt(0);
        out.flush();
        check(in.readUnsignedByte() == 1, "Expected shared transport");
        out.writeShort(width);
        out.writeShort(height);
        out.write(new byte[16]);
        out.writeInt(4);
        out.writeBytes("loop");
        out.flush();
        check(in.readUnsignedByte() == 0, "Expected pixel format");
        in.skipNBytes(3);
        check(in.readUnsignedByte() == 16, "Expected RGB565");
        in.skipNBytes(15);
        check(in.readUnsignedByte() == 2, "Expected supported encodings");
        in.readUnsignedByte();
        in.skipNBytes(4L * in.readUnsignedShort());
        check(in.readUnsignedByte() == 3 && in.readUnsignedByte() == 0, "Expected initial full refresh");
        in.skipNBytes(8);
        check(in.readUnsignedByte() == 9, "Expected Apple AutoFB subscription");
        in.skipNBytes(15);
    }

    private void sendSeed(DataOutputStream out) throws IOException {
        update(out, 1);
        rectangle(out, 0, 0, width, height, 0);
        byte[] scanline = new byte[width * 2];
        for (int i = 0; i < scanline.length; i += 2) {
            scanline[i] = (byte) SEED_COLOR;
            scanline[i + 1] = (byte) (SEED_COLOR >>> 8);
        }
        for (int row = 0; row < height; row++) out.write(scanline);
        out.flush();
    }

    private void sendPatches(DataOutputStream out) throws IOException {
        int[] truth = new int[width * height];
        Arrays.fill(truth, argb(SEED_COLOR));
        byte[] raw = new byte[PATCH * PATCH * 2], compressed = new byte[raw.length + 128];
        var zlib = new Deflater(1);
        try {
            long began = System.nanoTime();
            for (int i = 1; i <= count; i++) {
                long due = began + i * 1_000_000_000L / 60;
                while (due - System.nanoTime() > 0) LockSupport.parkNanos(due - System.nanoTime());
                int column = 64 + i * 37 % (width - 128), row = 32 + i * 41 % (height - 64);
                int color = i == count ? FINAL_COLOR : ((i * 99) & 0x7bff);
                boolean useZlib = i % 3 == 0;
                update(out, 2);
                rectangle(out, 0, 0, PATCH, PATCH, useZlib ? 6 : 0);
                for (int at = 0; at < raw.length; at += 2) {
                    raw[at] = (byte) color;
                    raw[at + 1] = (byte) (color >>> 8);
                }
                if (useZlib) {
                    zlib.setInput(raw);
                    int compressedLength = zlib.deflate(compressed, 0, compressed.length, Deflater.SYNC_FLUSH);
                    check(compressedLength < compressed.length, "Incomplete Zlib packet");
                    out.writeInt(compressedLength);
                    out.write(compressed, 0, compressedLength);
                } else out.write(raw);
                rectangle(out, column, row, PATCH, PATCH, 1);
                out.writeShort(0);
                out.writeShort(0);
                out.flush();
                paint(truth, 0, 0, argb(color));
                paint(truth, column, row, argb(color));
            }
            lastPacketAt = System.nanoTime();
            for (int pixel : truth) {
                expected.update(pixel >>> 24);
                expected.update(pixel >>> 16);
                expected.update(pixel >>> 8);
                expected.update(pixel);
            }
            lastPacket.countDown();
        } finally {
            zlib.end();
        }
    }

    private void paint(int[] image, int x, int y, int color) {
        for (int row = y; row < y + PATCH; row++)
            Arrays.fill(image, row * width + x, row * width + x + PATCH, color);
    }

    private static void update(DataOutputStream out, int count) throws IOException {
        out.writeByte(0);
        out.writeByte(0);
        out.writeShort(count);
    }

    private static void rectangle(DataOutputStream out, int x, int y, int w, int h, int encoding) throws IOException {
        out.writeShort(x);
        out.writeShort(y);
        out.writeShort(w);
        out.writeShort(h);
        out.writeInt(encoding);
    }

    private static int argb(int rgb565) {
        int r = rgb565 >>> 11 & 31, g = rgb565 >>> 5 & 63, b = rgb565 & 31;
        return 0xff000000 | ((r << 3 | r >>> 2) << 16) | ((g << 2 | g >>> 4) << 8) | b << 3 | b >>> 2;
    }

    private static void check(boolean condition, String detail) throws IOException {
        if (!condition) throw new IOException(detail);
    }
}
