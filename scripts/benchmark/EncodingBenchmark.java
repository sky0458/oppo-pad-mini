import io.github.externalvnc.repo.manager.rfb.FramebufferState;
import io.github.externalvnc.repo.manager.rfb.codec.DecodeContext;
import io.github.externalvnc.repo.manager.rfb.codec.DecodeResult;
import io.github.externalvnc.repo.manager.rfb.codec.EncodingId;
import io.github.externalvnc.repo.manager.rfb.codec.PixelFormat;
import io.github.externalvnc.repo.manager.rfb.codec.PixelReader;
import io.github.externalvnc.repo.manager.rfb.codec.RawDecoder;
import io.github.externalvnc.repo.manager.rfb.codec.RectangleDecoder;
import io.github.externalvnc.repo.manager.rfb.codec.RectangleHeader;
import io.github.externalvnc.repo.manager.rfb.codec.ZlibDecoder;
import io.github.externalvnc.repo.manager.rfb.codec.ZrleDecoder;
import io.github.externalvnc.repo.manager.rfb.codec.ard.ArdThousandsDecoder;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.zip.Deflater;

/**
 * Controlled encoding benchmark comparing Raw, Zlib, ZRLE (RFC 6143) and ARD Thousands (1002)
 * across 1920x1080, 2560x1440 and 3840x2160 for scenarios S1..S8.
 * Uses an independent encoder and verifies every decoded framebuffer pixel against ground truth.
 */
public final class EncodingBenchmark {
    private static final int FRAMES_PER_TRIAL = 5;

    private record Resolution(String label, int width, int height) { }

    private enum Scenario {
        S1_STATIC("S1", "StaticDesktop"),
        S2_TERMINAL("S2", "TerminalOutput"),
        S3_IDE("S3", "IdeTextEditing"),
        S4_WEB_SCROLL("S4", "WebScroll"),
        S5_WINDOW_DRAG("S5", "WindowDrag"),
        S6_IMAGE("S6", "ImageBrowse"),
        S7_RANDOM("S7", "RandomNoise"),
        S8_MULTI_DISPLAY("S8", "MultiDisplaySwitch");

        final String code, name;
        Scenario(String code, String name) { this.code = code; this.name = name; }
    }

    private enum CodecCase {
        RAW_565("Raw_RGB565", EncodingId.RAW, PixelFormat.RGB565_LE),
        ZLIB_565("Zlib_RGB565", EncodingId.ZLIB, PixelFormat.RGB565_LE),
        ZRLE_565("ZRLE_RGB565", EncodingId.ZRLE, PixelFormat.RGB565_LE),
        ARD_555("ARD_Thousands_RGB555", EncodingId.ARD_THOUSANDS, PixelFormat.RGB565_LE),
        ZLIB_888("Zlib_RGB888", EncodingId.ZLIB, PixelFormat.RGB888_LE),
        ZRLE_888("ZRLE_RGB888", EncodingId.ZRLE, PixelFormat.RGB888_LE);

        final String label;
        final int encodingId;
        final PixelFormat format;
        CodecCase(String label, int encodingId, PixelFormat format) {
            this.label = label;
            this.encodingId = encodingId;
            this.format = format;
        }
    }

    public static void main(String[] args) throws Exception {
        int trials = args.length > 0 ? Integer.parseInt(args[0]) : 3;
        Resolution[] resolutions = {
                new Resolution("1920x1080", 1920, 1080),
                new Resolution("2560x1440", 2560, 1440),
                new Resolution("3840x2160", 3840, 2160)
        };
        System.out.println("resolution,scenario,codec,trial,frames,pixels_total,payload_bytes,bytes_per_mpix,raw_ref_bytes,ratio,throughput_mpix_s,p50_ms,p95_ms,heap_delta_mib,gc_count,gc_ms,verified");
        for (Resolution res : resolutions) {
            for (Scenario scenario : Scenario.values()) {
                // Generate deterministic frames once per (res, scenario) so all codecs see identical pixels.
                int[][] frames = generateScenarioFrames(res.width, res.height, scenario, FRAMES_PER_TRIAL);
                for (CodecCase codec : CodecCase.values()) {
                    // Skip redundant 888 runs on non-primary scenarios to keep runtime bounded while covering all 3 resolutions on S3/S6/S7.
                    if (codec.format == PixelFormat.RGB888_LE
                            && scenario != Scenario.S3_IDE && scenario != Scenario.S6_IMAGE && scenario != Scenario.S7_RANDOM) {
                        continue;
                    }
                    byte[][] encodedFrames = encodeFrames(res.width, res.height, frames, codec);
                    int[][] expectedArgb = expectedFrames(frames, codec);
                    // Short JIT warm-up on trial 0 (not recorded).
                    runDecodeOnce(res.width, res.height, encodedFrames, expectedArgb, codec);
                    for (int trial = 1; trial <= trials; trial++) {
                        TrialResult result = runDecodeOnce(res.width, res.height, encodedFrames, expectedArgb, codec);
                        double mpix = result.totalPixels / 1e6;
                        double bytesPerMpix = result.payloadBytes / mpix;
                        double ratio = result.payloadBytes > 0 ? (double) result.rawRefBytes / result.payloadBytes : 0;
                        double throughput = result.totalDecodeNs > 0 ? (result.totalPixels / 1e6) / (result.totalDecodeNs / 1e9) : 0;
                        System.out.printf(Locale.ROOT,
                                "%s,%s_%s,%s,%d,%d,%d,%d,%.1f,%d,%.2f,%.2f,%.3f,%.3f,%.2f,%d,%d,%s%n",
                                res.label, scenario.code, scenario.name, codec.label, trial,
                                encodedFrames.length, result.totalPixels, result.payloadBytes, bytesPerMpix,
                                result.rawRefBytes, ratio, throughput, result.p50Ms, result.p95Ms,
                                result.heapDeltaMiB, result.gcCount, result.gcMs, result.verified ? "PASS" : "FAIL");
                    }
                }
            }
        }
    }

    private record TrialResult(long totalPixels, long payloadBytes, long rawRefBytes, long totalDecodeNs,
                               double p50Ms, double p95Ms, double heapDeltaMiB, long gcCount, long gcMs,
                               boolean verified) { }

    private static TrialResult runDecodeOnce(int w, int h, byte[][] encodedFrames, int[][] expectedArgb,
                                             CodecCase codec) throws Exception {
        Runtime rt = Runtime.getRuntime();
        long gcCountBefore = totalGcCount();
        long gcMsBefore = totalGcTimeMs();
        long heapBefore = rt.totalMemory() - rt.freeMemory();
        long peakHeap = heapBefore;

        FramebufferState fb = new FramebufferState();
        fb.resize(w, h);
        DecodeContext ctx = new DecodeContext(codec.format, fb, System::nanoTime, codec == CodecCase.ARD_555);
        long[] decodeNsList = new long[encodedFrames.length];
        long totalPixels = 0, totalPayload = 0, totalRawRef = 0, totalDecodeNs = 0;
        boolean verified = true;

        try (RectangleDecoder decoder = createDecoder(codec.encodingId)) {
            for (int f = 0; f < encodedFrames.length; f++) {
                DataInputStream in = new DataInputStream(new ByteArrayInputStream(encodedFrames[f]));
                DecodeResult r = decoder.decode(in, new RectangleHeader(0, 0, w, h, codec.encodingId), ctx);
                decodeNsList[f] = r.decodeNs();
                totalPixels += r.pixelCount();
                totalPayload += r.payloadBytes();
                totalRawRef += r.rawReferenceBytes();
                totalDecodeNs += r.decodeNs();
                if (!Arrays.equals(expectedArgb[f], fb.pixels())) {
                    verified = false;
                }
                long used = rt.totalMemory() - rt.freeMemory();
                if (used > peakHeap) peakHeap = used;
            }
        }
        long gcCount = totalGcCount() - gcCountBefore;
        long gcMs = totalGcTimeMs() - gcMsBefore;
        Arrays.sort(decodeNsList);
        double p50 = decodeNsList[decodeNsList.length / 2] / 1e6;
        double p95 = decodeNsList[(int) Math.ceil(decodeNsList.length * 0.95) - 1] / 1e6;
        double heapDeltaMiB = Math.max(0L, peakHeap - heapBefore) / (1024.0 * 1024.0);
        return new TrialResult(totalPixels, totalPayload, totalRawRef, totalDecodeNs, p50, p95, heapDeltaMiB,
                gcCount, gcMs, verified);
    }

    private static RectangleDecoder createDecoder(int encodingId) {
        return switch (encodingId) {
            case EncodingId.RAW -> new RawDecoder();
            case EncodingId.ZLIB -> new ZlibDecoder();
            case EncodingId.ZRLE -> new ZrleDecoder();
            case EncodingId.ARD_THOUSANDS -> new ArdThousandsDecoder();
            default -> throw new IllegalArgumentException("Unsupported " + encodingId);
        };
    }

    private static long totalGcCount() {
        long sum = 0;
        for (GarbageCollectorMXBean bean : ManagementFactory.getGarbageCollectorMXBeans()) {
            long c = bean.getCollectionCount();
            if (c > 0) sum += c;
        }
        return sum;
    }

    private static long totalGcTimeMs() {
        long sum = 0;
        for (GarbageCollectorMXBean bean : ManagementFactory.getGarbageCollectorMXBeans()) {
            long t = bean.getCollectionTime();
            if (t > 0) sum += t;
        }
        return sum;
    }

    /** Generates synthetic 24-bit RGB desktop frames representative of S1..S8. */
    private static int[][] generateScenarioFrames(int w, int h, Scenario scenario, int count) {
        int[][] frames = new int[count][w * h];
        Random rng = new Random(0x00130000L + scenario.ordinal() * 1009L + w);
        for (int f = 0; f < count; f++) {
            int[] px = frames[f];
            switch (scenario) {
                case S1_STATIC -> {
                    Arrays.fill(px, 0x1e2430);
                    // Top macOS menu bar + tiny clock tick change.
                    for (int y = 0; y < 28; y++) Arrays.fill(px, y * w, (y + 1) * w, 0x2b3240);
                    for (int y = 4; y < 24; y++)
                        for (int x = w - 96; x < w - 16; x++)
                            px[y * w + x] = ((x + y + f) % 7 == 0) ? 0xffffff : 0x2b3240;
                }
                case S2_TERMINAL -> {
                    Arrays.fill(px, 0x121418);
                    // Scrolling monochrome/green terminal glyphs in 8x16 cells.
                    for (int row = 2; row < h / 16 - 1; row++) {
                        int lineHash = (row + f) * 0x9e3779b1;
                        int cols = Math.min(w / 8 - 4, 40 + ((lineHash & 0x7fffffff) % 90));
                        int color = (row + f) % 5 == 0 ? 0x62d196 : 0xe2e8f0;
                        for (int col = 2; col < cols; col++) {
                            if (((lineHash >>> (col & 15)) & 3) == 0) continue;
                            int bx = col * 8, by = row * 16;
                            for (int dy = 3; dy < 13; dy += 2) {
                                px[(by + dy) * w + bx + 1] = color;
                                px[(by + dy) * w + bx + 2] = color;
                                px[(by + dy) * w + bx + 4] = color;
                                px[(by + dy) * w + bx + 5] = color;
                            }
                        }
                    }
                }
                case S3_IDE -> {
                    Arrays.fill(px, 0x1e1f22);
                    int sidebarW = w / 5;
                    for (int y = 0; y < h; y++) Arrays.fill(px, y * w, y * w + sidebarW, 0x2b2d30);
                    for (int y = 0; y < 44; y++) Arrays.fill(px, y * w, (y + 1) * w, 0x313438);
                    int[] syntax = {0xcf8e6d, 0x56a8f5, 0x6aab73, 0xbcbec4, 0xc77dbb};
                    for (int line = 3; line < h / 20 - 1; line++) {
                        int tokens = 4 + ((line + f) % 6);
                        int x = sidebarW + 48 + ((line % 4) * 24);
                        for (int t = 0; t < tokens && x + 60 < w - 32; t++) {
                            int color = syntax[(line + t + f) % syntax.length];
                            int len = 24 + ((line * 7 + t * 13) % 56);
                            for (int dy = 4; dy < 14; dy += 2) {
                                for (int dx = 0; dx < len; dx += 2) {
                                    px[(line * 20 + dy) * w + x + dx] = color;
                                }
                            }
                            x += len + 12;
                        }
                    }
                }
                case S4_WEB_SCROLL -> {
                    Arrays.fill(px, 0xf8fafc);
                    for (int y = 0; y < 64; y++) Arrays.fill(px, y * w, (y + 1) * w, 0xffffff);
                    int scrollY = f * 72;
                    for (int y = 64; y < h; y++) {
                        int wy = y + scrollY;
                        int card = wy / 240;
                        int cy = wy % 240;
                        if (cy < 200) {
                            int left = w / 6, right = w - left;
                            int bg = (card & 1) == 0 ? 0xffffff : 0xf1f5f9;
                            Arrays.fill(px, y * w + left, y * w + right, bg);
                            if (cy >= 24 && cy < 176) {
                                // Photo thumbnail gradient on left + text bars on right.
                                for (int x = left + 20; x < left + 260; x++) {
                                    int r = ((x - left) + card * 37) & 255;
                                    int g = (cy + card * 53) & 255;
                                    int b = ((x + cy) >>> 1) & 255;
                                    px[y * w + x] = (r << 16) | (g << 8) | b;
                                }
                                if (cy % 18 < 6) {
                                    Arrays.fill(px, y * w + left + 290, y * w + right - 40, 0x1e293b);
                                }
                            }
                        }
                    }
                }
                case S5_WINDOW_DRAG -> {
                    Arrays.fill(px, 0x263244);
                    int wx = 120 + f * 96, wy = 80 + f * 48;
                    int ww = Math.min(w - wx - 20, w / 2), wh = Math.min(h - wy - 20, h * 3 / 5);
                    for (int y = wy; y < wy + wh; y++) {
                        int fill = y < wy + 36 ? 0x3b4252 : 0xeceff4;
                        Arrays.fill(px, y * w + wx, y * w + wx + ww, fill);
                        px[y * w + wx] = 0x4c566a;
                        px[y * w + wx + ww - 1] = 0x4c566a;
                    }
                }
                case S6_IMAGE -> {
                    // Smooth 2D photographic gradient with fine texture variation.
                    for (int y = 0; y < h; y++) {
                        int row = y * w;
                        int gBase = (y * 255) / h;
                        for (int x = 0; x < w; x++) {
                            int r = ((x * 255) / w + f * 11) & 255;
                            int g = (gBase + ((x ^ y) & 15)) & 255;
                            int b = (((x + y) * 255) / (w + h) + f * 7) & 255;
                            px[row + x] = (r << 16) | (g << 8) | b;
                        }
                    }
                }
                case S7_RANDOM -> {
                    for (int i = 0; i < px.length; i++) px[i] = rng.nextInt() & 0xffffff;
                }
                case S8_MULTI_DISPLAY -> {
                    // Alternating desktop wallpaper + dock + status bar simulating display switches.
                    int base = (f & 1) == 0 ? 0x1b2838 : 0x2c1e34;
                    Arrays.fill(px, base);
                    for (int y = 0; y < 32; y++) Arrays.fill(px, y * w, (y + 1) * w, 0x111827);
                    int dockL = w / 4, dockR = w * 3 / 4;
                    for (int y = h - 72; y < h - 12; y++) Arrays.fill(px, y * w + dockL, y * w + dockR, 0x374151);
                }
            }
        }
        return frames;
    }

    private static int[][] expectedFrames(int[][] rgb24Frames, CodecCase codec) {
        int[][] out = new int[rgb24Frames.length][];
        for (int f = 0; f < rgb24Frames.length; f++) {
            int[] src = rgb24Frames[f];
            int[] dst = new int[src.length];
            if (codec == CodecCase.ARD_555) {
                for (int i = 0; i < src.length; i++) dst[i] = PixelReader.decodeRgb555(toRgb555(src[i]));
            } else if (codec.format.isRgb565Le()) {
                for (int i = 0; i < src.length; i++) dst[i] = PixelReader.decodeRgb565(toRgb565(src[i]));
            } else {
                for (int i = 0; i < src.length; i++) dst[i] = 0xff000000 | (src[i] & 0xffffff);
            }
            out[f] = dst;
        }
        return out;
    }

    private static byte[][] encodeFrames(int w, int h, int[][] rgb24Frames, CodecCase codec) throws Exception {
        byte[][] wireFrames = new byte[rgb24Frames.length][];
        Deflater deflater = new Deflater(Deflater.BEST_SPEED);
        try {
            for (int f = 0; f < rgb24Frames.length; f++) {
                int[] src = rgb24Frames[f];
                switch (codec.encodingId) {
                    case EncodingId.RAW -> wireFrames[f] = toRawBytes(src, codec.format);
                    case EncodingId.ZLIB -> wireFrames[f] = wrapDeflate(deflater, toRawBytes(src, codec.format));
                    case EncodingId.ARD_THOUSANDS -> wireFrames[f] = wrapDeflate(deflater, toRgb555BeBytes(src));
                    case EncodingId.ZRLE -> wireFrames[f] = wrapDeflate(deflater, encodeZrleTiles(w, h, src, codec.format));
                    default -> throw new IllegalArgumentException();
                }
            }
        } finally {
            deflater.end();
        }
        return wireFrames;
    }

    private static byte[] toRawBytes(int[] rgb24, PixelFormat format) {
        int bpp = format.bytesPerPixel();
        byte[] out = new byte[rgb24.length * bpp];
        if (format.isRgb565Le()) {
            for (int i = 0; i < rgb24.length; i++) {
                int v = toRgb565(rgb24[i]);
                out[i * 2] = (byte) v;
                out[i * 2 + 1] = (byte) (v >>> 8);
            }
        } else {
            for (int i = 0; i < rgb24.length; i++) {
                int c = rgb24[i];
                out[i * 4] = (byte) (c & 0xff);
                out[i * 4 + 1] = (byte) ((c >>> 8) & 0xff);
                out[i * 4 + 2] = (byte) ((c >>> 16) & 0xff);
                out[i * 4 + 3] = 0;
            }
        }
        return out;
    }

    private static byte[] toRgb555BeBytes(int[] rgb24) {
        byte[] out = new byte[rgb24.length * 2];
        for (int i = 0; i < rgb24.length; i++) {
            int v = toRgb555(rgb24[i]);
            out[i * 2] = (byte) (v >>> 8);
            out[i * 2 + 1] = (byte) v;
        }
        return out;
    }

    /** Independent RFC 6143 §7.7.6 ZRLE encoder selecting Solid, Packed Palette, Palette RLE or Raw per 64x64 tile. */
    private static byte[] encodeZrleTiles(int w, int h, int[] rgb24, PixelFormat format) {
        boolean is565 = format.isRgb565Le();
        int cpix = format.cpixelBytes();
        ByteArrayOutputStream out = new ByteArrayOutputStream(w * h / 4);
        int[] tile = new int[64 * 64];
        Map<Integer, Integer> colorMap = new LinkedHashMap<>();
        int[] palette = new int[128];

        for (int ty = 0; ty < h; ty += 64) {
            int th = Math.min(64, h - ty);
            for (int tx = 0; tx < w; tx += 64) {
                int tw = Math.min(64, w - tx);
                int area = tw * th;
                colorMap.clear();
                boolean paletteOverflow = false;
                for (int ry = 0; ry < th; ry++) {
                    int rowBase = (ty + ry) * w + tx;
                    int tBase = ry * tw;
                    for (int rx = 0; rx < tw; rx++) {
                        int key = is565 ? toRgb565(rgb24[rowBase + rx]) : (rgb24[rowBase + rx] & 0xffffff);
                        tile[tBase + rx] = key;
                        if (!paletteOverflow && !colorMap.containsKey(key)) {
                            int idx = colorMap.size();
                            if (idx < 127) {
                                colorMap.put(key, idx);
                                palette[idx] = key;
                            } else {
                                paletteOverflow = true;
                            }
                        }
                    }
                }
                int distinct = colorMap.size();
                if (!paletteOverflow && distinct == 1) {
                    out.write(1); // Solid
                    writeCpixel(out, palette[0], is565);
                } else if (!paletteOverflow && distinct <= 16) {
                    // Packed palette
                    out.write(distinct);
                    for (int i = 0; i < distinct; i++) writeCpixel(out, palette[i], is565);
                    int bits = distinct == 2 ? 1 : distinct <= 4 ? 2 : 4;
                    int perByte = 8 / bits;
                    for (int ry = 0; ry < th; ry++) {
                        int tBase = ry * tw;
                        int acc = 0, shift = 8 - bits, count = 0;
                        for (int rx = 0; rx < tw; rx++) {
                            int idx = colorMap.get(tile[tBase + rx]);
                            acc |= (idx << shift);
                            shift -= bits;
                            count++;
                            if (count == perByte) {
                                out.write(acc);
                                acc = 0; shift = 8 - bits; count = 0;
                            }
                        }
                        if (count > 0) out.write(acc);
                    }
                } else if (!paletteOverflow && distinct <= 127) {
                    // Palette RLE vs Raw — pick smaller
                    ByteArrayOutputStream rle = new ByteArrayOutputStream();
                    rle.write(128 + distinct);
                    for (int i = 0; i < distinct; i++) writeCpixel(rle, palette[i], is565);
                    int i = 0;
                    while (i < area) {
                        int c = tile[i];
                        int idx = colorMap.get(c);
                        int run = 1;
                        while (i + run < area && tile[i + run] == c) run++;
                        if (run == 1) {
                            rle.write(idx);
                        } else {
                            rle.write(0x80 | idx);
                            writeRleLength(rle, run);
                        }
                        i += run;
                    }
                    if (rle.size() < 1 + area * cpix) {
                        byte[] bytes = rle.toByteArray();
                        out.write(bytes, 0, bytes.length);
                    } else {
                        out.write(0);
                        for (int k = 0; k < area; k++) writeCpixel(out, tile[k], is565);
                    }
                } else {
                    out.write(0); // Raw tile
                    for (int k = 0; k < area; k++) writeCpixel(out, tile[k], is565);
                }
            }
        }
        return out.toByteArray();
    }

    private static void writeCpixel(ByteArrayOutputStream out, int key, boolean is565) {
        if (is565) {
            out.write(key & 0xff);
            out.write((key >>> 8) & 0xff);
        } else {
            out.write(key & 0xff);
            out.write((key >>> 8) & 0xff);
            out.write((key >>> 16) & 0xff);
        }
    }

    private static void writeRleLength(ByteArrayOutputStream out, int run) {
        int rem = run - 1;
        while (rem >= 255) {
            out.write(255);
            rem -= 255;
        }
        out.write(rem);
    }

    private static byte[] wrapDeflate(Deflater deflater, byte[] raw) throws Exception {
        deflater.setInput(raw);
        ByteArrayOutputStream compressed = new ByteArrayOutputStream(Math.max(256, raw.length / 4));
        byte[] tmp = new byte[65536];
        while (true) {
            int n = deflater.deflate(tmp, 0, tmp.length, Deflater.SYNC_FLUSH);
            if (n > 0) compressed.write(tmp, 0, n);
            if (n < tmp.length) break;
        }
        byte[] payload = compressed.toByteArray();
        ByteArrayOutputStream wire = new ByteArrayOutputStream(payload.length + 4);
        DataOutputStream dos = new DataOutputStream(wire);
        dos.writeInt(payload.length);
        dos.write(payload);
        return wire.toByteArray();
    }

    private static int toRgb565(int rgb24) {
        int r = (rgb24 >>> 19) & 31;
        int g = (rgb24 >>> 10) & 63;
        int b = (rgb24 >>> 3) & 31;
        return (r << 11) | (g << 5) | b;
    }

    private static int toRgb555(int rgb24) {
        int r = (rgb24 >>> 19) & 31;
        int g = (rgb24 >>> 11) & 31;
        int b = (rgb24 >>> 3) & 31;
        return (r << 10) | (g << 5) | b;
    }
}
