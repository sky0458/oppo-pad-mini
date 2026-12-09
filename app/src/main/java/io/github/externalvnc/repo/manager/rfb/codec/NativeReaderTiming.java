package io.github.externalvnc.repo.manager.rfb.codec;

import java.util.function.LongSupplier;

/** Reader-private sampled phase accounting. No per-packet allocation, no tile clocks.
 * Counter scope is transport; geometry changes do not reset counts. Sampled wall minus
 * CPU is time not executing on this thread, not proof of network or thermal cause. */
final class NativeReaderTiming {
    private static final int STRIDE = 256;
    private static final int STRIDE_SHIFT = 8;
    private static final int STRIDE_MASK = STRIDE - 1;
    private final Phase read, decode, begin, commit;
    private final boolean enabled;
    private final PacketMix mix = new PacketMix();

    NativeReaderTiming(LongSupplier wall, LongSupplier cpu) {
        this(wall, cpu, true);
    }

    NativeReaderTiming(LongSupplier wall, LongSupplier cpu, boolean enabled) {
        this.enabled = enabled;
        read = new Phase(wall, cpu, enabled);
        decode = new Phase(wall, cpu, enabled);
        begin = new Phase(wall, cpu, enabled);
        commit = new Phase(wall, cpu, enabled);
    }

    void startRead() { read.start(); }
    void endRead() { read.end(); }
    void startDecode() { decode.start(); }
    void endDecode(int type, long bytes, int tiles) {
        if (decode.end()) mix.record(type, bytes, tiles);
    }
    void startBegin() { begin.start(); }
    void endBegin() { begin.end(); }
    void startCommit() { commit.start(); }
    void endCommit() { commit.end(); }

    String summary() {
        return " readerTimingV=1 readerTimingEnabled=" + enabled + " timingScope=transport sampleStride=" + STRIDE
                + " sampleTuple=eligible/valid/invalid/wallNs/cpuNs/offCpuNs/maxWallNs"
                + " readTiming=" + read.summary() + " decodeTiming=" + decode.summary()
                + " beginTiming=" + begin.summary() + " commitTiming=" + commit.summary()
                + mix.summary();
    }

    private static final class Phase {
        private final LongSupplier wall, cpu;
        private final boolean enabled;
        private long eligible, valid, invalid, wallTotal, cpuTotal, offCpuTotal, maxWall;
        private long startedWall, startedCpu;
        private boolean selected;

        Phase(LongSupplier wall, LongSupplier cpu, boolean enabled) {
            this.wall = wall; this.cpu = cpu; this.enabled = enabled;
        }

        void start() {
            if (!enabled) return;
            long n = eligible++;
            // Shift phase once per STRIDE candidates to reduce fixed-period aliasing.
            // The selection still is deterministic, not an unbiased random sample.
            selected = (n & STRIDE_MASK) == ((n >>> STRIDE_SHIFT) & STRIDE_MASK);
            if (selected) {
                startedWall = wall.getAsLong();
                startedCpu = cpu.getAsLong();
            }
        }

        boolean end() {
            if (!selected) return false;
            selected = false;
            long endedCpu = cpu.getAsLong();
            long elapsed = wall.getAsLong() - startedWall;
            long consumed = endedCpu - startedCpu;
            if (startedCpu < 0 || endedCpu < 0 || elapsed < 0 || consumed < 0 || consumed > elapsed) {
                invalid++;
                return false;
            }
            valid++;
            wallTotal += elapsed;
            cpuTotal += consumed;
            offCpuTotal += elapsed - consumed;
            maxWall = Math.max(maxWall, elapsed);
            return true;
        }

        String summary() {
            return eligible + "/" + valid + "/" + invalid + "/" + wallTotal + "/" + cpuTotal
                    + "/" + offCpuTotal + "/" + maxWall;
        }
    }

    private static final class PacketMix {
        private final long[] counts = new long[3], bytes = new long[3], tiles = new long[3];
        void record(int type, long size, int areaTiles) {
            if (type < 0 || type >= counts.length) return;
            counts[type]++;
            bytes[type] += size;
            tiles[type] += areaTiles;
        }
        String summary() {
            return " sampleMixTuple=count/payloadBytes/rectangleTiles"
                    + " fullMix=" + bucket(0) + " partialMix=" + bucket(1) + " quantMix=" + bucket(2);
        }
        private String bucket(int i) { return counts[i] + "/" + bytes[i] + "/" + tiles[i]; }
    }
}
