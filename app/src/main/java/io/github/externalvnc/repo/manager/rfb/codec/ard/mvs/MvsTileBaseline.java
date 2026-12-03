/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 *
 * Adapted from noVNC-ARD (ard/decoders/mvs.js)
 * Repository: https://github.com/peetinc/noVNC-ARD
 * Commit: d699293635083c9e0c30c8f9480993865653772a
 * Original Copyright (c) 2026 Peet, Inc.
 * Modifications Copyright (c) 2026 Contributors to oppo-pad-mini
 */
package io.github.externalvnc.repo.manager.rfb.codec.ard.mvs;

import io.github.externalvnc.repo.manager.rfb.codec.DecodeException;
import io.github.externalvnc.repo.manager.rfb.codec.EncodingId;
import java.util.Arrays;

/**
 * Per-screen-tile baseline descriptors written strictly by MVS Full Updates (0x00) and read
 * read-only by Partial Updates (0x01).
 *
 * <p>Uses phase-partitioned flat primitive slabs keyed by {@code (rect.x & 7, rect.y & 7)} so
 * combined multi-display framebuffers with non-8-aligned display origins never collide on the same
 * descriptor slot, while single-display and 8-aligned layouts allocate only one slab.
 *
 * <p>Tracks {@code layoutGeneration} per tile so resize or same-size Apple display switches
 * invalidate prior baselines without dropping the transport-level MVS tile cache.
 */
public final class MvsTileBaseline {
    public static final int MAX_PHASE_SLABS = 16;
    private static final byte FLAG_DCT_VALID = 1;
    private static final byte FLAG_HAS_MATCH = 2;

    /** Flat primitive arrays for one (phaseX, phaseY) 8x8 tile grid across the framebuffer. */
    public static final class PhaseSlab {
        final int phaseX;
        final int phaseY;
        final int tilesX;
        final int tilesY;
        final int totalTiles;

        final byte[] threshold;   // uint8 stored in byte, read with & 0xff
        final byte[] yCoeffs;     // 64 signed int8 coefficients per tile
        final byte[] flags;       // FLAG_DCT_VALID | FLAG_HAS_MATCH
        final byte[] cbDc;        // signed int8
        final byte[] crDc;        // signed int8
        final int[] frameSeq;     // 0 = never written
        final int[] layoutGen;    // layoutGeneration active when written
        final int[] refSlot;      // -1 = no match reference
        final short[] matchX;
        final short[] matchY;

        PhaseSlab(int phaseX, int phaseY, int fbWidth, int fbHeight) {
            this.phaseX = phaseX;
            this.phaseY = phaseY;
            this.tilesX = (fbWidth - phaseX + 7) >> 3;
            this.tilesY = (fbHeight - phaseY + 7) >> 3;
            this.totalTiles = Math.max(0, tilesX * tilesY);
            this.threshold = new byte[totalTiles];
            this.yCoeffs = new byte[totalTiles * 64];
            this.flags = new byte[totalTiles];
            this.cbDc = new byte[totalTiles];
            this.crDc = new byte[totalTiles];
            this.frameSeq = new int[totalTiles];
            this.layoutGen = new int[totalTiles];
            this.refSlot = new int[totalTiles];
            Arrays.fill(this.refSlot, -1);
            this.matchX = new short[totalTiles];
            this.matchY = new short[totalTiles];
        }

        public int slotFor(int tileX, int tileY) {
            int col = (tileX - phaseX) >> 3;
            int row = (tileY - phaseY) >> 3;
            if (col < 0 || col >= tilesX || row < 0 || row >= tilesY) return -1;
            return row * tilesX + col;
        }

        public boolean hasValidLayout(int slot, int activeLayoutGen) {
            return slot >= 0 && slot < totalTiles
                    && frameSeq[slot] != 0
                    && layoutGen[slot] == activeLayoutGen;
        }

        public boolean hasDctBaseline(int slot, int activeLayoutGen) {
            return hasValidLayout(slot, activeLayoutGen)
                    && (flags[slot] & FLAG_DCT_VALID) != 0;
        }

        public boolean hasMatchBaseline(int slot, int activeLayoutGen) {
            return hasValidLayout(slot, activeLayoutGen)
                    && (flags[slot] & FLAG_HAS_MATCH) != 0
                    && refSlot[slot] >= 0;
        }

        public int threshold(int slot) { return threshold[slot] & 0xff; }
        public byte cbDc(int slot) { return cbDc[slot]; }
        public byte crDc(int slot) { return crDc[slot]; }
        public byte[] yCoeffs() { return yCoeffs; }
        public int frameSeq(int slot) { return frameSeq[slot]; }
        public int refSlot(int slot) { return refSlot[slot]; }
        public int matchX(int slot) { return matchX[slot] & 0xffff; }
        public int matchY(int slot) { return matchY[slot] & 0xffff; }

        void beginFullTile(int slot, int seq, int activeLayoutGen) {
            frameSeq[slot] = seq;
            layoutGen[slot] = activeLayoutGen;
            refSlot[slot] = -1;
            flags[slot] = (byte) (flags[slot] & ~FLAG_HAS_MATCH);
        }

        void recordMatch(int slot, int sourceSlot, int srcX, int srcY) {
            refSlot[slot] = sourceSlot;
            matchX[slot] = (short) srcX;
            matchY[slot] = (short) srcY;
            flags[slot] = (byte) (flags[slot] | FLAG_HAS_MATCH);
        }

        void recordDct(int slot, int tileThreshold, short[] coeffs) {
            threshold[slot] = (byte) tileThreshold;
            int base = slot * 64;
            for (int i = 0; i < 64; i++) {
                yCoeffs[base + i] = (byte) coeffs[i];
            }
            cbDc[slot] = (byte) coeffs[MvsQuantizationTables.CB_OFFSET];
            crDc[slot] = (byte) coeffs[MvsQuantizationTables.CR_OFFSET];
            flags[slot] = (byte) (flags[slot] | FLAG_DCT_VALID);
        }

        void copyDescriptor(int fromSlot, int toSlot) {
            threshold[toSlot] = threshold[fromSlot];
            System.arraycopy(yCoeffs, fromSlot * 64, yCoeffs, toSlot * 64, 64);
            flags[toSlot] = flags[fromSlot];
            cbDc[toSlot] = cbDc[fromSlot];
            crDc[toSlot] = crDc[fromSlot];
            frameSeq[toSlot] = frameSeq[fromSlot];
            layoutGen[toSlot] = layoutGen[fromSlot];
            refSlot[toSlot] = refSlot[fromSlot];
            matchX[toSlot] = matchX[fromSlot];
            matchY[toSlot] = matchY[fromSlot];
        }

        long estimatedBytes() {
            // 64 + 1 + 1 + 1 + 1 + 4 + 4 + 4 + 2 + 2 = 84 bytes per tile
            return (long) totalTiles * 84L;
        }
    }

    private final PhaseSlab[] slabsByKey = new PhaseSlab[64];
    private int activeSlabCount;
    private int fbWidth;
    private int fbHeight;
    private int activeLayoutGen = 1;
    private int frameSeq;

    public void ensureFramebufferSize(int width, int height) {
        if (width == fbWidth && height == fbHeight) return;
        onResize(width, height);
    }

    public void onResize(int width, int height) {
        fbWidth = Math.max(0, width);
        fbHeight = Math.max(0, height);
        clearSlabs();
        bumpLayoutGeneration();
    }

    public void onLayoutChanged(long externalLayoutGeneration) {
        bumpLayoutGeneration();
    }

    private void bumpLayoutGeneration() {
        activeLayoutGen++;
        if (activeLayoutGen == 0) {
            // Wraparound safety: invalidate all retained slabs before reusing generation 1.
            clearSlabs();
            activeLayoutGen = 1;
        }
    }

    public int nextFrameSeq() {
        frameSeq++;
        if (frameSeq == 0) {
            clearSlabs();
            frameSeq = 1;
        }
        return frameSeq;
    }

    public int activeLayoutGen() { return activeLayoutGen; }
    public int activeSlabCount() { return activeSlabCount; }
    public int fbWidth() { return fbWidth; }
    public int fbHeight() { return fbHeight; }

    /** Obtains or lazily creates the phase slab for a Full Update rectangle origin. */
    public PhaseSlab acquireSlabFor(int rectX, int rectY) throws DecodeException {
        int phaseX = rectX & 7;
        int phaseY = rectY & 7;
        int key = (phaseY << 3) | phaseX;
        PhaseSlab existing = slabsByKey[key];
        if (existing != null) return existing;
        if (activeSlabCount >= MAX_PHASE_SLABS) {
            throw new DecodeException(DecodeException.Reason.INVALID_DATA, EncodingId.ARD_MVS,
                    "Exceeded maximum MVS phase-partitioned baseline slabs (" + MAX_PHASE_SLABS + ")");
        }
        PhaseSlab created = new PhaseSlab(phaseX, phaseY, fbWidth, fbHeight);
        slabsByKey[key] = created;
        activeSlabCount++;
        return created;
    }

    /** Looks up an existing phase slab for a Partial Update without allocating a new slab. */
    public PhaseSlab findSlabFor(int rectX, int rectY) {
        int key = ((rectY & 7) << 3) | (rectX & 7);
        return slabsByKey[key];
    }

    public long estimatedBytes() {
        long total = 0L;
        for (PhaseSlab slab : slabsByKey) {
            if (slab != null) total += slab.estimatedBytes();
        }
        return total;
    }

    public void clearSlabs() {
        Arrays.fill(slabsByKey, null);
        activeSlabCount = 0;
    }

    public void release() {
        clearSlabs();
        fbWidth = 0;
        fbHeight = 0;
        frameSeq = 0;
        activeLayoutGen = 1;
    }
}
