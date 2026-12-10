import io.github.externalvnc.common.BusinessException;
import io.github.externalvnc.common.EncodingMode;
import io.github.externalvnc.common.QualityMode;
import io.github.externalvnc.common.QualitySettings;
import io.github.externalvnc.repo.manager.rfb.FramebufferState;
import io.github.externalvnc.repo.manager.rfb.codec.DecodeContext;
import io.github.externalvnc.repo.manager.rfb.codec.EncodingId;
import io.github.externalvnc.repo.manager.rfb.codec.PixelFormat;
import io.github.externalvnc.repo.manager.rfb.codec.RectangleHeader;
import io.github.externalvnc.repo.manager.rfb.codec.ard.mvs.ArdMvsDecoder;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.zip.CRC32;

/** Sends the same legal ARD MVS Full/Partial trace over TCP to the production viewer. */
public final class MvsPipelineBenchmark {
    private static final int END_PIXEL = 0xffff00ff;

    private record Trace(int width, int height, byte[] full, byte[][] updates) {
        byte[] update(int index) { return updates[index % updates.length]; }

        long checksum(int updates) throws Exception {
            FramebufferState frame = new FramebufferState();
            frame.resize(width, height);
            var rectangle = new RectangleHeader(0, 0, width, height, EncodingId.ARD_MVS);
            var context = new DecodeContext(PixelFormat.RGB565_LE, frame, System::nanoTime, true);
            try (var decoder = new ArdMvsDecoder()) {
                decoder.decode(input(full), rectangle, context);
                // These updates write absolute DCT values against the same Full baseline and use only Skip otherwise.
                // The last complete cycle touches every position written by any earlier cycle.
                for (int i = Math.max(0, updates - this.updates.length); i < updates; i++)
                    decoder.decode(input(update(i)), rectangle, context);
            }
            int[] pixels = frame.pixels();
            pixels[0] = END_PIXEL;
            var checksum = new CRC32();
            for (int pixel : pixels) {
                checksum.update(pixel >>> 24);
                checksum.update(pixel >>> 16);
                checksum.update(pixel >>> 8);
                checksum.update(pixel);
            }
            return checksum.getValue();
        }

        private static DataInputStream input(byte[] framed) {
            return new DataInputStream(new ByteArrayInputStream(framed));
        }
    }

    public static void main(String[] args) throws Exception {
        int width = Integer.parseInt(args[0]), height = Integer.parseInt(args[1]);
        int cap = Integer.parseInt(args[2]), updates = Integer.parseInt(args[3]);
        int offeredFps = Integer.parseInt(args[4]);
        String scene = args[5];
        var trace = trace(width, height, scene);
        run(trace, cap, updates, offeredFps, scene);
    }

    private static Trace trace(int width, int height, String scene) throws Exception {
        int columns = (width + 7) / 8, rows = (height + 7) / 8;
        int tiles = columns * rows;
        var full = MvsBenchmark.framedFull(tiles);
        int uniform = switch (scene) {
            case "sparse" -> 1;
            case "dense" -> 100;
            case "idle" -> 0;
            default -> -1;
        };
        if (uniform >= 0) return new Trace(width, height, full, new byte[][] {
                MvsBenchmark.framedPartial(tiles, uniform, true), MvsBenchmark.framedPartial(tiles, uniform, false)});
        byte[][] partials = new byte[12][];
        for (int phase = 0; phase < partials.length; phase++) {
            int index = phase;
            partials[phase] = MvsBenchmark.framedPartial(tiles,
                    tile -> changed(scene, columns, rows, index, tile), (phase & 1) == 0);
        }
        return new Trace(width, height, full, partials);
    }

    private static boolean changed(String scene, int cols, int rows, int phase, int tile) {
        int x = tile % cols, y = tile / cols;
        int hash = tile * 0x9e3779b9 + (phase / 2) * 0x61c88647;
        int scatter = (hash ^ (hash >>> 13)) & 1023;
        return switch (scene) {
            case "fragmented" -> scatter < 10 + phase;
            case "ide" -> x < cols / 3 && (y + phase) % 12 < 2;
            case "browser" -> x >= cols / 6 && x < cols * 5 / 6 && (y + phase * 3) % 35 < 6;
            case "drag" -> x >= phase && x < phase + cols / 3 && y >= phase && y < phase + rows / 4;
            case "mixed" -> scatter < 4 || (x < cols / 3 && (y + phase) % 12 == 0)
                    || (phase % 4 == 2 && x >= phase && x < cols / 4 && y < rows / 5);
            default -> throw new IllegalArgumentException("Unknown workload " + scene);
        };
    }

    private static void run(Trace trace, int cap, int updates, int offeredFps, String scene) throws Exception {
        long expected = trace.checksum(updates);
        var reader = Executors.newSingleThreadExecutor();
        var peer = Executors.newSingleThreadExecutor();
        var start = new CountDownLatch(1);
        var firstFrame = new CountDownLatch(1);
        var lastPacket = new CountDownLatch(1);
        var lastPacketAt = new AtomicLong();
        var failure = new AtomicReference<BusinessException>();
        boolean automatic = Boolean.getBoolean("externalvnc.benchmark.adaptive");
        var quality = new QualitySettings(QualityMode.AUTO, automatic ? 0 : cap, cap, QualitySettings.Color.RGB565, false);
        try (var server = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            var accepted = peer.submit(() -> {
                try (var socket = server.accept()) {
                    socket.setTcpNoDelay(true);
                    var in = new DataInputStream(new BufferedInputStream(socket.getInputStream()));
                    var out = new DataOutputStream(new BufferedOutputStream(socket.getOutputStream(), 65536));
                    handshake(in, out, trace.width(), trace.height());
                    mvs(out, trace.width(), trace.height(), trace.full());
                    check(start.await(10, TimeUnit.SECONDS), "No viewer baseline");
                    long began = System.nanoTime();
                    for (int ordinal = 0; ordinal < updates; ordinal++) {
                        await(began + ordinal * 1_000_000_000L / offeredFps);
                        mvs(out, trace.width(), trace.height(), trace.update(ordinal));
                    }
                    end(out);
                    lastPacketAt.set(System.nanoTime());
                    lastPacket.countDown();
                    while (in.read() != -1) { }
                }
                return null;
            });
            try (var viewer = new LoopbackViewer("127.0.0.1", server.getLocalPort(), quality, reader,
                    firstFrame::countDown, failure::set, 0, EncodingMode.ARD_MVS_PREFERRED)) {
                check(firstFrame.await(10, TimeUnit.SECONDS), "MVS full baseline timed out " + failure.get());
                viewer.startMeasurement();
                start.countDown();
                if (Boolean.getBoolean("externalvnc.benchmark.pauseOutput")) {
                    java.util.concurrent.CompletableFuture.delayedExecutor(1, TimeUnit.SECONDS)
                            .execute(() -> viewer.blockOutputFor(250));
                }
                check(lastPacket.await(45L + updates / offeredFps, TimeUnit.SECONDS), "MVS peer did not finish");
                long limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
                while (viewer.pixel(0) != END_PIXEL && failure.get() == null && System.nanoTime() < limit)
                    TimeUnit.MILLISECONDS.sleep(5);
                check(failure.get() == null && viewer.pixel(0) == END_PIXEL, "Latest trusted pixels did not arrive");
                var measurement = viewer.stopMeasurement();
                long actual = viewer.checksum();
                check(actual == expected, "Final CRC " + actual + " differs from reference " + expected);
                viewer.reportTelemetry(measurement);
                System.out.printf(java.util.Locale.ROOT, "%s,%d,%d,%d,%d,%d,%s,%s,%d,PASS,%.3f%n", scene, trace.width(),
                        trace.height(), cap, offeredFps, updates, measurement.csv(lastPacketAt.get()),
                        measurement.pipelineCsv(), actual, measurement.finalDecodeToApplyMs());
            }
            accepted.get(5, TimeUnit.SECONDS);
        } finally {
            start.countDown();
            peer.shutdownNow();
            reader.shutdownNow();
        }
    }

    private static void handshake(DataInputStream in, DataOutputStream out, int width, int height) throws Exception {
        out.writeBytes("RFB 003.889\n");
        out.flush();
        in.skipNBytes(12);
        out.writeByte(1);
        out.writeByte(1);
        out.flush();
        check(in.readUnsignedByte() == 1, "Expected None authentication");
        out.writeInt(0);
        out.flush();
        check(in.readUnsignedByte() == 1, "Expected shared connection");
        out.writeShort(width);
        out.writeShort(height);
        out.write(new byte[16]);
        out.writeInt(3);
        out.writeBytes("mvs");
        out.flush();
        check(in.readUnsignedByte() == 0, "Expected format");
        in.skipNBytes(19);
        check(in.readUnsignedByte() == 2, "Expected encoding list");
        in.readUnsignedByte();
        int count = in.readUnsignedShort();
        boolean supportsMvs = false;
        for (int i = 0; i < count; i++) supportsMvs |= in.readInt() == EncodingId.ARD_MVS;
        check(supportsMvs, "Client did not advertise ARD MVS");
        check(in.readUnsignedByte() == 3 && in.readUnsignedByte() == 0, "Expected initial full request");
        in.skipNBytes(8);
        check(in.readUnsignedByte() == 9, "Expected Apple AutoFB");
        in.skipNBytes(15);
    }

    private static void mvs(DataOutputStream out, int width, int height, byte[] payload) throws Exception {
        rectangle(out, width, height, EncodingId.ARD_MVS);
        out.write(payload);
        out.flush();
    }

    private static void end(DataOutputStream out) throws Exception {
        rectangle(out, 1, 1, EncodingId.RAW);
        out.writeShort(0x1ff8);
        out.flush();
    }

    private static void rectangle(DataOutputStream out, int width, int height, int encoding) throws Exception {
        out.writeByte(0);
        out.writeByte(0);
        out.writeShort(1);
        out.writeInt(0);
        out.writeShort(width);
        out.writeShort(height);
        out.writeInt(encoding);
    }

    private static void await(long deadline) {
        long remaining;
        while ((remaining = deadline - System.nanoTime()) > 0) LockSupport.parkNanos(remaining);
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new IllegalStateException(message);
    }
}
