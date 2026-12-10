import io.github.externalvnc.repo.manager.rfb.FramebufferState;
import io.github.externalvnc.repo.manager.rfb.codec.DecodeContext;
import io.github.externalvnc.repo.manager.rfb.codec.DecodeResult;
import io.github.externalvnc.repo.manager.rfb.codec.EncodingId;
import io.github.externalvnc.repo.manager.rfb.codec.PixelFormat;
import io.github.externalvnc.repo.manager.rfb.codec.PixelReader;
import io.github.externalvnc.repo.manager.rfb.codec.RectangleHeader;
import io.github.externalvnc.repo.manager.rfb.codec.ZlibDecoder;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.util.Arrays;
import java.util.Locale;
import java.util.zip.CRC32;
import java.util.zip.Deflater;

/** Paired 4K persistent-Zlib workload. Measures decode and damage, not Android presentation FPS. */
public final class ZlibDamageBenchmark {
    private static final int WIDTH = 3840, HEIGHT = 2160, PIXELS = WIDTH * HEIGHT;
    private static final int WARMUP = 3, MEASURED = 8;

    public static void main(String[] args) throws Exception {
        for (PixelFormat format : new PixelFormat[]{PixelFormat.RGB565_LE, PixelFormat.RGB888_LE})
            for (boolean sparse : new boolean[]{true, false}) run(args, format, sparse);
    }

    private static void run(String[] args, PixelFormat format, boolean sparse) throws Exception {
        var fb = new FramebufferState();
        fb.resize(WIDTH, HEIGHT);
        var context = new DecodeContext(format, fb, System::nanoTime, true);
        var header = new RectangleHeader(0, 0, WIDTH, HEIGHT, EncodingId.ZLIB);
        byte[] raw = new byte[PIXELS * format.bytesPerPixel()];
        int[] reconstructed = new int[PIXELS];
        long[] times = new long[MEASURED];
        long wire = 0, damage = 0;
        var def = new Deflater(Deflater.BEST_SPEED);
        try (var decoder = new ZlibDecoder()) {
            fill(raw, format.bytesPerPixel(), 0);
            for (int frame = 0; frame < WARMUP + MEASURED; frame++) {
                if (sparse) patch(raw, format.bytesPerPixel(), frame);
                else fill(raw, format.bytesPerPixel(), frame);
                byte[] packet = compress(def, raw);
                var input = new DataInputStream(new ByteArrayInputStream(packet));
                long start = System.nanoTime();
                DecodeResult result = decoder.decode(input, header, context);
                long nanos = System.nanoTime() - start;
                for (var rect : result.dirtyRects())
                    for (int y = rect.y(); y < rect.y() + rect.height(); y++)
                        System.arraycopy(fb.pixels(), y * WIDTH + rect.x(), reconstructed,
                                y * WIDTH + rect.x(), rect.width());
                if (!fb.isComplete() || !Arrays.equals(reconstructed, fb.pixels()))
                    throw new AssertionError("Missing or invalid damage at frame " + frame);
                for (int i = 0; i < PIXELS; i++)
                    if (fb.pixels()[i] != PixelReader.readPixel(raw, i * format.bytesPerPixel(), format))
                        throw new AssertionError("Pixel mismatch at " + i);
                if (frame >= WARMUP) {
                    times[frame - WARMUP] = nanos;
                    wire += packet.length;
                    damage += result.pixelCount();
                }
            }
            // Reflection keeps this harness source compatible with archived Java-only baselines.
            if (args.length > 3) {
                String actual = (String) ZlibDecoder.class.getMethod("pixelBackend").invoke(decoder);
                if (!args[3].equals(actual)) throw new AssertionError("Expected " + args[3] + ", got " + actual);
            }
        } finally {
            def.end();
        }
        Arrays.sort(times);
        CRC32 crc = new CRC32();
        for (int pixel : reconstructed) {
            crc.update(pixel);
            crc.update(pixel >>> 8);
            crc.update(pixel >>> 16);
            crc.update(pixel >>> 24);
        }
        System.out.printf(Locale.ROOT, "%s,%s,%s,%s,%s,%.3f,%.3f,%d,%d,%08x,PASS%n",
                args[0], args[1], args[2], format.label(), sparse ? "sparse" : "dense",
                (times[3] + times[4]) / 2e6, times[7] / 1e6, wire, damage, crc.getValue());
    }

    private static void fill(byte[] raw, int stride, int frame) {
        for (int y = 0; y < HEIGHT; y++)
            for (int x = 0; x < WIDTH; x++) {
                int i = (y * WIDTH + x) * stride;
                int value = ((x * 13 + y * 29 + frame * 37) & 255);
                for (int b = 0; b < stride; b++) raw[i + b] = (byte) (value + b * 53);
            }
    }

    private static void patch(byte[] raw, int stride, int frame) {
        int x = 800 + frame * 13, y = 500 + frame * 7;
        for (int row = y; row < y + 64; row++)
            Arrays.fill(raw, (row * WIDTH + x) * stride,
                    (row * WIDTH + x + 128) * stride, (byte) (frame * 19));
    }

    private static byte[] compress(Deflater def, byte[] raw) throws Exception {
        def.setInput(raw);
        var bytes = new ByteArrayOutputStream();
        byte[] chunk = new byte[32768];
        int n;
        do {
            n = def.deflate(chunk, 0, chunk.length, Deflater.SYNC_FLUSH);
            bytes.write(chunk, 0, n);
        } while (n == chunk.length);
        var wire = new ByteArrayOutputStream();
        var out = new DataOutputStream(wire);
        out.writeInt(bytes.size());
        bytes.writeTo(out);
        return wire.toByteArray();
    }
}
