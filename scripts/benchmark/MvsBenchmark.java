import io.github.externalvnc.repo.manager.rfb.FramebufferState;
import io.github.externalvnc.repo.manager.rfb.codec.DecodeContext;
import io.github.externalvnc.repo.manager.rfb.codec.DecodeResult;
import io.github.externalvnc.repo.manager.rfb.codec.EncodingId;
import io.github.externalvnc.repo.manager.rfb.codec.PixelFormat;
import io.github.externalvnc.repo.manager.rfb.codec.RectangleHeader;
import io.github.externalvnc.repo.manager.rfb.codec.ard.mvs.ArdMvsDecoder;
import io.github.externalvnc.repo.manager.rfb.codec.ard.mvs.MvsDecoderState;
import io.github.externalvnc.repo.manager.rfb.codec.ard.mvs.MvsPacketReader;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.util.Arrays;
import java.util.Locale;

/**
 * Controlled synthetic MVS (encoding 1011) decode performance and memory benchmark across
 * 1920x1080, 2560x1440 and 3840x2160 covering scenarios S1..S10.
 *
 * <p>NOTE: Uses deterministic protocol-legal synthetic MVS bitstreams to measure client decode
 * latency (P50/P95), throughput (MPix/s), local render cache hit rate, estimated persistent state
 * memory and GC pressure. Synthetic wire payload sizes must NOT be interpreted as real macOS
 * Screen Sharing compression ratios.
 */
public final class MvsBenchmark {
    private static final int PARTIAL_FRAMES = 5;

    private record Resolution(String label, int width, int height) { }

    private enum Scenario {
        S1_STATIC("S1", "StaticDesktop"),
        S2_TERMINAL("S2", "TerminalOutput"),
        S3_IDE("S3", "IdeTextEditing"),
        S4_WEB_SCROLL("S4", "WebScroll"),
        S5_WINDOW_DRAG("S5", "WindowDrag"),
        S6_IMAGE("S6", "ImageBrowse"),
        S7_RANDOM("S7", "RandomNoise"),
        S8_MULTI_DISPLAY("S8", "MultiDisplaySwitch"),
        S9_HIGH_CACHE_HIT("S9", "HighCacheHit"),
        S10_QUANT_CHANGE("S10", "QuantizationChange");

        final String code, name;
        Scenario(String code, String name) { this.code = code; this.name = name; }
    }

    /** Compact MSB-first bit writer for generating legal synthetic MVS test packets. */
    private static final class BitWriter {
        private byte[] buf = new byte[4096];
        private int bytePos;
        private int bitPos;

        void writeBit(int bit) {
            if (bytePos >= buf.length) buf = Arrays.copyOf(buf, buf.length * 2);
            if ((bit & 1) != 0) buf[bytePos] |= (byte) (0x80 >>> bitPos);
            bitPos++;
            if (bitPos == 8) { bitPos = 0; bytePos++; }
        }

        void writeBits(int value, int count) {
            for (int i = count - 1; i >= 0; i--) {
                writeBit((value >>> i) & 1);
            }
        }

        void writeByte(int b) { writeBits(b & 0xff, 8); }

        void writeMarker(String s) {
            for (int i = 0; i < s.length(); i++) writeByte(s.charAt(i));
        }

        byte[] toByteArray() {
            int len = bytePos + (bitPos > 0 ? 1 : 0);
            return Arrays.copyOf(buf, len);
        }
    }

    private record PacketStep(int w, int h, boolean layoutSwitch, byte[] framedPacket) { }

    public static void main(String[] args) throws Exception {
        int trials = args.length > 0 ? Integer.parseInt(args[0]) : 3;
        boolean release = args.length > 1 && args[1].equals("--release");
        Resolution[] resolutions = release ? new Resolution[]{
                new Resolution("320x180", 320, 180),
                new Resolution("1920x1080", 1920, 1080),
                new Resolution("2560x1440", 2560, 1440),
                new Resolution("3840x2160", 3840, 2160),
                new Resolution("4740x2160", 4740, 2160)
        } : new Resolution[]{
                new Resolution("1920x1080", 1920, 1080),
                new Resolution("2560x1440", 2560, 1440),
                new Resolution("3840x2160", 3840, 2160)
        };
        System.out.println("resolution,scenario,trial,packets,tiles_decoded,tiles_changed,synthetic_rx_bytes,full_ms,partial_p50_ms,partial_p95_ms,throughput_mpix_s,render_cache_hit_pct,mvs_mem_mib,heap_delta_mib,gc_count,gc_ms,verified");

        for (Resolution res : resolutions) {
            for (Scenario scenario : Scenario.values()) {
                if (release && scenario != Scenario.S4_WEB_SCROLL) continue;
                PacketStep[] steps = buildScenario(res.width, res.height, scenario);
                // Warm-up passes (not recorded) so JIT steady-state is measured fairly across scenarios
                for (int warmup = 0; warmup < (release ? 4 : 1); warmup++) {
                    runTrial(res.width, res.height, steps);
                }
                if (scenario == Scenario.S1_STATIC) runTrial(res.width, res.height, steps);
                for (int trial = 1; trial <= trials; trial++) {
                    TrialMetrics m = runTrial(res.width, res.height, steps);
                    System.out.printf(Locale.ROOT,
                            "%s,%s_%s,%d,%d,%d,%d,%d,%.3f,%.3f,%.3f,%.2f,%.1f,%.2f,%.2f,%d,%d,%s%n",
                            res.label, scenario.code, scenario.name, trial,
                            steps.length, m.tilesDecoded, m.tilesChanged, m.rxBytes,
                            m.fullMs, m.partialP50Ms, m.partialP95Ms, m.throughputMpixPerSec,
                            m.renderCacheHitPct, m.mvsMemMiB, m.heapDeltaMiB,
                            m.gcCount, m.gcMs, m.verified ? "PASS" : "FAIL");
                }
            }
        }
    }

    private record TrialMetrics(long tilesDecoded, long tilesChanged, long rxBytes,
                                double fullMs, double partialP50Ms, double partialP95Ms,
                                double throughputMpixPerSec, double renderCacheHitPct,
                                double mvsMemMiB, double heapDeltaMiB, long gcCount, long gcMs,
                                boolean verified) { }

    private static TrialMetrics runTrial(int w, int h, PacketStep[] steps) throws Exception {
        Runtime rt = Runtime.getRuntime();
        long gcBefore = totalGcCount();
        long gcMsBefore = totalGcTimeMs();
        long heapBefore = rt.totalMemory() - rt.freeMemory();
        long peakHeap = heapBefore;

        FramebufferState fb = new FramebufferState();
        fb.resize(w, h);
        DecodeContext ctx = new DecodeContext(PixelFormat.RGB888_LE, fb, System::nanoTime, true);

        long[] partialNs = new long[steps.length];
        int partialCount = 0;
        long totalFullNs = 0L;
        int fullCount = 0;
        long totalDecodeNs = 0L;
        long totalAffectedPixels = 0L;
        long peakMvsMem = 0L;
        boolean verified = true;
        MvsDecoderState.Snapshot snap;

        try (ArdMvsDecoder decoder = new ArdMvsDecoder()) {
            long layoutGen = 1L;
            for (PacketStep step : steps) {
                if (step.layoutSwitch) {
                    decoder.onLayoutChanged(++layoutGen);
                }
                DataInputStream in = new DataInputStream(new ByteArrayInputStream(step.framedPacket));
                DecodeResult r = decoder.decode(in, new RectangleHeader(0, 0, step.w, step.h, EncodingId.ARD_MVS), ctx);
                totalDecodeNs += r.decodeNs();
                totalAffectedPixels += r.pixelCount();
                snap = decoder.snapshot();
                if (snap.estimatedMemoryBytes() > peakMvsMem) peakMvsMem = snap.estimatedMemoryBytes();
                if (step.w > 0 && step.h > 0) {
                    int updateType = step.framedPacket[4] & 0xff;
                    if (updateType == MvsPacketReader.UPDATE_FULL) {
                        totalFullNs += r.decodeNs();
                        fullCount++;
                    } else if (updateType == MvsPacketReader.UPDATE_PARTIAL) {
                        partialNs[partialCount++] = r.decodeNs();
                    }
                }
                long used = rt.totalMemory() - rt.freeMemory();
                if (used > peakHeap) peakHeap = used;
            }
            snap = decoder.snapshot();
            // Verify persistent MVS state stays strictly within 40 MiB budget even at 4K
            if (peakMvsMem > 40L * 1024L * 1024L) verified = false;
            if (!fb.isComplete()) verified = false;
        }

        long gcCount = totalGcCount() - gcBefore;
        long gcMs = totalGcTimeMs() - gcMsBefore;
        double fullMs = fullCount > 0 ? (totalFullNs / 1e6) / fullCount : 0.0;
        double p50 = 0.0, p95 = 0.0;
        if (partialCount > 0) {
            Arrays.sort(partialNs, 0, partialCount);
            p50 = partialNs[partialCount / 2] / 1e6;
            p95 = partialNs[(int) Math.ceil(partialCount * 0.95) - 1] / 1e6;
        }
        double throughput = totalDecodeNs > 0 ? (totalAffectedPixels / 1e6) / (totalDecodeNs / 1e9) : 0.0;
        long cacheLookups = snap.renderCacheHits() + snap.renderCacheMisses();
        double hitPct = cacheLookups > 0 ? (snap.renderCacheHits() * 100.0) / cacheLookups : 0.0;
        double mvsMemMiB = peakMvsMem / (1024.0 * 1024.0);
        double heapDeltaMiB = Math.max(0L, peakHeap - heapBefore) / (1024.0 * 1024.0);

        return new TrialMetrics(snap.decodedTiles(), snap.changedTiles(), snap.rxBytes(),
                fullMs, p50, p95, throughput, hitPct, mvsMemMiB, heapDeltaMiB, gcCount, gcMs, verified);
    }

    private static PacketStep[] buildScenario(int w, int h, Scenario s) throws Exception {
        int tilesX = (w + 7) >> 3;
        int tilesY = (h + 7) >> 3;
        int totalTiles = tilesX * tilesY;

        return switch (s) {
            case S1_STATIC -> {
                PacketStep[] out = new PacketStep[1 + PARTIAL_FRAMES];
                out[0] = step(w, h, false, buildFullDct(totalTiles, false, false));
                for (int i = 0; i < PARTIAL_FRAMES; i++) {
                    out[1 + i] = step(w, h, false, buildPartial(totalTiles, 1, 0, 0, false, false, 1));
                }
                yield out;
            }
            case S2_TERMINAL -> {
                PacketStep[] out = new PacketStep[2 + PARTIAL_FRAMES];
                out[0] = step(w, h, false, buildFullDct(totalTiles, true, false));
                out[1] = step(w, h, false, buildPartial(totalTiles, 20, 0, 0, false, false, 1));
                for (int i = 0; i < PARTIAL_FRAMES; i++) {
                    out[2 + i] = step(w, h, false, buildPartial(totalTiles, 15, 30, 0, false, false, 200));
                }
                yield out;
            }
            case S3_IDE -> {
                PacketStep[] out = new PacketStep[2 + PARTIAL_FRAMES];
                out[0] = step(w, h, false, buildFullDct(totalTiles, true, false));
                out[1] = step(w, h, false, buildPartial(totalTiles, 15, 0, 0, false, false, 1));
                for (int i = 0; i < PARTIAL_FRAMES; i++) {
                    out[2 + i] = step(w, h, false, buildPartial(totalTiles, 10, 40, 0, false, false, 250));
                }
                yield out;
            }
            case S4_WEB_SCROLL -> {
                PacketStep[] out = new PacketStep[2 + PARTIAL_FRAMES];
                out[0] = step(w, h, false, buildFullDctWithMatches(totalTiles));
                out[1] = step(w, h, false, buildPartial(totalTiles, 25, 0, 0, true, true, 1));
                for (int i = 0; i < PARTIAL_FRAMES; i++) {
                    int seededSlots = Math.min(300, (totalTiles + 7) / 8);
                    out[2 + i] = step(w, h, false, buildPartial(totalTiles, 25, 35, 15, true, true, seededSlots));
                }
                yield out;
            }
            case S5_WINDOW_DRAG -> {
                PacketStep[] out = new PacketStep[2 + PARTIAL_FRAMES];
                out[0] = step(w, h, false, buildFullDctWithMatches(totalTiles));
                out[1] = step(w, h, false, buildPartial(totalTiles, 20, 0, 0, true, false, 1));
                for (int i = 0; i < PARTIAL_FRAMES; i++) {
                    out[2 + i] = step(w, h, false, buildPartial(totalTiles, 20, 15, 40, true, false, 200));
                }
                yield out;
            }
            case S6_IMAGE -> {
                PacketStep[] out = new PacketStep[1 + PARTIAL_FRAMES];
                out[0] = step(w, h, false, buildFullDct(totalTiles, true, true));
                for (int i = 0; i < PARTIAL_FRAMES; i++) {
                    out[1 + i] = step(w, h, false, buildPartial(totalTiles, 60, 0, 0, false, true, 1));
                }
                yield out;
            }
            case S7_RANDOM -> {
                PacketStep[] out = new PacketStep[1 + PARTIAL_FRAMES];
                out[0] = step(w, h, false, buildFullDct(totalTiles, true, true));
                for (int i = 0; i < PARTIAL_FRAMES; i++) {
                    out[1 + i] = step(w, h, false, buildPartial(totalTiles, 100, 0, 0, false, true, 1));
                }
                yield out;
            }
            case S8_MULTI_DISPLAY -> {
                PacketStep[] out = new PacketStep[6];
                out[0] = step(w, h, false, buildFullDct(totalTiles, true, false));
                out[1] = step(w, h, false, buildPartial(totalTiles, 25, 0, 0, false, false, 1));
                out[2] = step(w, h, true, buildFullDct(totalTiles, true, false));
                out[3] = step(w, h, false, buildPartial(totalTiles, 10, 60, 0, false, false, 250));
                out[4] = step(w, h, true, buildFullDct(totalTiles, true, false));
                out[5] = step(w, h, false, buildPartial(totalTiles, 10, 60, 0, false, false, 250));
                yield out;
            }
            case S9_HIGH_CACHE_HIT -> {
                PacketStep[] out = new PacketStep[2 + PARTIAL_FRAMES];
                out[0] = step(w, h, false, buildFullDct(totalTiles, true, false));
                out[1] = step(w, h, false, buildPartial(totalTiles, 20, 0, 0, false, false, 1));
                for (int i = 0; i < PARTIAL_FRAMES; i++) {
                    out[2 + i] = step(w, h, false, buildPartial(totalTiles, 0, 90, 0, false, false, 128));
                }
                yield out;
            }
            case S10_QUANT_CHANGE -> {
                PacketStep[] out = new PacketStep[6];
                out[0] = step(w, h, false, buildFullDct(totalTiles, true, false));
                out[1] = step(w, h, false, buildPartial(totalTiles, 20, 0, 0, false, false, 1));
                out[2] = step(w, h, false, buildPartial(totalTiles, 0, 80, 0, false, false, 128));
                out[3] = step(0, 0, false, buildQuantUpdate(12, 16));
                out[4] = step(w, h, false, buildPartial(totalTiles, 0, 80, 0, false, false, 128));
                out[5] = step(w, h, false, buildPartial(totalTiles, 0, 80, 0, false, false, 128));
                yield out;
            }
        };
    }

    static byte[] framedFull(int totalTiles) throws Exception {
        return step(0, 0, false, buildFullDct(totalTiles, true, false)).framedPacket();
    }

    static byte[] framedPartial(int totalTiles, int percentage, boolean chroma) throws Exception {
        return step(0, 0, false, buildPartial(totalTiles, percentage, 0, 0, false, chroma, 1)).framedPacket();
    }

    static byte[] framedPartial(int totalTiles, java.util.function.IntPredicate changed, boolean chroma) throws Exception {
        return step(0, 0, false, buildPartial(totalTiles, 1, 0, 0, false, chroma, 1,
                tile -> changed.test(tile) ? 0 : 100)).framedPacket();
    }

    private static PacketStep step(int w, int h, boolean layoutSwitch, byte[] payload) throws Exception {
        ByteArrayOutputStream baos = new ByteArrayOutputStream(payload.length + 4);
        DataOutputStream dos = new DataOutputStream(baos);
        dos.writeInt(payload.length);
        dos.write(payload);
        return new PacketStep(w, h, layoutSwitch, baos.toByteArray());
    }

    private static byte[] buildQuantUpdate(int lumaStep, int chromaStep) {
        byte[] out = new byte[129];
        out[0] = MvsPacketReader.UPDATE_QUANTIZATION;
        for (int i = 0; i < 64; i++) {
            out[1 + i] = (byte) (lumaStep + (i & 7));
            out[65 + i] = (byte) (chromaStep + (i & 7));
        }
        return out;
    }

    /** Builds a Full Update where all tiles are DCT (with optional AC & non-repeat heavy workload). */
    private static byte[] buildFullDct(int totalTiles, boolean withAc, boolean heavyAllNew) {
        BitWriter hdr = new BitWriter();
        hdr.writeBit(0); // ignored leading bit
        writeHeaderRun(hdr, 5, totalTiles);
        hdr.writeMarker("m");

        BitWriter body = new BitWriter();
        for (int i = 0; i < totalTiles; i++) {
            if (!heavyAllNew && i > 0 && (i % 4) != 0) {
                body.writeBit(1); // repeat previous DCT tile
                continue;
            }
            body.writeBit(0); // new DCT tile
            body.writeBit(i == 0 ? 0 : 1); // dcMode: 0 on first tile, 1 inherit chroma on subsequent
            body.writeBit(0); // threshold1 = 15
            if (i == 0) {
                body.writeBits(0b00, 2); // Cb DC = 0
                body.writeBits(0b00, 2); // Cr DC = 0
            }
            // Y DC Rice: +1 or -1 alternating
            body.writeBits((i & 1) == 0 ? 0b010 : 0b011, 3);
            if (withAc) {
                body.writeBits(0b010, 3); // pos 1 = +step (+2)
                body.writeBits(0b011, 3); // pos 2 = -step (-2)
                if (heavyAllNew) {
                    body.writeBits(0b010, 3); // pos 3 = +2
                    body.writeBits(0b011, 3); // pos 4 = -2
                }
            }
            body.writeBits(0b0010, 4); // EOB
        }
        body.writeMarker("m");

        return assembleFull(15, 25, hdr.toByteArray(), body.toByteArray());
    }

    /** Builds a Full Update with alternating DCT (even tiles) and Match Prev (odd tiles). */
    private static byte[] buildFullDctWithMatches(int totalTiles) {
        BitWriter hdr = new BitWriter();
        hdr.writeBit(0);
        for (int i = 0; i < totalTiles; i++) {
            hdr.writeBits((i & 1) == 0 ? 5 : 1, 3); // DCT, then Match Prev
            hdr.writeBit(0); // count = 1
        }
        hdr.writeMarker("m");

        BitWriter body = new BitWriter();
        boolean firstDct = true;
        for (int i = 0; i < totalTiles; i += 2) {
            if (!firstDct && (i % 8) != 0) {
                body.writeBit(1); // repeat
            } else {
                body.writeBit(0);
                body.writeBit(firstDct ? 0 : 1);
                body.writeBit(0);
                if (firstDct) {
                    body.writeBits(0b00, 2);
                    body.writeBits(0b00, 2);
                    firstDct = false;
                }
                body.writeBits(0b010, 3); // Y DC delta +1
                body.writeBits(0b010, 3); // Y AC[1] = +2
                body.writeBits(0b0010, 4); // EOB
            }
        }
        body.writeMarker("m");
        return assembleFull(15, 25, hdr.toByteArray(), body.toByteArray());
    }

    private static byte[] buildPartial(int totalTiles, int dctPct, int cachePct, int matchPct,
                                       boolean hasMatchOnOddTiles, boolean withChromaAc, int cacheHotSet) {
        return buildPartial(totalTiles, dctPct, cachePct, matchPct, hasMatchOnOddTiles, withChromaAc,
                cacheHotSet, tile -> (tile * 37) % 100);
    }

    private static byte[] buildPartial(int totalTiles, int dctPct, int cachePct, int matchPct,
                                       boolean hasMatchOnOddTiles, boolean withChromaAc, int cacheHotSet,
                                       java.util.function.IntUnaryOperator placement) {
        int hotMod = Math.max(1, Math.min(cacheHotSet, Math.max(1, totalTiles / 5)));
        BitWriter clean = new BitWriter();
        int maxCacheSlot = Math.max(1, Math.min(hotMod, 64000));
        for (int i = 0; i < totalTiles; i++) {
            int bucket = placement.applyAsInt(i);
            if (hasMatchOnOddTiles && (i & 1) == 1) {
                if (bucket < matchPct) {
                    clean.writeBits(2, 2); // Partial Match
                } else if (bucket < matchPct + cachePct) {
                    clean.writeBits(3, 2); // Partial Cache
                    clean.writeBit(0);
                    clean.writeBits(1 + (i % maxCacheSlot), 16);
                } else {
                    clean.writeBits(0, 2); // Skip
                }
            } else if (bucket < dctPct) {
                clean.writeBits(1, 2); // Partial DCT
                if (withChromaAc) {
                    clean.writeBits(1, 6); // acCount=1 (pos 1 is guaranteed non-zero +2 in Full DCT!)
                    clean.writeBit(1);     // 1-bit delta (+1)
                    // Cr DC baseline=0 -> 1 0 (+1), Cr AC K.5: pos1=+1 ('00 1'), EOB ('1010')
                    clean.writeBits(0b10, 2);
                    clean.writeBits(0b001, 3);
                    clean.writeBits(0b1010, 4);
                    // Cb DC baseline=0 -> 1 1 (-1), Cb AC K.5: pos1=-1 ('00 0'), EOB ('1010')
                    clean.writeBits(0b11, 2);
                    clean.writeBits(0b000, 3);
                    clean.writeBits(0b1010, 4);
                } else {
                    clean.writeBits(0, 6); // acCount=0 (Y DC from baseline)
                    clean.writeBit(0);     // Cr DC unchanged
                    clean.writeBits(0b1010, 4); // Cr EOB
                    clean.writeBit(0);     // Cb DC unchanged
                    clean.writeBits(0b1010, 4); // Cb EOB
                }
            } else if (bucket < dctPct + cachePct) {
                clean.writeBits(3, 2); // Partial Cache
                clean.writeBit(0);
                clean.writeBits(1 + (i % maxCacheSlot), 16);
            } else {
                clean.writeBits(0, 2); // Skip
            }
        }
        clean.writeMarker("mvs");
        byte[] payloadBody = clean.toByteArray();
        byte[] out = new byte[3 + payloadBody.length];
        out[0] = MvsPacketReader.UPDATE_PARTIAL;
        out[1] = 14;
        out[2] = 19;
        System.arraycopy(payloadBody, 0, out, 3, payloadBody.length);
        return out;
    }

    private static void writeHeaderRun(BitWriter hdr, int tileType, int count) {
        hdr.writeBits(tileType, 3);
        if (count == 1) {
            hdr.writeBit(0);
            return;
        }
        hdr.writeBit(1);
        if (count <= 16) {
            hdr.writeBits(count - 2, 4);
            return;
        }
        hdr.writeBits(15, 4);
        int varint = count - 17;
        if (varint < 128) {
            hdr.writeByte(varint);
        } else if (varint < 16384) {
            hdr.writeByte((varint & 0x7f) | 0x80);
            hdr.writeByte((varint >>> 7) & 0x7f);
        } else {
            hdr.writeByte((varint & 0x7f) | 0x80);
            hdr.writeByte(((varint >>> 7) & 0x7f) | 0x80);
            hdr.writeByte((varint >>> 14) & 0xff);
        }
    }

    private static byte[] assembleFull(int t1, int t2, byte[] header, byte[] body) {
        int bodyOffset = 6 + header.length;
        byte[] out = new byte[bodyOffset + body.length];
        out[0] = MvsPacketReader.UPDATE_FULL;
        out[1] = (byte) t1;
        out[2] = (byte) t2;
        out[3] = (byte) ((bodyOffset >>> 16) & 0xff);
        out[4] = (byte) ((bodyOffset >>> 8) & 0xff);
        out[5] = (byte) (bodyOffset & 0xff);
        System.arraycopy(header, 0, out, 6, header.length);
        System.arraycopy(body, 0, out, bodyOffset, body.length);
        return out;
    }

    private static long totalGcCount() {
        long sum = 0;
        for (GarbageCollectorMXBean b : ManagementFactory.getGarbageCollectorMXBeans()) {
            long c = b.getCollectionCount();
            if (c > 0) sum += c;
        }
        return sum;
    }

    private static long totalGcTimeMs() {
        long sum = 0;
        for (GarbageCollectorMXBean b : ManagementFactory.getGarbageCollectorMXBeans()) {
            long t = b.getCollectionTime();
            if (t > 0) sum += t;
        }
        return sum;
    }
}
